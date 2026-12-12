package cn.cctstudio.cctsystem.platform.velocity;

import java.sql.*;
import java.util.*;
import java.util.function.Predicate;

final class PartyLifecycle {
    private final Map<String,Long> aloneSince=new HashMap<>();

    boolean due(String group, int online, long now) {
        if(online>=2){
            aloneSince.remove(group);
            return false;
        }
        return now-aloneSince.computeIfAbsent(group,key->now)>=60;
    }

    static boolean canJump(Connection c,UUID sender,UUID peer)throws SQLException {
        try(var query=c.prepareStatement("""
            SELECT 1 FROM cct_members a JOIN cct_members b ON a.gid=b.gid
            WHERE a.uid=? AND b.uid=? AND a.kind='party' AND b.kind='party'
            AND a.role<>'pending' AND b.role<>'pending'
            AND NOT EXISTS(SELECT 1 FROM cct_social_preferences v WHERE v.uid=b.uid AND v.setting_id IN (3,4) AND v.setting_value=1)
            AND NOT EXISTS(SELECT 1 FROM cct_social_notes n WHERE n.blocked AND
                ((n.uid=a.uid AND n.other_id=b.uid) OR (n.uid=b.uid AND n.other_id=a.uid)))
            """)){
            query.setString(1,sender.toString());
            query.setString(2,peer.toString());
            try(var rows=query.executeQuery()){return rows.next();}
        }
    }
    static List<UUID> followers(Connection c, UUID leader) throws SQLException {
        var peers=new ArrayList<UUID>();
        try(var query=c.prepareStatement("""
            SELECT peer.uid FROM cct_members captain
            JOIN cct_members peer ON peer.gid=captain.gid AND peer.uid<>captain.uid
            WHERE captain.uid=? AND captain.kind='party' AND captain.role='leader'
              AND peer.kind='party' AND peer.role<>'pending'
            """)){
            query.setString(1,leader.toString());
            try(var rows=query.executeQuery()){
                while(rows.next())peers.add(UUID.fromString(rows.getString(1)));
            }
        }
        return peers;
    }

    synchronized void sweep(Connection c, Predicate<UUID> online, long now) throws SQLException {
        Map<String,Integer> counts=new HashMap<>();
        try(var st=c.prepareStatement("SELECT gid,uid FROM cct_members WHERE kind='party' AND role<>'pending'");
            var rs=st.executeQuery()){
            while(rs.next())counts.merge(rs.getString(1),online.test(UUID.fromString(rs.getString(2)))?1:0,Integer::sum);
        }
        aloneSince.keySet().retainAll(counts.keySet());
        for(var entry:counts.entrySet()){
            String id=entry.getKey();
            if(!due(id,entry.getValue(),now))continue;
            c.setAutoCommit(false);
            try {
                if(disband(c,id,online))aloneSince.remove(id);
                c.commit();
            } catch(SQLException|RuntimeException error){
                c.rollback();
                throw error;
            } finally { c.setAutoCommit(true); }
        }
    }

    private boolean disband(Connection c,String group,Predicate<UUID> online) throws SQLException {
        try(var lock=c.prepareStatement("SELECT id FROM cct_groups WHERE id=? AND kind='party' FOR UPDATE")){
            lock.setString(1,group);
            try(var rows=lock.executeQuery()){if(!rows.next())return true;}
        }
        List<String> active=new ArrayList<>();
        try(var members=c.prepareStatement("SELECT uid FROM cct_members WHERE gid=? AND kind='party' AND role<>'pending' FOR UPDATE")){
            members.setString(1,group);
            try(var rows=members.executeQuery()){
                while(rows.next())if(online.test(UUID.fromString(rows.getString(1))))active.add(rows.getString(1));
            }
        }
        if(active.size()>=2){aloneSince.remove(group);return false;}
        if(!active.isEmpty()){
            try(var invite=c.prepareStatement("""
                SELECT 1 FROM cct_group_requests WHERE gid=? AND mode='invite'
                AND expires>UTC_TIMESTAMP() AND expires<=UTC_TIMESTAMP()+INTERVAL 60 SECOND LIMIT 1
                """)){
                invite.setString(1,group);
                try(var rows=invite.executeQuery()){if(rows.next())return false;}
            }
            try(var notify=c.prepareStatement("""
                INSERT INTO cct_social_inbox(uid,message,expires)
                VALUES(?,'派对在线人数不足两人，已自动解散。',UTC_TIMESTAMP()+INTERVAL 30 SECOND)
                """)){
                notify.setString(1,active.getFirst());
                notify.executeUpdate();
            }
        }
        try(var delete=c.prepareStatement("DELETE FROM cct_groups WHERE id=? AND kind='party'")){
            delete.setString(1,group);
            return delete.executeUpdate()==1;
        }
    }
}
