package gateway.stream;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import gateway.security.TenantIdentity;
import gateway.security.TenantKeys;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

@Component
class EventStreamHandler extends TextWebSocketHandler {
    private static final Logger log = LoggerFactory.getLogger(EventStreamHandler.class);
    private static final TextMessage STOP = new TextMessage("");
    private static final TextMessage READY = new TextMessage("{\"type\":\"ready\"}");
    private static final CloseStatus SLOW_CLIENT = new CloseStatus(1013, "Client buffer full");
    private static final CloseStatus REVOKED = new CloseStatus(1008, "API key revoked");

    private final TenantKeys keys;
    private final ObjectMapper json;
    private final Semaphore slots = new Semaphore(32);
    private final ConcurrentHashMap<String, Subscriber> subscribers = new ConcurrentHashMap<>();

    EventStreamHandler(TenantKeys keys, ObjectMapper json) {
        this.keys = keys;
        this.json = json;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws IOException {
        if (!(session.getPrincipal() instanceof Authentication auth)
                || !(auth.getPrincipal() instanceof TenantIdentity tenant)) {
            session.close(CloseStatus.POLICY_VIOLATION);
            return;
        }
        if (!slots.tryAcquire()) {
            session.close(new CloseStatus(1013, "Stream capacity reached"));
            return;
        }

        Subscriber subscriber = new Subscriber(tenant, session);
        subscribers.put(session.getId(), subscriber);
        try {
            // Register before rechecking so a revocation between authentication and upgrade cannot slip through.
            if (!keys.isActive(tenant)) {
                subscriber.stop(REVOKED);
            } else {
                subscriber.queue.offer(READY);
                subscriber.ready = true;
            }
        } catch (RuntimeException failure) {
            subscriber.stop(CloseStatus.SERVER_ERROR);
            log.warn("Could not validate event stream key", failure);
        } finally {
            Thread.ofVirtual().start(() -> drain(subscriber));
        }
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void publish(AcceptedEvent event) {
        TextMessage message = null;
        for (Subscriber subscriber : subscribers.values()) {
            if (!subscriber.accepts(event.tenantId())) {
                continue;
            }
            if (message == null) {
                try {
                    message = new TextMessage(json.writeValueAsString(new Frame(event.eventId(), event.payload())));
                } catch (JsonProcessingException ex) {
                    log.warn("Could not encode event stream frame {}", event.eventId(), ex);
                    return;
                }
            }
            if (!subscriber.queue.offer(message)) {
                subscriber.stop(SLOW_CLIENT);
            }
        }
    }

    @EventListener
    public void revoke(TenantKeys.KeyRevoked event) {
        subscribers.values().stream()
                .filter(subscriber -> subscriber.tenant.keyId().equals(event.keyId()))
                .forEach(subscriber -> subscriber.stop(REVOKED));
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        Subscriber subscriber = subscribers.get(session.getId());
        if (subscriber != null) {
            subscriber.stop(null);
        }
    }

    private void drain(Subscriber subscriber) {
        try {
            while (!subscriber.stopped.get()) {
                TextMessage message = subscriber.queue.take();
                if (message == STOP || subscriber.stopped.get()) {
                    return;
                }
                subscriber.session.sendMessage(message);
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            subscriber.stop(CloseStatus.GOING_AWAY);
        } catch (IOException | IllegalStateException ex) {
            subscriber.stop(SLOW_CLIENT);
        } finally {
            subscribers.remove(subscriber.session.getId(), subscriber);
            slots.release();
        }
    }

    private record Frame(UUID eventId, byte[] payloadBase64) {}

    private static final class Subscriber {
        private final TenantIdentity tenant;
        private final WebSocketSession session;
        private final ArrayBlockingQueue<TextMessage> queue = new ArrayBlockingQueue<>(16);
        private final AtomicBoolean stopped = new AtomicBoolean();
        private volatile boolean ready;

        private Subscriber(TenantIdentity tenant, WebSocketSession session) {
            this.tenant = tenant;
            this.session = session;
        }

        private boolean accepts(UUID tenantId) {
            return ready && !stopped.get() && tenant.id().equals(tenantId);
        }

        private void stop(CloseStatus status) {
            if (stopped.compareAndSet(false, true)) {
                queue.clear();
                queue.offer(STOP);
                if (status != null) {
                    Thread.ofVirtual().start(() -> {
                        try {
                            session.close(status);
                        } catch (IOException | IllegalStateException ex) {
                            log.debug("Could not close event stream", ex);
                        }
                    });
                }
            }
        }
    }
}
