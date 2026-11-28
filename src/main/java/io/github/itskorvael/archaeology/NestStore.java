package io.github.itskorvael.archaeology;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;

/** The placed nests, saved to nests.yml. Changes are written out in batches (flushIfDirty) and when the plugin stops. */
final class NestStore {
    private final ArchaeologyPlugin plugin;
    private final File file;
    private final Map<Integer, NestRecord> nests = new LinkedHashMap<>();
    private int nextId = 1;
    private boolean dirty;

    NestStore(ArchaeologyPlugin plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "nests.yml");
    }

    void load() {
        nests.clear();
        if (!file.isFile()) {
            return;
        }
        YamlConfiguration y = YamlConfiguration.loadConfiguration(file);
        nextId = y.getInt("next-id", 1);
        ConfigurationSection ns = y.getConfigurationSection("nests");
        if (ns == null) {
            return;
        }
        for (String key : ns.getKeys(false)) {
            ConfigurationSection s = ns.getConfigurationSection(key);
            if (s == null) {
                continue;
            }
            NestRecord r = new NestRecord();
            r.id = Integer.parseInt(key);
            r.world = s.getString("world", "");
            r.x = s.getInt("x");
            r.y = s.getInt("y");
            r.z = s.getInt("z");
            r.type = s.getString("type", "sand");
            r.kind = s.getString("kind", "sand");
            r.created = s.getLong("created");
            r.egg = s.getBoolean("egg", false);
            for (String line : s.getStringList("blocks")) {
                String[] f = line.split(" ", 4);
                r.positions.add(new int[] {Integer.parseInt(f[0]), Integer.parseInt(f[1]), Integer.parseInt(f[2])});
                r.originals.add(f[3]);
            }
            r.signs.addAll(s.getStringList("signs"));
            nests.put(r.id, r);
        }
    }

    void save() {
        YamlConfiguration y = new YamlConfiguration();
        y.set("next-id", nextId);
        for (NestRecord r : nests.values()) {
            String k = "nests." + r.id + ".";
            y.set(k + "world", r.world);
            y.set(k + "x", r.x);
            y.set(k + "y", r.y);
            y.set(k + "z", r.z);
            y.set(k + "type", r.type);
            y.set(k + "kind", r.kind);
            y.set(k + "created", r.created);
            y.set(k + "egg", r.egg);
            List<String> blocks = new ArrayList<>();
            for (int i = 0; i < r.positions.size(); i++) {
                int[] p = r.positions.get(i);
                blocks.add(p[0] + " " + p[1] + " " + p[2] + " " + r.originals.get(i));
            }
            y.set(k + "blocks", blocks);
            if (!r.signs.isEmpty()) {
                y.set(k + "signs", r.signs);
            }
        }
        try {
            plugin.getDataFolder().mkdirs();
            y.save(file);
            dirty = false;
        } catch (IOException e) {
            plugin.getLogger().log(Level.SEVERE, "Could not save nests.yml", e);
        }
    }

    void flushIfDirty() {
        if (dirty) {
            save();
        }
    }

    int newId() {
        dirty = true;
        return nextId++;
    }

    void put(NestRecord r) {
        nests.put(r.id, r);
        dirty = true;
    }

    void remove(int id) {
        nests.remove(id);
        dirty = true;
    }

    void markDirty() {
        dirty = true;
    }

    NestRecord get(int id) {
        return nests.get(id);
    }

    List<NestRecord> all() {
        return new ArrayList<>(nests.values());
    }

    int count(String world) {
        int n = 0;
        for (NestRecord r : nests.values()) {
            if (r.world.equals(world)) {
                n++;
            }
        }
        return n;
    }

    /** Nests in one 512x512 region of a world. */
    List<NestRecord> inRegion(String world, int x, int z) {
        List<NestRecord> out = new ArrayList<>();
        int rx = Math.floorDiv(x, NestPlanner.REGION);
        int rz = Math.floorDiv(z, NestPlanner.REGION);
        for (NestRecord r : nests.values()) {
            if (r.world.equals(world) && Math.floorDiv(r.x, NestPlanner.REGION) == rx
                    && Math.floorDiv(r.z, NestPlanner.REGION) == rz) {
                out.add(r);
            }
        }
        return out;
    }
}
