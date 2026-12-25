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
    final PaperNetworkMentions mentions;
    final String node;
    boolean busy;
    boolean metricsBusy;
    record Task(int goal,int coins,int xp){Task(int goal,int coins){this(goal,coins,0);}}
    final Map<String,Task> tasks=new LinkedHashMap<>();
    final int reward,days;
    final Map<UUID,Long> next=new HashMap<>();
    CommunityNetwork(CommunityMenus menus,PaperVanishService vanish,PaperNicknameService nick,PaperChatFilter filter,PaperNetworkMentions mentions){
        this.mentions=mentions;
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
    record Presence(String name,String title,int weight){}
    record ActiveTitle(String title,int weight){}
    static String builtinTitle(String group){
        return switch(RankGate.normalize(group)){
            case "owner"->"[服主]";
            case "admin"->"[管理员]";
            case "mod"->"[客服]";
            case "helper"->"[志愿者]";
            case "mvpp"->"[MVP+]";
            case "mvp"->"[MVP]";
            case "vipp"->"[VIP+]";
            case "vip"->"[VIP]";
            default->"";
        };
    }
    static String formatTitledName(String title,String name){
        return title==null||title.isBlank()?name:title+" "+name;
    }
    static String parseLpPrefixPermission(String permission){
        if(permission==null||!permission.startsWith("prefix."))return null;
        int secondDot=permission.indexOf('.',7);
        return secondDot<0?"":permission.substring(secondDot+1);
    }
    static int parseLpPrefixPriority(String permission){
        if(permission==null||!permission.startsWith("prefix."))return Integer.MIN_VALUE;
        int secondDot=permission.indexOf('.',7);
        if(secondDot<0)return Integer.MIN_VALUE;
        try{return Integer.parseInt(permission.substring(7,secondDot));}
        catch(NumberFormatException ignored){return Integer.MIN_VALUE;}
    }
    static Map<UUID,ActiveTitle> activeTitles(Connection c,Collection<UUID> ids)throws SQLException{
        var unique=ids.stream().filter(Objects::nonNull).distinct().toList();
        if(unique.isEmpty())return Map.of();
        var rankMap=SocialDirectory.readRanksByUuid(c,unique);
        Map<String,String> groupPrefixes=new HashMap<>();
        boolean hasGroupPerms=one(c,"SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='luckperms_group_permissions' HAVING COUNT(*)=1")!=null;
        if(hasGroupPerms){
            Map<String,Integer> bestPriority=new HashMap<>();
            for(var r:rows(c,"""
                SELECT name,permission FROM luckperms_group_permissions
                WHERE value=1 AND server='global' AND world='global' AND contexts='{}'
                  AND (expiry=0 OR expiry>UNIX_TIMESTAMP()) AND permission LIKE 'prefix.%'
                """)){
                String group=RankGate.normalize(r[0]);
                int priority=parseLpPrefixPriority(r[1]);
                if(priority>=bestPriority.getOrDefault(group,Integer.MIN_VALUE)){
                    bestPriority.put(group,priority);
                    groupPrefixes.put(group,plainTitle(parseLpPrefixPermission(r[1])));
                }
            }
        }
        String binSlots=String.join(",",Collections.nCopies(unique.size(),"UUID_TO_BIN(?)"));
        Object[] idParams=unique.stream().map(UUID::toString).toArray();
        Map<UUID,String> selections=new HashMap<>();
        for(var r:rows(c,"SELECT BIN_TO_UUID(player_uuid),selection_key FROM cct_player_title_selection WHERE affix_type='PREFIX' AND player_uuid IN ("+binSlots+")",idParams)){
            selections.put(UUID.fromString(r[0]),r[1]);
        }
        Map<UUID,Map<String,ActiveTitle>> personalByUser=new HashMap<>();
        for(var r:rows(c,"SELECT BIN_TO_UUID(player_uuid),BIN_TO_UUID(title_id),display_value,sort_weight FROM cct_player_titles WHERE affix_type='PREFIX' AND (expires_at IS NULL OR expires_at>UTC_TIMESTAMP(3)) AND player_uuid IN ("+binSlots+")",idParams)){
            UUID u=UUID.fromString(r[0]);
            String titleId=r[1].toLowerCase(Locale.ROOT);
            String titleText=plainTitle(r[2]);
            int weight=Integer.parseInt(r[3]);
            personalByUser.computeIfAbsent(u,ignored->new HashMap<>()).put(titleId,new ActiveTitle(titleText,weight));
        }
        Map<UUID,String> managedPrefixes=new HashMap<>();
        Map<UUID,String> customTitles=new HashMap<>();
        boolean hasUserPerms=one(c,"SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='luckperms_user_permissions' HAVING COUNT(*)=1")!=null;
        if(hasUserPerms){
            String strSlots=String.join(",",Collections.nCopies(unique.size(),"?"));
            for(var r:rows(c,"""
                SELECT uuid,permission FROM luckperms_user_permissions
                WHERE uuid IN ("""+strSlots+"""
                ) AND value=1 AND server='global' AND world='global' AND contexts='{}'
                  AND (expiry=0 OR expiry>UNIX_TIMESTAMP())
                  AND (permission LIKE 'prefix.10000.%' OR permission LIKE 'meta.cct-title.%')
                """,idParams)){
                UUID u=UUID.fromString(r[0]);
                String perm=r[1];
                if(perm.startsWith("prefix.10000.")){
                    managedPrefixes.put(u,plainTitle(perm.substring("prefix.10000.".length())));
                }else if(perm.startsWith("meta.cct-title.")){
                    customTitles.put(u,plainTitle(perm.substring("meta.cct-title.".length())));
                }
            }
        }
        Map<UUID,ActiveTitle> result=new HashMap<>();
        for(UUID u:unique){
            String[] info=rankMap.get(u);
            String rank=info==null?"default":RankGate.normalize(info[1]);
            int maxWeight=PaperTitleService.weight(rank);
            String selected=selections.get(u);
            ActiveTitle resolved=null;
            if(selected!=null&&selected.startsWith("personal:")){
                String key=selected.substring("personal:".length()).toLowerCase(Locale.ROOT);
                ActiveTitle personal=personalByUser.getOrDefault(u,Map.of()).get(key);
                if(personal!=null){
                    resolved=new ActiveTitle(personal.title(),Math.min(personal.weight(),maxWeight));
                }
            }else if(selected!=null&&selected.startsWith("builtin:")){
                String chosen=RankGate.normalize(selected.substring("builtin:".length()));
                int chosenWeight=PaperTitleService.weight(chosen);
                if(chosenWeight<=maxWeight){
                    String title=groupPrefixes.containsKey(chosen)?groupPrefixes.get(chosen):builtinTitle(chosen);
                    resolved=new ActiveTitle(title,chosenWeight);
                }
            }
            if(resolved==null){
                String managed=managedPrefixes.get(u);
                String custom=customTitles.get(u);
                if(managed!=null&&!managed.isEmpty()){
                    resolved=new ActiveTitle(managed,maxWeight);
                }else if(custom!=null&&!custom.isEmpty()){
                    resolved=new ActiveTitle(custom,maxWeight);
                }else{
                    String title=groupPrefixes.containsKey(rank)?groupPrefixes.get(rank):builtinTitle(rank);
                    resolved=new ActiveTitle(title,maxWeight);
                }
            }
            result.put(u,resolved);
        }
        return result;
    }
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
    static final List<String> NODE_ORDER=List.of("lobby","survival","creative","parkour","duel","duels");
    static final List<String> STATUS_NODE_ORDER=List.of("lobby","survival","creative","parkour","duel","duels","login");
    record NodeMetrics(double tps1m,double tps5m,double tps15m,double mspt,int usedMb,int allocMb,int maxMb){}
    static double clampTps(double v){
        return Double.isFinite(v)?Math.max(0.0,Math.min(20.0,v)):0.0;
    }
    static double clampMspt(double v){
        return Double.isFinite(v)?Math.max(0.0,Math.min(9999.9,v)):0.0;
    }
    static String formatDecimal(double v){
        return String.format(Locale.ROOT,"%.1f",Double.isFinite(v)?v:0.0);
    }
    static NodeMetrics sampleMetrics(){
        double[] tps=Bukkit.getTPS();
        double t1=tps!=null&&tps.length>0?clampTps(tps[0]):0.0;
        double t5=tps!=null&&tps.length>1?clampTps(tps[1]):t1;
        double t15=tps!=null&&tps.length>2?clampTps(tps[2]):t5;
        double mspt=clampMspt(Bukkit.getAverageTickTime());
        Runtime rt=Runtime.getRuntime();
        long total=rt.totalMemory();
        long free=rt.freeMemory();
        long max=rt.maxMemory();
        long used=Math.max(0L,total-free);
        int usedMb=(int)Math.min(Integer.MAX_VALUE,Math.round(used/1048576.0));
        int allocMb=(int)Math.min(Integer.MAX_VALUE,Math.round(total/1048576.0));
        int maxMb=(int)Math.min(Integer.MAX_VALUE,Math.round((max==Long.MAX_VALUE||max<=0?total:max)/1048576.0));
        return new NodeMetrics(t1,t5,t15,mspt,usedMb,allocMb,maxMb);
    }
    static void recordNodeMetrics(Connection c,String node,NodeMetrics m)throws SQLException{
        update(c,"""
            REPLACE INTO cct_node_metrics(node,tps_1m,tps_5m,tps_15m,mspt,mem_used_mb,mem_alloc_mb,mem_max_mb,updated)
            VALUES(?,?,?,?,?,?,?,?,UTC_TIMESTAMP(3))
            """,node,m.tps1m(),m.tps5m(),m.tps15m(),m.mspt(),m.usedMb(),m.allocMb(),m.maxMb());
    }
    static String statusSummary(Connection c)throws SQLException{
        var entries=rows(c,"""
            SELECT node,tps_1m,tps_5m,tps_15m,mspt,mem_used_mb,mem_max_mb
            FROM cct_node_metrics
            WHERE updated>UTC_TIMESTAMP(3)-INTERVAL 35 SECOND
            ORDER BY node
            """);
        if(entries.isEmpty())return "暂无记录.";
        Map<String,String[]> byNode=new LinkedHashMap<>();
        for(String known:STATUS_NODE_ORDER)byNode.put(known,null);
        for(var row:entries){
            String nodeName=row[0];
            String[] formatted=new String[]{
                nodeName,
                formatDecimal(clampTps(Double.parseDouble(row[1]))),
                formatDecimal(clampTps(Double.parseDouble(row[2]))),
                formatDecimal(clampTps(Double.parseDouble(row[3]))),
                formatDecimal(clampMspt(Double.parseDouble(row[4]))),
                row[5],
                row[6]
            };
            byNode.put(nodeName,formatted);
        }
        List<String[]> result=new ArrayList<>();
        for(var value:byNode.values()){
            if(value!=null)result.add(value);
        }
        return lines(result);
    }
    static String rankDisplay(String rank){
        String key=RankGate.normalize(rank);
        return switch(key){
            case "vipp"->"[VIP+]";
            case "vip"->"[VIP]";
            case "mvpp"->"[MVP+]";
            case "mvp"->"[MVP]";
            case "default"->"-";
            default->key.toUpperCase(Locale.ROOT);
        };
    }
    static String profileSummary(Connection c,String uid,java.util.function.Function<String,String> registeredDate)throws SQLException{
        var found=rows(c,"""
            SELECT COALESCE(n.nickname,p.current_name),COALESCE(l.lvl,1),g.name,p.current_name,
            IF(o.uid IS NOT NULL AND o.public_name IS NOT NULL AND o.node<>'login',1,0),
            GREATEST(0,COALESCE(TIMESTAMPDIFF(SECOND,p.last_seen_at,NOW(3)),0))
            FROM cct_players p
            LEFT JOIN cct_levels l ON l.uid=BIN_TO_UUID(p.player_uuid)
            LEFT JOIN cct_nickname_profiles n ON n.player_uuid=p.player_uuid AND n.enabled=1
            LEFT JOIN cct_members m ON m.uid=BIN_TO_UUID(p.player_uuid) AND m.kind='guild' AND m.role<>'pending'
            LEFT JOIN cct_groups g ON g.id=m.gid
            LEFT JOIN cct_presence o ON o.uid=BIN_TO_UUID(p.player_uuid) AND o.updated>UTC_TIMESTAMP()-INTERVAL 30 SECOND
            WHERE p.player_uuid=UUID_TO_BIN(?)
            """,uid);
        if(found.isEmpty())return "暂无记录.";
        var row=found.getFirst();
        UUID playerUuid=UUID.fromString(uid);
        var rankMap=SocialDirectory.readRanksByUuid(c,List.of(playerUuid));
        String[] rankInfo=rankMap.get(playerUuid);
        String rank=rankDisplay(rankInfo==null?"default":rankInfo[1]);
        String guild=row[2]==null||row[2].isBlank()?"无":row[2];
        String status="1".equals(row[4])?"在线":"离线（"+SocialDirectory.age(Long.parseLong(row[5]))+"）";
        String firstSeen=registeredDate.apply(row[3]);
        return String.join(" · ",row[0],rank,row[1],guild,status,firstSeen);
    }
    static String guildSummary(Connection c,String uid)throws SQLException{
        var found=rows(c,"""
            SELECT g.id,g.name,COALESCE(g.tag,''),g.lvl,g.guild_xp,g.coins
            FROM cct_groups g
            JOIN cct_members m ON g.id=m.gid
            WHERE m.uid=? AND m.kind='guild' AND m.role<>'pending' AND g.kind='guild' AND g.closing IS NULL
            LIMIT 1
            """,uid);
        if(found.isEmpty())return "暂无记录.";
        var row=found.getFirst();
        String gid=row[0],name=row[1],rawTag=row[2]==null?"":row[2].strip();
        String tag=rawTag.isEmpty()?"-":(rawTag.startsWith("[")&&rawTag.endsWith("]")?rawTag:"["+rawTag+"]");
        var members=rows(c,"""
            SELECT m.uid,m.role,p.current_name
            FROM cct_members m
            JOIN cct_players p ON p.player_uuid=UUID_TO_BIN(m.uid)
            WHERE m.gid=? AND m.kind='guild' AND m.role<>'pending'
            ORDER BY CASE m.role WHEN 'leader' THEN 1 WHEN 'deputy' THEN 2 WHEN 'admin' THEN 3 ELSE 4 END,
                     LOWER(p.current_name)
            """,gid);
        List<UUID> memberIds=new ArrayList<>(members.size());
        for(var m:members)memberIds.add(UUID.fromString(m[0]));
        Map<UUID,ActiveTitle> memberTitles=activeTitles(c,memberIds);
        record GuildMember(String role,String name,String title,int weight){}
        Comparator<GuildMember> order=Comparator
            .comparingInt((GuildMember m)->switch(m.role()){case "leader"->1;case "deputy"->2;case "admin"->3;default->4;})
            .thenComparing(Comparator.comparingInt(GuildMember::weight).reversed())
            .thenComparing(m->m.name().toLowerCase(Locale.ROOT));
        String leader="-";
        List<GuildMember> officers=new ArrayList<>();
        List<GuildMember> regulars=new ArrayList<>();
        for(var m:members){
            UUID memberUuid=UUID.fromString(m[0]);
            String role=m[1],memberName=m[2];
            ActiveTitle active=memberTitles.getOrDefault(memberUuid,new ActiveTitle("",0));
            GuildMember entry=new GuildMember(role,memberName,active.title(),active.weight());
            if("leader".equals(role)){
                leader=formatTitledName(entry.title(),entry.name());
            }else if("deputy".equals(role)||"admin".equals(role)){
                officers.add(entry);
            }else{
                regulars.add(entry);
            }
        }
        officers.sort(order);
        regulars.sort(order);
        String keyMembers;
        if(!officers.isEmpty()){
            List<String> formatted=officers.stream()
                .map(m->formatTitledName(m.title(),m.name())+"（"+CommunityGroups.role(m.role())+"）")
                .toList();
            keyMembers=formatted.size()<=10
                ?String.join("、",formatted)
                :String.join("、",formatted.subList(0,10))+" 等 "+formatted.size()+" 人";
        }else if(!regulars.isEmpty()){
            List<String> formatted=regulars.stream()
                .map(m->formatTitledName(m.title(),m.name()))
                .toList();
            keyMembers=formatted.size()<=8
                ?String.join("、",formatted)
                :String.join("、",formatted.subList(0,8))+" 等 "+formatted.size()+" 人";
        }else{
            keyMembers="-";
        }
        return String.join(" · ",name,tag,leader,row[3],row[4],row[5],Integer.toString(members.size()),keyMembers);
    }
    static String onlineSummary(Connection c)throws SQLException{
        var entries=rows(c,"SELECT node,public_name,COALESCE(public_title,''),COALESCE(public_weight,0) FROM cct_presence WHERE updated>UTC_TIMESTAMP()-INTERVAL 30 SECOND AND public_name IS NOT NULL ORDER BY node,COALESCE(public_weight,0) DESC,LOWER(public_name)");
        if(entries.isEmpty())return "暂无记录.";
        Map<String,List<String>> byNode=new LinkedHashMap<>();
        for(String known:NODE_ORDER)byNode.put(known,new ArrayList<>());
        for(var row:entries){
            String nodeName=row[0],playerName=row[1],title=plainTitle(row[2]);
            String display=formatTitledName(title,playerName);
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
    void pollMetrics(){
        if(metricsBusy)return;
        long now=System.nanoTime();
        if(now-lastMetricsPulse<TimeUnit.SECONDS.toNanos(10))return;
        metricsBusy=true;
        lastMetricsPulse=now;
        NodeMetrics sample=sampleMetrics();
        menus.db.tx(c->{
            recordNodeMetrics(c,node,sample);
            return null;
        }).whenComplete((ignored,error)->{
            if(menus.plugin.isEnabled())Bukkit.getScheduler().runTask(menus.plugin,()->{
                metricsBusy=false;
                if(error!=null)menus.plugin.getLogger().warning("Node metrics sync unavailable: "+error.getClass().getSimpleName());
            });
        });
    }
    void poll(){
        pollMetrics();
        if(busy||node.equals("login"))return;
        Map<String,Presence> users=new HashMap<>();
        for(var p:Bukkit.getOnlinePlayers()){
            boolean hidden=vanish.isVanished(p.getUniqueId());
            users.put(p.getUniqueId().toString(),hidden
                ?new Presence(null,"",0)
                :new Presence(nick.displayName(p),plainTitle(nick.prefixLegacy(p)),nick.tabSortWeight(p)));
        }
        if(users.isEmpty())return;
        busy=true;
        boolean pulse=System.nanoTime()-lastPulse>TimeUnit.SECONDS.toNanos(10);
        if(pulse)lastPulse=System.nanoTime();
        menus.db.tx(c->{
            if(pulse)try(var ps=c.prepareStatement("REPLACE INTO cct_presence(uid,node,public_name,public_title,public_weight,updated) VALUES(?,?,?,?,?,UTC_TIMESTAMP())")){
                for(var u:users.entrySet()){
                    ps.setString(1,u.getKey());ps.setString(2,node);ps.setString(3,u.getValue().name());ps.setString(4,u.getValue().title());ps.setInt(5,u.getValue().weight());ps.addBatch();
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
    long lastMetricsPulse=Long.MIN_VALUE/2;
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
        if(!message.isBlank()){send(p,kind,filter.filterShout(p,message,mentions==null?Map.of():mentions.publicNames()));return;}
        if(channels.remove(id,kind)){
            p.sendMessage(CommunityMenus.text("&a已切换至公共聊天频道."));return;
        }
        menus.async(p,menus.db.tx(c->{
            check(CommunityGroups.group(c,id.toString(),kind,false)!=null,"请先加入"+(kind.equals("guild")?"公会":"派对"));
            return true;
        }),ok->{
            channels.put(id,kind);
            p.sendMessage(CommunityMenus.text(kind.equals("guild")?"&a已切换至公会聊天.&7再次输入 /g chat 退出.":"&b已切换至派对聊天.&7再次输入 /p chat 退出."));
        });
    }
    private void send(Player p,String kind,String message){
        long now=System.currentTimeMillis();
        if(message.isBlank()||message.length()>180){p.sendMessage(CommunityMenus.text("&c消息长度应为 1 至 180 字."));return;}
        if(next.getOrDefault(p.getUniqueId(),0L)>now){p.sendMessage(CommunityMenus.text("&c发言过快，请稍后再试."));return;}
        next.put(p.getUniqueId(),now+1000);
        String prefix=nick.prefixLegacy(p).strip().replace("|","").replace('§','&');
        if(!nick.anonymous(p)&&prefix.replaceAll("(?i)&[0-9a-fklmnorx]","").isBlank())prefix=RankGate.label(nick.memberRank(p.getUniqueId()));
        if(prefix.length()>72)prefix="&7";
        String identity=prefix+(prefix.replaceAll("(?i)&[0-9a-fklmnorx]","").isBlank()?"":" ")+nick.displayName(p).replace("|","");
        // Only the trusted sender path can authorize a channel-wide highlight.
        String all = mentions != null && message.contains("@所有人") && PaperChatMention.canMentionAll(p)
            ? "+" + mentions.senderPreset(p).key() : "";
        String text="!"+kind+all+"|"+identity+"|"+cn.cctstudio.cctsystem.bridge.NetworkMention.encodeColors(
            message,RankGate.allows(nick.memberRank(p.getUniqueId()),"mvpp"));
        String uid=p.getUniqueId().toString();
        menus.async(p,menus.db.tx(c->{
            var g=CommunityGroups.group(c,uid,kind,false);
            check(g!=null,"你已不在该频道，请再次输入聊天指令退出.");
            return update(c,"INSERT INTO cct_social_inbox(uid,gid,message,expires) SELECT uid,gid,?,UTC_TIMESTAMP()+INTERVAL 20 SECOND FROM cct_members WHERE gid=? AND role<>'pending'",text,g[0]);
        }),ignored->{});
    }
    @EventHandler(ignoreCancelled=true,priority=EventPriority.MONITOR)
    public void fish(PlayerFishEvent e){
        if(!menus.progression.legacyGuildTasksEnabled)return;
        if(!tasks.containsKey("fishing")||!node.equals("survival")||e.getState()!=PlayerFishEvent.State.CAUGHT_FISH||e.getPlayer().getGameMode()!=GameMode.SURVIVAL)return;
        String id=e.getPlayer().getUniqueId().toString();
        menus.db.tx(c->{progress(c,id,"fishing");return true;});
    }
    void progress(Connection c,String uid,String key)throws SQLException{
        if(!menus.progression.legacyGuildTasksEnabled)return;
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
        return rows.isEmpty()?"暂无记录.":rows.stream().limit(15).map(r->String.join(" · ",r)).collect(Collectors.joining("\n"));
    }
    CompletionStage<String> query(UUID id,String command,String arg){
        return menus.db.tx(c->{
            if(command.equals("在线"))return onlineSummary(c);
            if(command.equals("状态"))return statusSummary(c);
            if(command.equals("会员价格"))return lines(rows(c,"SELECT display_name,CONCAT(price_points,' 点券'),CONCAT(duration_days,' 天') FROM cct_membership_tiers WHERE enabled=1 ORDER BY priority"));
            if(command.equals("公会排名"))return lines(rows(c,"SELECT name,CONCAT('等级 ',lvl,'  经验 ',guild_xp)"+GUILD_ORDER));
            if(command.equals("每日特惠"))return lines(rows(c,"SELECT name,CONCAT('减免 ',percent_off_bps/100,'%') FROM cct_promotions WHERE discount_code IS NULL AND status='ACTIVE' AND starts_at<=UTC_TIMESTAMP() AND ends_at>UTC_TIMESTAMP() ORDER BY priority DESC LIMIT 10"));
            if(command.equals("地皮排行"))return lines(rows(c,"SELECT plot_id,CONCAT(likes,' 赞') FROM cct_plot_catalog WHERE updated>UTC_TIMESTAMP()-INTERVAL 5 MINUTE ORDER BY likes DESC,plot_id LIMIT 10"));
            if(command.equals("跑酷排行"))return lines(rows(c,"SELECT p.map_id,COALESCE(n.nickname,p.name COLLATE utf8mb4_unicode_ci),MIN(p.elapsed_ms)/1000 FROM pk_runs p LEFT JOIN cct_nickname_profiles n ON n.player_uuid=UUID_TO_BIN(p.uuid) AND n.enabled=1 WHERE p.ranked=1 AND p.map_id=(SELECT map_id FROM pk_runs WHERE SUBSTRING_INDEX(map_id,'@',1)=? ORDER BY finished_at DESC LIMIT 1) GROUP BY p.map_id,p.uuid,COALESCE(n.nickname,p.name COLLATE utf8mb4_unicode_ci) ORDER BY MIN(p.elapsed_ms) LIMIT 10",arg.toLowerCase(Locale.ROOT).replace(" ","")));
            if(id==null)return "请先绑定游戏账号.";
            String uid=id.toString();
            return switch(command){
                case "我的地皮"->lines(rows(c,"SELECT plot_id,CONCAT(likes,' 赞') FROM cct_plot_catalog WHERE uid=? AND updated>UTC_TIMESTAMP()-INTERVAL 5 MINUTE",uid));
                case "公会任务"->{
                    var g=CommunityGroups.group(c,uid,"guild",false);
                    if(g==null)yield "你尚未加入公会.";
                    if(menus.progression.guildEnabled&&!menus.progression.legacyGuildTasksEnabled){
                        var rowsOut=new ArrayList<String[]>();
                        for(var s:GuildProgressionService.currentBoard(c,menus.progression,g[0],Instant.now())){
                            String prefix=s.periodType().equals("DAY")?"每日":"每周";
                            String st=s.frozen()?"已冻结":(s.stagePaid()>0&&(s.periodType().equals("WEEK")||s.stagePaid()>=2||s.templateKey().equals(GuildProgressionService.DAILY_COMMISSION))?"已完成":"进行中");
                            rowsOut.add(new String[]{prefix+"·"+s.displayName(),s.progress()+"/"+s.goal(),st});
                        }
                        yield lines(rowsOut);
                    }
                    yield lines(rows(c,"SELECT IF(t.task='fishing','钓鱼','签到'),t.progress,IF(t.paid,'已完成','进行中') FROM cct_guild_tasks t JOIN cct_members m ON m.gid=t.gid WHERE m.uid=? AND t.day_key=?",uid,day()));
                }
                case "跑酷积分"->"累计跑酷积分 "+one(c,"SELECT COALESCE(SUM(level_points),0) FROM pk_reward_awards WHERE uuid=?",uid);
                case "本周额度"->lines(rows(c,"SELECT CONCAT('已使用 ',COALESCE(u.completed_points,0)),CONCAT('待结算 ',COALESCE(u.reserved_points,0)),CONCAT('上限 ',g.weekly_limit_points) FROM cct_exchange_cap_groups g LEFT JOIN cct_exchange_weekly_usage u ON u.cap_group=g.cap_group AND u.player_uuid=UUID_TO_BIN(?) AND u.week_start=? WHERE g.cap_group='global_currency_exchange'",uid,LocalDate.parse(day()).with(DayOfWeek.MONDAY).toString()));
                case "年度报告","我的成就"->{
                    long start=command.equals("年度报告")?LocalDate.parse(day()).withDayOfYear(1).atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli():0;
                    yield lines(rows(c,"SELECT CONCAT('跑酷通关 ',COUNT(*),' 次'),CONCAT('完成 ',COUNT(DISTINCT SUBSTRING_INDEX(map_id,'@',1)),' 张地图'),CONCAT('零失误 ',COALESCE(SUM(failures=0),0),' 次') FROM pk_runs WHERE uuid=? AND ranked=1 AND finished_at>=?",uid,start));
                }
                case "问题反馈"->{
                    if(arg.isBlank()||arg.length()>160)yield "请提供 1 至 160 字问题描述，群聊中请勿提供隐私信息.";
                    if(one(c,"SELECT 1 FROM cct_feedback WHERE uid=? AND created>NOW()-INTERVAL 5 MINUTE",uid)!=null)yield "请稍后再提交.";
                    update(c,"INSERT INTO cct_feedback(uid,message) VALUES(?,?)",uid,arg);
                    yield "已收到反馈，编号 "+one(c,"SELECT LAST_INSERT_ID()");
                }
                case "我的" -> profileSummary(c,uid,name->{
                    if (!Bukkit.getPluginManager().isPluginEnabled("AuthMe")) return "暂无记录";
                    try { return PaperAuthMeInstaller.registrationDate(name); }
                    catch (RuntimeException unavailable) { return "暂时无法查询"; }
                });
                case "我的会员"->lines(rows(c,"SELECT t.display_name,DATE(e.expires_at) FROM cct_membership_entitlements e JOIN cct_membership_tiers t ON t.tier_key=e.tier_key WHERE e.player_uuid=UUID_TO_BIN(?) AND e.state='ACTIVE'",uid));
                case "好友"->"好友数量 "+one(c,"SELECT COUNT(*) FROM cct_friends WHERE state='friends' AND (a=? OR b=?)",uid,uid);
                case "我的公会"->guildSummary(c,uid);
                case "我的跑酷"->lines(rows(c,"SELECT SUBSTRING_INDEX(map_id,'@',1),MIN(elapsed_ms)/1000 FROM pk_runs WHERE uuid=? AND ranked=1 GROUP BY SUBSTRING_INDEX(map_id,'@',1) ORDER BY 1",uid));
                case "查邮件"->"未读邮件 "+one(c,"SELECT COUNT(*) FROM cct_player_mail WHERE player_uuid=UUID_TO_BIN(?) AND automatic=FALSE AND deleted_at IS NULL AND read_at IS NULL AND (expires_at IS NULL OR expires_at>?)",uid,System.currentTimeMillis());
                case "签到"->{
                    if(reward<1||days<1)yield "签到暂未开放.";
                    if(update(c,"INSERT IGNORE INTO cct_checkins VALUES(?,?)",uid,day())==0)yield "今天已经签到过了.";
                    update(c,"INSERT INTO cct_tickets VALUES(?,?,?,?,DATE_ADD(UTC_TIMESTAMP(),INTERVAL ? DAY),'checkin')",UUID.randomUUID(),uid,reward,reward,days);
                    progress(c,uid,"checkin");yield "签到成功，获得 "+reward+" 限时点券，有效期 "+days+" 天.";
                }
                default->"暂未开放.";
            };
        });
    }
}
