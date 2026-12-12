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
