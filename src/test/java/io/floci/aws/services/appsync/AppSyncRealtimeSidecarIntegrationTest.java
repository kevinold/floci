package io.floci.aws.services.appsync;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.SidecarContainersProfile;
import io.floci.aws.testutil.AppSyncRequestSigner;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.appsync.AppSyncClient;
import software.amazon.awssdk.services.appsync.model.AuthenticationType;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** GraphQL subscriptions over the realtime WebSocket, with the real GraphQL and JavaScript sidecars. */
@QuarkusTest
@TestProfile(SidecarContainersProfile.class)
class AppSyncRealtimeSidecarIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String SCHEMA = """
            type Note @aws_api_key @aws_iam { id: ID! title: String owner: String body: String }
            input TextFilter { eq: String beginsWith: String }
            input NoteFilter { title: TextFilter owner: TextFilter and: [NoteFilter] or: [NoteFilter] }
            type Query { note: Note }
            type Mutation { createNote(id: ID!, title: String, owner: String): Note }
            type Subscription {
              onCreateNote(owner: String, filter: NoteFilter): Note
                @aws_subscribe(mutations: ["createNote"]) @aws_api_key @aws_iam
            }
            schema { query: Query mutation: Mutation subscription: Subscription }
            """;
    private static final String NONE_REQUEST = "{\"version\":\"2018-05-29\",\"payload\":$util.toJson($ctx.args)}";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final HttpClient http = HttpClient.newHttpClient();
    private final List<Client> clients = new ArrayList<>();
    private AppSyncClient appSync;
    private String apiId;
    private String apiKey;

    @BeforeAll
    static void requireSidecar() {
        SidecarContainersProfile.requireDockerAndImage("floci.services.appsync.graphql-image");
        SidecarContainersProfile.requireDockerAndImage("floci.services.appsync.js-runtime.image");
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createApi() {
        appSync = AwsTestClients.create(AppSyncClient.builder(), "test", Region.of(REGION));
        apiId = appSync.createGraphqlApi(r -> r.name("realtime-" + UUID.randomUUID()).authenticationType("API_KEY")
                .additionalAuthenticationProviders(p -> p.authenticationType(AuthenticationType.AWS_IAM)))
                .graphqlApi().apiId();
        apiKey = appSync.createApiKey(r -> r.apiId(apiId)).apiKey().id();
        appSync.startSchemaCreation(r -> r.apiId(apiId).definition(SdkBytes.fromUtf8String(SCHEMA)));
        await().atMost(Duration.ofSeconds(30)).until(() -> "SUCCESS".equals(
                appSync.getSchemaCreationStatus(r -> r.apiId(apiId)).statusAsString()));
        appSync.createDataSource(r -> r.apiId(apiId).name("Local").type("NONE"));
        appSync.createResolver(r -> r.apiId(apiId).typeName("Mutation").fieldName("createNote").kind("UNIT")
                .dataSourceName("Local").requestMappingTemplate(NONE_REQUEST)
                .responseMappingTemplate("$util.toJson($ctx.result)"));
        appSync.createResolver(r -> r.apiId(apiId).typeName("Subscription").fieldName("onCreateNote").kind("UNIT")
                .dataSourceName("Local").requestMappingTemplate(NONE_REQUEST).responseMappingTemplate("""
                        #if($ctx.args.owner == "someone-else")$util.unauthorized()#end
                        #if(!$util.isNullOrEmpty($ctx.args.filter))
                          $extensions.setSubscriptionFilter($util.transform.toSubscriptionFilter($ctx.args.filter))
                        #end
                        $util.toJson(null)"""));
    }

    @AfterEach
    void cleanUp() {
        clients.forEach(client -> client.socket.abort());
        try {
            appSync.deleteGraphqlApi(r -> r.apiId(apiId));
        } finally {
            appSync.close();
        }
    }

    @Test
    void aSubscriberReceivesTheMutationItAskedForInItsOwnShape() {
        Client client = connected();
        assertEquals("graphql-ws", client.socket.getSubprotocol());
        client.start("all", "subscription S { made: onCreateNote { ...N title } } fragment N on Note { key: id body }", Map.of());
        assertEquals(Map.of("id", "all", "type", "start_ack"), client.next());

        createNote("n-1", "Blue boat", "ada", "id t: title");

        Map<String, Object> message = client.next();
        assertEquals("data", message.get("type"));
        assertEquals("all", message.get("id"));
        Map<?, ?> note = (Map<?, ?>) ((Map<?, ?>) ((Map<?, ?>) message.get("payload")).get("data")).get("made");
        assertEquals("n-1", note.get("key"));
        assertEquals("Blue boat", note.get("title"));
        assertTrue(note.containsKey("body"), "a field the mutation did not select is null");
        assertNull(note.get("body"));

        client.send(Map.of("type", "stop", "id", "all"));
        assertEquals(Map.of("id", "all", "type", "complete"), client.next());
        createNote("n-2", "Red boat", "ada", "id");
        client.silent();
    }

    @Test
    void argumentsAndFiltersChooseTheEvents() {
        Client client = connected();
        client.start("owner", "subscription S($o: String) { onCreateNote(owner: $o) { id } }", Map.of("o", "ada"));
        assertEquals("start_ack", client.next().get("type"));
        client.start("filter", "subscription S($f: NoteFilter) { onCreateNote(filter: $f) { id } }",
                Map.of("f", Map.of("or", List.of(Map.of("title", Map.of("beginsWith", "Red")),
                        Map.of("owner", Map.of("eq", "bob"))))));
        assertEquals("start_ack", client.next().get("type"));

        createNote("n-1", "Blue boat", "ada", "id title owner");
        assertEquals("owner n-1", client.nextEvent());
        createNote("n-2", "Red boat", "cy", "id title owner");
        assertEquals("filter n-2", client.nextEvent());
        createNote("n-3", "Green boat", "bob", "id title owner");
        assertEquals("filter n-3", client.nextEvent());
        // Without the field the filter reads, the mutation is no event for it.
        createNote("n-4", "Red boat", "cy", "id");
        client.silent();
    }

    @Test
    void aJavaScriptResolverSetsTheFilterToo() {
        appSync.updateResolver(r -> r.apiId(apiId).typeName("Subscription").fieldName("onCreateNote").kind("UNIT")
                .dataSourceName("Local").runtime(runtime -> runtime.name("APPSYNC_JS").runtimeVersion("1.0.0")).code("""
                        import { util, extensions } from "@aws-appsync/utils";
                        export function request(ctx) { return { payload: null }; }
                        export function response(ctx) {
                          extensions.setSubscriptionFilter(util.transform.toSubscriptionFilter({ title: { beginsWith: "Red" } }));
                          return null;
                        }
                        """));
        Client client = connected();
        client.start("js", "subscription { onCreateNote { id } }", Map.of());
        assertEquals("start_ack", client.next().get("type"));

        createNote("n-1", "Blue boat", "ada", "id title");
        createNote("n-2", "Red boat", "ada", "id title");
        assertEquals("js n-2", client.nextEvent());
    }

    @Test
    void aSubscriptionThatMayNotStartSaysWhy() {
        Client client = connected();
        client.start("denied", "subscription { onCreateNote(owner: \"someone-else\") { id } }", Map.of());
        assertEquals("Unauthorized", client.nextError("denied").get("errorType"));
        client.start("unknown", "subscription { onNothing { id } }", Map.of());
        assertTrue(String.valueOf(client.nextError("unknown").get("message")).contains("onNothing"));
        client.start("query", "query { note { id } }", Map.of());
        assertEquals("UnsupportedOperation", client.nextError("query").get("errorType"));
        client.start("two", "subscription { a: onCreateNote { id } b: onCreateNote { id } }", Map.of());
        assertNotNull(client.nextError("two"));

        client.start("once", "subscription { onCreateNote { id } }", Map.of());
        assertEquals("start_ack", client.next().get("type"));
        client.start("once", "subscription { onCreateNote { id } }", Map.of());
        assertNotNull(client.nextError("once"));
    }

    @Test
    void aConnectionWithoutValidCredentialsIsRefusedAndClosed() throws Exception {
        Client client = open(Map.of("host", "localhost", "x-api-key", "da2-unknown"));
        client.send(Map.of("type", "connection_init"));

        Map<String, Object> message = client.next();
        assertEquals("connection_error", message.get("type"));
        Map<?, ?> error = (Map<?, ?>) ((List<?>) ((Map<?, ?>) message.get("payload")).get("errors")).getFirst();
        assertEquals("UnauthorizedException", error.get("errorType"));
        assertEquals(401, error.get("errorCode"));
        assertTrue(client.closed.await(10, TimeUnit.SECONDS));
    }

    @Test
    void anIamCallerSignsTheConnectionAndEachSubscription() throws Exception {
        Client client = open(sign("{}", "/connect"));
        client.send(Map.of("type", "connection_init"));
        assertEquals("connection_ack", client.next().get("type"));

        String data = mapper.writeValueAsString(Map.of("query", "subscription { onCreateNote { id } }", "variables", Map.of()));
        client.startSigned("iam", data, sign(data, ""));
        assertEquals("start_ack", client.next().get("type"));
        createNote("n-1", "Blue boat", "ada", "id");
        assertEquals("iam n-1", client.nextEvent());

        client.startSigned("forged", data, sign("{}", ""));
        assertEquals("BadRequestException", client.nextError("forged").get("errorType"));
    }

    private Map<String, String> sign(String body, String pathSuffix) throws Exception {
        return AppSyncRequestSigner.signedHeaders(apiId, "localhost", body, "test", "test", REGION, Instant.now(), pathSuffix);
    }

    private void createNote(String id, String title, String owner, String selection) {
        given().contentType("application/json").header("x-api-key", apiKey)
                .body(Map.of("query", "mutation M($i: ID!, $t: String, $o: String) { createNote(id: $i, title: $t, owner: $o) { "
                        + selection + " } }", "variables", Map.of("i", id, "t", title, "o", owner)))
                .post("/v1/apis/" + apiId + "/graphql")
                .then().statusCode(200).body("errors", nullValue());
    }

    private Client connected() {
        Client client = open(Map.of("host", "localhost", "x-api-key", apiKey));
        client.send(Map.of("type", "connection_init"));
        assertEquals(Map.of("type", "connection_ack", "payload", Map.of("connectionTimeoutMs", 300_000)), client.next());
        return client;
    }

    private Client open(Map<String, String> headers) {
        String header = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mapper.writeValueAsString(headers).getBytes(StandardCharsets.UTF_8));
        Client client = new Client();
        client.socket = http.newWebSocketBuilder().subprotocols("graphql-ws", "header-" + header)
                .buildAsync(URI.create("ws://localhost:" + RestAssured.port + "/v1/apis/" + apiId + "/graphql/realtime"), client)
                .join();
        clients.add(client);
        return client;
    }

    private final class Client implements WebSocket.Listener {

        private final BlockingQueue<Map<String, Object>> messages = new LinkedBlockingQueue<>();
        private final CountDownLatch closed = new CountDownLatch(1);
        private final StringBuilder partial = new StringBuilder();
        private WebSocket socket;

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            partial.append(data);
            if (last) {
                messages.add(mapper.readValue(partial.toString(), Map.class));
                partial.setLength(0);
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            closed.countDown();
            return null;
        }

        private void send(Map<String, ?> message) {
            socket.sendText(mapper.writeValueAsString(message), true).join();
        }

        private void start(String id, String query, Map<String, ?> variables) {
            startSigned(id, mapper.writeValueAsString(Map.of("query", query, "variables", variables)),
                    Map.of("host", "localhost", "x-api-key", apiKey));
        }

        private void startSigned(String id, String data, Map<String, String> authorization) {
            send(Map.of("id", id, "type", "start", "payload",
                    Map.of("data", data, "extensions", Map.of("authorization", authorization))));
        }

        private Map<String, Object> next() {
            Map<String, Object> message = poll(30);
            assertNotNull(message, "no message arrived");
            return message;
        }

        private String nextEvent() {
            Map<String, Object> message = next();
            assertEquals("data", message.get("type"), message::toString);
            Map<?, ?> data = (Map<?, ?>) ((Map<?, ?>) message.get("payload")).get("data");
            return message.get("id") + " " + ((Map<?, ?>) data.get("onCreateNote")).get("id");
        }

        private Map<?, ?> nextError(String id) {
            Map<String, Object> message = next();
            assertEquals("error", message.get("type"), message::toString);
            assertEquals(id, message.get("id"));
            return (Map<?, ?>) ((List<?>) ((Map<?, ?>) message.get("payload")).get("errors")).getFirst();
        }

        private void silent() {
            assertNull(poll(1));
        }

        private Map<String, Object> poll(int seconds) {
            try {
                return messages.poll(seconds, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }
}
