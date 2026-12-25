package cn.cctstudio.cctsystem.platform.paper;

import com.destroystokyo.paper.profile.ProfileProperty;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.SkullMeta;

/**
 * 解析商店图标配置（支持普通 Bukkit Material 与自定义头颅 head:&lt;hash|base64&gt;），
 * 也支持直接从玩家主手物品/头颅提取持久化图标字符串。
 */
final class StoreIconHelper {
    static final String GIFT_HEAD_ICON = "head:d2ac1c51807e261c12c4f2adbad36b8b2c497c277f7223ec244cb4608c59c";
    private static final String HEAD_PREFIX = "head:";
    private static final Pattern HEX_HASH = Pattern.compile("^[0-9a-fA-F]{16,128}$");
    private static final Pattern TEXTURE_URL_HASH = Pattern.compile("textures\\.minecraft\\.net/texture/([0-9a-fA-F]{16,128})");

    private StoreIconHelper() { }

    static String normalize(String raw) {
        if (raw == null || raw.isBlank()) return "NAME_TAG";
        String trimmed = raw.strip();
        if (trimmed.regionMatches(true, 0, HEAD_PREFIX, 0, HEAD_PREFIX.length())) {
            String value = trimmed.substring(HEAD_PREFIX.length()).strip();
            if (value.isEmpty() || value.length() > 500) return "NAME_TAG";
            return HEAD_PREFIX + value;
        }
        return trimmed.toUpperCase(Locale.ROOT);
    }

    static boolean isHeadIcon(String raw) {
        return raw != null && raw.strip().regionMatches(true, 0, HEAD_PREFIX, 0, HEAD_PREFIX.length());
    }

    static String headValue(String raw) {
        if (!isHeadIcon(raw)) return null;
        String value = raw.strip().substring(HEAD_PREFIX.length()).strip();
        return value.isEmpty() ? null : value;
    }

    static String encodeHeadTexture(String rawHeadValue) {
        if (rawHeadValue == null || rawHeadValue.isBlank()) return null;
        String value = rawHeadValue.strip();
        if (HEX_HASH.matcher(value).matches()) {
            String json = "{\"textures\":{\"SKIN\":{\"url\":\"http://textures.minecraft.net/texture/" + value.toLowerCase(Locale.ROOT) + "\"}}}";
            return Base64.getEncoder().encodeToString(json.getBytes(StandardCharsets.UTF_8));
        }
        return value;
    }

    static ItemStack createIconItem(String rawIcon, String title, List<String> lore) {
        String normalized = normalize(rawIcon);
        String head = headValue(normalized);
        if (head != null) {
            ItemStack item = new ItemStack(Material.PLAYER_HEAD);
            String base64 = encodeHeadTexture(head);
            item.editMeta(meta -> {
                if (meta instanceof SkullMeta skull && base64 != null) {
                    var profile = Bukkit.createProfileExact(
                        UUID.nameUUIDFromBytes(("cct-store-head:" + head).getBytes(StandardCharsets.UTF_8)),
                        null
                    );
                    profile.setProperty(new ProfileProperty("textures", base64));
                    skull.setPlayerProfile(profile);
                }
                meta.displayName(CommunityMenus.text(title.startsWith("&") ? title : "&a" + title));
                meta.lore(lore.stream().map(line -> CommunityMenus.text(line.isEmpty() ? "" : (line.startsWith("&") ? line : "&7" + line))).toList());
                meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES, ItemFlag.HIDE_ADDITIONAL_TOOLTIP);
            });
            return item;
        }
        Material mat = Material.matchMaterial(normalized);
        if (mat == null || !mat.isItem() || mat.isAir()) mat = Material.NAME_TAG;
        ItemStack item = new ItemStack(mat);
        item.editMeta(meta -> {
            meta.displayName(CommunityMenus.text(title.startsWith("&") ? title : "&a" + title));
            meta.lore(lore.stream().map(line -> CommunityMenus.text(line.isEmpty() ? "" : (line.startsWith("&") ? line : "&7" + line))).toList());
            meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES, ItemFlag.HIDE_ADDITIONAL_TOOLTIP);
        });
        return item;
    }

    static String extractFromHand(ItemStack item) {
        if (item == null || item.getType().isAir()) return null;
        if (item.getType() == Material.PLAYER_HEAD && item.getItemMeta() instanceof SkullMeta skull) {
            var profile = skull.getPlayerProfile();
            if (profile != null) {
                for (ProfileProperty prop : profile.getProperties()) {
                    if ("textures".equals(prop.getName()) && prop.getValue() != null && !prop.getValue().isBlank()) {
                        String extracted = compactHeadValue(prop.getValue());
                        if (extracted != null) return HEAD_PREFIX + extracted;
                    }
                }
            }
        }
        return item.getType().name();
    }

    static String compactHeadValue(String base64) {
        if (base64 == null || base64.isBlank()) return null;
        try {
            String decoded = new String(Base64.getDecoder().decode(base64.strip()), StandardCharsets.UTF_8);
            Matcher matcher = TEXTURE_URL_HASH.matcher(decoded);
            if (matcher.find()) {
                return matcher.group(1).toLowerCase(Locale.ROOT);
            }
        } catch (IllegalArgumentException ignored) {
            // Keep raw value below if within storage limit.
        }
        String trimmed = base64.strip();
        return trimmed.length() <= 500 ? trimmed : null;
    }

    static String describeIcon(String rawIcon) {
        String normalized = normalize(rawIcon);
        String head = headValue(normalized);
        if (head != null) {
            String shortHash = head.length() > 12 ? head.substring(0, 12) + "…" : head;
            return "自定义头颅 (" + shortHash + ")";
        }
        return normalized;
    }
}
