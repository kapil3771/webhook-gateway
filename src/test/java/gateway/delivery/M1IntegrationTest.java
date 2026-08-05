package gateway.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import okhttp3.Dispatcher;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.tls.HandshakeCertificates;
import okhttp3.tls.HeldCertificate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@AutoConfigureMockMvc
@SpringBootTest(properties = {
    "spring.security.user.password=test-operator",
    "GATEWAY_ALLOWED_DESTINATIONS=https://receiver.example/hook"
})
class M1IntegrationTest {
    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17");
    private static final String URL = "https://receiver.example/hook";
    private static final String AUTH = "Basic " + Base64.getEncoder()
            .encodeToString("operator:test-operator".getBytes(StandardCharsets.US_ASCII));
    private static final byte[] KEY = new byte[32];

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired DeliveryClaimService claims;
    @Autowired DeliveryResultService results;
    @Autowired DeliveryRecovery recovery;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", postgres::getJdbcUrl);
        properties.add("spring.datasource.username", postgres::getUsername);
        properties.add("spring.datasource.password", postgres::getPassword);
    }

    @BeforeEach
    void clear() {
        jdbc.execute("TRUNCATE delivery_attempts, deliveries, events, endpoints");
    }

    @Test
    void operatorIngestsAndInspectsASignedHttpsDelivery() throws Exception {
        mvc.perform(get("/v1/events")).andExpect(status().isUnauthorized());
        mvc.perform(post("/v1/endpoints").header(HttpHeaders.AUTHORIZATION, AUTH)
                .contentType(MediaType.APPLICATION_JSON).content("{\"url\":\"https://localhost/hook\"}"))
                .andExpect(status().isBadRequest());
        String endpoint = register();
        mvc.perform(get("/v1/endpoints").header(HttpHeaders.AUTHORIZATION, AUTH))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].id").value(endpoint));
        mvc.perform(get("/v1/deliveries/{id}/attempts", endpoint).header(HttpHeaders.AUTHORIZATION, AUTH))
                .andExpect(status().isNotFound());
        String event = ingest(" { \"order\": 1 } ");
        String newer = ingest("null");
        mvc.perform(get("/v1/events/{id}", event).header(HttpHeaders.AUTHORIZATION, AUTH))
                .andExpect(status().isOk()).andExpect(content().string(" { \"order\": 1 } "));
        String firstPage = mvc.perform(get("/v1/events").param("limit", "1")
                .header(HttpHeaders.AUTHORIZATION, AUTH))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].id").value(newer))
                .andReturn().getResponse().getContentAsString();
        String cursor = json.readTree(firstPage).get("nextCursor").asText();
        mvc.perform(get("/v1/events").param("limit", "1").param("cursor", cursor)
                .header(HttpHeaders.AUTHORIZATION, AUTH))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].id").value(event));

        try (var receiver = new TlsReceiver()) {
            receiver.server.enqueue(new MockResponse().setResponseCode(204));
            worker(receiver, 5000).poll();
            var request = receiver.server.takeRequest(1, TimeUnit.SECONDS);
            assertThat(request).isNotNull();
            assertThat(request.getHandshake()).isNotNull();
            assertThat(request.getPath()).isEqualTo("/hook");
            byte[] payload = request.getBody().readByteArray();
            assertThat(new String(payload, StandardCharsets.UTF_8)).isEqualTo(" { \"order\": 1 } ");
            String delivery = request.getHeader("Webhook-Id");
            String timestamp = request.getHeader("Webhook-Timestamp");
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(KEY, "HmacSHA256"));
            mac.update((delivery + "." + timestamp + ".").getBytes(StandardCharsets.US_ASCII));
            assertThat(request.getHeader("Webhook-Signature"))
                    .isEqualTo("v1," + Base64.getEncoder().encodeToString(mac.doFinal(payload)));

            mvc.perform(get("/v1/deliveries").param("eventId", event).param("state", "succeeded")
                    .header(HttpHeaders.AUTHORIZATION, AUTH))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].id").value(delivery));
            mvc.perform(get("/v1/deliveries/{id}", delivery).header(HttpHeaders.AUTHORIZATION, AUTH))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("succeeded"))
                    .andExpect(jsonPath("$.lease_token").doesNotExist());
            mvc.perform(get("/v1/deliveries/{id}/attempts", delivery).header(HttpHeaders.AUTHORIZATION, AUTH))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].http_status").value(204));
        }
    }

    @Test
    void slowReceiverSchedulesARetryAndDisableStopsTheNextSend() throws Exception {
        String endpoint = register();
        ingest("{\"order\":2}");
        try (var receiver = new TlsReceiver()) {
            receiver.server.enqueue(new MockResponse().setResponseCode(204)
                    .setHeadersDelay(2, TimeUnit.SECONDS));
            var worker = worker(receiver, 1000);
            worker.poll();
            assertThat(receiver.server.takeRequest(1, TimeUnit.SECONDS)).isNotNull();
            assertThat(jdbc.queryForObject("SELECT state FROM deliveries", String.class)).isEqualTo("failed");
            mvc.perform(patch("/v1/endpoints/{id}", endpoint).header(HttpHeaders.AUTHORIZATION, AUTH)
                    .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":false}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(false));
            jdbc.execute("UPDATE deliveries SET next_attempt_at = now()");
            assertThat(jdbc.queryForObject("SELECT outcome FROM delivery_attempts", String.class))
                    .isEqualTo("unknown");
            // The canceled client can still be unwinding. Use a fresh one for the next poll.
            worker(receiver, 1000).poll();
            assertThat(jdbc.queryForObject("SELECT state FROM deliveries", String.class)).isEqualTo("dead");
            assertThat(receiver.server.getRequestCount()).isEqualTo(1);
        }
    }

    @Test
    void retriesATransientHttpsResponseAfterTheDueTimeWithTheSameDeliveryId() throws Exception {
        register();
        ingest("{\"order\":3}");
        try (var receiver = new TlsReceiver()) {
            receiver.server.enqueue(new MockResponse().setResponseCode(503));
            receiver.server.enqueue(new MockResponse().setResponseCode(204));

            worker(receiver, 5000).poll();
            var first = receiver.server.takeRequest(1, TimeUnit.SECONDS);
            assertThat(first).isNotNull();
            worker(receiver, 5000).poll();
            assertThat(receiver.server.getRequestCount()).isEqualTo(1);

            jdbc.execute("UPDATE deliveries SET next_attempt_at = now()");
            worker(receiver, 5000).poll();
            var second = receiver.server.takeRequest(1, TimeUnit.SECONDS);
            assertThat(second).isNotNull();
            assertThat(second.getHeader("Webhook-Id")).isEqualTo(first.getHeader("Webhook-Id"));
            assertThat(second.getBody().readByteArray()).containsExactly(first.getBody().readByteArray());
            assertThat(jdbc.queryForObject("SELECT state FROM deliveries", String.class)).isEqualTo("succeeded");
            assertThat(jdbc.queryForList("SELECT http_status FROM delivery_attempts ORDER BY attempt_no",
                    Integer.class)).containsExactly(503, 204);
        }
    }

    @Test
    void doesNotFollowReceiverRedirects() throws Exception {
        register();
        ingest("null");
        try (var receiver = new TlsReceiver()) {
            receiver.server.enqueue(new MockResponse().setResponseCode(307)
                    .addHeader("Location", "https://receiver.example/another-path"));
            receiver.server.enqueue(new MockResponse().setResponseCode(204));

            worker(receiver, 5000).poll();

            assertThat(receiver.server.getRequestCount()).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT http_status FROM delivery_attempts", Integer.class))
                    .isEqualTo(307);
            assertThat(jdbc.queryForObject("SELECT state FROM deliveries", String.class)).isEqualTo("dead");
        }
    }

    private String register() throws Exception {
        String response = mvc.perform(post("/v1/endpoints").header(HttpHeaders.AUTHORIZATION, AUTH)
                .contentType(MediaType.APPLICATION_JSON).content("{\"url\":\"" + URL + "\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return json.readTree(response).get("id").asText();
    }

    private String ingest(String payload) throws Exception {
        String response = mvc.perform(post("/v1/events").header(HttpHeaders.AUTHORIZATION, AUTH)
                .contentType(MediaType.APPLICATION_JSON).content(payload))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        return json.readTree(response).get("id").asText();
    }

    private DeliveryWorker worker(TlsReceiver receiver, long timeoutMillis) {
        var sender = new WebhookSender(URL, Base64.getEncoder().encodeToString(KEY),
                receiver.client.newBuilder().dispatcher(new Dispatcher()).build(), timeoutMillis);
        return new DeliveryWorker(claims, results, recovery, jdbc, sender);
    }

    private static final class TlsReceiver implements AutoCloseable {
        final MockWebServer server = new MockWebServer();
        final OkHttpClient client;

        TlsReceiver() throws Exception {
            var certificate = new HeldCertificate.Builder().addSubjectAlternativeName("receiver.example").build();
            var serverTls = new HandshakeCertificates.Builder().heldCertificate(certificate).build();
            var clientTls = new HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate()).build();
            var loopback = InetAddress.getByName("127.0.0.1");
            server.useHttps(serverTls.sslSocketFactory(), false);
            server.start(loopback, 0);
            // Route only the test's approved hostname to the in-process TLS receiver.
            client = WebhookSender.clientBuilder().dns(host -> List.of(loopback))
                    .sslSocketFactory(clientTls.sslSocketFactory(), clientTls.trustManager())
                    .addInterceptor(chain -> chain.proceed(chain.request().newBuilder()
                            .url(chain.request().url().newBuilder().port(server.getPort()).build()).build()))
                    .build();
        }

        @Override
        public void close() throws Exception {
            server.close();
        }
    }
}
