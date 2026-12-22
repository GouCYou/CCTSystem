package cn.cctstudio.cctsystem.platform.paper;

import java.math.BigInteger;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;
import java.util.List;

/**
 * 全服个人等级与公会等级纯数学公式及北京时间周期计算。
 * <p>个人等级：1 级起步，升下一级需要 10,000 + 2,500 * (L - 1)，
 * 到 L 级累计经验 T(L) = 1,250 * (L - 1) * (L + 6)。
 */
final class ProgressionFormula {
    static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    static final long BASE_STEP_XP = 10_000L;
    static final long INCREMENT_XP = 2_500L;

    static final long[] GUILD_THRESHOLDS = {
        0L,        // Lv.1
        3_000L,    // Lv.2
        9_000L,    // Lv.3
        18_000L,   // Lv.4
        30_000L,   // Lv.5
        48_000L,   // Lv.6
        72_000L,   // Lv.7
        104_000L,  // Lv.8
        146_000L,  // Lv.9
        200_000L   // Lv.10
    };
    static final int GUILD_MAX_LEVEL = GUILD_THRESHOLDS.length;

    private ProgressionFormula() {}

    record LevelState(int level, long xpInLevel, long goalForNext, long totalXp) {}

    /** 到达 level 级所需累计总经验 T(L) = 1250 * (L - 1) * (L + 6)。 */
    static long totalXpForLevel(int level) {
        if (level <= 1) return 0L;
        long l = level;
        return 1250L * (l - 1L) * (l + 6L);
    }

    /** 从 level 级升到 level + 1 级所需单级经验。 */
    static long xpForNextLevel(int level) {
        long l = Math.max(1, level);
        return BASE_STEP_XP + INCREMENT_XP * (l - 1L);
    }

    /**
     * 取满足 T(L) <= totalXp 的最大正整数 L，并使用精确整数边界校正。
     */
    static int levelForTotalXp(long totalXp) {
        if (totalXp <= 0L) return 1;
        BigInteger q = BigInteger.valueOf(totalXp / 1250L);
        BigInteger disc = BigInteger.valueOf(49L).add(q.shiftLeft(2));
        BigInteger root = disc.sqrt();
        int level = root.subtract(BigInteger.valueOf(7L)).shiftRight(1).intValueExact() + 1;
        if (level < 1) level = 1;
        while (level > 1 && totalXpForLevel(level) > totalXp) level--;
        while (totalXpForLevel(level + 1) <= totalXp) level++;
        return level;
    }

    static LevelState project(long totalXp) {
        long safeTotal = Math.max(0L, totalXp);
        int level = levelForTotalXp(safeTotal);
        long base = totalXpForLevel(level);
        long goal = xpForNextLevel(level);
        return new LevelState(level, safeTotal - base, goal, safeTotal);
    }

    /** 历史遗留 (lvl, xp) 还原为近似累计经验，用于老数据兼容迁移。 */
    static long legacyTotalXp(int level, long xpInLevel) {
        return Math.max(0L, totalXpForLevel(Math.max(1, level)) + Math.max(0L, xpInLevel));
    }

    static int guildLevelForXp(long guildXp) {
        long safe = Math.max(0L, guildXp);
        int level = 1;
        for (int i = 1; i < GUILD_THRESHOLDS.length; i++) {
            if (safe >= GUILD_THRESHOLDS[i]) level = i + 1;
            else break;
        }
        return level;
    }

    static long guildXpForLevel(int level) {
        int clamped = Math.clamp(level, 1, GUILD_THRESHOLDS.length);
        return GUILD_THRESHOLDS[clamped - 1];
    }

    static int guildTargetN(int activeMembers) {
        int a = Math.max(1, activeMembers);
        int ceil = (a + 2) / 3;
        return Math.min(6, Math.max(2, ceil));
    }

    static LocalDate beijingDay(Instant instant) {
        return instant.atZone(BEIJING).toLocalDate();
    }

    static LocalDate beijingWeekStart(Instant instant) {
        return beijingDay(instant).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
    }

    static Instant beijingWeekStartInstant(LocalDate weekStart) {
        return weekStart.atStartOfDay(BEIJING).toInstant();
    }

    static boolean isLate(Instant occurredAt, Instant now, int maxHours) {
        if (occurredAt == null || now == null) return false;
        return Duration.between(occurredAt, now).compareTo(Duration.ofHours(Math.max(1, maxHours))) > 0;
    }
}
