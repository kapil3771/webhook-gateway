package gateway.event;

import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class IngestService {
    private final IngestRepository repository;

    IngestService(IngestRepository repository) {
        this.repository = repository;
    }

    public UUID accept(UUID tenantId, byte[] payload) {
        // Student exercise: implement atomic event storage and delivery enqueue.
        throw new ResponseStatusException(HttpStatus.NOT_IMPLEMENTED, "Ingest transaction is pending");
    }
}
