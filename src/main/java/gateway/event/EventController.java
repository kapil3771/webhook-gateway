package gateway.event;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import gateway.security.TenantIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class EventController {
    static final int MAX_PAYLOAD_BYTES = 256 * 1024;

    private final IngestService ingest;
    private final ObjectReader json;

    EventController(IngestService ingest, ObjectMapper mapper) {
        this.ingest = ingest;
        this.json = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    @PostMapping(path = "/v1/events", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.ACCEPTED)
    AcceptedEvent accept(HttpServletRequest request) throws IOException {
        byte[] payload = request.getInputStream().readNBytes(MAX_PAYLOAD_BYTES + 1);
        if (payload.length > MAX_PAYLOAD_BYTES) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
        }

        try {
            var text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(payload));
            if (json.readTree(text.toString()).isMissingNode()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Expected a JSON value");
            }
        } catch (CharacterCodingException | com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Expected UTF-8 JSON", ex);
        }

        UUID tenantId = TenantIdentity.requireTenant(request.getUserPrincipal());
        var keys = Collections.list(request.getHeaders("Idempotency-Key"));
        if (keys.isEmpty()) {
            return new AcceptedEvent(ingest.accept(tenantId, payload));
        }
        String key = keys.getFirst();
        if (keys.size() != 1 || key.contains(",") || !key.matches("[!-~]{1,128}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid Idempotency-Key");
        }
        return new AcceptedEvent(ingest.accept(tenantId, payload, key));
    }

    record AcceptedEvent(UUID id) {}
}
