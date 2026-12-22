package cn.cctstudio.cctsystem.platform.paper;

import cn.cctstudio.cctsystem.core.concurrent.PlatformTaskExecutor;
import cn.cctstudio.cctsystem.core.logging.CctLogger;
import cn.cctstudio.cctsystem.core.provider.ProviderRegistry;
import cn.cctstudio.cctsystem.storage.mysql.DatabaseAccess;
import cn.cctstudio.cctsystem.storage.mysql.DatabaseProvider;
import java.nio.ByteBuffer;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.luckperms.api.LuckPerms;
import net.luckperms.api.model.user.User;
import net.luckperms.api.node.Node;
import net.luckperms.api.node.NodeType;
import net.luckperms.api.node.types.PrefixNode;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;

/** Stores display-only titles without changing a player's LuckPerms inheritance or permissions. */
final class PaperTitleService implements Listener, AutoCloseable {
    static final int MANAGED_PREFIX_PRIORITY = 10_000;
    private static final int MENU_SIZE = 54;
    private static final int HUB_PREVIEW_SLOT = 22;
    private static final int HUB_PREFIX_SLOT = 29;
    private static final int HUB_SUFFIX_SLOT = 33;
    private static final int HUB_BACK_SLOT = 48;
    private static final int HUB_CLOSE_SLOT = 49;
    private static final int HUB_STORE_SLOT = 50;
    private static final int LIB_PREV_SLOT = 9;
    private static final int LIB_NEXT_SLOT = 17;
    private static final int LIB_BACK_SLOT = 46;
    private static final int LIB_SWITCH_SLOT = 48;
    private static final int LIB_PREVIEW_SLOT = 49;
    private static final int LIB_STORE_SLOT = 50;
    private static final int LIB_CLOSE_SLOT = 52;
    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.legacyAmpersand();
    private static final Map<String, Integer> WEIGHTS = weights();
    private static final List<String> BUILT_INS = List.of(
        "owner", "admin", "mod", "helper", "mvpp", "mvp", "vipp", "vip", "default"
    );

    private final JavaPlugin plugin;
    private final ProviderRegistry providers;
    private final PlatformTaskExecutor platformTasks;
    private final Executor blockingExecutor;
    private final CctLogger logger;
    private final PaperMessages messages;
    private final PaperLuckPermsTitles titles;
    private final LuckPerms luckPerms;
    private final PaperTabIntegration tab;
    private PaperNicknameService nicknames;
    private final Map<UUID, TitleState> states = new ConcurrentHashMap<>();
    private final Set<UUID> saving = ConcurrentHashMap.newKeySet();
    private volatile int expiryTask = -1;

    PaperTitleService(
        JavaPlugin plugin,
        ProviderRegistry providers,
        PlatformTaskExecutor platformTasks,
        Executor blockingExecutor,
        CctLogger logger,
        PaperMessages messages,
        PaperLuckPermsTitles titles,
        LuckPerms luckPerms
    ) {
        this.plugin = plugin;
        this.providers = providers;
        this.platformTasks = platformTasks;
        this.blockingExecutor = blockingExecutor;
        this.logger = logger;
        this.messages = messages;
        this.titles = titles;
        this.luckPerms = luckPerms;
        this.tab = new PaperTabIntegration(plugin, logger);
    }

    void start() {
        for (Player player : plugin.getServer().getOnlinePlayers()) load(player, 10L);
        expiryTask = plugin.getServer().getScheduler().scheduleSyncRepeatingTask(
            plugin,
            () -> plugin.getServer().getOnlinePlayers().forEach(player -> load(player, 0L)),
            1200L,
            1200L
        );
    }

    void setNicknameService(PaperNicknameService nicknames) {
        this.nicknames = nicknames;
    }

    private volatile Map<String,String> storeRanks=Map.of();
    void setStoreRanks(CommunityMenus menu){
        Map<String,String> rules=new java.util.HashMap<>();
        for(String section:menu.keys("sections")){
            String path="sections."+section+".products.";
            for(String id:menu.keys(path))rules.put(section+"."+id,menu.requiredRank(path+id+"."));
        }
        storeRanks=Map.copyOf(rules);
    }
    boolean command(Player player, String[] arguments) {
        if (arguments.length == 0) {
            open(player);
            return true;
        }
        AffixType type = AffixType.from(arguments[0]);
        if (type == null) {
            player.sendMessage(messages.component("titles.not-available"));
            return true;
        }
        if (arguments.length == 1) {
            openLibrary(player, type, 0);
            return true;
        }
        String wanted = normalizeKey(arguments[1]);
        TitleState state = states.get(player.getUniqueId());
        if (state == null) {
            player.sendMessage(messages.component("titles.loading"));
            load(player, 0L);
            return true;
        }
        Optional<TitleChoice> choice = choices(player, state, type).stream()
            .filter(candidate -> candidate.key().equalsIgnoreCase(wanted)
                || plain(candidate.displayName()).equalsIgnoreCase(plain(arguments[1])))
            .findFirst();
        if (choice.isEmpty()) {
            player.sendMessage(messages.component(type == AffixType.PREFIX ? "commands.no-permission" : "titles.not-available"));
            return true;
        }
        select(player, choice.orElseThrow(), null);
        return true;
    }

    List<String> completions(Player player) {
        TitleState state = states.get(player.getUniqueId());
        if (state == null) return List.of();
        return List.of("prefix", "suffix");
    }

    List<String> completions(Player player, String typeName) {
        TitleState state = states.get(player.getUniqueId());
        AffixType type = AffixType.from(typeName);
        if (state == null || type == null) return List.of();
        return choices(player, state, type).stream().map(TitleChoice::key).toList();
    }

    void open(Player player) {
        TitleState state = states.get(player.getUniqueId());
        if (state == null) {
            player.sendMessage(messages.component("titles.loading"));
            load(player, 0L);
            return;
        }
        AffixHubHolder holder = new AffixHubHolder();
        holder.inventory = plugin.getServer().createInventory(
            holder, MENU_SIZE, messages.component("titles.hub-title").decoration(TextDecoration.ITALIC, false)
        );
        SocialNav.draw(holder.inventory, player, 0, holder.routes::put);

        long personalPrefixes = activePersonalCount(state, AffixType.PREFIX);
        long personalSuffixes = activePersonalCount(state, AffixType.SUFFIX);
        boolean prefixOpenable = canOpenPrefix(player, state);
        List<TitleChoice> prefixChoices = choices(player, state, AffixType.PREFIX);
        List<TitleChoice> suffixChoices = choices(player, state, AffixType.SUFFIX);

        holder.inventory.setItem(HUB_PREVIEW_SLOT, previewHead(player, personalPrefixes, personalSuffixes));

        List<Component> prefixLore = new ArrayList<>(messages.components("titles.prefix-library-lore"));
        prefixLore.add(Component.empty());
        prefixLore.add(CommunityMenus.text("&7当前前缀： " + TitleMenuSupport.displayOrFallback(titles.prefixLegacy(player), "&7无前缀")));
        if (prefixOpenable) {
            prefixLore.add(CommunityMenus.text("&7可选数量： &f" + prefixChoices.size() + " 个"));
            prefixLore.add(Component.empty());
            prefixLore.add(CommunityMenus.text("&e点击进入前缀库！"));
        } else {
            prefixLore.add(CommunityMenus.text("&7专属前缀： &f0 个"));
            prefixLore.add(CommunityMenus.text("&7可前往点券商店选购专属前缀"));
            prefixLore.add(Component.empty());
            prefixLore.add(CommunityMenus.text("&c暂未拥有可佩戴的前缀"));
        }
        holder.inventory.setItem(HUB_PREFIX_SLOT, simpleItem(
            Material.NAME_TAG, messages.component("titles.prefix-library"), prefixLore
        ));

        List<Component> suffixLore = new ArrayList<>(messages.components("titles.suffix-library-lore"));
        suffixLore.add(Component.empty());
        suffixLore.add(CommunityMenus.text("&7当前后缀： " + TitleMenuSupport.displayOrFallback(titles.suffixLegacy(player), "&7无后缀")));
        suffixLore.add(CommunityMenus.text("&7可选数量： &f" + suffixChoices.size() + " 个"));
        suffixLore.add(Component.empty());
        suffixLore.add(CommunityMenus.text("&e点击进入后缀库！"));
        holder.inventory.setItem(HUB_SUFFIX_SLOT, simpleItem(
            Material.NAME_TAG, messages.component("titles.suffix-library"), suffixLore
        ));

        holder.inventory.setItem(HUB_BACK_SLOT, SocialNav.item(Material.ARROW, "返回个人档案", "返回个人档案界面", "", "&e点击返回！"));
        holder.inventory.setItem(HUB_CLOSE_SLOT, SocialNav.item(Material.BARRIER, "&c关闭", "关闭当前菜单"));
        holder.inventory.setItem(HUB_STORE_SLOT, SocialNav.item(Material.CHEST, "&6点券商店", "选购更多专属前缀与后缀", "", "&e点击打开！"));
        player.openInventory(holder.inventory);
    }

    private void openLibrary(Player player, AffixType type, int requestedPage) {
        TitleState state = states.get(player.getUniqueId());
        if (state == null) {
            player.sendMessage(messages.component("titles.loading"));
            return;
        }
        if (type == AffixType.PREFIX && !canOpenPrefix(player, state)) {
            player.sendMessage(CommunityMenus.text("&c你暂未拥有可佩戴的前缀，可前往点券商店选购专属前缀。"));
            return;
        }
        List<TitleChoice> choices = choices(player, state, type);
        int totalPages = TitleMenuSupport.totalPages(choices.size());
        int page = TitleMenuSupport.clampPage(requestedPage, totalPages);
        String activeKey = TitleMenuSupport.effectiveSelectionKey(
            type == AffixType.SUFFIX,
            state.selection(type),
            isStaff(player),
            normalizeGroup(titles.primaryGroup(player)),
            choices,
            TitleChoice::key,
            choice -> isLocked(player, state, type, choice)
        );
        TitleHolder holder = new TitleHolder(choices, activeKey, type, page, page + 1 < totalPages);
        holder.inventory = plugin.getServer().createInventory(
            holder, MENU_SIZE, messages.component(type == AffixType.PREFIX
                ? "titles.prefix-menu-title" : "titles.suffix-menu-title").decoration(TextDecoration.ITALIC, false)
        );
        SocialNav.draw(holder.inventory, player, 0, holder.routes::put);
        if (page > 0) {
            holder.inventory.setItem(LIB_PREV_SLOT, SocialNav.item(
                Material.ARROW, "上一页", "第 " + page + " / " + totalPages + " 页"
            ));
        }
        if (page + 1 < totalPages) {
            holder.inventory.setItem(LIB_NEXT_SLOT, SocialNav.item(
                Material.ARROW, "下一页", "第 " + (page + 2) + " / " + totalPages + " 页"
            ));
        }

        int start = page * TitleMenuSupport.LIBRARY_PAGE_SIZE;
        int end = Math.min(choices.size(), start + TitleMenuSupport.LIBRARY_PAGE_SIZE);
        for (int index = start; index < end; index++) {
            TitleChoice choice = choices.get(index);
            int slot = 18 + (index - start);
            boolean locked = isLocked(player, state, type, choice);
            boolean selected = !locked && choice.key().equals(activeKey);
            ItemStack item = new ItemStack(choiceIcon(choice));
            ItemMeta meta = item.getItemMeta();
            String itemName = plain(choice.value()).isBlank()
                ? choice.displayName() : choice.value();
            meta.displayName(LEGACY.deserialize(itemName).decoration(TextDecoration.ITALIC, false));
            List<Component> lore = new ArrayList<>();
            String previewPrefix = type == AffixType.PREFIX
                ? ("builtin:auto".equals(choice.key()) ? titles.prefixLegacy(titles.primaryGroup(player)) : choice.value())
                : titles.prefixLegacy(player);
            String previewSuffix = type == AffixType.SUFFIX ? choice.value() : titles.suffixLegacy(player);
            lore.add(messages.component("titles.preview", Map.of(
                "identity", identity(previewPrefix, player.getName(), previewSuffix)
            )));
            if (choice.personal()) {
                lore.add(messages.component("titles.personal"));
                lore.add(messages.component("titles.expiry", Map.of(
                    "expiry", TitleMenuSupport.formatExpiry(choice.expiresAt(), messages.raw("titles.permanent"))
                )));
                state.personal(type).stream()
                    .filter(t -> choice.key().equals("personal:" + t.id()))
                    .filter(t -> !RankGate.allows("default", t.requiredRank()))
                    .findFirst()
                    .ifPresent(t -> lore.add(CommunityMenus.text("&7需要 " + RankGate.label(t.requiredRank()) + " &7！")));
            }
            lore.add(Component.empty());
            lore.add(locked
                ? CommunityMenus.text("&c当前会员等级无法佩戴")
                : messages.component(selected ? "titles.selected" : "titles.click-select"));
            meta.lore(lore.stream().map(line -> line.decoration(TextDecoration.ITALIC, false)).toList());
            meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES, ItemFlag.HIDE_ADDITIONAL_TOOLTIP);
            if (selected) {
                meta.setEnchantmentGlintOverride(true);
            }
            item.setItemMeta(meta);
            holder.inventory.setItem(slot, item);
            holder.bySlot.put(slot, choice);
        }

        holder.inventory.setItem(LIB_BACK_SLOT, simpleItem(
            Material.ARROW,
            messages.component("titles.back"),
            List.of(CommunityMenus.text("&7返回称号库总览"), Component.empty(), CommunityMenus.text("&e点击返回！"))
        ));
        if (type == AffixType.PREFIX) {
            holder.inventory.setItem(LIB_SWITCH_SLOT, SocialNav.item(
                Material.BOOK, "&b切换到后缀库", "查看与切换后缀称号", "", "&e点击切换！"
            ));
        } else if (canOpenPrefix(player, state)) {
            holder.inventory.setItem(LIB_SWITCH_SLOT, SocialNav.item(
                Material.BOOK, "&d切换到前缀库", "查看与切换前缀称号", "", "&e点击切换！"
            ));
        } else {
            holder.inventory.setItem(LIB_SWITCH_SLOT, SocialNav.item(
                Material.BOOK, "&7切换到前缀库", "暂未拥有可佩戴的前缀", "可前往点券商店选购专属前缀"
            ));
        }
        holder.inventory.setItem(LIB_PREVIEW_SLOT, previewHead(
            player, activePersonalCount(state, AffixType.PREFIX), activePersonalCount(state, AffixType.SUFFIX)
        ));
        holder.inventory.setItem(LIB_STORE_SLOT, SocialNav.item(
            Material.CHEST, "&6点券商店", "选购更多专属前缀与后缀", "", "&e点击打开！"
        ));
        holder.inventory.setItem(LIB_CLOSE_SLOT, SocialNav.item(
            Material.BARRIER, "&c关闭", "关闭当前菜单"
        ));
        player.openInventory(holder.inventory);
    }

    private ItemStack previewHead(Player player, long personalPrefixes, long personalSuffixes) {
        String prefix = titles.prefixLegacy(player);
        String suffix = titles.suffixLegacy(player);
        ItemStack head = SocialNav.item(
            Material.PLAYER_HEAD,
            "&a当前佩戴效果",
            "完整显示： &f" + identity(prefix, player.getName(), suffix),
            "当前前缀： " + TitleMenuSupport.displayOrFallback(prefix, "&7无前缀"),
            "当前后缀： " + TitleMenuSupport.displayOrFallback(suffix, "&7无后缀"),
            "",
            "专属前缀： &d" + personalPrefixes + " 个",
            "专属后缀： &b" + personalSuffixes + " 个"
        );
        SocialNav.head(head, player.getUniqueId(), player.getName());
        return head;
    }

    private boolean canOpenPrefix(Player player, TitleState state) {
        return isStaff(player) || activePersonalCount(state, AffixType.PREFIX) > 0;
    }

    private static long activePersonalCount(TitleState state, AffixType type) {
        return state.personal(type).stream().filter(t -> !t.expired()).count();
    }

    private boolean isLocked(Player player, TitleState state, AffixType type, TitleChoice choice) {
        if (!choice.personal()) return false;
        return state.personal(type).stream()
            .filter(t -> choice.key().equals("personal:" + t.id()))
            .anyMatch(t -> !RankGate.allows(titles.memberRank(player.getUniqueId()), t.requiredRank()));
    }

    private static Material choiceIcon(TitleChoice choice) {
        if (choice.personal()) return Material.NAME_TAG;
        if ("builtin:auto".equals(choice.key())) return Material.COMPASS;
        return material(choice.key());
    }

    CompletableFuture<UUID> grant(
        UUID playerUuid,
        String playerName,
        AffixType type,
        String display,
        int durationDays,
        String actor
    ) {
        if (display == null || display.strip().isBlank() || display.length() > 200) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("invalid title"));
        }
        String normalized = display.replace('§', '&').stripTrailing();
        Instant expiry = durationDays == -1 ? null : Instant.now().plus(Duration.ofDays(durationDays));
        if (durationDays == 0 || durationDays < -1) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("invalid duration"));
        }
        return user(playerUuid).thenCompose(user -> CompletableFuture.supplyAsync(() -> {
            UUID id = UUID.randomUUID();
            insertTitle(id, playerUuid, type, normalized, weight(user.getPrimaryGroup()), expiry, actor);
            return id;
        }, blockingExecutor)).whenComplete((ignored, failure) -> {
            if (failure == null) onlineReload(playerUuid);
        });
    }

    CompletableFuture<Boolean> remove(UUID playerUuid, AffixType type, String query) {
        return CompletableFuture.supplyAsync(() -> removeTitle(playerUuid, type, query), blockingExecutor)
            .whenComplete((ignored, failure) -> {
                if (failure == null) onlineReload(playerUuid);
            });
    }

    List<PersonalTitle> cachedTitles(UUID playerUuid) {
        TitleState state = states.get(playerUuid);
        return state == null ? List.of() : state.personalTitles();
    }

    CompletableFuture<List<PersonalTitle>> list(UUID playerUuid, AffixType type) {
        return CompletableFuture.supplyAsync(
            () -> loadState(playerUuid).personalTitles().stream()
                .filter(title -> title.type() == type).toList(), blockingExecutor
        );
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        load(event.getPlayer(), 10L);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        states.remove(id);
        saving.remove(id);
    }

    @EventHandler
    public void onClick(InventoryClickEvent event) {
        InventoryHolder inventoryHolder = event.getInventory().getHolder(false);
        if (!(inventoryHolder instanceof TitleHolder || inventoryHolder instanceof AffixHubHolder)) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player)
            || event.getClickedInventory() != event.getView().getTopInventory()) return;
        int slot = event.getRawSlot();
        if (inventoryHolder instanceof AffixHubHolder hub) {
            String route = hub.routes.get(slot);
            if (route != null) {
                player.performCommand("cct " + route);
                return;
            }
            if (slot == HUB_PREFIX_SLOT) openLibrary(player, AffixType.PREFIX, 0);
            else if (slot == HUB_SUFFIX_SLOT) openLibrary(player, AffixType.SUFFIX, 0);
            else if (slot == HUB_BACK_SLOT) player.performCommand("cct me");
            else if (slot == HUB_CLOSE_SLOT) player.closeInventory();
            else if (slot == HUB_STORE_SLOT) player.performCommand("cct store");
            return;
        }
        TitleHolder holder = (TitleHolder) inventoryHolder;
        String route = holder.routes.get(slot);
        if (route != null) {
            player.performCommand("cct " + route);
            return;
        }
        if (slot == LIB_PREV_SLOT && holder.page > 0) {
            openLibrary(player, holder.type, holder.page - 1);
            return;
        }
        if (slot == LIB_NEXT_SLOT && holder.hasNextPage) {
            openLibrary(player, holder.type, holder.page + 1);
            return;
        }
        if (slot == LIB_BACK_SLOT) {
            open(player);
            return;
        }
        if (slot == LIB_SWITCH_SLOT) {
            AffixType other = holder.type == AffixType.PREFIX ? AffixType.SUFFIX : AffixType.PREFIX;
            openLibrary(player, other, 0);
            return;
        }
        if (slot == LIB_STORE_SLOT) {
            player.performCommand("cct store");
            return;
        }
        if (slot == LIB_CLOSE_SLOT) {
            player.closeInventory();
            return;
        }
        TitleChoice choice = holder.bySlot.get(slot);
        if (choice != null) {
            if (choice.key().equals(holder.selected)) return;
            select(player, choice, holder);
        }
    }

    @EventHandler
    public void onDrag(InventoryDragEvent event) {
        if (event.getInventory().getHolder(false) instanceof TitleHolder
            || event.getInventory().getHolder(false) instanceof AffixHubHolder) event.setCancelled(true);
    }

    private void select(Player player, TitleChoice choice, TitleHolder fromGui) {
        TitleState available = states.get(player.getUniqueId());
        if (available == null
            || choices(player, available, choice.type()).stream()
                .noneMatch(candidate -> candidate.key().equals(choice.key()))) {
            player.sendMessage(messages.component(choice.type()==AffixType.PREFIX ? "commands.no-permission" : "titles.not-available"));
            return;
        }
        if (isLocked(player, available, choice.type(), choice)) {
            player.sendMessage(choice.type()==AffixType.PREFIX ? messages.component("commands.no-permission") : CommunityMenus.text("&c当前会员等级无法佩戴此称号."));return;
        }
        UUID uuid = player.getUniqueId();
        if (!saving.add(uuid)) {
            player.sendMessage(messages.component("titles.saving"));
            return;
        }
        player.sendMessage(messages.component("titles.saving"));
        CompletableFuture.runAsync(
            () -> {
                if (choice.key().equals("builtin:auto")) deleteSelection(uuid, choice.type());
                else saveSelection(uuid, choice.type(), choice.key());
            }, blockingExecutor
        ).thenCompose(ignored -> applyLuckPerms(uuid, choice.type(),
            choice.key().equals("builtin:auto") ? null : choice.type() == AffixType.SUFFIX && choice.value().isBlank()
                ? "&r" : choice.value()))
            .whenComplete((ignored, failure) -> main(() -> {
                saving.remove(uuid);
                if (!player.isOnline()) return;
                if (failure != null) {
                    logger.warn("Unable to select title for " + uuid, unwrap(failure));
                    player.sendMessage(messages.component("titles.save-failed"));
                    return;
                }
                TitleState old = states.get(uuid);
                if (old != null) {
                    states.put(uuid, choice.key().equals("builtin:auto")
                        ? old.withoutSelection(choice.type())
                        : old.withSelection(choice.type(), choice.key()));
                }
                TitleState current = states.get(uuid);
                TitleChoice prefix = resolveCached(player, current, AffixType.PREFIX);
                refreshVisuals(player, prefix);
                player.sendMessage(messages.component("titles.changed", Map.of(
                    "identity", titles.playerIdentityLegacy(player)
                )));
                if (fromGui != null && player.getOpenInventory().getTopInventory() == fromGui.inventory) {
                    openLibrary(player, choice.type(), fromGui.page);
                }
            }));
    }

    private void load(Player player, long delay) {
        plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
            if (!player.isOnline()) return;
            CompletableFuture.supplyAsync(
                () -> loadState(player.getUniqueId()), blockingExecutor
            ).thenCompose(state -> importLegacyTitle(player.getUniqueId(), state))
                .thenCompose(state -> resolve(player.getUniqueId(), state))
                .whenComplete((loaded, failure) -> main(() -> {
                    if (!player.isOnline()) return;
                    if (failure != null) {
                        logger.warn("Unable to load titles for " + player.getUniqueId(), unwrap(failure));
                        return;
                    }
                    states.put(player.getUniqueId(), loaded.state());
                    refreshVisuals(player, loaded.prefix());
                }));
        }, delay);
    }

    private CompletableFuture<TitleState> importLegacyTitle(UUID uuid, TitleState state) {
        if (state.imported()) {
            return CompletableFuture.completedFuture(state);
        }
        return user(uuid).thenApplyAsync(user -> {
            String groupPrefix = titles.prefixLegacy(user.getPrimaryGroup()).strip();
            PrefixNode direct = user.data().toCollection().stream()
                .filter(NodeType.PREFIX::matches)
                .map(NodeType.PREFIX::cast)
                .filter(node -> node.getPriority() != MANAGED_PREFIX_PRIORITY)
                .filter(node -> !node.getMetaValue().strip().equals(groupPrefix))
                .max(Comparator.comparingInt(PrefixNode::getPriority))
                .orElse(null);
            String legacyMeta = user.data().toCollection().stream()
                .filter(NodeType.META::matches)
                .map(NodeType.META::cast)
                .filter(node -> node.getMetaKey().equalsIgnoreCase("cct-title"))
                .map(net.luckperms.api.node.types.MetaNode::getMetaValue)
                .filter(value -> !value.isBlank())
                .findFirst().orElse(null);
            String legacyPrefix = legacyMeta != null ? legacyMeta
                : direct == null ? null : direct.getMetaValue();
            TitleState imported = state;
            if (state.selection(AffixType.PREFIX) == null
                && state.personal(AffixType.PREFIX).isEmpty()
                && legacyPrefix != null && !plain(legacyPrefix).isBlank()) {
                UUID id = UUID.randomUUID();
                insertTitle(id, uuid, AffixType.PREFIX, legacyPrefix.stripTrailing(),
                    weight(user.getPrimaryGroup()), null, "legacy-import");
                String key = "personal:" + id;
                saveSelection(uuid, AffixType.PREFIX, key);
                imported = imported.withImportedTitle(new PersonalTitle(
                    id, AffixType.PREFIX, legacyPrefix.stripTrailing(),
                    weight(user.getPrimaryGroup()), null
                ), key);
            }
            net.luckperms.api.node.types.SuffixNode directSuffix = user.data().toCollection().stream()
                .filter(NodeType.SUFFIX::matches).map(NodeType.SUFFIX::cast)
                .filter(node -> node.getPriority() != MANAGED_PREFIX_PRIORITY)
                .max(Comparator.comparingInt(net.luckperms.api.node.types.SuffixNode::getPriority))
                .orElse(null);
            if (state.selection(AffixType.SUFFIX) == null
                && state.personal(AffixType.SUFFIX).isEmpty()
                && directSuffix != null && !plain(directSuffix.getMetaValue()).isBlank()) {
                UUID id = UUID.randomUUID();
                insertTitle(id, uuid, AffixType.SUFFIX, directSuffix.getMetaValue().stripTrailing(),
                    weight(user.getPrimaryGroup()), null, "legacy-import");
                String key = "personal:" + id;
                saveSelection(uuid, AffixType.SUFFIX, key);
                imported = imported.withImportedTitle(new PersonalTitle(
                    id, AffixType.SUFFIX, directSuffix.getMetaValue().stripTrailing(),
                    weight(user.getPrimaryGroup()), null
                ), key);
            }
            return imported.markImported();
        }, blockingExecutor);
    }

    private CompletableFuture<ResolvedTitle> resolve(UUID uuid, TitleState state) {
        return user(uuid).thenCompose(user -> {
            TitleChoice prefix = resolveChoice(user, state, AffixType.PREFIX);
            TitleChoice suffix = resolveChoice(user, state, AffixType.SUFFIX);
            return applyLuckPerms(uuid, AffixType.PREFIX, prefix.managed() ? prefix.value() : null)
                .thenCompose(ignored -> applyLuckPerms(
                    uuid, AffixType.SUFFIX,
                    suffix.managed() ? (suffix.value().isBlank() ? "&r" : suffix.value()) : null
                )).thenApply(ignored -> new ResolvedTitle(state, prefix, suffix));
        });
    }

    private TitleChoice resolveChoice(User user, TitleState state, AffixType type) {
        String key = state.selection(type);
        if (key != null && key.startsWith("personal:")) {
            String id = key.substring("personal:".length());
            for (PersonalTitle title : state.personal(type)) {
                if (title.id().toString().equalsIgnoreCase(id) && !title.expired() && RankGate.allows(RankGate.live(user),title.requiredRank())) {
                    return personalChoice(title);
                }
            }
            deleteSelection(user.getUniqueId(), type);
            key = null;
        }
        if (type == AffixType.PREFIX && key != null && key.startsWith("builtin:")) {
            String group = normalizeKey(key.substring("builtin:".length()));
            if (BUILT_INS.contains(group) && weight(group) <= weight(user.getPrimaryGroup())) {
                return builtInChoice(group, true);
            }
            deleteSelection(user.getUniqueId(), type);
        }
        if (type == AffixType.SUFFIX && "builtin:none".equals(key)) {
            return emptySuffix(true);
        }
        return type == AffixType.PREFIX
            ? builtInChoice(normalizeGroup(user.getPrimaryGroup()), false)
            : emptySuffix(false);
    }

    private List<TitleChoice> choices(Player player, TitleState state, AffixType type) {
        int ceiling = weight(titles.primaryGroup(player));
        List<TitleChoice> result = new ArrayList<>();
        if (type == AffixType.PREFIX) {
            if(!isStaff(player))result.add(new TitleChoice(AffixType.PREFIX,"builtin:auto","","&a使用当前身份",ceiling,false,null,false));
            for (String group : BUILT_INS) {
                if (isStaff(player)&&weight(group)<=ceiling) result.add(builtInChoice(group, true));
            }
        } else {
            result.add(emptySuffix(true));
        }
        state.personal(type).stream().filter(title -> !title.expired())
            .map(PaperTitleService::personalChoice).forEach(result::add);
        return List.copyOf(result);
    }

    private TitleChoice builtInChoice(String group, boolean managed) {
        String prefix = group.equals("default") ? "&7" : titles.prefixLegacy(group).stripTrailing();
        if (prefix.isBlank()) prefix = fallbackPrefix(group);
        return new TitleChoice(AffixType.PREFIX, "builtin:" + group, prefix, displayName(group),
            weight(group), false, null, managed);
    }

    private static TitleChoice emptySuffix(boolean managed) {
        return new TitleChoice(AffixType.SUFFIX, "builtin:none", "", "&7无后缀",
            0, false, null, managed);
    }

    private static TitleChoice personalChoice(PersonalTitle title) {
        return new TitleChoice(title.type(), "personal:" + title.id(), title.display(), title.display(),
            title.sortWeight(), true, title.expiresAt(), true);
    }

    private void refreshVisuals(Player player, TitleChoice prefix) {
        if (nicknames != null && nicknames.anonymous(player)) return;
        Component identity = titles.playerIdentity(player);
        player.displayName(identity);
        player.playerListName(identity.append(LEGACY.deserialize(titles.suffixLegacy(player))));
        tab.apply(player, player.getName(), titles.prefixLegacy(player), titles.suffixLegacy(player));
        tab.forceSort(player,
            Math.min(prefix.sortWeight(), weight(titles.primaryGroup(player))));
    }

    void refreshPlayer(Player player) {
        refreshVisuals(player, resolveCached(player, states.get(player.getUniqueId()), AffixType.PREFIX));
    }

    int tabSortWeight(Player player) {
        TitleChoice prefix = resolveCached(player, states.get(player.getUniqueId()), AffixType.PREFIX);
        return Math.min(prefix.sortWeight(), weight(titles.primaryGroup(player)));
    }

    private TitleChoice resolveCached(Player player, TitleState state, AffixType type) {
        if (state != null) {
            String key = state.selection(type);
            if (key != null && key.startsWith("personal:")) {
                for (PersonalTitle title : state.personal(type)) {
                    if (!title.expired() && RankGate.allows(titles.memberRank(player.getUniqueId()),title.requiredRank()) && key.equalsIgnoreCase("personal:" + title.id())) {
                        return personalChoice(title);
                    }
                }
            }
            if (type == AffixType.PREFIX && key != null && key.startsWith("builtin:")) {
                String group = normalizeKey(key.substring("builtin:".length()));
                if (BUILT_INS.contains(group) && weight(group) <= weight(titles.primaryGroup(player))) {
                    return builtInChoice(group, true);
                }
            }
        }
        return type == AffixType.PREFIX
            ? builtInChoice(normalizeGroup(titles.primaryGroup(player)), false) : emptySuffix(false);
    }

    private CompletableFuture<Void> applyLuckPerms(UUID uuid, AffixType type, String value) {
        return user(uuid).thenCompose(user -> {
            List<Node> managed = user.data().toCollection().stream()
                .filter(node -> type == AffixType.PREFIX
                    ? NodeType.PREFIX.matches(node) : NodeType.SUFFIX.matches(node))
                .filter(node -> type == AffixType.PREFIX
                    ? NodeType.PREFIX.cast(node).getPriority() == MANAGED_PREFIX_PRIORITY
                    : NodeType.SUFFIX.cast(node).getPriority() == MANAGED_PREFIX_PRIORITY)
                .toList();
            String normalized = value == null ? null
                : type == AffixType.PREFIX ? value.stripTrailing() : value.stripLeading();
            if (managed.isEmpty() && (normalized == null || normalized.isBlank())) {
                return CompletableFuture.completedFuture(null);
            }
            if (managed.size() == 1 && normalized != null
                && normalized.equals(type == AffixType.PREFIX
                    ? NodeType.PREFIX.cast(managed.getFirst()).getMetaValue()
                    : NodeType.SUFFIX.cast(managed.getFirst()).getMetaValue())) {
                return CompletableFuture.completedFuture(null);
            }
            managed.forEach(user.data()::remove);
            if (normalized != null && !normalized.isBlank()) {
                Node node = type == AffixType.PREFIX
                    ? PrefixNode.builder(normalized, MANAGED_PREFIX_PRIORITY).build()
                    : net.luckperms.api.node.types.SuffixNode.builder(
                        normalized, MANAGED_PREFIX_PRIORITY
                    ).build();
                user.data().add(node);
            }
            return luckPerms.getUserManager().saveUser(user);
        });
    }

    private CompletableFuture<User> user(UUID uuid) {
        if (luckPerms == null) {
            return CompletableFuture.failedFuture(new IllegalStateException("LuckPerms unavailable"));
        }
        User loaded = luckPerms.getUserManager().getUser(uuid);
        return loaded == null ? luckPerms.getUserManager().loadUser(uuid) : CompletableFuture.completedFuture(loaded);
    }

    private TitleState loadState(UUID uuid) {
        DatabaseAccess database = database();
        if (database == null) throw new IllegalStateException("CCTSystem database unavailable");
        Instant now = Instant.now();
        List<PersonalTitle> personal = new ArrayList<>();
        Map<AffixType, String> selections = new java.util.EnumMap<>(AffixType.class);
        try (Connection connection = database.connection()) {
            try (PreparedStatement cleanup = connection.prepareStatement(
                "DELETE FROM cct_player_titles WHERE player_uuid = ? AND expires_at IS NOT NULL AND expires_at <= ?")) {
                cleanup.setBytes(1, uuidBytes(uuid));
                cleanup.setTimestamp(2, Timestamp.from(now));
                cleanup.executeUpdate();
            }
            try (PreparedStatement query = connection.prepareStatement(
                "SELECT t.title_id,t.affix_type,t.display_value,t.sort_weight,t.expires_at,o.sku FROM cct_player_titles t "
                    + "LEFT JOIN cct_shop_orders o ON o.id=BIN_TO_UUID(t.title_id) AND o.uid=BIN_TO_UUID(t.player_uuid) "
                    + "WHERE t.player_uuid = ? ORDER BY t.created_at")) {
                query.setBytes(1, uuidBytes(uuid));
                try (ResultSet result = query.executeQuery()) {
                    while (result.next()) personal.add(new PersonalTitle(
                        bytesUuid(result.getBytes(1)), AffixType.valueOf(result.getString(2)),
                        result.getString(3), result.getInt(4),
                        result.getTimestamp(5) == null ? null : result.getTimestamp(5).toInstant(),
                        storeRanks.getOrDefault(java.util.Objects.toString(result.getString(6),""),"default")
                    ));
                }
            }
            try (PreparedStatement query = connection.prepareStatement(
                "SELECT affix_type, selection_key FROM cct_player_title_selection WHERE player_uuid = ?")) {
                query.setBytes(1, uuidBytes(uuid));
                try (ResultSet result = query.executeQuery()) {
                    while (result.next()) selections.put(
                        AffixType.valueOf(result.getString(1)), result.getString(2)
                    );
                }
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("Unable to load player titles", exception);
        }
        return new TitleState(Map.copyOf(selections), List.copyOf(personal), false);
    }

    private void insertTitle(
        UUID id, UUID owner, AffixType type, String display,
        int sortWeight, Instant expiry, String actor
    ) {
        try (Connection connection = requireDatabase().connection();
             PreparedStatement statement = connection.prepareStatement(
                 "INSERT INTO cct_player_titles(title_id, player_uuid, affix_type, display_value, sort_weight, expires_at, granted_by) "
                     + "VALUES (?, ?, ?, ?, ?, ?, ?)")) {
            statement.setBytes(1, uuidBytes(id));
            statement.setBytes(2, uuidBytes(owner));
            statement.setString(3, type.name());
            statement.setString(4, display);
            statement.setInt(5, sortWeight);
            statement.setTimestamp(6, expiry == null ? null : Timestamp.from(expiry));
            statement.setString(7, actor);
            statement.executeUpdate();
        } catch (SQLException exception) {
            throw new IllegalStateException("Unable to grant player title", exception);
        }
    }

    private boolean removeTitle(UUID owner, AffixType type, String query) {
        String normalized = query == null ? "" : query.strip();
        try (Connection connection = requireDatabase().connection()) {
            connection.setAutoCommit(false);
            UUID removedId = null;
            int changed;
            if (normalized.matches("(?i)(personal:)?[0-9a-f-]{36}")) {
                UUID id = UUID.fromString(normalized.replaceFirst("(?i)^personal:", ""));
                removedId = id;
                try (PreparedStatement delete = connection.prepareStatement(
                    "DELETE FROM cct_player_titles WHERE player_uuid = ? AND affix_type = ? AND title_id = ?")) {
                    delete.setBytes(1, uuidBytes(owner));
                    delete.setString(2, type.name());
                    delete.setBytes(3, uuidBytes(id));
                    changed = delete.executeUpdate();
                }
            } else {
                try (PreparedStatement find = connection.prepareStatement(
                    "SELECT title_id FROM cct_player_titles WHERE player_uuid = ? AND affix_type = ? AND display_value = ? LIMIT 1")) {
                    find.setBytes(1, uuidBytes(owner));
                    find.setString(2, type.name());
                    find.setString(3, normalized);
                    try (ResultSet result = find.executeQuery()) {
                        if (result.next()) removedId = bytesUuid(result.getBytes(1));
                    }
                }
                if (removedId == null) {
                    changed = 0;
                } else {
                    try (PreparedStatement delete = connection.prepareStatement(
                        "DELETE FROM cct_player_titles WHERE player_uuid = ? AND affix_type = ? AND title_id = ?")) {
                        delete.setBytes(1, uuidBytes(owner));
                        delete.setString(2, type.name());
                        delete.setBytes(3, uuidBytes(removedId));
                        changed = delete.executeUpdate();
                    }
                }
            }
            if (removedId != null) {
                try (PreparedStatement clear = connection.prepareStatement(
                    "DELETE FROM cct_player_title_selection WHERE player_uuid = ? AND affix_type = ? AND selection_key = ?")) {
                    clear.setBytes(1, uuidBytes(owner));
                    clear.setString(2, type.name());
                    clear.setString(3, "personal:" + removedId);
                    clear.executeUpdate();
                }
            }
            connection.commit();
            return changed > 0;
        } catch (SQLException exception) {
            throw new IllegalStateException("Unable to remove player title", exception);
        }
    }

    private void saveSelection(UUID uuid, AffixType type, String key) {
        try (Connection connection = requireDatabase().connection();
             PreparedStatement statement = connection.prepareStatement(
                 "INSERT INTO cct_player_title_selection(player_uuid, affix_type, selection_key) VALUES (?, ?, ?) "
                     + "ON DUPLICATE KEY UPDATE selection_key = VALUES(selection_key)")) {
            statement.setBytes(1, uuidBytes(uuid));
            statement.setString(2, type.name());
            statement.setString(3, key);
            statement.executeUpdate();
        } catch (SQLException exception) {
            throw new IllegalStateException("Unable to save title selection", exception);
        }
    }

    private void deleteSelection(UUID uuid, AffixType type) {
        try (Connection connection = requireDatabase().connection();
             PreparedStatement statement = connection.prepareStatement(
                 "DELETE FROM cct_player_title_selection WHERE player_uuid = ? AND affix_type = ?")) {
            statement.setBytes(1, uuidBytes(uuid));
            statement.setString(2, type.name());
            statement.executeUpdate();
        } catch (SQLException exception) {
            throw new IllegalStateException("Unable to clear title selection", exception);
        }
    }

    private DatabaseAccess database() {
        return providers.find(DatabaseProvider.KEY).orElse(null);
    }

    private DatabaseAccess requireDatabase() {
        DatabaseAccess database = database();
        if (database == null) throw new IllegalStateException("CCTSystem database unavailable");
        return database;
    }

    private boolean isStaff(Player player) {
        return weight(titles.primaryGroup(player)) >= weight("helper");
    }

    void onlineReload(UUID uuid) {
        main(() -> {
            Player player = plugin.getServer().getPlayer(uuid);
            if (player != null && player.isOnline()) load(player, 0L);
        });
    }

    private void main(Runnable action) {
        platformTasks.callMain(() -> {
            action.run();
            return null;
        });
    }

    private static String identity(String prefix, String name, String suffix) {
        String left = prefix == null ? "" : prefix.stripTrailing();
        String right = suffix == null ? "" : suffix.stripLeading();
        return (plain(left).isBlank() ? left : left + " ") + name
            + (plain(right).isBlank() ? "" : " " + right);
    }

    private static ItemStack simpleItem(Material material, Component name, List<Component> lore) {
        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();
        meta.displayName(name.decoration(TextDecoration.ITALIC, false));
        meta.lore(lore.stream().map(line -> line.decoration(TextDecoration.ITALIC, false)).toList());
        meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES, ItemFlag.HIDE_ADDITIONAL_TOOLTIP);
        item.setItemMeta(meta);
        return item;
    }

    private static String displayName(String group) {
        return switch (group) {
            case "owner" -> "&4[服主]";
            case "admin" -> "&c[管理员]";
            case "mod" -> "&6[客服]";
            case "helper" -> "&2[志愿者]";
            case "mvpp" -> "&6[MVP&e+&6]";
            case "mvp" -> "&b[MVP]";
            case "vipp" -> "&a[VIP&e+&a]";
            case "vip" -> "&a[VIP]";
            default -> "&7无称号";
        };
    }

    private static String fallbackPrefix(String group) {
        return displayName(group).replace("无称号", "");
    }

    private static Material material(String key) {
        return switch (key) {
            case "builtin:owner" -> Material.REDSTONE_BLOCK;
            case "builtin:admin" -> Material.REDSTONE;
            case "builtin:mod" -> Material.EMERALD_BLOCK;
            case "builtin:helper" -> Material.DIAMOND_BLOCK;
            case "builtin:mvpp" -> Material.EMERALD;
            case "builtin:mvp" -> Material.DIAMOND;
            case "builtin:vipp" -> Material.GOLD_INGOT;
            case "builtin:vip" -> Material.IRON_INGOT;
            default -> Material.GRAY_DYE;
        };
    }

    static int weight(String group) {
        return WEIGHTS.getOrDefault(normalizeGroup(group), 0);
    }

    private static String normalizeGroup(String group) {
        String value = normalizeKey(group);
        return WEIGHTS.containsKey(value) ? value : "default";
    }

    private static String normalizeKey(String value) {
        if (value == null) return "default";
        return value.toLowerCase(Locale.ROOT).strip()
            .replace("mvp+", "mvpp").replace("vip+", "vipp")
            .replace("mvp_plus", "mvpp").replace("vip_plus", "vipp");
    }

    private static Map<String, Integer> weights() {
        Map<String, Integer> values = new LinkedHashMap<>();
        values.put("default", 0);
        values.put("vip", 1);
        values.put("vipp", 2);
        values.put("mvp", 3);
        values.put("mvpp", 4);
        values.put("helper", 5);
        values.put("mod", 6);
        values.put("admin", 7);
        values.put("owner", 8);
        return Map.copyOf(values);
    }

    private static String plain(String value) {
        return value == null ? "" : value.replaceAll("(?i)&[0-9A-FK-ORX]", "")
            .replace("[", "").replace("]", "").strip();
    }

    private static byte[] uuidBytes(UUID uuid) {
        return ByteBuffer.allocate(16).putLong(uuid.getMostSignificantBits())
            .putLong(uuid.getLeastSignificantBits()).array();
    }

    private static UUID bytesUuid(byte[] value) {
        ByteBuffer buffer = ByteBuffer.wrap(value);
        return new UUID(buffer.getLong(), buffer.getLong());
    }

    private static Throwable unwrap(Throwable throwable) {
        return throwable instanceof java.util.concurrent.CompletionException
            && throwable.getCause() != null ? throwable.getCause() : throwable;
    }

    @Override
    public void close() {
        if (expiryTask >= 0) plugin.getServer().getScheduler().cancelTask(expiryTask);
        expiryTask = -1;
        states.clear();
        saving.clear();
    }

    enum AffixType {
        PREFIX,
        SUFFIX;

        static AffixType from(String value) {
            if (value == null) return null;
            return switch (value.toLowerCase(Locale.ROOT)) {
                case "prefix", "前缀" -> PREFIX;
                case "suffix", "后缀" -> SUFFIX;
                default -> null;
            };
        }
    }

    record PersonalTitle(UUID id, AffixType type, String display, int sortWeight, Instant expiresAt,String requiredRank) {
        PersonalTitle(UUID id,AffixType type,String display,int sortWeight,Instant expiresAt){
            this(id,type,display,sortWeight,expiresAt,"default");
        }
        boolean expired() { return expiresAt != null && !expiresAt.isAfter(Instant.now()); }
    }

    private record TitleState(
        Map<AffixType, String> selections,
        List<PersonalTitle> personalTitles,
        boolean imported
    ) {
        String selection(AffixType type) { return selections.get(type); }
        List<PersonalTitle> personal(AffixType type) {
            return personalTitles.stream().filter(title -> title.type() == type).toList();
        }
        TitleState withSelection(AffixType type, String value) {
            Map<AffixType, String> updated = new java.util.EnumMap<>(AffixType.class);
            updated.putAll(selections);
            updated.put(type, value);
            return new TitleState(Map.copyOf(updated), personalTitles, true);
        }
        TitleState withoutSelection(AffixType type) {
            Map<AffixType, String> updated = new java.util.EnumMap<>(AffixType.class);
            updated.putAll(selections);
            updated.remove(type);
            return new TitleState(Map.copyOf(updated), personalTitles, true);
        }
        TitleState withImportedTitle(PersonalTitle title, String selection) {
            List<PersonalTitle> updatedTitles = new ArrayList<>(personalTitles);
            updatedTitles.add(title);
            Map<AffixType, String> updatedSelections = new java.util.EnumMap<>(AffixType.class);
            updatedSelections.putAll(selections);
            updatedSelections.put(title.type(), selection);
            return new TitleState(Map.copyOf(updatedSelections), List.copyOf(updatedTitles), true);
        }
        TitleState markImported() { return new TitleState(selections, personalTitles, true); }
    }

    record TitleChoice(
        AffixType type, String key, String value, String displayName, int sortWeight,
        boolean personal, Instant expiresAt, boolean managed
    ) { }

    private record ResolvedTitle(TitleState state, TitleChoice prefix, TitleChoice suffix) { }

    private static final class TitleHolder implements InventoryHolder {
        private final List<TitleChoice> choices;
        private final String selected;
        private final AffixType type;
        private final int page;
        private final boolean hasNextPage;
        private final Map<Integer, TitleChoice> bySlot = new ConcurrentHashMap<>();
        private final Map<Integer, String> routes = new ConcurrentHashMap<>();
        private Inventory inventory;

        private TitleHolder(List<TitleChoice> choices, String selected, AffixType type, int page, boolean hasNextPage) {
            this.choices = choices;
            this.selected = selected;
            this.type = type;
            this.page = page;
            this.hasNextPage = hasNextPage;
        }

        @Override
        public Inventory getInventory() { return inventory; }
    }

    private static final class AffixHubHolder implements InventoryHolder {
        private final Map<Integer, String> routes = new ConcurrentHashMap<>();
        private Inventory inventory;

        @Override
        public Inventory getInventory() { return inventory; }
    }
}
