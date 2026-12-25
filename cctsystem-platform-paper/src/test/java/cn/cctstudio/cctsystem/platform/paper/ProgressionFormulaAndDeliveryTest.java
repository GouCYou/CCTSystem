package cn.cctstudio.cctsystem.platform.paper;

import cn.cctstudio.cctsystem.core.concurrent.PlatformTaskExecutor;
import cn.cctstudio.cctsystem.storage.mysql.PlayerMailbox;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ProgressionFormulaAndDeliveryTest {

    @Test
    void personalLevelBoundariesAndHighLevels() {
        var s0 = ProgressionFormula.project(0);
        assertEquals(1, s0.level());
        assertEquals(0, s0.xpInLevel());
        assertEquals(10_000, s0.goalForNext());

        var s9999 = ProgressionFormula.project(9_999);
        assertEquals(1, s9999.level());
        assertEquals(9_999, s9999.xpInLevel());
        assertEquals(10_000, s9999.goalForNext());

        var s10000 = ProgressionFormula.project(10_000);
        assertEquals(2, s10000.level());
        assertEquals(0, s10000.xpInLevel());
        assertEquals(12_500, s10000.goalForNext());

        var s22500 = ProgressionFormula.project(22_500);
        assertEquals(3, s22500.level());
        assertEquals(0, s22500.xpInLevel());
        assertEquals(15_000, s22500.goalForNext());

        int[] targets = {5, 10, 25, 50, 100, 150, 250, 300};
        long[] expected = {55_000L, 180_000L, 930_000L, 3_430_000L, 13_117_500L, 29_055_000L, 79_680_000L, 114_367_500L};
        for (int i = 0; i < targets.length; i++) {
            assertEquals(expected[i], ProgressionFormula.totalXpForLevel(targets[i]));
            assertEquals(targets[i], ProgressionFormula.levelForTotalXp(expected[i]));
            assertEquals(targets[i] - 1, ProgressionFormula.levelForTotalXp(expected[i] - 1));
            var st = ProgressionFormula.project(expected[i]);
            assertEquals(0, st.xpInLevel());
            assertEquals(ProgressionFormula.xpForNextLevel(targets[i]), st.goalForNext());
        }
    }

    @Test
    void guildLevelThresholdsAndTargetN() {
        assertEquals(1, ProgressionFormula.guildLevelForXp(0));
        assertEquals(1, ProgressionFormula.guildLevelForXp(2_999));
        assertEquals(2, ProgressionFormula.guildLevelForXp(3_000));
        assertEquals(5, ProgressionFormula.guildLevelForXp(30_000));
        assertEquals(10, ProgressionFormula.guildLevelForXp(200_000));
        assertEquals(10, ProgressionFormula.guildLevelForXp(999_999));

        assertEquals(2, ProgressionFormula.guildTargetN(1));
        assertEquals(2, ProgressionFormula.guildTargetN(4));
        assertEquals(3, ProgressionFormula.guildTargetN(7));
        assertEquals(4, ProgressionFormula.guildTargetN(10));
        assertEquals(6, ProgressionFormula.guildTargetN(18));
        assertEquals(6, ProgressionFormula.guildTargetN(50));
    }

    @Test
    void beijingPeriodBoundariesAndLateness() {
        // 北京时间 2026-12-13 23:59:59（周日）= UTC 2026-12-13T15:59:59Z
        Instant sunEnd = Instant.parse("2026-12-13T15:59:59Z");
        // 北京时间 2026-12-14 00:00:00（周一）= UTC 2026-12-13T16:00:00Z
        Instant monStart = Instant.parse("2026-12-13T16:00:00Z");

        assertEquals(LocalDate.of(2026, 12, 13), ProgressionFormula.beijingDay(sunEnd));
        assertEquals(LocalDate.of(2026, 12, 7), ProgressionFormula.beijingWeekStart(sunEnd));

        assertEquals(LocalDate.of(2026, 12, 14), ProgressionFormula.beijingDay(monStart));
        assertEquals(LocalDate.of(2026, 12, 14), ProgressionFormula.beijingWeekStart(monStart));

        assertFalse(ProgressionFormula.isLate(monStart.minusSeconds(24 * 3600), monStart, 24));
        assertTrue(ProgressionFormula.isLate(monStart.minusSeconds(24 * 3600 + 1), monStart, 24));
    }

    @Test
    void activeSamplingFiltersAfkAndTwoBlockOscillation() {
        ProgressionConfig cfg = ProgressionConfig.liveDefaults();
        long now = 1_000_000L;

        // 1. 90 秒内有有效操作 -> 活跃
        var sAction = new ActivityTracker.Session();
        sAction.lastActionMs = now - 30_000L;
        assertTrue(ActivityTracker.isActiveSample(sAction, now, cfg));

        // 2. 两点规律往返（3 次移动但仅 2 个不同方块）-> 不活跃
        var sPingPong = new ActivityTracker.Session();
        sPingPong.samples.add(new ActivityTracker.BlockSample(now - 40_000L, "w", 0, 64, 0, true));
        sPingPong.samples.add(new ActivityTracker.BlockSample(now - 30_000L, "w", 1, 64, 0, true));
        sPingPong.samples.add(new ActivityTracker.BlockSample(now - 20_000L, "w", 0, 64, 0, true));
        sPingPong.samples.add(new ActivityTracker.BlockSample(now - 10_000L, "w", 1, 64, 0, true));
        assertFalse(ActivityTracker.isActiveSample(sPingPong, now, cfg));

        // 3. 3 次自主位移且覆盖 3 个不同方块 -> 活跃
        var sWalk = new ActivityTracker.Session();
        sWalk.samples.add(new ActivityTracker.BlockSample(now - 30_000L, "w", 0, 64, 0, true));
        sWalk.samples.add(new ActivityTracker.BlockSample(now - 20_000L, "w", 1, 64, 0, true));
        sWalk.samples.add(new ActivityTracker.BlockSample(now - 10_000L, "w", 2, 64, 0, true));
        assertTrue(ActivityTracker.isActiveSample(sWalk, now, cfg));
    }

    @Test
    void gadgetsDeliveryVerificationScenarios() {
        UUID player = UUID.randomUUID();
        var immediateTasks = new ImmediateTaskExecutor();

        // 场景 A: 玩家未加载 -> 退回 PENDING
        var notReadyOps = new MockGadgetsOps(false, false);
        var bridgeA = new GadgetsMenuBridge(null, immediateTasks, notReadyOps);
        bridgeA.verifyMaxAttempts = 2;
        assertEquals(PlayerMailbox.Status.PENDING,
            bridgeA.deliver(player, new PlayerMailbox.Reward(PlayerMailbox.RewardType.MYSTERY_DUST, 50, null)).toCompletableFuture().join());

        // 场景 B: 尘正常到账 -> DELIVERED
        var dustOkOps = new MockGadgetsOps(true, true);
        var bridgeB = new GadgetsMenuBridge(null, immediateTasks, dustOkOps);
        bridgeB.verifyMaxAttempts = 2;
        assertEquals(PlayerMailbox.Status.DELIVERED,
            bridgeB.deliver(player, new PlayerMailbox.Reward(PlayerMailbox.RewardType.MYSTERY_DUST, 50, null)).toCompletableFuture().join());
        assertEquals(50, dustOkOps.dust);

        // 场景 C: 发放后玩家掉线 -> REVIEW（绝不退回 PENDING 自动重发）
        var disconnectOps = new MockGadgetsOps(true, true);
        disconnectOps.dropAfterMutation = true;
        var bridgeC = new GadgetsMenuBridge(null, immediateTasks, disconnectOps);
        bridgeC.verifyMaxAttempts = 2;
        assertEquals(PlayerMailbox.Status.REVIEW,
            bridgeC.deliver(player, new PlayerMailbox.Reward(PlayerMailbox.RewardType.MYSTERY_DUST, 50, null)).toCompletableFuture().join());

        // 场景 D: 五星箱正常新增 3 个且免权限限制、战利品非空 -> DELIVERED
        var boxOkOps = new MockGadgetsOps(true, true);
        var bridgeD = new GadgetsMenuBridge(null, immediateTasks, boxOkOps);
        bridgeD.verifyMaxAttempts = 2;
        assertEquals(PlayerMailbox.Status.DELIVERED,
            bridgeD.deliver(player, new PlayerMailbox.Reward(PlayerMailbox.RewardType.MYSTERY_BOX, 3, null, "NORMAL_MYSTERY_BOX_5"))
                .toCompletableFuture().join());
        assertEquals(3, boxOkOps.boxes.size());
        assertFalse(boxOkOps.lastRequirePerm);

        // 场景 E: 部分到账（要求 3 个但只到 2 个）-> REVIEW
        var partialOps = new MockGadgetsOps(true, true);
        partialOps.deliverShortBy = 1;
        var bridgeE = new GadgetsMenuBridge(null, immediateTasks, partialOps);
        bridgeE.verifyMaxAttempts = 2;
        assertEquals(PlayerMailbox.Status.REVIEW,
            bridgeE.deliver(player, new PlayerMailbox.Reward(PlayerMailbox.RewardType.MYSTERY_BOX, 3, null, "NORMAL_MYSTERY_BOX_3"))
                .toCompletableFuture().join());

        // 场景 F: 空战利品箱 -> REVIEW
        var emptyLootOps = new MockGadgetsOps(true, true);
        emptyLootOps.lootCountPerBox = 0;
        var bridgeF = new GadgetsMenuBridge(null, immediateTasks, emptyLootOps);
        bridgeF.verifyMaxAttempts = 2;
        assertEquals(PlayerMailbox.Status.REVIEW,
            bridgeF.deliver(player, new PlayerMailbox.Reward(PlayerMailbox.RewardType.MYSTERY_BOX, 1, null, "NORMAL_MYSTERY_BOX_5"))
                .toCompletableFuture().join());

        // 场景 G: 神秘礼物正常到账 -> DELIVERED
        var giftOkOps = new MockGadgetsOps(true, true);
        var bridgeG = new GadgetsMenuBridge(null, immediateTasks, giftOkOps);
        bridgeG.verifyMaxAttempts = 2;
        assertEquals(PlayerMailbox.Status.DELIVERED,
            bridgeG.deliver(player, new PlayerMailbox.Reward(PlayerMailbox.RewardType.MYSTERY_GIFT, 3, null))
                .toCompletableFuture().join());
        assertEquals(3, giftOkOps.gifts);

        // 场景 H: 神秘礼物发放后玩家掉线 -> REVIEW（绝不退回 PENDING 自动重发）
        var giftDropOps = new MockGadgetsOps(true, true);
        giftDropOps.dropAfterMutation = true;
        var bridgeH = new GadgetsMenuBridge(null, immediateTasks, giftDropOps);
        bridgeH.verifyMaxAttempts = 2;
        assertEquals(PlayerMailbox.Status.REVIEW,
            bridgeH.deliver(player, new PlayerMailbox.Reward(PlayerMailbox.RewardType.MYSTERY_GIFT, 1, null))
                .toCompletableFuture().join());

        // 场景 I: 神秘礼物部分到账 -> REVIEW
        var giftShortOps = new MockGadgetsOps(true, true);
        giftShortOps.deliverShortBy = 1;
        var bridgeI = new GadgetsMenuBridge(null, immediateTasks, giftShortOps);
        bridgeI.verifyMaxAttempts = 2;
        assertEquals(PlayerMailbox.Status.REVIEW,
            bridgeI.deliver(player, new PlayerMailbox.Reward(PlayerMailbox.RewardType.MYSTERY_GIFT, 3, null))
                .toCompletableFuture().join());

        // 场景 J: 玩家未就绪 -> PENDING
        assertEquals(PlayerMailbox.Status.PENDING,
            bridgeA.deliver(player, new PlayerMailbox.Reward(PlayerMailbox.RewardType.MYSTERY_GIFT, 1, null))
                .toCompletableFuture().join());
        assertEquals("3 个神秘礼物", new PlayerMailbox.Reward(PlayerMailbox.RewardType.MYSTERY_GIFT, 3, null).display());

        // 场景 K: 赠送神秘礼物（扣减 1 份 + 统计 +1；不足时返回 INSUFFICIENT；退还 1 份；接收者到账 5 个 GIFTED_MYSTERY_BOX_*）
        var sendOps = new MockGadgetsOps(true, true);
        sendOps.gifts = 1;
        var bridgeSend = new GadgetsMenuBridge(null, immediateTasks, sendOps);
        bridgeSend.verifyMaxAttempts = 2;
        assertEquals(GadgetsMenuBridge.ConsumeResult.OK, bridgeSend.consumeGiftPack(player).toCompletableFuture().join());
        assertEquals(0, sendOps.gifts);
        assertEquals(1, sendOps.giftSent);
        assertEquals(GadgetsMenuBridge.ConsumeResult.INSUFFICIENT, bridgeSend.consumeGiftPack(player).toCompletableFuture().join());
        assertTrue(bridgeSend.refundGiftPack(player).toCompletableFuture().join());
        assertEquals(1, sendOps.gifts);

        var recvOps = new MockGadgetsOps(true, true);
        var bridgeRecv = new GadgetsMenuBridge(null, immediateTasks, recvOps);
        bridgeRecv.verifyMaxAttempts = 2;
        assertEquals(PlayerMailbox.Status.DELIVERED,
            bridgeRecv.deliver(player, new PlayerMailbox.Reward(PlayerMailbox.RewardType.GIFTED_BOX_PACK, 1, null, "GouC"))
                .toCompletableFuture().join());
        assertEquals(5, recvOps.boxes.size());
        assertEquals(1, recvOps.giftReceived);
        assertTrue(recvOps.boxes.stream().allMatch(b -> b.type().startsWith("GIFTED_MYSTERY_BOX_")));
        assertEquals("5 个赠礼神秘箱", new PlayerMailbox.Reward(PlayerMailbox.RewardType.GIFTED_BOX_PACK, 1, null, "GouC").display());
    }

    @Test
    void guildProgressBarAndCenteredStoreLayout() {
        // 2 个专区居中对称 -> 21, 23；3 个专区居中对称 -> 20, 22, 24
        assertArrayEquals(new int[]{21, 23}, CommunityMenus.shopSlots(new int[]{-1, -1}));
        assertArrayEquals(new int[]{20, 22, 24}, CommunityMenus.shopSlots(new int[]{-1, -1, -1}));

        // 公会进度条：Lv.1 0/3000 -> 0 格；1500/3000 -> 8 格；Lv.10 满级 -> 16 格
        String bar0 = CommunityMenus.guildBar(1, 0);
        assertTrue(bar0.contains("&8[&a&7■■■■■■■■■■■■■■■■&8]"));
        assertTrue(bar0.contains("&b0 &7/ &b3000"));
        assertEquals("距下一级还需 &63000 &7经验", CommunityMenus.guildProgress(1, 0));

        String barHalf = CommunityMenus.guildBar(1, 1500);
        assertTrue(barHalf.contains("&8[&a■■■■■■■■&7■■■■■■■■&8]"));
        assertEquals("距下一级还需 &61500 &7经验", CommunityMenus.guildProgress(1, 1500));

        String barMax = CommunityMenus.guildBar(10, 250_000);
        assertTrue(barMax.contains("■■■■■■■■■■■■■■■■"));
        assertTrue(barMax.contains("已满级"));
        assertEquals("已达到最高公会等级", CommunityMenus.guildProgress(10, 250_000));

        // RankGate 中文职级显示与 PaperTitleService 一致
        assertEquals("&2[志愿者]", RankGate.label("helper"));
        assertEquals("&6[客服]", RankGate.label("mod"));
        assertEquals("&c[管理员]", RankGate.label("admin"));
        assertEquals("&4[服主]", RankGate.label("owner"));
    }

    @Test
    void retryableLockFailureClassification() {
        assertTrue(CommunityDb.isRetryableLockFailure(new java.sql.SQLException("Deadlock", "40001", 1213)));
        assertTrue(CommunityDb.isRetryableLockFailure(new java.sql.SQLException("Lock wait timeout", "HY000", 1205)));
        assertTrue(CommunityDb.isRetryableLockFailure(new java.util.concurrent.CompletionException(
            new java.sql.SQLException("Serialization failure", "40001", 0))));
        assertFalse(CommunityDb.isRetryableLockFailure(new java.sql.SQLException("Duplicate entry", "23000", 1062)));
        assertFalse(CommunityDb.isRetryableLockFailure(new IllegalStateException("other")));
    }

    private static final class ImmediateTaskExecutor implements PlatformTaskExecutor {
        @Override
        public <T> CompletableFuture<T> callMain(Callable<T> task) {
            try { return CompletableFuture.completedFuture(task.call()); }
            catch (Exception ex) { return CompletableFuture.failedFuture(ex); }
        }
        @Override public boolean isMainThread() { return true; }
        @Override public Executor asyncExecutor() { return Runnable::run; }
    }

    private static final class MockGadgetsOps implements GadgetsMenuBridge.Operations {
        boolean pluginReady;
        boolean playerReady;
        boolean dropAfterMutation;
        int deliverShortBy;
        int lootCountPerBox = 7;
        int dust = 0;
        int gifts = 0;
        int giftSent = 0;
        int giftReceived = 0;
        boolean lastRequirePerm = true;
        final AtomicInteger seq = new AtomicInteger();
        final List<GadgetsMenuBridge.BoxSnapshot> boxes = new ArrayList<>();

        MockGadgetsOps(boolean pluginReady, boolean playerReady) {
            this.pluginReady = pluginReady;
            this.playerReady = playerReady;
        }

        @Override public boolean isPluginReady() { return pluginReady; }
        @Override public boolean isPlayerReady(UUID playerUuid) { return playerReady; }
        @Override public Integer getMysteryDust(UUID playerUuid) { return dust; }
        @Override public boolean addMysteryDust(UUID playerUuid, int amount) {
            dust += amount;
            if (dropAfterMutation) playerReady = false;
            return true;
        }
        @Override public Integer getGiftPacks(UUID playerUuid) { return gifts; }
        @Override public boolean addGiftPacks(UUID playerUuid, int amount) {
            gifts += Math.max(0, amount - deliverShortBy);
            if (dropAfterMutation) playerReady = false;
            return true;
        }
        @Override public boolean removeGiftPacks(UUID playerUuid, int amount) {
            if (gifts < amount) return false;
            gifts -= amount;
            return true;
        }
        @Override public boolean addGiftSent(UUID playerUuid, int amount) {
            giftSent += amount;
            return true;
        }
        @Override public boolean addGiftReceived(UUID playerUuid, int amount) {
            giftReceived += amount;
            return true;
        }
        @Override public List<GadgetsMenuBridge.BoxSnapshot> getMysteryBoxes(UUID playerUuid) {
            return List.copyOf(boxes);
        }
        @Override public boolean giveMysteryBoxes(UUID playerUuid, String boxType, Long expiryDate, boolean requirePerm, String details, int amount) {
            this.lastRequirePerm = requirePerm;
            int actual = Math.max(0, amount - deliverShortBy);
            for (int i = 0; i < actual; i++) {
                boxes.add(new GadgetsMenuBridge.BoxSnapshot("box-" + seq.incrementAndGet(), boxType, expiryDate, lootCountPerBox));
            }
            if (dropAfterMutation) playerReady = false;
            return true;
        }
    }
}
