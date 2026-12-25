package cn.cctstudio.cctsystem.platform.paper;

import cn.cctstudio.cctsystem.core.concurrent.PlatformTaskExecutor;
import cn.cctstudio.cctsystem.core.config.CctConfig;
import cn.cctstudio.cctsystem.core.logging.CctLogger;
import cn.cctstudio.cctsystem.core.provider.ProviderRegistry;
import cn.cctstudio.cctsystem.exchange.ExchangeQuotaResetResult;
import cn.cctstudio.cctsystem.exchange.ExchangeService;
import cn.cctstudio.cctsystem.exchange.ExchangeServiceProvider;
import cn.cctstudio.cctsystem.exchange.ExchangeWeeklyQuotaReset;
import cn.cctstudio.cctsystem.identity.IdentityProvider;
import cn.cctstudio.cctsystem.identity.IdentityService;
import cn.cctstudio.cctsystem.identity.PlayerIdentity;
import cn.cctstudio.cctsystem.membership.AdminMembershipAction;
import cn.cctstudio.cctsystem.membership.AdminMembershipRequest;
import cn.cctstudio.cctsystem.membership.MembershipService;
import cn.cctstudio.cctsystem.membership.MembershipServiceProvider;
import cn.cctstudio.cctsystem.membership.MembershipSummary;
import cn.cctstudio.cctsystem.promotion.CreatePromotionRequest;
import cn.cctstudio.cctsystem.promotion.Promotion;
import cn.cctstudio.cctsystem.promotion.PromotionService;
import cn.cctstudio.cctsystem.promotion.PromotionServiceProvider;
import cn.cctstudio.cctsystem.redeem.GenerateRedeemCodesRequest;
import cn.cctstudio.cctsystem.redeem.RedeemCodeService;
import cn.cctstudio.cctsystem.redeem.RedeemCodeServiceProvider;
import cn.cctstudio.cctsystem.redeem.RedeemReward;
import cn.cctstudio.cctsystem.storage.mysql.DatabaseAccess;
import cn.cctstudio.cctsystem.storage.mysql.DatabaseProvider;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;
import java.util.function.Supplier;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;

final class PaperPromotionAdminCommand implements CommandExecutor, TabCompleter {
    private static final DateTimeFormatter INPUT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final DateTimeFormatter OUTPUT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final DateTimeFormatter DATE_ONLY = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter TIME_ONLY = DateTimeFormatter.ofPattern("HH:mm");
    private static final DateTimeFormatter ISO_MINUTE = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm");

    CommunityMenus community;
    Runnable storeReload=()->{};
    private static final List<String> ROOT_SUBCOMMANDS = List.of(
        "help", "store", "reload", "member", "discount", "discountcode", "redeem", "mail", "prefix", "suffix", "wallet", "exchange", "progression"
    );
    private static final List<String> MEMBER_ACTIONS = List.of(
        "info", "grant", "extend", "reclaim", "remove", "pause", "resume", "expiry"
    );
    private static final List<String> MEMBER_TIER_ACTIONS = List.of("grant", "extend", "reclaim", "remove");
    private static final List<String> MEMBER_DAY_ACTIONS = List.of("grant", "extend");
    private static final List<String> AFFIX_ACTIONS = List.of("add", "remove", "list");
    private static final List<String> MAIL_ACTIONS = List.of("send", "edit", "list");
    private static final List<String> DISCOUNT_ACTIONS = List.of("create", "stop", "list", "info");
    private static final List<String> DISCOUNT_CODE_ACTIONS = List.of("create", "edit", "delete", "list");
    private static final List<String> DEFAULT_TIERS = List.of("vip", "vip_plus", "mvp", "mvp_plus");
    private static final List<String> DAY_PRESETS = List.of("7", "30", "90", "180", "365");
    private static final List<String> AFFIX_DAY_PRESETS = List.of("-1", "7", "30", "90", "365");
    private static final List<String> PERCENT_PRESETS = List.of("10%", "15%", "20%", "25%", "30%", "50%");
    private static final List<String> REDEEM_COUNT_PRESETS = List.of("1", "5", "10", "20", "50");
    private static final List<String> REDEEM_MAX_USES_PRESETS = List.of("1", "5", "10", "50", "100");
    private static final List<String> REDEEM_POINTS_PRESETS = List.of("100", "500", "1000", "2000", "5000");
    private static final List<String> REDEEM_VALIDITY_PRESETS = List.of("7", "30", "90", "365", "never");
    private static final List<String> PER_USER_LIMIT_PRESETS = List.of("1", "3", "5", "unlimited");
    private static final List<String> MAX_USERS_PRESETS = List.of("10", "50", "100", "unlimited");

    private final CctConfig config;
    private final ProviderRegistry providers;
    private final PlatformTaskExecutor platformTasks;
    private final CctLogger logger;
    private final ZoneId timezone;
    private final Clock clock;
    private final Supplier<List<String>> onlinePlayersSupplier;
    private final PaperMessages messages;
    private final PaperMenus menus;
    private final PaperTitleService titles;

    private final PaperMailbox mailbox;

    PaperPromotionAdminCommand(
        ProviderRegistry providers,
        PlatformTaskExecutor platformTasks,
        CctConfig config,
        CctLogger logger,
        PaperMessages messages,
        PaperMenus menus,
        PaperTitleService titles,
        PaperMailbox mailbox
    ) {
        this(
            providers,
            platformTasks,
            config,
            logger,
            messages,
            menus,
            titles,
            mailbox,
            Clock.system(ZoneId.of(config.promotion().timezone())),
            PaperPromotionAdminCommand::bukkitOnlinePlayerNames
        );
    }

    PaperPromotionAdminCommand(
        ProviderRegistry providers,
        PlatformTaskExecutor platformTasks,
        CctConfig config,
        CctLogger logger,
        PaperMessages messages,
        PaperMenus menus,
        PaperTitleService titles,
        PaperMailbox mailbox,
        Clock clock,
        Supplier<List<String>> onlinePlayersSupplier
    ) {
        this.config = config;
        this.providers = providers;
        this.platformTasks = platformTasks;
        this.logger = logger;
        this.timezone = ZoneId.of(config.promotion().timezone());
        this.clock = clock;
        this.onlinePlayersSupplier = onlinePlayersSupplier;
        this.messages = messages;
        this.menus = menus;
        this.titles = titles;
        this.mailbox = mailbox;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("cctsystem.admin")) {
            sender.sendMessage(messages.chat("commands.no-permission"));
            return true;
        }
        if (args.length > 0 && args[0].equalsIgnoreCase("store")) {
            if (community == null) {
                sender.sendMessage(CommunityMenus.text("&c当前实例未启用点券商店模块。"));
                return true;
            }
            if (args.length == 2 && args[1].equalsIgnoreCase("reload")) {
                community.reloadStore();
                sender.sendMessage(CommunityMenus.text("&a已重新加载点券商店配置。"));
                return true;
            }
            if (!(sender instanceof org.bukkit.entity.Player player)) {
                sender.sendMessage(messages.chat("commands.only-player"));
                return true;
            }
            community.storeEditor.openHome(player);
            return true;
        }
        if(args.length>0&&args[0].equalsIgnoreCase("wallet")){
            TicketCommands.admin(community,sender,args);
            return true;
        }
        if (args.length > 0 && args[0].equalsIgnoreCase("exchange")) {
            exchangeAdmin(sender, args);
            return true;
        }
        if (args.length == 0 || args[0].equalsIgnoreCase("help")) {
            usage(sender);
            return true;
        }
        if (args[0].equalsIgnoreCase("reload")) {
            try {
                if(args.length>2||args.length==2&&!args[1].equalsIgnoreCase("store")){
                    sender.sendMessage("/cctadmin reload [store]");
                    return true;
                }
                if(args.length==1){
                    messages.reload();
                    menus.reload();
                }
                storeReload.run();
                sender.sendMessage(messages.chat("commands.reloaded"));
            } catch (RuntimeException exception) {
                logger.warn("Unable to reload menu configuration", exception);
                sender.sendMessage(messages.chat("commands.reload-failed"));
            }
            return true;
        }
        if (args.length >= 1 && args[0].equalsIgnoreCase("mail")) {
            mailbox.admin(sender, args);
            return true;
        }
        if (args.length >= 1 && args[0].equalsIgnoreCase("progression")) {
            progressionAdmin(sender, args);
            return true;
        }
        if (args.length >= 1 && args[0].equalsIgnoreCase("discountcode")) {
            discountCode(sender,args); return true;
        }
        if (args.length >= 2 && args[0].equalsIgnoreCase("member")) {
            member(sender, args);
            return true;
        }
        if (args.length >= 2 && args[0].equalsIgnoreCase("redeem")) {
            redeem(sender, args);
            return true;
        }
        if (args.length >= 2 && (args[0].equalsIgnoreCase("prefix")
            || args[0].equalsIgnoreCase("suffix"))) {
            prefix(sender, args);
            return true;
        }
        if (args.length < 2 || !args[0].equalsIgnoreCase("discount")) {
            usage(sender);
            return true;
        }
        PromotionService service = providers.find(PromotionServiceProvider.KEY).orElse(null);
        if (service == null) {
            sender.sendMessage(messages.chat("admin.promotion-service-unavailable"));
            return true;
        }
        try {
            switch (args[1].toLowerCase(java.util.Locale.ROOT)) {
                case "create" -> create(sender, args, service);
                case "stop" -> stop(sender, args, service);
                case "list" -> list(sender, service);
                case "info" -> info(sender, args, service);
                default -> usage(sender);
            }
        } catch (IllegalArgumentException | DateTimeParseException exception) {
            sender.sendMessage(messages.chat("commands.invalid-arguments"));
            usage(sender);
        }
        return true;
    }

    private void progressionAdmin(CommandSender sender, String[] args) {
        if (community == null) {
            sender.sendMessage("成长与公会系统尚未初始化.");
            return;
        }
        if (args.length < 2 || args[1].equalsIgnoreCase("help")) {
            sender.sendMessage("用法：/cctadmin progression status | import <快照JSON路径> | rollback <批次ID> | freeze-slot <公会名> <1|2> <true|false> | switch-slot <公会名> <1|2> <项目代号> | grant-activity <玩家> <数量> <天数>");
            return;
        }
        String sub = args[1].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "status" -> {
                var p = community.progression;
                sender.sendMessage("规则版本=" + p.ruleVersion + " 影子模式=" + p.shadowMode
                    + " 个人=" + p.personalEnabled + " 公会=" + p.guildEnabled
                    + " 活动点券=" + p.activityPointsEnabled + " 哈希=" + p.configHash.substring(0, 12));
            }
            case "import" -> {
                if (args.length < 3) {
                    sender.sendMessage("用法：/cctadmin progression import <快照JSON路径>");
                    return;
                }
                java.nio.file.Path path = java.nio.file.Path.of(args[2]);
                if (!java.nio.file.Files.isRegularFile(path)) {
                    sender.sendMessage("找不到快照文件：" + path);
                    return;
                }
                community.db.tx(c -> {
                    try {
                        String raw = java.nio.file.Files.readString(path);
                        var node = ProgressionEngine.JSON.readTree(raw);
                        String batchId = node.path("batchId").asText("legacy-" + java.time.LocalDate.now());
                        var entries = HistoryMigrationService.parseSnapshot(raw);
                        return HistoryMigrationService.applyBatch(c, community.progression, batchId, entries);
                    } catch (Exception ex) {
                        throw new CommunityDb.Refused("导入失败：" + ex.getMessage());
                    }
                }).whenComplete((res, err) -> main(() -> {
                    if (err != null) sender.sendMessage("历史导入失败：" + (err.getCause() == null ? err.getMessage() : err.getCause().getMessage()));
                    else sender.sendMessage("历史迁移完成：总计 " + res.total() + "，生效 " + res.applied()
                        + "，跳过 " + res.skipped() + "，零差额 " + res.zeroDelta() + "，总补发经验 " + res.totalXpGranted());
                }));
            }
            case "rollback" -> {
                if (args.length < 3) {
                    sender.sendMessage("用法：/cctadmin progression rollback <批次ID>");
                    return;
                }
                String batchId = args[2];
                community.db.tx(c -> HistoryMigrationService.rollbackBatch(c, community.progression, batchId))
                    .whenComplete((res, err) -> main(() -> {
                        if (err != null) sender.sendMessage("回滚失败：" + (err.getCause() == null ? err.getMessage() : err.getCause().getMessage()));
                        else sender.sendMessage("历史迁移回滚完成：回滚 " + res.rolledBack() + " 人，跳过 " + res.skipped()
                            + "，扣回经验 " + res.totalXpReverted());
                    }));
            }
            case "freeze-slot" -> {
                if (args.length != 5 || !args[3].matches("[12]")) {
                    sender.sendMessage("用法：/cctadmin progression freeze-slot <公会名> <1|2> <true|false>");
                    return;
                }
                int slot = Integer.parseInt(args[3]);
                boolean freeze = Boolean.parseBoolean(args[4]);
                community.db.tx(c -> {
                    String gid = CommunityDb.one(c, "SELECT id FROM cct_groups WHERE kind='guild' AND name=? AND mode<>'pending' FOR UPDATE", args[2]);
                    CommunityDb.check(gid != null, "未找到公会");
                    java.time.LocalDate week = ProgressionFormula.beijingWeekStart(Instant.now());
                    GuildProgressionService.ensureDailyAndWeeklySlots(c, community.progression, gid, ProgressionFormula.beijingDay(Instant.now()), week);
                    CommunityDb.update(c, "UPDATE cct_guild_period SET frozen=? WHERE gid=? AND period_start=? AND period_type='WEEK' AND slot=?",
                        freeze, gid, java.sql.Date.valueOf(week), slot);
                    return "已" + (freeze ? "冻结" : "解冻") + "公会 " + args[2] + " 的周项目槽位 " + slot + ".";
                }).whenComplete((msg, err) -> main(() -> sender.sendMessage(err == null ? msg : "操作失败：" + err.getMessage())));
            }
            case "switch-slot" -> {
                if (args.length != 5 || !args[3].matches("[12]")) {
                    sender.sendMessage("用法：/cctadmin progression switch-slot <公会名> <1|2> <项目代号>");
                    return;
                }
                int slot = Integer.parseInt(args[3]);
                String template = args[4];
                community.db.tx(c -> {
                    String gid = CommunityDb.one(c, "SELECT id FROM cct_groups WHERE kind='guild' AND name=? AND mode<>'pending' FOR UPDATE", args[2]);
                    CommunityDb.check(gid != null, "未找到公会");
                    return GuildProgressionService.switchWeeklyProject(c, community.progression, gid, sender.getName(), slot, template, Instant.now(), true);
                }).whenComplete((msg, err) -> main(() -> sender.sendMessage(err == null ? msg : "操作失败：" + (err.getCause() == null ? err.getMessage() : err.getCause().getMessage()))));
            }
            case "grant-activity" -> {
                if (args.length != 5 || !args[3].matches("[1-9][0-9]{0,6}") || !args[4].matches("[1-9][0-9]{0,3}")) {
                    sender.sendMessage("用法：/cctadmin progression grant-activity <玩家> <数量> <有效天数>");
                    return;
                }
                int amount = Integer.parseInt(args[3]);
                int days = Integer.parseInt(args[4]);
                community.db.tx(c -> {
                    String uid = CommunityDb.lookup(c, args[2]);
                    cn.cctstudio.cctsystem.storage.mysql.ActivityPoints.grant(
                        c, UUID.randomUUID(), UUID.fromString(uid),
                        cn.cctstudio.cctsystem.storage.mysql.ActivityPoints.PURPOSE_COSMETIC_BOX,
                        "admin:" + sender.getName(), amount, Instant.now().plusSeconds(days * 86400L)
                    );
                    return "已向 " + args[2] + " 发放 " + amount + " 活动点券（" + days + " 天有效）.";
                }).whenComplete((msg, err) -> main(() -> sender.sendMessage(err == null ? msg : "操作失败：" + (err.getCause() == null ? err.getMessage() : err.getCause().getMessage()))));
            }
            default -> sender.sendMessage("未知子命令，输入 /cctadmin progression help 查看用法.");
        }
    }

    private void discountCode(CommandSender sender, String[] args) {
        PromotionService service = providers.find(PromotionServiceProvider.KEY).orElse(null);
        if (service == null) { sender.sendMessage(messages.chat("admin.promotion-service-unavailable")); return; }
        try {
            String action = args.length > 1 ? args[1].toLowerCase(java.util.Locale.ROOT) : "help";
            if (action.equals("list")) {
                service.listCodes(Instant.now()).whenComplete((items,failure) -> main(() -> {
                    if (failure != null) { sender.sendMessage(messages.chat("discount-code.failed")); return; }
                    if (items.isEmpty()) sender.sendMessage(messages.chat("discount-code.empty"));
                    for (Promotion p : items) sender.sendMessage(messages.chat("discount-code.entry",Map.of(
                        "id",p.promotionId(),"code",p.discountCode(),"off",p.percentOffBps()/100.0,
                        "state",!p.status().equals("ACTIVE") || !p.endsAt().isAfter(Instant.now()) ? "已失效" : p.startsAt().isAfter(Instant.now()) ? "未开始" : "生效中")));
                })); return;
            }
            if (action.equals("delete") && args.length == 3) {
                service.deleteCode(UUID.fromString(args[2])).whenComplete((deleted,failure) -> main(() ->
                    sender.sendMessage(messages.chat(failure == null && deleted ? "discount-code.deleted" : "discount-code.failed")))); return;
            }
            boolean update = action.equals("edit"); int offset = update ? 1 : 0;
            if (!(action.equals("create") || update) || args.length < 7+offset) throw new IllegalArgumentException();
            String code = args[2+offset].equalsIgnoreCase("random") ? UUID.randomUUID().toString().replace("-", "").substring(0,12).toUpperCase(java.util.Locale.ROOT) : args[2+offset];
            int off = new BigDecimal(args[3+offset].replace("%", "")).multiply(BigDecimal.valueOf(100)).intValueExact();
            String tier = args[4+offset].equalsIgnoreCase("all") ? null : tierKey(args[4+offset]);
            if (tier != null && config.membership().tiers().stream().noneMatch(t -> t.key().equals(tier))) throw new IllegalArgumentException();
            Instant starts = args[5+offset].equalsIgnoreCase("now") ? Instant.now() : LocalDateTime.parse(args[5+offset]).atZone(timezone).toInstant();
            Instant ends = args[6+offset].equalsIgnoreCase("permanent") ? Instant.parse("9999-12-31T00:00:00Z") : LocalDateTime.parse(args[6+offset]).atZone(timezone).toInstant();
            CreatePromotionRequest request = new CreatePromotionRequest(code,tier,off,starts,ends,0,sender.getName(),"管理折扣代码",code, args.length>7+offset && !args[7+offset].equalsIgnoreCase("unlimited") ? Integer.valueOf(args[7+offset]) : null,
                args.length>8+offset && !args[8+offset].equalsIgnoreCase("unlimited") ? Integer.valueOf(args[8+offset]) : null);
            (update ? service.updateCode(UUID.fromString(args[2]),request) : service.create(request)).whenComplete((p,failure) -> main(() ->
                sender.sendMessage(failure == null ? messages.component("discount-code.saved",Map.of("code",p.discountCode(),"id",p.promotionId())) : messages.component("discount-code.failed"))));
        } catch (IllegalArgumentException failure) {
            sender.sendMessage(messages.chat("discount-code.usage"));
        }
    }

    private void redeem(CommandSender sender, String[] args) {
        RedeemCodeService service = providers.find(RedeemCodeServiceProvider.KEY).orElse(null);
        if (service == null) {
            sender.sendMessage(messages.chat("admin.redeem-service-unavailable"));
            return;
        }
        if (args.length < 7 || !args[1].equalsIgnoreCase("generate")) {
            redeemUsage(sender);
            return;
        }
        try {
            String type = args[2].toLowerCase(java.util.Locale.ROOT);
            int count = Integer.parseInt(args[3]);
            int maxUses = Integer.parseInt(args[4]);
            if (count < 1 || count > 100) {
                throw new IllegalArgumentException();
            }
            RedeemReward reward;
            int validityIndex;
            int noteIndex;
            if (type.equals("points")) {
                reward = RedeemReward.points(Integer.parseInt(args[5]));
                validityIndex = 6;
                noteIndex = 7;
            } else if (type.equals("membership")) {
                if (args.length < 8) throw new IllegalArgumentException();
                reward = RedeemReward.membership(tierKey(args[5]), Integer.parseInt(args[6]));
                validityIndex = 7;
                noteIndex = 8;
            } else {
                throw new IllegalArgumentException();
            }
            Instant now = Instant.now();
            Instant until = validity(args[validityIndex], now);
            String note = args.length > noteIndex
                ? String.join(" ", Arrays.copyOfRange(args, noteIndex, args.length))
                : messages.raw("admin.default-redeem-note");
            service.generate(new GenerateRedeemCodesRequest(
                count, maxUses, now, until, sender.getName(), note, List.of(reward)
            )).whenComplete((batch, failure) -> main(() -> {
                if (failure != null) {
                    logger.warn("Unable to generate redeem codes", failure);
                    sender.sendMessage(messages.chat("admin.redeem-generate-failed"));
                    return;
                }
                sender.sendMessage(messages.chat("admin.redeem-generated", Map.of(
                    "count", batch.codes().size()
                )));
                batch.codes().forEach(code -> sender.sendMessage(messages.chat(
                    "admin.redeem-code", Map.of("code", code)
                )));
                sender.sendMessage(messages.chat("admin.redeem-save-now"));
            }));
        } catch (IllegalArgumentException exception) {
            redeemUsage(sender);
        }
    }

    private static Instant validity(String value, Instant now) {
        if (value.equalsIgnoreCase("never")) {
            return null;
        }
        int days = Integer.parseInt(value);
        if (days < 1 || days > 3650) {
            throw new IllegalArgumentException();
        }
        return now.plus(Duration.ofDays(days));
    }

    private void member(CommandSender sender, String[] args) {
        IdentityService identities = providers.find(IdentityProvider.KEY).orElse(null);
        MembershipService memberships = providers.find(MembershipServiceProvider.KEY).orElse(null);
        if (identities == null || memberships == null) {
            sender.sendMessage(messages.chat("admin.membership-service-unavailable"));
            return;
        }
        String action = args[1].toLowerCase(java.util.Locale.ROOT);
        if (args.length < 3) {
            memberUsage(sender);
            return;
        }
        String playerName = args[2];
        identities.findByName(playerName).whenComplete((identity, identityFailure) -> {
            if (identityFailure != null || identity.isEmpty()) {
                main(() -> sender.sendMessage(messages.chat("admin.player-not-found")));
                return;
            }
            try {
                if (action.equals("info")) {
                    memberships.summary(identity.orElseThrow().playerUuid())
                        .whenComplete((summary, failure) -> memberResult(sender, playerName, summary, failure));
                    return;
                }
                AdminMembershipRequest request = adminRequest(
                    action,
                    identity.orElseThrow().playerUuid(),
                    sender.getName(),
                    args
                );
                memberships.admin(request)
                    .whenComplete((summary, failure) -> memberResult(sender, playerName, summary, failure));
            } catch (IllegalArgumentException exception) {
                main(() -> memberUsage(sender));
            }
        });
    }

    private AdminMembershipRequest adminRequest(
        String action,
        UUID playerUuid,
        String actor,
        String[] args
    ) {
        return switch (action) {
            case "grant" -> {
                if (args.length < 6) throw new IllegalArgumentException();
                yield new AdminMembershipRequest(
                    AdminMembershipAction.GRANT,
                    playerUuid,
                    tierKey(args[3]),
                    Integer.parseInt(args[4]),
                    null,
                    actor,
                    String.join(" ", Arrays.copyOfRange(args, 5, args.length))
                );
            }
            case "extend" -> {
                if (args.length < 6) throw new IllegalArgumentException();
                yield new AdminMembershipRequest(
                    AdminMembershipAction.EXTEND,
                    playerUuid,
                    tierKey(args[3]),
                    Integer.parseInt(args[4]),
                    null,
                    actor,
                    String.join(" ", Arrays.copyOfRange(args, 5, args.length))
                );
            }
            case "reclaim", "remove" -> {
                if (args.length < 5) throw new IllegalArgumentException();
                yield new AdminMembershipRequest(
                    AdminMembershipAction.RECLAIM,
                    playerUuid,
                    tierKey(args[3]),
                    0,
                    null,
                    actor,
                    String.join(" ", Arrays.copyOfRange(args, 4, args.length))
                );
            }
            case "pause", "resume" -> {
                if (args.length < 4) throw new IllegalArgumentException();
                AdminMembershipAction mapped = switch (action) {
                    case "pause" -> AdminMembershipAction.PAUSE;
                    default -> AdminMembershipAction.RESUME;
                };
                yield new AdminMembershipRequest(
                    mapped,
                    playerUuid,
                    null,
                    0,
                    null,
                    actor,
                    String.join(" ", Arrays.copyOfRange(args, 3, args.length))
                );
            }
            case "expiry" -> {
                if (args.length < 6) throw new IllegalArgumentException();
                Instant expiry = LocalDateTime.parse(args[3] + " " + args[4], INPUT)
                    .atZone(timezone).toInstant();
                yield new AdminMembershipRequest(
                    AdminMembershipAction.SET_EXPIRY,
                    playerUuid,
                    null,
                    0,
                    expiry,
                    actor,
                    String.join(" ", Arrays.copyOfRange(args, 5, args.length))
                );
            }
            default -> throw new IllegalArgumentException();
        };
    }

    private void memberResult(
        CommandSender sender,
        String playerName,
        MembershipSummary summary,
        Throwable failure
    ) {
        main(() -> {
            if (failure != null) {
                logger.warn("Membership admin operation failed", failure);
                sender.sendMessage(messages.chat("admin.member-operation-failed"));
                return;
            }
            if (summary.active() == null) {
                sender.sendMessage(messages.chat("admin.member-none", Map.of(
                    "player", playerName
                )));
            } else {
                sender.sendMessage(messages.chat("admin.member-active", Map.of(
                    "player", playerName,
                    "tier", summary.active().tier().displayName(),
                    "expiry", date(summary.active().expiresAt())
                )));
            }
            if (!summary.paused().isEmpty()) {
                sender.sendMessage(messages.chat("admin.member-paused", Map.of(
                    "count", summary.paused().size()
                )));
            }
            if (!"APPLIED".equals(summary.permissionSyncStatus())) {
                sender.sendMessage(messages.chat("admin.member-syncing"));
            }
        });
    }

    private void create(CommandSender sender, String[] args, PromotionService service) {
        if (args.length < 7 || !args[2].equalsIgnoreCase("membership")) {
            throw new IllegalArgumentException("Invalid discount command");
        }
        int offBps = new BigDecimal(args[3].replace("%", ""))
            .multiply(BigDecimal.valueOf(100))
            .setScale(0, RoundingMode.UNNECESSARY)
            .intValueExact();
        Instant end = LocalDateTime.parse(args[4] + " " + args[5], INPUT)
            .atZone(timezone)
            .toInstant();
        Instant now = Instant.now();
        if (!end.isAfter(now) || offBps < 1 || offBps > 10_000) {
            throw new IllegalArgumentException("Invalid discount value");
        }
        String target = args[6].equalsIgnoreCase("all") ? null : tierKey(args[6]);
        String reason = args.length > 7
            ? String.join(" ", Arrays.copyOfRange(args, 7, args.length))
            : messages.raw("admin.default-promotion-note");
        String name = trimName((offBps / 100.0) + "% OFF");
        service.create(new CreatePromotionRequest(
            name, target, offBps, now, end, 0, sender.getName(), reason
        )).whenComplete((promotion, failure) -> main(() -> {
            if (failure != null) {
                logger.warn("Unable to create membership promotion", failure);
                sender.sendMessage(messages.chat("admin.promotion-create-failed"));
            } else {
                sender.sendMessage(messages.chat("admin.promotion-created", Map.of(
                    "id", shortId(promotion),
                    "percent", percent(promotion),
                    "expiry", date(promotion.endsAt())
                )));
            }
        }));
    }

    private void stop(CommandSender sender, String[] args, PromotionService service) {
        if (args.length < 4) {
            throw new IllegalArgumentException("Stop reason is required");
        }
        UUID id = UUID.fromString(args[2]);
        String reason = String.join(" ", Arrays.copyOfRange(args, 3, args.length));
        service.stop(id, sender.getName(), reason, Instant.now()).whenComplete((stopped, failure) -> main(() -> {
            if (failure != null) {
                logger.warn("Unable to stop membership promotion", failure);
                sender.sendMessage(messages.chat("admin.promotion-stop-failed"));
            } else {
                sender.sendMessage(messages.chat(stopped
                    ? "admin.promotion-stopped" : "admin.promotion-not-active"));
            }
        }));
    }

    private void list(CommandSender sender, PromotionService service) {
        service.listCurrent(Instant.now()).whenComplete((promotions, failure) -> main(() -> {
            if (failure != null) {
                logger.warn("Unable to list membership promotions", failure);
                sender.sendMessage(messages.chat("admin.promotion-list-failed"));
            } else if (promotions.isEmpty()) {
                sender.sendMessage(messages.chat("admin.promotion-list-empty"));
            } else {
                promotions.forEach(promotion -> sender.sendMessage(messages.chat(
                    "admin.promotion-list-line", Map.of(
                        "id", promotion.promotionId(),
                        "percent", percent(promotion),
                        "target", target(promotion),
                        "expiry", date(promotion.endsAt())
                    )
                )));
            }
        }));
    }

    private void info(CommandSender sender, String[] args, PromotionService service) {
        if (args.length != 3) {
            throw new IllegalArgumentException("Promotion id is required");
        }
        service.find(UUID.fromString(args[2])).whenComplete((promotion, failure) -> main(() -> {
            if (failure != null) {
                sender.sendMessage(messages.chat("admin.promotion-not-found"));
            } else {
                sender.sendMessage(messages.chat("admin.promotion-info-id", Map.of(
                    "id", promotion.promotionId()
                )));
                sender.sendMessage(messages.chat("admin.promotion-info-summary", Map.of(
                    "target", target(promotion), "percent", percent(promotion)
                )));
                sender.sendMessage(messages.chat("admin.promotion-info-state", Map.of(
                    "expiry", date(promotion.endsAt()), "status", promotion.status()
                )));
            }
        }));
    }

    @Override
    public List<String> onTabComplete(
        CommandSender sender,
        Command command,
        String alias,
        String[] args
    ) {
        if (!sender.hasPermission("cctsystem.admin") || args.length == 0) {
            return List.of();
        }
        String current = args[args.length - 1];
        if (args.length == 1) {
            return filterPrefix(ROOT_SUBCOMMANDS, current);
        }
        String root = args[0].toLowerCase(Locale.ROOT);
        return switch (root) {
            case "store" -> args.length == 2 ? filterPrefix(List.of("reload"), current) : List.of();
            case "wallet" -> completeWallet(args, current);
            case "exchange" -> completeExchange(args, current);
            case "progression" -> completeProgression(args, current);
            case "reload" -> args.length==2 ? filterPrefix(List.of("store"),current) : List.of();
            case "member" -> completeMember(args, current);
            case "prefix", "suffix" -> completeAffix(args, current);
            case "mail" -> completeMail(args, current);
            case "redeem" -> completeRedeem(args, current);
            case "discount" -> completeDiscount(args, current);
            case "discountcode" -> completeDiscountCode(args, current);
            default -> List.of();
        };
    }

    private List<String> completeWallet(String[] args, String current) {
        if (args.length == 2) {
            return filterPrefix(List.of("check", "give", "help"), current);
        }
        String action = args[1].toLowerCase(Locale.ROOT);
        if (args.length == 3) {
            if (action.equals("check")) {
                return completePlayerNames(current);
            }
            if (action.equals("give")) {
                List<String> targets = new ArrayList<>(List.of("@online", "@all"));
                targets.addAll(completePlayerNames(""));
                return filterPrefix(targets, current);
            }
        }
        if (action.equals("give")) {
            if (args.length == 4) return filterPrefix(List.of("10", "50", "100", "200", "500"), current);
            if (args.length == 5) return filterPrefix(List.of("7d", "14d", "30d", "12h", "30m"), current);
            if (args.length == 6) return filterPrefix(List.of("确认"), current);
        }
        return List.of();
    }

    private List<String> completeExchange(String[] args, String current) {
        if (args.length == 2) {
            return filterPrefix(List.of("reset", "help"), current);
        }
        if (args.length == 3 && args[1].equalsIgnoreCase("reset")) {
            List<String> candidates = new ArrayList<>(filterPrefix(List.of("@all", "all"), current));
            for (String player : completePlayerNames(current)) {
                if (!candidates.contains(player)) {
                    candidates.add(player);
                }
            }
            return candidates;
        }
        return List.of();
    }

    private void exchangeAdmin(CommandSender sender, String[] args) {
        if (args.length != 3 || !args[1].equalsIgnoreCase("reset")) {
            sender.sendMessage("用法：/cctadmin exchange reset <玩家|all|@all>");
            return;
        }
        ZoneId exchangeZone = ZoneId.of(config.exchange().timezone());
        String target = args[2];
        if (target.equalsIgnoreCase("all") || target.equalsIgnoreCase("@all")) {
            CompletionStage<ExchangeQuotaResetResult> operation = resetAllExchangeQuotas(exchangeZone);
            if (operation == null) {
                sender.sendMessage("点券兑换服务暂不可用.");
                return;
            }
            operation.whenComplete((result, failure) -> main(() -> {
                if (failure != null) {
                    if (logger != null) {
                        logger.warn("Unable to reset weekly exchange quotas for all players", failure);
                    }
                    sender.sendMessage("重置本周点券兑换额度失败，请检查控制台日志.");
                    return;
                }
                String nextReset = OUTPUT.format(result.nextResetAt().atZone(exchangeZone));
                if (logger != null) {
                    logger.info("Admin " + sender.getName()
                        + " reset weekly exchange quota for ALL players (affectedPlayers="
                        + result.affectedPlayers() + ", clearedPoints=" + result.clearedPoints()
                        + ", weekStart=" + result.weekStart() + ")");
                }
                if (result.affectedPlayers() > 0) {
                    sender.sendMessage("已重置全部玩家的本周点券兑换额度（共清零 "
                        + result.affectedPlayers() + " 位玩家，释放 " + result.clearedPoints()
                        + " 点券已用额度），下次自动重置时间仍为 " + nextReset + "（周一）.");
                } else {
                    sender.sendMessage("全部玩家本周点券兑换已用额度已为 0（无需清零），下次自动重置时间仍为 "
                        + nextReset + "（周一）.");
                }
            }));
            return;
        }

        IdentityService identities = providers.find(IdentityProvider.KEY).orElse(null);
        if (identities == null) {
            if (messages != null) {
                sender.sendMessage(messages.chat("admin.player-not-found"));
            } else {
                sender.sendMessage("未找到玩家：" + target);
            }
            return;
        }
        identities.findByName(target).whenComplete((identity, lookupFailure) -> {
            if (lookupFailure != null || identity.isEmpty()) {
                main(() -> {
                    if (messages != null) {
                        sender.sendMessage(messages.chat("admin.player-not-found"));
                    } else {
                        sender.sendMessage("未找到玩家：" + target);
                    }
                });
                return;
            }
            PlayerIdentity player = identity.orElseThrow();
            CompletionStage<ExchangeQuotaResetResult> operation = resetPlayerExchangeQuota(player.playerUuid(), exchangeZone);
            if (operation == null) {
                main(() -> sender.sendMessage("点券兑换服务暂不可用."));
                return;
            }
            operation.whenComplete((result, failure) -> main(() -> {
                if (failure != null) {
                    if (logger != null) {
                        logger.warn("Unable to reset weekly exchange quota for " + player.displayName(), failure);
                    }
                    sender.sendMessage("重置本周点券兑换额度失败，请检查控制台日志.");
                    return;
                }
                String nextReset = OUTPUT.format(result.nextResetAt().atZone(exchangeZone));
                if (logger != null) {
                    logger.info("Admin " + sender.getName()
                        + " reset weekly exchange quota for " + player.displayName()
                        + " (clearedPoints=" + result.clearedPoints()
                        + ", weekStart=" + result.weekStart() + ")");
                }
                if (result.clearedPoints() > 0) {
                    sender.sendMessage("已重置玩家 " + player.displayName()
                        + " 的本周点券兑换额度（原已用 " + result.clearedPoints()
                        + " 点券已清零），下次自动重置时间仍为 " + nextReset + "（周一）.");
                } else {
                    sender.sendMessage("玩家 " + player.displayName()
                        + " 本周点券兑换已用额度已为 0，下次自动重置时间仍为 " + nextReset + "（周一）.");
                }
            }));
        });
    }

    private CompletionStage<ExchangeQuotaResetResult> resetPlayerExchangeQuota(UUID playerUuid, ZoneId exchangeZone) {
        ExchangeService service = providers.find(ExchangeServiceProvider.KEY).orElse(null);
        if (service != null) {
            return service.resetWeeklyQuota(playerUuid);
        }
        DatabaseAccess database = providers.find(DatabaseProvider.KEY).orElse(null);
        if (database == null) {
            return null;
        }
        return ExchangeWeeklyQuotaReset.resetPlayer(
            database, blockingExecutor(), playerUuid, clock.instant(), exchangeZone
        );
    }

    private CompletionStage<ExchangeQuotaResetResult> resetAllExchangeQuotas(ZoneId exchangeZone) {
        ExchangeService service = providers.find(ExchangeServiceProvider.KEY).orElse(null);
        if (service != null) {
            return service.resetAllWeeklyQuotas();
        }
        DatabaseAccess database = providers.find(DatabaseProvider.KEY).orElse(null);
        if (database == null) {
            return null;
        }
        return ExchangeWeeklyQuotaReset.resetAll(
            database, blockingExecutor(), clock.instant(), exchangeZone
        );
    }

    private Executor blockingExecutor() {
        return community != null ? community.db.runtime.executors().blocking() : ForkJoinPool.commonPool();
    }

    private List<String> completeProgression(String[] args, String current) {
        if (args.length == 2) {
            return filterPrefix(List.of("status", "import", "rollback", "freeze-slot", "switch-slot", "grant-activity", "help"), current);
        }
        String action = args[1].toLowerCase(Locale.ROOT);
        if (action.equals("freeze-slot")) {
            if (args.length == 4) return filterPrefix(List.of("1", "2"), current);
            if (args.length == 5) return filterPrefix(List.of("true", "false"), current);
        } else if (action.equals("switch-slot")) {
            if (args.length == 4) return filterPrefix(List.of("1", "2"), current);
        } else if (action.equals("grant-activity")) {
            if (args.length == 3) return completePlayerNames(current);
            if (args.length == 4) return filterPrefix(List.of("10", "50", "100", "200", "500"), current);
            if (args.length == 5) return filterPrefix(DAY_PRESETS, current);
        }
        return List.of();
    }

    private List<String> completeMember(String[] args, String current) {
        if (args.length == 2) {
            return filterPrefix(MEMBER_ACTIONS, current);
        }
        String action = args[1].toLowerCase(Locale.ROOT);
        if (!MEMBER_ACTIONS.contains(action)) {
            return List.of();
        }
        if (args.length == 3) {
            return completePlayerNames(current);
        }
        if (args.length == 4) {
            if (MEMBER_TIER_ACTIONS.contains(action)) {
                return filterPrefix(configuredTierKeys(), current);
            }
            if (action.equals("expiry")) {
                return filterPrefix(datePresets(), current);
            }
            return List.of();
        }
        if (args.length == 5) {
            if (MEMBER_DAY_ACTIONS.contains(action)) {
                return filterPrefix(DAY_PRESETS, current);
            }
            if (action.equals("expiry")) {
                return filterPrefix(timePresets(), current);
            }
        }
        return List.of();
    }

    private List<String> completeAffix(String[] args, String current) {
        if (args.length == 2) {
            return filterPrefix(AFFIX_ACTIONS, current);
        }
        String action = args[1].toLowerCase(Locale.ROOT);
        if (!AFFIX_ACTIONS.contains(action)) {
            return List.of();
        }
        if (args.length == 3) {
            return completePlayerNames(current);
        }
        if (args.length == 4 && action.equals("add")) {
            return filterPrefix(AFFIX_DAY_PRESETS, current);
        }
        return List.of();
    }

    private List<String> completeMail(String[] args, String current) {
        if (args.length == 2) {
            return filterPrefix(MAIL_ACTIONS, current);
        }
        if (args.length == 3 && args[1].equalsIgnoreCase("send")) {
            return completePlayerNames(current);
        }
        return List.of();
    }

    private List<String> completeRedeem(String[] args, String current) {
        if (args.length == 2) {
            return filterPrefix(List.of("generate"), current);
        }
        if (!args[1].equalsIgnoreCase("generate")) {
            return List.of();
        }
        if (args.length == 3) {
            return filterPrefix(List.of("points", "membership"), current);
        }
        String type = args[2].toLowerCase(Locale.ROOT);
        if (!type.equals("points") && !type.equals("membership")) {
            return List.of();
        }
        if (args.length == 4) {
            return filterPrefix(REDEEM_COUNT_PRESETS, current);
        }
        if (args.length == 5) {
            return filterPrefix(REDEEM_MAX_USES_PRESETS, current);
        }
        if (type.equals("points")) {
            if (args.length == 6) {
                return filterPrefix(REDEEM_POINTS_PRESETS, current);
            }
            if (args.length == 7) {
                return filterPrefix(REDEEM_VALIDITY_PRESETS, current);
            }
            return List.of();
        }
        if (args.length == 6) {
            return filterPrefix(configuredTierKeys(), current);
        }
        if (args.length == 7) {
            return filterPrefix(DAY_PRESETS, current);
        }
        if (args.length == 8) {
            return filterPrefix(REDEEM_VALIDITY_PRESETS, current);
        }
        return List.of();
    }

    private List<String> completeDiscount(String[] args, String current) {
        if (args.length == 2) {
            return filterPrefix(DISCOUNT_ACTIONS, current);
        }
        if (!args[1].equalsIgnoreCase("create")) {
            return List.of();
        }
        return switch (args.length) {
            case 3 -> filterPrefix(List.of("membership"), current);
            case 4 -> filterPrefix(PERCENT_PRESETS, current);
            case 5 -> filterPrefix(datePresets(), current);
            case 6 -> filterPrefix(timePresets(), current);
            case 7 -> filterPrefix(allAndTierKeys(), current);
            default -> List.of();
        };
    }

    private List<String> completeDiscountCode(String[] args, String current) {
        if (args.length == 2) {
            return filterPrefix(DISCOUNT_CODE_ACTIONS, current);
        }
        String action = args[1].toLowerCase(Locale.ROOT);
        if (!action.equals("create") && !action.equals("edit")) {
            return List.of();
        }
        int offset = action.equals("edit") ? 1 : 0;
        int logicalIndex = args.length - 1 - offset;
        return switch (logicalIndex) {
            case 2 -> filterPrefix(List.of("random"), current);
            case 3 -> filterPrefix(PERCENT_PRESETS, current);
            case 4 -> filterPrefix(allAndTierKeys(), current);
            case 5 -> filterPrefix(isoStartPresets(), current);
            case 6 -> filterPrefix(isoEndPresets(), current);
            case 7 -> filterPrefix(PER_USER_LIMIT_PRESETS, current);
            case 8 -> filterPrefix(MAX_USERS_PRESETS, current);
            default -> List.of();
        };
    }

    private List<String> completePlayerNames(String current) {
        String query = current == null ? "" : current.toLowerCase(Locale.ROOT);
        List<String> names = onlinePlayersSupplier.get().stream()
            .filter(name -> name != null && !name.isBlank())
            .distinct()
            .sorted(String.CASE_INSENSITIVE_ORDER)
            .toList();
        if (query.isEmpty()) {
            return names;
        }
        List<String> prefixMatches = names.stream()
            .filter(name -> name.toLowerCase(Locale.ROOT).startsWith(query))
            .toList();
        if (!prefixMatches.isEmpty()) {
            return prefixMatches;
        }
        return names.stream()
            .filter(name -> name.toLowerCase(Locale.ROOT).contains(query))
            .toList();
    }

    private List<String> configuredTierKeys() {
        List<String> configured = config.membership().tiers().stream()
            .map(tier -> tier.key())
            .filter(key -> key != null && !key.isBlank())
            .toList();
        return configured.isEmpty() ? DEFAULT_TIERS : configured;
    }

    private List<String> allAndTierKeys() {
        List<String> options = new ArrayList<>();
        options.add("all");
        options.addAll(configuredTierKeys());
        return options;
    }

    private List<String> datePresets() {
        LocalDate today = LocalDate.now(clock.withZone(timezone));
        return List.of(
            DATE_ONLY.format(today),
            DATE_ONLY.format(today.plusDays(7)),
            DATE_ONLY.format(today.plusDays(30))
        );
    }

    private List<String> timePresets() {
        String now = TIME_ONLY.format(LocalDateTime.now(clock.withZone(timezone)));
        List<String> options = new ArrayList<>(List.of("00:00", "12:00", "23:59"));
        if (!options.contains(now)) {
            options.add(now);
        }
        return options;
    }

    private List<String> isoStartPresets() {
        LocalDateTime now = LocalDateTime.now(clock.withZone(timezone));
        return List.of("now", ISO_MINUTE.format(now));
    }

    private List<String> isoEndPresets() {
        LocalDate today = LocalDate.now(clock.withZone(timezone));
        return List.of(
            "permanent",
            ISO_MINUTE.format(today.plusDays(7).atTime(23, 59)),
            ISO_MINUTE.format(today.plusDays(30).atTime(23, 59))
        );
    }

    private static List<String> filterPrefix(List<String> candidates, String current) {
        String query = current == null ? "" : current.toLowerCase(Locale.ROOT);
        if (query.isEmpty()) {
            return candidates;
        }
        return candidates.stream()
            .filter(candidate -> candidate.toLowerCase(Locale.ROOT).startsWith(query))
            .toList();
    }

    private void main(Runnable action) {
        platformTasks.callMain(() -> {
            action.run();
            return null;
        });
    }

    private String date(Instant instant) {
        return OUTPUT.format(instant.atZone(timezone));
    }

    private static String percent(Promotion promotion) {
        return BigDecimal.valueOf(promotion.percentOffBps(), 2).stripTrailingZeros().toPlainString();
    }

    private String target(Promotion promotion) {
        return promotion.targetTierKey() == null
            ? messages.raw("admin.all-tiers") : promotion.targetTierKey();
    }

    private static String shortId(Promotion promotion) {
        return promotion.promotionId().toString().substring(0, 8);
    }

    private static String trimName(String value) {
        return value.length() <= 64 ? value : value.substring(0, 64);
    }

    private String tierKey(String value) {
        String normalized = value.toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "vip+", "vipp", "vip_plus" -> "vip_plus";
            case "mvp+", "mvpp", "mvp_plus" -> "mvp_plus";
            case "vip" -> "vip";
            case "mvp" -> "mvp";
            default -> {
                boolean configured = config.membership().tiers().stream()
                    .anyMatch(tier -> tier.key().equals(normalized));
                if (configured) {
                    yield normalized;
                }
                throw new IllegalArgumentException("Unknown membership tier");
            }
        };
    }

    private void usage(CommandSender sender) {
        messages.components("commands.admin-help").forEach(sender::sendMessage);
    }

    private void prefix(CommandSender sender, String[] args) {
        PaperTitleService.AffixType type = PaperTitleService.AffixType.from(args[0]);
        String action = args[1].toLowerCase(java.util.Locale.ROOT);
        if (args.length < 3 || !List.of("add", "remove", "list").contains(action)) {
            usage(sender);
            return;
        }
        IdentityService identities = providers.find(IdentityProvider.KEY).orElse(null);
        if (identities == null) {
            sender.sendMessage(messages.chat("admin.player-not-found"));
            return;
        }
        String playerName = args[2];
        identities.findByName(playerName).whenComplete((identity, lookupFailure) -> {
            if (lookupFailure != null || identity.isEmpty()) {
                main(() -> sender.sendMessage(messages.chat("admin.player-not-found")));
                return;
            }
            UUID uuid = identity.orElseThrow().playerUuid();
            if (action.equals("add")) {
                if (args.length < 5) {
                    main(() -> usage(sender));
                    return;
                }
                try {
                    int days = Integer.parseInt(args[3]);
                    String title = String.join(" ", Arrays.copyOfRange(args, 4, args.length));
                    titles.grant(uuid, playerName, type, title, days, sender.getName())
                        .whenComplete((id, failure) -> main(() -> {
                            if (failure != null) {
                                logger.warn("Unable to grant personal title", failure);
                                sender.sendMessage(messages.chat("admin.prefix-failed"));
                            } else {
                                sender.sendMessage(messages.chat("admin.prefix-added", Map.of(
                                    "player", playerName, "title", title, "id", id
                                )));
                            }
                        }));
                } catch (NumberFormatException exception) {
                    main(() -> usage(sender));
                }
                return;
            }
            if (action.equals("remove")) {
                if (args.length < 4) {
                    main(() -> usage(sender));
                    return;
                }
                String query = String.join(" ", Arrays.copyOfRange(args, 3, args.length));
                titles.remove(uuid, type, query).whenComplete((removed, failure) -> main(() -> {
                    if (failure != null) {
                        logger.warn("Unable to remove personal title", failure);
                        sender.sendMessage(messages.chat("admin.prefix-failed"));
                    } else {
                        sender.sendMessage(messages.chat(removed
                            ? "admin.prefix-removed" : "admin.prefix-not-found", Map.of(
                                "player", playerName, "title", query
                            )));
                    }
                }));
                return;
            }
            titles.list(uuid, type).whenComplete((entries, failure) -> main(() -> {
                if (failure != null) {
                    logger.warn("Unable to list personal titles", failure);
                    sender.sendMessage(messages.chat("admin.prefix-failed"));
                    return;
                }
                sender.sendMessage(messages.chat("admin.prefix-list", Map.of(
                    "player", playerName, "count", entries.size()
                )));
                entries.forEach(entry -> sender.sendMessage(messages.chat(
                    "admin.prefix-entry", Map.of(
                        "id", entry.id(), "title", entry.display(),
                        "expiry", entry.expiresAt() == null
                            ? messages.raw("titles.permanent") : entry.expiresAt().toString()
                    )
                )));
            }));
        });
    }

    private static List<String> bukkitOnlinePlayerNames() {
        return org.bukkit.Bukkit.getOnlinePlayers().stream()
            .map(org.bukkit.entity.Player::getName)
            .toList();
    }

    private void memberUsage(CommandSender sender) {
        usage(sender);
    }

    private void redeemUsage(CommandSender sender) {
        usage(sender);
    }
}
