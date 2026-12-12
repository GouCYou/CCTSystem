package cn.cctstudio.cctsystem.platform.paper;

import java.util.Locale;
import org.bukkit.World;

/** Formats Minecraft world time, period, and weather strings for BetterHud placeholders. */
final class WorldHudFormatting {
    private WorldHudFormatting() {
    }

    static String formatWorldTime(long ticks) {
        long normalized = Math.floorMod(ticks + 6000L, 24000L);
        int totalMinutes = (int) (normalized * 1440L / 24000L);
        int hours = (totalMinutes / 60) % 24;
        int minutes = totalMinutes % 60;
        return String.format(Locale.ROOT, "%02d:%02d", hours, minutes);
    }

    static String formatWorldPeriod(long ticks) {
        long normalized = Math.floorMod(ticks + 6000L, 24000L);
        int totalMinutes = (int) (normalized * 1440L / 24000L);
        int hours = (totalMinutes / 60) % 24;
        if (hours >= 5 && hours < 8) return "&e清晨";
        if (hours >= 8 && hours < 11) return "&a上午";
        if (hours >= 11 && hours < 14) return "&f正午";
        if (hours >= 14 && hours < 17) return "&e下午";
        if (hours >= 17 && hours < 20) return "&6傍晚";
        if (hours >= 20 && hours < 23) return "&9夜晚";
        return "&1深夜";
    }

    static String formatWorldTimeHud(long ticks) {
        return formatWorldPeriod(ticks) + " " + formatWorldTime(ticks);
    }

    static String formatWorldWeather(World world) {
        if (world == null || world.getEnvironment() != World.Environment.NORMAL) {
            return "&f晴朗 ☀";
        }
        return formatWorldWeather(world.hasStorm(), world.isThundering());
    }

    static String formatWorldWeather(boolean storm, boolean thundering) {
        if (thundering) return "&c雷雨 ⚡";
        if (storm) return "&9雨天 ☂";
        return "&f晴天 ☀";
    }
}
