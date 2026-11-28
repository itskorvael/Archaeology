package io.github.itskorvael.archaeology;

import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BrushableBlock;
import org.bukkit.block.BlockFace;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.Recipe;
import org.bukkit.inventory.ShapelessRecipe;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/**
 * The nest checks, run from RuinProbe on the same scratch server. Everything happens in a flat world with sand and
 * gravel sites built by hand; the nest settings are changed directly on the live settings object so each rule can be
 * tested alone. Not covered: the "player nearby" rule (no players), a closed season gate (no PlaceholderAPI) and real
 * brushing with a client.
 */
final class NestProbe {
    interface Checker {
        void check(String name, boolean ok, String detail);

        void log(String message);
    }

    private static final int GROUND = 40;
    private static final int AX = 8000;
    private static final int AZ = 8000;
    private static final int BX = 8200;
    private static final int CX = 8400;
    private static final int R = 24;
    private static final String STATE_FILE = "nest-probe-state.txt";

    private final ArchaeologyPlugin plugin;
    private final NestService service;
    private final World world;
    private final Checker out;
    private final BiFunction<Boolean, List<String>, CommandSender> fakeSender;
    private String biome;

    NestProbe(ArchaeologyPlugin plugin, Checker out, BiFunction<Boolean, List<String>, CommandSender> fakeSender) {
        this.plugin = plugin;
        this.service = plugin.nestService();
        this.world = Bukkit.getWorlds().get(0);
        this.out = out;
        this.fakeSender = fakeSender;
    }

    private NestSettings s() {
        return plugin.nestSettings();
    }

    private NestStore store() {
        return plugin.nestStore();
    }

    private void check(String name, boolean ok, String detail) {
        out.check("nests: " + name, ok, detail);
    }

    private void check(String name, boolean ok) {
        check(name, ok, "");
    }

    private CompletableFuture<Void> waitTicks(int ticks) {
        CompletableFuture<Void> f = new CompletableFuture<>();
        Bukkit.getScheduler().runTaskLater(plugin, () -> f.complete(null), ticks);
        return f;
    }

    private static CompletableFuture<Void> done() {
        return CompletableFuture.completedFuture(null);
    }

    // ------------------------------------------------------------------ entry points

    CompletableFuture<Void> phase1() {
        // site A is long (x 7976 to 8130) so spots 40 to 130 blocks apart exist; B (gravel) starts the next 512 region
        build(AX - R, AX + 130, AZ - R, AZ + R, "sand");
        build(BX - R, BX + R, AZ - R, AZ + R, "gravel");
        build(CX - R, CX + R, AZ - R, AZ + R, "grass");
        biome = world.getBiome(AX, GROUND, AZ).getKey().getKey();
        out.log("INFO nest test biome is " + biome);
        return done()
                .thenCompose(v -> step("config", this::configChecks))
                .thenCompose(v -> step("rules", this::ruleChecks))
                .thenCompose(v -> step("placing and loot", this::placingChecks))
                .thenCompose(v -> step("surface signs", this::signChecks))
                .thenCompose(v -> step("eggshell fragments", this::fragmentChecks))
                .thenCompose(v -> step("eggs", this::eggChecks))
                .thenCompose(v -> step("soil nests", this::soilChecks))
                .thenCompose(v -> step("dowsing rod", this::rodChecks))
                .thenCompose(v -> step("seasons", this::seasonChecks))
                .thenCompose(v -> step("found, brushed, old, removed", this::lifecycleChecks))
                .thenCompose(v -> step("triggers", this::triggerChecks))
                .thenCompose(v -> step("persistence", this::persistenceChecks))
                .thenCompose(v -> step("command", this::commandChecks));
    }

    CompletableFuture<Void> phase2() {
        File f = new File(plugin.getDataFolder(), STATE_FILE);
        List<String> lines;
        try {
            lines = Files.readAllLines(f.toPath());
        } catch (IOException e) {
            check("probe state from phase 1 is present", false, e.toString());
            return done();
        }
        String[] p = lines.get(0).split(" ");
        int id = Integer.parseInt(p[0]);
        int x = Integer.parseInt(p[1]);
        int y = Integer.parseInt(p[2]);
        int z = Integer.parseInt(p[3]);
        NestRecord rec = store().get(id);
        check("after the restart the nest is still on the list", rec != null && rec.x == x && rec.y == y && rec.z == z
                && rec.positions.size() == Integer.parseInt(p[4]), String.valueOf(rec));
        check("after the restart nests are on, as the default config says", s().enabled);
        if (rec == null) {
            return done();
        }
        check("the nest's blocks are still suspicious in the world", world.getBlockAt(x, y, z).getType() == Material.SUSPICIOUS_SAND);
        check("the nest still remembers what it replaced", rec.originals.stream().allMatch(o -> o.startsWith("minecraft:sand")),
                rec.originals.toString());
        List<String> said = new ArrayList<>();
        new NestCommand(plugin).onCommand(fakeSender.apply(true, said), plugin.getCommand("nests"), "nests", new String[] {"list"});
        check("/nests list shows it after the restart", said.stream().anyMatch(m -> m.contains("#" + id + " ")), said.toString());
        service.remove(rec);
        check("removing it puts the sand back", world.getBlockAt(x, y, z).getType() == Material.SAND
                && store().get(id) == null);
        return done();
    }

    private CompletableFuture<Void> step(String name, Supplier<CompletableFuture<Void>> body) {
        out.log("== nests: " + name);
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
            return done();
        }
    }

    // ------------------------------------------------------------------ helpers

    /** Flat ground of one kind over a rectangle; the chunks are held loaded so rules that need neighbours can run. */
    private void build(int minX, int maxX, int minZ, int maxZ, String kind) {
        int bottom = GROUND - 40;
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                for (int y = bottom; y <= GROUND + 8; y++) {
                    Material m;
                    if (y > GROUND) {
                        m = Material.AIR;
                    } else if (y <= bottom + 1) {
                        m = Material.STONE;
                    } else {
                        m = switch (kind) {
                            case "sand" -> Material.SAND;
                            case "gravel" -> Material.GRAVEL;
                            default -> y == GROUND ? Material.GRASS_BLOCK : y >= GROUND - 3 ? Material.DIRT : Material.STONE;
                        };
                    }
                    world.getBlockAt(x, y, z).setType(m, false);
                }
            }
        }
        for (int cx = Math.floorDiv(minX - 8, 16); cx <= Math.floorDiv(maxX + 8, 16); cx++) {
            for (int cz = Math.floorDiv(minZ - 8, 16); cz <= Math.floorDiv(maxZ + 8, 16); cz++) {
                world.addPluginChunkTicket(cx, cz, plugin);
            }
        }
    }

    /** Loose, known settings, then the one thing a test wants to change. */
    private void defaults() {
        for (NestRecord r : store().all()) {
            service.remove(r);
        }
        NestSettings s = s();
        s.enabled = true;
        s.worlds.clear();
        s.biomes.clear();
        s.biomes.add(biome);
        s.depthMin = 1;
        s.depthMax = 3;
        s.blocksMin = 1;
        s.blocksMax = 4;
        s.chunkChance = 0;
        s.spawnOverTime = true;
        s.attempts = 5;
        s.minDistanceBetween = 48;
        s.maxUnbrushedPerRegion = 3;
        s.maxUnbrushedWorld = 40;
        s.minDistanceFromSpawn = 64;
        s.minDistanceFromRuin = 16;
        s.minDistanceFromPlayer = 24;
        s.clearRadius = 6;
        s.removeUnbrushedAfterDays = 14;
        s.seasonsEnabled = false;
        s.seasonPlaceholder = "";
        s.seasonsAllowed.clear();
        s.seasonEggMultiplier.clear();
        s.seasonWashAway.clear();
        s.washGraceHours = 24;
        plugin.seasonGate().forceSeason(null);
        s.eggChance = 0;
        s.eggMaxUnfoundPerRegion = 1;
        s.soilEnabled = false;
        s.soilBiomes.clear();
        s.soilBiomes.add(biome);
        s.soilSurface.clear();
        s.soilSurface.addAll(List.of(Material.GRASS_BLOCK, Material.DIRT, Material.COARSE_DIRT, Material.PODZOL));
        s.soilGround.clear();
        s.soilGround.addAll(List.of(Material.DIRT, Material.COARSE_DIRT, Material.ROOTED_DIRT, Material.PODZOL));
        s.soilType = "sand";
        s.soilEggChance = 0;
        s.fragmentsEnabled = false;
        s.fragmentChance = 0.25;
        s.signsEnabled = false;
        s.signChance = 1;
        s.signsMax = 2;
        s.signMaterials.clear();
        s.signMaterials.add(Material.DEAD_BUSH);
        s.rodEnabled = true;
        s.rodUses = 30;
        s.rodRange = 10;
        s.rodCooldownTicks = 0;
    }

    private NestPlanner.Outcome at(int x, int z) {
        return new NestPlanner(plugin, s()).tryAt(world, x, z, false);
    }

    private NestPlanner.Plan planAt(int x, int z) {
        NestPlanner.Outcome o = at(x, z);
        if (!o.ok()) {
            throw new IllegalStateException("expected a nest to fit at " + x + " " + z + " but: " + o.reason());
        }
        return o.plan();
    }

    private boolean reason(NestPlanner.Outcome o, String part) {
        return !o.ok() && o.reason().contains(part);
    }

    private Set<Material> lootMaterials() {
        Set<Material> set = new HashSet<>();
        for (Weighted<LootEntry> w : s().loot.values()) {
            for (LootEntry e : w.items()) {
                set.add(e.material);
            }
        }
        return set;
    }

    // ------------------------------------------------------------------ config

    private CompletableFuture<Void> configChecks() {
        // the shipped config.yml, read from the jar
        YamlConfiguration shipped = YamlConfiguration.loadConfiguration(new java.io.InputStreamReader(
                plugin.getResource("config.yml"), java.nio.charset.StandardCharsets.UTF_8));
        List<String> errors = new ArrayList<>();
        NestSettings n = NestSettings.parse(shipped.getConfigurationSection("nests"), errors);
        check("the shipped nests section has no problems", errors.isEmpty(), errors.toString());
        check("nests are on by default", n.enabled);
        check("nest depth is 1-3 and 1-4 blocks", n.depthMin == 1 && n.depthMax == 3 && n.blocksMin == 1 && n.blocksMax == 4);
        check("warm sandy biomes are listed", n.biomes.containsAll(List.of("desert", "badlands", "beach")), n.biomes.toString());
        check("there are common, uncommon and rare nest finds", !n.loot.get(Town.Rarity.COMMON).isEmpty()
                && !n.loot.get(Town.Rarity.UNCOMMON).isEmpty() && !n.loot.get(Town.Rarity.RARE).isEmpty());
        boolean named = false;
        boolean egg = false;
        for (Weighted<LootEntry> w : n.loot.values()) {
            for (LootEntry e : w.items()) {
                named |= (e.name != null && !e.name.isEmpty()) || !e.lore.isEmpty();
                egg |= e.material == Material.SNIFFER_EGG;
            }
        }
        check("nest finds have no names or lore (a nest is never lore)", !named);
        check("the egg is not in the random lists, it is placed by the egg rule", !egg);
        check("seeds are among the common finds", n.loot.get(Town.Rarity.COMMON).items().stream()
                .anyMatch(e -> e.material == Material.PITCHER_POD)
                && n.loot.get(Town.Rarity.COMMON).items().stream().anyMatch(e -> e.material == Material.TORCHFLOWER_SEEDS));
        check("the egg is at most one unfound per region", n.eggMaxUnfoundPerRegion == 1 && n.eggChance > 0 && n.eggChance < 1);

        check("soil nests are on in the shipped config, in warm open biomes only", n.soilEnabled
                && n.soilBiomes.containsAll(List.of("plains", "savanna")) && !n.soilBiomes.contains("desert"), n.soilBiomes.toString());
        check("soil nests use grass/dirt surfaces and dirt grounds", n.soilSurface.contains(Material.GRASS_BLOCK)
                && n.soilGround.contains(Material.DIRT) && !n.soilGround.contains(Material.STONE) && n.soilType.equals("sand"));
        check("soil eggs are rarer than sand-nest eggs", n.soilEggChance > 0 && n.soilEggChance < n.eggChance);
        check("the rod defaults: 30 uses, range 10, stick and copper recipe", n.rodEnabled && n.rodUses == 30 && n.rodRange == 10
                && n.rodRecipe.equals(List.of("STICK", "STICK", "COPPER_INGOT", "COPPER_INGOT")), n.rodRecipe.toString());
        check("the shipped seasons: spring and summer allowed, winter washes nests away after 24 hours",
                n.seasonsAllowed.containsAll(List.of("spring", "summer")) && n.seasonWashAway.contains("winter") && n.washGraceHours == 24
                        && n.seasonEggMultiplier.get("spring") == 1.5 && n.seasonEggMultiplier.get("fall") == 0.5 && n.seasonPlaceholder.equals("%rs_season_{world}%") && n.seasonsEnabled,
                n.seasonEggMultiplier + " " + n.seasonWashAway);
        List<String> badSoil = new ArrayList<>();
        YamlConfiguration soilBroken = new YamlConfiguration();
        try {
            soilBroken.loadFromString("nests:\n  biomes: [desert]\n  loot:\n    common:\n      - {item: bone}\n  soil:\n    enabled: true\n"
                    + "    biomes: [plains]\n    surface: [grass_block, not_a_block]\n    ground: [dirt]\n    type: lava\n");
        } catch (Exception e) {
            check("soil test config parsed", false, e.toString());
        }
        NestSettings sb = NestSettings.parse(soilBroken.getConfigurationSection("nests"), badSoil);
        check("a bad soil block and a bad soil type are reported", badSoil.size() >= 2 && !sb.enabled, badSoil.toString());

        List<String> bad = new ArrayList<>();
        YamlConfiguration broken = new YamlConfiguration();
        try {
            broken.loadFromString("nests:\n  enabled: true\n  biomes: [desert]\n  depth: {min: 5, max: 2}\n  loot:\n    common: []\n");
        } catch (Exception e) {
            check("test config parsed", false, e.toString());
        }
        NestSettings b = NestSettings.parse(broken.getConfigurationSection("nests"), bad);
        check("a bad depth and an empty common list are reported and switch nests off", !b.enabled && bad.size() >= 2, bad.toString());
        List<String> none = new ArrayList<>();
        check("a missing nests section means nests are off", !NestSettings.parse(null, none).enabled);
        return done();
    }

    // ------------------------------------------------------------------ the placement rules

    private CompletableFuture<Void> ruleChecks() {
        defaults();
        // a good spot gives a good plan
        int ok = 0;
        Set<Integer> sizes = new HashSet<>();
        boolean allGood = true;
        String why = "";
        for (int i = 0; i < 40; i++) {
            int x = AX - 10 + (i % 8) * 3;
            int z = AZ - 10 + (i / 8) * 3;
            NestPlanner.Outcome o = at(x, z);
            if (!o.ok()) {
                why = o.reason();
                continue;
            }
            ok++;
            NestPlanner.Plan p = o.plan();
            sizes.add(p.positions.size());
            int y = p.positions.get(0)[1];
            for (int j = 0; j < p.positions.size(); j++) {
                int[] pos = p.positions.get(j);
                allGood &= pos[1] == y && y >= GROUND - 3 && y <= GROUND - 1;
                allGood &= Math.abs(pos[0] - x) <= 1 && Math.abs(pos[2] - z) <= 1;
                allGood &= p.originals.get(j).getMaterial() == Material.SAND;
                allGood &= p.items.get(j) != null;
            }
            allGood &= p.positions.size() >= 1 && p.positions.size() <= 4 && p.type.equals("sand");
        }
        check("sand ground gives plans (" + ok + " of 40 spots)", ok >= 35, why);
        check("every plan is 1-4 sand blocks 1-3 down, in one layer, within a 3x3", allGood);
        check("the number of blocks varies from nest to nest", sizes.size() >= 3, sizes.toString());

        check("grass ground is refused: the surface is not sand or gravel", reason(at(CX, AZ), "not sand or gravel"),
                at(CX, AZ).reason());

        s().biomes.clear();
        s().biomes.add("desert");
        check("a biome outside the list is refused", reason(at(AX, AZ), "biome"), String.valueOf(at(AX, AZ).reason()));
        defaults();

        world.getBlockAt(AX, GROUND + 3, AZ).setType(Material.STONE, false);
        check("a roof over the spot is refused", !at(AX, AZ).ok(), String.valueOf(at(AX, AZ).reason()));
        world.getBlockAt(AX, GROUND + 3, AZ).setType(Material.AIR, false);
        world.getBlockAt(AX, GROUND + 1, AZ).setType(Material.WATER, false);
        check("water over the sand is refused: it is not dry ground", reason(at(AX, AZ), "covers"), String.valueOf(at(AX, AZ).reason()));
        world.getBlockAt(AX, GROUND + 1, AZ).setType(Material.AIR, false);

        world.getBlockAt(AX + 4, GROUND + 1, AZ).setType(Material.CHEST, false);
        check("a chest 4 blocks away is refused (built block within 6)", reason(at(AX, AZ), "built block"),
                String.valueOf(at(AX, AZ).reason()));
        world.getBlockAt(AX + 4, GROUND + 1, AZ).setType(Material.AIR, false);
        world.getBlockAt(AX + 8, GROUND + 1, AZ).setType(Material.OAK_PLANKS, false);
        check("planks 8 blocks away are outside the radius and do not matter", at(AX, AZ).ok(),
                String.valueOf(at(AX, AZ).reason()));
        world.getBlockAt(AX + 8, GROUND + 1, AZ).setType(Material.AIR, false);
        world.getBlockAt(AX, GROUND - 3, AZ + 3).setType(Material.RAIL, false);
        check("a rail in the ground nearby counts too", reason(at(AX, AZ), "built block"), String.valueOf(at(AX, AZ).reason()));
        world.getBlockAt(AX, GROUND - 3, AZ + 3).setType(Material.SAND, false);
        check("natural blocks are not built blocks", !NestPlanner.isBuilt(Material.SAND) && !NestPlanner.isBuilt(Material.STONE)
                && !NestPlanner.isBuilt(Material.DEAD_BUSH) && !NestPlanner.isBuilt(Material.SANDSTONE)
                && !NestPlanner.isBuilt(Material.BEDROCK) && !NestPlanner.isBuilt(Material.RED_TERRACOTTA)
                && NestPlanner.isBuilt(Material.CHEST) && NestPlanner.isBuilt(Material.OAK_PLANKS)
                && NestPlanner.isBuilt(Material.GLASS) && NestPlanner.isBuilt(Material.WHITE_BED)
                && NestPlanner.isBuilt(Material.CUT_SANDSTONE) && NestPlanner.isBuilt(Material.STONE_BRICKS));

        // spacing
        NestRecord first = service.place(world, planAt(AX, AZ));
        check("a placed nest is remembered", store().get(first.id) != null);
        NestPlanner.Outcome near = at(AX + 20, AZ);
        check("another nest 20 blocks away is refused (48 apart)", reason(near, "closer than 48"), String.valueOf(near.reason()));
        NestPlanner.Outcome far = at(AX + 60, AZ);
        check("a spot 60 blocks away is fine", far.ok(), String.valueOf(far.reason()));
        s().minDistanceBetween = 0;
        NestPlanner.Outcome sameChunk = at(AX + 2, AZ + 2);
        check("a second nest in the same chunk is refused", reason(sameChunk, "this chunk already has"), String.valueOf(sameChunk.reason()));

        // caps
        s().maxUnbrushedPerRegion = 2;
        NestRecord second = service.place(world, planAt(AX + 40, AZ));
        NestPlanner.Outcome third = at(AX + 70, AZ);
        check("the region cap stops a third nest in the same 512x512 region", reason(third, "region already has 2"),
                String.valueOf(third.reason()));
        NestPlanner.Outcome otherRegion = at(BX, AZ);
        check("a different region is not affected", otherRegion.ok() || !otherRegion.reason().contains("region"),
                String.valueOf(otherRegion.reason()));
        s().maxUnbrushedPerRegion = 99;
        s().maxUnbrushedWorld = 2;
        NestPlanner.Outcome worldCap = at(AX + 70, AZ);
        check("the world cap stops more nests", reason(worldCap, "world already has 2"), String.valueOf(worldCap.reason()));
        s().maxUnbrushedWorld = 40;

        // spawn, ruins, seasons
        s().minDistanceFromSpawn = 1_000_000;
        check("a spot near the world spawn is refused", reason(at(AX + 70, AZ), "world spawn"), String.valueOf(at(AX + 70, AZ).reason()));
        s().minDistanceFromSpawn = 64;
        RuinRecord fake = new RuinRecord();
        fake.id = plugin.store().newId();
        fake.town = "dussvell";
        fake.world = world.getName();
        fake.min = new int[] {AX + 60, GROUND - 6, AZ - 10};
        fake.max = new int[] {AX + 80, GROUND - 3, AZ + 10};
        plugin.store().put(fake);
        check("a spot inside a ruin is refused", reason(at(AX + 70, AZ), "ruin #" + fake.id), String.valueOf(at(AX + 70, AZ).reason()));
        check("a spot 10 blocks from a ruin is refused (16 margin)", reason(at(AX + 90, AZ), "ruin #" + fake.id),
                String.valueOf(at(AX + 90, AZ).reason()));
        check("a spot 20 blocks from a ruin is fine", !reason(at(AX + 100, AZ), "ruin #"), String.valueOf(at(AX + 100, AZ).reason()));
        plugin.store().remove(fake.id);
        s().seasonsEnabled = true;
        s().seasonPlaceholder = "%rs_season%";
        s().seasonsAllowed.add("summer");
        check("seasons on but no PlaceholderAPI: the season rule is ignored, not a crash", at(AX + 70, AZ).ok(),
                String.valueOf(at(AX + 70, AZ).reason()));
        s().seasonsEnabled = false;
        check("the admin check (/nests here) gives a plan too", new NestPlanner(plugin, s()).tryAt(world, AX + 70, AZ, true).ok());

        // gravel and an unloaded chunk
        defaults();
        NestPlanner.Plan gravel = planAt(BX, AZ);
        check("gravel ground gives a gravel nest", gravel.type.equals("gravel")
                && gravel.originals.stream().allMatch(d -> d.getMaterial() == Material.GRAVEL));
        NestPlanner.Outcome unloaded = at(1_000_000, 1_000_000);
        check("an unloaded chunk is skipped, never loaded", reason(unloaded, "not loaded")
                && !world.isChunkLoaded(Math.floorDiv(1_000_000, 16), Math.floorDiv(1_000_000, 16)), String.valueOf(unloaded.reason()));
        return done();
    }

    // ------------------------------------------------------------------ placing and loot

    private CompletableFuture<Void> placingChecks() {
        defaults();
        s().eggChance = 0;
        Set<Material> allowed = lootMaterials();
        NestRecord rec = service.place(world, planAt(AX, AZ));
        boolean allSuspicious = true;
        boolean itemsOk = true;
        String detail = "";
        for (int[] p : rec.positions) {
            Block b = world.getBlockAt(p[0], p[1], p[2]);
            allSuspicious &= b.getType() == Material.SUSPICIOUS_SAND;
            if (b.getState() instanceof BrushableBlock brushable) {
                ItemStack item = brushable.getItem();
                boolean good = item != null && !item.getType().isAir() && allowed.contains(item.getType());
                ItemMeta meta = item == null ? null : item.getItemMeta();
                good &= meta != null && !meta.hasDisplayName() && !meta.hasLore();
                itemsOk &= good;
                if (!good) {
                    detail += " " + item;
                }
            } else {
                itemsOk = false;
            }
        }
        check("the nest's blocks are suspicious sand", allSuspicious);
        check("each block holds an item from the nest list, with no name or lore", itemsOk, detail);
        boolean framed = true;
        for (int[] p : rec.positions) {
            framed &= world.getBlockAt(p[0], p[1] - 1, p[2]).getType().isSolid()
                    && world.getBlockAt(p[0], p[1] + 1, p[2]).getType().isSolid();
        }
        check("solid support below and cover above every block stay in place", framed);
        check("the cover layer above the nest is untouched natural sand", world.getBlockAt(rec.x, GROUND, rec.z).getType() == Material.SAND);
        service.remove(rec);

        // loot spread over many blocks, counted by items that belong to one rarity only: 70/22/8 by default
        Set<Material> commonOnly = new HashSet<>();
        Set<Material> uncommonOnly = new HashSet<>();
        Set<Material> rareOnly = new HashSet<>();
        Set<Material> inCommon = new HashSet<>();
        Set<Material> inRare = new HashSet<>();
        for (LootEntry e : s().loot.get(Town.Rarity.COMMON).items()) {
            inCommon.add(e.material);
        }
        for (LootEntry e : s().loot.get(Town.Rarity.RARE).items()) {
            inRare.add(e.material);
        }
        for (Material m : inCommon) {
            if (!inRare.contains(m)) {
                commonOnly.add(m);
            }
        }
        for (Material m : inRare) {
            if (!inCommon.contains(m)) {
                rareOnly.add(m);
            }
        }
        for (LootEntry e : s().loot.get(Town.Rarity.UNCOMMON).items()) {
            if (!inCommon.contains(e.material) && !inRare.contains(e.material)) {
                uncommonOnly.add(e.material);
            }
        }
        int common = 0;
        int uncommon = 0;
        int rare = 0;
        int total = 0;
        Set<Material> seen = new HashSet<>();
        for (int i = 0; i < 400; i++) {
            NestPlanner.Plan p = planAt(AX + 4 + (i % 8), AZ + 4 + (i / 8 % 8));
            for (ItemStack item : p.items) {
                total++;
                seen.add(item.getType());
                common += commonOnly.contains(item.getType()) ? 1 : 0;
                uncommon += uncommonOnly.contains(item.getType()) ? 1 : 0;
                rare += rareOnly.contains(item.getType()) ? 1 : 0;
            }
        }
        double cShare = common / (double) total;
        double uShare = uncommon / (double) total;
        check("common-only finds are about 55% of all (" + Math.round(cShare * 100) + "%)", cShare > 0.44 && cShare < 0.65, "share=" + cShare);
        check("uncommon finds are about 22% (" + Math.round(uShare * 100) + "%)", uShare > 0.12 && uShare < 0.32, "share=" + uShare);
        check("the rare-only find comes up but rarely (" + rare + " of " + total + ")", rare >= 1 && rare < total * 0.08, "rare=" + rare);
        check("the loot varies a lot between blocks", seen.size() >= 8, seen.size() + " kinds");
        return done();
    }

    // ------------------------------------------------------------------ surface signs

    private CompletableFuture<Void> signChecks() {
        defaults();
        s().signsEnabled = true;
        s().signChance = 1;
        s().signsMax = 2;
        boolean always = true;
        boolean capped = true;
        boolean onSurface = true;
        boolean aboveNest = true;
        int signsSeen = 0;
        for (int i = 0; i < 12; i++) {
            NestRecord rec = service.place(world, planAt(AX + 4 * i, AZ - 10 + (i % 3)));
            always &= !rec.signs.isEmpty();
            capped &= rec.signs.size() <= 2;
            for (String line : rec.signs) {
                signsSeen++;
                String[] f = line.split(" ");
                int x = Integer.parseInt(f[0]);
                int y = Integer.parseInt(f[1]);
                int z = Integer.parseInt(f[2]);
                onSurface &= y == GROUND + 1 && world.getBlockAt(x, y, z).getType() == Material.DEAD_BUSH
                        && world.getBlockAt(x, y - 1, z).getType() == Material.SAND;
                boolean over = false;
                for (int[] pos : rec.positions) {
                    over |= pos[0] == x && pos[2] == z;
                }
                aboveNest &= over;
            }
            service.remove(rec);
            for (String line : rec.signs) {
                String[] f = line.split(" ");
                onSurface &= world.getBlockAt(Integer.parseInt(f[0]), Integer.parseInt(f[1]), Integer.parseInt(f[2])).getType() == Material.AIR;
            }
        }
        check("with chance 1 every sand nest gets a sign (" + signsSeen + " signs in 12 nests)", always);
        check("a nest never has more than signs.max signs", capped);
        check("each sign is a dead bush on the sand surface, and is gone again after the nest is removed", onSurface);
        check("each sign stands directly above one of the nest's blocks", aboveNest);
        check("a dead bush is not counted as a built block", !NestPlanner.isBuilt(Material.DEAD_BUSH));

        s().signChance = 0;
        NestRecord none = service.place(world, planAt(AX, AZ));
        check("with chance 0 there are no signs", none.signs.isEmpty());
        service.remove(none);
        s().signChance = 1;
        s().signsEnabled = false;
        NestRecord off = service.place(world, planAt(AX, AZ));
        check("with signs off there are no signs", off.signs.isEmpty());
        service.remove(off);
        s().signsEnabled = true;

        // gravel: a dead bush cannot stand on it, so no sign is placed and nothing breaks
        defaults();
        s().signsEnabled = true;
        NestRecord gravel = service.place(world, planAt(BX, AZ));
        check("a gravel nest gets no dead bush (it cannot stand there)", gravel.signs.isEmpty() && gravel.type.equals("gravel"));
        service.remove(gravel);

        // a sign a player replaced is not touched; a fully brushed nest loses its sign on the next prune
        defaults();
        s().signsEnabled = true;
        NestRecord a = service.place(world, planAt(AX, AZ));
        String[] f = a.signs.get(0).split(" ");
        Block signBlock = world.getBlockAt(Integer.parseInt(f[0]), Integer.parseInt(f[1]), Integer.parseInt(f[2]));
        signBlock.setType(Material.STONE, false);
        service.remove(a);
        check("a block that is no longer the sign plant is left alone when the nest goes", signBlock.getType() == Material.STONE);
        signBlock.setType(Material.AIR, false);

        NestRecord b = service.place(world, planAt(AX, AZ));
        String[] g = b.signs.get(0).split(" ");
        Block bush = world.getBlockAt(Integer.parseInt(g[0]), Integer.parseInt(g[1]), Integer.parseInt(g[2]));
        for (int[] p : b.positions) {
            world.getBlockAt(p[0], p[1], p[2]).setType(Material.SAND, false);
        }
        int[] r = service.prune();
        check("pruning a fully brushed nest also removes its sign", r[0] >= 1 && bush.getType() == Material.AIR && store().get(b.id) == null);

        // restoring an expired nest removes the sign too
        NestRecord c = service.place(world, planAt(AX, AZ));
        String[] h = c.signs.get(0).split(" ");
        Block bush2 = world.getBlockAt(Integer.parseInt(h[0]), Integer.parseInt(h[1]), Integer.parseInt(h[2]));
        c.created = System.currentTimeMillis() - 20L * 24 * 3600_000L;
        int[] r2 = service.prune();
        check("an expired nest is restored with its sign removed", r2[1] >= 1 && bush2.getType() == Material.AIR);

        // saved with the nest
        NestRecord d = service.place(world, planAt(AX, AZ));
        store().save();
        NestStore reread = new NestStore(plugin);
        reread.load();
        NestRecord back = reread.get(d.id);
        check("signs are saved in nests.yml and read back", back != null && back.signs.equals(d.signs) && !d.signs.isEmpty());
        service.remove(d);

        // config
        List<String> errors = new ArrayList<>();
        YamlConfiguration shipped = YamlConfiguration.loadConfiguration(new java.io.InputStreamReader(
                plugin.getResource("config.yml"), java.nio.charset.StandardCharsets.UTF_8));
        NestSettings n = NestSettings.parse(shipped.getConfigurationSection("nests"), errors);
        check("the shipped signs: on, 60%, up to 2, dead bush", n.signsEnabled && n.signChance == 0.6 && n.signsMax == 2
                && n.signMaterials.equals(List.of(Material.DEAD_BUSH)), n.signMaterials.toString());
        List<String> bad = new ArrayList<>();
        YamlConfiguration broken = new YamlConfiguration();
        try {
            broken.loadFromString("nests:\n  enabled: true\n  biomes: [desert]\n  loot:\n    common:\n      - {item: bone}\n  soil:\n    enabled: false\n  signs:\n    materials: [dead_bush, not_a_block]\n");
        } catch (Exception e) {
            check("sign test config parsed", false, e.toString());
        }
        NestSettings nb = NestSettings.parse(broken.getConfigurationSection("nests"), bad);
        check("an unknown sign block is reported and switches nests off", bad.size() == 1 && !nb.enabled, bad.toString());
        return done();
    }

    // ------------------------------------------------------------------ eggshell fragments

    private CompletableFuture<Void> fragmentChecks() {
        defaults();
        EggshellFragment frag = plugin.eggshellFragment();
        s().fragmentsEnabled = true;
        s().fragmentChance = 1;
        s().eggChance = 1;
        s().blocksMin = 3;
        s().blocksMax = 4;
        NestPlanner.Plan all = planAt(AX, AZ);
        int fragments = 0;
        int eggs = 0;
        for (int i = 0; i < all.items.size(); i++) {
            ItemStack item = all.items.get(i);
            if (i == all.eggIndex) {
                eggs += item == null ? 1 : 0;
            } else if (item != null && frag.isFragment(item)) {
                fragments++;
            }
        }
        check("with chance 1 every non-egg block holds a fragment and the egg block stays the egg", all.egg && eggs == 1
                && fragments == all.items.size() - 1, fragments + " fragments, " + eggs + " egg slots");
        NestRecord rec = service.place(world, all);
        boolean inBlocks = true;
        for (int i = 0; i < rec.positions.size(); i++) {
            int[] p = rec.positions.get(i);
            if (world.getBlockAt(p[0], p[1], p[2]).getState() instanceof BrushableBlock b) {
                ItemStack item = b.getItem();
                inBlocks &= i == all.eggIndex ? item.getType() == Material.SNIFFER_EGG : frag.isFragment(item);
            } else {
                inBlocks = false;
            }
        }
        check("the fragment survives being stored in a suspicious block", inBlocks);
        service.remove(rec);

        s().fragmentChance = 0;
        s().eggChance = 0;
        boolean none = true;
        for (ItemStack item : planAt(AX + 30, AZ).items) {
            none &= !frag.isFragment(item);
        }
        check("with chance 0 there are no fragments", none);
        s().fragmentChance = 1;
        s().fragmentsEnabled = false;
        boolean off = true;
        for (ItemStack item : planAt(AX + 30, AZ).items) {
            off &= !frag.isFragment(item);
        }
        check("with fragments off there are none", off);

        // the share over many blocks follows the chance
        s().fragmentsEnabled = true;
        s().fragmentChance = 0.25;
        int total = 0;
        int count = 0;
        for (int i = 0; i < 300; i++) {
            for (ItemStack item : planAt(AX + 4 + (i % 8), AZ + 4 + (i / 8 % 8)).items) {
                total++;
                count += frag.isFragment(item) ? 1 : 0;
            }
        }
        double share = count / (double) total;
        check("about a quarter of blocks hold a fragment (" + Math.round(share * 100) + "%)", share > 0.19 && share < 0.31, "share=" + share);

        // the item
        ItemStack item = frag.create(3);
        ItemMeta meta = item.getItemMeta();
        check("a fragment is 3 of the configured item with a name, lore and the shared key", item.getAmount() == 3
                && item.getType() == s().fragmentItem && meta.hasDisplayName() && meta.hasLore()
                && meta.getPersistentDataContainer().has(org.bukkit.NamespacedKey.fromString("archaeology:eggshell_fragment"), PersistentDataType.BYTE));
        check("a plain item of the same kind is not a fragment", !frag.isFragment(new ItemStack(s().fragmentItem)));
        check("the shipped fragments: on, 25%, prismarine shard", fragmentsShipped());
        return done();
    }

    private boolean fragmentsShipped() {
        YamlConfiguration shipped = YamlConfiguration.loadConfiguration(new java.io.InputStreamReader(
                plugin.getResource("config.yml"), java.nio.charset.StandardCharsets.UTF_8));
        List<String> errors = new ArrayList<>();
        NestSettings n = NestSettings.parse(shipped.getConfigurationSection("nests"), errors);
        List<String> bad = new ArrayList<>();
        YamlConfiguration broken = new YamlConfiguration();
        try {
            broken.loadFromString("nests:\n  enabled: true\n  biomes: [desert]\n  loot:\n    common:\n      - {item: bone}\n  soil:\n    enabled: false\n  fragments:\n    item: not_an_item\n");
        } catch (Exception e) {
            return false;
        }
        NestSettings nb = NestSettings.parse(broken.getConfigurationSection("nests"), bad);
        return errors.isEmpty() && n.fragmentsEnabled && n.fragmentChance == 0.25 && n.fragmentItem == Material.PRISMARINE_SHARD
                && bad.size() == 1 && !nb.enabled;
    }

    // ------------------------------------------------------------------ eggs

    private CompletableFuture<Void> eggChecks() {
        defaults();
        s().eggChance = 0;
        int eggs = 0;
        for (int i = 0; i < 60; i++) {
            eggs += planAt(AX + 4 + (i % 8), AZ + 4 + (i / 8 % 8)).egg ? 1 : 0;
        }
        check("with egg chance 0 no nest has an egg", eggs == 0, "eggs=" + eggs);

        s().eggChance = 1;
        s().eggMaxUnfoundPerRegion = 1;
        s().minDistanceBetween = 0;
        s().maxUnbrushedPerRegion = 99;
        NestPlanner.Plan p1 = planAt(AX, AZ);
        check("with egg chance 1 and an empty region the nest has an egg", p1.egg && p1.eggIndex >= 0);
        NestRecord n1 = service.place(world, p1);
        check("the record says it holds an unfound egg", n1.egg);
        int[] ep = n1.positions.get(p1.eggIndex);
        ItemStack eggItem = ((BrushableBlock) world.getBlockAt(ep[0], ep[1], ep[2]).getState()).getItem();
        check("exactly the chosen block holds a sniffer egg", eggItem != null && eggItem.getType() == Material.SNIFFER_EGG);
        int eggBlocks = 0;
        for (int[] p : n1.positions) {
            ItemStack it = ((BrushableBlock) world.getBlockAt(p[0], p[1], p[2]).getState()).getItem();
            if (it != null && it.getType() == Material.SNIFFER_EGG) {
                eggBlocks++;
            }
        }
        check("a nest never holds more than one egg", eggBlocks == 1, "eggs=" + eggBlocks);
        Integer tagged = eggItem.getItemMeta().getPersistentDataContainer().get(plugin.nestEggKey(), PersistentDataType.INTEGER);
        check("the egg carries its nest's mark", tagged != null && tagged == n1.id, String.valueOf(tagged));

        NestPlanner.Plan p2 = planAt(AX + 40, AZ);
        check("a second nest in the same region has no egg while the first is unfound", !p2.egg);
        check("the egg cap is per region: the next region (x 8192 on) may still have one", planAt(BX, AZ).egg);
        s().eggMaxUnfoundPerRegion = 2;
        check("raising the cap allows a second egg", planAt(AX + 40, AZ).egg);
        s().eggMaxUnfoundPerRegion = 1;

        // the egg drops: the nest's egg is marked found
        Location at = new Location(world, ep[0] + 0.5, ep[1] + 1.2, ep[2] + 0.5);
        world.dropItem(at, eggItem);
        return waitTicks(2).thenAccept(v -> {
            check("when the egg drops, the nest's egg is marked found", !n1.egg);
            NestPlanner.Plan p3 = planAt(AX + 40, AZ);
            check("then the region can hold another egg", p3.egg);
            for (NestRecord r : store().all()) {
                service.remove(r);
            }
        });
    }

    // ------------------------------------------------------------------ soil nests (pockets in ordinary ground)

    private CompletableFuture<Void> soilChecks() {
        defaults();
        check("with soil nests off, grass ground is still refused", reason(at(CX, AZ), "not sand or gravel"),
                String.valueOf(at(CX, AZ).reason()));
        s().soilEnabled = true;
        int ok = 0;
        boolean good = true;
        Set<Integer> sizes = new HashSet<>();
        String why = "";
        for (int i = 0; i < 40; i++) {
            int x = CX - 10 + (i % 8) * 3;
            int z = AZ - 10 + (i / 8) * 3;
            NestPlanner.Outcome o = at(x, z);
            if (!o.ok()) {
                why = o.reason();
                continue;
            }
            ok++;
            NestPlanner.Plan p = o.plan();
            sizes.add(p.positions.size());
            good &= p.kind.equals("soil") && p.type.equals("sand") && p.positions.size() >= 1 && p.positions.size() <= 4;
            int y = p.positions.get(0)[1];
            for (int j = 0; j < p.positions.size(); j++) {
                int[] pos = p.positions.get(j);
                good &= pos[1] == y && y >= GROUND - 3 && y <= GROUND - 1;
                good &= p.originals.get(j).getMaterial() == Material.DIRT;
                good &= world.getBlockAt(pos[0], GROUND, pos[2]).getType() == Material.GRASS_BLOCK;
            }
        }
        check("grass over dirt gives soil plans (" + ok + " of 40 spots)", ok >= 35, why);
        check("each is a 1-4 block pocket of suspicious sand in dirt, 1-3 down, under grass", good);
        check("soil nests vary in size", sizes.size() >= 3, sizes.toString());

        NestRecord rec = service.place(world, planAt(CX, AZ));
        boolean suspicious = true;
        for (int[] p : rec.positions) {
            suspicious &= world.getBlockAt(p[0], p[1], p[2]).getType() == Material.SUSPICIOUS_SAND
                    && world.getBlockAt(p[0], p[1] + 1, p[2]).getType().isSolid();
        }
        check("a placed soil nest is suspicious sand under solid cover, recorded as kind soil", suspicious && rec.kind.equals("soil")
                && rec.type.equals("sand"));
        check("the grass above is untouched", world.getBlockAt(rec.x, GROUND, rec.z).getType() == Material.GRASS_BLOCK);
        List<String> said = new ArrayList<>();
        new NestCommand(plugin).onCommand(fakeSender.apply(true, said), plugin.getCommand("nests"), "nests", new String[] {"list"});
        check("/nests list shows the kind", said.stream().anyMatch(m -> m.contains("(soil)")), said.toString());
        store().save();
        NestStore reread = new NestStore(plugin);
        reread.load();
        check("the kind is saved to nests.yml", reread.get(rec.id) != null && reread.get(rec.id).kind.equals("soil"));
        service.remove(rec);
        boolean back = true;
        for (int i = 0; i < rec.positions.size(); i++) {
            int[] p = rec.positions.get(i);
            back &= world.getBlockAt(p[0], p[1], p[2]).getType() == Material.DIRT;
        }
        check("removing a soil nest puts the dirt back", back);

        s().soilType = "gravel";
        NestRecord g = service.place(world, planAt(CX, AZ));
        boolean grav = true;
        for (int[] p : g.positions) {
            grav &= world.getBlockAt(p[0], p[1], p[2]).getType() == Material.SUSPICIOUS_GRAVEL;
        }
        check("soil.type gravel makes suspicious gravel pockets", grav && g.type.equals("gravel"));
        service.remove(g);
        s().soilType = "sand";

        // the rules that only apply to soil
        s().soilBiomes.clear();
        s().soilBiomes.add("desert");
        check("a biome outside soil.biomes is refused", reason(at(CX, AZ), "soil nest biome list"), String.valueOf(at(CX, AZ).reason()));
        s().soilBiomes.clear();
        s().soilBiomes.add(biome);
        s().soilSurface.remove(Material.GRASS_BLOCK);
        check("a surface that is not in soil.surface is refused", reason(at(CX, AZ), "nest soil"), String.valueOf(at(CX, AZ).reason()));
        s().soilSurface.add(Material.GRASS_BLOCK);
        s().soilGround.clear();
        s().soilGround.add(Material.STONE);
        check("ground that is not in soil.ground is refused", reason(at(CX, AZ), "not a nest soil"), String.valueOf(at(CX, AZ).reason()));
        s().soilGround.add(Material.DIRT);
        check("sandy ground ignores the soil lists: a soil biome list without it still gives a sand nest",
                at(AX, AZ).ok() && at(AX, AZ).plan().kind.equals("sand"));

        // farms and paths count as built
        world.getBlockAt(CX + 4, GROUND, AZ).setType(Material.FARMLAND, false);
        check("farmland within 6 blocks is refused", reason(at(CX, AZ), "built block"), String.valueOf(at(CX, AZ).reason()));
        world.getBlockAt(CX + 4, GROUND, AZ).setType(Material.GRASS_BLOCK, false);
        world.getBlockAt(CX, GROUND + 1, AZ + 5).setType(Material.WHEAT, false);
        check("a crop within 6 blocks is refused", reason(at(CX, AZ), "built block"), String.valueOf(at(CX, AZ).reason()));
        world.getBlockAt(CX, GROUND + 1, AZ + 5).setType(Material.AIR, false);
        world.getBlockAt(CX - 5, GROUND, AZ).setType(Material.DIRT_PATH, false);
        check("a path within 6 blocks is refused", reason(at(CX, AZ), "built block"), String.valueOf(at(CX, AZ).reason()));
        world.getBlockAt(CX - 5, GROUND, AZ).setType(Material.GRASS_BLOCK, false);
        check("hay is built; grass, dirt and podzol are terrain", NestPlanner.isBuilt(Material.HAY_BLOCK)
                && !NestPlanner.isBuilt(Material.GRASS_BLOCK) && !NestPlanner.isBuilt(Material.DIRT) && !NestPlanner.isBuilt(Material.PODZOL));
        check("after removing them the spot is fine again", at(CX, AZ).ok(), String.valueOf(at(CX, AZ).reason()));

        // sand nests no longer reach under a grass tile next to the sand
        world.getBlockAt(AX + 1, GROUND, AZ).setType(Material.GRASS_BLOCK, false);
        boolean avoided = true;
        int sandPlans = 0;
        for (int i = 0; i < 80; i++) {
            NestPlanner.Outcome o = at(AX, AZ);
            if (!o.ok()) {
                continue;
            }
            sandPlans++;
            for (int[] p : o.plan().positions) {
                avoided &= !(p[0] == AX + 1 && p[2] == AZ);
            }
        }
        world.getBlockAt(AX + 1, GROUND, AZ).setType(Material.SAND, false);
        check("a sand nest never takes a cell under a grass tile (" + sandPlans + " plans)", avoided && sandPlans > 40);

        // soil and sand nests share the caps; soil eggs have their own chance
        defaults();
        s().soilEnabled = true;
        s().minDistanceBetween = 0;
        s().maxUnbrushedPerRegion = 1;
        service.place(world, planAt(BX, AZ)); // the gravel site and the soil site are both in the region x 8192-8703
        NestPlanner.Outcome capped = at(CX, AZ);
        check("a soil spot is refused once a sand/gravel nest has filled the region's shared cap", reason(capped, "region already has 1"),
                String.valueOf(capped.reason()));
        defaults();
        s().soilEnabled = true;
        s().eggChance = 0;
        s().soilEggChance = 1;
        check("with soil egg chance 1 a soil nest has an egg", planAt(CX, AZ).egg);
        s().eggChance = 1;
        s().soilEggChance = 0;
        check("with soil egg chance 0 a soil nest has none even if sand nests always do", !planAt(CX, AZ).egg && planAt(AX, AZ).egg);
        defaults();
        return done();
    }

    // ------------------------------------------------------------------ the dowsing rod

    private static final class Fake {
        final UUID id = UUID.randomUUID();
        GameMode mode = GameMode.SURVIVAL;
        boolean permitted = true;
        ItemStack main;
        double x;
        double y;
        double z;
        final List<String> bar = new ArrayList<>();
        Player player;
    }

    private Fake fake(ItemStack main, double x, double y, double z) {
        Fake f = new Fake();
        f.main = main;
        f.x = x;
        f.y = y;
        f.z = z;
        net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer plain =
                net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText();
        PlayerInventory inv = (PlayerInventory) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {PlayerInventory.class}, (p, m, a) -> switch (m.getName()) {
                    case "getItemInMainHand" -> f.main;
                    case "setItemInMainHand" -> {
                        f.main = (ItemStack) a[0];
                        yield null;
                    }
                    default -> defaultFor(m.getReturnType());
                });
        f.player = (Player) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Player.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getUniqueId" -> f.id;
                    case "getGameMode" -> f.mode;
                    case "getInventory" -> inv;
                    case "getWorld" -> world;
                    case "getLocation" -> new Location(world, f.x, f.y, f.z);
                    case "hasPermission" -> f.permitted;
                    case "sendActionBar" -> {
                        if (a != null && a.length == 1 && a[0] instanceof net.kyori.adventure.text.Component c) {
                            f.bar.add(plain.serialize(c));
                        }
                        yield null;
                    }
                    case "hashCode" -> f.id.hashCode();
                    case "equals" -> p == a[0];
                    case "toString" -> "FakePlayer";
                    default -> defaultFor(m.getReturnType());
                });
        return f;
    }

    private static Object defaultFor(Class<?> r) {
        if (r == boolean.class) {
            return false;
        }
        if (r == int.class) {
            return 0;
        }
        if (r == long.class) {
            return 0L;
        }
        if (r == double.class) {
            return 0.0;
        }
        if (r == float.class) {
            return 0f;
        }
        return null;
    }

    private void click(Fake f, RodListener listener, Block clicked) {
        PlayerInteractEvent e = new PlayerInteractEvent(f.player, clicked == null ? Action.RIGHT_CLICK_AIR : Action.RIGHT_CLICK_BLOCK,
                f.main, clicked, clicked == null ? BlockFace.SELF : BlockFace.UP, EquipmentSlot.HAND);
        listener.onInteract(e);
    }

    private int damage(ItemStack item) {
        return item == null ? -1 : ((Damageable) item.getItemMeta()).getDamage();
    }

    private String last(Fake f) {
        return f.bar.isEmpty() ? "" : f.bar.get(f.bar.size() - 1);
    }

    private CompletableFuture<Void> rodChecks() {
        defaults();
        DowsingRod rod = plugin.dowsingRod();
        RodListener listener = new RodListener(plugin);

        ItemStack item = rod.create();
        check("the rod is a carrot on a stick with 30 uses", item.getType() == Material.CARROT_ON_A_STICK && rod.isRod(item)
                && ((Damageable) item.getItemMeta()).getMaxDamage() == 30 && item.getItemMeta().hasDisplayName());
        check("a plain carrot on a stick is not a rod", !rod.isRod(new ItemStack(Material.CARROT_ON_A_STICK)));
        Recipe recipe = Bukkit.getRecipe(rod.recipeKey());
        check("the crafting recipe is registered", recipe instanceof ShapelessRecipe sr && sr.getChoiceList().size() == 4);
        ItemStack[] matrix = {new ItemStack(Material.STICK), new ItemStack(Material.STICK), new ItemStack(Material.COPPER_INGOT),
                new ItemStack(Material.COPPER_INGOT), null, null, null, null, null};
        Recipe crafted = Bukkit.getCraftingRecipe(matrix, world);
        check("the server crafts a rod from two sticks and two copper ingots", crafted != null && rod.isRod(crafted.getResult()),
                String.valueOf(crafted));

        // distances: a sand nest, the player stands level with it and walks away along z
        NestRecord nest = service.place(world, planAt(AX, AZ));
        double py = nest.y + 0.5;
        String[][] cases = {{"1", "trembles"}, {"6", "pulls"}, {"9", "stirs"}, {"13", "still"}};
        boolean noDigits = true;
        for (String[] c : cases) {
            Fake f = fake(rod.create(), AX + 0.5, py, AZ + 0.5 + Integer.parseInt(c[0]));
            click(f, listener, null);
            check("standing " + c[0] + " blocks away the rod " + c[1], last(f).contains(c[1]), last(f));
            noDigits &= f.bar.stream().noneMatch(m -> m.matches(".*\\d.*"));
        }
        check("no message ever gives a number or a direction", noDigits);
        Fake f1 = fake(rod.create(), AX + 0.5, py, AZ + 5.5);
        click(f1, listener, null);
        click(f1, listener, null);
        click(f1, listener, null);
        check("each use costs one use (3 clicks, no cooldown)", damage(f1.main) == 3, "damage=" + damage(f1.main));
        check("the cooldown is part of the settings", s().rodCooldownTicks == 0);
        s().rodCooldownTicks = 30;
        Fake fc = fake(rod.create(), AX + 0.5, py, AZ + 5.5);
        click(fc, listener, null);
        click(fc, listener, null);
        check("a second click inside the cooldown costs nothing", damage(fc.main) == 1, "damage=" + damage(fc.main));
        s().rodCooldownTicks = 0;

        // what it does not find
        for (int[] p : nest.positions) {
            world.getBlockAt(p[0], p[1], p[2]).setType(Material.SAND, false);
        }
        Fake fb = fake(rod.create(), AX + 0.5, py, AZ + 0.5);
        click(fb, listener, null);
        check("a brushed nest is ignored even while its record is still listed", last(fb).contains("still"), last(fb));
        service.remove(nest);
        Block loose = world.getBlockAt(AX + 30, GROUND - 2, AZ + 4);
        loose.setType(Material.SUSPICIOUS_SAND, false);
        Fake fl = fake(rod.create(), AX + 30.5, GROUND - 1.5, AZ + 4.5);
        click(fl, listener, null);
        check("a suspicious block with no nest record (for example in a ruin) is ignored", last(fl).contains("still"), last(fl));
        loose.setType(Material.SAND, false);
        NestRecord soil = service.place(world, planAtSoil());
        Fake fs = fake(rod.create(), soil.x + 0.5, soil.y + 0.5, soil.z + 1.5);
        click(fs, listener, null);
        check("soil nests are found too", last(fs).contains("trembles"), last(fs));
        service.remove(soil);

        // wear, creative, permission, interactable blocks, disabled
        NestRecord n2 = service.place(world, planAt(AX, AZ));
        ItemStack worn = rod.create();
        Damageable d = (Damageable) worn.getItemMeta();
        d.setDamage(29);
        worn.setItemMeta(d);
        Fake fw = fake(worn, AX + 0.5, n2.y + 0.5, AZ + 0.5);
        click(fw, listener, null);
        check("the last use breaks the rod", fw.main == null && last(fw).contains("snaps"), last(fw));
        Fake fcr = fake(rod.create(), AX + 0.5, n2.y + 0.5, AZ + 0.5);
        fcr.mode = GameMode.CREATIVE;
        click(fcr, listener, null);
        check("in creative mode the rod works and keeps its uses", damage(fcr.main) == 0 && last(fcr).contains("trembles"), last(fcr));
        Fake fp = fake(rod.create(), AX + 0.5, n2.y + 0.5, AZ + 0.5);
        fp.permitted = false;
        click(fp, listener, null);
        check("without archaeology.rod.use nothing happens", fp.bar.isEmpty() && damage(fp.main) == 0);
        Block chest = world.getBlockAt(AX - 5, GROUND + 1, AZ + 12);
        chest.setType(Material.CHEST, false);
        Fake fch = fake(rod.create(), AX + 0.5, n2.y + 0.5, AZ + 0.5);
        click(fch, listener, chest);
        check("clicking a chest does not spend a use", fch.bar.isEmpty() && damage(fch.main) == 0);
        chest.setType(Material.AIR, false);
        Block stone = world.getBlockAt(AX - 5, GROUND + 1, AZ + 12);
        stone.setType(Material.STONE, false);
        Fake fst = fake(rod.create(), AX + 0.5, n2.y + 0.5, AZ + 0.5);
        click(fst, listener, stone);
        check("clicking a plain block still works as a use", damage(fst.main) == 1 && last(fst).contains("trembles"), last(fst));
        stone.setType(Material.AIR, false);
        Fake fplain = fake(new ItemStack(Material.CARROT_ON_A_STICK), AX + 0.5, n2.y + 0.5, AZ + 0.5);
        click(fplain, listener, null);
        check("a plain carrot on a stick does nothing", fplain.bar.isEmpty());

        s().rodEnabled = false;
        rod.registerRecipe();
        Fake fd = fake(rod.create(), AX + 0.5, n2.y + 0.5, AZ + 0.5);
        click(fd, listener, null);
        check("with the rod off the recipe is gone and the item does nothing", Bukkit.getRecipe(rod.recipeKey()) == null
                && fd.bar.isEmpty() && damage(fd.main) == 0);
        s().rodEnabled = true;
        rod.registerRecipe();
        check("switching it on brings the recipe back", Bukkit.getRecipe(rod.recipeKey()) != null);
        s().rodRecipe = new ArrayList<>(List.of("STICK", "NOT_AN_ITEM", "COPPER_INGOT"));
        rod.registerRecipe();
        check("an unknown item in the recipe is skipped", Bukkit.getRecipe(rod.recipeKey()) instanceof ShapelessRecipe r2
                && r2.getChoiceList().size() == 2);
        s().rodRecipe = new ArrayList<>(List.of("STICK", "STICK", "COPPER_INGOT", "COPPER_INGOT"));
        rod.registerRecipe();

        check("the rod tiers split the range in thirds", DowsingRod.tier(-1, 10) == 0 && DowsingRod.tier(3, 10) == 3
                && DowsingRod.tier(5, 10) == 2 && DowsingRod.tier(9, 10) == 1 && DowsingRod.tier(10, 10) == 1);
        List<String> said = new ArrayList<>();
        new NestCommand(plugin).onCommand(fakeSender.apply(true, said), plugin.getCommand("nests"), "nests", new String[] {"rod"});
        new NestCommand(plugin).onCommand(fakeSender.apply(true, said), plugin.getCommand("nests"), "nests", new String[] {"rod", "nobody"});
        check("/nests rod explains itself from the console and for an unknown player", said.size() == 2
                && said.get(0).contains("Usage") && said.get(1).contains("nobody"), said.toString());
        check("using the rod is allowed for everyone by default", Bukkit.getPluginManager().getPermission("archaeology.rod.use")
                .getDefault() == org.bukkit.permissions.PermissionDefault.TRUE);
        defaults();
        return done();
    }

    private NestPlanner.Plan planAtSoil() {
        s().soilEnabled = true;
        s().minDistanceBetween = 0;
        NestPlanner.Plan p = planAt(CX, AZ);
        s().soilEnabled = false;
        return p;
    }

    // ------------------------------------------------------------------ seasons

    private CompletableFuture<Void> seasonChecks() {
        defaults();
        SeasonGate gate = plugin.seasonGate();
        NestSettings s = s();
        s.seasonsEnabled = true;
        s.seasonPlaceholder = "%season%";
        s.seasonsAllowed.addAll(List.of("spring", "summer"));
        gate.forceSeason("Winter");
        check("in a season that is not allowed no nest is placed", reason(at(AX, AZ), "season"), String.valueOf(at(AX, AZ).reason()));
        gate.forceSeason("summer");
        check("in an allowed season a nest is placed", at(AX, AZ).ok(), String.valueOf(at(AX, AZ).reason()));
        gate.forceSeason("Late Spring");
        check("seasons are matched by 'contains' and ignore case", at(AX, AZ).ok());
        s.seasonsEnabled = false;
        gate.forceSeason("winter");
        check("with seasons off the season is ignored", at(AX, AZ).ok() && gate.current(s, world.getName()) == null);
        s.seasonsEnabled = true;

        // egg multiplier
        s.eggChance = 1;
        s.seasonEggMultiplier.put("summer", 0.0);
        gate.forceSeason("summer");
        int eggs = 0;
        for (int i = 0; i < 40; i++) {
            eggs += planAt(AX + 4 + (i % 8), AZ + 4 + (i / 8 % 8)).egg ? 1 : 0;
        }
        check("an egg multiplier of 0 means no eggs in that season", eggs == 0, "eggs=" + eggs);
        gate.forceSeason("spring");
        s.seasonsAllowed.add("fall");
        gate.forceSeason("FALL");
        eggs = 0;
        for (int i = 0; i < 40; i++) {
            eggs += planAt(AX + 4 + (i % 8), AZ + 4 + (i / 8 % 8)).egg ? 1 : 0;
        }
        check("a season with no entry counts as 1 (egg chance 1 gives eggs)", eggs == 40, "eggs=" + eggs);
        s.eggChance = 0.5;
        s.seasonEggMultiplier.put("fall", 2.0);
        eggs = 0;
        for (int i = 0; i < 40; i++) {
            eggs += planAt(AX + 4 + (i % 8), AZ + 4 + (i / 8 % 8)).egg ? 1 : 0;
        }
        check("a multiplier of 2 on 0.5 reaches certainty (the chance is capped at 1)", eggs == 40, "eggs=" + eggs);
        s.seasonEggMultiplier.put("fall", 0.5);
        s.eggChance = 1;
        int half = 0;
        for (int i = 0; i < 400; i++) {
            half += planAt(AX + 4 + (i % 8), AZ + 4 + (i / 8 % 8)).egg ? 1 : 0;
        }
        check("a multiplier of 0.5 on 1.0 gives about half (" + half + " of 400)", half > 140 && half < 260, "eggs=" + half);
        check("{world} in the placeholder is replaced by the world's name", SeasonGate.fill("%rs_season_{world}%", "world_nether")
                .equals("%rs_season_world_nether%") && SeasonGate.fill("%x%", "w").equals("%x%"));
        gate.forceSeason("DISABLED");
        check("the placeholder texts of this server clean up to plain season names", SeasonGate.clean("&d&lSpring").equals("spring")
                && SeasonGate.clean("&e&lSummer").equals("summer") && SeasonGate.clean("&6&lFall").equals("fall")
                && SeasonGate.clean("&3&lWinter").equals("winter") && SeasonGate.clean("§bWinter ").equals("winter")
                && SeasonGate.clean("Spring").equals("spring"));
        s.seasonWashAway.add("winter");
        boolean seasonsMatch = true;
        for (String[] c : new String[][] {{"&d&lSpring", "true", "false"}, {"&e&lSummer", "true", "false"},
                {"&6&lFall", "true", "false"}, {"&3&lWinter", "false", "true"}}) {
            gate.forceSeason(SeasonGate.clean(c[0]));
            seasonsMatch &= gate.allows(s, "w") == Boolean.parseBoolean(c[1]) && gate.washAway(s, "w") == Boolean.parseBoolean(c[2]);
        }
        s.seasonWashAway.remove("winter");
        check("with spring, summer and fall allowed and winter washing away, the four texts behave", seasonsMatch);
        gate.forceSeason("DISABLED");
        check("a world whose season cycle is disabled is not held back and does not wash away", gate.allows(s, "w")
                && !gate.washAway(s, "w") && gate.eggMultiplier(s, "w") == 1.0);
        gate.forceSeason("autumn");
        check("the old name autumn is not a season of RealisticSeasons: it matches nothing", !gate.allows(s, "w"));
        gate.forceSeason("FALL");
        check("the multiplier is 1 when seasons are unreadable or off", gate.eggMultiplier(new NestSettings(), "world") == 1.0);

        // wash-away
        defaults();
        s = s();
        s.seasonsEnabled = true;
        s.seasonPlaceholder = "%season%";
        s.seasonsAllowed.addAll(List.of("spring", "summer"));
        s.seasonWashAway.add("winter");
        s.minDistanceBetween = 0;
        NestRecord old = service.place(world, planAt(AX, AZ));
        old.created = System.currentTimeMillis() - 2L * 86_400_000L;
        NestRecord fresh = service.place(world, planAt(AX + 40, AZ));
        fresh.created = System.currentTimeMillis() - 3_600_000L;
        gate.forceSeason("summer");
        service.prune();
        check("in summer nothing washes away", store().get(old.id) != null && store().get(fresh.id) != null);
        gate.forceSeason("winter");
        int[] r = service.prune();
        boolean back = true;
        for (int i = 0; i < old.positions.size(); i++) {
            int[] p = old.positions.get(i);
            back &= world.getBlockAt(p[0], p[1], p[2]).getBlockData().getAsString().equals(old.originals.get(i));
        }
        check("when winter starts a nest older than the grace period is put back to plain ground", store().get(old.id) == null && back && r[1] >= 1);
        check("a nest younger than the grace period stays for now", store().get(fresh.id) != null);
        fresh.created = System.currentTimeMillis() - 30L * 3_600_000L;
        service.prune();
        check("once it is past the grace period it goes too", store().get(fresh.id) == null);

        // a brushed nest is simply dropped, and wash-away with seasons off does nothing
        s.seasonsEnabled = false;
        NestRecord keep = service.place(world, planAt(AX, AZ));
        keep.created = System.currentTimeMillis() - 5L * 86_400_000L;
        service.prune();
        check("with seasons off winter does not wash nests away", store().get(keep.id) != null);
        service.remove(keep);
        gate.forceSeason(null);
        defaults();
        return done();
    }

    // ------------------------------------------------------------------ brushed, old, removed

    private CompletableFuture<Void> lifecycleChecks() {
        defaults();
        NestRecord brushed = service.place(world, planAt(AX, AZ));
        int id = brushed.id;
        for (int[] p : brushed.positions) {
            world.getBlockAt(p[0], p[1], p[2]).setType(Material.SAND, false); // what finishing a brush leaves
        }
        int[] r1 = service.prune();
        check("a fully brushed nest is dropped from the list", store().get(id) == null && r1[0] >= 1, "dropped=" + r1[0]);

        NestRecord partly = service.place(world, planAt(AX, AZ));
        if (partly.positions.size() > 1) {
            int[] p = partly.positions.get(0);
            world.getBlockAt(p[0], p[1], p[2]).setType(Material.SAND, false);
            service.prune();
            check("a nest with blocks left is kept", store().get(partly.id) != null);
        } else {
            check("a nest with blocks left is kept (single block nest, skipped)", true);
        }
        service.remove(partly);

        NestRecord old = service.place(world, planAt(AX, AZ));
        old.created = System.currentTimeMillis() - 20L * 86_400_000L;
        int[] r2 = service.prune();
        boolean restored = true;
        for (int i = 0; i < old.positions.size(); i++) {
            int[] p = old.positions.get(i);
            restored &= world.getBlockAt(p[0], p[1], p[2]).getBlockData().getAsString().equals(old.originals.get(i));
        }
        check("an unbrushed nest older than 14 days is put back to plain ground", store().get(old.id) == null && restored && r2[1] >= 1);

        s().removeUnbrushedAfterDays = 0;
        NestRecord keep = service.place(world, planAt(AX, AZ));
        keep.created = System.currentTimeMillis() - 400L * 86_400_000L;
        service.prune();
        check("with remove-unbrushed-after-days 0 an old nest stays", store().get(keep.id) != null);
        s().removeUnbrushedAfterDays = 14;

        NestRecord young = service.place(world, planAt(AX + 60, AZ));
        service.prune();
        check("a young unbrushed nest stays", store().get(young.id) != null);

        boolean gone = service.remove(young);
        boolean back = true;
        for (int i = 0; i < young.positions.size(); i++) {
            int[] p = young.positions.get(i);
            back &= world.getBlockAt(p[0], p[1], p[2]).getBlockData().getAsString().equals(young.originals.get(i));
        }
        check("an admin removal restores the ground and forgets the nest", gone && back && store().get(young.id) == null);
        service.remove(keep);
        return done();
    }

    // ------------------------------------------------------------------ triggers

    private CompletableFuture<Void> triggerChecks() {
        defaults();
        s().minDistanceFromPlayer = 0;
        Chunk chunk = world.getChunkAt(Math.floorDiv(AX, 16), Math.floorDiv(AZ, 16));
        chunk.getPersistentDataContainer().remove(plugin.nestChunkKey());

        s().chunkChance = 1;
        s().enabled = false;
        service.onChunkLoad(chunk);
        check("with nests off a chunk load does nothing, not even a mark",
                !chunk.getPersistentDataContainer().has(plugin.nestChunkKey(), PersistentDataType.BYTE));
        s().enabled = true;

        s().worlds.add("some_other_world");
        service.onChunkLoad(chunk);
        check("a world outside nests.worlds is ignored", !chunk.getPersistentDataContainer().has(plugin.nestChunkKey(), PersistentDataType.BYTE)
                && !service.worldAllowed(world));
        s().worlds.clear();

        service.onChunkLoad(chunk);
        s().chunkChance = 0;
        check("the first load marks the chunk as checked", chunk.getPersistentDataContainer().has(plugin.nestChunkKey(), PersistentDataType.BYTE));
        check("the nest is not placed inside the event itself", store().all().isEmpty());
        return waitTicks(80).thenCompose(v -> {
            long inChunk = store().all().stream().filter(r -> r.chunkX() == chunk.getX() && r.chunkZ() == chunk.getZ()).count();
            check("shortly after, the chance roll placed one nest in the chunk", inChunk == 1, "nests=" + inChunk);
            for (NestRecord r : store().all()) {
                service.remove(r);
            }
            s().chunkChance = 1;
            service.onChunkLoad(chunk);
            s().chunkChance = 0;
            return waitTicks(80);
        }).thenCompose(v -> {
            check("a chunk is only rolled once: the second load places nothing", store().all().isEmpty());

            // spawn over time
            defaults();
            s().minDistanceFromPlayer = 0;
            s().attempts = 4000;
            s().spawnOverTime = false;
            check("spawn-over-time off places nothing", service.spawnPass() == 0 && store().all().isEmpty());
            s().spawnOverTime = true;
            s().enabled = false;
            check("nests off: the pass places nothing", service.spawnPass() == 0);
            s().enabled = true;
            int placed = service.spawnPass();
            check("the spawn pass places nests in chunks that are already loaded (" + placed + ")", placed >= 1 && store().all().size() == placed,
                    "placed=" + placed + " listed=" + store().all().size());
            boolean wellSpaced = true;
            for (NestRecord a : store().all()) {
                for (NestRecord b : store().all()) {
                    if (a != b && Math.hypot(a.x - b.x, a.z - b.z) < s().minDistanceBetween) {
                        wellSpaced = false;
                    }
                }
            }
            check("the nests from one pass respect the spacing", wellSpaced);
            for (NestRecord r : store().all()) {
                service.remove(r);
            }
            return done();
        });
    }

    // ------------------------------------------------------------------ persistence

    private CompletableFuture<Void> persistenceChecks() {
        defaults();
        s().eggChance = 1;
        NestRecord rec = service.place(world, planAt(AX, AZ));
        store().save();
        NestStore reread = new NestStore(plugin);
        reread.load();
        NestRecord back = reread.get(rec.id);
        boolean same = back != null && back.world.equals(rec.world) && back.x == rec.x && back.y == rec.y && back.z == rec.z
                && back.type.equals(rec.type) && back.kind.equals(rec.kind) && back.egg == rec.egg && back.positions.size() == rec.positions.size()
                && back.originals.equals(rec.originals) && back.created == rec.created;
        check("a nest written to nests.yml reads back the same", same);
        check("the next id keeps counting after a reload", reread.newId() > rec.id);
        service.remove(rec);

        // leave one nest for the restart check; phase 2 is told where it is
        s().eggChance = 0;
        NestRecord left = service.place(world, planAt(AX, AZ));
        store().save();
        try {
            Files.write(new File(plugin.getDataFolder(), STATE_FILE).toPath(),
                    List.of(left.id + " " + left.x + " " + left.y + " " + left.z + " " + left.positions.size()));
        } catch (IOException e) {
            check("nest probe state written", false, e.toString());
        }
        return done();
    }

    // ------------------------------------------------------------------ command

    private CompletableFuture<Void> commandChecks() {
        NestCommand cmd = new NestCommand(plugin);
        List<String> denied = new ArrayList<>();
        cmd.onCommand(fakeSender.apply(false, denied), plugin.getCommand("nests"), "nests", new String[] {"list"});
        check("without the permission /nests is refused", denied.size() == 1 && denied.get(0).contains("permission"), denied.toString());
        check("/nests is admin only by default", plugin.getCommand("nests").getPermission().equals("archaeology.nest.admin"));

        List<String> said = new ArrayList<>();
        cmd.onCommand(fakeSender.apply(true, said), plugin.getCommand("nests"), "nests", new String[] {"list"});
        check("/nests list works and shows the nest left for the restart", said.size() >= 2 && said.get(0).contains("Unbrushed nests: 1"), said.toString());
        said.clear();
        cmd.onCommand(fakeSender.apply(true, said), plugin.getCommand("nests"), "nests", new String[] {"remove", "99999"});
        check("removing an unknown nest says so", said.stream().anyMatch(m -> m.contains("No such nest")), said.toString());
        said.clear();
        cmd.onCommand(fakeSender.apply(true, said), plugin.getCommand("nests"), "nests", new String[] {"remove", "abc"});
        check("a bad id is explained", said.stream().anyMatch(m -> m.contains("number")), said.toString());
        said.clear();
        cmd.onCommand(fakeSender.apply(true, said), plugin.getCommand("nests"), "nests", new String[] {"here"});
        check("/nests here needs a player", said.stream().anyMatch(m -> m.contains("in the game")), said.toString());
        said.clear();
        cmd.onCommand(fakeSender.apply(true, said), plugin.getCommand("nests"), "nests", new String[] {"prune"});
        check("/nests prune reports what it did", said.stream().anyMatch(m -> m.contains("Dropped")), said.toString());
        List<String> tab = cmd.onTabComplete(fakeSender.apply(true, new ArrayList<>()), plugin.getCommand("nests"), "nests", new String[] {"r"});
        check("tab completion offers remove and reload for 'r'", tab.containsAll(List.of("remove", "reload")), tab.toString());
        said.clear();
        cmd.onCommand(fakeSender.apply(true, said), plugin.getCommand("nests"), "nests", new String[] {"reload"});
        check("/nests reload reads the file again: nests are on by default", said.stream().anyMatch(m -> m.contains("are on")), said.toString());
        check("after the reload the settings are the file's", plugin.nestSettings().enabled);
        return done();
    }
}
