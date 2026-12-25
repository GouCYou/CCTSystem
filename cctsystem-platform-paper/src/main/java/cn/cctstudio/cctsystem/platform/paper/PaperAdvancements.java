package cn.cctstudio.cctsystem.platform.paper;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerAdvancementDoneEvent;

record PaperAdvancements(boolean survival, PaperNicknameService nicknames, PaperVanishService vanish) implements Listener {
    @EventHandler(priority = EventPriority.HIGHEST)
    public void announce(PlayerAdvancementDoneEvent event) {
        if (event.message() == null) return;
        event.message(null);
        if (!survival || event.getAdvancement().getDisplay() == null) return;
        var player = event.getPlayer();
        var line = Component.empty().append(nicknames.identity(player))
            .append(Component.text(" 完成了 ", NamedTextColor.GRAY))
            .append(event.getAdvancement().displayName());
        if (vanish.isVanished(player.getUniqueId())) player.sendMessage(line);
        else event.message(line);
    }
}
