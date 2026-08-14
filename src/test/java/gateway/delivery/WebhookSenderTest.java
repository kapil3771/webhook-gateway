package gateway.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import okio.Buffer;
import org.junit.jupiter.api.Test;

class WebhookSenderTest {
    private static final String URL = "https://example.com/hook";
    private static final UUID ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private final WebhookSender sender = new WebhookSender(URL,
            new SigningKeys(ref -> Base64.getEncoder().encodeToString(new byte[32])), new PublicDestinationDns());

    @Test
    void signsAndSendsTheExactOriginalBytes() throws Exception {
        byte[] payload = " { \"x\": 1 } ".getBytes(StandardCharsets.UTF_8);
        var request = sender.request(ID, URL, SigningKeys.DEFAULT_REFERENCE, false, payload, 1700000000L);
        var body = new Buffer();
        request.body().writeTo(body);

        assertThat(request.header("Webhook-Id")).isEqualTo(ID.toString());
        assertThat(request.header("Webhook-Timestamp")).isEqualTo("1700000000");
        assertThat(request.header("Webhook-Signature")).isEqualTo("v1,uEnF2JszqfsJKFEPJfT1zv9UG2Le9ftpyFeLqYLvi4A=");
        assertThat(body.readByteArray()).containsExactly(payload);
        assertThat(request.body().isOneShot()).isTrue();
    }

    @Test
    void rejectsMissingMalformedAndShortKeysWithoutReadingUnrelatedEnvironmentVariables() {
        var keys = new SigningKeys(ref -> switch (ref) {
            case "GATEWAY_SIGNING_KEY_BAD" -> "%%%";
            case "GATEWAY_SIGNING_KEY_SHORT" -> "AA==";
            case "GATEWAY_SIGNING_KEY_ABSENT" -> null;
            default -> throw new AssertionError("Unexpected environment lookup");
        });
        for (String reference : List.of("GATEWAY_DB_PASSWORD", "GATEWAY_SIGNING_KEY_BAD",
                "GATEWAY_SIGNING_KEY_SHORT", "GATEWAY_SIGNING_KEY_ABSENT")) {
            assertThatThrownBy(() -> keys.require(reference)).isInstanceOf(SigningKeys.Unavailable.class);
        }
    }

    @Test
    void rejectsAChangedDnsAnswerBeforeOpeningAConnection() throws Exception {
        var lookups = new AtomicInteger();
        InetAddress publicAddress = InetAddress.getByName("8.8.8.8");
        InetAddress privateAddress = InetAddress.getByName("127.0.0.1");
        var dns = new PublicDestinationDns(host -> List.of(
                lookups.getAndIncrement() == 0 ? publicAddress : privateAddress));
        assertThat(dns.lookup("example.com")).containsExactly(publicAddress);

        var guardedSender = new WebhookSender(URL,
                new SigningKeys(ref -> Base64.getEncoder().encodeToString(new byte[32])), dns);
        assertThatThrownBy(() -> guardedSender.send(ID, URL, SigningKeys.DEFAULT_REFERENCE, false, new byte[0]))
                .isInstanceOf(PublicDestinationDns.BlockedDestination.class);
        assertThat(lookups.get()).isEqualTo(2);
    }

    @Test
    void rejectsUnapprovedUrlsAndMixedDnsAnswers() throws Exception {
        for (String destination : List.of("https://example.com/other", "https://127.0.0.1/hook",
                "http://example.com/hook", "https://example.com:8443/hook")) {
            assertThatThrownBy(() -> sender.request(ID, destination, SigningKeys.DEFAULT_REFERENCE, false, new byte[0], 0))
                    .isInstanceOf(PublicDestinationDns.BlockedDestination.class);
        }

        InetAddress publicAddress = InetAddress.getByName("8.8.8.8");
        assertThat(new PublicDestinationDns(host -> List.of(publicAddress)).lookup("example.com")).containsExactly(publicAddress);
        for (String address : List.of("127.0.0.1", "10.0.0.1", "169.254.169.254",
                "::1", "::ffff:127.0.0.1", "fd00::1", "2001:db8::1")) {
            InetAddress blocked = InetAddress.getByName(address);
            assertThatThrownBy(() -> new PublicDestinationDns(host -> List.of(publicAddress, blocked)).lookup("example.com"))
                    .isInstanceOf(PublicDestinationDns.BlockedDestination.class);
        }
    }
}
