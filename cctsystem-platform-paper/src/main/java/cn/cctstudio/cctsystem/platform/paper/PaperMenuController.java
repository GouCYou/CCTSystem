package cn.cctstudio.cctsystem.platform.paper;

import cn.cctstudio.cctsystem.core.concurrent.PlatformTaskExecutor;
import cn.cctstudio.cctsystem.core.logging.CctLogger;
import cn.cctstudio.cctsystem.core.provider.ProviderRegistry;
import cn.cctstudio.cctsystem.redeem.RedeemCodeService;
import cn.cctstudio.cctsystem.redeem.RedeemCodeServiceProvider;
import cn.cctstudio.cctsystem.redeem.RedeemRequest;
import cn.cctstudio.cctsystem.redeem.RedeemResult;
import java.util.List;
import java.util.UUID;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

final class PaperMenuController implements CommandExecutor, TabCompleter {
    private final PaperMembershipMenu memberships;
    private final PaperExchangeMenu exchange;
    private final ProviderRegistry providers;
    private final PlatformTaskExecutor platformTasks;
    private final CctLogger logger;
    private final PaperMessages messages;
    private final PaperNetworkChat networkChat;
    private final PaperTitleService titles;
    private final PaperChatMention chatMention;
    private final PaperSurvivalShortcutListener survivalShortcut;

    PaperMenuController(
        PaperMembershipMenu memberships,
        PaperExchangeMenu exchange,
        ProviderRegistry providers,
        PlatformTaskExecutor platformTasks,
        CctLogger logger,
        PaperMessages messages,
        PaperNetworkChat networkChat,
        PaperTitleService titles,
        PaperChatMention chatMention,
        PaperSurvivalShortcutListener survivalShortcut
    ) {
        this.memberships = memberships;
        this.exchange = exchange;
        this.providers = providers;
        this.platformTasks = platformTasks;
        this.logger = logger;
        this.messages = messages;
        this.networkChat = networkChat;
        this.titles = titles;
        this.chatMention = chatMention;
        this.survivalShortcut = survivalShortcut;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] arguments) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage(messages.chat("commands.only-player"));
            return true;
        }
        if (command.getName().equalsIgnoreCase("shout")) {
            if (arguments.length == 0) {
                player.sendMessage(messages.chat("chat.shout-usage"));
            } else {
                networkChat.shout(player, String.join(" ", arguments));
            }
            return true;
        }
        if (memberships.community != null && memberships.community.handle(player,arguments)) return true;
        if (arguments.length == 0) {
            memberships.openPersonal(player);
            return true;
        }
        if (arguments[0].equalsIgnoreCase("help")) {
            messages.components("commands.player-help").forEach(player::sendMessage);
            return true;
        }
        if (arguments[0].equalsIgnoreCase("me")) {
            memberships.openPersonal(player);
            return true;
        }
        if (arguments[0].equalsIgnoreCase("vip")) {
            memberships.openMemberships(player);
            return true;
        }
        if (arguments[0].equalsIgnoreCase("prefix")) {
            return titles.command(player, java.util.Arrays.copyOfRange(arguments, 1, arguments.length));
        }
        if (arguments[0].equalsIgnoreCase("exchange")) {
            exchange.handleSubcommand(player, java.util.Arrays.copyOfRange(arguments, 1, arguments.length));
            return true;
        }
        if (arguments[0].equalsIgnoreCase("gift")) {
            if (memberships.community == null || memberships.community.giftMenu == null) {
                player.sendMessage(net.kyori.adventure.text.Component.text(
                    "当前服务器暂不支持神秘礼物赠送",
                    net.kyori.adventure.text.format.NamedTextColor.RED
                ));
            } else {
                memberships.community.giftMenu.command(player, java.util.Arrays.copyOfRange(arguments, 1, arguments.length));
            }
            return true;
        }
        if (arguments[0].equalsIgnoreCase("redeem")) {
            if (arguments.length != 2) {
                player.sendMessage(messages.chat("redeem.usage"));
            } else {
                redeem(player, arguments[1]);
            }
            return true;
        }
        if (arguments[0].equalsIgnoreCase("mention")) {
            if (chatMention == null) {
                player.sendMessage(net.kyori.adventure.text.Component.text(
                    "当前服务器暂不支持艾特配色设置",
                    net.kyori.adventure.text.format.NamedTextColor.RED
                ));
            } else {
                chatMention.command(
                    player,
                    java.util.Arrays.copyOfRange(arguments, 1, arguments.length),
                    () -> memberships.openPersonal(player)
                );
            }
            return true;
        }
        if (arguments[0].equalsIgnoreCase("shiftf")) {
            if (survivalShortcut == null) {
                player.sendMessage(net.kyori.adventure.text.Component.text(
                    "仅生存服支持 Shift+F 快捷菜单设置",
                    net.kyori.adventure.text.format.NamedTextColor.RED
                ));
            } else {
                survivalShortcut.toggle(player);
            }
            return true;
        }
        if (arguments[0].equalsIgnoreCase("shout")) {
            if (arguments.length < 2) {
                player.sendMessage(messages.chat("chat.shout-usage"));
            } else {
                networkChat.shout(player, String.join(" ", java.util.Arrays.copyOfRange(
                    arguments, 1, arguments.length
                )));
            }
            return true;
        }
        messages.components("commands.player-help").forEach(player::sendMessage);
        return true;
    }

    @Override
    public List<String> onTabComplete(
        CommandSender sender,
        Command command,
        String alias,
        String[] arguments
    ) {
        if (command.getName().equalsIgnoreCase("shout") || arguments.length == 0) {
            return List.of();
        }
        String current = arguments[arguments.length - 1];
        if (arguments.length == 1) {
            boolean communityAdmin = sender.hasPermission("cctsystem.community.admin") || sender.hasPermission("cctsystem.admin");
            var base = new java.util.ArrayList<>(List.of(
                "profile", "store", "gift", "friends", "guild", "party", "wallet",
                "help", "me", "vip", "prefix", "exchange", "redeem", "shout", "mention"
            ));
            if (communityAdmin) base.add("level");
            if (survivalShortcut != null) base.add("shiftf");
            return filterPrefix(base, current);
        }
        String sub = arguments[0].toLowerCase(java.util.Locale.ROOT);
        if (memberships.community != null && java.util.Set.of("profile", "friends", "guild", "party", "wallet", "level").contains(sub)) {
            return memberships.community.tabComplete(sender, arguments);
        }
        if (arguments.length == 2 && sub.equals("gift")) {
            var names = new java.util.LinkedHashSet<String>();
            if (memberships.community != null && memberships.community.network != null && memberships.community.network.mentions != null) {
                names.addAll(memberships.community.network.mentions.publicNames().values());
            }
            for (Player online : org.bukkit.Bukkit.getOnlinePlayers()) {
                names.add(online.getName());
            }
            if (sender instanceof Player p) names.remove(p.getName());
            return filterPrefix(new java.util.ArrayList<>(names), current);
        }
        if (arguments.length == 2 && sub.equals("mention")) {
            return chatMention == null ? List.of() : filterPrefix(chatMention.completions(), current);
        }
        if (arguments.length == 2 && sub.equals("prefix")) {
            return sender instanceof Player player ? filterPrefix(titles.completions(player), current) : List.of();
        }
        if (arguments.length == 3 && sub.equals("prefix")) {
            return sender instanceof Player player
                ? filterPrefix(titles.completions(player, arguments[1]), current) : List.of();
        }
        if (arguments.length >= 2 && sub.equals("exchange")) {
            return exchange.completeArgs(java.util.Arrays.copyOfRange(arguments, 1, arguments.length));
        }
        return List.of();
    }

    private static List<String> filterPrefix(List<String> candidates, String input) {
        String prefix = input == null ? "" : input.toLowerCase(java.util.Locale.ROOT);
        return candidates.stream()
            .filter(candidate -> candidate.toLowerCase(java.util.Locale.ROOT).startsWith(prefix))
            .toList();
    }

    private void redeem(Player player, String code) {
        RedeemCodeService service = providers.find(RedeemCodeServiceProvider.KEY).orElse(null);
        if (service == null) {
            player.sendMessage(messages.chat("redeem.service-unavailable"));
            return;
        }
        player.sendMessage(messages.chat("redeem.processing"));
        service.redeem(new RedeemRequest(
            player.getUniqueId(), code, "game:" + UUID.randomUUID(), "GAME_COMMAND"
        )).whenComplete((result, failure) -> platformTasks.callMain(() -> {
            if (!player.isOnline()) {
                return null;
            }
            if (failure != null) {
                logger.warn("Redeem command failed", failure);
                player.sendMessage(messages.chat("redeem.failed"));
            } else {
                showResult(player, result);
            }
            return null;
        }));
    }

    private void showResult(Player player, RedeemResult result) {
        if ("COMPLETED".equals(result.status())) {
            player.sendMessage(messages.chat("redeem.completed"));
            result.rewards().forEach(reward -> player.sendMessage(messages.chat(
                "redeem.reward", java.util.Map.of("reward", reward.description())
            )));
        } else if ("REVIEW_REQUIRED".equals(result.status())) {
            player.sendMessage(messages.chat("redeem.review-required"));
        } else {
            player.sendMessage(messages.chat("redeem.incomplete"));
        }
    }
}
