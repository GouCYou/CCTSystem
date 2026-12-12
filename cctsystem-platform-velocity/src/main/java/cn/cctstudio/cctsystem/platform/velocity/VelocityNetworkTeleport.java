package cn.cctstudio.cctsystem.platform.velocity;

import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;

final class VelocityNetworkTeleport {
    private record Transfer(UUID token, UUID administrator, RegisteredServer server, String mover, String target, long deadline) {}

    private final Object plugin;
    private final ProxyServer proxy;
    private final MinecraftChannelIdentifier channel;
    private final ConcurrentMap<UUID, Transfer> pending = new ConcurrentHashMap<>();

    VelocityNetworkTeleport(Object plugin, ProxyServer proxy, MinecraftChannelIdentifier channel) {
        this.plugin = plugin;
        this.proxy = proxy;
        this.channel = channel;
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
        var destination = target == null ? null : target.getCurrentServer().orElse(null);
        if (source == null || destination == null || isLogin(source) || isLogin(destination)) {
            message(administrator, "找不到指定的在线玩家，或该玩家正在登录。", false);
            return;
        }
        if (mover == target) {
            message(administrator, "传送目标已经在当前位置。", true);
            return;
        }

        var transfer = new Transfer(UUID.randomUUID(), administrator.getUniqueId(), destination.getServer(),
            mover.getUsername(), target.getUsername(), System.currentTimeMillis() + 15_000);
        UUID moverId = mover.getUniqueId();
        UUID targetId = target.getUniqueId();
        if (pending.putIfAbsent(moverId, transfer) != null) {
            message(administrator, "该玩家正在传送，请稍后重试。", false);
            return;
        }
        proxy.getScheduler().buildTask(plugin, () -> finish(moverId, transfer, false))
            .delay(Duration.ofSeconds(15)).schedule();
        if (source.getServer().equals(transfer.server())) {
            arrive(mover, target, transfer);
        } else {
            mover.createConnectionRequest(transfer.server()).connect().whenComplete((result, failure) -> {
                boolean connected = mover.getCurrentServer().filter(c -> c.getServer().equals(transfer.server())).isPresent();
                if (failure != null || (!result.isSuccessful() && !connected)) {
                    finish(moverId, transfer, false);
                    return;
                }
                proxy.getPlayer(targetId).ifPresentOrElse(
                    currentTarget -> arrive(mover, currentTarget, transfer), () -> finish(moverId, transfer, false));
            });
        }
    }

    private void arrive(Player mover, Player target, Transfer transfer) {
        UUID moverId = mover.getUniqueId();
        if (pending.get(moverId) != transfer) return;
        var connection = mover.getCurrentServer().filter(c -> c.getServer().equals(transfer.server())).orElse(null);
        if (connection == null || target.getCurrentServer().filter(c -> c.getServer().equals(transfer.server())).isEmpty()) {
            finish(moverId, transfer, false);
            return;
        }
        try {
            var bytes = new ByteArrayOutputStream();
            try (var output = new DataOutputStream(bytes)) {
                output.writeUTF("TP_ADMIN_ARRIVE");
                output.writeUTF(transfer.token().toString());
                output.writeUTF(target.getUniqueId().toString());
                output.writeLong(transfer.deadline());
            }
            if (!connection.sendPluginMessage(channel, bytes.toByteArray())) finish(moverId, transfer, false);
        } catch (IOException exception) {
            finish(moverId, transfer, false);
        }
    }

    void result(ServerConnection connection, DataInputStream input) throws IOException {
        String token = input.readUTF();
        String result = input.readUTF();
        UUID mover = connection.getPlayer().getUniqueId();
        var transfer = pending.get(mover);
        if (input.available() != 0 || !current(connection) || transfer == null
            || !connection.getServer().equals(transfer.server()) || !transfer.token().toString().equals(token)) return;
        finish(mover, transfer, result.equals("ok"));
    }

    private void finish(UUID mover, Transfer transfer, boolean success) {
        if (!pending.remove(mover, transfer)) return;
        proxy.getPlayer(transfer.administrator()).ifPresent(player -> message(player, success
            ? "已将 " + transfer.mover() + " 传送至 " + transfer.target() + " 身边。"
            : "传送未完成，目标可能已离开或换服。", success));
    }

    private static boolean current(ServerConnection connection) {
        return connection.getPlayer().getCurrentServer().filter(current -> current == connection).isPresent();
    }

    private static boolean isLogin(ServerConnection connection) {
        return connection.getServerInfo().getName().equalsIgnoreCase("login");
    }

    private static void message(Player player, String text, boolean success) {
        player.sendMessage(Component.text(text, success ? NamedTextColor.GREEN : NamedTextColor.RED));
    }
}
