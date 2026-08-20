package gateway.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class TenantKeys {
    private final JdbcTemplate jdbc;
    private final ApplicationEventPublisher events;
    private final SecureRandom random = new SecureRandom();

    TenantKeys(JdbcTemplate jdbc, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.events = events;
    }

    Optional<TenantIdentity> authenticate(String token) {
        if (!token.matches("wg_[A-Za-z0-9_-]{43}")) {
            return Optional.empty();
        }
        return jdbc.query("""
                SELECT tenant_id, id FROM api_keys WHERE key_digest = ? AND revoked_at IS NULL
                """, (row, index) -> new TenantIdentity(row.getObject("tenant_id", UUID.class),
                        row.getObject("id", UUID.class)), digest(token)).stream().findFirst();
    }

    IssuedKey issue(UUID tenantId) {
        byte[] secret = new byte[32];
        random.nextBytes(secret);
        String token = "wg_" + Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
        UUID id = UUID.randomUUID();
        int inserted = jdbc.update("""
                INSERT INTO api_keys (id, tenant_id, key_digest)
                SELECT ?, id, ? FROM tenants WHERE id = ?
                """, id, digest(token), tenantId);
        if (inserted == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return new IssuedKey(id, token);
    }

    void revoke(UUID tenantId, UUID keyId) {
        int updated = jdbc.update("""
                UPDATE api_keys SET revoked_at = COALESCE(revoked_at, now())
                WHERE tenant_id = ? AND id = ?
                """, tenantId, keyId);
        if (updated == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        events.publishEvent(new KeyRevoked(keyId));
    }

    public boolean isActive(TenantIdentity identity) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM api_keys WHERE tenant_id = ? AND id = ? AND revoked_at IS NULL)
                """, Boolean.class, identity.id(), identity.keyId()));
    }

    public record KeyRevoked(UUID keyId) {}

    private static byte[] digest(String token) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    record IssuedKey(UUID id, String key) {}
}
