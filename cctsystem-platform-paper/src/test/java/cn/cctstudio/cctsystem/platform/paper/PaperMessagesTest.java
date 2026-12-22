package cn.cctstudio.cctsystem.platform.paper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PaperMessagesTest {
    @TempDir Path directory;

    @Test
    void oldLanguageFileUsesBundledMessagesForNewKeys() throws Exception {
        Path file=directory.resolve("messages.yml");
        Files.writeString(file,"commands:\n  reloaded: '&a原有重载提示'\n");
        PaperMessages messages=new PaperMessages(file.toFile());
        assertEquals("&6折扣代码",messages.raw("discount-code.title"));
        assertEquals("&6折扣代码",messages.raw("discount-code.title","wrong fallback"));
        assertEquals("&a原有重载提示",messages.raw("commands.reloaded"));
        assertEquals("&cMissing message: absent.key",messages.raw("absent.key"));
        assertEquals("custom fallback",messages.raw("absent.key","custom fallback"));
    }

    @Test
    void installedCustomizationStillOverridesBundledDefaultAfterReload() throws Exception {
        Path file=directory.resolve("messages.yml");
        Files.writeString(file,"discount-code:\n  title: '&e我的折扣入口'\n");
        PaperMessages messages=new PaperMessages(file.toFile());
        assertEquals("&e我的折扣入口",messages.raw("discount-code.title"));
        assertEquals("&a应用",messages.raw("discount-code.apply"));
        Files.writeString(file,"discount-code:\n  title: '&6更新后的入口'\n");
        messages.reload();
        assertEquals("&6更新后的入口",messages.raw("discount-code.title"));
        assertEquals("&a应用",messages.raw("discount-code.apply"));
    }

    @Test
    void noticeRendersYellowChatComponentAndUpdatedForbiddenText() throws Exception {
        Path bundled=Path.of("..","cctsystem-distribution","src","main","resources","messages.yml");
        PaperMessages messages=new PaperMessages(bundled.toFile());
        var notice=messages.notice("menus.errors.forbidden");
        assertEquals(net.kyori.adventure.text.format.NamedTextColor.YELLOW,notice.color());
        assertEquals("你已经有更高的会员了",
            net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(notice));
        var stripped=messages.notice("rewards.no-permission");
        assertEquals(net.kyori.adventure.text.format.NamedTextColor.YELLOW,stripped.color());
    }

    @Test
    void oldHelpListAutomaticallyMergesMissingBundledCommandsWithoutDuplicates() throws Exception {
        Path file=directory.resolve("messages.yml");
        Files.writeString(file,"""
            commands:
              admin-help:
                - '&6&lCCTSystem 管理帮助'
                - '&e/v &7- 自定义隐身说明'
                - '&e/cctadmin reload &7- 旧版重载'
              player-help:
                - '&6&lCCTSystem'
                - '&e/cct me &7- 打开个人中心'
            """);
        PaperMessages messages=new PaperMessages(file.toFile());
        var adminHelp=messages.components("commands.admin-help").stream()
            .map(c->net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(c))
            .toList();
        var playerHelp=messages.components("commands.player-help").stream()
            .map(c->net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(c))
            .toList();
        org.junit.jupiter.api.Assertions.assertTrue(adminHelp.stream().anyMatch(s->s.contains("/v - 自定义隐身说明")));
        org.junit.jupiter.api.Assertions.assertEquals(1,adminHelp.stream().filter(s->s.startsWith("/cctadmin reload")).count());
        org.junit.jupiter.api.Assertions.assertTrue(adminHelp.stream().anyMatch(s->s.contains("/cctadmin exchange reset")));
        org.junit.jupiter.api.Assertions.assertTrue(adminHelp.stream().anyMatch(s->s.contains("/cctadmin wallet check")));
        org.junit.jupiter.api.Assertions.assertTrue(adminHelp.stream().anyMatch(s->s.contains("/cctadmin progression")));
        org.junit.jupiter.api.Assertions.assertTrue(playerHelp.stream().anyMatch(s->s.contains("/cct store")));
        org.junit.jupiter.api.Assertions.assertTrue(playerHelp.stream().anyMatch(s->s.contains("/cct wallet")));
        org.junit.jupiter.api.Assertions.assertTrue(playerHelp.stream().anyMatch(s->s.contains("/mail")));
    }
}
