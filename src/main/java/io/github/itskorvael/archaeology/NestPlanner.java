package io.github.itskorvael.archaeology;

import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Decides whether a nest can go at a spot and, if so, what it holds. Nothing here changes the world. The rules are
 * checked cheapest first and the first one that fails is returned as the reason, so an admin can see why a spot was
 * rejected (/nests here).
 */
final class NestPlanner {
    static final int REGION = 512;

    /** What a nest would place. The egg item (if any) is built at placement, when the nest's id is known. */
    static final class Plan {
        String type;
        /** "sand" (nest in sandy ground) or "soil" (pocket in ordinary ground). */
        String kind;
        boolean egg;
        int eggIndex = -1;
        final List<int[]> positions = new ArrayList<>();
        final List<BlockData> originals = new ArrayList<>();
        /** One item per block; null at the egg's index. */
        final List<ItemStack> items = new ArrayList<>();
    }

    record Outcome(Plan plan, String reason) {
        boolean ok() {
            return plan != null;
        }
    }

    static final String NEIGHBOUR_NOT_LOADED = "a neighbouring chunk is not loaded";

    private static final Set<String> BUILT_EXACT = Set.of("IRON_BLOCK", "GOLD_BLOCK", "DIAMOND_BLOCK", "EMERALD_BLOCK",
            "LAPIS_BLOCK", "REDSTONE_BLOCK", "COAL_BLOCK", "BOOKSHELF", "CRAFTING_TABLE", "FURNACE", "SMOKER",
            "BLAST_FURNACE", "ANVIL", "BEACON", "CAULDRON", "COMPOSTER", "LOOM", "STONECUTTER", "GRINDSTONE", "CAMPFIRE",
            "SOUL_CAMPFIRE", "SCAFFOLDING", "FLOWER_POT", "HOPPER", "DISPENSER", "DROPPER", "OBSERVER", "PISTON",
            "STICKY_PISTON", "LEVER", "LADDER", "TNT", "JUKEBOX", "NOTE_BLOCK", "BARREL", "CHEST", "TRAPPED_CHEST",
            "ENDER_CHEST", "ENCHANTING_TABLE", "BREWING_STAND", "LECTERN", "SMITHING_TABLE", "FLETCHING_TABLE",
            "CARTOGRAPHY_TABLE", "SEA_LANTERN", "GLOWSTONE", "SHROOMLIGHT", "FARMLAND", "DIRT_PATH", "HAY_BLOCK", "WHEAT",
            "CARROTS", "POTATOES", "BEETROOTS", "MELON_STEM", "PUMPKIN_STEM", "ATTACHED_MELON_STEM",
            "ATTACHED_PUMPKIN_STEM", "BEEHIVE");

    private static final List<String> BUILT_TOKENS = List.of("PLANKS", "BRICK", "GLASS", "TORCH", "LANTERN", "DOOR",
            "FENCE", "STAIRS", "SLAB", "_WALL", "RAIL", "SIGN", "WOOL", "CARPET", "CONCRETE", "POLISHED_", "SMOOTH_",
            "CUT_", "CHISELED", "GLAZED_TERRACOTTA", "PRESSURE_PLATE", "BUTTON", "REDSTONE_", "BANNER", "_HEAD",
            "_SKULL", "SHULKER_BOX", "COPPER_BLOCK", "_GATE", "TRAPDOOR");

    private final ArchaeologyPlugin plugin;
    private final NestSettings s;

    NestPlanner(ArchaeologyPlugin plugin, NestSettings settings) {
        this.plugin = plugin;
        this.s = settings;
    }

    /** True for blocks a player makes (planks, bricks, glass, workstations, rails...), as opposed to terrain. */
    static boolean isBuilt(Material m) {
        String n = m.name();
        if (BUILT_EXACT.contains(n) || n.endsWith("_BED")) {
            return true;
        }
        for (String t : BUILT_TOKENS) {
            if (n.contains(t)) {
                return true;
            }
        }
        return false;
    }

    /** 1 for sand (suspicious sand), 2 for gravel (suspicious gravel), 0 for anything else. */
    static int family(Material m) {
        if (m == Material.SAND || m == Material.RED_SAND) {
            return 1;
        }
        return m == Material.GRAVEL ? 2 : 0;
    }

    /**
     * Checks one spot.
     *
     * @param admin true when an admin asks (/nests here): the "player nearby" rule is skipped, since the admin is
     *              standing there
     */
    Outcome tryAt(World world, int x, int z, boolean admin) {
        Random rnd = ThreadLocalRandom.current();
        if (!world.isChunkLoaded(Math.floorDiv(x, 16), Math.floorDiv(z, 16))) {
            return no("the chunk is not loaded");
        }

        // surface and biome. Sandy ground gives a nest, ordinary soil gives a pocket (if soil nests are on)
        int top = world.getHighestBlockYAt(x, z, HeightMap.OCEAN_FLOOR);
        Material topType = world.getBlockAt(x, top, z).getType();
        boolean sandy = family(topType) != 0;
        boolean soil = !sandy && s.soilEnabled && s.soilSurface.contains(topType);
        if (!sandy && !soil) {
            return no("the surface is " + topType + ", not sand or gravel" + (s.soilEnabled ? " or a nest soil" : ""));
        }
        if (world.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING) != top) {
            return no("something covers the spot (water, a roof or leaves)");
        }
        String biome = world.getBiome(x, top, z).getKey().getKey();
        if (!(sandy ? s.biomes : s.soilBiomes).contains(biome)) {
            return no("the biome " + biome + " is not in the " + (sandy ? "nest" : "soil nest") + " biome list");
        }

        // spacing and caps
        String wn = world.getName();
        NestStore store = plugin.nestStore();
        int minBetween = s.minDistanceBetween;
        for (NestRecord r : store.all()) {
            if (!r.world.equals(wn)) {
                continue;
            }
            if (r.chunkX() == Math.floorDiv(x, 16) && r.chunkZ() == Math.floorDiv(z, 16)) {
                return no("this chunk already has a nest");
            }
            long dx = r.x - x;
            long dz = r.z - z;
            if (dx * dx + dz * dz < (long) minBetween * minBetween) {
                return no("another nest (#" + r.id + ") is closer than " + minBetween + " blocks");
            }
        }
        List<NestRecord> region = store.inRegion(wn, x, z);
        if (region.size() >= s.maxUnbrushedPerRegion) {
            return no("this region already has " + region.size() + " unbrushed nests (limit " + s.maxUnbrushedPerRegion + ")");
        }
        if (store.count(wn) >= s.maxUnbrushedWorld) {
            return no("the world already has " + store.count(wn) + " unbrushed nests (limit " + s.maxUnbrushedWorld + ")");
        }
        Location spawn = world.getSpawnLocation();
        if (Math.hypot(spawn.getX() - x, spawn.getZ() - z) < s.minDistanceFromSpawn) {
            return no("it is within " + s.minDistanceFromSpawn + " blocks of the world spawn");
        }
        int margin = s.minDistanceFromRuin;
        for (RuinRecord rr : plugin.store().all()) {
            if (rr.world.equals(wn) && x >= rr.min[0] - margin && x <= rr.max[0] + margin
                    && z >= rr.min[2] - margin && z <= rr.max[2] + margin) {
                return no("it is inside or within " + margin + " blocks of ruin #" + rr.id);
            }
        }
        if (!admin) {
            for (Player p : world.getPlayers()) {
                if (Math.hypot(p.getLocation().getX() - x, p.getLocation().getZ() - z) < s.minDistanceFromPlayer) {
                    return no("a player is within " + s.minDistanceFromPlayer + " blocks");
                }
            }
        }
        if (!plugin.seasonGate().allows(s, wn)) {
            return no("it is not a season in which nests appear");
        }

        // the ground: the centre block, then the cluster
        int depth = s.depthMin + rnd.nextInt(s.depthMax - s.depthMin + 1);
        int layerY = top - depth;
        if (layerY <= world.getMinHeight() + 2) {
            return no("the ground is too thin here");
        }
        Material layer = world.getBlockAt(x, layerY, z).getType();
        int fam = family(layer);
        if (sandy ? fam == 0 : !s.soilGround.contains(layer)) {
            return no("the ground " + depth + " blocks down is " + layer + ", not " + (sandy ? "natural sand or gravel" : "a nest soil"));
        }
        if (!cellOk(world, x, z, layerY, soil, fam)) {
            return no("the spot has no covered, supported block of the right ground at that depth");
        }
        List<int[]> cells = new ArrayList<>();
        cells.add(new int[] {x, z});
        List<int[]> around = new ArrayList<>();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx != 0 || dz != 0) {
                    around.add(new int[] {x + dx, z + dz});
                }
            }
        }
        Collections.shuffle(around, rnd);
        int want = s.blocksMin + rnd.nextInt(s.blocksMax - s.blocksMin + 1);
        for (int[] c : around) {
            if (cells.size() >= want) {
                break;
            }
            if (cellOk(world, c[0], c[1], layerY, soil, fam)) {
                cells.add(c);
            }
        }
        if (cells.size() < s.blocksMin) {
            return no("only " + cells.size() + " blocks fit here, fewer than the minimum " + s.blocksMin);
        }

        // no built blocks near (so a nest never ends up in someone's base)
        int r = s.clearRadius;
        int y0 = Math.max(world.getMinHeight(), layerY - 3);
        int y1 = Math.min(world.getMaxHeight() - 1, top + 6);
        for (int cx = Math.floorDiv(x - r, 16); cx <= Math.floorDiv(x + r, 16); cx++) {
            for (int cz = Math.floorDiv(z - r, 16); cz <= Math.floorDiv(z + r, 16); cz++) {
                if (!world.isChunkLoaded(cx, cz)) {
                    return no(NEIGHBOUR_NOT_LOADED);
                }
            }
        }
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                for (int y = y0; y <= y1; y++) {
                    Material m = world.getBlockAt(x + dx, y, z + dz).getType();
                    if (isBuilt(m)) {
                        return no("a built block (" + m + ") is within " + r + " blocks");
                    }
                }
            }
        }

        // what it holds
        Plan plan = new Plan();
        plan.kind = soil ? "soil" : "sand";
        plan.type = soil ? s.soilType : fam == 1 ? "sand" : "gravel";
        long unfound = 0;
        for (NestRecord rec : region) {
            if (rec.egg) {
                unfound++;
            }
        }
        if (s.eggMaxUnfoundPerRegion > 0 && unfound < s.eggMaxUnfoundPerRegion && rnd.nextDouble() < Math.min(1.0, (soil ? s.soilEggChance : s.eggChance) * plugin.seasonGate().eggMultiplier(s, wn))) {
            plan.egg = true;
            plan.eggIndex = rnd.nextInt(cells.size());
        }
        for (int i = 0; i < cells.size(); i++) {
            int[] c = cells.get(i);
            plan.positions.add(new int[] {c[0], layerY, c[1]});
            plan.originals.add(world.getBlockAt(c[0], layerY, c[1]).getBlockData());
            ItemStack find = null;
            if (i != plan.eggIndex) {
                find = s.fragmentsEnabled && rnd.nextDouble() < s.fragmentChance
                        ? plugin.eggshellFragment().create(1) : rollLoot(rnd);
            }
            plan.items.add(find);
        }
        return new Outcome(plan, null);
    }

    /**
     * A cell is usable if its own surface and the block at nest depth are the right ground (sand or gravel for a sand
     * nest, a soil from the lists for a pocket), with solid cover above and solid ground below.
     */
    private boolean cellOk(World world, int x, int z, int layerY, boolean soil, int fam) {
        if (!world.isChunkLoaded(Math.floorDiv(x, 16), Math.floorDiv(z, 16))) {
            return false;
        }
        int t = world.getHighestBlockYAt(x, z, HeightMap.OCEAN_FLOOR);
        int d = t - layerY;
        if (d < s.depthMin || d > s.depthMax) {
            return false;
        }
        if (world.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING) != t) {
            return false;
        }
        Material surface = world.getBlockAt(x, t, z).getType();
        Material layer = world.getBlockAt(x, layerY, z).getType();
        if (soil) {
            if (!s.soilSurface.contains(surface) || !s.soilGround.contains(layer)) {
                return false;
            }
        } else if (family(surface) == 0 || family(layer) != fam) {
            return false;
        }
        Block above = world.getBlockAt(x, layerY + 1, z);
        Block below = world.getBlockAt(x, layerY - 1, z);
        return above.getType().isSolid() && !above.isLiquid() && below.getType().isSolid() && !below.isLiquid();
    }

    private ItemStack rollLoot(Random rnd) {
        int total = 0;
        for (Town.Rarity r : Town.Rarity.values()) {
            total += s.loot.get(r).isEmpty() ? 0 : s.rarityWeights.get(r);
        }
        Town.Rarity chosen = Town.Rarity.COMMON;
        if (total > 0) {
            int n = rnd.nextInt(total);
            for (Town.Rarity r : Town.Rarity.values()) {
                n -= s.loot.get(r).isEmpty() ? 0 : s.rarityWeights.get(r);
                if (n < 0) {
                    chosen = r;
                    break;
                }
            }
        }
        Weighted<LootEntry> pool = s.loot.get(chosen);
        if (pool.isEmpty()) {
            pool = s.loot.get(Town.Rarity.COMMON);
        }
        return pool.pick(rnd).create(rnd, null, null);
    }

    private static Outcome no(String reason) {
        return new Outcome(null, reason);
    }
}
