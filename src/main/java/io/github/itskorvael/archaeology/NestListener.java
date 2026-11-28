package io.github.itskorvael.archaeology;

import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.ItemSpawnEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;

/** Chunk loads trigger nest attempts; a dropped egg carrying a nest's mark means that nest's egg was found. */
final class NestListener implements Listener {
    private final ArchaeologyPlugin plugin;

    NestListener(ArchaeologyPlugin plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkLoad(ChunkLoadEvent event) {
        plugin.nestService().onChunkLoad(event.getChunk());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onItemSpawn(ItemSpawnEvent event) {
        ItemMeta meta = event.getEntity().getItemStack().getItemMeta();
        if (meta == null) {
            return;
        }
        Integer id = meta.getPersistentDataContainer().get(plugin.nestEggKey(), PersistentDataType.INTEGER);
        if (id == null) {
            return;
        }
        NestRecord rec = plugin.nestStore().get(id);
        if (rec != null && rec.egg) {
            rec.egg = false;
            plugin.nestStore().markDirty();
            plugin.getLogger().info("The egg of nest #" + id + " was found.");
        }
    }
}
