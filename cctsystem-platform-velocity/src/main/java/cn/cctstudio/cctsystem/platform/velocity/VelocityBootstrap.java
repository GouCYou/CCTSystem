package cn.cctstudio.cctsystem.platform.velocity;

import cn.cctstudio.cctsystem.bridge.BridgeClient;
import cn.cctstudio.cctsystem.bridge.BridgeProvider;
import cn.cctstudio.cctsystem.bridge.BridgeRpcRouter;
import cn.cctstudio.cctsystem.contract.Capability;
import cn.cctstudio.cctsystem.contract.NodeRole;
import cn.cctstudio.cctsystem.contract.PlatformType;
import cn.cctstudio.cctsystem.core.CctRuntime;
import cn.cctstudio.cctsystem.core.config.CctConfig;
import cn.cctstudio.cctsystem.core.config.ConfigLoader;
import cn.cctstudio.cctsystem.core.config.PremiumLoginConfig;
import cn.cctstudio.cctsystem.core.filter.ReloadingChatFilter;
import cn.cctstudio.cctsystem.identity.IdentityModule;
import cn.cctstudio.cctsystem.identity.IdentityProvider;
import cn.cctstudio.cctsystem.storage.mysql.DatabaseManager;
import cn.cctstudio.cctsystem.storage.mysql.DatabaseProvider;
import cn.cctstudio.cctsystem.storage.mysql.SocialBindingLookup;
import cn.cctstudio.cctsystem.storage.mysql.PremiumLoginStore;
import cn.cctstudio.cctsystem.skins.SkinAvatarRpcModule;
import cn.cctstudio.cctsystem.skins.SkinsRestorerInstaller;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.inject.Inject;
import com.velocitypowered.api.command.RawCommand;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyPingEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.event.connection.PostLoginEvent;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.connection.PluginMessageEvent;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.plugin.Dependency;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.server.ServerPing;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.UUID;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.luckperms.api.LuckPerms;
import net.luckperms.api.LuckPermsProvider;
import net.luckperms.api.model.group.Group;
import net.luckperms.api.model.user.User;
import net.luckperms.api.node.NodeType;
import org.slf4j.Logger;

@Plugin(
    id = "cctsystem",
    name = "CCTSystem",
    version = "1.0.0",
    description = "CCTStudio unified network core",
    authors = {"GouC"},
    dependencies = {
        @Dependency(id = "skinsrestorer", optional = true),
        @Dependency(id = "luckperms", optional = true),
        @Dependency(id = "tab", optional = true)
    }
)
public final class VelocityBootstrap {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final MinecraftChannelIdentifier NETWORK_CHANNEL =
        MinecraftChannelIdentifier.from("cctsystem:network");
    private static final LegacyComponentSerializer LEGACY =
        LegacyComponentSerializer.legacyAmpersand();

    private final ProxyServer proxy;
    private final Path dataDirectory;
    private final VelocityLogger logger;
    private final VelocityNetworkTeleport networkTeleport;
    private final Set<UUID> vanished = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final VelocityNetworkMentions networkMentions;
    private final Map<UUID, Instant> shoutCooldowns = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile ReloadingChatFilter chatFilter;
    private volatile CctRuntime runtime;
    private volatile VelocityLagCompensation lagCompensation;
    private volatile VelocityTabIntegration tabIntegration;
    private volatile VelocityNickProfiles nickProfiles;
    private volatile VelocityEntryLatencyProbe entryLatencyProbe;

    /** Read-only account status for the navigation plugin. */
    public CompletableFuture<Map<String, Boolean>> navigationBindings(UUID playerUuid) {
        CctRuntime current = runtime;
        if (current == null) return CompletableFuture.failedFuture(new IllegalStateException("CCTSystem is not ready"));
        return CompletableFuture.supplyAsync(() -> {
            try {
                var database = current.providers().find(DatabaseProvider.KEY).orElseThrow();
                var bindings = SocialBindingLookup.status(database, playerUuid);
                return Map.of("bind", bindings.qq(), "bind-discord", bindings.discord(),
                    "premium", new PremiumLoginStore(database).isLinked(playerUuid));
            } catch (java.sql.SQLException failure) {
                throw new java.util.concurrent.CompletionException(failure);
            }
        }, current.executors().blocking());
    }

    private enum FriendMessageCheck {
        OK, NOT_FRIENDS, BLOCKED_BY_PREFERENCE
    }

    private boolean inLoginServer(Player player) {
        return player.getCurrentServer()
            .map(connection -> connection.getServerInfo().getName().equals("login"))
            .orElse(true);
    }

    private void registerPrivateMessageCommands() {
        var commands = proxy.getCommandManager();
        commands.register(
            commands.metaBuilder("msg")
                .aliases("tell", "w", "whisper", "message", "pm", "m", "emsg", "etell", "ew", "ewhisper", "emessage", "epm")
                .plugin(this)
                .build(),
            new RawCommand() {
                @Override
                public void execute(Invocation invocation) {
                    if (!(invocation.source() instanceof Player sender) || inLoginServer(sender)) return;
                    forwardFriendMessage(sender, invocation.arguments(), false);
                }

                @Override
                public List<String> suggest(Invocation invocation) {
                    if (!(invocation.source() instanceof Player sender) || inLoginServer(sender)) return List.of();
                    String args = invocation.arguments();
                    if (args.contains(" ")) return List.of();
                    String prefix = args.toLowerCase(Locale.ROOT);
                    return proxy.getAllPlayers().stream()
                        .filter(candidate -> !candidate.getUniqueId().equals(sender.getUniqueId()))
                        .filter(candidate -> !vanished.contains(candidate.getUniqueId()))
                        .filter(candidate -> !inLoginServer(candidate))
                        .map(Player::getUsername)
                        .filter(name -> name.toLowerCase(Locale.ROOT).startsWith(prefix))
                        .sorted(String.CASE_INSENSITIVE_ORDER)
                        .toList();
                }

                @Override
                public boolean hasPermission(Invocation invocation) {
                    return invocation.source() instanceof Player player && !inLoginServer(player);
                }
            }
        );
        commands.register(
            commands.metaBuilder("r")
                .aliases("reply", "er", "ereply")
                .plugin(this)
                .build(),
            new RawCommand() {
                @Override
                public void execute(Invocation invocation) {
                    if (!(invocation.source() instanceof Player sender) || inLoginServer(sender)) return;
                    replyFriendMessage(sender, invocation.arguments());
                }

                @Override
                public boolean hasPermission(Invocation invocation) {
                    return invocation.source() instanceof Player player && !inLoginServer(player);
                }
            }
        );
    }

    private void forwardFriendMessage(Player sender, String arguments, boolean jump) {
        String raw = arguments == null ? "" : arguments.strip();
        if (raw.length() > 512 || raw.chars().anyMatch(Character::isISOControl)) return;
        if (!jump && vanished.contains(sender.getUniqueId())) {
            sender.sendMessage(LEGACY.deserialize("&e隐身状态下已禁止私聊"));
            return;
        }
        String[] parts = jump ? new String[]{raw, ""} : raw.split("\\s+", 2);
        CctRuntime current = runtime;
        if (parts.length != 2 || (!jump && parts[1].isBlank()) || current == null) {
            sender.sendMessage(LEGACY.deserialize("&e用法：/msg <好友名> <消息>"));
            return;
        }
        Player target = proxy.getPlayer(parts[0]).orElse(null);
        if (target != null && target.getUniqueId().equals(sender.getUniqueId())) {
            sender.sendMessage(LEGACY.deserialize("&c不能给自己发送私聊消息."));
            return;
        }
        if (target == null || vanished.contains(target.getUniqueId()) || inLoginServer(target)) {
            sender.sendMessage(LEGACY.deserialize("&c该玩家当前不在线."));
            return;
        }
        deliverFriendMessage(sender, target, parts[1], jump, current);
    }

    private void replyFriendMessage(Player sender, String arguments) {
        String raw = arguments == null ? "" : arguments.strip();
        if (raw.length() > 512 || raw.chars().anyMatch(Character::isISOControl)) return;
        if (vanished.contains(sender.getUniqueId())) {
            sender.sendMessage(LEGACY.deserialize("&e隐身状态下已禁止私聊"));
            return;
        }
        CctRuntime current = runtime;
        if (raw.isBlank() || current == null) {
            sender.sendMessage(LEGACY.deserialize("&e用法：/r <消息>"));
            return;
        }
        String from = sender.getUniqueId().toString();
        CompletableFuture.supplyAsync(() -> {
            try (var c = current.providers().find(DatabaseProvider.KEY).orElseThrow().connection();
                 var st = c.prepareStatement("SELECT other_id FROM cct_last_contact WHERE uid=?")) {
                st.setString(1, from);
                try (var r = st.executeQuery()) {
                    return r.next() ? r.getString(1) : null;
                }
            } catch (java.sql.SQLException e) {
                throw new java.util.concurrent.CompletionException(e);
            }
        }, current.executors().blocking()).whenComplete((otherId, error) -> {
            if (!sender.isActive()) return;
            if (error != null) {
                sender.sendMessage(LEGACY.deserialize("&c暂时无法发送好友私聊."));
                return;
            }
            if (otherId == null || otherId.isBlank()) {
                sender.sendMessage(LEGACY.deserialize("&c你最近还没有私聊过任何好友."));
                return;
            }
            Player target = proxy.getPlayer(UUID.fromString(otherId)).orElse(null);
            if (target == null || vanished.contains(target.getUniqueId()) || inLoginServer(target)) {
                sender.sendMessage(LEGACY.deserialize("&c最近联系的好友当前不在线."));
                return;
            }
            deliverFriendMessage(sender, target, raw, false, current);
        });
    }

    private void deliverFriendMessage(Player sender, Player target, String rawBody, boolean jump, CctRuntime current) {
        String from = sender.getUniqueId().toString(), to = target.getUniqueId().toString();
        String body = chatFilter == null ? rawBody : chatFilter.filter(rawBody);
        CompletableFuture.supplyAsync(() -> {
            try (var c = current.providers().find(DatabaseProvider.KEY).orElseThrow().connection()) {
                try (var st = c.prepareStatement("SELECT 1 FROM cct_friends WHERE a=? AND b=? AND state='friends'")) {
                    st.setString(1, from.compareTo(to) < 0 ? from : to);
                    st.setString(2, from.compareTo(to) < 0 ? to : from);
                    try (var r = st.executeQuery()) {
                        if (!r.next()) return FriendMessageCheck.NOT_FRIENDS;
                    }
                }
                try (var pref = c.prepareStatement("SELECT 1 FROM cct_social_preferences WHERE uid=? AND setting_id IN (3,?) AND setting_value=1")) {
                    pref.setString(1, to);
                    pref.setInt(2, jump ? 4 : 2);
                    try (var r = pref.executeQuery()) {
                        if (r.next()) return FriendMessageCheck.BLOCKED_BY_PREFERENCE;
                    }
                }
                if (!jump) {
                    try (var save = c.prepareStatement("REPLACE INTO cct_last_contact VALUES(?,?)")) {
                        save.setString(1, to);
                        save.setString(2, from);
                        save.executeUpdate();
                        save.setString(1, from);
                        save.setString(2, to);
                        save.executeUpdate();
                    }
                }
                return FriendMessageCheck.OK;
            } catch (java.sql.SQLException e) {
                throw new java.util.concurrent.CompletionException(e);
            }
        }, current.executors().blocking()).whenComplete((result, error) -> {
            if (!sender.isActive()) return;
            if (error != null) {
                sender.sendMessage(LEGACY.deserialize("&c暂时无法向该玩家发送好友消息."));
                return;
            }
            if (result == FriendMessageCheck.NOT_FRIENDS) {
                sender.sendMessage(LEGACY.deserialize("&c只能向好友发送私聊，请先添加对方为好友."));
                return;
            }
            if (result == FriendMessageCheck.BLOCKED_BY_PREFERENCE) {
                sender.sendMessage(LEGACY.deserialize(jump ? "&c对方已关闭好友传送或处于忙碌状态." : "&c对方已关闭好友私聊或处于忙碌状态."));
                return;
            }
            if (!target.isActive() || vanished.contains(target.getUniqueId()) || inLoginServer(target)) {
                sender.sendMessage(LEGACY.deserialize("&c该玩家当前不在线."));
                return;
            }
            if (jump) {
                target.getCurrentServer().filter(sc -> !sc.getServerInfo().getName().equals("login") && sender.isActive()
                    && (nickProfiles == null || nickProfiles.publicNickname(target.getUniqueId()) == null))
                    .ifPresent(sc -> sender.createConnectionRequest(sc.getServer()).fireAndForget());
                return;
            }
            String alias = nickProfiles == null ? null : nickProfiles.publicNickname(sender.getUniqueId());
            String senderDisplay = alias == null ? sender.getUsername() : alias;
            Component incoming = LEGACY.deserialize("&d[私聊] &f" + senderDisplay + " &7» &f")
                .append(Component.text(body))
                .clickEvent(ClickEvent.suggestCommand("/r "))
                .hoverEvent(HoverEvent.showText(LEGACY.deserialize("&e点击快速回复")));
            Component outgoing = LEGACY.deserialize("&d[私聊] &7你 → &f" + target.getUsername() + " &7» &f")
                .append(Component.text(body))
                .clickEvent(ClickEvent.suggestCommand("/r "))
                .hoverEvent(HoverEvent.showText(LEGACY.deserialize("&e点击继续回复")));
            target.sendMessage(incoming);
            sender.sendMessage(outgoing);
        });
    }

    @Inject
    public VelocityBootstrap(ProxyServer proxy, Logger logger, @DataDirectory Path dataDirectory) {
        this.proxy = proxy;
        this.networkTeleport = new VelocityNetworkTeleport(
            this,
            proxy,
            NETWORK_CHANNEL,
            () -> {
                CctRuntime current = runtime;
                return current == null ? null : current.providers().find(DatabaseProvider.KEY).orElse(null);
            },
            () -> {
                CctRuntime current = runtime;
                return current == null ? null : current.executors().blocking();
            }
        );
        this.networkMentions = new VelocityNetworkMentions(proxy, NETWORK_CHANNEL, vanished::contains, uuid -> {
            VelocityNickProfiles current = nickProfiles;
            return current == null ? null : current.publicNickname(uuid);
        });
        this.logger = new VelocityLogger(logger);
        this.dataDirectory = dataDirectory;
    }

    @Subscribe
    public void onProxyInitialization(ProxyInitializeEvent event) {
        try {
            proxy.getChannelRegistrar().register(NETWORK_CHANNEL);
            CctConfig config = new ConfigLoader().load(prepareConfig());
            chatFilter = new ReloadingChatFilter(
                dataDirectory.resolve("chat-filter.json"),
                getClass().getResourceAsStream("/chat-filter.json"),
                logger
            );
            CctRuntime created = new CctRuntime(
                PlatformType.VELOCITY,
                config,
                new VelocityTaskExecutor(this, proxy),
                logger
            );
            if (config.database().enabled()) {
                try {
                    lagCompensation = new VelocityLagCompensation(created, proxy, dataDirectory);
                    proxy.getScheduler().buildTask(this, lagCompensation::notifyOnline)
                        .repeat(Duration.ofSeconds(5)).schedule();
                } catch (IOException exception) {
                    logger.warn("Unable to read network compensation configuration");
                }
            }
            configureInfrastructure(created);
            configurePremiumLogin(created);
            registerPrivateMessageCommands();
            tabIntegration = new VelocityTabIntegration(this, proxy, logger);
            nickProfiles = new VelocityNickProfiles(proxy, logger);
            proxy.getScheduler().buildTask(this, tabIntegration::registerSorting)
                .repeat(Duration.ofSeconds(1)).schedule();
            proxy.getScheduler().buildTask(this, this::refreshVanishTab)
                .delay(Duration.ofSeconds(1))
                .repeat(Duration.ofSeconds(1))
                .schedule();
            runtime = created;
            proxy.getScheduler().buildTask(this,this::sweepParties)
                .delay(Duration.ofSeconds(5)).repeat(Duration.ofSeconds(5)).schedule();
            created.start().whenComplete((ignored, throwable) -> {
                if (throwable == null) {
                    logger.info("CCTSystem Velocity node is ready");
                } else {
                    logger.error("CCTSystem failed to initialize", throwable);
                }
            });
        } catch (RuntimeException exception) {
            logger.error("CCTSystem Velocity bootstrap failed", exception);
        }
    }

    @Subscribe
    public void onPluginMessage(PluginMessageEvent event) {
        if (!NETWORK_CHANNEL.equals(event.getIdentifier())) return;
        event.setResult(PluginMessageEvent.ForwardResult.handled());
        if (!(event.getSource() instanceof ServerConnection connection)) return;
        try (DataInputStream input = new DataInputStream(
            new ByteArrayInputStream(event.getData())
        )) {
            String type = input.readUTF();
            if ("HEAD_LOOKUP".equals(type)) {
                var current=runtime;
                if(current==null||connection.getPlayer().getCurrentServer().orElse(null)!=connection)return;
                UUID token=UUID.fromString(input.readUTF()),id=UUID.fromString(input.readUTF());
                String name=input.readUTF();
                if(name.isBlank()||name.length()>24)return;
                current.providers().find(cn.cctstudio.cctsystem.skins.SkinAvatarServiceProvider.KEY).ifPresent(service->
                    java.util.concurrent.CompletableFuture.supplyAsync(()->{
                        try(var db=current.providers().find(DatabaseProvider.KEY).orElseThrow().connection();
                            var st=db.prepareStatement("SELECT BIN_TO_UUID(mojang_uuid) FROM cct_java_login_rewards WHERE player_uuid=UUID_TO_BIN(?) AND unlinked_at IS NULL")){
                            st.setString(1,id.toString());
                            try(var rs=st.executeQuery()){return rs.next()?UUID.fromString(rs.getString(1)):null;}
                        }catch(java.sql.SQLException ex){return null;}
                    },current.executors().blocking()).thenCompose(official->service.head(id,name,official))
                    .exceptionally(error->"").thenAccept(hash->{
                        if(connection.getPlayer().getCurrentServer().orElse(null)!=connection)return;
                        try(var bytes=new java.io.ByteArrayOutputStream();var out=new java.io.DataOutputStream(bytes)){
                            out.writeUTF("HEAD_RESULT");out.writeUTF(token.toString());out.writeUTF(id.toString());out.writeUTF(hash);
                            connection.sendPluginMessage(NETWORK_CHANNEL,bytes.toByteArray());
                        }catch(java.io.IOException ignored){}
                    }));
                return;
            }
            if ("MENTION_PROFILE".equals(type)) {
                networkMentions.update(connection, input);
                return;
            }
            if ("MENTION_DIRECTORY_REQUEST".equals(type)) {
                networkMentions.sendDirectory(connection);
                return;
            }
            if ("TP_SOCIAL".equals(type)) {
                networkTeleport.social(connection, input, networkMentions);
                return;
            }
            if ("TP_ADMIN_REQUEST".equals(type)) {
                networkTeleport.request(connection, input);
                return;
            }
            if ("TP_ADMIN_RESULT".equals(type)) {
                networkTeleport.result(connection, input);
                return;
            }
            if ("VANISH_STATE".equals(type)) {
                UUID playerUuid = UUID.fromString(input.readUTF());
                boolean enabled = input.readBoolean();
                input.readUTF(); // Source server id is retained in Paper audit records.
                boolean manualToggle = input.available() > 0 && input.readBoolean();
                Player source = connection.getPlayer();
                if (!source.getUniqueId().equals(playerUuid)
                    || !source.hasPermission("cctsystem.vanish")) return;
                boolean activeSession = socialSessions.get(playerUuid) == source
                    && !playingServer(source).isEmpty();
                if (enabled) {
                    boolean changed = vanished.add(playerUuid);
                    if (manualToggle && changed && activeSession) {
                        friendStatus(source, false, true);
                    }
                } else {
                    boolean changed = vanished.remove(playerUuid);
                    if (manualToggle && changed && activeSession) {
                        CctRuntime existing = runtime;
                        if (existing != null) {
                            existing.providers().find(IdentityProvider.KEY).ifPresent(identities ->
                                identities.recordSeen(playerUuid, source.getUsername(), Instant.now())
                                    .exceptionally(throwable -> {
                                        logger.warn("Unable to update unvanished player identity", throwable);
                                        return null;
                                    }));
                        }
                        friendStatus(source, true, false);
                    }
                }
                refreshVanishTab();
                return;
            }
            if ("TAB_APPLY".equals(type)) {
                UUID playerUuid = UUID.fromString(input.readUTF());
                String nickname = input.readUTF();
                String rankPrefix = input.readUTF();
                String rankSuffix = input.readUTF();
                Player player = connection.getPlayer();
                if (!player.getUniqueId().equals(playerUuid)
                    || player.getCurrentServer().filter(current -> current == connection).isEmpty()) return;
                VelocityTabIntegration tab = tabIntegration;
                VelocityNickProfiles profiles = nickProfiles;
                if (input.available() > 0) {
                    int titleWeight = input.readInt();
                    String texture = input.readUTF();
                    String signature = input.readUTF();
                    if (!nickname.matches("[A-Za-z0-9_]{3,16}") || texture.length() > 8192
                        || signature.length() > 2048 || connection.getServerInfo().getName().equals("login")) return;
                    if (profiles != null) profiles.apply(player, nickname, texture, signature);
                    if (tab != null) tab.forceSort(playerUuid, titleWeight);
                } else if (profiles != null && profiles.hasNickname(playerUuid)) {
                    return;
                }
                if (tab != null) tab.apply(playerUuid, nickname, rankPrefix, rankSuffix);
                return;
            }
            if ("TAB_RESTORE".equals(type)) {
                UUID playerUuid = UUID.fromString(input.readUTF());
                Player player = connection.getPlayer();
                if (!player.getUniqueId().equals(playerUuid)
                    || player.getCurrentServer().filter(current -> current == connection).isEmpty()) return;
                VelocityTabIntegration tab = tabIntegration;
                if (tab != null) tab.restore(player);
                VelocityNickProfiles profiles = nickProfiles;
                if (profiles != null) profiles.restore(player);
                return;
            }
            if ("TAB_FORCE_SORT".equals(type)) {
                UUID playerUuid = UUID.fromString(input.readUTF());
                int titleWeight = input.readInt();
                Player player = connection.getPlayer();
                if (!player.getUniqueId().equals(playerUuid)
                    || player.getCurrentServer().filter(current -> current == connection).isEmpty()
                    || nickProfiles != null && nickProfiles.hasNickname(playerUuid)) return;
                VelocityTabIntegration tab = tabIntegration;
                if (tab != null) tab.forceSort(playerUuid, titleWeight);
                return;
            }
            if ("PARTY_JUMP".equals(type) || "FRIEND_MESSAGE".equals(type) || "FRIEND_REPLY".equals(type) || "FRIEND_JUMP".equals(type)) {
                var player = connection.getPlayer();
                String arguments = input.readUTF();
                if (arguments.length() > 512 || arguments.chars().anyMatch(Character::isISOControl)
                    || player.getCurrentServer().filter(current -> current == connection).isEmpty()
                    || connection.getServerInfo().getName().equals("login")) return;
                if (type.equals("PARTY_JUMP")) jumpToPartyMember(player, arguments);
                else if (type.equals("FRIEND_REPLY")) replyFriendMessage(player, arguments);
                else forwardFriendMessage(player, arguments, type.equals("FRIEND_JUMP"));
                return;
            }
            if ("CONNECT_LOBBY".equals(type)) {
                proxy.getServer("lobby").ifPresentOrElse(
                    server -> connection.getPlayer().createConnectionRequest(server).fireAndForget(),
                    () -> logger.warn("CCTSystem lobby server is not registered")
                );
                return;
            }
            if ("SHOUT_V2".equals(type)) {
                String rendered = input.readUTF();
                String cooldownMessage = input.available() > 0
                    ? input.readUTF()
                    : "&c全服喊话冷却中，请等待 &e{seconds} 秒";
                if (rendered.isBlank() || rendered.length() > 4096) return;
                Player senderPlayer = connection.getPlayer();
                if (!senderPlayer.hasPermission("cctsystem.shout")) return;
                if (senderPlayer.getCurrentServer().orElse(null) != connection) return;
                if (!acquireShoutCooldown(senderPlayer, cooldownMessage)) return;
                ReloadingChatFilter currentFilter = chatFilter;
                boolean allowMentionAll = senderPlayer.hasPermission("cctsystem.admin")
                    || senderPlayer.hasPermission("cctsystem.mention.all");
                int[] senderColor = allowMentionAll
                    ? networkMentions.colorOf(senderPlayer.getUniqueId())
                    : new int[]{
                        cn.cctstudio.cctsystem.bridge.NetworkMention.DEFAULT_START_RGB,
                        cn.cctstudio.cctsystem.bridge.NetworkMention.DEFAULT_END_RGB
                    };
                var shout = VelocityShout.render(input, rendered,
                    currentFilter == null ? java.util.function.UnaryOperator.identity() : currentFilter::filter,
                    rendered.indexOf('@') >= 0 ? networkMentions.publicProfiles() : Map.of(),
                    allowMentionAll,
                    senderColor[0],
                    senderColor[1]);
                proxy.getAllPlayers().forEach(player -> player.sendMessage(shout.component()));
                if (shout.mentionedAll()) {
                    networkMentions.notifyAllOnline(senderPlayer.getUniqueId(), shout.sender());
                } else {
                    for (var target : shout.targets()) {
                        if (!target.uuid().equals(senderPlayer.getUniqueId())) {
                            networkMentions.notify(target, shout.sender());
                        }
                    }
                }
                return;
            }
            if ("SECURITY_ALERT_V1".equals(type)) {
                String rendered = input.readUTF();
                if (rendered.isBlank() || rendered.length() > 4096) return;
                Component component = LEGACY.deserialize(rendered);
                proxy.getAllPlayers().forEach(player -> player.sendMessage(component));
                return;
            }
            if (!"SHOUT".equals(type)) return;
            String prefix = input.readUTF();
            String identity = input.readUTF();
            String separator = input.readUTF();
            String message = input.readUTF().strip();
            ReloadingChatFilter currentFilter = chatFilter;
            if (currentFilter != null) message = currentFilter.filter(message);
            if (message.isEmpty() || message.length() > 200) return;
            if (!connection.getPlayer().hasPermission("cctsystem.shout")) return;
            if (!acquireShoutCooldown(
                connection.getPlayer(), "&c全服喊话冷却中，请等待 &e{seconds} 秒"
            )) return;
            Component rendered = LEGACY.deserialize(prefix)
                .append(LEGACY.deserialize(identity))
                .append(LEGACY.deserialize(separator))
                .append(Component.text(message));
            proxy.getAllPlayers().forEach(player -> player.sendMessage(rendered));
        } catch (IOException exception) {
            logger.warn("Invalid CCTSystem network message", exception);
        }
    }

    private boolean acquireShoutCooldown(Player player, String message) {
        Instant now = Instant.now();
        Instant[] blockedUntil = new Instant[1];
        shoutCooldowns.compute(player.getUniqueId(), (ignored, current) -> {
            if (current != null && current.isAfter(now)) {
                blockedUntil[0] = current;
                return current;
            }
            return now.plusSeconds(60L);
        });
        if (blockedUntil[0] != null) {
            long millis = Math.max(1L, Duration.between(now, blockedUntil[0]).toMillis());
            long seconds = Math.max(1L, (millis + 999L) / 1000L);
            player.sendMessage(LEGACY.deserialize(message.replace("{seconds}", Long.toString(seconds))));
            return false;
        }
        return true;
    }

    @Subscribe
    public void onProxyShutdown(ProxyShutdownEvent event) {
        VelocityEntryLatencyProbe probe = entryLatencyProbe;
        entryLatencyProbe = null;
        if (probe != null) {
            probe.close();
        }
        CctRuntime existing = runtime;
        runtime = null;
        if (existing == null) {
            return;
        }
        try {
            existing.stop().get(5, TimeUnit.SECONDS);
        } catch (Exception exception) {
            logger.warn("CCTSystem did not stop cleanly", exception);
        }
    }

    @Subscribe
    public void onPlayerLogin(PostLoginEvent event) {
        VelocityNickProfiles profiles = nickProfiles;
        if (profiles != null) profiles.attach(event.getPlayer());
        CctRuntime existing = runtime;
        if (existing == null) {
            return;
        }
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();
        existing.executors().blocking().execute(() -> {
            boolean isHidden = loadVanishState(existing, uuid);
            if (isHidden) {
                vanished.add(uuid);
                refreshVanishTab();
                return;
            }
            existing.providers().find(IdentityProvider.KEY).ifPresent(identities -> identities.recordSeen(
                uuid,
                player.getUsername(),
                Instant.now()
            ).exceptionally(throwable -> {
                logger.warn("Unable to update connected player identity", throwable);
                return null;
            }));
        });
        refreshVanishTab();
    }

    private boolean loadVanishState(CctRuntime current, UUID uuid) {
        var dbOpt = current.providers().find(DatabaseProvider.KEY);
        if (dbOpt.isEmpty()) return false;
        try (var connection = dbOpt.orElseThrow().connection();
             var statement = connection.prepareStatement(
                 "SELECT enabled FROM cct_vanish_profiles WHERE player_uuid = ?"
             )) {
            statement.setBytes(1, java.nio.ByteBuffer.allocate(16)
                .putLong(uuid.getMostSignificantBits())
                .putLong(uuid.getLeastSignificantBits())
                .array());
            try (var result = statement.executeQuery()) {
                return result.next() && result.getBoolean(1);
            }
        } catch (java.sql.SQLException exception) {
            if (!"42S02".equals(exception.getSQLState())) {
                logger.warn("Unable to load vanish state on login for " + uuid, exception);
            }
            return false;
        }
    }

    private final java.util.concurrent.ConcurrentMap<UUID,Player> socialSessions=new java.util.concurrent.ConcurrentHashMap<>();

    private void friendStatus(Player player,boolean joined){
        friendStatus(player, joined, false);
    }

    private void friendStatus(Player player,boolean joined,boolean ignoreVanished){
        partyNotice(player,(joined?"@partyOn|":"@partyOff|")+player.getUsername(),ignoreVanished);
        guildNotice(player,(joined?"@guildOn|":"@guildOff|")+player.getUsername(),ignoreVanished);
        var current=runtime;
        UUID id=player.getUniqueId();
        if(current==null||(!ignoreVanished&&vanished.contains(id))||nickProfiles!=null&&nickProfiles.hasNickname(id))return;
        current.executors().blocking().execute(()->{
            try(var c=current.providers().find(DatabaseProvider.KEY).orElseThrow().connection();
                var st=c.prepareStatement("""
                    INSERT INTO cct_social_inbox(uid,message,expires)
                    SELECT o.uid,?,UTC_TIMESTAMP()+INTERVAL 10 SECOND
                    FROM cct_friends f JOIN cct_presence o ON o.uid=IF(f.a=?,f.b,f.a)
                    WHERE f.state='friends' AND (f.a=? OR f.b=?)
                    AND o.node<>'login' AND o.updated>UTC_TIMESTAMP()-INTERVAL 30 SECOND
                    AND NOT EXISTS(SELECT 1 FROM cct_social_preferences v WHERE v.setting_value=1
                      AND ((v.uid=? AND v.setting_id=3) OR (v.uid=o.uid AND v.setting_id=101)))
                    AND NOT EXISTS(SELECT 1 FROM cct_nickname_profiles n WHERE n.player_uuid=UUID_TO_BIN(?) AND n.enabled=1)
                    """)){
                st.setString(1,(joined?"@online|":"@offline|")+player.getUsername());
                for(int i=2;i<=6;i++)st.setString(i,id.toString());
                st.executeUpdate();
            }catch(java.sql.SQLException error){logger.warn("Friend presence notification failed",error);}
        });
    }

    private final PartyLifecycle parties=new PartyLifecycle();

    private static String playingServer(Player player){
        if(!player.isActive())return "";
        return player.getCurrentServer().map(sc->sc.getServerInfo().getName())
            .filter(name->!name.equalsIgnoreCase("login")).orElse("");
    }

    private void sweepParties(){
        var current=runtime;
        if(current==null)return;
        try(var c=current.providers().find(DatabaseProvider.KEY).orElseThrow().connection()){
            parties.sweep(c,id->proxy.getPlayer(id).map(p->!playingServer(p).isEmpty()).orElse(false),
                TimeUnit.NANOSECONDS.toSeconds(System.nanoTime()));
        }catch(Exception ex){logger.warn("Party cleanup failed",ex);}
    }

    private void followParty(Player captain,String destination){
        var current=runtime;
        if(current==null || vanished.contains(captain.getUniqueId()))return;
        current.executors().blocking().execute(()->{
            try(var c=current.providers().find(DatabaseProvider.KEY).orElseThrow().connection()){
                var followers=PartyLifecycle.followers(c,captain.getUniqueId());
                if(!playingServer(captain).equals(destination))return;
                proxy.getServer(destination).ifPresent(target->{
                    for(UUID id:followers)proxy.getPlayer(id).ifPresent(member->{
                        String from=playingServer(member);
                        if(from.isEmpty()||from.equals(destination))return;
                        member.createConnectionRequest(target).connect().whenComplete((result,error)->{
                            if(error==null&&result.isSuccessful())return;
                            if(member.isActive()&&!playingServer(member).equals(destination))
                                member.sendMessage(LEGACY.deserialize("&9派对 > &c未能跟随队长切换服务器，请稍后重试."));
                        });
                    });
                });
            }catch(Exception error){logger.warn("Party follow failed",error);}
        });
    }

    private void jumpToPartyMember(Player sender,String name) {
        var current=runtime;
        var peer=proxy.getPlayer(name).orElse(null);
        if(current==null||peer==null||sender==peer){sender.sendMessage(LEGACY.deserialize("&c无法前往该队员所在子服."));return;}
        current.executors().blocking().execute(()->{
            try(var c=current.providers().find(DatabaseProvider.KEY).orElseThrow().connection()){
                if(!PartyLifecycle.canJump(c,sender.getUniqueId(),peer.getUniqueId())||vanished.contains(peer.getUniqueId())
                    || nickProfiles!=null&&nickProfiles.hasNickname(peer.getUniqueId()) || playingServer(peer).isEmpty()
                    || playingServer(sender).isEmpty()){
                    sender.sendMessage(LEGACY.deserialize("&c无法前往该队员所在子服."));return;
                }
                proxy.getServer(playingServer(peer)).ifPresent(server->sender.createConnectionRequest(server).fireAndForget());
            }catch(Exception error){logger.warn("Party jump failed",error);}
        });
    }

    private void partyNotice(Player player,String notice) {
        partyNotice(player, notice, false);
    }

    private void partyNotice(Player player,String notice,boolean ignoreVanished) {
        var current=runtime;
        UUID id=player.getUniqueId();
        if(current==null || (!ignoreVanished && vanished.contains(id))
            || nickProfiles!=null && nickProfiles.hasNickname(id))return;
        current.executors().blocking().execute(()->{
            try(var c=current.providers().find(DatabaseProvider.KEY).orElseThrow().connection();
                var st=c.prepareStatement("""
                    INSERT INTO cct_social_inbox(uid,gid,message,expires)
                    SELECT peer.uid,peer.gid,?,UTC_TIMESTAMP()+INTERVAL 10 SECOND
                    FROM cct_members actor JOIN cct_members peer ON peer.gid=actor.gid AND peer.uid<>actor.uid
                    JOIN cct_presence o ON o.uid=peer.uid AND o.node<>'login' AND o.updated>UTC_TIMESTAMP()-INTERVAL 30 SECOND
                    WHERE actor.uid=? AND actor.kind='party' AND actor.role<>'pending' AND peer.role<>'pending'
                    AND NOT EXISTS(SELECT 1 FROM cct_social_preferences v WHERE v.uid=actor.uid AND v.setting_id=3 AND v.setting_value=1)
                    AND NOT EXISTS(SELECT 1 FROM cct_nickname_profiles n WHERE n.player_uuid=UUID_TO_BIN(actor.uid) AND n.enabled=1)
                    """)){
                st.setString(1,notice);
                st.setString(2,id.toString());
                st.executeUpdate();
            }catch(java.sql.SQLException error){logger.warn("Party travel notification failed",error);}
        });
    }

    private void guildNotice(Player player,String notice) {
        guildNotice(player, notice, false);
    }

    private void guildNotice(Player player,String notice,boolean ignoreVanished) {
        var current=runtime;
        UUID id=player.getUniqueId();
        if(current==null || (!ignoreVanished && vanished.contains(id))
            || nickProfiles!=null && nickProfiles.hasNickname(id))return;
        current.executors().blocking().execute(()->{
            try(var c=current.providers().find(DatabaseProvider.KEY).orElseThrow().connection();
                var st=c.prepareStatement("""
                    INSERT INTO cct_social_inbox(uid,gid,message,expires)
                    SELECT peer.uid,peer.gid,?,UTC_TIMESTAMP()+INTERVAL 10 SECOND
                    FROM cct_members actor JOIN cct_members peer ON peer.gid=actor.gid AND peer.uid<>actor.uid
                    JOIN cct_presence o ON o.uid=peer.uid AND o.node<>'login' AND o.updated>UTC_TIMESTAMP()-INTERVAL 30 SECOND
                    WHERE actor.uid=? AND actor.kind='guild' AND actor.role<>'pending' AND peer.role<>'pending'
                    AND NOT EXISTS(SELECT 1 FROM cct_social_preferences v WHERE v.uid=actor.uid AND v.setting_id=3 AND v.setting_value=1)
                    AND NOT EXISTS(SELECT 1 FROM cct_nickname_profiles n WHERE n.player_uuid=UUID_TO_BIN(actor.uid) AND n.enabled=1)
                    """)){
                st.setString(1,notice);
                st.setString(2,id.toString());
                st.executeUpdate();
            }catch(java.sql.SQLException error){logger.warn("Guild presence notification failed",error);}
        });
    }

    @Subscribe
    public void checkTabAfterSwitch(com.velocitypowered.api.event.player.ServerPostConnectEvent event) {
        var player = event.getPlayer();
        var connection = player.getCurrentServer().orElse(null);
        if (connection == null || !proxy.getPluginManager().isLoaded("tab")) return;
        proxy.getScheduler().buildTask(this, () -> {
            if (player.isActive() && player.getCurrentServer().orElse(null) == connection)
                TabRecovery.check(proxy, player, vanished, logger);
        }).delay(2, java.util.concurrent.TimeUnit.SECONDS).schedule();
    }

    @Subscribe
    public void guildWelcome(com.velocitypowered.api.event.player.ServerPostConnectEvent event) {
        var player = event.getPlayer();
        var current = runtime;
        var previous = event.getPreviousServer();
        String destination=player.getCurrentServer().map(sc->sc.getServerInfo().getName()).orElse("login");
        if(current==null || destination.equalsIgnoreCase("login"))return;
        if(previous!=null && !previous.getServerInfo().getName().equalsIgnoreCase("login")){
            followParty(player,destination);
            String from=previous.getServerInfo().getName();
            if(!from.equalsIgnoreCase(destination))partyNotice(player,"@travel|"+player.getUsername()+"|"+from+"|"+destination);
            return;
        }
        if(socialSessions.put(player.getUniqueId(),player)==player)return;
        proxy.getScheduler().buildTask(this,()->{
            if(player.isActive()&&socialSessions.get(player.getUniqueId())==player)friendStatus(player,true);
        }).delay(2,java.util.concurrent.TimeUnit.SECONDS).schedule();
        current.executors().blocking().execute(() -> {
            try (var connection = current.providers().find(DatabaseProvider.KEY).orElseThrow().connection();
                 var statement = connection.prepareStatement("""
                     SELECT g.name,g.motd1,g.motd2,g.motd3 FROM cct_groups g JOIN cct_members m ON g.id=m.gid
                     WHERE m.uid=? AND m.kind='guild' AND m.role<>'pending'
                     """)) {
                statement.setString(1, player.getUniqueId().toString());
                try (var rows = statement.executeQuery()) {
                    if (!rows.next()) return;
                    var banner = Component.text().append(LEGACY.deserialize("&2&m---------------------------------------------"))
                        .appendNewline().append(LEGACY.deserialize("&a公会公告  &6" + rows.getString(1)));
                    boolean visible = false;
                    for (int i = 2; i <= 4; i++) {
                        String line = rows.getString(i);
                        if (line.isBlank()) continue;
                        visible = true;
                        banner.appendNewline().append(LEGACY.deserialize("&f" + line));
                    }
                    if (visible && player.isActive()) player.sendMessage(banner.appendNewline()
                        .append(LEGACY.deserialize("&2&m---------------------------------------------")).build());
                }
            } catch (Exception error) {
                logger.warn("Unable to read guild welcome", error);
            }
        });
    }

    @Subscribe
    public void onPlayerDisconnect(DisconnectEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        if(socialSessions.remove(uuid,event.getPlayer()))friendStatus(event.getPlayer(),false);
        networkMentions.forget(uuid);
        VelocityNickProfiles profiles = nickProfiles;
        if (profiles != null) profiles.forget(uuid);
        VelocityTabIntegration tab = tabIntegration;
        if (tab != null) tab.forget(uuid);
    }

    @Subscribe
    public void onProxyPing(ProxyPingEvent event) {
        int visible = (int) proxy.getAllPlayers().stream()
            .filter(player -> !vanished.contains(player.getUniqueId()))
            .count();
        ServerPing current = event.getPing();
        ServerPing.Builder updated = current.asBuilder().onlinePlayers(visible);
        CctRuntime existing = runtime;
        if (existing != null) {
            String versionName = existing.config().serverList().versionName();
            if (!versionName.isBlank()) {
                updated.version(new ServerPing.Version(
                    current.getVersion().getProtocol(),
                    versionName
                ));
            }
        }
        event.setPing(updated.build());
    }

    private Path prepareConfig() {
        try {
            Files.createDirectories(dataDirectory);
            Path config = dataDirectory.resolve("config.yml");
            if (Files.notExists(config)) {
                try (InputStream input = getClass().getResourceAsStream("/config.yml")) {
                    if (input == null) {
                        throw new IllegalStateException("Default CCTSystem config is missing from the JAR");
                    }
                    new ConfigLoader().writeProxyDefaults(input, config);
                }
            }
            return config;
        } catch (IOException exception) {
            throw new IllegalStateException("Unable to prepare CCTSystem config", exception);
        }
    }

    public java.util.concurrent.CompletionStage<Void> observeNetworkLag(boolean recovered, java.util.Collection<UUID> affected) {
        var compensation = lagCompensation;
        if (compensation == null) return CompletableFuture.completedFuture(null);
        return compensation.observe(recovered, affected);
    }

    private void configurePremiumLogin(CctRuntime created) {
        try {
            PremiumLoginConfig premium = PremiumLoginConfig.load(dataDirectory);
            if (!premium.enabled()) return;
            if (proxy.getConfiguration().isOnlineMode()) {
                logger.warn("Java login requires an offline-mode Velocity proxy");
                return;
            }
            if (!created.config().database().enabled()) {
                logger.warn("Java login requires the shared CCTSystem database on Velocity");
                return;
            }
            var loginServer = proxy.getServer(premium.loginServer()).orElseThrow();
            var handler = new VelocityPremiumLogin(premium, loginServer, created, proxy);
            proxy.getEventManager().register(this, handler);
            proxy.getCommandManager().register(
                proxy.getCommandManager().metaBuilder("premium").plugin(this).build(), handler
            );
        } catch (IOException | RuntimeException exception) {
            logger.warn("Java login was disabled on Velocity. Check premium-login.yml and the configured login server.");
        }
    }

    private void configureInfrastructure(CctRuntime created) {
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
        if (config.bridge().enabled()) {
            BridgeRpcRouter router = new BridgeRpcRouter();
            created.providers().register(BridgeProvider.KEY, router);
            if (lagCompensation != null) lagCompensation.register(router);
            Set<Capability> baseCapabilities = new HashSet<>();
            if (config.roles().contains(NodeRole.NETWORK_AUTHORITY)) {
                VelocityEntryLatencyProbe probe = new VelocityEntryLatencyProbe();
                probe.start();
                entryLatencyProbe = probe;
                baseCapabilities.add(Capability.NETWORK_STATUS_READ);
                router.register(Capability.NETWORK_STATUS_READ.value(), ignored -> networkStatus());
                if (proxy.getPluginManager().getPlugin("luckperms").isPresent()) {
                    baseCapabilities.add(Capability.PROFILE_READ);
                    router.register(Capability.PROFILE_READ.value(), this::playerProfile);
                }
            }
            BridgeClient bridge = new BridgeClient(
                config,
                PlatformType.VELOCITY,
                created.bootId(),
                "1.0.0",
                () -> {
                    Set<Capability> result = new HashSet<>(baseCapabilities);
                    result.addAll(created.activeCapabilities());
                    return Set.copyOf(result);
                },
                router,
                created.executors(),
                logger
            );
            created.addAfterModules(bridge);
            if (config.roles().contains(NodeRole.PROXY)) {
                proxy.getCommandManager().register(
                    proxy.getCommandManager().metaBuilder("discordbind").plugin(this).build(),
                    new VelocityDiscordBinding(bridge)
                );
            }
        }
        if (proxy.getPluginManager().getPlugin("skinsrestorer").isPresent()) {
            SkinsRestorerInstaller.install(created);
        }
        created.registerModule(new SkinAvatarRpcModule());
        created.registerModule(new VelocityAdminRpcModule(proxy, dataDirectory, () -> chatFilter));
    }

    private CompletableFuture<com.fasterxml.jackson.databind.JsonNode> networkStatus() {
        ObjectNode root = JSON.createObjectNode();
        root.put("onlinePlayers", proxy.getAllPlayers().stream()
            .filter(player -> !vanished.contains(player.getUniqueId())).count());
        VelocityEntryLatencyProbe probe = entryLatencyProbe;
        Integer entryLatencyMs = probe == null ? null : probe.currentLatencyMs();
        if (entryLatencyMs != null) {
            root.put("entryLatencyMs", entryLatencyMs);
        }
        ArrayNode servers = root.putArray("servers");
        proxy.getAllServers().stream()
            .sorted(java.util.Comparator.comparing(server -> server.getServerInfo().getName()))
            .forEach(server -> {
                ObjectNode item = servers.addObject();
                item.put("id", server.getServerInfo().getName());
                item.put("onlinePlayers", server.getPlayersConnected().stream()
                    .filter(player -> !vanished.contains(player.getUniqueId())).count());
                item.put("registered", true);
            });
        return CompletableFuture.completedFuture(root);
    }

    private CompletableFuture<com.fasterxml.jackson.databind.JsonNode> playerProfile(
        com.fasterxml.jackson.databind.JsonNode payload
    ) {
        if (payload == null || !payload.path("playerUuid").isTextual()) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Invalid player profile request"));
        }
        final UUID playerUuid;
        try {
            playerUuid = UUID.fromString(payload.path("playerUuid").textValue());
        } catch (IllegalArgumentException exception) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Invalid player profile request"));
        }
        LuckPerms luckPerms = LuckPermsProvider.get();
        return luckPerms.getUserManager().loadUser(playerUuid).thenApply(user -> {
            ObjectNode result = JSON.createObjectNode();
            // This authenticated profile is private; vanish only hides public presence.
            var connectedPlayer = proxy.getPlayer(playerUuid);
            result.put("online", connectedPlayer.isPresent());
            connectedPlayer.flatMap(player -> player.getCurrentServer())
                .ifPresentOrElse(connection -> result.put("serverId", connection.getServerInfo().getName()),
                    () -> result.putNull("serverId"));
            connectedPlayer.ifPresentOrElse(player -> {
                var address = player.getRemoteAddress().getAddress();
                if (address == null) result.putNull("connectionIp");
                else result.put("connectionIp", address.getHostAddress());
            }, () -> result.putNull("connectionIp"));
            String primaryGroup = profilePrimaryGroup(luckPerms, user, membershipGroups());
            result.put("primaryGroup", primaryGroup);
            String customTitle = user.getCachedData().getMetaData().getMetaValue("cct-title");
            boolean hasManagedTitle = user.getNodes(NodeType.PREFIX).stream()
                .anyMatch(node -> node.getValue() && !node.hasExpired() && node.getPriority() == 10_000);
            String effectivePrefix = user.getCachedData().getMetaData().getPrefix();
            String prefix = hasManagedTitle || customTitle == null || customTitle.isBlank()
                ? effectivePrefix : customTitle;
            if (prefix == null || prefix.isBlank()) {
                result.putNull("title");
            } else {
                result.put("title", prefix);
            }
            return result;
        });
    }

    private Set<String> membershipGroups() {
        CctRuntime existing = runtime;
        if (existing == null) return Set.of();
        return existing.config().membership().managedGroups();
    }

    static String profilePrimaryGroup(LuckPerms luckPerms, User user, Set<String> managed) {
        Set<String> candidates = new HashSet<>();
        String reportedPrimary = user.getPrimaryGroup().toLowerCase(Locale.ROOT);
        if (!managed.contains(reportedPrimary)) {
            candidates.add(reportedPrimary);
        }
        user.getNodes(NodeType.INHERITANCE).stream()
            .filter(node -> node.getValue() && !node.hasExpired())
            .map(node -> node.getGroupName().toLowerCase(Locale.ROOT))
            .filter(group -> !managed.contains(group))
            .forEach(candidates::add);
        return candidates.stream()
            .max(Comparator.<String>comparingInt(group -> groupWeight(luckPerms, group))
                .thenComparing(Comparator.naturalOrder()))
            .orElse("default");
    }

    private static int groupWeight(LuckPerms luckPerms, String groupName) {
        Group group = luckPerms.getGroupManager().getGroup(groupName);
        return group == null ? Integer.MIN_VALUE : group.getWeight().orElse(0);
    }

    private void refreshVanishTab() {
        for (Player viewer : proxy.getAllPlayers()) {
            for (UUID hidden : vanished) {
                if (!viewer.getUniqueId().equals(hidden)
                    && !viewer.hasPermission("cctsystem.vanish.see")) {
                    viewer.getTabList().removeEntry(hidden);
                }
            }
        }
    }
}
