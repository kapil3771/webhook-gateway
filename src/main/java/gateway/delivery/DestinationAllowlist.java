package gateway.delivery;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;
import okhttp3.HttpUrl;

public class DestinationAllowlist {
    private final Set<HttpUrl> allowed;

    public DestinationAllowlist(String destinations) {
        this.allowed = Arrays.stream(destinations.split(","))
                .map(String::strip)
                .filter(destination -> !destination.isEmpty())
                .map(DestinationAllowlist::requireHttps)
                .collect(Collectors.toUnmodifiableSet());
    }

    public HttpUrl requireApproved(String destination) {
        HttpUrl url = requireHttps(destination);
        if (!allowed.contains(url)) {
            throw new IllegalArgumentException("Destination is outside the operator allowlist");
        }
        return url;
    }

    public static HttpUrl requireHttps(String destination) {
        HttpUrl url = destination == null ? null : HttpUrl.parse(destination);
        if (url == null || !url.isHttps() || url.port() != 443 || url.fragment() != null
                || !url.encodedUsername().isEmpty() || !url.encodedPassword().isEmpty()
                || !url.host().matches("(?i)[a-z0-9.-]+\\.[a-z][a-z0-9-]*")) {
            throw new IllegalArgumentException("Expected an HTTPS URL on port 443 with a DNS hostname");
        }
        return url;
    }
}
