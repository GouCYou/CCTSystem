-- V30: 邮件支持玩家手动删除（软删除），已阅邮件保留至手动删除
ALTER TABLE cct_player_mail
    ADD COLUMN deleted_at BIGINT NULL AFTER read_at;
