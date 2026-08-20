package gateway.stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import gateway.security.TenantIdentity;
import gateway.security.TenantKeys;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

class EventStreamHandlerTest {
    @Test
    void disconnectsABlockedSubscriberWhenItsBufferFills() throws Exception {
        var keys = mock(TenantKeys.class);
        when(keys.isActive(any())).thenReturn(true);
        var handler = new EventStreamHandler(keys, new ObjectMapper());
        var tenant = new TenantIdentity(UUID.randomUUID(), UUID.randomUUID());
        var slow = session("slow", tenant);
        var fast = session("fast", tenant);
        var blocked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var closed = new CountDownLatch(1);
        var fastReceived = new CountDownLatch(1);

        doAnswer(call -> {
            blocked.countDown();
            release.await(5, TimeUnit.SECONDS);
            return null;
        }).when(slow).sendMessage(any(TextMessage.class));
        doAnswer(call -> {
            CloseStatus status = call.getArgument(0);
            if (status.getCode() == 1013) {
                closed.countDown();
            }
            return null;
        }).when(slow).close(any(CloseStatus.class));
        doAnswer(call -> {
            TextMessage message = call.getArgument(0);
            if (message.getPayload().contains("eventId")) {
                fastReceived.countDown();
            }
            return null;
        }).when(fast).sendMessage(any(TextMessage.class));

        handler.afterConnectionEstablished(slow);
        handler.afterConnectionEstablished(fast);
        try {
            assertThat(blocked.await(2, TimeUnit.SECONDS)).isTrue();
            // Fill the slow queue with events from only its tenant, then verify closure.
            for (int i = 0; i < 16; i++) {
                handler.publish(new AcceptedEvent(tenant.id(), UUID.randomUUID(), new byte[]{'1'}));
                if (i == 0) {
                    assertThat(fastReceived.await(2, TimeUnit.SECONDS)).isTrue();
                }
            }
            handler.publish(new AcceptedEvent(tenant.id(), UUID.randomUUID(), new byte[]{'2'}));
            assertThat(closed.await(2, TimeUnit.SECONDS)).isTrue();
        } finally {
            release.countDown();
            handler.afterConnectionClosed(slow, CloseStatus.NORMAL);
            handler.afterConnectionClosed(fast, CloseStatus.NORMAL);
        }
    }

    private static WebSocketSession session(String id, TenantIdentity tenant) {
        var session = mock(WebSocketSession.class);
        when(session.getId()).thenReturn(id);
        when(session.getPrincipal()).thenReturn(
                UsernamePasswordAuthenticationToken.authenticated(tenant, null, List.of()));
        return session;
    }
}
