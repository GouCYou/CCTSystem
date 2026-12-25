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
    static final int DEADLOCK_MAX_RETRIES = 3;
    static boolean isRetryableLockFailure(Throwable error){
        for(Throwable cur=error;cur!=null;cur=cur.getCause()){
            if(cur instanceof SQLException sql){
                for(SQLException next=sql;next!=null;next=next.getNextException()){
                    int code=next.getErrorCode();
                    String state=next.getSQLState();
                    if(code==1213||code==1205||"40001".equals(state))return true;
                }
            }
        }
        return false;
    }
    <T> CompletableFuture<T> tx(Work<T> work){
        return CompletableFuture.supplyAsync(()->{
            SQLException last=null;
            for(int attempt=0;attempt<=DEADLOCK_MAX_RETRIES;attempt++){
                try(var c=runtime.providers().find(DatabaseProvider.KEY).orElseThrow().connection()){
                    c.setAutoCommit(false);
                    try{
                        T value=work.run(c);c.commit();return value;
                    }catch(SQLException|RuntimeException e){
                        try{c.rollback();}catch(SQLException suppressed){e.addSuppressed(suppressed);}
                        throw e;
                    }
                }catch(SQLException e){
                    if(attempt<DEADLOCK_MAX_RETRIES&&isRetryableLockFailure(e)){
                        last=e;
                        try{Thread.sleep(25L*(attempt+1)+ThreadLocalRandom.current().nextInt(35));}
                        catch(InterruptedException ie){Thread.currentThread().interrupt();throw new CompletionException(e);}
                        continue;
                    }
                    throw new CompletionException(e);
                }
            }
            throw new CompletionException(last);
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
        ProgressionEngine.ensureLevelRow(c,uid);
        return rows(c,"SELECT lvl,xp,goal,(SELECT COALESCE(SUM(available),0) FROM cct_tickets WHERE uid=? AND expires>UTC_TIMESTAMP(3)) FROM cct_levels WHERE uid=?",uid,uid).getFirst();
    }
    static final String GUILD_RANK = "mvp";
    static final String POLICY_STANDARD = "STANDARD";
    static final String POLICY_ALLOW_TEMPORARY = "ALLOW_TEMPORARY";
    static final String POLICY_ACTIVITY_ONLY = "ACTIVITY_ONLY";
    record Purchase(
        UUID id, UUID user, String sku, int price, boolean temp, String type, String value, String requiredRank,
        String boxType, String paymentPolicy, String weeklyGroup, int weeklyLimit, int weeklyUnits,
        String ruleVersion, String requestKey
    ){
        Purchase {
            if ("guild".equals(type)) requiredRank = GUILD_RANK;
            if (paymentPolicy == null || paymentPolicy.isBlank()) {
                paymentPolicy = temp ? POLICY_ALLOW_TEMPORARY : POLICY_STANDARD;
            } else {
                paymentPolicy = paymentPolicy.toUpperCase(Locale.ROOT);
            }
            if (POLICY_ACTIVITY_ONLY.equals(paymentPolicy)) temp = false;
            if (weeklyGroup != null && weeklyGroup.isBlank()) weeklyGroup = null;
            if (weeklyUnits < 0) weeklyUnits = 0;
            if (weeklyLimit < 0) weeklyLimit = 0;
            if (weeklyGroup != null && weeklyLimit > 0 && weeklyUnits == 0) weeklyUnits = 1;
            if (boxType != null && boxType.isBlank()) boxType = null;
            if (requestKey != null && requestKey.isBlank()) requestKey = null;
        }
        Purchase(UUID id,UUID user,String sku,int price,boolean temp,String type,String value,String requiredRank){
            this(id,user,sku,price,temp,type,value,requiredRank,null,temp?POLICY_ALLOW_TEMPORARY:POLICY_STANDARD,null,0,0,null,null);
        }
        Purchase(UUID id,UUID user,String sku,int price,boolean temp,String type,String value){
            this(id,user,sku,price,temp,type,value,"default");
        }
    }
    static boolean mailed(Purchase p){
        return Set.of("MYSTERY_BOX","MYSTERY_DUST","MYSTERY_GIFT","SURVIVAL_COINS").contains(p.type);
    }
    static PlayerMailbox.Reward reward(Purchase p){
        check(p.value.matches("[1-9][0-9]{0,6}"),"商品数量无效");
        var rewardType=PlayerMailbox.RewardType.valueOf(p.type);
        String meta=rewardType==PlayerMailbox.RewardType.MYSTERY_BOX?p.boxType():null;
        return new PlayerMailbox.Reward(rewardType,Integer.parseInt(p.value),null,meta);
    }
    static int reserve(Connection c,Purchase p)throws SQLException{
        String uid=p.user.toString();
        check(p.price>0,"商品暂不可用");
        lock(c,uid);
        if(!RankGate.allows("default",p.requiredRank))
            check(RankGate.allows(RankGate.active(c,p.user),p.requiredRank),p.type.equals("guild")?"需要 MVP 或更高等级会员才能创建公会":"会员等级不足，无法购买该商品");
        check(one(c,"SELECT id FROM cct_shop_orders WHERE uid=? AND state IN ('PENDING','REVIEW') FOR UPDATE",uid)==null,"已有订单处理中");
        if(p.requestKey()!=null){
            check(one(c,"SELECT id FROM cct_shop_orders WHERE uid=? AND request_key=?",uid,p.requestKey())==null,"重复的购买请求");
        }
        int quantity=1;
        if(p.type.equals("guild")){
            check(p.value!=null&&p.value.matches(CommunityGroups.GUILD_NAME_REGEX),"公会名称需为 2 至 16 字，仅限中文、英文和数字，不能包含任何符号");
            check(one(c,"SELECT gid FROM cct_members WHERE uid=? AND kind='guild'",uid)==null,"你已有公会");
            update(c,"INSERT INTO cct_groups(id,kind,name,mode) VALUES(?,'guild',?,'pending')",p.id,p.value);
            update(c,"INSERT INTO cct_members(uid,kind,gid,role) VALUES(?,'guild',?,'pending')",uid,p.id);
        }else if(mailed(p)){
            quantity=reward(p).amount();
        }else{
            check(Set.of("PREFIX","SUFFIX").contains(p.type)&&!p.value.isBlank()&&p.value.length()<=255,"商品暂不可用");
            check(one(c,"SELECT 1 FROM cct_player_titles WHERE player_uuid=UUID_TO_BIN(?) AND affix_type=? AND display_value=? AND (expires_at IS NULL OR expires_at>NOW())",uid,p.type,p.value)==null,"已拥有此称号");
        }
        java.time.LocalDate weekStart=null;
        int reservedUnits=0;
        if(p.weeklyGroup()!=null&&p.weeklyLimit()>0){
            weekStart=ProgressionFormula.beijingWeekStart(java.time.Instant.now());
            update(c,"INSERT IGNORE INTO cct_shop_weekly_usage(uid,week_start,weekly_group,used_count) VALUES(?,?,?,0)",
                uid,java.sql.Date.valueOf(weekStart),p.weeklyGroup());
            int used=Integer.parseInt(one(c,"SELECT used_count FROM cct_shop_weekly_usage WHERE uid=? AND week_start=? AND weekly_group=? FOR UPDATE",
                uid,java.sql.Date.valueOf(weekStart),p.weeklyGroup()));
            check(used+p.weeklyUnits()<=p.weeklyLimit(),"已达本周限购上限（"+used+" / "+p.weeklyLimit()+"）");
            update(c,"UPDATE cct_shop_weekly_usage SET used_count=used_count+? WHERE uid=? AND week_start=? AND weekly_group=?",
                p.weeklyUnits(),uid,java.sql.Date.valueOf(weekStart),p.weeklyGroup());
            reservedUnits=p.weeklyUnits();
        }
        int left;
        int activitySpent=0;
        int tempSpent=0;
        if(POLICY_ACTIVITY_ONLY.equals(p.paymentPolicy())){
            check(cn.cctstudio.cctsystem.storage.mysql.ActivityPoints.spendExact(
                c,p.user,p.id,cn.cctstudio.cctsystem.storage.mysql.ActivityPoints.PURPOSE_COSMETIC_BOX,p.price),
                "免费活动点券不足，无法购买该商品");
            left=0;
            activitySpent=p.price;
        }else if(POLICY_ALLOW_TEMPORARY.equals(p.paymentPolicy())||p.temp){
            left=cn.cctstudio.cctsystem.storage.mysql.TemporaryPoints.spend(c,p.user,p.id,p.price);
            tempSpent=p.price-left;
        }else{
            left=p.price;
        }
        update(c,"""
            INSERT INTO cct_shop_orders(
                id,request_key,uid,sku,rule_version,price,quantity,box_type,payment_policy,
                weekly_group,weekly_week,weekly_units,permanent,activity_spent,temp_spent,state,delivery_state
            ) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'PENDING','PENDING_PAYMENT')
            """,p.id,p.requestKey(),uid,p.sku,p.ruleVersion(),p.price,quantity,p.boxType(),p.paymentPolicy(),
            p.weeklyGroup(),weekStart==null?null:java.sql.Date.valueOf(weekStart),reservedUnits,left,activitySpent,tempSpent);
        return left;
    }
    static String finish(Connection c,Purchase p,PointsMutationDisposition result)throws SQLException{
        var orderRows=rows(c,"SELECT weekly_group,weekly_week,weekly_units,activity_spent FROM cct_shop_orders WHERE id=? AND state='PENDING' FOR UPDATE",p.id);
        check(!orderRows.isEmpty(),"订单已处理");
        String weeklyGroup=orderRows.getFirst()[0];
        String weeklyWeek=orderRows.getFirst()[1];
        int weeklyUnits=Integer.parseInt(orderRows.getFirst()[2]);
        int activitySpent=Integer.parseInt(orderRows.getFirst()[3]);

        String nextState=result==PointsMutationDisposition.AMBIGUOUS?"REVIEW":result.name();
        String nextDelivery=switch(result){
            case AMBIGUOUS -> "REVIEW";
            case REJECTED -> "CANCELLED";
            case COMPLETED -> mailed(p)?"PENDING":"DELIVERED";
        };
        check(update(c,"UPDATE cct_shop_orders SET state=?,delivery_state=? WHERE id=? AND state='PENDING'",nextState,nextDelivery,p.id)==1,"订单已处理");
        if(result==PointsMutationDisposition.AMBIGUOUS)return "订单待核对，请勿重复购买.";
        if(result==PointsMutationDisposition.REJECTED){
            cn.cctstudio.cctsystem.storage.mysql.TemporaryPoints.restore(c,p.id);
            if(activitySpent>0)cn.cctstudio.cctsystem.storage.mysql.ActivityPoints.restore(c,p.id);
            if(weeklyGroup!=null&&weeklyWeek!=null&&weeklyUnits>0){
                update(c,"UPDATE cct_shop_weekly_usage SET used_count=GREATEST(0,used_count-?) WHERE uid=? AND week_start=? AND weekly_group=?",
                    weeklyUnits,p.user.toString(),weeklyWeek,weeklyGroup);
            }
            if(p.type.equals("guild"))update(c,"DELETE FROM cct_groups WHERE id=? AND mode='pending'",p.id);
            return "扣款未成功，请检查可用点券.";
        }
        if(p.type.equals("guild")){
            update(c,"UPDATE cct_groups SET mode='apply' WHERE id=?",p.id);
            update(c,"UPDATE cct_members SET role='leader' WHERE gid=?",p.id);
        }else if(mailed(p)){
            boolean lobbyCosmetic=Set.of("MYSTERY_BOX","MYSTERY_DUST","MYSTERY_GIFT").contains(p.type);
            String body=lobbyCosmetic
                ?"购买成功，已自动发放到大厅神秘宝库与装扮账户."
                :"购买成功，已自动发放至账户.";
            PlayerMailbox.deliverStoreItem(c,p.id,p.user,reward(p),"商店直发",body);
            return lobbyCosmetic
                ?"购买成功！在大厅将立即直接发放到账（在其他子服进入大厅后自动到账，无需领取邮件）."
                :"购买成功，商品正在自动直发到账.";
        }else update(c,"INSERT INTO cct_player_titles(title_id,player_uuid,affix_type,display_value,sort_weight,granted_by) VALUES(UUID_TO_BIN(?),UUID_TO_BIN(?),?,?,0,'store')",p.id,p.user,p.type,p.value);
        return p.type.equals("guild")?"公会创建成功.":"购买成功，请在称号菜单中佩戴.";
    }
    CompletableFuture<String> buy(Purchase p, java.util.function.BooleanSupplier current){
        var points=runtime.providers().find(PointsServiceProvider.KEY).orElseThrow();
        return tx(c->{
            check(current.getAsBoolean(),"商品已更新，请重新打开商店.");
            return reserve(c,p);
        }).thenCompose(left->{
            if(left==0)return CompletableFuture.completedFuture(PointsMutationDisposition.COMPLETED);
            return points.debit(p.user,left,p.id,"STORE",p.id.toString())
                .handle((r,e)->e==null?r.disposition():PointsMutationDisposition.AMBIGUOUS);
        }).thenCompose(r->tx(c->finish(c,p,r)));
    }
}
