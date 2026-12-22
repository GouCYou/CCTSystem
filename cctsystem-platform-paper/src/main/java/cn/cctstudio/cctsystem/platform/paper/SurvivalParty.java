package cn.cctstudio.cctsystem.platform.paper;

import java.util.*;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.player.*;
import static cn.cctstudio.cctsystem.platform.paper.CommunityDb.*;

final class SurvivalParty implements Listener {
    private final CommunityMenus menus;
    private final Set<String> worlds;
    private final Map<UUID,UUID> managed=new HashMap<>();
    private final Set<UUID> full=new HashSet<>();
    private boolean pending,failed;
    SurvivalParty(CommunityMenus menus){
        this.menus=menus;
        worlds=Set.copyOf(menus.config.getStringList("party.follow-worlds"));
        Bukkit.getPluginManager().registerEvents(this,menus.plugin);
        Bukkit.getScheduler().runTaskTimer(menus.plugin,this::sync,40,60);
    }
    boolean eligible(Player p){
        return p!=null&&p.isOnline()&&!p.isDead()&&p.getGameMode()!=GameMode.SPECTATOR
            &&!menus.network.vanish.isVanished(p.getUniqueId())&&
            (menus.config.contains("party.follow-worlds")?worlds:Set.of("world","world_nether","world_the_end","resource_world","resource_nether")).contains(p.getWorld().getName());
    }
    static final String SQL="""
        SELECT a.uid,b.uid FROM cct_members a JOIN cct_members b ON a.gid=b.gid
        WHERE a.kind='party' AND a.role='leader' AND b.kind='party' AND b.role NOT IN ('pending','leader')
        """;
    @EventHandler(priority=EventPriority.MONITOR)
    public void changed(PlayerChangedWorldEvent event){
        Player leader=event.getPlayer();
        if(!eligible(leader))return;
        var dest=leader.getLocation();
        menus.asyncSilent(leader,menus.db.tx(c->rows(c,SQL+" AND a.uid=?",leader.getUniqueId().toString())),members->{
            if(!eligible(leader)||leader.getWorld()!=dest.getWorld())return;
            for(var pair:members){
                var peer=Bukkit.getPlayer(UUID.fromString(pair[1]));
                if(eligible(peer)&&peer.canSee(leader)&&leader.canSee(peer)&&peer.getWorld()!=dest.getWorld()&&!peer.isInsideVehicle())
                    peer.teleportAsync(dest,PlayerTeleportEvent.TeleportCause.PLUGIN);
            }
        });
    }
    private void sync(){
        var plugin=Bukkit.getPluginManager().getPlugin("EliteMobs");
        if(failed||pending||plugin==null||!plugin.isEnabled()||Bukkit.getOnlinePlayers().isEmpty())return;
        pending=true;
        menus.db.tx(c->rows(c,SQL)).whenComplete((pairs,error)->{
            if(!menus.plugin.isEnabled())return;
            Bukkit.getScheduler().runTask(menus.plugin,()->{
                pending=false;
                if(error!=null||!plugin.isEnabled())return;
                var teams=new HashMap<UUID,List<UUID>>();
                for(var pair:pairs){
                    UUID chief=UUID.fromString(pair[0]),peer=UUID.fromString(pair[1]);
                    if(Bukkit.getPlayer(chief)!=null&&Bukkit.getPlayer(peer)!=null)
                        teams.computeIfAbsent(chief,k->new ArrayList<>()).add(peer);
                }
                try{mirror(plugin.getClass().getClassLoader(),teams);}
                catch(ReflectiveOperationException|LinkageError e){
                    failed=true;
                    menus.plugin.getLogger().log(java.util.logging.Level.WARNING,"Dungeon party sync paused",e);
                }
            });
        });
    }
    private void mirror(ClassLoader loader,Map<UUID,List<UUID>> teams)throws ReflectiveOperationException{
        var manager=loader.loadClass("com.magmaguy.elitemobs.parties.PartyManager");
        var party=loader.loadClass("com.magmaguy.elitemobs.parties.Party");
        var get=manager.getMethod("getParty",UUID.class);
        var id=party.getMethod("getId");
        var leader=party.getMethod("getLeader");
        var invite=manager.getMethod("invite",Player.class,String.class,boolean.class);
        var accept=manager.getMethod("accept",Player.class,boolean.class);
        var leave=manager.getMethod("leave",Player.class,boolean.class);
        // Only detach players from parties created by this bridge, outside instances.
        for(var uid:List.copyOf(managed.keySet())){
            var player=Bukkit.getPlayer(uid);
            Object current=get.invoke(null,uid);
            if(player==null||current==null||!managed.get(uid).equals(id.invoke(current))){managed.remove(uid);continue;}
            UUID chief=(UUID)leader.invoke(current);
            if(teams.containsKey(chief)&&(uid.equals(chief)||teams.get(chief).contains(uid)))continue;
            if(eligible(player)&&"SUCCESS".equals(leave.invoke(null,player,false).toString()))managed.remove(uid);
        }
        full.retainAll(teams.keySet());
        for(var team:teams.entrySet()){
            var uid=team.getKey();
            var chief=Bukkit.getPlayer(uid);
            if(!eligible(chief))continue;
            if(team.getValue().size()>=5){
                if(full.add(uid))chief.sendMessage(CommunityMenus.text("&e副本队伍最多 5 人，请调整队伍后再进入."));
                continue;
            }
            full.remove(uid);
            for(var peer:team.getValue()){
                var member=Bukkit.getPlayer(peer);
                if(!eligible(member)||!chief.canSee(member)||!member.canSee(chief)||get.invoke(null,peer)!=null)continue;
                Object existing=get.invoke(null,uid);
                if(existing!=null&&(!uid.equals(leader.invoke(existing))||!id.invoke(existing).equals(managed.get(uid))))continue;
                if(!"SUCCESS".equals(invite.invoke(null,chief,member.getName(),false).toString()))continue;
                Object created=get.invoke(null,uid);
                if(created!=null)managed.put(uid,(UUID)id.invoke(created));
                if("SUCCESS".equals(accept.invoke(null,member,false).toString())){
                    UUID key=(UUID)id.invoke(get.invoke(null,uid));
                    managed.put(uid,key);managed.put(peer,key);
                }
            }
        }
    }
}
