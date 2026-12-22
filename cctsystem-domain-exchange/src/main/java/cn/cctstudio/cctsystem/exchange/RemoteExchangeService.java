package cn.cctstudio.cctsystem.exchange;

import cn.cctstudio.cctsystem.bridge.BridgeCallException;
import cn.cctstudio.cctsystem.bridge.BridgeRpcClient;
import cn.cctstudio.cctsystem.contract.Capability;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;

final class RemoteExchangeService implements ExchangeService {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration QUOTE_TIMEOUT = Duration.ofSeconds(8);
    private static final Duration EXECUTE_TIMEOUT = Duration.ofSeconds(12);

    private final BridgeRpcClient bridge;

    RemoteExchangeService(BridgeRpcClient bridge) {
        this.bridge = bridge;
    }

    @Override
    public CompletionStage<ExchangeQuote> quote(UUID playerUuid, String sourceId) {
        ObjectNode payload = JSON.createObjectNode();
        payload.put("playerUuid", playerUuid.toString());
        payload.put("sourceId", sourceId);
        return callAndParse(
            ExchangeRpcModule.QUOTE_OPERATION,
            payload,
            null,
            QUOTE_TIMEOUT,
            RemoteExchangeService::parseQuote
        );
    }

    @Override
    public CompletionStage<ExchangeResult> execute(ExchangeRequest request) {
        ObjectNode payload = JSON.createObjectNode();
        payload.put("playerUuid", request.playerUuid().toString());
        payload.put("sourceId", request.sourceId());
        payload.put("requestedPoints", request.requestedPoints());
        payload.put("origin", request.origin().name());
        return callAndParse(
            Capability.EXCHANGE_EXECUTE.value(),
            payload,
            request.idempotencyKey(),
            EXECUTE_TIMEOUT,
            RemoteExchangeService::parseResult
        );
    }

    private <T> CompletionStage<T> callAndParse(
        String operation,
        ObjectNode payload,
        String idempotencyKey,
        Duration timeout,
        java.util.function.Function<JsonNode, T> parser
    ) {
        CompletableFuture<T> future = new CompletableFuture<>();
        bridge.call(
            Capability.EXCHANGE_EXECUTE,
            operation,
            payload,
            idempotencyKey,
            timeout
        ).whenComplete((response, failure) -> {
            if (failure == null) {
                try {
                    future.complete(parser.apply(response));
                } catch (RuntimeException invalidResponse) {
                    future.completeExceptionally(new ExchangeException(
                        "EXCHANGE_RESPONSE_INVALID", "Invalid exchange response", true
                    ));
                }
                return;
            }
            Throwable cause = unwrap(failure);
            if (cause instanceof BridgeCallException bridgeFailure) {
                future.completeExceptionally(new ExchangeException(
                    bridgeFailure.code(), bridgeFailure.getMessage(), bridgeFailure.retryable()
                ));
            } else {
                future.completeExceptionally(cause);
            }
        });
        return future;
    }

    private static ExchangeQuote parseQuote(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw new IllegalArgumentException("quote");
        }
        return new ExchangeQuote(
            requiredText(node, "sourceId"),
            requiredText(node, "currencyDisplayName"),
            requiredDecimal(node, "currencyUnitsPerPoint"),
            requiredDecimal(node, "currencyBalance"),
            requiredInt(node, "pointsBalance"),
            requiredInt(node, "weeklyLimitPoints"),
            requiredInt(node, "weeklyUsedPoints"),
            requiredInt(node, "weeklyReservedPoints"),
            requiredInt(node, "weeklyRemainingPoints"),
            requiredInt(node, "maximumExchangeablePoints"),
            Instant.parse(requiredText(node, "resetsAt"))
        );
    }

    private static ExchangeResult parseResult(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw new IllegalArgumentException("result");
        }
        return new ExchangeResult(
            UUID.fromString(requiredText(node, "transactionId")),
            ExchangeStatus.valueOf(requiredText(node, "status")),
            requiredText(node, "sourceId"),
            requiredInt(node, "requestedPoints"),
            requiredDecimal(node, "currencyCost"),
            requiredInt(node, "weeklyUsedPoints"),
            requiredInt(node, "weeklyReservedPoints"),
            requiredInt(node, "weeklyRemainingPoints"),
            Instant.parse(requiredText(node, "resetsAt")),
            nullableText(node, "errorCode")
        );
    }

    private static String requiredText(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isTextual()) throw new IllegalArgumentException(field);
        return value.textValue();
    }

    private static String nullableText(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isNull() || value.isMissingNode() ? null : requiredText(node, field);
    }

    private static int requiredInt(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isIntegralNumber()) throw new IllegalArgumentException(field);
        return value.intValue();
    }

    private static BigDecimal requiredDecimal(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isNumber()) throw new IllegalArgumentException(field);
        return value.decimalValue();
    }

    private static Throwable unwrap(Throwable throwable) {
        Throwable current = throwable;
        while (current instanceof CompletionException && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }
}
