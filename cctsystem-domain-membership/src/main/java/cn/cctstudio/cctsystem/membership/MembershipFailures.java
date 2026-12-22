package cn.cctstudio.cctsystem.membership;

import cn.cctstudio.cctsystem.bridge.BridgeCallException;
import cn.cctstudio.cctsystem.core.logging.CctLogger;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

public final class MembershipFailures {
    private static final Set<String> TRANSPORT_CODES = Set.of(
        "BRIDGE_TIMEOUT", "BRIDGE_UNAVAILABLE", "BRIDGE_DISCONNECTED", "REQUEST_EXPIRED");
    private static final Set<String> EXPECTED_REJECTION_CODES = Set.of(
        "MEMBERSHIP_DOWNGRADE_FORBIDDEN", "MEMBERSHIP_UPGRADE_MODE_REQUIRED", "MEMBERSHIP_DURATION_LIMIT",
        "MEMBERSHIP_PURCHASE_FORBIDDEN", "MEMBERSHIP_BINDING_REQUIRED", "MEMBERSHIP_QUOTE_STALE",
        "MEMBERSHIP_TIER_UNAVAILABLE", "POINTS_MUTATION_REJECTED", "INSUFFICIENT_POINTS",
        "OPERATION_IN_PROGRESS", "DISCOUNT_CODE_UNAVAILABLE", "DISCOUNT_CODE_LIMIT_REACHED");

    private MembershipFailures() { }

    public static boolean temporaryTransport(Throwable failure) {
        Throwable cause = unwrap(failure);
        if (cause instanceof MembershipException membership) {
            return membership.retryable() && TRANSPORT_CODES.contains(membership.code());
        }
        return cause instanceof BridgeCallException bridge
            && bridge.retryable() && TRANSPORT_CODES.contains(bridge.code());
    }

    public static boolean expectedRejection(Throwable failure) {
        Throwable cause = unwrap(failure);
        return cause instanceof MembershipException membership
            && !membership.retryable()
            && EXPECTED_REJECTION_CODES.contains(membership.code());
    }

    public static void log(CctLogger logger, String context, Throwable failure) {
        Throwable cause = unwrap(failure);
        if (temporaryTransport(cause)) {
            String code = cause instanceof MembershipException membership
                ? membership.code() : ((BridgeCallException) cause).code();
            logger.info(context + ": service temporarily unavailable (" + code + "): " + cause.getMessage());
        } else if (expectedRejection(cause)) {
            MembershipException membership = (MembershipException) cause;
            logger.info(context + ": rejected (" + membership.code() + "): " + membership.getMessage());
        } else {
            logger.warn(context, cause);
        }
    }

    private static Throwable unwrap(Throwable failure) {
        while ((failure instanceof CompletionException || failure instanceof ExecutionException)
            && failure.getCause() != null) failure = failure.getCause();
        return failure;
    }
}
