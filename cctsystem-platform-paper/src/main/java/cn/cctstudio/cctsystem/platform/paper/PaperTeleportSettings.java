package cn.cctstudio.cctsystem.platform.paper;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

final class PaperTeleportSettings {
    private static final LegacyComponentSerializer COLORS = LegacyComponentSerializer.legacyAmpersand();
    private final YamlConfiguration yaml;

    final long expiryMillis;
    final long warmupMillis;
    final boolean cancelOnMove;
    final long requestCooldownMillis;
    final long successCooldownMillis;
    final Set<String> forceAliases;
    final boolean particles;
    final Key countdownSound;
    final Key successSound;
    final int blockMenuRows;
    final Map<Integer, BlockOption> options;

    record BlockOption(long minutes, PaperTeleportBlocks.Mode mode, Material icon, Component name, List<Component> lore) {
        boolean permanent() {
            return minutes == 0;
        }
    }

    private PaperTeleportSettings(YamlConfiguration yaml, ConfigurationSection optionsSection,
                                  int configuredRows, Predicate<Material> validIcon) {
        this.yaml = yaml;
        expiryMillis = seconds("request-expiry-seconds", 1);
        warmupMillis = seconds("warmup-seconds", 0);
        cancelOnMove = yaml.getBoolean("cancel-on-move");
        requestCooldownMillis = seconds("request-cooldown-seconds", 0);
        successCooldownMillis = seconds("success-cooldown-seconds", 0);
        forceAliases = yaml.getStringList("additional-force-aliases").stream()
            .map(String::strip)
            .map(alias -> alias.toLowerCase(Locale.ROOT))
            .filter(alias -> !alias.isEmpty())
            .collect(Collectors.toUnmodifiableSet());
        particles = yaml.getBoolean("effects.particles");
        countdownSound = sound("effects.countdown-sound");
        successSound = sound("effects.success-sound");
        if (configuredRows < 1 || configuredRows > 6) {
            throw new IllegalArgumentException("Invalid block menu rows: " + configuredRows);
        }
        if (optionsSection == null || optionsSection.getKeys(false).isEmpty()) {
            throw new IllegalArgumentException("Missing block-menu.options");
        }
        int maxSlot = -1;
        Map<Integer, BlockOption> menu = new HashMap<>();
        for (String key : optionsSection.getKeys(false)) {
            ConfigurationSection entry = optionsSection.getConfigurationSection(key);
            if (entry == null) {
                throw new IllegalArgumentException("Invalid block menu option: block-menu.options." + key);
            }
            long minutes = entry.getLong("minutes", -1L);
            int slot = entry.getInt("slot", -1);
            PaperTeleportBlocks.Mode mode = PaperTeleportBlocks.Mode.parse(entry.getString("mode"));
            Material icon = Material.matchMaterial(entry.getString("icon"));
            if (!entry.contains("minutes") || minutes < 0 || minutes > Integer.MAX_VALUE
                || slot < 0 || slot >= 54 || menu.containsKey(slot)
                || icon == null || !validIcon.test(icon)) {
                throw new IllegalArgumentException("Invalid block menu option: block-menu.options." + key);
            }
            maxSlot = Math.max(maxSlot, slot);
            Component replacement = Component.text(minutes);
            menu.put(slot, new BlockOption(minutes, mode, icon,
                format(entry.getString("name"), "{minutes}", replacement),
                entry.getStringList("lore").stream()
                    .map(line -> format(line, "{minutes}", replacement)).toList()));
        }
        int neededRows = maxSlot / 9 + 1;
        blockMenuRows = Math.max(configuredRows, neededRows);
        if (blockMenuRows > 6) {
            throw new IllegalArgumentException("Invalid block menu rows: " + blockMenuRows);
        }
        options = Map.copyOf(menu);
    }

    static PaperTeleportSettings load(JavaPlugin plugin, Path path)
        throws IOException, InvalidConfigurationException {
        YamlConfiguration defaults = new YamlConfiguration();
        try (InputStream input = plugin.getResource("teleport.yml")) {
            if (input == null) throw new IOException("Missing bundled teleport.yml");
            defaults.load(new InputStreamReader(input, StandardCharsets.UTF_8));
        }
        return fromYaml(defaults, path, icon -> !icon.isAir() && icon.isItem());
    }

    static PaperTeleportSettings fromYaml(YamlConfiguration defaults, Path path, Predicate<Material> validIcon)
        throws IOException, InvalidConfigurationException {
        YamlConfiguration local = new YamlConfiguration();
        if (path != null) local.load(path.toFile());
        boolean customOptions = local.isConfigurationSection("block-menu.options");
        ConfigurationSection optionsSection = customOptions
            ? local.getConfigurationSection("block-menu.options")
            : defaults.getConfigurationSection("block-menu.options");
        int configuredRows = local.isInt("block-menu.rows")
            ? local.getInt("block-menu.rows")
            : customOptions ? 1 : defaults.getInt("block-menu.rows", 2);
        local.setDefaults(defaults);
        return new PaperTeleportSettings(local, optionsSection, configuredRows, validIcon);
    }

    Component message(String key) {
        return text("messages." + key);
    }

    Component message(String key, Map<String, Component> values) {
        Component result = bold(message(key));
        for (var entry : values.entrySet()) {
            Component value = entry.getValue();
            if (value.decoration(TextDecoration.BOLD) == TextDecoration.State.NOT_SET) {
                value = bold(value);
            }
            Component replacement = value;
            result = result.replaceText(builder -> builder.matchLiteral("{" + entry.getKey() + "}")
                .replacement(replacement));
        }
        return result;
    }

    Component text(String path) {
        Component component = text(path, "", Component.empty());
        return path.startsWith("messages.") || path.startsWith("buttons.") ? bold(component) : component;
    }

    private Component text(String path, String placeholder, Component value) {
        String template = yaml.getString(path);
        if (template != null && path.startsWith("messages.")) template = template.replace('。', '.');
        return format(template, placeholder, value);
    }

    private static Component format(String value, String placeholder, Component replacement) {
        Component component = COLORS.deserialize((value == null ? "" : value).replace('§', '&'));
        return placeholder.isEmpty() ? component : component.replaceText(builder ->
            builder.matchLiteral(placeholder).replacement(replacement));
    }

    static Component unbold(Component component) {
        return component.decoration(TextDecoration.BOLD, false)
            .children(component.children().stream().map(PaperTeleportSettings::unbold).toList());
    }

    private static Component bold(Component component) {
        Component styled = component.decoration(TextDecoration.BOLD) == TextDecoration.State.FALSE
            ? component
            : component.decoration(TextDecoration.BOLD, true);
        return styled.children(styled.children().stream().map(PaperTeleportSettings::bold).toList());
    }

    private long seconds(String path, long minimum) {
        if (!yaml.isInt(path) || yaml.getLong(path) < minimum) {
            throw new IllegalArgumentException("Invalid duration: " + path);
        }
        return yaml.getLong(path) * 1000L;
    }

    private Key sound(String path) {
        String value = yaml.getString(path);
        return value == null || value.isBlank() ? null : Key.key(value);
    }
}
