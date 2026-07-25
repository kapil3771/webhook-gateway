package gateway.delivery;

import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DeliveryResultService {
    private final JdbcTemplate jdbc;

    DeliveryResultService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Returns true if the success was saved, false if the result was stale. */
    @Transactional
    public boolean markSucceeded(ClaimedDelivery claim, int httpStatus) {
        if (httpStatus < 200 || httpStatus > 299) {
            throw new IllegalArgumentException(
                    "markSucceeded requires a 2xx status but got " + httpStatus);
        }
        List<Integer> attemptNos = jdbc.queryForList("""
                UPDATE deliveries
                SET state = 'succeeded',
                    lease_token = NULL,
                    lease_until = NULL,
                    updated_at = now()
                WHERE id = ?
                  AND lease_token = ?
                  AND state = 'delivering'
                  AND lease_until > now()
                RETURNING attempt_count
                """, Integer.class, claim.deliveryId(), claim.leaseToken());

        if (attemptNos.isEmpty()) {
            return false; // stale: wrong token, expired lease, or not delivering
        }

        int attemptNo = attemptNos.get(0);

        int updated = jdbc.update("""
                UPDATE delivery_attempts
                SET finished_at = now(),
                    outcome = 'succeeded',
                    http_status = ?
                WHERE delivery_id = ? AND attempt_no = ?
                """, httpStatus, claim.deliveryId(), attemptNo);

        if (updated != 1) {
            throw new IllegalStateException(
                    "Expected one attempt row for delivery " + claim.deliveryId()
                            + " attempt " + attemptNo + " but updated " + updated);
        }
        return true;
    }
}