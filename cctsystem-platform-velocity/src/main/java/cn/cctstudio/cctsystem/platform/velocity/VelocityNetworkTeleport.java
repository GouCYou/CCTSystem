package cn.cctstudio.cctsystem.platform.velocity;

import cn.cctstudio.cctsystem.storage.mysql.DatabaseAccess;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executor;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.luckperms.api.LuckPerms;
import net.luckperms.api.LuckPermsProvider;
import net.luckperms.api.model.group.Group;
import net.luckperms.api.model.user.User;
import net.luckperms.api.node.NodeType;

final class VelocityNetworkTeleport {
    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.legacyAmpersand();
    private static final Pattern COLOR_CODE =
        Pattern.compile("(?i)&x(&[0-9a-f]){6}|&#[0-9a-f]{6}|&[0-9a-fr]");

    private record OfflineLocation(
        UUID uuid,
        String name,
        String serverId,
        String world,
        double x,
        double y,
        double z,
        float yaw,
        float pitch
    ) {}

    private record Transfer(
        UUID token,
        UUID administrator,
        RegisteredServer server,
        UUID moverId,
        String mover,
        String moverColor,
        UUID targetId,
        String target,
        String targetColor,
        OfflineLocation offlineLocation,
        boolean consent,
        long deadline
    ) {}

    private final Object plugin;
    private final ProxyServer proxy;
    private final MinecraftChannelIdentifier channel;
    private final Supplier<DatabaseAccess> databaseSupplier;
    private final Supplier<Executor> executorSupplier;
    private final ConcurrentMap<UUID, Transfer> pending = new ConcurrentHashMap<>();

    VelocityNetworkTeleport(
        Object plugin,
        ProxyServer proxy,
        MinecraftChannelIdentifier channel,
        Supplier<DatabaseAccess> databaseSupplier,
        Supplier<Executor> executorSupplier
    ) {
        this.plugin = plugin;
        this.proxy = proxy;
        this.channel = channel;
        this.databaseSupplier = databaseSupplier;
        this.executorSupplier = executorSupplier;
    }

    // Bind both participants to their actual server connections, not just their names.
    private record Invite(UUID id, ServerConnection sender, ServerConnection recipient,
                          String from, String to, boolean here, long expires, boolean accepted) {
        ServerConnection mover() { return here ? recipient : sender; }
        ServerConnection destination() { return here ? sender : recipient; }
        boolean valid() { return current(sender) && current(recipient) && System.currentTimeMillis()<expires; }
    }
    private final ConcurrentMap<UUID,Invite> invites = new ConcurrentHashMap<>();
    private record Check(ServerConnection connection, Runnable allow, Runnable deny) {}
    private final ConcurrentMap<UUID,Check> checks = new ConcurrentHashMap<>();

    private boolean packet(ServerConnection connection, String... fields) {
        if (!current(connection)) return false;
        try (var bytes=new ByteArrayOutputStream(); var out=new DataOutputStream(bytes)) {
            for (String field:fields) out.writeUTF(field);
            return connection.sendPluginMessage(channel,bytes.toByteArray());
        } catch(IOException ex) { return false; }
    }

    private void verify(ServerConnection c, boolean consent, Runnable allow, Runnable deny) {
        UUID token=UUID.randomUUID();
        Check check=new Check(c,allow,deny);
        checks.put(token,check);
        Runnable timeout=()->{ if(checks.remove(token,check)) deny.run(); };
        if(!packet(c,"TP_CHECK",token.toString(),Boolean.toString(consent))) timeout.run();
        else proxy.getScheduler().buildTask(plugin,timeout).delay(Duration.ofSeconds(4)).schedule();
    }

    void social(ServerConnection origin, DataInputStream input, VelocityNetworkMentions directory) throws IOException {
        if(!current(origin)||isLogin(origin)) return;
        String op=input.readUTF();
        UUID id=UUID.fromString(input.readUTF());
        if(op.equals("checked")){
            boolean ok=Boolean.parseBoolean(input.readUTF());
            Check check=checks.get(id);
            if(check!=null && check.connection()==origin && checks.remove(id,check))
                (ok?check.allow():check.deny()).run();
            return;
        }
        if(op.equals("ask")){
            String name=input.readUTF();
            boolean here=Boolean.parseBoolean(input.readUTF());
            long ttl=Math.clamp(Long.parseLong(input.readUTF()),1000L,600000L);
            var profiles=directory.publicProfiles();
            var target=profiles.get(name.toLowerCase(Locale.ROOT));
            var from=profiles.values().stream().filter(p->p.connection()==origin).findFirst().orElse(null);
            if(target==null || from==null || target.connection().getServer().equals(origin.getServer())
                    || isLogin(target.connection()) || "overhonor".equalsIgnoreCase(target.connection().getServerInfo().getName())){
                packet(origin,"TP_END",id.toString(),"missing");
                return;
            }
            Invite invite=new Invite(id,origin,target.connection(),from.name(),target.name(),here,
                System.currentTimeMillis()+ttl,false);
            if(invites.putIfAbsent(id,invite)!=null)return;
            if(!packet(invite.recipient(),"TP_OFFER",id.toString(),from.uuid().toString(),from.name(),
                    Boolean.toString(here),Long.toString(ttl))){
                invites.remove(id,invite);
                packet(origin,"TP_END",id.toString(),"missing");
                return;
            }
            proxy.getScheduler().buildTask(plugin,()->{
                var old=invites.remove(id);
                if(old!=null) end(old,"expired");
            }).delay(Duration.ofMillis(ttl+30000)).schedule();
            return;
        }
        Invite i=invites.get(id);
        if(i==null || origin!=i.sender() && origin!=i.recipient())return;
        // Older backends omit the optional cancellation reason.
        if (op.equals("cancel") && input.available() > 0 && "moved".equals(input.readUTF())
                && i.valid() && i.accepted() && origin == i.mover()) {
            if (invites.remove(id, i)) packet(i.destination(), "TP_END", id.toString(), "moved");
            return;
        }
        if(!i.valid() || op.equals("cancel") || op.equals("expired")){
            if(invites.remove(id,i)) end(i,op.equals("expired")?"expired":"cancel");
        } else if(op.equals("go") && i.accepted() && origin==i.mover()){
            if(!invites.remove(id,i))return;
            Player mover=origin.getPlayer(),target=i.destination().getPlayer();
            startTransfer(mover,mover,origin,i.destination().getServer(),target.getUniqueId(),
                i.here()?i.from():i.to(),"",null,true);
        } else if(origin==i.recipient() && !i.accepted()){
            switch(op){
                case "shown" -> packet(i.sender(),"TP_SENT",id.toString(),i.to(),Boolean.toString(i.here()));
                case "accept" -> {
                    Invite accepted=new Invite(id,i.sender(),i.recipient(),i.from(),i.to(),i.here(),
                        System.currentTimeMillis()+30000,true);
                    if(!invites.replace(id,i,accepted))return;
                    packet(i.sender(),"TP_END",id.toString(),"accepted");
                    packet(i.mover(),"TP_WARM",id.toString(),i.destination().getPlayer().getUniqueId().toString(),
                        i.here()?i.from():i.to());
                }
                case "deny","missing","duel" -> { if(invites.remove(id,i))end(i,op); }
            }
        }
    }

    private void end(Invite invite,String reason){
        packet(invite.sender(),"TP_END",invite.id().toString(),reason);
        packet(invite.recipient(),"TP_END",invite.id().toString(),reason);
    }

    void request(ServerConnection origin, DataInputStream input) throws IOException {
        String moverName = input.readUTF();
        String targetName = input.readUTF();
        Player administrator = origin.getPlayer();
        // Paper checks permissions, including backend-only OP. The proxy accepts the
        // assertion only from the backend currently serving this player.
        if (input.available() != 0 || !current(origin) || isLogin(origin)
            || moverName.length() > 32 || targetName.length() > 32) return;
        Player mover = moverName.isEmpty() ? administrator : proxy.getPlayer(moverName).orElse(null);
        Player target = proxy.getPlayer(targetName).orElse(null);
        var source = mover == null ? null : mover.getCurrentServer().orElse(null);
        if (source == null || isLogin(source)) {
            message(administrator, "找不到指定的在线玩家，或该玩家正在登录.", false);
            return;
        }
        var destination = target == null ? null : target.getCurrentServer().orElse(null);
        if (target != null && destination != null && !isLogin(destination)) {
            if (mover == target) {
                message(administrator, "传送目标已经在当前位置.", true);
                return;
            }
            startTransfer(administrator, mover, source, destination.getServer(), target.getUniqueId(),
                target.getUsername(), cachedColor(target.getUniqueId()), null, false);
            return;
        }
        // Online player is still on the login server: do not treat as offline location.
        if (target != null && (destination == null || isLogin(destination))) {
            message(administrator, "该玩家正在登录，暂无法传送.", false);
            return;
        }
        if (targetName.isBlank()) {
            message(administrator, "找不到指定的在线玩家，也没有该玩家的下线位置记录.", false);
            return;
        }
        lookupOfflineAndTeleport(administrator, mover.getUniqueId(), targetName);
    }

    private void lookupOfflineAndTeleport(Player administrator, UUID moverId, String targetName) {
        DatabaseAccess database = databaseSupplier.get();
        Executor executor = executorSupplier.get();
        if (database == null || executor == null) {
            message(administrator, "找不到指定的在线玩家，或下线位置服务暂不可用.", false);
            return;
        }
        UUID adminId = administrator.getUniqueId();
        CompletableFuture.supplyAsync(() -> queryLastLocation(database, targetName), executor)
            .whenComplete((found, failure) -> {
                Player admin = proxy.getPlayer(adminId).orElse(null);
                if (admin == null || !admin.isActive()) return;
                if (failure != null || found.isEmpty()) {
                    message(admin, "找不到指定的在线玩家，也没有该玩家的下线位置记录.", false);
                    return;
                }
                OfflineLocation location = found.get();
                String targetColor = loadColor(location.uuid());
                Player mover = proxy.getPlayer(moverId).orElse(null);
                var source = mover == null ? null : mover.getCurrentServer().orElse(null);
                if (source == null || isLogin(source)) {
                    message(admin, "找不到指定的在线玩家，或该玩家正在登录.", false);
                    return;
                }
                RegisteredServer targetServer = resolveServer(location.serverId()).orElse(null);
                if (targetServer == null) {
                    message(admin, "目标玩家最后下线的子服当前不可用.", false);
                    return;
                }
                startTransfer(admin, mover, source, targetServer, location.uuid(), location.name(), targetColor, location, false);
            });
    }

    private void startTransfer(
        Player administrator,
        Player mover,
        ServerConnection source,
        RegisteredServer destination,
        UUID targetId,
        String targetName,
        String targetColor,
        OfflineLocation offlineLocation, boolean consent
    ) {
        var target = offlineLocation==null ? proxy.getPlayer(targetId).flatMap(Player::getCurrentServer).orElse(null) : null;
        Runnable denied=()->message(administrator,"玩家正在对局或当前无法传送.",false);
        Runnable ready=()->{
            if(!current(source) || offlineLocation==null && (target==null || !current(target) || !target.getServer().equals(destination))){
                denied.run();
                return;
            }
            connect(administrator,mover,source,destination,targetId,targetName,targetColor,offlineLocation,consent);
        };
        Runnable checkMover=()->verify(source,consent,ready,denied);
        if(target!=null)verify(target,consent,checkMover,denied);
        else checkMover.run();
    }

    private void connect(Player administrator,Player mover,ServerConnection source,RegisteredServer destination,
                         UUID targetId,String targetName,String targetColor,OfflineLocation offlineLocation,boolean consent) {
        UUID moverId = mover.getUniqueId();
        var transfer = new Transfer(
            UUID.randomUUID(),
            administrator.getUniqueId(),
            destination,
            moverId,
            mover.getUsername(),
            cachedColor(moverId),
            targetId,
            targetName,
            targetColor,
            offlineLocation, consent,
            System.currentTimeMillis() + 15_000
        );
        if (pending.putIfAbsent(moverId, transfer) != null) {
            message(administrator, "该玩家正在传送，请稍后重试.", false);
            return;
        }
        proxy.getScheduler().buildTask(plugin, () -> finish(moverId, transfer, "failed"))
            .delay(Duration.ofSeconds(15)).schedule();
        if (source.getServer().equals(transfer.server())) {
            arrive(mover, transfer);
        } else {
            mover.createConnectionRequest(transfer.server()).connect().whenComplete((result, failure) -> {
                boolean connected = mover.getCurrentServer().filter(c -> c.getServer().equals(transfer.server())).isPresent();
                if (failure != null || (!result.isSuccessful() && !connected)) {
                    finish(moverId, transfer, "failed");
                    return;
                }
                arrive(mover, transfer);
            });
        }
    }

    private void arrive(Player mover, Transfer transfer) {
        UUID moverId = mover.getUniqueId();
        if (pending.get(moverId) != transfer) return;
        var connection = mover.getCurrentServer().filter(c -> c.getServer().equals(transfer.server())).orElse(null);
        if (connection == null) {
            finish(moverId, transfer, "failed");
            return;
        }
        if (transfer.offlineLocation() == null) {
            Player target = proxy.getPlayer(transfer.targetId()).orElse(null);
            if (target == null || target.getCurrentServer().filter(c -> c.getServer().equals(transfer.server())).isEmpty()) {
                finish(moverId, transfer, "failed");
                return;
            }
            sendArriveOnline(moverId, connection, target.getUniqueId(), transfer);
        } else {
            sendArriveLocation(moverId, connection, transfer.offlineLocation(), transfer);
        }
    }

    private void sendArriveOnline(UUID moverId, ServerConnection connection, UUID targetId, Transfer transfer) {
        try {
            var bytes = new ByteArrayOutputStream();
            try (var output = new DataOutputStream(bytes)) {
                output.writeUTF(transfer.consent() ? "TP_SOCIAL_ARRIVE" : "TP_ADMIN_ARRIVE");
                output.writeUTF(transfer.token().toString());
                output.writeUTF(targetId.toString());
                output.writeLong(transfer.deadline());
            }
            if (!connection.sendPluginMessage(channel, bytes.toByteArray())) finish(moverId, transfer, "failed");
        } catch (IOException exception) {
            finish(moverId, transfer, "failed");
        }
    }

    private void sendArriveLocation(UUID moverId, ServerConnection connection, OfflineLocation loc, Transfer transfer) {
        try {
            var bytes = new ByteArrayOutputStream();
            try (var output = new DataOutputStream(bytes)) {
                output.writeUTF("TP_ADMIN_ARRIVE_LOC");
                output.writeUTF(transfer.token().toString());
                output.writeUTF(loc.world());
                output.writeDouble(loc.x());
                output.writeDouble(loc.y());
                output.writeDouble(loc.z());
                output.writeFloat(loc.yaw());
                output.writeFloat(loc.pitch());
                output.writeLong(transfer.deadline());
            }
            if (!connection.sendPluginMessage(channel, bytes.toByteArray())) finish(moverId, transfer, "failed");
        } catch (IOException exception) {
            finish(moverId, transfer, "failed");
        }
    }

    void result(ServerConnection connection, DataInputStream input) throws IOException {
        String token = input.readUTF();
        String result = input.readUTF();
        UUID mover = connection.getPlayer().getUniqueId();
        var transfer = pending.get(mover);
        if (input.available() != 0 || !current(connection) || transfer == null
            || !connection.getServer().equals(transfer.server()) || !transfer.token().toString().equals(token)) return;
        finish(mover, transfer, result);
    }

    private void finish(UUID mover, Transfer transfer, String result) {
        if (!pending.remove(mover, transfer)) return;
        proxy.getPlayer(transfer.administrator()).ifPresent(player -> {
            if (transfer.consent()) {
                boolean ok="ok".equals(result);
                message(player,ok?"已传送至 "+transfer.target():"跨服传送未完成.",ok);
                return;
            }
            if ("ok".equals(result)) {
                Component targetId = coloredId(transfer.target(), transfer.targetColor());
                OfflineLocation loc = transfer.offlineLocation();
                if (loc != null) {
                    String coords = serverDisplayName(loc.serverId()) + " " + loc.world() + " "
                        + (int) Math.floor(loc.x()) + ", " + (int) Math.floor(loc.y()) + ", " + (int) Math.floor(loc.z());
                    if (transfer.moverId().equals(transfer.administrator())) {
                        player.sendMessage(boldText("已传送至离线玩家 ", NamedTextColor.GREEN)
                            .append(targetId)
                            .append(boldText(" 的下线位置（" + coords + "）.", NamedTextColor.GREEN)));
                    } else {
                        player.sendMessage(boldText("已将 ", NamedTextColor.GREEN)
                            .append(coloredId(transfer.mover(), transfer.moverColor()))
                            .append(boldText(" 传送至离线玩家 ", NamedTextColor.GREEN))
                            .append(targetId)
                            .append(boldText(" 的下线位置（" + coords + "）.", NamedTextColor.GREEN)));
                    }
                } else {
                    player.sendMessage(boldText("已将 ", NamedTextColor.GREEN)
                        .append(coloredId(transfer.mover(), transfer.moverColor()))
                        .append(boldText(" 传送至 ", NamedTextColor.GREEN))
                        .append(targetId)
                        .append(boldText(" 身边.", NamedTextColor.GREEN)));
                }
            } else if ("world-missing".equals(result)) {
                player.sendMessage(boldText("玩家 ", NamedTextColor.RED)
                    .append(coloredId(transfer.target(), transfer.targetColor()))
                    .append(boldText(" 下线所在的世界不存在或未加载.", NamedTextColor.RED)));
            } else {
                message(player, "传送未完成，目标可能已离开或换服.", false);
            }
        });
    }

    private Optional<OfflineLocation> queryLastLocation(DatabaseAccess database, String name) {
        try (Connection connection = database.connection();
             PreparedStatement statement = connection.prepareStatement("""
                 SELECT player_uuid, player_name, server_id, world_name, x, y, z, yaw, pitch
                 FROM cct_player_last_locations
                 WHERE LOWER(player_name) = LOWER(?)
                 ORDER BY updated_at DESC
                 LIMIT 1
                 """)) {
            statement.setString(1, name.strip());
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) return Optional.empty();
                return Optional.of(new OfflineLocation(
                    UUID.fromString(result.getString("player_uuid")),
                    result.getString("player_name"),
                    result.getString("server_id"),
                    result.getString("world_name"),
                    result.getDouble("x"),
                    result.getDouble("y"),
                    result.getDouble("z"),
                    result.getFloat("yaw"),
                    result.getFloat("pitch")
                ));
            }
        } catch (SQLException | IllegalArgumentException exception) {
            return Optional.empty();
        }
    }

    private Optional<RegisteredServer> resolveServer(String serverId) {
        if (serverId == null || serverId.isBlank()) return Optional.empty();
        String key = serverId.toLowerCase(Locale.ROOT);
        Optional<RegisteredServer> direct = proxy.getServer(key);
        if (direct.isPresent()) return direct;
        if ("duels".equals(key)) return proxy.getServer("duel");
        for (RegisteredServer server : proxy.getAllServers()) {
            if (server.getServerInfo().getName().equalsIgnoreCase(serverId)) return Optional.of(server);
        }
        return Optional.empty();
    }

    private static String serverDisplayName(String serverId) {
        if (serverId == null) return "";
        return switch (serverId.toLowerCase(Locale.ROOT)) {
            case "lobby" -> "大厅";
            case "survival" -> "生存服";
            case "creative" -> "创造服";
            case "duel", "duels" -> "决斗服";
            case "parkour" -> "跑酷服";
            case "overhonor" -> "守望荣耀";
            default -> serverId;
        };
    }

    private static String cachedColor(UUID uuid) {
        try {
            LuckPerms luckPerms = LuckPermsProvider.get();
            User user = luckPerms.getUserManager().getUser(uuid);
            return user == null ? "&7" : extractColor(effectivePrefix(luckPerms, user));
        } catch (IllegalStateException ignored) {
            return "&7";
        }
    }

    private static String loadColor(UUID uuid) {
        try {
            LuckPerms luckPerms = LuckPermsProvider.get();
            User user = luckPerms.getUserManager().getUser(uuid);
            if (user == null) {
                user = luckPerms.getUserManager().loadUser(uuid).join();
            }
            return user == null ? "&7" : extractColor(effectivePrefix(luckPerms, user));
        } catch (Exception ignored) {
            return "&7";
        }
    }

    private static String effectivePrefix(LuckPerms luckPerms, User user) {
        boolean managed = user.getNodes(NodeType.PREFIX).stream()
            .anyMatch(node -> node.getValue() && !node.hasExpired() && node.getPriority() == 10_000);
        String custom = user.getCachedData().getMetaData().getMetaValue("cct-title");
        String prefix = managed || custom == null || custom.isBlank()
            ? user.getCachedData().getMetaData().getPrefix()
            : custom;
        if (prefix == null || prefix.isBlank()) {
            Group group = luckPerms.getGroupManager().getGroup(user.getPrimaryGroup());
            prefix = group == null ? null : group.getCachedData().getMetaData().getPrefix();
        }
        return prefix;
    }

    static String extractColor(String prefixLegacy) {
        if (prefixLegacy == null || prefixLegacy.isBlank()) return "&7";
        String normalized = prefixLegacy.replace('§', '&');
        String last = "&7";
        var matcher = COLOR_CODE.matcher(normalized);
        while (matcher.find()) {
            String token = matcher.group();
            last = token.equalsIgnoreCase("&r") ? "&7" : token;
        }
        return last;
    }

    private static Component coloredId(String name, String colorCode) {
        Component component = LEGACY.deserialize((colorCode == null || colorCode.isBlank() ? "&7" : colorCode) + name);
        return unbold(component);
    }

    private static Component unbold(Component component) {
        return component.decoration(TextDecoration.BOLD, false)
            .children(component.children().stream().map(VelocityNetworkTeleport::unbold).toList());
    }

    private static Component boldText(String text, NamedTextColor color) {
        return Component.text(text, color).decorate(TextDecoration.BOLD);
    }

    private static boolean current(ServerConnection connection) {
        return connection.getPlayer().getCurrentServer().filter(current -> current == connection).isPresent();
    }

    private static boolean isLogin(ServerConnection connection) {
        return connection.getServerInfo().getName().equalsIgnoreCase("login");
    }

    private static void message(Player player, String text, boolean success) {
        player.sendMessage(boldText(text, success ? NamedTextColor.GREEN : NamedTextColor.RED));
    }
}
