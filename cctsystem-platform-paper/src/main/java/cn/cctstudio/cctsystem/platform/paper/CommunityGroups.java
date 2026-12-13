package cn.cctstudio.cctsystem.platform.paper;
import java.sql.*;
import java.util.*;
import static cn.cctstudio.cctsystem.platform.paper.CommunityDb.*;

final class CommunityGroups {
    record Style(String key,int level,int cost,String color,String name){}
    final List<Integer> caps;
    final Map<String,Style> styles;
    CommunityGroups(List<Integer> caps,Map<String,Style> styles){
        check(caps.size()==10&&caps.stream().allMatch(n->n>0&&n<=50),"公会人数配置无效");
        this.caps=List.copyOf(caps);this.styles=Map.copyOf(styles);
    }
    static boolean setting(Connection c,String uid,int key)throws SQLException{
        String raw=one(c,"SELECT setting_value FROM cct_social_preferences WHERE uid=? AND setting_id=?",uid,key);
        return raw==null?key==0:yes(raw);
    }
    static boolean blocked(Connection c,String a,String b)throws SQLException{
        return one(c,"SELECT 1 FROM cct_social_notes WHERE blocked AND ((uid=? AND other_id=?) OR (uid=? AND other_id=?))",a,b,b,a)!=null;
    }
    static String playerName(Connection c,String uid)throws SQLException{
        return one(c,"SELECT current_name FROM cct_players WHERE player_uuid=UUID_TO_BIN(?)",uid);
    }
    String friend(Connection c,String uid,String action,String name)throws SQLException{
        if(action.equals("setting")){
            check(Set.of("0","1","2","3","4","5","101").contains(name),"无效设置");
            int key=Integer.parseInt(name);
            update(c,"REPLACE INTO cct_social_preferences VALUES(?,?,?)",uid,key,!setting(c,uid,key));
            if(key==101)return setting(c,uid,key)?"已关闭好友上下线提醒。":"已开启好友上下线提醒。";
            return "隐私设置已更新。";
        }
        String[] parts=name.split(" ",2);
        String other=lookup(c,parts[0]);
        check(!uid.equals(other),"不能选择自己");
        String a=uid.compareTo(other)<0?uid:other,b=uid.equals(a)?other:uid;
        update(c,"DELETE FROM cct_friends WHERE a=? AND b=? AND state='pending' AND expires_at<=UTC_TIMESTAMP()",a,b);
        switch(action){
            case "block","unblock"->{
                update(c,"INSERT INTO cct_social_notes(uid,other_id,blocked) VALUES(?,?,?) ON DUPLICATE KEY UPDATE blocked=?",uid,other,action.equals("block"),action.equals("block"));
                if(action.equals("block"))update(c,"DELETE FROM cct_friends WHERE a=? AND b=?",a,b);
                return "黑名单已更新。";
            }
            case "note","favorite"->{
                check(one(c,"SELECT 1 FROM cct_friends WHERE a=? AND b=? AND state='friends'",a,b)!=null,"需要先成为好友");
                update(c,"INSERT IGNORE INTO cct_social_notes(uid,other_id) VALUES(?,?)",uid,other);
                if(action.equals("favorite"))update(c,"UPDATE cct_social_notes SET favorite=NOT favorite WHERE uid=? AND other_id=?",uid,other);
                else{
                    String note=parts.length==1?"":parts[1];
                    check(note.matches("[一-鿿a-zA-Z0-9_ ]{0,24}"),"备注最多 24 字");
                    update(c,"UPDATE cct_social_notes SET note=? WHERE uid=? AND other_id=?",note,uid,other);
                }
            }
            case "add"->{
                check(setting(c,other,0)&&!blocked(c,a,b),"对方暂不接收申请");
                check(update(c,"INSERT IGNORE INTO cct_friends(a,b,state,sender,expires_at) VALUES(?,?,'pending',?,UTC_TIMESTAMP()+INTERVAL 24 HOUR)",a,b,uid)==1,"已有关系或申请");
                notify(c,other,"@friend|"+playerName(c,uid));
                return "@sent|"+parts[0];
            }
            case "accept"->check(update(c,"UPDATE cct_friends SET state='friends',expires_at=NULL WHERE a=? AND b=? AND state='pending' AND sender=?",a,b,other)==1,"没有该申请");
            case "remove","deny"->check(update(c,"DELETE FROM cct_friends WHERE a=? AND b=? AND (?='remove' OR state='pending')",a,b,action)==1,"没有该关系");
            default->throw new Refused("用法 /cct friends add|accept|deny|remove 玩家名");
        }
        if(action.equals("accept")){
            notify(c,other,"@added|"+playerName(c,uid));
            return "@added|"+parts[0];
        }
        if(action.equals("remove"))return "@removed|"+parts[0];
        if(action.equals("deny"))return "已取消与 "+parts[0]+" 的好友申请。";
        return "好友列表已更新。";
    }
    static String[] group(Connection c,String uid,String kind,boolean lock)throws SQLException{
        var result=rows(c,"SELECT g.id,m.role,g.lvl,g.mode,g.listed,g.notice,g.tag,g.coins,g.style,m.wearing,g.permissions,g.name,g.closing,g.guild_xp,g.motd1,g.motd2,g.motd3 FROM cct_members m JOIN cct_groups g ON m.gid=g.id WHERE m.uid=? AND m.kind=? AND m.role<>'pending'"+(lock?" FOR UPDATE":""),uid,kind);
        return result.isEmpty()?null:result.getFirst();
    }
    String suffix(String[] g){
        if(g==null||Integer.parseInt(g[2])<5||g[6].isBlank()||!yes(g[9]))return "";
        Style s=styles.get(g[8]);
        String color=s==null||Integer.parseInt(g[2])<s.level?"f":s.color;
        return " &r&7[&"+String.join("&",color.split(""))+g[6]+"&r&7]&r";
    }
    static boolean yes(String v){return "1".equals(v)||"true".equalsIgnoreCase(v);}
    static String role(String v){return switch(v){case "leader"->"会长";case "deputy"->"副会长";case "admin"->"管理员";default->"成员";};}
    String change(Connection c,String uid,String kind,String op,String value)throws SQLException{
        boolean guild=kind.equals("guild");
        lock(c,uid);
        var g=group(c,uid,kind,true);
        if(g!=null&&Set.of("join","accept").contains(op))throw new Refused(guild?"请先退出当前公会":"请先退出当前派对");
        if(op.equals("deny")){
            String gid=one(c,"SELECT id FROM cct_groups WHERE kind=? AND "+(guild?"name=?":"id=(SELECT gid FROM cct_members WHERE kind='party' AND uid=?)"),kind,guild?value:lookup(c,value));
            check(update(c,"DELETE FROM cct_group_requests WHERE uid=? AND gid=? AND mode='invite'",uid,gid)>0,"邀请已失效");
            return "已拒绝邀请。";
        }
        if(g==null){
            if(!guild&&(op.equals("create")||op.equals("invite"))){
                String id=UUID.randomUUID().toString();
                update(c,"INSERT INTO cct_groups(id,kind,mode) VALUES(?,'party','invite')",id);
                update(c,"INSERT INTO cct_members(uid,kind,gid,role) VALUES(?,'party',?,'leader')",uid,id);
                if(op.equals("create"))return "已创建队伍。";
                g=group(c,uid,kind,true);
            }else{
                check(op.equals("join")||op.equals("accept"),"请先加入"+(guild?"公会":"队伍"));
                var matches=rows(c,"SELECT id,mode,lvl FROM cct_groups WHERE kind=? AND mode<>'pending' AND "+(guild?"name=?":"id=(SELECT gid FROM cct_members WHERE kind='party' AND uid=?)")+" FOR UPDATE",kind,guild?value:lookup(c,value));
                check(!matches.isEmpty(),"未找到目标");var target=matches.getFirst();
                boolean invited=update(c,"DELETE FROM cct_group_requests WHERE gid=? AND uid=? AND mode='invite' AND expires>UTC_TIMESTAMP()",target[0],uid)>0;
                if(!invited){
                    check(!op.equals("accept"),"邀请已失效");
                    check(!target[1].equals("invite"),"需要邀请才能加入");
                    if(target[1].equals("apply")){
                        request(c,target[0],uid,"apply");return "已提交入会申请。";
                    }
                }
                join(c,target[0],uid,kind,Integer.parseInt(target[2]));
                return guild?"你加入了公会 &b"+value+"&e！":"@accepted|"+value;
            }
        }
        String id=g[0];int lvl=Integer.parseInt(g[2]);boolean leader=g[1].equals("leader");
        if(!guild&&op.equals("summon")){
            String target=lookup(c,value);
            check(!uid.equals(target)&&!blocked(c,uid,target)&&!setting(c,uid,3),"无法邀请该玩家");
            check(one(c,"SELECT uid FROM cct_members WHERE gid=? AND uid=? AND role<>'pending'",g[0],target)!=null,"对方不在你的派对中");
            check(one(c,"SELECT uid FROM cct_presence WHERE uid=? AND public_name=? AND updated>UTC_TIMESTAMP()-INTERVAL 30 SECOND",uid,playerName(c,uid))!=null,"当前无法发送邀请");
            check(one(c,"SELECT uid FROM cct_presence WHERE uid=? AND node<>'login' AND updated>UTC_TIMESTAMP()-INTERVAL 30 SECOND",target)!=null,"对方不在线");
            update(c,"INSERT INTO cct_social_inbox(uid,gid,message,expires) VALUES(?,?,?,UTC_TIMESTAMP()+INTERVAL 60 SECOND)",target,g[0],"@summon|"+playerName(c,uid));
            return "已邀请 "+value+" 前往你所在的子服。";
        }
        String permission=switch(op){case "motd"->"notice";case "reject"->"approve";default->op;};
        check(SocialRows.can(g,permission)||Set.of("leave","wear").contains(op),"没有管理权限");
        check(guild||Set.of("invite","leave","disband","kick","transfer","promote","demote").contains(op),"派对不支持此操作");
        String response="操作成功。";
        switch(op){
            case "invite"->{
                String to=lookup(c,value);
                check(!to.equals(uid)&&!blocked(c,to,uid),"无法邀请");
                if(!guild&&setting(c,to,1))check(one(c,"SELECT 1 FROM cct_friends WHERE a=LEAST(?,?) AND b=GREATEST(?,?) AND state='friends'",uid,to,uid,to)!=null,"对方仅接收好友邀请");
                check(one(c,"SELECT 1 FROM cct_members WHERE kind=? AND uid=?",kind,to)==null,"对方已经加入其他"+(guild?"公会":"派对"));
                if(guild)request(c,id,to,"invite",uid);
                else update(c,"REPLACE INTO cct_group_requests(gid,uid,mode,expires,inviter) VALUES(?,?,'invite',UTC_TIMESTAMP()+INTERVAL 60 SECOND,?)",id,to,uid);
                notify(c,to,guild?"@guild|"+g[11]+"|"+playerName(c,uid):"@party|"+playerName(c,uid));
                response=guild?"已邀请 "+value+" 加入公会 &b"+g[11]+"&e。":"@invited|"+value;
            }
            case "approve","reject"->{
                String target=lookup(c,value);
                check(update(c,"DELETE FROM cct_group_requests WHERE gid=? AND uid=? AND mode='apply' AND expires>UTC_TIMESTAMP()",id,target)==1,"申请不存在");
                if(op.equals("approve"))join(c,id,target,kind,lvl);
                notify(c,target,op.equals("approve")?"你加入了公会 &b"+g[11]+"&e！":"公会 &b"+g[11]+" &e拒绝了你的申请。");
            }
            case "leave"->{
                if(!guild)broadcast(c,id,uid,"@left|"+playerName(c,uid));
                response=guild?"你已退出公会。":"你已退出派对。";
                if(leader){
                    check(one(c,"SELECT 1 FROM cct_members WHERE gid=? AND uid<>?",id,uid)==null&&!guild,"请先转让或解散");
                    update(c,"DELETE FROM cct_groups WHERE id=?",id);
                }else update(c,"DELETE FROM cct_members WHERE uid=? AND gid=?",uid,id);
            }
            case "promote","transfer","deputy","admin","demote","kick"->{
                String target=lookup(c,value);
                String r=one(c,"SELECT role FROM cct_members WHERE gid=? AND uid=? FOR UPDATE",id,target);
                check(r!=null&&!r.equals("leader")&&!target.equals(uid)&&(leader||r.equals("member")),"无法管理这名成员");
                if(op.equals("kick")){
                    update(c,"DELETE FROM cct_members WHERE gid=? AND uid=?",id,target);
                    if(!guild)broadcast(c,id,uid,"@kicked|"+playerName(c,target));
                    notify(c,target,guild?"你已被移出公会。":"你已被移出派对。");
                    response="已移除 "+value+"。";
                }else{
                    check(leader,"仅负责人可以调整职位");
                    String next=switch(op){
                        case "transfer"->"leader";
                        case "promote"->{
                            check(!r.equals("deputy"),"请使用 transfer 转让公会");
                            yield r.equals("member")?"admin":guild?"deputy":"leader";
                        }
                        case "demote"->{
                            check(!r.equals("member"),"已经是普通成员");
                            yield r.equals("deputy")?"admin":"member";
                        }
                        default->op;
                    };
                    if(next.equals("leader")){
                        if(guild)check(RankGate.allows(RankGate.active(c,UUID.fromString(target)),GUILD_RANK),"对方需要 MVP 及以上会员才能接任公会会长");
                        update(c,"UPDATE cct_members SET role='member' WHERE gid=? AND uid=?",id,uid);
                    }
                    update(c,"UPDATE cct_members SET role=? WHERE gid=? AND uid=?",next,id,target);
                    response=value+" 现在是"+(guild?role(next):partyRole(next))+"。";
                    broadcast(c,id,uid,response);
                }
            }
            case "motd"->{
                String[] parts=value.split(" ",2);
                check(parts[0].matches("[123]"),"请指定公告行号 1 至 3");
                String line=parts.length==1?"":parts[1].strip();
                check(line.length()<=100&&line.codePoints().noneMatch(Character::isISOControl)&&!line.contains("§")
                    &&!line.matches("(?i).*&[ko].*"),"每行最多 100 字，支持 & 颜色码和加粗，不支持乱码或斜体");
                update(c,"UPDATE cct_groups SET motd"+parts[0]+"=? WHERE id=?",line,id);
                response="进服公告第 "+parts[0]+" 行已"+(line.isEmpty()?"清空":"保存")+"。";
            }
            case "mode"->{check(Set.of("open","apply","invite").contains(value),"加入方式无效");update(c,"UPDATE cct_groups SET mode=? WHERE id=?",value,id);}
            case "notice"->{check(value.length()<=140&&!value.matches(".*[&§].*"),"公告最多 140 字，请使用纯文本");update(c,"UPDATE cct_groups SET notice=? WHERE id=?",value,id);}
            case "public"->update(c,"UPDATE cct_groups SET listed=NOT listed WHERE id=?",id);
            case "permissions"->{
                check(Set.of("invite","approve","kick","notice").contains(value),"无效权限");
                Set<String> permissions=new TreeSet<>(Arrays.asList(g[10].split(",")));permissions.remove("");
                if(!permissions.remove(value))permissions.add(value);
                update(c,"UPDATE cct_groups SET permissions=? WHERE id=?",String.join(",",permissions),id);
            }
            case "tag"->{
                check(lvl>=5&&value.matches("[一-鿿a-zA-Z0-9]{1,6}"),"公会达到 5 级后可设置 1 至 6 字简称");
                update(c,"UPDATE cct_groups SET tag=? WHERE id=?",value,id);
            }
            case "wear"->{check(lvl>=5&&!g[6].isBlank(),"需要 5 级公会且已设置简称");update(c,"UPDATE cct_members SET wearing=NOT wearing WHERE gid=? AND uid=?",id,uid);}
            case "style"->{
                Style style=styles.get(value);check(style!=null&&style.level>=5&&lvl>=style.level&&style.cost>=0,"尚未解锁");
                if(update(c,"INSERT IGNORE INTO cct_group_styles VALUES(?,?)",id,value)>0)
                    check(update(c,"UPDATE cct_groups SET coins=coins-? WHERE id=? AND coins>=?",style.cost,id,style.cost)==1,"公会币不足");
                update(c,"UPDATE cct_groups SET style=? WHERE id=?",value,id);
            }
            case "disband"->{
                check(value.equals("确认"),"请追加「确认」以解散");
                if(guild)update(c,"UPDATE cct_groups SET closing=UTC_TIMESTAMP()+INTERVAL 24 HOUR WHERE id=?",id);
                else {broadcast(c,id,uid,"队长解散了派对。");update(c,"DELETE FROM cct_groups WHERE id=?",id);response="你解散了派对。";}
            }
            case "cancel"->update(c,"UPDATE cct_groups SET closing=NULL WHERE id=?",id);
            default->throw new Refused("请从菜单选择操作。");
        }
        update(c,"INSERT INTO cct_group_log(gid,uid,action) VALUES(?,?,?)",id,uid,op.equals("motd")?"编辑进服公告第 "+value.charAt(0)+" 行":op+" "+value);
        return response;
    }
    static String partyRole(String role){
        return switch(role){case "leader"->"队长";case "admin"->"派对管理员";default->"队员";};
    }
    private void broadcast(Connection c,String id,String actor,String message)throws SQLException{
        update(c,"INSERT INTO cct_social_inbox(uid,message,expires) SELECT uid,?,UTC_TIMESTAMP()+INTERVAL 5 MINUTE FROM cct_members WHERE gid=? AND uid<>?",message,id,actor);
    }
    private void notify(Connection c,String uid,String text)throws SQLException{
        update(c,"INSERT INTO cct_social_inbox(uid,message,expires) VALUES(?,?,TIMESTAMPADD(SECOND,?,UTC_TIMESTAMP()))",uid,text,text.startsWith("@party|")?60:300);
    }
    private void request(Connection c,String id,String uid,String mode)throws SQLException{
        request(c,id,uid,mode,null);
    }
    private void request(Connection c,String id,String uid,String mode,String inviter)throws SQLException{
        update(c,"REPLACE INTO cct_group_requests(gid,uid,mode,expires,inviter) VALUES(?,?,?,UTC_TIMESTAMP()+INTERVAL 24 HOUR,?)",id,uid,mode,inviter);
    }
    private void join(Connection c,String id,String uid,String kind,int level)throws SQLException{
        int capacity=kind.equals("guild")?caps.get(level-1):20;
        check(rows(c,"SELECT uid FROM cct_members WHERE gid=? FOR UPDATE",id).size()<capacity,"人数已满");
        check(update(c,"INSERT IGNORE INTO cct_members(uid,kind,gid,role) VALUES(?,?,?,'member')",uid,kind,id)==1,"已加入其他团队");
        if(kind.equals("party"))broadcast(c,id,uid,"@joined|"+playerName(c,uid));
        update(c,"INSERT INTO cct_group_log(gid,uid,action) VALUES(?,?,'join')",id,uid);
    }
}
