package cn.cctstudio.cctsystem.platform.paper;

import cn.cctstudio.cctsystem.core.concurrent.PlatformTaskExecutor;
import cn.cctstudio.cctsystem.core.config.CctConfig;
import cn.cctstudio.cctsystem.core.config.ExchangeSourceConfig;
import cn.cctstudio.cctsystem.core.logging.CctLogger;
import cn.cctstudio.cctsystem.core.provider.ProviderRegistry;
import cn.cctstudio.cctsystem.exchange.ExchangeOrigin;
import cn.cctstudio.cctsystem.exchange.ExchangeQuote;
import cn.cctstudio.cctsystem.exchange.ExchangeRequest;
import cn.cctstudio.cctsystem.exchange.ExchangeResult;
import cn.cctstudio.cctsystem.exchange.ExchangeService;
import cn.cctstudio.cctsystem.exchange.ExchangeServiceProvider;
import cn.cctstudio.cctsystem.exchange.ExchangeStatus;
import cn.cctstudio.cctsystem.exchange.RemoteExchangeServiceProvider;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.NumberFormat;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

final class PaperExchangeMenu implements Listener, CommandExecutor, TabCompleter {
    private static final DateTimeFormatter RESET_TIME = DateTimeFormatter.ofPattern("MM-dd HH:mm");
    private static final NumberFormat INTEGER = NumberFormat.getIntegerInstance(Locale.CHINA);
    private static final List<String> AMOUNT_PRESETS = List.of("1", "10", "50", "100", "500", "max");

    private final JavaPlugin plugin;
    private final ProviderRegistry providers;
    private final PlatformTaskExecutor platformTasks;
    private final CctLogger logger;
    private final ZoneId timezone;
    private final String localServerId;
    private final List<ExchangeSourceConfig> sources;
    private final Map<String, ExchangeSourceConfig> sourcesById;
    private final String defaultSourceId;
    private final java.util.Set<UUID> inFlight = ConcurrentHashMap.newKeySet();
    private final PaperMessages messages;
    private final PaperMenus menus;
    private final PaperLuckPermsTitles titles;
    private final Map<String, CompletableFuture<ExchangeQuote>> loading = new ConcurrentHashMap<>();

    PaperExchangeMenu(
        JavaPlugin plugin,
        ProviderRegistry providers,
        CctConfig config,
        PlatformTaskExecutor platformTasks,
        CctLogger logger,
        PaperMessages messages,
        PaperMenus menus,
        PaperLuckPermsTitles titles
    ) {
        this.plugin = plugin;
        this.providers = providers;
        this.platformTasks = platformTasks;
        this.logger = logger;
        this.messages = messages;
        this.menus = menus;
        this.titles = titles;
        this.timezone = ZoneId.of(config.exchange().timezone());
        this.localServerId = config.serverId();
        this.sources = config.exchange().sources().stream()
            .filter(ExchangeSourceConfig::enabled)
            .toList();
        var map = new LinkedHashMap<String, ExchangeSourceConfig>();
        for (ExchangeSourceConfig source : this.sources) {
            map.put(source.sourceId().toLowerCase(Locale.ROOT), source);
        }
        this.sourcesById = Map.copyOf(map);
        ExchangeSourceConfig preferred = resolveDefaultSource(this.sources, this.localServerId);
        this.defaultSourceId = preferred == null ? null : preferred.sourceId();
    }

    static ExchangeSourceConfig resolveDefaultSource(List<ExchangeSourceConfig> enabledSources, String serverId) {
        if (enabledSources == null || enabledSources.isEmpty()) return null;
        if (serverId != null && !serverId.isBlank()) {
            for (ExchangeSourceConfig source : enabledSources) {
                if (source.serverId().equalsIgnoreCase(serverId)) return source;
            }
        }
        for (ExchangeSourceConfig source : enabledSources) {
            if ("survival".equalsIgnoreCase(source.serverId())) return source;
        }
        return enabledSources.getFirst();
    }

    static int[] switcherSlots(int count) {
        int clamped = Math.max(0, Math.min(9, count));
        return switch (clamped) {
            case 0 -> new int[0];
            case 1 -> new int[]{40};
            case 2 -> new int[]{39, 41};
            case 3 -> new int[]{38, 40, 42};
            case 4 -> new int[]{37, 39, 41, 43};
            default -> {
                int start = 36 + (9 - clamped) / 2;
                int[] slots = new int[clamped];
                for (int i = 0; i < clamped; i++) slots[i] = start + i;
                yield slots;
            }
        };
    }

    record SwitcherEntry(int slot, String serverId, String displayName, Material icon) {}

    static final List<SwitcherEntry> SWITCHER_ENTRIES = List.of(
        new SwitcherEntry(38, "survival", "生存服", Material.GRASS_BLOCK),
        new SwitcherEntry(39, "creative", "创造服", Material.QUARTZ_BLOCK),
        new SwitcherEntry(40, "parkour", "跑酷服", Material.IRON_BOOTS),
        new SwitcherEntry(41, "duel", "决斗服", Material.FISHING_ROD),
        new SwitcherEntry(42, "overwatch", "守望荣耀", Material.NETHER_STAR)
    );

    static String serverDisplayName(String serverId) {
        if (serverId == null) return "其他服";
        return switch (serverId.toLowerCase(Locale.ROOT)) {
            case "survival" -> "生存服";
            case "parkour" -> "跑酷服";
            case "creative" -> "创造服";
            case "duel", "duels" -> "决斗服";
            case "overwatch" -> "守望荣耀";
            case "lobby" -> "大厅";
            case "skyblock" -> "空岛服";
            default -> serverId;
        };
    }

    static Material serverIcon(String serverId) {
        if (serverId == null) return Material.EMERALD;
        return switch (serverId.toLowerCase(Locale.ROOT)) {
            case "survival" -> Material.GRASS_BLOCK;
            case "parkour" -> Material.IRON_BOOTS;
            case "creative" -> Material.QUARTZ_BLOCK;
            case "duel", "duels" -> Material.IRON_SWORD;
            case "overwatch" -> Material.NETHER_STAR;
            case "lobby" -> Material.COMPASS;
            default -> Material.EMERALD;
        };
    }

    static boolean isOpenSource(List<ExchangeSourceConfig> enabledSources, String serverId) {
        if (enabledSources == null || serverId == null) return false;
        for (ExchangeSourceConfig source : enabledSources) {
            if (source.enabled() && source.serverId().equalsIgnoreCase(serverId)) return true;
        }
        return false;
    }

    ExchangeSourceConfig findSource(String selector) {
        if (selector == null || selector.isBlank()) return null;
        String key = selector.trim().toLowerCase(Locale.ROOT);
        ExchangeSourceConfig byId = sourcesById.get(key);
        if (byId != null) return byId;
        for (ExchangeSourceConfig source : sources) {
            if (source.serverId().equalsIgnoreCase(key)) return source;
        }
        return null;
    }

    @Override
    public boolean onCommand(
        CommandSender sender,
        Command command,
        String label,
        String[] arguments
    ) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage(messages.chat("commands.only-player"));
            return true;
        }
        if (arguments.length == 0 || !arguments[0].equalsIgnoreCase("exchange")) {
            player.sendMessage(messages.chat("menus.exchange.usage"));
            return true;
        }
        handleSubcommand(player, java.util.Arrays.copyOfRange(arguments, 1, arguments.length));
        return true;
    }

    void handleSubcommand(Player player, String[] args) {
        if (args.length == 0) {
            open(player);
            return;
        }
        if (args.length == 1) {
            ExchangeSourceConfig target = findSource(args[0]);
            if (target != null) {
                open(player, target.sourceId());
            } else {
                executeCommand(player, defaultSourceId, args[0]);
            }
            return;
        }
        if (args.length == 2) {
            ExchangeSourceConfig target = findSource(args[0]);
            if (target == null) {
                player.sendMessage(messages.chat("menus.exchange.usage"));
                return;
            }
            executeCommand(player, target.sourceId(), args[1]);
            return;
        }
        player.sendMessage(messages.chat("menus.exchange.usage"));
    }

    @Override
    public List<String> onTabComplete(
        CommandSender sender,
        Command command,
        String alias,
        String[] arguments
    ) {
        if (arguments.length == 1) {
            return List.of("exchange");
        }
        if (arguments.length >= 2 && arguments[0].equalsIgnoreCase("exchange")) {
            return completeArgs(java.util.Arrays.copyOfRange(arguments, 1, arguments.length));
        }
        return List.of();
    }

    List<String> completeArgs(String[] args) {
        if (args.length == 1) {
            String prefix = args[0].toLowerCase(Locale.ROOT);
            var options = new ArrayList<String>();
            for (ExchangeSourceConfig source : sources) {
                if (!options.contains(source.serverId())) options.add(source.serverId());
            }
            options.addAll(AMOUNT_PRESETS);
            return options.stream()
                .filter(v -> v.toLowerCase(Locale.ROOT).startsWith(prefix))
                .toList();
        }
        if (args.length == 2 && findSource(args[0]) != null) {
            String prefix = args[1].toLowerCase(Locale.ROOT);
            return AMOUNT_PRESETS.stream()
                .filter(v -> v.startsWith(prefix))
                .toList();
        }
        return List.of();
    }

    @EventHandler
    public void onInventoryClick(InventoryClickEvent event) {
        if (!(event.getInventory().getHolder(false) instanceof ExchangeHolder holder)) {
            return;
        }
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player)
            || event.getClickedInventory() == null
            || event.getClickedInventory() != event.getView().getTopInventory()) {
            return;
        }
        if (!event.isLeftClick() || holder.used) return;
        int slot = event.getRawSlot();
        String route = holder.routes.get(slot);
        if (route != null) {
            next(player, holder, () -> player.performCommand("cct " + route));
            return;
        }
        if (holder.confirmAmount > 0) {
            if (slot == 23 || slot == 49) next(player, holder, () -> open(player, holder.source.sourceId()));
            if (slot == 21) next(player, holder, () -> execute(player, holder.source.sourceId(), holder.confirmAmount, ExchangeOrigin.MENU));
            return;
        }
        String switchedSource = holder.sourceSlots.get(slot);
        if (switchedSource != null) {
            next(player, holder, () -> open(player, switchedSource));
            return;
        }
        String closedServer = holder.closedSlots.get(slot);
        if (closedServer != null) {
            player.sendMessage(CommunityMenus.text("&c&l该子服暂未开放点券兑换！"));
            return;
        }
        switch (holder.layout.actionAt(slot)) {
            case "CLOSE" -> next(player, holder, player::closeInventory);
            case "BACK" -> next(player, holder, () -> player.performCommand("cct"));
            case "STORE" -> next(player, holder, () -> player.performCommand("cct store"));
            case "PROFILE" -> next(player, holder, () -> open(player, holder.source.sourceId()));
            case "EXCHANGE" -> {
                if (holder.quote == null) {
                    player.sendMessage(messages.notice("menus.exchange.data-loading"));
                    return;
                }
                int amount = choice(holder.layout.valueAt(slot), holder.quote);
                if (amount <= 0 || amount > holder.quote.maximumExchangeablePoints()) {
                    player.sendMessage(messages.notice(unavailableReasonPath(holder.quote, Math.max(1, amount))));
                    return;
                }
                next(player, holder, () -> confirm(player, holder, amount));
            }
            default -> { }
        }
    }

    private void next(Player player, ExchangeHolder holder, Runnable action) {
        holder.used = true;
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            if (player.isOnline() && player.getOpenInventory().getTopInventory() == holder.inventory) action.run();
        });
    }

    static int choice(String value, ExchangeQuote quote) {
        if ("max".equalsIgnoreCase(value)) return quote == null ? 0 : quote.maximumExchangeablePoints();
        try { return Math.max(0, Integer.parseInt(value)); }
        catch (NumberFormatException ignored) { return 0; }
    }

    @EventHandler
    public void onInventoryDrag(InventoryDragEvent event) {
        if (event.getInventory().getHolder(false) instanceof ExchangeHolder) {
            event.setCancelled(true);
        }
    }

    void open(Player player) {
        open(player, defaultSourceId);
    }

    void open(Player player, String requestedSourceId) {
        ExchangeSourceConfig source = requestedSourceId == null ? null : findSource(requestedSourceId);
        if (source == null) {
            source = defaultSourceId == null ? null : findSource(defaultSourceId);
        }
        if (source == null) {
            player.sendMessage(messages.notice("menus.exchange.unavailable-server"));
            return;
        }
        ExchangeService service = serviceFor(player, source);
        if (service == null) {
            return;
        }
        UUID playerUuid = player.getUniqueId();
        String activeSourceId = source.sourceId();
        PaperMenus.MenuDefinition layout = menus.get("exchange");
        ExchangeHolder holder = new ExchangeHolder(source, null, layout);
        holder.inventory = plugin.getServer().createInventory(
            holder, layout.size(), messages.component(layout.titleKey()).decoration(TextDecoration.ITALIC, false)
        );
        renderInventory(player, holder);
        player.openInventory(holder.inventory);
        String loadKey = playerUuid + ":" + activeSourceId;
        CompletableFuture<ExchangeQuote> load = loading.computeIfAbsent(
            loadKey,
            ignored -> service.quote(playerUuid, activeSourceId).toCompletableFuture()
        );
        load.whenComplete((quote, throwable) -> platformTasks
            .callMain(() -> {
                loading.remove(loadKey, load);
                if (!plugin.isEnabled() || !player.isOnline()) {
                    return null;
                }
                if (throwable != null) {
                    logger.warn("Unable to prepare exchange menu for source " + activeSourceId, throwable);
                    if (player.getOpenInventory().getTopInventory() == holder.inventory) {
                        player.sendMessage(messages.notice("menus.exchange.load-failed"));
                    }
                    return null;
                }
                holder.quote = quote;
                if (player.getOpenInventory().getTopInventory() == holder.inventory) {
                    renderInventory(player, holder);
                }
                return null;
            }));
    }

    private void renderInventory(Player player, ExchangeHolder holder) {
        Inventory inv = holder.inventory;
        holder.layout.fill(inv);
        holder.routes.clear();
        holder.sourceSlots.clear();
        holder.closedSlots.clear();
        SocialNav.draw(inv, player, 0, holder.routes::put);
        ExchangeQuote q = holder.quote;
        String currentServer = serverDisplayName(holder.source.serverId());
        for (var def : holder.layout.items().values()) {
            var icon = def.material(Material.PAPER);
            ItemStack button = switch (def.action()) {
                case "BACK" -> SocialNav.item(icon, "返回个人档案");
                case "CLOSE" -> SocialNav.item(icon, "&c关闭");
                case "STORE" -> SocialNav.item(icon, "&6点券商店", "使用点券选购商品", "", "&e点击打开！");
                case "PROFILE" -> summary(player, holder.source, q);
                case "RATE" -> q == null ? loadingButton(icon) : SocialNav.item(icon, "兑换比例",
                    "当前子服： &a" + currentServer,
                    "&e" + money(q.currencyUnitsPerPoint()) + " " + q.currencyDisplayName() + " &7= &61 点券",
                    "", "兑换获得普通点券", "本次最多可兑换： &a" + format(q.maximumExchangeablePoints()) + " 点券");
                case "WEEKLY" -> q == null ? loadingButton(icon) : weekly(q, icon);
                case "EXCHANGE" -> q == null ? loadingButton(icon) : exchangeButton(q, def);
                default -> null;
            };
            if (button != null) inv.setItem(def.slot(), button);
        }
        renderSourceSwitcher(inv, holder);
    }

    private void renderSourceSwitcher(Inventory inv, ExchangeHolder holder) {
        for (SwitcherEntry entry : SWITCHER_ENTRIES) {
            ExchangeSourceConfig source = findSource(entry.serverId());
            if (source == null) {
                ItemStack closed = SocialNav.item(
                    entry.icon(),
                    "&7" + entry.displayName(),
                    "状态： &c&l未开放",
                    "&7该子服暂未开放点券兑换"
                );
                inv.setItem(entry.slot(), closed);
                holder.closedSlots.put(entry.slot(), entry.displayName());
                continue;
            }
            boolean active = source.sourceId().equalsIgnoreCase(holder.source.sourceId());
            String title = active
                ? "&a&l" + entry.displayName() + " · " + source.currencyDisplayName() + " &7(当前)"
                : "&e" + entry.displayName() + " · " + source.currencyDisplayName();
            ItemStack item = SocialNav.item(
                entry.icon(),
                title,
                "状态： &a&l开放",
                "兑换比例： &e" + money(source.currencyUnitsPerPoint()) + " " + source.currencyDisplayName() + " &7= &61 点券",
                "",
                active ? "&a当前正在查看此服兑换" : "&e点击切换至" + entry.displayName() + "兑换！"
            );
            if (active) {
                item.editMeta(meta -> {
                    meta.addEnchant(Enchantment.UNBREAKING, 1, true);
                    meta.addItemFlags(ItemFlag.HIDE_ENCHANTS);
                });
            }
            inv.setItem(entry.slot(), item);
            holder.sourceSlots.put(entry.slot(), source.sourceId());
        }
    }

    private ItemStack summary(Player player, ExchangeSourceConfig source, ExchangeQuote q) {
        var head = q == null ? loadingButton(Material.PLAYER_HEAD) :
            SocialNav.item(Material.PLAYER_HEAD, "我的钱包",
                "当前子服： &a" + serverDisplayName(source.serverId()),
                q.currencyDisplayName() + "： &e" + money(q.currencyBalance()),
                "点券： &6" + format(q.pointsBalance()),
                "限时点券： &b" + CommunityMenus.temporary.getOrDefault(player.getUniqueId(), "…"),
                "", "&e点击刷新余额与额度！");
        SocialNav.head(head, player.getUniqueId(), player.getName());
        return head;
    }

    static String quotaBar(ExchangeQuote q) {
        int max = q.weeklyLimitPoints();
        int filled = max <= 0 ? 0 : Math.clamp(16L * q.weeklyUsedPoints() / max, 0, 16);
        return "&8[&a" + "■".repeat(filled) + "&7" + "■".repeat(16 - filled) + "&8]";
    }

    private ItemStack weekly(ExchangeQuote q, Material icon) {
        var lines = new ArrayList<String>();
        lines.add("已兑换： &a" + format(q.weeklyUsedPoints()) + " &7/ &f" + format(q.weeklyLimitPoints()));
        lines.add(quotaBar(q));
        if (q.weeklyReservedPoints() > 0) lines.add("处理中： &e" + format(q.weeklyReservedPoints()));
        lines.add("剩余额度： &b" + format(q.weeklyRemainingPoints()) + " 点券");
        lines.add("所有子服共享本周兑换上限");
        lines.add("");
        lines.add("下次重置： &f" + RESET_TIME.format(q.resetsAt().atZone(timezone)));
        return SocialNav.item(icon, "本周兑换额度", lines.toArray(String[]::new));
    }

    private ItemStack loadingButton(Material icon) {
        return SocialNav.item(icon, messages.raw("menus.exchange.data-loading"));
    }

    private ItemStack exchangeButton(ExchangeQuote q, PaperMenus.MenuItemDefinition def) {
        int points = choice(def.value(), q);
        boolean max = "max".equalsIgnoreCase(def.value());
        boolean available = points > 0 && points <= q.maximumExchangeablePoints();
        String title = max ? "全部兑换" : "兑换 " + format(points) + " 点券";
        if (!available) {
            return SocialNav.item(Material.GRAY_DYE, "&7" + title,
                max ? "当前可兑换： &c0 点券" : "需要： &e" + money(q.costFor(points)) + " " + q.currencyDisplayName(),
                "", messages.raw(unavailableReasonPath(q, Math.max(1, points))));
        }
        return SocialNav.item(def.material(Material.EMERALD), max ? "&6" + title : "&a" + title,
            preview(q, points, "&e点击查看并确认！"));
    }

    static String[] preview(ExchangeQuote q, int amount, String hint) {
        BigDecimal cost = q.costFor(amount);
        return new String[]{
            "消耗： &e" + money(cost) + " " + q.currencyDisplayName(),
            "获得： &6" + format(amount) + " 普通点券", "",
            "兑换后" + q.currencyDisplayName() + "： &e" + money(q.currencyBalance().subtract(cost)),
            "兑换后点券： &6" + INTEGER.format((long) q.pointsBalance() + amount),
            "本周剩余： &b" + format(q.weeklyRemainingPoints() - amount) + " 点券", "", hint
        };
    }

    private void confirm(Player player, ExchangeHolder previous, int amount) {
        var holder = new ExchangeHolder(previous.source, previous.quote, previous.layout);
        holder.confirmAmount = amount;
        holder.inventory = plugin.getServer().createInventory(holder, 54,
            messages.component("menus.exchange.confirm-title").decoration(TextDecoration.ITALIC, false));
        var inv = holder.inventory;
        SocialNav.draw(inv, player, 0, holder.routes::put);
        inv.setItem(21, SocialNav.item(Material.LIME_CONCRETE, "确认兑换",
            preview(holder.quote, amount, "&e点击确认兑换！")));
        inv.setItem(22, SocialNav.item(Material.GOLD_INGOT, "&6兑换 " + format(amount) + " 点券",
            "兑换来源： &a" + serverDisplayName(holder.source.serverId()),
            "消耗： &e" + money(holder.quote.costFor(amount)) + " " + holder.quote.currencyDisplayName()));
        inv.setItem(23, SocialNav.item(Material.RED_CONCRETE, "&c取消兑换", "返回选择兑换数量"));
        inv.setItem(49, SocialNav.item(Material.ARROW, "返回点券兑换"));
        player.openInventory(inv);
    }

    void executeCommand(Player player, String rawAmount) {
        executeCommand(player, defaultSourceId, rawAmount);
    }

    void executeCommand(Player player, String requestedSourceId, String rawAmount) {
        ExchangeSourceConfig source = requestedSourceId == null ? null : findSource(requestedSourceId);
        if (source == null) {
            player.sendMessage(messages.notice("menus.exchange.unavailable-server"));
            return;
        }
        ExchangeService service = serviceFor(player, source);
        if (service == null) {
            return;
        }
        String activeSourceId = source.sourceId();
        service.quote(player.getUniqueId(), activeSourceId).whenComplete((quote, throwable) -> platformTasks
            .callMain(() -> {
                if (!plugin.isEnabled() || !player.isOnline()) {
                    return null;
                }
                if (throwable != null) {
                    player.sendMessage(messages.notice("menus.exchange.unavailable"));
                    return null;
                }
                int amount;
                if (rawAmount.equalsIgnoreCase("max")) {
                    amount = quote.maximumExchangeablePoints();
                } else {
                    try {
                        amount = Integer.parseInt(rawAmount);
                    } catch (NumberFormatException exception) {
                        amount = 0;
                    }
                }
                if (amount < 1 && !rawAmount.equalsIgnoreCase("max")) {
                    player.sendMessage(messages.notice("menus.exchange.invalid-amount"));
                    return null;
                }
                if (amount < 1 || amount > quote.maximumExchangeablePoints()) {
                    player.sendMessage(messages.notice(unavailableReasonPath(quote, Math.max(1, amount))));
                    return null;
                }
                execute(player, activeSourceId, amount, ExchangeOrigin.COMMAND);
                return null;
            }));
    }

    private void execute(Player player, String targetSourceId, int amount, ExchangeOrigin origin) {
        ExchangeSourceConfig source = findSource(targetSourceId);
        if (source == null) {
            player.sendMessage(messages.notice("menus.exchange.unavailable-server"));
            return;
        }
        ExchangeService service = serviceFor(player, source);
        if (service == null || !inFlight.add(player.getUniqueId())) {
            player.sendMessage(messages.notice("menus.exchange.operation-processing"));
            return;
        }
        player.sendMessage(messages.notice("menus.exchange.processing"));
        service.execute(new ExchangeRequest(
            player.getUniqueId(),
            source.sourceId(),
            amount,
            origin,
            UUID.randomUUID().toString()
        )).whenComplete((result, throwable) -> platformTasks.callMain(() -> {
            inFlight.remove(player.getUniqueId());
            if (!player.isOnline()) {
                return null;
            }
            if (throwable != null) {
                logger.warn("Player exchange request failed for source " + source.sourceId(), throwable);
                player.sendMessage(messages.notice("menus.exchange.unavailable"));
                if (player.getOpenInventory().getTopInventory().getHolder(false) instanceof ExchangeHolder) {
                    open(player, source.sourceId());
                }
                return null;
            }
            player.sendMessage(resultMessage(result));
            if (player.getOpenInventory().getTopInventory().getHolder(false) instanceof ExchangeHolder) {
                open(player, source.sourceId());
            }
            return null;
        }));
    }

    private ExchangeService serviceFor(Player player, ExchangeSourceConfig source) {
        if (source.serverId().equalsIgnoreCase(localServerId)) {
            var local = providers.find(ExchangeServiceProvider.KEY);
            if (local.isPresent()) return local.get();
        }
        var remote = providers.find(RemoteExchangeServiceProvider.KEY);
        if (remote.isPresent()) return remote.get();
        player.sendMessage(messages.notice("menus.exchange.unavailable"));
        return null;
    }

    private Component resultMessage(ExchangeResult result) {
        if (result.status() == ExchangeStatus.COMPLETED) {
            return messages.chat("menus.exchange.completed", Map.of("points", result.requestedPoints()));
        }
        if (result.status() == ExchangeStatus.REVIEW_REQUIRED
            || result.status() == ExchangeStatus.COMPENSATION_PENDING) {
            return messages.notice("menus.exchange.review-required");
        }
        return messages.notice(switch (result.errorCode() == null ? "" : result.errorCode()) {
            case "INSUFFICIENT_CURRENCY" -> "menus.exchange.insufficient-currency";
            case "WEEKLY_LIMIT_EXCEEDED" -> "menus.exchange.insufficient-limit";
            case "OPERATION_IN_PROGRESS" -> "menus.exchange.operation-processing";
            default -> "menus.exchange.incomplete";
        });
    }

    private static String unavailableReasonPath(ExchangeQuote quote, int points) {
        if (points > quote.weeklyRemainingPoints()) {
            return "menus.exchange.insufficient-limit";
        }
        return "menus.exchange.insufficient-currency";
    }

    private static String money(BigDecimal value) {
        return value.setScale(2, RoundingMode.DOWN).stripTrailingZeros().toPlainString();
    }

    private static String format(int value) {
        return INTEGER.format(value);
    }

    private static final class ExchangeHolder implements InventoryHolder {
        private final ExchangeSourceConfig source;
        private ExchangeQuote quote;
        private final PaperMenus.MenuDefinition layout;
        private Inventory inventory;
        private final Map<Integer, String> routes = new HashMap<>();
        private final Map<Integer, String> sourceSlots = new HashMap<>();
        private final Map<Integer, String> closedSlots = new HashMap<>();
        private int confirmAmount;
        private boolean used;

        private ExchangeHolder(ExchangeSourceConfig source, ExchangeQuote quote, PaperMenus.MenuDefinition layout) {
            this.source = source;
            this.quote = quote;
            this.layout = layout;
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }
}
