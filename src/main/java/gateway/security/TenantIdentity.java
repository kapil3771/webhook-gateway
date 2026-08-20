package gateway.security;

import java.security.Principal;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.server.ResponseStatusException;

public record TenantIdentity(UUID id, UUID keyId) {
    public static final UUID LOCAL_TENANT_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");

    public static boolean isTenantKey(Principal principal) {
        return principal instanceof Authentication authentication
                && authentication.isAuthenticated()
                && authentication.getPrincipal() instanceof TenantIdentity;
    }

    public static UUID requireTenant(Principal principal) {
        if (principal instanceof Authentication authentication && authentication.isAuthenticated()) {
            if (authentication.getPrincipal() instanceof TenantIdentity tenant) {
                return tenant.id();
            }
            if (authentication.getAuthorities().stream()
                    .anyMatch(authority -> authority.getAuthority().equals("ROLE_OPERATOR"))) {
                return LOCAL_TENANT_ID;
            }
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
    }
}
