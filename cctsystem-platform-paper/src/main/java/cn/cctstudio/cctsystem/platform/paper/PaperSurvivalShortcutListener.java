package cn.cctstudio.cctsystem.platform.paper;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

/** Opens the Survival menu when sneaking + pressing F (swap hand items), with per-player toggle. */
final class PaperSurvivalShortcutListener implements Listener {
    private final NamespacedKey disabledKey;

    PaperSurvivalShortcutListener(JavaPlugin plugin) {
        this.disabledKey = new NamespacedKey(plugin, "shift_f_menu_disabled");
    }

    boolean isEnabled(Player player) {
        Byte flag = player.getPersistentDataContainer().get(disabledKey, PersistentDataType.BYTE);
        return flag == null || flag == 0;
    }

    void toggle(Player player) {
        boolean currentlyEnabled = isEnabled(player);
        if (currentlyEnabled) {
            player.getPersistentDataContainer().set(disabledKey, PersistentDataType.BYTE, (byte) 1);
            player.sendMessage(
                Component.text("已关闭 Shift+F 快捷打开生存菜单（可输入 /cct shiftf 重新开启）", NamedTextColor.YELLOW)
                    .decoration(TextDecoration.ITALIC, false)
            );
        } else {
            player.getPersistentDataContainer().remove(disabledKey);
            player.sendMessage(
                Component.text("已开启 Shift+F 快捷打开生存菜单", NamedTextColor.GREEN)
                    .decoration(TextDecoration.ITALIC, false)
            );
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onSwapHandItems(PlayerSwapHandItemsEvent event) {
        Player player = event.getPlayer();
        if (!player.isSneaking() || !isEnabled(player)) {
            return;
        }
        if (player.performCommand("ct")) event.setCancelled(true);
    }
}
