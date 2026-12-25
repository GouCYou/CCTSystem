package cn.cctstudio.cctsystem.platform.paper;

import cn.cctstudio.cctsystem.core.CctRuntime;
import cn.cctstudio.cctsystem.contract.NodeRole;
import cn.cctstudio.cctsystem.exchange.CurrencyGatewayProvider;
import cn.cctstudio.cctsystem.membership.MembershipServiceProvider;
import cn.cctstudio.cctsystem.points.PointsServiceProvider;
import cn.cctstudio.cctsystem.points.PointsMutationDisposition;
import cn.cctstudio.cctsystem.storage.mysql.DatabaseProvider;
import cn.cctstudio.cctsystem.storage.mysql.PlayerMailbox;
import cn.cctstudio.cctsystem.storage.mysql.PlayerMailbox.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import static cn.cctstudio.cctsystem.platform.paper.CommunityMenus.text;

final class PaperMailbox implements Listener {
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
        .withZone(ZoneId.of("Asia/Shanghai"));
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int GUI_PAGE_SIZE = 27;
    private final PaperBootstrap plugin;
    private final CctRuntime runtime;
    private final PaperTaskExecutor tasks;
    private final boolean lobby;
    private final EnumSet<RewardType> types = EnumSet.noneOf(RewardType.class);
    private final AtomicBoolean running = new AtomicBoolean();
    private final Map<UUID, InboxView> inboxViews = new HashMap<>();
    final GadgetsMenuBridge gadgets;

    PaperMailbox(PaperBootstrap plugin, CctRuntime runtime, PaperTaskExecutor tasks) {
        this.plugin = plugin;
        this.runtime = runtime;
        this.tasks = tasks;
        this.lobby = runtime.config().serverId().equals("lobby");
        this.gadgets = new GadgetsMenuBridge(plugin, tasks);
        if (lobby) {
            if (runtime.config().roles().contains(NodeRole.BUSINESS_AUTHORITY)) types.add(RewardType.MEMBERSHIP);
            if (runtime.config().roles().contains(NodeRole.POINTS_AUTHORITY)) types.add(RewardType.POINTS);
        }
        if (runtime.config().serverId().equals("survival") && runtime.config().roles().contains(NodeRole.ECONOMY_SOURCE)) {
            types.add(RewardType.SURVIVAL_COINS);
        }
    }

    boolean enabled() {
        return runtime.config().database().enabled() && !runtime.config().roles().contains(NodeRole.AUTH_AUTHORITY);
    }

    void register() {
        var command = plugin.getCommand("mail");
        if (command != null) {
            command.setExecutor((sender, ignored, label, arguments) -> {
                if (sender instanceof Player player) command(player, arguments);
                else sender.sendMessage(green("请在游戏中使用 /mail."));
                return true;
            });
            command.setTabCompleter((sender, ignored, alias, arguments) -> {
                if (!(sender instanceof Player)) return List.of();
                if (arguments.length == 1) {
                    String prefix = arguments[0].toLowerCase(Locale.ROOT);
                    return List.of("claimall", "clear", "page").stream()
                        .filter(candidate -> candidate.startsWith(prefix))
                        .toList();
                }
                if (arguments.length == 2 && arguments[0].equalsIgnoreCase("page")) {
                    String prefix = arguments[1].toLowerCase(Locale.ROOT);
                    return List.of("1", "2", "3").stream()
                        .filter(candidate -> candidate.startsWith(prefix))
                        .toList();
                }
                return List.of();
            });
        }
        if (!enabled()) return;
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        if (lobby || !types.isEmpty()) plugin.getServer().getScheduler().runTaskTimer(plugin, this::poll, 100, 40);
    }

    private void command(Player player, String[] args) {
        if (!enabled()) {
            player.sendMessage(green("进入游戏子服后即可查看邮件."));
            return;
        }
        if (args.length == 0) {
            open(player);
            return;
        }
        if (args.length == 1) {
            if (args[0].equalsIgnoreCase("claimall")) {
                claimAll(player, false);
                return;
            }
            if (args[0].equalsIgnoreCase("clear")) {
                deleteReadAll(player, false);
                return;
            }
        }
        if (args.length == 2) {
            try {
                switch (args[0].toLowerCase(Locale.ROOT)) {
                    case "page" -> {
                        int page = Integer.parseInt(args[1]);
                        if (page > 0) {
                            open(player, page - 1);
                            return;
                        }
                    }
                    case "read", "claim" -> {
                        UUID id = mailId(player, args[1]);
                        if (id == null) player.sendMessage(green("请先输入 /mail 打开邮件箱."));
                        else openDetail(player, id, args[0].equalsIgnoreCase("claim"), currentPage(player));
                        return;
                    }
                    case "delete" -> {
                        UUID id = mailId(player, args[1]);
                        if (id == null) player.sendMessage(green("请先输入 /mail 打开邮件箱."));
                        else deleteMail(player, id, currentPage(player), false);
                        return;
                    }
                    default -> { }
                }
            } catch (IllegalArgumentException ignored) {
                // Invalid clicks and manually entered arguments share the help message.
            }
        }
        player.sendMessage(colored("输入 /mail 打开邮件箱，/mail claimall 一键领取，/mail clear 清理已阅历史.", NamedTextColor.GRAY));
    }

    private UUID mailId(Player player, String argument) {
        if (!argument.matches("[0-9]+")) return UUID.fromString(argument);
        int number = Integer.parseInt(argument);
        InboxView view = inboxViews.get(player.getUniqueId());
        return view != null && number > 0 && number <= view.displayed.size() ? view.displayed.get(number - 1) : null;
    }

    private int currentPage(Player player) {
        InboxView view = inboxViews.get(player.getUniqueId());
        return view == null ? 0 : view.page;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        UUID playerId = player.getUniqueId();
        query(() -> store().inboxCount(playerId)).thenAccept(count -> {
            if (count == 0) return;
            tasks.callMain(() -> {
                if (player.isOnline()) player.sendMessage(Component.empty()
                    .append(colored("邮件  ", NamedTextColor.AQUA).decorate(TextDecoration.BOLD))
                    .append(colored("你有 ", NamedTextColor.WHITE))
                    .append(colored(count + " 封", NamedTextColor.GOLD))
                    .append(colored("未读或未领取的邮件  ", NamedTextColor.GRAY))
                    .append(link("/mail 查看邮件", "", NamedTextColor.AQUA)));
                return null;
            });
        }).exceptionally(failure -> {
            plugin.getLogger().fine("Mailbox reminder temporarily unavailable");
            return null;
        });
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        inboxViews.remove(event.getPlayer().getUniqueId());
    }

    @EventHandler
    public void onInventoryClick(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder(false) instanceof MailPage page)) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player) || page.player != player || page.used) return;
        Runnable action = event.isRightClick()
            ? page.rightButtons.getOrDefault(event.getRawSlot(), page.leftButtons.get(event.getRawSlot()))
            : (event.isLeftClick() ? page.leftButtons.get(event.getRawSlot()) : null);
        if (action == null) return;
        page.used = true;
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (player.getOpenInventory().getTopInventory() != page.inv) return;
            action.run();
        });
    }

    @EventHandler
    public void onInventoryDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder(false) instanceof MailPage) {
            event.setCancelled(true);
        }
    }

    void admin(CommandSender sender, String[] args) {
        if (args.length == 2 && args[1].equalsIgnoreCase("list")) {
            respond(sender, query(() -> store().list(null, 0, 15)), mails -> {
                if (mails.isEmpty()) sender.sendMessage(green("暂无邮件."));
                for (Mail mail : mails) sender.sendMessage(green(mail.id() + " · " + mail.draft().title()
                    + " · " + mail.playerUuid() + " · " + state(mail)));
            });
            return;
        }
        if (args.length < 4 || !List.of("send", "edit").contains(args[1].toLowerCase(Locale.ROOT))) {
            sender.sendMessage(green("用法 /cctadmin mail send <玩家名> <邮件JSON>、mail edit <邮件编号> <邮件JSON>、mail list"));
            return;
        }
        String json = String.join(" ", java.util.Arrays.copyOfRange(args, 3, args.length));
        respond(sender, query(() -> {
            Draft draft = JSON.readValue(json, Draft.class);
            if (args[1].equalsIgnoreCase("send")) {
                UUID player = store().resolve(args[2]).orElseThrow(() -> new IllegalArgumentException("找不到该玩家."));
                return "邮件已发送，编号 " + store().send(UUID.randomUUID(), player, draft, sender.getName());
            }
            return store().edit(UUID.fromString(args[2]), draft) ? "邮件已更新." : "找不到可编辑的邮件.";
        }), result -> sender.sendMessage(green(result)));
    }

    void open(Player player) {
        open(player, 0);
    }

    private void open(Player player, int requestedPage) {
        UUID playerId = player.getUniqueId();
        InboxView view = inboxViews.computeIfAbsent(playerId, ignored -> new InboxView());
        long request = ++view.request;
        respond(player, query(() -> {
            PlayerMailbox mailbox = store();
            return new InboxLoad(mailbox.inbox(playerId, requestedPage, GUI_PAGE_SIZE), mailbox.inboxCount(playerId));
        }), loaded -> {
            if (request != view.request || !player.isOnline()) return;
            InboxPage inbox = loaded.page();
            view.page = inbox.page();
            view.displayed.clear();
            for (Mail mail : inbox.mails()) view.displayed.add(mail.id());
            showInboxGui(player, inbox, loaded.pendingCount());
        });
    }

    private MailPage createSocialPage(Player player, String title) {
        MailPage page = new MailPage(player, title);
        SocialNav.draw(page.inv, player, 0, (slot, cmd) -> page.put(slot, () -> {
            player.closeInventory();
            player.performCommand("cct " + cmd);
        }));
        page.set(8, Material.BARRIER, "&4关闭窗口", player::closeInventory);
        return page;
    }

    private void showInboxGui(Player player, InboxPage inbox, int pendingCount) {
        MailPage page = createSocialPage(player, "我的邮件");
        List<Mail> mails = inbox.mails();
        int curPage = inbox.page();
        int totalPages = inbox.totalPages();

        if (curPage > 0) {
            page.set(9, Material.ARROW, "上一页", () -> open(player, curPage - 1),
                "第 " + curPage + " / " + totalPages + " 页");
        }
        if (curPage + 1 < totalPages) {
            page.set(17, Material.ARROW, "下一页", () -> open(player, curPage + 1),
                "第 " + (curPage + 2) + " / " + totalPages + " 页");
        }

        if (mails.isEmpty()) {
            page.set(31, Material.MAP, "暂无邮件", player::closeInventory,
                "当前收件箱与历史邮件为空");
        } else {
            for (int i = 0; i < mails.size(); i++) {
                Mail mail = mails.get(i);
                int slot = 18 + i;
                boolean claimable = hasUnclaimedRewards(mail);
                boolean unread = mail.readAt() == null;
                Material icon = claimable ? Material.CHEST : (unread ? Material.WRITTEN_BOOK : Material.BOOK);
                String name = (claimable ? "&6" : unread ? "&b" : "&f") + mail.draft().title();

                var lore = new ArrayList<String>();
                if (claimable) lore.add("&6● 待领取附件");
                else if (unread) lore.add("&b● 未读邮件");
                else if (!mail.draft().rewards().isEmpty()) lore.add("&a● 已阅 · 附件已领取");
                else lore.add("&7● 已阅历史邮件");

                lore.add("发件人： &f" + mail.sender());
                lore.add("时间： &7" + DATE.format(Instant.ofEpochMilli(mail.createdAt())));
                if (mail.draft().expiresAt() != null) {
                    lore.add("有效期至： &e" + DATE.format(Instant.ofEpochMilli(mail.draft().expiresAt())));
                }
                if (!mail.draft().rewards().isEmpty()) {
                    String rewards = String.join("、", mail.draft().rewards().stream().map(Reward::display).toList());
                    lore.add("附件： &e" + truncate(rewards, 28));
                }
                List<String> preview = wrapLines(mail.draft().body(), 24, 2);
                if (!preview.isEmpty()) {
                    lore.add("");
                    for (String line : preview) lore.add("&7" + line);
                }
                lore.add("");
                if (claimable) {
                    lore.add("&e左键查看详情 · 右键直接领取附件");
                } else {
                    lore.add("&e左键查看详情 · 右键删除邮件");
                }

                page.set(slot, icon, name,
                    () -> openDetail(player, mail.id(), false, curPage),
                    claimable
                        ? () -> openDetail(player, mail.id(), true, curPage)
                        : () -> confirmDeleteSingle(player, mail, curPage),
                    lore.toArray(String[]::new));
            }
        }

        if (pendingCount > 0) {
            page.set(47, Material.CHEST_MINECART, "&6一键已读并领取",
                () -> readAndClaimAll(player),
                "待处理邮件： &e" + pendingCount + " 封",
                "自动标记所有未读邮件为已读并领取全部附件", "", "&e点击一键处理！");
        } else {
            page.set(47, Material.MINECART, "&7暂无待处理邮件",
                () -> player.sendMessage(colored("所有邮件均已阅读且无待领取附件.", NamedTextColor.GRAY)),
                "当前没有未读邮件或未领取的附件");
        }
        page.set(49, Material.ARROW, "返回个人档案", () -> {
            player.closeInventory();
            player.performCommand("cct me");
        });
        page.set(51, Material.CAULDRON, "&c清理已阅历史",
            () -> confirmDeleteRead(player, curPage),
            "删除所有已阅且无待领附件的历史邮件", "不会影响未读或有未领附件的邮件", "", "&e点击清理！");

        page.show();
    }

    private void openDetail(Player player, UUID id, boolean claim, int backPage) {
        UUID playerId = player.getUniqueId();
        respond(player, query(() -> claim ? store().claim(playerId, id) : store().read(playerId, id)), result -> {
            if (!player.isOnline()) return;
            if (result.isEmpty()) {
                player.sendMessage(colored(claim ? "此邮件的附件已领取、已过期或不可领取."
                    : "此邮件已删除、已过期或不可查看.", NamedTextColor.YELLOW));
                open(player, backPage);
                return;
            }
            Mail mail = result.orElseThrow();
            if (claim) {
                player.sendMessage(green("附件已领取，将自动发放.神秘宝库与神秘之尘在大厅到账."));
                triggerPoll();
            }
            showDetailGui(player, mail, backPage);
        });
    }

    private void showDetailGui(Player player, Mail mail, int backPage) {
        MailPage page = createSocialPage(player, "邮件详情");
        boolean claimable = hasUnclaimedRewards(mail);
        String expiry = mail.draft().expiresAt() == null ? "长期有效"
            : DATE.format(Instant.ofEpochMilli(mail.draft().expiresAt()));

        var lore = new ArrayList<String>();
        lore.add("发件人： &f" + mail.sender());
        lore.add("发送时间： &7" + DATE.format(Instant.ofEpochMilli(mail.createdAt())));
        lore.add("有效期： &7" + expiry);
        lore.add("状态： " + statusLabel(mail));
        lore.add("");
        for (String line : wrapLines(mail.draft().body(), 26, 20)) {
            lore.add("&f" + line);
        }
        if (!mail.draft().rewards().isEmpty()) {
            lore.add("");
            lore.add("&6附件内容：");
            for (Reward r : mail.draft().rewards()) {
                lore.add(" &e· " + r.display());
            }
        }
        page.inv.setItem(22, SocialNav.item(Material.WRITTEN_BOOK, "&6" + mail.draft().title(), lore.toArray(String[]::new)));

        if (claimable) {
            page.set(30, Material.LIME_CONCRETE, "&a领取附件",
                () -> openDetail(player, mail.id(), true, backPage),
                "领取本邮件附带的全部奖励", "", "&e点击立即领取！");
            page.set(32, Material.GRAY_CONCRETE, "&7删除此邮件",
                () -> {
                    player.sendMessage(colored("请先领取本邮件的附件，再删除邮件.", NamedTextColor.YELLOW));
                    showDetailGui(player, mail, backPage);
                },
                "此邮件仍有未领取的附件", "请先领取后再删除");
        } else {
            page.set(31, Material.RED_CONCRETE, "&c删除此邮件",
                () -> confirmDeleteSingle(player, mail, backPage),
                "删除后将无法再查看此邮件", "", "&e点击确认删除！");
        }

        page.set(49, Material.ARROW, "返回邮件箱", () -> open(player, backPage));
        page.show();
    }

    private void confirmDeleteSingle(Player player, Mail mail, int backPage) {
        MailPage page = createSocialPage(player, "确认删除邮件");
        page.set(21, Material.LIME_CONCRETE, "&a确认删除",
            () -> deleteMail(player, mail.id(), backPage, true),
            "邮件： &f" + mail.draft().title(), "删除后将无法找回", "", "&e点击确认删除！");
        page.set(23, Material.RED_CONCRETE, "&c取消",
            () -> open(player, backPage), "返回邮件箱");
        page.set(49, Material.ARROW, "返回邮件箱", () -> open(player, backPage));
        page.show();
    }

    private void confirmDeleteRead(Player player, int backPage) {
        MailPage page = createSocialPage(player, "确认清理已阅历史");
        page.set(21, Material.LIME_CONCRETE, "&a确认清理",
            () -> deleteReadAll(player, true),
            "将删除所有已阅且无未领附件的历史邮件", "未读邮件与待领取附件将完整保留", "", "&e点击确认清理！");
        page.set(23, Material.RED_CONCRETE, "&c取消",
            () -> open(player, backPage), "返回邮件箱");
        page.set(49, Material.ARROW, "返回邮件箱", () -> open(player, backPage));
        page.show();
    }

    private void deleteMail(Player player, UUID id, int backPage, boolean reopenGui) {
        UUID playerId = player.getUniqueId();
        respond(player, query(() -> store().delete(playerId, id)), deleted -> {
            if (deleted) {
                player.sendMessage(green("邮件已删除."));
            } else {
                player.sendMessage(colored("无法删除该邮件（可能仍有未领取的附件或已被删除）.", NamedTextColor.YELLOW));
            }
            if (reopenGui && player.isOnline()) open(player, backPage);
        });
    }

    private void deleteReadAll(Player player, boolean reopenGui) {
        UUID playerId = player.getUniqueId();
        respond(player, query(() -> store().deleteRead(playerId)), count -> {
            if (count == 0) {
                player.sendMessage(colored("当前没有可清理的已阅历史邮件.", NamedTextColor.GRAY));
            } else {
                player.sendMessage(green("已清理 " + count + " 封已阅历史邮件."));
            }
            if (reopenGui && player.isOnline()) open(player, 0);
        });
    }

    private void readAndClaimAll(Player player) {
        UUID playerId = player.getUniqueId();
        respond(player, query(() -> store().readAndClaimAll(playerId)), res -> {
            if (res.claimed() == 0 && res.markedRead() == 0) {
                player.sendMessage(colored("当前没有未读或可领取附件的邮件.", NamedTextColor.GRAY));
            } else {
                var parts = new ArrayList<String>();
                if (res.claimed() > 0) parts.add("领取了 " + res.claimed() + " 封邮件的附件（将自动发放）");
                if (res.markedRead() > 0) parts.add("已阅 " + res.markedRead() + " 封未读邮件");
                player.sendMessage(green("已" + String.join("，", parts) + "."));
                if (res.claimed() > 0) triggerPoll();
            }
            if (player.isOnline()) open(player, currentPage(player));
        });
    }

    private void claimAll(Player player, boolean reopenGui) {
        UUID playerId = player.getUniqueId();
        respond(player, query(() -> store().claimAll(playerId)), count -> {
            String status = count == 0 ? "当前没有可领取的邮件附件."
                : "已领取 " + count + " 封邮件的附件，将自动发放.神秘宝库与神秘之尘在大厅到账.";
            player.sendMessage(colored(status, count == 0 ? NamedTextColor.GRAY : NamedTextColor.GREEN));
            if (count > 0) triggerPoll();
            if (reopenGui && player.isOnline()) open(player, currentPage(player));
        });
    }

    private static boolean hasUnclaimedRewards(Mail mail) {
        return mail.claimedAt() == null && !mail.draft().rewards().isEmpty();
    }

    private static String statusLabel(Mail mail) {
        if (mail.review() > 0) return "&c附件待核对";
        if (!mail.draft().rewards().isEmpty()) {
            if (mail.claimedAt() == null) return "&6待领取附件";
            return mail.pending() > 0 ? "&e附件发放中" : "&a已领取";
        }
        return mail.readAt() == null ? "&b未读" : "&7已阅";
    }

    private static List<String> wrapLines(String body, int maxWidth, int maxLines) {
        List<String> out = new ArrayList<>();
        if (body == null || body.isBlank()) return out;
        for (String raw : body.split("\\R")) {
            String line = raw.stripTrailing();
            if (line.isEmpty()) {
                if (out.size() < maxLines) out.add("");
                continue;
            }
            int pos = 0;
            while (pos < line.length()) {
                if (out.size() >= maxLines) return out;
                int end = Math.min(line.length(), pos + maxWidth);
                String chunk = line.substring(pos, end);
                if (out.size() == maxLines - 1 && end < line.length()) {
                    chunk = chunk.substring(0, Math.max(1, chunk.length() - 1)) + "…";
                    out.add(chunk);
                    return out;
                }
                out.add(chunk);
                pos = end;
            }
        }
        return out;
    }

    private static String truncate(String text, int max) {
        if (text == null || text.length() <= max) return text == null ? "" : text;
        return text.substring(0, Math.max(1, max - 1)) + "…";
    }

    private static Component link(String label, String arguments, NamedTextColor color) {
        return colored("[", NamedTextColor.GRAY)
            .append(colored(label, color).decorate(TextDecoration.UNDERLINED))
            .append(colored("]", NamedTextColor.GRAY))
            .hoverEvent(HoverEvent.showText(colored("点击" + label, color)))
            .clickEvent(ClickEvent.runCommand("/cctsystem:mail" + arguments));
    }

    void triggerPoll() {
        if (!enabled() || !plugin.isEnabled()) return;
        plugin.getServer().getScheduler().runTask(plugin, this::poll);
    }

    private void poll() {
        if (!running.compareAndSet(false, true)) return;
        var allOnline = plugin.getServer().getOnlinePlayers().stream().map(Player::getUniqueId).toList();
        var online = lobby && gadgets.isAvailable() ? allOnline : List.<UUID>of();
        query(() -> {
            var store = store();
            store.flagInterrupted();
            var available = types.clone();
            if (runtime.providers().find(CurrencyGatewayProvider.KEY).isEmpty()) available.remove(RewardType.SURVIVAL_COINS);
            if (runtime.providers().find(PointsServiceProvider.KEY).isEmpty()) available.remove(RewardType.POINTS);
            if (runtime.providers().find(MembershipServiceProvider.KEY).isEmpty()) available.remove(RewardType.MEMBERSHIP);
            return store.pending(available, online);
        }).thenCompose(jobs -> {
            CompletionStage<Void> work = CompletableFuture.completedFuture(null);
            for (Attachment job : jobs) {
                work = work.thenCompose(ignored -> dispatch(job).exceptionally(failure -> {
                    plugin.getLogger().warning("Direct delivery requires attention " + job.id() + ": " + failure.getMessage());
                    return null;
                }));
            }
            return work;
        }).thenCompose(ignored -> {
            if (allOnline.isEmpty()) return CompletableFuture.completedFuture(List.<Mail>of());
            return query(() -> store().directNotices(allOnline)).exceptionally(e -> List.of());
        }).thenAccept(notices -> {
            if (notices.isEmpty() || !plugin.isEnabled()) return;
            tasks.callMain(() -> {
                for (Mail mail : notices) {
                    Player player = plugin.getServer().getPlayer(mail.playerUuid());
                    if (player == null || !player.isOnline()) continue;
                    String items = String.join("、", mail.draft().rewards().stream().map(Reward::display).toList());
                    if (PlayerMailbox.SENDER_STORE.equals(mail.sender())) {
                        player.sendMessage(Component.empty()
                            .append(colored("商店到账  ", NamedTextColor.GREEN).decorate(TextDecoration.BOLD))
                            .append(colored("你购买的 ", NamedTextColor.WHITE))
                            .append(colored(items, NamedTextColor.GOLD))
                            .append(colored(" 已直接发放到账！", NamedTextColor.GREEN)));
                    } else if (PlayerMailbox.SENDER_GIFT.equals(mail.sender())) {
                        player.sendMessage(Component.empty()
                            .append(colored("收到礼物  ", NamedTextColor.LIGHT_PURPLE).decorate(TextDecoration.BOLD))
                            .append(colored(mail.draft().body(), NamedTextColor.YELLOW)));
                    } else {
                        player.sendMessage(Component.empty()
                            .append(colored(mail.draft().title() + "  ", NamedTextColor.AQUA).decorate(TextDecoration.BOLD))
                            .append(colored(items + " 已自动到账.", NamedTextColor.WHITE)));
                    }
                }
                return null;
            });
        }).whenComplete((ignored, failure) -> {
            running.set(false);
            if (failure != null) plugin.getLogger().fine("Delivery queue temporarily unavailable");
        });
    }

    private CompletionStage<Void> dispatch(Attachment job) {
        return query(() -> store().change(job.id(), Status.PENDING, Status.RUNNING)).thenCompose(reserved -> {
            if (!reserved) return CompletableFuture.completedFuture(null);
            return CompletableFuture.completedFuture(job).thenCompose(this::deliver)
                .handle((state, failure) -> failure == null ? state : Status.REVIEW)
                .thenCompose(result -> query(() -> store().change(job.id(), Status.RUNNING, result)))
                .thenAccept(ignored -> {});
        });
    }

    private CompletionStage<Status> deliver(Attachment job) {
        Reward reward = job.reward();
        return switch (reward.type()) {
            case POINTS -> runtime.providers().find(PointsServiceProvider.KEY).orElseThrow()
                .credit(job.playerUuid(), reward.amount(), job.id(), "PLAYER_MAIL", job.id().toString())
                .thenApply(result -> status(result.disposition() == PointsMutationDisposition.COMPLETED));
            case SURVIVAL_COINS -> runtime.providers().find(CurrencyGatewayProvider.KEY).orElseThrow()
                .deposit(job.playerUuid(), BigDecimal.valueOf(reward.amount())).thenApply(result -> status(result.successful()));
            case MEMBERSHIP -> runtime.providers().find(MembershipServiceProvider.KEY).orElseThrow()
                .grantMailReward(job.id(), job.playerUuid())
                .thenApply(ignored -> Status.DELIVERED);
            case MYSTERY_BOX, MYSTERY_DUST, MYSTERY_GIFT, GIFTED_BOX_PACK -> {
                if (!lobby) yield CompletableFuture.completedFuture(Status.PENDING);
                yield gadgets.deliver(job.playerUuid(), reward);
            }
        };
    }

    private static Status status(boolean delivered) {
        return delivered ? Status.DELIVERED : Status.REVIEW;
    }

    private PlayerMailbox store() {
        return new PlayerMailbox(runtime.providers().find(DatabaseProvider.KEY).orElseThrow());
    }

    private <T> CompletableFuture<T> query(Callable<T> task) {
        return CompletableFuture.supplyAsync(() -> {
            try { return task.call(); }
            catch (Exception exception) { throw new CompletionException(exception); }
        }, runtime.executors().blocking());
    }

    private <T> void respond(CommandSender sender, CompletionStage<T> result, java.util.function.Consumer<T> success) {
        result.whenComplete((value, failure) -> tasks.callMain(() -> {
            if (sender instanceof Player player && !player.isOnline()) return null;
            if (failure == null) success.accept(value);
            else {
                Throwable cause = failure.getCause() == null ? failure : failure.getCause();
                sender.sendMessage(green(cause instanceof IllegalArgumentException ? cause.getMessage() : "邮件服务暂不可用."));
            }
            return null;
        }));
    }

    private static Component green(String text) {
        return colored(text, NamedTextColor.GREEN);
    }

    private static Component colored(String text, NamedTextColor color) {
        return Component.text(text, color).decoration(TextDecoration.ITALIC, false);
    }

    private static final class MailPage implements InventoryHolder {
        final Player player;
        final Inventory inv;
        final Map<Integer, Runnable> leftButtons = new HashMap<>();
        final Map<Integer, Runnable> rightButtons = new HashMap<>();
        boolean used;

        MailPage(Player player, String title) {
            this.player = player;
            this.inv = Bukkit.createInventory(this, 54, text("&8" + title));
        }

        @Override
        public Inventory getInventory() {
            return inv;
        }

        void put(int slot, Runnable leftAction) {
            if (slot >= 0 && slot < 54 && leftAction != null) leftButtons.put(slot, leftAction);
        }

        void set(int slot, Material mat, String name, Runnable leftAction, String... lore) {
            set(slot, mat, name, leftAction, null, lore);
        }

        void set(int slot, Material mat, String name, Runnable leftAction, Runnable rightAction, String... lore) {
            if (slot < 0 || slot >= 54) return;
            inv.setItem(slot, SocialNav.item(mat, name, lore));
            if (leftAction != null) leftButtons.put(slot, leftAction);
            if (rightAction != null) rightButtons.put(slot, rightAction);
        }

        void show() {
            player.openInventory(inv);
        }
    }

    private record InboxLoad(InboxPage page, int pendingCount) {}

    private static final class InboxView {
        private final List<UUID> displayed = new ArrayList<>();
        private long request;
        private int page;
    }

    private static String state(Mail mail) {
        if (mail.review() > 0) return "附件待核对";
        if (!mail.draft().rewards().isEmpty() && mail.claimedAt() != null) {
            return mail.pending() > 0 ? "附件发放中" : "已领取";
        }
        if (mail.draft().expiresAt() != null && mail.draft().expiresAt() <= System.currentTimeMillis()) return "已过期";
        if (mail.draft().rewards().isEmpty()) return mail.readAt() == null ? "未读" : "已读";
        return "待领取";
    }
}
