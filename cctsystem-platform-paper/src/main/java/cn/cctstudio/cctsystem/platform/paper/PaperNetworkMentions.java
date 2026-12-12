package cn.cctstudio.cctsystem.platform.paper;

import cn.cctstudio.cctsystem.bridge.NetworkMention;
import com.destroystokyo.paper.event.server.AsyncTabCompleteEvent;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.plugin.messaging.PluginMessageListener;

final class PaperNetworkMentions implements Listener, PluginMessageListener {
    private static final Pattern SHOUT_COMMAND = Pattern.compile(
        "(?i)^/(?:cctsystem:)?(?:shout|cct\\s+shout)(?:\\s+|$)"
    );
    private final JavaPlugin plugin;
    private final PaperNicknameService nicknames;
    private final PaperVanishService vanish;
    private final PaperChatMention mentions;
    private volatile Directory directory = new Directory(Map.of(), 0);

    PaperNetworkMentions(JavaPlugin plugin, PaperNicknameService nicknames,
                         PaperVanishService vanish, PaperChatMention mentions) {
        this.plugin = plugin;
        this.nicknames = nicknames;
        this.vanish = vanish;
        this.mentions = mentions;
        plugin.getServer().getMessenger().registerIncomingPluginChannel(plugin, PaperNetworkChat.CHANNEL, this);
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        plugin.getServer().getScheduler().runTaskTimer(plugin, this::syncDirectory, 1L, 20L);
    }

    Map<String, String> publicNames() {
        Directory current = directory;
        return System.nanoTime() - current.receivedAt() < TimeUnit.SECONDS.toNanos(5)
            ? current.names() : Map.of();
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onTabComplete(AsyncTabCompleteEvent event) {
        if (!event.isCommand() || !(event.getSender() instanceof Player player)
            || !player.hasPermission("cctsystem.shout")) return;
        String prefix = completionPrefix(event.getBuffer());
        if (prefix == null) return;
        List<String> suggestions = new java.util.ArrayList<>();
        if (PaperChatMention.canMentionAll(player) && NetworkMention.ALL_TOKEN_TEXT.startsWith(prefix)) {
            suggestions.add(NetworkMention.ALL_MENTION);
        }
        publicNames().entrySet().stream()
            .filter(entry -> entry.getKey().startsWith(prefix))
            .map(entry -> "@" + entry.getValue())
            .sorted(String.CASE_INSENSITIVE_ORDER)
            .forEach(suggestions::add);
        event.setCompletions(suggestions);
        event.setHandled(true);
    }

    static String completionPrefix(String buffer) {
        var command = SHOUT_COMMAND.matcher(buffer);
        if (!command.find()) return null;
        String token = buffer.substring(Math.max(command.end(), buffer.lastIndexOf(' ') + 1));
        if (!token.startsWith("@")) return null;
        String prefix = token.substring(1);
        if (prefix.isEmpty() || NetworkMention.ALL_TOKEN_TEXT.startsWith(prefix)) {
            return prefix;
        }
        return NetworkMention.NAME.matcher(prefix).matches()
            ? prefix.toLowerCase(Locale.ROOT) : null;
    }

    static boolean isShoutCommand(String buffer) {
        return SHOUT_COMMAND.matcher(buffer).find();
    }

    private void syncDirectory() {
        var online = plugin.getServer().getOnlinePlayers();
        if (online.isEmpty()) return;
        try {
            for (Player player : online) {
                var color = mentions.presetOf(player.getUniqueId());
                var payload = new ByteArrayOutputStream();
                try (var output = new DataOutputStream(payload)) {
                    output.writeUTF("MENTION_PROFILE");
                    output.writeUTF(nicknames.displayName(player));
                    output.writeBoolean(vanish.isVanished(player.getUniqueId()));
                    output.writeInt(color.startRgb());
                    output.writeInt(color.endRgb());
                }
                player.sendPluginMessage(plugin, PaperNetworkChat.CHANNEL, payload.toByteArray());
            }
            var payload = new ByteArrayOutputStream();
            try (var output = new DataOutputStream(payload)) {
                output.writeUTF("MENTION_DIRECTORY_REQUEST");
            }
            online.iterator().next().sendPluginMessage(plugin, PaperNetworkChat.CHANNEL, payload.toByteArray());
        } catch (IOException exception) {
            plugin.getLogger().warning("Unable to synchronize shout mentions: " + exception.getMessage());
        }
    }

    @Override
    public void onPluginMessageReceived(String channel, Player carrier, byte[] payload) {
        try (var input = new DataInputStream(new ByteArrayInputStream(payload))) {
            if (!"MENTION_DIRECTORY".equals(input.readUTF())) return;
            int count = input.readUnsignedShort();
            Map<String, String> names = new LinkedHashMap<>();
            for (int i = 0; i < count; i++) {
                String name = input.readUTF();
                if (NetworkMention.NAME.matcher(name).matches()) names.put(name.toLowerCase(Locale.ROOT), name);
            }
            directory = new Directory(Map.copyOf(names), System.nanoTime());
        } catch (IOException exception) {
            plugin.getLogger().warning("Invalid shout mention message: " + exception.getMessage());
        }
    }

    private record Directory(Map<String, String> names, long receivedAt) {}
}
