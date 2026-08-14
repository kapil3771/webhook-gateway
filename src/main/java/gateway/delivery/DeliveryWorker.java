package gateway.delivery;

import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;

class DeliveryWorker {
    private static final Logger log = LoggerFactory.getLogger(DeliveryWorker.class);

    private final DeliveryClaimService claims;
    private final DeliveryResultService results;
    private final DeliveryRecovery recovery;
    private final JdbcTemplate jdbc;
    private final WebhookSender sender;

    DeliveryWorker(DeliveryClaimService claims, DeliveryResultService results,
            DeliveryRecovery recovery, JdbcTemplate jdbc, WebhookSender sender) {
        this.claims = claims;
        this.results = results;
        this.recovery = recovery;
        this.jdbc = jdbc;
        this.sender = sender;
    }

    @Scheduled(fixedDelay = 500)
    public void poll() {
        recovery.recoverExpired();
        // A DNS lookup can still be unwinding after a canceled call.
        if (!sender.busy()) {
            claims.claimNext().ifPresent(this::deliver);
        }
    }

    private void deliver(ClaimedDelivery claim) {
        var destinations = jdbc.query("""
                SELECT endpoints.url, endpoints.enabled, endpoints.signing_key_ref,
                       endpoints.customer_managed, events.payload
                FROM deliveries
                JOIN endpoints ON endpoints.tenant_id = deliveries.tenant_id
                    AND endpoints.id = deliveries.endpoint_id
                JOIN events ON events.tenant_id = deliveries.tenant_id AND events.id = deliveries.event_id
                WHERE deliveries.id = ? AND deliveries.lease_token = ?
                    AND deliveries.state = 'delivering' AND deliveries.lease_until > clock_timestamp()
                """, (row, index) -> new Destination(row.getString("url"),
                        row.getBoolean("enabled"), row.getString("signing_key_ref"),
                        row.getBoolean("customer_managed"), row.getBytes("payload")),
                claim.deliveryId(), claim.leaseToken());
        if (destinations.isEmpty()) {
            return;
        }
        Destination destination = destinations.getFirst();
        if (!destination.enabled()) {
            results.markBlocked(claim);
            return;
        }
        int status;
        try {
            status = sender.send(claim.deliveryId(), destination.url(), destination.keyReference(),
                    destination.customerManaged(), destination.payload());
        } catch (PublicDestinationDns.BlockedDestination ex) {
            results.markBlocked(claim);
            return;
        } catch (SigningKeys.Unavailable ex) {
            results.markSigningKeyUnavailable(claim);
            return;
        } catch (IOException ex) {
            log.warn("Delivery {} has an unknown transport outcome ({})",
                    claim.deliveryId(), ex.getClass().getSimpleName());
            results.markTransportUnknown(claim);
            return;
        }

        if (status >= 200 && status <= 299) {
            results.markSucceeded(claim, status);
        } else {
            results.markHttpFailure(claim, status);
        }
    }

    private record Destination(String url, boolean enabled, String keyReference, boolean customerManaged, byte[] payload) {}
}
