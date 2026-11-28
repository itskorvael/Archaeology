package io.github.itskorvael.archaeology;

import org.bukkit.Bukkit;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.BrushableBlock;
import org.bukkit.block.data.BlockData;
import org.bukkit.command.CommandSender;
import org.bukkit.loot.LootTable;
import org.bukkit.scheduler.BukkitRunnable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Random;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.logging.Level;

/**
 * Generates and undoes ruins. One job runs at a time. Everything that touches blocks happens on the main thread, a
 * few hundred blocks per tick, so a big ruin never stalls the server.
 */
final class RuinService {
    record Result(boolean ok, String message, int ruinId, int placed, int skipped, int ticks, double maxTickMs) {
        static Result fail(String message) {
            return new Result(false, message, 0, 0, 0, 0, 0);
        }
    }

    private final ArchaeologyPlugin plugin;
    private boolean busy;

    RuinService(ArchaeologyPlugin plugin) {
        this.plugin = plugin;
    }

    boolean busy() {
        return busy;
    }

    // ------------------------------------------------------------------ generate

    CompletableFuture<Result> generate(CommandSender sender, Location where, String townId, Integer sizeArg, Long seedArg) {
        if (busy) {
            return failed("Another ruin job is still running. Try again in a moment.");
        }
        Town town = plugin.town(townId);
        if (town == null) {
            return failed("Unknown town '" + townId + "'. Towns: " + String.join(", ", plugin.towns().keySet()));
        }
        World world = where.getWorld();
        if (world.getEnvironment() != World.Environment.NORMAL) {
            return failed("Ruins can only be placed in a normal (overworld-type) world.");
        }
        RuinStore store = plugin.store();
        if (!plugin.allowMultiplePerTown()) {
            RuinRecord existing = store.forTown(town.id);
            if (existing != null) {
                return failed(town.displayName + " already has a ruin (#" + existing.id + "). Undo it first, or set "
                        + "ruins.allow-multiple-per-town to true.");
            }
        }
        int size = sizeArg == null ? town.size : sizeArg;
        if (size < plugin.minSize() || size > plugin.maxSize()) {
            return failed("Size must be between " + plugin.minSize() + " and " + plugin.maxSize() + ".");
        }
        return generateOne(sender, where, town, size, seedArg, 0, true, false);
    }

    /**
     * Places one ruin or site. group is the id of the main ruin it belongs to (0 for a ruin of its own); outlier means it
     * is one of the sites around a main ruin, so spots that are under water are refused; legendary says whether this
     * ruin may hold the town's legendary find.
     */
    private CompletableFuture<Result> generateOne(CommandSender sender, Location where, Town town, int size, Long seedArg,
                                                  int group, boolean legendary, boolean outlier) {
        if (busy) {
            return failed("Another ruin job is still running. Try again in a moment.");
        }
        World world = where.getWorld();
        RuinStore store = plugin.store();
        final LootTable table = town.lootTable == null ? null : Bukkit.getLootTable(town.lootTable);
        if (town.lootTable != null && table == null) {
            return failed("The loot table '" + town.lootTable + "' for " + town.displayName + " does not exist (is the "
                    + "datapack installed and loaded?). Nothing was placed.");
        }
        long seed = seedArg != null ? seedArg : ThreadLocalRandom.current().nextLong();

        busy = true;
        CompletableFuture<Result> done = new CompletableFuture<>();
        int cx = where.getBlockX();
        int cz = where.getBlockZ();
        List<int[]> chunks = chunkRange(cx - size - 2, cz - size - 2, cx + size + 2, cz + size + 2);
        loadChunks(world, chunks).whenComplete((v, error) -> Bukkit.getScheduler().runTask(plugin, () -> {
            try {
                if (error != null) {
                    throw new IllegalStateException("Could not load the chunks: " + error.getMessage());
                }
                if (outlier && underWater(world, cx, cz, size)) {
                    throw new IllegalStateException("That spot is under water.");
                }
                int surface = middleGround(world, cx, cz);
                RuinPlanner planner = new RuinPlanner(world, town, cx, cz, size, surface, (x, z) -> surfaceAt(world, x, z), seed, table,
                        legendary && legendaryFlag(town), plugin.legendaryKey());
                RuinPlanner.Plan plan = planner.plan();
                if (plan.cells.isEmpty()) {
                    throw new IllegalStateException("The plan came out empty.");
                }

                // surface traces: a few signs above the ruin; they join the plan, so the snapshot and undo cover them
                List<String> traceLines = List.of();
                if (plugin.traceDefaults().enabled) {
                    SurfaceTraces.Result traces = SurfaceTraces.plan(world, town, plan, cx, cz, seed, (x, z) -> surfaceAt(world, x, z));
                    for (Map.Entry<RuinPlanner.Pos, org.bukkit.block.data.BlockData> e : traces.blocks.entrySet()) {
                        RuinPlanner.Cell c = new RuinPlanner.Cell();
                        c.data = e.getValue();
                        plan.cells.put(e.getKey(), c);
                    }
                    traceLines = traces.traces;
                    plugin.getLogger().info("Surface traces for the " + town.id + " " + town.shape.name().toLowerCase(Locale.ROOT)
                            + (town.site ? " site" : "") + ": " + traces.note);
                }

                RuinRecord rec = new RuinRecord();
                rec.id = store.newId();
                rec.traces.addAll(traceLines);
                rec.group = group == 0 ? rec.id : group;
                rec.kind = town.shape.name().toLowerCase(java.util.Locale.ROOT);
                rec.town = town.id;
                rec.world = world.getName();
                rec.cx = cx;
                rec.cz = cz;
                rec.floorY = plan.floorY;
                rec.topY = plan.topY;
                rec.surface = surface;
                rec.size = size;
                rec.depth = plan.depth;
                rec.seed = seed;
                rec.created = System.currentTimeMillis();
                rec.admin = sender.getName();
                rec.min = plan.min;
                rec.max = plan.max;
                for (RuinPlanner.Pos p : plan.suspicious) {
                    rec.suspicious.add(new int[] {p.x(), p.y(), p.z()});
                }
                if (plan.legendary != null) {
                    rec.legendary = new int[] {plan.legendary.x(), plan.legendary.y(), plan.legendary.z()};
                }
                rec.skipped = plan.skipped;

                // save what is there now, before a single block changes
                List<String> snapshot = new ArrayList<>(plan.cells.size());
                for (RuinPlanner.Pos p : plan.cells.keySet()) {
                    snapshot.add(p.x() + " " + p.y() + " " + p.z() + " "
                            + world.getBlockAt(p.x(), p.y(), p.z()).getBlockData().getAsString());
                }
                store.writeSnapshot(rec.id, snapshot);
                store.put(rec);
                if (rec.legendary != null) {
                    RuinStore.Legendary l = store.legendary(town.id);
                    l.state = RuinStore.PLACED;
                    l.ruin = rec.id;
                    store.save();
                }
                sender.sendMessage("Placing " + town.displayName + " " + rec.kind + " (#" + rec.id + ", seed " + seed + ", " + plan.cells.size()
                        + " blocks, " + plan.suspicious.size() + " suspicious"
                        + (rec.traces.isEmpty() ? "" : ", " + rec.traces.size() + " surface traces")
                        + (plan.clipped > 0 ? ", " + plan.clipped + " left out where the ground is too low to cover them" : "")
                        + ")...");
                place(sender, world, rec, plan, chunks, done);
            } catch (Throwable t) {
                releaseTickets(world, chunks);
                busy = false;
                plugin.getLogger().log(Level.WARNING, "Ruin generation failed", t);
                done.complete(Result.fail(t.getMessage() == null ? t.toString() : t.getMessage()));
            }
        }));
        return done;
    }

    /**
     * A town's main ruin and, when the town has an "outliers" section, its outlying sites: a few small sites (a tower, a
     * well, a cellar, a burial ground) a short walk from the main ruin. Each site is a ruin of its own with its own
     * suspicious blocks, but they are undone together. solo skips the sites.
     */
    CompletableFuture<Result> generateGroup(CommandSender sender, Location where, String townId, Integer sizeArg, Long seedArg,
                                            boolean solo) {
        Town town = plugin.town(townId);
        return generate(sender, where, townId, sizeArg, seedArg).thenCompose(main -> {
            if (!main.ok() || solo || town == null || town.outliers == null || town.outliers.countMax == 0) {
                return CompletableFuture.completedFuture(main);
            }
            RuinRecord rec = plugin.store().all().stream().filter(r -> r.id == main.ruinId()).findFirst().orElse(null);
            if (rec == null) {
                return CompletableFuture.completedFuture(main);
            }
            return placeOutliers(sender, where.getWorld(), town, rec).thenApply(summary -> new Result(true,
                    main.message() + summary, main.ruinId(), main.placed(), main.skipped(), main.ticks(), main.maxTickMs()));
        });
    }

    /** One small site of the given shape, at where, with the town's outlier settings (or defaults). It is a ruin of its own. */
    CompletableFuture<Result> generateSite(CommandSender sender, Location where, String townId, Town.Shape shape, Integer sizeArg,
                                           Long seedArg) {
        if (busy) {
            return failed("Another ruin job is still running. Try again in a moment.");
        }
        Town town = plugin.town(townId);
        if (town == null) {
            return failed("Unknown town '" + townId + "'. Towns: " + String.join(", ", plugin.towns().keySet()));
        }
        if (where.getWorld().getEnvironment() != World.Environment.NORMAL) {
            return failed("Ruins can only be placed in a normal (overworld-type) world.");
        }
        Town.Outliers o = town.outliers != null ? town.outliers : new Town.Outliers();
        int size = sizeArg != null ? sizeArg : (o.sizeMin + o.sizeMax) / 2;
        if (size < 4 || size > plugin.maxSize()) {
            return failed("Size must be between 4 and " + plugin.maxSize() + ".");
        }
        Random r = new Random(seedArg != null ? seedArg : System.nanoTime());
        Town site = town.variant(shape, size, o.suspiciousMin + r.nextInt(o.suspiciousMax - o.suspiciousMin + 1), o.depthMin,
                o.depthMax, siteWeights(town));
        return generateOne(sender, where, site, size, seedArg, 0, false, false);
    }

    private static Map<Town.Rarity, Integer> siteWeights(Town town) {
        Map<Town.Rarity, Integer> w = new EnumMap<>(Town.Rarity.class);
        w.putAll(town.rarityWeights);
        if (town.outliers != null) {
            w.putAll(town.outliers.rarityWeights);
        }
        return w;
    }

    /** Places the sites around a main ruin one after the other. The returned text is appended to the main ruin's message. */
    private CompletableFuture<String> placeOutliers(CommandSender sender, World world, Town town, RuinRecord main) {
        Town.Outliers o = town.outliers;
        Random r = new Random(main.seed ^ 0x5DEECE66DL);
        int count = o.countMin + r.nextInt(o.countMax - o.countMin + 1);
        List<String> lines = new ArrayList<>();
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (int i = 0; i < count; i++) {
            chain = chain.thenCompose(v -> placeOneOutlier(sender, world, town, main, r, 0, lines));
        }
        return chain.thenApply(v -> lines.isEmpty() ? " No outlying sites fit around it." : " Outlying sites: " + String.join("; ", lines) + ".");
    }

    private CompletableFuture<Void> placeOneOutlier(CommandSender sender, World world, Town town, RuinRecord main, Random r,
                                                    int attempt, List<String> lines) {
        Town.Outliers o = town.outliers;
        if (attempt >= 10) {
            plugin.getLogger().info("No room for an outlying site of " + town.id + " near ruin #" + main.id);
            return CompletableFuture.completedFuture(null);
        }
        Town.Shape shape = pickShape(o, r);
        int size = o.sizeMin + r.nextInt(o.sizeMax - o.sizeMin + 1);
        int lo = Math.max(o.distanceMin, main.size + size + 6);
        int hi = Math.max(o.distanceMax, lo + 6);
        double dist = lo + r.nextDouble() * (hi - lo);
        double angle = r.nextDouble() * Math.PI * 2;
        int x = main.cx + (int) Math.round(Math.cos(angle) * dist);
        int z = main.cz + (int) Math.round(Math.sin(angle) * dist);
        long seed = r.nextLong();
        int susp = o.suspiciousMin + r.nextInt(o.suspiciousMax - o.suspiciousMin + 1);
        for (RuinRecord other : plugin.store().all()) {
            if (other.world.equals(world.getName())
                    && Math.max(Math.abs(other.cx - x), Math.abs(other.cz - z)) < other.size + size + 4) {
                return placeOneOutlier(sender, world, town, main, r, attempt + 1, lines);
            }
        }
        Town site = town.variant(shape, size, susp, o.depthMin, o.depthMax, siteWeights(town));
        return generateOne(sender, new Location(world, x + 0.5, 64, z + 0.5), site, size, seed, main.id, false, true)
                .thenCompose(res -> {
                    if (!res.ok()) {
                        plugin.getLogger().info("Outlying site for ruin #" + main.id + " not placed at " + x + " " + z + ": " + res.message());
                        return placeOneOutlier(sender, world, town, main, r, attempt + 1, lines);
                    }
                    lines.add("#" + res.ruinId() + " " + shape.name().toLowerCase(Locale.ROOT) + " " + compass(x - main.cx, z - main.cz)
                            + " " + (int) Math.round(Math.hypot(x - main.cx, z - main.cz)) + " blocks away");
                    return CompletableFuture.completedFuture(null);
                });
    }

    private static Town.Shape pickShape(Town.Outliers o, Random r) {
        int total = o.shapes.values().stream().mapToInt(Integer::intValue).sum();
        int n = r.nextInt(Math.max(1, total));
        for (Map.Entry<Town.Shape, Integer> e : o.shapes.entrySet()) {
            n -= e.getValue();
            if (n < 0) {
                return e.getKey();
            }
        }
        return o.shapes.keySet().iterator().next();
    }

    /** north is -z, east is +x. */
    static String compass(int dx, int dz) {
        double deg = Math.toDegrees(Math.atan2(dx, -dz));
        String[] names = {"north", "northeast", "east", "southeast", "south", "southwest", "west", "northwest"};
        return names[(int) Math.floorMod(Math.round(deg / 45.0), 8L)];
    }

    /** True if the middle or the middle of any side of the footprint is topped by water or lava. */
    private boolean underWater(World world, int cx, int cz, int size) {
        int[][] pts = {{0, 0}, {size, 0}, {-size, 0}, {0, size}, {0, -size}};
        for (int[] p : pts) {
            int x = cx + p[0];
            int z = cz + p[1];
            if (world.getBlockAt(x, world.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING), z).isLiquid()) {
                return true;
            }
        }
        return false;
    }

    private boolean legendaryFlag(Town town) {
        return town.legendary != null && RuinStore.NOT_PLACED.equals(plugin.store().legendary(town.id).state);
    }

    private void place(CommandSender sender, World world, RuinRecord rec, RuinPlanner.Plan plan, List<int[]> chunks,
                       CompletableFuture<Result> done) {
        List<Map.Entry<RuinPlanner.Pos, RuinPlanner.Cell>> order = new ArrayList<>(plan.cells.entrySet());
        // structure first from the bottom up, suspicious blocks last so nothing overwrites them
        order.sort(Comparator.<Map.Entry<RuinPlanner.Pos, RuinPlanner.Cell>>comparingInt(e -> e.getValue().suspicious ? 1 : 0)
                .thenComparingInt(e -> e.getKey().y()));
        int perTick = plugin.blocksPerTick();
        new BukkitRunnable() {
            int next;
            int ticks;
            double maxMs;
            int lastQuarter;

            @Override
            public void run() {
                long t0 = System.nanoTime();
                try {
                    int n = 0;
                    while (next < order.size() && n < perTick) {
                        apply(world, order.get(next).getKey(), order.get(next).getValue());
                        next++;
                        n++;
                    }
                } catch (Throwable t) {
                    cancel();
                    releaseTickets(world, chunks);
                    busy = false;
                    plugin.getLogger().log(Level.SEVERE, "Placing ruin #" + rec.id + " failed; use /ruin undo to restore it", t);
                    done.complete(Result.fail("Placing failed part way: " + t + ". Use /ruin undo to restore the ground."));
                    return;
                }
                ticks++;
                maxMs = Math.max(maxMs, (System.nanoTime() - t0) / 1e6);
                int quarter = next * 4 / order.size();
                if (quarter > lastQuarter && next < order.size()) {
                    lastQuarter = quarter;
                    sender.sendMessage("  " + quarter * 25 + "%");
                }
                if (next >= order.size()) {
                    cancel();
                    rec.status = "done";
                    rec.placed = order.size();
                    plugin.store().put(rec);
                    releaseTickets(world, chunks);
                    busy = false;
                    done.complete(new Result(true, "Placed " + plugin.town(rec.town).displayName + " (#" + rec.id + ") at "
                            + rec.cx + " " + rec.floorY + " " + rec.cz + ": " + rec.placed + " blocks, "
                            + rec.suspicious.size() + " suspicious"
                            + (rec.traces.isEmpty() ? "" : ", " + rec.traces.size() + " surface traces") + ", seed " + rec.seed + ".", rec.id, rec.placed, rec.skipped,
                            ticks, maxMs));
                }
            }
        }.runTaskTimer(plugin, 1L, 1L);
    }

    private void apply(World world, RuinPlanner.Pos p, RuinPlanner.Cell cell) {
        Block block = world.getBlockAt(p.x(), p.y(), p.z());
        block.setBlockData(cell.data, false);
        if (cell.suspicious) {
            BlockState state = block.getState();
            if (state instanceof BrushableBlock brushable) {
                if (cell.item != null) {
                    brushable.setItem(cell.item);
                } else if (cell.table != null) {
                    brushable.setLootTable(cell.table);
                }
                brushable.update(true, false);
            } else {
                throw new IllegalStateException("The suspicious block at " + p + " is not brushable on this server.");
            }
        }
    }

    // ------------------------------------------------------------------ undo

    /** Restores the latest ruin; if it belongs to a group of sites, the whole group, newest first. */
    CompletableFuture<Result> undo(CommandSender sender) {
        if (busy) {
            return failed("Another ruin job is still running. Try again in a moment.");
        }
        RuinRecord rec = plugin.store().latest();
        if (rec == null) {
            return failed("There are no ruins to undo.");
        }
        int group = rec.groupId();
        return undoOne(sender, rec).thenCompose(r -> continueUndo(sender, group, r, 1));
    }

    private CompletableFuture<Result> continueUndo(CommandSender sender, int group, Result last, int count) {
        if (!last.ok()) {
            return CompletableFuture.completedFuture(last);
        }
        RuinRecord next = plugin.store().latest();
        if (next == null || next.groupId() != group) {
            return CompletableFuture.completedFuture(count == 1 ? last : new Result(true,
                    last.message() + " That was " + count + " sites in all: the main ruin and its outlying sites.",
                    last.ruinId(), last.placed(), last.skipped(), last.ticks(), last.maxTickMs()));
        }
        return undoOne(sender, next).thenCompose(r -> continueUndo(sender, group, r, count + 1));
    }

    private CompletableFuture<Result> undoOne(CommandSender sender, RuinRecord rec) {
        RuinStore store = plugin.store();
        World world = Bukkit.getWorld(rec.world);
        if (world == null) {
            return failed("The world '" + rec.world + "' of ruin #" + rec.id + " is not loaded.");
        }
        List<String> snapshot = store.readSnapshot(rec.id);
        if (snapshot == null) {
            return failed("The saved blocks for ruin #" + rec.id + " are missing, so it cannot be restored.");
        }
        busy = true;
        CompletableFuture<Result> done = new CompletableFuture<>();
        List<int[]> chunks = chunkRange(rec.min[0], rec.min[2], rec.max[0], rec.max[2]);
        loadChunks(world, chunks).whenComplete((v, error) -> Bukkit.getScheduler().runTask(plugin, () -> {
            if (error != null) {
                releaseTickets(world, chunks);
                busy = false;
                done.complete(Result.fail("Could not load the chunks: " + error.getMessage()));
                return;
            }
            sender.sendMessage("Restoring ruin #" + rec.id + " (" + snapshot.size() + " blocks)...");
            int perTick = plugin.blocksPerTick();
            new BukkitRunnable() {
                int next;
                int ticks;
                double maxMs;

                @Override
                public void run() {
                    long t0 = System.nanoTime();
                    try {
                        int n = 0;
                        while (next < snapshot.size() && n < perTick) {
                            String[] f = snapshot.get(next).split(" ", 4);
                            BlockData data = Bukkit.createBlockData(f[3]);
                            world.getBlockAt(Integer.parseInt(f[0]), Integer.parseInt(f[1]), Integer.parseInt(f[2]))
                                    .setBlockData(data, false);
                            next++;
                            n++;
                        }
                    } catch (Throwable t) {
                        cancel();
                        releaseTickets(world, chunks);
                        busy = false;
                        plugin.getLogger().log(Level.SEVERE, "Restoring ruin #" + rec.id + " failed", t);
                        done.complete(Result.fail("Restoring failed part way: " + t + ". Run /ruin undo again."));
                        return;
                    }
                    ticks++;
                    maxMs = Math.max(maxMs, (System.nanoTime() - t0) / 1e6);
                    if (next >= snapshot.size()) {
                        cancel();
                        RuinStore.Legendary l = store.legendary(rec.town);
                        if (RuinStore.PLACED.equals(l.state) && l.ruin == rec.id) {
                            // the legendary was never found, so it goes back to waiting for the next ruin of this town
                            l.state = RuinStore.NOT_PLACED;
                            l.ruin = 0;
                        }
                        store.remove(rec.id);
                        releaseTickets(world, chunks);
                        busy = false;
                        done.complete(new Result(true, "Restored the ground under ruin #" + rec.id + " (" + rec.town + ").",
                                rec.id, snapshot.size(), 0, ticks, maxMs));
                    }
                }
            }.runTaskTimer(plugin, 1L, 1L);
        }));
        return done;
    }

    // ------------------------------------------------------------------ helpers

    private CompletableFuture<Result> failed(String message) {
        return CompletableFuture.completedFuture(Result.fail(message));
    }

    private static List<int[]> chunkRange(int minX, int minZ, int maxX, int maxZ) {
        List<int[]> out = new ArrayList<>();
        for (int x = Math.floorDiv(minX, 16); x <= Math.floorDiv(maxX, 16); x++) {
            for (int z = Math.floorDiv(minZ, 16); z <= Math.floorDiv(maxZ, 16); z++) {
                out.add(new int[] {x, z});
            }
        }
        return out;
    }

    private CompletableFuture<Void> loadChunks(World world, List<int[]> chunks) {
        List<CompletableFuture<?>> loads = new ArrayList<>();
        for (int[] c : chunks) {
            world.addPluginChunkTicket(c[0], c[1], plugin);
            loads.add(world.getChunkAtAsync(c[0], c[1]));
        }
        return CompletableFuture.allOf(loads.toArray(new CompletableFuture<?>[0]));
    }

    private void releaseTickets(World world, List<int[]> chunks) {
        for (int[] c : chunks) {
            world.removePluginChunkTicket(c[0], c[1], plugin);
        }
    }

    /**
     * The ground level at the middle of the ruin: the median of 25 columns around it (a 13x13 square, every third
     * block), so a hole someone dug, a tree or a boulder in the one middle column does not change how deep the ruin goes.
     */
    private int middleGround(World world, int cx, int cz) {
        List<Integer> heights = new ArrayList<>();
        for (int dx = -6; dx <= 6; dx += 3) {
            for (int dz = -6; dz <= 6; dz += 3) {
                heights.add(surfaceAt(world, cx + dx, cz + dz));
            }
        }
        java.util.Collections.sort(heights);
        return heights.get(heights.size() / 2);
    }

    /** The ground level of a column: the top solid block that is not a tree. The ruin is buried below this at its middle. */
    private int surfaceAt(World world, int x, int z) {
        int y = world.getHighestBlockYAt(x, z, HeightMap.OCEAN_FLOOR);
        while (y > world.getMinHeight()) {
            Material m = world.getBlockAt(x, y, z).getType();
            if (Tag.LEAVES.isTagged(m) || Tag.LOGS.isTagged(m) || !m.isSolid()) {
                y--;
            } else {
                break;
            }
        }
        return y;
    }
}
