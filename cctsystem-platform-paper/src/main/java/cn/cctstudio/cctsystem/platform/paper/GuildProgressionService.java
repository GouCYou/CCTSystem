package cn.cctstudio.cctsystem.platform.paper;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Date;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import static cn.cctstudio.cctsystem.platform.paper.CommunityDb.*;

/**
 * 公会合作任务板、成员周期归属锁、阶梯发奖、不可变金库流水与自动升级引擎。
 */
final class GuildProgressionService {
    static final String DAILY_TOGETHER = "daily_together";
    static final String DAILY_COMMISSION = "daily_commission";
    static final String WEEKLY_WAR = "weekly_war";

    static final String PROJ_ELITE_EXPEDITION = "elite_expedition";
    static final String PROJ_SURVIVAL_SUPPLY = "survival_supply";
    static final String PROJ_PARKOUR_RELAY = "parkour_relay";
    static final String PROJ_COOP_BUILD = "coop_build";
    static final String PROJ_DUEL_SPARRING = "duel_sparring";
    static final String PROJ_DAILY_COOP = "daily_coop";

    static final Map<String, String> TEMPLATE_NAMES = Map.of(
        DAILY_TOGETHER, "每日同行",
        DAILY_COMMISSION, "每日委托",
        WEEKLY_WAR, "每周会战",
        PROJ_ELITE_EXPEDITION, "精英远征",
        PROJ_SURVIVAL_SUPPLY, "生存补给",
        PROJ_PARKOUR_RELAY, "攀登接力",
        PROJ_COOP_BUILD, "共同建造",
        PROJ_DUEL_SPARRING, "竞技切磋",
        PROJ_DAILY_COOP, "日常协作"
    );

    static final Set<String> WEEKLY_PROJECTS = Set.of(
        PROJ_ELITE_EXPEDITION, PROJ_SURVIVAL_SUPPLY, PROJ_PARKOUR_RELAY,
        PROJ_COOP_BUILD, PROJ_DUEL_SPARRING, PROJ_DAILY_COOP
    );

    record TaskSnapshot(
        String taskId,
        String periodType,
        int slot,
        String templateKey,
        String displayName,
        int targetN,
        int goal,
        int progress,
        int stagePaid,
        int rewardXp,
        int rewardCoins,
        boolean frozen
    ) {}

    record LedgerOutcome(boolean applied, int oldLevel, int newLevel, long xpAfter, long coinsAfter) {}

    private GuildProgressionService() {}

    static String displayName(String templateKey) {
        return TEMPLATE_NAMES.getOrDefault(templateKey, templateKey);
    }

    static boolean isWeeklyProject(String templateKey) {
        return WEEKLY_PROJECTS.contains(templateKey);
    }

    /**
     * 在事件结算事务中推进公会日常与周项目进度。
     * 调用前已锁 cct_players；内部按顺序锁 cct_members -> cct_groups -> cct_guild_period。
     */
    static List<String> recordActivity(
        Connection c,
        ProgressionConfig cfg,
        ProgressionEngine.ActivityEvent ev,
        JsonNode payload,
        LocalDate day,
        LocalDate week,
        int onlineMinutes,
        ProgressionEngine.UnitDelta unitDelta,
        Instant now
    ) throws SQLException {
        List<String> notices = new ArrayList<>();
        // 锁会籍并读取加入时间与角色
        var memberRows = rows(c, """
            SELECT m.gid, m.role, m.joined_at
            FROM cct_members m
            JOIN cct_groups g ON g.id = m.gid
            WHERE m.uid=? AND m.kind='guild' AND m.role<>'pending' AND g.mode<>'pending' AND g.closing IS NULL
            FOR UPDATE
            """, ev.uid());
        if (memberRows.isEmpty()) return notices;
        String gid = memberRows.getFirst()[0];
        String role = memberRows.getFirst()[1];
        Instant joinedAt = parseSqlInstant(memberRows.getFirst()[2], ev.occurredAt());

        // 锁公会行
        if (one(c, "SELECT id FROM cct_groups WHERE id=? FOR UPDATE", gid) == null) return notices;

        // 周期归属锁：每名玩家每自然日/自然周只归属第一个产生有效公会进度的公会
        boolean dailyLockedHere = acquirePeriodLock(c, ev.uid(), "DAY", day, gid);
        boolean weeklyEligible = role.equals("leader")
            || Duration.between(joinedAt, ev.occurredAt()).toHours() >= cfg.weeklyJoinCooldownHours;
        boolean weeklyLockedHere = weeklyEligible && acquirePeriodLock(c, ev.uid(), "WEEK", week, gid);

        // 确保当日和本周任务槽已按冻结规则初始化
        ensureDailyAndWeeklySlots(c, cfg, gid, day, week);

        // 1. 每日同行与每日委托
        if (dailyLockedHere) {
            // 读取该玩家当日在全服的有效在线分钟和单位（按事件后值）
            long mins = ProgressionEngine.readPeriodValue(c, ev.uid(), "DAY", day, "online_minutes") + onlineMinutes;
            long units = ProgressionEngine.readPeriodValue(c, ev.uid(), "DAY", day, "play_units") + unitDelta.units();

            // 1a. 每日同行：每人有效在线 >= 20m 且 >= 1 单位
            if (mins >= 20 && units >= 1) {
                var dt = loadSlotForUpdate(c, gid, day, "DAY", 1);
                if (dt != null && !dt.frozen()) {
                    if (recordContribution(c, dt.taskId(), gid, ev.uid(), "dt:" + day, 1, false, day)) {
                        int qualified = countDistinctContributors(c, dt.taskId());
                        update(c, "UPDATE cct_guild_period SET progress=? WHERE task_id=?", qualified, dt.taskId());
                        // 阶段 1：首名完成者先给 100 经验 + 1 币
                        if (qualified >= 1 && dt.stagePaid() < 1) {
                            if (update(c, "UPDATE cct_guild_period SET stage_paid=1 WHERE task_id=? AND stage_paid=0", dt.taskId()) == 1) {
                                var res = applyGuildReward(c, gid, "dt1:" + day, 100, 1, ev.uid(), "TASK", "每日同行(首人)");
                                addLevelNotice(notices, res);
                            }
                        }
                        // 阶段 2：满 N 人补 200 经验 + 2 币
                        if (qualified >= dt.targetN() && dt.stagePaid() < 2) {
                            if (update(c, "UPDATE cct_guild_period SET stage_paid=2 WHERE task_id=? AND stage_paid<2", dt.taskId()) == 1) {
                                var res = applyGuildReward(c, gid, "dt2:" + day, 200, 2, ev.uid(), "TASK", "每日同行(达标)");
                                addLevelNotice(notices, res);
                                checkWeeklyWar(c, gid, week, ev.uid(), notices);
                            }
                        }
                    }
                }
            }

            // 1b. 每日委托：全会合计 3N 个玩法单位，至少 N 人，每人最多计 3
            if (unitDelta.units() > 0) {
                var dc = loadSlotForUpdate(c, gid, day, "DAY", 2);
                if (dc != null && !dc.frozen()) {
                    int prevMine = sumMemberContribution(c, dc.taskId(), ev.uid());
                    int add = Math.min(unitDelta.units(), Math.max(0, 3 - prevMine));
                    if (add > 0 && recordContribution(c, dc.taskId(), gid, ev.uid(), ev.eventId(), add, false, day)) {
                        int totalUnits = sumTaskContribution(c, dc.taskId());
                        int distinctPeople = countDistinctContributors(c, dc.taskId());
                        update(c, "UPDATE cct_guild_period SET progress=? WHERE task_id=?", totalUnits, dc.taskId());
                        if (totalUnits >= dc.goal() && distinctPeople >= dc.targetN() && dc.stagePaid() == 0) {
                            if (update(c, "UPDATE cct_guild_period SET stage_paid=1 WHERE task_id=? AND stage_paid=0", dc.taskId()) == 1) {
                                var res = applyGuildReward(c, gid, "dc:" + day, 300, 3, ev.uid(), "TASK", "每日委托");
                                addLevelNotice(notices, res);
                            }
                        }
                    }
                }
            }
        }

        // 2. 周项目（slot 1, slot 2）：同一专项事件仅分配给一个专项，按槽位顺序分配；日常协作独立按日达标统计
        if (weeklyLockedHere) {
            boolean specialAllocated = false;
            for (int slot : List.of(1, 2)) {
                var wp = loadSlotForUpdate(c, gid, week, "WEEK", slot);
                if (wp == null || wp.frozen()) continue;
                String tpl = wp.templateKey();
                boolean isDailyCoop = tpl.equals(PROJ_DAILY_COOP);
                if (!isDailyCoop && specialAllocated) continue;

                boolean matched = applyWeeklyProjectContribution(c, wp, gid, ev, payload, day, week, unitDelta);
                if (matched) {
                    if (!isDailyCoop) specialAllocated = true;
                    int qualifiedMembers = countWeeklyQualifiedMembers(c, wp, gid, week);
                    update(c, "UPDATE cct_guild_period SET progress=? WHERE task_id=?", qualifiedMembers, wp.taskId());
                    if (qualifiedMembers >= wp.targetN() && wp.stagePaid() == 0) {
                        if (update(c, "UPDATE cct_guild_period SET stage_paid=1 WHERE task_id=? AND stage_paid=0", wp.taskId()) == 1) {
                            var res = applyGuildReward(c, gid, "wp:" + week + ":s" + slot, 900, 18, ev.uid(),
                                "WEEKLY_PROJECT", displayName(tpl));
                            addLevelNotice(notices, res);
                            checkWeeklyWar(c, gid, week, ev.uid(), notices);
                        }
                    }
                }
            }
        }

        return notices;
    }

    private static boolean applyWeeklyProjectContribution(
        Connection c,
        TaskSnapshot wp,
        String gid,
        ProgressionEngine.ActivityEvent ev,
        JsonNode payload,
        LocalDate day,
        LocalDate week,
        ProgressionEngine.UnitDelta unitDelta
    ) throws SQLException {
        return switch (wp.templateKey()) {
            case PROJ_ELITE_EXPEDITION -> {
                if (unitDelta.eliteScore() <= 0) yield false;
                // 公会统计精英击杀按实体 UUID 只计一次（通过独立去重记录），个人仍各自获得贡献分
                if (ev.source().equals(ProgressionEngine.SOURCE_SURVIVAL_ELITE_KILL)) {
                    String entityUuid = payload.path("entityUuid").asText("");
                    if (!entityUuid.isBlank()) {
                        update(c, """
                            INSERT IGNORE INTO cct_guild_contribution(task_id, gid, uid, source_event, amount, coop, occurred_day)
                            VALUES(?, ?, 'GUILD_ENTITY_DEDUP', ?, 1, 0, ?)
                            """, wp.taskId(), gid, "entity:" + entityUuid, Date.valueOf(day));
                    }
                }
                yield recordContribution(c, wp.taskId(), gid, ev.uid(), ev.eventId(), unitDelta.eliteScore(), unitDelta.coop(), day);
            }
            case PROJ_SURVIVAL_SUPPLY -> {
                if (unitDelta.units() <= 0 || unitDelta.survivalCategory().isEmpty()) yield false;
                String catKey = "cat:" + unitDelta.survivalCategory() + ":" + ev.eventId();
                yield recordContribution(c, wp.taskId(), gid, ev.uid(), catKey, unitDelta.units(), false, day);
            }
            case PROJ_PARKOUR_RELAY -> {
                if (unitDelta.parkourScore() <= 0) yield false;
                yield recordContribution(c, wp.taskId(), gid, ev.uid(), ev.eventId(), unitDelta.parkourScore(), false, day);
            }
            case PROJ_COOP_BUILD -> {
                if (!ev.source().equals(ProgressionEngine.SOURCE_BUILD_RETAINED) || unitDelta.units() <= 0) yield false;
                yield recordContribution(c, wp.taskId(), gid, ev.uid(), ev.eventId(), unitDelta.units(), false, day);
            }
            case PROJ_DUEL_SPARRING -> {
                if (!ev.source().equals(ProgressionEngine.SOURCE_DUEL_MATCH) || !unitDelta.publicDuel()) yield false;
                String opp = payload.path("opponentUid").asText("");
                if (opp.isBlank()) yield false;
                yield recordContribution(c, wp.taskId(), gid, ev.uid(), "opp:" + opp + ":" + ev.eventId(), 1, false, day);
            }
            case PROJ_DAILY_COOP -> {
                long unitsToday = ProgressionEngine.readPeriodValue(c, ev.uid(), "DAY", day, "play_units") + unitDelta.units();
                if (unitsToday < 4) yield false;
                yield recordContribution(c, wp.taskId(), gid, ev.uid(), "dc4:" + day, 1, false, day);
            }
            default -> false;
        };
    }

    private static int countWeeklyQualifiedMembers(Connection c, TaskSnapshot wp, String gid, LocalDate week) throws SQLException {
        return switch (wp.templateKey()) {
            case PROJ_ELITE_EXPEDITION -> {
                // 个人累计 >= 30 分，且至少 10 分来自同会两人共同参战 (coop=1)
                var list = rows(c, """
                    SELECT uid, SUM(amount), SUM(IF(coop, amount, 0))
                    FROM cct_guild_contribution
                    WHERE task_id=? AND uid<>'GUILD_ENTITY_DEDUP'
                    GROUP BY uid
                    """, wp.taskId());
                int ok = 0;
                for (var r : list) {
                    if (Integer.parseInt(r[1]) >= 30 && Integer.parseInt(r[2]) >= 10) ok++;
                }
                yield ok;
            }
            case PROJ_SURVIVAL_SUPPLY -> {
                // 累计 12 个生存单位，至少 2 天，至少 2 类来源，每类最多计 9
                var list = rows(c, """
                    SELECT uid, SUBSTRING_INDEX(SUBSTRING_INDEX(source_event, ':', 2), ':', -1) AS cat,
                           SUM(amount) AS amt, COUNT(DISTINCT occurred_day) AS days
                    FROM cct_guild_contribution
                    WHERE task_id=?
                    GROUP BY uid, cat
                    """, wp.taskId());
                Map<String, Integer> totalByUid = new LinkedHashMap<>();
                Map<String, Integer> catsByUid = new LinkedHashMap<>();
                for (var r : list) {
                    String uid = r[0];
                    int capped = Math.min(9, Integer.parseInt(r[2]));
                    totalByUid.merge(uid, capped, Integer::sum);
                    catsByUid.merge(uid, 1, Integer::sum);
                }
                int ok = 0;
                for (var entry : totalByUid.entrySet()) {
                    String uid = entry.getKey();
                    if (entry.getValue() < 12 || catsByUid.getOrDefault(uid, 0) < 2) continue;
                    int distinctDays = Integer.parseInt(one(c,
                        "SELECT COUNT(DISTINCT occurred_day) FROM cct_guild_contribution WHERE task_id=? AND uid=?",
                        wp.taskId(), uid));
                    if (distinctDays >= 2) ok++;
                }
                yield ok;
            }
            case PROJ_PARKOUR_RELAY -> {
                // 累计 >= 15 分且至少 2 天
                var list = rows(c, """
                    SELECT uid, SUM(amount), COUNT(DISTINCT occurred_day)
                    FROM cct_guild_contribution WHERE task_id=? GROUP BY uid
                    """, wp.taskId());
                int ok = 0;
                for (var r : list) {
                    if (Integer.parseInt(r[1]) >= 15 && Integer.parseInt(r[2]) >= 2) ok++;
                }
                yield ok;
            }
            case PROJ_COOP_BUILD -> {
                // 累计 >= 10 个建造单位且分布在至少 3 个不同日期
                var list = rows(c, """
                    SELECT uid, SUM(amount), COUNT(DISTINCT occurred_day)
                    FROM cct_guild_contribution WHERE task_id=? GROUP BY uid
                    """, wp.taskId());
                int ok = 0;
                for (var r : list) {
                    if (Integer.parseInt(r[1]) >= 10 && Integer.parseInt(r[2]) >= 3) ok++;
                }
                yield ok;
            }
            case PROJ_DUEL_SPARRING -> {
                // 完成 10 场公开匹配对局，至少 2 天、至少 3 个不同对手
                var list = rows(c, """
                    SELECT uid, SUM(amount), COUNT(DISTINCT occurred_day),
                           COUNT(DISTINCT SUBSTRING_INDEX(SUBSTRING_INDEX(source_event, ':', 2), ':', -1))
                    FROM cct_guild_contribution WHERE task_id=? GROUP BY uid
                    """, wp.taskId());
                int ok = 0;
                for (var r : list) {
                    if (Integer.parseInt(r[1]) >= 10 && Integer.parseInt(r[2]) >= 2 && Integer.parseInt(r[3]) >= 3) ok++;
                }
                yield ok;
            }
            case PROJ_DAILY_COOP -> {
                // 当周至少 4 天各获得 >= 4 个任意玩法单位
                var list = rows(c, """
                    SELECT uid, COUNT(DISTINCT occurred_day)
                    FROM cct_guild_contribution WHERE task_id=? GROUP BY uid
                    """, wp.taskId());
                int ok = 0;
                for (var r : list) {
                    if (Integer.parseInt(r[1]) >= 4) ok++;
                }
                yield ok;
            }
            default -> 0;
        };
    }

    private static void checkWeeklyWar(Connection c, String gid, LocalDate week, String actorUid, List<String> notices)
        throws SQLException {
        var war = loadSlotForUpdate(c, gid, week, "WEEK", 3);
        if (war == null || war.frozen() || war.stagePaid() > 0) return;
        int projectsDone = Integer.parseInt(one(c, """
            SELECT COUNT(*) FROM cct_guild_period
            WHERE gid=? AND period_start=? AND period_type='WEEK' AND slot IN (1, 2) AND stage_paid>=1
            """, gid, Date.valueOf(week)));
        int dailyTogetherDone = Integer.parseInt(one(c, """
            SELECT COUNT(*) FROM cct_guild_period
            WHERE gid=? AND period_type='DAY' AND slot=1
              AND period_start>=? AND period_start<? AND stage_paid>=2
            """, gid, Date.valueOf(week), Date.valueOf(week.plusDays(7))));
        int progress = Math.min(2, projectsDone) + Math.min(4, dailyTogetherDone);
        update(c, "UPDATE cct_guild_period SET progress=? WHERE task_id=?", progress, war.taskId());
        if (projectsDone >= 2 && dailyTogetherDone >= 4) {
            if (update(c, "UPDATE cct_guild_period SET stage_paid=1 WHERE task_id=? AND stage_paid=0", war.taskId()) == 1) {
                var res = applyGuildReward(c, gid, "war:" + week, 1000, 22, actorUid, "WEEKLY_WAR", "每周会战");
                addLevelNotice(notices, res);
            }
        }
    }

    /**
     * 确保公会当日与本周任务槽位已创建。周一冻结活跃人数 A 与协作门槛 N。
     */
    static void ensureDailyAndWeeklySlots(Connection c, ProgressionConfig cfg, String gid, LocalDate day, LocalDate week)
        throws SQLException {
        // 先检查本周是否已有冻结的 N
        String existingN = one(c, """
            SELECT target_n FROM cct_guild_period
            WHERE gid=? AND period_start=? AND period_type='WEEK' AND slot=1
            """, gid, Date.valueOf(week));
        int active;
        int n;
        if (existingN != null) {
            n = Integer.parseInt(existingN);
            active = Integer.parseInt(one(c, """
                SELECT active_members FROM cct_guild_period
                WHERE gid=? AND period_start=? AND period_type='WEEK' AND slot=1
                """, gid, Date.valueOf(week)));
            String dayCount = one(c, """
                SELECT COUNT(*) FROM cct_guild_period
                WHERE gid=? AND period_start=? AND period_type='DAY' AND slot IN (1, 2)
                """, gid, Date.valueOf(day));
            if ("2".equals(dayCount)) return;
        } else {
            active = computeFrozenActiveMembers(c, gid, week);
            n = ProgressionFormula.guildTargetN(active);
            String defaultSpecial = pickDefaultSpecialProject(c, gid, week);
            insertSlotIfAbsent(c, gid, week, "WEEK", 1, defaultSpecial, active, n, n, cfg.ruleVersion);
            insertSlotIfAbsent(c, gid, week, "WEEK", 2, PROJ_DAILY_COOP, active, n, n, cfg.ruleVersion);
            insertSlotIfAbsent(c, gid, week, "WEEK", 3, WEEKLY_WAR, active, n, 6, cfg.ruleVersion);
        }
        insertSlotIfAbsent(c, gid, day, "DAY", 1, DAILY_TOGETHER, active, n, n, cfg.ruleVersion);
        insertSlotIfAbsent(c, gid, day, "DAY", 2, DAILY_COMMISSION, active, n, 3 * n, cfg.ruleVersion);
    }

    private static int computeFrozenActiveMembers(Connection c, String gid, LocalDate weekStart) throws SQLException {
        // 过去 14 天至少有 2 天有效在线满 30 分钟的当前正式成员数
        LocalDate from = weekStart.minusDays(14);
        String activeStr = one(c, """
            SELECT COUNT(*) FROM (
                SELECT m.uid
                FROM cct_members m
                JOIN cct_activity_period p ON p.uid = m.uid
                WHERE m.gid=? AND m.kind='guild' AND m.role<>'pending'
                  AND p.period_type='DAY' AND p.period_start>=? AND p.period_start<?
                  AND p.metric='online_minutes' AND p.value_num>=30
                GROUP BY m.uid
                HAVING COUNT(DISTINCT p.period_start)>=2
            ) t
            """, gid, Date.valueOf(from), Date.valueOf(weekStart));
        int active = activeStr == null ? 0 : Integer.parseInt(activeStr);
        if (active > 0) return active;
        // 新公会或首周取当前正式成员数
        String formal = one(c, "SELECT COUNT(*) FROM cct_members WHERE gid=? AND kind='guild' AND role<>'pending'", gid);
        return Math.max(1, formal == null ? 1 : Integer.parseInt(formal));
    }

    private static String pickDefaultSpecialProject(Connection c, String gid, LocalDate weekStart) throws SQLException {
        LocalDate prevWeek = weekStart.minusDays(7);
        var prev = rows(c, """
            SELECT template_key, progress FROM cct_guild_period
            WHERE gid=? AND period_start=? AND period_type='WEEK' AND slot IN (1, 2)
              AND template_key<>?
            ORDER BY progress DESC, slot ASC LIMIT 1
            """, gid, Date.valueOf(prevWeek), PROJ_DAILY_COOP);
        if (!prev.isEmpty() && WEEKLY_PROJECTS.contains(prev.getFirst()[0])) {
            return prev.getFirst()[0];
        }
        return PROJ_SURVIVAL_SUPPLY;
    }

    private static void insertSlotIfAbsent(
        Connection c, String gid, LocalDate periodStart, String periodType, int slot,
        String templateKey, int active, int n, int goal, String ruleVersion
    ) throws SQLException {
        String id = UUID.nameUUIDFromBytes((gid + "|" + periodType + "|" + periodStart + "|" + slot).getBytes(StandardCharsets.UTF_8)).toString();
        update(c, """
            INSERT IGNORE INTO cct_guild_period(
                task_id, gid, period_start, period_type, slot, template_key, active_members, target_n, goal, rule_version
            ) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """, id, gid, Date.valueOf(periodStart), periodType, slot, templateKey, active, n, goal, ruleVersion);
    }

    /**
     * 会长/副会长切换本周项目槽位（周一首 24 小时内，且任一项目均未领奖时允许；不允许两槽重复）。
     */
    static String switchWeeklyProject(
        Connection c, ProgressionConfig cfg, String gid, String actorUid, int slot, String newTemplate, Instant now, boolean adminOverride
    ) throws SQLException {
        check(slot == 1 || slot == 2, "只能切换周项目槽位 1 或 2");
        check(isWeeklyProject(newTemplate), "未知的周项目模板");
        LocalDate week = ProgressionFormula.beijingWeekStart(now);
        LocalDate day = ProgressionFormula.beijingDay(now);
        ensureDailyAndWeeklySlots(c, cfg, gid, day, week);

        var slot1 = loadSlotForUpdate(c, gid, week, "WEEK", 1);
        var slot2 = loadSlotForUpdate(c, gid, week, "WEEK", 2);
        check(slot1 != null && slot2 != null, "本周任务尚未初始化");

        if (!adminOverride) {
            Instant windowEnd = ProgressionFormula.beijingWeekStartInstant(week).plusSeconds(cfg.projectSwitchWindowHours * 3600L);
            check(!now.isAfter(windowEnd), "仅周一前 " + cfg.projectSwitchWindowHours + " 小时内允许更换本周项目");
            check(slot1.stagePaid() == 0 && slot2.stagePaid() == 0, "已有周项目领奖，本周组合已锁定");
        } else {
            var target = slot == 1 ? slot1 : slot2;
            check(target.stagePaid() == 0, "已发奖槽位不能更换");
        }

        TaskSnapshot other = slot == 1 ? slot2 : slot1;
        check(!other.templateKey().equals(newTemplate), "两个周项目不能相同");

        TaskSnapshot target = slot == 1 ? slot1 : slot2;
        update(c, "DELETE FROM cct_guild_contribution WHERE task_id=?", target.taskId());
        update(c, "UPDATE cct_guild_period SET template_key=?, progress=0, frozen=0 WHERE task_id=?", newTemplate, target.taskId());
        update(c, "INSERT INTO cct_group_log(gid, uid, action) VALUES(?, ?, ?)",
            gid, actorUid, "project slot " + slot + " -> " + newTemplate);
        return "已将本周项目 " + slot + " 切换为「" + displayName(newTemplate) + "」.";
    }

    /**
     * 公会金库与经验唯一统一写入口（带 business_key 幂等防重、同事务自动升级）。
     */
    static LedgerOutcome applyGuildReward(
        Connection c, String gid, String businessKey, long xpDelta, long coinDelta,
        String actorUid, String kind, String detail
    ) throws SQLException {
        if (c.getAutoCommit()) throw new SQLException("Transaction required");
        var g = rows(c, "SELECT lvl, guild_xp, coins FROM cct_groups WHERE id=? FOR UPDATE", gid);
        check(!g.isEmpty(), "未找到公会");
        int oldLevel = Integer.parseInt(g.getFirst()[0]);
        long oldXp = Long.parseLong(g.getFirst()[1]);
        long oldCoins = Long.parseLong(g.getFirst()[2]);

        long newXp = Math.max(0L, oldXp + xpDelta);
        long newCoins = oldCoins + coinDelta;
        check(newCoins >= 0L, "公会币不足");

        int inserted = update(c, """
            INSERT IGNORE INTO cct_guild_ledger(
                gid, business_key, xp_delta, coin_delta, xp_after, coins_after, actor_uid, kind, detail
            ) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?)
            """, gid, businessKey, xpDelta, coinDelta, newXp, newCoins, actorUid, kind,
            detail == null ? "" : (detail.length() > 128 ? detail.substring(0, 128) : detail));
        if (inserted == 0) {
            return new LedgerOutcome(false, oldLevel, oldLevel, oldXp, oldCoins);
        }

        int newLevel = Math.max(oldLevel, ProgressionFormula.guildLevelForXp(newXp));
        update(c, "UPDATE cct_groups SET guild_xp=?, coins=?, lvl=? WHERE id=?", newXp, newCoins, newLevel, gid);
        if (newLevel > oldLevel) {
            String msg = "&6[公会升级] &a公会已升至 &eLv." + newLevel + " &a！快打开公会菜单查看新解锁的权益与商店商品.";
            update(c, """
                INSERT INTO cct_social_inbox(uid, gid, message, expires)
                SELECT uid, gid, ?, UTC_TIMESTAMP() + INTERVAL 5 MINUTE
                FROM cct_members WHERE gid=? AND role<>'pending'
                """, msg, gid);
        }
        return new LedgerOutcome(true, oldLevel, newLevel, newXp, newCoins);
    }

    /**
     * 管理员设定公会等级：同步设为该级起点经验并记流水；降级不踢人，超额期间招新自动被人数上限拦截。
     */
    static LedgerOutcome adminSetGuildLevel(Connection c, String gid, int targetLevel, String actorUid) throws SQLException {
        check(targetLevel >= 1 && targetLevel <= 10, "等级范围为 1 至 10");
        var g = rows(c, "SELECT lvl, guild_xp, coins FROM cct_groups WHERE id=? FOR UPDATE", gid);
        check(!g.isEmpty(), "未找到公会");
        int oldLevel = Integer.parseInt(g.getFirst()[0]);
        long oldXp = Long.parseLong(g.getFirst()[1]);
        long coins = Long.parseLong(g.getFirst()[2]);
        long targetXp = ProgressionFormula.guildXpForLevel(targetLevel);
        long delta = targetXp - oldXp;

        update(c, "UPDATE cct_groups SET lvl=?, guild_xp=? WHERE id=?", targetLevel, targetXp, gid);
        update(c, """
            INSERT INTO cct_guild_ledger(
                gid, business_key, xp_delta, coin_delta, xp_after, coins_after, actor_uid, kind, detail
            ) VALUES(?, ?, ?, 0, ?, ?, ?, 'ADMIN_SETLEVEL', ?)
            """, gid, "admin-setlevel:" + UUID.randomUUID(), delta, targetXp, coins, actorUid, "setlevel " + targetLevel);
        return new LedgerOutcome(true, oldLevel, targetLevel, targetXp, coins);
    }

    /**
     * 查询某公会当日 + 本周的动态任务板快照（游戏菜单、网页 API、QQ 查询统一共用）。
     */
    static List<TaskSnapshot> currentBoard(Connection c, ProgressionConfig cfg, String gid, Instant now) throws SQLException {
        LocalDate day = ProgressionFormula.beijingDay(now);
        LocalDate week = ProgressionFormula.beijingWeekStart(now);
        ensureDailyAndWeeklySlots(c, cfg, gid, day, week);

        var out = new ArrayList<TaskSnapshot>();
        for (var row : rows(c, """
            SELECT task_id, period_type, slot, template_key, target_n, goal, progress, stage_paid, frozen
            FROM cct_guild_period
            WHERE gid=? AND ((period_type='DAY' AND period_start=?) OR (period_type='WEEK' AND period_start=?))
            ORDER BY FIELD(period_type, 'DAY', 'WEEK'), slot
            """, gid, Date.valueOf(day), Date.valueOf(week))) {
            out.add(toSnapshot(row));
        }
        return out;
    }

    static List<String[]> weeklyLeaderboard(Connection c, String gid, LocalDate week) throws SQLException {
        return rows(c, """
            SELECT p.current_name,
                   COUNT(DISTINCT gc.occurred_day) AS active_days,
                   COALESCE(SUM(gc.amount), 0) AS points,
                   COALESCE(SUM(IF(gc.coop, 1, 0)), 0) AS coop_times
            FROM cct_guild_contribution gc
            JOIN cct_guild_period gp ON gp.task_id = gc.task_id
            JOIN cct_players p ON p.player_uuid = UUID_TO_BIN(gc.uid)
            WHERE gc.gid=? AND gc.uid<>'GUILD_ENTITY_DEDUP'
              AND ((gp.period_type='WEEK' AND gp.period_start=?)
                   OR (gp.period_type='DAY' AND gp.period_start>=? AND gp.period_start<?))
            GROUP BY gc.uid, p.current_name
            ORDER BY active_days DESC, points DESC, coop_times DESC, p.current_name
            LIMIT 20
            """, gid, Date.valueOf(week), Date.valueOf(week), Date.valueOf(week.plusDays(7)));
    }

    private static boolean acquirePeriodLock(Connection c, String uid, String periodType, LocalDate start, String gid)
        throws SQLException {
        Date periodDate = Date.valueOf(start);
        String ownerGid = one(c, """
            SELECT gid FROM cct_guild_membership_lock
            WHERE uid=? AND period_type=? AND period_start=?
            """, uid, periodType, periodDate);
        if (ownerGid != null) {
            return gid.equals(ownerGid);
        }
        update(c, """
            INSERT IGNORE INTO cct_guild_membership_lock(uid, period_type, period_start, gid)
            VALUES(?, ?, ?, ?)
            """, uid, periodType, periodDate, gid);
        ownerGid = one(c, """
            SELECT gid FROM cct_guild_membership_lock
            WHERE uid=? AND period_type=? AND period_start=?
            """, uid, periodType, periodDate);
        return gid.equals(ownerGid);
    }

    private static TaskSnapshot loadSlotForUpdate(Connection c, String gid, LocalDate start, String type, int slot)
        throws SQLException {
        var r = rows(c, """
            SELECT task_id, period_type, slot, template_key, target_n, goal, progress, stage_paid, frozen
            FROM cct_guild_period
            WHERE gid=? AND period_start=? AND period_type=? AND slot=?
            FOR UPDATE
            """, gid, Date.valueOf(start), type, slot);
        return r.isEmpty() ? null : toSnapshot(r.getFirst());
    }

    private static TaskSnapshot toSnapshot(String[] row) {
        String tpl = row[3];
        int xp = switch (tpl) {
            case DAILY_TOGETHER, DAILY_COMMISSION -> 300;
            case WEEKLY_WAR -> 1000;
            default -> 900;
        };
        int coins = switch (tpl) {
            case DAILY_TOGETHER, DAILY_COMMISSION -> 3;
            case WEEKLY_WAR -> 22;
            default -> 18;
        };
        return new TaskSnapshot(
            row[0], row[1], Integer.parseInt(row[2]), tpl, displayName(tpl),
            Integer.parseInt(row[4]), Integer.parseInt(row[5]), Integer.parseInt(row[6]),
            Integer.parseInt(row[7]), xp, coins, CommunityGroups.yes(row[8])
        );
    }

    private static boolean recordContribution(
        Connection c, String taskId, String gid, String uid, String sourceEvent, int amount, boolean coop, LocalDate day
    ) throws SQLException {
        if (one(c, """
            SELECT 1 FROM cct_guild_contribution
            WHERE task_id=? AND uid=? AND source_event=?
            LIMIT 1
            """, taskId, uid, sourceEvent) != null) {
            return false;
        }
        return update(c, """
            INSERT IGNORE INTO cct_guild_contribution(task_id, gid, uid, source_event, amount, coop, occurred_day)
            VALUES(?, ?, ?, ?, ?, ?, ?)
            """, taskId, gid, uid, sourceEvent, amount, coop, Date.valueOf(day)) == 1;
    }

    private static int countDistinctContributors(Connection c, String taskId) throws SQLException {
        return Integer.parseInt(one(c,
            "SELECT COUNT(DISTINCT uid) FROM cct_guild_contribution WHERE task_id=? AND uid<>'GUILD_ENTITY_DEDUP'", taskId));
    }

    private static int sumMemberContribution(Connection c, String taskId, String uid) throws SQLException {
        return Integer.parseInt(one(c,
            "SELECT COALESCE(SUM(amount), 0) FROM cct_guild_contribution WHERE task_id=? AND uid=?", taskId, uid));
    }

    private static int sumTaskContribution(Connection c, String taskId) throws SQLException {
        return Integer.parseInt(one(c,
            "SELECT COALESCE(SUM(amount), 0) FROM cct_guild_contribution WHERE task_id=? AND uid<>'GUILD_ENTITY_DEDUP'", taskId));
    }

    private static void addLevelNotice(List<String> notices, LedgerOutcome res) {
        if (res.applied() && res.newLevel() > res.oldLevel()) {
            notices.add("公会已升至 Lv." + res.newLevel());
        }
    }

    private static Instant parseSqlInstant(String raw, Instant fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        try {
            return Timestamp.valueOf(raw).toInstant();
        } catch (IllegalArgumentException ex) {
            return fallback;
        }
    }
}
