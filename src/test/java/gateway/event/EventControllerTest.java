package gateway.event;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import gateway.security.TenantIdentity;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class EventControllerTest {
    private final IngestService ingest = mock(IngestService.class);
    private final MockMvc mvc = MockMvcBuilders
            .standaloneSetup(new EventController(ingest, new ObjectMapper()))
            .defaultRequest(post("/v1/events").principal(new TestingAuthenticationToken("operator", null, "ROLE_OPERATOR")))
            .build();

    @Test
    void acceptsExactBytesAtLimit() throws Exception {
        byte[] body = (" ".repeat(EventController.MAX_PAYLOAD_BYTES - 4) + "null")
                .getBytes(StandardCharsets.UTF_8);
        UUID eventId = UUID.randomUUID();
        when(ingest.accept(TenantIdentity.LOCAL_TENANT_ID, body)).thenReturn(eventId);

        mvc.perform(post("/v1/events").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.id").value(eventId.toString()));
    }

    @Test
    void acceptsAnIdempotencyKey() throws Exception {
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        UUID eventId = UUID.randomUUID();
        when(ingest.accept(TenantIdentity.LOCAL_TENANT_ID, body, "order-123")).thenReturn(eventId);

        mvc.perform(post("/v1/events").contentType(MediaType.APPLICATION_JSON).content(body)
                        .header("Idempotency-Key", "order-123"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.id").value(eventId.toString()));
    }

    @Test
    void rejectsInvalidOrRepeatedKeys() throws Exception {
        for (String key : new String[]{"", "two words", "joined,keys", "x".repeat(129)}) {
            mvc.perform(post("/v1/events").contentType(MediaType.APPLICATION_JSON).content("{}")
                            .header("Idempotency-Key", key))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(post("/v1/events").contentType(MediaType.APPLICATION_JSON).content("{}")
                        .header("Idempotency-Key", "first", "second"))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(ingest);
    }

    @Test
    void rejectsOversizeBeforeIngest() throws Exception {
        mvc.perform(post("/v1/events").contentType(MediaType.APPLICATION_JSON)
                        .content(new byte[EventController.MAX_PAYLOAD_BYTES + 1]))
                .andExpect(status().isPayloadTooLarge());

        verifyNoInteractions(ingest);
    }

    @Test
    void rejectsEmptyBodyMalformedJsonTrailingJsonAndInvalidUtf8() throws Exception {
        byte[][] invalid = {
            new byte[0],
            "{".getBytes(StandardCharsets.UTF_8),
            "{} {}".getBytes(StandardCharsets.UTF_8),
            {'"', (byte) 0xc3, '"'}
        };
        for (byte[] body : invalid) {
            mvc.perform(post("/v1/events").contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest());
        }

        verifyNoInteractions(ingest);
    }
}
