package io.github.itskorvael.archaeology;

import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.configuration.ConfigurationSection;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** One town's ruin settings, read from config.yml. */
final class Town {
    enum Shape { STANDARD, SUNKEN, ROUND_TOWER, TWO_STYLES, SPARSE, WATCHTOWER, WELL, CELLAR, GRAVEYARD;

        /** The small shapes meant for outlying sites (any shape can still be a town's main ruin). */
        static final List<Shape> SITE_SHAPES = List.of(WATCHTOWER, WELL, CELLAR, GRAVEYARD);

        static Shape parse(String name) {
            return valueOf(name.toUpperCase(Locale.ROOT).replace('-', '_'));
        }
    }

    /** The small sites placed around a town's main ruin (see the "outliers" section of a town in config.yml). */
    static final class Outliers {
        int countMin = 2;
        int countMax = 3;
        int distanceMin = 24;
        int distanceMax = 50;
        int sizeMin = 5;
        int sizeMax = 7;
        int depthMin = 3;
        int depthMax = 5;
        int suspiciousMin = 3;
        int suspiciousMax = 5;
        final Map<Shape, Integer> shapes = new LinkedHashMap<>();
        final Map<Rarity, Integer> rarityWeights = new EnumMap<>(Rarity.class);
    }

    enum SuspiciousType { AUTO, SAND, GRAVEL }

    enum Rarity { COMMON, UNCOMMON, RARE }

    final String id;
    final String displayName;
    final Shape shape;
    final int size;
    final int depthMin;
    final int depthMax;
    final int suspiciousCount;
    final SuspiciousType type;
    final SuspiciousType fallback;
    final double decay;
    final NamespacedKey lootTable;
    final Map<String, Weighted<Material>> palette;
    final Map<Rarity, Weighted<LootEntry>> loot;
    final Map<Rarity, Integer> rarityWeights;
    final LootEntry legendary;
    /** Null when the town has no outlying sites. */
    final Outliers outliers;
    /** Surface traces above the ruin (see SurfaceTraces). */
    final SurfaceTraces.Config traces;
    /** True for an outlying site (a variant of the town), which gets fewer traces. */
    final boolean site;

    private Town(String id, String displayName, Shape shape, int size, int depthMin, int depthMax, int suspiciousCount,
                 SuspiciousType type, SuspiciousType fallback, double decay, NamespacedKey lootTable,
                 Map<String, Weighted<Material>> palette, Map<Rarity, Weighted<LootEntry>> loot,
                 Map<Rarity, Integer> rarityWeights, LootEntry legendary, Outliers outliers,
                 SurfaceTraces.Config traces, boolean site) {
        this.id = id;
        this.displayName = displayName;
        this.shape = shape;
        this.size = size;
        this.depthMin = depthMin;
        this.depthMax = depthMax;
        this.suspiciousCount = suspiciousCount;
        this.type = type;
        this.fallback = fallback;
        this.decay = decay;
        this.lootTable = lootTable;
        this.palette = palette;
        this.loot = loot;
        this.rarityWeights = rarityWeights;
        this.legendary = legendary;
        this.outliers = outliers;
        this.traces = traces;
        this.site = site;
    }

    boolean hasRole(String role) {
        Weighted<Material> w = palette.get(role);
        return w != null && !w.isEmpty();
    }

    /**
     * The blocks for a role. A town built in two styles has no plain wall or floor, so the small shapes use its masonry
     * (the style that stands in stone) for those.
     */
    Weighted<Material> pool(String role) {
        Weighted<Material> w = palette.get(role);
        if (w == null || w.isEmpty()) {
            String alias = switch (role) {
                case "wall" -> "masonry-wall";
                case "floor" -> "masonry-floor";
                default -> null;
            };
            if (alias != null) {
                w = palette.get(alias);
            }
        }
        return w;
    }

    /** The same town (palette, loot, name) laid out as another shape, at another size and with fewer finds: an outlying site. */
    Town variant(Shape newShape, int newSize, int newCount, int newDepthMin, int newDepthMax, Map<Rarity, Integer> weights) {
        return new Town(id, displayName, newShape, newSize, newDepthMin, newDepthMax, newCount, type, fallback, decay,
                lootTable, palette, loot, weights == null || weights.isEmpty() ? rarityWeights : weights, legendary, null, traces, true);
    }

    /** Reads one town. Problems are added to errors and null is returned, so a broken town is skipped, not half-used. */
    static Town parse(String id, ConfigurationSection s, Map<Rarity, Integer> globalWeights, SurfaceTraces.Config globalTraces,
                      List<String> errors) {
        int before = errors.size();
        String where = "ruins.towns." + id;

        Shape shape = Shape.STANDARD;
        String shapeName = s.getString("shape", "standard");
        try {
            shape = Shape.parse(shapeName);
        } catch (IllegalArgumentException e) {
            errors.add(where + ".shape: unknown shape '" + shapeName + "'");
        }

        int size = s.getInt("size", 12);
        int depthMin = s.getInt("depth.min", 4);
        int depthMax = s.getInt("depth.max", 6);
        if (depthMin < 1 || depthMax < depthMin || depthMax > 30) {
            errors.add(where + ".depth: need 1 <= min <= max <= 30");
        }
        int count = s.getInt("suspicious-count", 6);
        if (count < 1) {
            errors.add(where + ".suspicious-count: must be at least 1");
        }
        SuspiciousType type = parseType(s.getString("suspicious-type", "auto"), where + ".suspicious-type", errors, true);
        SuspiciousType fallback = parseType(s.getString("suspicious-default", "gravel"), where + ".suspicious-default", errors, false);
        double decay = Math.max(0, Math.min(0.95, s.getDouble("decay", 0.25)));

        NamespacedKey lootTable = null;
        String tableId = s.getString("loot-table", "");
        if (tableId != null && !tableId.isBlank()) {
            lootTable = NamespacedKey.fromString(tableId.trim());
            if (lootTable == null) {
                errors.add(where + ".loot-table: '" + tableId + "' is not a valid id");
            }
        }

        Map<String, Weighted<Material>> palette = new LinkedHashMap<>();
        ConfigurationSection p = s.getConfigurationSection("palette");
        if (p != null) {
            for (String role : p.getKeys(false)) {
                ConfigurationSection r = p.getConfigurationSection(role);
                if (r == null) {
                    errors.add(where + ".palette." + role + ": expected a list of block: weight");
                    continue;
                }
                Weighted<Material> w = new Weighted<>();
                for (String key : r.getKeys(false)) {
                    Material m = Material.matchMaterial(key);
                    if (m == null || !m.isBlock()) {
                        errors.add(where + ".palette." + role + ": '" + key + "' is not a block");
                        continue;
                    }
                    w.add(m, r.getInt(key, 1));
                }
                palette.put(role, w);
            }
        }
        for (String role : requiredRoles(shape)) {
            Weighted<Material> w = palette.get(role);
            if (w == null || w.isEmpty()) {
                errors.add(where + ".palette." + role + ": required for shape " + shape.name().toLowerCase(Locale.ROOT));
            }
        }

        Map<Rarity, Weighted<LootEntry>> loot = new EnumMap<>(Rarity.class);
        for (Rarity rarity : Rarity.values()) {
            Weighted<LootEntry> w = new Weighted<>();
            for (Map<?, ?> m : s.getMapList("loot." + rarity.name().toLowerCase(Locale.ROOT))) {
                parseEntry(m, where + ".loot." + rarity.name().toLowerCase(Locale.ROOT), errors, w);
            }
            loot.put(rarity, w);
        }
        if (lootTable == null && loot.get(Rarity.COMMON).isEmpty()) {
            errors.add(where + ".loot.common: needs at least one entry (or set loot-table)");
        }

        LootEntry legendary = null;
        ConfigurationSection leg = s.getConfigurationSection("loot.legendary");
        if (leg != null) {
            Weighted<LootEntry> one = new Weighted<>();
            parseEntry(leg.getValues(false), where + ".loot.legendary", errors, one);
            if (!one.isEmpty()) {
                legendary = one.items().get(0);
            }
        }

        Map<Rarity, Integer> weights = new EnumMap<>(globalWeights);
        ConfigurationSection rw = s.getConfigurationSection("rarity-weights");
        if (rw != null) {
            for (Rarity rarity : Rarity.values()) {
                weights.put(rarity, rw.getInt(rarity.name().toLowerCase(Locale.ROOT), weights.get(rarity)));
            }
        }

        Outliers outliers = parseOutliers(s.getConfigurationSection("outliers"), where + ".outliers", palette, errors);
        SurfaceTraces.Config traces = SurfaceTraces.parse(s.getConfigurationSection("surface-traces"), globalTraces,
                where + ".surface-traces", errors);

        if (errors.size() > before) {
            return null;
        }
        return new Town(id, s.getString("display-name", id), shape, size, depthMin, depthMax, count, type, fallback, decay,
                lootTable, palette, loot, weights, legendary, outliers, traces, false);
    }

    private static Outliers parseOutliers(ConfigurationSection o, String where, Map<String, Weighted<Material>> palette,
                                          List<String> errors) {
        if (o == null || !o.getBoolean("enabled", true)) {
            return null;
        }
        Outliers out = new Outliers();
        out.countMin = o.getInt("count.min", out.countMin);
        out.countMax = o.getInt("count.max", out.countMax);
        out.distanceMin = o.getInt("distance.min", out.distanceMin);
        out.distanceMax = o.getInt("distance.max", out.distanceMax);
        out.sizeMin = o.getInt("size.min", out.sizeMin);
        out.sizeMax = o.getInt("size.max", out.sizeMax);
        out.depthMin = o.getInt("depth.min", out.depthMin);
        out.depthMax = o.getInt("depth.max", out.depthMax);
        out.suspiciousMin = o.getInt("suspicious-count.min", out.suspiciousMin);
        out.suspiciousMax = o.getInt("suspicious-count.max", out.suspiciousMax);
        if (out.countMin < 0 || out.countMax < out.countMin || out.countMax > 6) {
            errors.add(where + ".count: need 0 <= min <= max <= 6");
        }
        if (out.distanceMin < 8 || out.distanceMax < out.distanceMin || out.distanceMax > 200) {
            errors.add(where + ".distance: need 8 <= min <= max <= 200");
        }
        if (out.sizeMin < 4 || out.sizeMax < out.sizeMin || out.sizeMax > 12) {
            errors.add(where + ".size: need 4 <= min <= max <= 12");
        }
        if (out.depthMin < 1 || out.depthMax < out.depthMin || out.depthMax > 12) {
            errors.add(where + ".depth: need 1 <= min <= max <= 12");
        }
        if (out.suspiciousMin < 1 || out.suspiciousMax < out.suspiciousMin) {
            errors.add(where + ".suspicious-count: need 1 <= min <= max");
        }
        ConfigurationSection shapes = o.getConfigurationSection("shapes");
        if (shapes == null) {
            errors.add(where + ".shapes: list the shapes and their weights, e.g. {well: 3, cellar: 2}");
        } else {
            for (String key : shapes.getKeys(false)) {
                try {
                    Shape sh = Shape.parse(key);
                    if (!Shape.SITE_SHAPES.contains(sh)) {
                        errors.add(where + ".shapes: '" + key + "' is not a small shape (use watchtower, well, cellar or graveyard)");
                        continue;
                    }
                    int weight = shapes.getInt(key, 1);
                    if (weight > 0) {
                        out.shapes.put(sh, weight);
                    }
                } catch (IllegalArgumentException e) {
                    errors.add(where + ".shapes: unknown shape '" + key + "'");
                }
            }
            if (out.shapes.isEmpty()) {
                errors.add(where + ".shapes: needs at least one shape with a weight above 0");
            }
        }
        for (String role : List.of("wall", "floor", "rubble")) {
            Weighted<Material> w = palette.get(role);
            if (w == null || w.isEmpty()) {
                w = palette.get(role.equals("wall") ? "masonry-wall" : role.equals("floor") ? "masonry-floor" : role);
            }
            if (w == null || w.isEmpty()) {
                errors.add(where + ": the town needs a " + role + " palette role for its outlying sites");
            }
        }
        ConfigurationSection rw = o.getConfigurationSection("rarity-weights");
        if (rw != null) {
            for (Rarity r : Rarity.values()) {
                if (rw.contains(r.name().toLowerCase(Locale.ROOT))) {
                    out.rarityWeights.put(r, Math.max(0, rw.getInt(r.name().toLowerCase(Locale.ROOT))));
                }
            }
        }
        return out;
    }

    private static SuspiciousType parseType(String value, String where, List<String> errors, boolean allowAuto) {
        try {
            SuspiciousType t = SuspiciousType.valueOf(value.toUpperCase(Locale.ROOT));
            if (t == SuspiciousType.AUTO && !allowAuto) {
                errors.add(where + ": must be sand or gravel");
            }
            return t;
        } catch (IllegalArgumentException e) {
            errors.add(where + ": '" + value + "' is not " + (allowAuto ? "auto, sand or gravel" : "sand or gravel"));
            return SuspiciousType.GRAVEL;
        }
    }

    private static List<String> requiredRoles(Shape shape) {
        return switch (shape) {
            case TWO_STYLES -> List.of("masonry-wall", "masonry-floor", "timber-wall", "timber-floor", "rubble");
            default -> List.of("wall", "floor", "rubble");
        };
    }

    static void parseEntry(Map<?, ?> m, String where, List<String> errors, Weighted<LootEntry> into) {
        Object itemName = m.get("item");
        Material material = itemName == null ? null : Material.matchMaterial(String.valueOf(itemName));
        if (material == null || !material.isItem()) {
            errors.add(where + ": '" + itemName + "' is not an item");
            return;
        }
        String name = m.get("name") == null ? null : String.valueOf(m.get("name"));
        List<String> lore = new ArrayList<>();
        if (m.get("lore") instanceof List<?> lines) {
            for (Object line : lines) {
                lore.add(String.valueOf(line));
            }
        }
        int min = 1;
        int max = 1;
        Object amount = m.get("amount");
        if (amount != null) {
            String text = String.valueOf(amount).trim();
            try {
                int dash = text.indexOf('-', 1);
                if (dash > 0) {
                    min = Integer.parseInt(text.substring(0, dash).trim());
                    max = Integer.parseInt(text.substring(dash + 1).trim());
                } else {
                    min = Integer.parseInt(text);
                    max = min;
                }
            } catch (NumberFormatException e) {
                errors.add(where + ": amount '" + text + "' is not a number or a range like 1-3");
                return;
            }
            if (min < 1 || max < min) {
                errors.add(where + ": amount '" + text + "' is not valid");
                return;
            }
        }
        double damage = m.get("damage") instanceof Number n ? n.doubleValue() : 0;
        int weight = m.get("weight") instanceof Number n ? n.intValue() : 10;
        into.add(new LootEntry(material, name, lore, min, max, Math.max(0, Math.min(1, damage))), weight);
    }
}
