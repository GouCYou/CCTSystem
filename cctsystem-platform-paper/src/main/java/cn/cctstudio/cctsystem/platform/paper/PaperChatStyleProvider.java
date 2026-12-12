package cn.cctstudio.cctsystem.platform.paper;

import cn.cctstudio.cctsystem.core.logging.CctLogger;
import java.io.File;
import java.lang.reflect.Method;
import java.util.Comparator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.bukkit.OfflinePlayer;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

/** Mirrors the source server's installed chat format for cross-server shouts. */
final class PaperChatStyleProvider {
    private static final String MENTION_START = "\uE000";
    private static final String MENTION_END = "\uE001";
    private static final String MESSAGE_START = "\uE002";
    private static final String MESSAGE_END = "\uE003";
    private static final Pattern MARKERS = Pattern.compile("[\uE000-\uE003]");
    private static final Pattern MESSAGE_TOKEN = Pattern.compile("\\{message}|<message>");
    private static final Pattern MENTION_FORMAT = Pattern.compile(
        "<hover:show_text:'[^']*'><click:suggest_command:'@%cctsystem_name% '>"
            + "(%cctsystem_identity(?:_no_world)?%)</click></hover>"
    );

    private final JavaPlugin plugin;
    private final PaperMessages messages;
    private final PaperLuckPermsTitles titles;
    private final PaperNicknameService nicknames;
    private final CctLogger logger;
    private final String serverId;
    private final Method placeholderMethod;
    private volatile boolean placeholderFailureLogged;

    PaperChatStyleProvider(
        JavaPlugin plugin,
        PaperMessages messages,
        PaperLuckPermsTitles titles,
        PaperNicknameService nicknames,
        CctLogger logger,
        String serverId
    ) {
        this.plugin = plugin;
        this.messages = messages;
        this.titles = titles;
        this.nicknames = nicknames;
        this.logger = logger;
        this.serverId = serverId;
        this.placeholderMethod = placeholderMethod();
    }

    Shout format(Player player, String rawMessage) {
        String body;
        String message = MESSAGE_START + cleanMessage(rawMessage) + MESSAGE_END;
        if (enabled("CMI")) {
            body = cmi(player, message);
        } else if (enabled("ChatFormatter")) {
            body = chatFormatter(player, message);
        } else {
            body = defaultFormat(player, message);
        }
        if (isDuelServer()) body = removeDuelLobbyTag(body);
        String serverName = messages.raw("chat.servers." + serverId, serverId);
        String shoutPrefix = messages.raw(
            "chat.shout-prefix", "&f[&6喊话&f] &f[&b{server}&f] "
        )
            .replace("{server}", serverName);
        String rendered = spaceBracketGroups(shoutPrefix + body.stripLeading());
        return new Shout(withoutMarkers(rendered), markerOffset(rendered, MENTION_START),
            markerOffset(rendered, MENTION_END), nicknames.displayName(player),
            markerOffset(rendered, MESSAGE_START), markerOffset(rendered, MESSAGE_END));
    }

    private String cmi(Player player, String message) {
        Plugin cmi = plugin.getServer().getPluginManager().getPlugin("CMI");
        if (cmi == null) return defaultFormat(player, message);
        File file = new File(cmi.getDataFolder(), "Settings/Chat.yml");
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(file);
        String format = yaml.getString("Chat.GeneralFormat", "{prefix}{displayName}{suffix}&7: &r{message}");
        String generalFormat = format;
        ConfigurationSection groups = yaml.getConfigurationSection("Chat.GroupFormat");
        if (groups != null) {
            format = groups.getKeys(false).stream()
                .filter(key -> player.hasPermission("cmi.chatgroup." + key))
                .max(Comparator.comparingInt(PaperChatStyleProvider::number))
                .map(key -> yaml.getString("Chat.GroupFormat." + key, generalFormat))
                .orElse(format);
        }
        format = addWorldToShoutFormat(format);
        format = placeholders(player, format);
        return replaceChatTokens(player, format, message);
    }

    private static String addWorldToShoutFormat(String format) {
        if (format.contains("%cctstudio_world_display%")
            || format.contains("%multiverse_world_alias%")) return format;
        String world = "&f[&a%cctstudio_world_display%&f] ";
        if (format.contains("%cctsystem_identity%")) {
            return format.replace("%cctsystem_identity%", world + "%cctsystem_identity%");
        }
        return world + format;
    }

    private String chatFormatter(Player player, String message) {
        Plugin formatter = plugin.getServer().getPluginManager().getPlugin("ChatFormatter");
        if (formatter == null) return defaultFormat(player, message);
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(
            new File(formatter.getDataFolder(), "config.yml")
        );
        String rank = nicknames.displayRank(player);
        String format = yaml.getString("format." + rank,
            yaml.getString("defaultFormat", "%vault_prefix%{displayname}%vault_suffix% &7: &r{message}"));
        format = markMention(format);
        String prefix = prefix(player);
        String suffix = suffix(player);
        format = format
            .replace("%vault_prefix%", prefix)
            .replace("%luckperms_prefix%", prefix)
            .replace("%vault_suffix%", suffix)
            .replace("%luckperms_suffix%", suffix);
        format = placeholders(player, format);
        return replaceChatTokens(player, format, message);
    }

    private String defaultFormat(Player player, String message) {
        return prefix(player) + nicknames.displayName(player) + suffix(player)
            + "&7: &r" + message;
    }

    private String replaceChatTokens(Player player, String format, String message) {
        String template = format
            .replace("{prefix}", prefix(player))
            .replace("{displayName}", nicknames.displayName(player))
            .replace("{displayname}", nicknames.displayName(player))
            .replace("<displayname>", nicknames.displayName(player))
            .replace("{name}", nicknames.displayName(player))
            .replace("<name>", nicknames.displayName(player))
            .replace("{suffix}", suffix(player))
            .replace("{group}", nicknames.displayRank(player))
            .replace("{world}", player.getWorld().getName())
            .replace("{shout}", "")
            .replace("{shoutcolor}", "")
            .replace("{nicknameprefix}", "");
        return MESSAGE_TOKEN.matcher(template).replaceAll(Matcher.quoteReplacement(message));
    }

    private String prefix(Player player) {
        String value = nicknames.profile(player).isPresent()
            ? titles.prefixLegacy(nicknames.displayRank(player))
            : titles.prefixLegacy(player);
        value = value.stripTrailing();
        return visible(value) ? value + " " : value;
    }

    private String suffix(Player player) {
        return "";
    }

    private static boolean visible(String value) {
        return value != null && !value.replaceAll("(?i)&[0-9A-FK-ORX]", "").isBlank();
    }

    private String placeholders(Player player, String input) {
        String prepared = input.replace(
            "%multiverse_world_alias%", "%cctstudio_world_display%"
        );
        if (placeholderMethod == null) {
            return worldFallback(player, prepared);
        }
        try {
            return worldFallback(
                player,
                String.valueOf(placeholderMethod.invoke(null, player, prepared))
            );
        } catch (ReflectiveOperationException exception) {
            if (!placeholderFailureLogged) {
                placeholderFailureLogged = true;
                logger.warn("Unable to resolve chat placeholders", exception);
            }
            return worldFallback(player, prepared);
        }
    }

    private static String worldFallback(Player player, String value) {
        return value
            .replace("%multiverse_world_alias%", player.getWorld().getName())
            .replace("%cctstudio_world_display%", player.getWorld().getName());
    }

    private static String spaceBracketGroups(String value) {
        return value
            .replaceAll("](?=(?:&[0-9A-FK-ORX])*\\[)", "] ")
            .replaceAll("[ \\t]{2,}", " ")
            .strip();
    }

    private boolean isDuelServer() {
        return "duel".equalsIgnoreCase(serverId) || "duels".equalsIgnoreCase(serverId);
    }

    private static String removeDuelLobbyTag(String value) {
        if (value == null) return "";
        String colors = "(?:&[0-9A-FK-ORX])*";
        return value.replaceFirst(
            "(?i)^\\s*" + colors + "\\[" + colors + "lobby" + colors + "\\]\\s*",
            ""
        );
    }

    private boolean enabled(String pluginName) {
        return plugin.getServer().getPluginManager().isPluginEnabled(pluginName);
    }

    private static String cleanMessage(String message) {
        return withoutMarkers(message).replace('§', ' ')
            .replaceAll("(?i)&[0-9A-FK-ORX]", "")
            .strip();
    }

    static String markMention(String format) {
        return MENTION_FORMAT.matcher(format).replaceFirst(MENTION_START + "$1" + MENTION_END);
    }

    private static String withoutMarkers(String text) {
        return MARKERS.matcher(text).replaceAll("");
    }

    private static int markerOffset(String text, String marker) {
        int index = text.indexOf(marker);
        return index < 0 ? 0 : withoutMarkers(text.substring(0, index)).length();
    }

    record Shout(String legacy, int identityStart, int identityEnd, String sender,
                 int messageStart, int messageEnd) {}

    private static int number(String value) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException ignored) {
            return Integer.MIN_VALUE;
        }
    }

    private static Method placeholderMethod() {
        try {
            return Class.forName("me.clip.placeholderapi.PlaceholderAPI")
                .getMethod("setPlaceholders", OfflinePlayer.class, String.class);
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }
}
