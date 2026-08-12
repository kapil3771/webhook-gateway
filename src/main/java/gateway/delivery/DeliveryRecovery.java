package gateway.delivery;

import java.util.Comparator;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class DeliveryRecovery {
    private final JdbcTemplate jdbc;

    private final DeliveryResultService results;

    DeliveryRecovery(JdbcTemplate jdbc, DeliveryResultService results) {
        this.jdbc = jdbc;
        this.results = results;
    }

    @Transactional
    public void recoverExpired() {
        var expired = jdbc.query("""
                SELECT id, endpoint_id, attempt_count FROM deliveries
                WHERE state = 'delivering' AND lease_until <= statement_timestamp()
                ORDER BY lease_until, id
                LIMIT 16 FOR UPDATE SKIP LOCKED
                """, (row, index) -> new Expired(row.getObject("id", UUID.class),
                        row.getObject("endpoint_id", UUID.class), row.getInt("attempt_count")));
        // Recovery batches take endpoint locks in the same order.
        expired.sort(Comparator.comparing(Expired::endpointId));
        for (Expired claim : expired) {
            results.finishLocked(claim.id(), claim.attemptNo(), null, "unknown", "lease_expired", true);
        }
    }

    private record Expired(UUID id, UUID endpointId, int attemptNo) {}
}
