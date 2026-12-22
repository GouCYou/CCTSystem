package cn.cctstudio.cctsystem.platform.paper;

import com.destroystokyo.paper.profile.PlayerProfile;
import com.destroystokyo.paper.profile.ProfileProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.bukkit.entity.Player;

final class PaperNicknameProfiles {
    static final String REAL = "@real";
    private static final String RANDOM_PREFIX = "~";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Map<String, ProfileProperty> RANDOM_PRESETS = loadRandomPresets();
    private final NicknameSkinLookup lookup;
    PaperNicknameProfiles(java.nio.file.Path directory, java.util.concurrent.Executor executor) {
        lookup = new NicknameSkinLookup(directory, executor, NicknameSkinLookup::request);
    }
    private final Map<UUID, Optional<ProfileProperty>> originalTextures = new HashMap<>();
    CompletableFuture<Optional<ProfileProperty>> resolve(Player player, String skin) {
        Optional<ProfileProperty> original = originalTexture(player);
        if (REAL.equals(skin) || skin.equalsIgnoreCase(player.getName())) {
            return CompletableFuture.completedFuture(original);
        }
        String source = label(skin);
        if (skin.startsWith(RANDOM_PREFIX)) {
            ProfileProperty preset = RANDOM_PRESETS.get(source.toLowerCase(Locale.ROOT));
            if (preset != null) return CompletableFuture.completedFuture(Optional.of(preset));
        }
        String account = switch (source.toLowerCase(Locale.ROOT)) {
            case "steve" -> "MHF_Steve";
            case "alex" -> "MHF_Alex";
            default -> source;
        };
        String key = account.toLowerCase(Locale.ROOT);
        return lookup.resolve(key).thenApply(result ->
            Optional.of(new ProfileProperty("textures", result.value(), result.signature())));
    }

    static String randomSelection(String account) {
        return RANDOM_PRESETS.containsKey(account.toLowerCase(Locale.ROOT)) ? RANDOM_PREFIX + account : account;
    }

    static String label(String skin) {
        return skin.startsWith(RANDOM_PREFIX) ? skin.substring(RANDOM_PREFIX.length()) : skin;
    }

    static boolean isPresetSelection(String value) {
        return value != null && value.startsWith(RANDOM_PREFIX)
            && RANDOM_PRESETS.containsKey(label(value).toLowerCase(Locale.ROOT));
    }

    private static Map<String, ProfileProperty> loadRandomPresets() {
        try (InputStream file = PaperNicknameProfiles.class.getResourceAsStream("/nickname-skin-presets.json")) {
            if (file == null) return Map.of();
            Map<String, ProfileProperty> presets = new HashMap<>();
            JSON.readTree(file).fields().forEachRemaining(entry -> {
                var skin = entry.getValue();
                presets.put(entry.getKey().toLowerCase(Locale.ROOT),
                    new ProfileProperty("textures", skin.path("value").asText(), skin.path("signature").asText()));
            });
            return Map.copyOf(presets);
        } catch (IOException exception) {
            throw new IllegalStateException("Unable to load bundled nickname skin profiles", exception);
        }
    }

    Optional<ProfileProperty> originalTexture(Player player) {
        return originalTextures.computeIfAbsent(player.getUniqueId(), ignored -> texture(player.getPlayerProfile()));
    }

    void apply(Player player, Optional<ProfileProperty> skin) {
        PlayerProfile profile = player.getPlayerProfile();
        profile.removeProperty("textures");
        skin.ifPresent(profile::setProperty);
        player.setPlayerProfile(profile);
    }

    void restore(Player player) {
        var original = originalTextures.remove(player.getUniqueId());
        if (original != null) apply(player, original);
    }

    void forget(Player player) {
        originalTextures.remove(player.getUniqueId());
    }

    private static Optional<ProfileProperty> texture(PlayerProfile profile) {
        return profile.getProperties().stream().filter(property -> property.getName().equals("textures")).findFirst();
    }
}
