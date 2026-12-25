CREATE TABLE IF NOT EXISTS cct_node_metrics (
    node VARCHAR(64) NOT NULL PRIMARY KEY,
    tps_1m DOUBLE NOT NULL,
    tps_5m DOUBLE NOT NULL,
    tps_15m DOUBLE NOT NULL,
    mspt DOUBLE NOT NULL,
    mem_used_mb INT UNSIGNED NOT NULL,
    mem_alloc_mb INT UNSIGNED NOT NULL,
    mem_max_mb INT UNSIGNED NOT NULL,
    updated DATETIME(3) NOT NULL,
    KEY idx_cct_node_metrics_updated (updated)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
