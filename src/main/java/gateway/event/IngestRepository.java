package gateway.event;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
class IngestRepository {
    private final JdbcTemplate jdbc;

    IngestRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    boolean insertEvent(UUID eventId, UUID tenantId, byte[] payload, String key) {
        return jdbc.update("""
                INSERT INTO events (id, tenant_id, payload, idempotency_key)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (tenant_id, idempotency_key) WHERE idempotency_key IS NOT NULL
                DO NOTHING
                """, eventId, tenantId, payload, key) == 1;
    }

    Optional<UUID> findMatchingEvent(UUID tenantId, String key, byte[] payload) {
        return jdbc.queryForList("""
                SELECT id FROM events WHERE tenant_id = ? AND idempotency_key = ? AND payload = ?
                """, UUID.class, tenantId, key, payload).stream().findFirst();
    }

    List<UUID> findEnabledEndpoints(UUID tenantId) {
        return jdbc.queryForList("SELECT id FROM endpoints WHERE tenant_id = ? AND enabled",
                UUID.class, tenantId);
    }

    void insertPendingDelivery(UUID deliveryId, UUID tenantId, UUID eventId, UUID endpointId) {
        jdbc.update("""
                INSERT INTO deliveries (id, tenant_id, event_id, endpoint_id)
                VALUES (?, ?, ?, ?)
                """, deliveryId, tenantId, eventId, endpointId);
    }
}
