CREATE TABLE IF NOT EXISTS cct_store_meta (
    id TINYINT NOT NULL PRIMARY KEY,
    catalog_version BIGINT NOT NULL DEFAULT 1,
    updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    updated_by VARCHAR(64) NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

INSERT IGNORE INTO cct_store_meta(id, catalog_version, updated_by) VALUES (1, 1, 'system');

CREATE TABLE IF NOT EXISTS cct_store_sections (
    section_id VARCHAR(60) NOT NULL PRIMARY KEY,
    name VARCHAR(128) NOT NULL,
    description_json TEXT NOT NULL,
    icon VARCHAR(512) NOT NULL DEFAULT 'NAME_TAG',
    slot INT NOT NULL DEFAULT -1,
    action VARCHAR(32) NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    sort_order INT NOT NULL DEFAULT 0,
    updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    updated_by VARCHAR(64) NULL,
    KEY idx_cct_store_sections_sort (sort_order, section_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS cct_store_products (
    section_id VARCHAR(60) NOT NULL,
    product_id VARCHAR(60) NOT NULL,
    name VARCHAR(128) NOT NULL,
    description_json TEXT NOT NULL,
    icon VARCHAR(512) NOT NULL DEFAULT 'NAME_TAG',
    slot INT NOT NULL DEFAULT -1,
    price INT NOT NULL,
    required_rank VARCHAR(32) NOT NULL DEFAULT 'default',
    allow_temporary BOOLEAN NOT NULL DEFAULT FALSE,
    payment_policy VARCHAR(32) NOT NULL DEFAULT 'STANDARD',
    product_type VARCHAR(32) NOT NULL,
    product_value VARCHAR(255) NOT NULL,
    box_type VARCHAR(64) NULL,
    weekly_group VARCHAR(64) NULL,
    weekly_limit INT NOT NULL DEFAULT 0,
    weekly_units INT NOT NULL DEFAULT 1,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    sort_order INT NOT NULL DEFAULT 0,
    updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    updated_by VARCHAR(64) NULL,
    PRIMARY KEY (section_id, product_id),
    KEY idx_cct_store_products_section (section_id, sort_order, product_id),
    CONSTRAINT fk_cct_store_products_section
        FOREIGN KEY (section_id) REFERENCES cct_store_sections(section_id)
        ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
