package cn.cctstudio.cctsystem.platform.paper;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.player.*;
import org.bukkit.configuration.file.YamlConfiguration;
import java.util.*;
import java.util.concurrent.*;
import java.sql.*;
import java.time.*;
import java.util.stream.*;
import static cn.cctstudio.cctsystem.platform.paper.CommunityDb.*;

final class CommunityNetwork implements Listener {
    final CommunityMenus menus;
    final PaperVanishService vanish;
    final PaperNicknameService nick;
    final PaperChatFilter filter;
    final String node;
    boolean busy;
    record Task(int goal,int coins,int xp){Task(int goal,int coins){this(goal,coins,0);}}
    final Map<String,Task> tasks=new LinkedHashMap<>();
    final int reward,days;
    final Map<UUID,Long> next=new HashMap<>();
    CommunityNetwork(CommunityMenus menus,PaperVanishService vanish,PaperNicknameService nick,PaperChatFilter filter){
        this.menus=menus;this.vanish=vanish;this.nick=nick;this.filter=filter;
        node=menus.db.runtime.config().serverId();
        YamlConfiguration cfg=menus.config;
        reward=cfg.getBoolean("qq-checkin.enabled")?cfg.getInt("qq-checkin.temporary"):0;
        days=cfg.getInt("qq-checkin.days");
        for(String key:List.of("checkin","fishing")){
            String base="guild.tasks."+key+".";
            if(cfg.getBoolean(base+"enabled")&&cfg.getInt(base+"goal")>0&&cfg.getInt(base+"coins")>0)
                tasks.put(key,new Task(cfg.getInt(base+"goal"),cfg.getInt(base+"coins"),Math.max(0,cfg.getInt(base+"xp",0))));
        }
        if(node.equals("survival"))Bukkit.getScheduler().runTaskTimer(menus.plugin,()->menus.db.tx(c->
            rows(c,GUILD_TOP))
            .thenAccept(data->CommunityMenus.ranking=List.copyOf(data))
            .exceptionally(error->{menus.plugin.getLogger().warning("Guild leaderboard unavailable");return null;}),40L,600L);
        Bukkit.getPluginManager().registerEvents(this,menus.plugin);
        Bukkit.getScheduler().runTaskTimer(menus.plugin,this::poll,60,40);
    }
    static String day(){return LocalDate.now(ZoneId.of("Asia/Shanghai")).toString();}
    // 招募可见性只影响公开公会列表。
    static final String GUILD_ORDER = " FROM cct_groups WHERE kind='guild' AND name IS NOT NULL AND closing IS NULL AND mode<>'pending' ORDER BY lvl DESC,guild_xp DESC,name LIMIT 10";
    static final String GUILD_TOP = "SELECT name,lvl,guild_xp"+GUILD_ORDER;
    record Presence(String name,String title){}
    static String plainTitle(String raw){
        if(raw==null||raw.isBlank())return "";
        String cleaned=raw.replace('§','&')
            .replaceAll("(?i)&x(&[0-9a-f]){6}","")
            .replaceAll("(?i)&#[0-9a-f]{6}","")
            .replaceAll("(?i)&[0-9a-fk-or]","")
            .replaceAll("<[^>]{1,32}>","")
            .replaceAll("[\\r\\n|·]+","")
            .strip();
        if(cleaned.isBlank()||cleaned.equals("-")||cleaned.equals("[-]"))return "";
        if(!cleaned.contains("["))cleaned="["+cleaned+"]";
        return cleaned.length()>48?cleaned.substring(0,48):cleaned;
    }
    static final List<String> NODE_ORDER=List.of("lobby","survival","creative","parkour","duels");
    static String onlineSummary(Connection c)throws SQLException{
        var entries=rows(c,"SELECT node,public_name,COALESCE(public_title,'') FROM cct_presence WHERE updated>UTC_TIMESTAMP()-INTERVAL 30 SECOND AND public_name IS NOT NULL ORDER BY node,LOWER(public_name)");
        if(entries.isEmpty())return "暂无记录。";
        Map<String,List<String>> byNode=new LinkedHashMap<>();
        for(String known:NODE_ORDER)byNode.put(known,new ArrayList<>());
        for(var row:entries){
            String nodeName=row[0],playerName=row[1],title=plainTitle(row[2]);
            String display=title.isEmpty()?playerName:title+" "+playerName;
            byNode.computeIfAbsent(nodeName,ignored->new ArrayList<>()).add(display);
        }
        List<String[]> result=new ArrayList<>();
        for(var entry:byNode.entrySet()){
            List<String> players=entry.getValue();
            if(players.isEmpty())continue;
            int total=players.size();
            String list=total<=30
                ?String.join("、",players)
                :String.join("、",players.subList(0,30))+" 等 "+total+" 人";
            result.add(new String[]{entry.getKey(),Integer.toString(total),list});
        }
        return lines(result);
    }
    void poll(){
        if(busy||node.equals("login"))return;
        Map<String,Presence> users=new HashMap<>();
        for(var p:Bukkit.getOnlinePlayers()){
            boolean hidden=vanish.isVanished(p.getUniqueId());
            users.put(p.getUniqueId().toString(),hidden
                ?new Presence(null,"")
                :new Presence(nick.displayName(p),plainTitle(nick.prefixLegacy(p))));
        }
        if(users.isEmpty())return;
        busy=true;
        boolean pulse=System.nanoTime()-lastPulse>TimeUnit.SECONDS.toNanos(10);
        if(pulse)lastPulse=System.nanoTime();
        menus.db.tx(c->{
            if(pulse)try(var ps=c.prepareStatement("REPLACE INTO cct_presence(uid,node,public_name,public_title,updated) VALUES(?,?,?,?,UTC_TIMESTAMP())")){
                for(var u:users.entrySet()){
                    ps.setString(1,u.getKey());ps.setString(2,node);ps.setString(3,u.getValue().name());ps.setString(4,u.getValue().title());ps.addBatch();
                }ps.executeBatch();
            }
            String ids=String.join(",",Collections.nCopies(users.size(),"?"));
            if(pulse){
                var amounts=rows(c,"SELECT uid,SUM(available) FROM cct_tickets WHERE uid IN ("+ids+") AND expires>UTC_TIMESTAMP(3) AND available>0 GROUP BY uid",users.keySet().toArray());
                Map<String,String> totals=new HashMap<>();
                for(var amount:amounts)totals.put(amount[0],amount[1]);
                for(String uid:users.keySet())CommunityMenus.temporary.put(UUID.fromString(uid),totals.getOrDefault(uid,"0"));
            }
            var inbox=rows(c,"SELECT i.id,i.uid,i.message FROM cct_social_inbox i LEFT JOIN cct_members m ON i.gid=m.gid AND i.uid=m.uid WHERE (i.gid IS NULL OR m.uid IS NOT NULL) AND i.expires>UTC_TIMESTAMP() AND i.uid IN ("+ids+") ORDER BY i.id LIMIT 100 FOR UPDATE",users.keySet().toArray());
            for(var row:inbox)update(c,"DELETE FROM cct_social_inbox WHERE id=?",row[0]);
            if(menus.lobby&&pulse)update(c,"DELETE FROM cct_social_inbox WHERE expires<UTC_TIMESTAMP() LIMIT 500");
            return inbox;
        }).whenComplete((messages,error)->{
            if(menus.plugin.isEnabled())Bukkit.getScheduler().runTask(menus.plugin,()->{
                busy=false;
                if(error!=null){menus.plugin.getLogger().warning("Community sync unavailable: "+error.getClass().getSimpleName());return;}
                for(var row:messages){
                    var player=Bukkit.getPlayer(UUID.fromString(row[1]));
                    if(player!=null)menus.socialMessage(player,row[2]);
                }
            });
        });
    }
    long lastPulse=Long.MIN_VALUE/2;
    @EventHandler public void quit(PlayerQuitEvent e){
        UUID uid=e.getPlayer().getUniqueId();next.remove(uid);channels.remove(uid);
        menus.db.tx(c->update(c,"DELETE FROM cct_presence WHERE uid=? AND node=?",uid,node));
    }
    final Map<UUID,String> channels=new ConcurrentHashMap<>();
    @EventHandler(priority=EventPriority.LOWEST,ignoreCancelled=true)
    public void routeChat(io.papermc.paper.event.player.AsyncChatEvent event){
        Player p=event.getPlayer();
        String channel=channels.get(p.getUniqueId());
        if(channel==null)return;
        event.setCancelled(true);
        String line=net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(event.message());
        Bukkit.getScheduler().runTask(menus.plugin,()->{if(p.isOnline())send(p,channel,line);});
    }
    void chat(Player p,String kind,String message){
        UUID id=p.getUniqueId();
        if(!message.isBlank()){send(p,kind,filter.filterShout(p,message,Map.of()));return;}
        if(channels.remove(id,kind)){
            p.sendMessage(CommunityMenus.text("&a已切换至公共聊天频道。"));return;
        }
        menus.async(p,menus.db.tx(c->{
            check(CommunityGroups.group(c,id.toString(),kind,false)!=null,"请先加入"+(kind.equals("guild")?"公会":"派对"));
            return true;
        }),ok->{
            channels.put(id,kind);
            p.sendMessage(CommunityMenus.text(kind.equals("guild")?"&a已切换至公会聊天。&7再次输入 /g chat 退出。":"&b已切换至派对聊天。&7再次输入 /p chat 退出。"));
        });
    }
    private void send(Player p,String kind,String message){
        long now=System.currentTimeMillis();
        if(message.isBlank()||message.length()>180){p.sendMessage(CommunityMenus.text("&c消息长度应为 1 至 180 字。"));return;}
        if(next.getOrDefault(p.getUniqueId(),0L)>now){p.sendMessage(CommunityMenus.text("&c发言过快，请稍后再试。"));return;}
        next.put(p.getUniqueId(),now+1000);
        String prefix=nick.prefixLegacy(p).strip().replace("|","").replace('§','&');
        if(!nick.anonymous(p)&&prefix.replaceAll("(?i)&[0-9a-fklmnorx]","").isBlank())prefix=RankGate.label(nick.memberRank(p.getUniqueId()));
        if(prefix.length()>72)prefix="&7";
        String identity=prefix+(prefix.replaceAll("(?i)&[0-9a-fklmnorx]","").isBlank()?"":" ")+nick.displayName(p).replace("|","");
        String text="!"+kind+"|"+identity+"|"+message;
        String uid=p.getUniqueId().toString();
        menus.async(p,menus.db.tx(c->{
            var g=CommunityGroups.group(c,uid,kind,false);
            check(g!=null,"你已不在该频道，请再次输入聊天指令退出。");
            return update(c,"INSERT INTO cct_social_inbox(uid,gid,message,expires) SELECT uid,gid,?,UTC_TIMESTAMP()+INTERVAL 20 SECOND FROM cct_members WHERE gid=? AND role<>'pending'",text,g[0]);
        }),ignored->{});
    }
    @EventHandler(ignoreCancelled=true,priority=EventPriority.MONITOR)
    public void fish(PlayerFishEvent e){
        if(!tasks.containsKey("fishing")||!node.equals("survival")||e.getState()!=PlayerFishEvent.State.CAUGHT_FISH||e.getPlayer().getGameMode()!=GameMode.SURVIVAL)return;
        String id=e.getPlayer().getUniqueId().toString();
        menus.db.tx(c->{progress(c,id,"fishing");return true;});
    }
    void progress(Connection c,String uid,String key)throws SQLException{
        var task=tasks.get(key);if(task==null)return;
        var team=CommunityGroups.group(c,uid,"guild",true);if(team==null)return;
        rewardTask(c,team[0],key,task,day());
    }
    static void rewardTask(Connection c,String gid,String key,Task task,String day)throws SQLException{
        update(c,"INSERT INTO cct_guild_tasks(gid,task,day_key,progress) VALUES(?,?,?,1) ON DUPLICATE KEY UPDATE progress=progress+1",gid,key,day);
        if(update(c,"UPDATE cct_guild_tasks SET paid=1 WHERE gid=? AND task=? AND day_key=? AND progress>=? AND paid=0",gid,key,day,task.goal)==1)
            update(c,"UPDATE cct_groups SET coins=coins+?,guild_xp=guild_xp+? WHERE id=?",task.coins,task.xp,gid);
    }
    static String lines(List<String[]> rows){
        return rows.isEmpty()?"暂无记录。":rows.stream().limit(15).map(r->String.join(" · ",r)).collect(Collectors.joining("\n"));
    }
    CompletionStage<String> query(UUID id,String command,String arg){
        return menus.db.tx(c->{
            if(command.equals("在线"))return onlineSummary(c);
            if(command.equals("会员价格"))return lines(rows(c,"SELECT display_name,CONCAT(price_points,' 点券'),CONCAT(duration_days,' 天') FROM cct_membership_tiers WHERE enabled=1 ORDER BY priority"));
            if(command.equals("公会排名"))return lines(rows(c,"SELECT name,CONCAT('等级 ',lvl,'  经验 ',guild_xp)"+GUILD_ORDER));
            if(command.equals("每日特惠"))return lines(rows(c,"SELECT name,CONCAT('减免 ',percent_off_bps/100,'%') FROM cct_promotions WHERE discount_code IS NULL AND status='ACTIVE' AND starts_at<=UTC_TIMESTAMP() AND ends_at>UTC_TIMESTAMP() ORDER BY priority DESC LIMIT 10"));
            if(command.equals("地皮排行"))return lines(rows(c,"SELECT plot_id,CONCAT(likes,' 赞') FROM cct_plot_catalog WHERE updated>UTC_TIMESTAMP()-INTERVAL 5 MINUTE ORDER BY likes DESC,plot_id LIMIT 10"));
            if(command.equals("跑酷排行"))return lines(rows(c,"SELECT p.map_id,COALESCE(n.nickname,p.name COLLATE utf8mb4_unicode_ci),MIN(p.elapsed_ms)/1000 FROM pk_runs p LEFT JOIN cct_nickname_profiles n ON n.player_uuid=UUID_TO_BIN(p.uuid) AND n.enabled=1 WHERE p.ranked=1 AND p.map_id=(SELECT map_id FROM pk_runs WHERE SUBSTRING_INDEX(map_id,'@',1)=? ORDER BY finished_at DESC LIMIT 1) GROUP BY p.map_id,p.uuid,COALESCE(n.nickname,p.name COLLATE utf8mb4_unicode_ci) ORDER BY MIN(p.elapsed_ms) LIMIT 10",arg.toLowerCase(Locale.ROOT).replace(" ","")));
            if(id==null)return "请先绑定游戏账号。";
            String uid=id.toString();
            return switch(command){
                case "我的地皮"->lines(rows(c,"SELECT plot_id,CONCAT(likes,' 赞') FROM cct_plot_catalog WHERE uid=? AND updated>UTC_TIMESTAMP()-INTERVAL 5 MINUTE",uid));
                case "公会任务"->lines(rows(c,"SELECT IF(t.task='fishing','钓鱼','签到'),t.progress,IF(t.paid,'已完成','进行中') FROM cct_guild_tasks t JOIN cct_members m ON m.gid=t.gid WHERE m.uid=? AND t.day_key=?",uid,day()));
                case "跑酷积分"->"累计跑酷积分 "+one(c,"SELECT COALESCE(SUM(level_points),0) FROM pk_reward_awards WHERE uuid=?",uid);
                case "本周额度"->lines(rows(c,"SELECT CONCAT('已使用 ',COALESCE(u.completed_points,0)),CONCAT('待结算 ',COALESCE(u.reserved_points,0)),CONCAT('上限 ',g.weekly_limit_points) FROM cct_exchange_cap_groups g LEFT JOIN cct_exchange_weekly_usage u ON u.cap_group=g.cap_group AND u.player_uuid=UUID_TO_BIN(?) AND u.week_start=? WHERE g.cap_group='global_currency_exchange'",uid,LocalDate.parse(day()).with(DayOfWeek.MONDAY).toString()));
                case "年度报告","我的成就"->{
                    long start=command.equals("年度报告")?LocalDate.parse(day()).withDayOfYear(1).atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli():0;
                    yield lines(rows(c,"SELECT CONCAT('跑酷通关 ',COUNT(*),' 次'),CONCAT('完成 ',COUNT(DISTINCT SUBSTRING_INDEX(map_id,'@',1)),' 张地图'),CONCAT('零失误 ',COALESCE(SUM(failures=0),0),' 次') FROM pk_runs WHERE uuid=? AND ranked=1 AND finished_at>=?",uid,start));
                }
                case "问题反馈"->{
                    if(arg.isBlank()||arg.length()>160)yield "请提供 1 至 160 字问题描述，群聊中请勿提供隐私信息。";
                    if(one(c,"SELECT 1 FROM cct_feedback WHERE uid=? AND created>NOW()-INTERVAL 5 MINUTE",uid)!=null)yield "请稍后再提交。";
                    update(c,"INSERT INTO cct_feedback(uid,message) VALUES(?,?)",uid,arg);
                    yield "已收到反馈，编号 "+one(c,"SELECT LAST_INSERT_ID()");
                }
                case "我的"->lines(rows(c,"SELECT COALESCE(n.nickname,p.current_name),CONCAT('等级 ',COALESCE(l.lvl,1)),CONCAT('限时点券 ',(SELECT COALESCE(SUM(available),0) FROM cct_tickets WHERE uid=BIN_TO_UUID(p.player_uuid) AND expires>UTC_TIMESTAMP(3))),DATE(p.first_seen_at) FROM cct_players p LEFT JOIN cct_levels l ON l.uid=? LEFT JOIN cct_nickname_profiles n ON n.player_uuid=p.player_uuid AND n.enabled=1 WHERE p.player_uuid=UUID_TO_BIN(?)",uid,uid));
                case "我的会员"->lines(rows(c,"SELECT t.display_name,DATE(e.expires_at) FROM cct_membership_entitlements e JOIN cct_membership_tiers t ON t.tier_key=e.tier_key WHERE e.player_uuid=UUID_TO_BIN(?) AND e.state='ACTIVE'",uid));
                case "好友"->"好友数量 "+one(c,"SELECT COUNT(*) FROM cct_friends WHERE state='friends' AND (a=? OR b=?)",uid,uid);
                case "我的公会"->lines(rows(c,"SELECT name,CONCAT('等级 ',lvl,'  经验 ',guild_xp) FROM cct_groups g JOIN cct_members m ON g.id=m.gid WHERE m.uid=? AND m.kind='guild' AND role<>'pending'",uid));
                case "我的跑酷"->lines(rows(c,"SELECT map_id,MIN(elapsed_ms)/1000 FROM pk_runs WHERE uuid=? AND ranked=1 GROUP BY map_id ORDER BY map_id",uid));
                case "查邮件"->"未读邮件 "+one(c,"SELECT COUNT(*) FROM cct_player_mail WHERE player_uuid=UUID_TO_BIN(?) AND read_at IS NULL AND (expires_at IS NULL OR expires_at>?)",uid,System.currentTimeMillis());
                case "签到"->{
                    if(reward<1||days<1)yield "签到暂未开放。";
                    if(update(c,"INSERT IGNORE INTO cct_checkins VALUES(?,?)",uid,day())==0)yield "今天已经签到过了。";
                    update(c,"INSERT INTO cct_tickets VALUES(?,?,?,?,DATE_ADD(UTC_TIMESTAMP(),INTERVAL ? DAY),'checkin')",UUID.randomUUID(),uid,reward,reward,days);
                    progress(c,uid,"checkin");yield "签到成功，获得 "+reward+" 限时点券，有效期 "+days+" 天。";
                }
                default->"暂未开放。";
            };
        });
    }
}
