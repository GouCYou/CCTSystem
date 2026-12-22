package cn.cctstudio.cctsystem.platform.paper;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;

final class NicknameSkinLookup {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long FRESH = Duration.ofHours(1).toMillis();
    private static final long STALE = Duration.ofDays(7).toMillis();
    private final Path directory;
    private final Executor executor;
    private final Function<String, JsonNode> fetch;
    private final Map<String, CompletableFuture<Skin>> pending = new ConcurrentHashMap<>();
    private final Map<String, Skin> memory = new ConcurrentHashMap<>();
    private static final System.Logger LOG = System.getLogger(NicknameSkinLookup.class.getName());
    private static final HttpClient CLIENT = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3)).build();

    record Skin(String name, String id, String value, String signature, long saved) {}
    static final class Failure extends RuntimeException {
        private static final long serialVersionUID = 1L;
        final String reason;
        Failure(String reason) { super(reason); this.reason = reason; }
    }

    NicknameSkinLookup(Path directory, Executor executor, Function<String, JsonNode> fetch) {
        this.directory = directory;
        this.executor = executor;
        this.fetch = fetch;
    }

    CompletableFuture<Skin> resolve(String key) {
        if (!key.matches("[a-z0-9_]{1,16}")) return CompletableFuture.failedFuture(new Failure("not-found"));
        var future = pending.computeIfAbsent(key, k -> CompletableFuture.supplyAsync(() -> lookup(k), executor));
        future.whenComplete((result, error) -> pending.remove(key, future));
        return future;
    }

    private Skin lookup(String key) {
        // Bounded disk slots. Always check the stored name before using a slot.
        Path file = directory.resolve(Math.floorMod(key.hashCode(), 1024) + ".json");
        Skin old = memory.get(key);
        if (old == null && Files.isRegularFile(file)) {
            try {
                Skin entry = JSON.readValue(file.toFile(), Skin.class);
                if (entry != null && key.equals(entry.name()) && entry.saved() <= System.currentTimeMillis()) {
                    verify(entry);
                    old = entry;
                }
            } catch (IOException | RuntimeException ignored) { /* Refresh corrupt entries. */ }
        }
        long now = System.currentTimeMillis();
        if (old != null && now - old.saved() < FRESH) return remember(old);
        String id = null;
        try {
            id = account(key);
            Skin skin = profile(key, id);
            try {
                Files.createDirectories(directory);
                Path temp = Files.createTempFile(directory, "skin-", ".tmp");
                try {
                    JSON.writeValue(temp.toFile(), skin);
                    Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } finally { Files.deleteIfExists(temp); }
            } catch (IOException e) { LOG.log(System.Logger.Level.WARNING, "Cannot cache nickname skin", e); }
            return remember(skin);
        } catch (Failure e) {
            LOG.log(System.Logger.Level.WARNING, "Nickname skin lookup failed for " + key + ": " + e.reason);
            if (old != null && now - old.saved() < STALE && (id == null || id.equals(old.id()))
                && Set.of("rate", "timeout", "network", "service").contains(e.reason)) return remember(old);
            throw e;
        }
    }

    private Skin remember(Skin skin) {
        if (memory.size() >= 256) memory.clear();
        memory.put(skin.name(), skin);
        return skin;
    }

    private String account(String key) {
        Failure first = null;
        for (String base : List.of("https://api.mojang.com/users/profiles/minecraft/",
                "https://api.minecraftservices.com/minecraft/profile/lookup/name/")) {
            try {
                JsonNode account = fetch.apply(base + key);
                String id = account.path("id").asText();
                if (!id.matches("[a-fA-F0-9]{32}") || !key.equalsIgnoreCase(account.path("name").asText()))
                    throw new Failure("invalid");
                return id;
            } catch (Failure e) {
                if (first != null) throw prefer(first, e);
                first = e;
            }
        }
        throw first;
    }

    private static Failure prefer(Failure a, Failure b) {
        if (a.reason.equals("rate") || b.reason.equals("service") || b.reason.equals("not-found")) return a;
        return b;
    }

    private Skin profile(String key, String id) {
        try {
            return parse(key, id, fetch.apply("https://sessionserver.mojang.com/session/minecraft/profile/" + id + "?unsigned=false"));
        } catch (Failure first) {
            if (first.reason.equals("empty")) throw first;
            try {
                return parse(key, id, fetch.apply("https://api.minetools.eu/profile/" + id).path("raw"));
            } catch (Failure second) {
                LOG.log(System.Logger.Level.WARNING, "Skin profile " + key + ": Mojang=" + first.reason + ", MineTools=" + second.reason);
                throw first.reason.equals("not-found") ? new Failure("service") : first;
            }
        }
    }

    private static Skin parse(String key, String id, JsonNode data) {
        for (JsonNode p : data.path("properties")) {
            if (!"textures".equals(p.path("name").asText())) continue;
            Skin skin = new Skin(key, id, p.path("value").asText(), p.path("signature").asText(), System.currentTimeMillis());
            verify(skin);
            return skin;
        }
        throw new Failure("invalid");
    }

    private static void verify(Skin skin) {
        try (var in = NicknameSkinLookup.class.getResourceAsStream("/nickname-profile-keys.txt")) {
            if (in == null || skin.value().length() > 8192 || skin.signature().length() > 2048) throw new Failure("invalid");
            var decoder = Base64.getDecoder();
            for (String key : new String(in.readAllBytes(), StandardCharsets.US_ASCII).lines().toList()) {
                Signature check = Signature.getInstance("SHA1withRSA");
                check.initVerify(KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(decoder.decode(key))));
                check.update(skin.value().getBytes(StandardCharsets.US_ASCII));
                if (!check.verify(decoder.decode(skin.signature()))) continue;
                JsonNode payload = JSON.readTree(decoder.decode(skin.value()));
                if (payload == null || !payload.path("profileId").asText().equalsIgnoreCase(skin.id())
                    || !payload.path("profileName").asText().equalsIgnoreCase(skin.name())) throw new Failure("invalid");
                if (payload.path("textures").path("SKIN").path("url").asText().isBlank()) throw new Failure("empty");
                return;
            }
        } catch (IOException | GeneralSecurityException | IllegalArgumentException e) { throw new Failure("invalid"); }
        throw new Failure("invalid");
    }

    static JsonNode request(String url) {
        var request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5)).build();
        try {
            var response = CLIENT.send(request, HttpResponse.BodyHandlers.ofByteArray());
            switch (response.statusCode()) {
                case 204, 404 -> throw new Failure("not-found");
                case 429 -> throw new Failure("rate");
                case 408, 504 -> throw new Failure("timeout");
                case 200 -> { }
                default -> throw new Failure("service");
            }
            if (response.body().length > 65536) throw new Failure("invalid");
            JsonNode data = JSON.readTree(response.body());
            if (data == null) throw new Failure("invalid");
            return data;
        } catch (HttpTimeoutException e) { throw new Failure("timeout"); }
        catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw new Failure("invalid"); }
        catch (IOException e) { throw new Failure("network"); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new Failure("network"); }
    }
}
