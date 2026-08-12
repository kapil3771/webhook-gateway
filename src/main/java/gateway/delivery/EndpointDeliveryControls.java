package gateway.delivery;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
class EndpointDeliveryControls {
    private final JdbcTemplate jdbc;

    EndpointDeliveryControls(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // The caller already owns the delivery row lock. Skip a contended endpoint lock.
    boolean reserve(UUID deliveryId, UUID endpointId, UUID token) {
        var endpoint = jdbc.queryForList("""
                SELECT id FROM endpoints WHERE id = ? FOR UPDATE SKIP LOCKED
                """, UUID.class, endpointId);
        if (endpoint.isEmpty()) {
            defer(deliveryId, endpointId);
            return false;
        }

        int reserved = jdbc.update("""
                UPDATE endpoints
                SET active_lease_token = ?
                WHERE id = ? AND active_lease_token IS NULL
                  AND (next_send_at IS NULL OR next_send_at <= clock_timestamp())
                  AND (circuit_open_until IS NULL OR circuit_open_until <= clock_timestamp())
                """, token, endpointId);
        if (reserved == 0) {
            defer(deliveryId, endpointId);
        }
        return reserved == 1;
    }

    private void defer(UUID deliveryId, UUID endpointId) {
        jdbc.update("""
                UPDATE deliveries
                SET next_attempt_at = GREATEST(clock_timestamp() + interval '500 milliseconds',
                        endpoint.next_send_at,
                        CASE WHEN endpoint.active_lease_token IS NULL THEN endpoint.circuit_open_until END)
                FROM endpoints endpoint
                WHERE deliveries.id = ? AND endpoint.id = ?
                """, deliveryId, endpointId);
    }

    // The delivery still holds its lease token. A result from an older claim cannot release a new reservation.
    void finish(UUID deliveryId, boolean transientFailure, boolean receivedHttpResponse) {
        jdbc.update("""
                UPDATE endpoints endpoint
                SET next_send_at = clock_timestamp() + interval '1 second',
                    active_lease_token = NULL,
                    failure_streak = CASE
                        WHEN ? THEN LEAST(endpoint.failure_streak + 1, 3)
                        WHEN ? THEN 0
                        ELSE endpoint.failure_streak
                    END,
                    circuit_open_until = CASE
                        WHEN ? AND endpoint.failure_streak >= 2 THEN clock_timestamp() + interval '30 seconds'
                        WHEN ? THEN NULL
                        WHEN endpoint.circuit_open_until IS NOT NULL THEN clock_timestamp() + interval '30 seconds'
                        ELSE NULL
                    END
                FROM deliveries delivery
                WHERE delivery.id = ? AND endpoint.id = delivery.endpoint_id
                  AND endpoint.tenant_id = delivery.tenant_id
                  AND endpoint.active_lease_token = delivery.lease_token
                """, transientFailure, receivedHttpResponse, transientFailure, receivedHttpResponse, deliveryId);
    }
}
