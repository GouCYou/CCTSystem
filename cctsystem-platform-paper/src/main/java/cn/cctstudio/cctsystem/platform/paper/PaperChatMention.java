package cn.cctstudio.cctsystem.platform.paper;

import cn.cctstudio.cctsystem.core.concurrent.PlatformTaskExecutor;
import cn.cctstudio.cctsystem.bridge.NetworkMention;
import cn.cctstudio.cctsystem.core.filter.ReloadingChatFilter;
import cn.cctstudio.cctsystem.core.logging.CctLogger;
import cn.cctstudio.cctsystem.core.provider.ProviderRegistry;
import cn.cctstudio.cctsystem.identity.UuidBinary;
import cn.cctstudio.cctsystem.storage.mysql.DatabaseProvider;
import io.papermc.paper.event.player.AsyncChatEvent;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.regex.Matcher;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Material;
import org.bukkit.Sound;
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
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;

/** Highlights @mentions of visible online players with per-player RGB gradients, sound, ActionBar, and Tab completion. */
final class PaperChatMention implements Listener {
    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.plainText();
    private static final long NOTIFY_COOLDOWN_MS = 3_000L;
    private static final int[] PRESET_SLOTS = {11, 12, 13, 14, 15, 20, 21, 22, 23, 24};
    private static final int BACK_SLOT = 31;
    private static final int CLOSE_SLOT = 35;
    private static final int MENU_SIZE = 36;

    private final JavaPlugin plugin;
    private final PaperNicknameService nicknames;
    private final PaperVanishService vanish;
    private final ProviderRegistry providers;
    private final PlatformTaskExecutor platformTasks;
    private final Executor blockingExecutor;
    private final CctLogger logger;
    private final Map<String, Long> notifyCooldowns = new ConcurrentHashMap<>();
    private final Map<UUID, Set<String>> syncedCompletions = new ConcurrentHashMap<>();
    private final Map<UUID, MentionColorPreset> playerColors = new ConcurrentHashMap<>();

    private final cn.cctstudio.cctsystem.core.config.MembershipConfig membership;

    private String requiredRank(MentionColorPreset preset) {
        return membership.mentionRank(preset.ordinal());
    }

    PaperChatMention(
        cn.cctstudio.cctsystem.core.config.MembershipConfig membership,
        JavaPlugin plugin,
        PaperNicknameService nicknames,
        PaperVanishService vanish,
        ProviderRegistry providers,
        PlatformTaskExecutor platformTasks,
        Executor blockingExecutor,
        CctLogger logger
    ) {
        this.membership = membership;
        this.plugin = plugin;
        this.nicknames = nicknames;
        this.vanish = vanish;
        this.providers = providers;
        this.platformTasks = platformTasks;
        this.blockingExecutor = blockingExecutor;
        this.logger = logger;
        for (Player online : plugin.getServer().getOnlinePlayers()) {
            loadPresetAsync(online.getUniqueId());
        }
        plugin.getServer().getScheduler().runTaskTimer(plugin, this::syncAllCompletions, 40L, 40L);
    }

    private boolean allowed(UUID id,MentionColorPreset preset){
        return preset==MentionColorPreset.defaultPreset()||RankGate.allows(nicknames.memberRank(id),requiredRank(preset));
    }
    MentionColorPreset presetOf(UUID uuid) {
        var chosen=playerColors.getOrDefault(uuid, MentionColorPreset.defaultPreset());
        return allowed(uuid,chosen)?chosen:MentionColorPreset.defaultPreset();
    }

    List<String> completions() {
        List<String> items = new ArrayList<>(MentionColorPreset.allKeys());
        items.add("list");
        items.add("reset");
        return List.copyOf(items);
    }

    void command(Player player, String[] args, Runnable backAction) {
        if (args.length == 0) {
            openMenu(player, backAction);
            return;
        }
        String arg = args[0].trim().toLowerCase(Locale.ROOT);
        if ("list".equals(arg)) {
            sendPresetList(player);
            return;
        }
        if ("reset".equals(arg) || "default".equals(arg)) {
            selectColor(player, MentionColorPreset.defaultPreset());
            return;
        }
        Optional<MentionColorPreset> matched = MentionColorPreset.fromKey(args[0]);
        if (matched.isPresent()) {
            selectColor(player, matched.get());
            return;
        }
        player.sendMessage(Component.text("未知的艾特配色：" + args[0], NamedTextColor.RED));
        sendPresetList(player);
    }

    void openMenu(Player player, Runnable backAction) {
        MentionColorHolder holder = new MentionColorHolder(backAction);
        holder.inventory = plugin.getServer().createInventory(
            holder,
            MENU_SIZE,
            Component.text("艾特配色", NamedTextColor.DARK_GRAY).decoration(TextDecoration.ITALIC, false)
        );
        renderMenu(player, holder);
        player.openInventory(holder.inventory);
    }

    private void renderMenu(Player player, MentionColorHolder holder) {
        Inventory inventory = holder.inventory;
        ItemStack filler = new ItemStack(Material.GRAY_STAINED_GLASS_PANE);
        ItemMeta fillerMeta = filler.getItemMeta();
        fillerMeta.displayName(Component.empty().decoration(TextDecoration.ITALIC, false));
        filler.setItemMeta(fillerMeta);
        for (int slot = 0; slot < MENU_SIZE; slot++) {
            inventory.setItem(slot, filler);
        }

        holder.presetsBySlot.clear();
        MentionColorPreset current = presetOf(player.getUniqueId());
        MentionColorPreset[] presets = MentionColorPreset.values();
        String mentionText = "@" + effectiveDisplayName(player);
        for (int i = 0; i < presets.length && i < PRESET_SLOTS.length; i++) {
            MentionColorPreset preset = presets[i];
            int slot = PRESET_SLOTS[i];
            holder.presetsBySlot.put(slot, preset);
            boolean selected = preset == current;

            Component title = preset.render(preset.displayName());
            if (preset == MentionColorPreset.defaultPreset()) {
                title = title.append(
                    Component.text(" (默认)", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false)
                );
            }
            List<Component> lore = new ArrayList<>();
            lore.add(CommunityMenus.text("&7预览效果  ").append(preset.render(mentionText)));
            if(preset!=MentionColorPreset.defaultPreset()){
                lore.add(CommunityMenus.text("&7需要 "+RankGate.label(requiredRank(preset))+" &7！"));
            }
            lore.add(CommunityMenus.text(""));
            lore.add(CommunityMenus.text(selected?"&a当前正在使用":
                allowed(player.getUniqueId(),preset)?"&e点击切换为此配色":"&c暂未解锁"));
            ItemStack item = new ItemStack(preset.icon());
            ItemMeta meta = item.getItemMeta();
            meta.displayName(title.decoration(TextDecoration.ITALIC, false));
            meta.lore(lore);
            if (selected) {
                meta.setEnchantmentGlintOverride(true);
            }
            item.setItemMeta(meta);
            inventory.setItem(slot, item);
        }

        if (holder.backAction != null) {
            inventory.setItem(BACK_SLOT, simpleButton(Material.ARROW, Component.text("返回", NamedTextColor.GRAY)));
        }
        inventory.setItem(CLOSE_SLOT, simpleButton(Material.BARRIER, Component.text("关闭", NamedTextColor.RED)));
    }

    private static ItemStack simpleButton(Material material, Component name) {
        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();
        meta.displayName(name.decoration(TextDecoration.ITALIC, false));
        item.setItemMeta(meta);
        return item;
    }

    @EventHandler
    public void onInventoryClick(InventoryClickEvent event) {
        if (!(event.getInventory().getHolder(false) instanceof MentionColorHolder holder)) {
            return;
        }
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player)
            || event.getClickedInventory() != event.getView().getTopInventory()) {
            return;
        }
        int slot = event.getRawSlot();
        MentionColorPreset preset = holder.presetsBySlot.get(slot);
        if (preset != null) {
            selectColor(player, preset);
            renderMenu(player, holder);
            return;
        }
        if (slot == BACK_SLOT && holder.backAction != null) {
            holder.backAction.run();
            return;
        }
        if (slot == CLOSE_SLOT) {
            player.closeInventory();
        }
    }

    @EventHandler
    public void onInventoryDrag(InventoryDragEvent event) {
        if (event.getInventory().getHolder(false) instanceof MentionColorHolder) {
            event.setCancelled(true);
        }
    }

    void selectColor(Player player, MentionColorPreset preset) {
        UUID uuid = player.getUniqueId();
        if(!allowed(uuid,preset)){
            player.sendMessage(CommunityMenus.text("&c需要 "+RankGate.label(requiredRank(preset))+" &c及以上才能使用此艾特配色！"));
            return;
        }
        playerColors.put(uuid, preset);
        savePresetAsync(uuid, preset);
        player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 0.7f, 1.2f);
        player.sendMessage(
            Component.text("已切换你的艾特配色为 ", NamedTextColor.GREEN)
                .append(preset.render(preset.displayName()))
                .append(Component.text("（预览：", NamedTextColor.GRAY))
                .append(preset.render("@" + effectiveDisplayName(player)))
                .append(Component.text("）", NamedTextColor.GRAY))
        );
    }

    private void sendPresetList(Player player) {
        MentionColorPreset current = presetOf(player.getUniqueId());
        player.sendMessage(Component.text("艾特配色", NamedTextColor.GOLD));
        for (MentionColorPreset preset : MentionColorPreset.values()) {
            TextComponent.Builder line = Component.text()
                .append(Component.text("  • ", NamedTextColor.DARK_GRAY))
                .append(preset.render(preset.displayName()))
                .append(Component.text(" (" + preset.key() + ")", NamedTextColor.GRAY));
            if (preset == current) {
                line.append(Component.text(" [当前]", NamedTextColor.GREEN));
            }
            player.sendMessage(line.build());
        }
    }

    private void loadPresetAsync(UUID uuid) {
        var database = providers.find(DatabaseProvider.KEY);
        if (database.isEmpty()) {
            return;
        }
        try {
            blockingExecutor.execute(() -> {
                try (Connection connection = database.get().connection();
                     PreparedStatement query = connection.prepareStatement(
                         "SELECT color_key FROM cct_mention_colors WHERE player_uuid = ?"
                     )) {
                    query.setBytes(1, UuidBinary.encode(uuid));
                    try (ResultSet rs = query.executeQuery()) {
                        if (!rs.next()) {
                            return;
                        }
                        Optional<MentionColorPreset> loaded = MentionColorPreset.fromKey(rs.getString(1));
                        loaded.ifPresent(preset -> platformTasks.callMain(() -> {
                            Player player = plugin.getServer().getPlayer(uuid);
                            if (player != null && player.isOnline()) {
                                playerColors.put(uuid, preset);
                            }
                            return null;
                        }));
                    }
                } catch (Exception exception) {
                    logger.warn("Unable to load mention color for " + uuid, exception);
                }
            });
        } catch (RuntimeException exception) {
            logger.warn("Unable to schedule mention color load", exception);
        }
    }

    private void savePresetAsync(UUID uuid, MentionColorPreset preset) {
        var database = providers.find(DatabaseProvider.KEY);
        if (database.isEmpty()) {
            return;
        }
        try {
            blockingExecutor.execute(() -> {
                try (Connection connection = database.get().connection();
                     PreparedStatement upsert = connection.prepareStatement("""
                         INSERT INTO cct_mention_colors (player_uuid, color_key)
                         VALUES (?, ?)
                         ON DUPLICATE KEY UPDATE color_key = VALUES(color_key)
                         """)) {
                    upsert.setBytes(1, UuidBinary.encode(uuid));
                    upsert.setString(2, preset.key());
                    upsert.executeUpdate();
                } catch (Exception exception) {
                    logger.warn("Unable to save mention color for " + uuid, exception);
                }
            });
        } catch (RuntimeException exception) {
            logger.warn("Unable to schedule mention color save", exception);
        }
    }

    static boolean canMentionAll(Player player) {
        return player != null
            && (player.hasPermission("cctsystem.admin") || player.hasPermission("cctsystem.mention.all"));
    }

    Map<String, String> visibleMentionNames(Player viewer) {
        boolean canSeeVanished = viewer.hasPermission("cctsystem.vanish.see");
        Map<String, String> visibleNames = new LinkedHashMap<>();
        for (Player candidate : plugin.getServer().getOnlinePlayers()) {
            if (!canSeeVanished && vanish.isVanished(candidate.getUniqueId())) {
                continue;
            }
            String displayName = effectiveDisplayName(candidate);
            visibleNames.putIfAbsent(displayName.toLowerCase(Locale.ROOT), displayName);
        }
        if (canMentionAll(viewer)) {
            visibleNames.putIfAbsent(NetworkMention.ALL_TOKEN_TEXT, NetworkMention.ALL_TOKEN_TEXT);
        }
        return visibleNames;
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onChat(AsyncChatEvent event) {
        Player sender = event.getPlayer();
        String raw = PLAIN.serialize(event.message());
        if (raw.indexOf('@') < 0) {
            return;
        }
        boolean canSeeVanished = sender.hasPermission("cctsystem.vanish.see");
        boolean allowMentionAll = canMentionAll(sender);
        Map<String, Player> visiblePlayers = new LinkedHashMap<>();
        Map<String, String> visibleNames = new LinkedHashMap<>();
        Map<String, MentionColorPreset> visiblePresets = new LinkedHashMap<>();
        for (Player candidate : plugin.getServer().getOnlinePlayers()) {
            if (!canSeeVanished && vanish.isVanished(candidate.getUniqueId())) {
                continue;
            }
            String displayName = effectiveDisplayName(candidate);
            String key = displayName.toLowerCase(Locale.ROOT);
            visiblePlayers.putIfAbsent(key, candidate);
            visibleNames.putIfAbsent(key, displayName);
            visiblePresets.putIfAbsent(key, presetOf(candidate.getUniqueId()));
        }
        if (visibleNames.isEmpty() && !allowMentionAll) {
            return;
        }

        MentionColorPreset senderPreset = presetOf(sender.getUniqueId());
        MentionResult result = formatMentions(raw, visibleNames, visiblePresets, allowMentionAll, senderPreset);
        if (!result.matched()) {
            return;
        }
        if (plugin.getServer().getPluginManager().isPluginEnabled("ChatFormatter")) {
            // ChatFormatter 1.3.5 serializes event.message() to legacy colors and applies
            // sender permissions. Keep user input untouched and decorate the final output.
            var renderer = event.renderer();
            Map<String, Component> highlights = new HashMap<>();
            for (String key : result.mentionedKeys()) {
                highlights.put(key, gradient("@" + visibleNames.get(key), visiblePresets.get(key)));
            }
            if (result.mentionedAll()) {
                highlights.put(NetworkMention.ALL_TOKEN_TEXT, gradient(NetworkMention.ALL_MENTION, senderPreset));
            }
            event.renderer((source, display, message, viewer) ->
                highlightRendered(renderer.render(source, display, message, viewer), highlights));
        } else {
            event.message(result.component());
        }

        String senderName = effectiveDisplayName(sender);
        UUID senderUuid = sender.getUniqueId();
        long now = System.currentTimeMillis();
        Set<Player> targets = new LinkedHashSet<>();
        if (result.mentionedAll()) {
            for (Player target : plugin.getServer().getOnlinePlayers()) {
                if (target.getUniqueId().equals(senderUuid)) {
                    continue;
                }
                String cooldownKey = senderUuid + ":" + target.getUniqueId();
                Long last = notifyCooldowns.get(cooldownKey);
                if (last != null && now - last < NOTIFY_COOLDOWN_MS) {
                    continue;
                }
                notifyCooldowns.put(cooldownKey, now);
                targets.add(target);
            }
        } else {
            for (String key : result.mentionedKeys()) {
                Player target = visiblePlayers.get(key);
                if (target == null || target.getUniqueId().equals(senderUuid)) {
                    continue;
                }
                String cooldownKey = senderUuid + ":" + target.getUniqueId();
                Long last = notifyCooldowns.get(cooldownKey);
                if (last != null && now - last < NOTIFY_COOLDOWN_MS) {
                    continue;
                }
                notifyCooldowns.put(cooldownKey, now);
                targets.add(target);
            }
        }
        if (targets.isEmpty()) {
            return;
        }
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            for (Player target : targets) {
                if (!target.isOnline()) {
                    continue;
                }
                notifyMention(target, senderName);
            }
        });
    }

    private void notifyMention(Player target, String senderName) {
        target.playSound(target.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.9f, 1.2f);
        target.sendActionBar(buildActionBar(senderName, presetOf(target.getUniqueId())));
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        loadPresetAsync(event.getPlayer().getUniqueId());
        syncAllCompletions();
        plugin.getServer().getScheduler().runTaskLater(plugin, this::syncAllCompletions, 20L);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID quittingId = event.getPlayer().getUniqueId();
        playerColors.remove(quittingId);
        syncedCompletions.remove(quittingId);
        String uuid = quittingId.toString();
        notifyCooldowns.keySet().removeIf(key -> key.startsWith(uuid + ":") || key.endsWith(":" + uuid));
        plugin.getServer().getScheduler().runTaskLater(plugin, this::syncAllCompletions, 1L);
    }

    private void syncAllCompletions() {
        var online = plugin.getServer().getOnlinePlayers();
        if (online.isEmpty()) {
            syncedCompletions.clear();
            return;
        }
        Set<String> publicMentions = new HashSet<>();
        Set<String> staffMentions = new HashSet<>();
        for (Player candidate : online) {
            String mention = "@" + effectiveDisplayName(candidate);
            staffMentions.add(mention);
            if (!vanish.isVanished(candidate.getUniqueId())) {
                publicMentions.add(mention);
            }
        }
        for (Player viewer : online) {
            Set<String> desired = new HashSet<>(viewer.hasPermission("cctsystem.vanish.see") ? staffMentions : publicMentions);
            if (canMentionAll(viewer)) {
                desired.add(NetworkMention.ALL_MENTION);
            }
            Set<String> current = syncedCompletions.computeIfAbsent(viewer.getUniqueId(), ignored -> new HashSet<>());
            if (desired.equals(current)) {
                continue;
            }
            List<String> toRemove = new ArrayList<>();
            for (String existing : current) {
                if (!desired.contains(existing)) {
                    toRemove.add(existing);
                }
            }
            List<String> toAdd = new ArrayList<>();
            for (String target : desired) {
                if (!current.contains(target)) {
                    toAdd.add(target);
                }
            }
            if (!toRemove.isEmpty()) {
                viewer.removeCustomChatCompletions(toRemove);
                current.removeAll(toRemove);
            }
            if (!toAdd.isEmpty()) {
                viewer.addCustomChatCompletions(toAdd);
                current.addAll(toAdd);
            }
        }
    }

    private String effectiveDisplayName(Player player) {
        String displayName = nicknames.displayName(player);
        return (displayName == null || displayName.isBlank()) ? player.getName() : displayName;
    }

    static ReloadingChatFilter.Result filterPreservingMentions(
        String raw,
        Map<String, String> onlineNamesByLower,
        Function<String, ReloadingChatFilter.Result> analyzer
    ) {
        if (raw == null || raw.isEmpty() || raw.indexOf('@') < 0 || onlineNamesByLower.isEmpty()) {
            return analyzer.apply(raw);
        }
        Matcher matcher = NetworkMention.TOKEN_WITH_ALL.matcher(raw);
        StringBuilder rebuilt = new StringBuilder(raw.length());
        List<String> matchedWords = new ArrayList<>();
        int lastEnd = 0;
        boolean foundMention = false;
        while (matcher.find()) {
            String token = matcher.group(1);
            if (!onlineNamesByLower.containsKey(token.toLowerCase(Locale.ROOT))) {
                continue;
            }
            foundMention = true;
            if (matcher.start() > lastEnd) {
                ReloadingChatFilter.Result part = analyzer.apply(raw.substring(lastEnd, matcher.start()));
                rebuilt.append(part.filtered());
                matchedWords.addAll(part.matchedWords());
            }
            rebuilt.append(raw, matcher.start(), matcher.end());
            lastEnd = matcher.end();
        }
        if (!foundMention) {
            return analyzer.apply(raw);
        }
        if (lastEnd < raw.length()) {
            ReloadingChatFilter.Result tail = analyzer.apply(raw.substring(lastEnd));
            rebuilt.append(tail.filtered());
            matchedWords.addAll(tail.matchedWords());
        }
        return new ReloadingChatFilter.Result(rebuilt.toString(), List.copyOf(matchedWords));
    }

    static Component highlightRendered(Component formatted, Map<String, Component> highlights) {
        return formatted.replaceText(config -> config.match(NetworkMention.TOKEN_WITH_ALL)
            .replacement((match, original) -> {
                Component highlight = highlights.get(match.group(1).toLowerCase(Locale.ROOT));
                return highlight == null ? original.build() : highlight;
            }));
    }

    static MentionResult formatMentions(String raw, Map<String, String> onlineNamesByLower) {
        return formatMentions(raw, onlineNamesByLower, Map.of(), false, MentionColorPreset.defaultPreset());
    }

    static MentionResult formatMentions(
        String raw,
        Map<String, String> onlineNamesByLower,
        Map<String, MentionColorPreset> presetsByLower
    ) {
        return formatMentions(raw, onlineNamesByLower, presetsByLower, false, MentionColorPreset.defaultPreset());
    }

    static MentionResult formatMentions(
        String raw,
        Map<String, String> onlineNamesByLower,
        Map<String, MentionColorPreset> presetsByLower,
        boolean allowMentionAll,
        MentionColorPreset allPreset
    ) {
        Matcher matcher = NetworkMention.TOKEN_WITH_ALL.matcher(raw);
        TextComponent.Builder builder = Component.text();
        Set<String> mentionedKeys = new LinkedHashSet<>();
        int lastEnd = 0;
        boolean matched = false;
        boolean mentionedAll = false;
        while (matcher.find()) {
            String token = matcher.group(1);
            if (NetworkMention.isAllMention(token)) {
                if (!allowMentionAll) {
                    continue;
                }
                if (matcher.start() > lastEnd) {
                    builder.append(Component.text(raw.substring(lastEnd, matcher.start())));
                }
                builder.append(gradient(NetworkMention.ALL_MENTION, allPreset));
                mentionedAll = true;
                lastEnd = matcher.end();
                matched = true;
                continue;
            }
            String key = token.toLowerCase(Locale.ROOT);
            String canonicalName = onlineNamesByLower.get(key);
            if (canonicalName == null) {
                continue;
            }
            if (matcher.start() > lastEnd) {
                builder.append(Component.text(raw.substring(lastEnd, matcher.start())));
            }
            MentionColorPreset preset = presetsByLower.getOrDefault(key, MentionColorPreset.defaultPreset());
            builder.append(gradient("@" + canonicalName, preset));
            mentionedKeys.add(key);
            lastEnd = matcher.end();
            matched = true;
        }
        if (!matched) {
            return new MentionResult(false, Component.text(raw), Set.of(), false);
        }
        if (lastEnd < raw.length()) {
            builder.append(Component.text(raw.substring(lastEnd)));
        }
        return new MentionResult(true, builder.build(), mentionedKeys, mentionedAll);
    }

    static Component buildActionBar(String senderName) {
        return buildActionBar(senderName, MentionColorPreset.defaultPreset());
    }

    static Component buildActionBar(String senderName, MentionColorPreset preset) {
        return NetworkMention.actionBar(senderName, preset.startRgb(), preset.endRgb());
    }

    static Component gradient(String text, MentionColorPreset preset) {
        return (preset == null ? MentionColorPreset.defaultPreset() : preset).render(text);
    }

    private static final class MentionColorHolder implements InventoryHolder {
        private final Runnable backAction;
        private final Map<Integer, MentionColorPreset> presetsBySlot = new HashMap<>();
        private Inventory inventory;

        private MentionColorHolder(Runnable backAction) {
            this.backAction = backAction;
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }

    record MentionResult(boolean matched, Component component, Set<String> mentionedKeys, boolean mentionedAll) {}
}
