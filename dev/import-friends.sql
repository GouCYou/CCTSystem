-- Run once after stopping writes on the old proxy. Keep the source tables for rollback.
START TRANSACTION;
INSERT IGNORE INTO cct_friends(a,b,state,sender)
SELECT LEAST(x.player_uuid,y.player_uuid),GREATEST(x.player_uuid,y.player_uuid),'friends',x.player_uuid
FROM fr_friend_assignment f JOIN fr_players x ON x.player_id=f.friend1_id JOIN fr_players y ON y.player_id=f.friend2_id
WHERE x.player_uuid<>y.player_uuid AND IS_UUID(x.player_uuid) AND IS_UUID(y.player_uuid);
INSERT IGNORE INTO cct_friends(a,b,state,sender,expires_at)
SELECT LEAST(x.player_uuid,y.player_uuid),GREATEST(x.player_uuid,y.player_uuid),'pending',x.player_uuid,UTC_TIMESTAMP()+INTERVAL 24 HOUR
FROM fr_friend_request_assignment f JOIN fr_players x ON x.player_id=f.requester_id JOIN fr_players y ON y.player_id=f.receiver_id
WHERE x.player_uuid<>y.player_uuid AND IS_UUID(x.player_uuid) AND IS_UUID(y.player_uuid);
INSERT IGNORE INTO cct_social_preferences(uid,setting_id,setting_value)
SELECT p.player_uuid,s.settings_id,s.settings_worth FROM fr_settings s JOIN fr_players p ON p.player_id=s.player_id
WHERE IS_UUID(p.player_uuid) AND s.settings_id IN (0,1,2,3,4,101);
INSERT IGNORE INTO cct_last_contact(uid,other_id)
SELECT a.player_uuid,b.player_uuid FROM fr_last_player_wrote_to f JOIN fr_players a ON a.player_id=f.player_id
JOIN fr_players b ON b.player_id=f.written_to_id WHERE IS_UUID(a.player_uuid) AND IS_UUID(b.player_uuid);
SELECT state,count(*) FROM cct_friends GROUP BY state;
COMMIT;
