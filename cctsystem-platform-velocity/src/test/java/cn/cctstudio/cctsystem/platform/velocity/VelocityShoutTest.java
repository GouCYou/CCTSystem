package cn.cctstudio.cctsystem.platform.velocity;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.Test;

class VelocityShoutTest {
    @Test
    void keepsClickableIdentityAndHighlightsOnlyRegisteredPublicNamesInTheBody() throws IOException {
        String prefix = "&6[喊话] &b[大厅] ";
        String name = "&6[MVP+] Alice";
        String separator = " &7: &f";
        String message = "@bob @Hidden @bob <click:run_command:'/test'>字面文本</click>";
        int bodyStart = prefix.length() + name.length() + separator.length();
        var target = new VelocityNetworkMentions.Profile(null, "Bob", false, 0xFF512F, 0xF09819, 0);

        var rendered = VelocityShout.render(
            metadata(prefix.length(), prefix.length() + name.length(), bodyStart, bodyStart + message.length()),
            prefix + name + separator + message, UnaryOperator.identity(), Map.of("bob", target));

        assertEquals("[喊话] [大厅] [MVP+] Alice : @Bob @Hidden @Bob <click:run_command:'/test'>字面文本</click>",
            PlainTextComponentSerializer.plainText().serialize(rendered.component()));
        assertEquals(Set.of(target), rendered.targets());
        assertTrue(hasMentionClick(rendered.component()));
        assertTrue(hasColor(rendered.component(), TextColor.color(0xFF512F)));
        assertTrue(hasColor(rendered.component(), TextColor.color(0xF09819)));
    }

    @Test
    void preservesOldPayloadAndProxyFiltering() throws IOException {
        var input = new DataInputStream(new ByteArrayInputStream(new byte[0]));
        var rendered = VelocityShout.render(input, "&6[喊话] bad", value -> value.replace("bad", "***"), Map.of());
        assertEquals("[喊话] ***", PlainTextComponentSerializer.plainText().serialize(rendered.component()));
        assertTrue(rendered.targets().isEmpty());
        assertFalse(rendered.mentionedAll());
    }

    @Test
    void highlightsMentionAllOnlyWhenAllowedByProxyPermission() throws IOException {
        String prefix = "&6[喊话] &b[大厅] ";
        String name = "&c[ADMIN] GouC";
        String separator = " &7: &f";
        String message = "@所有人 马上开始活动";
        int bodyStart = prefix.length() + name.length() + separator.length();

        var adminShout = VelocityShout.render(
            metadata(prefix.length(), prefix.length() + name.length(), bodyStart, bodyStart + message.length()),
            prefix + name + separator + message, UnaryOperator.identity(), Map.of(),
            true, 0xFF416C, 0xFF4B2B);
        assertTrue(adminShout.mentionedAll());
        assertEquals("[喊话] [大厅] [ADMIN] GouC : @所有人 马上开始活动",
            PlainTextComponentSerializer.plainText().serialize(adminShout.component()));
        assertTrue(hasColor(adminShout.component(), TextColor.color(0xFF416C)));

        var playerShout = VelocityShout.render(
            metadata(prefix.length(), prefix.length() + name.length(), bodyStart, bodyStart + message.length()),
            prefix + name + separator + message, UnaryOperator.identity(), Map.of(),
            false, 0xFF416C, 0xFF4B2B);
        assertFalse(playerShout.mentionedAll());
        assertFalse(hasColor(playerShout.component(), TextColor.color(0xFF416C)));
    }

    private static DataInputStream metadata(int nameStart, int nameEnd, int bodyStart, int bodyEnd) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(bytes)) {
            output.writeShort(nameStart);
            output.writeShort(nameEnd);
            output.writeUTF("Alice");
            output.writeShort(bodyStart);
            output.writeShort(bodyEnd);
        }
        return new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()));
    }

    private static boolean hasMentionClick(Component component) {
        return (ClickEvent.suggestCommand("@Alice ").equals(component.clickEvent()) && component.hoverEvent() != null)
            || component.children().stream().anyMatch(VelocityShoutTest::hasMentionClick);
    }

    private static boolean hasColor(Component component, TextColor color) {
        return color.equals(component.color()) || component.children().stream().anyMatch(child -> hasColor(child, color));
    }
}
