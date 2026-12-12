package cn.cctstudio.cctsystem.platform.paper;

import cn.cctstudio.cctsystem.bridge.NetworkMention;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;

/** Curated RGB gradient presets for player @mention highlights (non-bold, non-italic). */
enum MentionColorPreset {
    GOLD("gold", "暖金流光", NetworkMention.DEFAULT_START_RGB, NetworkMention.DEFAULT_END_RGB, Material.GOLD_INGOT),
    SAKURA("sakura", "樱花粉霞", 0xFF9A9E, 0xFECFEF, Material.PINK_DYE),
    OCEAN("ocean", "蔚蓝星海", 0x4FACFE, 0x00F2FE, Material.DIAMOND),
    MINT("mint", "翡翠青柠", 0x43E97B, 0x38F9D7, Material.EMERALD),
    VIOLET("violet", "紫罗兰梦", 0xC471F5, 0xFA71CD, Material.AMETHYST_SHARD),
    SUNSET("sunset", "落日余晖", 0xFF512F, 0xF09819, Material.BLAZE_POWDER),
    AURORA("aurora", "极光幻彩", 0xA18CD1, 0x66A6FF, Material.PRISMARINE_CRYSTALS),
    CRIMSON("crimson", "绯红烈焰", 0xFF416C, 0xFF4B2B, Material.REDSTONE),
    FROST("frost", "冰晶霜蓝", 0xE0EAFC, 0x8EC5FC, Material.SNOWBALL),
    PEACH("peach", "蜜桃柑橘", 0xFBD786, 0xF7797D, Material.GLOW_BERRIES);

    private final String key;
    private final String displayName;
    private final int startRgb;
    private final int endRgb;
    private final Material icon;

    MentionColorPreset(String key, String displayName, int startRgb, int endRgb, Material icon) {
        this.key = key;
        this.displayName = displayName;
        this.startRgb = startRgb;
        this.endRgb = endRgb;
        this.icon = icon;
    }

    String requiredRank() {
        return switch(this) {
            case GOLD -> "default";
            case SAKURA, OCEAN, MINT -> "vip";
            case VIOLET, SUNSET, AURORA -> "mvp";
            case CRIMSON, FROST, PEACH -> "mvpp";
        };
    }

    String key() {
        return key;
    }

    String displayName() {
        return displayName;
    }

    Material icon() {
        return icon;
    }

    int startRgb() {
        return startRgb;
    }

    int endRgb() {
        return endRgb;
    }

    static MentionColorPreset defaultPreset() {
        return GOLD;
    }

    static List<String> allKeys() {
        return Arrays.stream(values()).map(MentionColorPreset::key).toList();
    }

    static Optional<MentionColorPreset> fromKey(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (MentionColorPreset preset : values()) {
            if (preset.key.equals(normalized) || preset.displayName.equals(raw.trim())) {
                return Optional.of(preset);
            }
        }
        return Optional.empty();
    }

    Component render(String text) {
        return text == null ? Component.empty() : NetworkMention.gradient(text, startRgb, endRgb);
    }
}
