package gateway.stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.security.user.password=test-operator")
class EventStreamIntegrationTest {
    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17");
    private static final String OPERATOR = "Basic " + Base64.getEncoder().encodeToString(
            "operator:test-operator".getBytes(StandardCharsets.US_ASCII));

    @LocalServerPort int port;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", postgres::getJdbcUrl);
        properties.add("spring.datasource.username", postgres::getUsername);
        properties.add("spring.datasource.password", postgres::getPassword);
    }

    @Test
    void sendsExactCommittedBytesOnlyToTheTenantAndDisconnectsRevokedKeys() throws Exception {
        String firstTenant = createTenant();
        String secondTenant = createTenant();
        JsonNode firstKey = issueKey(firstTenant);
        String firstAuth = "Bearer " + firstKey.get("key").asText();
        String secondAuth = "Bearer " + issueKey(secondTenant).get("key").asText();
        var first = new Events();
        var second = new Events();

        var firstSocket = connect(firstAuth, first);
        var secondSocket = connect(secondAuth, second);
        try {
            assertThat(json.readTree(first.next()).get("type").asText()).isEqualTo("ready");
            assertThat(json.readTree(second.next()).get("type").asText()).isEqualTo("ready");

            String payload = " { \"demo\" : true } ";
            String id = ingest(firstAuth, payload, "same-key");
            JsonNode frame = json.readTree(first.next());
            assertThat(frame.get("eventId").asText()).isEqualTo(id);
            assertThat(Base64.getDecoder().decode(frame.get("payloadBase64").asText()))
                    .containsExactly(payload.getBytes(StandardCharsets.UTF_8));
            assertThat(ingest(firstAuth, payload, "same-key")).isEqualTo(id);
            assertThat(second.messages.poll(250, TimeUnit.MILLISECONDS)).isNull();

            String otherId = ingest(secondAuth, "2", "same-key");
            assertThat(json.readTree(second.next()).get("eventId").asText()).isEqualTo(otherId);
            assertThat(first.messages.poll(250, TimeUnit.MILLISECONDS)).isNull();

            String revokePath = "/v1/operator/tenants/" + firstTenant + "/keys/" + firstKey.get("id").asText();
            assertThat(send("DELETE", revokePath, OPERATOR, null, null).statusCode()).isEqualTo(204);
            assertThat(first.closed.get(5, TimeUnit.SECONDS)).isEqualTo(1008);
            assertThat(second.closed.isDone()).isFalse();
            expectHandshakeFailure(firstAuth, 401);
        } finally {
            firstSocket.abort();
            secondSocket.abort();
        }
    }

    @Test
    void deniesMissingAndOperatorCredentialsAndDoesNotPublishRolledBackIngest() throws Exception {
        expectHandshakeFailure(null, 401);
        expectHandshakeFailure(OPERATOR, 403);

        String tenant = createTenant();
        String authorization = "Bearer " + issueKey(tenant).get("key").asText();
        var subscriber = new Events();
        var socket = connect(authorization, subscriber);
        try {
            assertThat(json.readTree(subscriber.next()).get("type").asText()).isEqualTo("ready");
            jdbc.update("""
                    INSERT INTO endpoints (id, tenant_id, url, signing_key_ref)
                    VALUES (?, ?, 'https://example.com/hook', 'GATEWAY_SIGNING_KEY')
                    """, UUID.randomUUID(), UUID.fromString(tenant));
            jdbc.execute("ALTER TABLE deliveries ADD CONSTRAINT reject_stream_test CHECK (false) NOT VALID");
            try {
                assertThat(send("POST", "/v1/events", authorization, "1", null).statusCode()).isEqualTo(500);
            } finally {
                jdbc.execute("ALTER TABLE deliveries DROP CONSTRAINT reject_stream_test");
            }
            String committed = ingest(authorization, "2", "after-rollback");
            assertThat(json.readTree(subscriber.next()).get("eventId").asText()).isEqualTo(committed);
            assertThat(subscriber.messages.poll(250, TimeUnit.MILLISECONDS)).isNull();
        } finally {
            socket.abort();
        }
    }

    private void expectHandshakeFailure(String authorization, int status) {
        assertThatThrownBy(() -> connect(authorization, new Events()))
                .isInstanceOfSatisfying(CompletionException.class, failure -> {
                    assertThat(failure.getCause()).isInstanceOfSatisfying(WebSocketHandshakeException.class,
                            handshake -> assertThat(handshake.getResponse().statusCode()).isEqualTo(status));
                });
    }

    private WebSocket connect(String authorization, Events listener) {
        var builder = http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(5));
        if (authorization != null) {
            builder.header("Authorization", authorization);
        }
        return builder.buildAsync(URI.create("ws://127.0.0.1:" + port + "/v1/stream"), listener).join();
    }

    private String createTenant() throws Exception {
        var response = send("POST", "/v1/operator/tenants", OPERATOR, "{\"name\":\"Stream test\"}", null);
        assertThat(response.statusCode()).isEqualTo(201);
        return json.readTree(response.body()).get("id").asText();
    }

    private JsonNode issueKey(String tenant) throws Exception {
        var response = send("POST", "/v1/operator/tenants/" + tenant + "/keys", OPERATOR, "{}", null);
        assertThat(response.statusCode()).isEqualTo(201);
        return json.readTree(response.body());
    }

    private String ingest(String authorization, String payload, String key) throws Exception {
        var response = send("POST", "/v1/events", authorization, payload, key);
        assertThat(response.statusCode()).isEqualTo(202);
        return json.readTree(response.body()).get("id").asText();
    }

    private HttpResponse<String> send(String method, String path, String authorization, String body, String key)
            throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(5)).header("Authorization", authorization);
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        return http.send(request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static class Events implements WebSocket.Listener {
        private final LinkedBlockingQueue<String> messages = new LinkedBlockingQueue<>();
        private final CompletableFuture<Integer> closed = new CompletableFuture<>();
        private final StringBuilder frame = new StringBuilder();

        @Override
        public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
            frame.append(data);
            if (last) {
                messages.add(frame.toString());
                frame.setLength(0);
            }
            socket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket socket, int status, String reason) {
            closed.complete(status);
            return null;
        }

        String next() throws InterruptedException {
            String message = messages.poll(5, TimeUnit.SECONDS);
            assertThat(message).isNotNull();
            return message;
        }
    }
}
