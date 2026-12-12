ALTER TABLE cct_friends ADD COLUMN expires_at DATETIME NULL, ADD INDEX idx_friend_expiry(state,expires_at);
UPDATE cct_friends SET expires_at=UTC_TIMESTAMP()+INTERVAL 24 HOUR WHERE state='pending' AND expires_at IS NULL;
