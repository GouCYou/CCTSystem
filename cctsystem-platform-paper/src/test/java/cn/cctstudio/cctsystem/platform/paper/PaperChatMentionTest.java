package cn.cctstudio.cctsystem.platform.paper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import java.util.Set;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.Test;

class PaperChatMentionTest {
    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.plainText();

    @Test
    void postFormatterGradientPreservesHoverClickBodyAndUnmatchedNames() {
        var identity = Component.text("Steve")
            .clickEvent(net.kyori.adventure.text.event.ClickEvent.suggestCommand("@Steve "))
            .hoverEvent(Component.text("玩家资料"));
        var input = Component.empty().append(identity).append(Component.text(" : @alex 你好 @Nobody @所有人 @Alex2"));
        Component gradient = MentionColorPreset.OCEAN.render("@Alex");
        var output = PaperChatMention.highlightRendered(input, Map.of("alex", gradient));
        assertEquals("Steve : @Alex 你好 @Nobody @所有人 @Alex2", PLAIN.serialize(output));
        assertEquals(identity, output.children().getFirst());
        assertTrue(containsGradient(output, gradient));
        assertFalse(PLAIN.serialize(output).contains("§"));
    }

    private static boolean containsGradient(Component value, Component expected) {
        return value.equals(expected) || value.children().stream().anyMatch(child -> containsGradient(child, expected));
    }

    @Test
    void fullMentionAndRepeatedMentionsKeepEveryRgbStep() {
        for (var preset : MentionColorPreset.values()) {
            var gradient = preset.render("@Alex");
            var out = PaperChatMention.highlightRendered(Component.text("@Alex @Alex"),
                Map.of("alex", gradient));
            assertEquals("@Alex @Alex", PLAIN.serialize(out));
            assertTrue(containsGradient(out, gradient));
            assertEquals(5, gradient.children().stream().map(Component::color).distinct().count());
            var single = PaperChatMention.highlightRendered(Component.text("@Alex"), Map.of("alex", gradient));
            assertEquals("@Alex", PLAIN.serialize(single));
            assertEquals(gradient.children(), single.children());
        }
    }

    @Test
    void highlightsOnlinePlayerWithNonBoldRgbGradientAndCanonicalCase() {
        var result = PaperChatMention.formatMentions(
            "你好 @gouc 快来帮忙",
            Map.of("gouc", "GouC", "steve", "Steve")
        );

        assertTrue(result.matched());
        assertEquals(Set.of("gouc"), result.mentionedKeys());
        assertEquals("你好 @GouC 快来帮忙", PLAIN.serialize(result.component()));

        // Children: ["你好 ", gradient("@GouC"), " 快来帮忙"]
        var children = result.component().children();
        assertEquals(3, children.size());
        assertEquals("你好 ", PLAIN.serialize(children.get(0)));
        assertEquals(TextDecoration.State.NOT_SET, children.get(0).decoration(TextDecoration.BOLD));

        Component mention = children.get(1);
        assertEquals("@GouC", PLAIN.serialize(mention));
        assertEquals(5, mention.children().size());
        for (Component ch : mention.children()) {
            assertEquals(TextDecoration.State.FALSE, ch.decoration(TextDecoration.BOLD));
            assertEquals(TextDecoration.State.FALSE, ch.decoration(TextDecoration.ITALIC));
            assertNotNull(ch.color());
        }
        assertNotEquals(mention.children().get(0).color(), mention.children().get(4).color());

        assertEquals(" 快来帮忙", PLAIN.serialize(children.get(2)));
        assertEquals(TextDecoration.State.NOT_SET, children.get(2).decoration(TextDecoration.BOLD));
    }

    @Test
    void appliesPerTargetMentionColorPresetsWithoutBold() {
        var result = PaperChatMention.formatMentions(
            "@gouc 和 @steve 来下",
            Map.of("gouc", "GouC", "steve", "Steve"),
            Map.of("gouc", MentionColorPreset.SAKURA, "steve", MentionColorPreset.OCEAN)
        );

        assertTrue(result.matched());
        assertEquals(Set.of("gouc", "steve"), result.mentionedKeys());

        Component goucMention = result.component().children().get(0);
        Component steveMention = result.component().children().get(2);
        assertEquals("@GouC", PLAIN.serialize(goucMention));
        assertEquals("@Steve", PLAIN.serialize(steveMention));

        assertEquals(TextColor.color(0xFF9A9E), goucMention.children().get(0).color());
        assertEquals(TextColor.color(0x4FACFE), steveMention.children().get(0).color());
        for (Component ch : goucMention.children()) {
            assertEquals(TextDecoration.State.FALSE, ch.decoration(TextDecoration.BOLD));
        }
        for (Component ch : steveMention.children()) {
            assertEquals(TextDecoration.State.FALSE, ch.decoration(TextDecoration.BOLD));
        }
    }

    @Test
    void resolvesPresetsByKeyAndChineseDisplayName() {
        assertEquals(MentionColorPreset.GOLD, MentionColorPreset.fromKey("GOLD").orElseThrow());
        assertEquals(MentionColorPreset.SAKURA, MentionColorPreset.fromKey("樱花粉霞").orElseThrow());
        assertTrue(MentionColorPreset.fromKey("unknown_color").isEmpty());
        assertEquals(10, MentionColorPreset.allKeys().size());
    }

    @Test
    void leavesOfflinePlayerAsPlainText() {
        var result = PaperChatMention.formatMentions(
            "@OfflineGuy 在吗",
            Map.of("gouc", "GouC")
        );

        assertFalse(result.matched());
        assertEquals(Set.of(), result.mentionedKeys());
        assertEquals("@OfflineGuy 在吗", PLAIN.serialize(result.component()));
    }

    @Test
    void supportsBedrockPrefixAndMultipleMentionsAndIgnoresEmails() {
        var result = PaperChatMention.formatMentions(
            "test@gouc.cn @.Alex 和 @steve 以及 @Nobody",
            Map.of("gouc", "GouC", ".alex", ".Alex", "steve", "Steve")
        );

        assertTrue(result.matched());
        assertEquals(Set.of(".alex", "steve"), result.mentionedKeys());
        assertEquals("test@gouc.cn @.Alex 和 @Steve 以及 @Nobody", PLAIN.serialize(result.component()));
    }

    @Test
    void buildsNonBoldActionBarWithCustomPresetSenderName() {
        Component bar = PaperChatMention.buildActionBar("GouC", MentionColorPreset.MINT);
        assertEquals("GouC 在聊天中提到了你", PLAIN.serialize(bar));
        Component senderPart = bar.children().get(0);
        assertEquals(TextColor.color(0x43E97B), senderPart.children().get(0).color());
        for (Component ch : senderPart.children()) {
            assertEquals(TextDecoration.State.FALSE, ch.decoration(TextDecoration.BOLD));
            assertEquals(TextDecoration.State.FALSE, ch.decoration(TextDecoration.ITALIC));
        }
        assertEquals(TextDecoration.State.FALSE, bar.children().get(1).decoration(TextDecoration.BOLD));
    }

    @Test
    void exemptsOnlineMentionsFromChatFilterWhileStillFilteringOtherText() {
        java.util.function.Function<String, cn.cctstudio.cctsystem.core.filter.ReloadingChatFilter.Result> mockFilter =
            text -> {
                if (text.toLowerCase(java.util.Locale.ROOT).contains("badword")) {
                    return new cn.cctstudio.cctsystem.core.filter.ReloadingChatFilter.Result(
                        text.replaceAll("(?i)badword", "***"),
                        java.util.List.of("badword")
                    );
                }
                return new cn.cctstudio.cctsystem.core.filter.ReloadingChatFilter.Result(text, java.util.List.of());
            };

        // Online player whose ID contains a sensitive word -> NOT filtered & NOT audited
        var onlyMention = PaperChatMention.filterPreservingMentions(
            "@badword123 你好",
            Map.of("badword123", "BadWord123"),
            mockFilter
        );
        assertEquals("@badword123 你好", onlyMention.filtered());
        assertEquals(java.util.List.of(), onlyMention.matchedWords());

        // Online sensitive-ID mention + actual bad word in message -> mention kept, bad word filtered
        var mixed = PaperChatMention.filterPreservingMentions(
            "@badword123 你是个badword",
            Map.of("badword123", "BadWord123"),
            mockFilter
        );
        assertEquals("@badword123 你是个***", mixed.filtered());
        assertEquals(java.util.List.of("badword"), mixed.matchedWords());

        // Offline player whose ID contains a sensitive word -> still filtered normally
        var offline = PaperChatMention.filterPreservingMentions(
            "@badword123 你好",
            Map.of("gouc", "GouC"),
            mockFilter
        );
        assertEquals("@***123 你好", offline.filtered());
        assertEquals(java.util.List.of("badword"), offline.matchedWords());
    }

    @Test
    void highlightsMentionAllForAdminsOnlyAndSupportsAdjacentChineseText() {
        var adminResult = PaperChatMention.formatMentions(
            "通知@所有人今晚维护",
            Map.of("gouc", "GouC"),
            Map.of(),
            true,
            MentionColorPreset.CRIMSON
        );
        assertTrue(adminResult.matched());
        assertTrue(adminResult.mentionedAll());
        assertEquals("通知@所有人今晚维护", PLAIN.serialize(adminResult.component()));
        Component mention = adminResult.component().children().get(1);
        assertEquals("@所有人", PLAIN.serialize(mention));
        assertEquals(TextColor.color(0xFF416C), mention.children().get(0).color());
        assertEquals(TextColor.color(0xFF4B2B), mention.children().get(3).color());

        var playerResult = PaperChatMention.formatMentions(
            "通知@所有人今晚维护",
            Map.of("gouc", "GouC"),
            Map.of(),
            false,
            MentionColorPreset.CRIMSON
        );
        assertFalse(playerResult.matched());
        assertFalse(playerResult.mentionedAll());
        assertEquals("通知@所有人今晚维护", PLAIN.serialize(playerResult.component()));
    }

    @Test
    void paperPremiumLoginOuterClassDoesNotReferenceAuthMeTypes() {
        for (var method : PaperPremiumLogin.class.getDeclaredMethods()) {
            assertFalse(
                method.getReturnType().getName().startsWith("fr.xephi.authme."),
                "Unexpected AuthMe return type on " + method.getName()
            );
            for (var param : method.getParameterTypes()) {
                assertFalse(
                    param.getName().startsWith("fr.xephi.authme."),
                    "Unexpected AuthMe parameter type on " + method.getName()
                );
            }
        }
    }
}
