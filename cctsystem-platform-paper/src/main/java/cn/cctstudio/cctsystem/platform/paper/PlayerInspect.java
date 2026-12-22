package cn.cctstudio.cctsystem.platform.paper;

import java.util.*;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.inventory.*;
import net.kyori.adventure.text.format.TextDecoration;
import static cn.cctstudio.cctsystem.platform.paper.CommunityDb.*;
import static cn.cctstudio.cctsystem.platform.paper.CommunityGroups.*;
import static cn.cctstudio.cctsystem.platform.paper.CommunityMenus.text;

final class PlayerInspect implements Listener {
    private final CommunityMenus menus;
    private final String node;
    private boolean warned;
    PlayerInspect(CommunityMenus menus){
        this.menus=menus;
        node=menus.network.node;
        if(!node.equals("login"))Bukkit.getPluginManager().registerEvents(this,menus.plugin);
    }
    boolean fighting(Player a,Player b){
        if(!node.equals("duel")&&!node.equals("duels"))return false;
        var plugin=Bukkit.getPluginManager().getPlugin("StrikePractice");
        if(plugin==null||!plugin.isEnabled())return true;
        try{
            var loader=plugin.getClass().getClassLoader();
            var api=loader.loadClass("ga.strikepractice.StrikePractice").getMethod("getAPI").invoke(null);
            var check=loader.loadClass("ga.strikepractice.api.StrikePracticeAPI").getMethod("isInFight",Player.class);
            return (boolean)check.invoke(api,a)||(boolean)check.invoke(api,b);
        }catch(ReflectiveOperationException|LinkageError error){
            if(!warned){warned=true;menus.plugin.getLogger().warning("无法检查决斗状态，暂停右键资料功能.");}
            return true;
        }
    }
    boolean valid(Player viewer,Player target){
        return target!=null&&viewer!=target&&viewer.isOnline()&&target.isOnline()
            &&!node.equals("login")&&viewer.canSee(target)&&viewer.hasPermission("cctplayerinspect.use")
            &&!target.hasMetadata("NPC")&&!target.hasMetadata("npc")
            &&target.getScoreboardTags().stream().noneMatch(t->t.equalsIgnoreCase("npc"))
            &&Bukkit.getPlayer(target.getUniqueId())==target&&!menus.network.nick.anonymous(target)
            &&!menus.network.vanish.isVanished(target.getUniqueId())&&!fighting(viewer,target);
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=false)
    public void inspect(PlayerInteractEntityEvent e){
        if (node.equals("survival") && e.getPlayer().isSneaking() && SurvivalPlayerRide.enabled(e.getPlayer())) return;
        if(e.getHand()!=EquipmentSlot.HAND||!(e.getRightClicked() instanceof Player target)
            ||!valid(e.getPlayer(),target))return;
        e.setCancelled(true);
        open(e.getPlayer(),target);
    }
    void openByName(Player p,String name){
        var target=Bukkit.getPlayerExact(name);
        if(!valid(p,target)){p.sendMessage(text("&c当前无法查看该玩家的资料."));return;}
        open(p,target);
    }
    record Info(String[] data,String relation,boolean inviteGuild,boolean sameParty){}
    void open(Player viewer,Player target){
        String a=viewer.getUniqueId().toString(),b=target.getUniqueId().toString();
        var old=viewer.getOpenInventory().getTopInventory();
        menus.async(viewer,menus.db.tx(c->{
            var card=CommunityMenus.card(c,b);
            var guild=group(c,a,"guild",false);
            String relation=one(c,"SELECT IF(state='friends','好友',IF(sender=?,'已申请','待处理申请')) FROM cct_friends WHERE a=LEAST(?,?) AND b=GREATEST(?,?) AND (state='friends' OR expires_at>UTC_TIMESTAMP())",a,a,b,a,b);
            boolean same=one(c,"SELECT 1 FROM cct_members x JOIN cct_members y ON x.gid=y.gid WHERE x.uid=? AND y.uid=? AND x.kind='party' AND x.role<>'pending' AND y.role<>'pending'",a,b)!=null;
            return new Info(card,relation,guild!=null&&card[4]==null&&SocialRows.can(guild,"invite"),same);
        }),info->{
            if(!viewer.getOpenInventory().getTopInventory().equals(old)||!valid(viewer,target))return;
            var g=menus.social(viewer,"玩家资料",1);
            var name=target.getName();
            menus.showCard(g,info.data(),Objects.requireNonNullElse(info.relation(),"玩家"));
            if(info.relation()==null)g.cmd(20,Material.WRITABLE_BOOK,"添加好友","friends add "+name,"&e点击发送好友申请！");
            else g.cmd(20,Material.BOOK,"好友资料","friends view "+name,info.relation());
            if(info.sameParty())g.cmd(24,Material.FIREWORK_ROCKET,"派对成员","party manage "+name);
            else if(viewer.hasPermission("cctplayerinspect.invite"))g.cmd(24,Material.FIREWORK_ROCKET,"邀请加入派对","party invite "+name,"跨服同行与跨服传送","","&e点击发送邀请！");
            if(info.inviteGuild())g.cmd(26,Material.SHIELD,"邀请加入公会","guild invite "+name);
            var lore=new ArrayList<String>();
            if(node.equals("survival")){
                stat(target,lore,"&e金币","cctsystem_stat_coins");
                stat(target,lore,"&e游玩时间","cmi_user_playtime_formatted");
                ProfileStats.LABELS.forEach((key,label)->stat(target,lore,label,"cctsystem_stat_"+key));
                var inv=target.getInventory();
                equipment(g,29,inv.getItemInMainHand(),"主手");
                equipment(g,30,inv.getHelmet(),"头盔");
                equipment(g,31,inv.getChestplate(),"胸甲");
                equipment(g,32,inv.getLeggings(),"护腿");
                equipment(g,33,inv.getBoots(),"靴子");
                equipment(g,38,inv.getItemInOffHand(),"副手");
                if(Bukkit.getPluginManager().isPluginEnabled("EliteMobs")&&viewer.hasPermission("cctplayerinspect.invite")){
                    g.put(42,Material.IRON_SWORD,"&a&l邀请副本组队",()->{
                        viewer.closeInventory();
                        viewer.performCommand("em party invite "+name);
                    },"邀请 &f"+name+" &7加入你的副本队伍","用于精英怪与副本挑战（独立于跨服派对）","","&e点击发起邀请！");
                }
            }else if(node.equals("parkour"))stat(target,lore,"&b跑酷积分","cctparkour_points");
            if(!lore.isEmpty())g.inv.getItem(22).editMeta(meta->{
                var existing=new ArrayList<>(meta.lore());
                existing.addAll(Math.min(4,existing.size()),lore.stream().map(CommunityMenus::text).toList());
                meta.lore(existing);
            });
            g.cmd(49,Material.ARROW,"返回个人档案","me");
            g.show();
        });
    }
    private void stat(Player p,List<String> lore,String name,String key){
        if(!Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI"))return;
        String raw="%"+key+"%";
        String result=me.clip.placeholderapi.PlaceholderAPI.setPlaceholders(p,raw);
        if(!result.isBlank()&&!raw.equals(result))lore.add(name+"： "+name.substring(0,2)+result.replace('§','&'));
    }
    private static void equipment(CommunityMenus.Page page,int slot,ItemStack original,String label){
        if(original==null||original.getType().isAir()){
            page.inv.setItem(slot,SocialNav.item(Material.GRAY_STAINED_GLASS_PANE,"&7"+label+"：空"));return;
        }
        var copy=original.clone();
        copy.editMeta(meta->{
            var name=meta.displayName();
            if(name!=null)meta.displayName(name.decoration(TextDecoration.ITALIC,false));
            var lines=new ArrayList<net.kyori.adventure.text.Component>();
            var old=meta.lore();
            if(old!=null)for(var line:old)lines.add(line.decoration(TextDecoration.ITALIC,false));
            lines.add(text("&7部位： &f"+label));
            meta.lore(lines);
        });
        page.inv.setItem(slot,copy);
    }
}
