package io.floci.aws.services.appsync.graphql.realtime;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.RequestSourceAddress;
import io.floci.aws.core.common.Resettable;
import io.floci.aws.core.common.WebSocketUpgrades;
import io.floci.aws.services.appsync.AppSyncService;
import io.floci.aws.services.appsync.graphql.AppSyncTransportException;
import io.floci.aws.services.appsync.graphql.auth.AppSyncAuthContext;
import io.floci.aws.services.appsync.graphql.auth.AuthMiddleware;
import io.floci.aws.services.appsync.graphql.auth.AuthRequestInfo;
import io.floci.aws.services.appsync.graphql.realtime.AppSyncSubscriptions.Subscription;
import io.floci.aws.services.appsync.graphql.realtime.AppSyncSubscriptions.SubscriptionRefusedException;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.ServerWebSocket;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Function;

/**
 * AppSync's realtime endpoint: GraphQL subscriptions over a WebSocket, in the {@code graphql-ws} protocol the AppSync
 * developer guide describes.
 *
 * <p>The client's credentials arrive as a base64 JSON object of headers, since a browser cannot set headers on a
 * WebSocket: in a {@code header-} subprotocol or the {@code header} query parameter. Each subscription brings its own.
 */
@ApplicationScoped
public class AppSyncRealtimeHandler implements Resettable {

    private static final Logger LOG = Logger.getLogger(AppSyncRealtimeHandler.class);

    private static final String PATH = "/v1/apis/:apiId/graphql/realtime";
    private static final String SUBPROTOCOL_HEADER = "Sec-WebSocket-Protocol";
    private static final String SUBPROTOCOL = "graphql-ws";
    private static final String HEADER_SUBPROTOCOL = "header-";
    /** The client's own limit for hearing nothing, told in the {@code connection_ack}. */
    private static final int CONNECTION_TIMEOUT_MS = 300_000;
    private static final long KEEP_ALIVE_MS = 60_000;

    private final EmulatorConfig config;
    private final Vertx vertx;
    private final ObjectMapper objectMapper;
    private final AccountResolver accountResolver;
    private final AppSyncService appSyncService;
    private final AuthMiddleware authMiddleware;
    private final AppSyncSubscriptions subscriptions;
    private final Set<Connection> connections = ConcurrentHashMap.newKeySet();

    @Inject
    public AppSyncRealtimeHandler(EmulatorConfig config, Vertx vertx, ObjectMapper objectMapper,
                                  AccountResolver accountResolver, AppSyncService appSyncService,
                                  AuthMiddleware authMiddleware, AppSyncSubscriptions subscriptions) {
        this.config = config;
        this.vertx = vertx;
        this.objectMapper = objectMapper;
        this.accountResolver = accountResolver;
        this.appSyncService = appSyncService;
        this.authMiddleware = authMiddleware;
        this.subscriptions = subscriptions;
    }

    void init(@Observes Router router) {
        if (config.services().appsync().enabled()) {
            router.get(PATH).handler(this::upgrade);
        }
    }

    @Override
    public void clear() {
        connections.forEach(connection -> connection.socket.close());
    }

    private void upgrade(RoutingContext context) {
        HttpServerRequest request = context.request();
        if (!WebSocketUpgrades.isHandshake(request)) {
            context.next();
            return;
        }
        String apiId = context.pathParam("apiId");
        // Read before the upgrade, while the connection is still the request's.
        Map<String, String> headers = handshakeHeaders(request);
        List<String> sourceIp = List.of(RequestSourceAddress.of(request));
        if (subprotocols(request).contains(SUBPROTOCOL)) {
            // A client drops a handshake that does not name the subprotocol it offered. The server's own list is for
            // MQTT, whose handshakes have to stay as they are, so this one is named for this path alone.
            request.response().putHeader(SUBPROTOCOL_HEADER, SUBPROTOCOL);
        }
        request.toWebSocket()
                .onSuccess(socket -> new Connection(socket, apiId, headers, sourceIp).open())
                .onFailure(cause -> LOG.debugv(cause, "AppSync realtime upgrade failed"));
    }

    /** The headers that authorize the connection, or none when they cannot be read, which then fails to authorize. */
    private Map<String, String> handshakeHeaders(HttpServerRequest request) {
        String encoded = request.getParam("header");
        if (encoded == null) {
            encoded = subprotocols(request).stream().filter(protocol -> protocol.startsWith(HEADER_SUBPROTOCOL))
                    .map(protocol -> protocol.substring(HEADER_SUBPROTOCOL.length())).findFirst().orElse(null);
        }
        if (encoded == null) {
            Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            request.headers().forEach(headers::put);
            return headers;
        }
        try {
            // The query parameter is plain base64, where an unescaped plus reads as a space; the subprotocol base64url.
            byte[] json = Base64.getUrlDecoder().decode(encoded.replace(' ', '-').replace('+', '-').replace('/', '_'));
            return stringMap(objectMapper.readTree(new String(json, StandardCharsets.UTF_8)));
        } catch (IllegalArgumentException | JacksonException e) {
            LOG.debugv("Unreadable AppSync realtime header: {0}", e.getMessage());
            return Map.of();
        }
    }

    private static List<String> subprotocols(HttpServerRequest request) {
        return request.headers().getAll(SUBPROTOCOL_HEADER).stream()
                .flatMap(value -> Arrays.stream(value.split(","))).map(String::trim).toList();
    }

    private static Map<String, String> stringMap(JsonNode node) {
        Map<String, String> map = new HashMap<>();
        if (node != null && node.isObject()) {
            node.properties().forEach(entry -> {
                if (!entry.getValue().isNull()) {
                    map.put(entry.getKey(), JsonNodes.asText(entry.getValue()));
                }
            });
        }
        return map;
    }

    /**
     * Authorizes the caller and then runs {@code body}, in the account its credentials name and the API's Region, as
     * for a request to the API.
     *
     * @param signedBody what an IAM caller signed as the request's body
     */
    private <T> T authorized(String apiId, Map<String, String> headers, List<String> sourceIp, String query,
                             Map<String, Object> variables, String signedBody, String signedPathSuffix,
                             Function<AppSyncAuthContext, T> body) {
        String authorization = headers.entrySet().stream()
                .filter(entry -> "authorization".equalsIgnoreCase(entry.getKey()))
                .map(Map.Entry::getValue).findFirst().orElse(null);
        String accountId = accountResolver.resolve(authorization);
        String region = RequestScopes.callAs(accountId, () -> appSyncService.graphqlApiRegion(apiId))
                .orElseThrow(() -> new AppSyncTransportException(404, "NotFoundException", "GraphQL API not found: " + apiId));
        return RequestScopes.callAs(accountId, region, () -> body.apply(authMiddleware.authenticate(
                headers, appSyncService.getGraphqlApi(apiId), new AuthRequestInfo(query, null, variables, sourceIp,
                        UUID.randomUUID().toString(), accountId, region, headers, signedBody, signedPathSuffix))));
    }

    /**
     * One client. Its messages and its events are handled in order on one thread of its own, as they wait for the
     * GraphQL sidecar, and so that a subscription's events follow its {@code start_ack}.
     */
    private final class Connection {

        private final ServerWebSocket socket;
        private final String apiId;
        private final Map<String, String> headers;
        private final List<String> sourceIp;
        private final ExecutorService worker = Executors.newSingleThreadExecutor(
                Thread.ofVirtual().name("appsync-realtime").factory());
        private final Map<String, Subscription> running = new HashMap<>();
        private Long keepAlive;

        private Connection(ServerWebSocket socket, String apiId, Map<String, String> headers, List<String> sourceIp) {
            this.socket = socket;
            this.apiId = apiId;
            this.headers = headers;
            this.sourceIp = sourceIp;
        }

        private void open() {
            connections.add(this);
            socket.textMessageHandler(text -> work(() -> receive(text)));
            socket.exceptionHandler(cause -> LOG.debugv(cause, "AppSync realtime connection failed"));
            socket.closeHandler(ignored -> {
                connections.remove(this);
                work(this::release);
                worker.shutdown();
            });
        }

        private void work(Runnable task) {
            try {
                worker.execute(() -> {
                    try {
                        task.run();
                    } catch (RuntimeException e) {
                        LOG.errorv(e, "Unexpected failure on a realtime connection to API {0}", apiId);
                    }
                });
            } catch (RejectedExecutionException e) {
                LOG.debugv("Dropped work for a closed realtime connection to API {0}", apiId);
            }
        }

        private void release() {
            if (keepAlive != null) {
                vertx.cancelTimer(keepAlive);
            }
            running.values().forEach(subscriptions::stop);
            running.clear();
        }

        private void receive(String text) {
            JsonNode message;
            try {
                message = objectMapper.readTree(text);
            } catch (JacksonException e) {
                sendError(null, List.of(error("BadRequestException", "The message is not valid JSON")));
                return;
            }
            String type = JsonNodes.asText(message.path("type"), "");
            if ("connection_init".equals(type)) {
                connect();
                return;
            }
            if (keepAlive == null) {
                // AppSync ignores whatever comes before its connection_ack.
                return;
            }
            String id = JsonNodes.asText(message.path("id"), null);
            switch (type) {
                case "start" -> start(id, message.path("payload"));
                case "stop" -> stop(id);
                default -> sendError(id, List.of(error("UnsupportedOperation",
                        type + " is not supported over the realtime endpoint")));
            }
        }

        private void connect() {
            try {
                authorized(apiId, headers, sourceIp, null, Map.of(), "{}", "/connect", Function.identity());
            } catch (AppSyncTransportException e) {
                Map<String, Object> error = error(e.getErrorType(), e.getMessage());
                error.put("errorCode", e.getHttpStatus());
                send("connection_error", null, Map.of("errors", List.of(error)));
                socket.close();
                return;
            }
            if (keepAlive == null) {
                keepAlive = vertx.setPeriodic(KEEP_ALIVE_MS, ignored -> send("ka", null, null));
            }
            send("connection_ack", null, Map.of("connectionTimeoutMs", CONNECTION_TIMEOUT_MS));
        }

        private void start(String id, JsonNode payload) {
            if (id == null || id.isBlank()) {
                sendError(id, List.of(error("BadRequestException", "A subscription needs an id")));
                return;
            }
            if (running.containsKey(id)) {
                sendError(id, List.of(error("DuplicatedOperationError", "Duplicated operation id " + id)));
                return;
            }
            try {
                String data = JsonNodes.asText(payload.path("data"), "");
                JsonNode operation = objectMapper.readTree(data);
                String query = JsonNodes.asText(operation.path("query"), "");
                Map<String, Object> variables = variables(operation.path("variables"));
                Map<String, String> authorization = stringMap(payload.path("extensions").path("authorization"));
                running.put(id, authorized(apiId, authorization, sourceIp, query, variables, data, "", auth ->
                        subscriptions.start(query, variables, auth, event -> work(() -> deliver(id, event)))));
                send("start_ack", id, null);
            } catch (SubscriptionRefusedException e) {
                sendError(id, e.errors());
            } catch (AppSyncTransportException e) {
                sendError(id, List.of(error(e.getErrorType(), e.getMessage())));
            } catch (AwsException e) {
                sendError(id, List.of(error(e.getErrorCode(), e.getMessage())));
            } catch (JacksonException e) {
                sendError(id, List.of(error("BadRequestException", "The subscription's data is not valid JSON")));
            } catch (RuntimeException e) {
                LOG.errorv(e, "Unexpected failure starting a subscription on API {0}", apiId);
                sendError(id, List.of(error("InternalFailure", "InternalFailure")));
            }
        }

        private void deliver(String id, Object event) {
            Subscription subscription = running.get(id);
            if (subscription != null) {
                send("data", id, subscriptions.payload(subscription, event));
            }
        }

        private void stop(String id) {
            Subscription subscription = running.remove(id);
            if (subscription == null) {
                sendError(id, List.of(error("UnknownOperationError", "Unknown operation id " + id)));
                return;
            }
            subscriptions.stop(subscription);
            send("complete", id, null);
        }

        @SuppressWarnings("unchecked")
        private Map<String, Object> variables(JsonNode node) {
            return node.isObject() ? objectMapper.convertValue(node, Map.class) : Map.of();
        }

        private static Map<String, Object> error(String errorType, String message) {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("errorType", errorType);
            error.put("message", message);
            return error;
        }

        private void sendError(String id, List<?> errors) {
            send("error", id, Map.of("errors", errors));
        }

        private void send(String type, String id, Object payload) {
            Map<String, Object> message = new LinkedHashMap<>();
            if (id != null) {
                message.put("id", id);
            }
            message.put("type", type);
            if (payload != null) {
                message.put("payload", payload);
            }
            if (!socket.isClosed()) {
                socket.writeTextMessage(objectMapper.writeValueAsString(message))
                        .onFailure(cause -> LOG.debugv("Could not send to a realtime client: {0}", cause.getMessage()));
            }
        }
    }
}
