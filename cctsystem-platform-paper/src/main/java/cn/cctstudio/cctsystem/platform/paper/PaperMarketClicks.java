package cn.cctstudio.cctsystem.platform.paper;

import org.bukkit.Material;
import org.bukkit.SoundCategory;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.plugin.java.JavaPlugin;

/** Handles clicks not covered by the shop's transaction sounds, including empty slots. */
final class PaperMarketClicks implements Listener {
    private final JavaPlugin plugin;

    PaperMarketClicks(JavaPlugin plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onOpen(org.bukkit.event.inventory.InventoryOpenEvent event) {
        var top = event.getInventory();
        var plain = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText();
        var holder = top.getHolder(false);
        if (holder == null) return;
        if (!holder.getClass().getName().equals("com.extendedclip.deluxemenus.menu.MenuHolder")) return;
        if (top.getSize() != 54 || !plain.serialize(event.getView().title()).endsWith("生存主菜单")) return;
        var viewer = event.getPlayer();
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            if (viewer.getOpenInventory().getTopInventory().equals(top)) applyGuideModel(top);
        });
    }

    private static void applyGuideModel(org.bukkit.inventory.Inventory top) {
        var key = new org.bukkit.NamespacedKey("slimefun", "slimefun_guide_mode");
        var plain = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText();
        for (int slot : new int[]{6, 7, 8, 30}) {
            var item = top.getItem(slot);
            if (item == null || item.getType() != Material.ENCHANTED_BOOK) continue;
            var meta = item.getItemMeta();
            var name = meta.displayName();
            if (name == null || !plain.serialize(name).equals("[ 粘液科技 ]")) continue;
            // Use the existing enchanted_book condition in both versions of the Survival pack.
            if ("SURVIVAL_MODE".equals(meta.getPersistentDataContainer().get(key,
                org.bukkit.persistence.PersistentDataType.STRING)) && !meta.hasItemModel()) continue;
            meta.setItemModel(null);
            meta.getPersistentDataContainer().set(key, org.bukkit.persistence.PersistentDataType.STRING, "SURVIVAL_MODE");
            meta.setEnchantmentGlintOverride(false);
            item.setItemMeta(meta);
            top.setItem(slot, item);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onClick(InventoryClickEvent event) {
        var top = event.getView().getTopInventory();
        if (!top.equals(event.getClickedInventory()) || !(event.getWhoClicked() instanceof Player player)) return;
        var holder = top.getHolder(false);
        if (holder == null) return;
        switch (holder.getClass().getName()) {
            case "com.extendedclip.deluxemenus.menu.MenuHolder" -> {
                String title = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText()
                    .serialize(event.getView().title());
                if (title.equals("服务器商店")) {
                    player.playSound(player.getLocation(), "minecraft:ui.button.click", SoundCategory.MASTER, 1f, 1f);
                } else if (title.endsWith("生存主菜单")) {
                    plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
                        if (player.getOpenInventory().getTopInventory().equals(top)) applyGuideModel(top);
                    }, 4L);
                }
            }
            case "me.gypopo.economyshopgui.objects.ShopPage",
                 "me.gypopo.economyshopgui.objects.MainMenu",
                 "me.gypopo.economyshopgui.objects.TransactionMenu" -> {
                player.playSound(player.getLocation(), "minecraft:ui.button.click", SoundCategory.MASTER, 1f, 1f);
                if (event.getRawSlot() == top.getSize() - 9 && event.getCurrentItem() != null
                    && event.getCurrentItem().getType() == Material.PLAYER_HEAD
                    && event.isLeftClick()) {
                    event.setCancelled(true);
                    plugin.getServer().getScheduler().runTask(plugin, () -> {
                        if (player.isOnline() && player.getOpenInventory().getTopInventory().equals(top)) {
                            player.performCommand("cct");
                        }
                    });
                }
            }
            default -> { }
        }
    }
}
