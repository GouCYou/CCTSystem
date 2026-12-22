package cn.cctstudio.cctsystem.platform.velocity;

import cn.cctstudio.cctsystem.bridge.NetworkMention;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.messages.ChannelIdentifier;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Predicate;
import net.kyori.adventure.sound.Sound;

final class VelocityNetworkMentions {
    private final ProxyServer proxy;
    private final ChannelIdentifier channel;
    private final Predicate<UUID> vanished;
    private final Function<UUID, String> nickname;
    private final Map<UUID, Profile> profiles = new ConcurrentHashMap<>();

    VelocityNetworkMentions(ProxyServer proxy, ChannelIdentifier channel, Predicate<UUID> vanished,
                            Function<UUID, String> nickname) {
        this.proxy = proxy;
        this.channel = channel;
        this.vanished = vanished;
        this.nickname = nickname;
    }

    void update(ServerConnection connection, DataInputStream input) throws IOException {
        if (!isCurrent(connection)) return;
        String name = input.readUTF();
        boolean hidden = input.readBoolean();
        int startRgb = input.readInt();
        int endRgb = input.readInt();
        if (!NetworkMention.NAME.matcher(name).matches() || startRgb >>> 24 != 0 || endRgb >>> 24 != 0) return;
        profiles.put(connection.getPlayer().getUniqueId(),
            new Profile(connection, name, hidden, startRgb, endRgb, System.nanoTime()));
    }

    void forget(UUID uuid) {
        profiles.remove(uuid);
    }

    Map<String, Profile> publicProfiles() {
        Map<String, Profile> visible = new LinkedHashMap<>();
        for (var player : proxy.getAllPlayers()) {
            var connection = player.getCurrentServer().orElse(null);
            Profile profile = profiles.get(player.getUniqueId());
            // OverHonor has no CCTSystem backend, so use its proxy identity and the default palette.
            if (connection != null && "overhonor".equals(connection.getServerInfo().getName())) {
                String publicName = nickname.apply(player.getUniqueId());
                if (publicName == null) publicName = player.getUsername();
                if (NetworkMention.NAME.matcher(publicName).matches()) {
                    profile = new Profile(connection, publicName, false,
                        NetworkMention.DEFAULT_START_RGB, NetworkMention.DEFAULT_END_RGB, System.nanoTime());
                }
            }
            if (isPublic(profile)) visible.putIfAbsent(profile.name().toLowerCase(Locale.ROOT), profile);
        }
        return visible;
    }

    void sendDirectory(ServerConnection connection) throws IOException {
        if (!isCurrent(connection)) return;
        var candidates = publicProfiles().values();
        var bytes = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(bytes)) {
            output.writeUTF("MENTION_DIRECTORY");
            output.writeShort(candidates.size());
            for (Profile profile : candidates) output.writeUTF(profile.name());
            // Keep the original name list intact for backends still on the previous version.
            if (bytes.size() + candidates.size() * 8 <= 32766) {
                for (Profile profile : candidates) {
                    output.writeInt(profile.startRgb());
                    output.writeInt(profile.endRgb());
                }
            }
        }
        connection.sendPluginMessage(channel, bytes.toByteArray());
    }

    void notify(Profile target, String sender) {
        if (!isPublic(target) || !NetworkMention.NAME.matcher(sender).matches()) return;
        var player = target.connection().getPlayer();
        player.playSound(NetworkMention.NOTIFICATION_SOUND, Sound.Emitter.self());
        player.sendActionBar(NetworkMention.actionBar(sender, target.startRgb(), target.endRgb()));
    }

    int[] colorOf(UUID uuid) {
        Profile profile = profiles.get(uuid);
        if (profile != null && isCurrent(profile.connection())) {
            return new int[]{profile.startRgb(), profile.endRgb()};
        }
        return new int[]{NetworkMention.DEFAULT_START_RGB, NetworkMention.DEFAULT_END_RGB};
    }

    void notifyAllOnline(UUID senderUuid, String sender) {
        if (!NetworkMention.NAME.matcher(sender).matches()) return;
        for (var player : proxy.getAllPlayers()) {
            if (!player.isActive() || player.getUniqueId().equals(senderUuid)) continue;
            int[] rgb = colorOf(player.getUniqueId());
            player.playSound(NetworkMention.NOTIFICATION_SOUND, Sound.Emitter.self());
            player.sendActionBar(NetworkMention.actionBar(sender, rgb[0], rgb[1]));
        }
    }

    private boolean isPublic(Profile profile) {
        if (profile == null || profile.hidden() || vanished.test(profile.uuid())
            || System.nanoTime() - profile.receivedAt() >= TimeUnit.SECONDS.toNanos(5)
            || !isCurrent(profile.connection())) return false;
        String currentNickname = nickname.apply(profile.uuid());
        return currentNickname == null || currentNickname.equals(profile.name());
    }

    private static boolean isCurrent(ServerConnection connection) {
        var player = connection.getPlayer();
        return player.isActive() && player.getCurrentServer().orElse(null) == connection;
    }

    record Profile(ServerConnection connection, String name, boolean hidden,
                   int startRgb, int endRgb, long receivedAt) {
        UUID uuid() {
            return connection.getPlayer().getUniqueId();
        }
    }
}
