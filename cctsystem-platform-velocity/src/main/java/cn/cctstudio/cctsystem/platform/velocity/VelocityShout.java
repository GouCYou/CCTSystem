package cn.cctstudio.cctsystem.platform.velocity;

import cn.cctstudio.cctsystem.bridge.NetworkMention;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.UnaryOperator;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;

final class VelocityShout {
    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.legacyAmpersand();
    private static final String IDENTITY_MARKER = "\uE000";
    private static final String MESSAGE_MARKER = "\uE002";

    static Rendered render(DataInputStream input, String legacy, UnaryOperator<String> filter,
                           Map<String, VelocityNetworkMentions.Profile> directory) throws IOException {
        return render(input, legacy, filter, directory, false,
            NetworkMention.DEFAULT_START_RGB, NetworkMention.DEFAULT_END_RGB);
    }

    static Rendered render(DataInputStream input, String legacy, UnaryOperator<String> filter,
                           Map<String, VelocityNetworkMentions.Profile> directory,
                           boolean allowMentionAll, int allStartRgb, int allEndRgb) throws IOException {
        if (input.available() == 0) return new Rendered(LEGACY.deserialize(filter.apply(legacy)), "", Set.of(), false);
        var identity = new Span(input.readUnsignedShort(), input.readUnsignedShort());
        String sender = input.readUTF();
        var message = new Span(input.readUnsignedShort(), input.readUnsignedShort());

        var replacements = new TreeMap<Integer, Replacement>();
        Set<VelocityNetworkMentions.Profile> targets = new LinkedHashSet<>();
        boolean[] mentionedAll = {false};
        if (message.valid(legacy)) {
            Component body = NetworkMention.coloredBody(message.text(legacy), part ->
                formatMessage(part, directory, filter, targets, allowMentionAll, allStartRgb, allEndRgb, mentionedAll));
            replacements.put(message.start(), new Replacement(message, MESSAGE_MARKER, body));
        }
        if (identity.valid(legacy) && !identity.overlaps(message) && NetworkMention.NAME.matcher(sender).matches()) {
            Component name = LEGACY.deserialize(filter.apply(identity.text(legacy)))
                .hoverEvent(HoverEvent.showText(Component.text("点击 @提及该玩家", NamedTextColor.GRAY)))
                .clickEvent(ClickEvent.suggestCommand("@" + sender + " "));
            replacements.put(identity.start(), new Replacement(identity, IDENTITY_MARKER, name));
        }
        StringBuilder template = new StringBuilder();
        int end = 0;
        for (var replacement : replacements.values()) {
            template.append(filter.apply(legacy.substring(end, replacement.span().start())));
            template.append(replacement.marker());
            end = replacement.span().end();
        }
        template.append(filter.apply(legacy.substring(end)));
        Component component = LEGACY.deserialize(template.toString());
        for (var replacement : replacements.values()) {
            component = component.replaceText(config -> config.matchLiteral(replacement.marker())
                .once().replacement(replacement.component()));
        }
        return new Rendered(component, sender, targets, mentionedAll[0]);
    }

    private static Component formatMessage(String message, Map<String, VelocityNetworkMentions.Profile> directory,
                                           UnaryOperator<String> filter, Set<VelocityNetworkMentions.Profile> targets,
                                           boolean allowMentionAll, int allStartRgb, int allEndRgb,
                                           boolean[] mentionedAll) {
        var matcher = NetworkMention.TOKEN_WITH_ALL.matcher(message);
        var output = Component.text();
        int end = 0;
        while (matcher.find()) {
            String token = matcher.group(1);
            if (NetworkMention.isAllMention(token)) {
                if (!allowMentionAll) continue;
                output.append(Component.text(filter.apply(message.substring(end, matcher.start()))));
                output.append(NetworkMention.gradient(NetworkMention.ALL_MENTION, allStartRgb, allEndRgb));
                mentionedAll[0] = true;
                end = matcher.end();
                continue;
            }
            var target = directory.get(token.toLowerCase(Locale.ROOT));
            if (target == null) continue;
            output.append(Component.text(filter.apply(message.substring(end, matcher.start()))));
            output.append(NetworkMention.gradient("@" + target.name(), target.startRgb(), target.endRgb()));
            targets.add(target);
            end = matcher.end();
        }
        output.append(Component.text(filter.apply(message.substring(end))));
        return output.build();
    }

    private record Span(int start, int end) {
        boolean valid(String value) {
            return start < end && end <= value.length();
        }

        boolean overlaps(Span other) {
            return start < other.end && other.start < end;
        }

        String text(String value) {
            return value.substring(start, end);
        }
    }

    private record Replacement(Span span, String marker, Component component) {}

    record Rendered(Component component, String sender, Set<VelocityNetworkMentions.Profile> targets,
                    boolean mentionedAll) {}
}
