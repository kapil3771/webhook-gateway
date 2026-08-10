package gateway.security;

import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/v1/operator/tenants")
class TenantAdminController {
    private final JdbcTemplate jdbc;
    private final TenantKeys keys;

    TenantAdminController(JdbcTemplate jdbc, TenantKeys keys) {
        this.jdbc = jdbc;
        this.keys = keys;
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    CreatedTenant createTenant(@RequestBody CreateTenant input) {
        String name = input.name() == null ? "" : input.name().strip();
        if (name.isEmpty() || name.length() > 120) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Expected a tenant name of 1–120 characters");
        }
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, ?)", id, name);
        return new CreatedTenant(id, name);
    }

    @PostMapping(value = "/{tenantId}/keys", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<TenantKeys.IssuedKey> issueKey(@PathVariable UUID tenantId) {
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore()).body(keys.issue(tenantId));
    }

    @DeleteMapping("/{tenantId}/keys/{keyId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void revokeKey(@PathVariable UUID tenantId, @PathVariable UUID keyId) {
        keys.revoke(tenantId, keyId);
    }

    record CreateTenant(String name) {}
    record CreatedTenant(UUID id, String name) {}
}
