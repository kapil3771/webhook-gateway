package gateway.delivery;

import java.util.UUID;

public record ClaimedDelivery(UUID deliveryId, UUID leaseToken) {}