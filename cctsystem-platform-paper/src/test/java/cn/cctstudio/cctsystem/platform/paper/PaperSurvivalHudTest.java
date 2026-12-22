package cn.cctstudio.cctsystem.platform.paper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.Test;

final class PaperSurvivalHudTest {
    @Test
    void latePackPutsHudBeforeExistingChallengeAndKeepsTheSameBars() {
        var active = new java.util.LinkedHashSet<BossBar>();
        var viewer = new net.kyori.adventure.audience.Audience() {
            public void showBossBar(BossBar bar) { active.add(bar); }
            public void hideBossBar(BossBar bar) { active.remove(bar); }
        };
        var hud = bar("HUD");
        var fishing = bar("钓鱼挑战");
        var timer = bar("计时");
        viewer.showBossBar(fishing);
        viewer.showBossBar(timer);
        PaperSurvivalHud.showFirst(viewer, active, hud);
        fishing.progress(0.5f);
        assertEquals(List.of(hud, fishing, timer), List.copyOf(active));
        viewer.hideBossBar(hud);
        assertEquals(List.of(fishing, timer), List.copyOf(active));
    }

    private static BossBar bar(String title) {
        return BossBar.bossBar(Component.text(title), 1f,
            BossBar.Color.GREEN, BossBar.Overlay.PROGRESS);
    }

    @Test
    void fourPanelsUseTheOriginalGlyphsAndRewindBeforeDrawingTheLabels() {
        Component title = PaperSurvivalHud.title(new PaperSurvivalHud.Status("11:36", "主世界", "晴天 ☀", "Shift+F"));
        assertEquals(7, title.children().size());
        List<String> labels = List.of("早晨 ☀11:36", "主世界", "晴天 ☀", "菜单: Shift+F");
        List<Integer> colors = List.of(0xFFD700, 0x55FFFF, 0xF2F2D9, 0xFFFFFF);
        String icons = "\uB04D\uB050\uB052\uB051";
        for (int i = 0; i < labels.size(); i++) {
            List<Component> panel = title.children().get(2 * i).children();
            TextComponent background = (TextComponent) panel.get(0);
            TextComponent icon = (TextComponent) panel.get(1);
            assertEquals(Key.key("nameplates", "yunmeng_hud"), background.font());
            assertTrue(background.content().charAt(background.content().length() - 1) < '\uE500');
            assertEquals(icons.charAt(i), icon.content().charAt(0));
            TextComponent label = (TextComponent) panel.get(2);
            assertEquals(labels.get(i), label.content());
            assertEquals(TextColor.color(colors.get(i)), label.color());
        }
    }

    @Test
    void coloredWorldLabelUsesPlaceholderColorWithoutInflatingBackgroundWidth() {
        Component plainTitle = PaperSurvivalHud.title(new PaperSurvivalHud.Status("11:36", "主世界", "晴天 ☀", "Shift+F"));
        Component coloredTitle = PaperSurvivalHud.title(new PaperSurvivalHud.Status("11:36", "§a主世界", "晴天 ☀", "Shift+F"));
        List<Component> plainWorldPanel = plainTitle.children().get(2).children();
        List<Component> coloredWorldPanel = coloredTitle.children().get(2).children();

        assertEquals(
            ((TextComponent) plainWorldPanel.get(0)).content(),
            ((TextComponent) coloredWorldPanel.get(0)).content()
        );
        Component coloredLabel = coloredWorldPanel.get(2);
        assertEquals("主世界", PlainTextComponentSerializer.plainText().serialize(coloredLabel));
        assertEquals(NamedTextColor.GREEN, coloredLabel.color());
        assertEquals(Key.key("nameplates", "yunmeng_hud_text"), coloredLabel.font());

        Component resourceTitle = PaperSurvivalHud.title(new PaperSurvivalHud.Status("11:36", "&2资源世界", "晴天 ☀", "Shift+F"));
        List<Component> resourcePanel = resourceTitle.children().get(2).children();
        TextComponent resourceBackground = (TextComponent) resourcePanel.get(0);
        assertTrue(resourceBackground.content().startsWith(PaperSurvivalHud.background(54)));
        assertEquals("资源世界", PlainTextComponentSerializer.plainText().serialize(resourcePanel.get(2)));
        assertEquals(NamedTextColor.DARK_GREEN, resourcePanel.get(2).color());
    }

    @Test
    void placeholderFallbackRejectsUnresolvedOrEmptyValues() {
        String template = "%cctstudio_world_display%";
        assertNull(PaperSurvivalHud.normalizePlaceholderResult(template, null));
        assertNull(PaperSurvivalHud.normalizePlaceholderResult(template, "   "));
        assertNull(PaperSurvivalHud.normalizePlaceholderResult(template, template));
        assertNull(PaperSurvivalHud.normalizePlaceholderResult(template, "§2  "));
        assertEquals("§2资源世界", PaperSurvivalHud.normalizePlaceholderResult(template, " §2资源世界 "));
    }

    @Test
    void everySliceCancelsTheBitmapAdvancePadding() {
        assertEquals("\uB00B\uE4FF\uB012\uE4FF\uB011\uE4FF\uB00D\uE4FF\uB00C\uE4FF",
            PaperSurvivalHud.background(51));
    }

    @Test
    void weatherAndTimeFollowTheWorldState() {
        assertEquals("晴天 ☀", PaperSurvivalHud.weather(false, false));
        assertEquals("雨天 ☂", PaperSurvivalHud.weather(true, false));
        assertEquals("雷雨 ⚡", PaperSurvivalHud.weather(true, true));
        assertEquals("06:00", WorldHudFormatting.formatWorldTime(0));
        assertEquals("00:00", WorldHudFormatting.formatWorldTime(18000));
    }
}
