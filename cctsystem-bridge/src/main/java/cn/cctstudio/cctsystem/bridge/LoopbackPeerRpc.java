package cn.cctstudio.cctsystem.bridge;

import cn.cctstudio.cctsystem.contract.Capability;
import cn.cctstudio.cctsystem.contract.RpcError;
import cn.cctstudio.cctsystem.core.CctRuntime;
import cn.cctstudio.cctsystem.core.config.ExchangeSourceConfig;
import cn.cctstudio.cctsystem.core.lifecycle.LifecycleComponent;
import cn.cctstudio.cctsystem.core.logging.CctLogger;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;

/** Direct loopback RPC between Paper instances on the same host (never detours through Cloudflare). */
public final class LoopbackPeerRpc implements LifecycleComponent, BridgeRpcClient {
    private static final String ADDRESS = "127.0.0.1";
    private static final String PATH = "/local/rpc";
    private static final String AUTHORIZATION = "Authorization";
    private static final int MAX_REQUEST_BYTES = 16_384;
    private static final ObjectMapper JSON = new ObjectMapper();

    private final CctRuntime runtime;
    private final CctLogger logger;
    private final String localServerId;
    private final String authorityServerId;
    private final Map<String, Integer> peerPorts;
    private final Map<String, String> sourceServers;
    private final String authorization;
    private final BridgeRpcRouter localRouter;
    private final BridgeRpcClient remoteFallback;
    private final HttpClient client;
    private volatile HttpServer server;

    public LoopbackPeerRpc(
        CctRuntime runtime,
        CctLogger logger,
        String authorityServerId,
        Map<String, Integer> peerPorts,
        String secret,
        BridgeRpcRouter localRouter,
        BridgeRpcClient remoteFallback
    ) {
        if (!secret.matches("[A-Za-z0-9_-]{43,128}")) {
            throw new IllegalArgumentException("Invalid local peer RPC secret");
        }
        this.runtime = runtime;
        this.logger = logger;
        this.localServerId = normalize(runtime.config().serverId());
        this.authorityServerId = normalize(authorityServerId);
        Map<String, Integer> ports = new HashMap<>();
        peerPorts.forEach((serverId, port) -> {
            if (port != null && port >= 1024 && port <= 65535) {
                ports.put(normalize(serverId), port);
            }
        });
        this.peerPorts = Map.copyOf(ports);
        Map<String, String> sources = new HashMap<>();
        for (ExchangeSourceConfig source : runtime.config().exchange().sources()) {
            if (source.enabled()) {
                sources.put(normalize(source.sourceId()), normalize(source.serverId()));
            }
        }
        this.sourceServers = Map.copyOf(sources);
        this.authorization = "Bearer " + secret;
        this.localRouter = localRouter;
        this.remoteFallback = remoteFallback;
        this.client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .proxy(ProxySelector.of(null))
            .version(HttpClient.Version.HTTP_1_1)
            .build();
    }

    public static Map<String, Integer> defaultPorts() {
        return Map.of(
            "lobby", 28472,
            "survival", 28473,
            "parkour", 28474
        );
    }

    @Override
    public String id() {
        return "local-peer-rpc";
    }

    @Override
    public CompletableFuture<Void> start() {
        Integer port = peerPorts.get(localServerId);
        if (port == null || localRouter == null) {
            return CompletableFuture.completedFuture(null);
        }
        try {
            HttpServer listener = HttpServer.create(new InetSocketAddress(ADDRESS, port), 32);
            listener.setExecutor(runtime.executors().blocking());
            listener.createContext(PATH, exchange -> handle(exchange, localRouter));
            listener.start();
            server = listener;
            logger.info("Local peer RPC listening on " + ADDRESS + ":" + port + " for server " + localServerId);
            return CompletableFuture.completedFuture(null);
        } catch (IOException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    @Override
    public CompletableFuture<Void> stop() {
        if (server != null) server.stop(1);
        client.shutdownNow();
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletionStage<JsonNode> call(
        Capability capability,
        String operation,
        JsonNode payload,
        String idempotencyKey,
        Duration timeout
    ) {
        String targetServerId = resolveTargetServer(capability, operation, payload);
        if (targetServerId != null) {
            if (targetServerId.equals(localServerId) && localRouter != null) {
                return callLocalRouter(operation, payload, idempotencyKey);
            }
            Integer targetPort = peerPorts.get(targetServerId);
            if (targetPort == null) {
                return CompletableFuture.failedFuture(new BridgeCallException(
                    "LOCAL_PEER_UNCONFIGURED",
                    "Local peer port is not configured for server " + targetServerId,
                    false
                ));
            }
            return callHttp(targetPort, new Request(operation, payload, idempotencyKey), timeout);
        }
        if (remoteFallback != null) {
            return remoteFallback.call(capability, operation, payload, idempotencyKey, timeout);
        }
        return CompletableFuture.failedFuture(new BridgeCallException(
            "BRIDGE_UNAVAILABLE", "No RPC route available for " + operation, true
        ));
    }

    private String resolveTargetServer(Capability capability, String operation, JsonNode payload) {
        return switch (capability) {
            case EXCHANGE_EXECUTE -> {
                if ("economy.social-binding-reward".equals(operation)) {
                    yield sourceServers.getOrDefault("survival_coins", "survival");
                }
                if (payload != null && payload.path("sourceId").isTextual()) {
                    String sourceId = normalize(payload.path("sourceId").textValue());
                    yield sourceServers.getOrDefault(sourceId, "");
                }
                yield "";
            }
            case REDEEM_EXECUTE, MEMBERSHIP_READ, MEMBERSHIP_MUTATE -> authorityServerId;
            default -> null;
        };
    }

    private CompletionStage<JsonNode> callLocalRouter(
        String operation,
        JsonNode payload,
        String idempotencyKey
    ) {
        CompletableFuture<JsonNode> future = new CompletableFuture<>();
        localRouter.handle(new BridgeRpcCall(UUID.randomUUID().toString(), operation, idempotencyKey, payload))
            .whenComplete((result, failure) -> {
                if (failure == null) {
                    future.complete(result);
                    return;
                }
                Throwable cause = unwrap(failure);
                if (cause instanceof RpcHandlingException rpc) {
                    future.completeExceptionally(new BridgeCallException(
                        rpc.code(), rpc.getMessage(), rpc.retryable()
                    ));
                } else {
                    future.completeExceptionally(cause);
                }
            });
        return future;
    }

    private CompletionStage<JsonNode> callHttp(int port, Request call, Duration timeout) {
        final byte[] body;
        try {
            body = JSON.writeValueAsBytes(call);
        } catch (IOException failure) {
            return CompletableFuture.failedFuture(failure);
        }
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://" + ADDRESS + ":" + port + PATH))
            .timeout(timeout)
            .header(AUTHORIZATION, authorization)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofByteArray(body))
            .build();
        return client.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray()).handle((response, failure) -> {
            if (failure != null) {
                String code = unwrap(failure) instanceof HttpTimeoutException ? "BRIDGE_TIMEOUT" : "BRIDGE_UNAVAILABLE";
                throw new BridgeCallException(code, "Local peer service did not respond (port=" + port + ")", true);
            }
            if (response.statusCode() != 200) {
                throw new BridgeCallException("LOCAL_PEER_REJECTED", "Local peer request was rejected", false);
            }
            try {
                Result result = JSON.readValue(response.body(), Result.class);
                if (result.error() != null) {
                    throw new BridgeCallException(
                        result.error().code(), result.error().message(), result.error().retryable()
                    );
                }
                return result.payload();
            } catch (IOException invalid) {
                throw new BridgeCallException("LOCAL_PEER_RESPONSE_INVALID", "Invalid local peer response", false);
            }
        });
    }

    private void handle(HttpExchange exchange, BridgeRpcRouter router) throws IOException {
        try (exchange) {
            String supplied = exchange.getRequestHeaders().getFirst(AUTHORIZATION);
            if (supplied == null || !MessageDigest.isEqual(
                authorization.getBytes(StandardCharsets.UTF_8),
                supplied.getBytes(StandardCharsets.UTF_8)
            )) {
                exchange.sendResponseHeaders(401, -1);
                return;
            }
            if (!"POST".equals(exchange.getRequestMethod()) || !PATH.equals(exchange.getRequestURI().getPath())) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            byte[] body = exchange.getRequestBody().readNBytes(MAX_REQUEST_BYTES + 1);
            if (body.length > MAX_REQUEST_BYTES) {
                exchange.sendResponseHeaders(413, -1);
                return;
            }
            Request request;
            try {
                request = JSON.readValue(body, Request.class);
            } catch (IOException invalid) {
                exchange.sendResponseHeaders(400, -1);
                return;
            }
            if (request == null || request.operation() == null || request.payload() == null) {
                exchange.sendResponseHeaders(400, -1);
                return;
            }
            String requestId = UUID.randomUUID().toString();
            Result result = router.handle(new BridgeRpcCall(
                requestId, request.operation(), request.idempotencyKey(), request.payload()
            )).handle((payload, failure) ->
                failure == null ? new Result(payload, null) : failed(request.operation(), failure)
            ).toCompletableFuture().join();
            byte[] response = JSON.writeValueAsBytes(result);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
        }
    }

    private Result failed(String operation, Throwable failure) {
        Throwable cause = unwrap(failure);
        if (cause instanceof RpcHandlingException rpc) {
            return new Result(null, new RpcError(rpc.code(), rpc.getMessage(), rpc.retryable()));
        }
        logger.warn("Local peer operation failed: " + operation, cause);
        return new Result(null, new RpcError("INTERNAL_ERROR", "Local peer request could not be completed", true));
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    private static Throwable unwrap(Throwable failure) {
        while (failure instanceof CompletionException && failure.getCause() != null) {
            failure = failure.getCause();
        }
        return failure;
    }

    private record Request(String operation, JsonNode payload, String idempotencyKey) {
    }

    private record Result(JsonNode payload, RpcError error) {
    }
}
