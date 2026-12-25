package cn.cctstudio.cctsystem.platform.paper;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import java.io.File;
import org.bukkit.*;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.*;
import org.bukkit.inventory.*;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import cn.cctstudio.cctsystem.core.CctRuntime;
import static cn.cctstudio.cctsystem.platform.paper.CommunityDb.*;
import static cn.cctstudio.cctsystem.platform.paper.CommunityGroups.*;

final class CommunityMenus implements Listener {
    static final Map<UUID,String> temporary=new ConcurrentHashMap<>();
    record Summary(String level,String xp,String guild,String guildLevel,String status,String partySize,String membershipExpiry){}
    static final Map<UUID,Summary> summaries=new ConcurrentHashMap<>();
    static volatile List<String[]> ranking=List.of();
    static String leaderboard(int index){
        var snapshot=ranking;
        if(index<1||index>snapshot.size())return "—";
        var r=snapshot.get(index-1);
        return r[0]+"  §6Lv."+r[1]+"  §b"+String.format(Locale.US,"%,d",Long.parseLong(r[2]))+" 经验";
    }
    CommunityNetwork network;
    PlayerInspect inspect;
    final PaperBootstrap plugin;
    final CommunityDb db;
    final CommunityGroups groups;
    volatile YamlConfiguration config;
    volatile ProgressionConfig progression=ProgressionConfig.defaults();
    volatile StoreCatalogStore.StoreSnapshot storeSnapshot=StoreCatalogStore.StoreSnapshot.EMPTY;
    volatile Map<String,CommunityWeb.Product> catalog=Map.of();
    final StoreAdminEditor storeEditor;
    final PaperGiftMenu giftMenu;
    private final java.util.concurrent.atomic.AtomicBoolean storeSyncing=new java.util.concurrent.atomic.AtomicBoolean();
    private volatile boolean storeSeeded;
    EventSpool spool;
    ActivityTracker activityTracker;
    PaperMailbox mailbox;
    private final File storeFile;
    private final File progressionFile;
    private long modified;
    final boolean lobby;
    final Map<UUID,String[]> profiles=new HashMap<>();
    static final Map<UUID,String> tags=new ConcurrentHashMap<>();
    final PaperMessages messages;
    final PaperLuckPermsTitles titles;
    final SocialHeads heads;
    CommunityMenus(PaperBootstrap plugin,CctRuntime runtime,PaperMessages messages,PaperLuckPermsTitles titles){
        this.messages=messages;this.titles=titles;this.heads=new SocialHeads(plugin);
        this.plugin=plugin;db=new CommunityDb(runtime);
        lobby="lobby".equals(runtime.config().serverId());
        File file=new File(plugin.getDataFolder(),"store.yml");
        if(!file.exists())plugin.saveResource("store.yml",false);
        storeFile=file;
        File progFile=new File(plugin.getDataFolder(),"progression.yml");
        if(!progFile.exists())plugin.saveResource("progression.yml",false);
        progressionFile=progFile;
        progression=ProgressionConfig.load(progFile);
        plugin.getLogger().info("Progression config loaded: rule=" + progression.ruleVersion
            + " shadow=" + progression.shadowMode + " hash=" + progression.configHash.substring(0, 12));
        modified=file.lastModified();
        config=YamlConfiguration.loadConfiguration(file);
        storeSnapshot=StoreCatalogStore.fromYaml(config);
        catalog=CommunityWeb.catalog(this);
        this.storeEditor=new StoreAdminEditor(this);
        this.giftMenu=new PaperGiftMenu(this);
        if(db.runtime.config().database().enabled()){
            Bukkit.getScheduler().runTaskLater(plugin,()->syncStoreFromDb(true,true,null),20L);
        }
        Bukkit.getScheduler().runTaskTimer(plugin,()->{
            long stamp=storeFile.lastModified();
            if(stamp!=modified){
                modified=stamp;
                try {config=readStore(storeFile);}
                catch(RuntimeException failure){plugin.getLogger().log(java.util.logging.Level.WARNING,"store.yml 非商店配置无效，已保留原配置",failure);}
            }
            if(db.runtime.config().database().enabled()){
                syncStoreFromDb(!storeSeeded,!storeSeeded,null);
            }
        },100L,100L);
        var styles=new LinkedHashMap<String,Style>();
        for(String key:keys("guild.styles")){
            String path="guild.styles."+key+".";
            styles.put(key,new Style(key,config.getInt(path+"level"),config.getInt(path+"cost"),config.getString(path+"color","f"),config.getString(path+"name",key)));
        }
        groups=new CommunityGroups(config.getIntegerList("guild.capacities"),styles);
        groups.progression=progression;
        Bukkit.getPluginManager().registerEvents(this,plugin);
        if(lobby){
            for(org.bukkit.World world:Bukkit.getWorlds())disableLocatorBar(world);
            // Re-send virtual level bar periodically so join/world/plugin XP packets cannot permanently blank it.
            Bukkit.getScheduler().runTaskTimer(plugin,()->{
                for(Player p:Bukkit.getOnlinePlayers()){
                    var data=profiles.get(p.getUniqueId());
                    if(data!=null)applyExperienceBar(p,data);
                }
            },100L,100L);
        }
        Bukkit.getScheduler().runTaskTimer(plugin,()->{
            if(lobby)db.tx(c->{
                update(c,"DELETE FROM cct_friends WHERE state='pending' AND expires_at<=UTC_TIMESTAMP() LIMIT 500");
                return update(c,"DELETE FROM cct_groups WHERE closing<=UTC_TIMESTAMP()");
            });
            for(Player p:Bukkit.getOnlinePlayers())refresh(p,null);
        },100,1200);
    }
    static YamlConfiguration readStore(File file) {
        var next=new YamlConfiguration();
        try {next.load(file);}
        catch(Exception ex){throw new IllegalArgumentException("无法读取 store.yml",ex);}
        var sections=next.getConfigurationSection("sections");
        if(sections==null)throw new IllegalArgumentException("缺少 sections");
        for(String id:sections.getKeys(false)){
            String root="sections."+id+".";
            if(!sections.isConfigurationSection(id))throw new IllegalArgumentException(id);
            validateSwitch(next,root);
            var products=next.getConfigurationSection(root+"products");
            if(products==null)continue;
            for(String key:products.getKeys(false)){
                String base=root+"products."+key+".";
                validateSwitch(next,base);
                if(next.getBoolean(root+"enabled",true)&&next.getBoolean(base+"enabled",true)
                    && (next.getInt(base+"price")<=0||next.getString(base+"value","").isBlank()
                    || !RankGate.KEYS.contains(RankGate.normalize(next.getString(base+"required-rank","default")))))
                    throw new IllegalArgumentException("商品配置无效 "+base);
            }
        }
        if (next.contains("guild.price") && (!next.isInt("guild.price") || next.getInt("guild.price") <= 0))
            throw new IllegalArgumentException("公会创建价格无效");
        if (next.contains("survival-flight.enabled") && !next.isBoolean("survival-flight.enabled"))
            throw new IllegalArgumentException("survival-flight.enabled 必须为布尔值");
        for (String tier : List.of("vipp", "mvp")) {
            String path = "survival-flight.quotas." + tier;
            if (next.contains(path) && (!next.isInt(path) || next.getInt(path) <= 0))
                throw new IllegalArgumentException(path + " 必须为正整数");
        }
        return next;
    }
    int guildCreatePrice() {
        return config.getInt("guild.price", 0);
    }
    private static void validateSwitch(YamlConfiguration cfg,String base){
        for(String key:List.of("enabled","allow-temporary"))
            if(cfg.contains(base+key)&&!cfg.isBoolean(base+key))throw new IllegalArgumentException(base+key);
    }
    void reloadStore(){
        long stamp=storeFile.lastModified();
        var next=readStore(storeFile);
        config=next;
        modified=stamp;
        if(db.runtime.config().database().enabled()){
            syncStoreFromDb(true,true,null);
        }else{
            applyStoreSnapshot(StoreCatalogStore.fromYaml(next),true);
        }
    }
    void syncStoreFromDb(boolean seedIfEmpty,boolean force,Runnable after){
        if(db.runtime.providers().find(cn.cctstudio.cctsystem.storage.mysql.DatabaseProvider.KEY).isEmpty()){
            if(after!=null)Bukkit.getScheduler().runTask(plugin,after);
            return;
        }
        if(!storeSyncing.compareAndSet(false,true))return;
        long currentVersion=storeSnapshot.version();
        db.tx(c->{
            if(seedIfEmpty)return StoreCatalogStore.seedIfEmptyAndLoad(c,config,"seed");
            if(!force&&currentVersion>0&&StoreCatalogStore.readVersion(c)==currentVersion)return null;
            return StoreCatalogStore.load(c);
        }).whenComplete((snapshot,error)->{
            storeSyncing.set(false);
            if(!plugin.isEnabled())return;
            if(error!=null){
                plugin.getLogger().log(java.util.logging.Level.WARNING,"同步商店目录失败，暂保留当前缓存",error);
                if(after!=null)Bukkit.getScheduler().runTask(plugin,after);
                return;
            }
            if(seedIfEmpty)storeSeeded=true;
            Bukkit.getScheduler().runTask(plugin,()->{
                if(snapshot!=null)applyStoreSnapshot(snapshot,true);
                if(after!=null)after.run();
            });
        });
    }
    void applyStoreSnapshot(StoreCatalogStore.StoreSnapshot snapshot,boolean refreshViewers){
        if(snapshot==null)return;
        storeSnapshot=snapshot;
        catalog=CommunityWeb.catalog(this);
        plugin.updateStoreRanks(this);
        if(!refreshViewers)return;
        for(Player viewer:Bukkit.getOnlinePlayers()){
            if(viewer.getOpenInventory().getTopInventory().getHolder(false) instanceof Page g && g.storePage){
                g.used=true;
                store(viewer,"",0);
            }
        }
    }
    Set<String> keys(String path){
        var section=config.getConfigurationSection(path);return section==null?Set.of():section.getKeys(false);
    }
    static Component text(String s){
        return LegacyComponentSerializer.legacyAmpersand().deserialize(s).decoration(TextDecoration.ITALIC,false);
    }
    private long lastSilentFailureLog;

    <T> void async(Player p,CompletionStage<T> task,Consumer<T> callback){
        task.whenComplete((value,error)->{
            if(!plugin.isEnabled())return;
            Bukkit.getScheduler().runTask(plugin,()->{
                if(!p.isOnline())return;
                if(error==null){callback.accept(value);return;}
                Throwable cause=error;while(cause instanceof CompletionException)cause=cause.getCause();
                if(cause instanceof Refused)p.sendMessage(SocialChat.frame(Component.text(cause.getMessage(),net.kyori.adventure.text.format.NamedTextColor.RED)));
                else{
                    plugin.getLogger().log(java.util.logging.Level.WARNING,"Community action failed",cause);
                    p.sendMessage(text("&c操作未完成，请核对记录后再试."));
                }
            });
        });
    }
    <T> void asyncSilent(Player p,CompletionStage<T> task,Consumer<T> callback){
        task.whenComplete((value,error)->{
            if(!plugin.isEnabled())return;
            Bukkit.getScheduler().runTask(plugin,()->{
                if(!p.isOnline())return;
                if(error==null){callback.accept(value);return;}
                Throwable cause=error;while(cause instanceof CompletionException)cause=cause.getCause();
                long now=System.currentTimeMillis();
                if(now-lastSilentFailureLog>=60_000L){
                    lastSilentFailureLog=now;
                    plugin.getLogger().log(java.util.logging.Level.WARNING,"Background community sync failed",cause);
                }
            });
        });
    }
    @EventHandler public void join(PlayerJoinEvent e){
        Player p=e.getPlayer();
        refresh(p,null);
        if(network!=null&&!network.node.equals("login")){
            Bukkit.getScheduler().runTaskLater(plugin,()->{if(p.isOnline())remindPending(p);},15L);
        }
    }
    void remindPending(Player p){
        String uid=p.getUniqueId().toString();
        db.tx(c->{
            List<String> reminders=new ArrayList<>();
            for(var row:rows(c,"""
                SELECT p.current_name FROM cct_friends f
                JOIN cct_players p ON p.player_uuid=UUID_TO_BIN(f.sender)
                WHERE (f.a=? OR f.b=?) AND f.state='pending' AND f.sender<>? AND f.expires_at>UTC_TIMESTAMP()
                ORDER BY f.expires_at DESC
                """,uid,uid,uid)){
                if(row[0]!=null&&!row[0].isBlank())reminders.add("@friend|"+row[0]);
            }
            for(var row:rows(c,"""
                SELECT g.name,COALESCE(p.current_name,'') FROM cct_group_requests r
                JOIN cct_groups g ON g.id=r.gid
                LEFT JOIN cct_players p ON p.player_uuid=UUID_TO_BIN(r.inviter)
                WHERE r.uid=? AND r.mode='invite' AND g.kind='guild' AND g.closing IS NULL AND r.expires>UTC_TIMESTAMP()
                  AND NOT EXISTS (SELECT 1 FROM cct_members m WHERE m.uid=? AND m.kind='guild' AND m.role<>'pending')
                ORDER BY r.expires DESC
                """,uid,uid)){
                if(row[0]!=null&&!row[0].isBlank())
                    reminders.add(row[1].isBlank()?"@guild|"+row[0]:"@guild|"+row[0]+"|"+row[1]);
            }
            if(!reminders.isEmpty()){
                update(c,"DELETE FROM cct_social_inbox WHERE uid=? AND (message LIKE '@friend|%' OR message LIKE '@guild|%')",uid);
            }
            return reminders;
        }).whenComplete((reminders,error)->{
            if(error!=null||reminders==null||reminders.isEmpty()||!plugin.isEnabled())return;
            Bukkit.getScheduler().runTask(plugin,()->{
                if(!p.isOnline())return;
                for(String raw:reminders)socialMessage(p,raw);
            });
        });
    }
    @EventHandler public void quit(PlayerQuitEvent e){var id=e.getPlayer().getUniqueId();profiles.remove(id);tags.remove(id);temporary.remove(id);summaries.remove(id);}
    @EventHandler(priority=EventPriority.MONITOR) public void worldChanged(PlayerChangedWorldEvent e){
        if(lobby)resendExperienceBarLater(e.getPlayer(),5L);
    }
    @EventHandler(priority=EventPriority.MONITOR) public void respawned(PlayerRespawnEvent e){
        if(lobby)resendExperienceBarLater(e.getPlayer(),5L);
    }
    void applyExperienceBar(Player p,String[] data){
        if(!lobby||data==null||data.length<3||!p.isOnline())return;
        float goal=Float.parseFloat(data[2]);
        float xp=Float.parseFloat(data[1]);
        float progress=goal>0f&&Float.isFinite(goal)&&Float.isFinite(xp)
            ?Math.clamp(xp/goal,0f,1f):0f;
        p.sendExperienceChange(progress,Integer.parseInt(data[0]));
    }
    private void resendExperienceBarLater(Player p,long delayTicks){
        UUID id=p.getUniqueId();
        Bukkit.getScheduler().runTaskLater(plugin,()->{
            if(!p.isOnline())return;
            var cached=profiles.get(id);
            if(cached!=null)applyExperienceBar(p,cached);
            else refresh(p,null);
        },delayTicks);
    }
    void refresh(Player p,Runnable done){
        UUID id=p.getUniqueId();String uid=id.toString();
        CompletionStage<String[]> task=db.tx(c->{
            var data=Arrays.copyOf(profile(c,uid),10);
            var guild=group(c,uid,"guild",false);
            data[4]=groups.suffix(guild);
            if(guild!=null){data[5]=guild[11];data[6]=guild[2];}
            data[7]=setting(c,uid,5)?"忙碌":"在线";
            data[9]=RankGate.membershipExpiry(c,uid);
            data[8]=one(c,"SELECT COUNT(*) FROM cct_members a JOIN cct_members b ON b.gid=a.gid WHERE a.kind='party' AND a.uid=? AND a.role<>'pending' AND b.role<>'pending'",uid);
            return data;
        });
        Consumer<String[]> apply=data->{
            profiles.put(id,data);temporary.put(id,data[3]);tags.put(id,data[4]);
            summaries.put(id,new Summary(data[0],data[1],Objects.requireNonNullElse(data[5],"无"),
                Objects.requireNonNullElse(data[6],"0"),data[7],data[8],data[9]));
            if(lobby){
                applyExperienceBar(p,data);
                resendExperienceBarLater(p,10L);
                resendExperienceBarLater(p,40L);
            }
            if(done!=null)done.run();
        };
        if(done==null)asyncSilent(p,task,apply);
        else async(p,task,apply);
    }
    void guildCreator(Player player,Runnable proceed){
        async(player,db.tx(c->RankGate.active(c,player.getUniqueId())),rank->{
            String effective=RankGate.highest(rank,titles.memberRank(player.getUniqueId()));
            if(RankGate.allows(effective,GUILD_RANK))proceed.run();
            else player.sendMessage(text("&c需要 "+RankGate.label(GUILD_RANK)+" &c及以上会员才能创建公会！"));
        });
    }
    void lore(Player p,List<Component> lines){
        var data=profiles.get(p.getUniqueId());
        lines.add(text("&7等级： &6"+(data==null?"…":data[0])));
        if(data!=null){
            lines.add(text(bar(data)));
            lines.add(text("&7"+progress(data)));
            lines.add(text("&7公会： "+(data[5]==null?"尚未加入":"&a"+data[5]+" &6等级 "+data[6])));
        }
    }
    static String bar(String[] data){
        long goal=Long.parseLong(data[2]),xp=Long.parseLong(data[1]);
        int filled=goal>0?(int)Math.clamp(xp*16/goal,0,16):0;
        return "&8[&a"+"■".repeat(filled)+"&7"+"■".repeat(16-filled)+"&8] "+(goal>0?"&b"+xp+" &7/ &b"+goal:"");
    }
    static String progress(String[] data){
        long goal=Long.parseLong(data[2]),xp=Long.parseLong(data[1]);
        return goal>0?"距下一级还需 &6"+Math.max(0L,goal-xp)+" &7经验":"当前经验 &6"+xp;
    }
    static String guildBar(int level,long totalXp){
        int clamped=Math.clamp(level,1,ProgressionFormula.GUILD_MAX_LEVEL);
        if(clamped>=ProgressionFormula.GUILD_MAX_LEVEL){
            return "&8[&a"+"■".repeat(16)+"&8] &b"+totalXp+" &7(已满级)";
        }
        long floor=ProgressionFormula.guildXpForLevel(clamped);
        long next=ProgressionFormula.guildXpForLevel(clamped+1);
        long span=Math.max(1L,next-floor);
        long inLvl=Math.max(0L,totalXp-floor);
        int filled=Math.clamp(inLvl*16/span,0,16);
        return "&8[&a"+"■".repeat(filled)+"&7"+"■".repeat(16-filled)+"&8] &b"+totalXp+" &7/ &b"+next;
    }
    static String guildProgress(int level,long totalXp){
        int clamped=Math.clamp(level,1,ProgressionFormula.GUILD_MAX_LEVEL);
        if(clamped>=ProgressionFormula.GUILD_MAX_LEVEL)return "已达到最高公会等级";
        long next=ProgressionFormula.guildXpForLevel(clamped+1);
        return "距下一级还需 &6"+Math.max(0L,next-totalXp)+" &7经验";
    }

    record Prompt(org.bukkit.inventory.view.AnvilView view,Consumer<String> submit){}
    final Map<UUID,Prompt> prompts=new HashMap<>();

    void input(Player p,String label,Consumer<String> submit){
        var view=MenuType.ANVIL.builder().title(text("&8"+label)).checkReachable(false).build(p);
        p.closeInventory();
        prompts.put(p.getUniqueId(),new Prompt(view,submit));
        view.open();
        if(p.getOpenInventory()!=view){prompts.remove(p.getUniqueId());return;}
        view.getTopInventory().setItem(0,SocialNav.item(Material.NAME_TAG," "));
        view.setMaximumRepairCost(Integer.MAX_VALUE);
        view.setRepairItemCountCost(0);
        view.setRepairCost(0);
    }
    @EventHandler(priority=EventPriority.HIGHEST) public void prepare(PrepareAnvilEvent e){
        var prompt=prompts.get(e.getView().getPlayer().getUniqueId());
        if(prompt==null||prompt.view()!=e.getView())return;
        e.setResult(SocialNav.item(Material.LIME_DYE,"确认输入","&e点击提交！"));
        e.getView().setRepairCost(0);
        e.getView().setRepairItemCountCost(0);
        Bukkit.getScheduler().runTask(plugin,()->{
            if(prompts.get(e.getView().getPlayer().getUniqueId())==prompt)prompt.view().setRepairCost(0);
        });
    }
    @EventHandler public void closed(InventoryCloseEvent e){
        var prompt=prompts.get(e.getPlayer().getUniqueId());
        if(prompt!=null&&prompt.view()==e.getView()){
            prompts.remove(e.getPlayer().getUniqueId());
            e.getInventory().clear();
        }
    }
    @EventHandler public void submit(InventoryClickEvent e){
        if(!(e.getWhoClicked() instanceof Player p))return;
        var prompt=prompts.get(p.getUniqueId());
        if(prompt==null||prompt.view()!=e.getView())return;
        e.setCancelled(true);
        if(e.getRawSlot()!=2||!e.isLeftClick())return;
        String value=Objects.toString(prompt.view().getRenameText(),"").strip();
        if(value.isBlank()||value.codePoints().anyMatch(Character::isISOControl))return;
        Bukkit.getScheduler().runTask(plugin,()->{
            if(prompts.get(p.getUniqueId())!=prompt||p.getOpenInventory()!=prompt.view())return;
            p.closeInventory();
            prompt.submit().accept(value);
        });
    }

    Page social(Player p,String title,int tab){
        Page g=new Page(p,title);
        g.inv.clear();g.buttons.clear();
        SocialNav.draw(g.inv,p,tab,(slot,command)->g.buttons.put(slot,()->p.performCommand("cct "+command)));
        heads.load(p,g.inv,2,p.getUniqueId(),p.getName());
        return g;
    }
    void confirmAction(Player p,String label,String cmd,String back,String detail){
        Page g=new Page(p,label);
        g.cmd(21,Material.LIME_CONCRETE,"确认"+label,cmd,detail,"","&e点击确认！");
        g.cmd(23,Material.RED_CONCRETE,"取消",back,"返回上一页");g.show();
    }
    String server(String id){
        return id==null?"离线":messages.raw("chat.servers."+id.toLowerCase(Locale.ROOT).replaceFirst("-[0-9]+$",""),"其他子服");
    }
    String ranked(String name,String rank,String exclusive){
        String prefix=exclusive==null?titles.prefixLegacy(rank).strip():exclusive.strip().replace('§','&');
        if(prefix.isBlank())prefix=RankGate.label(rank);
        return prefix+(prefix.replaceAll("(?i)&[0-9a-fklmnorx]","").isBlank()?"":" ")+name;
    }
    String coloredName(String name,String rank,String exclusive){
        String prefix=exclusive==null?titles.prefixLegacy(rank).strip():exclusive.strip().replace('§','&');
        if(prefix.isBlank())prefix=RankGate.label(rank);
        return SocialChat.coloredId(name,prefix);
    }
    void socialMessage(Player player,String raw){
        if(raw.startsWith("@gift|")){
            String senderName=raw.substring(6).strip();
            if(senderName.isEmpty())return;
            async(player,db.tx(c->SocialDirectory.read(c,List.of(senderName)).get(senderName)),profile->{
                String display=profile==null?"&f"+senderName:coloredName(profile.name(),profile.rank(),profile.exclusive());
                player.sendMessage(text("&d&l收到礼物  "+display+" &e赠送了你 &61 份神秘礼物 &7(内含 5 个赠礼神秘箱)&e，返回大厅即可自动到账开启！"));
            });
            return;
        }
        if(raw.startsWith("@travel|")){
            String[] parts=raw.split("[|]",-1);
            if(parts.length!=4)return;
            String from=server(parts[2]),to=server(parts[3]);
            async(player,db.tx(c->SocialDirectory.read(c,List.of(parts[1])).get(parts[1])),profile->{
                if(profile!=null)player.sendMessage(text("&9派对 > "+coloredName(profile.name(),profile.rank(),profile.exclusive())
                    +" &e从 &b"+from+" &e切换到了 &b"+to+"&e."));
            });
            return;
        }
        if (raw.startsWith("!guild") || raw.startsWith("!party")) {
            var directory = network == null || network.mentions == null
                ? PaperNetworkMentions.Directory.EMPTY : network.mentions.snapshot();
            player.sendMessage(SocialChat.channel(raw, directory));
            return;
        }
        String name=SocialChat.actor(raw);
        if(name.isEmpty()){player.sendMessage(SocialChat.message(raw));return;}
        async(player,db.tx(c->SocialDirectory.read(c,List.of(name)).get(name)),profile->
            player.sendMessage(SocialChat.message(raw,profile==null?null:text(coloredName(profile.name(),profile.rank(),profile.exclusive())))));
    }
    List<String[]> decorate(List<String[]> rows){
        var out=new ArrayList<String[]>();
        for(var row:rows){
            String[] r=Arrays.copyOf(row,12);
            String name=SocialDirectory.target(row);
            r[10]=ranked(name,row[4],row[10]);
            if(r[8]!=null)r[8]=server(r[8]);
            if(r[2].startsWith("friends ")&&!Set.of("待处理申请","已申请").contains(r[1]))r[1]=r[8]==null?"离线":r[8];
            out.add(r);
        }
        return out;
    }
    void person(Page g,int slot,String[] r,Runnable action){
        String name=SocialDirectory.target(r);
        var lore=new ArrayList<String>();
        lore.add("CCTStudio 等级： &6"+r[5]);
        lore.add("公会： &b"+(r[6]==null?"无":r[6]));
        if(!r[2].startsWith("friends "))lore.add("职位： &e"+r[1]);
        else{
            if(r[0].startsWith("★ "))lore.add("&e★ 特别关注");
            if(r[0].contains(" · "))lore.add("备注： &f"+r[0].substring(r[0].indexOf(" · ")+3));
            if(Set.of("待处理申请","已申请").contains(r[1]))lore.add("好友申请： &e"+(r[1].equals("已申请")?"等待对方接受":"等待你处理"));
        }
        lore.add("");lore.add(r[8]!=null?"在线状态： "+(Boolean.parseBoolean(r[11])?"&6忙碌":"&b在线")+" &7("+r[8]+")":r[9]==null?"在线状态： &7离线":"最后一次上线： &b"+r[9]);
        lore.add("");lore.add("&e点击查看！");
        g.put(slot,Material.PLAYER_HEAD,r[10],action,lore.toArray(String[]::new));
        heads.load(g.p,g.inv,slot,UUID.fromString(r[3]),name);
    }
    void pages(Page g,int page,int count,int size,java.util.function.IntConsumer open){
        int total=(count+size-1)/size;
        if(page>0)g.put(9,Material.ARROW,"上一页",()->open.accept(page-1),"第 "+page+" / "+total+" 页");
        if(page+1<total)g.put(17,Material.ARROW,"下一页",()->open.accept(page+1),"第 "+(page+2)+" / "+total+" 页");
    }
    void friends(Player p,List<String[]> all,int filter,String query,int page){
        String[] labels={"全部好友","在线好友","特别关注","收到的申请","已发出的申请"};
        var data=SocialRows.friends(all,filter,query);
        Page g=social(p,filter==3?"收到的好友申请":filter==4?"已发出的好友申请":"好友",1);
        g.ask(18,Material.WRITABLE_BOOK,"添加好友","friends add","玩家名");
        g.cmd(19,Material.BARRIER,"黑名单","friends blocked","&e点击查看屏蔽的玩家！");
        g.put(21,Material.BOOK,"已发出的申请",()->friends(p,all,4,"",0),"&e点击查看或撤回！");
        g.put(20,Material.PAPER,"好友申请",()->friends(p,all,3,"",0),
            "待处理： &e"+SocialRows.friends(all,3,"").size(),"&e点击查看！");
        int next=filter>=2?0:filter+1;
        g.put(25,Material.HOPPER,"筛选好友",()->friends(p,all,next,query,0),
            "正在显示： &f"+labels[filter],"&e点击切换至"+labels[next]);
        g.put(26,Material.OAK_SIGN,"搜索玩家",()->input(p,"搜索玩家或备注",q->friends(p,all,0,q,0)),
            "按名字或备注查找好友","","&e点击搜索！");
        if(!query.isBlank()||filter!=0)g.put(24,Material.MILK_BUCKET,"清除筛选",()->friends(p,all,0,"",0));
        for(int i=page*27;i<Math.min(data.size(),(page+1)*27);i++){
            String[] row=data.get(i);
            person(g,27+i%27,row,()->p.performCommand("cct "+row[2]));
        }
        if(data.isEmpty()){
            if(filter>=3)g.put(40,Material.MAP,"暂无申请",()->friends(p,all,0,"",0),"&e点击返回好友列表！");
            else g.ask(40,Material.MAP,filter==0&&query.isEmpty()?"还没有好友":"未找到匹配的玩家","friends add","玩家名");
        }
        pages(g,page,data.size(),27,n->friends(p,all,filter,query,n));g.show();
    }
    static String[] card(java.sql.Connection c,String other)throws java.sql.SQLException{
        var found=rows(c,"""
            SELECT BIN_TO_UUID(p.player_uuid),p.current_name,COALESCE(l.lvl,1),COALESCE(o.node,'离线'),g.name,g.lvl
            FROM cct_players p LEFT JOIN cct_levels l ON l.uid=BIN_TO_UUID(p.player_uuid)
            LEFT JOIN cct_presence o ON o.uid=BIN_TO_UUID(p.player_uuid) AND o.public_name=p.current_name
                AND o.updated>UTC_TIMESTAMP()-INTERVAL 30 SECOND
                AND NOT EXISTS(SELECT 1 FROM cct_social_preferences v WHERE v.uid=o.uid AND v.setting_id=3 AND v.setting_value=1)
            LEFT JOIN cct_members m ON m.uid=BIN_TO_UUID(p.player_uuid) AND m.kind='guild' AND m.role<>'pending'
            LEFT JOIN cct_groups g ON g.id=m.gid
            WHERE p.player_uuid=UUID_TO_BIN(?)
            """,other);
        check(!found.isEmpty(),"找不到该玩家");
        var row=Arrays.copyOf(found.getFirst(),12);
        row[11]=RankGate.membershipExpiry(c,other);
        row[10]=RankGate.active(c,UUID.fromString(other));
        var profile=SocialDirectory.read(c,List.of(row[1])).get(row[1]);
        row[8]=Boolean.toString(profile.busy());row[9]=profile.age();row[7]=profile.exclusive();row[6]=profile.rank();row[3]=Objects.requireNonNullElse(profile.server(),"离线");
        return row;
    }
    static String[] guildCard(java.sql.Connection c,String uid,String name)throws java.sql.SQLException{
        String guild=name.isBlank()?one(c,"SELECT g.name FROM cct_groups g JOIN cct_members m ON m.gid=g.id WHERE m.uid=? AND m.kind='guild' AND m.role<>'pending'",uid):name;
        var data=rows(c,"""
            SELECT g.name,g.lvl,g.guild_xp,g.tag,g.mode,g.listed,p.current_name,
            (SELECT COUNT(*) FROM cct_members m WHERE m.gid=g.id AND m.role<>'pending'),
            (SELECT COUNT(*) FROM cct_members m JOIN cct_presence o ON o.uid=m.uid JOIN cct_players q ON q.player_uuid=UUID_TO_BIN(m.uid)
              WHERE m.gid=g.id AND m.role<>'pending' AND o.node<>'login' AND o.public_name=q.current_name AND o.updated>UTC_TIMESTAMP()-INTERVAL 30 SECOND
              AND NOT EXISTS(SELECT 1 FROM cct_social_preferences v WHERE v.uid=m.uid AND v.setting_id=3 AND v.setting_value=1)),
            (SELECT gid FROM cct_members WHERE uid=? AND kind='guild'),g.id
            FROM cct_groups g JOIN cct_members chief ON chief.gid=g.id AND chief.role='leader'
            JOIN cct_players p ON p.player_uuid=UUID_TO_BIN(chief.uid)
            WHERE g.kind='guild' AND g.name=? AND g.mode<>'pending' AND g.closing IS NULL
            """,uid,guild);
        check(!data.isEmpty(),"未找到公会.");return data.getFirst();
    }
    void guildInfo(Player viewer,String name){
        String uid=viewer.getUniqueId().toString();
        async(viewer,db.tx(c->guildCard(c,uid,name)),r->{
            Page g=social(viewer,"公会资料",3);
            String mode=switch(r[4]){case "open"->"自由加入";case "apply"->"申请加入";default->"仅限邀请";};
            int gLvl=Integer.parseInt(r[1]);
            long gXp=Long.parseLong(r[2]);
            g.inv.setItem(22,SocialNav.item(Material.SHIELD,"&b"+r[0],"会长： &b"+r[6],
                "公会等级： &6"+gLvl,guildBar(gLvl,gXp),guildProgress(gLvl,gXp),
                "公会简称： &e"+(r[3].isBlank()?"无":"["+r[3]+"]"),
                "公会人数： &b"+r[7]+" &7/ "+groups.caps.get(gLvl-1),"在线人数： &a"+r[8],"加入方式： &e"+mode));
            if(r[10].equals(r[9]))g.cmd(31,Material.BOOK,"查看成员","guild");
            else if(r[9]==null&&yes(r[5])&&!r[4].equals("invite"))g.cmd(31,Material.LIME_DYE,mode,"guild join "+r[0]);
            g.cmd(49,Material.ARROW,"返回公会菜单","guild");g.show();
        });
    }
    void showCard(Page g,String[] data,String role){
        String status=data[3].equals("离线")?"&7离线":(Boolean.parseBoolean(data[8])?"&6忙碌":"&b在线")+" &7("+server(data[3])+")";
        List<String> lore=new ArrayList<>(List.of("CCTStudio 等级： &6"+data[2],"在线状态： "+status,
            "公会： &b"+Objects.requireNonNullElse(data[4],"无")));
        String tier=SocialDirectory.highest(data[10],titles.memberRank(UUID.fromString(data[0])));
        lore.add("Rank： "+titles.rankLabel(tier));
        lore.add("会员到期： &f"+data[11]);
        if(data[3].equals("离线")&&data[9]!=null)lore.add("最后一次上线： &b"+data[9]);
        if(Set.of("已申请","待处理申请").contains(role))
            lore.add("好友申请： &e"+(role.equals("已申请")?"等待对方接受":"等待你处理"));
        else lore.add("身份： &e"+role);
        if(data[4]!=null){
            lore.add("");lore.add("&e点击查看公会资料！");
            g.buttons.put(22,()->guildInfo(g.p,data[4]));
            g.put(26,Material.SHIELD,"公会资料",()->guildInfo(g.p,data[4]),"公会： &b"+data[4],"","&e点击查看！");
        }
        String display=ranked(data[1],data[6],data[7]);
        if(!g.p.getUniqueId().toString().equalsIgnoreCase(data[0])
                && Bukkit.getPluginManager().isPluginEnabled("PlayerReport")
                && data[1]!=null && !data[1].isBlank() && data[1].chars().noneMatch(Character::isWhitespace)){
            UUID targetId=UUID.fromString(data[0]);
            String targetName=data[1];
            g.put(18,Material.BELL,"&c举报玩家",()->reportMenu(g.p,targetId,targetName,display),
                "玩家： "+display,"","&e点击选择举报原因！");
        }
        var icon=SocialNav.item(Material.PLAYER_HEAD,display,lore.toArray(String[]::new));
        g.inv.setItem(22,icon);heads.load(g.p,g.inv,22,UUID.fromString(data[0]),data[1]);
    }
    static List<String> defaultReportReasons(){
        return List.of("作弊/外挂","恶意刷屏","辱骂/骚扰","恶意破坏","利用漏洞","不当建筑/内容","其他问题");
    }
    static String sanitizeReportReason(String raw){
        if(raw==null)return "";
        String cleaned=raw.replaceAll("[\\p{Cntrl}]+"," ").replaceAll("\\s+"," ").strip();
        return cleaned.length()>80?cleaned.substring(0,80).strip():cleaned;
    }
    static Material reportReasonIcon(String reason){
        if(reason.contains("作弊")||reason.contains("外挂"))return Material.IRON_SWORD;
        if(reason.contains("刷屏"))return Material.PAPER;
        if(reason.contains("辱骂")||reason.contains("骚扰"))return Material.WRITABLE_BOOK;
        if(reason.contains("破坏"))return Material.TNT;
        if(reason.contains("漏洞"))return Material.REDSTONE;
        if(reason.contains("建筑")||reason.contains("内容"))return Material.BRICKS;
        return Material.BELL;
    }
    void reportMenu(Player p,UUID targetId,String targetName,String display){
        var reportPlugin=Bukkit.getPluginManager().getPlugin("PlayerReport");
        if(reportPlugin==null||!reportPlugin.isEnabled()){
            p.sendMessage(text("&c举报功能暂不可用."));
            return;
        }
        List<String> configured=reportPlugin.getConfig().getStringList("reporting.predefinedReasons").stream()
            .map(CommunityMenus::sanitizeReportReason).filter(s->!s.isEmpty()).toList();
        List<String> reasons=configured.isEmpty()?defaultReportReasons():configured;
        String mode=Objects.requireNonNullElse(reportPlugin.getConfig().getString("reporting.reasonMode"),"BOTH").trim();
        boolean allowCustom=!"PREDEFINED".equalsIgnoreCase(mode);
        int limit=allowCustom?14:15;
        List<String> visible=reasons.size()>limit?reasons.subList(0,limit):reasons;
        int total=visible.size()+(allowCustom?1:0);
        int[] slots=shopSlots(new int[total]);
        Page g=new Page(p,"举报玩家");
        var head=SocialNav.item(Material.PLAYER_HEAD,display,"&7请选择举报原因","","&7选定后将进入提交确认");
        g.inv.setItem(4,head);heads.load(p,g.inv,4,targetId,targetName);
        for(int i=0;i<visible.size();i++){
            String reason=visible.get(i);
            g.put(slots[i],reportReasonIcon(reason),"&e"+reason,
                ()->reportConfirm(p,targetId,targetName,display,reason),
                "举报对象： "+display,"","&e点击选择此原因！");
        }
        if(allowCustom){
            g.put(slots[visible.size()],Material.OAK_SIGN,"&b自定义原因",
                ()->input(p,"输入举报原因",raw->{
                    String cleaned=sanitizeReportReason(raw);
                    if(cleaned.isEmpty()){
                        p.sendMessage(text("&e请输入有效的举报原因."));
                        return;
                    }
                    reportConfirm(p,targetId,targetName,display,cleaned);
                }),
                "输入具体的举报说明","","&e点击输入原因！");
        }
        g.cmd(49,Material.ARROW,"返回玩家资料","friends view "+targetName);
        g.show();
    }
    void reportConfirm(Player p,UUID targetId,String targetName,String display,String reason){
        Page g=new Page(p,"确认举报");
        var head=SocialNav.item(Material.PLAYER_HEAD,display,
            "举报原因： &e"+reason,"","&7提交后将由工作人员审核处理");
        g.inv.setItem(22,head);heads.load(p,g.inv,22,targetId,targetName);
        g.put(21,Material.LIME_CONCRETE,"&a确认提交",()->{
            if(!p.performCommand("playerreport:report "+targetName+" "+reason)){
                p.sendMessage(text("&c暂时无法提交举报，请稍后重试."));
            }
        },"举报对象： "+display,"举报原因： &e"+reason,"","&e点击确认提交！");
        g.put(23,Material.RED_CONCRETE,"&c取消",()->reportMenu(p,targetId,targetName,display),
            "返回重新选择举报原因");
        g.put(49,Material.ARROW,"返回选择原因",()->reportMenu(p,targetId,targetName,display));
        g.show();
    }
    static List<String[]> inviteCandidates(java.sql.Connection c,String uid,String kind)throws java.sql.SQLException{
        if("guild".equals(kind)){
            String myGid=one(c,"SELECT gid FROM cct_members WHERE uid=? AND kind='guild' AND role<>'pending'",uid);
            return SocialDirectory.enrich(c,rows(c,"""
                SELECT p.current_name,'好友',CONCAT('friends view ',p.current_name),BIN_TO_UUID(p.player_uuid)
                FROM cct_friends f JOIN cct_players p ON p.player_uuid=UUID_TO_BIN(IF(f.a=?,f.b,f.a))
                WHERE (f.a=? OR f.b=?) AND f.state='friends'
                  AND (? IS NULL OR NOT EXISTS(SELECT 1 FROM cct_members m WHERE m.uid=BIN_TO_UUID(p.player_uuid) AND m.kind='guild' AND m.gid=?))
                  AND NOT EXISTS(SELECT 1 FROM cct_social_notes n WHERE n.blocked AND
                      ((n.uid=f.a AND n.other_id=f.b) OR (n.uid=f.b AND n.other_id=f.a)))
                ORDER BY p.current_name
                """,uid,uid,uid,myGid,myGid));
        }
        return SocialDirectory.enrich(c,rows(c,"""
            SELECT p.current_name,'好友',CONCAT('friends view ',p.current_name),BIN_TO_UUID(p.player_uuid)
            FROM cct_friends f JOIN cct_players p ON p.player_uuid=UUID_TO_BIN(IF(f.a=?,f.b,f.a))
            WHERE (f.a=? OR f.b=?) AND f.state='friends'
              AND NOT EXISTS(SELECT 1 FROM cct_members m WHERE m.uid=BIN_TO_UUID(p.player_uuid) AND m.kind=?)
              AND NOT EXISTS(SELECT 1 FROM cct_social_notes n WHERE n.blocked AND
                  ((n.uid=f.a AND n.other_id=f.b) OR (n.uid=f.b AND n.other_id=f.a)))
            ORDER BY p.current_name
            """,uid,uid,uid,kind));
    }
    void invites(Player p,String kind){
        async(p,db.tx(c->inviteCandidates(c,p.getUniqueId().toString(),kind)),rows->{
            var data=decorate(rows);
            data.sort(Comparator.comparing(r->r[8]==null));
            invitePage(p,kind,data,0);
        });
    }
    void invitePage(Player p,String kind,List<String[]> data,int page){
        boolean guild=kind.equals("guild");
        Page g=social(p,guild?"邀请加入公会":"邀请加入派对",guild?3:2);
        g.cmd(18,Material.ARROW,"返回"+(guild?"公会":"派对"),kind);
        g.ask(26,Material.OAK_SIGN,"输入玩家名",kind+" invite","玩家名");
        g.put(22,Material.WRITABLE_BOOK,"邀请好友",()->invites(p,kind),
            "点击下方好友头像发送邀请","也可以输入其他玩家的名字","","&e点击刷新！");
        for(int i=page*27;i<Math.min(data.size(),page*27+27);i++){
            String[] row=data.get(i);
            String name=SocialDirectory.target(row);
            int slot=27+i%27;
            g.cmd(slot,Material.PLAYER_HEAD,row[10],kind+" invite "+name,
                row[8]==null?"离线":"在线 &b"+row[8],"","&e点击邀请加入"+(guild?"公会":"派对")+"！");
            heads.load(p,g.inv,slot,UUID.fromString(row[3]),name);
        }
        pages(g,page,data.size(),27,n->invitePage(p,kind,data,n));
        g.show();
    }
    void friendMenu(Player p,String[] card,String state,boolean guildInvite){
        String name=card[1];
        Page g=social(p,"玩家资料",1);
        showCard(g,card,state);
        if(state.equals("待处理申请")){
            g.cmd(30,Material.LIME_DYE,"接受申请","friends accept "+name,name);
            g.cmd(32,Material.RED_DYE,"拒绝申请","friends deny "+name,name);
        }else if(state.equals("已申请")){
            g.cmd(31,Material.RED_DYE,"撤回申请","friends deny "+name,name);
        }else{
            g.cmd(20,Material.NETHER_STAR,"切换特别关注","friends favorite "+name,name);
            g.ask(21,Material.NAME_TAG,"设置备注","friends note "+name,"备注");
            if(guildInvite)g.cmd(25,Material.BEACON,"邀请加入公会","guild invite "+name,name);
            g.cmd(31,Material.FIREWORK_ROCKET,"邀请组队","party invite "+name,name);
            g.cmd(23,Material.ENDER_PEARL,"前往好友所在子服","friends jump "+name,name);
            g.cmd(24,Material.PAPER,"清除备注","friends note "+name,name);
            g.danger(30,Material.IRON_BARS,"屏蔽玩家","friends block "+name,"friends","屏蔽 "+name+" 将同时删除好友关系");
            g.danger(32,Material.BARRIER,"删除好友","friends remove "+name,"friends",name);
            g.inv.setItem(40,StoreIconHelper.createIconItem(
                StoreIconHelper.GIFT_HEAD_ICON,
                "&d赠送神秘礼物",
                List.of("向 " + name + " 赠送 1 份神秘礼物", "对方将获得 5 个随机 1~5 星赠礼神秘箱", "支持在线与离线好友", "", "&e点击赠送！")
            ));
            g.buttons.put(40,()->giftMenu.openByName(p,name));
        }
        g.cmd(49,Material.ARROW,"返回好友列表","friends");g.show();
    }
    class Page implements InventoryHolder {
        final Player p;
        final Inventory inv;
        final Map<Integer,Runnable> buttons=new HashMap<>();
        boolean used;
        boolean storePage;
        Page(Player p,String title){
            this.p=p;inv=Bukkit.createInventory(this,54,text("&8"+title));
            put(8,Material.BARRIER,"&4关闭窗口",p::closeInventory);
            put(49,Material.ARROW,"返回个人档案",()->p.performCommand("cct"));
        }
        public Inventory getInventory(){return inv;}
        void put(int i,Material mat,String name,Runnable action,String... lore){
            if(i<0||i>=54)return;
            inv.setItem(i,SocialNav.item(mat,name,lore));buttons.put(i,action);
        }
        void ask(int slot,Material icon,String title,String prefix,String label){
            put(slot,icon,title,()->input(p,label,s->p.performCommand("cct "+prefix+" "+s)),"&e点击输入"+label+"！");
        }
        void danger(int slot,Material icon,String title,String command,String back,String detail){
            put(slot,icon,"&c"+title,()->confirmAction(p,title,command,back,detail),detail,"","&e点击查看确认信息！");
        }
        void cmd(int slot,Material icon,String title,String cmd,String... lore){
            put(slot,icon,title,()->p.performCommand("cct "+cmd),lore);
        }
        void show(){p.openInventory(inv);}
    }
    @EventHandler public void click(InventoryClickEvent e){
        if(!(e.getView().getTopInventory().getHolder(false) instanceof Page g))return;
        e.setCancelled(true);
        var action=g.buttons.get(e.getRawSlot());
        if(g.used||g.p!=e.getWhoClicked()||action==null||!e.isLeftClick())return;
        g.used=true;
        Bukkit.getScheduler().runTask(plugin,()->{
            if(g.p.getOpenInventory().getTopInventory()!=g.inv)return;
            g.p.closeInventory();action.run();
        });
    }
    @EventHandler public void onWorldLoad(org.bukkit.event.world.WorldLoadEvent e){
        if(lobby)disableLocatorBar(e.getWorld());
    }
    @SuppressWarnings("unchecked")
    private static void disableLocatorBar(org.bukkit.World world){
        if(world==null)return;
        try{
            org.bukkit.GameRule<Boolean> rule=null;
            try{
                Object field=org.bukkit.GameRule.class.getField("LOCATOR_BAR").get(null);
                if(field instanceof org.bukkit.GameRule<?> gr)rule=(org.bukkit.GameRule<Boolean>)gr;
            }catch(ReflectiveOperationException ignored){}
            if(rule==null){
                org.bukkit.GameRule<?> byName=org.bukkit.GameRule.getByName("locator_bar");
                if(byName==null)byName=org.bukkit.GameRule.getByName("locatorBar");
                if(byName!=null&&byName.getType()==Boolean.class)rule=(org.bukkit.GameRule<Boolean>)byName;
            }
            if(rule!=null&&!Boolean.FALSE.equals(world.getGameRuleValue(rule))){
                world.setGameRule(rule,Boolean.FALSE);
            }
        }catch(Throwable ignored){}
    }
    @EventHandler public void drag(InventoryDragEvent e){
        if(e.getView().getTopInventory().getHolder(false) instanceof Page||prompts.containsKey(e.getWhoClicked().getUniqueId()))e.setCancelled(true);
    }
    static List<String> buildProductLore(String playerName, StoreCatalogStore.StoreProduct prod) {
        var lore = new ArrayList<String>();
        for (String line : prod.description()) {
            lore.add(line.startsWith("&") ? line : "&7" + line);
        }
        String type = prod.type();
        if ("PREFIX".equals(type)) {
            lore.add("&7佩戴预览： " + prod.value() + " &f" + playerName);
        } else if ("SUFFIX".equals(type)) {
            lore.add("&7佩戴预览： &f" + playerName + " " + prod.value());
        } else {
            String display = switch (type) {
                case "MYSTERY_DUST" -> prod.value() + " 神秘之尘";
                case "MYSTERY_GIFT" -> prod.value() + " 个神秘礼物";
                case "MYSTERY_BOX" -> prod.value() + " 个" + StoreCatalogStore.boxTypeLabel(prod.boxType());
                case "SURVIVAL_COINS" -> prod.value() + " 生存金币";
                default -> prod.value();
            };
            lore.add("&7发放内容： &e" + display);
            if (Set.of("MYSTERY_BOX", "MYSTERY_DUST", "MYSTERY_GIFT").contains(type)) {
                lore.add("&b购买后在大厅直接自动到账");
            } else if ("SURVIVAL_COINS".equals(type)) {
                lore.add("&b购买后自动直发到账");
            }
        }
        lore.add("");
        lore.add("&7价格： &6" + prod.price() + " 点券");
        lore.add(prod.allowTemporary() ? "&a支持限时点券" : "&7仅限普通点券");
        if (prod.weeklyGroup() != null && prod.weeklyLimit() > 0) {
            lore.add("&7每周限购： &e" + prod.weeklyLimit());
        }
        if (!"default".equals(prod.requiredRank())) {
            lore.add("&7需要： " + RankGate.label(prod.requiredRank()));
        }
        lore.add("");
        lore.add("&e点击查看购买详情！");
        return lore;
    }

    static List<String> buildConfirmLore(StoreCatalogStore.StoreProduct prod, Purchase item) {
        var lore = new ArrayList<String>();
        if (prod != null) {
            for (String line : prod.description()) {
                lore.add(line.startsWith("&") ? line : "&7" + line);
            }
        }
        if (Set.of("MYSTERY_BOX", "MYSTERY_DUST", "MYSTERY_GIFT").contains(item.type())) {
            lore.add("&b购买后在大厅直接自动发放到账，无需手动领取");
        } else if (Set.of("PREFIX", "SUFFIX").contains(item.type())) {
            lore.add("&b购买后可在称号库中随时佩戴");
        }
        lore.add("");
        lore.add("&7价格： &6" + item.price() + " 点券");
        lore.add(item.temp() ? "&a支持限时点券" : "&7仅限普通点券");
        if (item.weeklyGroup() != null && item.weeklyLimit() > 0) {
            lore.add("&7周限购： 每周最多 &e" + item.weeklyLimit() + " &7（本次占 " + item.weeklyUnits() + "）");
        }
        if (!item.requiredRank().equals("default")) {
            lore.add("&7需要： " + RankGate.label(item.requiredRank()));
        }
        lore.add("");
        lore.add("&e点击确认购买！");
        return lore;
    }

    void confirm(Player p, String label, Purchase item) {
        confirm(p, label, null, item, -1L);
    }

    void confirm(Player p, StoreCatalogStore.StoreProduct prod, Purchase item, long snapshotVersion) {
        confirm(p, prod.name(), prod, item, snapshotVersion);
    }

    private void confirm(Player p, String label, StoreCatalogStore.StoreProduct prod, Purchase item, long snapshotVersion) {
        Page g = new Page(p, "确认购买");
        g.storePage = true;
        var cfgVersion = config;
        var lore = buildConfirmLore(prod, item);
        java.util.function.BooleanSupplier stillValid = snapshotVersion >= 0
            ? () -> storeSnapshot.version() == snapshotVersion
            : () -> cfgVersion == config;
        g.put(21, Material.LIME_CONCRETE, "确认购买 " + label, () -> async(p, db.buy(item, stillValid), s -> {
            p.sendMessage(text("&e" + s));
            refresh(p, null);
            if (Set.of("PREFIX", "SUFFIX").contains(item.type())) plugin.refreshTitles(p.getUniqueId());
            if (mailed(item) && mailbox != null) mailbox.triggerPoll();
        }), lore.toArray(String[]::new));
        g.put(23, Material.RED_CONCRETE, "取消", p::closeInventory);
        g.show();
    }
    Material icon(String base) {
        Material icon=Material.matchMaterial(config.getString(base+"icon",config.getString(base+"material","NAME_TAG")));
        return icon==null||!icon.isItem()||icon.isAir()?Material.NAME_TAG:icon;
    }
    String requiredRank(String base){
        return RankGate.normalize(config.getString(base+"required-rank","default"));
    }
    static int shopSlot(int index,int count){
        int length=Math.min(5,count-index/5*5);
        int row=count<=5?2:count<=10?2:1;
        return (row+index/5)*9+4+2*(index%5)-length+1;
    }
    static int[] shopSlots(int[] requested) {
        int[] slots = new int[requested.length];
        boolean[] used = new boolean[45];
        // 先保留所有明确指定的位置，再分配自动位置。
        for (int i=0; i<slots.length; i++) {
            int slot = requested[i];
            if (slot>=9 && slot<45 && !used[slot]) {
                slots[i]=slot;
                used[slot]=true;
            }
        }
        for (int i=0; i<slots.length; i++) {
            if (slots[i]!=0) continue;
            int slot = -1;
            if (slots.length <= 20) {
                int candidate = shopSlot(i, slots.length);
                if (candidate >= 9 && candidate < 45 && !used[candidate]) slot = candidate;
            }
            if (slot < 0) {
                for (int s = 9; s < 45; s++) {
                    if (!used[s]) { slot = s; break; }
                }
            }
            if (slot >= 9 && slot < 45) {
                slots[i] = slot;
                used[slot] = true;
            }
        }
        return slots;
    }
    void store(Player p,String section,int page){
        StoreCatalogStore.StoreSnapshot snap=storeSnapshot;
        boolean home=section.isEmpty();
        StoreCatalogStore.StoreSection activeSection=home?null:snap.section(section);
        Page g=new Page(p,home?"点券商店":(activeSection==null?"点券商店":activeSection.name()));
        g.storePage=true;
        g.inv.clear();g.buttons.clear();
        for(int i=0;i<9;i++){
            g.inv.setItem(i,SocialNav.item(i==3||i==5?Material.YELLOW_STAINED_GLASS_PANE:Material.BLACK_STAINED_GLASS_PANE," "));
            g.inv.setItem(45+i,SocialNav.item(Material.BLACK_STAINED_GLASS_PANE," "));
        }
        int perPage=36;
        if(home){
            List<StoreCatalogStore.StoreSection> sections=snap.visibleSections();
            int count=Math.clamp(sections.size()-page*perPage,0,perPage);
            int[] requested=new int[count];
            for(int i=0;i<count;i++)requested[i]=sections.get(page*perPage+i).slot();
            int[] slots=shopSlots(requested);
            for(int i=0;i<count;i++){
                int slot=slots[i];
                if(slot<9||slot>=45)continue;
                StoreCatalogStore.StoreSection sec=sections.get(page*perPage+i);
                var lore=new ArrayList<String>();
                if(sec.description().isEmpty()){
                    lore.add(sec.isMembership()?"&7查看会员权益、开通或续费":"&7点击浏览专区商品");
                }else{
                    for(String line:sec.description())lore.add(line.startsWith("&")?line:"&7"+line);
                }
                lore.add("");
                lore.add("&e点击进入！");
                g.inv.setItem(slot,StoreIconHelper.createIconItem(sec.icon(),"&6"+sec.name(),lore));
                g.buttons.put(slot,()->{if(sec.isMembership())p.performCommand("cct vip");else store(p,sec.id(),0);});
            }
            if(count==0)g.put(22,Material.MAP,"暂无上架商品",p::closeInventory);
            if(page>0)g.put(45,Material.ARROW,"上一页",()->store(p,section,page-1));
            if(sections.size()>(page+1)*perPage)g.put(53,Material.ARROW,"下一页",()->store(p,section,page+1));
        }else{
            List<StoreCatalogStore.StoreProduct> prods=activeSection==null?List.of():snap.productsOf(section,false);
            int count=Math.clamp(prods.size()-page*perPage,0,perPage);
            int[] requested=new int[count];
            for(int i=0;i<count;i++)requested[i]=prods.get(page*perPage+i).slot();
            int[] slots=shopSlots(requested);
            long snapVersion=snap.version();
            for(int i=0;i<count;i++){
                int slot=slots[i];
                if(slot<9||slot>=45)continue;
                StoreCatalogStore.StoreProduct prod=prods.get(page*perPage+i);
                if(!prod.validForSale())continue;
                var item=new Purchase(
                    UUID.randomUUID(),p.getUniqueId(),prod.sku(),prod.price(),
                    prod.allowTemporary(),prod.type(),prod.value(),prod.requiredRank(),
                    prod.boxType(),prod.paymentPolicy(),
                    prod.weeklyGroup(),prod.weeklyLimit(),
                    prod.weeklyUnits(),progression.ruleVersion,null
                );
                var lore=buildProductLore(p.getName(),prod);
                g.inv.setItem(slot,StoreIconHelper.createIconItem(prod.icon(),prod.name(),lore));
                g.buttons.put(slot,()->confirm(p,prod,item,snapVersion));
            }
            if(count==0)g.put(22,Material.MAP,"暂无上架商品",p::closeInventory);
            if(page>0)g.put(45,Material.ARROW,"上一页",()->store(p,section,page-1));
            if(prods.size()>(page+1)*perPage)g.put(53,Material.ARROW,"下一页",()->store(p,section,page+1));
        }
        if(p.hasPermission("cctsystem.admin")){
            g.put(46,Material.WRITABLE_BOOK,"&6商店管理",()->{
                if(home)storeEditor.openHome(p);
                else storeEditor.openSectionProducts(p,section,0);
            },"管理商店专区与商品","","&e点击打开！");
        }
        g.cmd(49,Material.ARROW,home?"返回个人档案":"返回商店",home?"me":"store");
        g.put(52,Material.BARRIER,"&c关闭",p::closeInventory);
        balance(g,"…","…","");
        g.show();
        var provider=db.runtime.providers().find(cn.cctstudio.cctsystem.points.PointsServiceProvider.KEY);
        var normal=provider.map(s->s.balance(p.getUniqueId()).thenApply(String::valueOf).exceptionally(e->"暂不可用"))
            .orElseGet(()->CompletableFuture.completedFuture("暂不可用"));
        async(p,db.tx(c->rows(c,"SELECT COALESCE(SUM(available),0),DATE_FORMAT(DATE_ADD(MIN(expires),INTERVAL 8 HOUR),'%m-%d %H:%i') FROM cct_tickets WHERE uid=? AND expires>UTC_TIMESTAMP(3) AND available>0",p.getUniqueId()).getFirst())
            .thenCombine(normal,(t,n)->new String[]{n,t[0],t[1]}),v->{
                if(p.getOpenInventory().getTopInventory()==g.inv)balance(g,v[0],v[1],v[2]);
            });
    }
    void balance(Page g,String normal,String temp,String expiry){
        var head=SocialNav.item(Material.PLAYER_HEAD,"&a我的点券","普通点券： &6"+normal,"限时点券： &b"+temp,
            expiry==null||expiry.isBlank()?"":"最近到期： &e"+expiry,"","&7支持限时点券的商品优先使用即将到期的点券");
        SocialNav.head(head,g.p.getUniqueId(),g.p.getName());
        g.inv.setItem(4,head);
        heads.load(g.p,g.inv,4,g.p.getUniqueId(),g.p.getName());
    }
    void list(Player p,String title,List<String[]> data,int page){
        int tab=switch(title){case "隐私设置"->4;case "黑名单"->1;case "派对邀请"->2;case "限时点券"->0;default->3;};
        Page g=social(p,title,tab);
        for(int i=page*27;i<Math.min(data.size(),page*27+27);i++){
            var row=data.get(i);
            Material icon=switch(title){
                case "隐私设置"->row[1].equals("已开启")?Material.LIME_DYE:Material.GRAY_DYE;
                case "公开公会"->Material.SHIELD;
                case "限时点券"->Material.CLOCK;
                default->Material.PAPER;
            };
            int slot=title.equals("隐私设置")?28+i:18+i%27;
            if(title.equals("隐私设置")&&i==0){
                boolean busy=row[1].equals("已开启");
                g.cmd(slot,busy?Material.ORANGE_DYE:Material.LIME_DYE,"我的状态",row[2],
                    "当前： "+(busy?"&6忙碌":"&a在线"),"","&e点击切换为"+(busy?"在线":"忙碌")+"！");
                continue;
            }
            if(title.endsWith("邀请")||title.equals("入会申请")){
                String k=tab==2?"party":"guild";
                boolean apply=title.equals("入会申请");
                g.put(slot,icon,row[0],()->{
                    Page choice=social(p,title,tab);
                    choice.cmd(21,Material.LIME_DYE,"接受",row[2],row[0]);
                    choice.cmd(23,Material.RED_DYE,"拒绝",k+(apply?" reject ":" deny ")+row[0],row[0]);
                    choice.put(49,Material.ARROW,"返回",()->list(p,title,data,page));choice.show();
                },"&e点击处理！");
            }else g.cmd(slot,icon,row[0],row[2],row[1],title.equals("公开公会")?"&e点击申请加入！":"");
        }
        if(data.isEmpty())g.put(31,Material.MAP,"暂无记录",p::closeInventory);
        pages(g,page,data.size(),27,n->list(p,title,data,n));
        g.cmd(49,Material.ARROW,"返回",switch(tab){case 0->"store";case 1,4->"friends";case 2->"party";default->"guild";});
        g.show();
    }
    void result(Player p,CompletionStage<String> work){
        async(p,work,s->{socialMessage(p,s);refresh(p,null);});
    }
    @EventHandler(priority=EventPriority.LOWEST,ignoreCancelled=true)
    public void partyAlias(PlayerCommandPreprocessEvent e){

        String[] parts=e.getMessage().split(" +",3);
        if(!parts[0].equalsIgnoreCase("/p")&&!parts[0].equalsIgnoreCase("/party"))return;
        boolean plot=parts[0].equalsIgnoreCase("/p")&&Bukkit.getPluginManager().isPluginEnabled("PlotSquared")&&parts.length>1&&!SocialRows.PARTY.contains(parts[1].toLowerCase(Locale.ROOT))&&
            (parts.length>2||Set.of("auto","a","claim","c","home","h","visit","v","tp","info","add","trust","untrust","ban","unban","delete","clear","confirm","cancel","merge","unlink","flag","set","reset","middle","music","rate","biome","buy","sell","border","wall","floor","toggle","wea","world","download","alias","schematic","kickall","debug","reload").contains(parts[1].toLowerCase(Locale.ROOT)));
        e.setMessage((plot?"/plot":"/cctsystem:party")+e.getMessage().substring(parts[0].length()));
    }
    boolean handle(Player p,String[] raw){
        String[] args=SocialRows.normalize(raw);
        if(args.length==0)return false;
        String kind=args[0].toLowerCase(Locale.ROOT),uid=p.getUniqueId().toString();
        String op=args.length>1?args[1].toLowerCase(Locale.ROOT):"";
        String value=String.join(" ",Arrays.asList(args).subList(Math.min(args.length,2),args.length));
        if(kind.equals("profile")){inspect.openByName(p,args.length==2?args[1]:"");return true;}
        if(!Set.of("store","wallet","friends","party","guild","level").contains(kind))return false;
        if(Set.of("friends","party","guild").contains(kind)){
            if(op.equals("help")){
                p.sendMessage(SocialChat.help(kind));return true;
            }
            if(op.equals("menu"))return handle(p,new String[]{kind});
            if(value.isBlank()&&op.equals("invite")&&!kind.equals("friends")){invites(p,kind);return true;}
            if(value.isBlank()&&Set.of("jump","summon","add","remove","accept","deny","kick","promote","demote","transfer","invite","manage","view","join").contains(op)){
                p.sendMessage(SocialChat.message("用法 /"+(kind.equals("friends")?"f":kind)+" "+op+(kind.equals("guild")&&Set.of("accept","deny","join").contains(op)?" 公会名":" 玩家名")));return true;
            }
        }
        if(Set.of("guild","party").contains(kind)&&op.equals("disband")&&value.isBlank()){
            confirmAction(p,"解散"+(kind.equals("guild")?"公会":"派对"),kind+" disband 确认",kind,
                kind.equals("guild")?"公会将在 24 小时后解散":"派对将立即解散");return true;
        }
        if(kind.equals("guild")&&Set.of("setlevel","givecoins","givexp").contains(op)&&p.hasPermission("cctsystem.community.admin")){
            if(args.length!=4||!args[3].matches("[1-9][0-9]{0,6}")){p.sendMessage(text("&e请输入公会名和数量."));return true;}
            int n=Integer.parseInt(args[3]);
            result(p,db.tx(c->{
                String gid=one(c,"SELECT id FROM cct_groups WHERE kind='guild' AND name=? AND mode<>'pending' FOR UPDATE",args[2]);
                check(gid!=null,"未找到公会");
                if(op.equals("setlevel")){
                    GuildProgressionService.adminSetGuildLevel(c,gid,n,uid);
                }else if(op.equals("givexp")){
                    GuildProgressionService.applyGuildReward(c,gid,"admin-xp:"+UUID.randomUUID(),n,0,uid,"ADMIN_XP","givexp "+n);
                }else{
                    GuildProgressionService.applyGuildReward(c,gid,"admin-coins:"+UUID.randomUUID(),0,n,uid,"ADMIN_COINS","givecoins "+n);
                }
                update(c,"INSERT INTO cct_group_log(gid,uid,action) VALUES(?,?,?)",gid,uid,op+" "+n);
                return "公会已更新.";
            }));
        }else if(kind.equals("level")&&op.isEmpty()){
            refresh(p,()->{
                String[] data=profiles.get(p.getUniqueId());
                Page g=social(p,"等级进度",0);
                g.cmd(31,Material.EXPERIENCE_BOTTLE,"等级 "+data[0],"me",progress(data),"","&e点击返回个人档案！");
                g.show();
            });
        }else if(kind.equals("store"))store(p,"",0);
        else if(kind.equals("wallet")){
            if(op.isEmpty())async(p,db.tx(c->rows(c,"SELECT CONCAT(available,' 点券'),CONCAT('到期时间： ',DATE_ADD(expires,INTERVAL 8 HOUR)),'store' FROM cct_tickets WHERE uid=? AND expires>UTC_TIMESTAMP(3) AND available>0 ORDER BY expires",uid)),data->list(p,"限时点券",data,0));
            else if(p.hasPermission("cctsystem.community.admin")||p.hasPermission("cctsystem.admin"))TicketCommands.admin(this,p,args);
            else p.sendMessage(text("&c没有权限"));
        }else if(kind.equals("level")){
            if((op.equals("give")||op.equals("set"))&&p.hasPermission("cctsystem.community.admin")){
                try{
                    int targetLvl=Integer.parseInt(args[3]);
                    long xpInLvl=args.length>=5&&op.equals("set")?Long.parseLong(args[4]):0L;
                    if(targetLvl<1)throw new NumberFormatException();
                    result(p,db.tx(c->{
                        String id=lookup(c,args[2]);
                        var mut=ProgressionEngine.adminSetLevel(c,progression,id,targetLvl,xpInLvl,p.getName());
                        return "已将 "+args[2]+" 更新至 Lv."+mut.newLevel()+"（总经验 "+mut.totalXpAfter()+"）.";
                    }));
                }catch(IndexOutOfBoundsException|NumberFormatException e){p.sendMessage(text("&e用法：/cct level give <玩家> <等级> 或 /cct level addxp <玩家> <经验>"));}
            }else if(op.equals("addxp")&&p.hasPermission("cctsystem.community.admin")){
                try{
                    long delta=Long.parseLong(args[3]);
                    result(p,db.tx(c->{
                        String id=lookup(c,args[2]);
                        var mut=ProgressionEngine.adminAddXp(c,progression,id,delta,p.getName());
                        return "已调整 "+args[2]+" 经验 "+delta+"，当前 Lv."+mut.newLevel()+"（总经验 "+mut.totalXpAfter()+"）.";
                    }));
                }catch(IndexOutOfBoundsException|NumberFormatException e){p.sendMessage(text("&e用法：/cct level addxp <玩家> <经验变动量>"));}
            }else p.sendMessage(text("&c没有权限"));
        }else if(kind.equals("friends")){
            if(op.equals("notifications"))result(p,db.tx(c->groups.friend(c,uid,"setting","101")));
            else if(op.isEmpty()||op.equals("list")||op.equals("requests"))async(p,db.tx(c->SocialDirectory.enrich(c,rows(c,"""
                SELECT CONCAT(IF(n.favorite,'★ ',''),p.current_name,IF(COALESCE(n.note,'')='','',CONCAT(' · ',n.note))),
                IF(f.state='friends',COALESCE(o.node,'离线'),IF(f.sender=?,'已申请','待处理申请')),CONCAT('friends view ',p.current_name),BIN_TO_UUID(p.player_uuid)
                FROM cct_friends f JOIN cct_players p ON p.player_uuid=UUID_TO_BIN(IF(f.a=?,f.b,f.a))
                LEFT JOIN cct_social_notes n ON n.uid=? AND n.other_id=BIN_TO_UUID(p.player_uuid)
                LEFT JOIN cct_presence o ON o.uid=BIN_TO_UUID(p.player_uuid) AND o.public_name=p.current_name AND o.updated>UTC_TIMESTAMP()-INTERVAL 30 SECOND
                AND NOT EXISTS(SELECT 1 FROM cct_social_preferences v WHERE v.uid=o.uid AND v.setting_id=3 AND v.setting_value=1)
                WHERE (f.a=? OR f.b=?) AND (f.state='friends' OR f.expires_at>UTC_TIMESTAMP()) ORDER BY COALESCE(n.favorite,0) DESC,o.node IS NULL,p.current_name
                """,uid,uid,uid,uid,uid))),rows->{var data=decorate(rows);if(!op.equals("list"))friends(p,data,op.equals("requests")?3:0,"",0);else p.sendMessage(SocialChat.roster(kind,data,value));});
            else if(op.equals("blocked"))async(p,db.tx(c->rows(c,"SELECT p.current_name,'点击解除屏蔽',CONCAT('friends unblock ',p.current_name) FROM cct_social_notes n JOIN cct_players p ON p.player_uuid=UUID_TO_BIN(n.other_id) WHERE n.uid=? AND n.blocked",uid)),data->list(p,"黑名单",data,0));
            else if(op.equals("setting"))async(p,db.tx(c->groups.friend(c,uid,"setting",value)),msg->{refresh(p,null);p.performCommand("cct friends privacy");});
            else if(op.equals("privacy"))async(p,db.tx(c->{
                List<String[]> choices=new ArrayList<>();
                for(String pair:List.of("5 我的状态","0 接收好友申请","1 仅接收好友组队邀请","2 拒绝好友私信","3 对好友显示离线","4 禁止好友跟随","101 关闭好友上下线提醒")){
                    var parts=pair.split(" ");
                    choices.add(new String[]{parts[1],setting(c,uid,Integer.parseInt(parts[0]))?"已开启":"已关闭","friends setting "+parts[0]});
                }
                return choices;
            }),data->list(p,"隐私设置",data,0));
            else if(op.equals("view")){
                async(p,db.tx(c->{
                    String other=lookup(c,value);
                    var state=one(c,"SELECT IF(state='friends','好友',IF(sender=?,'已申请','待处理申请')) FROM cct_friends WHERE (state='friends' OR expires_at>UTC_TIMESTAMP()) AND a=LEAST(?,?) AND b=GREATEST(?,?)",uid,uid,other,uid,other);
                    check(state!=null,"没有该好友或申请");var team=group(c,uid,"guild",false);
                    return new FriendCard(card(c,other),state,team!=null&&SocialRows.can(team,"invite"));
                }),entry->friendMenu(p,entry.card(),entry.state(),entry.guildInvite()));
            }else if(op.equals("jump")){
                try{
                    var packet=new java.io.ByteArrayOutputStream();
                    try(var stream=new java.io.DataOutputStream(packet)){stream.writeUTF("FRIEND_JUMP");stream.writeUTF(value);}
                    p.sendPluginMessage(plugin,PaperNetworkChat.CHANNEL,packet.toByteArray());
                }catch(java.io.IOException e){throw new java.io.UncheckedIOException(e);}
            }else result(p,db.tx(c->groups.friend(c,uid,op,value)));
        }else if(kind.equals("party")&&op.equals("jump")){
            try{
                var packet=new java.io.ByteArrayOutputStream();
                try(var stream=new java.io.DataOutputStream(packet)){stream.writeUTF("PARTY_JUMP");stream.writeUTF(value);}
                p.sendPluginMessage(plugin,PaperNetworkChat.CHANNEL,packet.toByteArray());
            }catch(java.io.IOException e){throw new java.io.UncheckedIOException(e);}
        }else if(kind.equals("guild")&&op.equals("info")){
            guildInfo(p,value);
        }else if(kind.equals("guild")&&op.equals("create")){
            int createPrice = guildCreatePrice();
            if(createPrice <= 0)p.sendMessage(text("&c公会创建价格未配置，请联系管理员."));
            else if(!value.matches(CommunityGroups.GUILD_NAME_REGEX))p.sendMessage(text("&e请输入 2 至 16 字公会名，仅限中文、英文和数字，不能包含任何符号."));
            else guildCreator(p,()->confirm(p,"创建公会 &b"+value,new Purchase(UUID.randomUUID(),p.getUniqueId(),"guild.create",createPrice,false,"guild",value)));
        }else if(kind.equals("guild")&&op.equals("rename")&&value.isBlank()){
            input(p,"输入新公会名",v->p.performCommand("cct guild rename "+v));
        }else if(kind.equals("guild")&&op.equals("tag")&&value.isBlank()){
            input(p,"输入纯英文简称",v->p.performCommand("cct guild tag "+v));
        }else if(op.equals("chat"))network.chat(p,kind,value);
        else if(kind.equals("guild")&&op.equals("motd")&&value.isBlank())async(p,db.tx(c->{
            var info=group(c,uid,kind,false);check(info!=null,"尚未加入公会");return info;
        }),info->welcome(p,info));
        else if(op.equals("settings"))async(p,db.tx(c->{var t=group(c,uid,kind,false);check(t!=null,"尚未加入");return t;}),t->settings(p,kind,t));
        else if(op.isEmpty()||op.equals("members"))async(p,db.tx(c->team(c,uid,kind)),t->groupMenu(p,kind,new Team(t.info(),decorate(t.members())),0,false,""));
        else if(kind.equals("guild")&&op.equals("top"))p.sendMessage(text("&e请前往生存主城查看公会排行榜."));
        else if(op.equals("roster"))async(p,db.tx(c->team(c,uid,kind)),t->p.sendMessage(SocialChat.roster(kind,decorate(t.members()),value)));
        else if(kind.equals("guild")&&op.equals("browse"))async(p,db.tx(c->rows(c,"SELECT name,CONCAT('等级 ',lvl,'  ',notice),CONCAT('guild join ',name) FROM cct_groups WHERE listed=1 AND kind='guild' AND closing IS NULL AND mode IN ('open','apply') ORDER BY name")),data->list(p,"公开公会",data,0));
        else if(Set.of("members","requests","invites","log").contains(op)){
            async(p,db.tx(c->{
                if(op.equals("invites"))return rows(c,"SELECT IFNULL(g.name,p.current_name),'点击接受邀请',CONCAT(?,' accept ',IFNULL(g.name,p.current_name)) FROM cct_group_requests r JOIN cct_groups g ON r.gid=g.id JOIN cct_members m ON m.gid=g.id AND m.role='leader' JOIN cct_players p ON p.player_uuid=UUID_TO_BIN(m.uid) WHERE r.uid=? AND r.mode='invite' AND r.expires>UTC_TIMESTAMP() AND g.kind=?",kind,uid,kind);
                var g=group(c,uid,kind,false);check(g!=null,"尚未加入");
                if(op.equals("requests"))check(SocialRows.can(g,"approve"),"没有审核权限");
                if(op.equals("log"))return rows(c,"SELECT p.current_name,CONCAT(l.created,' ',l.action),? FROM cct_group_log l JOIN cct_players p ON p.player_uuid=UUID_TO_BIN(l.uid) WHERE l.gid=? ORDER BY l.id DESC LIMIT 100",kind,g[0]);
                return rows(c,"SELECT p.current_name,'点击批准入会',CONCAT('guild approve ',p.current_name) FROM cct_group_requests r JOIN cct_players p ON p.player_uuid=UUID_TO_BIN(r.uid) WHERE r.gid=? AND r.mode='apply' AND r.expires>UTC_TIMESTAMP()",g[0]);
            }),data->list(p,op.equals("log")?"管理日志":op.equals("requests")?"入会申请":kind.equals("party")?"派对邀请":"公会邀请",data,0));
        }else if(op.equals("manage")){
            async(p,db.tx(c->{
                String other=lookup(c,value);
                var info=group(c,uid,kind,false);
                check(info!=null,"尚未加入");
                var rank=one(c,"SELECT role FROM cct_members WHERE uid=? AND gid=? AND role<>'pending'",other,info[0]);
                check(rank!=null,"对方已不在成员列表中");
                return new MemberCard(info,card(c,other),rank);
            }),t->manage(p,kind,t.info(),t.profile(),t.rank()));
        }else result(p,db.tx(c->groups.change(c,uid,kind,op,value)));
        return true;
    }
    record FriendCard(String[] card,String state,boolean guildInvite){}
    record Team(String[] info,List<String[]> members){}
    static Team team(java.sql.Connection c,String uid,String kind)throws java.sql.SQLException{
        var info=group(c,uid,kind,false);
        if(info==null)return new Team(null,List.of());
        var members=rows(c,"""
            SELECT p.current_name,m.role,CONCAT(?,' manage ',p.current_name),m.uid
            FROM cct_members m JOIN cct_players p ON UUID_TO_BIN(m.uid)=p.player_uuid
            WHERE m.gid=? AND m.role<>'pending'
            ORDER BY FIELD(m.role,'leader','deputy','admin','member'),p.current_name
            """,kind,info[0]);
        return new Team(info,SocialDirectory.enrich(c,members));
    }
    void groupMenu(Player p,String kind,Team snapshot,int page,boolean alpha,String search){
        boolean guild=kind.equals("guild");
        String[] team=snapshot.info();
        String label=guild?"公会":"组队";
        Page g=social(p,label,guild?3:2);
        if(guild){
            g.cmd(19,Material.PAINTING,"公开公会","guild browse","按名称浏览可加入的公会","","&e点击查看！");
            if(team==null){
                g.put(22,Material.BREWING_STAND,"公会等级",()->levels(p,null),"了解各级解锁内容","","&e点击查看等级奖励！");
            }else{
                int gLvl=Integer.parseInt(team[2]);
                long gXp=Long.parseLong(team[13]);
                g.put(22,Material.BREWING_STAND,"公会等级",()->levels(p,team),
                    "当前等级： &6"+gLvl,guildBar(gLvl,gXp),guildProgress(gLvl,gXp),"","&e点击查看等级奖励！");
            }
        }
        if(team==null){
            g.cmd(18,Material.WRITABLE_BOOK,"收到的邀请",kind+" invites","&e点击查看！");
            if(guild){
                int createPrice = guildCreatePrice();
                g.put(30,Material.BEACON,"创建公会",()->guildCreator(p,()->input(p,"输入公会名",v->p.performCommand("cct guild create "+v))),
                    "名称仅限中文、字母和数字（不可含符号）","创建费用： &6"+(createPrice>0?createPrice+" 点券":"未配置"),"仅限普通点券","&7需要： "+RankGate.label(GUILD_RANK),"","&e点击命名！");
            }
            else {
                g.cmd(30,Material.BEACON,"创建派对","party create","&e点击创建！");
                g.put(22,Material.FIREWORK_ROCKET,"邀请玩家",()->invites(p,kind),"选择好友或输入玩家名");
            }
            g.ask(32,Material.ENDER_PEARL,"加入"+(guild?"公会":"派对"),kind+" join",guild?"公会名":"队长名");
            g.show();return;
        }
        boolean leader=team[1].equals("leader");
        int count=snapshot.members().size();
        String population="成员： &e"+count+" &7/ "+(guild?groups.caps.get(Integer.parseInt(team[2])-1):20);
        if(SocialRows.can(team,"invite"))g.put(18,Material.WRITABLE_BOOK,"邀请玩家",()->invites(p,kind),"选择好友或输入玩家名");
        if(!guild)g.cmd(19,Material.PAPER,"收到的邀请",kind+" invites","&e点击查看！");
        g.put(20,Material.COMPARATOR,label+"设置",()->settings(p,kind,team),"管理成员、权限或退出","","&e点击打开！");
        g.cmd(21,Material.ENCHANTED_BOOK,guild?"公会聊天":"派对聊天",kind+" chat","&e点击切换聊天频道！");
        if(guild){
            int gLvl=Integer.parseInt(team[2]);
            long gXp=Long.parseLong(team[13]);
            g.put(23,Material.DIAMOND,"公会商店",()->styles(p,team),"公会币： &6"+team[7],"&e浏览公会商店商品！");
            g.put(24,Material.EXPERIENCE_BOTTLE,"公会任务",()->tasks(p,team),"&e查看每日与每周任务！");
            if(SocialRows.can(team,"approve"))g.cmd(25,Material.PAPER,"入会申请","guild requests","&e点击审核！");
            g.cmd(26,Material.NAME_TAG,yes(team[9])?"取下简称":"佩戴简称","guild wear","简称： &e"+(team[6].isBlank()?"未设置":"["+team[6]+"]"),"公会达到 5 级后开放");
            g.cmd(27,Material.PAPER,"收到的邀请","guild invites","查看其他公会发来的邀请","","&e点击查看！");
            g.put(31,Material.OAK_SIGN,"&b"+team[11],()->settings(p,kind,team),
                "等级： &6"+gLvl,guildBar(gLvl,gXp),guildProgress(gLvl,gXp),population,"职位： &b"+role(team[1]),"公会币： &6"+team[7],
                "公告： &f"+(team[5].isBlank()?"暂无公告":team[5]),team[12]==null?"":"&c正在等待解散","&e点击查看设置！");
        }else{
            g.cmd(22,Material.FIREWORK_ROCKET,"我的派对","party",population,"身份： &b"+partyRole(team[1]),"&e点击刷新！");
            g.cmd(23,Material.PLAYER_HEAD,"邀请好友","friends","从好友列表选择队友");
        }
        var visible=snapshot.members().stream().filter(r->r[0].toLowerCase(Locale.ROOT).contains(search.toLowerCase(Locale.ROOT)))
            .sorted(alpha?Comparator.comparing(r->r[0],String.CASE_INSENSITIVE_ORDER):(a,b)->0).toList();
        g.put(34,Material.HOPPER,"成员排序",()->groupMenu(p,kind,snapshot,0,!alpha,search),alpha?"按名字排序":"按职位排序","&e点击切换！");
        g.put(35,Material.OAK_SIGN,"搜索成员",()->input(p,"输入玩家名",q->groupMenu(p,kind,snapshot,0,alpha,q)),"&e点击输入名字！");
        if(!search.isBlank())g.put(33,Material.MILK_BUCKET,"清除搜索",()->groupMenu(p,kind,snapshot,0,alpha,""));
        for(int i=page*18;i<Math.min((page+1)*18,visible.size());i++){
            var r=visible.get(i);
            String rank=guild?role(r[1]):partyRole(r[1]);
            var shown=r.clone();shown[1]=rank;person(g,36+i%18,shown,()->p.performCommand("cct "+r[2]));
        }
        pages(g,page,visible.size(),18,n->groupMenu(p,kind,snapshot,n,alpha,search));g.show();
    }
    record MemberCard(String[] info,String[] profile,String rank){}
    void manage(Player p,String kind,String[] team,String[] card,String rank){
        String name=card[1];
        boolean guild=kind.equals("guild"),leader=team[1].equals("leader");
        Page g=social(p,"玩家资料",guild?3:2);
        showCard(g,card,guild?role(rank):partyRole(rank));
        if(!p.getName().equalsIgnoreCase(name)){
            g.cmd(20,Material.WRITABLE_BOOK,"添加好友","friends add "+name,name);
            if(guild)g.cmd(24,Material.FIREWORK_ROCKET,"邀请组队","party invite "+name,name);
            if(!guild){
                g.cmd(24,Material.ENDER_PEARL,"前往队员所在子服","party jump "+name,name);
                g.cmd(31,Material.FIREWORK_ROCKET,"邀请队员来此子服","party summon "+name,"由对方点击接受");
            }
            if(!rank.equals("leader")){
                if(leader&&!guild){
                    if(rank.equals("member"))g.cmd(30,Material.GOLD_INGOT,"提升为派对管理员","party promote "+name,name);
                    else g.cmd(32,Material.COAL,"降为队员","party demote "+name,name);
                }
                if(leader&&guild){
                    g.cmd(29,Material.GOLD_INGOT,"任命副会长","guild deputy "+name,name);
                    g.cmd(31,Material.IRON_INGOT,"任命管理员","guild admin "+name,name);
                    if(!rank.equals("member"))g.cmd(33,Material.COAL,"降低一级","guild demote "+name,name);
                }
                if(leader)g.danger(39,Material.NETHER_STAR,guild?"转让公会":"转让队长",kind+" transfer "+name,kind,guild?"转让给 "+name+"（需 MVP 及以上会员）":"转让给 "+name);
                if(leader||rank.equals("member")&&SocialRows.can(team,"kick"))
                    g.danger(41,Material.BARRIER,"移除成员",kind+" kick "+name,kind,name);
            }
        }
        g.cmd(49,Material.ARROW,"返回成员列表",kind);g.show();
    }
    void welcome(Player p,String[] team){
        Page g=social(p,"公会进服公告",3);
        boolean edit=SocialRows.can(team,"notice");
        for(int i=1;i<=3;i++){
            String line=team[13+i],cmd="guild motd "+i;
            int slot=20+i;
            g.put(slot,Material.OAK_SIGN,"第 "+i+" 行",()->{
                if(edit)input(p,"输入公告（支持 & 颜色码）",v->p.performCommand("cct "+cmd+" "+v));
            },line.isBlank()?"未设置":"&f"+line,edit?"&e点击编辑！":"");
            if(edit)g.danger(slot+9,Material.RED_DYE,"清空第 "+i+" 行",cmd,"guild motd",line);
        }
        g.put(40,Material.WRITTEN_BOOK,"公告预览",()->{
            if((team[14]+team[15]+team[16]).isBlank()){p.sendMessage(text("&e暂无进服公告"));return;}
            Component msg=text("&2&m---------------------------------------------").appendNewline().append(text("&a公会公告  &b"+team[11]));
            for(int n=14;n<=16;n++)if(!team[n].isBlank())msg=msg.appendNewline().append(text("&f"+team[n]));
            p.sendMessage(msg.appendNewline().append(text("&2&m---------------------------------------------")));
        },"登录后向公会成员显示","&e点击预览！");
        g.cmd(49,Material.ARROW,"返回公会","guild");g.show();
    }
    void settings(Player p,String kind,String[] team){
        boolean guild=kind.equals("guild"),leader=team[1].equals("leader");
        Page g=social(p,guild?"公会设置":"派对设置",guild?3:2);
        if(guild){
            g.cmd(38,Material.OAK_SIGN,"进服公告","guild motd","查看或编辑三行彩色公告");
            g.cmd(19,Material.CLOCK,"管理日志","guild log");
            g.cmd(20,Material.PAPER,"收到的邀请","guild invites");
            if(SocialRows.can(team,"notice"))g.ask(21,Material.OAK_SIGN,"编辑公会简介","guild notice","公告内容");
            if(leader){
                g.cmd(22,Material.BELL,"公开展示","guild public",yes(team[4])?"已公开":"未公开","&e点击切换！");
                g.put(23,Material.NAME_TAG,"设置简称",()->input(p,"输入纯英文简称",v->p.performCommand("cct guild tag "+v)),
                    "2 至 6 位纯英文字母（自动转大写，不可含符号）","每 7 天可修改一次，需公会达到 5 级","","&e点击输入公会简称！");
                g.put(24,Material.TRIPWIRE_HOOK,"管理员权限",()->permissions(p,team),"&e点击管理！");
                g.put(25,Material.WRITABLE_BOOK,"修改公会名称",()->input(p,"输入新公会名",v->p.performCommand("cct guild rename "+v)),
                    "2 至 16 字，仅限中英文与数字（不可含符号）","每 30 天可修改一次","","&e点击输入新公会名称！");
                int slot=29;
                for(String mode:List.of("open","apply","invite")){
                    g.cmd(slot,slot==29?Material.LIME_DYE:slot==31?Material.YELLOW_DYE:Material.RED_DYE,
                        slot==29?"自由加入":slot==31?"申请审核":"仅限邀请","guild mode "+mode,
                        team[3].equals(mode)?"&a当前加入方式":"&e点击切换！");
                    slot+=2;
                }
            }
        }
        if(!leader)g.danger(40,Material.OAK_DOOR,"退出",kind+" leave",kind,guild?"退出当前公会":"离开当前派对");
        else if(team[12]!=null)g.cmd(40,Material.BARRIER,"撤销解散","guild cancel");
        else g.danger(40,Material.TNT,"解散",kind+" disband 确认",kind,guild?"公会将在 24 小时后解散":"派对将立即解散");
        g.cmd(49,Material.ARROW,"返回成员列表",kind);g.show();
    }
    void tasks(Player p,String[] team){
        loadTasks(p,team,null,0);
    }
    private void loadTasks(Player p,String[] team,String selected,int page){
        var source=p.getOpenInventory().getTopInventory();
        async(p,db.tx(c->{
            List<GuildTaskCard> cards=new ArrayList<>();
            if(progression.guildEnabled&&!progression.legacyGuildTasksEnabled){
                for(var snap:GuildProgressionService.currentBoard(c,progression,team[0],java.time.Instant.now()))
                    cards.add(GuildTaskCard.current(snap));
            }else for(var pair:network.tasks.entrySet()){
                String progress=one(c,"SELECT progress FROM cct_guild_tasks WHERE gid=? AND task=? AND day_key=?",team[0],pair.getKey(),CommunityNetwork.day());
                var task=pair.getValue();
                int count=Integer.parseInt(Objects.requireNonNullElse(progress,"0"));
                boolean checkin=pair.getKey().equals("checkin");
                cards.add(new GuildTaskCard(pair.getKey(),checkin?"成员签到":"生存钓鱼",
                    count>=task.goal()?"&a已完成":"&e进行中",count+" &7/ &b"+task.goal(),
                    GuildTaskCard.rewards(task.coins(),task.xp()),
                    new String[]{checkin?"公会成员每日签到":"公会成员在生存服钓鱼"},new String[0]));
            }
            return cards;
        }),cards->{
            if(p.getOpenInventory().getTopInventory()!=source)return;
            if(selected!=null)for(var card:cards)if(selected.equals(card.id())){
                taskDetail(p,team,card,page);
                return;
            }
            taskList(p,team,cards,Math.min(page,Math.max(0,(cards.size()-1)/27)));
        });
    }
    private void taskList(Player p,String[] team,List<GuildTaskCard> cards,int page){
        Page g=social(p,"公会任务",3);
        for(int i=page*27;i<Math.min(cards.size(),page*27+27);i++){
            var card=cards.get(i);
            g.put(18+i%27,Material.WRITABLE_BOOK,card.title(),()->loadTasks(p,team,card.id(),page),
                "进度： &b"+card.progress()+" &7· "+card.state(),"奖励： "+card.reward(),"","&e点击查看详情");
        }
        if(cards.isEmpty())g.put(31,Material.MAP,"暂无任务",()->tasks(p,team));
        pages(g,page,cards.size(),27,n->taskList(p,team,cards,n));
        g.cmd(49,Material.ARROW,"返回公会","guild");
        g.show();
    }
    private void taskDetail(Player p,String[] team,GuildTaskCard card,int page){
        Page g=social(p,"任务详情",3);
        Runnable refresh=()->loadTasks(p,team,card.id(),page);
        g.put(20,Material.WRITABLE_BOOK,card.title(),refresh,card.rules());
        g.put(22,Material.EXPERIENCE_BOTTLE,"公会进度",refresh,
            "进度： &b"+card.progress(),"状态： "+card.state(),"","&e点击刷新");
        List<String> rewards=new ArrayList<>();
        rewards.add("合计： "+card.reward());
        rewards.addAll(java.util.List.of(card.payout()));
        rewards.add("&7达标后自动发放至公会");
        g.put(24,Material.CHEST,"任务奖励",refresh,rewards.toArray(String[]::new));
        g.put(49,Material.ARROW,"返回任务列表",()->loadTasks(p,team,null,page));
        g.show();
    }
    void permissions(Player p,String[] team){
        Page g=social(p,"管理员权限",3);int i=19;
        for(String pair:List.of("invite 邀请","approve 审核","notice 公告","kick 移除")){
            var v=pair.split(" ");g.cmd(i+=2,Material.LEVER,v[1],"guild permissions "+v[0],team[10].contains(v[0])?"已允许":"已关闭");
        }g.cmd(49,Material.ARROW,"返回公会","guild");g.show();
    }
    void styles(Player p,String[] team){
        boolean canBuy=SocialRows.canManageGuildShop(team);
        int guildLvl=Integer.parseInt(team[2]);
        long coins=Long.parseLong(team[7]);
        String activeStyle=team[8];
        async(p,db.tx(c->{
            Set<String> owned=new HashSet<>();
            for(var r:rows(c,"SELECT style FROM cct_group_styles WHERE gid=?",team[0]))owned.add(r[0]);
            return owned;
        }),owned->{
            Page g=social(p,"公会商店",3);
            var list=new ArrayList<>(groups.shopItems.values());
            for(int idx=0;idx<list.size();idx++){
                var item=list.get(idx);
                int curSlot=list.size()<=5?(20+idx+(5-list.size())/2):(idx<7?19+idx:28+(idx-7));
                boolean isOwned=owned.contains(item.sku());
                boolean isActive=item.styleItem()&&item.sku().equals(activeStyle);
                boolean levelOk=guildLvl>=item.level();
                boolean balanceOk=coins>=item.cost();
                var lore=new ArrayList<String>();
                lore.add("&7"+item.description());
                lore.add("解锁等级： &eLv."+item.level());
                lore.add("价格： &6"+item.cost()+" 公会币");
                if(isActive)lore.add("&a状态： 当前使用");
                else if(isOwned)lore.add("&a状态： 已拥有（切换免费）");
                else if(!levelOk)lore.add("&c状态： 等级不足");
                else if(!balanceOk)lore.add("&c状态： 余额不足（当前 "+coins+" 公会币）");
                else lore.add("&e状态： 可购买");
                lore.add("");
                lore.add(canBuy?(isOwned?"&e点击免费切换！":"&e点击查看购买确认！"):"&7仅会长或副会长可购买");
                Material mat=switch(item.sku()){
                    case "aqua"->Material.CYAN_DYE;
                    case "gold"->Material.ORANGE_DYE;
                    case "bold"->Material.WHITE_DYE;
                    case "purple"->Material.PURPLE_DYE;
                    case "ruby"->Material.RED_DYE;
                    default->Material.PURPLE_DYE;
                };
                g.put(curSlot,mat,"&6"+item.name(),()->{
                    if(!canBuy){
                        p.sendMessage(text("&e仅会长或副会长可购买或切换公会商店商品."));
                        return;
                    }
                    Page confirm=new Page(p,isOwned?"确认切换":"确认购买");
                    long after=isOwned?coins:Math.max(0L,coins-item.cost());
                    String cmd=isOwned?"guild equip "+item.sku():"guild style "+item.sku()+" "+item.cost();
                    confirm.cmd(21,Material.LIME_CONCRETE,isOwned?"确认切换":"确认购买",cmd,
                        "商品： &f"+item.name(),
                        "价格： &6"+(isOwned?0:item.cost())+" 公会币",
                        "扣后预计余额： &e"+after+" 公会币",
                        "生效范围： &b全公会成员生效");
                    confirm.cmd(23,Material.RED_CONCRETE,"取消","guild");
                    confirm.show();
                },lore.toArray(String[]::new));
            }
            g.cmd(49,Material.ARROW,"返回公会","guild");
            g.show();
        });
    }
    void levels(Player p,String[] team){
        Page g=social(p,"公会等级",3);
        int current=team==null?0:Integer.parseInt(team[2]);
        long currentXp=team==null?0L:Long.parseLong(team[13]);
        for(int i=1;i<=10;i++){
            int lvl=i;
            String unlock=groups.shopItems.values().stream().filter(v->v.level()==lvl).map(CommunityGroups.ShopItem::name)
                .collect(java.util.stream.Collectors.joining("、"));
            var lore=new ArrayList<String>();
            lore.add("所需累计经验： &b"+ProgressionFormula.guildXpForLevel(i));
            lore.add("人数上限： &e"+groups.caps.get(i-1));
            if(i==5)lore.add("解锁公会简称与成员佩戴");
            else if(!unlock.isEmpty())lore.add("开放购买： "+unlock);
            if(current==i){
                lore.add(guildBar(current,currentXp));
                lore.add(guildProgress(current,currentXp));
                lore.add("&a当前等级");
            }else if(i<current){
                lore.add("&a已解锁");
            }
            g.cmd(i<=5?19+i:23+i,current==i?Material.NETHER_STAR:i<current?Material.LIME_DYE:Material.EXPERIENCE_BOTTLE,
                "等级 "+i,"guild",lore.toArray(String[]::new));
        }
        g.cmd(49,Material.ARROW,"返回公会","guild");g.show();
    }

    List<String> tabComplete(org.bukkit.command.CommandSender sender, String[] args) {
        if (args == null || args.length == 0) return List.of();
        String kind = args[0].toLowerCase(Locale.ROOT);
        String current = args[args.length - 1] == null ? "" : args[args.length - 1];
        boolean communityAdmin = sender.hasPermission("cctsystem.community.admin") || sender.hasPermission("cctsystem.admin");
        if (kind.equals("profile")) {
            return args.length == 2 ? completeVisiblePlayers(sender, current) : List.of();
        }
        if (kind.equals("friends")) {
            if (args.length == 2) {
                return filterTab(List.of(
                    "list", "add", "accept", "deny", "requests", "best", "nickname",
                    "notifications", "remove", "jump", "block", "unblock", "blocked",
                    "privacy", "setting", "menu", "help"
                ), current);
            }
            String sub = args[1].toLowerCase(Locale.ROOT);
            if (args.length == 3) {
                if (Set.of("add", "accept", "deny", "best", "nickname", "remove", "jump", "block", "unblock", "view").contains(sub)) {
                    return completeVisiblePlayers(sender, current);
                }
                if (sub.equals("setting")) {
                    return filterTab(List.of("0", "1", "2", "3", "4", "5", "101"), current);
                }
            }
            return List.of();
        }
        if (kind.equals("party")) {
            if (args.length == 2) {
                var options = new ArrayList<>(List.of(
                    "invite", "accept", "deny", "list", "chat",
                    "jump", "summon", "promote", "demote", "transfer", "leader",
                    "kick", "leave", "disband", "create", "menu", "invites", "settings", "help"
                ));
                for (String name : completeVisiblePlayers(sender, current)) {
                    if (!options.contains(name)) options.add(name);
                }
                return filterTab(options, current);
            }
            String sub = args[1].toLowerCase(Locale.ROOT);
            if (args.length == 3 && Set.of(
                "invite", "accept", "deny", "jump", "summon",
                "promote", "demote", "transfer", "leader", "kick", "manage"
            ).contains(sub)) {
                return completeVisiblePlayers(sender, current);
            }
            return List.of();
        }
        if (kind.equals("guild")) {
            if (args.length == 2) {
                var options = new ArrayList<>(List.of(
                    "list", "chat", "menu", "create", "info", "browse", "join",
                    "invite", "accept", "deny", "requests", "approve", "reject", "motd",
                    "promote", "demote", "kick", "transfer", "rename", "tag",
                    "wear", "settings", "log", "leave", "disband", "cancel", "invites", "help"
                ));
                if (communityAdmin) options.addAll(List.of("setlevel", "givexp", "givecoins"));
                return filterTab(options, current);
            }
            String sub = args[1].toLowerCase(Locale.ROOT);
            if (args.length == 3) {
                if (Set.of("invite", "promote", "demote", "kick", "transfer", "approve", "reject", "manage").contains(sub)) {
                    return completeVisiblePlayers(sender, current);
                }
                if (sub.equals("motd")) {
                    return filterTab(List.of("1", "2", "3", "clear"), current);
                }
            }
            if (args.length == 4 && communityAdmin) {
                if (sub.equals("setlevel")) return filterTab(List.of("1", "5", "10"), current);
                if (sub.equals("givexp")) return filterTab(List.of("100", "500", "1000", "5000"), current);
                if (sub.equals("givecoins")) return filterTab(List.of("10", "50", "100", "500"), current);
            }
            return List.of();
        }
        if (kind.equals("level")) {
            if (!communityAdmin) return List.of();
            if (args.length == 2) return filterTab(List.of("give", "set", "addxp"), current);
            String sub = args[1].toLowerCase(Locale.ROOT);
            if (args.length == 3 && Set.of("give", "set", "addxp").contains(sub)) {
                return completeVisiblePlayers(sender, current);
            }
            if (args.length == 4) {
                if (sub.equals("give") || sub.equals("set")) return filterTab(List.of("1", "5", "10", "20", "50"), current);
                if (sub.equals("addxp")) return filterTab(List.of("100", "500", "1000", "5000", "10000"), current);
            }
            return List.of();
        }
        if (kind.equals("wallet")) {
            if (!communityAdmin) return List.of();
            if (args.length == 2) return filterTab(List.of("check", "give", "help"), current);
            String sub = args[1].toLowerCase(Locale.ROOT);
            if (args.length == 3) {
                if (sub.equals("check")) return completeVisiblePlayers(sender, current);
                if (sub.equals("give")) {
                    var targets = new ArrayList<>(List.of("@online", "@all"));
                    targets.addAll(completeVisiblePlayers(sender, ""));
                    return filterTab(targets, current);
                }
            }
            if (sub.equals("give")) {
                if (args.length == 4) return filterTab(List.of("10", "50", "100", "200", "500"), current);
                if (args.length == 5) return filterTab(List.of("7d", "14d", "30d", "12h", "30m"), current);
                if (args.length == 6) return filterTab(List.of("确认"), current);
            }
        }
        return List.of();
    }

    private List<String> completeVisiblePlayers(org.bukkit.command.CommandSender sender, String input) {
        String prefix = input == null ? "" : input.toLowerCase(Locale.ROOT);
        Player viewer = sender instanceof Player player ? player : null;
        boolean canSeeVanished = sender.hasPermission("cctsystem.vanish.see") || sender.hasPermission("cctsystem.admin");
        return Bukkit.getOnlinePlayers().stream()
            .filter(candidate -> viewer == null || !candidate.getUniqueId().equals(viewer.getUniqueId()) || prefix.isEmpty())
            .filter(candidate -> canSeeVanished || network == null || network.vanish == null || !network.vanish.isVanished(candidate.getUniqueId()))
            .filter(candidate -> viewer == null || canSeeVanished || viewer.canSee(candidate))
            .map(Player::getName)
            .filter(name -> name.toLowerCase(Locale.ROOT).startsWith(prefix))
            .sorted(String.CASE_INSENSITIVE_ORDER)
            .toList();
    }

    private static List<String> filterTab(List<String> candidates, String input) {
        String prefix = input == null ? "" : input.toLowerCase(Locale.ROOT);
        return candidates.stream()
            .filter(candidate -> candidate.toLowerCase(Locale.ROOT).startsWith(prefix))
            .toList();
    }
}
