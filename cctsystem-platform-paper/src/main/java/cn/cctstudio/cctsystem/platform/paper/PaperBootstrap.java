package cn.cctstudio.cctsystem.platform.paper;

import cn.cctstudio.cctsystem.bridge.BridgeClient;
import cn.cctstudio.cctsystem.bridge.BridgeProvider;
import cn.cctstudio.cctsystem.bridge.BridgeRpcClientProvider;
import cn.cctstudio.cctsystem.bridge.LocalRpcClientProvider;
import cn.cctstudio.cctsystem.bridge.LoopbackPeerRpc;
import cn.cctstudio.cctsystem.bridge.BridgeRpcRouter;
import cn.cctstudio.cctsystem.contract.NodeRole;
import cn.cctstudio.cctsystem.contract.PlatformType;
import cn.cctstudio.cctsystem.core.CctRuntime;
import cn.cctstudio.cctsystem.core.config.CctConfig;
import cn.cctstudio.cctsystem.core.config.ConfigException;
import cn.cctstudio.cctsystem.core.config.ConfigLoader;
import cn.cctstudio.cctsystem.core.config.PremiumLoginConfig;
import cn.cctstudio.cctsystem.exchange.ExchangeRpcModule;
import cn.cctstudio.cctsystem.exchange.ExchangeRuntimeModule;
import cn.cctstudio.cctsystem.exchange.RemoteExchangeModule;
import cn.cctstudio.cctsystem.auth.AuthModule;
import cn.cctstudio.cctsystem.auth.SocialBindingRewards;
import cn.cctstudio.cctsystem.bridge.BridgeRpcClient;
import cn.cctstudio.cctsystem.identity.IdentityModule;
import cn.cctstudio.cctsystem.points.PointsRpcModule;
import cn.cctstudio.cctsystem.points.PointsRuntimeModule;
import cn.cctstudio.cctsystem.promotion.PromotionRuntimeModule;
import cn.cctstudio.cctsystem.membership.MembershipRpcModule;
import cn.cctstudio.cctsystem.membership.LoopbackMembership;
import cn.cctstudio.cctsystem.membership.MembershipRuntimeModule;
import cn.cctstudio.cctsystem.membership.RemoteMembershipModule;
import cn.cctstudio.cctsystem.redeem.RedeemRpcModule;
import cn.cctstudio.cctsystem.redeem.RedeemRuntimeModule;
import cn.cctstudio.cctsystem.redeem.RemoteRedeemModule;
import cn.cctstudio.cctsystem.storage.mysql.DatabaseManager;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.UUID;
import net.luckperms.api.LuckPerms;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

public final class PaperBootstrap extends JavaPlugin {
    private volatile CctRuntime runtime;
    private PaperIdentityExpansion identityExpansion;
    private PaperAntiRedstoneAdapter antiRedstoneAdapter;
    private PaperMembershipAccessSynchronizer membershipAccessSynchronizer;
    private PaperTitleService titleService;
    void updateStoreRanks(CommunityMenus menus){titleService.setStoreRanks(menus);}
    void refreshTitles(UUID id){if(titleService!=null)titleService.onlineReload(id);}
    private PaperSurvivalHud survivalHud;
    private PaperTeleport teleport;

    public CompletionStage<Void> rewardSocialBinding(UUID playerUuid) {
        CctRuntime current = runtime;
        if (current == null) {
            return CompletableFuture.failedFuture(new IllegalStateException("CCTSystem is not ready"));
        }
        BridgeRpcClient bridge = current.providers().find(LocalRpcClientProvider.KEY)
            .or(() -> current.providers().find(BridgeRpcClientProvider.KEY))
            .orElse(null);
        if (bridge == null) {
            return CompletableFuture.failedFuture(new IllegalStateException("CCT bridge is unavailable"));
        }
        return SocialBindingRewards.deliver(bridge, playerUuid);
    }

    public void recordPlots(java.util.List<java.util.List<String>> plots){
        community.menus.db.tx(c->{
            try(var st=c.prepareStatement("REPLACE INTO cct_plot_catalog VALUES(?,?,?,UTC_TIMESTAMP())")){
                for(var row:plots){
                    st.setString(1,row.get(0));st.setString(2,row.get(1));st.setInt(3,Integer.parseInt(row.get(2)));st.addBatch();
                }
                st.executeBatch();
            }
            return CommunityDb.update(c,"DELETE FROM cct_plot_catalog WHERE updated<UTC_TIMESTAMP()-INTERVAL 5 MINUTE");
        }).exceptionally(e->{getLogger().warning("Plot catalog sync failed");return 0;});
    }
    public CompletionStage<java.util.List<UUID>> plotFriends(UUID id) {
        String uid=id.toString();
        return community.menus.db.tx(c->CommunityDb.rows(c,
            "SELECT IF(a=?,b,a) FROM cct_friends WHERE state='friends' AND (a=? OR b=?)",uid,uid,uid)
            .stream().map(row->UUID.fromString(row[0])).toList());
    }
    public CompletionStage<java.util.Map<UUID, String>> plotDisplayNames(java.util.Collection<UUID> ids) {
        if (community == null || ids == null || ids.isEmpty()) {
            return CompletableFuture.completedFuture(java.util.Map.of());
        }
        var copy = java.util.List.copyOf(ids);
        return community.menus.db.tx(c -> {
            var rows = SocialDirectory.readRanksByUuid(c, copy);
            var out = new java.util.HashMap<UUID, String>();
            rows.forEach((uuid, row) -> out.put(uuid, community.menus.ranked(row[0], row[1], row[2])));
            return out;
        });
    }
    private volatile CommunityNetwork community;
    public java.util.concurrent.CompletionStage<String> queryQq(java.util.UUID id,String command,String arg){
        return community.query(id,command,arg);
    }

    /** 供 CCTParkour 在 Store 保存分段成功后反射调用。 */
    public void recordParkourSegment(UUID playerUuid, String mapId, int checkpoint, boolean ranked, boolean practiced, boolean adminTeleported) {
        if (community == null || community.menus.spool == null || !ranked || practiced || adminTeleported) return;
        String base = mapId == null ? "" : mapId.split("@", 2)[0].toLowerCase(java.util.Locale.ROOT);
        if (base.isBlank() || checkpoint < 0) return;
        if (community.menus.activityTracker != null) community.menus.activityTracker.markParkourProgress(playerUuid);
        java.time.Instant now = java.time.Instant.now();
        String day = ProgressionFormula.beijingDay(now).toString();
        String payload = "{\"mapBase\":" + ProgressionEngine.JSON.valueToTree(base).toString() + ",\"checkpoint\":" + checkpoint + "}";
        community.menus.spool.submit(ProgressionEngine.ActivityEvent.of(
            ProgressionEngine.SOURCE_PARKOUR_SEGMENT,
            "pk-seg:" + day + ":" + base + ":" + checkpoint,
            playerUuid, now, payload
        ));
    }

    /** 供 CCTParkour 在 Store 保存正式全程成功后反射调用。 */
    public void recordParkourRun(UUID playerUuid, String runToken, String mapId, long elapsedMs, long previousBestMs, boolean ranked, boolean firstEver) {
        if (community == null || community.menus.spool == null || !ranked || runToken == null || runToken.isBlank()) return;
        String base = mapId == null ? "" : mapId.split("@", 2)[0].toLowerCase(java.util.Locale.ROOT);
        if (base.isBlank() || elapsedMs <= 0) return;
        if (community.menus.activityTracker != null) community.menus.activityTracker.markParkourProgress(playerUuid);
        double minRatio = community.menus.progression.parkourPbMinImprovement;
        boolean pbImproved = previousBestMs > 0 && (previousBestMs - elapsedMs) >= previousBestMs * minRatio;
        String payload = "{\"mapBase\":" + ProgressionEngine.JSON.valueToTree(base).toString()
            + ",\"firstEver\":" + firstEver + ",\"pbImproved\":" + pbImproved + "}";
        community.menus.spool.submit(ProgressionEngine.ActivityEvent.of(
            ProgressionEngine.SOURCE_PARKOUR_RUN,
            "pk-run:" + runToken,
            playerUuid, java.time.Instant.now(), payload
        ));
    }
    private PaperChatFilter chatFilter;
    cn.cctstudio.cctsystem.core.filter.ReloadingChatFilter chatRules() {
        if (chatFilter == null) throw new IllegalStateException("Chat filter unavailable");
        return chatFilter.rules();
    }

    @Override
    public void onEnable() {
        PaperLogger logger = new PaperLogger(getLogger());
        try {
            Path configPath = prepareConfig();
            prepareCustomizationResources();
            CctConfig config = new ConfigLoader().load(configPath);
            PaperMessages messages = new PaperMessages(this);
            if (!config.roles().contains(NodeRole.AUTH_AUTHORITY)) {
                getServer().getPluginManager().registerEvents(new PaperFriendMessages(this), this);
            }
            PaperMenus menuDefinitions = new PaperMenus(this);
            PaperTaskExecutor platformTasks = new PaperTaskExecutor(this);
            CctRuntime created = new CctRuntime(
                PlatformType.PAPER,
                config,
                platformTasks,
                logger
            );
            configureInfrastructure(created, logger, platformTasks);
            org.bukkit.plugin.RegisteredServiceProvider<LuckPerms> luckPermsRegistration =
                getServer().getServicesManager().getRegistration(LuckPerms.class);
            PaperLuckPermsTitles titles = new PaperLuckPermsTitles(
                luckPermsRegistration == null ? null : luckPermsRegistration.getProvider()
            );
            titleService = new PaperTitleService(
                this,
                created.providers(),
                platformTasks,
                created.executors().blocking(),
                logger,
                messages,
                titles,
                luckPermsRegistration == null ? null : luckPermsRegistration.getProvider()
            );
            getServer().getPluginManager().registerEvents(titleService, this);
            new PaperRankBenefitSynchronizer(
                this,
                luckPermsRegistration == null ? null : luckPermsRegistration.getProvider(),
                logger,
                config.serverId()
            ).synchronize();
            PaperNicknameService nicknames = new PaperNicknameService(
                this,
                created.providers(),
                platformTasks,
                created.executors().blocking(),
                logger,
                messages,
                menuDefinitions,
                titles,
                config.serverId()
            );
            titleService.setNicknameService(nicknames);
            nicknames.setTitleService(titleService);
            getServer().getPluginManager().registerEvents(nicknames, this);
            getServer().getPluginManager().registerEvents(
                new PaperAnonymousCommandAdapter(nicknames), this
            );
            if (getServer().getPluginManager().isPluginEnabled("PlaceholderAPI")) {
                identityExpansion = new PaperIdentityExpansion(nicknames, config.serverId());
                identityExpansion.register();
            }
            PaperChatStyleProvider chatStyle = new PaperChatStyleProvider(
                this, messages, titles, nicknames, logger, config.serverId()
            );
            chatFilter = new PaperChatFilter(this, logger, created.providers(), created.executors().blocking(), config.serverId());
            getServer().getPluginManager().registerEvents(chatFilter, this);
            if ("duel".equalsIgnoreCase(config.serverId())
                || "duels".equalsIgnoreCase(config.serverId())) {
                getServer().getPluginManager().registerEvents(
                    new PaperDuelChatRenderer(nicknames), this
                );
            }
            PaperNetworkChat networkChat = new PaperNetworkChat(
                this, messages, chatStyle, chatFilter
            );
            PaperRewardsMenu rewards = new PaperRewardsMenu(
                this,
                created.providers(),
                platformTasks,
                created.executors().blocking(),
                logger,
                messages,
                menuDefinitions,
                titles,
                config.serverId()
            );
            getServer().getPluginManager().registerEvents(rewards, this);
            PaperLobbyConnector lobby = new PaperLobbyConnector(
                this, messages, config.serverId()
            );
            PaperVanishService vanish = new PaperVanishService(
                this,
                created.providers(),
                platformTasks,
                created.executors().blocking(),
                logger,
                messages,
                config.serverId(),
                config.vanish()
            );
            antiRedstoneAdapter = PaperAntiRedstoneAdapter.install(
                this, logger, messages, networkChat, titles, vanish::isVanished,
                new PaperRedstoneIncidentStore(created.providers(), created.executors(), logger),
                config.serverId()
            );
            getServer().getPluginManager().registerEvents(vanish, this);
            getServer().getPluginManager().registerEvents(new PaperAdvancements(
                "survival".equalsIgnoreCase(config.serverId()), nicknames, vanish), this);
            if (config.roles().contains(NodeRole.GAMEPLAY)) {
                saveResourceIfMissing("teleport.yml");
                try {
                    PaperOfflineLocations offlineLocations = new PaperOfflineLocations(
                        created.providers(), created.executors().blocking(), logger, config.serverId());
                    if ("survival".equalsIgnoreCase(config.serverId())) {
                        offlineLocations.importCmi(getDataFolder().toPath().resolveSibling("CMI").resolve("cmi.sqlite.db"));
                    }
                    teleport = new PaperTeleport(this, nicknames, vanish, offlineLocations,
                        PaperTeleport.supports(config.serverId()));
                } catch (java.io.IOException | org.bukkit.configuration.InvalidConfigurationException
                    | IllegalArgumentException e) {
                    logger.error("CCTSystem could not load the bundled teleport configuration", e);
                }
            }
            PaperChatMention chatMention = null;
            PaperNetworkMentions directory = null;
            if (!config.roles().contains(NodeRole.AUTH_AUTHORITY)) {
                chatMention = new PaperChatMention(
                    config.membership(),
                    this,
                    nicknames,
                    vanish,
                    created.providers(),
                    platformTasks,
                    created.executors().blocking(),
                    logger
                );
                chatFilter.setMentions(chatMention);
                directory = new PaperNetworkMentions(this, nicknames, vanish, chatMention);
                networkChat.setMentions(directory);
                if (teleport != null) teleport.directory(directory);
                getServer().getPluginManager().registerEvents(chatMention, this);
            }
            PaperSurvivalShortcutListener survivalShortcut = null;
            if ("survival".equalsIgnoreCase(config.serverId())) {
                survivalShortcut = new PaperSurvivalShortcutListener(this);
                getServer().getPluginManager().registerEvents(survivalShortcut, this);
                getServer().getPluginManager().registerEvents(new SurvivalPlayerRide(this), this);
                getServer().getPluginManager().registerEvents(new PaperMarketClicks(this), this);
                configureSurvivalHud(survivalShortcut);
            }
            getServer().getPluginManager().registerEvents(
                new PaperShortcutListener(
                    nicknames, networkChat, messages, rewards, lobby, vanish,
                    config.serverId()
                ), this
            );
            PaperExchangeMenu exchangeMenu = new PaperExchangeMenu(
                this,
                created.providers(),
                config,
                platformTasks,
                logger,
                messages,
                menuDefinitions,
                titles
            );
            getServer().getPluginManager().registerEvents(exchangeMenu, this);
            var mailbox = new PaperMailbox(this, created, platformTasks);
            mailbox.register();
            rewards.gadgets = mailbox.gadgets;
            PaperMembershipMenu membershipMenu = new PaperMembershipMenu(
                this,
                created.providers(),
                config,
                platformTasks,
                logger,
                exchangeMenu,
                titles,
                messages,
                menuDefinitions,
                titleService,
                nicknames,
                mailbox,
                chatMention
            );
            getServer().getPluginManager().registerEvents(membershipMenu, this);
            membershipMenu.community = new CommunityMenus(this,created,messages,titles);
            membershipMenu.community.mailbox = mailbox;
            mailbox.gadgets.verifyDelayTicks = membershipMenu.community.progression.gadgetsVerifyDelayTicks;
            mailbox.gadgets.verifyMaxAttempts = membershipMenu.community.progression.gadgetsVerifyMaxAttempts;
            titleService.setStoreRanks(membershipMenu.community);
            community=new CommunityNetwork(membershipMenu.community,vanish,nicknames,chatFilter,directory);
            membershipMenu.community.network=community;
            membershipMenu.community.inspect=new PlayerInspect(membershipMenu.community);
            membershipMenu.community.spool = new EventSpool(membershipMenu.community, membershipMenu.community.progression);
            membershipMenu.community.activityTracker = new ActivityTracker(membershipMenu.community, membershipMenu.community.spool);
            if(community.node.equals("survival")){
                new SurvivalDailyFlight(membershipMenu.community);
                new SurvivalProgressionHook(membershipMenu.community, membershipMenu.community.spool);
                new BuildProgressionHook(membershipMenu.community, membershipMenu.community.spool, "survival");
            }
            if(community.node.equals("creative")){
                new BuildProgressionHook(membershipMenu.community, membershipMenu.community.spool, "creative");
            }
            if(community.node.equals("duel")||community.node.equals("duels")){
                new DuelProgressionHook(membershipMenu.community, membershipMenu.community.spool);
            }
            if (membershipMenu.community.lobby) created.providers().find(BridgeProvider.KEY)
                .ifPresent(router -> CommunityWeb.register(router,membershipMenu.community));
            PaperMenuController menus = new PaperMenuController(
                membershipMenu,
                exchangeMenu,
                created.providers(),
                platformTasks,
                logger,
                messages,
                networkChat,
                titleService,
                chatMention,
                survivalShortcut
            );
            org.bukkit.command.PluginCommand cctCommand = getCommand("cct");
            if (cctCommand != null) {
                cctCommand.setDescription(messages.raw("commands.player-description"));
                cctCommand.setUsage(messages.raw("commands.player-usage"));
                cctCommand.setExecutor(menus);
                cctCommand.setTabCompleter(menus);
            }
            for (String route : java.util.List.of("friends", "party", "guild")) {
                var entry = getCommand(route);
                if (entry != null) {
                    entry.setExecutor((sender,command,label,args) -> {
                        if (!(sender instanceof org.bukkit.entity.Player player)) return true;
                        if(args.length==0){player.sendMessage(SocialChat.help(route));return true;}
                        String[] forwarded = new String[args.length + 1];
                        forwarded[0] = route;
                        System.arraycopy(args,0,forwarded,1,args.length);
                        if (args.length > 0 && route.equals("party") && args[0].equalsIgnoreCase("leader")) forwarded[1]="transfer";
                        return membershipMenu.community.handle(player,forwarded);
                    });
                    entry.setTabCompleter((sender,command,alias,args) -> {
                        String[] forwarded = new String[args.length + 1];
                        forwarded[0] = route;
                        System.arraycopy(args,0,forwarded,1,args.length);
                        return membershipMenu.community.tabComplete(sender,forwarded);
                    });
                }
            }
            org.bukkit.command.PluginCommand shoutCommand = getCommand("shout");
            if (shoutCommand != null) {
                shoutCommand.setExecutor(menus);
                shoutCommand.setTabCompleter(menus);
            }
            registerNicknameCommand("nick", nicknames, messages, true);
            registerNicknameCommand("unnick", nicknames, messages, false);
            registerPlayerCommand("rewards", messages, rewards::open);
            registerPlayerCommand("lobby", messages, lobby::connect);
            registerPlayerCommand("vanish", messages, vanish::toggle);
            org.bukkit.command.PluginCommand cctAdminCommand = getCommand("cctadmin");
            if (cctAdminCommand != null) {
                cctAdminCommand.setDescription(messages.raw("commands.admin-description"));
                cctAdminCommand.setUsage(messages.raw("commands.admin-usage"));
                PaperPromotionAdminCommand admin = new PaperPromotionAdminCommand(
                    created.providers(), platformTasks, config, logger,
                    messages, menuDefinitions, titleService, mailbox
                );
                admin.community=membershipMenu.community;
                admin.storeReload=membershipMenu.community::reloadStore;
                cctAdminCommand.setExecutor(admin);
                cctAdminCommand.setTabCompleter(admin);
            }
            getServer().getPluginManager().registerEvents(
                new PaperIdentityListener(this, created.providers(), logger),
                this
            );
            if (luckPermsRegistration != null) {
                membershipAccessSynchronizer = new PaperMembershipAccessSynchronizer(
                    this,
                    created.providers(),
                    logger,
                    luckPermsRegistration.getProvider(),
                    config.membership().purchaseBlockedGroups()
                );
            }
            configurePremiumLogin(created, platformTasks);
            runtime = created;
            created.start().whenComplete((ignored, throwable) -> {
                if (throwable == null) {
                    logger.info("CCTSystem Paper node is ready");
                    getServer().getScheduler().runTask(this, titleService::start);
                    getServer().getScheduler().runTaskLater(this,()->StoreNpcMigration.run(this,config.serverId()),100L);
                } else {
                    logger.error("CCTSystem failed to initialize", throwable);
                    getServer().getScheduler().runTask(this, () -> getServer().getPluginManager().disablePlugin(this));
                }
            });
        } catch (ConfigException exception) {
            logger.error(exception.getMessage(), exception);
            getServer().getPluginManager().disablePlugin(this);
        } catch (RuntimeException exception) {
            logger.error("CCTSystem Paper bootstrap failed", exception);
            getServer().getPluginManager().disablePlugin(this);
        }
    }

    @Override
    public void onDisable() {
        if (teleport != null) teleport.close();
        teleport = null;
        if (survivalHud != null) survivalHud.close();
        survivalHud = null;
        PaperIdentityExpansion expansion = identityExpansion;
        identityExpansion = null;
        if (expansion != null) expansion.unregister();
        PaperAntiRedstoneAdapter redstoneAdapter = antiRedstoneAdapter;
        antiRedstoneAdapter = null;
        if (redstoneAdapter != null) redstoneAdapter.close();
        PaperMembershipAccessSynchronizer accessSynchronizer = membershipAccessSynchronizer;
        membershipAccessSynchronizer = null;
        if (accessSynchronizer != null) accessSynchronizer.close();
        PaperTitleService titles = titleService;
        titleService = null;
        if (titles != null) titles.close();
        CctRuntime existing = runtime;
        runtime = null;
        if (existing == null) {
            return;
        }
        try {
            existing.stop().get(5, TimeUnit.SECONDS);
        } catch (Exception exception) {
            getLogger().warning("CCTSystem did not stop cleanly: " + exception.getMessage());
        }
    }

    private Path prepareConfig() {
        Path configPath = getDataFolder().toPath().resolve("config.yml");
        if (Files.notExists(configPath)) {
            saveResource("config.yml", false);
        }
        return configPath;
    }

    private void prepareCustomizationResources() {
        saveResourceIfMissing("messages.yml");
        saveResourceIfMissing("rank-benefits.yml");
        saveResourceIfMissing("anti-redstone.yml");
        saveResourceIfMissing("membership-local.yml");
        for (String menu : java.util.List.of(
            "personal", "membership", "exchange", "upgrade", "confirmation", "nickname", "rewards"
        )) {
            saveResourceIfMissing("menus/" + menu + ".yml");
        }
    }

    private void saveResourceIfMissing(String resourcePath) {
        Path target = getDataFolder().toPath().resolve(resourcePath);
        if (Files.notExists(target)) saveResource(resourcePath, false);
    }

    private void configureSurvivalHud(PaperSurvivalShortcutListener shortcut) {
        saveResourceIfMissing("survival-hud.yml");
        var config = YamlConfiguration.loadConfiguration(getDataFolder().toPath().resolve("survival-hud.yml").toFile());
        if (!config.getBoolean("enabled", true)) return;

        var serverPack = getServer().getServerResourcePack();
        if (serverPack == null || !serverPack.getId().toString().equalsIgnoreCase(config.getString("resource-pack-id", ""))) {
            getLogger().warning("Survival HUD requires its resource pack ID in server.properties and survival-hud.yml");
            return;
        }
        survivalHud = new PaperSurvivalHud(this, config, serverPack.getId(), shortcut);
        getServer().getPluginManager().registerEvents(survivalHud, this);
    }

    private void registerNicknameCommand(
        String name,
        PaperNicknameService nicknames,
        PaperMessages messages,
        boolean open
    ) {
        org.bukkit.command.PluginCommand command = getCommand(name);
        if (command == null) return;
        command.setExecutor((sender, ignored, label, arguments) -> {
            if (!(sender instanceof org.bukkit.entity.Player player)) {
                sender.sendMessage(messages.chat("commands.only-player"));
                return true;
            }
            if (open) nicknames.command(player, arguments); else nicknames.disable(player);
            return true;
        });
        command.setTabCompleter((sender, ignored, alias, arguments) -> {
            if (!open || !(sender instanceof org.bukkit.entity.Player player)
                || !player.hasPermission("cctsystem.nick") || arguments.length != 1) {
                return java.util.List.of();
            }
            String prefix = arguments[0].toLowerCase(java.util.Locale.ROOT);
            return java.util.List.of(
                "setup", "random", "reroll", "apply", "reuse",
                "edit-name", "edit-skin", "input-name", "input-skin",
                "rank", "skin", "name", "reset", "off"
            ).stream().filter(option -> option.startsWith(prefix)).toList();
        });
    }

    private void registerPlayerCommand(
        String name,
        PaperMessages messages,
        java.util.function.Consumer<org.bukkit.entity.Player> action
    ) {
        org.bukkit.command.PluginCommand command = getCommand(name);
        if (command == null) return;
        command.setExecutor((sender, ignored, label, arguments) -> {
            if (!(sender instanceof org.bukkit.entity.Player player)) {
                sender.sendMessage(messages.chat("commands.only-player"));
                return true;
            }
            action.accept(player);
            return true;
        });
        command.setTabCompleter((sender, ignored, alias, arguments) -> java.util.List.of());
    }

    private void configurePremiumLogin(CctRuntime created, PaperTaskExecutor tasks) {
        try {
            PremiumLoginConfig premium = PremiumLoginConfig.load(getDataFolder().toPath());
            if (!premium.enabled()) return;
            CctConfig config = created.config();
            if (!config.database().enabled()) {
                getLogger().warning("Java login requires the shared CCTSystem database on this Paper server");
                return;
            }
            PaperPremiumLogin login = new PaperPremiumLogin(this, created, premium);
            if (premium.loginServer().equals(config.serverId()) || premium.titleServer().equals(config.serverId())) {
                getServer().getPluginManager().registerEvents(login, this);
            }
            if (premium.loginServer().equals(config.serverId())) {
                var authMe = getServer().getPluginManager().getPlugin("AuthMe");
                if (authMe == null || !authMe.isEnabled() || authMe.getConfig().getBoolean("settings.enablePremium")) {
                    getLogger().warning("Java login requires AuthMe with its own premium mode disabled");
                } else {
                    getServer().getPluginManager().registerEvents(login.authListener(), this);
                }
            }
            if (premium.rewardServer().equals(config.serverId())) {
                if (!config.roles().containsAll(java.util.Set.of(NodeRole.BUSINESS_AUTHORITY, NodeRole.POINTS_AUTHORITY))) {
                    getLogger().warning("Java login reward server requires business-authority and points-authority roles");
                    return;
                }
                PaperPremiumRewards worker = new PaperPremiumRewards(this, created, tasks, login);
                getServer().getScheduler().runTaskTimer(this, worker::poll, 100L, 40L);
            }
        } catch (java.io.IOException | RuntimeException exception) {
            getLogger().warning("Java login was disabled on this Paper server. Check premium-login.yml and AuthMe.");
        }
    }

    private void configureInfrastructure(
        CctRuntime created,
        PaperLogger logger,
        PaperTaskExecutor platformTasks
    ) {
        CctConfig config = created.config();
        if (config.database().enabled()) {
            created.addBeforeModules(new DatabaseManager(
                config.nodeId(),
                config.database(),
                created.providers(),
                created.executors(),
                logger
            ));
        }
        created.registerModule(new IdentityModule());
        BridgeRpcRouter bridgeRouter = null;
        BridgeClient bridgeClient = null;
        if (config.bridge().enabled()) {
            bridgeRouter = new BridgeRpcRouter();
            created.providers().register(BridgeProvider.KEY, bridgeRouter);
            bridgeClient = new BridgeClient(
                config,
                PlatformType.PAPER,
                created.bootId(),
                getPluginMeta().getVersion(),
                created::activeCapabilities,
                bridgeRouter,
                created.executors(),
                logger
            );
            created.providers().register(BridgeRpcClientProvider.KEY, bridgeClient);
            created.addAfterModules(bridgeClient);
        }
        configureLocalPeerRpc(created, logger, bridgeRouter, bridgeClient);
        org.bukkit.plugin.Plugin authMe = getServer().getPluginManager().getPlugin("AuthMe");
        if (authMe != null && authMe.isEnabled()) {
            PaperAuthMeInstaller.install(created);
        }
        created.registerModule(new AuthModule());

        org.bukkit.plugin.Plugin playerPoints = getServer().getPluginManager().getPlugin("PlayerPoints");
        if (playerPoints != null && playerPoints.isEnabled()) {
            PaperPlayerPointsInstaller.install(created, playerPoints, platformTasks);
        }
        org.bukkit.plugin.Plugin vault = getServer().getPluginManager().getPlugin("Vault");
        if (vault != null && vault.isEnabled()) {
            PaperVaultInstaller.install(created, getServer(), platformTasks);
        }
        if (created.providers().find(cn.cctstudio.cctsystem.exchange.CurrencyGatewayProvider.KEY).isEmpty()
            && config.roles().contains(NodeRole.ECONOMY_SOURCE)
            && config.database().enabled()
            && config.exchange().sources().stream().anyMatch(source ->
                source.enabled()
                    && source.serverId().equalsIgnoreCase(config.serverId())
                    && source.sourceId().equalsIgnoreCase("parkour_points"))) {
            created.providers().register(
                cn.cctstudio.cctsystem.exchange.CurrencyGatewayProvider.KEY,
                new ParkourCurrencyGateway(created.providers(), created.executors())
            );
        }
        org.bukkit.plugin.Plugin luckPerms = getServer().getPluginManager().getPlugin("LuckPerms");
        if (luckPerms != null && luckPerms.isEnabled()) {
            PaperLuckPermsInstaller.install(created, getServer());
        }
        created.registerModule(new PointsRuntimeModule());
        created.registerModule(new PointsRpcModule());
        created.registerModule(new ExchangeRuntimeModule());
        created.registerModule(new ExchangeRpcModule());
        created.registerModule(new RemoteExchangeModule());
        created.registerModule(new PromotionRuntimeModule());
        configureMembership(created, logger);
        created.registerModule(new RedeemRuntimeModule());
        created.registerModule(new RedeemRpcModule());
        created.registerModule(new RemoteRedeemModule());
        created.registerModule(new PaperAdminRpcModule(this));
    }

    private void configureLocalPeerRpc(
        CctRuntime runtime,
        PaperLogger logger,
        BridgeRpcRouter localRouter,
        BridgeRpcClient remoteFallback
    ) {
        var local = YamlConfiguration.loadConfiguration(getDataFolder().toPath().resolve("membership-local.yml").toFile());
        if (!local.getBoolean("enabled")) {
            return;
        }
        String authorityId = local.getString("authority-server-id", "lobby");
        if (authorityId == null || !authorityId.matches("[a-z0-9][a-z0-9_-]{0,63}")) {
            throw new IllegalArgumentException("Invalid membership-local.yml authority-server-id");
        }
        java.util.Map<String, Integer> ports = new java.util.HashMap<>(LoopbackPeerRpc.defaultPorts());
        var configured = local.getConfigurationSection("peer-ports");
        if (configured != null) {
            for (String serverId : configured.getKeys(false)) {
                int port = configured.getInt(serverId, -1);
                if (port >= 1024 && port <= 65535) {
                    ports.put(serverId, port);
                }
            }
        }
        LoopbackPeerRpc peerRpc = new LoopbackPeerRpc(
            runtime,
            logger,
            authorityId,
            ports,
            local.getString("secret", ""),
            localRouter,
            remoteFallback
        );
        runtime.providers().register(LocalRpcClientProvider.KEY, peerRpc);
        runtime.addAfterModules(peerRpc);
    }

    private void configureMembership(CctRuntime runtime, PaperLogger logger) {
        var local = YamlConfiguration.loadConfiguration(getDataFolder().toPath().resolve("membership-local.yml").toFile());
        if (!local.getBoolean("enabled")) {
            runtime.registerModule(new MembershipRuntimeModule());
            runtime.registerModule(new MembershipRpcModule());
            runtime.registerModule(new RemoteMembershipModule());
            return;
        }
        CctConfig config = runtime.config();
        String authorityId = local.getString("authority-server-id", "lobby");
        if (authorityId == null || !authorityId.matches("[a-z0-9][a-z0-9_-]{0,63}")) {
            throw new IllegalArgumentException("Invalid membership-local.yml authority-server-id");
        }
        boolean authority = config.serverId().equals(authorityId);
        if (authority) {
            if (!config.roles().contains(NodeRole.BUSINESS_AUTHORITY)) {
                throw new IllegalArgumentException("The local membership authority requires the business-authority role");
            }
            runtime.registerModule(new MembershipRuntimeModule());
            runtime.registerModule(new MembershipRpcModule());
        }
        new LoopbackMembership(runtime, logger, authority, local.getInt("port", 28471),
            local.getString("secret", "")).install();
    }
}
