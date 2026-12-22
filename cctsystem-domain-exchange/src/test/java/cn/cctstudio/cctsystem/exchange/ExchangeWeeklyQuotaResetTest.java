package cn.cctstudio.cctsystem.exchange;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.cctstudio.cctsystem.identity.UuidBinary;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class ExchangeWeeklyQuotaResetTest {
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    @Test
    void resetPlayerClearsOnlyCurrentWeekCompletedPointsAndKeepsNextMondayReset() throws Exception {
        UUID playerA = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID playerB = UUID.fromString("22222222-2222-2222-2222-222222222222");
        LocalDate currentWeek = LocalDate.parse("2026-12-14");
        LocalDate lastWeek = LocalDate.parse("2026-12-07");
        Instant wednesday = Instant.parse("2026-12-16T07:45:00Z"); // 2026-12-16 15:45 Asia/Shanghai
        Instant expectedNextMonday = Instant.parse("2026-12-20T16:00:00Z"); // 2026-12-21 00:00 Asia/Shanghai

        List<UsageRow> table = new ArrayList<>(List.of(
            new UsageRow(playerA, currentWeek, "global", 300, 15, 2),
            new UsageRow(playerA, lastWeek, "global", 200, 0, 1),
            new UsageRow(playerB, currentWeek, "global", 180, 0, 1)
        ));
        Connection connection = fakeConnection(table);

        ExchangeQuotaResetResult result = ExchangeWeeklyQuotaReset.resetPlayer(connection, playerA, wednesday, SHANGHAI);

        assertEquals(currentWeek, result.weekStart());
        assertEquals(expectedNextMonday, result.nextResetAt());
        assertEquals(1, result.affectedPlayers());
        assertEquals(300, result.clearedPoints());

        // Player A current week completed cleared, reserved preserved, version incremented
        assertEquals(0, table.get(0).completed);
        assertEquals(15, table.get(0).reserved);
        assertEquals(3, table.get(0).version);
        // Player A previous week untouched
        assertEquals(200, table.get(1).completed);
        // Player B current week untouched
        assertEquals(180, table.get(2).completed);
    }

    @Test
    void resetAllClearsAllCurrentWeekCompletedPointsWithoutTouchingHistoryOrReservations() throws Exception {
        UUID playerA = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID playerB = UUID.fromString("22222222-2222-2222-2222-222222222222");
        LocalDate currentWeek = LocalDate.parse("2026-12-14");
        LocalDate lastWeek = LocalDate.parse("2026-12-07");
        Instant wednesday = Instant.parse("2026-12-16T07:45:00Z");
        Instant expectedNextMonday = Instant.parse("2026-12-20T16:00:00Z");

        List<UsageRow> table = new ArrayList<>(List.of(
            new UsageRow(playerA, currentWeek, "global", 300, 10, 2),
            new UsageRow(playerA, currentWeek, "bonus", 50, 0, 1),
            new UsageRow(playerA, lastWeek, "global", 250, 0, 1),
            new UsageRow(playerB, currentWeek, "global", 120, 0, 1)
        ));
        Connection connection = fakeConnection(table);

        ExchangeQuotaResetResult result = ExchangeWeeklyQuotaReset.resetAll(connection, wednesday, SHANGHAI);

        assertEquals(currentWeek, result.weekStart());
        assertEquals(expectedNextMonday, result.nextResetAt());
        assertEquals(2, result.affectedPlayers());
        assertEquals(470, result.clearedPoints());

        assertEquals(0, table.get(0).completed);
        assertEquals(10, table.get(0).reserved);
        assertEquals(0, table.get(1).completed);
        assertEquals(250, table.get(2).completed);
        assertEquals(0, table.get(3).completed);

        // Running resetAll again when already zero is a safe no-op
        ExchangeQuotaResetResult second = ExchangeWeeklyQuotaReset.resetAll(connection, wednesday, SHANGHAI);
        assertEquals(0, second.affectedPlayers());
        assertEquals(0, second.clearedPoints());
        assertEquals(expectedNextMonday, second.nextResetAt());
        assertFalse(second.weekStart().isAfter(currentWeek));
        assertTrue(second.nextResetAt().isAfter(wednesday));
    }

    private static Connection fakeConnection(List<UsageRow> table) {
        return (Connection) Proxy.newProxyInstance(
            Connection.class.getClassLoader(),
            new Class<?>[] {Connection.class},
            (proxy, method, args) -> {
                if ("prepareStatement".equals(method.getName())) {
                    return fakePreparedStatement((String) args[0], table);
                }
                if ("getAutoCommit".equals(method.getName())) {
                    return true;
                }
                if (method.getReturnType() == boolean.class) {
                    return false;
                }
                return null;
            }
        );
    }

    private static PreparedStatement fakePreparedStatement(String sql, List<UsageRow> table) {
        Map<Integer, Object> params = new LinkedHashMap<>();
        String normalized = sql.replaceAll("\\s+", " ").trim();
        return (PreparedStatement) Proxy.newProxyInstance(
            PreparedStatement.class.getClassLoader(),
            new Class<?>[] {PreparedStatement.class},
            (proxy, method, args) -> {
                switch (method.getName()) {
                    case "setBytes", "setDate", "setString", "setInt" -> {
                        params.put((Integer) args[0], args[1]);
                        return null;
                    }
                    case "executeQuery" -> {
                        boolean single = normalized.contains("player_uuid = ?");
                        UUID target = single ? UuidBinary.decode((byte[]) params.get(1)) : null;
                        LocalDate week = ((Date) params.get(single ? 2 : 1)).toLocalDate();
                        List<UsageRow> matched = table.stream()
                            .filter(row -> row.weekStart.equals(week) && row.completed > 0)
                            .filter(row -> !single || row.playerUuid.equals(target))
                            .toList();
                        return fakeResultSet(matched, single);
                    }
                    case "executeUpdate" -> {
                        boolean single = normalized.contains("player_uuid = ?");
                        UUID target = single ? UuidBinary.decode((byte[]) params.get(1)) : null;
                        LocalDate week = ((Date) params.get(single ? 2 : 1)).toLocalDate();
                        int updated = 0;
                        for (UsageRow row : table) {
                            if (row.weekStart.equals(week) && row.completed > 0
                                && (!single || row.playerUuid.equals(target))) {
                                row.completed = 0;
                                row.version++;
                                updated++;
                            }
                        }
                        return updated;
                    }
                    case "close" -> {
                        return null;
                    }
                    default -> {
                        if (method.getReturnType() == boolean.class) return false;
                        if (method.getReturnType() == int.class) return 0;
                        return null;
                    }
                }
            }
        );
    }

    private static ResultSet fakeResultSet(List<UsageRow> rows, boolean single) {
        AtomicInteger cursor = new AtomicInteger(-1);
        return (ResultSet) Proxy.newProxyInstance(
            ResultSet.class.getClassLoader(),
            new Class<?>[] {ResultSet.class},
            (proxy, method, args) -> {
                switch (method.getName()) {
                    case "next" -> {
                        return cursor.incrementAndGet() < rows.size();
                    }
                    case "getBytes" -> {
                        return UuidBinary.encode(rows.get(cursor.get()).playerUuid);
                    }
                    case "getInt" -> {
                        int col = (Integer) args[0];
                        if ((single && col == 1) || (!single && col == 2)) {
                            return rows.get(cursor.get()).completed;
                        }
                        return 0;
                    }
                    case "close" -> {
                        return null;
                    }
                    default -> {
                        if (method.getReturnType() == boolean.class) return false;
                        if (method.getReturnType() == int.class) return 0;
                        return null;
                    }
                }
            }
        );
    }

    private static final class UsageRow {
        final UUID playerUuid;
        final LocalDate weekStart;
        final String capGroup;
        int completed;
        int reserved;
        long version;

        UsageRow(UUID playerUuid, LocalDate weekStart, String capGroup, int completed, int reserved, long version) {
            this.playerUuid = playerUuid;
            this.weekStart = weekStart;
            this.capGroup = capGroup;
            this.completed = completed;
            this.reserved = reserved;
            this.version = version;
        }
    }
}
