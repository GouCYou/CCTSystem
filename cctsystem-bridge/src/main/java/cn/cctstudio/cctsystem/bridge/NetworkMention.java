package cn.cctstudio.cctsystem.bridge;

import java.util.regex.Pattern;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;

public final class NetworkMention {
    public static final String ALL_TOKEN_TEXT = "所有人";
    public static final String ALL_MENTION = "@" + ALL_TOKEN_TEXT;
    public static final Pattern NAME = Pattern.compile("[A-Za-z0-9_.]{1,20}");
    public static final Pattern TOKEN = Pattern.compile("(?<![A-Za-z0-9_])@(" + NAME + ")(?![A-Za-z0-9_.])");
    public static final Pattern TOKEN_WITH_ALL = Pattern.compile(
        "(?<![A-Za-z0-9_])@(" + ALL_TOKEN_TEXT + "|" + NAME + "(?![A-Za-z0-9_.]))"
    );
    public static final int DEFAULT_START_RGB = 0xFFE259;
    public static final int DEFAULT_END_RGB = 0xFFA751;
    public static final Sound NOTIFICATION_SOUND = Sound.sound(Key.key("entity.experience_orb.pickup"),
        Sound.Source.MASTER, 0.9f, 1.2f);

    private NetworkMention() {}

    // Only trusted senders can produce a section marker in a channel payload.
    private static final Pattern COLOR = Pattern.compile("(?i)&(#[0-9a-f]{6}|[0-9a-fr])");
    private static final Pattern ENCODED = Pattern.compile("(?i)§(#[0-9a-f]{6}|[0-9a-fr])");

    public static String encodeColors(String input, boolean allowed) {
        String clean = input.replace('§', '&');
        return allowed ? COLOR.matcher(clean).replaceAll("§$1") : clean;
    }

    public static Component coloredBody(String input, java.util.function.Function<String, Component> render) {
        var matcher = ENCODED.matcher(input);
        if (!matcher.find()) return render.apply(input);
        var out = Component.text();
        int cursor = 0;
        TextColor color = null;
        do {
            if (matcher.start() > cursor) out.append(render.apply(input.substring(cursor, matcher.start())).color(color));
            String code = matcher.group(1).toLowerCase(java.util.Locale.ROOT);
            color = code.equals("r") ? null : code.startsWith("#") ? TextColor.fromHexString(code)
                : NamedTextColor.NAMES.value(java.util.List.of("black","dark_blue","dark_green","dark_aqua",
                    "dark_red","dark_purple","gold","gray","dark_gray","blue","green","aqua","red",
                    "light_purple","yellow","white").get(Character.digit(code.charAt(0),16)));
            cursor = matcher.end();
        } while (matcher.find());
        if (cursor < input.length()) out.append(render.apply(input.substring(cursor)).color(color));
        return out.build();
    }

    public static boolean isAllMention(String token) {
        return ALL_TOKEN_TEXT.equals(token);
    }

    public static Component gradient(String text, int startRgb, int endRgb) {
        var builder = Component.text();
        for (int i = 0; i < text.length(); i++) {
            float ratio = text.length() == 1 ? 0 : (float) i / (text.length() - 1);
            builder.append(Component.text(String.valueOf(text.charAt(i)),
                    TextColor.lerp(ratio, TextColor.color(startRgb), TextColor.color(endRgb)))
                .decoration(TextDecoration.BOLD, false)
                .decoration(TextDecoration.ITALIC, false));
        }
        return builder.build();
    }

    public static Component actionBar(String senderName, int startRgb, int endRgb) {
        return Component.empty()
            .append(gradient(senderName, startRgb, endRgb))
            .append(Component.text(" 在聊天中提到了你", NamedTextColor.GRAY)
                .decoration(TextDecoration.BOLD, false)
                .decoration(TextDecoration.ITALIC, false));
    }
}
