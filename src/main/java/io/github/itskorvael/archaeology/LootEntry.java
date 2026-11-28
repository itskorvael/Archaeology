package io.github.itskorvael.archaeology;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/** One possible find: an item with an optional name, lore, damage and amount range. Names and lore are plain text. */
final class LootEntry {
    final Material material;
    final String name;
    final List<String> lore;
    final int minAmount;
    final int maxAmount;
    final double damage;

    LootEntry(Material material, String name, List<String> lore, int minAmount, int maxAmount, double damage) {
        this.material = material;
        this.name = name;
        this.lore = lore;
        this.minAmount = minAmount;
        this.maxAmount = maxAmount;
        this.damage = damage;
    }

    /** Builds the item. If tagKey is given, the item is marked with tagValue (used to recognise legendary finds). */
    ItemStack create(Random random, NamespacedKey tagKey, String tagValue) {
        int amount = minAmount == maxAmount ? minAmount : minAmount + random.nextInt(maxAmount - minAmount + 1);
        ItemStack stack = new ItemStack(material, amount);
        ItemMeta meta = stack.getItemMeta();
        if (meta == null) {
            return stack;
        }
        if (name != null && !name.isEmpty()) {
            meta.displayName(Component.text(name).decoration(TextDecoration.ITALIC, false));
        }
        if (!lore.isEmpty()) {
            List<Component> lines = new ArrayList<>();
            for (String line : lore) {
                lines.add(Component.text(line).decoration(TextDecoration.ITALIC, false));
            }
            meta.lore(lines);
            meta.setEnchantmentGlintOverride(true);
        }
        if (damage > 0 && meta instanceof Damageable damageable && material.getMaxDurability() > 0) {
            damageable.setDamage(Math.max(1, (int) (material.getMaxDurability() * damage)));
        }
        if (tagKey != null) {
            meta.getPersistentDataContainer().set(tagKey, PersistentDataType.STRING, tagValue);
        }
        stack.setItemMeta(meta);
        return stack;
    }
}
