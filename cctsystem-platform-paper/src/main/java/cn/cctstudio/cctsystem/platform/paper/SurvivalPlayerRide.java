package cn.cctstudio.cctsystem.platform.paper;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerInteractAtEntityEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerToggleSneakEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.Vector;

final class SurvivalPlayerRide implements Listener {
    private final JavaPlugin plugin;
    private record Selection(UUID target, Vector position, long time) {}
    private final Map<UUID, Selection> pending = new HashMap<>();

    SurvivalPlayerRide(JavaPlugin plugin) {
        this.plugin = plugin;
    }

    static boolean enabled(Player player) {
        return player.getServer().getPluginManager().isPluginEnabled("GSit");
    }

    static boolean eligible(boolean sneaking, boolean mainHand, boolean emptyHand, boolean vehicle) {
        return sneaking && mainHand && emptyHand && !vehicle;
    }

    @EventHandler(priority = EventPriority.NORMAL, ignoreCancelled = true)
    public void preventPlainRide(PlayerInteractAtEntityEvent event) {
        if (event.getRightClicked() instanceof Player && enabled(event.getPlayer())
            && !event.getPlayer().isSneaking() && event.getPlayer().getInventory().getItemInMainHand().getType().isAir()) {
            // GSit handles the precise interaction at HIGH/HIGHEST. The ordinary
            // PlayerInteractEntityEvent is still available to the profile menu.
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void select(PlayerInteractAtEntityEvent event) {
        Player player = event.getPlayer();
        if (!(event.getRightClicked() instanceof Player target) || !enabled(player)
            || !eligible(player.isSneaking(), event.getHand() == EquipmentSlot.HAND,
                player.getInventory().getItemInMainHand().getType().isAir(), player.isInsideVehicle())
            || !player.canSee(target) || target.hasMetadata("NPC")) return;
        pending.put(player.getUniqueId(), new Selection(target.getUniqueId(), event.getClickedPosition().clone(), System.nanoTime()));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void release(PlayerToggleSneakEvent event) {
        Player player = event.getPlayer();
        Selection selected = pending.remove(player.getUniqueId());
        if (!event.isSneaking() && selected != null) {
            plugin.getServer().getScheduler().runTask(plugin, () -> mount(player, selected));
        }
    }

    @EventHandler
    public void quit(PlayerQuitEvent event) {
        pending.remove(event.getPlayer().getUniqueId());
    }

    private void mount(Player player, Selection selected) {
        Player target = plugin.getServer().getPlayer(selected.target());
        if (System.nanoTime() - selected.time() > TimeUnit.SECONDS.toNanos(5)
            || !player.isOnline() || player.isDead() || player.isSneaking() || player.isInsideVehicle()
            || !player.getInventory().getItemInMainHand().getType().isAir() || !enabled(player)
            || target == null || target.isDead() || !player.canSee(target) || player.getWorld() != target.getWorld()
            || player.getLocation().distanceSquared(target.getLocation()) > 16 || !player.hasLineOfSight(target)) return;
        // GSit 3.9 rejects a sneaking rider. On release invoke only its normal
        // click handlers, preserving permission, toggle, world and stack checks.
        var click = new PlayerInteractAtEntityEvent(player, target, selected.position(), EquipmentSlot.HAND);
        for (var listener : click.getHandlers().getRegisteredListeners()) {
            if (!listener.getPlugin().getName().equalsIgnoreCase("GSit")
                || !listener.getListener().getClass().getName().equals("dev.geco.gsit.event.PlayerSitEventHandler")) continue;
            try {
                listener.callEvent(click);
                if (click.isCancelled()) return;
            } catch (org.bukkit.event.EventException error) {
                plugin.getLogger().warning("Player ride failed: " + error.getMessage());
                return;
            }
        }
    }
}
