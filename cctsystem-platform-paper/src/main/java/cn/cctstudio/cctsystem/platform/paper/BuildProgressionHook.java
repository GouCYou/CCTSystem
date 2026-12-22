package cn.cctstudio.cctsystem.platform.paper;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;

/**
 * 创造服与生存服建造留存校验钩子：
 * <ul>
 *   <li>按（世界、坐标、日期）去重，记录首次修改前的初态材质；</li>
 *   <li>10 分钟后对比当前材质，若已撤回还原为初态则不计入；</li>
 *   <li>区块未加载时延后校验，绝不强制加载区块。</li>
 * </ul>
 */
final class BuildProgressionHook implements Listener {
    private final CommunityMenus menus;
    private final EventSpool spool;
    private final String node;
    private final Map<UUID, Map<CoordKey, PendingChange>> pending = new ConcurrentHashMap<>();
    private final Map<UUID, Set<Long>> editMinutes = new ConcurrentHashMap<>();
    private final Set<String> dailyDedup = ConcurrentHashMap.newKeySet();
    private volatile LocalDate dedupDay = ProgressionFormula.beijingDay(Instant.now());

    record CoordKey(String world, int x, int y, int z) {}
    record PendingChange(Material initialType, long createdMs, int deferCount) {}

    BuildProgressionHook(CommunityMenus menus, EventSpool spool, String node) {
        this.menus = menus;
        this.spool = spool;
        this.node = node;
        Bukkit.getPluginManager().registerEvents(this, menus.plugin);
        Bukkit.getScheduler().runTaskTimer(menus.plugin, this::verifyPending, 600L, 600L);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) {
        Player p = event.getPlayer();
        if (!eligiblePlayer(p)) return;
        record(p.getUniqueId(), event.getBlockPlaced(), event.getBlockReplacedState().getType());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        Player p = event.getPlayer();
        if (!eligiblePlayer(p)) return;
        record(p.getUniqueId(), event.getBlock(), event.getBlock().getType());
    }

    private boolean eligiblePlayer(Player p) {
        if (node.equals("creative")) return p.getGameMode() == GameMode.CREATIVE;
        return node.equals("survival") && p.getGameMode() == GameMode.SURVIVAL;
    }

    private void record(UUID uid, Block block, Material initialType) {
        LocalDate today = ProgressionFormula.beijingDay(Instant.now());
        if (!today.equals(dedupDay)) {
            dailyDedup.clear();
            dedupDay = today;
        }
        String dayKey = today + "|" + uid + "|" + block.getWorld().getName() + ":" + block.getX() + ":" + block.getY() + ":" + block.getZ();
        if (!dailyDedup.add(dayKey)) return;

        CoordKey key = new CoordKey(block.getWorld().getName(), block.getX(), block.getY(), block.getZ());
        long nowMs = System.currentTimeMillis();
        pending.computeIfAbsent(uid, ignored -> new ConcurrentHashMap<>())
            .putIfAbsent(key, new PendingChange(initialType, nowMs, 0));
        editMinutes.computeIfAbsent(uid, ignored -> ConcurrentHashMap.newKeySet()).add(nowMs / 60_000L);
    }

    private void verifyPending() {
        ProgressionConfig cfg = spool.config;
        long delayMs = cfg.buildRetentionDelayMinutes * 60_000L;
        long nowMs = System.currentTimeMillis();

        for (var playerEntry : pending.entrySet()) {
            UUID uid = playerEntry.getKey();
            Map<CoordKey, PendingChange> changes = playerEntry.getValue();
            if (changes.isEmpty()) continue;

            int retained = 0;
            List<CoordKey> settled = new ArrayList<>();
            Map<CoordKey, PendingChange> deferred = new HashMap<>();

            for (var e : changes.entrySet()) {
                CoordKey k = e.getKey();
                PendingChange change = e.getValue();
                if (nowMs - change.createdMs() < delayMs) continue;
                World w = Bukkit.getWorld(k.world());
                if (w == null) {
                    settled.add(k);
                    continue;
                }
                int cx = k.x() >> 4, cz = k.z() >> 4;
                if (!w.isChunkLoaded(cx, cz)) {
                    // 区块未加载则延后，不强制加载；延后超过 12 轮（6 小时）放弃
                    if (change.deferCount() >= 12) settled.add(k);
                    else deferred.put(k, new PendingChange(change.initialType(), change.createdMs(), change.deferCount() + 1));
                    continue;
                }
                Material current = w.getBlockAt(k.x(), k.y(), k.z()).getType();
                if (current != change.initialType()) {
                    retained++;
                }
                settled.add(k);
            }

            for (CoordKey k : settled) changes.remove(k);
            changes.putAll(deferred);

            if (retained > 0) {
                Set<Long> mins = editMinutes.getOrDefault(uid, Set.of());
                int distinctMins = mins.size();
                int editSpan = distinctMins >= 2 ? cfg.buildEditSessionMinutes : distinctMins;
                if (distinctMins >= cfg.buildEditMinDistinctMinutes) {
                    editMinutes.remove(uid);
                }
                String payload = "{\"coords\":" + retained
                    + ",\"editMinutes\":" + editSpan
                    + ",\"distinctMinutes\":" + distinctMins
                    + ",\"node\":\"" + node + "\"}";
                spool.submit(ProgressionEngine.ActivityEvent.of(
                    ProgressionEngine.SOURCE_BUILD_RETAINED,
                    "build:" + node + ":" + UUID.randomUUID(),
                    uid,
                    Instant.ofEpochMilli(nowMs),
                    payload
                ));
            }
        }
    }
}
