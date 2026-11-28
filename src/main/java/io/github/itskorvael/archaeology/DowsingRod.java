package io.github.itskorvael.archaeology;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.ShapelessRecipe;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The Dowsing Rod: a carrot-on-a-stick (no use on foot in vanilla, and it has a durability bar) marked in its persistent
 * data. Right-clicking it says whether a nest is buried within a few blocks, by sound, particles and a short message
 * that get stronger the closer you are. It never gives a direction or a number. It finds nests only, never ruins.
 */
final class DowsingRod {
    private final ArchaeologyPlugin plugin;
    private final NamespacedKey markKey;
    private final NamespacedKey recipeKey;

    DowsingRod(ArchaeologyPlugin plugin) {
        this.plugin = plugin;
        this.markKey = new NamespacedKey(plugin, "dowsing_rod");
        this.recipeKey = new NamespacedKey(plugin, "dowsing_rod");
    }

    NamespacedKey recipeKey() {
        return recipeKey;
    }

    ItemStack create() {
        NestSettings s = plugin.nestSettings();
        ItemStack item = new ItemStack(Material.CARROT_ON_A_STICK);
        ItemMeta meta = item.getItemMeta();
        meta.displayName(Component.text(s.rodName, NamedTextColor.GOLD).decoration(TextDecoration.ITALIC, false));
        meta.lore(List.of(Component.text("Right-click to feel for buried finds.", NamedTextColor.GRAY)
                .decoration(TextDecoration.ITALIC, false)));
        if (meta instanceof Damageable damageable) {
            damageable.setMaxDamage(s.rodUses);
            damageable.setDamage(0);
        }
        meta.setEnchantmentGlintOverride(true);
        meta.getPersistentDataContainer().set(markKey, PersistentDataType.BYTE, (byte) 1);
        item.setItemMeta(meta);
        return item;
    }

    boolean isRod(ItemStack item) {
        return item != null && item.getType() == Material.CARROT_ON_A_STICK && item.hasItemMeta()
                && item.getItemMeta().getPersistentDataContainer().has(markKey, PersistentDataType.BYTE);
    }

    /** (Re-)registers the crafting recipe from the settings, or removes it when the rod is off. */
    void registerRecipe() {
        Bukkit.removeRecipe(recipeKey);
        NestSettings s = plugin.nestSettings();
        if (!s.rodEnabled) {
            return;
        }
        List<Material> ingredients = new ArrayList<>();
        for (String name : s.rodRecipe) {
            Material m = Material.matchMaterial(name.trim().toUpperCase(Locale.ROOT));
            if (m == null || !m.isItem() || m.isAir()) {
                plugin.getLogger().warning("nests.rod.recipe: unknown item '" + name + "', skipped.");
            } else {
                ingredients.add(m);
            }
        }
        if (ingredients.isEmpty()) {
            return;
        }
        ShapelessRecipe recipe = new ShapelessRecipe(recipeKey, create());
        for (Material m : ingredients) {
            recipe.addIngredient(m);
        }
        Bukkit.addRecipe(recipe);
        Bukkit.getOnlinePlayers().forEach(this::discoverFor);
    }

    /** Puts the recipe in a player's recipe book (when the rod is on). */
    void discoverFor(org.bukkit.entity.Player player) {
        if (plugin.nestSettings().rodEnabled) {
            player.discoverRecipe(recipeKey);
        }
    }

    void unregisterRecipe() {
        Bukkit.removeRecipe(recipeKey);
    }

    /**
     * Distance in blocks from a spot to the nearest block of an unbrushed nest within range, or -1 if there is none.
     * A nest block that has been brushed (no longer suspicious) is ignored even if its record is still listed.
     */
    double nearest(Location at, int range) {
        World world = at.getWorld();
        double best = -1;
        for (NestRecord r : plugin.nestStore().all()) {
            if (!r.world.equals(world.getName())) {
                continue;
            }
            for (int[] p : r.positions) {
                double dx = p[0] + 0.5 - at.getX();
                double dy = p[1] + 0.5 - at.getY();
                double dz = p[2] + 0.5 - at.getZ();
                double d = Math.sqrt(dx * dx + dy * dy + dz * dz);
                if (d > range || (best >= 0 && d >= best)) {
                    continue;
                }
                if (!world.isChunkLoaded(Math.floorDiv(p[0], 16), Math.floorDiv(p[2], 16))) {
                    continue;
                }
                Material t = world.getBlockAt(p[0], p[1], p[2]).getType();
                if (t == Material.SUSPICIOUS_SAND || t == Material.SUSPICIOUS_GRAVEL) {
                    best = d;
                }
            }
        }
        return best;
    }

    /** 0 nothing in range, 1 far (stirs), 2 middle (pulls), 3 close (trembles). */
    static int tier(double distance, int range) {
        if (distance < 0) {
            return 0;
        }
        if (distance <= range / 3.0) {
            return 3;
        }
        return distance <= range * 2 / 3.0 ? 2 : 1;
    }
}
