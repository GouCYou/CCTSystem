package cn.cctstudio.cctsystem.platform.paper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.cctstudio.cctsystem.core.concurrent.PlatformTaskExecutor;
import cn.cctstudio.cctsystem.core.config.BridgeConfig;
import cn.cctstudio.cctsystem.core.config.CctConfig;
import cn.cctstudio.cctsystem.core.provider.ProviderRegistry;
import cn.cctstudio.cctsystem.exchange.ExchangeQuotaResetResult;
import cn.cctstudio.cctsystem.exchange.ExchangeQuote;
import cn.cctstudio.cctsystem.exchange.ExchangeRequest;
import cn.cctstudio.cctsystem.exchange.ExchangeResult;
import cn.cctstudio.cctsystem.exchange.ExchangeService;
import cn.cctstudio.cctsystem.exchange.ExchangeServiceProvider;
import cn.cctstudio.cctsystem.identity.IdentityProvider;
import cn.cctstudio.cctsystem.identity.IdentityService;
import cn.cctstudio.cctsystem.identity.PlayerIdentity;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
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
            List.of("help", "store", "reload", "member", "discount", "discountcode", "redeem", "mail", "prefix", "suffix", "wallet", "exchange", "progression"),
            admin.onTabComplete(sender, null, "cctadmin", new String[] {""})
        );
        assertEquals(
            List.of("reload"),
            admin.onTabComplete(sender, null, "cctadmin", new String[] {"store", ""})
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

    @Test
    void completesExchangeResetSubcommandsAndTargets() {
        PaperPromotionAdminCommand admin = commandWithPlayers(List.of("Steve", "GouC", "www_YZY"));
        CommandSender sender = senderWithPermission(true);

        assertEquals(
            List.of("reset", "help"),
            admin.onTabComplete(sender, null, "cctadmin", new String[] {"exchange", ""})
        );
        assertEquals(
            List.of("@all", "all", "GouC", "Steve", "www_YZY"),
            admin.onTabComplete(sender, null, "cctadmin", new String[] {"exchange", "reset", ""})
        );
        assertEquals(
            List.of("@all"),
            admin.onTabComplete(sender, null, "cctadmin", new String[] {"exchange", "reset", "@"})
        );
        assertEquals(
            List.of("GouC"),
            admin.onTabComplete(sender, null, "cctadmin", new String[] {"exchange", "reset", "go"})
        );
        assertEquals(
            List.of(),
            admin.onTabComplete(senderWithPermission(false), null, "cctadmin", new String[] {"exchange", "reset", ""})
        );
    }

    @Test
    void executesExchangeResetForSinglePlayerAndAllPlayers() {
        UUID goucUuid = UUID.fromString("11111111-1111-1111-1111-111111111111");
        LocalDate weekStart = LocalDate.parse("2026-11-23");
        Instant nextMonday = Instant.parse("2026-11-29T16:00:00Z"); // 2026-11-30 00:00 Asia/Shanghai
        AtomicReference<UUID> lastSingleReset = new AtomicReference<>();
        AtomicInteger allResetCount = new AtomicInteger();

        ProviderRegistry providers = new ProviderRegistry();
        providers.register(IdentityProvider.KEY, new IdentityService() {
            @Override
            public CompletionStage<PlayerIdentity> recordSeen(UUID playerUuid, String displayName, Instant seenAt) {
                throw new UnsupportedOperationException();
            }

            @Override
            public CompletionStage<Optional<PlayerIdentity>> findByUuid(UUID playerUuid) {
                return CompletableFuture.completedFuture(Optional.empty());
            }

            @Override
            public CompletionStage<Optional<PlayerIdentity>> findByName(String playerName) {
                if ("gouc".equalsIgnoreCase(playerName)) {
                    return CompletableFuture.completedFuture(Optional.of(new PlayerIdentity(goucUuid, "GouC")));
                }
                return CompletableFuture.completedFuture(Optional.empty());
            }
        });
        providers.register(ExchangeServiceProvider.KEY, new ExchangeService() {
            @Override
            public CompletionStage<ExchangeQuote> quote(UUID playerUuid, String sourceId) {
                throw new UnsupportedOperationException();
            }

            @Override
            public CompletionStage<ExchangeResult> execute(ExchangeRequest request) {
                throw new UnsupportedOperationException();
            }

            @Override
            public CompletionStage<ExchangeQuotaResetResult> resetWeeklyQuota(UUID playerUuid) {
                lastSingleReset.set(playerUuid);
                return CompletableFuture.completedFuture(
                    new ExchangeQuotaResetResult(weekStart, nextMonday, 1, 240)
                );
            }

            @Override
            public CompletionStage<ExchangeQuotaResetResult> resetAllWeeklyQuotas() {
                allResetCount.incrementAndGet();
                return CompletableFuture.completedFuture(
                    new ExchangeQuotaResetResult(weekStart, nextMonday, 3, 680)
                );
            }
        });

        PlatformTaskExecutor immediateMain = new PlatformTaskExecutor() {
            @Override
            public <T> CompletableFuture<T> callMain(Callable<T> task) {
                try {
                    return CompletableFuture.completedFuture(task.call());
                } catch (Exception exception) {
                    return CompletableFuture.failedFuture(exception);
                }
            }

            @Override
            public boolean isMainThread() {
                return true;
            }

            @Override
            public java.util.concurrent.Executor asyncExecutor() {
                return Runnable::run;
            }
        };

        CctConfig config = new CctConfig(
            "test-net",
            "test-node",
            "survival",
            Set.of(),
            null,
            new BridgeConfig(false, "", "", 10, 8),
            new LinkedHashMap<>()
        );
        PaperPromotionAdminCommand admin = new PaperPromotionAdminCommand(
            providers, immediateMain, config, null, null, null, null, null, FIXED_CLOCK, () -> List.of("GouC")
        );

        List<String> sent = new ArrayList<>();
        CommandSender sender = recordingSender(true, sent);

        admin.onCommand(sender, null, "cctadmin", new String[] {"exchange", "reset", "gouc"});
        assertEquals(goucUuid, lastSingleReset.get());
        assertTrue(sent.getLast().contains("GouC"));
        assertTrue(sent.getLast().contains("240"));
        assertTrue(sent.getLast().contains("2026-11-30 00:00"));

        admin.onCommand(sender, null, "cctadmin", new String[] {"exchange", "reset", "@all"});
        admin.onCommand(sender, null, "cctadmin", new String[] {"exchange", "reset", "all"});
        assertEquals(2, allResetCount.get());
        assertTrue(sent.getLast().contains("3 位玩家"));
        assertTrue(sent.getLast().contains("680"));
        assertTrue(sent.getLast().contains("2026-11-30 00:00"));

        admin.onCommand(sender, null, "cctadmin", new String[] {"exchange", "reset", "Nobody"});
        assertTrue(sent.getLast().contains("未找到玩家"));

        admin.onCommand(sender, null, "cctadmin", new String[] {"exchange", "help"});
        assertTrue(sent.getLast().contains("/cctadmin exchange reset <玩家|all|@all>"));
    }

    private static CommandSender recordingSender(boolean admin, List<String> messages) {
        return (CommandSender) Proxy.newProxyInstance(
            CommandSender.class.getClassLoader(),
            new Class<?>[] {CommandSender.class},
            (proxy, method, args) -> {
                if ("hasPermission".equals(method.getName())) {
                    return admin;
                }
                if ("getName".equals(method.getName())) {
                    return "AdminConsole";
                }
                if ("sendMessage".equals(method.getName()) && args != null && args.length > 0 && args[0] != null) {
                    messages.add(String.valueOf(args[0]));
                    return null;
                }
                if (method.getReturnType() == boolean.class) {
                    return false;
                }
                return null;
            }
        );
    }
}
