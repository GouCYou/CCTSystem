package cn.cctstudio.cctsystem.storage.mysql;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

/**
 * 免费活动点券独立钱包：仅用于可追溯的免费活动发放与专用装扮箱消费，
 * 与普通点券及常规限时点券严格隔离。
 */
public final class ActivityPoints {
    public static final String PURPOSE_COSMETIC_BOX = "COSMETIC_BOX";

    private ActivityPoints() {}

    public static boolean grant(
        Connection connection,
        UUID grantId,
        UUID player,
        String purpose,
        String source,
        int amount,
        Instant expiresAt
    ) throws SQLException {
        if (connection.getAutoCommit()) throw new SQLException("Transaction required");
        if (amount <= 0) throw new IllegalArgumentException("Amount must be positive");
        try (var st = connection.prepareStatement("""
                INSERT IGNORE INTO cct_activity_points(grant_id, uid, purpose, source, amount, available, expires)
                VALUES(?, ?, ?, ?, ?, ?, ?)
                """)) {
            st.setString(1, grantId.toString());
            st.setString(2, player.toString());
            st.setString(3, purpose == null || purpose.isBlank() ? PURPOSE_COSMETIC_BOX : purpose);
            st.setString(4, source);
            st.setInt(5, amount);
            st.setInt(6, amount);
            st.setTimestamp(7, Timestamp.from(expiresAt));
            return st.executeUpdate() == 1;
        }
    }

    public static long balance(Connection connection, UUID player, String purpose) throws SQLException {
        String resolved = purpose == null || purpose.isBlank() ? PURPOSE_COSMETIC_BOX : purpose;
        try (var st = connection.prepareStatement("""
                SELECT COALESCE(SUM(available), 0)
                FROM cct_activity_points
                WHERE uid = ? AND purpose = ? AND available > 0 AND expires > UTC_TIMESTAMP(3)
                """)) {
            st.setString(1, player.toString());
            st.setString(2, resolved);
            try (var rs = st.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    /**
     * 在当前订单事务内全额扣除指定用途的活动点券。
     * 若余额不足，返回 false 且不做部分扣除（不会回退到永久点券）。
     */
    public static boolean spendExact(Connection connection, UUID player, UUID orderId, String purpose, int price)
        throws SQLException {
        if (connection.getAutoCommit()) throw new SQLException("Transaction required");
        if (price <= 0) throw new IllegalArgumentException("Price must be positive");
        String resolved = purpose == null || purpose.isBlank() ? PURPOSE_COSMETIC_BOX : purpose;
        int left = price;
        try (var select = connection.prepareStatement("""
                SELECT grant_id, available
                FROM cct_activity_points
                WHERE uid = ? AND purpose = ? AND available > 0 AND expires > UTC_TIMESTAMP(3)
                ORDER BY expires, grant_id
                FOR UPDATE
                """);
             var debit = connection.prepareStatement("UPDATE cct_activity_points SET available = available - ? WHERE grant_id = ?");
             var ledger = connection.prepareStatement("INSERT INTO cct_activity_point_usage(order_id, grant_id, amount) VALUES(?, ?, ?)")) {
            select.setString(1, player.toString());
            select.setString(2, resolved);
            var picks = new java.util.ArrayList<String[]>();
            try (var rs = select.executeQuery()) {
                while (left > 0 && rs.next()) {
                    int used = Math.min(left, rs.getInt(2));
                    picks.add(new String[]{rs.getString(1), Integer.toString(used)});
                    left -= used;
                }
            }
            if (left > 0) return false;
            for (var pick : picks) {
                int used = Integer.parseInt(pick[1]);
                debit.setInt(1, used);
                debit.setString(2, pick[0]);
                debit.executeUpdate();
                ledger.setString(1, orderId.toString());
                ledger.setString(2, pick[0]);
                ledger.setInt(3, used);
                ledger.executeUpdate();
            }
            return true;
        }
    }

    public static int restore(Connection connection, UUID orderId) throws SQLException {
        if (connection.getAutoCommit()) throw new SQLException("Transaction required");
        int total = 0;
        try (var q = connection.prepareStatement("""
                SELECT grant_id, amount
                FROM cct_activity_point_usage
                WHERE order_id = ? AND refunded = 0
                FOR UPDATE
                """);
             var credit = connection.prepareStatement("UPDATE cct_activity_points SET available = available + ? WHERE grant_id = ?");
             var mark = connection.prepareStatement("UPDATE cct_activity_point_usage SET refunded = 1 WHERE order_id = ?")) {
            q.setString(1, orderId.toString());
            try (var rs = q.executeQuery()) {
                while (rs.next()) {
                    int amount = rs.getInt(2);
                    credit.setInt(1, amount);
                    credit.setString(2, rs.getString(1));
                    if (credit.executeUpdate() != 1) throw new SQLException("Activity grant missing");
                    total += amount;
                }
            }
            mark.setString(1, orderId.toString());
            mark.executeUpdate();
        }
        return total;
    }
}
