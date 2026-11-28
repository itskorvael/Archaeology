package io.github.itskorvael.archaeology;

import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.ItemSpawnEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;

/**
 * A legendary find is one per server, ever. Brushing a block spawns its item, so the first time an item carrying a
 * town's legendary mark appears as a dropped item, that legendary is recorded as found and is never placed again.
 */
final class LegendaryListener implements Listener {
    private final ArchaeologyPlugin plugin;

    LegendaryListener(ArchaeologyPlugin plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onItemSpawn(ItemSpawnEvent event) {
        ItemStack stack = event.getEntity().getItemStack();
        ItemMeta meta = stack.getItemMeta();
        if (meta == null) {
            return;
        }
        String town = meta.getPersistentDataContainer().get(plugin.legendaryKey(), PersistentDataType.STRING);
        if (town == null) {
            return;
        }
        Location at = event.getLocation();
        String by = "";
        double best = 8 * 8;
        for (Player p : at.getWorld().getPlayers()) {
            double d = p.getLocation().distanceSquared(at);
            if (d <= best) {
                best = d;
                by = p.getName();
            }
        }
        String where = at.getWorld().getName() + " " + at.getBlockX() + " " + at.getBlockY() + " " + at.getBlockZ();
        if (plugin.store().markFound(town, by, where)) {
            plugin.getLogger().info("The legendary find of " + town + " was found"
                    + (by.isEmpty() ? "" : " by " + by) + " at " + where + ". It will not be placed again.");
        }
    }
}
