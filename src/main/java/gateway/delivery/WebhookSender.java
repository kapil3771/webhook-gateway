package gateway.delivery;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.Dns;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

class WebhookSender {
    private static final int CALL_TIMEOUT_SECONDS = 10;
    private final OkHttpClient client;
    private final Set<HttpUrl> allowed;
    private final SecretKeySpec key;

    WebhookSender(String destinations, String base64Key) {
        this.allowed = Arrays.stream(destinations.split(","))
                .map(String::strip)
                .map(WebhookSender::httpsUrl)
                .collect(Collectors.toUnmodifiableSet());
        byte[] secret = Base64.getDecoder().decode(base64Key);
        if (secret.length < 32) {
            throw new IllegalArgumentException("Webhook signing key must contain at least 32 bytes");
        }
        this.key = new SecretKeySpec(secret, "HmacSHA256");
        this.client = new OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .dns(host -> checkedAddresses(Dns.SYSTEM.lookup(host)))
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .connectTimeout(2, TimeUnit.SECONDS)
                .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .build();
    }

    boolean busy() {
        return client.dispatcher().runningCallsCount() != 0;
    }

    int send(UUID deliveryId, String destination, byte[] payload) throws IOException {
        Request request = request(deliveryId, destination, payload, Instant.now().getEpochSecond());
        Call call = client.newCall(request);
        var result = new CompletableFuture<Integer>();
        call.enqueue(new Callback() {
            @Override
            public void onFailure(Call ignored, IOException failure) {
                result.completeExceptionally(failure);
            }

            @Override
            public void onResponse(Call ignored, Response response) {
                try (response) {
                    result.complete(response.code());
                }
            }
        });

        try {
            return result.get(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException ex) {
            call.cancel();
            throw new InterruptedIOException("Webhook call deadline exceeded");
        } catch (InterruptedException ex) {
            call.cancel();
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Webhook send interrupted");
        } catch (ExecutionException ex) {
            if (ex.getCause() instanceof IOException failure) {
                throw failure;
            }
            throw new IllegalStateException("Webhook HTTP call failed", ex.getCause());
        }
    }

    Request request(UUID deliveryId, String destination, byte[] payload, long timestamp)
            throws BlockedDestination {
        HttpUrl url;
        try {
            url = httpsUrl(destination);
        } catch (IllegalArgumentException ex) {
            throw new BlockedDestination();
        }
        if (!allowed.contains(url)) {
            throw new BlockedDestination();
        }
        // One-shot prevents HTTP follow-up logic from resending this POST.
        RequestBody body = new RequestBody() {
            @Override public boolean isOneShot() { return true; }
            @Override public long contentLength() { return payload.length; }
            @Override public MediaType contentType() { return MediaType.get("application/json"); }
            @Override public void writeTo(okio.BufferedSink sink) throws IOException {
                sink.write(payload);
            }
        };
        return new Request.Builder().url(url).post(body)
                .header("Webhook-Id", deliveryId.toString())
                .header("Webhook-Timestamp", Long.toString(timestamp))
                .header("Webhook-Signature", signature(deliveryId, timestamp, payload))
                .build();
    }

    private String signature(UUID deliveryId, long timestamp, byte[] payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            mac.update((deliveryId + "." + timestamp + ".").getBytes(StandardCharsets.US_ASCII));
            return "v1," + Base64.getEncoder().encodeToString(mac.doFinal(payload));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Unable to sign webhook", ex);
        }
    }

    private static HttpUrl httpsUrl(String destination) {
        HttpUrl url = HttpUrl.parse(destination);
        if (url == null || !url.isHttps() || url.port() != 443 || url.fragment() != null
                || !url.encodedUsername().isEmpty() || !url.encodedPassword().isEmpty()
                || !url.host().matches("(?i)[a-z0-9.-]+\\.[a-z][a-z0-9-]*")) {
            throw new IllegalArgumentException("Expected an HTTPS URL on port 443 with a DNS hostname");
        }
        return url;
    }

    static List<InetAddress> checkedAddresses(List<InetAddress> answers) throws BlockedDestination {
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
