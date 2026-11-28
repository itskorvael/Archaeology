package io.github.itskorvael.archaeology;

import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.TileState;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.type.Stairs;
import org.bukkit.inventory.ItemStack;
import org.bukkit.loot.LootTable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.IntBinaryOperator;

/**
 * Works out which blocks a ruin changes, without touching the world. The layout (shape, decay, where the suspicious
 * blocks go) comes only from the seed, so the same seed on the same ground gives the same ruin. Loot never comes from
 * the seed: it is rolled with an unseeded random, so every ruin holds different finds.
 */
final class RuinPlanner {
    record Pos(int x, int y, int z) {}

    static final class Cell {
        BlockData data;
        boolean suspicious;
        ItemStack item;
        LootTable table;
        String legendary;
    }

    static final class Plan {
        final Map<Pos, Cell> cells = new LinkedHashMap<>();
        final List<Pos> suspicious = new ArrayList<>();
        Pos legendary;
        int depth;
        int floorY;
        int topY;
        int skipped;
        /** Blocks left out because the ground there is too low to cover them (see MIN_COVER). */
        int clipped;
        int sandBlocks;
        int gravelBlocks;
        int[] min = new int[3];
        int[] max = new int[3];
    }

    /** Every block of a ruin keeps at least this many blocks of natural ground above it, so nothing shows at the surface. */
    static final int MIN_COVER = 2;
    /** If more than this share of a ruin would have stuck out of the ground, the spot is too uneven and nothing is placed. */
    static final double MAX_CLIPPED = 0.4;
    /** Sand or gravel drifted over the ruin: up to this many blocks above its highest structure level. */
    static final int DRIFT = 3;

    private final World world;
    private final Town town;
    private final int cx;
    private final int cz;
    private final int radius;
    private final int surfaceY;
    private final long seed;
    private final LootTable table;
    private final boolean placeLegendary;
    private final NamespacedKey legendaryKey;

    private final Random rnd;
    private final Plan plan = new Plan();
    private final Map<Pos, Boolean> forbiddenCache = new HashMap<>();
    private final Set<Pos> skipped = new HashSet<>();
    private final Set<Pos> clipped = new HashSet<>();
    private final IntBinaryOperator ground;
    private final Map<Long, Integer> groundCache = new HashMap<>();
    private final List<Pos> candidates = new ArrayList<>();
    /** Floor-level cells (one above the floor) of open rooms: air now, but a suspicious block may go here. */
    private final Set<Pos> hollowFloor = new LinkedHashSet<>();
    /** Cells of the sand or gravel drift over the ruin: places for suspicious blocks that sit in the loose fill. */
    private final List<Pos> driftCells = new ArrayList<>();
    private int wallH;
    private int floorY;
    private int topY;
    /** The level a room's roof is built at; the ruin's top, except in the chamber at the bottom of a well. */
    private int roomTop;
    private int sandScore;
    private int gravelScore;

    /**
     * @param surfaceY the ground level at the middle of the ruin: the depth is counted from here
     * @param ground   the ground level of any column, so blocks that would end up too close to the surface are left out
     */
    RuinPlanner(World world, Town town, int cx, int cz, int size, int surfaceY, IntBinaryOperator ground, long seed,
                LootTable table, boolean placeLegendary, NamespacedKey legendaryKey) {
        this.world = world;
        this.ground = ground;
        this.town = town;
        this.cx = cx;
        this.cz = cz;
        this.radius = size;
        this.surfaceY = surfaceY;
        this.seed = seed;
        this.table = table;
        this.placeLegendary = placeLegendary;
        this.legendaryKey = legendaryKey;
        this.rnd = new Random(seed);
    }

    Plan plan() {
        int depth = town.depthMin + rnd.nextInt(town.depthMax - town.depthMin + 1);
        wallH = town.shape == Town.Shape.SPARSE ? 2 : 3 + rnd.nextInt(2);
        topY = surfaceY - depth;
        floorY = topY - wallH;
        roomTop = topY;
        int lowest = floorY - extraDepth() - 1;
        if (lowest < world.getMinHeight() + 1) {
            throw new IllegalStateException("There is not enough ground below here for a ruin buried " + depth
                    + " blocks deep (the lowest block would be at y=" + lowest + ").");
        }
        plan.depth = depth;
        plan.floorY = floorY;
        plan.topY = topY;

        sampleGround();
        switch (town.shape) {
            case STANDARD -> standard();
            case SUNKEN -> standard();
            case ROUND_TOWER -> roundTower();
            case TWO_STYLES -> twoStyles();
            case SPARSE -> sparse();
            case WATCHTOWER -> watchtower();
            case WELL -> well();
            case CELLAR -> cellar();
            case GRAVEYARD -> graveyard();
        }
        plan.floorY = floorY - (town.shape == Town.Shape.WATCHTOWER ? 2 : town.shape == Town.Shape.WELL ? extraDepth() : 0);
        scatterRubble();
        furnish();
        drift();
        fixAirRoofs();
        pickSuspicious();
        ensureSupports();
        bounds();
        plan.skipped = skipped.size();
        plan.clipped = clipped.size();
        int total = plan.cells.size() + clipped.size();
        if (total > 0 && clipped.size() > MAX_CLIPPED * total) {
            int low = Integer.MAX_VALUE;
            for (int x = cx - radius; x <= cx + radius; x += 3) {
                for (int z = cz - radius; z <= cz + radius; z += 3) {
                    low = Math.min(low, groundAt(x, z));
                }
            }
            throw new IllegalStateException("The ground is too uneven here: " + (100 * clipped.size() / total)
                    + "% of the ruin would stick out of the hillside (the ground is " + (surfaceY - low) + " blocks higher in the middle than at "
                    + "its lowest edge). Stand on flatter ground, or use a smaller size. Nothing was placed.");
        }
        return plan;
    }

    // ------------------------------------------------------------------ shapes

    private void standard() {
        List<int[]> rooms = partition(cx - radius, cz - radius, cx + radius, cz + radius, 5, 3 + radius / 4, false);
        int gone = 0;
        for (int[] r : rooms) {
            if (rnd.nextDouble() < 0.15 && rooms.size() - gone > 2) {
                gone++; // this room is gone completely
                continue;
            }
            room(r[0], r[1], r[2], r[3], "wall", "floor", rnd.nextDouble() < 0.3, false);
        }
    }

    private void roundTower() {
        double rt = Math.max(4.0, Math.min(8.0, radius * 0.6));
        int[] arcs = new int[10];
        for (int i = 0; i < arcs.length; i++) {
            arcs[i] = rnd.nextDouble() < 0.15 ? 0 : 1 + rnd.nextInt(wallH);
        }
        int ext = (int) Math.ceil(rt) + 1;
        boolean glass = town.hasRole("accent");
        for (int x = cx - ext; x <= cx + ext; x++) {
            for (int z = cz - ext; z <= cz + ext; z++) {
                double d = Math.hypot(x - cx, z - cz);
                if (d > rt) {
                    continue;
                }
                structural(x, floorY, z, "floor", 1.0);
                if (d > rt - 1.6) {
                    double ang = Math.atan2(z - cz, x - cx) + Math.PI;
                    int arc = Math.min(9, (int) (ang / (2 * Math.PI) * 10));
                    int h = arcs[arc];
                    for (int y = 1; y <= h; y++) {
                        if (y == 2 && h >= 3 && glass && rnd.nextDouble() < 0.3) {
                            put(x, floorY + y, z, pick("accent").createBlockData());
                        } else if (y == h && y >= 2 && rnd.nextDouble() < 0.35) {
                            capBlock(x, floorY + y, z, "wall");
                        } else {
                            structural(x, floorY + y, z, "wall", 1.0);
                        }
                    }
                } else {
                    hollow(x, z, false, "wall");
                    if (rnd.nextDouble() < 0.3) {
                        int h = 1 + rnd.nextInt(2);
                        for (int y = 1; y <= h; y++) {
                            structural(x, floorY + y, z, "rubble", 0.0);
                        }
                    }
                    if (d <= 1.2 && rnd.nextDouble() < 0.7) {
                        int h = 1 + rnd.nextInt(wallH);
                        for (int y = 1; y <= h; y++) {
                            structural(x, floorY + y, z, "wall", 0.5);
                        }
                    }
                }
            }
        }
        int outbuildings = 1 + rnd.nextInt(2);
        List<Integer> corners = new ArrayList<>(List.of(0, 1, 2, 3));
        Collections.shuffle(corners, rnd);
        for (int i = 0; i < outbuildings; i++) {
            int c = corners.get(i);
            int x0 = (c & 1) == 0 ? cx - radius : cx + radius - 4;
            int z0 = (c & 2) == 0 ? cz - radius : cz + radius - 4;
            room(x0, z0, x0 + 4, z0 + 4, "wall", "floor", rnd.nextDouble() < 0.4, false);
        }
    }

    private void twoStyles() {
        boolean alongX = rnd.nextBoolean();
        int[] a;
        int[] b;
        if (alongX) {
            a = new int[] {cx - radius, cz - radius, cx - 2, cz + radius};
            b = new int[] {cx + 2, cz - radius, cx + radius, cz + radius};
        } else {
            a = new int[] {cx - radius, cz - radius, cx + radius, cz - 2};
            b = new int[] {cx - radius, cz + 2, cx + radius, cz + radius};
        }
        for (int[] r : partition(a[0], a[1], a[2], a[3], 5, 3, false)) {
            room(r[0], r[1], r[2], r[3], "masonry-wall", "masonry-floor", rnd.nextDouble() < 0.3, false);
        }
        // the second style is cut up the other way and with smaller rooms, so the two read as different builders
        for (int[] r : partition(b[0], b[1], b[2], b[3], 4, 4, true)) {
            room(r[0], r[1], r[2], r[3], "timber-wall", "timber-floor", rnd.nextDouble() < 0.3, true);
        }
    }

    private void sparse() {
        for (int x = cx - radius; x <= cx + radius; x++) {
            for (int z = cz - radius; z <= cz + radius; z++) {
                if (Math.hypot(x - cx, z - cz) > radius) {
                    continue;
                }
                Pos p = new Pos(x, floorY + 1, z);
                if (rnd.nextDouble() < 0.85) {
                    put(x, floorY + 1, z, pick("floor").createBlockData());
                    candidates.add(p);
                }
            }
        }
        int lines = 4 + rnd.nextInt(4);
        for (int i = 0; i < lines; i++) {
            int x = cx + (int) ((rnd.nextDouble() * 2 - 1) * radius * 0.7);
            int z = cz + (int) ((rnd.nextDouble() * 2 - 1) * radius * 0.7);
            boolean alongX = rnd.nextBoolean();
            int len = 2 + rnd.nextInt(4);
            boolean second = rnd.nextDouble() < 0.4;
            for (int k = 0; k < len; k++) {
                int px = alongX ? x + k : x;
                int pz = alongX ? z : z + k;
                put(px, floorY + 1, pz, pick("wall").createBlockData());
                if (second) {
                    put(px, floorY + 2, pz, pick("wall").createBlockData());
                }
            }
        }
    }

    /** How far below the usual floor level a shape reaches: the sunken town's dip, a tower's cellar, a well's shaft. */
    private int extraDepth() {
        return switch (town.shape) {
            case SUNKEN, WATCHTOWER -> 2;
            case WELL -> 6;
            default -> 0;
        };
    }

    // ------------------------------------------------------------------ small sites

    /**
     * A square tower that stands a little taller than a room, with an upper floor that has mostly fallen in: the lower
     * hall is silted or open, the upper floor is a ring of planks and stone with holes, and some of the tower has come
     * down to its stump. Its floor lies 2 below the usual level so the top still reaches the ruin's top level.
     */
    private void watchtower() {
        int half = Math.max(2, Math.min(3, radius / 2));
        int x0 = cx - half;
        int x1 = cx + half;
        int z0 = cz - half;
        int z1 = cz + half;
        boolean collapsed = rnd.nextDouble() < 0.3;
        int baseFloor = floorY;
        int baseWall = wallH;
        floorY = baseFloor - 2;
        wallH = baseWall + 2;
        room(x0, z0, x1, z1, "wall", "floor", collapsed, false);
        if (!collapsed) {
            int upper = floorY + 3;
            for (int x = x0 + 1; x <= x1 - 1; x++) {
                for (int z = z0 + 1; z <= z1 - 1; z++) {
                    if (rnd.nextDouble() < 0.6) {
                        put(x, upper, z, pick("floor").createBlockData());
                        hollowFloor.add(new Pos(x, upper + 1, z));
                        candidates.add(new Pos(x, upper + 1, z));
                    }
                }
            }
        }
        floorY = baseFloor;
        wallH = baseWall;
    }

    /**
     * A well: a ring of stone around a shaft that goes 8-9 blocks down, filled with sand or gravel and rubble, with a
     * stone cap on top and, at the bottom, a small chamber off to one side behind a doorway. Suspicious blocks lie in the
     * fill, on the shaft's floor and in the chamber.
     */
    private void well() {
        int base = floorY - extraDepth();
        int fillTop = topY - 1;
        for (int x = cx - 3; x <= cx + 3; x++) {
            for (int z = cz - 3; z <= cz + 3; z++) {
                double d = Math.hypot(x - cx, z - cz);
                if (d > 2.6) {
                    continue;
                }
                if (d > 1.6) {
                    for (int y = base; y <= topY; y++) {
                        structural(x, y, z, y == base ? "floor" : "wall", 0.4);
                    }
                    continue;
                }
                put(x, base, z, pick("floor").createBlockData());
                for (int y = base + 1; y <= fillTop; y++) {
                    Pos p = new Pos(x, y, z);
                    if (y <= base + 3 || rnd.nextDouble() < 0.6) {
                        if (put(x, y, z, sediment().createBlockData())) {
                            driftCells.add(p);
                        }
                    } else {
                        put(x, y, z, pick("rubble").createBlockData());
                    }
                }
                candidates.add(new Pos(x, base + 1, z));
                if (rnd.nextDouble() < 0.85) {
                    put(x, topY, z, pick("wall").createBlockData());
                }
            }
        }
        // the chamber: on the side of the shaft, one room's size, its floor at the bottom of the well
        int dir = rnd.nextInt(4);
        int dx = new int[] {1, -1, 0, 0}[dir];
        int dz = new int[] {0, 0, 1, -1}[dir];
        int x0 = dx > 0 ? cx + 2 : dx < 0 ? cx - 2 - 4 : cx - 2;
        int x1 = dx > 0 ? cx + 2 + 4 : dx < 0 ? cx - 2 : cx + 2;
        int z0 = dz > 0 ? cz + 2 : dz < 0 ? cz - 2 - 4 : cz - 2;
        int z1 = dz > 0 ? cz + 2 + 4 : dz < 0 ? cz - 2 : cz + 2;
        int baseFloor = floorY;
        int baseWall = wallH;
        int baseTop = roomTop;
        floorY = base;
        wallH = 4;
        roomTop = base + 4;
        room(x0, z0, x1, z1, "wall", "floor", false, false);
        floorY = baseFloor;
        wallH = baseWall;
        roomTop = baseTop;
        // the doorway between the shaft and the chamber, at the middle of the shared wall
        int doorX = cx + dx * 2;
        int doorZ = cz + dz * 2;
        for (int y = base + 1; y <= base + 2; y++) {
            put(doorX, y, doorZ, Material.AIR.createBlockData());
        }
    }

    /**
     * A long cellar: one hall with a row of pillars down the middle, the far third of it fallen in. Either silted up
     * or open, with the roof of wall stone at the ruin's top level.
     */
    private void cellar() {
        boolean alongX = rnd.nextBoolean();
        int len = radius;
        int a0 = -len;
        int a1 = len;
        int cut = a1 - Math.max(4, (a1 - a0) / 3);
        boolean fallen = rnd.nextDouble() < 0.7;
        if (alongX) {
            room(cx + a0, cz - 2, cx + cut, cz + 2, "wall", "floor", false, false);
            room(cx + cut, cz - 2, cx + a1, cz + 2, "wall", "floor", fallen, false);
        } else {
            room(cx - 2, cz + a0, cx + 2, cz + cut, "wall", "floor", false, false);
            room(cx - 2, cz + cut, cx + 2, cz + a1, "wall", "floor", fallen, false);
        }
        int height = Math.max(2, Math.min(5, topY - floorY - 1));
        for (int a = a0 + 3; a < cut; a += 3) {
            int x = alongX ? cx + a : cx;
            int z = alongX ? cz : cz + a;
            if (rnd.nextDouble() < 0.85) {
                for (int y = 1; y <= height; y++) {
                    put(x, floorY + y, z, pick("wall").createBlockData());
                }
            }
        }
    }

    /**
     * A burial ground: a low wall around it (broken, with a gate), rows of graves, each with a headstone, a lid of flat
     * stone over a shallow pit and a suspicious block in the pit, some lids missing, and a marker stone in the middle.
     */
    private void graveyard() {
        int r = Math.max(4, Math.min(radius, 7));
        for (int x = cx - r; x <= cx + r; x++) {
            for (int z = cz - r; z <= cz + r; z++) {
                boolean edge = Math.abs(x - cx) == r || Math.abs(z - cz) == r;
                if (!edge) {
                    if (rnd.nextDouble() < 0.5) {
                        put(x, floorY, z, pick("floor").createBlockData());
                    }
                    continue;
                }
                boolean gate = (x == cx || z == cz) && Math.abs(x - cx) + Math.abs(z - cz) == r;
                if (gate || rnd.nextDouble() < 0.25) {
                    continue;
                }
                int h = 1 + rnd.nextInt(2);
                for (int y = 0; y <= h; y++) {
                    structural(x, floorY + y, z, y == 0 ? "floor" : "wall", 0.6);
                }
            }
        }
        for (int gx = -r + 2; gx <= r - 3; gx += 3) {
            for (int gz = -r + 2; gz <= r - 2; gz += 3) {
                if (Math.abs(gx) <= 1 && Math.abs(gz) <= 1 || rnd.nextDouble() < 0.2) {
                    continue; // the middle is the marker stone's; some plots were never used
                }
                grave(cx + gx, cz + gz, rnd.nextBoolean());
            }
        }
        if (rnd.nextDouble() < 0.8) {
            int h = 2 + rnd.nextInt(2);
            for (int y = 0; y <= h; y++) {
                put(cx, floorY + y, cz, pick(town.hasRole("accent") && y == h ? "accent" : "wall").createBlockData());
            }
        }
    }

    private void grave(int x, int z, boolean alongX) {
        int x2 = alongX ? x + 1 : x;
        int z2 = alongX ? z : z + 1;
        for (int[] c : new int[][] {{x, z}, {x2, z2}}) {
            put(c[0], floorY, c[1], sediment().createBlockData());
            candidates.add(new Pos(c[0], floorY - 1, c[1]));
            if (rnd.nextDouble() < 0.75) {
                put(c[0], floorY + 1, c[1], pick("floor").createBlockData());
            }
        }
        capBlock(x, floorY + 2, z, "wall");
        put(x, floorY + 1, z, pick("wall").createBlockData());
    }

    // ------------------------------------------------------------------ rooms

    /** Splits a rectangle into rooms that share walls. preferZ cuts across the other axis first. */
    private List<int[]> partition(int x0, int z0, int x1, int z1, int minSide, int maxRooms, boolean preferZ) {
        List<int[]> out = new ArrayList<>();
        Deque<int[]> queue = new ArrayDeque<>();
        queue.add(new int[] {x0, z0, x1, z1});
        while (!queue.isEmpty()) {
            int[] r = queue.poll();
            int w = r[2] - r[0];
            int h = r[3] - r[1];
            boolean canX = w >= 2 * (minSide - 1);
            boolean canZ = h >= 2 * (minSide - 1);
            int pending = out.size() + queue.size() + 1;
            boolean stop = (!canX && !canZ) || pending >= maxRooms || (pending >= 2 && rnd.nextDouble() < 0.18);
            if (stop) {
                out.add(r);
                continue;
            }
            boolean splitX;
            if (canX && canZ) {
                splitX = w == h ? rnd.nextBoolean() : (preferZ ? w < h : w > h);
            } else {
                splitX = canX;
            }
            if (splitX) {
                int lo = r[0] + minSide - 1;
                int hi = r[2] - minSide + 1;
                int a = lo + rnd.nextInt(hi - lo + 1);
                queue.add(new int[] {r[0], r[1], a, r[3]});
                queue.add(new int[] {a, r[1], r[2], r[3]});
            } else {
                int lo = r[1] + minSide - 1;
                int hi = r[3] - minSide + 1;
                int a = lo + rnd.nextInt(hi - lo + 1);
                queue.add(new int[] {r[0], r[1], r[2], a});
                queue.add(new int[] {r[0], a, r[2], r[3]});
            }
        }
        return out;
    }

    private void room(int x0, int z0, int x1, int z1, String wallRole, String floorRole, boolean collapsed, boolean timber) {
        double decayMul = timber ? 1.3 : 1.0;
        boolean outlineOnly = !collapsed && rnd.nextDouble() < 0.25;

        for (int x = x0; x <= x1; x++) {
            for (int z = z0; z <= z1; z++) {
                boolean edge = x == x0 || x == x1 || z == z0 || z == z1;
                if (outlineOnly && !edge) {
                    continue;
                }
                structural(x, fy(x, z), z, floorRole, decayMul);
            }
        }

        List<int[]> ring = perimeter(x0, z0, x1, z1);
        int segLeft = 0;
        int segH = 0;
        for (int i = 0; i < ring.size(); i++) {
            int x = ring.get(i)[0];
            int z = ring.get(i)[1];
            int fy = fy(x, z);
            if (timber) {
                boolean post = i % 3 == 0;
                if (post) {
                    int h = rnd.nextDouble() < 0.2 ? 0 : 2 + rnd.nextInt(wallH - 1);
                    if (collapsed) {
                        h = Math.min(h, 1);
                    }
                    for (int y = 1; y <= h; y++) {
                        structural(x, fy + y, z, wallRole, decayMul);
                    }
                } else if (rnd.nextDouble() < 0.5) {
                    structural(x, fy + 1, z, town.hasRole("timber-beam") ? "timber-beam" : wallRole, decayMul);
                }
                continue;
            }
            if (segLeft == 0) {
                segLeft = 3 + rnd.nextInt(3);
                if (collapsed) {
                    segH = rnd.nextDouble() < 0.4 ? 0 : 1 + rnd.nextInt(2);
                } else {
                    segH = rnd.nextDouble() < 0.12 ? 0 : 1 + rnd.nextInt(wallH);
                }
            }
            segLeft--;
            for (int y = 1; y <= segH; y++) {
                if (y == segH && y >= 2 && rnd.nextDouble() < 0.4) {
                    capBlock(x, fy + y, z, wallRole);
                } else {
                    structural(x, fy + y, z, wallRole, decayMul);
                }
            }
        }

        if (!timber && !collapsed) {
            // corner pillars stand at full height unless the whole wall was lost
            int[][] corners = {{x0, z0}, {x1, z0}, {x0, z1}, {x1, z1}};
            for (int[] c : corners) {
                if (rnd.nextDouble() < 0.75) {
                    for (int y = 1; y <= wallH; y++) {
                        put(c[0], fy(c[0], c[1]) + y, c[1], pick(wallRole).createBlockData());
                    }
                }
            }
        }

        int iw = x1 - x0 - 1;
        int ih = z1 - z0 - 1;
        if (iw < 1 || ih < 1) {
            return;
        }
        if (collapsed) {
            for (int x = x0 + 1; x <= x1 - 1; x++) {
                for (int z = z0 + 1; z <= z1 - 1; z++) {
                    double nx = Math.abs(x - (x0 + x1) / 2.0) / Math.max(1.0, iw / 2.0);
                    double nz = Math.abs(z - (z0 + z1) / 2.0) / Math.max(1.0, ih / 2.0);
                    double f = 1 - Math.max(nx, nz);
                    int hm = 1 + (int) (Math.max(0, f) * (wallH - 1) * rnd.nextDouble());
                    if (rnd.nextDouble() < 0.8) {
                        for (int y = 1; y <= hm; y++) {
                            structural(x, fy(x, z) + y, z, "rubble", 0.0);
                        }
                    }
                    candidates.add(new Pos(x, fy(x, z) + 1 + rnd.nextInt(hm), z));
                }
            }
        } else {
            // an intact room is either open (a chamber 2-3 high with silt on part of the floor) or silted up (filled with
            // sand or gravel), so digging into it shows a room, not plain ground
            boolean silted = rnd.nextDouble() < 0.4;
            for (int x = x0 + 1; x <= x1 - 1; x++) {
                for (int z = z0 + 1; z <= z1 - 1; z++) {
                    hollow(x, z, silted, wallRole);
                }
            }
        }
    }

    private static final BlockFace[] FACES = {BlockFace.NORTH, BlockFace.EAST, BlockFace.SOUTH, BlockFace.WEST};

    /** The top block of a wall: now and then a stair or a slab of the same stone, so the wall looks worn, not sawn off. */
    private void capBlock(int x, int y, int z, String role) {
        Material m = pick(role);
        BlockData data = m.createBlockData();
        Material stairs = sibling(m, "_STAIRS");
        Material slab = sibling(m, "_SLAB");
        double r = rnd.nextDouble();
        if (stairs != null && (r < 0.5 || slab == null)) {
            Stairs st = (Stairs) stairs.createBlockData();
            st.setFacing(FACES[rnd.nextInt(FACES.length)]);
            data = st;
        } else if (slab != null) {
            data = slab.createBlockData();
        }
        put(x, y, z, data);
    }

    /** STONE_BRICKS to STONE_BRICK_SLAB, OAK_PLANKS to OAK_SLAB, SANDSTONE to SANDSTONE_SLAB; null if there is none. */
    static Material sibling(Material m, String suffix) {
        String n = m.name();
        String[] bases = {n, n.endsWith("S") ? n.substring(0, n.length() - 1) : n,
                n.endsWith("_PLANKS") ? n.substring(0, n.length() - 7) : n};
        for (String b : bases) {
            Material found = Material.matchMaterial(b + suffix);
            if (found != null && found.isBlock()) {
                return found;
            }
        }
        return null;
    }

    /** Odd things lying in the open rooms (see the "decor" palette role): cobwebs, a cauldron, a broken bench. */
    private void furnish() {
        if (!town.hasRole("decor")) {
            return;
        }
        for (Pos p : hollowFloor) {
            Cell c = plan.cells.get(p);
            if (c == null || !c.data.getMaterial().isAir() || rnd.nextDouble() >= 0.08) {
                continue;
            }
            put(p.x(), p.y(), p.z(), pick("decor").createBlockData());
        }
    }

    private static long col(int x, int z) {
        return ((long) x << 32) ^ (z & 0xffffffffL);
    }

    /** Is there something under this block that would hold sand up? Planned blocks count, then the natural one. */
    private boolean holdsUp(int x, int y, int z) {
        Cell c = plan.cells.get(new Pos(x, y, z));
        Material m = c != null ? c.data.getMaterial() : origType(x, y, z);
        return m.isSolid() && !m.hasGravity() || c != null && m.hasGravity();
    }

    /** Smooth random value in 0..1 that changes slowly from place to place, the same for the same seed. */
    private double noise(double x, double z) {
        int x0 = (int) Math.floor(x);
        int z0 = (int) Math.floor(z);
        double fx = x - x0;
        double fz = z - z0;
        double sx = fx * fx * (3 - 2 * fx);
        double sz = fz * fz * (3 - 2 * fz);
        double top = lattice(x0, z0) * (1 - sx) + lattice(x0 + 1, z0) * sx;
        double bottom = lattice(x0, z0 + 1) * (1 - sx) + lattice(x0 + 1, z0 + 1) * sx;
        return top * (1 - sz) + bottom * sz;
    }

    private double lattice(int ix, int iz) {
        long h = seed ^ (ix * 0x9E3779B97F4A7C15L) ^ (iz * 0xC2B2AE3D27D4EB4FL);
        h ^= h >>> 31;
        h *= 0x94D049BB133111EBL;
        h ^= h >>> 29;
        return (h >>> 11) / (double) (1L << 53);
    }

    /**
     * Sand or gravel drifted over the ruin in patches, not as a blanket: dunes that lie where the ground noise is high
     * (about 40% of the columns), 1 to {@link #DRIFT} blocks thick, starting on top of whatever stands there. The
     * middle of the ruin is kept clear so digging down there meets the roofs, and a silted room that lost its roof gets
     * no drift on top. Some of the suspicious blocks lie in the dunes. Nothing is laid over open air, and nothing
     * within MIN_COVER of the surface.
     */
    private void drift() {
        Map<Long, Integer> tops = new HashMap<>();
        for (Pos p : plan.cells.keySet()) {
            tops.merge(col(p.x(), p.z()), p.y(), Math::max);
        }
        for (int x = cx - radius; x <= cx + radius; x++) {
            for (int z = cz - radius; z <= cz + radius; z++) {
                double d = Math.hypot(x - cx, z - cz) / radius;
                if (d > 1.0 || d < 0.25) {
                    continue;
                }
                double n = noise(x / 5.0, z / 5.0);
                if (n < 0.55) {
                    continue;
                }
                int thick = Math.max(1, Math.min(DRIFT, 1 + (int) Math.round((n - 0.55) * 7)));
                Integer top = tops.get(col(x, z));
                if (top != null) {
                    Cell tc = plan.cells.get(new Pos(x, top, z));
                    Material tm = tc.data.getMaterial();
                    if (tm == Material.SAND || tm == Material.GRAVEL) {
                        continue; // a silted room with no roof
                    }
                }
                int from = top == null ? topY + 1 : Math.max(top, topY) + 1;
                for (int y = from; y <= topY + thick; y++) {
                    if (uncovered(x, y + 1, z) || !holdsUp(x, y - 1, z)) { // one more block of cover than the structure itself
                        break;
                    }
                    Pos p = new Pos(x, y, z);
                    if (plan.cells.containsKey(p) || world.getBlockAt(x, y, z).isLiquid()) {
                        break;
                    }
                    if (put(x, y, z, sediment().createBlockData())) {
                        driftCells.add(p);
                    }
                }
            }
        }
    }

    /** The loose fill of silted rooms and silt patches: the same kind as the suspicious blocks, so it matches the ground. */
    private Material sediment() {
        Town.SuspiciousType type = town.type != Town.SuspiciousType.AUTO ? town.type
                : sandScore > gravelScore ? Town.SuspiciousType.SAND
                : gravelScore > 0 ? Town.SuspiciousType.GRAVEL : town.fallback;
        return type == Town.SuspiciousType.SAND ? Material.SAND : Material.GRAVEL;
    }

    /**
     * One column inside an intact room. The room is open from the floor up to a roof of the town's wall stone at the
     * ruin's top level (so the first worked stone you meet when digging down is a roof), with the odd hole. Silted: the
     * lowest two blocks are filled with sediment. Open: silt on about half the floor cells, and now and then roots
     * hanging from the roof. Not carved next to water or lava. The floor cell is a possible place for a suspicious
     * block either way.
     */
    private void hollow(int x, int z, boolean silted, String roofRole) {
        int fy = fy(x, z);
        int height = Math.max(2, Math.min(5, roomTop - fy - 1));
        Pos floorCell = new Pos(x, fy + 1, z);
        for (int dy = 1; dy <= height + 1; dy++) {
            if (liquidAround(x, fy + dy, z)) {
                return;
            }
        }
        for (int dy = 1; dy <= height; dy++) {
            if (silted && dy <= 2) {
                put(x, fy + dy, z, sediment().createBlockData());
            } else {
                put(x, fy + dy, z, Material.AIR.createBlockData());
            }
        }
        if (silted) {
            candidates.add(floorCell);
        } else {
            hollowFloor.add(floorCell);
            if (rnd.nextDouble() < 0.5) {
                put(x, fy + 1, z, sediment().createBlockData());
            }
            if (town.hasRole("roots") && rnd.nextDouble() < 0.12 && origType(x, fy + height + 1, z).isSolid()) {
                put(x, fy + height, z, pick("roots").createBlockData());
            }
            candidates.add(floorCell);
        }
        if (rnd.nextDouble() < 0.9) {
            put(x, fy + height + 1, z, pick(roofRole).createBlockData());
        }
    }

    private List<int[]> perimeter(int x0, int z0, int x1, int z1) {
        List<int[]> ring = new ArrayList<>();
        for (int x = x0; x <= x1; x++) {
            ring.add(new int[] {x, z0});
        }
        for (int z = z0 + 1; z <= z1; z++) {
            ring.add(new int[] {x1, z});
        }
        for (int x = x1 - 1; x >= x0; x--) {
            ring.add(new int[] {x, z1});
        }
        for (int z = z1 - 1; z > z0; z--) {
            ring.add(new int[] {x0, z});
        }
        return ring;
    }

    /** The floor height at a column. The sunken town's floors sag toward the middle. */
    private int fy(int x, int z) {
        if (town.shape != Town.Shape.SUNKEN) {
            return floorY;
        }
        double d = Math.hypot(x - cx, z - cz) / (radius * 1.2);
        int dip = (int) Math.round(2 * (1 - Math.min(1.0, d)));
        return floorY - dip;
    }

    private void scatterRubble() {
        double density = town.shape == Town.Shape.SPARSE ? 0.1 : 0.15;
        int count = (int) (radius * radius * density);
        for (int i = 0; i < count; i++) {
            int x = cx - radius + rnd.nextInt(radius * 2 + 1);
            int z = cz - radius + rnd.nextInt(radius * 2 + 1);
            int y = floorY + rnd.nextInt(wallH + 1);
            Pos p = new Pos(x, y, z);
            if (plan.cells.containsKey(p)) {
                continue;
            }
            Material orig = origType(x, y, z);
            if (!orig.isSolid() || orig.hasGravity()) {
                continue;
            }
            put(x, y, z, pick("rubble").createBlockData());
        }
    }

    // ------------------------------------------------------------------ suspicious blocks

    private void pickSuspicious() {
        LinkedHashSet<Pos> unique = new LinkedHashSet<>(candidates);
        List<Pos> list = new ArrayList<>();
        for (Pos p : unique) {
            if (usable(p)) {
                list.add(p);
            }
        }
        int attempts = 0;
        while (list.size() < town.suspiciousCount && attempts++ < 400) {
            int x = cx - radius + rnd.nextInt(radius * 2 + 1);
            int z = cz - radius + rnd.nextInt(radius * 2 + 1);
            Pos p = new Pos(x, floorY + 1, z);
            if (!unique.contains(p) && usable(p)) {
                unique.add(p);
                list.add(p);
            }
        }
        Collections.shuffle(list, rnd);
        // about 40% of the blocks lie in the loose drift, the rest in the rooms and on the floors
        List<Pos> loose = new ArrayList<>();
        for (Pos p : driftCells) {
            if (usable(p)) {
                loose.add(p);
            }
        }
        Collections.shuffle(loose, rnd);
        int fromDrift = Math.min(loose.size(), (int) Math.round(town.suspiciousCount * 0.4));
        int n = Math.min(town.suspiciousCount, list.size() + fromDrift);
        LinkedHashSet<Pos> pickedSet = new LinkedHashSet<>(loose.subList(0, fromDrift));
        for (Pos p : list) {
            if (pickedSet.size() >= n) {
                break;
            }
            pickedSet.add(p);
        }
        List<Pos> chosen = new ArrayList<>(pickedSet);
        n = chosen.size();

        // the type of each block follows the ground around the ruin (decided from the seed)
        List<Town.SuspiciousType> types = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            types.add(suspiciousType());
        }

        // loot is not from the seed
        ThreadLocalRandom lootRandom = ThreadLocalRandom.current();
        int legendaryIndex = placeLegendary && town.legendary != null && n > 0 ? lootRandom.nextInt(n) : -1;
        for (int i = 0; i < n; i++) {
            Pos p = chosen.get(i);
            Material m = types.get(i) == Town.SuspiciousType.SAND ? Material.SUSPICIOUS_SAND : Material.SUSPICIOUS_GRAVEL;
            Cell c = new Cell();
            c.data = m.createBlockData();
            c.suspicious = true;
            if (i == legendaryIndex) {
                c.item = town.legendary.create(lootRandom, legendaryKey, town.id);
                c.legendary = town.id;
                plan.legendary = p;
            } else if (table != null) {
                c.table = table;
            } else {
                c.item = rollLoot(lootRandom);
            }
            plan.cells.put(p, c);
            plan.suspicious.add(p);
            if (m == Material.SUSPICIOUS_SAND) {
                plan.sandBlocks++;
            } else {
                plan.gravelBlocks++;
            }
        }
    }

    private ItemStack rollLoot(Random lootRandom) {
        Town.Rarity rarity = rollRarity(lootRandom);
        Weighted<LootEntry> pool = town.loot.get(rarity);
        if (pool.isEmpty()) {
            pool = town.loot.get(Town.Rarity.COMMON);
        }
        return pool.pick(lootRandom).create(lootRandom, null, null);
    }

    private Town.Rarity rollRarity(Random lootRandom) {
        int total = 0;
        for (Town.Rarity r : Town.Rarity.values()) {
            total += town.loot.get(r).isEmpty() ? 0 : Math.max(0, town.rarityWeights.get(r));
        }
        if (total <= 0) {
            return Town.Rarity.COMMON;
        }
        int n = lootRandom.nextInt(total);
        for (Town.Rarity r : Town.Rarity.values()) {
            int w = town.loot.get(r).isEmpty() ? 0 : Math.max(0, town.rarityWeights.get(r));
            n -= w;
            if (n < 0) {
                return r;
            }
        }
        return Town.Rarity.COMMON;
    }

    private Town.SuspiciousType suspiciousType() {
        if (town.type != Town.SuspiciousType.AUTO) {
            return town.type;
        }
        int total = sandScore + gravelScore;
        if (total == 0) {
            return town.fallback;
        }
        return rnd.nextInt(total) < sandScore ? Town.SuspiciousType.SAND : Town.SuspiciousType.GRAVEL;
    }

    private boolean usable(Pos p) {
        if (Math.abs(p.x() - cx) > radius || Math.abs(p.z() - cz) > radius || p.y() > topY + DRIFT || p.y() < world.getMinHeight()) {
            return false;
        }
        if (uncovered(p.x(), p.y(), p.z()) || forbidden(p)) {
            return false;
        }
        Cell existing = plan.cells.get(p);
        if (existing != null && (existing.suspicious || (existing.data.getMaterial().isAir() && !hollowFloor.contains(p)))) {
            return false;
        }
        return !world.getBlockAt(p.x(), p.y(), p.z()).isLiquid();
    }

    private void sampleGround() {
        for (int x = cx - radius; x <= cx + radius; x += 2) {
            for (int z = cz - radius; z <= cz + radius; z += 2) {
                score(origType(x, floorY + 1, z), 2);
                score(origType(x, (floorY + surfaceY) / 2, z), 1);
                score(origType(x, surfaceY, z), 1);
            }
        }
    }

    private void score(Material m, int weight) {
        String n = m.name();
        if (n.equals("SAND") || n.equals("RED_SAND") || n.endsWith("SANDSTONE")) {
            sandScore += weight;
        } else if (n.equals("GRAVEL")) {
            gravelScore += weight;
        }
    }

    // ------------------------------------------------------------------ safety passes

    /** Natural sand or gravel directly over a pocket of air would fall in, so put stone there. */
    private void fixAirRoofs() {
        for (Map.Entry<Pos, Cell> e : new ArrayList<>(plan.cells.entrySet())) {
            if (!e.getValue().data.getMaterial().isAir()) {
                continue;
            }
            Pos up = new Pos(e.getKey().x(), e.getKey().y() + 1, e.getKey().z());
            if (!plan.cells.containsKey(up) && origType(up.x(), up.y(), up.z()).hasGravity()) {
                put(up.x(), up.y(), up.z(), Material.STONE.createBlockData());
            }
        }
    }

    /** Every block that falls (sand, gravel, suspicious blocks) gets something solid under it. */
    private void ensureSupports() {
        List<Pos> falling = new ArrayList<>();
        for (Map.Entry<Pos, Cell> e : plan.cells.entrySet()) {
            if (e.getValue().data.getMaterial().hasGravity()) {
                falling.add(e.getKey());
            }
        }
        falling.sort(Comparator.comparingInt(Pos::y));
        for (Pos p : falling) {
            Pos below = new Pos(p.x(), p.y() - 1, p.z());
            Cell bc = plan.cells.get(below);
            Material bm = bc != null ? bc.data.getMaterial() : origType(below.x(), below.y(), below.z());
            if (!bm.isSolid()) {
                put(below.x(), below.y(), below.z(), Material.STONE.createBlockData());
            }
        }
        fixAirRoofs();
    }

    private void bounds() {
        boolean first = true;
        for (Pos p : plan.cells.keySet()) {
            if (first) {
                plan.min = new int[] {p.x(), p.y(), p.z()};
                plan.max = new int[] {p.x(), p.y(), p.z()};
                first = false;
                continue;
            }
            plan.min[0] = Math.min(plan.min[0], p.x());
            plan.min[1] = Math.min(plan.min[1], p.y());
            plan.min[2] = Math.min(plan.min[2], p.z());
            plan.max[0] = Math.max(plan.max[0], p.x());
            plan.max[1] = Math.max(plan.max[1], p.y());
            plan.max[2] = Math.max(plan.max[2], p.z());
        }
    }

    // ------------------------------------------------------------------ helpers

    private Material pick(String role) {
        return town.pool(role).pick(rnd);
    }

    /** A structure block. Decay either leaves the natural block there or turns it into rubble. */
    private void structural(int x, int y, int z, String role, double decayMul) {
        String use = role;
        if (decayMul > 0 && rnd.nextDouble() < town.decay * decayMul) {
            if (rnd.nextDouble() < 0.7) {
                return;
            }
            use = "rubble";
        }
        put(x, y, z, pick(use).createBlockData());
    }

    private boolean put(int x, int y, int z, BlockData data) {
        if (Math.abs(x - cx) > radius + 1 || Math.abs(z - cz) > radius + 1) {
            return false;
        }
        if (y < world.getMinHeight() || y > topY + DRIFT) {
            return false;
        }
        Pos p = new Pos(x, y, z);
        if (uncovered(x, y, z)) {
            clipped.add(p);
            return false;
        }
        if (forbidden(p)) {
            skipped.add(p);
            return false;
        }
        Cell c = new Cell();
        c.data = data;
        plan.cells.put(p, c);
        return true;
    }

    /** Blocks the generator never overwrites: bedrock, barriers and anything with stored data (chests, spawners, signs). */
    private boolean forbidden(Pos p) {
        Boolean cached = forbiddenCache.get(p);
        if (cached != null) {
            return cached;
        }
        Block b = world.getBlockAt(p.x(), p.y(), p.z());
        Material t = b.getType();
        boolean bad = t == Material.BEDROCK || t == Material.BARRIER || t == Material.END_PORTAL_FRAME
                || t == Material.END_PORTAL || t == Material.NETHER_PORTAL || b.getState(false) instanceof TileState;
        forbiddenCache.put(p, bad);
        return bad;
    }

    /** The ground level of a column (cached): the top solid block that is not a tree. */
    private int groundAt(int x, int z) {
        return groundCache.computeIfAbsent(((long) x << 32) ^ (z & 0xffffffffL), k -> ground.applyAsInt(x, z));
    }

    /** True where the ground above this block is thinner than MIN_COVER. */
    private boolean uncovered(int x, int y, int z) {
        return y > groundAt(x, z) - MIN_COVER;
    }

    private Material origType(int x, int y, int z) {
        return world.getBlockAt(x, y, z).getType();
    }

    private boolean liquidAround(int x, int y, int z) {
        int[][] d = {{0, 0, 0}, {1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};
        for (int[] o : d) {
            if (world.getBlockAt(x + o[0], y + o[1], z + o[2]).isLiquid()) {
                return true;
            }
        }
        return false;
    }

    long seed() {
        return seed;
    }
}
