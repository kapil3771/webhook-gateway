package gateway.delivery;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DeliveryClaimService {
    private final JdbcTemplate jdbc;

    DeliveryClaimService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
public Optional<ClaimedDelivery> claimNext() {
    List<UUID> due = jdbc.queryForList("""
            SELECT id FROM deliveries
            WHERE state IN ('pending', 'failed')
              AND next_attempt_at <= now()
            ORDER BY next_attempt_at, id
            LIMIT 1
            FOR UPDATE SKIP LOCKED
            """, UUID.class);

    if (due.isEmpty()) {
        return Optional.empty();
    }

    UUID deliveryId = due.get(0);
    UUID leaseToken = UUID.randomUUID();

    Integer attemptNo = jdbc.queryForObject("""
            UPDATE deliveries
            SET state = 'delivering',
                attempt_count = attempt_count + 1,
                next_attempt_at = NULL,
                lease_token = ?,
                lease_until = now() + interval '30 seconds',
                updated_at = now()
            WHERE id = ?
            RETURNING attempt_count
            """, Integer.class, leaseToken, deliveryId);

    jdbc.update("""
            INSERT INTO delivery_attempts (tenant_id, delivery_id, attempt_no)
            SELECT tenant_id, id, ?
            FROM deliveries
            WHERE id = ?
            """, attemptNo, deliveryId);

    return Optional.of(new ClaimedDelivery(deliveryId, leaseToken));
  }
}