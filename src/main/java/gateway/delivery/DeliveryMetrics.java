package gateway.delivery;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
record DeliveryMetrics(JdbcTemplate jdbc) implements MeterBinder {
    @Override
    public void bindTo(MeterRegistry registry) {
        for (String state : List.of("pending", "delivering", "failed", "dead")) {
            registry.gauge("gateway.deliveries", List.of(Tag.of("state", state)),
                    jdbc, db -> db.queryForObject("SELECT count(*) FROM deliveries WHERE state = ?",
                            Long.class, state));
        }
        registry.gauge("gateway.oldest.due.seconds", jdbc, db -> db.queryForObject("""
                SELECT coalesce(extract(epoch FROM now() - min(next_attempt_at)), 0)
                FROM deliveries WHERE state IN ('pending', 'failed') AND next_attempt_at <= now()
                """, Double.class));
    }
}
