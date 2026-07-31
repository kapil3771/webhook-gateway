package gateway.delivery;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class DeliveryRecovery {
    private final JdbcTemplate jdbc;

    DeliveryRecovery(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public void recoverExpired() {
        var expired = jdbc.query("""
                SELECT id, attempt_count FROM deliveries
                WHERE state = 'delivering' AND lease_until <= statement_timestamp()
                ORDER BY lease_until, id
                LIMIT 16 FOR UPDATE SKIP LOCKED
                """, (row, index) -> new Expired(row.getObject("id", UUID.class), row.getInt("attempt_count")));
        for (Expired claim : expired) {
            int updated = jdbc.update("""
                    UPDATE delivery_attempts
                    SET finished_at = now(), outcome = 'unknown', error_code = 'lease_expired'
                    WHERE delivery_id = ? AND attempt_no = ? AND finished_at IS NULL
                    """, claim.id(), claim.attemptNo());
            if (updated != 1) {
                throw new IllegalStateException("Missing open attempt for expired delivery " + claim.id());
            }
            jdbc.update("""
                    UPDATE deliveries
                    SET state = CASE WHEN attempt_count < 2 THEN 'failed' ELSE 'dead' END,
                        next_attempt_at = CASE WHEN attempt_count < 2 THEN now() END,
                        lease_token = NULL, lease_until = NULL,
                        last_error_code = 'lease_expired', updated_at = now()
                    WHERE id = ?
                    """, claim.id());
        }
    }

    private record Expired(UUID id, int attemptNo) {}
}
