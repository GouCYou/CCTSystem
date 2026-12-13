package cn.cctstudio.cctsystem.platform.paper;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Locale;
import java.util.Set;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.plugin.java.JavaPlugin;

final class PaperFriendMessages implements Listener {
    static final Set<String> MSG_COMMANDS = Set.of(
        "msg", "tell", "w", "whisper", "message", "pm", "m",
        "emsg", "etell", "ew", "ewhisper", "emessage", "epm", "em"
    );
    static final Set<String> REPLY_COMMANDS = Set.of(
        "r", "reply", "er", "ereply"
    );

    private final JavaPlugin plugin;

    PaperFriendMessages(JavaPlugin plugin) {
        this.plugin = plugin;
        plugin.getServer().getMessenger().registerOutgoingPluginChannel(plugin, PaperNetworkChat.CHANNEL);
    }

    static String baseCommand(String rawMessage) {
        if (rawMessage == null || rawMessage.isEmpty()) return "";
        String trimmed = rawMessage.startsWith("/") ? rawMessage.substring(1) : rawMessage;
        String token = trimmed.split("\\s+", 2)[0];
        int colon = token.lastIndexOf(':');
        return (colon >= 0 ? token.substring(colon + 1) : token).toLowerCase(Locale.ROOT);
    }

    static boolean isPrivateMessageCommand(String rawMessage) {
        String base = baseCommand(rawMessage);
        return MSG_COMMANDS.contains(base) || REPLY_COMMANDS.contains(base);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onCommand(PlayerCommandPreprocessEvent event) {
        String base = baseCommand(event.getMessage());
        boolean msg = MSG_COMMANDS.contains(base);
        boolean reply = !msg && REPLY_COMMANDS.contains(base);
        if (!msg && !reply) return;
        event.setCancelled(true);
        String[] command = event.getMessage().split("\\s+", 2);
        String arguments = command.length == 2 ? command[1] : "";
        if (arguments.length() > 512) return;
        var buffer = new ByteArrayOutputStream();
        try (var data = new DataOutputStream(buffer)) {
            data.writeUTF(reply ? "FRIEND_REPLY" : "FRIEND_MESSAGE");
            data.writeUTF(arguments);
        } catch (IOException exception) {
            throw new java.io.UncheckedIOException(exception);
        }
        event.getPlayer().sendPluginMessage(plugin, PaperNetworkChat.CHANNEL, buffer.toByteArray());
    }
}
