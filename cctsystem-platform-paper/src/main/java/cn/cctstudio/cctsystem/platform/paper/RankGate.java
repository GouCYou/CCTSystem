package cn.cctstudio.cctsystem.platform.paper;

import java.sql.*;
import java.util.*;
import net.luckperms.api.model.group.Group;
import net.luckperms.api.model.user.User;
import net.luckperms.api.node.NodeType;
import static cn.cctstudio.cctsystem.platform.paper.CommunityDb.*;

final class RankGate {
    static final List<String> KEYS=List.of("default","vip","vipp","mvp","mvpp","helper","mod","admin","owner");
    static String normalize(String raw){
        if(raw==null||raw.isBlank())return "default";
        return raw.strip().toLowerCase(Locale.ROOT).replace("_plus","p").replace("+","p");
    }
    static String highest(String... ranks){
        String best="default";
        for(String rank:ranks){
            String norm=normalize(rank);
            if(KEYS.indexOf(norm)>KEYS.indexOf(best))best=norm;
        }
        return best;
    }
    static boolean allows(String actual,String required){
        int need=KEYS.indexOf(normalize(required));
        return need==0||need>0&&KEYS.indexOf(normalize(actual))>=need;
    }
    static String label(String key){
        return switch(normalize(key)){
            case "vip"->"&a[VIP]";
            case "vipp"->"&a[VIP&e+&a]";
            case "mvp"->"&b[MVP]";
            case "mvpp"->"&6[MVP&e+&6]";
            case "helper"->"&2[志愿者]";
            case "mod"->"&6[客服]";
            case "admin"->"&c[管理员]";
            case "owner"->"&4[服主]";
            case "default"->"&7";
            default->"&c暂不可用";
        };
    }
    static String display(String rank) {
        return switch (normalize(rank)) {
            case "vip" -> "VIP";
            case "vipp" -> "VIP+";
            case "mvp" -> "MVP";
            case "mvpp" -> "MVP+";
            case "helper", "mod", "admin", "owner" -> normalize(rank).toUpperCase(Locale.ROOT);
            default -> "普通玩家";
        };
    }

    // Membership timestamps are stored as UTC. Staff permissions alone have no expiry.
    static String membershipExpiry(Connection c, String uid) throws SQLException {
        return Objects.requireNonNullElse(one(c, """
            SELECT DATE_FORMAT(DATE_ADD(e.expires_at, INTERVAL 8 HOUR), '%Y-%m-%d %H:%i')
            FROM cct_membership_entitlements e JOIN cct_membership_tiers t ON t.tier_key=e.tier_key
            WHERE e.player_uuid=UUID_TO_BIN(?) AND e.state='ACTIVE'
              AND e.starts_at<=UTC_TIMESTAMP(3) AND e.expires_at>UTC_TIMESTAMP(3)
            ORDER BY t.priority DESC, e.expires_at DESC LIMIT 1
            """, uid), "无");
    }

    static String active(Connection c,UUID id)throws SQLException{
        String paid=normalize(one(c,"""
            SELECT e.tier_key FROM cct_membership_entitlements e
            JOIN cct_membership_tiers t ON t.tier_key=e.tier_key
            WHERE e.player_uuid=UUID_TO_BIN(?) AND e.state='ACTIVE'
            AND e.starts_at<=UTC_TIMESTAMP(3) AND e.expires_at>UTC_TIMESTAMP(3)
            ORDER BY t.priority DESC LIMIT 1
            """,id));
        boolean lp=one(c,"SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name IN ('luckperms_players','luckperms_user_permissions') HAVING COUNT(*)=2")!=null;
        if(!lp)return paid;
        String uid=id.toString();
        String primary=one(c,"SELECT primary_group FROM luckperms_players WHERE uuid=?",uid);
        String inherited=one(c,"""
            SELECT SUBSTRING(permission,7) FROM luckperms_user_permissions
            WHERE uuid=? AND value=1 AND server='global' AND world='global'
            AND contexts='{}' AND (expiry=0 OR expiry>UNIX_TIMESTAMP())
            AND permission IN ('group.owner','group.admin','group.mod','group.helper','group.mvpp','group.mvp','group.vipp','group.vip')
            ORDER BY FIELD(permission,'group.owner','group.admin','group.mod','group.helper','group.mvpp','group.mvp','group.vipp','group.vip') LIMIT 1
            """,uid);
        return highest(paid,primary,inherited);
    }
    static String live(User user){
        if(user==null)return "default";
        String best=highest(user.getPrimaryGroup());
        for(Group group:user.getInheritedGroups(user.getQueryOptions())){
            best=highest(best,group.getName());
        }
        for(var node:user.data().toCollection()){
            if(NodeType.INHERITANCE.matches(node)){
                var inheritance=NodeType.INHERITANCE.cast(node);
                if(inheritance.getValue()&&!inheritance.hasExpired()&&inheritance.getContexts().isEmpty()){
                    best=highest(best,inheritance.getGroupName());
                }
            }
        }
        return best;
    }
}
