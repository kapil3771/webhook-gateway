package gateway.stream;

import java.util.UUID;

public record AcceptedEvent(UUID tenantId, UUID eventId, byte[] payload) {}
