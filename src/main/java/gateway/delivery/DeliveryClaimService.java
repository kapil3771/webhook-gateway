package gateway.delivery;

import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DeliveryClaimService {
    private final JdbcTemplate jdbc;
    private final EndpointDeliveryControls controls;

    DeliveryClaimService(JdbcTemplate jdbc, EndpointDeliveryControls controls) {
        this.jdbc = jdbc;
        this.controls = controls;
    }

    @Transactional
    public Optional<ClaimedDelivery> claimNext() {
        var due = jdbc.query("""
                SELECT delivery.id, delivery.endpoint_id FROM deliveries delivery
                JOIN endpoints endpoint ON endpoint.id = delivery.endpoint_id
                    AND endpoint.tenant_id = delivery.tenant_id
                WHERE delivery.state IN ('pending', 'failed')
                  AND delivery.next_attempt_at <= now()
                  AND endpoint.active_lease_token IS NULL
                  AND (endpoint.next_send_at IS NULL OR endpoint.next_send_at <= now())
                  AND (endpoint.circuit_open_until IS NULL OR endpoint.circuit_open_until <= now())
                ORDER BY delivery.next_attempt_at, delivery.id
                LIMIT 1
                FOR UPDATE OF delivery SKIP LOCKED
                """, (row, index) -> new DueDelivery(row.getObject("id", UUID.class),
                        row.getObject("endpoint_id", UUID.class)));

        if (due.isEmpty()) {
            return Optional.empty();
        }

        DueDelivery delivery = due.getFirst();
        UUID leaseToken = UUID.randomUUID();
        if (!controls.reserve(delivery.id(), delivery.endpointId(), leaseToken)) {
            return Optional.empty();
        }

        Integer attemptNo = jdbc.queryForObject("""
                UPDATE deliveries
                SET state = 'delivering',
                    attempt_count = attempt_count + 1,
                    next_attempt_at = NULL,
                    lease_token = ?,
                    lease_until = clock_timestamp() + interval '30 seconds',
                    updated_at = now()
                WHERE id = ?
                RETURNING attempt_count
                """, Integer.class, leaseToken, delivery.id());

        jdbc.update("""
                INSERT INTO delivery_attempts (tenant_id, delivery_id, attempt_no)
                SELECT tenant_id, id, ? FROM deliveries
                WHERE id = ?
                """, attemptNo, delivery.id());

        return Optional.of(new ClaimedDelivery(delivery.id(), leaseToken));
    }

    private record DueDelivery(UUID id, UUID endpointId) {}
}
