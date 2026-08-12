package gateway.delivery;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DeliveryResultService {
    private final JdbcTemplate jdbc;
    private final EndpointDeliveryControls controls;

    DeliveryResultService(JdbcTemplate jdbc, EndpointDeliveryControls controls) {
        this.jdbc = jdbc;
        this.controls = controls;
    }

    /** Returns true if the success was saved, false if the result was stale. */
    @Transactional
    public boolean markSucceeded(ClaimedDelivery claim, int httpStatus) {
        if (httpStatus < 200 || httpStatus > 299) {
            throw new IllegalArgumentException(
                    "markSucceeded requires a 2xx status but got " + httpStatus);
        }
        return finishActive(claim, httpStatus, "succeeded", null, false);
    }

    @Transactional
    public boolean markHttpFailure(ClaimedDelivery claim, int httpStatus) {
        if (httpStatus < 100 || httpStatus > 599 || (httpStatus >= 200 && httpStatus <= 299)) {
            throw new IllegalArgumentException(
                    "markHttpFailure requires a non-2xx HTTP status but got " + httpStatus);
        }
        return finishActive(claim, httpStatus, "failed", "http_non_2xx",
                DeliveryRetryPolicy.retriesHttpStatus(httpStatus));
    }

    @Transactional
    public boolean markBlocked(ClaimedDelivery claim) {
        return finishActive(claim, null, "failed", "destination_blocked", false);
    }

    @Transactional
    public boolean markSigningKeyUnavailable(ClaimedDelivery claim) {
        return finishActive(claim, null, "failed", "signing_key_unavailable", false);
    }

    @Transactional
    public boolean markTransportUnknown(ClaimedDelivery claim) {
        return finishActive(claim, null, "unknown", "transport_unknown", true);
    }

    private boolean finishActive(ClaimedDelivery claim, Integer httpStatus, String outcome,
            String errorCode, boolean retryable) {
        var attemptNos = jdbc.queryForList("""
                SELECT attempt_count FROM deliveries
                WHERE id = ? AND lease_token = ? AND state = 'delivering'
                FOR UPDATE
                """, Integer.class, claim.deliveryId(), claim.leaseToken());

        if (attemptNos.isEmpty() || !Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT lease_until > clock_timestamp() FROM deliveries WHERE id = ?
                """, Boolean.class, claim.deliveryId()))) {
            return false;
        }

        finishLocked(claim.deliveryId(), attemptNos.getFirst(), httpStatus, outcome, errorCode, retryable);
        return true;
    }

    // Both callers own the delivery row lock and the surrounding transaction.
    void finishLocked(UUID deliveryId, int attemptNo, Integer httpStatus, String outcome,
            String errorCode, boolean retryable) {
        Integer delay = retryable ? DeliveryRetryPolicy.delayMillis(attemptNo) : null;
        String state = delay != null ? "failed" : ("succeeded".equals(outcome) ? "succeeded" : "dead");

        int updated = jdbc.update("""
                UPDATE delivery_attempts
                SET finished_at = now(), outcome = ?, http_status = ?, error_code = ?
                WHERE delivery_id = ? AND attempt_no = ? AND finished_at IS NULL
                """, outcome, httpStatus, errorCode, deliveryId, attemptNo);
        if (updated != 1) {
            throw new IllegalStateException("Missing open attempt " + attemptNo + " for delivery " + deliveryId);
        }

        controls.finish(deliveryId, retryable, httpStatus != null && !retryable);
        jdbc.update("""
                UPDATE deliveries
                SET state = ?, last_error_code = ?,
                    next_attempt_at = statement_timestamp() + CAST(? AS integer) * interval '1 millisecond',
                    lease_token = NULL, lease_until = NULL, updated_at = now()
                WHERE id = ?
                """, state, errorCode, delay, deliveryId);
    }
}
