package gateway.event;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import gateway.security.TenantIdentity;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SpringBootTest(properties = "spring.security.user.password=unused-test-only")
class IngestTransactionTest {
    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17");

    private static final UUID TENANT = TenantIdentity.LOCAL_TENANT_ID;
    private static final byte[] BODY = " { \"type\" : \"example\" } ".getBytes(StandardCharsets.UTF_8);

    @Autowired
    IngestService ingest;

    @Autowired
    JdbcTemplate jdbc;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", postgres::getJdbcUrl);
        properties.add("spring.datasource.username", postgres::getUsername);
        properties.add("spring.datasource.password", postgres::getPassword);
    }

    @BeforeEach
    void resetRows() {
        jdbc.execute("TRUNCATE delivery_attempts, deliveries, events, endpoints");
    }

    @Test
    void commitsExactBytesAndOnePendingJobPerEnabledTenantEndpoint() {
        UUID first = endpoint(TENANT, true);
        UUID second = endpoint(TENANT, true);
        endpoint(TENANT, false);
        UUID otherTenant = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, 'Other')", otherTenant);
        endpoint(otherTenant, true);

        UUID eventId = ingest.accept(TENANT, BODY);

        assertThat(jdbc.queryForObject("SELECT payload FROM events WHERE id = ?",
                byte[].class, eventId)).containsExactly(BODY);
        assertThat(jdbc.queryForList("""
                SELECT endpoint_id FROM deliveries
                WHERE event_id = ? AND state = 'pending' AND attempt_count = 0
                    AND next_attempt_at IS NOT NULL
                """, UUID.class, eventId)).containsExactlyInAnyOrder(first, second);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM deliveries", Long.class)).isEqualTo(2L);
    }

    @Test
    void commitsEventWithoutEndpoints() {
        UUID eventId = ingest.accept(TENANT, BODY);

        assertThat(jdbc.queryForObject("SELECT id FROM events", UUID.class)).isEqualTo(eventId);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM deliveries", Long.class)).isZero();
    }

    @Test
    void rollsBackEventAndFirstJobWhenSecondJobInsertFails() {
        endpoint(TENANT, true);
        endpoint(TENANT, true);
        jdbc.execute("""
                CREATE FUNCTION reject_second_job() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF EXISTS (SELECT 1 FROM deliveries WHERE event_id = NEW.event_id) THEN
                        RAISE EXCEPTION 'forced second job failure' USING ERRCODE = '23514';
                    END IF;
                    RETURN NEW;
                END;
                $$
                """);
        try {
            jdbc.execute("""
                    CREATE TRIGGER reject_second_job BEFORE INSERT ON deliveries
                    FOR EACH ROW EXECUTE FUNCTION reject_second_job()
                    """);

            assertThatThrownBy(() -> ingest.accept(TENANT, BODY, "rollback-key"))
                    .isInstanceOf(DataIntegrityViolationException.class)
                    .rootCause()
                    .hasMessageContaining("forced second job failure");
        } finally {
            jdbc.execute("DROP FUNCTION reject_second_job() CASCADE");
        }

        assertThat(jdbc.queryForObject("SELECT count(*) FROM events", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM deliveries", Long.class)).isZero();
    }

    @Test
    void concurrentReplaysCreateOneEventAndOneJob() throws Exception {
        endpoint(TENANT, true);
        var start = new CyclicBarrier(2);
        try (var threads = Executors.newFixedThreadPool(2)) {
            Callable<UUID> request = () -> {
                start.await(5, TimeUnit.SECONDS);
                return ingest.accept(TENANT, BODY, "concurrent-key");
            };
            var first = threads.submit(request);
            var second = threads.submit(request);
            assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(second.get(10, TimeUnit.SECONDS));
        }

        assertThat(jdbc.queryForObject("SELECT count(*) FROM events", Long.class)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM deliveries", Long.class)).isEqualTo(1L);
    }

    @Test
    void conflictsOnDifferentBytesAndScopesKeysByTenant() {
        UUID otherTenant = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, 'Other')", otherTenant);
        UUID first = ingest.accept(TENANT, BODY, "shared-key");
        byte[] changed = "{ \"type\" : \"example\" }".getBytes(StandardCharsets.UTF_8);

        assertThatThrownBy(() -> ingest.accept(TENANT, changed, "shared-key"))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        ex -> assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        assertThat(ingest.accept(TENANT, BODY, "shared-key")).isEqualTo(first);
        assertThat(ingest.accept(otherTenant, changed, "shared-key")).isNotEqualTo(first);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM events", Long.class)).isEqualTo(2L);
    }

    private UUID endpoint(UUID tenantId, boolean enabled) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO endpoints (id, tenant_id, url, enabled, signing_key_ref)
                VALUES (?, ?, 'https://example.com/hook', ?, 'TEST_KEY_REF')
                """, id, tenantId, enabled);
        return id;
    }
}
