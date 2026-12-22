-- V28: 全服个人等级、历史迁移、公会任务与金库流水、活动点券钱包及装扮商店限购与交付增强

-- 1. 扩展个人等级表：增加非负 BIGINT 累计经验与更新时间，修复默认 goal=0
ALTER TABLE cct_levels
    ADD COLUMN total_xp BIGINT UNSIGNED NOT NULL DEFAULT 0 AFTER goal,
    ADD COLUMN updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) AFTER total_xp,
    MODIFY COLUMN goal INT UNSIGNED NOT NULL DEFAULT 10000;

UPDATE cct_levels
SET total_xp = CASE
        WHEN lvl <= 1 THEN xp
        ELSE 1250 * (lvl - 1) * (lvl + 6) + xp
    END,
    goal = CASE
        WHEN goal = 0 THEN 10000 + 2500 * (GREATEST(lvl, 1) - 1)
        ELSE goal
    END;

-- 2. 全服行为事件收件箱（源头去重与跨服一致结算）
CREATE TABLE IF NOT EXISTS cct_activity_events (
    event_id CHAR(36) NOT NULL PRIMARY KEY,
    source VARCHAR(32) NOT NULL,
    source_key VARCHAR(128) NOT NULL,
    uid CHAR(36) NOT NULL,
    occurred_at DATETIME(3) NOT NULL,
    gid_at_event CHAR(36) NULL,
    payload JSON NOT NULL,
    rule_version VARCHAR(32) NOT NULL,
    state VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    processed_at DATETIME(3) NULL,
    UNIQUE KEY uk_activity_source_key (source, source_key, uid),
    KEY idx_activity_state_time (state, occurred_at),
    KEY idx_activity_uid_time (uid, occurred_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 3. 个人经验不可变流水
CREATE TABLE IF NOT EXISTS cct_xp_ledger (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    uid CHAR(36) NOT NULL,
    event_id VARCHAR(64) NOT NULL,
    reason VARCHAR(48) NOT NULL,
    delta BIGINT NOT NULL,
    balance_after BIGINT UNSIGNED NOT NULL,
    batch VARCHAR(64) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_xp_ledger_dedup (uid, event_id, reason),
    KEY idx_xp_ledger_uid_time (uid, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 4. 个人周期计数、余数、达标与封顶状态
CREATE TABLE IF NOT EXISTS cct_activity_period (
    uid CHAR(36) NOT NULL,
    period_type VARCHAR(16) NOT NULL,
    period_start DATE NOT NULL,
    metric VARCHAR(48) NOT NULL,
    value_num BIGINT NOT NULL DEFAULT 0,
    cap_num BIGINT NOT NULL DEFAULT 0,
    reached BOOLEAN NOT NULL DEFAULT FALSE,
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (uid, period_type, period_start, metric),
    KEY idx_activity_period_start (period_type, period_start)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 5. 个人等级里程碑唯一发奖记录
CREATE TABLE IF NOT EXISTS cct_level_milestones (
    uid CHAR(36) NOT NULL,
    milestone_level INT UNSIGNED NOT NULL,
    source VARCHAR(32) NOT NULL,
    granted_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (uid, milestone_level)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 6. 老玩家历史经验迁移明细与回滚依据
CREATE TABLE IF NOT EXISTS cct_history_import (
    batch_id VARCHAR(64) NOT NULL,
    uid CHAR(36) NOT NULL,
    input_summary JSON NOT NULL,
    time_xp BIGINT UNSIGNED NOT NULL DEFAULT 0,
    survival_xp BIGINT UNSIGNED NOT NULL DEFAULT 0,
    parkour_xp BIGINT UNSIGNED NOT NULL DEFAULT 0,
    creative_xp BIGINT UNSIGNED NOT NULL DEFAULT 0,
    before_xp BIGINT UNSIGNED NOT NULL DEFAULT 0,
    delta_xp BIGINT NOT NULL DEFAULT 0,
    checksum VARCHAR(64) NOT NULL,
    rule_version VARCHAR(32) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'APPLIED',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (batch_id, uid),
    KEY idx_history_import_uid (uid, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 7. 公会周期任务槽位
CREATE TABLE IF NOT EXISTS cct_guild_period (
    task_id CHAR(36) NOT NULL PRIMARY KEY,
    gid CHAR(36) NOT NULL,
    period_start DATE NOT NULL,
    period_type VARCHAR(16) NOT NULL,
    slot TINYINT UNSIGNED NOT NULL,
    template_key VARCHAR(48) NOT NULL,
    active_members INT UNSIGNED NOT NULL DEFAULT 2,
    target_n INT UNSIGNED NOT NULL DEFAULT 2,
    goal INT UNSIGNED NOT NULL DEFAULT 1,
    rule_version VARCHAR(32) NOT NULL,
    progress INT UNSIGNED NOT NULL DEFAULT 0,
    stage_paid TINYINT UNSIGNED NOT NULL DEFAULT 0,
    frozen BOOLEAN NOT NULL DEFAULT FALSE,
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_guild_period_slot (gid, period_start, period_type, slot),
    KEY idx_guild_period_lookup (gid, period_type, period_start),
    CONSTRAINT fk_guild_period_group FOREIGN KEY (gid) REFERENCES cct_groups(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 8. 公会成员任务贡献明细
CREATE TABLE IF NOT EXISTS cct_guild_contribution (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    task_id CHAR(36) NOT NULL,
    gid CHAR(36) NOT NULL,
    uid CHAR(36) NOT NULL,
    source_event VARCHAR(96) NOT NULL,
    amount INT UNSIGNED NOT NULL DEFAULT 1,
    coop BOOLEAN NOT NULL DEFAULT FALSE,
    occurred_day DATE NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_guild_contrib_event (task_id, uid, source_event),
    KEY idx_guild_contrib_gid_day (gid, occurred_day),
    KEY idx_guild_contrib_uid (uid, occurred_day),
    CONSTRAINT fk_guild_contrib_task FOREIGN KEY (task_id) REFERENCES cct_guild_period(task_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 9. 成员周期公会归属锁（防止转会重复领取同日/同周进度）
CREATE TABLE IF NOT EXISTS cct_guild_membership_lock (
    uid CHAR(36) NOT NULL,
    period_type VARCHAR(16) NOT NULL,
    period_start DATE NOT NULL,
    gid CHAR(36) NOT NULL,
    locked_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (uid, period_type, period_start),
    KEY idx_guild_lock_gid (gid, period_type, period_start)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 10. 公会成员入会时间（校验首日日常 / 满 24 小时周项目）
ALTER TABLE cct_members
    ADD COLUMN joined_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) AFTER wearing;

-- 11. 公会经验与金库不可变流水
CREATE TABLE IF NOT EXISTS cct_guild_ledger (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    gid CHAR(36) NOT NULL,
    business_key VARCHAR(128) NOT NULL,
    xp_delta BIGINT NOT NULL DEFAULT 0,
    coin_delta BIGINT NOT NULL DEFAULT 0,
    xp_after BIGINT UNSIGNED NOT NULL DEFAULT 0,
    coins_after BIGINT UNSIGNED NOT NULL DEFAULT 0,
    actor_uid CHAR(36) NULL,
    kind VARCHAR(32) NOT NULL,
    detail VARCHAR(128) NOT NULL DEFAULT '',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_guild_ledger_bkey (gid, business_key),
    KEY idx_guild_ledger_gid_time (gid, created_at),
    CONSTRAINT fk_guild_ledger_group FOREIGN KEY (gid) REFERENCES cct_groups(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 12. 公会限时展示主题与商品激活态
CREATE TABLE IF NOT EXISTS cct_guild_buffs (
    gid CHAR(36) NOT NULL,
    sku VARCHAR(48) NOT NULL,
    expires_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (gid, sku),
    CONSTRAINT fk_guild_buffs_group FOREIGN KEY (gid) REFERENCES cct_groups(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 13. 免费活动点券独立钱包（与普通点券、限时点券严格隔离）
CREATE TABLE IF NOT EXISTS cct_activity_points (
    grant_id CHAR(36) NOT NULL PRIMARY KEY,
    uid CHAR(36) NOT NULL,
    purpose VARCHAR(32) NOT NULL DEFAULT 'COSMETIC_BOX',
    source VARCHAR(64) NOT NULL,
    amount INT UNSIGNED NOT NULL,
    available INT UNSIGNED NOT NULL,
    expires DATETIME(3) NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    KEY idx_activity_points_uid_exp (uid, purpose, expires)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS cct_activity_point_usage (
    order_id CHAR(36) NOT NULL,
    grant_id CHAR(36) NOT NULL,
    amount INT UNSIGNED NOT NULL,
    refunded BOOLEAN NOT NULL DEFAULT FALSE,
    PRIMARY KEY (order_id, grant_id),
    CONSTRAINT fk_activity_usage_grant FOREIGN KEY (grant_id) REFERENCES cct_activity_points(grant_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 14. 商店账号周限购计数
CREATE TABLE IF NOT EXISTS cct_shop_weekly_usage (
    uid CHAR(36) NOT NULL,
    week_start DATE NOT NULL,
    weekly_group VARCHAR(64) NOT NULL,
    used_count INT UNSIGNED NOT NULL DEFAULT 0,
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (uid, week_start, weekly_group)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 15. 商店订单规则快照、资金来源分摊与独立交付状态
ALTER TABLE cct_shop_orders
    ADD COLUMN request_key VARCHAR(96) NULL AFTER id,
    ADD COLUMN rule_version VARCHAR(32) NULL AFTER sku,
    ADD COLUMN quantity INT UNSIGNED NOT NULL DEFAULT 1 AFTER price,
    ADD COLUMN box_type VARCHAR(64) NULL AFTER quantity,
    ADD COLUMN payment_policy VARCHAR(24) NOT NULL DEFAULT 'STANDARD' AFTER box_type,
    ADD COLUMN weekly_group VARCHAR(64) NULL AFTER payment_policy,
    ADD COLUMN weekly_week DATE NULL AFTER weekly_group,
    ADD COLUMN weekly_units INT UNSIGNED NOT NULL DEFAULT 0 AFTER weekly_week,
    ADD COLUMN activity_spent INT UNSIGNED NOT NULL DEFAULT 0 AFTER permanent,
    ADD COLUMN temp_spent INT UNSIGNED NOT NULL DEFAULT 0 AFTER activity_spent,
    ADD COLUMN delivery_state VARCHAR(24) NOT NULL DEFAULT 'NONE' AFTER state,
    ADD UNIQUE KEY uk_shop_order_request (uid, request_key);

-- 16. 邮件附件订单唯一键与原生箱型元数据
ALTER TABLE cct_mail_attachments
    ADD COLUMN order_id CHAR(36) NULL AFTER mail_id,
    ADD COLUMN line_no INT UNSIGNED NOT NULL DEFAULT 0 AFTER order_id,
    ADD COLUMN meta VARCHAR(255) NULL AFTER membership_tier,
    ADD UNIQUE KEY uk_mail_attachment_order (order_id, line_no);
