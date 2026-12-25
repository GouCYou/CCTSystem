package cn.cctstudio.cctsystem.platform.paper;

import cn.cctstudio.cctsystem.storage.mysql.ActivityPoints;
import cn.cctstudio.cctsystem.storage.mysql.PlayerMailbox;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Date;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import static cn.cctstudio.cctsystem.platform.paper.CommunityDb.*;

/**
 * 全服个人等级与行为事件事务结算引擎。
 * 严格遵循锁序：玩家(cct_players) -> 会籍(cct_members) -> 公会(cct_groups) -> 任务(cct_guild_period) -> 等级/余额。
 */
final class ProgressionEngine {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String SOURCE_ONLINE_MINUTE = "ONLINE_MINUTE";
    static final String SOURCE_SURVIVAL_ELITE_KILL = "SURVIVAL_ELITE_KILL";
    static final String SOURCE_SURVIVAL_ELITE_QUEST = "SURVIVAL_ELITE_QUEST";
    static final String SOURCE_SURVIVAL_ELITE_DUNGEON = "SURVIVAL_ELITE_DUNGEON";
    static final String SOURCE_SURVIVAL_FISH = "SURVIVAL_FISH";
    static final String SOURCE_SURVIVAL_GATHER = "SURVIVAL_GATHER";
    static final String SOURCE_PARKOUR_SEGMENT = "PARKOUR_SEGMENT";
    static final String SOURCE_PARKOUR_RUN = "PARKOUR_RUN";
    static final String SOURCE_BUILD_RETAINED = "BUILD_RETAINED";
    static final String SOURCE_DUEL_MATCH = "DUEL_MATCH";

    record ActivityEvent(
        String eventId,
        String source,
        String sourceKey,
        String uid,
        Instant occurredAt,
        String payloadJson
    ) {
        static ActivityEvent of(String source, String sourceKey, UUID uid, Instant occurredAt, String payloadJson) {
            String id = UUID.nameUUIDFromBytes((source + "|" + sourceKey + "|" + uid).getBytes(StandardCharsets.UTF_8)).toString();
            return new ActivityEvent(id, source, sourceKey, uid.toString(), occurredAt, payloadJson == null ? "{}" : payloadJson);
        }
    }

    record SettlementResult(
        String state,
        long personalXpAdded,
        int oldLevel,
        int newLevel,
        int guildUnitsAwarded,
        List<String> guildNotices
    ) {}

    private ProgressionEngine() {}

    static SettlementResult processEvent(Connection c, ProgressionConfig cfg, ActivityEvent ev, Instant now)
        throws SQLException {
        if (c.getAutoCommit()) throw new SQLException("Transaction required");
        if (!cfg.personalEnabled && !cfg.guildEnabled) {
            return new SettlementResult("DISABLED", 0, 1, 1, 0, List.of());
        }
        // 1. 固定锁序第一步：锁玩家资料
        if (one(c, "SELECT current_name FROM cct_players WHERE player_uuid=UUID_TO_BIN(?) FOR UPDATE", ev.uid()) == null) {
            return new SettlementResult("UNKNOWN_PLAYER", 0, 1, 1, 0, List.of());
        }
        // 查询事件发生时的公会（不先加锁，写公会时再按固定序加锁）
        String gidAtEvent = one(c, "SELECT gid FROM cct_members WHERE uid=? AND kind='guild' AND role<>'pending'", ev.uid());

        // 2. 事件去重落库
        String initialState = ProgressionFormula.isLate(ev.occurredAt(), now, cfg.lateEventMaxHours)
            ? "REVIEW" : (cfg.shadowMode ? "SHADOW" : "PENDING");
        int inserted = update(c, """
            INSERT IGNORE INTO cct_activity_events(event_id, source, source_key, uid, occurred_at, gid_at_event, payload, rule_version, state, processed_at)
            VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            ev.eventId(), ev.source(), ev.sourceKey(), ev.uid(),
            Timestamp.from(ev.occurredAt()), gidAtEvent, ev.payloadJson(), cfg.ruleVersion,
            initialState, initialState.equals("PENDING") ? null : Timestamp.from(now));
        if (inserted == 0) {
            return new SettlementResult("DUPLICATE", 0, currentLevel(c, ev.uid()), currentLevel(c, ev.uid()), 0, List.of());
        }
        if (initialState.equals("REVIEW")) {
            return new SettlementResult("REVIEW", 0, currentLevel(c, ev.uid()), currentLevel(c, ev.uid()), 0, List.of());
        }

        JsonNode payload = parseJson(ev.payloadJson());
        LocalDate day = ProgressionFormula.beijingDay(ev.occurredAt());
        LocalDate week = ProgressionFormula.beijingWeekStart(ev.occurredAt());

        // 3. 解析该事件产生的有效在线分钟与玩法单位（影子模式与正式模式共用完全一致的口径）
        int onlineMinutes = ev.source().equals(SOURCE_ONLINE_MINUTE) ? 1 : 0;
        UnitDelta unitDelta = computeUnitDelta(c, cfg, ev, payload, day);

        if (cfg.shadowMode) {
            if (onlineMinutes > 0) incrementPeriod(c, ev.uid(), "DAY", day, "shadow_online_min", onlineMinutes, 1440);
            if (unitDelta.units() > 0) {
                incrementPeriod(c, ev.uid(), "DAY", day, "shadow_units_total", unitDelta.units(), 999);
                incrementPeriod(c, ev.uid(), "DAY", day, "shadow_units_" + ev.source().toLowerCase(Locale.ROOT), unitDelta.units(), 999);
            }
            return new SettlementResult("SHADOW", 0, currentLevel(c, ev.uid()), currentLevel(c, ev.uid()), unitDelta.units(), List.of());
        }

        // 4. 推进公会任务进度（先锁会籍 -> 公会 -> 公会任务，再结算个人等级，严格遵循全局锁序）
        List<String> guildNotices = List.of();
        if (cfg.guildEnabled && gidAtEvent != null) {
            guildNotices = GuildProgressionService.recordActivity(
                c, cfg, ev, payload, day, week, onlineMinutes, unitDelta, now
            );
        }

        // 5. 结算个人经验
        long personalXpAdded = 0L;
        int oldLevel = currentLevel(c, ev.uid());
        int newLevel = oldLevel;

        if (cfg.personalEnabled) {
            long dailyEarned = readPeriodValue(c, ev.uid(), "DAY", day, "daily_total_xp");
            long xpToGrant = 0L;

            if (onlineMinutes > 0) {
                long prevMin = readPeriodValue(c, ev.uid(), "DAY", day, "online_minutes");
                long nextMin = prevMin + onlineMinutes;
                setPeriod(c, ev.uid(), "DAY", day, "online_minutes", nextMin, 1440, false);

                long prevOnlineXp = readPeriodValue(c, ev.uid(), "DAY", day, "online_xp");
                int rate = nextMin <= cfg.onlineFirstTierMinutes
                    ? cfg.onlineFirstTierXp
                    : (nextMin <= cfg.onlineFirstTierMinutes + cfg.onlineSecondTierMinutes ? cfg.onlineSecondTierXp : 0);
                long addOnline = Math.min(rate, Math.max(0L, cfg.dailyOnlineCap - prevOnlineXp));
                if (addOnline > 0) {
                    setPeriod(c, ev.uid(), "DAY", day, "online_xp", prevOnlineXp + addOnline, cfg.dailyOnlineCap,
                        prevOnlineXp + addOnline >= cfg.dailyOnlineCap);
                    xpToGrant += addOnline;
                }
                if (nextMin >= 15 && !isPeriodReached(c, ev.uid(), "DAY", day, "milestone_15m")) {
                    setPeriod(c, ev.uid(), "DAY", day, "milestone_15m", 1, 1, true);
                    xpToGrant += cfg.milestone15mXp;
                }
            }

            if (unitDelta.units() > 0) {
                long prevUnits = readPeriodValue(c, ev.uid(), "DAY", day, "play_units");
                long allowedUnits = Math.min(unitDelta.units(), Math.max(0L, cfg.dailyUnitCap - prevUnits));
                setPeriod(c, ev.uid(), "DAY", day, "play_units", prevUnits + unitDelta.units(), cfg.dailyUnitCap,
                    prevUnits + unitDelta.units() >= cfg.dailyUnitCap);
                if (allowedUnits > 0) {
                    xpToGrant += allowedUnits * cfg.xpPerUnit;
                }
            }

            // 30 分钟且当日至少有 1 个玩法单位 -> 触发当日达标奖 +3,000，并计为 1 个周达标日
            long curMin = readPeriodValue(c, ev.uid(), "DAY", day, "online_minutes");
            long curUnits = readPeriodValue(c, ev.uid(), "DAY", day, "play_units");
            boolean newlyQualifiedDay = false;
            if (curMin >= 30 && curUnits >= 1 && !isPeriodReached(c, ev.uid(), "DAY", day, "milestone_30m_qualified")) {
                setPeriod(c, ev.uid(), "DAY", day, "milestone_30m_qualified", 1, 1, true);
                xpToGrant += cfg.milestone30mXp;
                newlyQualifiedDay = true;
            }

            // 每日总上限 21,000（周达标奖在日上限之外独立结算）
            long cappedDaily = Math.min(xpToGrant, Math.max(0L, cfg.dailyTotalCap - dailyEarned));
            if (cappedDaily > 0) {
                setPeriod(c, ev.uid(), "DAY", day, "daily_total_xp", dailyEarned + cappedDaily, cfg.dailyTotalCap,
                    dailyEarned + cappedDaily >= cfg.dailyTotalCap);
                personalXpAdded += cappedDaily;
            }

            // 周达标日奖励（3 天 +6,000，5 天再 +11,000；开启后同步发放标准限时点券 cct_tickets）
            if (newlyQualifiedDay) {
                long qDays = incrementPeriod(c, ev.uid(), "WEEK", week, "qualified_days", 1, 7);
                if (qDays >= 3 && !isPeriodReached(c, ev.uid(), "WEEK", week, "weekly_bonus_3")) {
                    setPeriod(c, ev.uid(), "WEEK", week, "weekly_bonus_3", 1, 1, true);
                    personalXpAdded += cfg.weeklyDay3BonusXp;
                    if (cfg.activityPointsEnabled && cfg.activityPointsWeek3 > 0) {
                        UUID batchId = UUID.nameUUIDFromBytes(("weekly-temp:w3:" + ev.uid() + ":" + week).getBytes(StandardCharsets.UTF_8));
                        grantTemporaryPoints(c, batchId, ev.uid(), cfg.activityPointsWeek3,
                            now.plusSeconds(cfg.activityPointsDays * 86400L), "weekly_qualified_3:" + week);
                    }
                }
                if (qDays >= 5 && !isPeriodReached(c, ev.uid(), "WEEK", week, "weekly_bonus_5")) {
                    setPeriod(c, ev.uid(), "WEEK", week, "weekly_bonus_5", 1, 1, true);
                    personalXpAdded += cfg.weeklyDay5BonusXp;
                    if (cfg.activityPointsEnabled && cfg.activityPointsWeek5 > 0) {
                        UUID batchId = UUID.nameUUIDFromBytes(("weekly-temp:w5:" + ev.uid() + ":" + week).getBytes(StandardCharsets.UTF_8));
                        grantTemporaryPoints(c, batchId, ev.uid(), cfg.activityPointsWeek5,
                            now.plusSeconds(cfg.activityPointsDays * 86400L), "weekly_qualified_5:" + week);
                    }
                }
            }

            if (personalXpAdded > 0) {
                var applied = applyPersonalXpDelta(c, cfg, ev.uid(), ev.eventId(), ev.source(), personalXpAdded, null);
                oldLevel = applied.oldLevel();
                newLevel = applied.newLevel();
            }
        }

        update(c, "UPDATE cct_activity_events SET state='CONSUMED', processed_at=? WHERE event_id=?",
            Timestamp.from(now), ev.eventId());

        return new SettlementResult("CONSUMED", personalXpAdded, oldLevel, newLevel, unitDelta.units(), guildNotices);
    }

    record UnitDelta(int units, String survivalCategory, int parkourScore, int eliteScore, boolean coop, boolean publicDuel) {
        static UnitDelta none() { return new UnitDelta(0, "", 0, 0, false, false); }
    }

    private static UnitDelta computeUnitDelta(Connection c, ProgressionConfig cfg, ActivityEvent ev, JsonNode p, LocalDate day)
        throws SQLException {
        return switch (ev.source()) {
            case SOURCE_SURVIVAL_ELITE_KILL -> {
                if (!cfg.survivalSourceEnabled || !cfg.eliteKillsEnabled) yield UnitDelta.none();
                long prev = readPeriodValue(c, ev.uid(), "DAY", day, "raw_elite_kills");
                long next = prev + 1;
                setPeriod(c, ev.uid(), "DAY", day, "raw_elite_kills", next, 10000, false);
                int units = (int) (next / 5 - prev / 5);
                boolean coop = p.path("coop").asBoolean(false);
                yield new UnitDelta(units, "elite_kill", 0, 1, coop, false);
            }
            case SOURCE_SURVIVAL_ELITE_QUEST -> {
                if (!cfg.survivalSourceEnabled || !cfg.eliteQuestsEnabled) yield UnitDelta.none();
                String questId = p.path("questId").asText("");
                if (questId.isBlank() || (!cfg.eliteQuestWhitelist.isEmpty() && !cfg.eliteQuestWhitelist.contains(questId))) {
                    yield UnitDelta.none();
                }
                String dedupMetric = "quest_day_" + Integer.toHexString(questId.hashCode());
                if (isPeriodReached(c, ev.uid(), "DAY", day, dedupMetric)) yield UnitDelta.none();
                setPeriod(c, ev.uid(), "DAY", day, dedupMetric, 1, 1, true);
                long prevU = readPeriodValue(c, ev.uid(), "DAY", day, "units_elite_quest");
                int addU = prevU < cfg.dailyQuestUnitCap ? 1 : 0;
                if (addU > 0) setPeriod(c, ev.uid(), "DAY", day, "units_elite_quest", prevU + addU, cfg.dailyQuestUnitCap, prevU + addU >= cfg.dailyQuestUnitCap);
                yield new UnitDelta(addU, "elite_quest", 0, 5, false, false);
            }
            case SOURCE_SURVIVAL_ELITE_DUNGEON -> {
                if (!cfg.survivalSourceEnabled || !cfg.eliteDungeonsEnabled) yield UnitDelta.none();
                String template = p.path("template").asText("default").toLowerCase(Locale.ROOT);
                String metric = "dungeon_tpl_" + Integer.toHexString(template.hashCode());
                long prev = readPeriodValue(c, ev.uid(), "DAY", day, metric);
                if (prev >= cfg.dungeonDailyTemplateCap) yield UnitDelta.none();
                setPeriod(c, ev.uid(), "DAY", day, metric, prev + 1, cfg.dungeonDailyTemplateCap, prev + 1 >= cfg.dungeonDailyTemplateCap);
                boolean coop = p.path("coop").asBoolean(false);
                yield new UnitDelta(1, "elite_dungeon", 0, 12, coop, false);
            }
            case SOURCE_SURVIVAL_FISH -> {
                if (!cfg.survivalSourceEnabled || !cfg.fishingEnabled) yield UnitDelta.none();
                long prev = readPeriodValue(c, ev.uid(), "DAY", day, "raw_fish");
                long next = prev + 1;
                setPeriod(c, ev.uid(), "DAY", day, "raw_fish", next, 10000, false);
                int units = (int) (next / 10 - prev / 10);
                yield new UnitDelta(units, "fishing", 0, 0, false, false);
            }
            case SOURCE_SURVIVAL_GATHER -> {
                if (!cfg.survivalSourceEnabled) yield UnitDelta.none();
                String kind = p.path("kind").asText("crop");
                if (kind.equals("ore") && !cfg.oreBranchEnabled) yield UnitDelta.none();
                if (kind.equals("crop") && !cfg.cropBranchEnabled) yield UnitDelta.none();
                int cnt = Math.max(0, p.path("count").asInt(1));
                if (cnt == 0) yield UnitDelta.none();
                long prev = readPeriodValue(c, ev.uid(), "DAY", day, "raw_gather");
                long next = prev + cnt;
                setPeriod(c, ev.uid(), "DAY", day, "raw_gather", next, 100000, false);
                int rawUnits = (int) (next / 120 - prev / 120);
                long prevU = readPeriodValue(c, ev.uid(), "DAY", day, "units_gather");
                int addU = (int) Math.min(rawUnits, Math.max(0L, cfg.dailyGatherUnitCap - prevU));
                if (addU > 0) setPeriod(c, ev.uid(), "DAY", day, "units_gather", prevU + addU, cfg.dailyGatherUnitCap, prevU + addU >= cfg.dailyGatherUnitCap);
                yield new UnitDelta(addU, "gather", 0, 0, false, false);
            }
            case SOURCE_PARKOUR_SEGMENT -> {
                if (!cfg.parkourSourceEnabled) yield UnitDelta.none();
                String mapBase = p.path("mapBase").asText("");
                int cp = p.path("checkpoint").asInt(-1);
                if (mapBase.isBlank() || cp < 0) yield UnitDelta.none();
                String key = "pk_seg_" + mapBase + "_" + cp;
                if (isPeriodReached(c, ev.uid(), "DAY", day, key)) yield UnitDelta.none();
                setPeriod(c, ev.uid(), "DAY", day, key, 1, 1, true);
                long prev = readPeriodValue(c, ev.uid(), "DAY", day, "raw_pk_segs");
                long next = prev + 1;
                setPeriod(c, ev.uid(), "DAY", day, "raw_pk_segs", next, 1000, false);
                int units = (int) (next / 3 - prev / 3);
                yield new UnitDelta(units, "", 1, 0, false, false);
            }
            case SOURCE_PARKOUR_RUN -> {
                if (!cfg.parkourSourceEnabled) yield UnitDelta.none();
                String mapBase = p.path("mapBase").asText("");
                if (mapBase.isBlank()) yield UnitDelta.none();
                int units = 0;
                int pkScore = 0;
                String dailyMapKey = "pk_run_map_" + mapBase;
                if (!isPeriodReached(c, ev.uid(), "DAY", day, dailyMapKey)) {
                    setPeriod(c, ev.uid(), "DAY", day, dailyMapKey, 1, 1, true);
                    units += 2;
                    pkScore += 5;
                }
                if (p.path("firstEver").asBoolean(false)) {
                    String firstKey = "pk_first_" + mapBase;
                    if (!isPeriodReached(c, ev.uid(), "ALL", LocalDate.of(2026, 1, 1), firstKey)) {
                        setPeriod(c, ev.uid(), "ALL", LocalDate.of(2026, 1, 1), firstKey, 1, 1, true);
                        units += 2;
                    }
                }
                if (p.path("pbImproved").asBoolean(false)) {
                    String pbKey = "pk_pb_" + mapBase;
                    if (!isPeriodReached(c, ev.uid(), "DAY", day, pbKey)) {
                        setPeriod(c, ev.uid(), "DAY", day, pbKey, 1, 1, true);
                        units += 1;
                        pkScore += 2;
                    }
                }
                yield new UnitDelta(units, "", pkScore, 0, false, false);
            }
            case SOURCE_BUILD_RETAINED -> {
                String node = p.path("node").asText("creative");
                if (node.equals("creative") && !cfg.creativeSourceEnabled) yield UnitDelta.none();
                if (node.equals("survival") && (!cfg.survivalSourceEnabled || !cfg.survivalBuildEnabled)) yield UnitDelta.none();
                int coords = Math.max(0, p.path("coords").asInt(0));
                int editMinutes = Math.max(0, p.path("editMinutes").asInt(0));
                int distinctMinutes = Math.max(0, p.path("distinctMinutes").asInt(0));
                // 优先结算每 60 个留存坐标 = 1 单位，剩余坐标再参与编辑时段判定，不复用
                long prevCoords = readPeriodValue(c, ev.uid(), "DAY", day, "build_coords_rem");
                long totalCoords = prevCoords + coords;
                int coordUnits = (int) (totalCoords / cfg.buildCoordsPerUnit);
                long leftover = totalCoords % cfg.buildCoordsPerUnit;
                int editUnits = 0;
                if (node.equals("creative") && editMinutes >= cfg.buildEditSessionMinutes
                    && distinctMinutes >= cfg.buildEditMinDistinctMinutes
                    && leftover >= cfg.buildEditMinRetainedChanges) {
                    editUnits = 1;
                    leftover -= cfg.buildEditMinRetainedChanges;
                }
                setPeriod(c, ev.uid(), "DAY", day, "build_coords_rem", leftover, cfg.buildCoordsPerUnit, false);
                yield new UnitDelta(coordUnits + editUnits, node.equals("survival") ? "build" : "", 0, 0, false, false);
            }
            case SOURCE_DUEL_MATCH -> {
                if (!cfg.duelsSourceEnabled) yield UnitDelta.none();
                int duration = p.path("durationSec").asInt(0);
                if (duration < cfg.duelMinDurationSeconds) yield UnitDelta.none();
                String opp = p.path("opponentUid").asText("");
                if (opp.isBlank() || opp.equals(ev.uid())) yield UnitDelta.none();
                String oppMetric = "duel_opp_" + opp;
                long oppCnt = readPeriodValue(c, ev.uid(), "DAY", day, oppMetric);
                if (oppCnt >= cfg.duelMaxMatchesPerOpponentDaily) yield UnitDelta.none();
                setPeriod(c, ev.uid(), "DAY", day, oppMetric, oppCnt + 1, cfg.duelMaxMatchesPerOpponentDaily,
                    oppCnt + 1 >= cfg.duelMaxMatchesPerOpponentDaily);
                long prev = readPeriodValue(c, ev.uid(), "DAY", day, "raw_duels");
                long next = prev + 1;
                setPeriod(c, ev.uid(), "DAY", day, "raw_duels", next, 1000, false);
                int units = (int) (next / 2 - prev / 2);
                boolean publicQueue = p.path("publicQueue").asBoolean(true);
                yield new UnitDelta(units, "", 0, 0, false, publicQueue);
            }
            default -> UnitDelta.none();
        };
    }

    record XpMutation(int oldLevel, int newLevel, long totalXpAfter) {}

    /**
     * 个人经验统一写入入口（支持正数增加和负数回滚/更正）。
     * 通过 (uid, event_id, reason) 唯一约束保证幂等，同事务投影 lvl/xp/goal/total_xp。
     */
    static XpMutation applyPersonalXpDelta(
        Connection c,
        ProgressionConfig cfg,
        String uid,
        String eventId,
        String reason,
        long delta,
        String batch
    ) throws SQLException {
        if (c.getAutoCommit()) throw new SQLException("Transaction required");
        ensureLevelRow(c, uid);
        var row = rows(c, "SELECT lvl, xp, goal, total_xp FROM cct_levels WHERE uid=? FOR UPDATE", uid).getFirst();
        int oldLevel = Integer.parseInt(row[0]);
        long oldTotal = Long.parseLong(row[3]);
        long newTotal = Math.max(0L, oldTotal + delta);
        long effectiveDelta = newTotal - oldTotal;

        int written = update(c, """
            INSERT IGNORE INTO cct_xp_ledger(uid, event_id, reason, delta, balance_after, batch)
            VALUES(?, ?, ?, ?, ?, ?)
            """, uid, eventId, reason, effectiveDelta, newTotal, batch);
        if (written == 0) {
            return new XpMutation(oldLevel, oldLevel, oldTotal);
        }

        ProgressionFormula.LevelState projected = ProgressionFormula.project(newTotal);
        update(c, "UPDATE cct_levels SET lvl=?, xp=?, goal=?, total_xp=?, updated_at=UTC_TIMESTAMP(3) WHERE uid=?",
            projected.level(), projected.xpInLevel(), projected.goalForNext(), projected.totalXp(), uid);

        return new XpMutation(oldLevel, projected.level(), projected.totalXp());
    }

    /** 管理员将玩家设为指定等级（可带级内经验），自动按差额记流水并重算投影。 */
    static XpMutation adminSetLevel(Connection c, ProgressionConfig cfg, String uid, int targetLevel, long xpInLevel, String actor)
        throws SQLException {
        check(targetLevel >= 1 && targetLevel <= 10000, "等级范围应为 1 至 10000");
        long goal = ProgressionFormula.xpForNextLevel(targetLevel);
        check(xpInLevel >= 0 && xpInLevel < goal, "当前级内经验应在 0 至 " + (goal - 1) + " 之间");
        ensureLevelRow(c, uid);
        long current = Long.parseLong(one(c, "SELECT total_xp FROM cct_levels WHERE uid=? FOR UPDATE", uid));
        long targetTotal = ProgressionFormula.totalXpForLevel(targetLevel) + xpInLevel;
        long delta = targetTotal - current;
        String eventId = "admin-set:" + UUID.randomUUID();
        return applyPersonalXpDelta(c, cfg, uid, eventId, "ADMIN_SET:" + actor, delta, "admin");
    }

    static XpMutation adminAddXp(Connection c, ProgressionConfig cfg, String uid, long delta, String actor)
        throws SQLException {
        check(delta != 0, "经验变动量不能为 0");
        String eventId = "admin-add:" + UUID.randomUUID();
        return applyPersonalXpDelta(c, cfg, uid, eventId, "ADMIN_ADD:" + actor, delta, "admin");
    }

    static void ensureLevelRow(Connection c, String uid) throws SQLException {
        if (one(c, "SELECT 1 FROM cct_levels WHERE uid=? LIMIT 1", uid) != null) return;
        update(c, "INSERT IGNORE INTO cct_levels(uid, lvl, xp, goal, total_xp) VALUES(?, 1, 0, ?, 0)",
            uid, ProgressionFormula.BASE_STEP_XP);
    }

    static int currentLevel(Connection c, String uid) throws SQLException {
        String v = one(c, "SELECT lvl FROM cct_levels WHERE uid=?", uid);
        return v == null ? 1 : Integer.parseInt(v);
    }

    static long readPeriodValue(Connection c, String uid, String periodType, LocalDate start, String metric) throws SQLException {
        String v = one(c, "SELECT value_num FROM cct_activity_period WHERE uid=? AND period_type=? AND period_start=? AND metric=?",
            uid, periodType, Date.valueOf(start), metric);
        return v == null ? 0L : Long.parseLong(v);
    }

    static boolean isPeriodReached(Connection c, String uid, String periodType, LocalDate start, String metric) throws SQLException {
        String v = one(c, "SELECT reached FROM cct_activity_period WHERE uid=? AND period_type=? AND period_start=? AND metric=?",
            uid, periodType, Date.valueOf(start), metric);
        return CommunityGroups.yes(v);
    }

    static void setPeriod(Connection c, String uid, String periodType, LocalDate start, String metric, long value, long cap, boolean reached)
        throws SQLException {
        update(c, """
            INSERT INTO cct_activity_period(uid, period_type, period_start, metric, value_num, cap_num, reached)
            VALUES(?, ?, ?, ?, ?, ?, ?)
            ON DUPLICATE KEY UPDATE value_num=VALUES(value_num), cap_num=VALUES(cap_num), reached=VALUES(reached)
            """, uid, periodType, Date.valueOf(start), metric, value, cap, reached);
    }

    static long incrementPeriod(Connection c, String uid, String periodType, LocalDate start, String metric, long delta, long cap)
        throws SQLException {
        long next = readPeriodValue(c, uid, periodType, start, metric) + delta;
        setPeriod(c, uid, periodType, start, metric, next, cap, cap > 0 && next >= cap);
        return next;
    }

    static void grantTemporaryPoints(Connection c, UUID batchId, String uid, int amount, Instant expiresAt, String issuer)
        throws SQLException {
        update(c, """
            INSERT IGNORE INTO cct_tickets(batch, uid, amount, available, expires, issuer)
            VALUES(?, ?, ?, ?, ?, ?)
            """, batchId.toString(), uid, amount, amount, Timestamp.from(expiresAt), issuer);
    }

    private static JsonNode parseJson(String raw) {
        try {
            return raw == null || raw.isBlank() ? JSON.createObjectNode() : JSON.readTree(raw);
        } catch (Exception ex) {
            return JSON.createObjectNode();
        }
    }
}
