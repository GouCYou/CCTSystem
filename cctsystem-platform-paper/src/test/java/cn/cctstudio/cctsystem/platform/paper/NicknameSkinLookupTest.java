package cn.cctstudio.cctsystem.platform.paper;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class NicknameSkinLookupTest {
    @TempDir Path dir;

    @Test void fallbackAndRestart() throws Exception {
        var json = new ObjectMapper();
        var data = json.readTree(getClass().getResourceAsStream("/signed-profile.json"));
        var calls = new AtomicInteger();
        var lookup = new NicknameSkinLookup(dir, Runnable::run, url -> {
            calls.incrementAndGet();
            if (url.contains("minecraftservices")) return data;
            if (url.contains("minetools")) return json.createObjectNode().set("raw", data);
            throw new NicknameSkinLookup.Failure("rate");
        });
        var skin = lookup.resolve("ryeunen").join();
        assertEquals(4, calls.get());
        assertEquals(skin, lookup.resolve("ryeunen").join());
        assertEquals(4, calls.get());
        var restart = new NicknameSkinLookup(dir, Runnable::run, url -> fail("cache miss"));
        assertEquals(skin, restart.resolve("ryeunen").join());
    }

    @Test void rejectDifferentUuid() throws Exception {
        var json = new ObjectMapper();
        var data = json.readTree(getClass().getResourceAsStream("/signed-profile.json"));
        var lookup = new NicknameSkinLookup(dir, Runnable::run, url -> url.contains("users/profiles")
            ? json.createObjectNode().put("name","ryeunen").put("id","0".repeat(32)) : data);
        assertEquals("invalid", assertThrows(CompletionException.class, () -> lookup.resolve("ryeunen").join()).getCause().getMessage());
    }

    @Test void errorsStayDistinct() {
        for (String code : new String[]{"not-found","rate","timeout","network","service"}) {
            var lookup = new NicknameSkinLookup(dir, Runnable::run, url -> { throw new NicknameSkinLookup.Failure(code); });
            assertEquals(code, assertThrows(CompletionException.class, () -> lookup.resolve("alex").join()).getCause().getMessage());
        }
    }
}
