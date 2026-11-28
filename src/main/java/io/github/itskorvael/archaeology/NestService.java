package io.github.itskorvael.archaeology;

import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.HeightMap;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.BrushableBlock;
import org.bukkit.block.data.BlockData;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Places, prunes and removes nests. A nest is 1-4 suspicious blocks swapped into natural sand or gravel, so every
 * operation is a handful of blocks and runs on the main thread in one go (no tick spreading needed).
 */
final class NestService {
    private static final int SPOT_TRIES = 6;
    private static final int RETRIES = 3;

    private final ArchaeologyPlugin plugin;

    NestService(ArchaeologyPlugin plugin) {
        this.plugin = plugin;
    }

    private NestSettings settings() {
        return plugin.nestSettings();
    }

    boolean worldAllowed(World world) {
        return world.getEnvironment() == World.Environment.NORMAL && settings().worldAllowed(world.getName());
    }

    // ------------------------------------------------------------------ placing

    /** Writes the planned blocks into the world and remembers the nest. */
    NestRecord place(World world, NestPlanner.Plan plan) {
        NestStore store = plugin.nestStore();
        NestRecord rec = new NestRecord();
        rec.id = store.newId();
        rec.world = world.getName();
        rec.type = plan.type;
        rec.kind = plan.kind;
        rec.created = System.currentTimeMillis();
        rec.egg = plan.egg;
        Material m = plan.type.equals("sand") ? Material.SUSPICIOUS_SAND : Material.SUSPICIOUS_GRAVEL;
        for (int i = 0; i < plan.positions.size(); i++) {
            int[] p = plan.positions.get(i);
            if (i == 0) {
                rec.x = p[0];
                rec.y = p[1];
                rec.z = p[2];
            }
            rec.positions.add(p);
            rec.originals.add(plan.originals.get(i).getAsString());
            Block block = world.getBlockAt(p[0], p[1], p[2]);
            block.setBlockData(m.createBlockData(), false);
            BlockState state = block.getState();
            if (!(state instanceof BrushableBlock brushable)) {
                throw new IllegalStateException("The suspicious block at " + p[0] + " " + p[1] + " " + p[2]
                        + " is not brushable on this server.");
            }
            ItemStack item = plan.items.get(i);
            if (i == plan.eggIndex) {
                item = eggItem(rec.id);
            }
            brushable.setItem(item);
            brushable.update(true, false);
        }
        placeSigns(world, rec);
        store.put(rec);
        return rec;
    }

    /** With some chance, one or two small plants on the surface above the nest (never a built block). */
    private void placeSigns(World world, NestRecord rec) {
        NestSettings s = settings();
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        if (!s.signsEnabled || s.signMaterials.isEmpty() || rnd.nextDouble() >= s.signChance) {
            return;
        }
        int want = 1 + (s.signsMax > 1 ? rnd.nextInt(s.signsMax) : 0);
        List<int[]> cells = new ArrayList<>(rec.positions);
        java.util.Collections.shuffle(cells, rnd);
        for (int[] p : cells) {
            if (rec.signs.size() >= want) {
                break;
            }
            int top = world.getHighestBlockYAt(p[0], p[2], HeightMap.OCEAN_FLOOR);
            Block above = world.getBlockAt(p[0], top + 1, p[2]);
            Material now = above.getType();
            if (!now.isAir() && now != Material.SHORT_GRASS) {
                continue;
            }
            List<Material> options = new ArrayList<>(s.signMaterials);
            java.util.Collections.shuffle(options, rnd);
            for (Material m : options) {
                BlockData data = m.createBlockData();
                if (above.canPlace(data)) {
                    above.setBlockData(data, false);
                    rec.signs.add(p[0] + " " + (top + 1) + " " + p[2] + " " + m.name());
                    break;
                }
            }
        }
    }

    /** Takes a nest's surface signs away again (only where the same plant is still standing). */
    private void removeSigns(World world, NestRecord rec) {
        for (String line : rec.signs) {
            String[] f = line.split(" ");
            int x = Integer.parseInt(f[0]);
            int y = Integer.parseInt(f[1]);
            int z = Integer.parseInt(f[2]);
            if (!world.isChunkLoaded(Math.floorDiv(x, 16), Math.floorDiv(z, 16))) {
                continue;
            }
            Block b = world.getBlockAt(x, y, z);
            if (b.getType().name().equals(f[3])) {
                b.setType(Material.AIR, false);
            }
        }
        rec.signs.clear();
    }

    private ItemStack eggItem(int nestId) {
        ItemStack egg = new ItemStack(Material.SNIFFER_EGG);
        ItemMeta meta = egg.getItemMeta();
        meta.getPersistentDataContainer().set(plugin.nestEggKey(), PersistentDataType.INTEGER, nestId);
        egg.setItemMeta(meta);
        return egg;
    }

    // ------------------------------------------------------------------ triggers

    /** First time a chunk loads: roll the chance, and if it hits, try for a nest shortly after (not inside the event). */
    void onChunkLoad(Chunk chunk) {
        NestSettings s = settings();
        World world = chunk.getWorld();
        if (!s.enabled || !worldAllowed(world)) {
            return;
        }
        var pdc = chunk.getPersistentDataContainer();
        if (pdc.has(plugin.nestChunkKey(), PersistentDataType.BYTE)) {
            return;
        }
        pdc.set(plugin.nestChunkKey(), PersistentDataType.BYTE, (byte) 1);
        if (ThreadLocalRandom.current().nextDouble() >= s.chunkChance) {
            return;
        }
        int cx = chunk.getX();
        int cz = chunk.getZ();
        Bukkit.getScheduler().runTaskLater(plugin, () -> attemptInChunk(world, cx, cz, RETRIES), 40L);
    }

    private void attemptInChunk(World world, int cx, int cz, int retriesLeft) {
        if (!plugin.nestSettings().enabled || !world.isChunkLoaded(cx, cz)) {
            return;
        }
        boolean waitingForNeighbour = false;
        for (int i = 0; i < SPOT_TRIES; i++) {
            NestPlanner.Outcome o = tryRandomSpot(world, cx, cz);
            if (o.ok()) {
                NestRecord rec = place(world, o.plan());
                log(rec);
                return;
            }
            if (NestPlanner.NEIGHBOUR_NOT_LOADED.equals(o.reason())) {
                waitingForNeighbour = true;
            }
        }
        if (waitingForNeighbour && retriesLeft > 0) {
            Bukkit.getScheduler().runTaskLater(plugin, () -> attemptInChunk(world, cx, cz, retriesLeft - 1), 200L);
        }
    }

    private NestPlanner.Outcome tryRandomSpot(World world, int cx, int cz) {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        int x = cx * 16 + 4 + r.nextInt(8);
        int z = cz * 16 + 4 + r.nextInt(8);
        return new NestPlanner(plugin, settings()).tryAt(world, x, z, false);
    }

    /** The spawn-over-time pass: a few attempts in random chunks that are already loaded. Returns how many were placed. */
    int spawnPass() {
        NestSettings s = settings();
        if (!s.enabled || !s.spawnOverTime) {
            return 0;
        }
        int placed = 0;
        for (World world : Bukkit.getWorlds()) {
            if (!worldAllowed(world)) {
                continue;
            }
            Chunk[] loaded = world.getLoadedChunks();
            if (loaded.length == 0) {
                continue;
            }
            for (int i = 0; i < s.attempts; i++) {
                Chunk c = loaded[ThreadLocalRandom.current().nextInt(loaded.length)];
                NestPlanner.Outcome o = tryRandomSpot(world, c.getX(), c.getZ());
                if (o.ok()) {
                    log(place(world, o.plan()));
                    placed++;
                }
            }
        }
        return placed;
    }

    private void log(NestRecord rec) {
        plugin.getLogger().info("Nest id " + rec.id + " placed in " + rec.world + " at " + rec.x + " " + rec.y + " " + rec.z
                + " (" + rec.positions.size() + " " + rec.type + " blocks" + (rec.egg ? ", with an egg" : "") + "). "
                + plugin.nestStore().count(rec.world) + " of " + plugin.nestSettings().maxUnbrushedWorld
                + " unbrushed nests in " + rec.world + " now (ids only count up and are not the total).");
    }

    // ------------------------------------------------------------------ pruning and removing

    /** Drops nests that were fully brushed and restores nests left unbrushed too long. Returns {dropped, restored}. */
    int[] prune() {
        NestSettings s = settings();
        int dropped = 0;
        int restored = 0;
        long maxAge = s.removeUnbrushedAfterDays * 24L * 3600_000L;
        java.util.Map<String, Boolean> washingByWorld = new java.util.HashMap<>();
        long grace = s.washGraceHours * 3600_000L;
        for (NestRecord rec : plugin.nestStore().all()) {
            World world = Bukkit.getWorld(rec.world);
            if (world == null || !chunksLoaded(world, rec)) {
                continue;
            }
            boolean washing = washingByWorld.computeIfAbsent(rec.world, w -> plugin.seasonGate().washAway(s, w));
            int remaining = 0;
            for (int[] p : rec.positions) {
                Material t = world.getBlockAt(p[0], p[1], p[2]).getType();
                if (t == Material.SUSPICIOUS_SAND || t == Material.SUSPICIOUS_GRAVEL) {
                    remaining++;
                }
            }
            if (remaining == 0) {
                removeSigns(world, rec);
                plugin.nestStore().remove(rec.id);
                dropped++;
            } else if ((s.removeUnbrushedAfterDays > 0 && System.currentTimeMillis() - rec.created > maxAge)
                    || (washing && System.currentTimeMillis() - rec.created > grace)) {
                restore(world, rec);
                plugin.nestStore().remove(rec.id);
                restored++;
            }
        }
        plugin.nestStore().flushIfDirty();
        return new int[] {dropped, restored};
    }

    /** Puts the original blocks back, for blocks that are still suspicious (a brushed block is left as plain sand). */
    void restore(World world, NestRecord rec) {
        removeSigns(world, rec);
        for (int i = 0; i < rec.positions.size(); i++) {
            int[] p = rec.positions.get(i);
            Block block = world.getBlockAt(p[0], p[1], p[2]);
            Material t = block.getType();
            if (t == Material.SUSPICIOUS_SAND || t == Material.SUSPICIOUS_GRAVEL) {
                BlockData data = Bukkit.createBlockData(rec.originals.get(i));
                block.setBlockData(data, false);
            }
        }
    }

    /** Admin removal: loads the chunks if needed, puts the ground back and forgets the nest. */
    boolean remove(NestRecord rec) {
        World world = Bukkit.getWorld(rec.world);
        if (world == null) {
            return false;
        }
        for (int[] p : rec.positions) {
            world.getChunkAt(Math.floorDiv(p[0], 16), Math.floorDiv(p[2], 16));
        }
        restore(world, rec);
        plugin.nestStore().remove(rec.id);
        plugin.nestStore().flushIfDirty();
        return true;
    }

    /**
     * Takes every nest away (the ground goes back) and tries to lay a new one in the same chunk of each, so nests stay
     * spread the way they were but are new: new spots, new finds, new eggs. Returns {removed, placed}. Admin only: it
     * loads the chunks involved, nine around each nest.
     */
    int[] replaceAll() {
        int removed = 0;
        int placed = 0;
        for (NestRecord old : new ArrayList<>(plugin.nestStore().all())) {
            World world = Bukkit.getWorld(old.world);
            if (world == null) {
                continue;
            }
            int cx = Math.floorDiv(old.x, 16);
            int cz = Math.floorDiv(old.z, 16);
            if (remove(old)) {
                removed++;
            }
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    world.getChunkAt(cx + dx, cz + dz);
                }
            }
            for (int i = 0; i < SPOT_TRIES * 3; i++) {
                NestPlanner.Outcome o = tryRandomSpot(world, cx, cz);
                if (o.ok()) {
                    log(place(world, o.plan()));
                    placed++;
                    break;
                }
            }
        }
        plugin.nestStore().flushIfDirty();
        return new int[] {removed, placed};
    }

    private static boolean chunksLoaded(World world, NestRecord rec) {
        List<int[]> seen = new ArrayList<>();
        for (int[] p : rec.positions) {
            int cx = Math.floorDiv(p[0], 16);
            int cz = Math.floorDiv(p[2], 16);
            boolean dup = false;
            for (int[] s : seen) {
                if (s[0] == cx && s[1] == cz) {
                    dup = true;
                    break;
                }
            }
            if (!dup) {
                seen.add(new int[] {cx, cz});
                if (!world.isChunkLoaded(cx, cz)) {
                    return false;
                }
            }
        }
        return true;
    }
}
