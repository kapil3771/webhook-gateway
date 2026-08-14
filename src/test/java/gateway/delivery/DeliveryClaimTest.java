package gateway.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.net.SocketTimeoutException;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SpringBootTest(properties = {
    "spring.security.user.password=unused-test-only",
    "spring.datasource.hikari.connection-init-sql=SET lock_timeout TO '2s'"
})
class DeliveryClaimTest {
    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17");
    private static final UUID TENANT = UUID.fromString("00000000-0000-0000-0000-000000000001");

    @Autowired
    DeliveryClaimService claims;

    @Autowired
    DeliveryResultService results;

    @Autowired
    DeliveryRecovery recovery;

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
    void skipsLockedOldestJobAndRecordsTheClaim() throws Exception {
        UUID oldest = pendingDelivery(60);
        UUID next = pendingDelivery(30);

        try (var connection = jdbc.getDataSource().getConnection()) {
            connection.setAutoCommit(false);
            try (var lock = connection.prepareStatement("SELECT id FROM deliveries WHERE id = ? FOR UPDATE")) {
                lock.setObject(1, oldest);
                lock.executeQuery().close();

                var claimed = claims.claimNext().orElseThrow();
                assertThat(claimed.deliveryId()).isEqualTo(next);
                assertThat(jdbc.queryForObject("""
                        SELECT lease_token FROM deliveries WHERE id = ? AND state = 'delivering'
                            AND attempt_count = 1 AND next_attempt_at IS NULL AND lease_until > now()
                        """, UUID.class, next)).isEqualTo(claimed.leaseToken());
                assertThat(jdbc.queryForList("SELECT attempt_no FROM delivery_attempts WHERE delivery_id = ?",
                        Integer.class, next)).containsExactly(1);
            } finally {
                connection.rollback();
            }
        }
        assertThat(claims.claimNext().orElseThrow().deliveryId()).isEqualTo(oldest);
        assertThat(claims.claimNext()).isEmpty();
    }

    @Test
    void rollsBackClaimWhenAttemptInsertFails() {
        UUID delivery = pendingDelivery(30);
        jdbc.execute("""
                ALTER TABLE delivery_attempts ADD CONSTRAINT reject_attempt_for_test CHECK (false)
                """);
        try {
            assertThatThrownBy(claims::claimNext).isInstanceOf(DataIntegrityViolationException.class);
        } finally {
            jdbc.execute("ALTER TABLE delivery_attempts DROP CONSTRAINT reject_attempt_for_test");
        }

        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM deliveries WHERE id = ? AND state = 'pending'
                    AND attempt_count = 0 AND lease_token IS NULL AND lease_until IS NULL
                    AND next_attempt_at IS NOT NULL
                """, Long.class, delivery)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM delivery_attempts", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT active_lease_token IS NULL FROM endpoints", Boolean.class)).isTrue();
    }

    @Test
    void recordsSuccessOnlyForTheCurrentLease() {
        UUID id = pendingDelivery(30);
        ClaimedDelivery claim = claims.claimNext().orElseThrow();

        assertThat(results.markSucceeded(new ClaimedDelivery(id, UUID.randomUUID()), 204)).isFalse();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM delivery_attempts
                WHERE delivery_id = ? AND finished_at IS NULL AND outcome IS NULL
                """, Long.class, id)).isEqualTo(1L);

        assertThat(results.markSucceeded(claim, 204)).isTrue();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM deliveries
                WHERE id = ? AND state = 'succeeded' AND lease_token IS NULL AND lease_until IS NULL
                """, Long.class, id)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM delivery_attempts
                WHERE delivery_id = ? AND attempt_no = 1
                    AND finished_at IS NOT NULL AND outcome = 'succeeded' AND http_status = 204
                """, Long.class, id)).isEqualTo(1L);
        assertThat(results.markSucceeded(claim, 200)).isFalse();
    }

    @Test
    void rejectsNonSuccessStatusWithoutClosingTheClaim() {
        UUID id = pendingDelivery(30);
        ClaimedDelivery claim = claims.claimNext().orElseThrow();

        for (int status : new int[]{199, 300, 500}) {
            assertThatThrownBy(() -> results.markSucceeded(claim, status))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        assertThat(jdbc.queryForObject("""
                SELECT lease_token FROM deliveries WHERE id = ? AND state = 'delivering'
                """, UUID.class, id)).isEqualTo(claim.leaseToken());
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM delivery_attempts
                WHERE delivery_id = ? AND finished_at IS NULL AND http_status IS NULL
                """, Long.class, id)).isEqualTo(1L);
    }

    @Test
    void rejectsAnExpiredLease() {
        UUID id = pendingDelivery(30);
        ClaimedDelivery claim = claims.claimNext().orElseThrow();
        jdbc.update("UPDATE deliveries SET lease_until = now() - interval '1 second' WHERE id = ?", id);

        assertThat(results.markSucceeded(claim, 204)).isFalse();
        assertThat(jdbc.queryForObject("SELECT state FROM deliveries WHERE id = ?", String.class, id))
                .isEqualTo("delivering");
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM delivery_attempts WHERE delivery_id = ? AND finished_at IS NULL
                """, Long.class, id)).isEqualTo(1L);
    }

    @Test
    void rollsBackResultsWhenAttemptUpdateFails() {
        UUID id = pendingDelivery(30);
        ClaimedDelivery claim = claims.claimNext().orElseThrow();
        jdbc.execute("""
                ALTER TABLE delivery_attempts
                ADD CONSTRAINT reject_finish_for_test CHECK (finished_at IS NULL)
                """);
        try {
            assertThatThrownBy(() -> results.markSucceeded(claim, 204))
                    .isInstanceOf(DataIntegrityViolationException.class);
            assertThatThrownBy(() -> results.markHttpFailure(claim, 503))
                    .isInstanceOf(DataIntegrityViolationException.class);
        } finally {
            jdbc.execute("ALTER TABLE delivery_attempts DROP CONSTRAINT reject_finish_for_test");
        }

        assertThat(jdbc.queryForObject("""
                SELECT lease_token FROM deliveries WHERE id = ? AND state = 'delivering'
                """, UUID.class, id)).isEqualTo(claim.leaseToken());
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM delivery_attempts WHERE delivery_id = ? AND finished_at IS NULL
                """, Long.class, id)).isEqualTo(1L);
    }

    @Test
    void recordsPermanentHttpFailureOnlyForTheCurrentLease() {
        UUID id = pendingDelivery(30);
        ClaimedDelivery claim = claims.claimNext().orElseThrow();

        assertThat(results.markHttpFailure(new ClaimedDelivery(id, UUID.randomUUID()), 404))
                .isFalse();
        assertThat(results.markHttpFailure(claim, 404)).isTrue();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM deliveries
                WHERE id = ? AND state = 'dead' AND last_error_code = 'http_non_2xx'
                    AND lease_token IS NULL AND lease_until IS NULL
                """, Long.class, id)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM delivery_attempts
                WHERE delivery_id = ? AND attempt_no = 1 AND finished_at IS NOT NULL
                    AND outcome = 'failed' AND http_status = 404 AND error_code = 'http_non_2xx'
                """, Long.class, id)).isEqualTo(1L);
    }

    @Test
    void rejectsInvalidFailureStatusesWithoutEndingTheDelivery() {
        UUID id = pendingDelivery(30);
        ClaimedDelivery claim = claims.claimNext().orElseThrow();

        for (int status : new int[]{99, 200, 299, 600}) {
            assertThatThrownBy(() -> results.markHttpFailure(claim, status))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        assertThat(jdbc.queryForObject("""
                SELECT lease_token FROM deliveries WHERE id = ? AND state = 'delivering'
                """, UUID.class, id)).isEqualTo(claim.leaseToken());
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM delivery_attempts WHERE delivery_id = ? AND finished_at IS NULL
                """, Long.class, id)).isEqualTo(1L);
    }

    @Test
    void workerSendsTheSavedBytesAndRecordsTheResponse() throws Exception {
        UUID id = pendingDelivery(30);
        WebhookSender sender = mock(WebhookSender.class);
        when(sender.send(id, "https://example.com/hook", "TEST_KEY_REF", false, new byte[]{'1'})).thenReturn(204);

        new DeliveryWorker(claims, results, recovery, jdbc, sender).poll();

        assertThat(jdbc.queryForObject("SELECT state FROM deliveries WHERE id = ?", String.class, id))
                .isEqualTo("succeeded");
    }

    @Test
    void workerSchedulesATimedOutAttemptAsUnknown() throws Exception {
        UUID id = pendingDelivery(30);
        WebhookSender sender = mock(WebhookSender.class);
        when(sender.send(eq(id), any(), any(), eq(false), any())).thenThrow(new SocketTimeoutException());

        new DeliveryWorker(claims, results, recovery, jdbc, sender).poll();

        assertThat(jdbc.queryForObject("SELECT state FROM deliveries WHERE id = ?", String.class, id))
                .isEqualTo("failed");
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM delivery_attempts WHERE delivery_id = ? AND finished_at IS NOT NULL
                    AND outcome = 'unknown' AND error_code = 'transport_unknown' AND http_status IS NULL
                """, Long.class, id)).isEqualTo(1L);
    }

    @Test
    void workerClosesADisabledDestinationWithoutSending() {
        UUID id = pendingDelivery(30);
        jdbc.update("UPDATE endpoints SET enabled = false");
        WebhookSender sender = mock(WebhookSender.class);

        new DeliveryWorker(claims, results, recovery, jdbc, sender).poll();

        verify(sender).busy();
        verifyNoMoreInteractions(sender);
        assertThat(jdbc.queryForObject("SELECT last_error_code FROM deliveries WHERE id = ?",
                String.class, id)).isEqualTo("destination_blocked");
    }

    @Test
    void expiredAndHttpAttemptsShareTheSameRetryBudget() {
        UUID id = pendingDelivery(30);
        ClaimedDelivery first = claims.claimNext().orElseThrow();
        recovery.recoverExpired();
        assertThat(claims.claimNext()).isEmpty();

        expire(id);
        recovery.recoverExpired();
        assertThat(claims.claimNext()).isEmpty();
        assertThat(jdbc.queryForObject("""
                SELECT outcome FROM delivery_attempts WHERE delivery_id = ? AND attempt_no = 1
                """, String.class, id)).isEqualTo("unknown");

        for (int attempt = 2; attempt <= 6; attempt++) {
            jdbc.update("UPDATE deliveries SET next_attempt_at = now() WHERE id = ?", id);
            makeEndpointDue(id);
            ClaimedDelivery claim = claims.claimNext().orElseThrow();
            assertThat(claim.deliveryId()).isEqualTo(id);
            assertThat(claim.leaseToken()).isNotEqualTo(first.leaseToken());
            assertThat(results.markSucceeded(first, 204)).isFalse();
            assertThat(results.markHttpFailure(claim, 503)).isTrue();
            assertThat(claims.claimNext()).isEmpty();
        }

        assertThat(jdbc.queryForObject("SELECT state FROM deliveries WHERE id = ?", String.class, id))
                .isEqualTo("dead");
        assertThat(jdbc.queryForList("""
                SELECT attempt_no FROM delivery_attempts
                WHERE delivery_id = ? AND finished_at IS NOT NULL ORDER BY attempt_no
                """, Integer.class, id)).containsExactly(1, 2, 3, 4, 5, 6);
    }

    @Test
    void retryableHttpFailureStoresAFutureDueTimeAndClearsTheLease() {
        UUID id = pendingDelivery(30);
        ClaimedDelivery claim = claims.claimNext().orElseThrow();

        assertThat(results.markHttpFailure(claim, 429)).isTrue();

        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM deliveries
                WHERE id = ? AND state = 'failed' AND lease_token IS NULL AND lease_until IS NULL
                  AND next_attempt_at > now()
                  AND next_attempt_at - updated_at BETWEEN interval '4 seconds' AND interval '7 seconds'
                """, Long.class, id)).isEqualTo(1L);
        assertThat(claims.claimNext()).isEmpty();
    }

    @Test
    void recoveryRollsBackTheAttemptIfMovingTheDeliveryFails() {
        UUID id = pendingDelivery(30);
        ClaimedDelivery claim = claims.claimNext().orElseThrow();
        expire(id);
        jdbc.execute("ALTER TABLE deliveries ADD CONSTRAINT reject_recovery_for_test CHECK (state <> 'failed')");
        try {
            assertThatThrownBy(recovery::recoverExpired).isInstanceOf(DataIntegrityViolationException.class);
        } finally {
            jdbc.execute("ALTER TABLE deliveries DROP CONSTRAINT reject_recovery_for_test");
        }
        assertThat(jdbc.queryForObject("""
                SELECT lease_token FROM deliveries WHERE id = ? AND state = 'delivering'
                """, UUID.class, id)).isEqualTo(claim.leaseToken());
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM delivery_attempts WHERE delivery_id = ? AND finished_at IS NULL
                """, Long.class, id)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT active_lease_token FROM endpoints", UUID.class))
                .isEqualTo(claim.leaseToken());
    }

    @Test
    void workersShareOneEndpointSlotAndOtherEndpointsCanStillSend() throws Exception {
        UUID first = pendingDelivery(60);
        UUID second = anotherDelivery(first, 50);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var workerA = pool.submit(() -> {
                start.await();
                return claims.claimNext();
            });
            var workerB = pool.submit(() -> {
                start.await();
                return claims.claimNext();
            });
            start.countDown();
            var a = workerA.get(5, TimeUnit.SECONDS);
            var b = workerB.get(5, TimeUnit.SECONDS);
            assertThat(a.isPresent()).isNotEqualTo(b.isPresent());
            ClaimedDelivery active = a.orElseGet(b::orElseThrow);
            UUID waiting = first.equals(active.deliveryId()) ? second : first;
            assertThat(jdbc.queryForObject("SELECT attempt_count FROM deliveries WHERE id = ?", Integer.class, waiting))
                    .isZero();

            UUID other = pendingDelivery(30);
            assertThat(claims.claimNext().orElseThrow().deliveryId()).isEqualTo(other);
            results.markSucceeded(active, 204);
            assertThat(claims.claimNext()).isEmpty();
            makeEndpointDue(active.deliveryId());
            jdbc.update("UPDATE deliveries SET next_attempt_at = now() WHERE id = ?", waiting);
            assertThat(claims.claimNext().orElseThrow().deliveryId()).isEqualTo(waiting);
        }
    }

    @Test
    void thirdTransientFailureOpensCircuitAndOnlyOneTrialCanRun() {
        UUID id = pendingDelivery(60);
        for (int index = 0; index < 3; index++) {
            assertThat(results.markHttpFailure(claims.claimNext().orElseThrow(), 503)).isTrue();
            jdbc.update("UPDATE deliveries SET next_attempt_at = now() WHERE id = ?", id);
            jdbc.update("UPDATE endpoints SET next_send_at = now()");
        }

        UUID waiting = anotherDelivery(id, 0);
        assertThat(claims.claimNext()).isEmpty();
        assertThat(jdbc.queryForObject("""
                SELECT circuit_open_until > now() AND failure_streak = 3 FROM endpoints
                """, Boolean.class)).isTrue();
        makeEndpointDue(id);

        ClaimedDelivery trial = claims.claimNext().orElseThrow();
        UUID other = trial.deliveryId().equals(id) ? waiting : id;
        assertThat(claims.claimNext()).isEmpty();
        assertThat(results.markTransportUnknown(trial)).isTrue();
        assertThat(claims.claimNext()).isEmpty();
        assertThat(jdbc.queryForObject("SELECT circuit_open_until > now() FROM endpoints", Boolean.class)).isTrue();

        makeEndpointDue(id);
        jdbc.update("UPDATE deliveries SET next_attempt_at = now() WHERE id = ?", other);
        assertThat(results.markSucceeded(claims.claimNext().orElseThrow(), 204)).isTrue();
        assertThat(jdbc.queryForObject("""
                SELECT circuit_open_until IS NULL AND failure_streak = 0 AND active_lease_token IS NULL FROM endpoints
                """, Boolean.class)).isTrue();
    }

    @Test
    void recoveryReleasesAbandonedTrialAndRestartsCooldown() {
        UUID id = pendingDelivery(30);
        jdbc.execute("""
                UPDATE endpoints SET failure_streak = 3, circuit_open_until = now() - interval '1 second'
                """);
        ClaimedDelivery expired = claims.claimNext().orElseThrow();
        expire(id);
        recovery.recoverExpired();

        assertThat(jdbc.queryForObject("""
                SELECT active_lease_token IS NULL AND circuit_open_until > now() FROM endpoints
                """, Boolean.class)).isTrue();
        assertThat(results.markSucceeded(expired, 204)).isFalse();
        assertThat(claims.claimNext()).isEmpty();
        makeEndpointDue(id);
        jdbc.update("UPDATE deliveries SET next_attempt_at = now() WHERE id = ?", id);
        assertThat(claims.claimNext().orElseThrow().leaseToken()).isNotEqualTo(expired.leaseToken());
    }

    private void makeEndpointDue(UUID deliveryId) {
        jdbc.update("""
                UPDATE endpoints SET next_send_at = now(),
                    circuit_open_until = CASE WHEN circuit_open_until IS NOT NULL THEN now() END
                WHERE id = (SELECT endpoint_id FROM deliveries WHERE id = ?)
                """, deliveryId);
    }

    private UUID anotherDelivery(UUID existing, int secondsOverdue) {
        UUID event = UUID.randomUUID();
        UUID delivery = UUID.randomUUID();
        jdbc.update("INSERT INTO events (id, tenant_id, payload) VALUES (?, ?, ?)", event, TENANT, new byte[]{'1'});
        jdbc.update("""
                INSERT INTO deliveries (id, tenant_id, event_id, endpoint_id, next_attempt_at)
                SELECT ?, tenant_id, ?, endpoint_id, now() - ? * interval '1 second'
                FROM deliveries WHERE id = ?
                """, delivery, event, secondsOverdue, existing);
        return delivery;
    }

    private void expire(UUID id) {
        jdbc.update("UPDATE deliveries SET lease_until = now() - interval '1 second' WHERE id = ?", id);
    }

    private UUID pendingDelivery(int secondsOverdue) {
        UUID event = UUID.randomUUID();
        UUID endpoint = UUID.randomUUID();
        UUID delivery = UUID.randomUUID();
        jdbc.update("INSERT INTO events (id, tenant_id, payload) VALUES (?, ?, ?)",
                event, TENANT, new byte[]{'1'});
        jdbc.update("""
                INSERT INTO endpoints (id, tenant_id, url, signing_key_ref)
                VALUES (?, ?, 'https://example.com/hook', 'TEST_KEY_REF')
                """, endpoint, TENANT);
        jdbc.update("""
                INSERT INTO deliveries (id, tenant_id, event_id, endpoint_id, next_attempt_at)
                VALUES (?, ?, ?, ?, now() - ? * interval '1 second')
                """, delivery, TENANT, event, endpoint, secondsOverdue);
        return delivery;
    }
}
