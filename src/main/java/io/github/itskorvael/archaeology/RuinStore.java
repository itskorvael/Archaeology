package io.github.itskorvael.archaeology;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Everything that must survive a restart: the placed ruins, the state of each town's legendary find, and the
 * snapshots of the blocks each ruin replaced (one file per ruin, so undo works after a restart).
 */
final class RuinStore {
    static final String NOT_PLACED = "none";
    static final String PLACED = "placed";
    static final String FOUND = "found";

    /** State of one town's one-per-server legendary item. */
    static final class Legendary {
        String state = NOT_PLACED;
        int ruin;
        String foundBy = "";
        String foundAt = "";
        long foundTime;
    }

    private final ArchaeologyPlugin plugin;
    private final File dataFile;
    private final File snapshotDir;
    private final Map<Integer, RuinRecord> ruins = new LinkedHashMap<>();
    private final Map<String, Legendary> legendaries = new LinkedHashMap<>();
    private int nextId = 1;

    RuinStore(ArchaeologyPlugin plugin) {
        this.plugin = plugin;
        this.dataFile = new File(plugin.getDataFolder(), "data.yml");
        this.snapshotDir = new File(plugin.getDataFolder(), "snapshots");
    }

    void load() {
        ruins.clear();
        legendaries.clear();
        if (!dataFile.isFile()) {
            return;
        }
        YamlConfiguration y = YamlConfiguration.loadConfiguration(dataFile);
        nextId = y.getInt("next-id", 1);
        ConfigurationSection rs = y.getConfigurationSection("ruins");
        if (rs != null) {
            for (String key : rs.getKeys(false)) {
                ConfigurationSection s = rs.getConfigurationSection(key);
                if (s == null) {
                    continue;
                }
                RuinRecord r = new RuinRecord();
                r.id = Integer.parseInt(key);
                r.town = s.getString("town", "");
                r.world = s.getString("world", "");
                r.cx = s.getInt("x");
                r.cz = s.getInt("z");
                r.floorY = s.getInt("floor-y");
                r.topY = s.getInt("top-y");
                r.surface = s.getInt("surface");
                r.size = s.getInt("size");
                r.depth = s.getInt("depth");
                r.seed = s.getLong("seed");
                r.created = s.getLong("created");
                r.admin = s.getString("admin", "");
                r.status = s.getString("status", "done");
                r.min = toInts(s.getIntegerList("min"));
                r.max = toInts(s.getIntegerList("max"));
                for (String p : s.getStringList("suspicious")) {
                    r.suspicious.add(parsePos(p));
                }
                String leg = s.getString("legendary", "");
                r.legendary = leg.isEmpty() ? null : parsePos(leg);
                r.placed = s.getInt("placed");
                r.skipped = s.getInt("skipped");
                r.group = s.getInt("group", 0);
                r.kind = s.getString("kind", "");
                r.traces.addAll(s.getStringList("traces"));
                ruins.put(r.id, r);
            }
        }
        ConfigurationSection ls = y.getConfigurationSection("legendaries");
        if (ls != null) {
            for (String town : ls.getKeys(false)) {
                ConfigurationSection s = ls.getConfigurationSection(town);
                if (s == null) {
                    continue;
                }
                Legendary l = new Legendary();
                l.state = s.getString("state", NOT_PLACED);
                l.ruin = s.getInt("ruin");
                l.foundBy = s.getString("found-by", "");
                l.foundAt = s.getString("found-at", "");
                l.foundTime = s.getLong("found-time");
                legendaries.put(town, l);
            }
        }
    }

    void save() {
        YamlConfiguration y = new YamlConfiguration();
        y.set("next-id", nextId);
        for (RuinRecord r : ruins.values()) {
            String k = "ruins." + r.id + ".";
            y.set(k + "town", r.town);
            y.set(k + "world", r.world);
            y.set(k + "x", r.cx);
            y.set(k + "z", r.cz);
            y.set(k + "floor-y", r.floorY);
            y.set(k + "top-y", r.topY);
            y.set(k + "surface", r.surface);
            y.set(k + "size", r.size);
            y.set(k + "depth", r.depth);
            y.set(k + "seed", r.seed);
            y.set(k + "created", r.created);
            y.set(k + "admin", r.admin);
            y.set(k + "status", r.status);
            y.set(k + "min", List.of(r.min[0], r.min[1], r.min[2]));
            y.set(k + "max", List.of(r.max[0], r.max[1], r.max[2]));
            List<String> sus = new ArrayList<>();
            for (int[] p : r.suspicious) {
                sus.add(p[0] + "," + p[1] + "," + p[2]);
            }
            y.set(k + "suspicious", sus);
            y.set(k + "legendary", r.legendary == null ? "" : r.legendary[0] + "," + r.legendary[1] + "," + r.legendary[2]);
            y.set(k + "placed", r.placed);
            y.set(k + "skipped", r.skipped);
            y.set(k + "group", r.group);
            y.set(k + "kind", r.kind);
            y.set(k + "traces", new ArrayList<>(r.traces));
        }
        for (Map.Entry<String, Legendary> e : legendaries.entrySet()) {
            String k = "legendaries." + e.getKey() + ".";
            Legendary l = e.getValue();
            y.set(k + "state", l.state);
            y.set(k + "ruin", l.ruin);
            y.set(k + "found-by", l.foundBy);
            y.set(k + "found-at", l.foundAt);
            y.set(k + "found-time", l.foundTime);
        }
        try {
            plugin.getDataFolder().mkdirs();
            y.save(dataFile);
        } catch (IOException e) {
            plugin.getLogger().severe("Could not save data.yml: " + e.getMessage());
        }
    }

    int newId() {
        return nextId++;
    }

    void put(RuinRecord r) {
        ruins.put(r.id, r);
        save();
    }

    void remove(int id) {
        ruins.remove(id);
        deleteSnapshot(id);
        save();
    }

    List<RuinRecord> all() {
        return new ArrayList<>(ruins.values());
    }

    RuinRecord latest() {
        RuinRecord last = null;
        for (RuinRecord r : ruins.values()) {
            if (last == null || r.created > last.created || (r.created == last.created && r.id > last.id)) {
                last = r;
            }
        }
        return last;
    }

    RuinRecord forTown(String town) {
        for (RuinRecord r : ruins.values()) {
            if (r.town.equals(town)) {
                return r;
            }
        }
        return null;
    }

    Legendary legendary(String town) {
        return legendaries.computeIfAbsent(town, t -> new Legendary());
    }

    Map<String, Legendary> legendaries() {
        return legendaries;
    }

    /** Called when a legendary item first appears as a dropped item. Returns true if this was the first time. */
    boolean markFound(String town, String by, String at) {
        Legendary l = legendary(town);
        if (FOUND.equals(l.state)) {
            return false;
        }
        l.state = FOUND;
        l.foundBy = by;
        l.foundAt = at;
        l.foundTime = System.currentTimeMillis();
        save();
        return true;
    }

    // ---- snapshots

    void writeSnapshot(int id, List<String> lines) throws IOException {
        snapshotDir.mkdirs();
        try (BufferedWriter w = new BufferedWriter(new OutputStreamWriter(
                new GZIPOutputStream(Files.newOutputStream(snapshotFile(id).toPath())), StandardCharsets.UTF_8))) {
            for (String line : lines) {
                w.write(line);
                w.newLine();
            }
        }
    }

    List<String> readSnapshot(int id) {
        File f = snapshotFile(id);
        if (!f.isFile()) {
            return null;
        }
        List<String> lines = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new GZIPInputStream(Files.newInputStream(f.toPath())), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                lines.add(line);
            }
        } catch (IOException e) {
            plugin.getLogger().severe("Could not read snapshot " + f.getName() + ": " + e.getMessage());
            return null;
        }
        return lines;
    }

    boolean hasSnapshot(int id) {
        return snapshotFile(id).isFile();
    }

    private void deleteSnapshot(int id) {
        snapshotFile(id).delete();
    }

    private File snapshotFile(int id) {
        return new File(snapshotDir, id + ".snap.gz");
    }

    private static int[] toInts(List<Integer> list) {
        int[] a = new int[3];
        for (int i = 0; i < 3 && i < list.size(); i++) {
            a[i] = list.get(i);
        }
        return a;
    }

    private static int[] parsePos(String text) {
        String[] p = text.split(",");
        return new int[] {Integer.parseInt(p[0].trim()), Integer.parseInt(p[1].trim()), Integer.parseInt(p[2].trim())};
    }
}
