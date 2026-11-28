package io.github.itskorvael.archaeology;

import org.bukkit.Bukkit;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** /ruin generate <town> [size] [seed], /ruin undo, /ruin list, /ruin tp [id], /ruin reload. Admin only. */
final class RuinCommand implements TabExecutor {
    static final String PERMISSION = "archaeology.ruin.admin";
    private static final List<String> SUBCOMMANDS = List.of("generate", "site", "undo", "list", "tp", "check", "reload");

    private final ArchaeologyPlugin plugin;

    RuinCommand(ArchaeologyPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission(PERMISSION)) {
            sender.sendMessage("You do not have permission to use /ruin.");
            return true;
        }
        if (args.length == 0) {
            sender.sendMessage("Usage: /ruin generate <town> [size] [seed] [solo] | /ruin site <shape> <town> [size] [seed] | /ruin undo | /ruin list | /ruin tp [id] [n] | /ruin check [id] | /ruin reload");
            return true;
        }
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "generate" -> generate(sender, args);
            case "site" -> site(sender, args);
            case "undo" -> plugin.service().undo(sender).thenAccept(r -> sender.sendMessage(r.message()));
            case "list" -> list(sender);
            case "tp" -> tp(sender, args);
            case "check" -> check(sender, args);
            case "reload" -> reload(sender);
            default -> sender.sendMessage("Unknown subcommand. Use generate, site, undo, list, tp, check or reload.");
        }
        return true;
    }

    private void generate(CommandSender sender, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("Run /ruin generate in the game: the ruin is built centered on where you stand.");
            return;
        }
        if (args.length < 2) {
            sender.sendMessage("Usage: /ruin generate <town> [size] [seed] [solo]. Towns: " + String.join(", ", plugin.towns().keySet())
                    + ". Add solo at the end to skip the town's outlying sites.");
            return;
        }
        boolean solo = args[args.length - 1].equalsIgnoreCase("solo");
        int n = solo ? args.length - 1 : args.length;
        Integer size = null;
        Long seed = null;
        try {
            if (n >= 3) {
                size = Integer.parseInt(args[2]);
            }
            if (n >= 4) {
                seed = Long.parseLong(args[3]);
            }
        } catch (NumberFormatException e) {
            sender.sendMessage("The size and the seed must be whole numbers (or the word solo at the end).");
            return;
        }
        plugin.service().generateGroup(sender, player.getLocation(), args[1], size, seed, solo)
                .thenAccept(r -> sender.sendMessage(r.message()));
    }

    /** /ruin site <shape> <town> [size] [seed]: one small site (watchtower, well, cellar, graveyard) where you stand. */
    private void site(CommandSender sender, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("Run /ruin site in the game: the site is built centered on where you stand.");
            return;
        }
        String shapes = Town.Shape.SITE_SHAPES.stream().map(sh -> sh.name().toLowerCase(Locale.ROOT)).collect(java.util.stream.Collectors.joining(", "));
        if (args.length < 3) {
            sender.sendMessage("Usage: /ruin site <shape> <town> [size] [seed]. Shapes: " + shapes + ". Towns: "
                    + String.join(", ", plugin.towns().keySet()));
            return;
        }
        Town.Shape shape;
        try {
            shape = Town.Shape.parse(args[1]);
            if (!Town.Shape.SITE_SHAPES.contains(shape)) {
                throw new IllegalArgumentException();
            }
        } catch (IllegalArgumentException e) {
            sender.sendMessage("Unknown shape '" + args[1] + "'. Shapes: " + shapes + ".");
            return;
        }
        Integer size = null;
        Long seed = null;
        try {
            if (args.length >= 4) {
                size = Integer.parseInt(args[3]);
            }
            if (args.length >= 5) {
                seed = Long.parseLong(args[4]);
            }
        } catch (NumberFormatException e) {
            sender.sendMessage("The size and the seed must be whole numbers.");
            return;
        }
        plugin.service().generateSite(sender, player.getLocation(), args[2], shape, size, seed)
                .thenAccept(r -> sender.sendMessage(r.message()));
    }

    /** Where /ruin tp puts you: on the ground above the middle of the ruin, standing on the top block. */
    static Location landing(RuinRecord rec) {
        World world = Bukkit.getWorld(rec.world);
        if (world == null) {
            return null;
        }
        int y = world.getHighestBlockYAt(rec.cx, rec.cz, HeightMap.MOTION_BLOCKING);
        return new Location(world, rec.cx + 0.5, y + 1, rec.cz + 0.5);
    }

    /**
     * /ruin tp [id] [n]: to the spot above a ruin (the latest one without an id). With n, to the nth suspicious block:
     * into the room if there is air over it, otherwise onto the ground above it. The ruin itself is buried below you.
     */
    private void tp(CommandSender sender, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("Run /ruin tp in the game: it moves you.");
            return;
        }
        RuinRecord rec;
        if (args.length >= 2) {
            int id;
            try {
                id = Integer.parseInt(args[1].replace("#", ""));
            } catch (NumberFormatException e) {
                sender.sendMessage("The ruin id must be a number. See /ruin list.");
                return;
            }
            rec = plugin.store().all().stream().filter(r -> r.id == id).findFirst().orElse(null);
            if (rec == null) {
                sender.sendMessage("There is no ruin #" + id + ". See /ruin list.");
                return;
            }
        } else {
            rec = plugin.store().latest();
            if (rec == null) {
                sender.sendMessage("No ruins placed.");
                return;
            }
        }
        if (args.length >= 3) {
            tpToBlock(sender, player, rec, args[2]);
            return;
        }
        Location to = landing(rec);
        if (to == null) {
            sender.sendMessage("The world '" + rec.world + "' of ruin #" + rec.id + " is not loaded.");
            return;
        }
        int ground = to.getBlockY() - 1;
        player.teleportAsync(to).thenAccept(ok -> sender.sendMessage(ok
                ? "Teleported to ruin #" + rec.id + " (" + rec.town + ") at " + rec.cx + " " + to.getBlockY() + " " + rec.cz
                        + ". The top of the ruin is " + (ground - rec.topY) + " blocks below the ground here (y " + rec.topY
                        + "), its floor at y " + rec.floorY + ". Dig straight down."
                : "Could not teleport you."));
    }

    private void tpToBlock(CommandSender sender, Player player, RuinRecord rec, String text) {
        int n;
        try {
            n = Integer.parseInt(text);
        } catch (NumberFormatException e) {
            sender.sendMessage("The block number must be a number from 1 to " + rec.suspicious.size() + ".");
            return;
        }
        if (n < 1 || n > rec.suspicious.size()) {
            sender.sendMessage("Ruin #" + rec.id + " has " + rec.suspicious.size() + " suspicious blocks: use 1 to "
                    + rec.suspicious.size() + ".");
            return;
        }
        World world = Bukkit.getWorld(rec.world);
        if (world == null) {
            sender.sendMessage("The world '" + rec.world + "' of ruin #" + rec.id + " is not loaded.");
            return;
        }
        int[] p = rec.suspicious.get(n - 1);
        Block block = world.getBlockAt(p[0], p[1], p[2]);
        Material now = block.getType();
        String state = now == Material.SUSPICIOUS_SAND || now == Material.SUSPICIOUS_GRAVEL
                ? "still suspicious" : "already brushed or broken (now " + now.name().toLowerCase(java.util.Locale.ROOT) + ")";
        boolean room = block.getRelative(0, 1, 0).isPassable() && block.getRelative(0, 2, 0).isPassable()
                && !block.getRelative(0, 1, 0).isLiquid();
        Location to;
        String how;
        if (room) {
            to = new Location(world, p[0] + 0.5, p[1] + 1, p[2] + 0.5);
            how = "You stand in the room, on top of it.";
        } else {
            int y = world.getHighestBlockYAt(p[0], p[2], HeightMap.MOTION_BLOCKING);
            to = new Location(world, p[0] + 0.5, y + 1, p[2] + 0.5);
            how = "It is buried " + (y - p[1]) + " blocks below you: dig straight down.";
        }
        String where = p[0] + " " + p[1] + " " + p[2];
        player.teleportAsync(to).thenAccept(ok -> sender.sendMessage(ok
                ? "Suspicious block " + n + " of " + rec.suspicious.size() + " in ruin #" + rec.id + " is at " + where
                        + " (" + state + "). " + how
                : "Could not teleport you."));
    }

    /**
     * /ruin check [id]: looks at the real blocks and says whether the ruin is in the world. It compares every block the
     * ruin changed with what was there before (the saved snapshot) and counts the suspicious blocks that are still there.
     */
    private void check(CommandSender sender, String[] args) {
        RuinRecord rec = args.length >= 2 ? null : plugin.store().latest();
        if (args.length >= 2) {
            try {
                int id = Integer.parseInt(args[1].replace("#", ""));
                rec = plugin.store().all().stream().filter(r -> r.id == id).findFirst().orElse(null);
            } catch (NumberFormatException e) {
                sender.sendMessage("The ruin id must be a number. See /ruin list.");
                return;
            }
            if (rec == null) {
                sender.sendMessage("There is no ruin " + args[1] + ". See /ruin list.");
                return;
            }
        } else if (rec == null) {
            sender.sendMessage("No ruins placed.");
            return;
        }
        World world = Bukkit.getWorld(rec.world);
        if (world == null) {
            sender.sendMessage("Ruin #" + rec.id + " is in the world '" + rec.world + "', which is not loaded. Loaded worlds: "
                    + Bukkit.getWorlds().stream().map(World::getName).toList());
            return;
        }
        List<String> snapshot = plugin.store().readSnapshot(rec.id);
        if (snapshot == null) {
            sender.sendMessage("The saved blocks for ruin #" + rec.id + " are missing, so it can't be compared.");
            return;
        }
        int different = 0;
        for (String line : snapshot) {
            String[] f = line.split(" ", 4);
            String now = world.getBlockAt(Integer.parseInt(f[0]), Integer.parseInt(f[1]), Integer.parseInt(f[2]))
                    .getBlockData().getAsString();
            if (!now.equals(f[3])) {
                different++;
            }
        }
        int suspicious = 0;
        for (int[] p : rec.suspicious) {
            Material t = world.getBlockAt(p[0], p[1], p[2]).getType();
            if (t == Material.SUSPICIOUS_SAND || t == Material.SUSPICIOUS_GRAVEL) {
                suspicious++;
            }
        }
        // what is in the ruin's box right now, most common first (so "is it all dirt?" has a straight answer)
        java.util.Map<Material, Integer> counts = new java.util.HashMap<>();
        for (int x = rec.min[0]; x <= rec.max[0]; x++) {
            for (int z = rec.min[2]; z <= rec.max[2]; z++) {
                for (int y = rec.min[1]; y <= rec.max[1]; y++) {
                    counts.merge(world.getBlockAt(x, y, z).getType(), 1, Integer::sum);
                }
            }
        }
        String top = counts.entrySet().stream().sorted(java.util.Map.Entry.<Material, Integer>comparingByValue().reversed())
                .limit(10).map(e -> e.getKey().name().toLowerCase(Locale.ROOT) + " " + e.getValue())
                .collect(java.util.stream.Collectors.joining(", "));
        int ground = world.getHighestBlockYAt(rec.cx, rec.cz, HeightMap.MOTION_BLOCKING);
        sender.sendMessage("Ruin #" + rec.id + " (" + rec.town + ") in " + rec.world + ", middle " + rec.cx + " " + rec.cz
                + ", status " + rec.status + ".");
        sender.sendMessage("  " + different + " of " + snapshot.size() + " blocks it placed differ from the original ground; "
                + suspicious + " of " + rec.suspicious.size() + " suspicious blocks are still there.");
        sender.sendMessage("  Blocks in its box now (x " + rec.min[0] + " to " + rec.max[0] + ", y " + rec.min[1] + " to " + rec.max[1]
                + ", z " + rec.min[2] + " to " + rec.max[2] + "): " + top + ".");
        sender.sendMessage("  The ruin spans y " + rec.min[1] + " to " + rec.max[1] + " (top y " + rec.topY + ", floor y " + rec.floorY
                + "). The ground above its middle is at y " + ground + ", so the top is " + (ground - rec.topY) + " blocks down.");
        if (snapshot.isEmpty() || different * 10 < snapshot.size() * 9) {
            sender.sendMessage("  That is fewer changed blocks than expected: something removed or replaced the ruin (a world reset,"
                    + " a restored backup, or another plugin). Run /ruin undo and generate it again.");
        } else {
            sender.sendMessage("  The ruin is in the world. Walls and rubble are packed into the ground with almost no empty rooms,"
                    + " so you won't see it from above: dig down from the ground at its middle (/ruin tp) to y " + rec.topY + ".");
        }
    }

    private void list(CommandSender sender) {
        List<RuinRecord> ruins = plugin.store().all();
        if (ruins.isEmpty()) {
            sender.sendMessage("No ruins placed.");
        } else {
            sender.sendMessage("Ruins (" + ruins.size() + "):");
            for (RuinRecord r : ruins) {
                sender.sendMessage((r.isSite() ? "  #" + r.id + " (site of #" + r.group + ", " + r.kind + ") " : "#" + r.id + " ")
                        + r.town + "  " + r.world + " " + r.cx + " " + r.floorY + " " + r.cz
                        + "  size " + r.size + ", buried " + r.depth + ", seed " + r.seed + ", " + r.suspicious.size()
                        + " suspicious" + (r.traces.isEmpty() ? "" : ", " + r.traces.size() + " surface traces") + ("done".equals(r.status) ? "" : "  [" + r.status + "]"));
            }
        }
        StringBuilder sb = new StringBuilder("Legendaries: ");
        boolean first = true;
        for (Map.Entry<String, Town> e : plugin.towns().entrySet()) {
            if (e.getValue().legendary == null) {
                continue;
            }
            RuinStore.Legendary l = plugin.store().legendary(e.getKey());
            if (!first) {
                sb.append(", ");
            }
            first = false;
            sb.append(e.getKey()).append(' ');
            switch (l.state) {
                case RuinStore.PLACED -> sb.append("placed in #").append(l.ruin);
                case RuinStore.FOUND -> sb.append("found").append(l.foundBy.isEmpty() ? "" : " by " + l.foundBy);
                default -> sb.append("not placed");
            }
        }
        sender.sendMessage(sb.toString());
    }

    private void reload(CommandSender sender) {
        if (plugin.service().busy()) {
            sender.sendMessage("A ruin job is running. Reload when it is done.");
            return;
        }
        List<String> errors = plugin.loadTowns();
        for (String e : errors) {
            sender.sendMessage("config.yml: " + e);
        }
        sender.sendMessage("Loaded " + plugin.towns().size() + " towns: " + String.join(", ", plugin.towns().keySet()));
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        if (!sender.hasPermission(PERMISSION)) {
            return out;
        }
        if (args.length == 1) {
            for (String s : SUBCOMMANDS) {
                if (s.startsWith(args[0].toLowerCase(Locale.ROOT))) {
                    out.add(s);
                }
            }
        } else if (args.length == 2 && args[0].equalsIgnoreCase("site")) {
            for (Town.Shape sh : Town.Shape.SITE_SHAPES) {
                String n = sh.name().toLowerCase(Locale.ROOT);
                if (n.startsWith(args[1].toLowerCase(Locale.ROOT))) {
                    out.add(n);
                }
            }
        } else if (args.length == 3 && args[0].equalsIgnoreCase("site")) {
            for (String id : plugin.towns().keySet()) {
                if (id.startsWith(args[2].toLowerCase(Locale.ROOT))) {
                    out.add(id);
                }
            }
        } else if (args.length == 2 && args[0].equalsIgnoreCase("generate")) {
            for (String id : plugin.towns().keySet()) {
                if (id.startsWith(args[1].toLowerCase(Locale.ROOT))) {
                    out.add(id);
                }
            }
        } else if (args.length == 2 && (args[0].equalsIgnoreCase("tp") || args[0].equalsIgnoreCase("check"))) {
            for (RuinRecord r : plugin.store().all()) {
                out.add(String.valueOf(r.id));
            }
        } else if (args.length == 3 && args[0].equalsIgnoreCase("tp")) {
            try {
                int id = Integer.parseInt(args[1].replace("#", ""));
                for (RuinRecord r : plugin.store().all()) {
                    if (r.id == id) {
                        for (int i = 1; i <= r.suspicious.size(); i++) {
                            out.add(String.valueOf(i));
                        }
                    }
                }
            } catch (NumberFormatException ignored) {
                // no ruin id yet, nothing to offer
            }
        } else if (args.length == 3 && args[0].equalsIgnoreCase("generate")) {
            Town t = plugin.town(args[1]);
            if (t != null) {
                out.add(String.valueOf(t.size));
                if (t.outliers != null) {
                    out.add("solo");
                }
            }
        }
        return out;
    }
}
