package io.github.itskorvael.archaeology;

import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** /nests list | here [place] | remove <id|all> | replace | prune | rod [player] | reload. Admin only. */
final class NestCommand implements TabExecutor {
    static final String PERMISSION = "archaeology.nest.admin";
    private static final List<String> SUBCOMMANDS = List.of("list", "here", "remove", "replace", "prune", "rod", "fragment", "reload");

    private final ArchaeologyPlugin plugin;

    NestCommand(ArchaeologyPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission(PERMISSION)) {
            sender.sendMessage("You do not have permission to use /nests.");
            return true;
        }
        if (args.length == 0) {
            sender.sendMessage("Usage: /nests list | here [place] | remove <id|all> | prune | rod [player] | fragment [player] [amount] | reload");
            return true;
        }
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "list" -> list(sender);
            case "here" -> here(sender, args);
            case "remove" -> remove(sender, args);
            case "replace" -> {
                int[] r = plugin.nestService().replaceAll();
                sender.sendMessage("Removed " + r[0] + " nest(s) and laid " + r[1] + " new one(s), each in the chunk of an old one"
                        + (r[1] < r[0] ? " (" + (r[0] - r[1]) + " found no spot; they will come back over time)." : "."));
            }
            case "rod" -> rod(sender, args);
            case "fragment" -> fragment(sender, args);
            case "prune" -> {
                int[] r = plugin.nestService().prune();
                sender.sendMessage("Dropped " + r[0] + " brushed nests, restored " + r[1] + " that were left too long.");
            }
            case "reload" -> {
                List<String> errors = plugin.loadNests();
                for (String e : errors) {
                    sender.sendMessage("config.yml: " + e);
                }
                sender.sendMessage("Nests are " + (plugin.nestSettings().enabled ? "on" : "off") + ".");
            }
            default -> sender.sendMessage("Unknown subcommand. Use list, here, remove, replace, prune or reload.");
        }
        return true;
    }

    private void list(CommandSender sender) {
        List<NestRecord> nests = plugin.nestStore().all();
        sender.sendMessage("Nests are " + (plugin.nestSettings().enabled ? "on" : "off") + ". Unbrushed nests: " + nests.size()
                + " of " + plugin.nestSettings().maxUnbrushedWorld + " allowed per world (the id after # is only a label, it never reuses numbers).");
        for (NestRecord r : nests) {
            long days = (System.currentTimeMillis() - r.created) / 86_400_000L;
            sender.sendMessage("id " + r.id + ": " + r.world + " " + r.x + " " + r.y + " " + r.z + "  " + r.positions.size()
                    + " " + r.type + " (" + r.kind + ")" + (r.egg ? ", egg" : "") + ", " + days + "d old");
        }
    }

    /** Checks the spot under you against every rule, and places a nest only with "place". */
    private void here(CommandSender sender, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("Run /nests here in the game: it checks the spot you stand on.");
            return;
        }
        World world = player.getWorld();
        if (!plugin.nestService().worldAllowed(world)) {
            sender.sendMessage("Nests are not allowed in this world (normal worlds only, and nests.worlds if set).");
            return;
        }
        NestPlanner.Outcome o = new NestPlanner(plugin, plugin.nestSettings())
                .tryAt(world, player.getLocation().getBlockX(), player.getLocation().getBlockZ(), true);
        if (!o.ok()) {
            sender.sendMessage("No nest here: " + o.reason() + ".");
            return;
        }
        NestPlanner.Plan plan = o.plan();
        if (args.length >= 2 && args[1].equalsIgnoreCase("place")) {
            NestRecord rec = plugin.nestService().place(world, plan);
            plugin.nestStore().flushIfDirty();
            sender.sendMessage("Placed nest #" + rec.id + " (" + rec.positions.size() + " " + rec.type + " blocks"
                    + (rec.egg ? ", with an egg" : "") + ") at " + rec.x + " " + rec.y + " " + rec.z + ".");
        } else {
            sender.sendMessage("A nest fits here: " + plan.positions.size() + " " + plan.type + " blocks"
                    + (plan.egg ? ", one with an egg" : "") + ". Run /nests here place to place it.");
        }
    }

    /** Gives a Dowsing Rod to the named player, or to yourself. */
    private void rod(CommandSender sender, String[] args) {
        Player target = args.length >= 2 ? Bukkit.getPlayerExact(args[1]) : sender instanceof Player p ? p : null;
        if (target == null) {
            sender.sendMessage(args.length >= 2 ? "No online player named " + args[1] + "." : "Usage: /nests rod <player>");
            return;
        }
        target.getInventory().addItem(plugin.dowsingRod().create()).values()
                .forEach(left -> target.getWorld().dropItemNaturally(target.getLocation(), left));
        sender.sendMessage("Gave " + target.getName() + " a Dowsing Rod.");
    }

    /** Gives eggshell fragments (default 1) to the named player, or to yourself. */
    private void fragment(CommandSender sender, String[] args) {
        Player target = args.length >= 2 ? Bukkit.getPlayerExact(args[1]) : sender instanceof Player p ? p : null;
        if (target == null) {
            sender.sendMessage(args.length >= 2 ? "No online player named " + args[1] + "." : "Usage: /nests fragment <player> [amount]");
            return;
        }
        int amount = 1;
        if (args.length >= 3) {
            try {
                amount = Math.max(1, Math.min(64, Integer.parseInt(args[2])));
            } catch (NumberFormatException e) {
                sender.sendMessage("The amount must be a number.");
                return;
            }
        }
        target.getInventory().addItem(plugin.eggshellFragment().create(amount)).values()
                .forEach(left -> target.getWorld().dropItemNaturally(target.getLocation(), left));
        sender.sendMessage("Gave " + target.getName() + " " + amount + " Eggshell Fragment(s).");
    }

    private void remove(CommandSender sender, String[] args) {
        if (args.length < 2) {
            sender.sendMessage("Usage: /nests remove <id|all>");
            return;
        }
        List<NestRecord> targets = new ArrayList<>();
        if (args[1].equalsIgnoreCase("all")) {
            targets.addAll(plugin.nestStore().all());
        } else {
            try {
                NestRecord r = plugin.nestStore().get(Integer.parseInt(args[1]));
                if (r != null) {
                    targets.add(r);
                }
            } catch (NumberFormatException e) {
                sender.sendMessage("The id must be a number, or 'all'.");
                return;
            }
        }
        if (targets.isEmpty()) {
            sender.sendMessage("No such nest.");
            return;
        }
        int n = 0;
        for (NestRecord r : targets) {
            if (plugin.nestService().remove(r)) {
                n++;
            }
        }
        sender.sendMessage("Removed " + n + " nest(s) and restored the ground.");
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
        } else if (args.length == 2 && args[0].equalsIgnoreCase("here")) {
            out.add("place");
        } else if (args.length == 2 && (args[0].equalsIgnoreCase("rod") || args[0].equalsIgnoreCase("fragment"))) {
            for (Player p : Bukkit.getOnlinePlayers()) {
                out.add(p.getName());
            }
        } else if (args.length == 2 && args[0].equalsIgnoreCase("remove")) {
            out.add("all");
            for (NestRecord r : plugin.nestStore().all()) {
                out.add(String.valueOf(r.id));
            }
        }
        return out;
    }
}
