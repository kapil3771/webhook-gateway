package gateway.event;

import static gateway.security.TenantIdentity.LOCAL_TENANT_ID;
import static gateway.security.TenantIdentity.isTenantKey;
import static gateway.security.TenantIdentity.requireTenant;

import gateway.delivery.DeliveryReplayService;
import gateway.delivery.DestinationAllowlist;
import gateway.delivery.PublicDestinationDns;
import gateway.delivery.SigningKeys;
import java.net.UnknownHostException;
import java.security.Principal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/v1")
class InspectionController {
    private static final String ENDPOINT = "id, url, enabled, created_at";
    private static final String DELIVERY = """
            id, event_id, endpoint_id, state, attempt_count, next_attempt_at,
            lease_until, last_error_code, replay_of_delivery_id, created_at, updated_at
            """;
    private static final String PAGE = """
             AND (CAST(:at AS timestamptz) IS NULL OR (created_at, id) < (:at, :afterId))
             ORDER BY created_at DESC, id DESC LIMIT :fetch
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final DestinationAllowlist allowlist;
    private final SigningKeys signingKeys;
    private final PublicDestinationDns dns;
    private final DeliveryReplayService replays;

    InspectionController(NamedParameterJdbcTemplate jdbc, SigningKeys signingKeys, PublicDestinationDns dns,
            DeliveryReplayService replays, @Value("${GATEWAY_ALLOWED_DESTINATIONS:}") String destinations) {
        this.jdbc = jdbc;
        this.signingKeys = signingKeys;
        this.dns = dns;
        this.replays = replays;
        this.allowlist = new DestinationAllowlist(destinations);
    }

    @GetMapping("/events")
    Page listEvents(Principal principal, @RequestParam(defaultValue = "25") int limit,
            @RequestParam(required = false) String cursor) {
        return page("SELECT id, created_at FROM events WHERE tenant_id = :tenant",
                tenant(requireTenant(principal)), cursor, limit);
    }

    @GetMapping(value = "/events/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    byte[] getEvent(Principal principal, @PathVariable UUID id) {
        return jdbc.query("SELECT payload FROM events WHERE tenant_id = :tenant AND id = :id",
                tenant(requireTenant(principal)).addValue("id", id), (row, index) -> row.getBytes("payload"))
                .stream().findFirst().orElseThrow(InspectionController::notFound);
    }

    @PostMapping(value = "/endpoints", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Object> createEndpoint(Principal principal, @RequestBody RegisterEndpoint input) {
        return registerEndpoint(requireTenant(principal), input, isTenantKey(principal));
    }

    @PostMapping(value = "/operator/tenants/{tenantId}/endpoints", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Object> createTenantEndpoint(@PathVariable UUID tenantId, @RequestBody RegisterEndpoint input) {
        return registerEndpoint(tenantId, input, false);
    }

    private Map<String, Object> registerEndpoint(UUID tenantId, RegisterEndpoint input, boolean customerManaged) {
        final String url;
        String keyReference = input.signingKeyRef() == null
                ? SigningKeys.DEFAULT_REFERENCE : input.signingKeyRef();
        String tenantKeyPrefix = SigningKeys.DEFAULT_REFERENCE + "_"
                + tenantId.toString().replace("-", "").toUpperCase(Locale.ROOT) + "_";
        String customerPrefix = tenantKeyPrefix + "SELF_";
        boolean validReference;
        if (customerManaged) {
            validReference = keyReference.startsWith(customerPrefix)
                    && keyReference.length() > customerPrefix.length();
        } else {
            boolean reservedForCustomers = keyReference.matches("GATEWAY_SIGNING_KEY_[0-9A-F]{32}_SELF_.*");
            boolean belongsToTenant = tenantId.equals(LOCAL_TENANT_ID)
                    ? !keyReference.matches("GATEWAY_SIGNING_KEY_[0-9A-F]{32}_.*")
                    : keyReference.startsWith(tenantKeyPrefix);
            validReference = !reservedForCustomers && belongsToTenant;
        }
        if (!validReference) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Expected a signing key for this tenant and registration method");
        }
        try {
            var approved = customerManaged ? DestinationAllowlist.requireHttps(input.url())
                    : allowlist.requireApproved(input.url());
            signingKeys.require(keyReference);
            dns.lookup(approved.host());
            url = approved.toString();
        } catch (UnknownHostException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Destination DNS must resolve to public addresses");
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage());
        }
        var rows = jdbc.queryForList("""
                INSERT INTO endpoints (id, tenant_id, url, signing_key_ref, customer_managed)
                SELECT :id, id, :url, :keyReference, :customerManaged FROM tenants WHERE id = :tenant
                    AND (NOT :customerManaged OR NOT EXISTS (
                        SELECT 1 FROM endpoints WHERE signing_key_ref = :keyReference
                    ))
                ON CONFLICT (signing_key_ref) WHERE customer_managed DO NOTHING
                RETURNING
                """ + ENDPOINT, tenant(tenantId).addValue("id", UUID.randomUUID()).addValue("url", url)
                        .addValue("keyReference", keyReference).addValue("customerManaged", customerManaged));
        return rows.stream().findFirst().orElseThrow(() -> customerManaged
                ? new ResponseStatusException(HttpStatus.CONFLICT, "Signing key is already bound to an endpoint")
                : notFound());
    }

    @GetMapping("/endpoints")
    Page listEndpoints(Principal principal, @RequestParam(defaultValue = "25") int limit,
            @RequestParam(required = false) String cursor) {
        return page("SELECT " + ENDPOINT + " FROM endpoints WHERE tenant_id = :tenant",
                tenant(requireTenant(principal)), cursor, limit);
    }

    @PatchMapping(value = "/endpoints/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    Map<String, Object> setEndpointEnabled(Principal principal, @PathVariable UUID id, @RequestBody SetEndpoint input) {
        if (input.enabled() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "enabled is required");
        }
        return one("""
                UPDATE endpoints SET enabled = :enabled WHERE tenant_id = :tenant AND id = :id
                RETURNING
                """ + ENDPOINT, tenant(requireTenant(principal)).addValue("id", id).addValue("enabled", input.enabled()));
    }

    @GetMapping("/deliveries")
    Page listDeliveries(Principal principal, @RequestParam(defaultValue = "25") int limit,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) UUID eventId,
            @RequestParam(required = false) String state) {
        if (state != null && !List.of("pending", "delivering", "succeeded", "failed", "dead").contains(state)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown delivery state");
        }
        String sql = "SELECT " + DELIVERY + "FROM deliveries WHERE tenant_id = :tenant";
        MapSqlParameterSource params = tenant(requireTenant(principal));
        if (eventId != null) {
            sql += " AND event_id = :eventId";
            params.addValue("eventId", eventId);
        }
        if (state != null) {
            sql += " AND state = :state";
            params.addValue("state", state);
        }
        return page(sql, params, cursor, limit);
    }

    @GetMapping("/deliveries/{id}")
    Map<String, Object> getDelivery(Principal principal, @PathVariable UUID id) {
        return one("SELECT " + DELIVERY + " FROM deliveries WHERE tenant_id = :tenant AND id = :id",
                tenant(requireTenant(principal)).addValue("id", id));
    }

    @PostMapping(value = "/deliveries/{id}/replay", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.ACCEPTED)
    QueuedReplay replay(Principal principal, @PathVariable UUID id) {
        return new QueuedReplay(replays.enqueue(requireTenant(principal), id));
    }

    @GetMapping("/deliveries/{id}/attempts")
    AttemptPage listAttempts(Principal principal, @PathVariable UUID id, @RequestParam(defaultValue = "25") int limit,
            @RequestParam(defaultValue = "0") int after) {
        checkLimit(limit);
        if (after < 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid attempt cursor");
        }
        getDelivery(principal, id);
        var rows = jdbc.queryForList("""
                SELECT id, attempt_no, started_at, finished_at, outcome, http_status, error_code
                FROM delivery_attempts WHERE tenant_id = :tenant AND delivery_id = :id AND attempt_no > :after
                ORDER BY attempt_no LIMIT :fetch
                """, tenant(requireTenant(principal)).addValue("id", id).addValue("after", after).addValue("fetch", limit + 1));
        if (rows.size() <= limit) {
            return new AttemptPage(rows, null);
        }
        return new AttemptPage(rows.subList(0, limit), (Integer) rows.get(limit - 1).get("attempt_no"));
    }

    private Page page(String sql, MapSqlParameterSource params, String cursor, int limit) {
        checkLimit(limit);
        Cursor after = Cursor.parse(cursor);
        var rows = jdbc.queryForList(sql + PAGE, params.addValue("at", after.at())
                .addValue("afterId", after.id()).addValue("fetch", limit + 1));
        if (rows.size() <= limit) {
            return new Page(rows, null);
        }
        Map<String, Object> last = rows.get(limit - 1);
        var timestamp = ((java.sql.Timestamp) last.get("created_at")).toInstant();
        return new Page(rows.subList(0, limit), timestamp + "," + last.get("id"));
    }

    private Map<String, Object> one(String sql, MapSqlParameterSource params) {
        return jdbc.queryForList(sql, params).stream().findFirst().orElseThrow(InspectionController::notFound);
    }

    private static MapSqlParameterSource tenant(UUID tenantId) {
        return new MapSqlParameterSource("tenant", tenantId);
    }

    private static void checkLimit(int limit) {
        if (limit < 1 || limit > 100) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "limit must be between 1 and 100");
        }
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND);
    }

    record QueuedReplay(UUID id) {}
    record RegisterEndpoint(String url, String signingKeyRef) {}
    record SetEndpoint(Boolean enabled) {}
    record Page(List<Map<String, Object>> items, String nextCursor) {}
    record AttemptPage(List<Map<String, Object>> items, Integer nextCursor) {}

    private record Cursor(OffsetDateTime at, UUID id) {
        static Cursor parse(String cursor) {
            if (cursor == null) {
                return new Cursor(null, null);
            }
            String[] parts = cursor.split(",", -1);
            try {
                if (parts.length == 2) {
                    return new Cursor(OffsetDateTime.parse(parts[0]), UUID.fromString(parts[1]));
                }
            } catch (IllegalArgumentException | java.time.DateTimeException ex) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid cursor");
            }
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid cursor");
        }
    }
}
