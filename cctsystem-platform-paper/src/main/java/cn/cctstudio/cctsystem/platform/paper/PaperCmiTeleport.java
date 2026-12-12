package cn.cctstudio.cctsystem.platform.paper;

import java.lang.reflect.Method;
import java.util.Locale;
import java.util.Map;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.plugin.java.JavaPlugin;

final class PaperCmiTeleport {
    private final JavaPlugin plugin;
    private final Object handler;
    private final Method commands;
    private final Method bestMatch;
    private boolean lookupFailed;

    private PaperCmiTeleport(JavaPlugin plugin, Object handler, Method commands, Method bestMatch) {
        this.plugin = plugin;
        this.handler = handler;
        this.commands = commands;
        this.bestMatch = bestMatch;
    }

    static PaperCmiTeleport install(JavaPlugin plugin, Listener listener) {
        var manager = plugin.getServer().getPluginManager();
        var cmi = manager.getPlugin("CMI");
        if (cmi == null || !cmi.isEnabled()) return null;
        try {
            // CMI can create requests from its own menus and aliases without a player command event.
            Class<? extends Event> requestEvent = Class.forName("com.Zrips.CMI.events.CMIPlayerTeleportRequestEvent",
                false, cmi.getClass().getClassLoader()).asSubclass(Event.class);
            manager.registerEvent(requestEvent, listener, EventPriority.HIGHEST,
                (ignored, event) -> cancelRequest(requestEvent, event), plugin, true);
        } catch (ClassNotFoundException | IllegalArgumentException | LinkageError failure) {
            plugin.getLogger().warning("Could not register CMI teleport request hook: " + failure.getMessage());
        }

        try {
            Object handler = cmi.getClass().getMethod("getCommandManager").invoke(cmi);
            Method commands = handler.getClass().getMethod("getCommands");
            Method bestMatch = handler.getClass().getDeclaredMethod("getBestCmdmatch", String.class);
            if (bestMatch.trySetAccessible()) return new PaperCmiTeleport(plugin, handler, commands, bestMatch);
        } catch (ReflectiveOperationException | LinkageError failure) {
            plugin.getLogger().warning("Could not hook CMI command correction: " + failure.getMessage());
            return null;
        }
        plugin.getLogger().warning("CMI command correction hook is not accessible");
        return null;
    }

    static void cancelRequest(Class<? extends Event> requestEvent, Event event) {
        // CMI events share a HandlerList, so the executor also receives unrelated events.
        if (requestEvent.isInstance(event) && event instanceof Cancellable request) {
            request.setCancelled(true);
        }
    }

    String correctedCommand(String input) {
        if (lookupFailed) return input;
        try {
            if (((Map<?, ?>) commands.invoke(handler)).containsKey(input)) return input;
            // CMI can run the corrected command directly, bypassing Bukkit's command event.
            Object match = bestMatch.invoke(handler, input);
            return match == null ? input : match.getClass().getSimpleName().toLowerCase(Locale.ROOT);
        } catch (ReflectiveOperationException | LinkageError failure) {
            lookupFailed = true;
            plugin.getLogger().warning("Could not resolve CMI command correction: " + failure.getMessage());
            return input;
        }
    }
}
