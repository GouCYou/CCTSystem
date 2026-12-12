package cn.cctstudio.cctsystem.platform.paper;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

final class PaperIdentityExpansionTest {
    @Test
    void formatsMinecraftWorldTimeAcrossDayCycle() {
        assertEquals("06:00", WorldHudFormatting.formatWorldTime(0L));
        assertEquals("12:00", WorldHudFormatting.formatWorldTime(6000L));
        assertEquals("18:00", WorldHudFormatting.formatWorldTime(12000L));
        assertEquals("18:19", WorldHudFormatting.formatWorldTime(12320L));
        assertEquals("00:00", WorldHudFormatting.formatWorldTime(18000L));
    }

    @Test
    void formatsChinesePeriodAndCombinedHudTime() {
        assertEquals("&e清晨", WorldHudFormatting.formatWorldPeriod(0L));
        assertEquals("&f正午", WorldHudFormatting.formatWorldPeriod(6000L));
        assertEquals("&6傍晚", WorldHudFormatting.formatWorldPeriod(12320L));
        assertEquals("&6傍晚 18:19", WorldHudFormatting.formatWorldTimeHud(12320L));
        assertEquals("&1深夜", WorldHudFormatting.formatWorldPeriod(18000L));
    }

    @Test
    void formatsWorldWeatherStates() {
        assertEquals("&f晴天 ☀", WorldHudFormatting.formatWorldWeather(false, false));
        assertEquals("&9雨天 ☂", WorldHudFormatting.formatWorldWeather(true, false));
        assertEquals("&c雷雨 ⚡", WorldHudFormatting.formatWorldWeather(true, true));
    }
}
