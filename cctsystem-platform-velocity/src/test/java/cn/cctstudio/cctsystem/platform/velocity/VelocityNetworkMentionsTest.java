package cn.cctstudio.cctsystem.platform.velocity;

import static org.junit.jupiter.api.Assertions.*;

import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;
import com.velocitypowered.api.proxy.server.ServerInfo;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

class VelocityNetworkMentionsTest {
    @Test
    void hidesVanishedPlayersAndDropsProfilesWhenTheyChangeServers() throws IOException {
        var lobby = new PlayerSession("lobby");
        var runner = new PlayerSession("parkour");
        var proxy = fake(ProxyServer.class, name -> name.equals("getAllPlayers")
            ? List.of(lobby.player, runner.player) : null);
        Set<UUID> vanished = new HashSet<>();
        var network = new VelocityNetworkMentions(proxy, MinecraftChannelIdentifier.from("cctsystem:network"),
            vanished::contains, ignored -> null);
        network.update(lobby.connection, profile("LobbyPlayer", false));
        network.update(runner.connection, profile("PublicNick", false));
        assertEquals(Set.of("lobbyplayer", "publicnick"), network.publicProfiles().keySet());

        vanished.add(runner.uuid);
        assertEquals(Set.of("lobbyplayer"), network.publicProfiles().keySet());
        vanished.clear();
        network.update(runner.connection, profile("PublicNick", true));
        assertEquals(Set.of("lobbyplayer"), network.publicProfiles().keySet());

        network.update(runner.connection, profile("PublicNick", false));
        var oldConnection = runner.connection;
        runner.switchTo("creative");
        network.update(oldConnection, profile("PublicNick", false));
        assertEquals(Set.of("lobbyplayer"), network.publicProfiles().keySet());
        network.update(runner.connection, profile("PublicNick", false));
        assertEquals(Set.of("lobbyplayer", "publicnick"), network.publicProfiles().keySet());
    }

    @Test
    void notifiesEveryActiveOnlinePlayerExceptSenderOnMentionAll() throws IOException {
        var admin = new PlayerSession("lobby");
        var survival = new PlayerSession("survival");
        var overhonor = new PlayerSession("overhonor");
        var proxy = fake(ProxyServer.class, name -> name.equals("getAllPlayers")
            ? List.of(admin.player, survival.player, overhonor.player) : null);
        var network = new VelocityNetworkMentions(proxy, MinecraftChannelIdentifier.from("cctsystem:network"),
            ignored -> false, ignored -> null);
        network.update(survival.connection, profile("SurvivalGuy", false));

        network.notifyAllOnline(admin.uuid, "Admin");
        assertEquals(0, admin.actionBars);
        assertEquals(0, admin.sounds);
        assertEquals(1, survival.actionBars);
        assertEquals(1, survival.sounds);
        assertEquals(1, overhonor.actionBars);
        assertEquals(1, overhonor.sounds);
    }

    private static DataInputStream profile(String name, boolean hidden) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(bytes)) {
            output.writeUTF(name);
            output.writeBoolean(hidden);
            output.writeInt(0x112233);
            output.writeInt(0x334455);
        }
        return new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()));
    }

    private static <T> T fake(Class<T> type, Function<String, Object> handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
            (instance, method, args) -> handler.apply(method.getName())));
    }

    private static final class PlayerSession {
        private final UUID uuid = UUID.randomUUID();
        private ServerConnection connection;
        private int actionBars;
        private int sounds;
        private final Player player = fake(Player.class, name -> switch (name) {
            case "getUniqueId" -> uuid;
            case "getCurrentServer" -> Optional.of(connection);
            case "isActive" -> true;
            case "sendActionBar" -> { actionBars++; yield null; }
            case "playSound" -> { sounds++; yield null; }
            default -> null;
        });

        private PlayerSession(String server) {
            switchTo(server);
        }

        private void switchTo(String server) {
            var info = new ServerInfo(server, InetSocketAddress.createUnresolved("localhost", 25565));
            connection = fake(ServerConnection.class, name -> switch (name) {
                case "getPlayer" -> player;
                case "getServerInfo" -> info;
                default -> null;
            });
        }
    }
}
