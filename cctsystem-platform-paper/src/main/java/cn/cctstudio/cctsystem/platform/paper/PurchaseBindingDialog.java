package cn.cctstudio.cctsystem.platform.paper;

import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import java.util.List;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

final class PurchaseBindingDialog {
    private PurchaseBindingDialog() {}

    static void open(JavaPlugin plugin, Player player) {
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            if (!player.isOnline()) return;
            player.closeInventory();
            var qq = Component.text("绑定 QQ", NamedTextColor.AQUA);
            var discord = Component.text("绑定 Discord", NamedTextColor.LIGHT_PURPLE);
            var qqAction = ClickEvent.runCommand("/navigation click main bind");
            var discordAction = ClickEvent.runCommand("/discordbind");
            var links = Component.text("加入 QQ 群", NamedTextColor.AQUA)
                .clickEvent(ClickEvent.openUrl("https://qm.qq.com/q/i0kW5Mc1MY"))
                .append(Component.text("    ", NamedTextColor.GRAY))
                .append(Component.text("加入 Discord", NamedTextColor.LIGHT_PURPLE)
                    .clickEvent(ClickEvent.openUrl("https://www.cctstudio.cn/discord")));
            var tip = Component.text("绑定 QQ 或 Discord 后即可购买.", NamedTextColor.YELLOW);
            // Older clients behind the proxy may discard native dialog packets.
            player.sendMessage(tip.append(Component.newline()).append(qq.clickEvent(qqAction))
                .append(Component.text("    ")).append(discord.clickEvent(discordAction))
                .append(Component.newline()).append(links));
            player.showDialog(Dialog.create(builder -> builder.empty()
                .base(DialogBase.builder(Component.text("绑定账号", NamedTextColor.GOLD))
                    .canCloseWithEscape(true).body(List.of(DialogBody.plainMessage(tip),
                        DialogBody.plainMessage(links))).build())
                .type(DialogType.multiAction(List.of(
                    ActionButton.builder(qq).action(DialogAction.staticAction(qqAction)).build(),
                    ActionButton.builder(discord).action(DialogAction.staticAction(discordAction)).build()
                ), null, 2))));
        });
    }
}
