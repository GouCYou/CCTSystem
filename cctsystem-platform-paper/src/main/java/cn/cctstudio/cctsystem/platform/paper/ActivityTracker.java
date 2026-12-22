package cn.cctstudio.cctsystem.platform.paper;

import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;

/**
 * 全服有效在线采样器（10 秒采样、60 秒结转、转服保留余数）。
 * <p>仅在 survival / creative / parkour / duel(duels) 节点启用；
 * 排除 login / lobby、旁观、隐身、AFK、传送、被动水流、挂机矿车、纯转头与规律往返。
 */
final class ActivityTracker implements Listener {
    static final Set<String> ELIGIBLE_NODES = Set.of("survival", "creative", "parkour", "duel", "duels");
    private static final LocalDate SESSION_ANCHOR = LocalDate.of(2026, 1, 1);

    private final CommunityMenus menus;
    private final EventSpool spool;
    private final String node;
    private final Map<UUID, Session> sessions = new ConcurrentHashMap<>();

    static final class Session {
        long lastActionMs;
        long lastTeleportMs;
        long lastCreativeEditMs;
        long lastParkourProgressMs;
        int accumulatedSeconds;
        boolean pausedForAnomaly;
        final Deque<BlockSample> samples = new ArrayDeque<>();
    }

    record BlockSample(long timeMs, String world, int x, int y, int z, boolean moved) {}

    ActivityTracker(CommunityMenus menus, EventSpool spool) {
        this.menus = menus;
        this.spool = spool;
        this.node = menus.db.runtime.config().serverId().toLowerCase(java.util.Locale.ROOT);
        if (!ELIGIBLE_NODES.contains(node)) return;
        Bukkit.getPluginManager().registerEvents(this, menus.plugin);
        long periodTicks = Math.max(5, spool.config.sampleSeconds) * 20L;
        Bukkit.getScheduler().runTaskTimer(menus.plugin, this::sampleAll, periodTicks, periodTicks);
    }

    static boolean isEligibleNode(String serverId) {
        return serverId != null && ELIGIBLE_NODES.contains(serverId.toLowerCase(java.util.Locale.ROOT));
    }

    void markParkourProgress(UUID uid) {
        Session s = sessions.get(uid);
        if (s != null) {
            long now = System.currentTimeMillis();
            s.lastParkourProgressMs = now;
            s.lastActionMs = now;
        }
    }

    void markCreativeEdit(UUID uid) {
        Session s = sessions.get(uid);
        if (s != null) {
            long now = System.currentTimeMillis();
            s.lastCreativeEditMs = now;
            s.lastActionMs = now;
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        UUID uid = event.getPlayer().getUniqueId();
        Session s = sessions.computeIfAbsent(uid, ignored -> new Session());
        menus.db.tx(c -> ProgressionEngine.readPeriodValue(c, uid.toString(), "SESSION", SESSION_ANCHOR, "online_rem_sec"))
            .thenAccept(rem -> {
                if (rem > 0 && rem < 60) s.accumulatedSeconds = (int) Math.min(59, s.accumulatedSeconds + rem);
            });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        UUID uid = event.getPlayer().getUniqueId();
        Session s = sessions.remove(uid);
        if (s != null) {
            int rem = Math.clamp(s.accumulatedSeconds, 0, 59);
            menus.db.tx(c -> {
                ProgressionEngine.setPeriod(c, uid.toString(), "SESSION", SESSION_ANCHOR, "online_rem_sec", rem, 60, false);
                return true;
            });
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        Session s = sessions.get(event.getPlayer().getUniqueId());
        if (s != null) s.lastTeleportMs = System.currentTimeMillis();
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInteract(PlayerInteractEvent event) {
        if (event.getAction().name().contains("PHYSICAL")) return;
        touchAction(event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        UUID uid = event.getPlayer().getUniqueId();
        touchAction(uid);
        if (node.equals("creative")) markCreativeEdit(uid);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) {
        UUID uid = event.getPlayer().getUniqueId();
        touchAction(uid);
        if (node.equals("creative")) markCreativeEdit(uid);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onCombat(EntityDamageByEntityEvent event) {
        if (event.getDamager() instanceof Player p) touchAction(p.getUniqueId());
    }

    private void touchAction(UUID uid) {
        Session s = sessions.get(uid);
        if (s != null) s.lastActionMs = System.currentTimeMillis();
    }

    private void sampleAll() {
        ProgressionConfig cfg = spool.config;
        if (!cfg.onlineSourceEnabled) return;
        long nowMs = System.currentTimeMillis();
        int step = cfg.sampleSeconds;
        for (Player p : Bukkit.getOnlinePlayers()) {
            UUID uid = p.getUniqueId();
            Session s = sessions.computeIfAbsent(uid, ignored -> new Session());
            if (!isBasicEligible(p, s, nowMs, cfg)) continue;

            Location loc = p.getLocation();
            String world = loc.getWorld() == null ? "" : loc.getWorld().getName();
            int bx = loc.getBlockX(), by = loc.getBlockY(), bz = loc.getBlockZ();
            BlockSample prev = s.samples.peekLast();
            boolean teleportedRecently = (nowMs - s.lastTeleportMs) <= step * 1000L;
            boolean moved = !teleportedRecently && prev != null
                && prev.world().equals(world)
                && (prev.x() != bx || prev.y() != by || prev.z() != bz);

            s.samples.addLast(new BlockSample(nowMs, world, bx, by, bz, moved));
            while (!s.samples.isEmpty() && nowMs - s.samples.peekFirst().timeMs() > cfg.movementWindowSeconds * 1000L) {
                s.samples.removeFirst();
            }

            if (!isActiveSample(s, nowMs, cfg)) continue;
            s.accumulatedSeconds += step;
            while (s.accumulatedSeconds >= 60) {
                s.accumulatedSeconds -= 60;
                Instant occurred = Instant.ofEpochMilli(nowMs);
                long utcMinute = occurred.getEpochSecond() / 60L;
                String payload = "{\"node\":\"" + node + "\"}";
                spool.submit(ProgressionEngine.ActivityEvent.of(
                    ProgressionEngine.SOURCE_ONLINE_MINUTE,
                    "utc-min:" + utcMinute,
                    uid,
                    occurred,
                    payload
                ));
            }
        }
    }

    private boolean isBasicEligible(Player p, Session s, long nowMs, ProgressionConfig cfg) {
        if (!p.isOnline() || p.isDead()) return false;
        if (p.getGameMode() == GameMode.SPECTATOR) return false;
        if (menus.network != null && menus.network.vanish.isVanished(p.getUniqueId())) return false;

        // 排除挂机矿车/普通载具；跑酷授权骑乘结合路线进度放行
        if (p.isInsideVehicle()) {
            boolean parkourAuthorized = node.equals("parkour") && (nowMs - s.lastParkourProgressMs) <= 90_000L;
            if (!parkourAuthorized) return false;
        }
        // 排除被动水流漂流（水中且无有效主动操作）
        Material feet = p.getLocation().getBlock().getType();
        if (feet == Material.WATER && (nowMs - s.lastActionMs) > 20_000L) return false;

        // 创造飞行需结合编辑活动，跑酷飞行需结合路线进度
        if (p.isFlying()) {
            if (node.equals("creative") && (nowMs - s.lastCreativeEditMs) > 120_000L) return false;
            if (node.equals("parkour") && (nowMs - s.lastParkourProgressMs) > 90_000L) return false;
        }
        return true;
    }

    static boolean isActiveSample(Session s, long nowMs, ProgressionConfig cfg) {
        // 规则 1：过去 90 秒有有效操作
        if (nowMs - s.lastActionMs <= cfg.activeActionWindowSeconds * 1000L) {
            return true;
        }
        // 规则 2：最近 60 秒至少 3 个采样有自主位移且覆盖至少 3 个不同方块（同时排除两点往返振荡）
        int movedSamples = 0;
        Set<String> distinctBlocks = new HashSet<>();
        for (BlockSample sample : s.samples) {
            if (sample.moved()) movedSamples++;
            distinctBlocks.add(sample.world() + ":" + sample.x() + ":" + sample.y() + ":" + sample.z());
        }
        if (movedSamples >= cfg.minMovementSamples && distinctBlocks.size() >= cfg.minDistinctBlocks) {
            // 额外检查是否仅在极小周期内规律往返（6 个采样仅有 2 个位置已被 distinctBlocks >= 3 过滤）
            return true;
        }
        return false;
    }
}
