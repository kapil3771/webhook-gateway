package gateway.delivery;

import java.util.Base64;
import java.util.function.Function;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

@Component
public class SigningKeys {
    public static final String DEFAULT_REFERENCE = "GATEWAY_SIGNING_KEY";

    private final Function<String, String> environment;

    public SigningKeys() {
        this(System::getenv);
    }

    SigningKeys(Function<String, String> environment) {
        this.environment = environment;
    }

    public SecretKeySpec require(String reference) {
        if (reference == null || !reference.matches("GATEWAY_SIGNING_KEY(?:_[A-Z0-9_]{1,64})?")) {
            throw new Unavailable();
        }

        String encoded = environment.apply(reference);
        if (encoded == null) {
            throw new Unavailable();
        }

        byte[] secret;
        try {
            secret = Base64.getDecoder().decode(encoded);
        } catch (IllegalArgumentException ex) {
            throw new Unavailable();
        }
        if (secret.length < 32) {
            throw new Unavailable();
        }
        return new SecretKeySpec(secret, "HmacSHA256");
    }

    public static final class Unavailable extends IllegalArgumentException {
        Unavailable() {
            super("Signing key reference is invalid or unavailable");
        }
    }
}
