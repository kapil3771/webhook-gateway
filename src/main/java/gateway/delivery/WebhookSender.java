package gateway.delivery;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.Proxy;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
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
    private final DestinationAllowlist allowed;
    private final SigningKeys keys;

    private final long deadlineMillis;

    WebhookSender(String destinations, SigningKeys keys, PublicDestinationDns dns) {
        this(destinations, keys, clientBuilder(dns).build(), TimeUnit.SECONDS.toMillis(CALL_TIMEOUT_SECONDS));
    }

    static OkHttpClient.Builder clientBuilder(Dns dns) {
        return new OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .dns(dns)
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .connectTimeout(2, TimeUnit.SECONDS)
                .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    WebhookSender(String destinations, SigningKeys keys, OkHttpClient client, long deadlineMillis) {
        this.allowed = new DestinationAllowlist(destinations);
        this.keys = keys;
        this.client = client;
        this.deadlineMillis = deadlineMillis;
    }

    boolean busy() {
        return client.dispatcher().runningCallsCount() != 0;
    }

    int send(UUID deliveryId, String destination, String keyReference, boolean customerManaged,
            byte[] payload) throws IOException {
        Request request = request(deliveryId, destination, keyReference, customerManaged,
                payload, Instant.now().getEpochSecond());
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
            return result.get(deadlineMillis, TimeUnit.MILLISECONDS);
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

    Request request(UUID deliveryId, String destination, String keyReference,
            boolean customerManaged, byte[] payload, long timestamp)
            throws PublicDestinationDns.BlockedDestination {
        HttpUrl url;
        try {
            url = customerManaged ? DestinationAllowlist.requireHttps(destination)
                    : allowed.requireApproved(destination);
        } catch (IllegalArgumentException ex) {
            throw new PublicDestinationDns.BlockedDestination();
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
                .header("Webhook-Signature", signature(keys.require(keyReference), deliveryId, timestamp, payload))
                .build();
    }

    private String signature(SecretKeySpec key, UUID deliveryId, long timestamp, byte[] payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            mac.update((deliveryId + "." + timestamp + ".").getBytes(StandardCharsets.US_ASCII));
            return "v1," + Base64.getEncoder().encodeToString(mac.doFinal(payload));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Unable to sign webhook", ex);
        }
    }

}
