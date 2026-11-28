package io.github.itskorvael.archaeology;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** Using the Dowsing Rod: right-click for a feel of how close a nest is. Costs one use each time. */
final class RodListener implements Listener {
    static final String PERMISSION = "archaeology.rod.use";

    private final ArchaeologyPlugin plugin;
    private final Map<UUID, Long> lastUse = new HashMap<>();

    RodListener(ArchaeologyPlugin plugin) {
        this.plugin = plugin;
    }

    /** The rod's recipe shows in the recipe book of every player who joins. */
    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        plugin.dowsingRod().discoverFor(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.LOW)
    public void onInteract(PlayerInteractEvent event) {
        if (event.getHand() != EquipmentSlot.HAND) {
            return;
        }
        Action action = event.getAction();
        if (action != Action.RIGHT_CLICK_AIR && action != Action.RIGHT_CLICK_BLOCK) {
            return;
        }
        DowsingRod rod = plugin.dowsingRod();
        ItemStack held = event.getItem();
        if (!rod.isRod(held)) {
            return;
        }
        Player player = event.getPlayer();
        NestSettings s = plugin.nestSettings();
        if (!s.rodEnabled || !player.hasPermission(PERMISSION)) {
            return;
        }
        // do not waste a use when the click was meant for a door, chest or button
        if (action == Action.RIGHT_CLICK_BLOCK && event.getClickedBlock() != null
                && event.getClickedBlock().getType().isInteractable() && !player.isSneaking()) {
            return;
        }
        long now = System.currentTimeMillis();
        Long last = lastUse.get(player.getUniqueId());
        if (last != null && now - last < s.rodCooldownTicks * 50L) {
            return;
        }
        lastUse.put(player.getUniqueId(), now);

        Location at = player.getLocation();
        int tier = DowsingRod.tier(rod.nearest(at, s.rodRange), s.rodRange);
        feedback(player, at, tier);
        wear(player, held);
    }

    private void feedback(Player player, Location at, int tier) {
        String text;
        Sound sound;
        float volume;
        float pitch;
        int particles;
        switch (tier) {
            case 1 -> {
                text = "The rod stirs.";
                sound = Sound.BLOCK_AMETHYST_BLOCK_CHIME;
                volume = 0.5f;
                pitch = 0.8f;
                particles = 2;
            }
            case 2 -> {
                text = "The rod pulls.";
                sound = Sound.BLOCK_AMETHYST_BLOCK_CHIME;
                volume = 0.8f;
                pitch = 1.2f;
                particles = 6;
            }
            case 3 -> {
                text = "The rod trembles.";
                sound = Sound.BLOCK_AMETHYST_BLOCK_CHIME;
                volume = 1.0f;
                pitch = 1.7f;
                particles = 14;
            }
            default -> {
                text = "The rod is still.";
                sound = Sound.BLOCK_WOOD_HIT;
                volume = 0.3f;
                pitch = 0.7f;
                particles = 0;
            }
        }
        player.sendActionBar(Component.text(text, tier == 0 ? NamedTextColor.GRAY : NamedTextColor.GOLD));
        at.getWorld().playSound(at, sound, volume, pitch);
        if (particles > 0) {
            at.getWorld().spawnParticle(Particle.END_ROD, at.clone().add(0.0, 1.0, 0.0), particles, 0.3, 0.2, 0.3, 0.01);
        }
    }

    /** One use is spent; the last one breaks the rod. Creative mode spends nothing. */
    private void wear(Player player, ItemStack held) {
        if (player.getGameMode() == GameMode.CREATIVE) {
            return;
        }
        ItemMeta meta = held.getItemMeta();
        if (!(meta instanceof Damageable damageable)) {
            return;
        }
        int max = damageable.hasMaxDamage() ? damageable.getMaxDamage() : held.getType().getMaxDurability();
        int next = damageable.getDamage() + 1;
        if (next >= max) {
            player.getInventory().setItemInMainHand(null);
            player.getWorld().playSound(player.getLocation(), Sound.ENTITY_ITEM_BREAK, 1.0f, 1.0f);
            player.sendActionBar(Component.text("The rod snaps.", NamedTextColor.YELLOW));
        } else {
            damageable.setDamage(next);
            held.setItemMeta(damageable);
            player.getInventory().setItemInMainHand(held);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        lastUse.remove(event.getPlayer().getUniqueId());
    }
}
