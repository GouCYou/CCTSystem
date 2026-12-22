package cn.cctstudio.cctsystem.platform.paper;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.LocalDate;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;

final class SurvivalDailyFlightTest {

    @Test
    void resetsOnFirstGrantAndNewBeijingDay() {
        LocalDate day1 = LocalDate.of(2026, 12, 15);
        LocalDate day2 = LocalDate.of(2026, 12, 16);

        var first = SurvivalDailyFlight.decide(day1, 1000, null, 0);
        assertEquals(SurvivalDailyFlight.Action.RESET, first.action());
        assertEquals(1000, first.targetQuota());

        var sameDay = SurvivalDailyFlight.decide(day1, 1000, day1, 1000);
        assertEquals(SurvivalDailyFlight.Action.NONE, sameDay.action());

        var nextDay = SurvivalDailyFlight.decide(day2, 1000, day1, 1000);
        assertEquals(SurvivalDailyFlight.Action.RESET, nextDay.action());
        assertEquals(1000, nextDay.targetQuota());
    }

    @Test
    void topsUpDifferenceWhenUpgradedSameDayWithoutAllowingDowngradeRefill() {
        LocalDate today = LocalDate.of(2026, 12, 15);

        var upgrade = SurvivalDailyFlight.decide(today, 5000, today, 1000);
        assertEquals(SurvivalDailyFlight.Action.UPGRADE, upgrade.action());
        assertEquals(4000, upgrade.delta());
        assertEquals(5000, upgrade.targetQuota());

        var repeated = SurvivalDailyFlight.decide(today, 5000, today, 5000);
        assertEquals(SurvivalDailyFlight.Action.NONE, repeated.action());

        var downgraded = SurvivalDailyFlight.decide(today, 1000, today, 5000);
        assertEquals(SurvivalDailyFlight.Action.NONE, downgraded.action());
    }

    @Test
    void resolvesQuotaByPermissionPriority() {
        assertEquals(0, SurvivalDailyFlight.resolveQuota(true, true, true, 1000, 5000));
        assertEquals(5000, SurvivalDailyFlight.resolveQuota(false, true, true, 1000, 5000));
        assertEquals(1000, SurvivalDailyFlight.resolveQuota(false, false, true, 1000, 5000));
        assertEquals(0, SurvivalDailyFlight.resolveQuota(false, false, false, 1000, 5000));
    }

    @Test
    void fallsBackToBeijingZoneOnInvalidConfig() {
        assertEquals(ZoneId.of("Asia/Shanghai"), SurvivalDailyFlight.parseZone(null));
        assertEquals(ZoneId.of("Asia/Shanghai"), SurvivalDailyFlight.parseZone("Invalid/Zone"));
        assertEquals(ZoneId.of("Asia/Shanghai"), SurvivalDailyFlight.parseZone("Asia/Shanghai"));
    }
}
