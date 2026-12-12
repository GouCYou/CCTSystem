package cn.cctstudio.cctsystem.platform.velocity;

import cn.cctstudio.cctsystem.core.logging.CctLogger;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.player.TabList;
import com.velocitypowered.api.proxy.player.TabListEntry;
import com.velocitypowered.api.util.GameProfile;
import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Changes the presentation of the existing player-info UUID without changing account lookup. */
final class VelocityNickProfiles {
    private static final String HANDLER = "cctsystem-public-profile";
    private final ProxyServer proxy;
    private final CctLogger logger;
    private final PacketAccess packets;
    private final Map<UUID, Nick> nicknames = new ConcurrentHashMap<>();
    private boolean failureLogged;

    VelocityNickProfiles(ProxyServer proxy, CctLogger logger) {
        this.proxy = proxy;
        this.logger = logger;
        PacketAccess access = null;
        try {
            access = new PacketAccess();
        } catch (ReflectiveOperationException | LinkageError failure) {
            logFailure(failure);
        }
        this.packets = access;
    }

    void attach(Player player) {
        if (packets == null) return;
        try {
            Channel channel = channel(player);
            Runnable install = () -> {
                if (channel.isActive() && channel.pipeline().get(HANDLER) == null) {
                    channel.pipeline().addLast(HANDLER, new ChannelDuplexHandler() {
                        @Override
                        public void write(ChannelHandlerContext context, Object message, ChannelPromise promise) {
                            Object output = message;
                            try {
                                output = packets.rewrite(message, nicknames);
                            } catch (ReflectiveOperationException | RuntimeException failure) {
                                logFailure(failure);
                            }
                            context.write(output, promise);
                        }
                    });
                }
            };
            if (channel.eventLoop().inEventLoop()) install.run();
            else channel.eventLoop().execute(install);
        } catch (ReflectiveOperationException | RuntimeException failure) {
            logFailure(failure);
        }
    }

    void apply(Player player, String nickname, String texture, String signature) {
        Nick nick = new Nick(nickname, texture.isEmpty() ? null : new GameProfile.Property("textures", texture, signature));
        if (!nick.equals(nicknames.put(player.getUniqueId(), nick))) refreshEntries(player);
    }

    void restore(Player player) {
        if (nicknames.remove(player.getUniqueId()) != null) refreshEntries(player);
    }

    boolean hasNickname(UUID playerUuid) {
        return nicknames.containsKey(playerUuid);
    }

    String publicNickname(UUID playerUuid) {
        Nick nick = nicknames.get(playerUuid);
        return nick == null ? null : nick.name();
    }

    void forget(UUID playerUuid) {
        nicknames.remove(playerUuid);
    }

    private void refreshEntries(Player target) {
        for (Player viewer : proxy.getAllPlayers()) {
            if (viewer.getCurrentServer().isEmpty()) continue;
            try {
                channel(viewer).eventLoop().execute(() -> refreshEntry(viewer, target));
            } catch (ReflectiveOperationException | RuntimeException failure) {
                logFailure(failure);
            }
        }
    }

    private void refreshEntry(Player viewer, Player target) {
        if (!viewer.isActive() || !target.isActive()) return;
        TabList list = viewer.getTabList();
        var previous = list.getEntry(target.getUniqueId());
        if (previous.isEmpty()) return;
        var entry = previous.orElseThrow();
        Nick nick = nicknames.get(target.getUniqueId());
        GameProfile base = target.getGameProfile();
        GameProfile profile = nick == null ? base : nick.apply(base);
        if (profile.equals(entry.getProfile())) return;

        TabListEntry replacement = TabListEntry.builder().tabList(list)
            .profile(profile)
            .latency(entry.getLatency())
            .gameMode(entry.getGameMode())
            .listed(entry.isListed())
            .listOrder(entry.getListOrder())
            .showHat(entry.isShowHat())
            .displayName(entry.getDisplayNameComponent().orElse(null))
            .chatSession(entry.getChatSession())
            .build();
        list.removeEntry(target.getUniqueId());
        list.addEntry(replacement);
    }

    private Channel channel(Player player) throws ReflectiveOperationException {
        return (Channel) packets.getChannel.invoke(packets.getConnection.invoke(player));
    }

    private synchronized void logFailure(Throwable failure) {
        if (failureLogged) return;
        failureLogged = true;
        logger.warn("Unable to update the Velocity player profile", failure);
    }

    record Nick(String name, GameProfile.Property texture) {
        GameProfile apply(GameProfile profile) {
            if (texture == null) return new GameProfile(profile.getId(), name, profile.getProperties());
            List<GameProfile.Property> properties = new ArrayList<>();
            for (GameProfile.Property property : profile.getProperties()) {
                if (!property.getName().equals("textures")) properties.add(property);
            }
            properties.add(texture);
            return new GameProfile(profile.getId(), name, properties);
        }
    }

    private static final class PacketAccess {
        private final Class<?> packet;
        private final Method getConnection;
        private final Method getChannel;
        private final Method getActions;
        private final Method getEntries;
        private final Constructor<?> newPacket;
        private final Constructor<?> newEntry;
        private final Method getProfile;
        private final Method setProfile;
        private final List<EntryField> fields;

        PacketAccess() throws ReflectiveOperationException {
            String prefix = "com.velocitypowered.proxy.";
            Class<?> connected = Class.forName(prefix + "connection.client.ConnectedPlayer");
            getConnection = connected.getMethod("getConnection");
            getChannel = getConnection.getReturnType().getMethod("getChannel");
            packet = Class.forName(prefix + "protocol.packet.UpsertPlayerInfoPacket");
            Class<?> entry = Class.forName(packet.getName() + "$Entry");
            getActions = packet.getMethod("getActions");
            getEntries = packet.getMethod("getEntries");
            newPacket = packet.getConstructor(EnumSet.class, List.class);
            newEntry = entry.getConstructor(UUID.class);
            getProfile = entry.getMethod("getProfile");
            setProfile = entry.getMethod("setProfile", GameProfile.class);
            fields = new ArrayList<>();
            for (String field : List.of("Listed", "Latency", "GameMode", "DisplayName", "ShowHat", "ListOrder", "ChatSession")) {
                Method getter = entry.getMethod((field.equals("Listed") || field.equals("ShowHat") ? "is" : "get") + field);
                fields.add(new EntryField(getter, entry.getMethod("set" + field, getter.getReturnType())));
            }
        }

        Object rewrite(Object input, Map<UUID, Nick> nicknames) throws ReflectiveOperationException {
            if (nicknames.isEmpty() || !packet.isInstance(input)) return input;
            List<?> original = (List<?>) getEntries.invoke(input);
            List<Object> entries = null;
            for (int i = 0; i < original.size(); i++) {
                Object entry = original.get(i);
                var profile = (GameProfile) getProfile.invoke(entry);
                if (profile == null) continue;
                Nick nick = nicknames.get(profile.getId());
                if (nick == null) continue;
                GameProfile visible = nick.apply(profile);
                if (Objects.equals(visible, profile)) continue;
                if (entries == null) entries = new ArrayList<>(original);
                Object copy = newEntry.newInstance(profile.getId());
                setProfile.invoke(copy, visible);
                for (EntryField field : fields) field.set().invoke(copy, field.get().invoke(entry));
                entries.set(i, copy);
            }
            return entries == null ? input : newPacket.newInstance(getActions.invoke(input), entries);
        }

        private record EntryField(Method get, Method set) { }
    }
}
