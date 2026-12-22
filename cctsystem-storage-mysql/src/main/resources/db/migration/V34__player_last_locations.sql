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
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
