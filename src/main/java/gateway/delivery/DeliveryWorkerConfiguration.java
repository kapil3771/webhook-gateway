package gateway.delivery;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "gateway.delivery.enabled", havingValue = "true")
class DeliveryWorkerConfiguration {
    @Bean
    DeliveryWorker deliveryWorker(DeliveryClaimService claims, DeliveryResultService results,
            DeliveryRecovery recovery, JdbcTemplate jdbc, @Value("${GATEWAY_ALLOWED_DESTINATIONS}") String destinations,
            SigningKeys keys, PublicDestinationDns dns) {
        return new DeliveryWorker(claims, results, recovery, jdbc, new WebhookSender(destinations, keys, dns));
    }
}
