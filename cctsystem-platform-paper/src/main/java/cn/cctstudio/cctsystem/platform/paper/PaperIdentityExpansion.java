package cn.cctstudio.cctsystem.platform.paper;

import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import java.util.regex.Pattern;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;

/** Stable public identity placeholders that never expose a nicked player's real rank or name. */
final class PaperIdentityExpansion extends PlaceholderExpansion {
    private final PaperNicknameService nicknames;
    private final String serverId;

    PaperIdentityExpansion(PaperNicknameService nicknames, String serverId) {
        this.nicknames = nicknames;
        this.serverId = serverId;
    }

    @Override
    public @NotNull String getIdentifier() {
        return "cctsystem";
    }

    @Override
    public @NotNull String getAuthor() {
        return "CCTStudio";
    }

    @Override
    public @NotNull String getVersion() {
        return "1.0.0";
    }

    @Override
    public boolean persist() {
        return true;
    }

    @Override
    public String onRequest(OfflinePlayer offlinePlayer, @NotNull String parameters) {
        String key=parameters.toLowerCase(java.util.Locale.ROOT);
        if(key.matches("guild_top_([1-9]|10)"))return CommunityMenus.leaderboard(Integer.parseInt(key.substring(10)));
        if(key.equals("temporary_points")||key.equals("temp_points"))return offlinePlayer==null?"0":CommunityMenus.temporary.getOrDefault(offlinePlayer.getUniqueId(),"0");
        if (!(offlinePlayer instanceof Player player)) return "";
        return switch (parameters.toLowerCase(java.util.Locale.ROOT)) {
            case "name" -> nicknames.displayName(player);
            case "identity" -> nicknames.identityLegacy(player);
            case "identity_no_world" -> withoutWorldPrefix(
                nicknames.identityLegacy(player), player.getWorld().getName(), serverId
            );
            case "prefix" -> nicknames.prefixLegacy(player);
            case "tab_prefix" -> TabAffixFormatting.tabPrefix(nicknames.prefixLegacy(player));
            case "suffix" -> nicknames.suffixLegacy(player);
            case "rank" -> nicknames.displayRank(player);
            case "anonymous" -> Boolean.toString(nicknames.anonymous(player));
            case "world_time" -> WorldHudFormatting.formatWorldTime(player.getWorld().getTime());
            case "world_period" -> WorldHudFormatting.formatWorldPeriod(player.getWorld().getTime());
            case "world_time_hud" -> WorldHudFormatting.formatWorldTimeHud(player.getWorld().getTime());
            case "world_weather" -> WorldHudFormatting.formatWorldWeather(player.getWorld());
            default -> null;
        };
    }

    static String withoutWorldPrefix(String identity, String worldName, String serverId) {
        if (identity == null || identity.isBlank()) {
            return identity;
        }
        String colors = "(?:&[0-9A-FK-ORX])*";
        String result = identity;
        if (worldName != null && !worldName.isBlank()) {
            String worldTag = "(?i)" + colors + "\\[" + colors
                + Pattern.quote(worldName) + colors + "\\]\\s*";
            result = result.replaceFirst(worldTag, "");
        }
        if ("duel".equalsIgnoreCase(serverId) || "duels".equalsIgnoreCase(serverId)) {
            result = result.replaceFirst(
                "(?i)^\\s*" + colors + "\\[" + colors + "lobby" + colors + "\\]\\s*",
                ""
            );
        }
        return result;
    }
}
