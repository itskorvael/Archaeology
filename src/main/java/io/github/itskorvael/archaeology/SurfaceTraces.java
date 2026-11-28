package io.github.itskorvael.archaeology;

import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.configuration.ConfigurationSection;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.IntBinaryOperator;

/**
 * Surface traces: a few small, subtle signs above a buried ruin, so a sharp-eyed player can tell something lies under
 * the ground (a broken pillar top, a weathered stone set into the grass, a bare patch, the ring of a well). They are
 * planned once, together with the ruin, and become ordinary cells of its plan, so the saved snapshot covers them and
 * /ruin undo puts the ground back exactly as it was.
 */
final class SurfaceTraces {
    /** The most traces one main ruin may have, and the most one outlying site may have. */
    static final int MAX_MAIN = 6;
    static final int MAX_SITE = 2;

    enum Kind {
        PILLAR, STONE, PATCH,
        /** Wells only: part of the stone ring of the shaft. */
        RING,
        /** Watchtowers only: the broken stump of the tower wall. */
        STUMP,
        /** Graveyards only: a short row of headstones. */
        HEADSTONE,
        /** Cellars only: a small rectangle of the floor, like an old hatch. */
        HATCH;

        /** The shape a trace belongs to, or null for the ones every shape can have. */
        Town.Shape shape() {
            return switch (this) {
                case RING -> Town.Shape.WELL;
                case STUMP -> Town.Shape.WATCHTOWER;
                case HEADSTONE -> Town.Shape.GRAVEYARD;
                case HATCH -> Town.Shape.CELLAR;
                default -> null;
            };
        }
    }

    /** One kind of trace: its weight in the list, a size range (pillar height, patch blocks), and where its blocks come from. */
    record Type(Kind kind, int weight, int min, int max, String role, List<Material> mix) {}

    /** The settings for one town (or the defaults for all towns). */
    static final class Config {
        boolean enabled = true;
        double chance = 0.8;
        int countMin = 2;
        int countMax = 4;
        double siteChance = 0.6;
        int siteCountMin = 1;
        int siteCountMax = 2;
        List<Type> types = defaultTypes();

        Config copy() {
            Config c = new Config();
            c.enabled = enabled;
            c.chance = chance;
            c.countMin = countMin;
            c.countMax = countMax;
            c.siteChance = siteChance;
            c.siteCountMin = siteCountMin;
            c.siteCountMax = siteCountMax;
            c.types = types;
            return c;
        }
    }

    static List<Type> defaultTypes() {
        return List.of(
                new Type(Kind.PILLAR, 5, 2, 3, "wall", List.of()),
                new Type(Kind.STONE, 4, 1, 1, "rubble", List.of()),
                new Type(Kind.PATCH, 2, 3, 5, "floor", List.of(Material.GRAVEL, Material.COARSE_DIRT)),
                new Type(Kind.RING, 6, 1, 1, "wall", List.of()));
    }

    /** The trace a shape has of its own, added when a town's types list does not name one (weight 6). */
    static Type shapeType(Town.Shape shape) {
        return switch (shape) {
            case WELL -> new Type(Kind.RING, 6, 1, 1, "wall", List.of());
            case WATCHTOWER -> new Type(Kind.STUMP, 6, 1, 1, "wall", List.of());
            case GRAVEYARD -> new Type(Kind.HEADSTONE, 6, 1, 1, "wall", List.of());
            case CELLAR -> new Type(Kind.HATCH, 6, 1, 1, "floor", List.of());
            default -> null;
        };
    }

    /**
     * Reads a surface-traces section on top of base (the defaults, or the global section for a town). A null section
     * gives a copy of base. Problems are added to errors.
     */
    static Config parse(ConfigurationSection s, Config base, String where, List<String> errors) {
        Config c = base.copy();
        if (s == null) {
            return c;
        }
        c.enabled = s.getBoolean("enabled", c.enabled);
        c.chance = s.getDouble("chance", c.chance);
        c.countMin = s.getInt("count.min", c.countMin);
        c.countMax = s.getInt("count.max", c.countMax);
        c.siteChance = s.getDouble("site-chance", c.siteChance);
        c.siteCountMin = s.getInt("site-count.min", c.siteCountMin);
        c.siteCountMax = s.getInt("site-count.max", c.siteCountMax);
        if (c.chance < 0 || c.chance > 1 || c.siteChance < 0 || c.siteChance > 1) {
            errors.add(where + ": chance and site-chance must be between 0 and 1");
        }
        if (c.countMin < 0 || c.countMax < c.countMin || c.countMax > MAX_MAIN) {
            errors.add(where + ".count: need 0 <= min <= max <= " + MAX_MAIN);
        }
        if (c.siteCountMin < 0 || c.siteCountMax < c.siteCountMin || c.siteCountMax > MAX_SITE) {
            errors.add(where + ".site-count: need 0 <= min <= max <= " + MAX_SITE);
        }
        if (s.isSet("types")) {
            List<Type> types = new ArrayList<>();
            for (Map<?, ?> m : s.getMapList("types")) {
                Type t = parseType(m, where + ".types", errors);
                if (t != null) {
                    types.add(t);
                }
            }
            if (types.isEmpty()) {
                errors.add(where + ".types: needs at least one trace type with a weight above 0");
            }
            c.types = types;
        }
        return c;
    }

    private static Type parseType(Map<?, ?> m, String where, List<String> errors) {
        Object name = m.get("type");
        Kind kind;
        try {
            kind = Kind.valueOf(String.valueOf(name).toUpperCase(Locale.ROOT).replace('-', '_'));
        } catch (IllegalArgumentException e) {
            errors.add(where + ": unknown trace type '" + name + "' (use pillar, stone, patch or ring)");
            return null;
        }
        int weight = m.get("weight") instanceof Number n ? n.intValue() : 1;
        if (weight <= 0) {
            return null;
        }
        int[] range = kind == Kind.PILLAR ? new int[] {1, 2} : kind == Kind.PATCH ? new int[] {2, 5} : new int[] {1, 1};
        Object size = kind == Kind.PILLAR ? m.get("height") : m.get("size");
        if (size != null) {
            String text = String.valueOf(size).trim();
            try {
                int dash = text.indexOf('-', 1);
                if (dash > 0) {
                    range = new int[] {Integer.parseInt(text.substring(0, dash).trim()), Integer.parseInt(text.substring(dash + 1).trim())};
                } else {
                    int v = Integer.parseInt(text);
                    range = new int[] {v, v};
                }
            } catch (NumberFormatException e) {
                errors.add(where + ": '" + size + "' is not a number or a range like 1-2");
                return null;
            }
        }
        int cap = kind == Kind.PILLAR ? 3 : 8;
        if (range[0] < 1 || range[1] < range[0] || range[1] > cap) {
            errors.add(where + ": the " + kind.name().toLowerCase(Locale.ROOT) + " size must be between 1 and " + cap);
            return null;
        }
        String role = m.get("role") == null ? (kind == Kind.PATCH ? "floor" : kind == Kind.STONE ? "rubble" : "wall")
                : String.valueOf(m.get("role"));
        List<Material> mix = new ArrayList<>();
        if (m.get("mix") instanceof List<?> list) {
            for (Object o : list) {
                Material mat = Material.matchMaterial(String.valueOf(o));
                if (mat == null || !mat.isBlock()) {
                    errors.add(where + ": mix: '" + o + "' is not a block");
                } else {
                    mix.add(mat);
                }
            }
        } else if (kind == Kind.PATCH) {
            mix.add(Material.GRAVEL);
            mix.add(Material.COARSE_DIRT);
        }
        return new Type(kind, weight, range[0], range[1], role.toLowerCase(Locale.ROOT), mix);
    }

    // ------------------------------------------------------------------ planning

    /** The blocks to change (position to new block) and a line for each trace: "kind x y z". */
    static final class Result {
        final Map<RuinPlanner.Pos, BlockData> blocks = new LinkedHashMap<>();
        final List<String> traces = new ArrayList<>();
        /** Why there are none or fewer than wanted, for the log. */
        String note = "";
    }

    /**
     * Plans the traces of one ruin. Traces only go in columns that have a block of the ruin under them, on natural ground
     * with clear air above (never water), and never on a block the ruin itself changes. Everything is drawn from the
     * ruin's seed, so the same seed gives the same traces.
     */
    static Result plan(World world, Town town, RuinPlanner.Plan plan, int cx, int cz, long seed, IntBinaryOperator ground) {
        Result out = new Result();
        Config cfg = town.traces;
        if (cfg == null || !cfg.enabled) {
            return out;
        }
        Random rnd = new Random(seed ^ 0x7F4A7C15D1B5E3A9L);
        boolean site = town.site;
        if (rnd.nextDouble() >= (site ? cfg.siteChance : cfg.chance)) {
            out.note = "the chance roll said none";
            return out;
        }
        int lo = site ? cfg.siteCountMin : cfg.countMin;
        int hi = Math.min(site ? cfg.siteCountMax : cfg.countMax, site ? MAX_SITE : MAX_MAIN);
        if (hi < lo || hi <= 0) {
            return out;
        }
        int want = lo + rnd.nextInt(hi - lo + 1);

        List<Type> types = new ArrayList<>(cfg.types);
        Type own = shapeType(town.shape);
        if (own != null && types.stream().noneMatch(t -> t.kind() == own.kind())) {
            types.add(own);
        }
        Weighted<Type> usable = new Weighted<>();
        for (Type t : types) {
            if (t.kind().shape() != null && t.kind().shape() != town.shape) {
                continue;
            }
            Weighted<Material> pool = town.pool(t.role());
            if (pool == null || pool.isEmpty()) {
                continue;
            }
            usable.add(t, t.weight());
        }
        if (usable.isEmpty()) {
            out.note = "no trace type fits this town and shape";
            return out;
        }

        Set<Long> footprint = new LinkedHashSet<>();
        for (RuinPlanner.Pos p : plan.cells.keySet()) {
            footprint.add(key(p.x(), p.z()));
        }
        List<long[]> columns = new ArrayList<>();
        for (long k : footprint) {
            columns.add(new long[] {(int) (k >> 32), (int) k});
        }
        Builder b = new Builder(world, town, plan, footprint, ground, rnd, out, cx, cz);
        Set<Kind> done = new LinkedHashSet<>();
        for (int i = 0; i < want; i++) {
            for (int attempt = 0; attempt < 16; attempt++) {
                Type t = usable.pick(rnd);
                if (t.kind().shape() != null && done.contains(t.kind())) {
                    continue;
                }
                long[] col = columns.get(rnd.nextInt(columns.size()));
                if (b.tryTrace(t, (int) col[0], (int) col[1])) {
                    done.add(t.kind());
                    break;
                }
            }
        }
        out.note = "wanted " + want + ", placed " + out.traces.size() + "; columns rejected: not natural ground " + b.notGround
                + " (" + b.groundSeen + "), air above not clear " + b.notClear + " (" + b.clearSeen + "), liquid " + b.liquid;
        return out;
    }

    private static long key(int x, int z) {
        return ((long) x << 32) | (z & 0xFFFFFFFFL);
    }

    /** A cracked or mossy form of a building stone, where there is one; the block itself otherwise. */
    static Material weather(Material m, Random r) {
        boolean mossy = r.nextBoolean();
        return switch (m) {
            case STONE_BRICKS -> mossy ? Material.MOSSY_STONE_BRICKS : Material.CRACKED_STONE_BRICKS;
            case COBBLESTONE -> Material.MOSSY_COBBLESTONE;
            case DEEPSLATE_BRICKS -> Material.CRACKED_DEEPSLATE_BRICKS;
            case DEEPSLATE_TILES -> Material.CRACKED_DEEPSLATE_TILES;
            case NETHER_BRICKS -> Material.CRACKED_NETHER_BRICKS;
            case POLISHED_BLACKSTONE_BRICKS -> Material.CRACKED_POLISHED_BLACKSTONE_BRICKS;
            default -> m;
        };
    }

    /** Natural ground a trace may replace or stand on. */
    static boolean isGround(Material m) {
        return switch (m) {
            case GRASS_BLOCK, DIRT, COARSE_DIRT, PODZOL, ROOTED_DIRT, MYCELIUM, MUD, MOSS_BLOCK, CLAY, GRAVEL, SNOW_BLOCK -> true;
            default -> Tag.SAND.isTagged(m) || Tag.BASE_STONE_OVERWORLD.isTagged(m) || Tag.TERRACOTTA.isTagged(m);
        };
    }

    /** Air or a small plant: nothing that is built, grown into a tree or liquid. */
    private static boolean clear(Block b) {
        Material m = b.getType();
        if (m == Material.WATER || m == Material.LAVA || b.isLiquid()) {
            return false;
        }
        if (b.getBlockData() instanceof org.bukkit.block.data.Waterlogged w && w.isWaterlogged()) {
            return false;
        }
        return m.isAir() || m == Material.SHORT_GRASS || m == Material.TALL_GRASS || m == Material.FERN
                || m == Material.LARGE_FERN || m == Material.DEAD_BUSH || m == Material.SNOW || Tag.FLOWERS.isTagged(m);
    }

    private static final class Builder {
        private final World world;
        private final Town town;
        private final RuinPlanner.Plan plan;
        private final Set<Long> footprint;
        private final IntBinaryOperator ground;
        private final Random rnd;
        private final Result out;
        private final int cx;
        private final int cz;
        private final List<int[]> anchors = new ArrayList<>();
        private final Set<Long> usedColumns = new LinkedHashSet<>();
        int notGround;
        int notClear;
        int liquid;
        final Set<Material> groundSeen = new LinkedHashSet<>();
        final Set<Material> clearSeen = new LinkedHashSet<>();

        Builder(World world, Town town, RuinPlanner.Plan plan, Set<Long> footprint, IntBinaryOperator ground, Random rnd,
                Result out, int cx, int cz) {
            this.world = world;
            this.town = town;
            this.plan = plan;
            this.footprint = footprint;
            this.ground = ground;
            this.rnd = rnd;
            this.out = out;
            this.cx = cx;
            this.cz = cz;
        }

        /** The ground height of a column if a trace may use it (natural ground, clear air above, not used yet), else -1. */
        private int usable(int x, int z, int clearAbove) {
            if (!footprint.contains(key(x, z)) || usedColumns.contains(key(x, z))) {
                return -1;
            }
            int y = ground.applyAsInt(x, z);
            if (!isGround(world.getBlockAt(x, y, z).getType())) {
                notGround++;
                if (groundSeen.size() < 4) {
                    groundSeen.add(world.getBlockAt(x, y, z).getType());
                }
                return -1;
            }
            for (int dy = 1; dy <= clearAbove; dy++) {
                if (!clear(world.getBlockAt(x, y + dy, z))) {
                    notClear++;
                    if (clearSeen.size() < 4) {
                        clearSeen.add(world.getBlockAt(x, y + dy, z).getType());
                    }
                    return -1;
                }
            }
            // water or lava one block higher means this is a shore or a pond: never a trace over it
            Block over = world.getBlockAt(x, y + clearAbove + 1, z);
            if (over.isLiquid() || over.getType() == Material.WATER) {
                liquid++;
                return -1;
            }
            return y;
        }

        private boolean farFromOthers(int x, int z) {
            for (int[] a : anchors) {
                if (Math.max(Math.abs(a[0] - x), Math.abs(a[1] - z)) < 3) {
                    return false;
                }
            }
            return true;
        }

        private boolean free(int x, int y, int z) {
            RuinPlanner.Pos p = new RuinPlanner.Pos(x, y, z);
            return !plan.cells.containsKey(p) && !out.blocks.containsKey(p);
        }

        private void set(int x, int y, int z, Material m) {
            out.blocks.put(new RuinPlanner.Pos(x, y, z), m.createBlockData());
        }

        /** A small plant on top of a replaced ground block would be left floating: take it (and a tall plant's top half) away. */
        private void clearPlants(int x, int y, int z) {
            for (int dy = 1; dy <= 2; dy++) {
                Block b = world.getBlockAt(x, y + dy, z);
                if (!b.getType().isAir() && clear(b) && free(x, y + dy, z)) {
                    set(x, y + dy, z, Material.AIR);
                }
            }
        }

        private Material poolPick(String role) {
            Weighted<Material> w = town.pool(role);
            return w.pick(rnd);
        }

        boolean tryTrace(Type t, int x, int z) {
            return switch (t.kind()) {
                case PILLAR -> pillar(t, x, z);
                case STONE -> stone(t, x, z);
                case PATCH -> patch(t, x, z);
                case RING -> ring(t);
                case STUMP -> stump(t);
                case HEADSTONE -> headstones(t, x, z);
                case HATCH -> hatch(t, x, z);
            };
        }

        private boolean pillar(Type t, int x, int z) {
            int h = t.min() + rnd.nextInt(t.max() - t.min() + 1);
            int y = usable(x, z, h);
            if (y < 0 || !farFromOthers(x, z)) {
                return false;
            }
            for (int dy = 1; dy <= h; dy++) {
                if (!free(x, y + dy, z)) {
                    return false;
                }
            }
            Material m = poolPick(t.role());
            clearPlants(x, y, z);
            for (int dy = 1; dy <= h; dy++) {
                // the top is the broken end: weathered where the stone has a cracked or mossy form
                set(x, y + dy, z, dy == h ? weather(m, rnd) : m);
            }
            usedColumns.add(key(x, z));
            anchors.add(new int[] {x, z});
            out.traces.add("pillar " + x + " " + (y + 1) + " " + z);
            return true;
        }

        /** A boulder: one weathered block standing on the ground, and half the time a second beside it. */
        private boolean stone(Type t, int x, int z) {
            int y = usable(x, z, 1);
            if (y < 0 || !farFromOthers(x, z) || !free(x, y + 1, z)) {
                return false;
            }
            Material m = poolPick(t.role());
            clearPlants(x, y, z);
            set(x, y + 1, z, weather(m, rnd));
            usedColumns.add(key(x, z));
            if (rnd.nextBoolean()) {
                int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
                int[] d = dirs[rnd.nextInt(4)];
                int y2 = usable(x + d[0], z + d[1], 1);
                if (y2 >= 0 && free(x + d[0], y2 + 1, z + d[1])) {
                    clearPlants(x + d[0], y2, z + d[1]);
                    set(x + d[0], y2 + 1, z + d[1], weather(m, rnd));
                    usedColumns.add(key(x + d[0], z + d[1]));
                }
            }
            anchors.add(new int[] {x, z});
            out.traces.add("stone " + x + " " + y + " " + z);
            return true;
        }

        private boolean patch(Type t, int x, int z) {
            int target = t.min() + rnd.nextInt(t.max() - t.min() + 1);
            if (!farFromOthers(x, z) || usable(x, z, 1) < 0) {
                return false;
            }
            List<int[]> cells = new ArrayList<>();
            Set<Long> taken = new LinkedHashSet<>();
            List<int[]> frontier = new ArrayList<>();
            frontier.add(new int[] {x, z});
            taken.add(key(x, z));
            int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
            while (!frontier.isEmpty() && cells.size() < target) {
                int[] c = frontier.remove(rnd.nextInt(frontier.size()));
                int y = usable(c[0], c[1], 1);
                if (y < 0 || !free(c[0], y, c[1])) {
                    continue;
                }
                cells.add(new int[] {c[0], y, c[1]});
                for (int[] d : dirs) {
                    long k = key(c[0] + d[0], c[1] + d[1]);
                    if (taken.add(k)) {
                        frontier.add(new int[] {c[0] + d[0], c[1] + d[1]});
                    }
                }
            }
            if (cells.size() < t.min()) {
                return false;
            }
            for (int[] c : cells) {
                Material m = t.mix().isEmpty() || rnd.nextBoolean() ? poolPick(t.role()) : t.mix().get(rnd.nextInt(t.mix().size()));
                set(c[0], c[1], c[2], m);
                clearPlants(c[0], c[1], c[2]);
                usedColumns.add(key(c[0], c[2]));
            }
            anchors.add(new int[] {x, z});
            out.traces.add("patch " + x + " " + cells.get(0)[1] + " " + z);
            return true;
        }

        /** The broken stump of a watchtower's wall: part of a circle round its middle, one or two blocks high, weathered. */
        private boolean stump(Type t) {
            List<int[]> cells = new ArrayList<>();
            for (int dx = -4; dx <= 4; dx++) {
                for (int dz = -4; dz <= 4; dz++) {
                    double d = Math.hypot(dx, dz);
                    if (d < 2.0 || d > 3.6 || rnd.nextDouble() >= 0.5) {
                        continue;
                    }
                    int y = usable(cx + dx, cz + dz, 2);
                    if (y >= 0 && free(cx + dx, y + 1, cz + dz)) {
                        cells.add(new int[] {cx + dx, y, cz + dz});
                    }
                }
            }
            if (cells.size() < 3) {
                return false;
            }
            for (int[] c : cells) {
                Material m = poolPick(t.role());
                clearPlants(c[0], c[1], c[2]);
                set(c[0], c[1] + 1, c[2], weather(m, rnd));
                if (rnd.nextBoolean()) {
                    set(c[0], c[1] + 2, c[2], weather(m, rnd));
                }
                usedColumns.add(key(c[0], c[2]));
            }
            anchors.add(new int[] {cx, cz});
            out.traces.add("stump " + cx + " " + cells.get(0)[1] + " " + cz);
            return true;
        }

        /** A short row of headstones: two to four single weathered blocks standing in a line, two blocks apart. */
        private boolean headstones(Type t, int x, int z) {
            boolean alongX = rnd.nextBoolean();
            int n = 2 + rnd.nextInt(3);
            List<int[]> cells = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                int hx = alongX ? x + i * 2 : x;
                int hz = alongX ? z : z + i * 2;
                int y = usable(hx, hz, 2);
                if (y >= 0 && free(hx, y + 1, hz)) {
                    cells.add(new int[] {hx, y, hz});
                }
            }
            if (cells.size() < 2 || !farFromOthers(x, z)) {
                return false;
            }
            for (int[] c : cells) {
                clearPlants(c[0], c[1], c[2]);
                set(c[0], c[1] + 1, c[2], weather(poolPick(t.role()), rnd));
                usedColumns.add(key(c[0], c[2]));
            }
            anchors.add(new int[] {x, z});
            out.traces.add("headstone " + x + " " + cells.get(0)[1] + " " + z);
            return true;
        }

        /** A cellar's hatch: a 2x2 rectangle of the floor block set into the ground, with one block of wall standing at a corner. */
        private boolean hatch(Type t, int x, int z) {
            List<int[]> cells = new ArrayList<>();
            for (int dx = 0; dx <= 1; dx++) {
                for (int dz = 0; dz <= 1; dz++) {
                    int y = usable(x + dx, z + dz, 1);
                    if (y < 0 || !free(x + dx, y, z + dz)) {
                        return false;
                    }
                    cells.add(new int[] {x + dx, y, z + dz});
                }
            }
            if (!farFromOthers(x, z)) {
                return false;
            }
            for (int[] c : cells) {
                set(c[0], c[1], c[2], poolPick(t.role()));
                clearPlants(c[0], c[1], c[2]);
                usedColumns.add(key(c[0], c[2]));
            }
            int[] corner = cells.get(rnd.nextInt(4));
            set(corner[0], corner[1] + 1, corner[2], weather(poolPick("wall"), rnd));
            anchors.add(new int[] {x, z});
            out.traces.add("hatch " + x + " " + cells.get(0)[1] + " " + z);
            return true;
        }

        /** The ring of a well: part of the ring of stone around the shaft, with gaps, mostly one block high. */
        private boolean ring(Type t) {
            List<int[]> cells = new ArrayList<>();
            for (int dx = -3; dx <= 3; dx++) {
                for (int dz = -3; dz <= 3; dz++) {
                    double d = Math.hypot(dx, dz);
                    if (d <= 1.6 || d > 2.6 || rnd.nextDouble() >= 0.65) {
                        continue;
                    }
                    int y = usable(cx + dx, cz + dz, 1);
                    if (y >= 0 && free(cx + dx, y, cz + dz)) {
                        cells.add(new int[] {cx + dx, y, cz + dz});
                    }
                }
            }
            if (cells.size() < 3) {
                return false;
            }
            for (int[] c : cells) {
                Material m = poolPick(t.role());
                set(c[0], c[1], c[2], m);
                clearPlants(c[0], c[1], c[2]);
                if (rnd.nextDouble() < 0.7) {
                    // most of the ring stands one block high, like the stump of a low wall
                    set(c[0], c[1] + 1, c[2], m);
                }
                usedColumns.add(key(c[0], c[2]));
            }
            anchors.add(new int[] {cx, cz});
            out.traces.add("ring " + cx + " " + cells.get(0)[1] + " " + cz);
            return true;
        }
    }
}
