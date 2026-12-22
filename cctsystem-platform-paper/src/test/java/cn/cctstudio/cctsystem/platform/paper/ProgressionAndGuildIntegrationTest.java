package cn.cctstudio.cctsystem.platform.paper;

import cn.cctstudio.cctsystem.points.PointsMutationDisposition;
import cn.cctstudio.cctsystem.storage.mysql.ActivityPoints;
import cn.cctstudio.cctsystem.storage.mysql.PlayerMailbox;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import static cn.cctstudio.cctsystem.platform.paper.CommunityDb.*;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "CCTSYSTEM_TEST_MYSQL_URL", matches = ".+")
class ProgressionAndGuildIntegrationTest {
    Connection c;
    ProgressionConfig liveCfg;
    CommunityGroups groups;

    @BeforeEach
    void setup() throws Exception {
        c = openConnection();
        c.setAutoCommit(false);
        liveCfg = ProgressionConfig.liveDefaults();
        groups = new CommunityGroups(
            List.of(10, 15, 20, 25, 30, 35, 40, 45, 48, 50),
            Map.of(
                "aqua", new CommunityGroups.Style("aqua", 6, 100, "b", "青色"),
                "bold", new CommunityGroups.Style("bold", 8, 300, "fl", "加粗")
            )
        );
        groups.progression = liveCfg;
    }

    @AfterEach
    void teardown() throws Exception {
        if (c != null) {
            c.rollback();
            c.close();
        }
    }

    private Connection openConnection() throws SQLException {
        return DriverManager.getConnection(
            System.getenv("CCTSYSTEM_TEST_MYSQL_URL"),
            System.getenv("CCTSYSTEM_TEST_MYSQL_USER"),
            System.getenv("CCTSYSTEM_TEST_MYSQL_PASSWORD")
        );
    }

    private String user() throws SQLException {
        String id = UUID.randomUUID().toString();
        String name = "u" + id.substring(0, 7);
        update(c, "INSERT INTO cct_players(player_uuid,current_name,normalized_name,first_seen_at,last_seen_at) VALUES(UUID_TO_BIN(?),?,?,NOW(),NOW())",
            id, name, name);
        return id;
    }

    private void grantMvpPlus(String uid) throws SQLException {
        update(c, "INSERT IGNORE INTO cct_membership_tiers(tier_key,display_name,priority,luckperms_group,duration_days,price_points,upgrade_credit_rate_bps,display_material,benefits_json,enabled) VALUES('mvp_plus','MVP+',400,'mvpp',30,10,0,'PAPER',JSON_ARRAY(),1)");
        update(c, "INSERT INTO cct_membership_entitlements(entitlement_id,player_uuid,tier_key,state,starts_at,expires_at,source_type,source_ref,created_by) VALUES(UUID_TO_BIN(UUID()),UUID_TO_BIN(?),'mvp_plus','ACTIVE',UTC_TIMESTAMP()-INTERVAL 1 DAY,UTC_TIMESTAMP()+INTERVAL 1 DAY,'TEST','test','test')", uid);
    }

    private String createGuild(String leaderUid, String name) throws SQLException {
        grantMvpPlus(leaderUid);
        var order = new Purchase(UUID.randomUUID(), UUID.fromString(leaderUid), "guild.create", 50, false, "guild", name);
        reserve(c, order);
        finish(c, order, PointsMutationDisposition.COMPLETED);
        return order.id().toString();
    }

    @Test
    void levelCrossJumpAdminAdjustMigrationAndSafeRollback() throws Exception {
        String u = user();
        // 9,999 -> Lv.1 差 1；+1 -> Lv.2 0；+12,500 -> Lv.3 0
        var m1 = ProgressionEngine.applyPersonalXpDelta(c, liveCfg, u, "e1", "TEST", 9_999, null);
        assertEquals(1, m1.newLevel());
        assertEquals("9999", one(c, "SELECT xp FROM cct_levels WHERE uid=?", u));
        assertEquals("10000", one(c, "SELECT goal FROM cct_levels WHERE uid=?", u));

        var m2 = ProgressionEngine.applyPersonalXpDelta(c, liveCfg, u, "e2", "TEST", 1, null);
        assertEquals(2, m2.newLevel());
        assertEquals("0", one(c, "SELECT xp FROM cct_levels WHERE uid=?", u));
        assertEquals("12500", one(c, "SELECT goal FROM cct_levels WHERE uid=?", u));

        var m3 = ProgressionEngine.applyPersonalXpDelta(c, liveCfg, u, "e3", "TEST", 12_500, null);
        assertEquals(3, m3.newLevel());
        assertEquals("0", one(c, "SELECT xp FROM cct_levels WHERE uid=?", u));

        // 管理员更正至 Lv.4 + 500
        var mAdmin = ProgressionEngine.adminSetLevel(c, liveCfg, u, 4, 500, "op");
        assertEquals(4, mAdmin.newLevel());
        assertEquals(ProgressionFormula.totalXpForLevel(4) + 500, mAdmin.totalXpAfter());

        // 历史迁移：新玩家老数据 200,000 XP（Lv.10，不发放任何里程碑称号）
        String vet = user();
        var entry = new HistoryMigrationService.Entry(vet, "{\"hours\":50}", 150_000, 30_000, 10_000, 10_000, "chk1");
        var b1 = HistoryMigrationService.applyBatch(c, liveCfg, "batch-1", List.of(entry));
        assertEquals(1, b1.applied());
        assertEquals(200_000L, b1.totalXpGranted());
        assertEquals("10", one(c, "SELECT lvl FROM cct_levels WHERE uid=?", vet));
        assertEquals("0", one(c, "SELECT COUNT(*) FROM cct_player_titles WHERE player_uuid=UUID_TO_BIN(?)", vet));
        assertEquals("1", one(c, "SELECT COUNT(*) FROM cct_player_mail WHERE player_uuid=UUID_TO_BIN(?)", vet));

        // 换批次号重跑 -> 因固定防重键 legacy-v1:<uid> 自动跳过
        var b2 = HistoryMigrationService.applyBatch(c, liveCfg, "batch-2", List.of(entry));
        assertEquals(0, b2.applied());
        assertEquals(1, b2.skipped());

        // 迁移后正常获取 60,000 XP（单独已足够 Lv.5）
        ProgressionEngine.applyPersonalXpDelta(c, liveCfg, vet, "post-1", "LIVE", 60_000, null);
        assertEquals("260000", one(c, "SELECT total_xp FROM cct_levels WHERE uid=?", vet));

        // 回滚 batch-1 -> 保留 60,000（Lv.5）
        var rb = HistoryMigrationService.rollbackBatch(c, liveCfg, "batch-1");
        assertEquals(1, rb.rolledBack());
        assertEquals(200_000L, rb.totalXpReverted());
        assertEquals("60000", one(c, "SELECT total_xp FROM cct_levels WHERE uid=?", vet));
        assertEquals("5", one(c, "SELECT lvl FROM cct_levels WHERE uid=?", vet));
    }

    @Test
    void onlineDedupCrossMidnightLateAndBuildDuelCaps() throws Exception {
        String u = user();
        Instant t = Instant.parse("2026-12-14T04:00:00Z"); // 北京时间 12:00

        // 同一分钟转服三次 -> 相同 utc-min 仅计 1 分钟 (40 XP)
        long minKey = t.getEpochSecond() / 60L;
        for (String node : List.of("survival", "parkour", "creative")) {
            ProgressionEngine.processEvent(c, liveCfg,
                ProgressionEngine.ActivityEvent.of(ProgressionEngine.SOURCE_ONLINE_MINUTE, "utc-min:" + minKey,
                    UUID.fromString(u), t, "{\"node\":\"" + node + "\"}"), t);
        }
        assertEquals("40", one(c, "SELECT total_xp FROM cct_levels WHERE uid=?", u));

        // 迟到超过 24 小时 -> REVIEW，不发经验
        var late = ProgressionEngine.processEvent(c, liveCfg,
            ProgressionEngine.ActivityEvent.of(ProgressionEngine.SOURCE_ONLINE_MINUTE, "utc-min:" + (minKey - 2000),
                UUID.fromString(u), t.minusSeconds(25 * 3600), "{\"node\":\"survival\"}"), t);
        assertEquals("REVIEW", late.state());
        assertEquals("40", one(c, "SELECT total_xp FROM cct_levels WHERE uid=?", u));

        // 建造 80 留存坐标 + 10 分钟编辑时段：优先 60 坐标得 1 单位，剩余 20 >= 15 坐标走编辑时段再得 1 单位，共 2 单位
        var buildRes = ProgressionEngine.processEvent(c, liveCfg,
            ProgressionEngine.ActivityEvent.of(ProgressionEngine.SOURCE_BUILD_RETAINED, "b1", UUID.fromString(u), t,
                "{\"coords\":80,\"editMinutes\":10,\"distinctMinutes\":5,\"node\":\"creative\"}"), t);
        assertEquals(2, buildRes.guildUnitsAwarded());
        assertEquals(2000L, buildRes.personalXpAdded());

        // 决斗同对手每日最多 4 场（= 2 单位），第 5、6 场不计
        String opp = user();
        int duelUnits = 0;
        for (int i = 1; i <= 6; i++) {
            var dr = ProgressionEngine.processEvent(c, liveCfg,
                ProgressionEngine.ActivityEvent.of(ProgressionEngine.SOURCE_DUEL_MATCH, "duel-" + i, UUID.fromString(u), t,
                    "{\"opponentUid\":\"" + opp + "\",\"durationSec\":60,\"publicQueue\":true}"), t);
            duelUnits += dr.guildUnitsAwarded();
        }
        assertEquals(2, duelUnits);

        // 影子模式：不发个人经验，只记影子统计
        YamlConfiguration shadowYaml = new YamlConfiguration();
        shadowYaml.set("shadow-mode", true);
        ProgressionConfig shadowCfg = ProgressionConfig.fromYaml(shadowYaml);
        String u2 = user();
        var sh = ProgressionEngine.processEvent(c, shadowCfg,
            ProgressionEngine.ActivityEvent.of(ProgressionEngine.SOURCE_ONLINE_MINUTE, "utc-min:" + minKey,
                UUID.fromString(u2), t, "{\"node\":\"survival\"}"), t);
        assertEquals("SHADOW", sh.state());
        assertEquals(0L, sh.personalXpAdded());
    }

    @Test
    void guildShopPermissionsPriceGuardThemeAndConcurrentRace() throws Exception {
        String leader = user(), deputy = user(), admin = user(), member = user();
        String gid = createGuild(leader, "星海测试" + leader.substring(0, 4));
        for (String u : List.of(deputy, admin, member)) {
            groups.change(c, u, "guild", "join", "星海测试" + leader.substring(0, 4));
            groups.change(c, leader, "guild", "approve", "u" + u.substring(0, 7));
        }
        groups.change(c, leader, "guild", "deputy", "u" + deputy.substring(0, 7));
        groups.change(c, leader, "guild", "admin", "u" + admin.substring(0, 7));
        // 即使给管理员把 permissions 写进 style，依然必须拒绝
        update(c, "UPDATE cct_groups SET lvl=8, coins=500, permissions='invite,kick,notice,approve,style,buy' WHERE id=?", gid);

        assertThrows(Refused.class, () -> groups.change(c, member, "guild", "style", "aqua"));
        assertThrows(Refused.class, () -> groups.change(c, admin, "guild", "style", "aqua"));
        // 占位商品已移除
        assertThrows(Refused.class, () -> groups.change(c, leader, "guild", "buy", "motd_color"));
        assertThrows(Refused.class, () -> groups.change(c, leader, "guild", "buy", "weekly_theme"));

        // 确认时价格不匹配 -> 拒绝
        assertThrows(Refused.class, () -> groups.change(c, deputy, "guild", "style", "aqua 50"));

        // 副会长成功购买 aqua（100 币），余额变 400
        groups.change(c, deputy, "guild", "style", "aqua 100");
        assertEquals("400", one(c, "SELECT coins FROM cct_groups WHERE id=?", gid));

        // 再次切换已购样式免费
        groups.change(c, leader, "guild", "equip", "aqua");
        assertEquals("400", one(c, "SELECT coins FROM cct_groups WHERE id=?", gid));

        // 副会长降职为普通成员后无法再购买
        groups.change(c, leader, "guild", "demote", "u" + deputy.substring(0, 7));
        groups.change(c, leader, "guild", "demote", "u" + deputy.substring(0, 7));
        assertThrows(Refused.class, () -> groups.change(c, deputy, "guild", "style", "bold 300"));
        // 恢复副会长
        groups.change(c, leader, "guild", "deputy", "u" + deputy.substring(0, 7));

        // 解散中禁止购买
        groups.change(c, leader, "guild", "disband", "确认");
        assertThrows(Refused.class, () -> groups.change(c, leader, "guild", "style", "bold 300"));
        groups.change(c, leader, "guild", "cancel", "");

        // 余额不足回滚：不留 cct_group_styles 脏数据
        update(c, "UPDATE cct_groups SET coins=10 WHERE id=?", gid);
        assertThrows(Refused.class, () -> groups.change(c, leader, "guild", "style", "bold 300"));
        assertNull(one(c, "SELECT 1 FROM cct_group_styles WHERE gid=? AND style='bold'", gid));
        assertEquals("10", one(c, "SELECT coins FROM cct_groups WHERE id=?", gid));
    }

    @Test
    void concurrentLeaderAndDeputyBuySameStyleChargesOnce() throws Exception {
        // 真实双连接并发测试：需提交基础夹具，测完彻底清理
        String leader = user(), deputy = user();
        String gName = "并发测试" + leader.substring(0, 4);
        String gid = createGuild(leader, gName);
        groups.change(c, deputy, "guild", "join", gName);
        groups.change(c, leader, "guild", "approve", "u" + deputy.substring(0, 7));
        groups.change(c, leader, "guild", "deputy", "u" + deputy.substring(0, 7));
        update(c, "UPDATE cct_groups SET lvl=8, coins=500 WHERE id=?", gid);
        c.commit();

        try {
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            var pool = Executors.newFixedThreadPool(2);
            AtomicInteger successes = new AtomicInteger();

            Runnable r1 = () -> runConcurrentStyle(leader, ready, go, successes);
            Runnable r2 = () -> runConcurrentStyle(deputy, ready, go, successes);
            var f1 = pool.submit(r1);
            var f2 = pool.submit(r2);
            ready.await();
            go.countDown();
            f1.get();
            f2.get();
            pool.shutdown();

            assertEquals(2, successes.get()); // 一笔扣款成功，一笔已拥有免费切换
            assertEquals("200", one(c, "SELECT coins FROM cct_groups WHERE id=?", gid)); // 500 - 300 = 200，绝不多扣
            assertEquals("1", one(c, "SELECT COUNT(*) FROM cct_guild_ledger WHERE gid=? AND detail='bold'", gid));
        } finally {
            update(c, "DELETE FROM cct_groups WHERE id=?", gid);
            update(c, "DELETE FROM cct_shop_orders WHERE uid IN (?,?)", leader, deputy);
            update(c, "DELETE FROM cct_membership_entitlements WHERE player_uuid=UUID_TO_BIN(?)", leader);
            update(c, "DELETE FROM cct_players WHERE player_uuid IN (UUID_TO_BIN(?), UUID_TO_BIN(?))", leader, deputy);
            c.commit();
        }
    }

    private void runConcurrentStyle(String uid, CountDownLatch ready, CountDownLatch go, AtomicInteger successes) {
        try (Connection conn = openConnection()) {
            conn.setAutoCommit(false);
            ready.countDown();
            go.await();
            groups.change(conn, uid, "guild", "style", "bold 300");
            conn.commit();
            successes.incrementAndGet();
        } catch (Exception ignored) {}
    }

    @Test
    void guildTasksCoopEliteDedupTransferLockAndAutoLevelUp() throws Exception {
        String leader = user(), mate = user();
        String gName = "远征团" + leader.substring(0, 4);
        String gid = createGuild(leader, gName);
        groups.change(c, mate, "guild", "join", gName);
        groups.change(c, leader, "guild", "approve", "u" + mate.substring(0, 7));
        // 设定 mate 已加入 48 小时，满足周项目资格
        update(c, "UPDATE cct_members SET joined_at=UTC_TIMESTAMP(3)-INTERVAL 48 HOUR WHERE uid=?", mate);

        Instant monMorning = Instant.parse("2026-12-14T02:00:00Z"); // 周一 10:00 北京时间
        // 超过周一 24 小时窗口禁止普通切换
        assertThrows(Refused.class, () -> GuildProgressionService.switchWeeklyProject(
            c, liveCfg, gid, leader, 1, GuildProgressionService.PROJ_ELITE_EXPEDITION,
            monMorning.plusSeconds(26 * 3600), false));
        // 周一前 24 小时窗口内成功切换周项目 1 为精英远征
        GuildProgressionService.switchWeeklyProject(
            c, liveCfg, gid, leader, 1, GuildProgressionService.PROJ_ELITE_EXPEDITION, monMorning, false);

        // 两人合打同一只精英怪：各自记个人分，但公会实体去重只计 1 条
        UUID mobUuid = UUID.randomUUID();
        String payload = "{\"entityUuid\":\"" + mobUuid + "\",\"level\":30,\"coop\":true}";
        ProgressionEngine.processEvent(c, liveCfg,
            ProgressionEngine.ActivityEvent.of(ProgressionEngine.SOURCE_SURVIVAL_ELITE_KILL, "elite-kill:" + mobUuid,
                UUID.fromString(leader), monMorning, payload), monMorning);
        ProgressionEngine.processEvent(c, liveCfg,
            ProgressionEngine.ActivityEvent.of(ProgressionEngine.SOURCE_SURVIVAL_ELITE_KILL, "elite-kill:" + mobUuid,
                UUID.fromString(mate), monMorning, payload), monMorning);

        assertEquals("1", one(c, "SELECT COUNT(*) FROM cct_guild_contribution WHERE gid=? AND uid='GUILD_ENTITY_DEDUP'", gid));
        assertEquals("2", one(c, "SELECT COUNT(*) FROM cct_guild_contribution WHERE gid=? AND uid IN (?,?)", gid, leader, mate));

        // 转会测试：mate 退出并加入新公会，同日/同周归属锁归属原公会，不给新公会加进度
        String leader2 = user();
        String gName2 = "新公会" + leader2.substring(0, 4);
        String gid2 = createGuild(leader2, gName2);
        groups.change(c, mate, "guild", "leave", "");
        groups.change(c, mate, "guild", "join", gName2);
        groups.change(c, leader2, "guild", "approve", "u" + mate.substring(0, 7));
        update(c, "UPDATE cct_members SET joined_at=UTC_TIMESTAMP(3)-INTERVAL 48 HOUR WHERE uid=?", mate);

        ProgressionEngine.processEvent(c, liveCfg,
            ProgressionEngine.ActivityEvent.of(ProgressionEngine.SOURCE_PARKOUR_RUN, "run-after-transfer",
                UUID.fromString(mate), monMorning.plusSeconds(60), "{\"mapBase\":\"spiral1\",\"firstEver\":true,\"pbImproved\":false}"),
            monMorning.plusSeconds(60));
        assertEquals("0", one(c, "SELECT COUNT(*) FROM cct_guild_contribution WHERE gid=? AND uid=?", gid2, mate));

        // 自动跨多级：一次注入 35,000 公会经验 -> 直接从 Lv.1 升至 Lv.5，只发一条升级公告
        var up = GuildProgressionService.applyGuildReward(c, gid, "multi-jump", 35_000, 100, leader, "TEST", "test");
        assertEquals(1, up.oldLevel());
        assertEquals(5, up.newLevel());
        assertEquals("5", one(c, "SELECT lvl FROM cct_groups WHERE id=?", gid));
        assertEquals("1", one(c, "SELECT COUNT(*) FROM cct_social_inbox WHERE uid=? AND message LIKE '%Lv.5%'", leader));
    }

    @Test
    void cosmeticStoreWeeklyLimitActivityPointsIsolationAndRefund() throws Exception {
        String u = user();
        UUID uid = UUID.fromString(u);
        // 仅发放 140 活动点券，不够买 3 个三箱包（210）
        ActivityPoints.grant(c, UUID.randomUUID(), uid, ActivityPoints.PURPOSE_COSMETIC_BOX,
            "weekly_test", 140, Instant.now().plusSeconds(28 * 86400L));
        // 即使同时拥有普通限时点券 500，ACTIVITY_ONLY 商品也绝不扣用
        update(c, "INSERT INTO cct_tickets VALUES(UUID(),?,500,500,UTC_TIMESTAMP()+INTERVAL 7 DAY,'test')", u);

        // 游戏买 1 次三箱包（占 3/6 额度，花 70 活动点券）
        var p1 = new Purchase(UUID.randomUUID(), uid, "cosmetics.box_3star_3", 70, false, "MYSTERY_BOX", "3", "default",
            "NORMAL_MYSTERY_BOX_3", POLICY_ACTIVITY_ONLY, "cosmetics_box_3star", 6, 3, "2026-12-v1", "req-1");
        assertEquals(0, reserve(c, p1));
        finish(c, p1, PointsMutationDisposition.COMPLETED);
        assertEquals(70L, ActivityPoints.balance(c, uid, ActivityPoints.PURPOSE_COSMETIC_BOX));
        assertEquals("500", profile(c, u)[3]); // 普通限时点券未动
        assertEquals("NORMAL_MYSTERY_BOX_3", one(c, "SELECT meta FROM cct_mail_attachments WHERE order_id=?", p1.id().toString()));
        assertEquals("PENDING", one(c, "SELECT delivery_state FROM cct_shop_orders WHERE id=?", p1.id().toString()));
        // 免邮件直发验证：automatic=1 且 claimed_at 已自动设置，不出现在玩家手动收件箱中
        assertEquals("1", one(c, "SELECT automatic FROM cct_player_mail WHERE mail_id=UUID_TO_BIN(?)", p1.id().toString()));
        assertNotNull(one(c, "SELECT claimed_at FROM cct_player_mail WHERE mail_id=UUID_TO_BIN(?)", p1.id().toString()));

        // 官网再买 1 次三箱包（占满 6/6 额度，花 70 活动点券）
        var p2 = new Purchase(UUID.randomUUID(), uid, "cosmetics.box_3star_3", 70, false, "MYSTERY_BOX", "3", "default",
            "NORMAL_MYSTERY_BOX_3", POLICY_ACTIVITY_ONLY, "cosmetics_box_3star", 6, 3, "2026-12-v1", "req-2");
        assertEquals(0, reserve(c, p2));
        finish(c, p2, PointsMutationDisposition.COMPLETED);
        assertEquals(0L, ActivityPoints.balance(c, uid, ActivityPoints.PURPOSE_COSMETIC_BOX));

        // 再买 1 个单箱 -> 被周限购 6/6 拦截
        ActivityPoints.grant(c, UUID.randomUUID(), uid, ActivityPoints.PURPOSE_COSMETIC_BOX,
            "weekly_test_2", 100, Instant.now().plusSeconds(28 * 86400L));
        var p3 = new Purchase(UUID.randomUUID(), uid, "cosmetics.box_3star_1", 25, false, "MYSTERY_BOX", "1", "default",
            "NORMAL_MYSTERY_BOX_3", POLICY_ACTIVITY_ONLY, "cosmetics_box_3star", 6, 1, "2026-12-v1", "req-3");
        assertThrows(Refused.class, () -> reserve(c, p3));

        // 测支付失败退款恢复周额度与限时点券
        var dustOrder = new Purchase(UUID.randomUUID(), uid, "cosmetics.dust_200", 100, true, "MYSTERY_DUST", "200", "default",
            null, POLICY_ALLOW_TEMPORARY, "cosmetics_dust_200", 1, 1, "2026-12-v1", "req-dust-1");
        assertEquals(0, reserve(c, dustOrder));
        assertEquals("1", one(c, "SELECT used_count FROM cct_shop_weekly_usage WHERE uid=? AND weekly_group='cosmetics_dust_200'", u));
        finish(c, dustOrder, PointsMutationDisposition.REJECTED);
        assertEquals("0", one(c, "SELECT used_count FROM cct_shop_weekly_usage WHERE uid=? AND weekly_group='cosmetics_dust_200'", u));
        assertEquals("500", profile(c, u)[3]);
        assertEquals("CANCELLED", one(c, "SELECT delivery_state FROM cct_shop_orders WHERE id=?", dustOrder.id().toString()));
    }

    @Test
    void guildRenameAndTagValidationAutoUppercaseAndCooldowns() throws Exception {
        String leader = user(), deputy = user();
        String gName = "星辰公会" + leader.substring(0, 4);
        String gid = createGuild(leader, gName);
        groups.change(c, deputy, "guild", "join", gName);
        groups.change(c, leader, "guild", "approve", "u" + deputy.substring(0, 7));
        groups.change(c, leader, "guild", "deputy", "u" + deputy.substring(0, 7));
        update(c, "UPDATE cct_groups SET lvl=6 WHERE id=?", gid);

        // 创建公会禁止下划线与符号
        String otherLeader = user();
        grantMvpPlus(otherLeader);
        var badCreate = new Purchase(UUID.randomUUID(), UUID.fromString(otherLeader), "guild.create", 50, false, "guild", "Bad_Guild");
        assertThrows(Refused.class, () -> reserve(c, badCreate));

        // 改名权限与字符校验：仅会长可改，禁止符号/下划线/空格/重名
        assertThrows(Refused.class, () -> groups.change(c, deputy, "guild", "rename", "新星公会"));
        assertThrows(Refused.class, () -> groups.change(c, leader, "guild", "rename", "新星_公会"));
        assertThrows(Refused.class, () -> groups.change(c, leader, "guild", "rename", "Star-Club"));
        assertThrows(Refused.class, () -> groups.change(c, leader, "guild", "rename", "A"));
        assertThrows(Refused.class, () -> groups.change(c, leader, "guild", "rename", gName));

        // 合法改名成功，30 天冷却生效
        String nextName = "星耀殿堂" + leader.substring(0, 4);
        groups.change(c, leader, "guild", "rename", nextName);
        assertEquals(nextName, one(c, "SELECT name FROM cct_groups WHERE id=?", gid));
        assertNotNull(one(c, "SELECT renamed_at FROM cct_groups WHERE id=?", gid));
        assertThrows(Refused.class, () -> groups.change(c, leader, "guild", "rename", "二次改名" + leader.substring(0, 4)));

        // 超过 30 天后可再次改名
        update(c, "UPDATE cct_groups SET renamed_at=UTC_TIMESTAMP(3)-INTERVAL 31 DAY WHERE id=?", gid);
        String thirdName = "银河骑士" + leader.substring(0, 4);
        groups.change(c, leader, "guild", "rename", thirdName);
        assertEquals(thirdName, one(c, "SELECT name FROM cct_groups WHERE id=?", gid));

        // 简称校验：纯英文 2-6 位、禁止中文/数字/符号，自动转大写
        assertThrows(Refused.class, () -> groups.change(c, leader, "guild", "tag", "星辰"));
        assertThrows(Refused.class, () -> groups.change(c, leader, "guild", "tag", "CC1"));
        assertThrows(Refused.class, () -> groups.change(c, leader, "guild", "tag", "C_T"));
        assertThrows(Refused.class, () -> groups.change(c, leader, "guild", "tag", "A"));
        assertThrows(Refused.class, () -> groups.change(c, leader, "guild", "tag", "ABCDEFG"));

        // 小写自动转大写，7 天冷却生效
        groups.change(c, leader, "guild", "tag", "cct");
        assertEquals("CCT", one(c, "SELECT tag FROM cct_groups WHERE id=?", gid));
        assertNotNull(one(c, "SELECT tag_changed_at FROM cct_groups WHERE id=?", gid));
        assertThrows(Refused.class, () -> groups.change(c, leader, "guild", "tag", "star"));

        // 超过 7 天后可再次修改简称并转大写
        update(c, "UPDATE cct_groups SET tag_changed_at=UTC_TIMESTAMP(3)-INTERVAL 8 DAY WHERE id=?", gid);
        groups.change(c, leader, "guild", "tag", "Nova");
        assertEquals("NOVA", one(c, "SELECT tag FROM cct_groups WHERE id=?", gid));
    }

    @Test
    void guildInviteToExistingMemberRequiresLeavingFirstAndMailHistoryDelete() throws Exception {
        // 1. 已有公会的成员能收到其他公会邀请，点同意提示先退会，退会后再点同意成功加入
        String leaderA = user(), memberA = user(), leaderB = user();
        String gA = "旧公会" + leaderA.substring(0, 4);
        String gB = "新公会" + leaderB.substring(0, 4);
        createGuild(leaderA, gA);
        createGuild(leaderB, gB);
        groups.change(c, memberA, "guild", "join", gA);
        groups.change(c, leaderA, "guild", "approve", "u" + memberA.substring(0, 7));

        // 另一公会向已有公会的 memberA 发送邀请 -> 成功发送左下角通知
        groups.change(c, leaderB, "guild", "invite", "u" + memberA.substring(0, 7));
        assertEquals("1", one(c, "SELECT COUNT(*) FROM cct_social_inbox WHERE uid=? AND message LIKE ?", memberA, "@guild|" + gB + "|%"));

        // 未退会时点同意 -> 拒绝并提示先退出当前公会，且邀请仍保留
        Refused refused = assertThrows(Refused.class, () -> groups.change(c, memberA, "guild", "accept", gB));
        assertTrue(refused.getMessage().contains("请先退出当前公会"));

        // 退出原公会后再点同意 -> 成功加入新公会
        groups.change(c, memberA, "guild", "leave", "");
        groups.change(c, memberA, "guild", "accept", gB);
        assertEquals(gB, CommunityGroups.group(c, memberA, "guild", false)[11]);

        // 2. 邮件历史保留与手动删除验证（提交夹具以供独立连接的 PlayerMailbox 读写，测完清理）
        String mailUser = user();
        UUID mailUid = UUID.fromString(mailUser);
        c.commit();
        var mailbox = new PlayerMailbox(new cn.cctstudio.cctsystem.storage.mysql.DatabaseAccess() {
            @Override public Connection connection() throws SQLException { return openConnection(); }
            @Override public boolean healthy() { return true; }
        });
        UUID textMailId = UUID.randomUUID();
        UUID rewardMailId = UUID.randomUUID();
        try {
            mailbox.send(textMailId, mailUid, new PlayerMailbox.Draft("纯文字通知", "这是一封历史测试邮件", null, List.of()), "系统");
            mailbox.send(rewardMailId, mailUid, new PlayerMailbox.Draft("附件奖励", "内含点券", null,
                List.of(new PlayerMailbox.Reward(PlayerMailbox.RewardType.POINTS, 10, null))), "系统");

            assertEquals(2, mailbox.inboxCount(mailUid));
            assertEquals(2, mailbox.inbox(mailUid, 0, 27).totalMails());

            // 阅读纯文字邮件后：未读红点降为 1，但邮件箱仍保留 2 封（可随时复查历史）
            assertTrue(mailbox.read(mailUid, textMailId).isPresent());
            assertEquals(1, mailbox.inboxCount(mailUid));
            assertEquals(2, mailbox.inbox(mailUid, 0, 27).totalMails());

            // 未领取附件的邮件禁止删除
            assertFalse(mailbox.delete(mailUid, rewardMailId));

            // 领取附件后再看：未读/待领数归 0，历史仍保留 2 封
            assertTrue(mailbox.claim(mailUid, rewardMailId).isPresent());
            assertEquals(0, mailbox.inboxCount(mailUid));
            assertEquals(2, mailbox.inbox(mailUid, 0, 27).totalMails());

            // 手动删除 1 封后剩 1 封；一键清理已阅历史后归 0
            assertTrue(mailbox.delete(mailUid, textMailId));
            assertEquals(1, mailbox.inbox(mailUid, 0, 27).totalMails());
            assertEquals(1, mailbox.deleteRead(mailUid));
            assertEquals(0, mailbox.inbox(mailUid, 0, 27).totalMails());
        } finally {
            update(c, "DELETE FROM cct_player_mail WHERE player_uuid=UUID_TO_BIN(?)", mailUser);
            update(c, "DELETE FROM cct_social_inbox WHERE uid IN (?,?,?)", leaderA, memberA, leaderB);
            update(c, "DELETE FROM cct_groups WHERE name IN (?,?)", gA, gB);
            update(c, "DELETE FROM cct_shop_orders WHERE uid IN (?,?,?)", leaderA, memberA, leaderB);
            update(c, "DELETE FROM cct_membership_entitlements WHERE player_uuid IN (UUID_TO_BIN(?),UUID_TO_BIN(?))", leaderA, leaderB);
            update(c, "DELETE FROM cct_players WHERE player_uuid IN (UUID_TO_BIN(?),UUID_TO_BIN(?),UUID_TO_BIN(?),UUID_TO_BIN(?))",
                leaderA, memberA, leaderB, mailUser);
            c.commit();
        }
    }
}
