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
        return finish(claim, httpStatus, "succeeded", "succeeded", null);
    }

    /** Returns true if the failure was saved, false if the result was stale. */
    @Transactional
    public boolean markHttpFailure(ClaimedDelivery claim, int httpStatus) {
        if (httpStatus < 100 || httpStatus > 599 || (httpStatus >= 200 && httpStatus <= 299)) {
            throw new IllegalArgumentException(
                    "markHttpFailure requires a non-2xx HTTP status but got " + httpStatus);
        }
        return finish(claim, httpStatus, "dead", "failed", "http_non_2xx");
    }

    @Transactional
    public boolean markBlocked(ClaimedDelivery claim) {
        return finish(claim, null, "dead", "failed", "destination_blocked");
    }

    private boolean finish(ClaimedDelivery claim, Integer httpStatus, String state,
            String outcome, String errorCode) {
        List<Integer> attemptNos = jdbc.queryForList("""
                UPDATE deliveries
                SET state = ?,
                    last_error_code = ?,
                    lease_token = NULL,
                    lease_until = NULL,
                    updated_at = now()
                WHERE id = ?
                  AND lease_token = ?
                  AND state = 'delivering'
                  AND lease_until > now()
                RETURNING attempt_count
                """, Integer.class, state, errorCode, claim.deliveryId(), claim.leaseToken());

        if (attemptNos.isEmpty()) {
            return false; // stale: wrong token, expired lease, or not delivering
        }

        int attemptNo = attemptNos.get(0);

        int updated = jdbc.update("""
                UPDATE delivery_attempts
                SET finished_at = now(),
                    outcome = ?,
                    http_status = ?,
                    error_code = ?
                WHERE delivery_id = ? AND attempt_no = ?
                """, outcome, httpStatus, errorCode, claim.deliveryId(), attemptNo);

        if (updated != 1) {
            throw new IllegalStateException(
                    "Expected one attempt row for delivery " + claim.deliveryId()
                            + " attempt " + attemptNo + " but updated " + updated);
        }
        return true;
    }
}
