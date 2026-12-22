package cn.cctstudio.cctsystem.platform.paper;

import java.lang.reflect.Method;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.data.Ageable;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.player.PlayerFishEvent;
import org.bukkit.plugin.Plugin;

/**
 * 生存服（Survival2）专用采集钩子：
 * <ul>
 *   <li>软依赖反射挂接 EliteMobs 10.9.15：EliteMobDeathEvent / QuestCompleteEvent / DungeonCompleteEvent</li>
 *   <li>真实钓获监听（PlayerFishEvent）</li>
 *   <li>自然矿石（需开关开启）与成熟作物采集（排除玩家放置矿）</li>
 * </ul>
 */
final class SurvivalProgressionHook implements Listener {
    private static final Set<Material> ORES = Set.of(
        Material.COAL_ORE, Material.DEEPSLATE_COAL_ORE,
        Material.IRON_ORE, Material.DEEPSLATE_IRON_ORE,
        Material.COPPER_ORE, Material.DEEPSLATE_COPPER_ORE,
        Material.GOLD_ORE, Material.DEEPSLATE_GOLD_ORE,
        Material.REDSTONE_ORE, Material.DEEPSLATE_REDSTONE_ORE,
        Material.LAPIS_ORE, Material.DEEPSLATE_LAPIS_ORE,
        Material.DIAMOND_ORE, Material.DEEPSLATE_DIAMOND_ORE,
        Material.EMERALD_ORE, Material.DEEPSLATE_EMERALD_ORE,
        Material.NETHER_GOLD_ORE, Material.NETHER_QUARTZ_ORE, Material.ANCIENT_DEBRIS
    );

    private final CommunityMenus menus;
    private final EventSpool spool;
    private final Map<UUID, Long> lastCombatMs = new ConcurrentHashMap<>();
    private final Set<String> playerPlacedOres = ConcurrentHashMap.newKeySet();
    private final Map<UUID, DungeonTracker> activeDungeons = new ConcurrentHashMap<>();

    static final class DungeonTracker {
        final String template;
        final long startMs;
        final Set<UUID> startingParticipants;
        final Map<UUID, Long> joinedMs = new ConcurrentHashMap<>();
        final Map<UUID, Long> totalPresentMs = new ConcurrentHashMap<>();
        final Map<UUID, Integer> actionCounts = new ConcurrentHashMap<>();

        DungeonTracker(String template, long startMs, Set<UUID> starting) {
            this.template = template;
            this.startMs = startMs;
            this.startingParticipants = Set.copyOf(starting);
            for (UUID u : starting) joinedMs.put(u, startMs);
        }
    }

    SurvivalProgressionHook(CommunityMenus menus, EventSpool spool) {
        this.menus = menus;
        this.spool = spool;
        Bukkit.getPluginManager().registerEvents(this, menus.plugin);
        hookEliteMobs();
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onCombat(EntityDamageByEntityEvent event) {
        if (event.getDamager() instanceof Player p) {
            long now = System.currentTimeMillis();
            lastCombatMs.put(p.getUniqueId(), now);
            for (DungeonTracker dt : activeDungeons.values()) {
                if (dt.startingParticipants.contains(p.getUniqueId())) {
                    dt.actionCounts.merge(p.getUniqueId(), 1, Integer::sum);
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onFish(PlayerFishEvent event) {
        ProgressionConfig cfg = spool.config;
        if (!cfg.survivalSourceEnabled || !cfg.fishingEnabled) return;
        if (event.getState() != PlayerFishEvent.State.CAUGHT_FISH) return;
        Player p = event.getPlayer();
        if (p.getGameMode() != GameMode.SURVIVAL) return;
        spool.submit(ProgressionEngine.ActivityEvent.of(
            ProgressionEngine.SOURCE_SURVIVAL_FISH,
            "fish:" + UUID.randomUUID(),
            p.getUniqueId(),
            Instant.now(),
            "{}"
        ));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlaceOre(BlockPlaceEvent event) {
        if (ORES.contains(event.getBlockPlaced().getType())) {
            playerPlacedOres.add(blockKey(event.getBlockPlaced()));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreakGather(BlockBreakEvent event) {
        ProgressionConfig cfg = spool.config;
        if (!cfg.survivalSourceEnabled) return;
        Player p = event.getPlayer();
        if (p.getGameMode() != GameMode.SURVIVAL) return;
        Block b = event.getBlock();
        Material type = b.getType();
        if (ORES.contains(type)) {
            if (playerPlacedOres.remove(blockKey(b))) return;
            if (!cfg.oreBranchEnabled) return;
            spool.submit(ProgressionEngine.ActivityEvent.of(
                ProgressionEngine.SOURCE_SURVIVAL_GATHER,
                "ore:" + blockKey(b) + ":" + System.currentTimeMillis(),
                p.getUniqueId(),
                Instant.now(),
                "{\"kind\":\"ore\",\"count\":1}"
            ));
            return;
        }
        if (cfg.cropBranchEnabled && b.getBlockData() instanceof Ageable ageable) {
            if (ageable.getMaximumAge() > 0 && ageable.getAge() >= ageable.getMaximumAge()) {
                spool.submit(ProgressionEngine.ActivityEvent.of(
                    ProgressionEngine.SOURCE_SURVIVAL_GATHER,
                    "crop:" + blockKey(b) + ":" + System.currentTimeMillis(),
                    p.getUniqueId(),
                    Instant.now(),
                    "{\"kind\":\"crop\",\"count\":1}"
                ));
            }
        }
    }

    private void hookEliteMobs() {
        Plugin em = Bukkit.getPluginManager().getPlugin("EliteMobs");
        if (em == null || !em.isEnabled()) return;
        ClassLoader loader = em.getClass().getClassLoader();
        registerReflectiveEvent(loader, "com.magmaguy.elitemobs.api.EliteMobDeathEvent", this::handleEliteDeath);
        registerReflectiveEvent(loader, "com.magmaguy.elitemobs.api.QuestCompleteEvent", this::handleQuestComplete);
        registerReflectiveEvent(loader, "com.magmaguy.elitemobs.api.DungeonStartEvent", this::handleDungeonStart);
        registerReflectiveEvent(loader, "com.magmaguy.elitemobs.api.DungeonCompleteEvent", this::handleDungeonComplete);
    }

    @SuppressWarnings("unchecked")
    private void registerReflectiveEvent(ClassLoader loader, String className, java.util.function.Consumer<Event> handler) {
        try {
            Class<?> raw = loader.loadClass(className);
            if (!Event.class.isAssignableFrom(raw)) return;
            Class<? extends Event> eventClass = (Class<? extends Event>) raw;
            Bukkit.getPluginManager().registerEvent(
                eventClass, this, EventPriority.MONITOR,
                (listener, event) -> {
                    if (eventClass.isInstance(event)) {
                        try { handler.accept(event); }
                        catch (Throwable t) { menus.plugin.getLogger().log(Level.WARNING, "EliteMobs hook error: " + className, t); }
                    }
                },
                menus.plugin, true
            );
        } catch (ClassNotFoundException ignored) {
            // 可选事件在当前版本不存在时静默跳过
        } catch (Throwable ex) {
            menus.plugin.getLogger().log(Level.WARNING, "Unable to bind EliteMobs event " + className, ex);
        }
    }

    private void handleEliteDeath(Event event) {
        ProgressionConfig cfg = spool.config;
        if (!cfg.survivalSourceEnabled || !cfg.eliteKillsEnabled) return;
        Object elite = invokeNoArg(event, "getEliteEntity");
        if (elite == null) return;
        if (boolOf(invokeNoArg(elite, "isTriggeredAntiExploit"))) return;
        if (boolOf(invokeNoArg(elite, "isReinforcementOrMount"))) return;
        if (boolOf(invokeNoArg(elite, "isNPC"))) return;
        int level = intOf(invokeNoArg(elite, "getLevel"));
        if (level <= 0) return;
        Object reason = invokeNoArg(elite, "getSpawnReason");
        if (reason != null && Set.of("SPAWNER", "SPAWNER_EGG", "CUSTOM_TEST").contains(reason.toString().toUpperCase())) {
            return;
        }

        Object living = invokeNoArg(elite, "getLivingEntity");
        if (!(living instanceof Entity entity)) return;
        Location deathLoc = entity.getLocation();
        UUID entityUuid = entity.getUniqueId();

        Object rawDamagers = invokeNoArg(elite, "getDamagers");
        if (!(rawDamagers instanceof Map<?, ?> damagers) || damagers.isEmpty()) return;

        Map<Player, Double> positive = new HashMap<>();
        double totalDamage = 0.0;
        for (var entry : damagers.entrySet()) {
            if (entry.getKey() instanceof Player p && entry.getValue() instanceof Number n) {
                double dmg = n.doubleValue();
                if (dmg > 0) {
                    positive.put(p, dmg);
                    totalDamage += dmg;
                }
            }
        }
        if (totalDamage <= 0.0) return;

        long nowMs = System.currentTimeMillis();
        List<Player> qualified = new ArrayList<>();
        for (var entry : positive.entrySet()) {
            Player p = entry.getKey();
            if (!p.isOnline() || p.getGameMode() == GameMode.SPECTATOR) continue;
            if (entry.getValue() / totalDamage < cfg.eliteMinDamageShare) continue;
            if (p.getWorld() != deathLoc.getWorld()) continue;
            if (p.getLocation().distanceSquared(deathLoc) > cfg.eliteMaxDistance * cfg.eliteMaxDistance) continue;
            long last = lastCombatMs.getOrDefault(p.getUniqueId(), 0L);
            if (nowMs - last > cfg.eliteRecentCombatSeconds * 1000L) continue;
            qualified.add(p);
        }
        if (qualified.isEmpty()) return;

        boolean coop = qualified.size() >= 2;
        Instant now = Instant.ofEpochMilli(nowMs);
        for (Player p : qualified) {
            String payload = "{\"entityUuid\":\"" + entityUuid + "\",\"level\":" + level + ",\"coop\":" + coop + "}";
            spool.submit(ProgressionEngine.ActivityEvent.of(
                ProgressionEngine.SOURCE_SURVIVAL_ELITE_KILL,
                "elite-kill:" + entityUuid,
                p.getUniqueId(),
                now,
                payload
            ));
        }
    }

    private void handleQuestComplete(Event event) {
        ProgressionConfig cfg = spool.config;
        if (!cfg.survivalSourceEnabled || !cfg.eliteQuestsEnabled) return;
        Object rawPlayer = invokeNoArg(event, "getPlayer");
        Object quest = invokeNoArg(event, "getQuest");
        if (!(rawPlayer instanceof Player p) || quest == null) return;
        String questId = String.valueOf(invokeNoArg(quest, "getQuestFilename"));
        if ("null".equals(questId) || questId.isBlank()) {
            questId = String.valueOf(invokeNoArg(quest, "getQuestName"));
        }
        if (questId == null || questId.isBlank() || "null".equals(questId)) return;
        Object instanceId = invokeNoArg(quest, "getQuestID");
        String key = "elite-quest:" + (instanceId != null ? instanceId : (questId + ":" + System.currentTimeMillis()));
        String payload = "{\"questId\":" + ProgressionEngine.JSON.valueToTree(questId).toString() + "}";
        spool.submit(ProgressionEngine.ActivityEvent.of(
            ProgressionEngine.SOURCE_SURVIVAL_ELITE_QUEST,
            key,
            p.getUniqueId(),
            Instant.now(),
            payload
        ));
    }

    private void handleDungeonStart(Event event) {
        Object inst = invokeNoArg(event, "getDungeonInstance");
        if (inst == null) return;
        UUID instanceId = extractInstanceUuid(inst);
        if (instanceId == null) return;
        Set<UUID> starters = extractUuids(invokeNoArg(inst, "getStartingParticipantIds"));
        if (starters.isEmpty()) starters = extractPlayerUuids(invokeNoArg(inst, "getPlayers"));
        if (starters.isEmpty()) return;
        String template = String.valueOf(invokeNoArg(inst, "getContentPackagesConfigFields"));
        activeDungeons.put(instanceId, new DungeonTracker(template, System.currentTimeMillis(), starters));
    }

    private void handleDungeonComplete(Event event) {
        ProgressionConfig cfg = spool.config;
        if (!cfg.survivalSourceEnabled || !cfg.eliteDungeonsEnabled) return;
        Object inst = invokeNoArg(event, "getDungeonInstance");
        if (inst == null) return;
        // 尝试排除失败场次（若有状态枚举字段则校验非失败）
        Object state = invokeNoArg(inst, "getState");
        if (state != null && state.toString().toUpperCase().contains("FAIL")) return;

        UUID instanceId = extractInstanceUuid(inst);
        if (instanceId == null) return;
        DungeonTracker tracker = activeDungeons.remove(instanceId);
        long nowMs = System.currentTimeMillis();

        Set<UUID> starters = tracker != null ? tracker.startingParticipants : extractUuids(invokeNoArg(inst, "getStartingParticipantIds"));
        Set<UUID> current = extractPlayerUuids(invokeNoArg(inst, "getPlayers"));
        if (current.isEmpty()) current = extractPlayerUuids(invokeNoArg(inst, "getParticipants"));

        // 取起始与完成时仍在场的交集，排除观战与中途退出
        Set<UUID> eligible = new HashSet<>();
        long durationMs = tracker == null ? 0L : Math.max(1L, nowMs - tracker.startMs);
        for (UUID uid : current) {
            if (!starters.isEmpty() && !starters.contains(uid)) continue;
            Player p = Bukkit.getPlayer(uid);
            if (p == null || !p.isOnline() || p.getGameMode() == GameMode.SPECTATOR) continue;
            if (tracker != null) {
                long present = tracker.totalPresentMs.getOrDefault(uid, 0L)
                    + (nowMs - tracker.joinedMs.getOrDefault(uid, tracker.startMs));
                if ((double) present / durationMs < cfg.dungeonMinPresenceRatio) continue;
                if (tracker.actionCounts.getOrDefault(uid, 0) < cfg.dungeonMinActions) continue;
            }
            eligible.add(uid);
        }
        if (eligible.isEmpty()) return;

        boolean coop = eligible.size() >= 2;
        String template = tracker != null ? tracker.template : "dungeon";
        Instant now = Instant.ofEpochMilli(nowMs);
        for (UUID uid : eligible) {
            String payload = "{\"template\":" + ProgressionEngine.JSON.valueToTree(template).toString() + ",\"coop\":" + coop + "}";
            spool.submit(ProgressionEngine.ActivityEvent.of(
                ProgressionEngine.SOURCE_SURVIVAL_ELITE_DUNGEON,
                "elite-dungeon:" + instanceId,
                uid,
                now,
                payload
            ));
        }
    }

    private static UUID extractInstanceUuid(Object inst) {
        Object id = invokeNoArg(inst, "getInstanceId");
        if (id instanceof UUID u) return u;
        return UUID.nameUUIDFromBytes(("dungeon:" + System.identityHashCode(inst)).getBytes());
    }

    private static Set<UUID> extractUuids(Object raw) {
        Set<UUID> out = new HashSet<>();
        if (raw instanceof Collection<?> col) {
            for (Object item : col) {
                if (item instanceof UUID u) out.add(u);
                else if (item instanceof Player p) out.add(p.getUniqueId());
            }
        }
        return out;
    }

    private static Set<UUID> extractPlayerUuids(Object raw) {
        Set<UUID> out = new HashSet<>();
        if (raw instanceof Collection<?> col) {
            for (Object item : col) {
                if (item instanceof Player p) out.add(p.getUniqueId());
                else if (item instanceof UUID u) out.add(u);
            }
        }
        return out;
    }

    private static Object invokeNoArg(Object target, String method) {
        if (target == null) return null;
        try {
            Method m = target.getClass().getMethod(method);
            return m.invoke(target);
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    private static boolean boolOf(Object o) { return Boolean.TRUE.equals(o); }
    private static int intOf(Object o) { return o instanceof Number n ? n.intValue() : 0; }
    private static String blockKey(Block b) { return b.getWorld().getName() + ":" + b.getX() + ":" + b.getY() + ":" + b.getZ(); }
}
