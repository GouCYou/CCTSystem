package cn.cctstudio.cctsystem.platform.paper;

import java.sql.*;
import java.util.*;
import net.luckperms.api.model.user.User;
import net.luckperms.api.node.NodeType;
import static cn.cctstudio.cctsystem.platform.paper.CommunityDb.*;

final class RankGate {
    static final List<String> KEYS=List.of("default","vip","vipp","mvp","mvpp");
    static String normalize(String raw){
        if(raw==null||raw.isBlank())return "default";
        return raw.strip().toLowerCase(Locale.ROOT).replace("_plus","p").replace("+","p");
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
            case "default"->"&7";
            default->"&c暂不可用";
        };
    }
    static String active(Connection c,UUID id)throws SQLException{
        return normalize(one(c,"""
            SELECT e.tier_key FROM cct_membership_entitlements e
            JOIN cct_membership_tiers t ON t.tier_key=e.tier_key
            WHERE e.player_uuid=UUID_TO_BIN(?) AND e.state='ACTIVE'
            AND e.starts_at<=UTC_TIMESTAMP(3) AND e.expires_at>UTC_TIMESTAMP(3)
            ORDER BY t.priority DESC LIMIT 1
            """,id));
    }
    static String live(User user){
        if(user==null)return "default";
        return user.data().toCollection().stream().filter(NodeType.INHERITANCE::matches)
            .map(NodeType.INHERITANCE::cast).filter(n->n.getValue()&&!n.hasExpired()&&n.getContexts().isEmpty())
            .map(n->normalize(n.getGroupName())).filter(KEYS::contains)
            .max(Comparator.comparingInt(KEYS::indexOf)).orElse("default");
    }
}
