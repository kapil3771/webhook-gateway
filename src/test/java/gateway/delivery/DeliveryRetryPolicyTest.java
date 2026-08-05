package gateway.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class DeliveryRetryPolicyTest {
    @Test
    void boundsJitterAtEveryStepAndStopsAfterTheSixthAttempt() {
        int[] baseMillis = {5_000, 30_000, 120_000, 600_000, 1_800_000};
        for (int index = 0; index < baseMillis.length; index++) {
            int base = baseMillis[index];
            for (int sample = 0; sample < 50; sample++) {
                assertThat(DeliveryRetryPolicy.delayMillis(index + 1))
                        .isBetween(base * 4 / 5, base * 6 / 5);
            }
        }
        assertThat(DeliveryRetryPolicy.delayMillis(6)).isNull();
        assertThat(DeliveryRetryPolicy.delayMillis(7)).isNull();
    }

    @Test
    void retriesOnlyTheConfiguredHttpStatuses() {
        for (int status : new int[]{408, 429, 500, 503, 599}) {
            assertThat(DeliveryRetryPolicy.retriesHttpStatus(status)).isTrue();
        }
        for (int status : new int[]{204, 307, 400, 407, 409, 428, 430, 499, 600}) {
            assertThat(DeliveryRetryPolicy.retriesHttpStatus(status)).isFalse();
        }
    }
}
