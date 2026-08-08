package gateway.delivery;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import okhttp3.Dns;
import org.springframework.stereotype.Component;

@Component
public class PublicDestinationDns implements Dns {
    private final Dns resolver;

    public PublicDestinationDns() {
        this(Dns.SYSTEM);
    }

    PublicDestinationDns(Dns resolver) {
        this.resolver = resolver;
    }

    @Override
    public List<InetAddress> lookup(String hostname) throws UnknownHostException {
        List<InetAddress> answers = resolver.lookup(hostname);
        if (answers.isEmpty() || answers.stream().anyMatch(address -> !publicAddress(address))) {
            throw new BlockedDestination();
        }
        return List.copyOf(answers);
    }

    private static boolean publicAddress(InetAddress address) {
        byte[] bytes = address.getAddress();
        int first = Byte.toUnsignedInt(bytes[0]);
        int second = Byte.toUnsignedInt(bytes[1]);
        int third = Byte.toUnsignedInt(bytes[2]);
        if (bytes.length == 16) {
            // Global unicast only. Exclude special-use 2001::/23, documentation and 6to4.
            return (first & 0xe0) == 0x20
                    && !(first == 0x20 && second == 1 && (third < 2
                            || (third == 0x0d && bytes[3] == (byte) 0xb8)))
                    && !(first == 0x20 && second == 2)
                    && !(first == 0x3f && second == 0xff);
        }
        return first != 0 && first != 10 && first != 127 && first < 224
                && !(first == 100 && second >= 64 && second <= 127)
                && !(first == 169 && second == 254)
                && !(first == 172 && second >= 16 && second <= 31)
                && !(first == 192 && (second == 0 || second == 168
                        || (second == 88 && third == 99)))
                && !(first == 198 && (second == 18 || second == 19 || (second == 51 && third == 100)))
                && !(first == 203 && second == 0 && third == 113);
    }

    static class BlockedDestination extends UnknownHostException {
        BlockedDestination() {
            super("Webhook destination is blocked by policy");
        }
    }
}
