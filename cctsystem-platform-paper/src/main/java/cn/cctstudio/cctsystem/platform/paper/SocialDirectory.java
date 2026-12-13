package cn.cctstudio.cctsystem.platform.paper;

import java.sql.*;
import java.util.*;
import static cn.cctstudio.cctsystem.platform.paper.CommunityDb.*;

final class SocialDirectory {
    record Profile(String name,String rank,String level,String guild,String guildLevel,String server,String age,String exclusive,boolean busy){}
    static final List<String> GROUPS=List.of("default","vip","vipp","mvp","mvpp","helper","mod","admin","owner");
    static String highest(String... ranks){
        String best="default";
        for(String rank:ranks)if(GROUPS.indexOf(RankGate.normalize(rank))>GROUPS.indexOf(best))best=RankGate.normalize(rank);
        return best;
    }
    static String age(long seconds){
        if(seconds<60)return "刚刚";
        long days=seconds/86400,hours=seconds/3600%24;
        if(days>0)return days+" 天"+(hours>0?" "+hours+" 小时":"")+"前";
        return hours>0?hours+" 小时前":seconds/60+" 分钟前";
    }
    static Map<String,Profile> read(Connection c,Collection<String> names)throws SQLException{
        if(names.isEmpty())return Map.of();
        String slots=String.join(",",Collections.nCopies(names.size(),"?"));
        boolean lp=one(c,"SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name IN ('luckperms_players','luckperms_user_permissions') HAVING COUNT(*)=2")!=null;
        String permissions=lp?"""
            lp.primary_group,
            (SELECT SUBSTRING(u.permission,7) FROM luckperms_user_permissions u
             WHERE u.uuid=lp.uuid AND u.value=1 AND u.server='global' AND u.world='global'
             AND u.contexts='{}' AND (u.expiry=0 OR u.expiry>UNIX_TIMESTAMP())
             AND u.permission IN ('group.owner','group.admin','group.mod','group.helper','group.mvpp','group.mvp','group.vipp','group.vip')
             ORDER BY FIELD(u.permission,'group.owner','group.admin','group.mod','group.helper','group.mvpp','group.mvp','group.vipp','group.vip') LIMIT 1)
            """:"'default',NULL";
        String sql="""
            SELECT p.current_name,COALESCE(l.lvl,1),g.name,g.lvl,o.node,
            IF(v.uid IS NOT NULL OR (o.uid IS NOT NULL AND NOT(o.public_name<=>p.current_name)),NULL,TIMESTAMPDIFF(SECOND,p.last_seen_at,NOW(3))),
            (SELECT e.tier_key FROM cct_membership_entitlements e JOIN cct_membership_tiers t USING(tier_key)
             WHERE e.player_uuid=p.player_uuid AND e.state='ACTIVE' AND e.starts_at<=UTC_TIMESTAMP(3)
             AND e.expires_at>UTC_TIMESTAMP(3) ORDER BY t.priority DESC LIMIT 1),
            IF(v.uid IS NULL AND o.public_name=p.current_name AND o.node<>'login',1,0),
            """+permissions+"""
            ,(SELECT t.display_value FROM cct_player_titles t
              WHERE t.player_uuid=p.player_uuid AND t.affix_type='PREFIX' AND t.granted_by<>'store'
              AND (t.expires_at IS NULL OR t.expires_at>UTC_TIMESTAMP(3))
              ORDER BY t.sort_weight DESC,t.created_at DESC,t.title_id DESC LIMIT 1)
             ,EXISTS(SELECT 1 FROM cct_social_preferences status WHERE status.uid=BIN_TO_UUID(p.player_uuid) AND status.setting_id=5 AND status.setting_value=1)
             FROM cct_players p LEFT JOIN cct_levels l ON l.uid=BIN_TO_UUID(p.player_uuid)
             LEFT JOIN cct_members m ON m.uid=BIN_TO_UUID(p.player_uuid) AND m.kind='guild' AND m.role<>'pending'
             LEFT JOIN cct_groups g ON g.id=m.gid
             LEFT JOIN cct_presence o ON o.uid=BIN_TO_UUID(p.player_uuid) AND o.updated>UTC_TIMESTAMP()-INTERVAL 30 SECOND
             LEFT JOIN cct_social_preferences v ON v.uid=BIN_TO_UUID(p.player_uuid) AND v.setting_id=3 AND v.setting_value=1
            """+(lp?" LEFT JOIN luckperms_players lp ON lp.uuid=BIN_TO_UUID(p.player_uuid) ":"")+
            " WHERE p.current_name IN ("+slots+")";
        var result=new TreeMap<String,Profile>(String.CASE_INSENSITIVE_ORDER);
        for(var r:rows(c,sql,names.toArray())){
            String rank=highest(r[6],r[9],Set.of("owner","admin","mod","helper").contains(Objects.toString(r[8],""))?r[8]:null);
            result.put(r[0],new Profile(r[0],rank,r[1],r[2],r[3],"1".equals(r[7])?r[4]:null,
                r[5]==null?null:age(Long.parseLong(r[5])),r[10],"1".equals(r[11])));
        }
        return result;
    }
    static Map<UUID,String[]> readRanksByUuid(Connection c,Collection<UUID> ids)throws SQLException{
        if(ids.isEmpty())return Map.of();
        var unique=ids.stream().filter(Objects::nonNull).distinct().toList();
        if(unique.isEmpty())return Map.of();
        String slots=String.join(",",Collections.nCopies(unique.size(),"UUID_TO_BIN(?)"));
        boolean lp=one(c,"SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name IN ('luckperms_players','luckperms_user_permissions') HAVING COUNT(*)=2")!=null;
        String permissions=lp?"""
            lp.primary_group,
            (SELECT SUBSTRING(u.permission,7) FROM luckperms_user_permissions u
             WHERE u.uuid=lp.uuid AND u.value=1 AND u.server='global' AND u.world='global'
             AND u.contexts='{}' AND (u.expiry=0 OR u.expiry>UNIX_TIMESTAMP())
             AND u.permission IN ('group.owner','group.admin','group.mod','group.helper','group.mvpp','group.mvp','group.vipp','group.vip')
             ORDER BY FIELD(u.permission,'group.owner','group.admin','group.mod','group.helper','group.mvpp','group.mvp','group.vipp','group.vip') LIMIT 1)
            """:"'default',NULL";
        String sql="""
            SELECT BIN_TO_UUID(p.player_uuid),p.current_name,
            (SELECT e.tier_key FROM cct_membership_entitlements e JOIN cct_membership_tiers t USING(tier_key)
             WHERE e.player_uuid=p.player_uuid AND e.state='ACTIVE' AND e.starts_at<=UTC_TIMESTAMP(3)
             AND e.expires_at>UTC_TIMESTAMP(3) ORDER BY t.priority DESC LIMIT 1),
            """+permissions+"""
            ,(SELECT t.display_value FROM cct_player_titles t
              WHERE t.player_uuid=p.player_uuid AND t.affix_type='PREFIX' AND t.granted_by<>'store'
              AND (t.expires_at IS NULL OR t.expires_at>UTC_TIMESTAMP(3))
              ORDER BY t.sort_weight DESC,t.created_at DESC,t.title_id DESC LIMIT 1)
            FROM cct_players p
            """+(lp?" LEFT JOIN luckperms_players lp ON lp.uuid=BIN_TO_UUID(p.player_uuid) ":"")+
            " WHERE p.player_uuid IN ("+slots+")";
        var result=new HashMap<UUID,String[]>();
        for(var r:rows(c,sql,unique.stream().map(UUID::toString).toArray())){
            String rank=highest(r[2],r[4],Set.of("owner","admin","mod","helper").contains(Objects.toString(r[3],""))?r[3]:null);
            result.put(UUID.fromString(r[0]),new String[]{r[1],rank,r[5]});
        }
        return result;
    }
    static String target(String[] row){return row[2].substring(row[2].lastIndexOf(' ')+1);}
    static List<String[]> enrich(Connection c,List<String[]> data)throws SQLException{
        var map=read(c,data.stream().map(SocialDirectory::target).toList());
        var result=new ArrayList<String[]>();
        for(var row:data){
            var p=map.get(target(row));if(p==null)continue;
            result.add(new String[]{row[0],row[1],row[2],row[3],p.rank,p.level,p.guild,p.guildLevel,p.server,p.age,p.exclusive,Boolean.toString(p.busy)});
        }
        return result;
    }
}
