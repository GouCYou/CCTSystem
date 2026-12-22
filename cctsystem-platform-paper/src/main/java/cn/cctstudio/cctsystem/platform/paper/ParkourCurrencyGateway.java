package cn.cctstudio.cctsystem.platform.paper;

import cn.cctstudio.cctsystem.core.concurrent.CctExecutors;
import cn.cctstudio.cctsystem.core.provider.ProviderRegistry;
import cn.cctstudio.cctsystem.exchange.CurrencyGateway;
import cn.cctstudio.cctsystem.exchange.CurrencyMutationResult;
import cn.cctstudio.cctsystem.storage.mysql.DatabaseAccess;
import cn.cctstudio.cctsystem.storage.mysql.DatabaseProvider;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;

/**
 * 跑酷服可兑换积分货币网关：
 * 可兑换余额 = 历史累计可兑换跑酷积分 - 旧自动结算已发点券 * 100 - 手动兑换累计扣减。
 */
final class ParkourCurrencyGateway implements CurrencyGateway {
    private static final long LEGACY_POINTS_PER_TICKET = 100L;

    private final ProviderRegistry providers;
    private final CctExecutors executors;

    ParkourCurrencyGateway(ProviderRegistry providers, CctExecutors executors) {
        this.providers = providers;
        this.executors = executors;
    }

    @Override
    public CompletionStage<BigDecimal> balance(UUID playerUuid) {
        return CompletableFuture.supplyAsync(() -> {
            try (Connection c = database().connection()) {
                return BigDecimal.valueOf(readAvailable(c, playerUuid.toString(), false));
            } catch (SQLException e) {
                throw new CompletionException(e);
            }
        }, executors.blocking());
    }

    @Override
    public CompletionStage<CurrencyMutationResult> withdraw(UUID playerUuid, BigDecimal amount) {
        return CompletableFuture.supplyAsync(() -> {
            long cost = positiveWhole(amount);
            if (cost <= 0) {
                return new CurrencyMutationResult(false, BigDecimal.ZERO, BigDecimal.ZERO, "INVALID_AMOUNT");
            }
            String uid = playerUuid.toString();
            try (Connection c = database().connection()) {
                c.setAutoCommit(false);
                try {
                    ensureRow(c, uid);
                    long spent = lockSpent(c, uid);
                    long before = computeAvailable(c, uid, spent);
                    if (before < cost) {
                        c.rollback();
                        BigDecimal bal = BigDecimal.valueOf(before);
                        return new CurrencyMutationResult(false, bal, bal, "INSUFFICIENT_CURRENCY");
                    }
                    try (PreparedStatement ps = c.prepareStatement(
                        "UPDATE cct_parkour_points_spent SET spent_points = spent_points + ? WHERE uuid = ?"
                    )) {
                        ps.setLong(1, cost);
                        ps.setString(2, uid);
                        ps.executeUpdate();
                    }
                    c.commit();
                    return new CurrencyMutationResult(
                        true,
                        BigDecimal.valueOf(before),
                        BigDecimal.valueOf(before - cost),
                        null
                    );
                } catch (SQLException | RuntimeException e) {
                    c.rollback();
                    throw e;
                } finally {
                    c.setAutoCommit(true);
                }
            } catch (SQLException e) {
                throw new CompletionException(e);
            }
        }, executors.blocking());
    }

    @Override
    public CompletionStage<CurrencyMutationResult> deposit(UUID playerUuid, BigDecimal amount) {
        return CompletableFuture.supplyAsync(() -> {
            long refund = positiveWhole(amount);
            if (refund <= 0) {
                return new CurrencyMutationResult(false, BigDecimal.ZERO, BigDecimal.ZERO, "INVALID_AMOUNT");
            }
            String uid = playerUuid.toString();
            try (Connection c = database().connection()) {
                c.setAutoCommit(false);
                try {
                    ensureRow(c, uid);
                    long spent = lockSpent(c, uid);
                    long before = computeAvailable(c, uid, spent);
                    long nextSpent = Math.max(0L, spent - refund);
                    try (PreparedStatement ps = c.prepareStatement(
                        "UPDATE cct_parkour_points_spent SET spent_points = ? WHERE uuid = ?"
                    )) {
                        ps.setLong(1, nextSpent);
                        ps.setString(2, uid);
                        ps.executeUpdate();
                    }
                    long after = computeAvailable(c, uid, nextSpent);
                    c.commit();
                    return new CurrencyMutationResult(
                        true,
                        BigDecimal.valueOf(before),
                        BigDecimal.valueOf(after),
                        null
                    );
                } catch (SQLException | RuntimeException e) {
                    c.rollback();
                    throw e;
                } finally {
                    c.setAutoCommit(true);
                }
            } catch (SQLException e) {
                throw new CompletionException(e);
            }
        }, executors.blocking());
    }

    private DatabaseAccess database() {
        return providers.find(DatabaseProvider.KEY)
            .orElseThrow(() -> new IllegalStateException("Database provider is unavailable"));
    }

    private static long positiveWhole(BigDecimal amount) {
        if (amount == null || amount.signum() <= 0) return 0L;
        BigDecimal normalized = amount.stripTrailingZeros();
        if (normalized.scale() > 0) return 0L;
        try {
            return normalized.longValueExact();
        } catch (ArithmeticException ignored) {
            return 0L;
        }
    }

    private static void ensureRow(Connection c, String uid) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
            "INSERT IGNORE INTO cct_parkour_points_spent(uuid, spent_points) VALUES (?, 0)"
        )) {
            ps.setString(1, uid);
            ps.executeUpdate();
        }
    }

    private static long lockSpent(Connection c, String uid) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
            "SELECT spent_points FROM cct_parkour_points_spent WHERE uuid = ? FOR UPDATE"
        )) {
            ps.setString(1, uid);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    private static long readAvailable(Connection c, String uid, boolean locked) throws SQLException {
        long spent = locked ? lockSpent(c, uid) : queryLong(
            c, "SELECT COALESCE(spent_points, 0) FROM cct_parkour_points_spent WHERE uuid = ?", uid
        );
        return computeAvailable(c, uid, spent);
    }

    private static long computeAvailable(Connection c, String uid, long spent) throws SQLException {
        long earned = queryLong(
            c, "SELECT COALESCE(SUM(convertible), 0) FROM pk_reward_awards WHERE uuid = ?", uid
        );
        long legacyTickets = queryLong(
            c, "SELECT COALESCE(SUM(tickets), 0) FROM pk_reward_payouts WHERE uuid = ? AND status <> 'REJECTED'", uid
        );
        return Math.max(0L, earned - legacyTickets * LEGACY_POINTS_PER_TICKET - spent);
    }

    private static long queryLong(Connection c, String sql, String uid) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, uid);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }
}
