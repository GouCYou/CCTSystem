package cn.cctstudio.cctsystem.membership;

import cn.cctstudio.cctsystem.core.id.UuidV7;
import cn.cctstudio.cctsystem.points.PointsMutationDisposition;
import cn.cctstudio.cctsystem.points.PointsMutationResult;
import cn.cctstudio.cctsystem.points.PointsService;
import cn.cctstudio.cctsystem.promotion.PromotionService;
import cn.cctstudio.cctsystem.promotion.Promotion;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import cn.cctstudio.cctsystem.storage.mysql.SocialBindingLookup.Status;
import cn.cctstudio.cctsystem.core.config.MembershipTierConfig;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;

final class JdbcMembershipService implements MembershipService {
    private static final UUID PUBLIC_PRICING_PLAYER_UUID = new UUID(0L, 0L);
    private final JdbcMembershipStore store;
    private final PointsService points;
    private final PromotionService promotions;
    private final MembershipAccessGateway accessGateway;
    private final Clock clock;
    private final int quoteTtlSeconds;
    private final int maxPurchaseDays;
    private final Set<String> purchaseBlockedGroups;
    private final Set<String> managedGroups;
    private final Runnable projectionSignal;
    private final boolean requireSocialBinding;
    private List<MembershipTierConfig> policies=List.of();
    JdbcMembershipService policies(List<MembershipTierConfig> tiers) {
        policies=List.copyOf(tiers);
        store.setPolicies(policies);
        return this;
    }
    private boolean required(String key) {
        return requireSocialBinding && policies.stream().filter(t->t.key().equals(key))
            .findFirst().map(MembershipTierConfig::bindingRequired).orElse(true);
    }
    private Promotion best(Promotion current,String key,Status status,Instant now) {
        for(var tier:policies) if(tier.key().equals(key)) for(var offer:tier.bindingOffers()) {
            if(offer.offBps()>current.percentOffBps() && offer.applies(status.qq(),status.discord(),now))
                current=new Promotion(null,"绑定专享",key,offer.offBps(),now,offer.until(),0,"BINDING");
        }
        return current;
    }

    JdbcMembershipService(
        JdbcMembershipStore store,
        PointsService points,
        PromotionService promotions,
        MembershipAccessGateway accessGateway,
        Clock clock,
        int quoteTtlSeconds,
        int maxPurchaseDays,
        Set<String> purchaseBlockedGroups,
        Runnable projectionSignal
    ) {
        this(store, points, promotions, accessGateway, clock, quoteTtlSeconds, maxPurchaseDays,
            purchaseBlockedGroups, Set.of(), false, projectionSignal);
    }

    JdbcMembershipService(
        JdbcMembershipStore store,
        PointsService points,
        PromotionService promotions,
        MembershipAccessGateway accessGateway,
        Clock clock,
        int quoteTtlSeconds,
        int maxPurchaseDays,
        Set<String> purchaseBlockedGroups,
        boolean requireSocialBinding,
        Runnable projectionSignal
    ) {
        this(store, points, promotions, accessGateway, clock, quoteTtlSeconds, maxPurchaseDays,
            purchaseBlockedGroups, Set.of(), requireSocialBinding, projectionSignal);
    }

    JdbcMembershipService(
        JdbcMembershipStore store,
        PointsService points,
        PromotionService promotions,
        MembershipAccessGateway accessGateway,
        Clock clock,
        int quoteTtlSeconds,
        int maxPurchaseDays,
        Set<String> purchaseBlockedGroups,
        Set<String> managedGroups,
        boolean requireSocialBinding,
        Runnable projectionSignal
    ) {
        this.store = store;
        this.points = points;
        this.promotions = promotions;
        this.accessGateway = accessGateway;
        this.clock = clock;
        this.quoteTtlSeconds = quoteTtlSeconds;
        this.maxPurchaseDays = maxPurchaseDays;
        this.purchaseBlockedGroups = Set.copyOf(purchaseBlockedGroups);
        this.managedGroups = Set.copyOf(managedGroups);
        this.requireSocialBinding = requireSocialBinding;
        this.projectionSignal = Objects.requireNonNull(projectionSignal, "projectionSignal");
    }

    @Override
    public CompletionStage<List<MembershipTier>> catalog() {
        return store.catalog();
    }

    @Override
    public CompletionStage<MembershipSummary> summary(UUID playerUuid) {
        UUID requiredPlayerUuid = Objects.requireNonNull(playerUuid, "playerUuid");
        return accessAwareSummary(requiredPlayerUuid, clock.instant()).thenApply(this::signalProjection);
    }

    @Override
    public CompletionStage<MembershipMenuSnapshot> menu(UUID playerUuid) { return menu(playerUuid,null); }

    @Override
    public CompletionStage<MembershipMenuSnapshot> menu(UUID playerUuid, String discountCode) {
        Objects.requireNonNull(playerUuid, "playerUuid");
        Instant now = clock.instant();
        return context(playerUuid, now).thenCompose(context -> {
            CompletionStage<Promotion> selected = discountCode==null || discountCode.isBlank()
                ? CompletableFuture.completedFuture(Promotion.none())
                : promotions.forCodeAny(discountCode,PUBLIC_PRICING_PLAYER_UUID,now).handle((value,failure) -> {
                    if(failure!=null) {
                        Throwable cause=unwrap(failure);
                        if(cause instanceof IllegalArgumentException) throw new MembershipException("DISCOUNT_CODE_UNAVAILABLE","Discount code unavailable",false);
                        throw new CompletionException(cause);
                    }
                    return value;
                });
            return selected.thenCompose(code -> {
            List<CompletableFuture<MembershipMenuTier>> tiers = new ArrayList<>();
            for (MembershipTier tier : context.catalog()) {
                tiers.add(promotions.activeForMembership(tier.key(), now)
                    .thenApply(active -> best(active,tier.key(),context.sociallyBound(),now))
                    .thenApply(automatic -> code.active() && (code.targetTierKey()==null || code.targetTierKey().equals(tier.key())) && code.percentOffBps()>automatic.percentOffBps() ? code : automatic)
                    .thenApply(promotion -> new MembershipMenuTier(
                        tier,
                        MembershipPricing.quote(tier,1,UpgradeMode.NONE,null,0,promotion,now,quoteTtlSeconds),
                        null
                    ))
                    .exceptionally(failure -> new MembershipMenuTier(
                        tier, null, errorCode(failure)
                    ))
                    .toCompletableFuture());
            }
            return CompletableFuture.allOf(tiers.toArray(CompletableFuture[]::new))
                .thenApply(ignored -> new MembershipMenuSnapshot(
                    context.summary(), tiers.stream().map(CompletableFuture::join).toList()
                ));
            });
        });
    }

    @Override
    public CompletionStage<MembershipQuote> quote(
        UUID playerUuid,
        String tierKey,
        int months,
        UpgradeMode upgradeMode
    ) {
        return quote(playerUuid,tierKey,months,upgradeMode,null);
    }

    @Override
    public CompletionStage<MembershipQuote> quote(UUID playerUuid, String tierKey, int months, UpgradeMode upgradeMode, String discountCode) {
        Objects.requireNonNull(playerUuid, "playerUuid");
        String normalizedTier = normalizeTier(tierKey);
        UpgradeMode mode = Objects.requireNonNullElse(upgradeMode, UpgradeMode.NONE);
        Instant now = clock.instant();
        return context(playerUuid, now)
            .thenCompose(context -> {
                if(required(normalizedTier)) ensureSocialBinding(context.sociallyBound().qq() || context.sociallyBound().discord());
                MembershipPurchasePolicy.ensureAccess(context.access(), purchaseBlockedGroups);
                MembershipTier target = context.catalog().stream()
                    .filter(tier -> tier.key().equals(normalizedTier) && tier.enabled())
                    .findFirst()
                    .orElseThrow(() -> new MembershipException(
                        "MEMBERSHIP_TIER_UNAVAILABLE", "Membership tier is unavailable", false
                    ));
                return promotions.activeForMembership(normalizedTier, now)
                    .thenApply(active -> best(active,normalizedTier,context.sociallyBound(),now))
                    .thenCompose(automatic -> {
                        if (discountCode == null || discountCode.isBlank()) return CompletableFuture.completedFuture(automatic);
                        return promotions.forCode(discountCode, normalizedTier, playerUuid, now).handle((code, failure) -> {
                            if (failure != null) {
                                Throwable cause = failure;
                                while (cause instanceof CompletionException && cause.getCause()!=null) cause = cause.getCause();
                                if (cause instanceof IllegalArgumentException) throw new MembershipException("DISCOUNT_CODE_UNAVAILABLE", "Discount code unavailable", false);
                                throw new CompletionException(cause);
                            }
                            return automatic.percentOffBps() >= code.percentOffBps() ? automatic : code;
                        });
                    })
                    .thenApply(promotion -> quote(context, target, months, mode, promotion, now));
            });
    }

    @Override
    public CompletionStage<MembershipOrderResult> purchase(MembershipPurchaseRequest request) {
        validate(request);
        return store.existingResult(request.playerUuid(), request.idempotencyKey())
            .thenCompose(existing -> existing.<CompletionStage<MembershipOrderResult>>map(
                CompletableFuture::completedFuture
            ).orElseGet(() -> startPurchase(request)))
            .thenApply(this::signalProjection);
    }

    private CompletionStage<MembershipOrderResult> startPurchase(MembershipPurchaseRequest request) {
        Instant now = clock.instant();
        UUID orderId = UuidV7.create(now);
        UUID operationId = UuidV7.create(now.plusNanos(1));
        return quote(
            request.playerUuid(),
            request.tierKey(),
            request.months(),
            request.upgradeMode(), request.discountCode()
        ).thenCompose(quote -> {
            if(request.confirmedPrice()!=null && request.confirmedPrice()!=quote.finalPricePoints())
                throw new MembershipException("MEMBERSHIP_QUOTE_STALE","Price changed, confirm again",false);
            return store.prepare(request,quote,orderId,operationId,clock.instant());
        })
            .thenCompose(prepared -> {
                if (!prepared.proceed()) {
                    return CompletableFuture.completedFuture(prepared.existingResult());
                }
                return debitAndApply(prepared);
            });
    }

    @Override
    public CompletionStage<MembershipSummary> reconcile(UUID playerUuid) {
        return summary(playerUuid);
    }

    @Override
    public CompletionStage<MembershipSummary> admin(AdminMembershipRequest request) {
        if (request == null || request.action() == null || request.playerUuid() == null
            || request.actor() == null || request.actor().isBlank() || request.actor().length() > 80
            || request.reason() == null || request.reason().isBlank() || request.reason().length() > 255
            || request.days() < 0 || request.days() > maxPurchaseDays) {
            throw new MembershipException("MEMBERSHIP_ADMIN_REQUEST_INVALID", "Invalid admin request", false);
        }
        if (request.action() == AdminMembershipAction.GRANT
            || request.action() == AdminMembershipAction.EXTEND
            || request.action() == AdminMembershipAction.RECLAIM
            || request.action() == AdminMembershipAction.REMOVE) {
            normalizeTier(request.tierKey());
        }
        if (request.action() == AdminMembershipAction.GRANT) {
            if (request.days() < 1) {
                throw new MembershipException("MEMBERSHIP_ADMIN_REQUEST_INVALID", "Grant days are required", false);
            }
        }
        if (request.action() == AdminMembershipAction.EXTEND && request.days() < 1) {
            throw new MembershipException(
                "MEMBERSHIP_ADMIN_REQUEST_INVALID", "Extension days are required", false
            );
        }
        if (request.action() == AdminMembershipAction.SET_EXPIRY && request.expiresAt() == null) {
            throw new MembershipException("MEMBERSHIP_ADMIN_REQUEST_INVALID", "Expiry is required", false);
        }
        Instant now = clock.instant();
        if (request.action() == AdminMembershipAction.SET_EXPIRY
            && request.expiresAt().isAfter(now.plus(Duration.ofDays(maxPurchaseDays)))) {
            throw durationLimit();
        }
        if (request.action() != AdminMembershipAction.EXTEND
            && request.action() != AdminMembershipAction.GRANT) {
            return applyAdmin(request, now);
        }
        return summary(request.playerUuid()).thenCompose(summary -> {
            MembershipEntitlement entitlement = entitlement(summary, request.tierKey());
            if (entitlement != null) {
                if (entitlement.state() == EntitlementState.PAUSED) {
                    long current = Math.max(0L, entitlement.remainingSeconds());
                    if (current + Duration.ofDays(request.days()).toSeconds()
                        > Duration.ofDays(maxPurchaseDays).toSeconds()) {
                        throw durationLimit();
                    }
                } else {
                    Instant base = entitlement.expiresAt() == null
                        || entitlement.expiresAt().isBefore(now) ? now : entitlement.expiresAt();
                    if (base.plus(Duration.ofDays(request.days()))
                        .isAfter(now.plus(Duration.ofDays(maxPurchaseDays)))) {
                        throw durationLimit();
                    }
                }
            }
            return applyAdmin(request, now);
        });
    }

    @Override
    public CompletionStage<MembershipSummary> grantSocialBindingReward(UUID playerUuid) {
        Objects.requireNonNull(playerUuid, "playerUuid");
        Instant now = clock.instant();
        return store.grantSocialBindingVip(playerUuid, now)
            .thenCompose(ignored -> accessAwareSummary(playerUuid, now))
            .thenApply(this::signalProjection);
    }

    @Override
    public CompletionStage<Void> grantMailReward(UUID attachmentId, UUID playerUuid) {
        Instant now = clock.instant();
        return store.grantMailMembership(attachmentId, playerUuid, now)
            .thenCompose(ignored -> accessAwareSummary(playerUuid, now))
            .thenApply(this::signalProjection)
            .thenAccept(ignored -> {});
    }

    @Override
    public CompletionStage<Void> grantPremiumLoginReward(UUID mojangUuid, UUID playerUuid) {
        Instant now = clock.instant();
        return store.grantPremiumLoginMembership(mojangUuid, playerUuid, now)
            .thenCompose(ignored -> accessAwareSummary(playerUuid, now))
            .thenApply(this::signalProjection)
            .thenAccept(ignored -> {});
    }

    private MembershipOrderResult signalProjection(MembershipOrderResult result) {
        if (result.status() == MembershipOrderStatus.COMPLETED) {
            projectionSignal.run();
        }
        return result;
    }

    private MembershipSummary signalProjection(MembershipSummary summary) {
        projectionSignal.run();
        return summary;
    }

    private static MembershipEntitlement entitlement(MembershipSummary summary, String tierKey) {
        if (summary.active() != null && summary.active().tier().key().equals(tierKey)) {
            return summary.active();
        }
        return summary.paused().stream()
            .filter(item -> item.tier().key().equals(tierKey))
            .findFirst()
            .orElse(null);
    }

    private CompletionStage<QuoteContext> context(UUID playerUuid, Instant now) {
        CompletionStage<List<MembershipTier>> catalog = store.catalog();
        CompletionStage<MembershipAccess> access = accessGateway.access(playerUuid);
        boolean needsBindingLookup = requireSocialBinding || policies.stream().anyMatch(
            t -> t.bindingOffers().stream().anyMatch(MembershipTierConfig.BindingOffer::enabled)
        );
        CompletionStage<Status> sociallyBound = needsBindingLookup
            ? store.sociallyBound(playerUuid)
            : CompletableFuture.completedFuture(new Status(false,false));
        CompletionStage<AccessContext> membership = access.thenCompose(membershipAccess ->
            store.reconcileAndSummary(
                playerUuid,
                now,
                MembershipPurchasePolicy.isBlocked(membershipAccess, purchaseBlockedGroups),
                shouldClearManagedGroups(membershipAccess)
            ).thenCombine(catalog, (summary, tiers) -> new AccessContext(
                new SummaryCatalog(summary, tiers), membershipAccess
            ))
        );
        return membership
            .thenCombine(sociallyBound, (data, bound) -> new QuoteContext(
                data.data().summary(), data.data().catalog(), data.access(), bound
            ));
    }

    private CompletionStage<MembershipSummary> applyAdmin(AdminMembershipRequest request, Instant now) {
        return store.admin(request, now)
            .thenCompose(ignored -> accessAwareSummary(request.playerUuid(), now))
            .thenApply(this::signalProjection);
    }

    private CompletionStage<MembershipSummary> accessAwareSummary(UUID playerUuid, Instant now) {
        return accessGateway.access(playerUuid).thenCompose(access -> store.reconcileAndSummary(
            playerUuid,
            now,
            MembershipPurchasePolicy.isBlocked(access, purchaseBlockedGroups),
            shouldClearManagedGroups(access)
        ));
    }

    private boolean shouldClearManagedGroups(MembershipAccess access) {
        return MembershipPurchasePolicy.isBlocked(access, purchaseBlockedGroups)
            && access.belongsToAny(managedGroups);
    }

    private MembershipQuote quote(
        QuoteContext context,
        MembershipTier target,
        int months,
        UpgradeMode mode,
        cn.cctstudio.cctsystem.promotion.Promotion promotion,
        Instant now
    ) {
        MembershipPurchasePolicy.ensureDuration(
            context.summary(), target, months, now, maxPurchaseDays
        );
        return MembershipPricing.quote(
            target,
            months,
            mode,
            context.summary().active(),
            highestPriority(context.summary()),
            promotion,
            now,
            quoteTtlSeconds
        );
    }

    private static MembershipException durationLimit() {
        return new MembershipException(
            "MEMBERSHIP_DURATION_LIMIT",
            "Membership validity cannot exceed the configured limit",
            false
        );
    }

    private static String errorCode(Throwable failure) {
        Throwable cause = unwrap(failure);
        return cause instanceof MembershipException membership
            ? membership.code()
            : "MEMBERSHIP_TIER_UNAVAILABLE";
    }

    private CompletionStage<Integer> permanent(PreparedMembershipOrder order,boolean refund){
        if(policies.stream().anyMatch(t->t.key().equals(order.quote().targetTier().key())&&t.allowTemporary()))
            return store.tickets(order,refund);
        return CompletableFuture.completedFuture(order.quote().finalPricePoints());
    }
    private CompletionStage<MembershipOrderResult> debitAndApply(PreparedMembershipOrder prepared) {
        UUID orderId = prepared.orderId();
        return store.pointsDebitRequested(orderId).thenCompose(ignored -> permanent(prepared,false)).thenCompose(price -> {
            CompletionStage<PointsMutationResult> debit;
            if (price == 0) {
                debit = store.recordZeroPointDebit(
                    prepared.operationId(), prepared.playerUuid(), orderId
                );
            } else {
                debit = points.debit(
                    prepared.playerUuid(),
                    price,
                    prepared.operationId(),
                    "MEMBERSHIP_PURCHASE",
                    orderId.toString()
                );
            }
            return debit.thenCompose(result -> handleDebit(prepared, result));
        });
    }

    private CompletionStage<MembershipOrderResult> handleDebit(
        PreparedMembershipOrder prepared,
        PointsMutationResult debit
    ) {
        UUID orderId = prepared.orderId();
        return switch (debit.disposition()) {
            case REJECTED -> permanent(prepared,true).thenCompose(amount -> store.failDebit(orderId, Objects.requireNonNullElse(
                    debit.errorCode(), "POINTS_DEBIT_REJECTED"
                )))
                .thenCompose(ignored -> store.result(orderId));
            case AMBIGUOUS -> store.reviewRequired(
                    orderId,
                    MembershipOrderStatus.POINTS_DEBIT_REQUESTED,
                    Objects.requireNonNullElse(debit.errorCode(), "POINTS_DEBIT_AMBIGUOUS")
                )
                .thenCompose(ignored -> store.result(orderId));
            case COMPLETED -> persistDebitAndApply(prepared, debit);
        };
    }

    private CompletionStage<MembershipOrderResult> persistDebitAndApply(
        PreparedMembershipOrder prepared,
        PointsMutationResult debit
    ) {
        UUID orderId = prepared.orderId();
        CompletableFuture<MembershipOrderResult> result = new CompletableFuture<>();
        store.pointsDebited(orderId, debit).whenComplete((ignored, persistFailure) -> {
            if (persistFailure != null) {
                resolveDebitPersistenceFailure(prepared)
                    .whenComplete((order, failure) -> complete(result, order, failure));
                return;
            }
            applySafely(prepared).whenComplete((order, failure) -> complete(result, order, failure));
        });
        return result;
    }

    private CompletionStage<MembershipOrderResult> resolveDebitPersistenceFailure(
        PreparedMembershipOrder prepared
    ) {
        UUID orderId = prepared.orderId();
        return store.result(orderId).thenCompose(order -> {
            if (order.status() == MembershipOrderStatus.POINTS_DEBITED) {
                return applySafely(prepared);
            }
            if (order.status() == MembershipOrderStatus.COMPLETED) {
                return CompletableFuture.completedFuture(order);
            }
            if (order.status() == MembershipOrderStatus.POINTS_DEBIT_REQUESTED) {
                return store.reviewRequired(
                    orderId,
                    MembershipOrderStatus.POINTS_DEBIT_REQUESTED,
                    "POINTS_DEBIT_AUDIT_FAILED"
                ).thenCompose(ignored -> store.result(orderId));
            }
            return CompletableFuture.completedFuture(order);
        });
    }

    private CompletionStage<MembershipOrderResult> applySafely(PreparedMembershipOrder prepared) {
        UUID orderId = prepared.orderId();
        CompletableFuture<MembershipOrderResult> result = new CompletableFuture<>();
        store.apply(orderId, clock.instant()).whenComplete((applied, applyFailure) -> {
            if (applyFailure == null) {
                result.complete(applied);
                return;
            }
            // A failed commit can be ambiguous. Read the durable order before deciding whether
            // compensation is safe; never create a free membership by refunding blindly.
            store.result(orderId).whenComplete((durable, readFailure) -> {
                if (readFailure != null) {
                    result.completeExceptionally(unwrap(readFailure));
                } else if (durable.status() == MembershipOrderStatus.COMPLETED) {
                    result.complete(durable);
                } else if (durable.status() == MembershipOrderStatus.POINTS_DEBITED) {
                    compensate(prepared)
                        .whenComplete((compensated, failure) -> complete(result, compensated, failure));
                } else {
                    result.complete(durable);
                }
            });
        });
        return result;
    }

    private CompletionStage<MembershipOrderResult> compensate(PreparedMembershipOrder prepared) {
        UUID orderId = prepared.orderId();
        return store.beginCompensation(orderId, "MEMBERSHIP_APPLY_FAILED")
            .thenCompose(ignored -> permanent(prepared,true)).thenCompose(price -> {
                if (price == 0) {
                    return store.compensated(orderId).thenCompose(nothing -> store.result(orderId));
                }
                UUID refundOperation = UUID.nameUUIDFromBytes(
                    ("membership-refund:" + orderId).getBytes(StandardCharsets.UTF_8)
                );
                return points.credit(
                    prepared.playerUuid(),
                    price,
                    refundOperation,
                    "MEMBERSHIP_REFUND",
                    orderId.toString()
                ).thenCompose(refund -> {
                    if (refund.disposition() == PointsMutationDisposition.COMPLETED) {
                        return store.compensated(orderId).thenCompose(nothing -> store.result(orderId));
                    }
                    String code = refund.disposition() == PointsMutationDisposition.AMBIGUOUS
                        ? "POINTS_REFUND_AMBIGUOUS"
                        : "POINTS_REFUND_REJECTED";
                    return store.compensationPending(orderId, code)
                        .thenCompose(nothing -> store.result(orderId));
                });
            });
    }

    private static int highestPriority(MembershipSummary summary) {
        int highest = summary.active() == null ? 0 : summary.active().tier().priority();
        for (MembershipEntitlement paused : summary.paused()) {
            highest = Math.max(highest, paused.tier().priority());
        }
        return highest;
    }

    private static void validate(MembershipPurchaseRequest request) {
        if (request == null || request.playerUuid() == null) {
            throw new MembershipException("MEMBERSHIP_REQUEST_INVALID", "Invalid membership request", false);
        }
        normalizeTier(request.tierKey());
        if (request.months() < 1 || request.months() > 120
            || request.upgradeMode() == null
            || request.idempotencyKey() == null || request.idempotencyKey().isBlank()
            || request.idempotencyKey().length() > 80
            || request.origin() == null || request.origin().isBlank() || request.origin().length() > 32) {
            throw new MembershipException("MEMBERSHIP_REQUEST_INVALID", "Invalid membership request", false);
        }
    }

    private static String normalizeTier(String tierKey) {
        if (tierKey == null || !tierKey.matches("[a-z0-9][a-z0-9_-]{1,63}")) {
            throw new MembershipException("MEMBERSHIP_TIER_INVALID", "Invalid membership tier", false);
        }
        return tierKey.toLowerCase(Locale.ROOT);
    }

    private static void ensureSocialBinding(boolean bound) {
        if (!bound) {
            throw new MembershipException(
                "MEMBERSHIP_BINDING_REQUIRED",
                "Bind QQ or Discord before purchasing a membership",
                false
            );
        }
    }

    private static <T> void complete(CompletableFuture<T> future, T value, Throwable failure) {
        if (failure == null) {
            future.complete(value);
        } else {
            future.completeExceptionally(unwrap(failure));
        }
    }

    private static Throwable unwrap(Throwable throwable) {
        Throwable current = throwable;
        while (current instanceof CompletionException && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    private record SummaryCatalog(MembershipSummary summary, List<MembershipTier> catalog) {
    }

    private record AccessContext(SummaryCatalog data, MembershipAccess access) {
    }

    private record QuoteContext(
        MembershipSummary summary,
        List<MembershipTier> catalog,
        MembershipAccess access,
        Status sociallyBound
    ) {
    }
}
