package gateway.event;

import gateway.stream.AcceptedEvent;
import java.util.List;
import java.util.UUID;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class IngestService {
    private final IngestRepository repository;
    private final ApplicationEventPublisher events;

    IngestService(IngestRepository repository, ApplicationEventPublisher events) {
        this.repository = repository;
        this.events = events;
    }

    @Transactional
    public UUID accept(UUID tenantId, byte[] payload) {
        return accept(tenantId, payload, null);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public UUID accept(UUID tenantId, byte[] payload, String key) {
        UUID eventId = UUID.randomUUID();
        if (!repository.insertEvent(eventId, tenantId, payload, key)) {
            // After a competing insert commits, a fresh statement can see its row.
            return repository.findMatchingEvent(tenantId, key, payload).orElseThrow(
                    () -> new ResponseStatusException(HttpStatus.CONFLICT,
                            "Idempotency-Key already used with a different payload"));
        }

        List<UUID> endpointIds = repository.findEnabledEndpoints(tenantId);
        for (UUID endpointId : endpointIds) {
            repository.insertPendingDelivery(UUID.randomUUID(), tenantId, eventId, endpointId);
        }
        events.publishEvent(new AcceptedEvent(tenantId, eventId, payload));
        return eventId;
    }
}
