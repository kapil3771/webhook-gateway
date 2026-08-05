package gateway.delivery;

import java.util.concurrent.ThreadLocalRandom;

final class DeliveryRetryPolicy {
    private static final int[] DELAYS_MILLIS = {5_000, 30_000, 120_000, 600_000, 1_800_000};

    private DeliveryRetryPolicy() {}

    static boolean retriesHttpStatus(int status) {
        return status == 408 || status == 429 || (status >= 500 && status <= 599);
    }

    static Integer delayMillis(int attemptNo) {
        if (attemptNo >= DELAYS_MILLIS.length + 1) {
            return null;
        }
        int base = DELAYS_MILLIS[attemptNo - 1];
        int spread = base / 5;
        return ThreadLocalRandom.current().nextInt(base - spread, base + spread + 1);
    }
}
