package gateway.event;

import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class IngestService {
    private final IngestRepository repository;

    IngestService(IngestRepository repository) {
        this.repository = repository;
    }

    @Transactional
    public UUID accept(UUID tenantId, byte[] payload) {
        UUID eventId = UUID.randomUUID();
        repository.insertEvent(eventId, tenantId, payload);

        List<UUID> endpointIds = repository.findEnabledEndpoints(tenantId);
        for (UUID endpointId : endpointIds) {
            repository.insertPendingDelivery(UUID.randomUUID(), tenantId, eventId, endpointId);
        }
        return eventId;
    }
}
