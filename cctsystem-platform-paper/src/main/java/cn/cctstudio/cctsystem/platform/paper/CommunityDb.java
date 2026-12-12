package cn.cctstudio.cctsystem.platform.paper;

import cn.cctstudio.cctsystem.core.CctRuntime;
import cn.cctstudio.cctsystem.points.*;
import cn.cctstudio.cctsystem.storage.mysql.DatabaseProvider;
import java.sql.*;
import cn.cctstudio.cctsystem.storage.mysql.PlayerMailbox;
import java.util.*;
import java.util.concurrent.*;

final class CommunityDb {
    final CctRuntime runtime;
    CommunityDb(CctRuntime runtime){this.runtime=runtime;}
    interface Work<T>{T run(Connection c)throws SQLException;}
    static class Refused extends RuntimeException {private static final long serialVersionUID=1L; Refused(String msg){super(msg);}}
    static void check(boolean ok,String message){if(!ok)throw new Refused(message);}
    <T> CompletableFuture<T> tx(Work<T> work){
        return CompletableFuture.supplyAsync(()->{
            try(var c=runtime.providers().find(DatabaseProvider.KEY).orElseThrow().connection()){
                c.setAutoCommit(false);
                try{
                    T value=work.run(c);c.commit();return value;
                }catch(SQLException|RuntimeException e){c.rollback();throw e;}
            }catch(SQLException e){throw new CompletionException(e);}
        },runtime.executors().blocking());
    }
    private static void bind(PreparedStatement s,Object[] args)throws SQLException{
        for(int i=0;i<args.length;i++)s.setObject(i+1,args[i] instanceof UUID ? args[i].toString():args[i]);
    }
    static int update(Connection c,String sql,Object...args)throws SQLException{
        try(var s=c.prepareStatement(sql)){bind(s,args);return s.executeUpdate();}
    }
    static List<String[]> rows(Connection c,String sql,Object...args)throws SQLException{
        List<String[]> rows=new ArrayList<>();
        try(var s=c.prepareStatement(sql)){
            bind(s,args);
            try(var r=s.executeQuery()){
                while(r.next()){
                    String[] values=new String[r.getMetaData().getColumnCount()];
                    for(int i=0;i<values.length;i++)values[i]=r.getString(i+1);
                    rows.add(values);
                }
            }
        }
        return rows;
    }
    static String one(Connection c,String sql,Object...args)throws SQLException{
        var list=rows(c,sql,args);return list.isEmpty()?null:list.getFirst()[0];
    }
    static String lookup(Connection c,String name)throws SQLException{
        String id=one(c,"SELECT BIN_TO_UUID(player_uuid) FROM cct_players WHERE current_name=?",name);
        check(id!=null,"未找到玩家");return id;
    }
    static void lock(Connection c,String uid)throws SQLException{
        check(one(c,"SELECT current_name FROM cct_players WHERE player_uuid=UUID_TO_BIN(?) FOR UPDATE",uid)!=null,"玩家资料尚未同步");
    }
    static String[] profile(Connection c,String uid)throws SQLException{
        update(c,"INSERT IGNORE INTO cct_levels(uid) VALUES(?)",uid);
        return rows(c,"SELECT lvl,xp,goal,(SELECT COALESCE(SUM(available),0) FROM cct_tickets WHERE uid=? AND expires>UTC_TIMESTAMP(3)) FROM cct_levels WHERE uid=?",uid,uid).getFirst();
    }
    static final String GUILD_RANK = "mvp";
    record Purchase(UUID id,UUID user,String sku,int price,boolean temp,String type,String value,String requiredRank){
        Purchase {
            if ("guild".equals(type)) requiredRank = GUILD_RANK;
        }
        Purchase(UUID id,UUID user,String sku,int price,boolean temp,String type,String value){
            this(id,user,sku,price,temp,type,value,"default");
        }
    }
    static boolean mailed(Purchase p){
        return Set.of("MYSTERY_BOX","MYSTERY_DUST","SURVIVAL_COINS").contains(p.type);
    }
    static PlayerMailbox.Reward reward(Purchase p){
        check(p.value.matches("[1-9][0-9]{0,6}"),"商品数量无效");
        return new PlayerMailbox.Reward(PlayerMailbox.RewardType.valueOf(p.type),Integer.parseInt(p.value),null);
    }
    static int reserve(Connection c,Purchase p)throws SQLException{
        String uid=p.user.toString();
        check(p.price>0,"商品暂不可用");
        lock(c,uid);
        if(!RankGate.allows("default",p.requiredRank))
            check(RankGate.allows(RankGate.active(c,p.user),p.requiredRank),p.type.equals("guild")?"需要 MVP 或更高等级会员才能创建公会":"会员等级不足，无法购买该商品");
        check(one(c,"SELECT id FROM cct_shop_orders WHERE uid=? AND state IN ('PENDING','REVIEW') FOR UPDATE",uid)==null,"已有订单处理中");
        if(p.type.equals("guild")){
            check(one(c,"SELECT gid FROM cct_members WHERE uid=? AND kind='guild'",uid)==null,"你已有公会");
            update(c,"INSERT INTO cct_groups(id,kind,name,mode) VALUES(?,'guild',?,'pending')",p.id,p.value);
            update(c,"INSERT INTO cct_members(uid,kind,gid,role) VALUES(?,'guild',?,'pending')",uid,p.id);
        }else if(mailed(p)){reward(p);
        }else{
            check(Set.of("PREFIX","SUFFIX").contains(p.type)&&!p.value.isBlank()&&p.value.length()<=255,"商品暂不可用");
            check(one(c,"SELECT 1 FROM cct_player_titles WHERE player_uuid=UUID_TO_BIN(?) AND affix_type=? AND display_value=? AND (expires_at IS NULL OR expires_at>NOW())",uid,p.type,p.value)==null,"已拥有此称号");
        }
        int left=p.temp?cn.cctstudio.cctsystem.storage.mysql.TemporaryPoints.spend(c,p.user,p.id,p.price):p.price;
        update(c,"INSERT INTO cct_shop_orders(id,uid,sku,price,permanent,state) VALUES(?,?,?,?,?,'PENDING')",p.id,uid,p.sku,p.price,left);
        return left;
    }
    static String finish(Connection c,Purchase p,PointsMutationDisposition result)throws SQLException{
        check(update(c,"UPDATE cct_shop_orders SET state=? WHERE id=? AND state='PENDING'",result==PointsMutationDisposition.AMBIGUOUS?"REVIEW":result.name(),p.id)==1,"订单已处理");
        if(result==PointsMutationDisposition.AMBIGUOUS)return "订单待核对，请勿重复购买。";
        if(result==PointsMutationDisposition.REJECTED){
            cn.cctstudio.cctsystem.storage.mysql.TemporaryPoints.restore(c,p.id);
            if(p.type.equals("guild"))update(c,"DELETE FROM cct_groups WHERE id=? AND mode='pending'",p.id);
            return "扣款未成功，请检查可用点券。";
        }
        if(p.type.equals("guild")){
            update(c,"UPDATE cct_groups SET mode='apply' WHERE id=?",p.id);
            update(c,"UPDATE cct_members SET role='leader' WHERE gid=?",p.id);
        }else if(mailed(p)){
            PlayerMailbox.deliverStoreItem(c,p.id,p.user,reward(p));
            return "购买成功，请在邮箱领取商品。";
        }else update(c,"INSERT INTO cct_player_titles(title_id,player_uuid,affix_type,display_value,sort_weight,granted_by) VALUES(UUID_TO_BIN(?),UUID_TO_BIN(?),?,?,0,'store')",p.id,p.user,p.type,p.value);
        return p.type.equals("guild")?"公会创建成功。":"购买成功，请在称号菜单中佩戴。";
    }
    CompletableFuture<String> buy(Purchase p, java.util.function.BooleanSupplier current){
        var points=runtime.providers().find(PointsServiceProvider.KEY).orElseThrow();
        return tx(c->{
            check(current.getAsBoolean(),"商品已更新，请重新打开商店。");
            return reserve(c,p);
        }).thenCompose(left->{
            if(left==0)return CompletableFuture.completedFuture(PointsMutationDisposition.COMPLETED);
            return points.debit(p.user,left,p.id,"STORE",p.id.toString())
                .handle((r,e)->e==null?r.disposition():PointsMutationDisposition.AMBIGUOUS);
        }).thenCompose(r->tx(c->finish(c,p,r)));
    }
}
