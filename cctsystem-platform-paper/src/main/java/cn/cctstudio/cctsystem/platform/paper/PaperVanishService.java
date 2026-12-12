package cn.cctstudio.cctsystem.platform.paper;

import cn.cctstudio.cctsystem.core.concurrent.PlatformTaskExecutor;
import cn.cctstudio.cctsystem.core.logging.CctLogger;
import cn.cctstudio.cctsystem.core.provider.ProviderRegistry;
import cn.cctstudio.cctsystem.core.config.VanishConfig;
import cn.cctstudio.cctsystem.storage.mysql.DatabaseAccess;
import cn.cctstudio.cctsystem.storage.mysql.DatabaseProvider;
import io.papermc.paper.event.player.AsyncChatEvent;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.Statistic;
import org.bukkit.block.Container;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityTargetLivingEntityEvent;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerAttemptPickupItemEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.projectiles.ProjectileSource;
import org.bukkit.entity.Projectile;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;

/** Persistent network vanish. Paper owns gameplay visibility; Velocity owns global counts/tab. */
final class PaperVanishService implements Listener {
    private final JavaPlugin plugin;
    private final ProviderRegistry providers;
    private final PlatformTaskExecutor platformTasks;
    private final Executor blockingExecutor;
    private final CctLogger logger;
    private final PaperMessages messages;
    private final String serverId;
    private final VanishConfig settings;
    private final Set<UUID> vanished = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Boolean> pendingLogin = new ConcurrentHashMap<>();
    private final Map<UUID, CompletableFuture<?>> writes = new ConcurrentHashMap<>();
    private final Map<UUID, BossBar> bossBars = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> playtimeSnapshots = new ConcurrentHashMap<>();
    private final NamespacedKey nightVisionKey;
    private final PaperCmiAfkAdapter cmiAfk;

    PaperVanishService(
        JavaPlugin plugin,
        ProviderRegistry providers,
        PlatformTaskExecutor platformTasks,
        Executor blockingExecutor,
        CctLogger logger,
        PaperMessages messages,
        String serverId,
        VanishConfig settings
    ) {
        this.plugin = plugin;
        this.providers = providers;
        this.platformTasks = platformTasks;
        this.blockingExecutor = blockingExecutor;
        this.logger = logger;
        this.messages = messages;
        this.serverId = serverId;
        this.settings = settings;
        this.nightVisionKey = new NamespacedKey(plugin, "vanish_night_vision");
        plugin.getServer().getMessenger().registerOutgoingPluginChannel(
            plugin, PaperNetworkChat.CHANNEL
        );
        cmiAfk = PaperCmiAfkAdapter.install(plugin, vanished::contains, logger);
        plugin.getServer().getScheduler().runTaskTimer(plugin, this::freezePlaytime, 20L, 20L);
    }

    void toggle(Player player) {
        if (!player.hasPermission("cctsystem.vanish")) {
            player.sendMessage(messages.component("commands.no-permission"));
            return;
        }
        UUID uuid = player.getUniqueId();
        if (writes.containsKey(uuid)) {
            player.sendActionBar(messages.component("vanish.processing"));
            return;
        }
        boolean enabled = !vanished.contains(uuid);
        player.sendActionBar(messages.component("vanish.processing"));
        CompletableFuture<Void> write = CompletableFuture.runAsync(
            () -> persist(uuid, enabled, player.getName()), blockingExecutor
        );
        writes.put(uuid, write);
        write.whenComplete((ignored, failure) -> main(() -> {
            writes.remove(uuid, write);
            if (!isCurrentSession(player)) return;
            if (failure != null) {
                logger.warn("Unable to update vanish state for " + uuid, unwrap(failure));
                player.sendMessage(messages.component("vanish.failed"));
                return;
            }
            apply(player, enabled, true);
        }));
    }

    boolean isVanished(UUID uuid) {
        return vanished.contains(uuid);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPreLogin(AsyncPlayerPreLoginEvent event) {
        DatabaseAccess database = database();
        if (database == null) return;
        try {
            pendingLogin.put(event.getUniqueId(), load(database, event.getUniqueId()));
        } catch (RuntimeException exception) {
            logger.warn("Unable to preload vanish state for " + event.getUniqueId(), exception);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        boolean enabled = pendingLogin.remove(player.getUniqueId()) == Boolean.TRUE;
        if (!enabled && settings.joinVanished() && player.hasPermission("cctsystem.vanish")) {
            enabled = true;
            CompletableFuture.runAsync(
                () -> persist(player.getUniqueId(), true, "system:join-vanished"), blockingExecutor
            ).exceptionally(failure -> {
                logger.warn("Unable to persist join-vanished state for " + player.getUniqueId(), failure);
                return null;
            });
        }
        if (enabled) {
            if (!settings.informOnJoin()) event.joinMessage(null);
            apply(player, true, false);
        } else {
            clearNightVision(player);
        }
        for (Player target : plugin.getServer().getOnlinePlayers()) {
            if (vanished.contains(target.getUniqueId())) hideFrom(player, target);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        if (vanished.contains(player.getUniqueId()) && !settings.informOnLeave()) {
            event.quitMessage(null);
        }
        if (vanished.contains(player.getUniqueId()) && settings.relogDisable()) {
            vanished.remove(player.getUniqueId());
            CompletableFuture.runAsync(
                () -> persist(player.getUniqueId(), false, "system:relog-disable"),
                blockingExecutor
            ).exceptionally(failure -> {
                logger.warn("Unable to disable vanish on logout for " + player.getUniqueId(), failure);
                return null;
            });
        }
        BossBar bar = bossBars.remove(event.getPlayer().getUniqueId());
        if (bar != null) player.hideBossBar(bar);
        clearNightVision(player);
        player.removeMetadata("vanished", plugin);
        vanished.remove(player.getUniqueId());
        playtimeSnapshots.remove(player.getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        refreshPresentationLater(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent event) {
        refreshPresentationLater(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onContainer(PlayerInteractEvent event) {
        if (!vanished.contains(event.getPlayer().getUniqueId())
            || settings.noisyChest()
            || event.getAction() != Action.RIGHT_CLICK_BLOCK
            || event.getClickedBlock() == null
            || !(event.getClickedBlock().getState() instanceof Container container)) return;
        Inventory source = container.getInventory();
        if (source.getSize() < 9 || source.getSize() % 9 != 0) return;
        event.setCancelled(true);
        SilentHolder holder = new SilentHolder();
        holder.inventory = plugin.getServer().createInventory(
            holder,
            source.getSize(),
            messages.component("vanish.silent-container")
        );
        ItemStack[] contents = source.getContents();
        ItemStack[] copies = new ItemStack[contents.length];
        for (int index = 0; index < contents.length; index++) {
            copies[index] = contents[index] == null ? null : contents[index].clone();
        }
        holder.inventory.setContents(copies);
        event.getPlayer().openInventory(holder.inventory);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
    public void onPickup(EntityPickupItemEvent event) {
        if (event.getEntity() instanceof Player player
            && vanished.contains(player.getUniqueId()) && !settings.itemPickup()) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
    public void onPickupAttempt(PlayerAttemptPickupItemEvent event) {
        if (vanished.contains(event.getPlayer().getUniqueId()) && !settings.itemPickup()) {
            event.setCancelled(true);
            event.setFlyAtPlayer(false);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onDamage(EntityDamageByEntityEvent event) {
        if (event.getEntity() instanceof Player victim
            && vanished.contains(victim.getUniqueId()) && !settings.playerDamage()) {
            event.setCancelled(true);
            return;
        }
        Player attacker = attackingPlayer(event);
        if (attacker != null && vanished.contains(attacker.getUniqueId())
            && !settings.damageToEntity()) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onMobTarget(EntityTargetLivingEntityEvent event) {
        if (event.getTarget() instanceof Player player
            && vanished.contains(player.getUniqueId()) && !settings.mobAggro()) {
            event.setCancelled(true);
            event.setTarget(null);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onEntityInteraction(PlayerInteractEntityEvent event) {
        if (vanished.contains(event.getPlayer().getUniqueId()) && !settings.interaction()) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDeath(PlayerDeathEvent event) {
        if (vanished.contains(event.getPlayer().getUniqueId()) && !settings.deathMessages()) {
            event.deathMessage(null);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onPrivateMessage(PlayerCommandPreprocessEvent event) {
        if (!vanished.contains(event.getPlayer().getUniqueId()) || settings.privateMessages()) return;
        String command = event.getMessage().substring(1).split("\\s+", 2)[0]
            .toLowerCase(java.util.Locale.ROOT);
        if (Set.of("msg", "message", "tell", "whisper", "w", "reply", "r").contains(command)) {
            event.setCancelled(true);
            event.getPlayer().sendActionBar(messages.component("vanish.private-messages-disabled"));
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onChat(AsyncChatEvent event) {
        if (!settings.noMessages()) return;
        event.viewers().removeIf(viewer -> viewer instanceof Player player
            && vanished.contains(player.getUniqueId()));
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onCreatureSpawn(CreatureSpawnEvent event) {
        if (settings.mobSpawning() || event.getSpawnReason() != CreatureSpawnEvent.SpawnReason.NATURAL) {
            return;
        }
        boolean nearbyVanished = false;
        boolean nearbyVisible = false;
        for (Player player : event.getLocation().getWorld().getPlayers()) {
            if (player.getLocation().distanceSquared(event.getLocation()) > 128.0 * 128.0) continue;
            if (vanished.contains(player.getUniqueId())) nearbyVanished = true;
            else nearbyVisible = true;
        }
        if (nearbyVanished && !nearbyVisible) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPhysicalTrigger(PlayerInteractEvent event) {
        if (!vanished.contains(event.getPlayer().getUniqueId())
            || settings.interaction()
            || event.getAction() != Action.PHYSICAL
            || event.getClickedBlock() == null) return;
        Material type = event.getClickedBlock().getType();
        if (type == Material.TRIPWIRE
            || type == Material.TRIPWIRE_HOOK
            || type.name().endsWith("_PRESSURE_PLATE")) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onBlockInteraction(PlayerInteractEvent event) {
        if (!vanished.contains(event.getPlayer().getUniqueId()) || settings.interaction()
            || event.getClickedBlock() == null || event.getAction() == Action.PHYSICAL) return;
        if (event.getAction() == Action.RIGHT_CLICK_BLOCK
            && event.getClickedBlock().getState() instanceof Container) return;
        event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onSilentClick(InventoryClickEvent event) {
        if (event.getInventory().getHolder(false) instanceof SilentHolder) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onSilentDrag(InventoryDragEvent event) {
        if (event.getInventory().getHolder(false) instanceof SilentHolder) event.setCancelled(true);
    }

    private void apply(Player player, boolean enabled, boolean notify) {
        if (enabled) {
            vanished.add(player.getUniqueId());
            player.setMetadata("vanished", new org.bukkit.metadata.FixedMetadataValue(plugin, true));
            if (!settings.afkCommands()) cmiAfk.leaveAfkSilently(player);
            for (Player viewer : plugin.getServer().getOnlinePlayers()) hideFrom(viewer, player);
            showBossBar(player, false);
            ensureNightVision(player);
            refreshPresentationLater(player);
            if (settings.sleepIgnore()) player.setSleepingIgnored(true);
            if (settings.stopPlaytime()) {
                playtimeSnapshots.put(
                    player.getUniqueId(), player.getStatistic(Statistic.PLAY_ONE_MINUTE)
                );
            }
        } else {
            vanished.remove(player.getUniqueId());
            player.removeMetadata("vanished", plugin);
            for (Player viewer : plugin.getServer().getOnlinePlayers()) {
                viewer.showPlayer(plugin, player);
            }
            BossBar bar = bossBars.remove(player.getUniqueId());
            if (bar != null) player.hideBossBar(bar);
            clearNightVision(player);
            player.setSleepingIgnored(false);
            playtimeSnapshots.remove(player.getUniqueId());
        }
        sendState(player, enabled);
        if (notify && settings.fakeJoinLeave()) {
            net.kyori.adventure.text.Component fake = messages.component(
                enabled ? "vanish.fake-quit" : "vanish.fake-join",
                Map.of("player", player.getName())
            );
            for (Player viewer : plugin.getServer().getOnlinePlayers()) {
                if (!viewer.hasPermission("cctsystem.vanish.see")) viewer.sendMessage(fake);
            }
        }
        if (notify) player.sendMessage(messages.component(
            enabled ? "vanish.enabled" : "vanish.disabled"
        ));
    }

    private boolean isCurrentSession(Player player) {
        return player.isOnline() && plugin.getServer().getPlayer(player.getUniqueId()) == player;
    }

    private void refreshPresentationLater(Player player) {
        // Join/respawn/world-change packets can reset the client's bars after the event.
        // Re-send after initialization, guarding against logout or a newer toggle.
        for (long delay : new long[] { 1L, 10L }) {
            plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
                if (!isCurrentSession(player) || !vanished.contains(player.getUniqueId())) return;
                showBossBar(player, true);
                ensureNightVision(player);
            }, delay);
        }
    }

    private void showBossBar(Player player, boolean resend) {
        if (!settings.bossbar()) return;
        BossBar bar = bossBars.computeIfAbsent(player.getUniqueId(), ignored -> BossBar.bossBar(
            messages.component("vanish.bossbar").decoration(TextDecoration.ITALIC, false),
            1.0f, BossBar.Color.WHITE, BossBar.Overlay.PROGRESS
        ));
        if (resend) player.hideBossBar(bar);
        player.showBossBar(bar);
    }

    private void ensureNightVision(Player player) {
        if (!settings.nightVision()) return;
        PotionEffect effect = player.getPotionEffect(PotionEffectType.NIGHT_VISION);
        if (effect == null) {
            if (player.addPotionEffect(new PotionEffect(
                PotionEffectType.NIGHT_VISION, PotionEffect.INFINITE_DURATION,
                0, false, false, false
            ))) player.getPersistentDataContainer().set(nightVisionKey, PersistentDataType.BYTE, (byte) 1);
        } else if (isVanishNightVision(effect)) {
            // Adopt effects left by the old implementation during a server transfer.
            player.getPersistentDataContainer().set(nightVisionKey, PersistentDataType.BYTE, (byte) 1);
        }
    }

    private void clearNightVision(Player player) {
        PotionEffect effect = player.getPotionEffect(PotionEffectType.NIGHT_VISION);
        // Ownership survives a transfer/relogin. Also clean the exact legacy effect,
        // while preserving normal potions/beacons and effects replaced by other plugins.
        if ((settings.nightVision() || player.getPersistentDataContainer().has(nightVisionKey, PersistentDataType.BYTE))
            && isVanishNightVision(effect)) player.removePotionEffect(PotionEffectType.NIGHT_VISION);
        player.getPersistentDataContainer().remove(nightVisionKey);
    }

    private static boolean isVanishNightVision(PotionEffect effect) {
        return effect != null && effect.getDuration() == PotionEffect.INFINITE_DURATION
            && effect.getAmplifier() == 0 && !effect.isAmbient()
            && !effect.hasParticles() && !effect.hasIcon();
    }

    private void hideFrom(Player viewer, Player target) {
        if (viewer.getUniqueId().equals(target.getUniqueId())) return;
        if (settings.hookPlayers() && vanished.contains(viewer.getUniqueId())) {
            viewer.showPlayer(plugin, target);
            return;
        }
        if (!viewer.hasPermission("cctsystem.vanish.see")) viewer.hidePlayer(plugin, target);
    }

    private static Player attackingPlayer(EntityDamageByEntityEvent event) {
        if (event.getDamager() instanceof Player player) return player;
        if (event.getDamager() instanceof Projectile projectile) {
            ProjectileSource shooter = projectile.getShooter();
            if (shooter instanceof Player player) return player;
        }
        return null;
    }

    private void freezePlaytime() {
        if (!settings.stopPlaytime()) return;
        for (Map.Entry<UUID, Integer> entry : playtimeSnapshots.entrySet()) {
            Player player = plugin.getServer().getPlayer(entry.getKey());
            if (player == null || !player.isOnline() || !vanished.contains(entry.getKey())) continue;
            player.setStatistic(Statistic.PLAY_ONE_MINUTE, entry.getValue());
        }
    }

    private void sendState(Player player, boolean enabled) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (DataOutputStream output = new DataOutputStream(bytes)) {
                output.writeUTF("VANISH_STATE");
                output.writeUTF(player.getUniqueId().toString());
                output.writeBoolean(enabled);
                output.writeUTF(serverId);
            }
            player.sendPluginMessage(plugin, PaperNetworkChat.CHANNEL, bytes.toByteArray());
        } catch (IOException exception) {
            logger.warn("Unable to publish vanish state for " + player.getUniqueId(), exception);
        }
    }

    private boolean load(DatabaseAccess database, UUID uuid) {
        try (Connection connection = database.connection();
             PreparedStatement statement = connection.prepareStatement(
                 "SELECT enabled FROM cct_vanish_profiles WHERE player_uuid = ?"
             )) {
            statement.setBytes(1, uuidBytes(uuid));
            try (ResultSet result = statement.executeQuery()) {
                return result.next() && result.getBoolean(1);
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("Unable to load vanish state", exception);
        }
    }

    private void persist(UUID uuid, boolean enabled, String actor) {
        DatabaseAccess database = database();
        if (database == null) throw new IllegalStateException("CCTSystem database is unavailable");
        try (Connection connection = database.connection()) {
            connection.setAutoCommit(false);
            try (PreparedStatement update = connection.prepareStatement("""
                INSERT INTO cct_vanish_profiles(player_uuid, enabled, updated_by)
                VALUES (?, ?, ?)
                ON DUPLICATE KEY UPDATE enabled = VALUES(enabled), updated_by = VALUES(updated_by)
                """);
                 PreparedStatement audit = connection.prepareStatement("""
                INSERT INTO cct_vanish_audit(
                    audit_id, player_uuid, enabled, actor, server_id
                ) VALUES (?, ?, ?, ?, ?)
                """)) {
                update.setBytes(1, uuidBytes(uuid));
                update.setBoolean(2, enabled);
                update.setString(3, actor);
                update.executeUpdate();
                audit.setBytes(1, uuidBytes(UUID.randomUUID()));
                audit.setBytes(2, uuidBytes(uuid));
                audit.setBoolean(3, enabled);
                audit.setString(4, actor);
                audit.setString(5, serverId);
                audit.executeUpdate();
                connection.commit();
            } catch (SQLException failure) {
                connection.rollback();
                throw failure;
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("Unable to persist vanish state", exception);
        }
    }

    private DatabaseAccess database() {
        return providers.find(DatabaseProvider.KEY).orElse(null);
    }

    private void main(Runnable action) {
        platformTasks.callMain(() -> {
            action.run();
            return null;
        });
    }

    private static byte[] uuidBytes(UUID uuid) {
        return ByteBuffer.allocate(16)
            .putLong(uuid.getMostSignificantBits())
            .putLong(uuid.getLeastSignificantBits())
            .array();
    }

    private static Throwable unwrap(Throwable throwable) {
        return throwable instanceof java.util.concurrent.CompletionException
            && throwable.getCause() != null ? throwable.getCause() : throwable;
    }

    private static final class SilentHolder implements InventoryHolder {
        private Inventory inventory;

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }
}
