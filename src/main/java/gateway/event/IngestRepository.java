package gateway.event;

import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
class IngestRepository {
    private final JdbcTemplate jdbc;

    IngestRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    void insertEvent(UUID eventId, UUID tenantId, byte[] payload) {
        jdbc.update("INSERT INTO events (id, tenant_id, payload) VALUES (?, ?, ?)",
                eventId, tenantId, payload);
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
