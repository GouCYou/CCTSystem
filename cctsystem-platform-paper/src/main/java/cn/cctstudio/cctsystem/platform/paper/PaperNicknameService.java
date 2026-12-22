package cn.cctstudio.cctsystem.platform.paper;

import cn.cctstudio.cctsystem.core.concurrent.PlatformTaskExecutor;
import cn.cctstudio.cctsystem.core.logging.CctLogger;
import cn.cctstudio.cctsystem.core.provider.ProviderRegistry;
import cn.cctstudio.cctsystem.storage.mysql.DatabaseAccess;
import com.destroystokyo.paper.profile.ProfileProperty;
import cn.cctstudio.cctsystem.storage.mysql.DatabaseProvider;
import io.papermc.paper.event.player.AsyncChatEvent;
import java.nio.ByteBuffer;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import net.kyori.adventure.inventory.Book;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

/** CCT-owned nickname state with the written-book flow used by Hypixel. */
final class PaperNicknameService implements Listener {
    private static final long INPUT_TIMEOUT_TICKS = 1200L;
    private static final Pattern VALID_SKIN_ACCOUNT = Pattern.compile("^[A-Za-z0-9_]{1,16}$");
    private static final Pattern VALID_NAME = Pattern.compile("^[A-Za-z0-9_]{3,16}$");
    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.legacyAmpersand();
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final JavaPlugin plugin;
    private final ProviderRegistry providers;
    private final PlatformTaskExecutor platformTasks;
    private final Executor blockingExecutor;
    private final CctLogger logger;
    private final PaperMessages messages;
    private final PaperLuckPermsTitles titles;
    private final String serverId;
    private final PaperNicknameProfiles profiles;
    private final PaperTabIntegration tabIntegration;
    private PaperTitleService titleService;
    private final Map<UUID, NickProfile> active = new ConcurrentHashMap<>();
    private final Map<UUID, NickProfile> pendingLogin = new ConcurrentHashMap<>();
    private final Map<UUID, String> realNames = new ConcurrentHashMap<>();
    private final Map<UUID, NickDraft> drafts = new ConcurrentHashMap<>();
    private final Map<UUID, ChatInput> chatInputs = new ConcurrentHashMap<>();
    private final Map<UUID, NickStep> steps = new ConcurrentHashMap<>();
    private final Map<UUID, CompletableFuture<?>> writes = new ConcurrentHashMap<>();

    PaperNicknameService(
        JavaPlugin plugin,
        ProviderRegistry providers,
        PlatformTaskExecutor platformTasks,
        Executor blockingExecutor,
        CctLogger logger,
        PaperMessages messages,
        PaperMenus ignoredMenus,
        PaperLuckPermsTitles titles,
        String serverId
    ) {
        this.plugin = plugin;
        this.providers = providers;
        this.platformTasks = platformTasks;
        this.blockingExecutor = blockingExecutor;
        this.logger = logger;
        this.messages = messages;
        this.titles = titles;
        this.serverId = serverId;
        this.profiles = new PaperNicknameProfiles(plugin.getDataFolder().toPath().resolve("skin-cache"), blockingExecutor);
        this.tabIntegration = new PaperTabIntegration(plugin, logger);
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            realNames.put(player.getUniqueId(), player.getName());
            preload(player, 20L);
        }
    }

    void command(Player player, String[] arguments) {
        if (!player.hasPermission("cctsystem.nick")) {
            player.sendMessage(messages.component("commands.no-permission"));
            return;
        }
        chatInputs.remove(player.getUniqueId());
        if (arguments.length == 0) {
            openIntroduction(player);
            return;
        }
        String action = arguments[0].toLowerCase(Locale.ROOT);
        switch (action) {
            case "setup" -> startSetup(player);
            case "edit-name" -> edit(player, NickStep.NAME);
            case "edit-skin" -> edit(player, NickStep.SKIN);
            case "input-name" -> beginInput(player, InputKind.NAME);
            case "input-skin" -> beginInput(player, InputKind.SKIN);
            case "random" -> applyRandom(player);
            case "rank" -> selectRank(player, arguments);
            case "skin" -> selectSkin(player, arguments);
            case "name" -> selectName(player, arguments);
            case "reroll" -> reroll(player);
            case "apply" -> applyDraft(player, drafts.computeIfAbsent(
                player.getUniqueId(), ignored -> newDraft(player)
            ));
            case "reuse" -> reuse(player);
            case "reset", "off" -> disable(player);
            default -> player.sendMessage(messages.component("nickname.usage"));
        }
    }

    void open(Player player) {
        command(player, new String[0]);
    }

    void disable(Player player) {
        if (!player.hasPermission("cctsystem.nick")) {
            player.sendMessage(messages.component("commands.no-permission"));
            return;
        }
        chatInputs.remove(player.getUniqueId());
        if (writes.containsKey(player.getUniqueId())) {
            player.sendActionBar(messages.component("nickname.processing"));
            return;
        }
        CompletableFuture<Void> write = CompletableFuture.runAsync(
            () -> persistDisabled(player.getUniqueId()), blockingExecutor
        );
        writes.put(player.getUniqueId(), write);
        write.whenComplete((ignored, failure) -> main(() -> {
            writes.remove(player.getUniqueId(), write);
            if (failure != null) {
                logger.warn("Unable to disable nickname for " + player.getUniqueId(), unwrap(failure));
                if (player.isOnline()) player.sendMessage(messages.component("nickname.save-failed"));
                return;
            }
            active.remove(player.getUniqueId());
            drafts.remove(player.getUniqueId());
            steps.remove(player.getUniqueId());
            if (player.isOnline()) {
                restoreVisuals(player);
                player.sendMessage(messages.component("nickname.disabled"));
            }
        }));
    }

    Component identity(Player player) {
        NickProfile profile = active.get(player.getUniqueId());
        return profile == null
            ? titles.playerIdentity(player)
            : titles.rankIdentity(profile.displayRank(), profile.nickname());
    }

    String identityLegacy(Player player) {
        return LEGACY.serialize(identity(player));
    }

    Optional<NickProfile> profile(Player player) {
        return Optional.ofNullable(active.get(player.getUniqueId()));
    }

    String displayName(Player player) {
        NickProfile profile = active.get(player.getUniqueId());
        return profile == null ? player.getName() : profile.nickname();
    }

    String displayRank(Player player) {
        NickProfile profile = active.get(player.getUniqueId());
        return profile == null ? titles.primaryGroup(player) : profile.displayRank();
    }

    boolean anonymous(Player player) {
        return active.containsKey(player.getUniqueId());
    }

    void setTitleService(PaperTitleService titleService) {
        this.titleService = titleService;
    }

    String publicCompletion(String value) {
        if (value == null || value.isBlank()) return value;
        for (Map.Entry<UUID, NickProfile> entry : active.entrySet()) {
            String realName = realNames.get(entry.getKey());
            if (realName != null && realName.equalsIgnoreCase(value)) {
                return entry.getValue().nickname();
            }
        }
        return value;
    }

    String commandTarget(String value) {
        if (value == null || value.isBlank()) return value;
        if (realNames.values().stream().anyMatch(name -> name.equalsIgnoreCase(value))) return value;
        for (Map.Entry<UUID, NickProfile> entry : active.entrySet()) {
            if (!entry.getValue().nickname().equalsIgnoreCase(value)) continue;
            String realName = realNames.get(entry.getKey());
            return realName == null ? value : realName;
        }
        return value;
    }

    String memberRank(UUID id) { return titles.memberRank(id); }

    String publicRankLabel(Player player) {
        String rank = anonymous(player) ? displayRank(player) : memberRank(player.getUniqueId());
        return titles.rankLabel(rank);
    }

    String prefixLegacy(Player player) {
        NickProfile profile = active.get(player.getUniqueId());
        return profile == null
            ? titles.prefixLegacy(player)
            : titles.prefixLegacy(profile.displayRank());
    }

    String suffixLegacy(Player player) {
        NickProfile profile = active.get(player.getUniqueId());
        return profile == null
            ? titles.suffixLegacy(player)
            : titles.suffixLegacy(profile.displayRank());
    }

    int tabSortWeight(Player player) {
        NickProfile profile = active.get(player.getUniqueId());
        if (profile != null) {
            return PaperTitleService.weight(profile.displayRank());
        }
        return titleService != null
            ? titleService.tabSortWeight(player)
            : PaperTitleService.weight(titles.primaryGroup(player));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPreLogin(AsyncPlayerPreLoginEvent event) {
        DatabaseAccess database = database();
        if (database == null || isLoginServer() || event.getLoginResult() != AsyncPlayerPreLoginEvent.Result.ALLOWED) return;
        try {
            load(database, event.getUniqueId()).ifPresent(profile ->
                pendingLogin.put(event.getUniqueId(), profile)
            );
        } catch (RuntimeException exception) {
            logger.warn("Unable to preload nickname for " + event.getUniqueId(), exception);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        realNames.put(player.getUniqueId(), player.getName());
        if (isLoginServer()) return;
        NickProfile profile = pendingLogin.remove(player.getUniqueId());
        if (profile == null) {
            preload(player, 10L);
            return;
        }
        active.put(player.getUniqueId(), profile);
        plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
            if (player.isOnline() && active.get(player.getUniqueId()) == profile) applyVisuals(player, profile);
        }, 5L);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        active.remove(event.getPlayer().getUniqueId());
        pendingLogin.remove(event.getPlayer().getUniqueId());
        realNames.remove(event.getPlayer().getUniqueId());
        drafts.remove(event.getPlayer().getUniqueId());
        steps.remove(event.getPlayer().getUniqueId());
        chatInputs.remove(event.getPlayer().getUniqueId());
        profiles.forget(event.getPlayer());
    }

    private void openIntroduction(Player player) {
        Component page = messages.component("nickname.book.intro")
            .append(Component.text("\n\n"))
            .append(button(messages.raw("nickname.book.start"), "/nick setup"));
        if (anonymous(player)) {
            page = page.append(Component.newline())
                .append(button(messages.raw("nickname.book.edit-name"), "/nick edit-name"))
                .append(Component.newline())
                .append(button(messages.raw("nickname.book.edit-skin"), "/nick edit-skin"))
                .append(Component.newline())
                .append(button(messages.raw("nickname.book.turn-off"), "/unnick"));
        }
        openBook(player, page);
    }

    private void edit(Player player, NickStep step) {
        NickDraft draft = drafts.computeIfAbsent(player.getUniqueId(), ignored -> newDraft(player));
        steps.put(player.getUniqueId(), step);
        if (step == NickStep.SKIN) openSkinBook(player);
        else openNameBook(player, draft);
    }

    private void startSetup(Player player) {
        drafts.put(player.getUniqueId(), newDraft(player));
        steps.put(player.getUniqueId(), NickStep.RANK);
        openRankBook(player);
    }

    private void openRankBook(Player player) {
        Component page = messages.component("nickname.book.choose-rank").append(Component.text("\n\n"));
        for (String rank : settings().ranks()) {
            page = page.append(button(rankLabel(rank), "/nick rank " + rank)).append(Component.newline());
        }
        openBook(player, page);
    }

    private void selectRank(Player player, String[] arguments) {
        String rank = arguments.length == 2 ? requestedRank(arguments[1]) : null;
        if (rank == null || !settings().ranks().contains(rank)) {
            player.sendMessage(messages.component("nickname.invalid-rank"));
            return;
        }
        NickDraft draft = drafts.computeIfAbsent(player.getUniqueId(), ignored -> newDraft(player))
            .withRank(rank);
        drafts.put(player.getUniqueId(), draft);
        if (steps.get(player.getUniqueId()) == NickStep.RANK) {
            steps.put(player.getUniqueId(), NickStep.SKIN);
            openSkinBook(player);
        } else if (active.containsKey(player.getUniqueId())) {
            applyDraft(player, draft);
        } else {
            steps.put(player.getUniqueId(), NickStep.SKIN);
            openSkinBook(player);
        }
    }

    private void openSkinBook(Player player) {
        Component page = messages.component("nickname.book.choose-skin")
            .append(Component.text("\n\n"))
            .append(button(messages.raw("nickname.book.skin-real"), "/nick skin REAL"))
            .append(Component.newline())
            .append(button(messages.raw("nickname.book.skin-steve"), "/nick skin STEVE"))
            .append(Component.newline())
            .append(button(messages.raw("nickname.book.skin-alex"), "/nick skin ALEX"))
            .append(Component.newline())
            .append(button(messages.raw("nickname.book.skin-random"), "/nick skin RANDOM"))
            .append(Component.newline())
            .append(button(messages.raw("nickname.book.skin-custom"), "/nick input-skin"));
        openBook(player, page);
    }

    private void selectSkin(Player player, String[] arguments) {
        if (arguments.length != 2) {
            player.sendMessage(messages.component("nickname.invalid-skin"));
            return;
        }
        NickDraft current = drafts.computeIfAbsent(player.getUniqueId(), ignored -> newDraft(player));
        String skin = switch (arguments[1].toUpperCase(Locale.ROOT)) {
            case "REAL", "RESET" -> PaperNicknameProfiles.REAL;
            case "STEVE" -> "Steve";
            case "ALEX" -> "Alex";
            case "RANDOM" -> randomSkin(current.skinName());
            default -> VALID_SKIN_ACCOUNT.matcher(arguments[1]).matches() ? arguments[1] : null;
        };
        if (skin == null) {
            player.sendMessage(messages.component("nickname.invalid-skin"));
            return;
        }
        selectSkin(player, current, skin);
    }

    private void selectSkin(Player player, NickDraft current, String skin) {
        NickDraft draft = current.withSkin(skin);
        drafts.put(player.getUniqueId(), draft);
        if (steps.get(player.getUniqueId()) == NickStep.SKIN || !anonymous(player)) {
            edit(player, NickStep.NAME);
        } else {
            applyDraft(player, draft);
        }
    }

    private void openNameBook(Player player, NickDraft draft) {
        Component page = messages.component("nickname.book.choose-name")
            .append(Component.text("\n\n"))
            .append(Component.text(draft.nickname(), NamedTextColor.AQUA).decorate(TextDecoration.BOLD))
            .append(Component.newline())
            .append(messages.component("nickname.book.chosen-skin", Map.of("skin",
                PaperNicknameProfiles.REAL.equals(draft.skinName())
                    ? messages.raw("nickname.book.original-skin") : PaperNicknameProfiles.label(draft.skinName()))))
            .append(Component.newline())
            .append(button(messages.raw("nickname.book.use-name"), "/nick apply"))
            .append(Component.newline())
            .append(button(messages.raw("nickname.book.reroll"), "/nick reroll"))
            .append(Component.newline())
            .append(button(messages.raw("nickname.book.reuse"), "/nick reuse"))
            .append(Component.newline())
            .append(button(messages.raw("nickname.book.name-custom"), "/nick input-name"))
            .append(Component.newline())
            .append(button(messages.raw("nickname.book.edit-skin"), "/nick edit-skin"));
        openBook(player, page);
    }

    private void beginInput(Player player, InputKind kind) {
        UUID uuid = player.getUniqueId();
        if (writes.containsKey(uuid)) {
            player.sendMessage(messages.component("nickname.processing"));
            return;
        }
        drafts.computeIfAbsent(uuid, ignored -> newDraft(player));
        steps.put(uuid, kind == InputKind.NAME ? NickStep.NAME : NickStep.SKIN);
        ChatInput request = new ChatInput(kind, new AtomicBoolean());
        chatInputs.put(uuid, request);
        player.sendMessage(messages.component(kind == InputKind.NAME
            ? "nickname.input.name" : "nickname.input.skin"));
        plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
            if (chatInputs.remove(uuid, request) && player.isOnline()) {
                player.sendMessage(messages.component("nickname.input.expired"));
            }
        }, INPUT_TIMEOUT_TICKS);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onInput(AsyncChatEvent event) {
        if (acceptInput(event.getPlayer(), PlainTextComponentSerializer.plainText().serialize(event.originalMessage()))) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    @SuppressWarnings("deprecation")
    public void onLegacyInput(AsyncPlayerChatEvent event) {
        if (acceptInput(event.getPlayer(), event.getMessage())) event.setCancelled(true);
    }

    private boolean acceptInput(Player player, String text) {
        ChatInput request = chatInputs.get(player.getUniqueId());
        if (request == null) return false;
        if (request.processing().compareAndSet(false, true)) {
            plugin.getServer().getScheduler().runTask(plugin, () -> completeInput(player, request, text.strip()));
        }
        return true;
    }

    private void completeInput(Player player, ChatInput request, String value) {
        UUID uuid = player.getUniqueId();
        if (chatInputs.get(uuid) != request || !player.isOnline()) return;
        if (!player.hasPermission("cctsystem.nick")) {
            chatInputs.remove(uuid, request);
            player.sendMessage(messages.component("commands.no-permission"));
            return;
        }
        if (value.equals("取消") || value.equalsIgnoreCase("cancel")) {
            chatInputs.remove(uuid, request);
            player.sendMessage(messages.component("nickname.input.cancelled"));
            edit(player, request.kind() == InputKind.NAME ? NickStep.NAME : NickStep.SKIN);
            return;
        }
        if (request.kind() == InputKind.NAME) {
            if (!VALID_NAME.matcher(value).matches()) {
                rejectInput(player, request, "nickname.invalid-name");
                return;
            }
            chatInputs.remove(uuid, request);
            selectName(player, new String[]{"name", value});
            return;
        }
        if (!VALID_SKIN_ACCOUNT.matcher(value).matches()) {
            rejectInput(player, request, "nickname.input.invalid-skin");
            return;
        }
        player.sendMessage(messages.component("nickname.input.checking-skin"));
        profiles.resolve(player, value).whenComplete((texture, failure) -> main(() -> {
            if (chatInputs.get(uuid) != request || !player.isOnline()) return;
            if (failure != null) {
                rejectInput(player, request, skinError(failure));
                return;
            }
            chatInputs.remove(uuid, request);
            selectSkin(player, drafts.get(uuid), value);
        }));
    }

    private void rejectInput(Player player, ChatInput request, String key) {
        player.sendMessage(messages.component(key));
        request.processing().set(false);
    }

    private void selectName(Player player, String[] arguments) {
        if (arguments.length != 2 || !VALID_NAME.matcher(arguments[1]).matches()) {
            player.sendMessage(messages.component("nickname.invalid-name"));
            return;
        }
        NickDraft draft = drafts.computeIfAbsent(player.getUniqueId(), ignored -> newDraft(player))
            .withNickname(arguments[1]);
        drafts.put(player.getUniqueId(), draft);
        if (steps.get(player.getUniqueId()) == NickStep.NAME) {
            steps.put(player.getUniqueId(), NickStep.NAME);
            openNameBook(player, draft);
        } else {
            applyDraft(player, draft);
        }
    }

    private String randomSkin(String current) {
        List<String> options = settings().randomSkins();
        String selected = PaperNicknameProfiles.label(current);
        List<String> different = options.stream().filter(option -> !option.equalsIgnoreCase(selected)).toList();
        return PaperNicknameProfiles.randomSelection(pick(different.isEmpty() ? options : different));
    }

    private void reroll(Player player) {
        NickDraft current = drafts.computeIfAbsent(player.getUniqueId(), ignored -> newDraft(player));
        NickDraft draft = current.withNickname(randomNickname(settings(), current.nickname()));
        drafts.put(player.getUniqueId(), draft);
        steps.put(player.getUniqueId(), NickStep.NAME);
        openNameBook(player, draft);
    }

    private void applyRandom(Player player) {
        NickSettings settings = settings();
        NickProfile current = active.get(player.getUniqueId());
        String rank = current == null ? settings.ranks().getFirst() : current.displayRank();
        applyDraft(player, new NickDraft(
            randomNickname(settings, current == null ? "" : current.nickname()), rank, randomSkin(current == null ? "" : current.skinName())
        ));
    }

    private void reuse(Player player) {
        if (writes.containsKey(player.getUniqueId())) {
            player.sendActionBar(messages.component("nickname.processing"));
            return;
        }
        player.sendActionBar(messages.component("nickname.processing"));
        CompletableFuture<Optional<NickProfile>> load = CompletableFuture.supplyAsync(
            () -> loadPrevious(player.getUniqueId()), blockingExecutor
        );
        writes.put(player.getUniqueId(), load);
        load.whenComplete((previous, failure) -> main(() -> {
            writes.remove(player.getUniqueId(), load);
            if (!player.isOnline()) return;
            if (failure != null) {
                logger.warn("Unable to load previous nickname for " + player.getUniqueId(), unwrap(failure));
                player.sendMessage(messages.component("nickname.save-failed"));
            } else if (previous.isEmpty()) {
                player.sendMessage(messages.component("nickname.no-previous"));
            } else {
                NickProfile profile = previous.orElseThrow();
                NickDraft base = drafts.get(player.getUniqueId());
                applyDraft(player, new NickDraft(
                    profile.nickname(),
                    base == null ? profile.displayRank() : base.displayRank(),
                    base == null ? profile.skinName() : base.skinName()
                ));
            }
        }));
    }

    private void applyDraft(Player player, NickDraft draft) {
        if (!VALID_NAME.matcher(draft.nickname()).matches()) {
            player.sendMessage(messages.component("nickname.invalid-name"));
            return;
        }
        if (writes.containsKey(player.getUniqueId())) {
            player.sendActionBar(messages.component("nickname.processing"));
            return;
        }
        NickProfile profile = new NickProfile(
            draft.nickname(), sanitizeRank(draft.displayRank()), sanitizeSkin(draft.skinName())
        );
        NickProfile current = active.get(player.getUniqueId());
        boolean nicknameChanged = current == null
            || !current.nickname().equalsIgnoreCase(profile.nickname());
        player.sendActionBar(messages.component("nickname.processing"));
        CompletableFuture<Optional<ProfileProperty>> write = profiles.resolve(player, profile.skinName())
            .thenApplyAsync(texture -> {
                persistEnabled(player.getUniqueId(), profile, nicknameChanged);
                return texture;
            }, blockingExecutor);
        writes.put(player.getUniqueId(), write);
        write.whenComplete((texture, failure) -> main(() -> {
            writes.remove(player.getUniqueId(), write);
            if (!player.isOnline()) return;
            if (failure != null) {
                Throwable cause = unwrap(failure);
                if (cause instanceof NicknameSkinLookup.Failure) {
                    player.sendMessage(messages.component(skinError(failure)));
                } else if (cause instanceof DuplicateNicknameException) {
                    player.sendMessage(messages.component("nickname.name-in-use"));
                } else if (cause instanceof NickLimitException) {
                    player.sendMessage(messages.component("nickname.daily-limit"));
                } else {
                    logger.warn("Unable to enable nickname for " + player.getUniqueId(), cause);
                    player.sendMessage(messages.component("nickname.save-failed"));
                }
                return;
            }
            active.put(player.getUniqueId(), profile);
            drafts.remove(player.getUniqueId());
            steps.remove(player.getUniqueId());
            applyVisuals(player, profile, texture);
            player.sendMessage(messages.component(
                "nickname.enabled", Map.of("identity", identityLegacy(player))
            ));
        }));
    }

    private void preload(Player player, long delay) {
        if (isLoginServer()) return;
        plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
            if (!player.isOnline() || anonymous(player) || writes.containsKey(player.getUniqueId())) return;
            DatabaseAccess database = database();
            if (database == null) {
                preload(player, Math.min(100L, delay + 20L));
                return;
            }
            CompletableFuture.supplyAsync(
                () -> load(database, player.getUniqueId()), blockingExecutor
            ).whenComplete((profile, failure) -> main(() -> {
                if (!player.isOnline() || anonymous(player) || writes.containsKey(player.getUniqueId())) return;
                if (failure != null) {
                    logger.warn("Unable to load nickname for " + player.getUniqueId(), unwrap(failure));
                    return;
                }
                if (profile.isPresent()) {
                    active.put(player.getUniqueId(), profile.orElseThrow());
                    applyVisuals(player, profile.orElseThrow());
                }
            }));
        }, delay);
    }

    private Optional<NickProfile> load(DatabaseAccess database, UUID uuid) {
        try (Connection connection = database.connection();
             PreparedStatement statement = connection.prepareStatement("""
                 SELECT nickname, display_rank, skin_name FROM cct_nickname_profiles
                 WHERE player_uuid = ? AND enabled = TRUE
                 """)) {
            statement.setBytes(1, uuidBytes(uuid));
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) return Optional.empty();
                return Optional.of(new NickProfile(
                    result.getString("nickname"),
                    sanitizeRank(result.getString("display_rank")),
                    sanitizeSkin(result.getString("skin_name"))
                ));
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("Unable to load nickname", exception);
        }
    }

    private Optional<NickProfile> loadPrevious(UUID uuid) {
        try (Connection connection = requireDatabase().connection();
             PreparedStatement statement = connection.prepareStatement("""
                 SELECT nickname, display_rank, skin_name FROM cct_nickname_audit
                 WHERE player_uuid = ? AND action = 'ENABLE' AND nickname IS NOT NULL
                 ORDER BY created_at DESC LIMIT 1
                 """)) {
            statement.setBytes(1, uuidBytes(uuid));
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) return Optional.empty();
                return Optional.of(new NickProfile(
                    result.getString("nickname"),
                    sanitizeRank(result.getString("display_rank")),
                    sanitizeSkin(result.getString("skin_name"))
                ));
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("Unable to load previous nickname", exception);
        }
    }

    private void persistEnabled(UUID uuid, NickProfile profile, boolean nicknameChanged) {
        try (Connection connection = requireDatabase().connection()) {
            connection.setAutoCommit(false);
            try {
                if (nicknameChanged && dailyChanges(connection, uuid) >= settings().dailyLimit()) {
                    throw new NickLimitException();
                }
                if (registeredNameExists(connection, uuid, profile.nickname())) {
                    throw new DuplicateNicknameException();
                }
                int updated;
                try (PreparedStatement statement = connection.prepareStatement("""
                    UPDATE cct_nickname_profiles SET enabled = TRUE, nickname = ?,
                        display_rank = ?, skin_name = ? WHERE player_uuid = ?
                    """)) {
                    statement.setString(1, profile.nickname());
                    statement.setString(2, profile.displayRank());
                    statement.setString(3, profile.skinName());
                    statement.setBytes(4, uuidBytes(uuid));
                    updated = statement.executeUpdate();
                }
                if (updated == 0) {
                    try (PreparedStatement statement = connection.prepareStatement("""
                        INSERT INTO cct_nickname_profiles(
                            player_uuid, enabled, nickname, display_rank, skin_name
                        ) VALUES (?, TRUE, ?, ?, ?)
                        """)) {
                        statement.setBytes(1, uuidBytes(uuid));
                        statement.setString(2, profile.nickname());
                        statement.setString(3, profile.displayRank());
                        statement.setString(4, profile.skinName());
                        statement.executeUpdate();
                    }
                }
                audit(connection, uuid, "ENABLE", profile);
                connection.commit();
            } catch (SQLIntegrityConstraintViolationException | DuplicateNicknameException duplicate) {
                connection.rollback();
                throw new DuplicateNicknameException();
            } catch (NickLimitException limit) {
                connection.rollback();
                throw limit;
            } catch (SQLException failure) {
                connection.rollback();
                throw failure;
            }
        } catch (SQLException exception) {
            if ("23000".equals(exception.getSQLState())) throw new DuplicateNicknameException();
            throw new IllegalStateException("Unable to save nickname", exception);
        }
    }

    private int dailyChanges(Connection connection, UUID uuid) throws SQLException {
        Instant start = LocalDate.now(SHANGHAI).atStartOfDay(SHANGHAI).toInstant();
        try (PreparedStatement statement = connection.prepareStatement("""
            SELECT COUNT(*) FROM cct_nickname_audit
            WHERE player_uuid = ? AND action = 'ENABLE' AND created_at >= ?
            """)) {
            statement.setBytes(1, uuidBytes(uuid));
            statement.setTimestamp(2, Timestamp.from(start));
            try (ResultSet result = statement.executeQuery()) {
                result.next();
                return result.getInt(1);
            }
        }
    }

    private boolean registeredNameExists(Connection connection, UUID uuid, String nickname)
        throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
            SELECT 1 FROM cct_players
            WHERE normalized_name = LOWER(?) AND player_uuid <> ? LIMIT 1
            """)) {
            statement.setString(1, nickname);
            statement.setBytes(2, uuidBytes(uuid));
            try (ResultSet result = statement.executeQuery()) {
                return result.next();
            }
        }
    }

    private void persistDisabled(UUID uuid) {
        try (Connection connection = requireDatabase().connection()) {
            connection.setAutoCommit(false);
            try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO cct_nickname_profiles(player_uuid, enabled, nickname)
                VALUES (?, FALSE, NULL)
                ON DUPLICATE KEY UPDATE enabled = FALSE, nickname = NULL,
                    display_rank = NULL, skin_name = NULL
                """)) {
                statement.setBytes(1, uuidBytes(uuid));
                statement.executeUpdate();
                audit(connection, uuid, "DISABLE", null);
                connection.commit();
            } catch (SQLException failure) {
                connection.rollback();
                throw failure;
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("Unable to disable nickname", exception);
        }
    }

    private void audit(Connection connection, UUID uuid, String action, NickProfile profile)
        throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
            INSERT INTO cct_nickname_audit(
                audit_id, player_uuid, action, nickname, display_rank, skin_name, server_id
            ) VALUES (?, ?, ?, ?, ?, ?, ?)
            """)) {
            statement.setBytes(1, uuidBytes(UUID.randomUUID()));
            statement.setBytes(2, uuidBytes(uuid));
            statement.setString(3, action);
            statement.setString(4, profile == null ? null : profile.nickname());
            statement.setString(5, profile == null ? null : profile.displayRank());
            statement.setString(6, profile == null ? null : profile.skinName());
            statement.setString(7, serverId);
            statement.executeUpdate();
        }
    }

    private boolean isLoginServer() {
        return serverId.equalsIgnoreCase("login") || serverId.toLowerCase(Locale.ROOT).startsWith("login-");
    }

    private void applyVisuals(Player player, NickProfile profile) {
        profiles.resolve(player, profile.skinName()).whenComplete((texture, failure) -> main(() -> {
            if (!player.isOnline() || active.get(player.getUniqueId()) != profile) return;
            if (failure != null) {
                player.sendMessage(messages.component(skinError(failure)));
                applyVisuals(player, profile, profiles.originalTexture(player));
            } else {
                applyVisuals(player, profile, texture);
            }
        }));
    }

    private void applyVisuals(Player player, NickProfile profile, Optional<ProfileProperty> texture) {
        Component identity = titles.rankIdentity(profile.displayRank(), profile.nickname());
        player.displayName(identity);
        player.playerListName(identity);
        synchronizeTab(player, profile, texture.orElse(null), 0);
        // Velocity dispatches the plugin message independently of subsequent gameplay packets.
        plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
            if (!player.isOnline() || active.get(player.getUniqueId()) != profile) return;
            profiles.apply(player, texture);
            synchronizeTab(player, profile, texture.orElse(null), 0);
        }, 3L);
    }

    private void restoreVisuals(Player player) {
        tabIntegration.restore(player);
        plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
            if (player.isOnline() && !anonymous(player)) profiles.restore(player);
        }, 3L);
        player.displayName(Component.text(player.getName()));
        player.playerListName(null);
        if (titleService != null) titleService.refreshPlayer(player);
    }

    private void synchronizeTab(Player player, NickProfile profile, ProfileProperty texture, int attempt) {
        if (!player.isOnline() || profile != active.get(player.getUniqueId())) return;
        boolean applied = tabIntegration.applyNickname(
            player, profile.nickname(), titles.prefixLegacy(profile.displayRank()),
            titles.suffixLegacy(profile.displayRank()), PaperTitleService.weight(profile.displayRank()), texture
        );
        if (!applied && attempt < 10) {
            plugin.getServer().getScheduler().runTaskLater(
                plugin, () -> synchronizeTab(player, profile, texture, attempt + 1), 10L
            );
        }
    }

    private NickDraft newDraft(Player player) {
        NickSettings settings = settings();
        NickProfile current = active.get(player.getUniqueId());
        if (current != null) {
            return new NickDraft(current.nickname(), current.displayRank(), current.skinName());
        }
        return new NickDraft(randomNickname(settings, ""), settings.ranks().getFirst(), PaperNicknameProfiles.REAL);
    }

    private NickSettings settings() {
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(
            new java.io.File(plugin.getDataFolder(), "menus/nickname.yml")
        );
        List<String> prefixes = validParts(yaml.getStringList("settings.name-prefixes"));
        List<String> suffixes = validParts(yaml.getStringList("settings.name-suffixes"));
        List<String> ranks = yaml.getStringList("settings.rank-options").stream()
            .map(PaperNicknameService::sanitizeRank).distinct().toList();
        List<String> skins = validParts(yaml.getStringList("settings.random-skins"));
        return new NickSettings(
            prefixes.isEmpty() ? List.of("Sky", "Nova", "Pixel", "Craft") : prefixes,
            suffixes.isEmpty() ? List.of("Fox", "Wolf", "Star", "Cloud") : suffixes,
            ranks.isEmpty() ? List.of("default", "vip", "vipp", "mvp", "mvpp") : ranks,
            skins.isEmpty() ? List.of("Steve", "Alex", "Notch", "jeb_") : skins,
            Math.max(1, yaml.getInt("settings.max-name-changes-per-day", 6))
        );
    }

    private static List<String> validParts(List<String> input) {
        List<String> result = new ArrayList<>();
        for (String value : input) {
            String part = value.replaceAll("[^A-Za-z0-9_]", "");
            if (!part.isBlank() && part.length() <= 16) result.add(part);
        }
        return List.copyOf(result);
    }

    private static String randomNickname(NickSettings settings, String previous) {
        for (int attempt = 0; attempt < 20; attempt++) {
            String value = pick(settings.prefixes()) + pick(settings.suffixes())
                + ThreadLocalRandom.current().nextInt(10, 100);
            if (value.length() <= 16 && !value.equalsIgnoreCase(previous)) return value;
        }
        return "CCT" + ThreadLocalRandom.current().nextInt(100000, 999999);
    }

    private void openBook(Player player, Component page) {
        player.openBook(Book.book(
            messages.component("nickname.book.title"),
            Component.text("CCTStudio"),
            List.of(page)
        ));
    }

    private static Component button(String label, String command) {
        return LEGACY.deserialize(label)
            .decoration(TextDecoration.ITALIC, false)
            .clickEvent(ClickEvent.runCommand(command))
            .hoverEvent(HoverEvent.showText(Component.text(command, NamedTextColor.GRAY)));
    }

    private static String rankLabel(String rank) {
        return switch (rank) {
            case "vip" -> "&a[VIP]";
            case "vipp" -> "&a[VIP&e+&a]";
            case "mvp" -> "&b[MVP]";
            case "mvpp" -> "&6[MVP&e+&6]";
            default -> "&7[默认]";
        };
    }

    private static String pick(List<String> values) {
        return values.get(ThreadLocalRandom.current().nextInt(values.size()));
    }

    private static String sanitizeRank(String value) {
        String normalized = value == null ? "default" : value.toLowerCase(Locale.ROOT).trim()
            .replace("vip+", "vipp").replace("mvp+", "mvpp")
            .replace("vip_plus", "vipp").replace("mvp_plus", "mvpp");
        return switch (normalized) {
            case "vip", "vipp", "mvp", "mvpp" -> normalized;
            default -> "default";
        };
    }

    private static String requestedRank(String value) {
        if (value == null) return null;
        return switch (value.toLowerCase(Locale.ROOT).trim()) {
            case "default" -> "default";
            case "vip" -> "vip";
            case "vip+", "vipp", "vip_plus" -> "vipp";
            case "mvp" -> "mvp";
            case "mvp+", "mvpp", "mvp_plus" -> "mvpp";
            default -> null;
        };
    }

    private static String sanitizeSkin(String value) {
        if (PaperNicknameProfiles.REAL.equals(value) || PaperNicknameProfiles.isPresetSelection(value)) return value;
        String normalized = value == null ? "Steve" : value.replaceAll("[^A-Za-z0-9_]", "");
        return normalized.isBlank() || normalized.length() > 16 ? "Steve" : normalized;
    }

    private DatabaseAccess database() {
        return providers.find(DatabaseProvider.KEY).orElse(null);
    }

    private DatabaseAccess requireDatabase() {
        DatabaseAccess database = database();
        if (database == null) throw new IllegalStateException("CCTSystem database is unavailable");
        return database;
    }

    private void main(Runnable action) {
        platformTasks.callMain(() -> {
            action.run();
            return null;
        });
    }

    private static byte[] uuidBytes(UUID uuid) {
        return ByteBuffer.allocate(16)
            .putLong(uuid.getMostSignificantBits())
            .putLong(uuid.getLeastSignificantBits())
            .array();
    }

    private static String skinError(Throwable failure) {
        return unwrap(failure) instanceof NicknameSkinLookup.Failure error
            ? "nickname.skin-" + error.reason : "nickname.skin-unavailable";
    }

    private static Throwable unwrap(Throwable throwable) {
        return throwable instanceof java.util.concurrent.CompletionException
            && throwable.getCause() != null ? throwable.getCause() : throwable;
    }

    record NickProfile(String nickname, String displayRank, String skinName) { }

    private record NickDraft(String nickname, String displayRank, String skinName) {
        NickDraft withNickname(String value) { return new NickDraft(value, displayRank, skinName); }
        NickDraft withRank(String value) { return new NickDraft(nickname, value, skinName); }
        NickDraft withSkin(String value) { return new NickDraft(nickname, displayRank, value); }
    }

    private record NickSettings(
        List<String> prefixes,
        List<String> suffixes,
        List<String> ranks,
        List<String> randomSkins,
        int dailyLimit
    ) { }

    private enum InputKind { NAME, SKIN }

    private record ChatInput(InputKind kind, AtomicBoolean processing) { }

    private enum NickStep { RANK, SKIN, NAME }

    private static final class DuplicateNicknameException extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    private static final class NickLimitException extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }
}
