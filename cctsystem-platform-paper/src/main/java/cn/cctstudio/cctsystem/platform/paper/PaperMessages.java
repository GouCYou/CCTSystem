package cn.cctstudio.cctsystem.platform.paper;

import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

final class PaperMessages {
    private static final LegacyComponentSerializer LEGACY =
        LegacyComponentSerializer.legacyAmpersand();
    private final File file;
    private volatile YamlConfiguration messages;

    PaperMessages(JavaPlugin plugin) {
        this(new File(plugin.getDataFolder(), "messages.yml"));
    }

    PaperMessages(File file) {
        this.file = file;
        reload();
    }

    void reload() {
        YamlConfiguration loaded = YamlConfiguration.loadConfiguration(file);
        try (InputStream input = PaperMessages.class.getResourceAsStream("/messages.yml")) {
            if (input != null) {
                YamlConfiguration defaults = YamlConfiguration.loadConfiguration(
                    new InputStreamReader(input, StandardCharsets.UTF_8)
                );
                loaded.setDefaults(defaults);
                mergeHelpList(loaded, defaults, "commands.player-help");
                mergeHelpList(loaded, defaults, "commands.admin-help");
            }
        } catch (java.io.IOException ignored) {
            // The installed file remains authoritative; bundled defaults are a fallback only.
        }
        messages = loaded;
    }

    private static void mergeHelpList(YamlConfiguration loaded, YamlConfiguration defaults, String path) {
        if (!loaded.isList(path)) {
            return;
        }
        List<String> bundled = defaults.getStringList(path);
        if (bundled.isEmpty()) {
            return;
        }
        List<String> current = new ArrayList<>(loaded.getStringList(path));
        Set<String> existingKeys = new HashSet<>();
        for (String line : current) {
            String key = helpCommandKey(line);
            if (!key.isEmpty()) {
                existingKeys.add(key);
            }
        }
        for (String line : bundled) {
            String key = helpCommandKey(line);
            if (path.equals("commands.admin-help") && key.equals("/tp")) {
                current.removeIf(old -> helpCommandKey(old).equals("/tp") && old.contains("玩家|离线玩家"));
                if (current.stream().noneMatch(old -> helpCommandKey(old).equals("/tp"))) existingKeys.remove(key);
            }
            if (!key.isEmpty() && existingKeys.add(key)) {
                current.add(line);
            }
        }
        loaded.set(path, current);
    }

    private static String helpCommandKey(String line) {
        if (line == null) {
            return "";
        }
        String plain = line.replace('§', '&').replaceAll("(?i)&[0-9a-fk-or]", "").trim();
        if (!plain.startsWith("/")) {
            return "";
        }
        int sep = plain.indexOf(" - ");
        String cmd = (sep >= 0 ? plain.substring(0, sep) : plain).trim();
        String[] tokens = cmd.split("\\s+");
        if (tokens.length == 0) {
            return "";
        }
        if ((tokens[0].equalsIgnoreCase("/cct") || tokens[0].equalsIgnoreCase("/cctadmin")) && tokens.length >= 2) {
            if (tokens[0].equalsIgnoreCase("/cctadmin") && tokens.length >= 3 && !tokens[2].startsWith("<") && !tokens[2].startsWith("[")) {
                return (tokens[0] + " " + tokens[1] + " " + tokens[2]).toLowerCase(Locale.ROOT);
            }
            return (tokens[0] + " " + tokens[1]).toLowerCase(Locale.ROOT);
        }
        return tokens[0].toLowerCase(Locale.ROOT);
    }

    Component component(String path) {
        return component(path, Map.of());
    }

    Component component(String path, Map<String, ?> placeholders) {
        return LEGACY.deserialize(replace(raw(path), placeholders));
    }

    Component chat(String path) {
        return chat(path, Map.of());
    }

    Component chat(String path, Map<String, ?> placeholders) {
        return Component.text(PlainTextComponentSerializer.plainText().serialize(component(path, placeholders)),
            NamedTextColor.GREEN);
    }

    Component notice(String path) {
        return notice(path, Map.of());
    }

    Component notice(String path, Map<String, ?> placeholders) {
        return Component.text(PlainTextComponentSerializer.plainText().serialize(component(path, placeholders)),
            NamedTextColor.YELLOW);
    }

    List<Component> components(String path) {
        return components(path, Map.of());
    }

    List<Component> components(String path, Map<String, ?> placeholders) {
        return messages.getStringList(path).stream()
            .map(line -> (Component) LEGACY.deserialize(replace(line, placeholders)))
            .toList();
    }

    String raw(String path) {
        return raw(path, "&cMissing message: " + path);
    }

    String raw(String path, String fallback) {
        // The overload accepting an explicit fallback bypasses Bukkit configuration defaults.
        String configured = messages.getString(path);
        return configured == null ? fallback : configured;
    }

    private static String replace(String source, Map<String, ?> placeholders) {
        String result = source == null ? "" : source.replace('§', '&').replace('。', '.');
        for (Map.Entry<String, ?> entry : placeholders.entrySet()) {
            result = result.replace(
                "{" + entry.getKey() + "}",
                String.valueOf(entry.getValue())
            );
        }
        return result;
    }
}
