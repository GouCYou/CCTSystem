package cn.cctstudio.cctsystem.platform.paper;

import com.destroystokyo.paper.profile.PlayerProfile;
import com.destroystokyo.paper.profile.ProfileProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.entity.Player;

final class PaperNicknameProfiles {
    static final String REAL = "@real";
    private static final String RANDOM_PREFIX = "~";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Map<String, ProfileProperty> RANDOM_PRESETS = loadRandomPresets();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final Map<UUID, Optional<ProfileProperty>> originalTextures = new HashMap<>();
    private final Map<String, CachedSkin> textures = new ConcurrentHashMap<>();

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
        CachedSkin cached = textures.get(key);
        if (cached != null && cached.expires().isAfter(Instant.now())) {
            return CompletableFuture.completedFuture(Optional.of(cached.property()));
        }
        if (!key.matches("[a-z0-9_]{1,16}")) {
            return CompletableFuture.failedFuture(new SkinUnavailableException());
        }
        return getJson("https://api.mojang.com/users/profiles/minecraft/" + key)
            .thenCompose(profile -> {
                String id = profile.path("id").asText();
                if (!id.matches("[a-fA-F0-9]{32}")) throw new SkinUnavailableException();
                return getJson("https://sessionserver.mojang.com/session/minecraft/profile/" + id + "?unsigned=false");
            })
            .handle((profile, failure) -> {
                if (failure != null) throw new SkinUnavailableException();
                ProfileProperty property = signedTexture(profile);
                if (textures.size() >= 256) textures.clear();
                textures.put(key, new CachedSkin(property, Instant.now().plus(Duration.ofMinutes(15))));
                return Optional.of(property);
            });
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
                JsonNode skin = entry.getValue();
                presets.put(entry.getKey().toLowerCase(Locale.ROOT),
                    new ProfileProperty("textures", skin.path("value").asText(), skin.path("signature").asText()));
            });
            return Map.copyOf(presets);
        } catch (IOException exception) {
            throw new IllegalStateException("Unable to load bundled nickname skin profiles", exception);
        }
    }

    private CompletableFuture<JsonNode> getJson(String url) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(6)).build();
        return requestJson(request, true);
    }

    private CompletableFuture<JsonNode> requestJson(HttpRequest request, boolean retry) {
        return http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray()).handle((response, failure) -> {
            if (retry && (failure != null || response.statusCode() == 429 || response.statusCode() >= 500)) {
                return requestJson(request, false);
            }
            if (failure != null) return CompletableFuture.<JsonNode>failedFuture(failure);
            return CompletableFuture.completedFuture(parseJson(response));
        }).thenCompose(result -> result);
    }

    private static JsonNode parseJson(HttpResponse<byte[]> response) {
        if (response.statusCode() != 200 || response.body().length > 32768) {
            throw new SkinUnavailableException();
        }
        try {
            return JSON.readTree(response.body());
        } catch (IOException exception) {
            throw new SkinUnavailableException();
        }
    }

    private static ProfileProperty signedTexture(JsonNode profile) {
        for (JsonNode property : profile.path("properties")) {
            if (!property.path("name").asText().equals("textures")) continue;
            String value = property.path("value").asText();
            String signature = property.path("signature").asText();
            if (signature.isBlank() || signature.length() > 2048 || value.length() > 8192) continue;
            try {
                if (JSON.readTree(Base64.getDecoder().decode(value)).path("textures").path("SKIN").has("url")) {
                    return new ProfileProperty("textures", value, signature);
                }
            } catch (IOException | IllegalArgumentException exception) {
                throw new SkinUnavailableException();
            }
        }
        throw new SkinUnavailableException();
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

    private record CachedSkin(ProfileProperty property, Instant expires) { }

    static final class SkinUnavailableException extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }
}
