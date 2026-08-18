package gateway.delivery;

import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class DeliveryReplayService {
    private final JdbcTemplate jdbc;

    DeliveryReplayService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public UUID enqueue(UUID tenantId, UUID sourceId) {
        String state = jdbc.queryForList("""
                SELECT state FROM deliveries WHERE tenant_id = ? AND id = ?
                """, String.class, tenantId, sourceId).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (!"succeeded".equals(state) && !"dead".equals(state)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Only a terminal delivery can be replayed");
        }

        UUID replayId = UUID.randomUUID();
        // Hold the endpoint lock until enqueue commits so disabling an endpoint serializes with replay.
        int inserted = jdbc.update("""
                INSERT INTO deliveries (id, tenant_id, event_id, endpoint_id, replay_of_delivery_id)
                SELECT ?, source.tenant_id, source.event_id, source.endpoint_id, source.id
                FROM deliveries source
                JOIN endpoints endpoint ON endpoint.tenant_id = source.tenant_id
                    AND endpoint.id = source.endpoint_id
                WHERE source.tenant_id = ? AND source.id = ? AND endpoint.enabled
                FOR SHARE OF endpoint
                """, replayId, tenantId, sourceId);
        if (inserted == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The delivery endpoint is disabled");
        }
        return replayId;
    }
}
