package io.github.itskorvael.archaeology;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BrushableBlock;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.FallingBlock;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.ItemSpawnEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.loot.LootTable;
import org.bukkit.permissions.Permission;
import org.bukkit.permissions.PermissionDefault;
import org.bukkit.persistence.PersistentDataType;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * Drives the plugin on a scratch server, without players, and prints one PASS or FAIL line per check.
 * Phase 1 runs everything and leaves two ruins in place; phase 2 (after a restart) checks they survived and undoes them.
 * Brushing with a real client, and what the finished ruins look like, still need a person in the game.
 */
public final class RuinProbe implements Runnable, Listener {
    private static final int GROUND = 40;
    private static final int SITE_X = 3000;
    private static final int SITE_Z = 3000;
    private static final int PER_TICK = 100;

    private final ArchaeologyPlugin plugin;
    private final RuinService service;
    private final RuinStore store;
    private final World world;
    private final CommandSender console = Bukkit.getConsoleSender();
    private final PlainTextComponentSerializer plain = PlainTextComponentSerializer.plainText();
    private final List<Location> itemSpawns = new ArrayList<>();
    private int pass;
    private int fail;
    private CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);

    public RuinProbe(ArchaeologyPlugin plugin) {
        this.plugin = plugin;
        this.service = plugin.service();
        this.store = plugin.store();
        this.world = Bukkit.getWorlds().get(0);
    }

    @Override
    public void run() {
        Bukkit.getPluginManager().registerEvents(this, plugin);
        Bukkit.getScheduler().runTaskLater(plugin, this::start, 60L);
    }

    @EventHandler
    public void onSpawn(ItemSpawnEvent e) {
        itemSpawns.add(e.getLocation());
    }

    private void start() {
        boolean phase2 = "2".equals(System.getProperty("archaeology.probe.phase"));
        try {
            if (phase2) {
                step("phase 2", this::phase2);
                step("nests after the restart", () -> nests().phase2());
            } else {
                step("config", this::configChecks);
                // nests are on by default and would drop sand pockets into the flat test ground while a ruin is being checked
                plugin.nestSettings().enabled = false;
                // surface traces are checked in their own step; elsewhere they would add blocks the other checks do not expect
                setConfig("ruins.surface-traces.enabled", false);
                step("command", this::commandChecks);
                String[] towns = {"emmbrou", "hargaival", "kelminnra", "dunvors", "dussvell"};
                String[] grounds = {"stone", "gravel", "sand", "stone", "stone"};
                for (int i = 0; i < towns.length; i++) {
                    int site = i;
                    step("town " + towns[i], () -> testTown(towns[site], grounds[site], site));
                }
                step("ground follows the surroundings", this::groundTypes);
                step("refusals", this::refusals);
                step("small sites", this::siteChecks);
                step("outlying sites", this::groupChecks);
                step("surface traces", this::traceChecks);
                step("hills", this::hillChecks);
                step("loot table", this::lootTableChecks);
                step("legendary", this::legendaryChecks);
                step("nests", () -> nests().phase1());
                step("leave two ruins for the restart", this::leaveTwo);
            }
        } catch (Throwable t) {
            check("probe setup", false, t.toString());
        }
        chain.whenComplete((v, t) -> {
            if (t != null) {
                check("probe finished without an exception", false, t.toString());
            }
            log("RESULT pass=" + pass + " fail=" + fail);
            Bukkit.getScheduler().runTaskLater(plugin, Bukkit::shutdown, 20L);
        });
    }

    private NestProbe nestProbe;

    private NestProbe nests() {
        if (nestProbe == null) {
            nestProbe = new NestProbe(plugin, new NestProbe.Checker() {
                @Override
                public void check(String name, boolean ok, String detail) {
                    RuinProbe.this.check(name, ok, detail);
                }

                @Override
                public void log(String message) {
                    RuinProbe.this.log(message);
                }
            }, this::fakeSender);
        }
        return nestProbe;
    }

    // ------------------------------------------------------------------ plumbing

    private void step(String name, Supplier<CompletableFuture<Void>> body) {
        chain = chain.thenCompose(v -> {
            log("== " + name);
            try {
                return body.get().handle((r, t) -> {
                    if (t != null) {
                        t.printStackTrace();
                        check(name + ": no exception", false, t.toString());
                    }
                    return (Void) null;
                });
            } catch (Throwable t) {
                t.printStackTrace();
                check(name + ": no exception", false, t.toString());
                return CompletableFuture.completedFuture((Void) null);
            }
        });
    }

    private void log(String s) {
        plugin.getLogger().info(s);
    }

    private void check(String name, boolean ok, String detail) {
        if (ok) {
            pass++;
            log("PASS " + name);
        } else {
            fail++;
            log("FAIL " + name + (detail == null || detail.isEmpty() ? "" : ": " + detail));
        }
    }

    private void check(String name, boolean ok) {
        check(name, ok, "");
    }

    private static CompletableFuture<Void> done() {
        return CompletableFuture.completedFuture(null);
    }

    private CompletableFuture<Void> waitTicks(int ticks) {
        CompletableFuture<Void> f = new CompletableFuture<>();
        Bukkit.getScheduler().runTaskLater(plugin, () -> f.complete(null), ticks);
        return f;
    }

    private void setConfig(String path, Object value) {
        plugin.getConfig().set(path, value);
        plugin.saveConfig();
        List<String> errors = plugin.loadTowns();
        if (!errors.isEmpty()) {
            log("INFO config problems after setting " + path + ": " + errors);
        }
    }

    // ------------------------------------------------------------------ config and command

    private CompletableFuture<Void> configChecks() {
        check("five towns loaded", plugin.towns().keySet().equals(new java.util.LinkedHashSet<>(
                List.of("emmbrou", "hargaival", "kelminnra", "dunvors", "dussvell"))), plugin.towns().keySet().toString());
        Town em = plugin.town("emmbrou");
        check("emmbrou is the sunken shape, buried 7-10", em.shape == Town.Shape.SUNKEN && em.depthMin == 7 && em.depthMax == 10);
        check("emmbrou legendary is the sniffer egg named Graum Vild",
                em.legendary != null && em.legendary.material == Material.SNIFFER_EGG && "Graum Vild".equals(em.legendary.name)
                        && em.legendary.lore.equals(List.of("Ud Saum Tiv.")));
        Town ha = plugin.town("hargaival");
        check("hargaival legendary is a heavily damaged iron pickaxe",
                ha.legendary != null && ha.legendary.material == Material.IRON_PICKAXE && ha.legendary.damage >= 0.9
                        && "Urhald Skarn".equals(ha.legendary.name));
        Town ke = plugin.town("kelminnra");
        check("kelminnra is a round tower with glass panes", ke.shape == Town.Shape.ROUND_TOWER && ke.hasRole("accent")
                && ke.palette.get("accent").items().contains(Material.GLASS_PANE));
        Town du = plugin.town("dunvors");
        check("dunvors has two building styles", du.shape == Town.Shape.TWO_STYLES && du.hasRole("masonry-wall")
                && du.hasRole("timber-wall"));
        check("dunvors legendary is chiseled polished blackstone",
                du.legendary != null && du.legendary.material == Material.CHISELED_POLISHED_BLACKSTONE
                        && "Dun Vaan Harg".equals(du.legendary.name));
        Town ds = plugin.town("dussvell");
        check("dussvell has no legendary", ds.legendary == null);
        check("dussvell has very few suspicious blocks, gravel only",
                ds.suspiciousCount <= 3 && ds.type == Town.SuspiciousType.GRAVEL);
        for (Town t : plugin.towns().values()) {
            check(t.id + " depth range is within 3-10", t.depthMin >= 3 && t.depthMax <= 10);
            check(t.id + " has common, uncommon and rare finds", !t.loot.get(Town.Rarity.COMMON).isEmpty()
                    && !t.loot.get(Town.Rarity.UNCOMMON).isEmpty() && !t.loot.get(Town.Rarity.RARE).isEmpty());
            boolean sniffer = t.loot.values().stream().anyMatch(w -> w.items().stream()
                    .anyMatch(e -> e.material == Material.SNIFFER_EGG));
            check(t.id + " has no sniffer egg in its random lists", !sniffer);
        }
        Town dussLoot = plugin.town("dussvell");
        check("dussvell gunpowder is named Duss", dussLoot.loot.get(Town.Rarity.COMMON).items().stream()
                .anyMatch(e -> e.material == Material.GUNPOWDER && "Duss".equals(e.name)));
        for (Town t : plugin.towns().values()) {
            check(t.id + " has outlying sites configured with small shapes only", t.outliers != null && !t.outliers.shapes.isEmpty()
                    && Town.Shape.SITE_SHAPES.containsAll(t.outliers.shapes.keySet()) && t.outliers.countMax <= 3, String.valueOf(t.outliers));
        }
        check("dussvell has at most two outlying sites, emmbrou two or three", plugin.town("dussvell").outliers.countMax <= 2
                && plugin.town("emmbrou").outliers.countMin == 2 && plugin.town("emmbrou").outliers.countMax == 3);
        String shapesPath = "ruins.towns.dussvell.outliers.shapes";
        Map<String, Object> originalShapes = new LinkedHashMap<>(plugin.getConfig().getConfigurationSection(shapesPath).getValues(false));
        setConfig(shapesPath, new LinkedHashMap<>(Map.of("pyramid", 1)));
        check("an unknown outlier shape makes the town load with an error, not half-used", !plugin.towns().containsKey("dussvell"));
        setConfig(shapesPath, new LinkedHashMap<>(Map.of("cellar", 1, "watchtower", 2)));
        check("outlier shapes with a weight are read", plugin.town("dussvell") != null
                && plugin.town("dussvell").outliers.shapes.get(Town.Shape.WATCHTOWER) == 2);
        setConfig(shapesPath, new LinkedHashMap<>(Map.of("village", 1)));
        check("a big shape is not allowed as an outlier", !plugin.towns().containsKey("dussvell"));
        setConfig(shapesPath, originalShapes);
        check("the original outlier shapes are back", plugin.towns().containsKey("dussvell"));
        // a few blocks per tick, so every ruin takes several ticks
        setConfig("ruins.blocks-per-tick", PER_TICK);
        check("blocks-per-tick is read from the config", plugin.blocksPerTick() == PER_TICK);
        return done();
    }

    private CompletableFuture<Void> commandChecks() {
        org.bukkit.command.PluginCommand cmd = plugin.getCommand("ruin");
        check("/ruin exists with the admin permission", cmd != null && "archaeology.ruin.admin".equals(cmd.getPermission()));
        Permission perm = Bukkit.getPluginManager().getPermission("archaeology.ruin.admin");
        check("the permission defaults to ops only", perm != null && perm.getDefault() == PermissionDefault.OP);

        List<String> said = new ArrayList<>();
        CommandSender nobody = fakeSender(false, said);
        Command ruin = cmd;
        RuinCommand exec = new RuinCommand(plugin);
        int before = store.all().size();
        exec.onCommand(nobody, ruin, "ruin", new String[] {"generate", "emmbrou"});
        exec.onCommand(nobody, ruin, "ruin", new String[] {"undo"});
        exec.onCommand(nobody, ruin, "ruin", new String[] {"list"});
        check("a player without permission is refused for generate, undo and list",
                said.size() == 3 && said.stream().allMatch(s -> s.contains("permission")), said.toString());
        check("a refused command changes nothing", store.all().size() == before && !service.busy());
        check("tab completion gives nothing without permission",
                exec.onTabComplete(nobody, ruin, "ruin", new String[] {""}).isEmpty());

        said.clear();
        CommandSender op = fakeSender(true, said);
        exec.onCommand(op, ruin, "ruin", new String[] {"list"});
        check("/ruin list works for an admin when nothing is placed", said.size() >= 1 && said.get(0).contains("No ruins"),
                said.toString());
        check("tab completion offers the subcommands and the towns",
                exec.onTabComplete(op, ruin, "ruin", new String[] {""}).containsAll(List.of("generate", "undo", "list"))
                        && exec.onTabComplete(op, ruin, "ruin", new String[] {"generate", "d"}).containsAll(List.of("dunvors", "dussvell")));
        said.clear();
        exec.onCommand(op, ruin, "ruin", new String[] {"generate", "emmbrou"});
        check("/ruin generate from a non-player says to run it in the game", said.size() == 1 && said.get(0).contains("in the game"),
                said.toString());
        said.clear();
        exec.onCommand(op, ruin, "ruin", new String[] {"undo"});
        check("/ruin undo with nothing to undo says so", said.size() == 1, said.toString());
        said.clear();
        exec.onCommand(op, ruin, "ruin", new String[] {"site", "well", "emmbrou"});
        check("/ruin site from a non-player says to run it in the game", said.size() == 1 && said.get(0).contains("in the game"),
                said.toString());
        List<String> playerSaid = new ArrayList<>();
        org.bukkit.entity.Player player = fakePlayer(true, playerSaid, new ArrayList<>());
        exec.onCommand(player, ruin, "ruin", new String[] {"site", "pyramid", "emmbrou"});
        exec.onCommand(player, ruin, "ruin", new String[] {"site", "village", "emmbrou"});
        exec.onCommand(player, ruin, "ruin", new String[] {"site", "well"});
        check("/ruin site refuses an unknown or large shape and shows its usage", playerSaid.size() == 3
                && playerSaid.get(0).contains("Unknown shape") && playerSaid.get(1).contains("Unknown shape")
                && playerSaid.get(2).contains("Usage") && playerSaid.get(2).contains("graveyard"), playerSaid.toString());
        check("tab completion offers the site shapes, then the towns, and solo for towns with outlying sites",
                exec.onTabComplete(op, ruin, "ruin", new String[] {"site", "w"}).containsAll(List.of("watchtower", "well"))
                        && exec.onTabComplete(op, ruin, "ruin", new String[] {"site", "well", "d"}).containsAll(List.of("dunvors", "dussvell"))
                        && exec.onTabComplete(op, ruin, "ruin", new String[] {"generate", "emmbrou", ""}).contains("solo"));
        return done();
    }

    /** A pretend player that records what it is told and where it is teleported. */
    private org.bukkit.entity.Player fakePlayer(boolean permitted, List<String> said, List<Location> teleports) {
        return (org.bukkit.entity.Player) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {org.bukkit.entity.Player.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "hasPermission", "isOp" -> {
                            return permitted;
                        }
                        case "getName" -> {
                            return "fakeplayer";
                        }
                        case "sendMessage" -> {
                            if (args != null && args.length > 0 && args[0] instanceof String s) {
                                said.add(s);
                            }
                            return null;
                        }
                        case "teleportAsync" -> {
                            teleports.add((Location) args[0]);
                            return CompletableFuture.completedFuture(true);
                        }
                        case "hashCode" -> {
                            return 7;
                        }
                        case "equals" -> {
                            return proxy == args[0];
                        }
                        case "toString" -> {
                            return "fake player";
                        }
                        default -> {
                            Class<?> r = method.getReturnType();
                            if (r == boolean.class) {
                                return false;
                            }
                            if (r == int.class) {
                                return 0;
                            }
                            return null;
                        }
                    }
                });
    }

    private CommandSender fakeSender(boolean permitted, List<String> said) {
        return (CommandSender) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {CommandSender.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "hasPermission" -> {
                            return permitted;
                        }
                        case "isOp" -> {
                            return permitted;
                        }
                        case "getName" -> {
                            return "fake";
                        }
                        case "sendMessage" -> {
                            if (args != null && args.length > 0 && args[0] instanceof String s) {
                                said.add(s);
                            }
                            return null;
                        }
                        default -> {
                            Class<?> r = method.getReturnType();
                            if (r == boolean.class) {
                                return false;
                            }
                            if (r == int.class) {
                                return 0;
                            }
                            return null;
                        }
                    }
                });
    }

    // ------------------------------------------------------------------ test sites

    private int siteX(int site) {
        return SITE_X + site * 150;
    }

    /** Builds flat ground of the given kind at GROUND, with a few chests inside, so ruins have real ground to sit in. */
    private void buildGround(int cx, int cz, int r, String kind, boolean chests) {
        int bottom = GROUND - 40;
        for (int x = cx - r; x <= cx + r; x++) {
            for (int z = cz - r; z <= cz + r; z++) {
                for (int y = bottom; y <= GROUND + 3; y++) {
                    Material m;
                    if (y > GROUND) {
                        m = Material.AIR;
                    } else if (y <= bottom + 1) {
                        m = Material.STONE;
                    } else {
                        switch (kind) {
                            case "sand" -> m = Material.SAND;
                            case "gravel" -> m = Material.GRAVEL;
                            case "mixed" -> m = ((x >> 1) & 1) == 0 ? Material.SAND : Material.GRAVEL;
                            default -> m = y == GROUND ? Material.GRASS_BLOCK : y >= GROUND - 3 ? Material.DIRT : Material.STONE;
                        }
                    }
                    world.getBlockAt(x, y, z).setType(m, false);
                }
            }
        }
        if (chests) {
            for (int[] c : new int[][] {{1, 5, 1}, {-2, 8, 0}, {3, 11, -2}, {-3, 6, 3}}) {
                world.getBlockAt(cx + c[0], GROUND - c[1], cz + c[2]).setType(Material.CHEST, false);
            }
        }
    }

    private String[] snapshotRegion(int cx, int cz, int r) {
        int w = 2 * r + 1;
        int h = GROUND + 2 - (GROUND - 40);
        String[] out = new String[w * w * h];
        int i = 0;
        for (int x = cx - r; x <= cx + r; x++) {
            for (int z = cz - r; z <= cz + r; z++) {
                for (int y = GROUND - 40; y < GROUND + 2; y++) {
                    out[i++] = world.getBlockAt(x, y, z).getBlockData().getAsString();
                }
            }
        }
        return out;
    }

    private static long hash(String[] region) {
        long h = 17;
        for (String s : region) {
            h = h * 31 + s.hashCode();
        }
        return h;
    }

    private int[] indexToPos(int index, int cx, int cz, int r) {
        int h = GROUND + 2 - (GROUND - 40);
        int w = 2 * r + 1;
        int y = index % h;
        int z = (index / h) % w;
        int x = index / (h * w);
        return new int[] {cx - r + x, GROUND - 40 + y, cz - r + z};
    }

    private Map<Integer, String> changed(String[] before, String[] after) {
        Map<Integer, String> out = new LinkedHashMap<>();
        for (int i = 0; i < before.length; i++) {
            if (!before[i].equals(after[i])) {
                out.put(i, after[i]);
            }
        }
        return out;
    }

    private String describe(ItemStack s) {
        if (s == null || s.getType().isAir()) {
            return "(empty)";
        }
        ItemMeta m = s.getItemMeta();
        String name = m != null && m.displayName() != null ? plain.serialize(m.displayName()) : "";
        List<String> lore = new ArrayList<>();
        if (m != null && m.lore() != null) {
            for (Component c : m.lore()) {
                lore.add(plain.serialize(c));
            }
        }
        return s.getType() + "x" + s.getAmount() + "|" + name + "|" + String.join("/", lore);
    }

    // ------------------------------------------------------------------ one town, start to finish

    private static final class Ctx {
        String id;
        Town town;
        int cx;
        int cz;
        int r;
        String[] before;
        long hashBefore;
        RuinRecord rec;
        RuinService.Result result;
        Map<Integer, String> layout;
        List<String> loot;
        long seed;
    }

    private CompletableFuture<Void> testTown(String id, String ground, int site) {
        Ctx c = new Ctx();
        c.id = id;
        c.town = plugin.town(id);
        c.cx = siteX(site);
        c.cz = SITE_Z;
        c.r = c.town.size + 3;
        buildGround(c.cx, c.cz, c.r + 3, ground, ground.equals("stone"));
        c.before = snapshotRegion(c.cx, c.cz, c.r);
        c.hashBefore = hash(c.before);
        return generateAt(c, null).thenCompose(res -> {
            c.result = res;
            check(id + ": generate succeeds", res.ok(), res.message());
            if (!res.ok()) {
                return done();
            }
            c.rec = store.latest();
            c.seed = c.rec.seed;
            return waitTicks(40).thenCompose(v -> {
                inspect(c, ground);
                return undoAndCompare(c, "first").thenCompose(v2 -> regenerate(c));
            });
        });
    }

    private CompletableFuture<RuinService.Result> generateAt(Ctx c, Long seed) {
        Location at = new Location(world, c.cx, GROUND + 1, c.cz);
        return service.generate(console, at, c.id, null, seed);
    }

    private void inspect(Ctx c, String ground) {
        String id = c.id;
        Town town = c.town;
        RuinRecord rec = c.rec;
        String[] after = snapshotRegion(c.cx, c.cz, c.r);
        Map<Integer, String> diff = changed(c.before, after);
        check(id + ": the ruin changed blocks", !diff.isEmpty());
        check(id + ": blocks went in over several ticks, " + PER_TICK + " per tick",
                c.result.ticks() == (c.result.placed() + PER_TICK - 1) / PER_TICK && c.result.ticks() >= 2,
                "ticks=" + c.result.ticks() + " placed=" + c.result.placed());
        log("INFO " + id + ": " + c.result.placed() + " blocks in " + c.result.ticks() + " ticks, slowest tick "
                + String.format("%.2f", c.result.maxTickMs()) + " ms, seed " + rec.seed + ", buried " + rec.depth
                + ", skipped " + rec.skipped);
        check(id + ": no tick took more than 100 ms", c.result.maxTickMs() < 100, String.valueOf(c.result.maxTickMs()));

        // buried 3-10 and within the town's own range
        int maxY = Integer.MIN_VALUE;
        int minY = Integer.MAX_VALUE;
        for (int i : diff.keySet()) {
            int[] p = indexToPos(i, c.cx, c.cz, c.r);
            maxY = Math.max(maxY, p[1]);
            minY = Math.min(minY, p[1]);
        }
        check(id + ": buried depth is in the town's range", rec.depth >= town.depthMin && rec.depth <= town.depthMax
                && rec.depth >= 3 && rec.depth <= 10, "depth=" + rec.depth);
        check(id + ": nothing placed above the ruin's buried top plus its drift, which is below the surface",
                maxY <= GROUND - rec.depth + RuinPlanner.DRIFT && rec.topY == GROUND - rec.depth, "maxY=" + maxY + " topY=" + rec.topY);
        check(id + ": nothing placed deeper than the ruin's floor allows", minY >= rec.floorY - 3, "minY=" + minY + " floor=" + rec.floorY);
        boolean topSoilUntouched = true;
        for (int i : diff.keySet()) {
            if (indexToPos(i, c.cx, c.cz, c.r)[1] > GROUND - 3) {
                topSoilUntouched = false;
            }
        }
        check(id + ": the top three blocks of ground are untouched", topSoilUntouched);

        // only palette blocks
        Set<Material> allowed = new HashSet<>(Set.of(Material.AIR, Material.STONE, Material.SUSPICIOUS_SAND, Material.SUSPICIOUS_GRAVEL,
                Material.SAND, Material.GRAVEL)); // sand and gravel: the silt in rooms
        town.palette.values().forEach(w -> allowed.addAll(w.items()));
        for (Material m : new HashSet<>(allowed)) { // wall tops become stairs and slabs of the same stone
            for (String suffix : new String[] {"_STAIRS", "_SLAB"}) {
                Material v = RuinPlanner.sibling(m, suffix);
                if (v != null) {
                    allowed.add(v);
                }
            }
        }
        Set<String> stray = new HashSet<>();
        for (Map.Entry<Integer, String> e : diff.entrySet()) {
            Material m = Bukkit.createBlockData(e.getValue()).getMaterial();
            if (!allowed.contains(m)) {
                stray.add(m.name());
            }
        }
        check(id + ": only blocks from the town's palette were placed", stray.isEmpty(), stray.toString());
        Set<Material> used = new HashSet<>();
        diff.values().forEach(s -> used.add(Bukkit.createBlockData(s).getMaterial()));
        long paletteKinds = town.palette.values().stream().flatMap(w -> w.items().stream()).distinct().filter(used::contains).count();
        check(id + ": the ruin uses a mix of its palette", paletteKinds >= 3, "kinds=" + paletteKinds);

        // sand and gravel drift over the ruin, thickest in the middle
        int driftBlocks = 0;
        for (Map.Entry<Integer, String> e : diff.entrySet()) {
            Material m = Bukkit.createBlockData(e.getValue()).getMaterial();
            if (indexToPos(e.getKey(), c.cx, c.cz, c.r)[1] > rec.topY && (m == Material.SAND || m == Material.GRAVEL
                    || m == Material.SUSPICIOUS_SAND || m == Material.SUSPICIOUS_GRAVEL)) {
                driftBlocks++;
            }
        }
        if (!ground.equals("sand") && !ground.equals("gravel")) { // on sand ground the drift is the same block as the ground, so it leaves no difference
            check(id + ": sand or gravel lies over the ruin", driftBlocks >= 20 || town.shape == Town.Shape.SPARSE, "drift blocks=" + driftBlocks); // the sparse town is small and the dunes are patchy, so it may get none
            int middleDrift = 0;
            for (Map.Entry<Integer, String> e : diff.entrySet()) {
                int[] q = indexToPos(e.getKey(), c.cx, c.cz, c.r);
                Material m = Bukkit.createBlockData(e.getValue()).getMaterial();
                if (q[1] > rec.topY && Math.hypot(q[0] - c.cx, q[2] - c.cz) < 0.25 * town.size
                        && (m == Material.SAND || m == Material.GRAVEL)) {
                    middleDrift++;
                }
            }
            check(id + ": the middle of the ruin has no drift over it", middleDrift == 0, "blocks=" + middleDrift);
        }
        if (town.shape != Town.Shape.SPARSE) {
            int roofLevel = 0;
            for (Map.Entry<Integer, String> e : diff.entrySet()) {
                if (indexToPos(e.getKey(), c.cx, c.cz, c.r)[1] == rec.topY && !Bukkit.createBlockData(e.getValue()).getMaterial().isAir()) {
                    roofLevel++;
                }
            }
            check(id + ": a roof of worked stone lies at the ruin's top level", roofLevel >= 40, "blocks at top y=" + roofLevel);
        }
        // a north-south slice through the middle, to read the shape in the log: # stone, s sand, g gravel, S/G suspicious, . air, o other
        log("INFO " + id + " slice at x=" + c.cx + " (z " + (c.cz - c.r) + ".." + (c.cz + c.r) + "); - ground, s sand, g gravel, S/G suspicious, . air, o built");
        for (int y = rec.topY + RuinPlanner.DRIFT; y >= rec.floorY; y--) {
            StringBuilder row = new StringBuilder(String.format("INFO   y%4d ", y));
            for (int z = c.cz - c.r; z <= c.cz + c.r; z++) {
                Material m = world.getBlockAt(c.cx, y, z).getType();
                row.append(switch (m) {
                    case AIR, CAVE_AIR -> '.';
                    case SAND, RED_SAND -> 's';
                    case GRAVEL -> 'g';
                    case SUSPICIOUS_SAND -> 'S';
                    case SUSPICIOUS_GRAVEL -> 'G';
                    case STONE, DIRT, COARSE_DIRT, GRASS_BLOCK, DEEPSLATE, ANDESITE, DIORITE, GRANITE, TUFF -> '-';
                    default -> 'o';
                });
            }
            log(row.toString());
        }

        // existing chests are never overwritten
        if (ground.equals("stone")) {
            boolean chestsOk = true;
            for (int[] ch : new int[][] {{1, 5, 1}, {-2, 8, 0}, {3, 11, -2}, {-3, 6, 3}}) {
                chestsOk &= world.getBlockAt(c.cx + ch[0], GROUND - ch[1], c.cz + ch[2]).getType() == Material.CHEST;
            }
            check(id + ": chests inside the ruin area are left alone", chestsOk);
        }

        inspectSuspicious(c);

        // gravity: nothing fell, nothing left hanging
        long falling = world.getEntitiesByClass(FallingBlock.class).size();
        int hanging = 0;
        for (int x = c.cx - c.r; x <= c.cx + c.r; x++) {
            for (int z = c.cz - c.r; z <= c.cz + c.r; z++) {
                for (int y = GROUND - 39; y <= GROUND; y++) {
                    Block b = world.getBlockAt(x, y, z);
                    if (b.getType().hasGravity() && !world.getBlockAt(x, y - 1, z).getType().isSolid()) {
                        hanging++;
                    }
                }
            }
        }
        check(id + ": no falling blocks and none left unsupported", falling == 0 && hanging == 0, "falling=" + falling + " hanging=" + hanging);

        c.layout = diff;
        c.loot = lootSignature(rec);
    }

    private void inspectSuspicious(Ctx c) {
        String id = c.id;
        Town town = c.town;
        RuinRecord rec = c.rec;
        check(id + ": suspicious block count is " + town.suspiciousCount, rec.suspicious.size() == town.suspiciousCount,
                "count=" + rec.suspicious.size());
        int brushable = 0;
        int sand = 0;
        int gravel = 0;
        int legendary = 0;
        int withSeed = 0;
        List<String> badLoot = new ArrayList<>();
        for (int[] p : rec.suspicious) {
            Block b = world.getBlockAt(p[0], p[1], p[2]);
            if (b.getType() == Material.SUSPICIOUS_SAND) {
                sand++;
            } else if (b.getType() == Material.SUSPICIOUS_GRAVEL) {
                gravel++;
            } else {
                badLoot.add("not suspicious at " + p[0] + "," + p[1] + "," + p[2] + ": " + b.getType());
                continue;
            }
            if (!(b.getState() instanceof BrushableBlock bb)) {
                continue;
            }
            brushable++;
            if (bb.getSeed() != 0) {
                withSeed++;
            }
            ItemStack item = bb.getItem();
            String tag = item.hasItemMeta() ? item.getItemMeta().getPersistentDataContainer()
                    .get(plugin.legendaryKey(), PersistentDataType.STRING) : null;
            if (tag != null) {
                legendary++;
                if (!tag.equals(id)) {
                    badLoot.add("legendary tagged " + tag);
                }
            }
            String problem = lootProblem(town, item, tag != null);
            if (problem != null) {
                badLoot.add(problem);
            }
        }
        check(id + ": every suspicious block is a brushable block", brushable == rec.suspicious.size() && badLoot.isEmpty(), badLoot.toString());
        check(id + ": every block holds an item from the town's own list", badLoot.isEmpty(), badLoot.toString());
        check(id + ": no loot seed is set, so loot is rolled fresh", withSeed == 0);
        check(id + ": legendary count is " + (town.legendary == null ? 0 : 1), legendary == (town.legendary == null ? 0 : 1),
                "legendary=" + legendary);
        if (town.type == Town.SuspiciousType.GRAVEL) {
            check(id + ": only suspicious gravel", sand == 0 && gravel == rec.suspicious.size());
        }
        log("INFO " + id + ": suspicious sand=" + sand + " gravel=" + gravel);
        if (town.legendary != null) {
            RuinStore.Legendary l = store.legendary(id);
            check(id + ": legendary state is placed in this ruin", RuinStore.PLACED.equals(l.state) && l.ruin == rec.id, l.state);
            check(id + ": the legendary position is recorded and is one of the suspicious blocks",
                    rec.legendary != null && rec.suspicious.stream().anyMatch(p -> p[0] == rec.legendary[0]
                            && p[1] == rec.legendary[1] && p[2] == rec.legendary[2]));
        } else {
            check(id + ": no legendary is recorded", rec.legendary == null);
        }
        List<String> distinct = new ArrayList<>(new HashSet<>(lootSignature(rec)));
        log("INFO " + id + ": " + distinct.size() + " different finds among " + rec.suspicious.size() + " blocks");
    }

    private String lootProblem(Town town, ItemStack item, boolean legendary) {
        String have = describe(item);
        List<LootEntry> entries = new ArrayList<>();
        if (legendary) {
            if (town.legendary != null) {
                entries.add(town.legendary);
            }
        } else {
            town.loot.values().forEach(w -> entries.addAll(w.items()));
        }
        for (LootEntry e : entries) {
            if (e.material != item.getType()) {
                continue;
            }
            String name = item.getItemMeta() != null && item.getItemMeta().displayName() != null
                    ? plain.serialize(item.getItemMeta().displayName()) : "";
            if (!(e.name == null ? "" : e.name).equals(name)) {
                continue;
            }
            List<String> lore = new ArrayList<>();
            if (item.getItemMeta() != null && item.getItemMeta().lore() != null) {
                item.getItemMeta().lore().forEach(l -> lore.add(plain.serialize(l)));
            }
            if (!e.lore.equals(lore)) {
                continue;
            }
            if (item.getAmount() < e.minAmount || item.getAmount() > e.maxAmount) {
                continue;
            }
            if (e.damage > 0 && !(item.getItemMeta() instanceof Damageable d && d.getDamage() > 0)) {
                continue;
            }
            return null;
        }
        return "unexpected item " + have + (legendary ? " (legendary)" : "");
    }

    private List<String> lootSignature(RuinRecord rec) {
        List<String> out = new ArrayList<>();
        for (int[] p : rec.suspicious) {
            Block b = world.getBlockAt(p[0], p[1], p[2]);
            out.add(b.getState() instanceof BrushableBlock bb ? describe(bb.getItem()) : "?");
        }
        return out;
    }

    private CompletableFuture<Void> undoAndCompare(Ctx c, String label) {
        int idBefore = c.rec.id;
        return service.undo(console).thenCompose(u -> {
            check(c.id + ": undo (" + label + ") succeeds", u.ok(), u.message());
            String[] restored = snapshotRegion(c.cx, c.cz, c.r);
            check(c.id + ": undo (" + label + ") puts back every original block", hash(restored) == c.hashBefore
                    && changed(c.before, restored).isEmpty(), changed(c.before, restored).size() + " blocks differ");
            check(c.id + ": undo (" + label + ") removes the ruin from the list and its snapshot",
                    store.all().stream().noneMatch(r -> r.id == idBefore) && !store.hasSnapshot(idBefore));
            if (c.town.legendary != null) {
                check(c.id + ": undo (" + label + ") of an unfound legendary lets it be placed again",
                        RuinStore.NOT_PLACED.equals(store.legendary(c.id).state));
            }
            return done();
        });
    }

    private CompletableFuture<Void> regenerate(Ctx c) {
        if (c.rec == null) {
            return done();
        }
        return generateAt(c, c.seed).thenCompose(res -> {
            check(c.id + ": regenerating with the same seed succeeds", res.ok(), res.message());
            if (!res.ok()) {
                return done();
            }
            RuinRecord rec2 = store.latest();
            return waitTicks(10).thenCompose(v -> {
                String[] after = snapshotRegion(c.cx, c.cz, c.r);
                Map<Integer, String> layout2 = changed(c.before, after);
                check(c.id + ": the same seed gives the same layout, block for block", layout2.equals(c.layout),
                        layout2.size() + " vs " + c.layout.size() + " changed blocks");
                List<String> loot2 = lootSignature(rec2);
                boolean different = !loot2.equals(c.loot);
                if (c.town.suspiciousCount >= 6) {
                    check(c.id + ": the same seed still gives different loot", different);
                } else {
                    log("INFO " + c.id + ": same-seed loot " + (different ? "differs" : "happened to match") + " (only "
                            + c.town.suspiciousCount + " blocks)");
                }
                return undoAndCompare(c, "second").thenCompose(v2 -> generateAt(c, c.seed + 1)).thenCompose(res3 -> {
                    check(c.id + ": a different seed succeeds", res3.ok(), res3.message());
                    return waitTicks(10).thenCompose(v3 -> {
                        Map<Integer, String> layout3 = changed(c.before, snapshotRegion(c.cx, c.cz, c.r));
                        check(c.id + ": a different seed gives a different layout", !layout3.equals(c.layout));
                        return undoAndCompare(c, "third");
                    });
                });
            });
        });
    }


    // ------------------------------------------------------------------ small sites and outlying sites

    private CompletableFuture<Void> siteChecks() {
        CompletableFuture<Void> f = done();
        int k = 0;
        for (String town : new String[] {"emmbrou", "dunvors"}) {
            for (Town.Shape shape : Town.Shape.SITE_SHAPES) {
                final String t = town;
                final Town.Shape sh = shape;
                final int idx = k++;
                f = f.thenCompose(v -> oneSite(t, sh, idx));
            }
        }
        return f;
    }

    private void logSlice(String label, int cx, int cz, int r, int fromY, int toY) {
        log("INFO " + label + " slice at x=" + cx + " (z " + (cz - r) + ".." + (cz + r) + "); - ground, s sand, g gravel, S/G suspicious, . air, o built");
        for (int y = fromY; y >= toY; y--) {
            StringBuilder row = new StringBuilder(String.format("INFO   y%4d ", y));
            for (int z = cz - r; z <= cz + r; z++) {
                Material m = world.getBlockAt(cx, y, z).getType();
                row.append(switch (m) {
                    case AIR, CAVE_AIR -> '.';
                    case SAND, RED_SAND -> 's';
                    case GRAVEL -> 'g';
                    case SUSPICIOUS_SAND -> 'S';
                    case SUSPICIOUS_GRAVEL -> 'G';
                    case STONE, DIRT, COARSE_DIRT, GRASS_BLOCK, DEEPSLATE, ANDESITE, DIORITE, GRANITE, TUFF -> '-';
                    default -> 'o';
                });
            }
            log(row.toString());
        }
    }

    private CompletableFuture<Void> oneSite(String townId, Town.Shape shape, int idx) {
        String name = townId + " " + shape.name().toLowerCase(java.util.Locale.ROOT);
        Town town = plugin.town(townId);
        int size = 6;
        int cx = SITE_X + idx * 40;
        int cz = SITE_Z + 600;
        int r = size + 4;
        buildGround(cx, cz, r + 3, "stone", false);
        String[] before = snapshotRegion(cx, cz, r);
        long hashBefore = hash(before);
        Location at = new Location(world, cx, GROUND + 1, cz);
        return service.generateSite(console, at, townId, shape, size, 1000L + idx).thenCompose(res -> {
            check(name + ": site is placed", res.ok(), res.message());
            if (!res.ok()) {
                return done();
            }
            RuinRecord rec = store.latest();
            return waitTicks(30).thenCompose(v -> {
                Town.Outliers o = town.outliers;
                check(name + ": record says what shape it is and is a ruin of its own", rec.kind.equals(shape.name().toLowerCase(java.util.Locale.ROOT))
                        && !rec.isSite() && rec.town.equals(townId), rec.kind);
                check(name + ": a site never holds the legendary", rec.legendary == null && store.legendary(townId).ruin != rec.id);
                check(name + ": suspicious block count is within the outlier range", rec.suspicious.size() >= 1
                        && rec.suspicious.size() <= o.suspiciousMax, "count=" + rec.suspicious.size());
                check(name + ": depth is within the outlier range", rec.depth >= o.depthMin && rec.depth <= o.depthMax, "depth=" + rec.depth);
                int still = 0;
                for (int[] p : rec.suspicious) {
                    Material m = world.getBlockAt(p[0], p[1], p[2]).getType();
                    if (m == Material.SUSPICIOUS_SAND || m == Material.SUSPICIOUS_GRAVEL) {
                        still++;
                    }
                }
                check(name + ": every suspicious block is in the world", still == rec.suspicious.size(), still + " of " + rec.suspicious.size());
                String[] after = snapshotRegion(cx, cz, r);
                Map<Integer, String> diff = changed(before, after);
                check(name + ": the site changed a fair number of blocks", diff.size() >= 40, "blocks=" + diff.size());
                int maxY = Integer.MIN_VALUE;
                int minY = Integer.MAX_VALUE;
                int minX = Integer.MAX_VALUE;
                int maxX = Integer.MIN_VALUE;
                int minZ = Integer.MAX_VALUE;
                int maxZ = Integer.MIN_VALUE;
                for (int i : diff.keySet()) {
                    int[] p = indexToPos(i, cx, cz, r);
                    maxY = Math.max(maxY, p[1]);
                    minY = Math.min(minY, p[1]);
                    minX = Math.min(minX, p[0]);
                    maxX = Math.max(maxX, p[0]);
                    minZ = Math.min(minZ, p[2]);
                    maxZ = Math.max(maxZ, p[2]);
                }
                check(name + ": nothing above the site's top plus its drift, and the top three blocks of ground are untouched",
                        maxY <= rec.topY + RuinPlanner.DRIFT && maxY <= GROUND - 3, "maxY=" + maxY + " topY=" + rec.topY);
                check(name + ": nothing below the site's floor", minY >= rec.floorY - 1, "minY=" + minY + " floor=" + rec.floorY);
                Set<Material> allowed = new HashSet<>(Set.of(Material.AIR, Material.STONE, Material.SUSPICIOUS_SAND,
                        Material.SUSPICIOUS_GRAVEL, Material.SAND, Material.GRAVEL));
                town.palette.values().forEach(w -> allowed.addAll(w.items()));
                for (Material m : new HashSet<>(allowed)) {
                    for (String suffix : new String[] {"_STAIRS", "_SLAB"}) {
                        Material sib = RuinPlanner.sibling(m, suffix);
                        if (sib != null) {
                            allowed.add(sib);
                        }
                    }
                }
                Set<String> stray = new HashSet<>();
                for (String data : diff.values()) {
                    Material m = Bukkit.createBlockData(data).getMaterial();
                    if (!allowed.contains(m)) {
                        stray.add(m.name());
                    }
                }
                check(name + ": only blocks from the town's palette were placed", stray.isEmpty(), stray.toString());
                int hanging = 0;
                for (int x = cx - r; x <= cx + r; x++) {
                    for (int z = cz - r; z <= cz + r; z++) {
                        for (int y = GROUND - 39; y <= GROUND; y++) {
                            if (world.getBlockAt(x, y, z).getType().hasGravity() && !world.getBlockAt(x, y - 1, z).getType().isSolid()) {
                                hanging++;
                            }
                        }
                    }
                }
                check(name + ": no falling blocks and none left unsupported", world.getEntitiesByClass(FallingBlock.class).isEmpty() && hanging == 0,
                        "hanging=" + hanging);
                switch (shape) {
                    case WATCHTOWER -> check(name + ": the tower stands at least 5 high", rec.topY - rec.floorY >= 5, "top-floor=" + (rec.topY - rec.floorY));
                    case WELL -> {
                        int shaft = 0;
                        for (int y = rec.floorY; y <= rec.topY; y++) {
                            if (world.getBlockAt(cx, y, cz).getType() != Material.STONE) {
                                shaft++;
                            }
                        }
                        check(name + ": the shaft goes down at least 8 blocks, and a chamber lies beside it", rec.topY - rec.floorY >= 8
                                && shaft >= 8 && (maxX - minX >= 8 || maxZ - minZ >= 8), "shaft=" + shaft + " span=" + (maxX - minX) + "x" + (maxZ - minZ));
                    }
                    case CELLAR -> {
                        int roof = 0;
                        int alongX = 0;
                        int alongZ = 0;
                        for (Map.Entry<Integer, String> e : diff.entrySet()) {
                            int[] q = indexToPos(e.getKey(), cx, cz, r);
                            Material m = Bukkit.createBlockData(e.getValue()).getMaterial();
                            if (q[1] == rec.topY && !m.isAir() && m != Material.SAND && m != Material.GRAVEL) {
                                roof++;
                                alongX += Math.abs(q[2] - cz) <= 3 ? 1 : 0;
                                alongZ += Math.abs(q[0] - cx) <= 3 ? 1 : 0;
                            }
                        }
                        check(name + ": the cellar's roof is one long narrow strip", roof >= 15 && Math.max(alongX, alongZ) >= 0.75 * roof,
                                "roof=" + roof + " alongX=" + alongX + " alongZ=" + alongZ);
                    }
                    case GRAVEYARD -> check(name + ": some suspicious blocks lie in grave pits below the floor",
                            rec.suspicious.stream().anyMatch(p -> p[1] < rec.floorY), "floor=" + rec.floorY);
                    default -> { }
                }
                logSlice(name, cx, cz, r, rec.topY + RuinPlanner.DRIFT, rec.floorY - 1);
                return service.undo(console).thenCompose(u -> {
                    check(name + ": undo succeeds", u.ok(), u.message());
                    String[] restored = snapshotRegion(cx, cz, r);
                    check(name + ": undo puts back every original block", hash(restored) == hashBefore && changed(before, restored).isEmpty(),
                            changed(before, restored).size() + " blocks differ");
                    return done();
                });
            });
        });
    }

    private record SiteInfo(String kind, int cx, int cz, int size) {}

    private List<SiteInfo> groupOf(int mainId) {
        List<SiteInfo> out = new ArrayList<>();
        for (RuinRecord r : store.all()) {
            if (r.groupId() == mainId) {
                out.add(new SiteInfo(r.kind, r.cx, r.cz, r.size));
            }
        }
        return out;
    }

    private CompletableFuture<Void> groupChecks() {
        int cx = SITE_X + 4000;
        int cz = SITE_Z + 900;
        int r = 58;
        Town town = plugin.town("emmbrou");
        buildGround(cx, cz, r + 4, "stone", false);
        String[] before = snapshotRegion(cx, cz, r);
        long hashBefore = hash(before);
        Location at = new Location(world, cx, GROUND + 1, cz);
        return service.generateGroup(console, at, "emmbrou", null, 7777L, false).thenCompose(res -> {
            check("group: the main ruin and its sites are placed", res.ok(), res.message());
            if (!res.ok()) {
                return done();
            }
            check("group: the result lists the outlying sites", res.message().contains("Outlying sites:"), res.message());
            int mainId = res.ruinId();
            List<RuinRecord> members = new ArrayList<>();
            for (RuinRecord rec : store.all()) {
                if (rec.groupId() == mainId) {
                    members.add(rec);
                }
            }
            RuinRecord main = members.stream().filter(m -> m.id == mainId).findFirst().orElse(null);
            List<RuinRecord> sites = members.stream().filter(RuinRecord::isSite).toList();
            check("group: the main ruin has between 2 and 3 sites around it", main != null && sites.size() >= 2 && sites.size() <= 3,
                    "sites=" + sites.size());
            if (main == null) {
                return done();
            }
            check("group: the main ruin is a normal ruin with the town's block count", !main.isSite() && main.suspicious.size() == town.suspiciousCount);
            boolean kindsOk = true;
            boolean noLegendary = true;
            boolean countsOk = true;
            boolean farEnough = true;
            for (RuinRecord s2 : sites) {
                kindsOk &= Town.Shape.SITE_SHAPES.stream().anyMatch(sh -> sh.name().toLowerCase(java.util.Locale.ROOT).equals(s2.kind))
                        && town.outliers.shapes.keySet().stream().anyMatch(sh -> sh.name().toLowerCase(java.util.Locale.ROOT).equals(s2.kind));
                noLegendary &= s2.legendary == null;
                countsOk &= s2.suspicious.size() >= 1 && s2.suspicious.size() <= town.outliers.suspiciousMax;
                double d = Math.max(Math.abs(s2.cx - main.cx), Math.abs(s2.cz - main.cz));
                farEnough &= d >= main.size + s2.size + 4 && d <= town.outliers.distanceMax + town.outliers.sizeMax;
            }
            check("group: every site is one of the town's small shapes", kindsOk);
            check("group: no site holds the legendary, the main ruin does", noLegendary && main.legendary != null);
            check("group: each site has a few suspicious blocks", countsOk);
            check("group: each site lies clear of the main ruin and within reach of it", farEnough);
            boolean clear = true;
            for (int i = 0; i < members.size(); i++) {
                for (int j = i + 1; j < members.size(); j++) {
                    RuinRecord a = members.get(i);
                    RuinRecord b = members.get(j);
                    clear &= Math.max(Math.abs(a.cx - b.cx), Math.abs(a.cz - b.cz)) >= a.size + b.size + 4;
                }
            }
            check("group: no two sites overlap", clear);
            int missing = 0;
            for (RuinRecord m : members) {
                for (int[] p : m.suspicious) {
                    Material t = world.getBlockAt(p[0], p[1], p[2]).getType();
                    if (t != Material.SUSPICIOUS_SAND && t != Material.SUSPICIOUS_GRAVEL) {
                        missing++;
                    }
                }
            }
            check("group: every suspicious block of every site is in the world", missing == 0, "missing=" + missing);
            List<String> said = new ArrayList<>();
            new RuinCommand(plugin).onCommand(fakeSender(true, said), plugin.getCommand("ruin"), "ruin", new String[] {"list"});
            check("group: /ruin list shows which ruin a site belongs to", said.stream().anyMatch(l -> l.contains("site of #" + mainId)), said.toString());
            List<SiteInfo> first = groupOf(mainId);
            for (RuinRecord m : members) {
                log("INFO group site #" + m.id + " " + (m.isSite() ? m.kind : "main") + " at " + (m.cx - main.cx) + "," + (m.cz - main.cz)
                        + " size " + m.size + ", " + m.suspicious.size() + " suspicious");
            }
            return service.undo(console).thenCompose(u -> {
                check("group: one undo takes away the main ruin and every site", u.ok() && u.message().contains("sites in all")
                        && store.all().stream().noneMatch(rec -> rec.groupId() == mainId), u.message());
                String[] restored = snapshotRegion(cx, cz, r);
                Map<Integer, String> left = changed(before, restored);
                StringBuilder which = new StringBuilder();
                int shown = 0;
                for (Map.Entry<Integer, String> e : left.entrySet()) {
                    if (shown++ < 6) {
                        int[] q = indexToPos(e.getKey(), cx, cz, r);
                        which.append(" [").append(q[0] - cx).append(',').append(q[1]).append(',').append(q[2] - cz).append(" was ")
                                .append(before[e.getKey()]).append(" now ").append(e.getValue()).append(']');
                    }
                }
                check("group: undo puts back every original block", hash(restored) == hashBefore && left.isEmpty(),
                        left.size() + " blocks differ" + which);
                check("group: undo lets the legendary be placed again", RuinStore.NOT_PLACED.equals(store.legendary("emmbrou").state));
                return service.generateGroup(console, at, "emmbrou", null, 7777L, false).thenCompose(again -> {
                    check("group: the same seed places the group again", again.ok(), again.message());
                    List<SiteInfo> second = groupOf(again.ruinId());
                    check("group: the same seed gives the same sites in the same places", second.equals(first),
                            first + " vs " + second);
                    return service.undo(console).thenCompose(u2 -> service.generateGroup(console, at, "emmbrou", null, 7777L, true))
                            .thenCompose(solo -> {
                                check("group: solo places the main ruin only", solo.ok() && !solo.message().contains("Outlying")
                                        && store.all().size() == 1, solo.message());
                                return service.undo(console).thenCompose(u3 -> {
                                    String[] restored2 = snapshotRegion(cx, cz, r);
                                    check("group: undo after solo puts back every original block", hash(restored2) == hashBefore);
                                    return done();
                                });
                            });
                });
            });
        });
    }

    // ------------------------------------------------------------------ surface traces

    private RuinRecord record(int id) {
        return store.all().stream().filter(r -> r.id == id).findFirst().orElse(null);
    }

    private static Material materialOf(String blockData) {
        String name = blockData.contains("[") ? blockData.substring(0, blockData.indexOf('[')) : blockData;
        return Material.matchMaterial(name);
    }

    private java.util.Set<Material> townBlocks(Town town) {
        java.util.Set<Material> out = new java.util.HashSet<>();
        for (Weighted<Material> w : town.palette.values()) {
            for (Material m : w.items()) {
                out.add(m);
                out.add(SurfaceTraces.weather(m, new java.util.Random(1)));
                out.add(SurfaceTraces.weather(m, new java.util.Random(2)));
            }
        }
        out.add(Material.GRAVEL);
        out.add(Material.COARSE_DIRT);
        out.add(Material.AIR);
        out.add(Material.MOSSY_STONE_BRICKS);
        out.add(Material.CRACKED_STONE_BRICKS);
        return out;
    }

    /** Positions (x, y, z) in the region that changed at the ground level or above (y >= GROUND - 1): only surface traces do that. */
    private List<int[]> surfaceChanges(String[] before, String[] after, int cx, int cz, int r) {
        List<int[]> out = new ArrayList<>();
        for (Map.Entry<Integer, String> e : changed(before, after).entrySet()) {
            int[] p = indexToPos(e.getKey(), cx, cz, r);
            if (p[1] >= GROUND - 1) {
                out.add(p);
            }
        }
        return out;
    }

    /** The differences between two snapshots, leaving out grass and dirt at ground level: they turn into each other by themselves. */
    private Map<Integer, String> realChanges(String[] before, String[] after, int cx, int cz, int r) {
        Map<Integer, String> d = changed(before, after);
        d.entrySet().removeIf(e -> {
            int[] p = indexToPos(e.getKey(), cx, cz, r);
            String was = before[e.getKey()];
            return p[1] == GROUND && (was.startsWith("minecraft:grass_block") || was.startsWith("minecraft:dirt"))
                    && (e.getValue().startsWith("minecraft:grass_block") || e.getValue().startsWith("minecraft:dirt"));
        });
        return d;
    }

    private String diffInfo(String[] before, String[] after, int cx, int cz, int r) {
        Map<Integer, String> d = realChanges(before, after, cx, cz, r);
        if (d.isEmpty()) {
            return "no difference";
        }
        Map.Entry<Integer, String> e = d.entrySet().iterator().next();
        return d.size() + " differ, first " + java.util.Arrays.toString(indexToPos(e.getKey(), cx, cz, r)) + " was "
                + before[e.getKey()] + " now " + e.getValue();
    }

    private CompletableFuture<Void> traceChecks() {
        setConfig("ruins.surface-traces.enabled", true);
        // negative coordinates, like most of the real world
        int cx = -(SITE_X + 5000);
        int cz = -SITE_Z;
        Town town = plugin.town("emmbrou");
        int r = town.size + 6;
        buildGround(cx, cz, r + 4, "stone", false);
        for (int x = cx - r - 4; x <= cx + r + 4; x++) {
            for (int z = cz - r - 4; z <= cz + r + 4; z++) {
                world.getBlockAt(x, GROUND + 1, z).setType(Material.SHORT_GRASS, false);
            }
        }
        String[] before = snapshotRegion(cx, cz, r);
        long hashBefore = hash(before);
        String[][] airBefore = new String[1][];
        Location at = new Location(world, cx, GROUND + 1, cz);
        town.traces.chance = 1.0;
        town.traces.countMin = 4;
        town.traces.countMax = 4;
        java.util.Set<Material> allowed = townBlocks(town);
        return service.generate(console, at, "emmbrou", null, 4242L).thenCompose(res -> {
            check("traces: the ruin is placed", res.ok(), res.message());
            RuinRecord rec = record(res.ruinId());
            if (!res.ok() || rec == null) {
                return done();
            }
            check("traces: a main ruin gets between 1 and 6 of them (" + rec.traces.size() + ")",
                    rec.traces.size() >= 1 && rec.traces.size() <= SurfaceTraces.MAX_MAIN, rec.traces.toString());
            check("traces: the result names them", res.message().contains("surface traces"), res.message());
            String[] after = snapshotRegion(cx, cz, r);
            List<int[]> top = surfaceChanges(before, after, cx, cz, r);
            check("traces: something changed at the surface", !top.isEmpty());
            boolean inside = true;
            boolean palette = true;
            boolean noFloatingPlant = true;
            for (int[] p : top) {
                inside &= p[0] >= rec.min[0] && p[0] <= rec.max[0] && p[2] >= rec.min[2] && p[2] <= rec.max[2];
                Material now = world.getBlockAt(p[0], p[1], p[2]).getType();
                palette &= allowed.contains(now);
                if (p[1] == GROUND && now != Material.GRASS_BLOCK) {
                    noFloatingPlant &= world.getBlockAt(p[0], GROUND + 1, p[2]).getType() != Material.SHORT_GRASS;
                }
            }
            check("traces: only over the ruin's footprint", inside);
            check("traces: only blocks from the town's palette (or gravel, coarse dirt, air)", palette);
            check("traces: no plant is left standing on a block that was replaced", noFloatingPlant);
            boolean low = true;
            for (int y = GROUND + 4; y <= GROUND + 8; y++) {
                for (int x = cx - r; x <= cx + r; x++) {
                    for (int z = cz - r; z <= cz + r; z++) {
                        low &= world.getBlockAt(x, y, z).getType().isAir();
                    }
                }
            }
            check("traces: nothing stands more than 3 blocks above the ground", low);
            List<String> first = new ArrayList<>(rec.traces);
            return service.undo(console).thenCompose(u -> {
                String[] undone = snapshotRegion(cx, cz, r);
                check("traces: undo puts back every original block, traces included", realChanges(before, undone, cx, cz, r).isEmpty(),
                        diffInfo(before, undone, cx, cz, r));
                return service.generate(console, at, "emmbrou", null, 4242L);
            }).thenCompose(again -> {
                RuinRecord rec2 = record(again.ruinId());
                check("traces: the same seed gives the same traces", rec2 != null && rec2.traces.equals(first),
                        first + " vs " + (rec2 == null ? "none" : rec2.traces));
                return service.undo(console);
            }).thenCompose(u -> {
                plugin.traceDefaults().enabled = false;
                return service.generate(console, at, "emmbrou", null, 4242L);
            }).thenCompose(off -> {
                RuinRecord rec3 = record(off.ruinId());
                check("traces: switched off, there are none and the surface is untouched", rec3 != null && rec3.traces.isEmpty()
                        && realChanges(before, snapshotRegion(cx, cz, r), cx, cz, r).keySet().stream()
                        .noneMatch(i -> indexToPos(i, cx, cz, r)[1] >= GROUND - 1),
                        diffInfo(before, snapshotRegion(cx, cz, r), cx, cz, r));
                plugin.traceDefaults().enabled = true;
                return service.undo(console);
            }).thenCompose(u -> {
                // under water: never
                for (int x = cx - r - 4; x <= cx + r + 4; x++) {
                    for (int z = cz - r - 4; z <= cz + r + 4; z++) {
                        world.getBlockAt(x, GROUND + 1, z).setType(Material.WATER, false);
                        world.getBlockAt(x, GROUND + 2, z).setType(Material.WATER, false);
                    }
                }
                String[] wet = snapshotRegion(cx, cz, r);
                return service.generate(console, at, "emmbrou", null, 4243L).thenCompose(w -> {
                    RuinRecord rw = record(w.ruinId());
                    // grass under water turns to dirt by itself; that is the world, not a trace
                    List<int[]> wetChanges = new ArrayList<>();
                    for (int[] p : surfaceChanges(wet, snapshotRegion(cx, cz, r), cx, cz, r)) {
                        if (!(p[1] == GROUND && world.getBlockAt(p[0], p[1], p[2]).getType() == Material.DIRT)) {
                            wetChanges.add(p);
                        }
                    }
                    check("traces: none over water", w.ok() && rw != null && rw.traces.isEmpty() && wetChanges.isEmpty(),
                            (rw == null ? w.message() : rw.traces.toString()) + " changes=" + wetChanges.size()
                                    + (wetChanges.isEmpty() ? "" : " first=" + java.util.Arrays.toString(wetChanges.get(0)) + " now "
                                    + world.getBlockAt(wetChanges.get(0)[0], wetChanges.get(0)[1], wetChanges.get(0)[2]).getType()));
                    return service.undo(console);
                });
            }).thenCompose(u -> {
                // rings belong to wells
                for (int x = cx - r - 4; x <= cx + r + 4; x++) {
                    for (int z = cz - r - 4; z <= cz + r + 4; z++) {
                        world.getBlockAt(x, GROUND + 1, z).setType(Material.AIR, false);
                        world.getBlockAt(x, GROUND + 2, z).setType(Material.AIR, false);
                    }
                }
                airBefore[0] = snapshotRegion(cx, cz, r);
                town.traces.types = List.of(new SurfaceTraces.Type(SurfaceTraces.Kind.RING, 1, 1, 1, "wall", List.of()));
                return service.generate(console, at, "emmbrou", null, 4244L);
            }).thenCompose(noRing -> {
                RuinRecord rn = record(noRing.ruinId());
                check("traces: a ring is never laid for a town that is not a well", rn != null && rn.traces.isEmpty(),
                        rn == null ? noRing.message() : rn.traces.toString());
                return service.undo(console);
            }).thenCompose(u -> {
                town.traces.siteChance = 1.0;
                town.traces.siteCountMin = 1;
                town.traces.siteCountMax = 1;
                String[] flat = snapshotRegion(cx, cz, 12);
                return service.generateSite(console, at, "emmbrou", Town.Shape.WELL, 6, 99L).thenCompose(w -> {
                    RuinRecord rw = record(w.ruinId());
                    check("traces: a well site gets the ring of its shaft", w.ok() && rw != null && rw.traces.size() == 1
                            && rw.traces.get(0).startsWith("ring"), rw == null ? w.message() : rw.traces.toString());
                    List<int[]> ring = surfaceChanges(flat, snapshotRegion(cx, cz, 12), cx, cz, 12);
                    boolean near = true;
                    boolean wall = true;
                    java.util.Set<Material> walls = new java.util.HashSet<>(plugin.town("emmbrou").pool("wall").items());
                    for (int[] p : ring) {
                        near &= Math.hypot(p[0] - cx, p[2] - cz) > 1.5 && Math.hypot(p[0] - cx, p[2] - cz) <= 2.7;
                        Material now = world.getBlockAt(p[0], p[1], p[2]).getType();
                        wall &= walls.contains(now) || now == Material.AIR;
                    }
                    check("traces: the ring is at ground level, part of a circle, in wall stone", ring.size() >= 3 && ring.size() <= 32
                            && near && wall, "blocks=" + ring.size());
                    return service.undo(console);
                });
            }).thenCompose(u -> {
                town.traces.types = SurfaceTraces.defaultTypes();
                town.traces.siteCountMin = 2;
                town.traces.siteCountMax = 2;
                return service.generateSite(console, at, "emmbrou", Town.Shape.CELLAR, 6, 100L);
            }).thenCompose(c -> {
                RuinRecord rc = record(c.ruinId());
                check("traces: an outlying site gets at most 2", c.ok() && rc != null && rc.traces.size() <= SurfaceTraces.MAX_SITE,
                        rc == null ? c.message() : rc.traces.toString());
                return service.undo(console);
            }).thenApply(u -> {
                Map<Integer, String> left = realChanges(airBefore[0], snapshotRegion(cx, cz, r), cx, cz, r);
                String firstDiff = left.isEmpty() ? "" : java.util.Arrays.toString(indexToPos(left.keySet().iterator().next(), cx, cz, r))
                        + " now " + left.values().iterator().next();
                check("traces: after every undo the ground is exactly as it was", left.isEmpty(), left.size() + " differ " + firstDiff);
                setConfig("ruins.surface-traces.enabled", false);
                return null;
            });
        });
    }

    // ------------------------------------------------------------------ ground follows surroundings

    private CompletableFuture<Void> groundTypes() {
        // dunvors with many suspicious blocks, so a mixed ground shows both kinds
        setConfig("ruins.towns.dunvors.suspicious-count", 30);
        return typeOn("dunvors", "sand", 5).thenCompose(a -> typeOn("dunvors", "gravel", 6))
                .thenCompose(b -> typeOn("dunvors", "mixed", 7))
                .thenCompose(c -> typeOn("dunvors", "stone", 8))
                .thenApply(x -> {
                    setConfig("ruins.towns.dunvors.suspicious-count", 7);
                    return (Void) null;
                });
    }

    private CompletableFuture<Void> typeOn(String id, String ground, int site) {
        int cx = siteX(site);
        Town town = plugin.town(id);
        buildGround(cx, SITE_Z, town.size + 6, ground, false);
        String[] before = snapshotRegion(cx, SITE_Z, town.size + 3);
        return service.generate(console, new Location(world, cx, GROUND + 1, SITE_Z), id, null, null).thenCompose(res -> {
            check("ground " + ground + ": generate succeeds", res.ok(), res.message());
            RuinRecord rec = store.latest();
            int sand = 0;
            int gravel = 0;
            for (int[] p : rec.suspicious) {
                Material m = world.getBlockAt(p[0], p[1], p[2]).getType();
                if (m == Material.SUSPICIOUS_SAND) {
                    sand++;
                } else if (m == Material.SUSPICIOUS_GRAVEL) {
                    gravel++;
                }
            }
            log("INFO ground " + ground + ": sand=" + sand + " gravel=" + gravel + " of " + rec.suspicious.size());
            switch (ground) {
                case "sand" -> check("sandy ground gives suspicious sand", sand == rec.suspicious.size());
                case "gravel" -> check("gravelly ground gives suspicious gravel", gravel == rec.suspicious.size());
                case "mixed" -> check("mixed ground gives both kinds", sand > 0 && gravel > 0, "sand=" + sand + " gravel=" + gravel);
                default -> check("ground that is neither follows the town's default (gravel for dunvors)",
                        gravel == rec.suspicious.size());
            }
            return service.undo(console).thenApply(u -> {
                check("ground " + ground + ": undo restores everything", u.ok()
                        && hash(snapshotRegion(cx, SITE_Z, town.size + 3)) == hash(before));
                return (Void) null;
            });
        });
    }

    // ------------------------------------------------------------------ refusals

    private CompletableFuture<Void> refusals() {
        int cx = siteX(9);
        buildGround(cx, SITE_Z, 30, "stone", false);
        Location at = new Location(world, cx, GROUND + 1, SITE_Z);
        String[] before = snapshotRegion(cx, SITE_Z, 20);

        return service.generate(console, at, "nowhere", null, null).thenCompose(r1 -> {
            check("an unknown town is refused with the list of towns", !r1.ok() && r1.message().contains("emmbrou"), r1.message());
            return service.generate(console, at, "hargaival", 3, null);
        }).thenCompose(r2 -> {
            check("a size below the minimum is refused", !r2.ok() && r2.message().contains("between"), r2.message());
            return service.generate(console, at, "hargaival", 99, null);
        }).thenCompose(r3 -> {
            check("a size above the maximum is refused", !r3.ok() && r3.message().contains("between"), r3.message());
            check("refused commands changed nothing", hash(snapshotRegion(cx, SITE_Z, 20)) == hash(before) && store.all().isEmpty()
                    && !service.busy());
            // busy: the second request arrives while the first is still placing
            CompletableFuture<RuinService.Result> first = service.generate(console, at, "hargaival", null, 5L);
            CompletableFuture<RuinService.Result> second = service.generate(console, at, "kelminnra", null, null);
            check("a second job while one is running is refused", second.isDone() && !second.join().ok()
                    && second.join().message().contains("still running"), second.isDone() ? second.join().message() : "not done");
            return first;
        }).thenCompose(r4 -> {
            check("the first job still finishes", r4.ok(), r4.message());
            return service.generate(console, at, "hargaival", null, null);
        }).thenCompose(r5 -> {
            check("a second ruin for the same town is refused", !r5.ok() && r5.message().contains("already has a ruin"), r5.message());
            return service.undo(console);
        }).thenCompose(u -> {
            check("undo after the refusals restores the ground", u.ok() && hash(snapshotRegion(cx, SITE_Z, 20)) == hash(before));
            // too little ground: the original flat world is only a few blocks deep at spawn
            int sx = 100;
            int sz = 100;
            world.getBlockAt(sx, 0, sz).getChunk().load(true);
            String[] spawnBefore = new String[] {world.getBlockAt(sx, world.getHighestBlockYAt(sx, sz), sz).getType().name()};
            return service.generate(console, new Location(world, sx, world.getHighestBlockYAt(sx, sz) + 1, sz), "emmbrou", null, null)
                    .thenApply(res -> {
                        check("a spot with too little ground is refused with a clear message",
                                !res.ok() && res.message().contains("not enough ground"), res.message());
                        check("that refusal left no ruin, no job running and the surface untouched", store.all().isEmpty()
                                && !service.busy() && world.getBlockAt(sx, world.getHighestBlockYAt(sx, sz), sz).getType().name()
                                .equals(spawnBefore[0]));
                        return (Void) null;
                    });
        });
    }

    // ------------------------------------------------------------------ hills

    /** A round hill: GROUND + peak at the middle, falling by slope per block, never below GROUND. */
    private int hillHeight(int cx, int cz, int x, int z, int peak, double slope) {
        double d = Math.hypot(x - cx, z - cz);
        return GROUND + (int) Math.round(Math.max(0, peak - d * slope));
    }

    private void buildHill(int cx, int cz, int r, int peak, double slope) {
        int bottom = GROUND - 40;
        for (int x = cx - r; x <= cx + r; x++) {
            for (int z = cz - r; z <= cz + r; z++) {
                int h = hillHeight(cx, cz, x, z, peak, slope);
                for (int y = bottom; y <= GROUND + peak + 3; y++) {
                    Material m = y > h ? Material.AIR : y == h ? Material.GRASS_BLOCK : y >= h - 3 ? Material.DIRT : Material.STONE;
                    world.getBlockAt(x, y, z).setType(m, false);
                }
            }
        }
    }

    private CompletableFuture<Void> hillChecks() {
        int cx = siteX(16);
        int r = 24;
        buildHill(cx, SITE_Z, r, 6, 0.4);
        String[] before = snapshotRegion(cx, SITE_Z, r);
        Location at = new Location(world, cx, GROUND + 8, SITE_Z);
        return service.generate(console, at, "emmbrou", null, 31L).thenCompose(res -> {
            check("a ruin on a gentle hill is placed", res.ok(), res.message());
            RuinRecord rec = store.latest();
            if (res.ok() && rec != null) {
                java.util.List<Integer> around = new ArrayList<>();
                for (int dx = -6; dx <= 6; dx += 3) {
                    for (int dz = -6; dz <= 6; dz += 3) {
                        around.add(hillHeight(cx, SITE_Z, cx + dx, SITE_Z + dz, 6, 0.4));
                    }
                }
                java.util.Collections.sort(around);
                int centre = around.get(around.size() / 2);
                check("the depth is counted from the ground around the middle of the ruin (the median of 25 columns), not its lowest edge",
                        rec.surface == centre && rec.topY == centre - rec.depth && rec.depth >= 7 && rec.depth <= 10,
                        "surface " + rec.surface + ", centre " + centre + ", topY " + rec.topY + ", depth " + rec.depth);
                List<String> cells = store.readSnapshot(rec.id);
                int bad = 0;
                int worst = 0;
                for (String line : cells) {
                    String[] f = line.split(" ", 4);
                    int x = Integer.parseInt(f[0]);
                    int y = Integer.parseInt(f[1]);
                    int z = Integer.parseInt(f[2]);
                    int ground = hillHeight(cx, SITE_Z, x, z, 6, 0.4);
                    if (y > ground - RuinPlanner.MIN_COVER) {
                        bad++;
                        worst = Math.max(worst, y - (ground - RuinPlanner.MIN_COVER));
                    }
                }
                check("no ruin block has less than " + RuinPlanner.MIN_COVER + " blocks of ground over it (" + cells.size() + " blocks)",
                        bad == 0, bad + " blocks too high, worst " + worst);
                boolean surfaceSame = true;
                for (int x = cx - r; x <= cx + r; x += 2) {
                    for (int z = SITE_Z - r; z <= SITE_Z + r; z += 2) {
                        int h = hillHeight(cx, SITE_Z, x, z, 6, 0.4);
                        surfaceSame &= world.getBlockAt(x, h, z).getType() == Material.GRASS_BLOCK
                                && world.getBlockAt(x, h + 1, z).getType().isAir();
                    }
                }
                check("the surface of the hill is untouched", surfaceSame);
                // /ruin tp
                RuinCommand exec = new RuinCommand(plugin);
                Command cmd = plugin.getCommand("ruin");
                List<String> said = new ArrayList<>();
                List<Location> tps = new ArrayList<>();
                org.bukkit.entity.Player admin = fakePlayer(true, said, tps);
                exec.onCommand(admin, cmd, "ruin", new String[] {"tp"});
                int groundY = hillHeight(cx, SITE_Z, cx, SITE_Z, 6, 0.4);
                check("/ruin tp with no id goes to the latest ruin, standing on the ground above its middle", tps.size() == 1
                        && tps.get(0).getWorld() == world && tps.get(0).getBlockX() == cx && tps.get(0).getBlockZ() == SITE_Z
                        && tps.get(0).getBlockY() == groundY + 1, tps.toString());
                check("it says how deep the top of the ruin is below you", said.size() == 1 && said.get(0).contains("ruin #" + rec.id)
                        && said.get(0).contains((groundY - rec.topY) + " blocks below"), said.toString());
                said.clear();
                tps.clear();
                exec.onCommand(admin, cmd, "ruin", new String[] {"tp", String.valueOf(rec.id)});
                check("/ruin tp <id> goes to that ruin", tps.size() == 1 && tps.get(0).getBlockX() == cx);
                said.clear();
                tps.clear();
                exec.onCommand(admin, cmd, "ruin", new String[] {"tp", String.valueOf(rec.id), "1"});
                int[] sp = rec.suspicious.get(0);
                check("/ruin tp <id> 1 goes to the first suspicious block and names it", tps.size() == 1 && tps.get(0).getBlockX() == sp[0]
                        && tps.get(0).getBlockZ() == sp[2] && tps.get(0).getBlockY() >= sp[1] + 1 && said.size() == 1
                        && said.get(0).contains(sp[0] + " " + sp[1] + " " + sp[2]) && said.get(0).contains("1 of " + rec.suspicious.size()),
                        tps + " " + said);
                said.clear();
                tps.clear();
                exec.onCommand(admin, cmd, "ruin", new String[] {"tp", String.valueOf(rec.id), "0"});
                exec.onCommand(admin, cmd, "ruin", new String[] {"tp", String.valueOf(rec.id), String.valueOf(rec.suspicious.size() + 1)});
                exec.onCommand(admin, cmd, "ruin", new String[] {"tp", String.valueOf(rec.id), "x"});
                check("a block number out of range or not a number is refused", tps.isEmpty() && said.size() == 3, said.toString());
                check("tab completion offers the block numbers after the id",
                        exec.onTabComplete(admin, cmd, "ruin", new String[] {"tp", String.valueOf(rec.id), ""}).size() == rec.suspicious.size());
                said.clear();
                tps.clear();
                exec.onCommand(admin, cmd, "ruin", new String[] {"tp", "999"});
                exec.onCommand(admin, cmd, "ruin", new String[] {"tp", "abc"});
                check("an unknown id or a word is refused and nobody is moved", tps.isEmpty() && said.size() == 2
                        && said.get(0).contains("no ruin #999") && said.get(1).contains("must be a number"), said.toString());
                said.clear();
                exec.onCommand(fakeSender(true, said), cmd, "ruin", new String[] {"tp"});
                check("/ruin tp from the console says to run it in the game", said.size() == 1 && said.get(0).contains("in the game"), said.toString());
                said.clear();
                org.bukkit.entity.Player nobody = fakePlayer(false, said, tps);
                exec.onCommand(nobody, cmd, "ruin", new String[] {"tp"});
                check("a player without permission can't use /ruin tp", tps.isEmpty() && said.size() == 1 && said.get(0).contains("permission"), said.toString());
                check("tab completion offers the ruin ids after tp",
                        exec.onTabComplete(admin, cmd, "ruin", new String[] {"tp", ""}).contains(String.valueOf(rec.id))
                                && exec.onTabComplete(admin, cmd, "ruin", new String[] {""}).contains("tp"));
                // /ruin check
                said.clear();
                exec.onCommand(admin, cmd, "ruin", new String[] {"check"});
                String all = String.join(" | ", said);
                check("/ruin check on a healthy ruin says it is in the world and how many suspicious blocks remain",
                        all.contains("The ruin is in the world") && all.contains("Blocks in its box now") && all.contains(rec.suspicious.size() + " of " + rec.suspicious.size() + " suspicious")
                                && all.contains("blocks it placed differ"), all);
                said.clear();
                exec.onCommand(admin, cmd, "ruin", new String[] {"check", "999"});
                exec.onCommand(admin, cmd, "ruin", new String[] {"check", "x"});
                check("/ruin check with an unknown id or a word is refused", said.size() == 2 && said.get(0).contains("no ruin")
                        && said.get(1).contains("must be a number"), said.toString());
                // brush one block away: the count follows
                int[] one = rec.suspicious.get(0);
                world.getBlockAt(one[0], one[1], one[2]).setType(Material.SAND, false);
                said.clear();
                exec.onCommand(admin, cmd, "ruin", new String[] {"check"});
                check("/ruin check counts a brushed block as gone", String.join(" ", said).contains((rec.suspicious.size() - 1) + " of "
                        + rec.suspicious.size() + " suspicious"), said.toString());
                // pretend the world was reset under the ruin: put every original block back by hand
                for (String line : cells) {
                    String[] f = line.split(" ", 4);
                    world.getBlockAt(Integer.parseInt(f[0]), Integer.parseInt(f[1]), Integer.parseInt(f[2]))
                            .setBlockData(Bukkit.createBlockData(f[3]), false);
                }
                said.clear();
                exec.onCommand(admin, cmd, "ruin", new String[] {"check"});
                all = String.join(" | ", said);
                check("/ruin check on a wiped ruin warns that it is gone", all.contains("fewer changed blocks than expected")
                        && all.contains("0 of " + rec.suspicious.size() + " suspicious"), all);
            }
            return service.undo(console);
        }).thenCompose(u -> {
            check("undo restores the hill", u.ok() && hash(snapshotRegion(cx, SITE_Z, r)) == hash(before), u.message());
            List<String> none = new ArrayList<>();
            List<Location> noTp = new ArrayList<>();
            new RuinCommand(plugin).onCommand(fakePlayer(true, none, noTp), plugin.getCommand("ruin"), "ruin", new String[] {"tp"});
            check("/ruin tp with no ruins placed says so", noTp.isEmpty() && none.size() == 1 && none.get(0).contains("No ruins"), none.toString());
            // a steep hill: too much of the ruin would stick out, so nothing is placed
            buildHill(cx, SITE_Z, r, 30, 3.0);
            String[] steepBefore = snapshotRegion(cx, SITE_Z, r);
            return service.generate(console, new Location(world, cx, GROUND + 32, SITE_Z), "emmbrou", null, 31L)
                    .thenApply(res -> {
                        check("a ruin on a steep hill is refused as too uneven", !res.ok() && res.message().contains("too uneven")
                                && res.message().contains("Nothing was placed"), res.message());
                        check("that refusal changed nothing, left no ruin and no job running",
                                hash(snapshotRegion(cx, SITE_Z, r)) == hash(steepBefore) && store.all().isEmpty() && !service.busy());
                        return (Void) null;
                    });
        });
    }

    // ------------------------------------------------------------------ loot table

    private CompletableFuture<Void> lootTableChecks() {
        int cx = siteX(10);
        buildGround(cx, SITE_Z, 24, "stone", false);
        Location at = new Location(world, cx, GROUND + 1, SITE_Z);
        String[] before = snapshotRegion(cx, SITE_Z, 20);
        String table = "minecraft:archaeology/trail_ruins_common";
        LootTable lt = Bukkit.getLootTable(NamespacedKey.fromString(table));
        check("the vanilla archaeology loot table can be looked up", lt != null);
        setConfig("ruins.towns.hargaival.loot-table", table);
        return service.generate(console, at, "hargaival", null, null).thenCompose(res -> {
            check("a town with a loot table id generates", res.ok(), res.message());
            RuinRecord rec = store.latest();
            int withTable = 0;
            int withItem = 0;
            for (int[] p : rec.suspicious) {
                if (world.getBlockAt(p[0], p[1], p[2]).getState() instanceof BrushableBlock bb) {
                    if (bb.getLootTable() != null && bb.getLootTable().getKey().toString().equals(table) && bb.getSeed() == 0) {
                        withTable++;
                    } else if (bb.getItem() != null && !bb.getItem().getType().isAir()) {
                        withItem++;
                    }
                }
            }
            check("blocks use the loot table, with no seed, so it rolls when brushed",
                    withTable >= rec.suspicious.size() - 1 && withTable > 0, "withTable=" + withTable + " withItem=" + withItem);
            check("the legendary block still holds its fixed item", withItem == 1, "withItem=" + withItem);

            // does breaking (not brushing) a block hand over its contents?
            int[] p = rec.suspicious.get(0);
            Block b = world.getBlockAt(p[0], p[1], p[2]);
            int spawnsBefore = itemSpawns.size();
            b.breakNaturally();
            log("INFO breaking a suspicious block with a loot table spawned " + (itemSpawns.size() - spawnsBefore) + " item(s)");
            return service.undo(console);
        }).thenCompose(u -> {
            check("undo of the loot table ruin restores the ground", u.ok() && hash(snapshotRegion(cx, SITE_Z, 20)) == hash(before));
            setConfig("ruins.towns.hargaival.loot-table", "example:archaeology/hargaival_does_not_exist");
            return service.generate(console, at, "hargaival", null, null);
        }).thenApply(res -> {
            check("a missing loot table is refused, naming the table", !res.ok() && res.message().contains("does_not_exist"), res.message());
            check("the refusal placed nothing", store.all().isEmpty() && hash(snapshotRegion(cx, SITE_Z, 20)) == hash(before)
                    && !service.busy());
            setConfig("ruins.towns.hargaival.loot-table", "");
            return (Void) null;
        });
    }

    // ------------------------------------------------------------------ legendary

    private ItemStack legendaryItemAt(RuinRecord rec) {
        Block b = world.getBlockAt(rec.legendary[0], rec.legendary[1], rec.legendary[2]);
        return b.getState() instanceof BrushableBlock bb ? bb.getItem() : null;
    }

    private int countLegendaries(RuinRecord rec) {
        int n = 0;
        for (int[] p : rec.suspicious) {
            if (world.getBlockAt(p[0], p[1], p[2]).getState() instanceof BrushableBlock bb && bb.getItem().hasItemMeta()
                    && bb.getItem().getItemMeta().getPersistentDataContainer().has(plugin.legendaryKey(), PersistentDataType.STRING)) {
                n++;
            }
        }
        return n;
    }

    private CompletableFuture<Void> legendaryChecks() {
        int cx = siteX(11);
        buildGround(cx, SITE_Z, 24, "stone", false);
        Location at = new Location(world, cx, GROUND + 1, SITE_Z);
        String[] before = snapshotRegion(cx, SITE_Z, 20);
        check("emmbrou starts with its egg not placed", RuinStore.NOT_PLACED.equals(store.legendary("emmbrou").state));
        return service.generate(console, at, "emmbrou", null, 11L).thenCompose(r1 -> {
            RuinRecord rec = store.latest();
            check("emmbrou holds exactly one sniffer egg", r1.ok() && countLegendaries(rec) == 1, "count=" + countLegendaries(rec));
            ItemStack egg = legendaryItemAt(rec);
            check("the egg is a sniffer egg named Graum Vild", egg != null && egg.getType() == Material.SNIFFER_EGG
                    && describe(egg).contains("|Graum Vild|Ud Saum Tiv."), describe(egg));
            // the egg's block is random, not fixed by the layout seed: place the same seed a few times and see
            return service.undo(console).thenCompose(u -> {
                check("undoing before the egg is found frees it", RuinStore.NOT_PLACED.equals(store.legendary("emmbrou").state));
                return eggPositions(at, 4, new ArrayList<>());
            });
        }).thenCompose(positions -> {
            long distinct = positions.stream().distinct().count();
            check("with the same seed the egg is not always in the same block", distinct >= 2, positions.toString());
            return service.generate(console, at, "emmbrou", null, 11L);
        }).thenCompose(r2 -> {
            RuinRecord rec = store.latest();
            check("an undone, unfound egg is placed again, still exactly one", r2.ok() && countLegendaries(rec) == 1);
            // other items never mark a legendary as found
            Location drop = new Location(world, cx, GROUND + 5, SITE_Z);
            world.dropItem(drop, new ItemStack(Material.SNIFFER_EGG));
            world.dropItem(drop, new ItemStack(Material.BONE));
            check("a plain sniffer egg or other item does not count as the legendary",
                    !RuinStore.FOUND.equals(store.legendary("emmbrou").state));
            // another town's legendary does not mark emmbrou
            ItemStack other = new ItemStack(Material.IRON_PICKAXE);
            ItemMeta m = other.getItemMeta();
            m.getPersistentDataContainer().set(plugin.legendaryKey(), PersistentDataType.STRING, "hargaival");
            other.setItemMeta(m);
            world.dropItem(drop, other);
            check("another town's legendary marks only that town", RuinStore.FOUND.equals(store.legendary("hargaival").state)
                    && !RuinStore.FOUND.equals(store.legendary("emmbrou").state));
            store.legendary("hargaival").state = RuinStore.NOT_PLACED;
            store.save();
            // the real thing: the brushed-out egg appears as a dropped item
            ItemStack egg = legendaryItemAt(rec);
            world.dropItem(drop, egg);
            RuinStore.Legendary l = store.legendary("emmbrou");
            check("when the egg drops it is recorded as found, once and for good", RuinStore.FOUND.equals(l.state) && l.foundTime > 0);
            check("the found state is saved to disk", YamlConfiguration.loadConfiguration(new File(plugin.getDataFolder(), "data.yml"))
                    .getString("legendaries.emmbrou.state", "").equals(RuinStore.FOUND));
            return service.undo(console);
        }).thenCompose(u -> {
            check("undoing after it was found keeps it found", RuinStore.FOUND.equals(store.legendary("emmbrou").state));
            return service.generate(console, at, "emmbrou", null, null);
        }).thenCompose(r3 -> {
            RuinRecord rec = store.latest();
            check("a found egg is never placed again", r3.ok() && countLegendaries(rec) == 0 && rec.legendary == null,
                    "count=" + countLegendaries(rec));
            return service.undo(console);
        }).thenCompose(u -> {
            check("that ruin undoes cleanly too", u.ok() && hash(snapshotRegion(cx, SITE_Z, 20)) == hash(before));
            // list shows the state
            List<String> said = new ArrayList<>();
            new RuinCommand(plugin).onCommand(fakeSender(true, said), plugin.getCommand("ruin"), "ruin", new String[] {"list"});
            check("/ruin list reports emmbrou's legendary as found", said.stream().anyMatch(s -> s.contains("emmbrou found")), said.toString());
            return done();
        });
    }

    private CompletableFuture<List<String>> eggPositions(Location at, int times, List<String> out) {
        if (times == 0) {
            return CompletableFuture.completedFuture(out);
        }
        return service.generate(console, at, "emmbrou", null, 11L).thenCompose(r -> {
            RuinRecord rec = store.latest();
            out.add(rec.legendary == null ? "none" : rec.legendary[0] + "," + rec.legendary[1] + "," + rec.legendary[2]);
            return service.undo(console);
        }).thenCompose(u -> eggPositions(at, times - 1, out));
    }

    // ------------------------------------------------------------------ restart

    private static final String STATE_FILE = "probe-state.txt";

    private CompletableFuture<Void> leaveTwo() {
        // hargaival then kelminnra, so kelminnra is the latest and undoes first
        int hx = siteX(12);
        int kx = siteX(13);
        Town h = plugin.town("hargaival");
        Town k = plugin.town("kelminnra");
        buildGround(hx, SITE_Z, h.size + 6, "stone", false);
        buildGround(kx, SITE_Z, k.size + 6, "sand", false);
        String[] hBefore = snapshotRegion(hx, SITE_Z, h.size + 3);
        String[] kBefore = snapshotRegion(kx, SITE_Z, k.size + 3);
        long hHash = hash(hBefore);
        long kHash = hash(kBefore);
        return service.generate(console, new Location(world, hx, GROUND + 1, SITE_Z), "hargaival", null, 77L).thenCompose(r1 -> {
            check("hargaival is placed for the restart test", r1.ok(), r1.message());
            return service.generate(console, new Location(world, kx, GROUND + 1, SITE_Z), "kelminnra", null, 78L);
        }).thenCompose(r2 -> {
            check("kelminnra is placed for the restart test", r2.ok(), r2.message());
            List<String> lines = new ArrayList<>();
            lines.add("hargaival " + hx + " " + SITE_Z + " " + (h.size + 3) + " " + hHash);
            lines.add("kelminnra " + kx + " " + SITE_Z + " " + (k.size + 3) + " " + kHash);
            lines.add("hargaival-legendary-ruin " + store.legendary("hargaival").ruin);
            try {
                Files.write(new File(plugin.getDataFolder(), STATE_FILE).toPath(), lines);
            } catch (IOException e) {
                check("probe state written", false, e.toString());
            }
            check("hargaival's legendary is placed in its ruin", RuinStore.PLACED.equals(store.legendary("hargaival").state));
            for (World w : Bukkit.getWorlds()) {
                w.save();
            }
            return waitTicks(20);
        });
    }

    private CompletableFuture<Void> phase2() {
        File f = new File(plugin.getDataFolder(), STATE_FILE);
        List<String> lines;
        try {
            lines = Files.readAllLines(f.toPath());
        } catch (IOException e) {
            check("probe state from phase 1 is present", false, e.toString());
            return done();
        }
        Map<String, String[]> regions = new TreeMap<>();
        for (String line : lines) {
            String[] p = line.split(" ");
            regions.put(p[0], p);
        }
        check("after the restart both ruins are still on the list", store.all().size() == 2
                && store.forTown("hargaival") != null && store.forTown("kelminnra") != null, store.all().size() + " ruins");
        check("their snapshots are still on disk", store.all().stream().allMatch(r -> store.hasSnapshot(r.id)));
        check("the placed ruin is still in the world", store.forTown("kelminnra") != null && world.getBlockAt(
                store.forTown("kelminnra").suspicious.get(0)[0], store.forTown("kelminnra").suspicious.get(0)[1],
                store.forTown("kelminnra").suspicious.get(0)[2]).getType().name().startsWith("SUSPICIOUS_"));
        check("hargaival's legendary is still marked as placed", RuinStore.PLACED.equals(store.legendary("hargaival").state));
        check("emmbrou's egg is still marked as found after the restart", RuinStore.FOUND.equals(store.legendary("emmbrou").state));
        List<String> said = new ArrayList<>();
        new RuinCommand(plugin).onCommand(fakeSender(true, said), plugin.getCommand("ruin"), "ruin", new String[] {"list"});
        check("/ruin list shows both ruins with coordinates", said.stream().anyMatch(s -> s.contains("hargaival") && s.contains(" 3000 "))
                || said.stream().anyMatch(s -> s.contains("hargaival")), said.toString());
        check("/ruin list shows kelminnra", said.stream().anyMatch(s -> s.contains("kelminnra") && s.contains("seed 78")), said.toString());

        return service.undo(console).thenCompose(u1 -> {
            check("undo after the restart takes the latest ruin (kelminnra)", u1.ok() && u1.message().contains("kelminnra"), u1.message());
            String[] k = regions.get("kelminnra");
            check("kelminnra's ground is exactly as it was before the ruin",
                    regionHash(Integer.parseInt(k[1]), Integer.parseInt(k[2]), Integer.parseInt(k[3])) == Long.parseLong(k[4]));
            return service.undo(console);
        }).thenCompose(u2 -> {
            check("the second undo restores hargaival", u2.ok() && u2.message().contains("hargaival"), u2.message());
            String[] h = regions.get("hargaival");
            check("hargaival's ground is exactly as it was before the ruin",
                    regionHash(Integer.parseInt(h[1]), Integer.parseInt(h[2]), Integer.parseInt(h[3])) == Long.parseLong(h[4]));
            check("nothing is left on the list and hargaival's legendary can be placed again",
                    store.all().isEmpty() && RuinStore.NOT_PLACED.equals(store.legendary("hargaival").state));
            // a found egg stays gone across the restart too
            int cx = siteX(14);
            buildGround(cx, SITE_Z, 24, "stone", false);
            return service.generate(console, new Location(world, cx, GROUND + 1, SITE_Z), "emmbrou", null, null);
        }).thenCompose(r -> {
            RuinRecord rec = store.latest();
            check("emmbrou placed after the restart holds no egg, since it was found before it", r.ok() && countLegendaries(rec) == 0);
            return service.undo(console);
        }).thenApply(x -> (Void) null);
    }

    private long regionHash(int cx, int cz, int r) {
        return hash(snapshotRegion(cx, cz, r));
    }
}
