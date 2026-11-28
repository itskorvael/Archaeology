package io.github.itskorvael.archaeology;

import org.bukkit.NamespacedKey;
import org.bukkit.command.PluginCommand;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Map;

public final class ArchaeologyPlugin extends JavaPlugin {
    private RuinStore store;
    private RuinService service;
    private NamespacedKey legendaryKey;
    private Map<String, Town> towns = new LinkedHashMap<>();

    private NamespacedKey nestEggKey;
    private NamespacedKey nestChunkKey;
    private NestSettings nestSettings = new NestSettings();
    private SurfaceTraces.Config traceDefaults = new SurfaceTraces.Config();
    private NestStore nestStore;
    private NestService nestService;
    private SeasonGate seasonGate;
    private DowsingRod dowsingRod;
    private EggshellFragment eggshellFragment;
    private BukkitTask nestSpawnTask;
    private BukkitTask nestPruneTask;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        legendaryKey = new NamespacedKey(this, "legendary");
        store = new RuinStore(this);
        store.load();
        service = new RuinService(this);

        List<String> errors = loadTowns();
        for (String e : errors) {
            getLogger().severe("config.yml: " + e);
        }
        getLogger().info("Loaded " + towns.size() + " towns: " + String.join(", ", towns.keySet()));

        RuinCommand command = new RuinCommand(this);
        PluginCommand ruin = getCommand("ruin");
        if (ruin != null) {
            ruin.setExecutor(command);
            ruin.setTabCompleter(command);
        }
        getServer().getPluginManager().registerEvents(new LegendaryListener(this), this);

        nestEggKey = new NamespacedKey(this, "nest_egg");
        nestChunkKey = new NamespacedKey(this, "nest_checked");
        seasonGate = new SeasonGate(getLogger());
        nestStore = new NestStore(this);
        nestStore.load();
        nestService = new NestService(this);
        dowsingRod = new DowsingRod(this);
        eggshellFragment = new EggshellFragment(this);
        for (String e : loadNests()) {
            getLogger().severe("config.yml: " + e);
        }
        getServer().getPluginManager().registerEvents(new NestListener(this), this);
        getServer().getPluginManager().registerEvents(new RodListener(this), this);
        NestCommand nests = new NestCommand(this);
        PluginCommand nestCommand = getCommand("nests");
        if (nestCommand != null) {
            nestCommand.setExecutor(nests);
            nestCommand.setTabCompleter(nests);
        }

        // test hook: tests/probe/ holds a checker that is only built into the probe jar, never the release jar
        if (System.getProperty("archaeology.probe") != null) {
            try {
                Class<?> probe = Class.forName("io.github.itskorvael.archaeology.RuinProbe");
                ((Runnable) probe.getConstructor(ArchaeologyPlugin.class).newInstance(this)).run();
            } catch (ReflectiveOperationException e) {
                getLogger().severe("archaeology.probe is set but the probe is not in this jar: " + e);
            }
        }
    }

    @Override
    public void onDisable() {
        if (nestStore != null) {
            nestStore.flushIfDirty();
        }
        if (dowsingRod != null) {
            dowsingRod.unregisterRecipe();
        }
    }

    /**
     * Reads the nests: section of config.yml again and (re)starts the two nest timers. Returns the problems found; with
     * a problem, nests stay off.
     */
    List<String> loadNests() {
        reloadConfig();
        List<String> errors = new ArrayList<>();
        nestSettings = NestSettings.parse(getConfig().getConfigurationSection("nests"), errors);
        if (nestSpawnTask != null) {
            nestSpawnTask.cancel();
            nestSpawnTask = null;
        }
        if (nestPruneTask != null) {
            nestPruneTask.cancel();
            nestPruneTask = null;
        }
        if (dowsingRod != null) {
            dowsingRod.registerRecipe();
        }
        if (nestSettings.enabled) {
            long interval = nestSettings.intervalMinutes * 1200L;
            if (nestSettings.spawnOverTime) {
                nestSpawnTask = getServer().getScheduler().runTaskTimer(this, nestService::spawnPass, 1200L, interval);
            }
            nestPruneTask = getServer().getScheduler().runTaskTimer(this, nestService::prune, 600L, 6000L);
            getLogger().info("Nests are on.");
        } else {
            getLogger().info("Nests are off (nests.enabled is false).");
        }
        return errors;
    }

    /** Reads the towns from config.yml again. Returns the problems found; a town with a problem is left out. */
    List<String> loadTowns() {
        reloadConfig();
        List<String> errors = new ArrayList<>();
        Map<String, Town> loaded = new LinkedHashMap<>();
        Map<Town.Rarity, Integer> weights = new EnumMap<>(Town.Rarity.class);
        weights.put(Town.Rarity.COMMON, 70);
        weights.put(Town.Rarity.UNCOMMON, 22);
        weights.put(Town.Rarity.RARE, 8);
        ConfigurationSection rw = getConfig().getConfigurationSection("ruins.rarity-weights");
        if (rw != null) {
            for (Town.Rarity r : Town.Rarity.values()) {
                weights.put(r, rw.getInt(r.name().toLowerCase(Locale.ROOT), weights.get(r)));
            }
        }
        traceDefaults = SurfaceTraces.parse(getConfig().getConfigurationSection("ruins.surface-traces"), new SurfaceTraces.Config(),
                "ruins.surface-traces", errors);
        ConfigurationSection section = getConfig().getConfigurationSection("ruins.towns");
        if (section != null) {
            for (String id : section.getKeys(false)) {
                ConfigurationSection s = section.getConfigurationSection(id);
                if (s == null) {
                    continue;
                }
                Town t = Town.parse(id.toLowerCase(Locale.ROOT), s, weights, traceDefaults, errors);
                if (t != null) {
                    loaded.put(t.id, t);
                }
            }
        }
        towns = loaded;
        return errors;
    }

    /** The surface-traces settings shared by all towns (a town can override them). */
    SurfaceTraces.Config traceDefaults() {
        return traceDefaults;
    }

    NestSettings nestSettings() {
        return nestSettings;
    }

    NestStore nestStore() {
        return nestStore;
    }

    DowsingRod dowsingRod() {
        return dowsingRod;
    }

    EggshellFragment eggshellFragment() {
        return eggshellFragment;
    }

    NestService nestService() {
        return nestService;
    }

    SeasonGate seasonGate() {
        return seasonGate;
    }

    NamespacedKey nestEggKey() {
        return nestEggKey;
    }

    NamespacedKey nestChunkKey() {
        return nestChunkKey;
    }

    RuinStore store() {
        return store;
    }

    public RuinService service() {
        return service;
    }

    NamespacedKey legendaryKey() {
        return legendaryKey;
    }

    Map<String, Town> towns() {
        return towns;
    }

    Town town(String id) {
        return id == null ? null : towns.get(id.toLowerCase(Locale.ROOT));
    }

    int blocksPerTick() {
        return Math.max(1, getConfig().getInt("ruins.blocks-per-tick", 400));
    }

    int minSize() {
        return Math.max(5, getConfig().getInt("ruins.min-size", 5));
    }

    int maxSize() {
        return Math.max(minSize(), getConfig().getInt("ruins.max-size", 24));
    }

    boolean allowMultiplePerTown() {
        return getConfig().getBoolean("ruins.allow-multiple-per-town", false);
    }
}
