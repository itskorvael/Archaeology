package io.github.itskorvael.archaeology;

import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** The nests: section of config.yml. Wild, small, random sites; not related to the five ruins. */
final class NestSettings {
    boolean enabled;
    /** Empty means every normal (overworld-type) world. */
    Set<String> worlds = new LinkedHashSet<>();
    Set<String> biomes = new LinkedHashSet<>();
    int depthMin = 1;
    int depthMax = 3;
    int blocksMin = 1;
    int blocksMax = 4;
    double chunkChance = 0.05;
    boolean spawnOverTime = true;
    int intervalMinutes = 360;
    int attempts = 5;
    int minDistanceBetween = 48;
    int maxUnbrushedPerRegion = 3;
    int maxUnbrushedWorld = 40;
    int minDistanceFromSpawn = 64;
    int minDistanceFromRuin = 16;
    int minDistanceFromPlayer = 24;
    int clearRadius = 6;
    int removeUnbrushedAfterDays = 14;
    boolean seasonsEnabled;
    String seasonPlaceholder = "";
    Set<String> seasonsAllowed = new LinkedHashSet<>();
    /** Season text (matched with "contains") to a factor on the egg chance of both kinds of nest. */
    Map<String, Double> seasonEggMultiplier = new LinkedHashMap<>();
    /** In these seasons unbrushed nests older than washGraceHours are put back to plain ground. */
    Set<String> seasonWashAway = new LinkedHashSet<>();
    int washGraceHours = 24;
    double eggChance = 0.10;
    int eggMaxUnfoundPerRegion = 1;
    // soil nests (option B): pockets of suspicious sand or gravel buried in ordinary ground
    boolean soilEnabled = true;
    Set<String> soilBiomes = new LinkedHashSet<>();
    Set<Material> soilSurface = new LinkedHashSet<>();
    Set<Material> soilGround = new LinkedHashSet<>();
    String soilType = "sand";
    double soilEggChance = 0.05;
    // surface signs: a lone plant above some nests, so a keen eye can spot them
    boolean signsEnabled = true;
    double signChance = 0.6;
    int signsMax = 2;
    List<Material> signMaterials = new ArrayList<>(List.of(Material.DEAD_BUSH));
    // eggshell fragments: a scrap of shell found in nest blocks, used to recharge the Pitcher Filter (Thirst plugin)
    boolean fragmentsEnabled = true;
    double fragmentChance = 0.25;
    Material fragmentItem = Material.PRISMARINE_SHARD;
    String fragmentName = "Eggshell Fragment";
    List<String> fragmentLore = new ArrayList<>(List.of("A scrap of shell from an old nest.", "It cannot be grown or made."));
    // the Dowsing Rod
    boolean rodEnabled = true;
    int rodUses = 30;
    int rodRange = 10;
    int rodCooldownTicks = 30;
    String rodName = "Dowsing Rod";
    List<String> rodRecipe = new ArrayList<>(List.of("STICK", "STICK", "COPPER_INGOT", "COPPER_INGOT"));
    final Map<Town.Rarity, Integer> rarityWeights = new EnumMap<>(Town.Rarity.class);
    final Map<Town.Rarity, Weighted<LootEntry>> loot = new EnumMap<>(Town.Rarity.class);

    boolean worldAllowed(String name) {
        return worlds.isEmpty() || worlds.contains(name);
    }

    /** Reads the section. Problems are added to errors; a section with problems is not used. */
    static NestSettings parse(ConfigurationSection s, List<String> errors) {
        NestSettings n = new NestSettings();
        n.rarityWeights.put(Town.Rarity.COMMON, 70);
        n.rarityWeights.put(Town.Rarity.UNCOMMON, 22);
        n.rarityWeights.put(Town.Rarity.RARE, 8);
        for (Town.Rarity r : Town.Rarity.values()) {
            n.loot.put(r, new Weighted<>());
        }
        if (s == null) {
            return n;
        }
        int before = errors.size();
        String where = "nests";
        n.enabled = s.getBoolean("enabled", true);
        for (String w : s.getStringList("worlds")) {
            n.worlds.add(w);
        }
        for (String b : s.getStringList("biomes")) {
            n.biomes.add(b.toLowerCase(Locale.ROOT).replace("minecraft:", ""));
        }
        if (n.biomes.isEmpty()) {
            errors.add(where + ".biomes: needs at least one biome");
        }
        n.depthMin = s.getInt("depth.min", 1);
        n.depthMax = s.getInt("depth.max", 3);
        if (n.depthMin < 1 || n.depthMax < n.depthMin || n.depthMax > 6) {
            errors.add(where + ".depth: need 1 <= min <= max <= 6");
        }
        n.blocksMin = s.getInt("blocks.min", 1);
        n.blocksMax = s.getInt("blocks.max", 4);
        if (n.blocksMin < 1 || n.blocksMax < n.blocksMin || n.blocksMax > 9) {
            errors.add(where + ".blocks: need 1 <= min <= max <= 9");
        }
        n.chunkChance = Math.max(0, Math.min(1, s.getDouble("chunk-chance", 0.05)));
        n.spawnOverTime = s.getBoolean("spawn-over-time.enabled", true);
        n.intervalMinutes = Math.max(1, s.getInt("spawn-over-time.interval-minutes", 360));
        n.attempts = Math.max(1, Math.min(100, s.getInt("spawn-over-time.attempts", 5)));
        n.minDistanceBetween = Math.max(0, s.getInt("min-distance-between", 48));
        n.maxUnbrushedPerRegion = Math.max(0, s.getInt("max-unbrushed-per-region", 3));
        n.maxUnbrushedWorld = Math.max(0, s.getInt("max-unbrushed-world", 40));
        n.minDistanceFromSpawn = Math.max(0, s.getInt("min-distance-from-spawn", 64));
        n.minDistanceFromRuin = Math.max(0, s.getInt("min-distance-from-ruin", 16));
        n.minDistanceFromPlayer = Math.max(0, s.getInt("min-distance-from-player", 24));
        n.clearRadius = Math.max(0, Math.min(12, s.getInt("clear-radius-of-builds", 6)));
        n.removeUnbrushedAfterDays = Math.max(0, s.getInt("remove-unbrushed-after-days", 14));
        n.seasonsEnabled = s.getBoolean("seasons.enabled", false);
        n.seasonPlaceholder = s.getString("seasons.placeholder", "");
        for (String a : s.getStringList("seasons.allowed")) {
            n.seasonsAllowed.add(a.toLowerCase(Locale.ROOT));
        }
        if (n.seasonsEnabled && (n.seasonPlaceholder == null || n.seasonPlaceholder.isBlank() || n.seasonsAllowed.isEmpty())) {
            errors.add(where + ".seasons: set both placeholder and allowed, or turn seasons.enabled off");
        }
        ConfigurationSection mult = s.getConfigurationSection("seasons.egg-multiplier");
        if (mult != null) {
            for (String key : mult.getKeys(false)) {
                n.seasonEggMultiplier.put(key.toLowerCase(Locale.ROOT), Math.max(0, Math.min(10, mult.getDouble(key, 1.0))));
            }
        }
        for (String w : s.getStringList("seasons.wash-away")) {
            n.seasonWashAway.add(w.toLowerCase(Locale.ROOT));
        }
        n.washGraceHours = Math.max(0, s.getInt("seasons.wash-away-grace-hours", 24));
        n.eggChance = Math.max(0, Math.min(1, s.getDouble("egg.chance", 0.10)));
        n.eggMaxUnfoundPerRegion = Math.max(0, s.getInt("egg.max-unfound-per-region", 1));
        n.soilEnabled = s.getBoolean("soil.enabled", true);
        for (String b : s.getStringList("soil.biomes")) {
            n.soilBiomes.add(b.toLowerCase(Locale.ROOT).replace("minecraft:", ""));
        }
        readMaterials(s.getStringList("soil.surface"), n.soilSurface, where + ".soil.surface", errors);
        readMaterials(s.getStringList("soil.ground"), n.soilGround, where + ".soil.ground", errors);
        n.soilType = s.getString("soil.type", "sand").toLowerCase(Locale.ROOT);
        if (!n.soilType.equals("sand") && !n.soilType.equals("gravel")) {
            errors.add(where + ".soil.type: must be sand or gravel");
        }
        n.soilEggChance = Math.max(0, Math.min(1, s.getDouble("soil.egg-chance", 0.05)));
        if (n.soilEnabled && (n.soilBiomes.isEmpty() || n.soilSurface.isEmpty() || n.soilGround.isEmpty())) {
            errors.add(where + ".soil: needs biomes, surface and ground lists, or turn soil.enabled off");
        }
        n.signsEnabled = s.getBoolean("signs.enabled", true);
        n.signChance = Math.max(0, Math.min(1, s.getDouble("signs.chance", 0.6)));
        n.signsMax = Math.max(1, Math.min(4, s.getInt("signs.max", 2)));
        if (s.contains("signs.materials")) {
            n.signMaterials.clear();
            readMaterials(s.getStringList("signs.materials"), n.signMaterials, where + ".signs.materials", errors);
        }
        n.fragmentsEnabled = s.getBoolean("fragments.enabled", true);
        n.fragmentChance = Math.max(0, Math.min(1, s.getDouble("fragments.chance", 0.25)));
        String fragItem = s.getString("fragments.item", "PRISMARINE_SHARD");
        Material fm = Material.matchMaterial(fragItem == null ? "" : fragItem.trim().toUpperCase(Locale.ROOT));
        if (fm == null || !fm.isItem() || fm.isAir()) {
            errors.add(where + ".fragments.item: '" + fragItem + "' is not an item");
        } else {
            n.fragmentItem = fm;
        }
        n.fragmentName = s.getString("fragments.name", "Eggshell Fragment");
        if (s.contains("fragments.lore")) {
            n.fragmentLore = new ArrayList<>(s.getStringList("fragments.lore"));
        }
        n.rodEnabled = s.getBoolean("rod.enabled", true);
        n.rodUses = Math.max(1, Math.min(500, s.getInt("rod.uses", 30)));
        n.rodRange = Math.max(2, Math.min(48, s.getInt("rod.range", 10)));
        n.rodCooldownTicks = Math.max(0, s.getInt("rod.cooldown-ticks", 30));
        n.rodName = s.getString("rod.name", "Dowsing Rod");
        List<String> recipe = s.getStringList("rod.recipe");
        if (!recipe.isEmpty()) {
            if (recipe.size() > 9) {
                errors.add(where + ".rod.recipe: at most 9 items");
            }
            n.rodRecipe = new ArrayList<>(recipe);
        }
        ConfigurationSection rw = s.getConfigurationSection("rarity-weights");
        if (rw != null) {
            for (Town.Rarity r : Town.Rarity.values()) {
                n.rarityWeights.put(r, Math.max(0, rw.getInt(r.name().toLowerCase(Locale.ROOT), n.rarityWeights.get(r))));
            }
        }
        for (Town.Rarity r : Town.Rarity.values()) {
            String key = r.name().toLowerCase(Locale.ROOT);
            List<String> sub = new ArrayList<>();
            for (Map<?, ?> m : s.getMapList("loot." + key)) {
                Town.parseEntry(m, where + ".loot." + key, sub, n.loot.get(r));
            }
            errors.addAll(sub);
        }
        if (n.loot.get(Town.Rarity.COMMON).isEmpty()) {
            errors.add(where + ".loot.common: needs at least one entry");
        }
        if (errors.size() > before) {
            n.enabled = false;
        }
        return n;
    }

    private static void readMaterials(List<String> names, java.util.Collection<Material> into, String where, List<String> errors) {
        for (String name : names) {
            Material m = Material.matchMaterial(name);
            if (m == null || !m.isBlock()) {
                errors.add(where + ": '" + name + "' is not a block");
            } else {
                into.add(m);
            }
        }
    }
}
