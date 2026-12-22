package cn.cctstudio.cctsystem.platform.paper;

import java.lang.reflect.Method;
import java.util.*;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import static cn.cctstudio.cctsystem.platform.paper.CommunityDb.rows;

/** Only the local roster is mirrored. StrikePractice owns queues, kits and matches. */
final class DuelParty {
    private final CommunityMenus menus;
    private final Plugin plugin;
    private final Object api;
    private final Method getParty,owner,players,inFight;
    private final List<Method> busyChecks=new ArrayList<>();
    private final Map<UUID,Object> managed=new HashMap<>();
    private final Map<UUID,String> notices=new HashMap<>();
    private final Map<UUID,Long> retryAfter=new HashMap<>();
    private final int limit;
    static boolean oversized(Set<UUID> wanted,int limit){return limit>0&&wanted.size()>limit;}
    private boolean pending,failed;

    static DuelParty create(CommunityMenus menus){
        Plugin plugin=Bukkit.getPluginManager().getPlugin("StrikePractice");
        if(plugin==null||!plugin.isEnabled())return null;
        try{return new DuelParty(menus,plugin);}
        catch(ReflectiveOperationException|LinkageError ex){
            menus.plugin.getLogger().log(java.util.logging.Level.WARNING,"Cannot bind duel parties",ex);
            return null;
        }
    }
    private DuelParty(CommunityMenus menus,Plugin plugin)throws ReflectiveOperationException{
        this.menus=menus;this.plugin=plugin;
        var loader=plugin.getClass().getClassLoader();
        api=loader.loadClass("ga.strikepractice.StrikePractice").getMethod("getAPI").invoke(null);
        var type=loader.loadClass("ga.strikepractice.api.StrikePracticeAPI");
        var party=loader.loadClass("ga.strikepractice.party.Party");
        getParty=type.getMethod("getParty",Player.class);
        owner=party.getMethod("getOwnerPlayer");
        players=party.getMethod("getPlayers");
        inFight=party.getMethod("isInFight");
        for(String method:List.of("isInFight","isInQueue","isSpectator","isInEvent"))
            busyChecks.add(type.getMethod(method,Player.class));
        limit=plugin.getConfig().getInt("max-party-members",10);
        long period=Math.max(70L,plugin.getConfig().getLong("party-invite-cooldown",3000)/50+5);
        Bukkit.getScheduler().runTaskTimer(menus.plugin,this::poll,40,period);
    }
    static boolean isFightCommand(String arg){
        return Set.of("fight","match","duel").contains(arg.toLowerCase(Locale.ROOT));
    }
    static Map<UUID,Set<UUID>> localTeams(List<String[]> pairs,Set<UUID> online){
        Map<UUID,Set<UUID>> result=new HashMap<>();
        for(String[] row:pairs){
            UUID captain=UUID.fromString(row[0]),peer=UUID.fromString(row[1]);
            if(!online.contains(captain)||!online.contains(peer)||captain.equals(peer))continue;
            result.computeIfAbsent(captain,k->new LinkedHashSet<>(Set.of(k))).add(peer);
        }
        return result;
    }
    private void poll(){
        if(pending||failed||!plugin.isEnabled())return;
        if(Bukkit.getOnlinePlayers().isEmpty()){managed.clear();notices.clear();retryAfter.clear();return;}
        pending=true;
        menus.db.tx(c->rows(c,SurvivalParty.SQL)).whenComplete((pairs,error)->{
            if(!menus.plugin.isEnabled())return;
            Bukkit.getScheduler().runTask(menus.plugin,()->{
                pending=false;
                if(error!=null||!plugin.isEnabled())return;
                try{sync(pairs);}
                catch(ReflectiveOperationException|LinkageError|RuntimeException ex){pause(ex);}
            });
        });
    }
    private void pause(Throwable error){
        failed=true;
        menus.plugin.getLogger().log(java.util.logging.Level.WARNING,"Duel party sync paused",error);
    }
    private boolean free(Player p)throws ReflectiveOperationException{
        if(p==null||!p.isOnline()||p.isDead()||menus.network.vanish.isVanished(p.getUniqueId()))return false;
        for(Method check:busyChecks)if(Boolean.TRUE.equals(check.invoke(api,p)))return false;
        return true;
    }
    private Set<UUID> members(Object party)throws ReflectiveOperationException{
        var ids=new HashSet<UUID>();
        for(Object o:(Collection<?>)players.invoke(party))if(o instanceof Player p)ids.add(p.getUniqueId());
        if(owner.invoke(party) instanceof Player p)ids.add(p.getUniqueId());
        return ids;
    }
    private boolean locked(Object party)throws ReflectiveOperationException{
        if(Boolean.TRUE.equals(inFight.invoke(party)))return true;
        for(UUID id:members(party))if(!free(Bukkit.getPlayer(id)))return true;
        return false;
    }
    private void notice(Player p,String message){
        if(!message.equals(notices.put(p.getUniqueId(),message)))p.sendMessage(CommunityMenus.text(message));
    }
    private void sync(List<String[]> pairs)throws ReflectiveOperationException{
        var online=new HashSet<UUID>();
        for(Player p:Bukkit.getOnlinePlayers())online.add(p.getUniqueId());
        var teams=localTeams(pairs,online);
        notices.keySet().retainAll(teams.keySet());
        retryAfter.keySet().retainAll(online);
        // A manually created or transferred local party is never taken over.
        for(UUID id:List.copyOf(managed.keySet())){
            Player captain=Bukkit.getPlayer(id);
            Object party=managed.get(id);
            if(captain==null||getParty.invoke(api,captain)!=party||owner.invoke(party)!=captain){
                managed.remove(id);continue;
            }
            if(locked(party))continue;
            Set<UUID> wanted=teams.get(id);
            if(wanted==null||oversized(wanted,limit)){
                captain.performCommand("strikepractice:party disband");
                if(getParty.invoke(api,captain)!=party)managed.remove(id);
            }else for(UUID member:members(party)){
                if(!wanted.contains(member)){
                    Player peer=Bukkit.getPlayer(member);
                    if(peer!=null&&getParty.invoke(api,peer)==party)peer.performCommand("strikepractice:party leave");
                }
            }
        }
        for(var entry:teams.entrySet()){
            UUID id=entry.getKey();
            Player captain=Bukkit.getPlayer(id);
            if(!free(captain))continue;
            Set<UUID> wanted=entry.getValue();
            if(oversized(wanted,limit)){notice(captain,"&e决斗队伍最多 "+limit+" 人，请调整同服人数.");continue;}
            Object party=getParty.invoke(api,captain);
            if(party!=null&&(managed.get(id)!=party||locked(party)))continue;
            for(UUID peerId:wanted){
                if(id.equals(peerId))continue;
                Player peer=Bukkit.getPlayer(peerId);
                if(!free(peer)||!peer.canSee(captain)||!captain.canSee(peer)||getParty.invoke(api,peer)!=null)continue;
                if(retryAfter.getOrDefault(peerId,0L)>System.currentTimeMillis())continue;
                if(party==null){
                    captain.performCommand("strikepractice:party create");
                    party=getParty.invoke(api,captain);
                    if(party==null||owner.invoke(party)!=captain){retryAfter.put(peerId,System.currentTimeMillis()+60000);notice(captain,"&e无法建立决斗队伍，请检查组队权限.");break;}
                    managed.put(id,party);
                }
                captain.performCommand("strikepractice:party invite "+peer.getName());
                peer.performCommand("strikepractice:party join "+captain.getName());
                if(getParty.invoke(api,peer)!=party){
                    retryAfter.put(peerId,System.currentTimeMillis()+30000);
                    notice(captain,"&e队员暂时无法加入决斗队伍.");
                }else retryAfter.remove(peerId);
                break; // native invite cooldown
            }
            if(party!=null&&members(party).equals(wanted))
                notice(captain,"&a决斗队伍已就绪，输入 &e/p fight &a选择玩法！");
        }
    }
    void fight(Player p,String[] args){
        if(failed||!plugin.isEnabled()){p.sendMessage(CommunityMenus.text("&c队伍对战暂不可用."));return;}
        if(args.length>3||(args.length==3&&!args[2].matches("[A-Za-z0-9_.-]{1,32}"))){
            p.sendMessage(CommunityMenus.text("&e用法 /p fight 或 /p match <队长>"));return;
        }
        menus.async(p,menus.db.tx(c->rows(c,SurvivalParty.SQL+" AND a.uid=?",p.getUniqueId().toString())),pairs->{
            try{
                Object party=getParty.invoke(api,p);
                var online=new HashSet<UUID>();
                for(Player local:Bukkit.getOnlinePlayers())online.add(local.getUniqueId());
                var expected=localTeams(pairs,online).get(p.getUniqueId());
                if(expected==null||party==null||owner.invoke(party)!=p||!members(party).equals(expected)){
                    p.sendMessage(CommunityMenus.text("&e请由派对队长操作，等待同服队员全部加入决斗队伍."));return;
                }
                if(locked(party)){p.sendMessage(CommunityMenus.text("&e请等待队员结束对战、排队、观战或活动."));return;}
                p.performCommand("strikepractice:party "+(args.length==3?"match "+args[2]:"fight"));
            }catch(ReflectiveOperationException ex){pause(ex);}
        });
    }
}
