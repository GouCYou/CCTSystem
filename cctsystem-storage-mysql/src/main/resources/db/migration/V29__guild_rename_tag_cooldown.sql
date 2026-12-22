-- V29: 公会改名（30 天冷却）与公会简称修改（7 天冷却）时间戳
ALTER TABLE cct_groups
    ADD COLUMN renamed_at DATETIME(3) NULL AFTER closing,
    ADD COLUMN tag_changed_at DATETIME(3) NULL AFTER renamed_at;
