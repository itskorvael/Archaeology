package io.github.itskorvael.archaeology;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;

import java.util.ArrayList;
import java.util.List;

/**
 * The Eggshell Fragment: a scrap of old shell found in nest blocks. It cannot be farmed or crafted. It is marked in its
 * persistent data with the key {@code archaeology:eggshell_fragment}, which other plugins (the Thirst plugin's Pitcher
 * Filter recharge) read to recognise it, so the key must not change.
 */
final class EggshellFragment {
    private final ArchaeologyPlugin plugin;
    private final NamespacedKey markKey;

    EggshellFragment(ArchaeologyPlugin plugin) {
        this.plugin = plugin;
        this.markKey = new NamespacedKey(plugin, "eggshell_fragment");
    }

    NamespacedKey markKey() {
        return markKey;
    }

    ItemStack create(int amount) {
        NestSettings s = plugin.nestSettings();
        ItemStack item = new ItemStack(s.fragmentItem, Math.max(1, amount));
        ItemMeta meta = item.getItemMeta();
        meta.displayName(Component.text(s.fragmentName, NamedTextColor.GOLD).decoration(TextDecoration.ITALIC, false));
        List<Component> lore = new ArrayList<>();
        for (String line : s.fragmentLore) {
            lore.add(Component.text(line, NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false));
        }
        meta.lore(lore);
        meta.setEnchantmentGlintOverride(true);
        meta.getPersistentDataContainer().set(markKey, PersistentDataType.BYTE, (byte) 1);
        item.setItemMeta(meta);
        return item;
    }

    boolean isFragment(ItemStack item) {
        return item != null && item.hasItemMeta()
                && item.getItemMeta().getPersistentDataContainer().has(markKey, PersistentDataType.BYTE);
    }
}
