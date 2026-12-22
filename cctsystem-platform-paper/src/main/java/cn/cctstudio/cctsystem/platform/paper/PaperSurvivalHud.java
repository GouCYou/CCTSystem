package cn.cctstudio.cctsystem.platform.paper;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.ShadowColor;
import net.kyori.adventure.text.format.Style;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerResourcePackStatusEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

final class PaperSurvivalHud implements Listener, AutoCloseable {
    private static final String DEFAULT_WORLD_PLACEHOLDER = "%cctstudio_world_display%";
    private static final LegacyComponentSerializer LEGACY_SECTION =
        LegacyComponentSerializer.builder().character('§').hexColors().build();
    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.plainText();
    private static final Key TEXT_FONT = Key.key("nameplates", "yunmeng_hud_text");
    private static final Key HUD_FONT = Key.key("nameplates", "yunmeng_hud");
    private static final TextColor CLOCK_COLOR = TextColor.color(0xFFD700);
    private static final TextColor WORLD_COLOR = TextColor.color(0x55FFFF);
    private static final TextColor WEATHER_COLOR = TextColor.color(0xF2F2D9);
    private static final TextColor WHITE = TextColor.color(0xFFFFFF);
    private static final int PANEL_PADDING = 2;
    private static final int ICON_GAP = 3;
    private static final int PANEL_GAP = 9;
    private static final int OFFSET_ORIGIN = 0xE500;
    private static final int MAX_OFFSET = 128;
    // Default Minecraft bitmap advances from ASCII space through tilde.
    private static final int[] ASCII_ADVANCES = {
        4, 2, 4, 6, 6, 6, 6, 2, 4, 4, 4, 6, 2, 6, 2, 6,
        6, 6, 6, 6, 6, 6, 6, 6, 6, 6, 2, 2, 5, 6, 5, 6,
        7, 6, 6, 6, 6, 6, 6, 6, 6, 4, 6, 6, 6, 6, 6, 6,
        6, 6, 6, 6, 6, 6, 6, 6, 6, 6, 6, 4, 6, 4, 6, 6,
        3, 6, 6, 6, 6, 6, 5, 6, 6, 2, 6, 5, 3, 6, 6, 6,
        6, 6, 6, 6, 4, 6, 6, 6, 6, 6, 6, 4, 2, 4, 7
    };

    private final JavaPlugin plugin;
    private final UUID packId;
    private final PaperSurvivalShortcutListener shortcut;
    private final String shortcutLabel;
    private final String unavailableWeather;
    private final String worldPlaceholder;
    private final Method placeholderMethod;
    private final Map<String, String> worldNames = new HashMap<>();
    private final Map<UUID, PlayerBar> bars = new HashMap<>();
    private final BukkitTask refreshTask;

    PaperSurvivalHud(JavaPlugin plugin, ConfigurationSection config, UUID packId, PaperSurvivalShortcutListener shortcut) {
        this.plugin = plugin;
        this.packId = packId;
        this.shortcut = shortcut;
        shortcutLabel = config.getString("shortcut-label", "Shift+F");
        unavailableWeather = config.getString("unavailable-weather", "—");
        String configuredPlaceholder = config.getString("world-placeholder", DEFAULT_WORLD_PLACEHOLDER);
        worldPlaceholder = configuredPlaceholder == null ? "" : configuredPlaceholder.trim();
        placeholderMethod = placeholderMethod();
        ConfigurationSection names = config.getConfigurationSection("world-names");
        if (names != null) {
            names.getValues(false).forEach((name, value) -> {
                if (value instanceof String label && !label.isBlank()) worldNames.put(name, label);
            });
        }
        long interval = Math.max(1L, config.getLong("refresh-ticks", 20L));
        refreshTask = plugin.getServer().getScheduler().runTaskTimer(plugin, this::refreshAll, interval, interval);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onJoin(PlayerJoinEvent event) {
        // Paper records the server pack result during login, before play-phase pack events.
        if (event.getPlayer().hasResourcePack()) show(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPackStatus(PlayerResourcePackStatusEvent event) {
        if (!packId.equals(event.getID())) return;
        Player player = event.getPlayer();
        switch (event.getStatus()) {
            case SUCCESSFULLY_LOADED -> show(player);
            case ACCEPTED, DOWNLOADED -> { }
            default -> hide(player);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        PlayerBar bar = bars.get(event.getPlayer().getUniqueId());
        if (bar != null) refresh(bar);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        hide(event.getPlayer());
    }

    @Override
    public void close() {
        refreshTask.cancel();
        for (PlayerBar bar : bars.values()) bar.player.hideBossBar(bar.bossBar);
        bars.clear();
    }

    private void show(Player player) {
        if (!player.isOnline()) return;
        PlayerBar existing = bars.get(player.getUniqueId());
        if (existing != null) {
            refresh(existing);
            return;
        }
        Status status = status(player);
        // This color already used transparent sprites in the Survival resource pack.
        BossBar bossBar = BossBar.bossBar(title(status), 0.0f, BossBar.Color.YELLOW, BossBar.Overlay.PROGRESS);
        bars.put(player.getUniqueId(), new PlayerBar(player, bossBar, status));
        showFirst(player, player.activeBossBars(), bossBar);
    }

    static void showFirst(net.kyori.adventure.audience.Audience player, Iterable<? extends BossBar> active, BossBar hud) {
        // A resource pack may finish after the competition plugin has already shown its bar.
        // Snapshot the live view once. Name changes and subsequent refreshes keep the same HUD.
        var previous = new java.util.ArrayList<BossBar>();
        active.forEach(previous::add);
        player.showBossBar(hud);
        for (BossBar bar : previous) {
            if (bar == hud) continue;
            player.hideBossBar(bar);
            player.showBossBar(bar);
        }
    }

    private void hide(Player player) {
        PlayerBar bar = bars.remove(player.getUniqueId());
        if (bar != null) bar.player.hideBossBar(bar.bossBar);
    }

    private void refreshAll() {
        bars.values().forEach(this::refresh);
    }

    private void refresh(PlayerBar bar) {
        Status status = status(bar.player);
        if (status.equals(bar.status)) return;
        bar.status = status;
        bar.bossBar.name(title(status));
    }

    private Status status(Player player) {
        World world = player.getWorld();
        String dimension = resolveDimension(player, world);
        String weather = world.getEnvironment() == World.Environment.NORMAL
            ? weather(world.hasStorm(), world.isThundering()) : unavailableWeather;
        String key = shortcut.isEnabled(player) ? shortcutLabel : "已关闭";
        return new Status(WorldHudFormatting.formatWorldTime(world.getTime()), dimension, weather, key);
    }

    private String resolveDimension(Player player, World world) {
        String override = worldNames.get(world.getName());
        if (override != null) return override;
        String placeholder = resolveWorldPlaceholder(player);
        if (placeholder != null) return placeholder;
        return defaultDimensionName(world);
    }

    private String resolveWorldPlaceholder(Player player) {
        if (worldPlaceholder.isEmpty() || placeholderMethod == null) return null;
        if (!plugin.getServer().getPluginManager().isPluginEnabled("PlaceholderAPI")) return null;
        try {
            Object value = placeholderMethod.invoke(null, player, worldPlaceholder);
            if (value instanceof String resolved) {
                return normalizePlaceholderResult(worldPlaceholder, resolved);
            }
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
        return null;
    }

    static String normalizePlaceholderResult(String template, String resolved) {
        if (resolved == null) return null;
        String trimmed = resolved.trim();
        if (trimmed.isEmpty() || trimmed.equals(template)) return null;
        if (PLAIN.serialize(parseLabel(trimmed, WORLD_COLOR)).isBlank()) return null;
        return trimmed;
    }

    private static String defaultDimensionName(World world) {
        return switch (world.getEnvironment()) {
            case NORMAL -> "主世界";
            case NETHER -> "下界";
            case THE_END -> "末地";
            default -> world.getName();
        };
    }

    private static Method placeholderMethod() {
        try {
            return Class.forName("me.clip.placeholderapi.PlaceholderAPI")
                .getMethod("setPlaceholders", Player.class, String.class);
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    static String weather(boolean storm, boolean thunder) {
        if (thunder) return "雷雨 ⚡";
        return storm ? "雨天 ☂" : "晴天 ☀";
    }

    static String clockLabel(String time) {
        int hour = Integer.parseInt(time.substring(0, 2));
        if (hour >= 5 && hour < 12) return "早晨 ☀" + time;
        if (hour >= 12 && hour < 14) return "正午 ☀" + time;
        if (hour >= 14 && hour < 18) return "下午 ☀" + time;
        if (hour >= 18 && hour < 20) return "傍晚 ☀" + time;
        return "夜晚 ☽" + time;
    }

    static Component title(Status status) {
        return Component.text()
            .append(panel('\uB04D', 11, clockLabel(status.time()), CLOCK_COLOR, 76))
            .append(glyphs(offset(PANEL_GAP)))
            .append(panel('\uB050', 11, status.dimension(), WORLD_COLOR, 46))
            .append(glyphs(offset(PANEL_GAP)))
            .append(panel('\uB052', 11, status.weather(), WEATHER_COLOR, 50))
            .append(glyphs(offset(PANEL_GAP)))
            .append(panel('\uB051', 10, "菜单: " + status.shortcut(), WHITE, 77))
            .build();
    }

    private static Component panel(char icon, int iconAdvance, String label, TextColor color, int minimumWidth) {
        Component text = parseLabel(label, color);
        int foreground = iconAdvance + ICON_GAP + componentAdvance(text, false);
        int width = Math.max(minimumWidth, 2 * PANEL_PADDING + foreground);
        int inset = (width - foreground) / 2;
        return Component.text()
            .append(glyphs(background(width) + offset(inset - width)))
            .append(glyphs(icon + offset(ICON_GAP)))
            .append(text)
            .append(glyphs(offset(width - inset - foreground)))
            .build();
    }

    static Component parseLabel(String raw, TextColor defaultColor) {
        String normalized = translateAmpersandColorCodes(raw);
        Component parsed = normalized.indexOf('§') >= 0
            ? LEGACY_SECTION.deserialize(normalized)
            : Component.text(normalized);
        return parsed.applyFallbackStyle(Style.style(defaultColor).font(TEXT_FONT));
    }

    private static String translateAmpersandColorCodes(String input) {
        if (input.indexOf('&') < 0) return input;
        char[] chars = input.toCharArray();
        for (int i = 0; i < chars.length - 1; i++) {
            if (chars[i] != '&') continue;
            char next = chars[i + 1];
            if (isLegacyColorCode(next) || (next == '#' && i + 7 < chars.length && isHexColor(chars, i + 2))) {
                chars[i] = '§';
            }
        }
        return new String(chars);
    }

    private static boolean isLegacyColorCode(char c) {
        return (c >= '0' && c <= '9')
            || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')
            || (c >= 'k' && c <= 'o') || (c >= 'K' && c <= 'O')
            || c == 'r' || c == 'R' || c == 'x' || c == 'X';
    }

    private static boolean isHexColor(char[] chars, int start) {
        for (int i = start; i < start + 6; i++) {
            char c = chars[i];
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!hex) return false;
        }
        return true;
    }

    private static int componentAdvance(Component component, boolean inheritedBold) {
        TextDecoration.State boldState = component.decoration(TextDecoration.BOLD);
        boolean bold = boldState == TextDecoration.State.NOT_SET
            ? inheritedBold
            : boldState == TextDecoration.State.TRUE;
        int width = 0;
        if (component instanceof TextComponent text) {
            width += text.content().codePoints()
                .map(codePoint -> textAdvance(codePoint) + (bold && codePoint != ' ' ? 1 : 0))
                .sum();
        }
        for (Component child : component.children()) {
            width += componentAdvance(child, bold);
        }
        return width;
    }

    private static int textAdvance(int codePoint) {
        if (codePoint >= 32 && codePoint <= 126) return ASCII_ADVANCES[codePoint - 32];
        return switch (codePoint) {
            case '☂' -> 8;
            case '⚡' -> 6;
            default -> 9;
        };
    }

    static String background(int width) {
        StringBuilder tiles = new StringBuilder();
        appendTile(tiles, '\uB00B');
        int inside = width - 2;
        for (int exponent = 7; exponent >= 0; exponent--) {
            int pixels = 1 << exponent;
            while (inside >= pixels) {
                appendTile(tiles, (char) ('\uB00D' + exponent));
                inside -= pixels;
            }
        }
        appendTile(tiles, '\uB00C');
        return tiles.toString();
    }

    private static void appendTile(StringBuilder tiles, char pixelTile) {
        // The bitmap provider adds one pixel of advance to every slice.
        tiles.append(pixelTile).append((char) (OFFSET_ORIGIN - 1));
    }

    private static String offset(int pixels) {
        StringBuilder shifts = new StringBuilder();
        while (pixels != 0) {
            int step = Math.clamp(pixels, -MAX_OFFSET, MAX_OFFSET);
            shifts.append((char) (OFFSET_ORIGIN + step));
            pixels -= step;
        }
        return shifts.toString();
    }

    private static Component glyphs(String value) {
        return Component.text(value, WHITE).font(HUD_FONT).shadowColor(ShadowColor.none());
    }

    record Status(String time, String dimension, String weather, String shortcut) { }

    private static final class PlayerBar {
        private final Player player;
        private final BossBar bossBar;
        private Status status;

        private PlayerBar(Player player, BossBar bossBar, Status status) {
            this.player = player;
            this.bossBar = bossBar;
            this.status = status;
        }
    }
}
