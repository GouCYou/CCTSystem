package cn.cctstudio.cctsystem.platform.paper;

import java.lang.reflect.Method;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.plugin.Plugin;

/**
 * 决斗服（Duels / StrikePractice）专用采集钩子：
 * <ul>
 *   <li>排除 BotDuelEndEvent 与机器人；</li>
 *   <li>校验每场至少 45 秒且双方有有效交互（包含击退赛有效命中）；</li>
 *   <li>双方均计，不奖输赢；标记是否公开匹配供公会「竞技切磋」项目使用。</li>
 * </ul>
 */
final class DuelProgressionHook implements Listener {
    private final CommunityMenus menus;
    private final EventSpool spool;
    private final Map<String, ActiveMatch> matches = new ConcurrentHashMap<>();

    static final class ActiveMatch {
        final UUID p1, p2;
        final long startMs;
        final boolean publicQueue;
        final Set<UUID> interacted = ConcurrentHashMap.newKeySet();

        ActiveMatch(UUID p1, UUID p2, long startMs, boolean publicQueue) {
            this.p1 = p1;
            this.p2 = p2;
            this.startMs = startMs;
            this.publicQueue = publicQueue;
        }
    }

    DuelProgressionHook(CommunityMenus menus, EventSpool spool) {
        this.menus = menus;
        this.spool = spool;
        Bukkit.getPluginManager().registerEvents(this, menus.plugin);
        hookStrikePractice();
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onHit(EntityDamageByEntityEvent event) {
        if (event.getDamager() instanceof Player attacker && event.getEntity() instanceof Player victim) {
            String key = pairKey(attacker.getUniqueId(), victim.getUniqueId());
            ActiveMatch match = matches.get(key);
            if (match != null) {
                match.interacted.add(attacker.getUniqueId());
            }
        }
    }

    private void hookStrikePractice() {
        Plugin sp = Bukkit.getPluginManager().getPlugin("StrikePractice");
        if (sp == null || !sp.isEnabled()) return;
        ClassLoader loader = sp.getClass().getClassLoader();
        registerEvent(loader, "ga.strikepractice.events.DuelStartEvent", this::handleStart);
        registerEvent(loader, "ga.strikepractice.events.DuelEndEvent", this::handleEnd);
    }

    @SuppressWarnings("unchecked")
    private void registerEvent(ClassLoader loader, String className, java.util.function.Consumer<Event> handler) {
        try {
            Class<?> raw = loader.loadClass(className);
            if (!Event.class.isAssignableFrom(raw)) return;
            Class<? extends Event> eventClass = (Class<? extends Event>) raw;
            Bukkit.getPluginManager().registerEvent(
                eventClass, this, EventPriority.MONITOR,
                (listener, event) -> {
                    if (eventClass.isInstance(event)) {
                        try { handler.accept(event); }
                        catch (Throwable t) { menus.plugin.getLogger().log(Level.WARNING, "StrikePractice hook error", t); }
                    }
                },
                menus.plugin, true
            );
        } catch (ClassNotFoundException ignored) {
        } catch (Throwable ex) {
            menus.plugin.getLogger().log(Level.WARNING, "Unable to bind StrikePractice event " + className, ex);
        }
    }

    private void handleStart(Event event) {
        if (event.getClass().getSimpleName().contains("Bot")) return;
        Player p1 = playerOf(invokeNoArg(event, "getPlayer1"));
        Player p2 = playerOf(invokeNoArg(event, "getPlayer2"));
        if (p1 == null || p2 == null || p1.getUniqueId().equals(p2.getUniqueId())) return;
        Object fight = invokeNoArg(event, "getFight");
        Object isQueue = invokeNoArg(fight, "isQueue");
        boolean publicQueue = isQueue == null || Boolean.TRUE.equals(isQueue);
        matches.put(pairKey(p1.getUniqueId(), p2.getUniqueId()),
            new ActiveMatch(p1.getUniqueId(), p2.getUniqueId(), System.currentTimeMillis(), publicQueue));
    }

    private void handleEnd(Event event) {
        ProgressionConfig cfg = spool.config;
        if (!cfg.duelsSourceEnabled) return;
        if (event.getClass().getSimpleName().contains("Bot")) return;
        Player winner = playerOf(invokeNoArg(event, "getWinner"));
        Player loser = playerOf(invokeNoArg(event, "getLoser"));
        if (winner == null || loser == null || winner.getUniqueId().equals(loser.getUniqueId())) return;
        if (winner.hasMetadata("NPC") || loser.hasMetadata("NPC")) return;

        String key = pairKey(winner.getUniqueId(), loser.getUniqueId());
        ActiveMatch match = matches.remove(key);
        if (match == null) return;
        long nowMs = System.currentTimeMillis();
        long durationSec = (nowMs - match.startMs) / 1000L;
        if (durationSec < cfg.duelMinDurationSeconds) return;
        if (!match.interacted.contains(winner.getUniqueId()) || !match.interacted.contains(loser.getUniqueId())) return;

        String matchId = UUID.randomUUID().toString();
        Instant now = Instant.ofEpochMilli(nowMs);
        emit(winner.getUniqueId(), loser.getUniqueId(), matchId, durationSec, match.publicQueue, now);
        emit(loser.getUniqueId(), winner.getUniqueId(), matchId, durationSec, match.publicQueue, now);
    }

    private void emit(UUID uid, UUID opponent, String matchId, long durationSec, boolean publicQueue, Instant now) {
        String payload = "{\"opponentUid\":\"" + opponent + "\",\"durationSec\":" + durationSec + ",\"publicQueue\":" + publicQueue + "}";
        spool.submit(ProgressionEngine.ActivityEvent.of(
            ProgressionEngine.SOURCE_DUEL_MATCH,
            "duel:" + matchId,
            uid,
            now,
            payload
        ));
    }

    private static String pairKey(UUID a, UUID b) {
        return a.compareTo(b) < 0 ? a + ":" + b : b + ":" + a;
    }

    private static Player playerOf(Object o) { return o instanceof Player p ? p : null; }

    private static Object invokeNoArg(Object target, String method) {
        if (target == null) return null;
        try {
            Method m = target.getClass().getMethod(method);
            return m.invoke(target);
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }
}
