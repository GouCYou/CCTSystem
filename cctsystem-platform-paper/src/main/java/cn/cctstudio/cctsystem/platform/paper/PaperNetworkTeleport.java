package cn.cctstudio.cctsystem.platform.paper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.UUID;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;
import org.bukkit.metadata.FixedMetadataValue;
import org.bukkit.plugin.java.JavaPlugin;

final class PaperNetworkTeleport {
    private final JavaPlugin plugin;

    PaperNetworkTeleport(JavaPlugin plugin) {
        this.plugin = plugin;
        plugin.getServer().getMessenger().registerIncomingPluginChannel(plugin,
            PaperNetworkChat.CHANNEL, this::receive);
    }

    void request(Player administrator, String mover, String target) {
        send(administrator, "TP_ADMIN_REQUEST", mover, target);
    }

    boolean teleport(Player mover, Player target) {
        if (mover.isDead() || target.isDead() || parkourLoading(mover) || parkourLoading(target)) return false;
        mover.setMetadata("cctsystem.admin-teleport", new FixedMetadataValue(plugin, true));
        try {
            return mover.teleport(target.getLocation(), TeleportCause.COMMAND);
        } finally {
            mover.removeMetadata("cctsystem.admin-teleport", plugin);
        }
    }

    private void receive(String channel, Player mover, byte[] payload) {
        try (var input = new DataInputStream(new ByteArrayInputStream(payload))) {
            if (!input.readUTF().equals("TP_ADMIN_ARRIVE")) return;
            UUID token = UUID.fromString(input.readUTF());
            UUID target = UUID.fromString(input.readUTF());
            long deadline = input.readLong();
            if (input.available() == 0) {
                plugin.getServer().getScheduler().runTask(plugin, () -> complete(mover, token, target, deadline));
            }
        } catch (IOException | IllegalArgumentException ignored) {
            // Discard malformed messages on the shared channel.
        }
    }

    private void complete(Player mover, UUID token, UUID targetId, long deadline) {
        if (!mover.isOnline() || System.currentTimeMillis() >= deadline) return;
        Player target = plugin.getServer().getPlayer(targetId);
        if (target != null && (parkourLoading(mover) || parkourLoading(target))) {
            plugin.getServer().getScheduler().runTaskLater(plugin,
                () -> complete(mover, token, targetId, deadline), 2);
            return;
        }
        boolean success = target != null && teleport(mover, target);
        send(mover, "TP_ADMIN_RESULT", token.toString(), success ? "ok" : "failed");
    }

    private boolean parkourLoading(Player player) {
        return player.getMetadata("cctparkour.loading").stream().anyMatch(value ->
            value.getOwningPlugin() != null && value.getOwningPlugin().getName().equals("CCTParkour"));
    }

    private void send(Player player, String... fields) {
        var bytes = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(bytes)) {
            for (String field : fields) output.writeUTF(field);
            player.sendPluginMessage(plugin, PaperNetworkChat.CHANNEL, bytes.toByteArray());
        } catch (IOException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
