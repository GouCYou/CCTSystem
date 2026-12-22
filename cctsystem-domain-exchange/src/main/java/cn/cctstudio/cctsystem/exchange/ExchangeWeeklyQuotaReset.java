package cn.cctstudio.cctsystem.exchange;

import cn.cctstudio.cctsystem.identity.UuidBinary;
import cn.cctstudio.cctsystem.storage.mysql.DatabaseAccess;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;

public final class ExchangeWeeklyQuotaReset {
    private ExchangeWeeklyQuotaReset() {
    }

    public static CompletionStage<ExchangeQuotaResetResult> resetPlayer(
        DatabaseAccess database,
        Executor executor,
        UUID playerUuid,
        Instant now,
        ZoneId timezone
    ) {
        return CompletableFuture.supplyAsync(() -> {
            try (Connection connection = database.connection()) {
                return inTransaction(connection, () -> resetPlayer(connection, playerUuid, now, timezone));
            } catch (SQLException exception) {
                throw new CompletionException("Unable to reset weekly exchange quota", exception);
            }
        }, executor);
    }

    public static CompletionStage<ExchangeQuotaResetResult> resetAll(
        DatabaseAccess database,
        Executor executor,
        Instant now,
        ZoneId timezone
    ) {
        return CompletableFuture.supplyAsync(() -> {
            try (Connection connection = database.connection()) {
                return inTransaction(connection, () -> resetAll(connection, now, timezone));
            } catch (SQLException exception) {
                throw new CompletionException("Unable to reset weekly exchange quotas", exception);
            }
        }, executor);
    }

    public static ExchangeQuotaResetResult resetPlayer(
        Connection connection,
        UUID playerUuid,
        Instant now,
        ZoneId timezone
    ) throws SQLException {
        LocalDate weekStart = ExchangeClock.weekStart(now, timezone);
        Instant nextResetAt = ExchangeClock.nextReset(weekStart, timezone);
        byte[] encodedPlayer = UuidBinary.encode(playerUuid);
        Date sqlWeekStart = Date.valueOf(weekStart);

        int clearedPoints = 0;
        int matchedRows = 0;
        try (PreparedStatement query = connection.prepareStatement("""
            SELECT completed_points
            FROM cct_exchange_weekly_usage
            WHERE player_uuid = ? AND week_start = ? AND completed_points > 0
            FOR UPDATE
            """)) {
            query.setBytes(1, encodedPlayer);
            query.setDate(2, sqlWeekStart);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    matchedRows++;
                    clearedPoints += rows.getInt(1);
                }
            }
        }
        if (matchedRows > 0) {
            try (PreparedStatement update = connection.prepareStatement("""
                UPDATE cct_exchange_weekly_usage
                SET completed_points = 0, version = version + 1
                WHERE player_uuid = ? AND week_start = ? AND completed_points > 0
                """)) {
                update.setBytes(1, encodedPlayer);
                update.setDate(2, sqlWeekStart);
                update.executeUpdate();
            }
        }
        return new ExchangeQuotaResetResult(weekStart, nextResetAt, matchedRows > 0 ? 1 : 0, clearedPoints);
    }

    public static ExchangeQuotaResetResult resetAll(
        Connection connection,
        Instant now,
        ZoneId timezone
    ) throws SQLException {
        LocalDate weekStart = ExchangeClock.weekStart(now, timezone);
        Instant nextResetAt = ExchangeClock.nextReset(weekStart, timezone);
        Date sqlWeekStart = Date.valueOf(weekStart);

        Set<UUID> players = new HashSet<>();
        int clearedPoints = 0;
        try (PreparedStatement query = connection.prepareStatement("""
            SELECT player_uuid, completed_points
            FROM cct_exchange_weekly_usage
            WHERE week_start = ? AND completed_points > 0
            FOR UPDATE
            """)) {
            query.setDate(1, sqlWeekStart);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    players.add(UuidBinary.decode(rows.getBytes(1)));
                    clearedPoints += rows.getInt(2);
                }
            }
        }
        if (!players.isEmpty()) {
            try (PreparedStatement update = connection.prepareStatement("""
                UPDATE cct_exchange_weekly_usage
                SET completed_points = 0, version = version + 1
                WHERE week_start = ? AND completed_points > 0
                """)) {
                update.setDate(1, sqlWeekStart);
                update.executeUpdate();
            }
        }
        return new ExchangeQuotaResetResult(weekStart, nextResetAt, players.size(), clearedPoints);
    }

    private static <T> T inTransaction(Connection connection, SqlSupplier<T> operation) throws SQLException {
        boolean originalAutoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        try {
            T result = operation.get();
            connection.commit();
            return result;
        } catch (SQLException | RuntimeException exception) {
            try {
                connection.rollback();
            } catch (SQLException rollbackFailure) {
                exception.addSuppressed(rollbackFailure);
            }
            throw exception;
        } finally {
            connection.setAutoCommit(originalAutoCommit);
        }
    }

    @FunctionalInterface
    private interface SqlSupplier<T> {
        T get() throws SQLException;
    }
}
