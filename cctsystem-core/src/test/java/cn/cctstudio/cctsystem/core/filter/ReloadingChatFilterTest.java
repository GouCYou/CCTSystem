package cn.cctstudio.cctsystem.core.filter;

import static org.junit.jupiter.api.Assertions.assertEquals;

import cn.cctstudio.cctsystem.core.logging.CctLogger;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class ReloadingChatFilterTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void savesAtomicallyAppliesImmediatelyAndRejectsStaleEdits() throws Exception {
        ReloadingChatFilter filter = filter("{\"enabled\":true,\"words\":[\"old\"]}");
        var before = filter.document();
        var after = filter.saveDocument("{\"enabled\":true,\"words\":[\"new\"]}", before.revision());
        assertEquals("*** old", filter.filter("new old"));
        assertEquals(before.content(), Files.readString(filter.file().resolveSibling("chat-filter.json.bak")));
        org.junit.jupiter.api.Assertions.assertNotEquals(before.revision(), after.revision());
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
            () -> filter.saveDocument(before.content(), before.revision()));
        org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class,
            () -> filter.saveDocument("{broken", after.revision()));
        assertEquals(after.content(), filter.document().content());
    }

    @Test
    void preservesVisibleLengthAndMatchesSeparatedText() throws Exception {
        ReloadingChatFilter filter = filter("""
            {
              "enabled": true,
              "replacement": "*",
              "reloadSeconds": 5,
              "ignoreSeparators": true,
              "normalizeLeetspeak": true,
              "words": ["坏话", "ＡＢＣ", "8964", "fuck", "penis", "dick", "pussy", "ez"],
              "allowlist": [],
              "commands": {"msg": 1, "cct shout": 0}
            }
            """);

        assertEquals("这句***需要处理", filter.filter("这句坏-话需要处理"));
        assertEquals("***", filter.filter("abc"));
        assertEquals("*******", filter.filter("8.9.6.4"));
        assertEquals("*******", filter.filter("f.u.c.k"));
        assertEquals("*****", filter.filter("penis"));
        assertEquals("****", filter.filter("d1ck"));
        assertEquals("*****", filter.filter("pu$$y"));
        assertEquals("太**了", filter.filter("太ez了"));
        assertEquals("freeze", filter.filter("freeze"));
        assertEquals("/msg Player 你说**", filter.filterCommand("/msg Player 你说坏话"));
        assertEquals("/cct shout 你说**", filter.filterCommand("/cct shout 你说坏话"));
    }

    @Test
    void allowlistProtectsContainedTerm() throws Exception {
        ReloadingChatFilter filter = filter("""
            {
              "enabled": true,
              "replacement": "*",
              "reloadSeconds": 5,
              "ignoreSeparators": true,
              "normalizeLeetspeak": true,
              "words": ["坏话"],
              "allowlist": ["不是坏话"],
              "commands": {}
            }
            """);

        assertEquals("这不是坏话", filter.filter("这不是坏话"));
        assertEquals("这是**", filter.filter("这是坏话"));
    }

    @Test
    void auditRetainsMatchingRuleThroughNormalizationAndRespectsAllowlist() throws Exception {
        ReloadingChatFilter filter = filter("""
            {"enabled":true,"ignoreSeparators":true,"normalizeLeetspeak":true,
             "words":["fuck","坏话"],"allowlist":["不是坏话"],"commands":{"msg":1,"pc":0}}
            """);
        var result = filter.analyze("不是坏话 f.u.c.k f.u.c.k");
        assertEquals(java.util.List.of("fuck"), result.matchedWords());
        assertEquals("不是坏话 ******* *******", result.filtered());
        var command = filter.analyzeCommand("/cmi msg Player 坏话");
        assertEquals(java.util.List.of("坏话"), command.matchedWords());
        assertEquals("/cmi msg Player **", command.filtered());
        org.junit.jupiter.api.Assertions.assertTrue(filter.isChatCommand("/cmi msg Player hi"));
        org.junit.jupiter.api.Assertions.assertTrue(filter.isChatCommand("/minecraft:msg Player hi"));
        org.junit.jupiter.api.Assertions.assertFalse(filter.isChatCommand("/pc"));
        org.junit.jupiter.api.Assertions.assertFalse(filter.isChatCommand("/login secret"));
    }

    @Test void filtersExternalServersWithoutBlockingLocalAddressesOrVersions() throws Exception {
        var rules = filter("""
            {"enabled":true,"commands":{"msg":1},"words":[]}
            """);
        for (var address : java.util.List.of("203.0.113.7:25565","play.example.net","mc。example。cn",
            "mc . example . xyz : 19132","[2001:db8::42]:25565","2001:db8::a","play[.]example.com",
            "mc.exa&ample.net","ＭＣ．ＥＸＡＭＰＬＥ．ＣＯＭ","cctstudio.cn.example.org")) {
            assertEquals("来"+"*".repeat(address.length())+"玩",rules.filter("来"+address+"玩"),address);
        }
        for (var normal : java.util.List.of("1.21.11","26.4","在 123.5 64 -30.1","12:30:59","www.cctstudio.cn",
            "cctstudio.cn:25565","https://goucyou.github.io/","你好。明天见","999.999.999.999")) {
            assertEquals(normal,rules.filter(normal));
        }
        assertEquals("/msg Alex **********",rules.filterCommand("/msg Alex mc.test.cn"));
        assertEquals(java.util.List.of("***","****","***","欢迎"),rules.filterSign(java.util.List.of("mc.","test",".cn","欢迎")));
    }

    @Test void canConfigureAllowedHosts() throws Exception {
        var rules = filter("""
            {"enabled":true,"allowedServerHosts":["example.net"]}
            """);
        assertEquals("mc.example.net",rules.filter("mc.example.net"));
        assertEquals("*".repeat(14),rules.filter("badexample.net"));
        var doc = rules.document();
        rules.saveDocument("{\"enabled\":true,\"blockServerAddresses\":false}",doc.revision());
        assertEquals("test.org",rules.filter("test.org"));
    }

    private ReloadingChatFilter filter(String json) throws Exception {
        Path file = temporaryDirectory.resolve("chat-filter.json");
        Files.writeString(file, json);
        return new ReloadingChatFilter(file, null, new SilentLogger());
    }

    private static final class SilentLogger implements CctLogger {
        @Override public void info(String message) { }
        @Override public void warn(String message) { }
        @Override public void warn(String message, Throwable throwable) { }
        @Override public void error(String message, Throwable throwable) { }
    }
}
