package cn.cctstudio.cctsystem.platform.paper;

import cn.cctstudio.cctsystem.core.logging.CctLogger;
import cn.cctstudio.cctsystem.core.provider.ProviderRegistry;
import cn.cctstudio.cctsystem.storage.mysql.DatabaseAccess;
import cn.cctstudio.cctsystem.storage.mysql.DatabaseProvider;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import org.bukkit.Location;

final class PaperOfflineLocations {
    private static final String CREATE_TABLE = """
        CREATE TABLE IF NOT EXISTS cct_player_last_locations (
            player_uuid CHAR(36) NOT NULL PRIMARY KEY,
            player_name VARCHAR(32) NOT NULL,
            server_id VARCHAR(32) NOT NULL,
            world_name VARCHAR(128) NOT NULL,
            x DOUBLE NOT NULL,
            y DOUBLE NOT NULL,
            z DOUBLE NOT NULL,
            yaw FLOAT NOT NULL,
            pitch FLOAT NOT NULL,
            updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
            KEY idx_cct_last_loc_name (player_name)
        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
        """;

    private final ProviderRegistry providers;
    private final Executor blockingExecutor;
    private final CctLogger logger;
    private final String serverId;
    private volatile boolean initialized;

    record LastLocation(
        UUID uuid,
        String name,
        String serverId,
        String world,
        double x,
        double y,
        double z,
        float yaw,
        float pitch
    ) {
    }

    PaperOfflineLocations(
        ProviderRegistry providers,
        Executor blockingExecutor,
        CctLogger logger,
        String serverId
    ) {
        this.providers = providers;
        this.blockingExecutor = blockingExecutor;
        this.logger = logger;
        this.serverId = serverId;
    }

    boolean isLocal(String targetServerId) {
        return targetServerId != null && serverId.equalsIgnoreCase(targetServerId);
    }

    void save(UUID uuid, String name, Location location) {
        if (uuid == null || name == null || name.isBlank() || location == null || location.getWorld() == null) {
            return;
        }
        double x = location.getX();
        double y = location.getY();
        double z = location.getZ();
        float yaw = location.getYaw();
        float pitch = location.getPitch();
        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
            || !Float.isFinite(yaw) || !Float.isFinite(pitch)) {
            return;
        }
        String world = location.getWorld().getName();
        DatabaseAccess database = database();
        if (database == null) return;
        CompletableFuture.runAsync(() -> {
            try (Connection connection = database.connection()) {
                ensureTable(connection);
                try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO cct_player_last_locations (
                        player_uuid, player_name, server_id, world_name, x, y, z, yaw, pitch, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, UTC_TIMESTAMP(3))
                    ON DUPLICATE KEY UPDATE
                        player_name = VALUES(player_name),
                        server_id = VALUES(server_id),
                        world_name = VALUES(world_name),
                        x = VALUES(x),
                        y = VALUES(y),
                        z = VALUES(z),
                        yaw = VALUES(yaw),
                        pitch = VALUES(pitch),
                        updated_at = UTC_TIMESTAMP(3)
                    """)) {
                    statement.setString(1, uuid.toString());
                    statement.setString(2, name);
                    statement.setString(3, serverId);
                    statement.setString(4, world);
                    statement.setDouble(5, x);
                    statement.setDouble(6, y);
                    statement.setDouble(7, z);
                    statement.setFloat(8, yaw);
                    statement.setFloat(9, pitch);
                    statement.executeUpdate();
                }
            } catch (SQLException exception) {
                logger.warn("Unable to save last location for " + name, exception);
            }
        }, blockingExecutor);
    }

    CompletableFuture<Optional<LastLocation>> find(String name) {
        DatabaseAccess database = database();
        if (database == null || name == null || name.isBlank()) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        String query = name.strip();
        return CompletableFuture.supplyAsync(() -> {
            try (Connection connection = database.connection()) {
                ensureTable(connection);
                try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT player_uuid, player_name, server_id, world_name, x, y, z, yaw, pitch
                    FROM cct_player_last_locations
                    WHERE LOWER(player_name) = LOWER(?)
                    ORDER BY updated_at DESC
                    LIMIT 1
                    """)) {
                    statement.setString(1, query);
                    try (ResultSet result = statement.executeQuery()) {
                        if (!result.next()) return Optional.empty();
                        return Optional.of(new LastLocation(
                            UUID.fromString(result.getString("player_uuid")),
                            result.getString("player_name"),
                            result.getString("server_id"),
                            result.getString("world_name"),
                            result.getDouble("x"),
                            result.getDouble("y"),
                            result.getDouble("z"),
                            result.getFloat("yaw"),
                            result.getFloat("pitch")
                        ));
                    }
                }
            } catch (SQLException | IllegalArgumentException exception) {
                logger.warn("Unable to query last location for " + query, exception);
                return Optional.empty();
            }
        }, blockingExecutor);
    }

    // The proxy also resolves offline destinations. Seed only missing UUIDs, never overwrite
    // a network location, including one saved concurrently while this import is running.
    void importCmi(java.nio.file.Path file) {
        DatabaseAccess database = database();
        if (database == null || !java.nio.file.Files.isRegularFile(file)) return;
        CompletableFuture.runAsync(() -> {
            try (Connection sqlite = java.sql.DriverManager.getConnection("jdbc:sqlite:" + file.toUri() + "?mode=ro");
                 PreparedStatement read = sqlite.prepareStatement("""
                     SELECT player_uuid, username, LogOutLocation, LastLogoffTime FROM users
                     WHERE LogOutLocation IS NOT NULL AND LastLogoffTime > 0 AND COALESCE(FakeAccount,0)=0
                     """);
                 ResultSet rows = read.executeQuery();
                 Connection connection = database.connection()) {
                ensureTable(connection);
                try (PreparedStatement insert = connection.prepareStatement("""
                    INSERT INTO cct_player_last_locations
                    (player_uuid, player_name, server_id, world_name, x, y, z, yaw, pitch, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, TIMESTAMPADD(MICROSECOND, ?, '1970-01-01 00:00:00'))
                    ON DUPLICATE KEY UPDATE player_uuid = player_uuid
                    """)) {
                    int pending = 0;
                    while (rows.next()) {
                        LastLocation loc = parseCmi(rows.getString(1), rows.getString(2), rows.getString(3));
                        long time = rows.getLong(4);
                        if (loc == null || time <= 0 || time > 253402300799999L) continue;
                        insert.setString(1, loc.uuid().toString());
                        insert.setString(2, loc.name());
                        insert.setString(3, serverId);
                        insert.setString(4, loc.world());
                        insert.setDouble(5, loc.x());
                        insert.setDouble(6, loc.y());
                        insert.setDouble(7, loc.z());
                        insert.setFloat(8, loc.yaw());
                        insert.setFloat(9, loc.pitch());
                        insert.setLong(10, time * 1000);
                        insert.addBatch();
                        if (++pending == 200) {
                            insert.executeBatch();
                            pending = 0;
                        }
                    }
                    if (pending > 0) insert.executeBatch();
                }
            } catch (SQLException exception) {
                logger.warn("Unable to import CMI logout locations", exception);
            }
        }, blockingExecutor);
    }

    static LastLocation parseCmi(String id, String name, String raw) {
        if (id == null || name == null || name.isBlank() || name.length() > 32 || raw == null) return null;
        String[] fields = raw.split(":", -1);
        if (fields.length != 6 || fields[0].isBlank() || fields[0].length() > 128) return null;
        try {
            var loc = new LastLocation(UUID.fromString(id), name, "survival", fields[0],
                Double.parseDouble(fields[1]), Double.parseDouble(fields[2]), Double.parseDouble(fields[3]),
                Float.parseFloat(fields[4]), Float.parseFloat(fields[5]));
            return Double.isFinite(loc.x()) && Double.isFinite(loc.y()) && Double.isFinite(loc.z())
                && Float.isFinite(loc.yaw()) && Float.isFinite(loc.pitch()) ? loc : null;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private void ensureTable(Connection connection) throws SQLException {
        if (initialized) return;
        try (PreparedStatement statement = connection.prepareStatement(CREATE_TABLE)) {
            statement.executeUpdate();
        }
        initialized = true;
    }

    private DatabaseAccess database() {
        return providers.find(DatabaseProvider.KEY).orElse(null);
    }
}
