package cn.cctstudio.cctsystem.platform.velocity;

import cn.cctstudio.cctsystem.core.logging.CctLogger;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import net.kyori.adventure.text.Component;

/** TAB 6.2 adapter. Reuse its own server groups, aliases, visibility and header design. */
final class TabRecovery {
    private static final AtomicBoolean warned = new AtomicBoolean();

    static boolean needsList(boolean remoteOnline, boolean remoteListed, boolean hidden) {
        return remoteOnline && !remoteListed && !hidden;
    }

    static void check(ProxyServer proxy, Player viewer, Set<UUID> vanished, CctLogger logger) {
        try {
            var server = viewer.getCurrentServer().orElseThrow().getServer();
            boolean empty = Component.empty().equals(viewer.getPlayerListHeader())
                    || Component.empty().equals(viewer.getPlayerListFooter());
            boolean remote = false, listed = false;
            for (var other : proxy.getAllPlayers()) {
                var dest = other.getCurrentServer().orElse(null);
                if (dest == null || dest.getServer().equals(server) || vanished.contains(other.getUniqueId())) continue;
                remote = true;
                if (viewer.getTabList().containsEntry(other.getUniqueId())) { listed = true; break; }
            }
            boolean missing = needsList(remote, listed, !vanished.isEmpty());
            if (!empty && !missing) return;
            var api = Class.forName("me.neznamy.tab.api.TabAPI").getMethod("getInstance").invoke(null);
            var type = Class.forName("me.neznamy.tab.shared.platform.TabPlayer");
            var player = api.getClass().getMethod("getPlayer", UUID.class).invoke(api, viewer.getUniqueId());
            if (player == null || !Boolean.TRUE.equals(type.getMethod("isLoaded").invoke(player))
                    || !server.getServerInfo().getName().equals(type.getMethod("getServer").invoke(player))) return;
            if (missing) {
                var features = api.getClass().getMethod("getFeatureManager").invoke(api);
                var global = features.getClass().getMethod("getFeature", String.class).invoke(features, "GlobalPlayerList");
                missing = false;
                if (global != null) {
                    var canSee = global.getClass().getMethod("shouldSee", type, type);
                    var lookup = api.getClass().getMethod("getPlayer", UUID.class);
                    for (var other : proxy.getAllPlayers()) {
                        var dest = other.getCurrentServer().orElse(null);
                        if (dest == null || dest.getServer().equals(server)) continue;
                        var target = lookup.invoke(api, other.getUniqueId());
                        if (target != null && Boolean.TRUE.equals(type.getMethod("isLoaded").invoke(target))
                                && Boolean.TRUE.equals(canSee.invoke(global, player, target))) {
                            features.getClass().getMethod("onTabListClear", type).invoke(features, player);
                            missing = true;
                            break;
                        }
                    }
                }
            }
            if (empty) {
                var header = api.getClass().getMethod("getHeaderFooterManager").invoke(api);
                if (header != null) {
                    var thread = header.getClass().getMethod("getCustomThread").invoke(header);
                    var send = header.getClass().getMethod("sendHeaderFooter", type);
                    Runnable resend = () -> {
                        if (viewer.getCurrentServer().map(c -> c.getServer() == server).orElse(false)) {
                            try { send.invoke(header, player); }
                            catch (ReflectiveOperationException e) { warn(logger, e); }
                        }
                    };
                    thread.getClass().getMethod("execute", Runnable.class).invoke(thread, resend);
                }
            }
            if (empty || missing) logger.info("TAB resync on " + server.getServerInfo().getName() + " header/footer=" + empty + " global=" + missing);
        } catch (ReflectiveOperationException | RuntimeException e) { warn(logger, e); }
    }

    private static void warn(CctLogger logger, Exception e) {
        if (warned.compareAndSet(false, true)) logger.warn("TAB resync unavailable", e);
    }
}
