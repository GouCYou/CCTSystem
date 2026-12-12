package cn.cctstudio.cctsystem.platform.paper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.cctstudio.cctsystem.core.config.BridgeConfig;
import cn.cctstudio.cctsystem.core.config.CctConfig;
import cn.cctstudio.cctsystem.core.provider.ProviderRegistry;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import org.bukkit.command.CommandSender;
import org.junit.jupiter.api.Test;

class PaperPromotionAdminCommandTest {
    private static final Clock FIXED_CLOCK = Clock.fixed(
        Instant.parse("2026-11-25T05:30:00Z"),
        ZoneId.of("Asia/Shanghai")
    );

    private static PaperPromotionAdminCommand commandWithPlayers(List<String> players) {
        CctConfig config = new CctConfig(
            "test-net",
            "test-node",
            "survival",
            Set.of(),
            null,
            new BridgeConfig(false, "", "", 10, 8),
            new LinkedHashMap<>()
        );
        return new PaperPromotionAdminCommand(
            new ProviderRegistry(),
            null,
            config,
            null,
            null,
            null,
            null,
            null,
            FIXED_CLOCK,
            () -> players
        );
    }

    private static CommandSender senderWithPermission(boolean admin) {
        return (CommandSender) Proxy.newProxyInstance(
            CommandSender.class.getClassLoader(),
            new Class<?>[] {CommandSender.class},
            (proxy, method, args) -> {
                if ("hasPermission".equals(method.getName())) {
                    return admin;
                }
                if (method.getReturnType() == boolean.class) {
                    return false;
                }
                return null;
            }
        );
    }

    @Test
    void deniesTabCompletionWithoutAdminPermission() {
        PaperPromotionAdminCommand admin = commandWithPlayers(List.of("GouC", "Steve"));
        CommandSender player = senderWithPermission(false);

        assertEquals(List.of(), admin.onTabComplete(player, null, "cctadmin", new String[] {""}));
        assertEquals(List.of(), admin.onTabComplete(player, null, "cctadmin", new String[] {"member", "info", ""}));
    }

    @Test
    void filtersRootSubcommandsByPrefix() {
        PaperPromotionAdminCommand admin = commandWithPlayers(List.of("GouC"));
        CommandSender sender = senderWithPermission(true);

        assertEquals(
            List.of("help", "reload", "member", "discount", "discountcode", "redeem", "mail", "prefix", "suffix"),
            admin.onTabComplete(sender, null, "cctadmin", new String[] {""})
        );
        assertEquals(
            List.of("discount", "discountcode"),
            admin.onTabComplete(sender, null, "cctadmin", new String[] {"dis"})
        );
        assertEquals(
            List.of("member", "mail"),
            admin.onTabComplete(sender, null, "cctadmin", new String[] {"m"})
        );
    }

    @Test
    void completesOnlinePlayersForAllMemberActionsWithPrefixAndContainsFallback() {
        PaperPromotionAdminCommand admin = commandWithPlayers(List.of("Steve", "GouC", "CN_POPCAT", "www_YZY"));
        CommandSender sender = senderWithPermission(true);

        for (String action : List.of("info", "grant", "extend", "reclaim", "remove", "pause", "resume", "expiry")) {
            assertEquals(
                List.of("CN_POPCAT", "GouC", "Steve", "www_YZY"),
                admin.onTabComplete(sender, null, "cctadmin", new String[] {"member", action, ""}),
                "Expected sorted player names for member " + action
            );
        }
        assertEquals(
            List.of("GouC"),
            admin.onTabComplete(sender, null, "cctadmin", new String[] {"member", "info", "go"})
        );
        assertEquals(
            List.of("www_YZY"),
            admin.onTabComplete(sender, null, "cctadmin", new String[] {"member", "info", "yzy"})
        );
    }

    @Test
    void completesMemberTiersDaysAndExpiryDateTime() {
        PaperPromotionAdminCommand admin = commandWithPlayers(List.of("GouC"));
        CommandSender sender = senderWithPermission(true);

        assertEquals(
            List.of("vip", "vip_plus", "mvp", "mvp_plus"),
            admin.onTabComplete(sender, null, "cctadmin", new String[] {"member", "grant", "GouC", ""})
        );
        assertEquals(
            List.of("vip", "vip_plus"),
            admin.onTabComplete(sender, null, "cctadmin", new String[] {"member", "extend", "GouC", "vi"})
        );
        assertEquals(
            List.of("7", "30", "90", "180", "365"),
            admin.onTabComplete(sender, null, "cctadmin", new String[] {"member", "grant", "GouC", "vip", ""})
        );
        assertEquals(
            List.of("2026-11-25", "2026-12-02", "2026-12-25"),
            admin.onTabComplete(sender, null, "cctadmin", new String[] {"member", "expiry", "GouC", ""})
        );
        assertEquals(
            List.of("00:00", "12:00", "23:59", "13:30"),
            admin.onTabComplete(sender, null, "cctadmin", new String[] {"member", "expiry", "GouC", "2026-12-25", ""})
        );
    }

    @Test
    void completesPrefixSuffixAndMailPlayers() {
        PaperPromotionAdminCommand admin = commandWithPlayers(List.of("Alex", "GouC"));
        CommandSender sender = senderWithPermission(true);

        assertEquals(
            List.of("Alex", "GouC"),
            admin.onTabComplete(sender, null, "cctadmin", new String[] {"suffix", "add", ""})
        );
        assertEquals(
            List.of("-1", "7", "30", "90", "365"),
            admin.onTabComplete(sender, null, "cctadmin", new String[] {"prefix", "add", "GouC", ""})
        );
        assertEquals(
            List.of("GouC"),
            admin.onTabComplete(sender, null, "cctadmin", new String[] {"mail", "send", "g"})
        );
        assertEquals(
            List.of(),
            admin.onTabComplete(sender, null, "cctadmin", new String[] {"mail", "edit", ""})
        );
    }

    @Test
    void completesDiscountAndDiscountCodeWithoutCrossCollision() {
        PaperPromotionAdminCommand admin = commandWithPlayers(List.of("GouC"));
        CommandSender sender = senderWithPermission(true);

        assertEquals(
            List.of("membership"),
            admin.onTabComplete(sender, null, "cctadmin", new String[] {"discount", "create", ""})
        );
        assertEquals(
            List.of("all", "vip", "vip_plus", "mvp", "mvp_plus"),
            admin.onTabComplete(sender, null, "cctadmin", new String[] {
                "discount", "create", "membership", "20%", "2026-12-02", "23:59", ""
            })
        );
        assertEquals(
            List.of("random"),
            admin.onTabComplete(sender, null, "cctadmin", new String[] {"discountcode", "create", ""})
        );
        assertEquals(
            List.of("now", "2026-11-25T13:30"),
            admin.onTabComplete(sender, null, "cctadmin", new String[] {
                "discountcode", "create", "SALE20", "20%", "all", ""
            })
        );
        assertEquals(
            List.of("permanent", "2026-12-02T23:59", "2026-12-25T23:59"),
            admin.onTabComplete(sender, null, "cctadmin", new String[] {
                "discountcode", "create", "SALE20", "20%", "all", "now", ""
            })
        );
        assertEquals(
            List.of("random"),
            admin.onTabComplete(sender, null, "cctadmin", new String[] {"discountcode", "edit", "some-uuid", ""})
        );
        assertEquals(
            List.of("1", "3", "5", "unlimited"),
            admin.onTabComplete(sender, null, "cctadmin", new String[] {
                "discountcode", "edit", "some-uuid", "SALE20", "20%", "all", "now", "permanent", ""
            })
        );
    }

    @Test
    void completesRedeemGeneratePointsAndMembershipArguments() {
        PaperPromotionAdminCommand admin = commandWithPlayers(List.of("GouC"));
        CommandSender sender = senderWithPermission(true);

        assertEquals(
            List.of("100", "500", "1000", "2000", "5000"),
            admin.onTabComplete(sender, null, "cctadmin", new String[] {"redeem", "generate", "points", "10", "1", ""})
        );
        assertEquals(
            List.of("7", "30", "90", "365", "never"),
            admin.onTabComplete(sender, null, "cctadmin", new String[] {
                "redeem", "generate", "points", "10", "1", "500", ""
            })
        );
        assertEquals(
            List.of("vip", "vip_plus", "mvp", "mvp_plus"),
            admin.onTabComplete(sender, null, "cctadmin", new String[] {
                "redeem", "generate", "membership", "5", "1", ""
            })
        );
        assertEquals(
            List.of("7", "30", "90", "180", "365"),
            admin.onTabComplete(sender, null, "cctadmin", new String[] {
                "redeem", "generate", "membership", "5", "1", "mvp", ""
            })
        );
        assertTrue(
            admin.onTabComplete(sender, null, "cctadmin", new String[] {
                "redeem", "generate", "membership", "5", "1", "mvp", "30", "n"
            }).equals(List.of("never"))
        );
    }
}
