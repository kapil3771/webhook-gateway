package gateway.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.security.MessageDigest;
import java.util.UUID;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import okhttp3.Dispatcher;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.tls.HandshakeCertificates;
import okhttp3.tls.HeldCertificate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@AutoConfigureMockMvc
@SpringBootTest(properties = {
    "spring.security.user.password=test-operator",
    "GATEWAY_ALLOWED_DESTINATIONS=https://receiver.example/hook,https://private.example/hook,https://unresolved.example/hook"
})
class M1IntegrationTest {
    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17");
    private static final String URL = "https://receiver.example/hook";
    private static final String AUTH = "Basic " + Base64.getEncoder()
            .encodeToString("operator:test-operator".getBytes(StandardCharsets.US_ASCII));
    private static final byte[] KEY = new byte[32];
    private static final byte[] OTHER_KEY = "01234567890123456789012345678901".getBytes(StandardCharsets.US_ASCII);
    private static final String OTHER_REFERENCE = "GATEWAY_SIGNING_KEY_OTHER";

    @TestConfiguration
    static class TestSigningKeys {
        @Bean
        @Primary
        PublicDestinationDns fixtureDns() {
            return new PublicDestinationDns(host -> switch (host) {
                case "receiver.example", "customer.example" -> List.of(InetAddress.getByName("8.8.8.8"));
                case "private.example" -> List.of(InetAddress.getByName("8.8.8.8"),
                        InetAddress.getByName("127.0.0.1"));
                default -> throw new UnknownHostException(host);
            });
        }

        @Bean
        @Primary
        SigningKeys fixtureSigningKeys() {
            return new SigningKeys(ref -> switch (ref) {
                case SigningKeys.DEFAULT_REFERENCE -> Base64.getEncoder().encodeToString(KEY);
                case OTHER_REFERENCE -> Base64.getEncoder().encodeToString(OTHER_KEY);
                default -> ref.endsWith("_WEBHOOK") ? Base64.getEncoder().encodeToString(OTHER_KEY) : null;
            });
        }
    }

    @Autowired SigningKeys signingKeys;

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
    void refusesAllowlistedEndpointsWithUnsafeOrUnresolvedDns() throws Exception {
        for (String host : List.of("private.example", "unresolved.example")) {
            var request = json.createObjectNode().put("url", "https://" + host + "/hook");
            mvc.perform(post("/v1/endpoints").header(HttpHeaders.AUTHORIZATION, AUTH)
                    .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(request)))
                    .andExpect(status().isBadRequest());
        }

        assertThat(jdbc.queryForObject("SELECT count(*) FROM endpoints", Long.class)).isZero();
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
            assertThat(verifies(request, payload, KEY)).isTrue();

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
            jdbc.execute("UPDATE endpoints SET next_send_at = now()");
            assertThat(jdbc.queryForObject("SELECT outcome FROM delivery_attempts", String.class))
                    .isEqualTo("unknown");
            // The canceled client can still be unwinding. Use a fresh one for the next poll.
            worker(receiver, 1000).poll();
            assertThat(jdbc.queryForObject("SELECT state FROM deliveries", String.class)).isEqualTo("dead");
            assertThat(receiver.server.getRequestCount()).isEqualTo(1);
        }
    }

    @Test
    void metricsDistinguishWaitingRetriesFromOverdueWork() throws Exception {
        register();
        ingest("{\"order\":3}");
        var registry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        try (var receiver = new TlsReceiver()) {
            new DeliveryMetrics(jdbc).bindTo(registry);
            var pending = registry.get("gateway.deliveries").tag("state", "pending").gauge();
            var failed = registry.get("gateway.deliveries").tag("state", "failed").gauge();
            var overdue = registry.get("gateway.oldest.due.seconds").gauge();
            assertThat(pending.value()).isEqualTo(1);
            receiver.server.enqueue(new MockResponse().setResponseCode(503));
            worker(receiver, 5000).poll();
            assertThat(pending.value()).isZero();
            assertThat(failed.value()).isEqualTo(1);
            assertThat(overdue.value()).isZero();
            jdbc.execute("UPDATE deliveries SET next_attempt_at = now() - interval '10 seconds'");
            assertThat(overdue.value()).isGreaterThanOrEqualTo(10);
        } finally {
            registry.close();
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
            jdbc.execute("UPDATE endpoints SET next_send_at = now()");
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

    @Test
    void sendsEachEndpointWithItsOwnKeyAndDetectsTampering() throws Exception {
        String firstEndpoint = register();
        String secondEndpoint = register(OTHER_REFERENCE);
        ingest("{\"order\":4}");

        try (var receiver = new TlsReceiver()) {
            receiver.server.enqueue(new MockResponse().setResponseCode(204));
            receiver.server.enqueue(new MockResponse().setResponseCode(204));

            for (int index = 0; index < 2; index++) {
                worker(receiver, 5000).poll();
                var request = receiver.server.takeRequest(1, TimeUnit.SECONDS);
                assertThat(request).isNotNull();
                String endpoint = jdbc.queryForObject("SELECT endpoint_id::text FROM deliveries WHERE id = ?",
                        String.class, UUID.fromString(request.getHeader("Webhook-Id")));
                assertThat(endpoint).isIn(firstEndpoint, secondEndpoint);
                byte[] expected = endpoint.equals(firstEndpoint) ? KEY : OTHER_KEY;
                byte[] wrong = endpoint.equals(firstEndpoint) ? OTHER_KEY : KEY;
                byte[] payload = request.getBody().readByteArray();
                assertThat(verifies(request, payload, expected)).isTrue();
                assertThat(verifies(request, payload, wrong)).isFalse();
                assertThat(verifies(request, "{}".getBytes(StandardCharsets.UTF_8), expected)).isFalse();
            }
        }
    }

    @Test
    void listsOnlyDeadLettersAndNeverSendsWithoutTheConfiguredKey() throws Exception {
        mvc.perform(post("/v1/endpoints").header(HttpHeaders.AUTHORIZATION, AUTH)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("url", URL, "signingKeyRef", "GATEWAY_SIGNING_KEY_MISSING"))))
                .andExpect(status().isBadRequest());
        String endpoint = register(OTHER_REFERENCE);
        String event = ingest("1");
        jdbc.update("UPDATE endpoints SET signing_key_ref = ? WHERE id = ?",
                "GATEWAY_SIGNING_KEY_REMOVED", UUID.fromString(endpoint));

        try (var receiver = new TlsReceiver()) {
            worker(receiver, 5000).poll();
            assertThat(receiver.server.getRequestCount()).isZero();
        }
        ingest("2");
        mvc.perform(get("/v1/deliveries").param("state", "dead"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/v1/deliveries").param("state", "dead").header(HttpHeaders.AUTHORIZATION, AUTH))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].event_id").value(event))
                .andExpect(jsonPath("$.items[0].last_error_code").value("signing_key_unavailable"));
        assertThat(jdbc.queryForObject("SELECT error_code FROM delivery_attempts", String.class))
                .isEqualTo("signing_key_unavailable");
    }

    @Test
    void recoversAfterReceiverAcceptanceAndAnUncommittedResult() throws Exception {
        register();
        ingest("{\"order\":5}");

        try (var receiver = new TlsReceiver()) {
            receiver.server.enqueue(new MockResponse().setResponseCode(204));
            receiver.server.enqueue(new MockResponse().setResponseCode(204));
            jdbc.execute("""
                    ALTER TABLE deliveries ADD CONSTRAINT reject_success_for_test CHECK (state <> 'succeeded')
                    """);
            try {
                assertThatThrownBy(() -> worker(receiver, 5000).poll())
                        .isInstanceOf(DataIntegrityViolationException.class);
            } finally {
                jdbc.execute("ALTER TABLE deliveries DROP CONSTRAINT reject_success_for_test");
            }
            var accepted = receiver.server.takeRequest(1, TimeUnit.SECONDS);
            assertThat(accepted).isNotNull();
            UUID deliveryId = UUID.fromString(accepted.getHeader("Webhook-Id"));
            UUID expiredToken = jdbc.queryForObject("""
                    SELECT lease_token FROM deliveries WHERE id = ? AND state = 'delivering'
                    """, UUID.class, deliveryId);
            assertThat(jdbc.queryForObject("SELECT finished_at IS NULL FROM delivery_attempts", Boolean.class))
                    .isTrue();

            jdbc.execute("UPDATE deliveries SET lease_until = now() - interval '1 second'");
            worker(receiver, 5000).poll();
            assertThat(receiver.server.getRequestCount()).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT outcome FROM delivery_attempts", String.class))
                    .isEqualTo("unknown");
            jdbc.execute("UPDATE deliveries SET next_attempt_at = now()");
            jdbc.execute("UPDATE endpoints SET next_send_at = now()");
            worker(receiver, 5000).poll();

            var retry = receiver.server.takeRequest(1, TimeUnit.SECONDS);
            assertThat(retry).isNotNull();
            assertThat(retry.getHeader("Webhook-Id")).isEqualTo(accepted.getHeader("Webhook-Id"));
            assertThat(retry.getBody().readByteArray()).containsExactly(accepted.getBody().readByteArray());
            assertThat(results.markHttpFailure(new ClaimedDelivery(deliveryId, expiredToken), 503)).isFalse();
            assertThat(jdbc.queryForObject("SELECT state FROM deliveries", String.class)).isEqualTo("succeeded");
            assertThat(jdbc.queryForList("SELECT outcome FROM delivery_attempts ORDER BY attempt_no", String.class))
                    .containsExactly("unknown", "succeeded");
        }
    }

    @Test
    void tenantKeysScopeEveryCustomerRouteAndCannotProvision() throws Exception {
        String first = createTenant("First");
        String second = createTenant("Second");
        var firstKey = issueKey(first);
        var secondKey = issueKey(second);
        String firstAuth = "Bearer " + firstKey.get("key").asText();
        String secondAuth = "Bearer " + secondKey.get("key").asText();
        String secondEndpoint = provisionEndpoint(second, tenantSigningRef(second));
        String firstEndpoint = provisionEndpoint(first, tenantSigningRef(first));
        mvc.perform(post("/v1/operator/tenants/{id}/keys", second).header(HttpHeaders.AUTHORIZATION, firstAuth)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/v1/endpoints").header(HttpHeaders.AUTHORIZATION, firstAuth)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("url", URL))))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/v1/operator/tenants/{id}/endpoints", first).header(HttpHeaders.AUTHORIZATION, AUTH)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(
                                Map.of("url", URL, "signingKeyRef", tenantSigningRef(second)))))
                .andExpect(status().isBadRequest());

        String firstEvent = tenantIngest(firstAuth, "1", second);
        String secondEvent = tenantIngest(secondAuth, "2", first);
        assertThat(tenantIngest(firstAuth, "1", second)).isEqualTo(firstEvent);
        assertThat(firstEvent).isNotEqualTo(secondEvent);

        var firstDelivery = claims.claimNext().orElseThrow();
        var secondDelivery = claims.claimNext().orElseThrow();
        results.markSucceeded(firstDelivery, 204);
        results.markSucceeded(secondDelivery, 204);
        UUID otherDelivery = jdbc.queryForObject("SELECT id FROM deliveries WHERE event_id = ?",
                UUID.class, UUID.fromString(secondEvent));
        UUID ownDelivery = jdbc.queryForObject("SELECT id FROM deliveries WHERE event_id = ?",
                UUID.class, UUID.fromString(firstEvent));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM deliveries", Long.class)).isEqualTo(2L);
        mvc.perform(get("/v1/events").header(HttpHeaders.AUTHORIZATION, firstAuth).param("tenantId", second))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].id").value(firstEvent));
        mvc.perform(get("/v1/events/{id}", secondEvent).header(HttpHeaders.AUTHORIZATION, firstAuth))
                .andExpect(status().isNotFound());
        mvc.perform(get("/v1/endpoints").header(HttpHeaders.AUTHORIZATION, firstAuth))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].id").value(firstEndpoint));
        mvc.perform(patch("/v1/endpoints/{id}", secondEndpoint).header(HttpHeaders.AUTHORIZATION, firstAuth)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":false}"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/v1/deliveries").header(HttpHeaders.AUTHORIZATION, firstAuth))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].id").value(ownDelivery.toString()));
        mvc.perform(get("/v1/deliveries/{id}", otherDelivery).header(HttpHeaders.AUTHORIZATION, firstAuth))
                .andExpect(status().isNotFound());
        mvc.perform(get("/v1/deliveries/{id}/attempts", otherDelivery).header(HttpHeaders.AUTHORIZATION, firstAuth))
                .andExpect(status().isNotFound());
        mvc.perform(get("/v1/deliveries/{id}/attempts", ownDelivery).header(HttpHeaders.AUTHORIZATION, firstAuth))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].http_status").value(204));
    }

    @Test
    void operatorIssuesDigestOnlyKeysAndCanRevokeThem() throws Exception {
        String tenant = createTenant("Revocation");
        String otherTenant = createTenant("Other");
        mvc.perform(post("/v1/operator/tenants/{id}/keys", tenant).header(HttpHeaders.AUTHORIZATION, AUTH)
                        .contentType(MediaType.TEXT_PLAIN).content("{}"))
                .andExpect(status().isUnsupportedMediaType());
        var issued = issueKey(tenant);
        String token = issued.get("key").asText();
        String id = issued.get("id").asText();
        byte[] expectedDigest = MessageDigest.getInstance("SHA-256")
                .digest(token.getBytes(StandardCharsets.US_ASCII));
        assertThat(jdbc.queryForObject("SELECT key_digest FROM api_keys WHERE id = ?",
                byte[].class, UUID.fromString(id))).containsExactly(expectedDigest);
        mvc.perform(get("/v1/events").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isOk());
        mvc.perform(get("/v1/events").header(HttpHeaders.AUTHORIZATION, "Bearer wg_" + "A".repeat(43)))
                .andExpect(status().isUnauthorized());
        mvc.perform(delete("/v1/operator/tenants/{tenant}/keys/{key}", otherTenant, id)
                        .header(HttpHeaders.AUTHORIZATION, AUTH))
                .andExpect(status().isNotFound());
        mvc.perform(delete("/v1/operator/tenants/{tenant}/keys/{key}", tenant, id)
                        .header(HttpHeaders.AUTHORIZATION, AUTH))
                .andExpect(status().isNoContent());
        mvc.perform(get("/v1/events").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void tenantRegistersPublicDestinationAndCannotReuseOrBorrowSigningReference() throws Exception {
        String tenant = createTenant("Self service");
        String other = createTenant("Other namespace");
        String auth = "Bearer " + issueKey(tenant).get("key").asText();
        String reference = selfServiceSigningRef(tenant);
        String url = "https://customer.example/hook";

        mvc.perform(customerRegistration(auth, url, selfServiceSigningRef(other)))
                .andExpect(status().isBadRequest());
        for (String unsafe : List.of("http://customer.example/hook", "https://customer.example:8443/hook",
                "https://private.example/hook", "https://unresolved.example/hook")) {
            mvc.perform(customerRegistration(auth, unsafe, reference)).andExpect(status().isBadRequest());
        }
        mvc.perform(post("/v1/operator/tenants/{id}/endpoints", tenant).header(HttpHeaders.AUTHORIZATION, AUTH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("url", URL, "signingKeyRef", reference))))
                .andExpect(status().isBadRequest());
        mvc.perform(customerRegistration(auth, url, reference).header("X-Tenant-Id", other))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.url").value(url));
        mvc.perform(customerRegistration(auth, "https://customer.example/other", reference))
                .andExpect(status().isConflict());

        assertThat(jdbc.queryForObject("""
                SELECT customer_managed AND tenant_id = CAST(? AS uuid) FROM endpoints
                """, Boolean.class, tenant)).isTrue();
        tenantIngest(auth, "1", other);
        try (var receiver = new TlsReceiver()) {
            receiver.server.enqueue(new MockResponse().setResponseCode(307)
                    .addHeader("Location", "https://customer.example/other"));
            receiver.server.enqueue(new MockResponse().setResponseCode(204));

            worker(receiver, 5000).poll();

            var received = receiver.server.takeRequest(1, TimeUnit.SECONDS);
            assertThat(received).isNotNull();
            assertThat(received.getHandshake()).isNotNull();
            assertThat(received.getPath()).isEqualTo("/hook");
            assertThat(verifies(received, received.getBody().readByteArray(), OTHER_KEY)).isTrue();
            assertThat(receiver.server.getRequestCount()).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT state FROM deliveries", String.class)).isEqualTo("dead");
        }
    }

    @Test
    void customerDestinationIsBlockedIfDialTimeDnsIsNoLongerPublic() throws Exception {
        String tenant = createTenant("Changing DNS");
        String auth = "Bearer " + issueKey(tenant).get("key").asText();
        mvc.perform(customerRegistration(auth, "https://customer.example/hook", selfServiceSigningRef(tenant)))
                .andExpect(status().isCreated());
        tenantIngest(auth, "1", tenant);
        var changedDns = new PublicDestinationDns(host -> List.of(InetAddress.getByName("127.0.0.1")));
        var sender = new WebhookSender(URL, signingKeys, changedDns);
        new DeliveryWorker(claims, results, recovery, jdbc, sender).poll();

        assertThat(jdbc.queryForObject("SELECT state FROM deliveries", String.class)).isEqualTo("dead");
        assertThat(jdbc.queryForObject("SELECT error_code FROM delivery_attempts", String.class))
                .isEqualTo("destination_blocked");
    }

    private MockHttpServletRequestBuilder customerRegistration(
            String authorization, String url, String reference) throws Exception {
        return post("/v1/endpoints").header(HttpHeaders.AUTHORIZATION, authorization)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("url", url, "signingKeyRef", reference)));
    }

    private static String selfServiceSigningRef(String tenant) {
        return tenantSigningRef(tenant).replace("_WEBHOOK", "_SELF_WEBHOOK");
    }

    @Test
    void dashboardAssetsArePublicButDeliveryDataRequiresAuthentication() throws Exception {
        mvc.perform(get("/dashboard/index.html")).andExpect(status().isOk())
                .andExpect(content().string(containsString("Tenant API key")));
        mvc.perform(get("/dashboard/dashboard.css")).andExpect(status().isOk());
        mvc.perform(get("/dashboard/dashboard.js")).andExpect(status().isOk());
        mvc.perform(get("/dashboard/other.html")).andExpect(status().isUnauthorized());
        mvc.perform(get("/v1/deliveries")).andExpect(status().isUnauthorized());

        String tenant = createTenant("Dashboard");
        String authorization = "Bearer " + issueKey(tenant).get("key").asText();
        mvc.perform(get("/v1/deliveries").header(HttpHeaders.AUTHORIZATION, authorization))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty());
    }

    @Test
    void terminalDeliveryCanBeReplayedWithIndependentSignedAttempts() throws Exception {
        String tenant = createTenant("Replay");
        String authorization = "Bearer " + issueKey(tenant).get("key").asText();
        provisionEndpoint(tenant, tenantSigningRef(tenant));
        String event = tenantIngest(authorization, "{\"replay\":true}", tenant);

        try (var receiver = new TlsReceiver()) {
            receiver.server.enqueue(new MockResponse().setResponseCode(404));
            receiver.server.enqueue(new MockResponse().setResponseCode(204));
            worker(receiver, 5000).poll();
            var original = receiver.server.takeRequest(1, TimeUnit.SECONDS);
            assertThat(original).isNotNull();
            String source = original.getHeader("Webhook-Id");
            String replay = acceptedReplay(source, authorization);
            assertThat(replay).isNotEqualTo(source);

            mvc.perform(get("/v1/deliveries/{id}", replay).header(HttpHeaders.AUTHORIZATION, authorization))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("pending"))
                    .andExpect(jsonPath("$.attempt_count").value(0))
                    .andExpect(jsonPath("$.event_id").value(event))
                    .andExpect(jsonPath("$.replay_of_delivery_id").value(source));
            mvc.perform(get("/v1/deliveries/{id}/attempts", replay)
                            .header(HttpHeaders.AUTHORIZATION, authorization))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.items").isEmpty());

            jdbc.execute("UPDATE endpoints SET next_send_at = now()");
            worker(receiver, 5000).poll();
            var resend = receiver.server.takeRequest(1, TimeUnit.SECONDS);
            assertThat(resend).isNotNull();
            assertThat(resend.getHeader("Webhook-Id")).isEqualTo(replay);
            byte[] bytes = resend.getBody().readByteArray();
            assertThat(bytes).containsExactly(original.getBody().readByteArray());
            assertThat(verifies(resend, bytes, OTHER_KEY)).isTrue();

            mvc.perform(get("/v1/deliveries/{id}/attempts", source)
                            .header(HttpHeaders.AUTHORIZATION, authorization))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(1))
                    .andExpect(jsonPath("$.items[0].http_status").value(404));
            mvc.perform(get("/v1/deliveries/{id}/attempts", replay)
                            .header(HttpHeaders.AUTHORIZATION, authorization))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(1))
                    .andExpect(jsonPath("$.items[0].attempt_no").value(1))
                    .andExpect(jsonPath("$.items[0].http_status").value(204));
            String next = acceptedReplay(replay, authorization);
            assertThat(acceptedReplay(replay, authorization)).isNotEqualTo(next);
            mvc.perform(get("/v1/deliveries/{id}", next).header(HttpHeaders.AUTHORIZATION, authorization))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.replay_of_delivery_id").value(replay));
        }
    }

    @Test
    void refusesReplayOfActiveDisabledOrOtherTenantDelivery() throws Exception {
        String tenant = createTenant("Replay owner");
        String other = createTenant("Other");
        String ownerKey = "Bearer " + issueKey(tenant).get("key").asText();
        String otherKey = "Bearer " + issueKey(other).get("key").asText();
        String endpoint = provisionEndpoint(tenant, tenantSigningRef(tenant));
        tenantIngest(ownerKey, "1", tenant);
        String delivery = jdbc.queryForObject("SELECT id::text FROM deliveries", String.class);
        var replay = post("/v1/deliveries/{id}/replay", delivery)
                .contentType(MediaType.APPLICATION_JSON).content("{}");
        mvc.perform(replay).andExpect(status().isUnauthorized());
        mvc.perform(post("/v1/deliveries/{id}/replay", delivery).header(HttpHeaders.AUTHORIZATION, otherKey)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/v1/deliveries/{id}/replay", delivery).header(HttpHeaders.AUTHORIZATION, ownerKey)
                        .contentType(MediaType.TEXT_PLAIN).content("{}"))
                .andExpect(status().isUnsupportedMediaType());
        mvc.perform(replay.header(HttpHeaders.AUTHORIZATION, ownerKey)).andExpect(status().isConflict());
        var claim = claims.claimNext().orElseThrow();
        mvc.perform(replay).andExpect(status().isConflict());
        results.markHttpFailure(claim, 503);
        mvc.perform(replay).andExpect(status().isConflict());
        jdbc.execute("UPDATE deliveries SET next_attempt_at = now()");
        jdbc.execute("UPDATE endpoints SET next_send_at = now()");
        results.markHttpFailure(claims.claimNext().orElseThrow(), 404);
        mvc.perform(patch("/v1/endpoints/{id}", endpoint).header(HttpHeaders.AUTHORIZATION, ownerKey)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":false}"))
                .andExpect(status().isOk());
        mvc.perform(replay).andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM deliveries", Long.class)).isEqualTo(1L);
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "deliveryBenchmark", matches = "true")
    void measureSignedDeliveryBurst() throws Exception {
        String tenant = createTenant("Local benchmark");
        String auth = "Bearer " + issueKey(tenant).get("key").asText();
        provisionEndpoint(tenant, tenantSigningRef(tenant));
        try (var receiver = new TlsReceiver()) {
            var sender = worker(receiver, 5000);
            int count = 20;
            receiver.server.enqueue(new MockResponse().setResponseCode(503));
            for (int i = 0; i < count; i++) {
                receiver.server.enqueue(new MockResponse().setResponseCode(204));
                var request = post("/v1/events").header(HttpHeaders.AUTHORIZATION, auth)
                        .header("Idempotency-Key", "order-" + i)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"order\":" + i + "}");
                mvc.perform(request).andExpect(status().isAccepted());
                mvc.perform(request).andExpect(status().isAccepted());
            }
            assertThat(jdbc.queryForObject("SELECT count(*) FROM events", Integer.class)).isEqualTo(count);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM deliveries", Integer.class)).isEqualTo(count);

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(75);
            while (receiver.server.getRequestCount() < count + 1) {
                assertThat(System.nanoTime()).isLessThan(deadline);
                sender.poll();
                Thread.sleep(500);
            }
            var ids = new java.util.HashSet<String>();
            for (int i = 0; i <= count; i++) {
                var request = receiver.server.takeRequest(1, TimeUnit.SECONDS);
                assertThat(request).isNotNull();
                assertThat(verifies(request, request.getBody().readByteArray(), OTHER_KEY)).isTrue();
                ids.add(request.getHeader("Webhook-Id"));
            }
            assertThat(ids).hasSize(count);
            var rows = jdbc.queryForList("""
                    SELECT d.attempt_count, a.http_status, a.attempt_no,
                           round(extract(epoch from a.started_at - d.created_at)*1000, 2) AS start_ms,
                           round(extract(epoch from a.finished_at - d.created_at)*1000, 2) AS finish_ms,
                           round(extract(epoch from a.finished_at - a.started_at)*1000, 2) AS attempt_ms
                    FROM deliveries d JOIN delivery_attempts a ON a.delivery_id = d.id
                    WHERE d.state = 'succeeded' ORDER BY a.started_at
                    """);
            assertThat(rows).hasSize(count + 1);
            assertThat(rows).extracting(row -> row.get("http_status")).containsOnlyOnce(503);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM deliveries WHERE state='succeeded'",
                    Integer.class)).isEqualTo(count);
            json.writerWithDefaultPrettyPrinter().writeValue(new java.io.File("target/delivery.json"), rows);
        }
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "deliveryBenchmark", matches = "true")
    void measureConcurrentDrainAndLeaseRecovery() throws Exception {
        var drains = new java.util.ArrayList<Map<String, Object>>();
        for (int concurrency : List.of(1, 4)) {
            clear();
            try (var receiver = new TlsReceiver()) {
                int jobs = 32;
                var requests = new java.util.HashMap<String, Integer>();
                for (int endpoint = 0; endpoint < 4; endpoint++) {
                    String tenant = createTenant("Drain " + endpoint);
                    String auth = "Bearer " + issueKey(tenant).get("key").asText();
                    provisionEndpoint(tenant, tenantSigningRef(tenant));
                    for (int order = 0; order < jobs / 4; order++) {
                        mvc.perform(post("/v1/events").header(HttpHeaders.AUTHORIZATION, auth)
                                .header("Idempotency-Key", "order-" + order)
                                .contentType(MediaType.APPLICATION_JSON).content("{\"order\":" + order + "}"))
                                .andExpect(status().isAccepted());
                        receiver.server.enqueue(new MockResponse().setResponseCode(204)
                                .setHeadersDelay(100, TimeUnit.MILLISECONDS));
                    }
                }
                assertThat(jdbc.queryForObject("SELECT count(*) FROM deliveries", Integer.class)).isEqualTo(jobs);
                long start = System.nanoTime();
                var progress = new java.util.ArrayList<Map<String, Long>>();
                try (var executor = java.util.concurrent.Executors.newFixedThreadPool(concurrency)) {
                    var tasks = new java.util.ArrayList<java.util.concurrent.Future<?>>();
                    for (int i = 0; i < concurrency; i++) {
                        tasks.add(executor.submit(() -> {
                            var sender = worker(receiver, 5000);
                            while (receiver.server.getRequestCount() < jobs
                                    && elapsedMs(start) < 60_000 && !Thread.currentThread().isInterrupted()) {
                                sender.poll();
                                TimeUnit.MILLISECONDS.sleep(500);
                            }
                            return null;
                        }));
                    }
                    do {
                        long succeeded = jdbc.queryForObject(
                                "SELECT count(*) FROM deliveries WHERE state='succeeded'", Long.class);
                        progress.add(Map.of("elapsed_ms", elapsedMs(start), "remaining", jobs - succeeded));
                        if (succeeded == jobs) {
                            break;
                        }
                        Thread.sleep(200);
                    } while (elapsedMs(start) < 60_000);
                    for (var task : tasks) {
                        task.get(10, TimeUnit.SECONDS);
                    }
                }
                long drainMs = progress.stream().filter(point -> point.get("remaining") == 0)
                        .findFirst().orElseThrow().get("elapsed_ms");
                for (int i = 0; i < jobs; i++) {
                    var request = receiver.server.takeRequest(1, TimeUnit.SECONDS);
                    assertThat(request).isNotNull();
                    assertThat(verifies(request, request.getBody().readByteArray(), OTHER_KEY)).isTrue();
                    requests.merge(request.getHeader("Webhook-Id"), 1, Integer::sum);
                }
                assertThat(receiver.server.getRequestCount()).isEqualTo(jobs);
                assertThat(requests).hasSize(jobs);
                var times = jdbc.queryForList("""
                        SELECT round(extract(epoch FROM a.finished_at - d.created_at)*1000, 2) AS finish_ms,
                               round(extract(epoch FROM a.finished_at - a.started_at)*1000, 2) AS attempt_ms
                        FROM deliveries d JOIN delivery_attempts a ON a.delivery_id = d.id
                        WHERE d.state = 'succeeded' AND a.outcome = 'succeeded'
                        """);
                assertThat(times).hasSize(jobs);
                drains.add(Map.of("workers", concurrency, "drain_ms", drainMs, "progress", progress,
                        "deliveries", times, "requests", jobs, "duplicates", jobs - requests.size()));
            }
        }

        clear();
        register();
        ingest("{\"crash\":true}");
        try (var receiver = new TlsReceiver()) {
            receiver.server.enqueue(new MockResponse().setResponseCode(204));
            receiver.server.enqueue(new MockResponse().setResponseCode(204));
            jdbc.execute("ALTER TABLE deliveries ADD CONSTRAINT reject_success_for_benchmark CHECK (state <> 'succeeded')");
            try {
                assertThatThrownBy(() -> worker(receiver, 5000).poll())
                        .isInstanceOf(DataIntegrityViolationException.class);
            } finally {
                jdbc.execute("ALTER TABLE deliveries DROP CONSTRAINT reject_success_for_benchmark");
            }
            var first = receiver.server.takeRequest(1, TimeUnit.SECONDS);
            assertThat(first).isNotNull();
            var failedAt = jdbc.queryForObject("SELECT clock_timestamp()", java.time.OffsetDateTime.class);
            var replacement = worker(receiver, 5000);
            long start = System.nanoTime();
            while (receiver.server.getRequestCount() < 2 && elapsedMs(start) < 55_000) {
                replacement.poll();
                if (receiver.server.getRequestCount() < 2) {
                    Thread.sleep(500);
                }
            }
            var second = receiver.server.takeRequest(1, TimeUnit.SECONDS);
            assertThat(second).isNotNull();
            assertThat(second.getHeader("Webhook-Id")).isEqualTo(first.getHeader("Webhook-Id"));
            byte[] firstBody = first.getBody().readByteArray();
            assertThat(second.getBody().readByteArray()).containsExactly(firstBody);
            assertThat(verifies(first, firstBody, KEY)).isTrue();
            assertThat(verifies(second, firstBody, KEY)).isTrue();
            var attempts = jdbc.queryForList("""
                    SELECT outcome, round(extract(epoch FROM finished_at - ?)*1000, 2) AS since_failure_ms,
                           round(extract(epoch FROM finished_at - started_at)*1000, 2) AS duration_ms
                    FROM delivery_attempts ORDER BY attempt_no
                    """, failedAt);
            assertThat(attempts).extracting(row -> row.get("outcome")).containsExactly("unknown", "succeeded");
            assertThat(receiver.server.getRequestCount()).isEqualTo(2);
            json.writerWithDefaultPrettyPrinter().writeValue(new java.io.File("target/concurrency-recovery.json"),
                    Map.of("drains", drains, "recovery", attempts, "recovery_requests", 2, "recovery_duplicates", 1));
        }
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "deliveryBenchmark", matches = "true")
    void measureWorkerProcessKill(@org.junit.jupiter.api.io.TempDir java.nio.file.Path work) throws Exception {
        int jobs = 8;
        register();
        for (int i = 0; i < jobs; i++) {
            ingest("{\"order\":" + i + "}");
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM deliveries", Integer.class)).isEqualTo(jobs);
        try (var receiver = new TlsReceiver();
                var lock = java.sql.DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                        postgres.getPassword());
                var statement = lock.createStatement()) {
            for (int i = 0; i <= jobs; i++) {
                receiver.server.enqueue(new MockResponse().setResponseCode(204));
            }
            var certificate = work.resolve("receiver.pem");
            java.nio.file.Files.writeString(certificate, receiver.certificate.certificatePem());
            statement.execute("SELECT pg_advisory_lock(17492)");
            jdbc.execute("""
                    CREATE FUNCTION benchmark_pause_result() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        IF NEW.outcome = 'succeeded' THEN PERFORM pg_advisory_xact_lock(17492); END IF;
                        RETURN NEW;
                    END $$;
                    CREATE TRIGGER benchmark_pause_result BEFORE UPDATE ON delivery_attempts
                    FOR EACH ROW EXECUTE FUNCTION benchmark_pause_result()
                    """);
            Process original = null;
            Process replacement = null;
            try {
                original = startBenchmarkWorker(work, certificate, receiver.server.getPort(), "original");
                var first = receiver.server.takeRequest(25, TimeUnit.SECONDS);
                assertThat(first).as("original reached TLS receiver").isNotNull();
                Process running = original;
                awaitBenchmark(() -> running.isAlive() && Boolean.TRUE.equals(jdbc.queryForObject("""
                        SELECT EXISTS (SELECT FROM pg_stat_activity
                        WHERE application_name = 'benchmark-original' AND wait_event = 'advisory')
                        """, Boolean.class)), 5);
                assertThat(jdbc.queryForObject("SELECT outcome IS NULL FROM delivery_attempts", Boolean.class))
                        .isTrue();
                var killedAt = jdbc.queryForObject("SELECT clock_timestamp()", java.time.OffsetDateTime.class);
                original.destroyForcibly();
                assertThat(original.waitFor(5, TimeUnit.SECONDS)).isTrue();
                assertThat(original.exitValue()).isNotZero();
                statement.execute("SELECT pg_advisory_unlock(17492)");
                // The dead JDBC client cannot issue COMMIT. Wait for PostgreSQL to roll back its transaction.
                awaitBenchmark(() -> Boolean.TRUE.equals(jdbc.queryForObject("""
                        SELECT NOT EXISTS (SELECT FROM pg_stat_activity
                        WHERE application_name = 'benchmark-original' AND xact_start IS NOT NULL)
                        """, Boolean.class)), 5);
                jdbc.execute("DROP TRIGGER benchmark_pause_result ON delivery_attempts");
                assertThat(jdbc.queryForObject("SELECT outcome IS NULL FROM delivery_attempts", Boolean.class))
                        .isTrue();
                replacement = startBenchmarkWorker(work, certificate, receiver.server.getPort(), "replacement");
                awaitBenchmark(() -> jdbc.queryForObject(
                        "SELECT count(*) FROM deliveries WHERE state = 'succeeded'", Integer.class) == jobs, 60);
                var counts = new java.util.HashMap<String, Integer>();
                byte[] firstBody = first.getBody().readByteArray();
                assertThat(verifies(first, firstBody, KEY)).isTrue();
                String crashedId = first.getHeader("Webhook-Id");
                counts.put(crashedId, 1);
                for (int i = 0; i < jobs; i++) {
                    var request = receiver.server.takeRequest(1, TimeUnit.SECONDS);
                    assertThat(request).isNotNull();
                    byte[] body = request.getBody().readByteArray();
                    assertThat(verifies(request, body, KEY)).isTrue();
                    if (crashedId.equals(request.getHeader("Webhook-Id"))) {
                        assertThat(body).containsExactly(firstBody);
                    }
                    counts.merge(request.getHeader("Webhook-Id"), 1, Integer::sum);
                }
                assertThat(counts).hasSize(jobs).containsEntry(crashedId, 2);
                assertThat(receiver.server.getRequestCount()).isEqualTo(jobs + 1);
                var attempts = jdbc.queryForList("""
                        SELECT outcome, round(extract(epoch FROM finished_at - ?)*1000, 2) AS since_kill_ms
                        FROM delivery_attempts WHERE delivery_id = ? ORDER BY attempt_no
                        """, killedAt, UUID.fromString(crashedId));
                assertThat(attempts).extracting(row -> row.get("outcome")).containsExactly("unknown", "succeeded");
                var drain = jdbc.queryForObject("""
                        SELECT round(extract(epoch FROM max(finished_at) - ?)*1000, 2)
                        FROM delivery_attempts
                        """, java.math.BigDecimal.class, killedAt);
                int completed = jdbc.queryForObject(
                        "SELECT count(*) FROM deliveries WHERE state = 'succeeded'", Integer.class);
                json.writerWithDefaultPrettyPrinter().writeValue(new java.io.File("target/process-kill.json"),
                        Map.of("queued", jobs, "completed", completed, "lost", jobs - completed,
                                "requests", receiver.server.getRequestCount(), "duplicates", jobs + 1 - counts.size(),
                                "original_exit", original.exitValue(), "drain_ms", drain, "attempts", attempts));
            } finally {
                for (Process process : new Process[]{original, replacement}) {
                    if (process != null && process.isAlive()) {
                        process.destroyForcibly();
                        process.waitFor(5, TimeUnit.SECONDS);
                    }
                }
                statement.execute("SELECT pg_advisory_unlock_all()");
                jdbc.execute("DROP TRIGGER IF EXISTS benchmark_pause_result ON delivery_attempts");
                jdbc.execute("DROP FUNCTION benchmark_pause_result()");
            }
        }
    }

    private static void awaitBenchmark(java.util.function.BooleanSupplier ready, int seconds)
            throws InterruptedException {
        long start = System.nanoTime();
        while (!ready.getAsBoolean()) {
            assertThat(elapsedMs(start)).as("condition did not become true").isLessThan(seconds * 1000L);
            Thread.sleep(50);
        }
    }

    private Process startBenchmarkWorker(java.nio.file.Path work, java.nio.file.Path certificate,
            int port, String role) throws java.io.IOException {
        var process = new ProcessBuilder(java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("surefire.test.class.path"), ProcessBenchmarkWorker.class.getName(),
                certificate.toString(), Integer.toString(port));
        String url = postgres.getJdbcUrl();
        process.environment().put("GATEWAY_DB_URL",
                url + (url.contains("?") ? "&" : "?") + "ApplicationName=benchmark-" + role);
        process.environment().put("GATEWAY_DB_USER", postgres.getUsername());
        process.environment().put("GATEWAY_DB_PASSWORD", postgres.getPassword());
        process.environment().put("GATEWAY_OPERATOR_PASSWORD", UUID.randomUUID().toString());
        process.redirectErrorStream(true).redirectOutput(work.resolve(role + ".log").toFile());
        return process.start();
    }

    private static long elapsedMs(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    private String acceptedReplay(String delivery, String authorization) throws Exception {
        var result = mvc.perform(post("/v1/deliveries/{id}/replay", delivery)
                        .header(HttpHeaders.AUTHORIZATION, authorization)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isAccepted()).andReturn().getResponse();
        return json.readTree(result.getContentAsString()).get("id").asText();
    }

    private String createTenant(String name) throws Exception {
        var result = mvc.perform(post("/v1/operator/tenants").header(HttpHeaders.AUTHORIZATION, AUTH)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("name", name))))
                .andExpect(status().isCreated()).andReturn().getResponse();
        return json.readTree(result.getContentAsString()).get("id").asText();
    }

    private JsonNode issueKey(String tenant) throws Exception {
        var result = mvc.perform(post("/v1/operator/tenants/{id}/keys", tenant).header(HttpHeaders.AUTHORIZATION, AUTH)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isCreated()).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andReturn().getResponse();
        return json.readTree(result.getContentAsString());
    }

    private String provisionEndpoint(String tenant, String keyReference) throws Exception {
        var result = mvc.perform(post("/v1/operator/tenants/{id}/endpoints", tenant)
                        .header(HttpHeaders.AUTHORIZATION, AUTH).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("url", URL, "signingKeyRef", keyReference))))
                .andExpect(status().isCreated()).andReturn().getResponse();
        return json.readTree(result.getContentAsString()).get("id").asText();
    }

    private String tenantIngest(String authorization, String payload, String wrongTenant) throws Exception {
        var result = mvc.perform(post("/v1/events").header(HttpHeaders.AUTHORIZATION, authorization)
                        .header("X-Tenant-Id", wrongTenant).header("Idempotency-Key", "shared-order")
                        .contentType(MediaType.APPLICATION_JSON).content(payload))
                .andExpect(status().isAccepted()).andReturn().getResponse();
        return json.readTree(result.getContentAsString()).get("id").asText();
    }

    private static String tenantSigningRef(String tenant) {
        return "GATEWAY_SIGNING_KEY_" + tenant.replace("-", "").toUpperCase(Locale.ROOT) + "_WEBHOOK";
    }

    private static boolean verifies(RecordedRequest request, byte[] payload, byte[] key) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        String signedPrefix = request.getHeader("Webhook-Id") + "." + request.getHeader("Webhook-Timestamp") + ".";
        mac.update(signedPrefix.getBytes(StandardCharsets.US_ASCII));
        String expected = "v1," + Base64.getEncoder().encodeToString(mac.doFinal(payload));
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
                request.getHeader("Webhook-Signature").getBytes(StandardCharsets.US_ASCII));
    }

    private String register() throws Exception {
        return register(null);
    }

    private String register(String reference) throws Exception {
        var request = json.createObjectNode().put("url", URL);
        if (reference != null) {
            request.put("signingKeyRef", reference);
        }
        String response = mvc.perform(post("/v1/endpoints").header(HttpHeaders.AUTHORIZATION, AUTH)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(request)))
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
        var sender = new WebhookSender(URL, signingKeys,
                receiver.client.newBuilder().dispatcher(new Dispatcher()).build(), timeoutMillis);
        return new DeliveryWorker(claims, results, recovery, jdbc, sender);
    }

    private static final class TlsReceiver implements AutoCloseable {
        final MockWebServer server = new MockWebServer();
        final OkHttpClient client;

        final HeldCertificate certificate;

        TlsReceiver() throws Exception {
            certificate = new HeldCertificate.Builder().addSubjectAlternativeName("receiver.example")
                    .addSubjectAlternativeName("customer.example").build();
            var serverTls = new HandshakeCertificates.Builder().heldCertificate(certificate).build();
            var clientTls = new HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate()).build();
            var loopback = InetAddress.getByName("127.0.0.1");
            server.useHttps(serverTls.sslSocketFactory(), false);
            server.start(loopback, 0);
            // Route only the test's approved hostname to the in-process TLS receiver.
            client = WebhookSender.clientBuilder(host -> List.of(loopback))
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
