package cn.cctstudio.cctsystem.platform.paper;

import java.sql.Date;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import static cn.cctstudio.cctsystem.platform.paper.CommunityDb.rows;
import static cn.cctstudio.cctsystem.platform.paper.CommunityDb.update;

/**
 * 生存服每日飞行额度管理：每日北京时间 00:00 自动重置，上线补刷，当天升档自动补齐差额。
 */
final class SurvivalDailyFlight implements Listener {
    static final ZoneId DEFAULT_ZONE = ZoneId.of("Asia/Shanghai");
    static final int DEFAULT_VIPP_QUOTA = 1000;
    static final int DEFAULT_MVP_QUOTA = 5000;

    static final String PERM_UNLIMITED = "cct.flight.unlimited";
    static final String PERM_LIMITED = "cct.flight.limited";
    static final String PERM_VIPP = "cct.flight.vipp";
    static final String PERM_MVP = "cct.flight.mvp";
    static final String PERM_CMI_FLY = "cmi.command.fly";

    enum Action { NONE, RESET, UPGRADE }

    record Decision(Action action, int delta, int targetQuota) {
        static final Decision NONE = new Decision(Action.NONE, 0, 0);
    }

    private record GrantedState(LocalDate date, int quota) {}

    private final CommunityMenus menus;
    private final Map<UUID, GrantedState> cache = new HashMap<>();
    private final Set<UUID> inFlight = new HashSet<>();
    private LocalDate lastObservedDate;
    private long lastErrorLog;

    SurvivalDailyFlight(CommunityMenus menus) {
        this.menus = menus;
        this.lastObservedDate = today();
        Bukkit.getPluginManager().registerEvents(this, menus.plugin);
        Bukkit.getScheduler().runTaskTimer(menus.plugin, this::tick, 100L, 100L);
    }

    static Decision decide(LocalDate today, int targetQuota, LocalDate lastResetDate, int lastGrantedQuota) {
        if (targetQuota <= 0) return Decision.NONE;
        if (lastResetDate == null || lastResetDate.isBefore(today)) {
            return new Decision(Action.RESET, targetQuota, targetQuota);
        }
        if (lastResetDate.equals(today) && targetQuota > lastGrantedQuota) {
            return new Decision(Action.UPGRADE, targetQuota - lastGrantedQuota, targetQuota);
        }
        return Decision.NONE;
    }

    static int resolveQuota(boolean unlimited, boolean mvp, boolean vipp, int vippQuota, int mvpQuota) {
        if (unlimited) return 0;
        if (mvp && mvpQuota > 0) return mvpQuota;
        if (vipp && vippQuota > 0) return vippQuota;
        return 0;
    }

    static ZoneId parseZone(String zoneId) {
        if (zoneId == null || zoneId.isBlank()) return DEFAULT_ZONE;
        try {
            return ZoneId.of(zoneId.trim());
        } catch (Exception ignored) {
            return DEFAULT_ZONE;
        }
    }

    private boolean isEnabled() {
        return menus.config.getBoolean("survival-flight.enabled", true);
    }

    private ZoneId zone() {
        return parseZone(menus.config.getString("survival-flight.timezone", DEFAULT_ZONE.getId()));
    }

    private LocalDate today() {
        return LocalDate.now(zone());
    }

    private int vippQuota() {
        int value = menus.config.getInt("survival-flight.quotas.vipp", DEFAULT_VIPP_QUOTA);
        return value > 0 ? value : DEFAULT_VIPP_QUOTA;
    }

    private int mvpQuota() {
        int value = menus.config.getInt("survival-flight.quotas.mvp", DEFAULT_MVP_QUOTA);
        return value > 0 ? value : DEFAULT_MVP_QUOTA;
    }

    private boolean cmiAvailable() {
        var cmi = Bukkit.getPluginManager().getPlugin("CMI");
        return cmi != null && cmi.isEnabled();
    }

    private boolean isUnlimited(Player player) {
        return player.hasPermission(PERM_UNLIMITED) || player.hasPermission(PERM_CMI_FLY);
    }

    private int targetQuota(Player player) {
        return resolveQuota(
            isUnlimited(player),
            player.hasPermission(PERM_MVP),
            player.hasPermission(PERM_VIPP),
            vippQuota(),
            mvpQuota()
        );
    }

    private boolean shouldDisableFlight(Player player) {
        if (player.getGameMode() != GameMode.SURVIVAL && player.getGameMode() != GameMode.ADVENTURE) return false;
        return !isUnlimited(player)
            && !player.hasPermission(PERM_LIMITED)
            && !player.hasPermission(PERM_VIPP)
            && !player.hasPermission(PERM_MVP);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        if (!isEnabled()) return;
        UUID uid = event.getPlayer().getUniqueId();
        Bukkit.getScheduler().runTaskLater(menus.plugin, () -> {
            Player player = Bukkit.getPlayer(uid);
            if (player == null || !player.isOnline()) return;
            checkPlayer(player, true);
        }, 20L);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID uid = event.getPlayer().getUniqueId();
        cache.remove(uid);
        inFlight.remove(uid);
    }

    private void tick() {
        if (!isEnabled() || !cmiAvailable()) return;
        LocalDate now = today();
        if (!now.equals(lastObservedDate)) {
            lastObservedDate = now;
            cache.clear();
            for (Player player : Bukkit.getOnlinePlayers()) {
                checkPlayer(player, false);
            }
            return;
        }
        for (Player player : Bukkit.getOnlinePlayers()) {
            int quota = targetQuota(player);
            if (quota <= 0) continue;
            GrantedState state = cache.get(player.getUniqueId());
            if (state != null && now.equals(state.date()) && state.quota() >= quota) continue;
            checkPlayer(player, false);
        }
    }

    private void checkPlayer(Player player, boolean onJoin) {
        if (!isEnabled() || !cmiAvailable() || !player.isOnline()) return;
        if (onJoin && shouldDisableFlight(player)) {
            var console = Bukkit.getConsoleSender();
            Bukkit.dispatchCommand(console, "cmi flyc " + player.getName() + " false -s");
            Bukkit.dispatchCommand(console, "cmi fly " + player.getName() + " false -s");
            return;
        }
        int quota = targetQuota(player);
        if (quota <= 0) return;

        LocalDate today = today();
        UUID uid = player.getUniqueId();
        GrantedState cached = cache.get(uid);
        if (cached != null && today.equals(cached.date()) && cached.quota() >= quota) return;
        if (!inFlight.add(uid)) return;

        String playerName = player.getName();
        menus.db.tx(c -> {
            var existing = rows(c, "SELECT reset_date, granted_quota FROM cct_survival_flight_quota WHERE uid=? FOR UPDATE", uid);
            LocalDate lastDate = null;
            int lastQuota = 0;
            if (!existing.isEmpty()) {
                lastDate = LocalDate.parse(existing.getFirst()[0]);
                lastQuota = Integer.parseInt(existing.getFirst()[1]);
            }
            Decision decision = decide(today, quota, lastDate, lastQuota);
            if (decision.action() != Action.NONE) {
                if (existing.isEmpty()) {
                    update(c, "INSERT INTO cct_survival_flight_quota(uid, reset_date, granted_quota) VALUES(?, ?, ?)",
                        uid, Date.valueOf(today), decision.targetQuota());
                } else {
                    update(c, "UPDATE cct_survival_flight_quota SET reset_date=?, granted_quota=? WHERE uid=?",
                        Date.valueOf(today), decision.targetQuota(), uid);
                }
            }
            return new Object[]{decision, lastDate, lastQuota};
        }).whenComplete((result, error) -> {
            if (!menus.plugin.isEnabled()) return;
            Bukkit.getScheduler().runTask(menus.plugin, () -> {
                inFlight.remove(uid);
                if (error != null) {
                    long nowMs = System.currentTimeMillis();
                    if (nowMs - lastErrorLog >= 60_000L) {
                        lastErrorLog = nowMs;
                        menus.plugin.getLogger().log(java.util.logging.Level.WARNING, "Daily flight quota sync failed", error);
                    }
                    return;
                }
                Decision decision = (Decision) result[0];
                LocalDate lastDate = (LocalDate) result[1];
                int lastQuota = (int) result[2];
                Player online = Bukkit.getPlayer(uid);
                if (decision.action() == Action.NONE) {
                    if (online != null && online.isOnline() && lastDate != null && !lastDate.isBefore(today)) {
                        cache.put(uid, new GrantedState(lastDate, lastQuota));
                    }
                    return;
                }
                if (online != null && online.isOnline()) {
                    cache.put(uid, new GrantedState(today, decision.targetQuota()));
                }
                if (!cmiAvailable()) return;
                var console = Bukkit.getConsoleSender();
                String targetName = online != null ? online.getName() : playerName;
                if (decision.action() == Action.RESET) {
                    Bukkit.dispatchCommand(console, "cmi flightcharge set " + targetName + " " + decision.targetQuota() + " -s");
                    if (online != null && online.isOnline()) {
                        online.sendMessage(CommunityMenus.text("&a今日 &e" + decision.targetQuota() + " &a点飞行额度已重置！"));
                    }
                } else if (decision.action() == Action.UPGRADE) {
                    Bukkit.dispatchCommand(console, "cmi flightcharge add " + targetName + " " + decision.delta() + " -s");
                    if (online != null && online.isOnline()) {
                        online.sendMessage(CommunityMenus.text("&a检测到会员升级，今日已补充 &e" + decision.delta() + " &a点飞行额度（每日上限 &e" + decision.targetQuota() + " &a点）！"));
                    }
                }
            });
        });
    }
}
