package scamshield.pipeline.ingest;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.core.KafkaTemplate;
import scamshield.pipeline.common.UtteranceEvent;
import tools.jackson.databind.ObjectMapper;

class ChatPublisherTest {
    @Test
    @SuppressWarnings("unchecked")
    void retriesKeepIdentityButDifferentSendersAndCallsDoNotCollide() throws Exception {
        KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);
        when(kafka.send(anyString(), anyString(), anyString())).thenReturn(CompletableFuture.completedFuture(null));
        ObjectMapper json = new ObjectMapper();
        var publisher = new UtterancePublisher(kafka, json, "utterance");
        String id = publisher.publishChat("call", "p1", "m1", "https://example.com");
        assertEquals(id, publisher.publishChat("call", "p1", "m1", "https://example.com"));
        assertNotEquals(id, publisher.publishChat("call", "p2", "m1", "https://example.com"));
        assertNotEquals(id, publisher.publishChat("other-call", "p1", "m1", "https://example.com"));
        var payload = ArgumentCaptor.forClass(String.class);
        verify(kafka, times(4)).send(eq("utterance"), anyString(), payload.capture());
        var event = json.readValue(payload.getAllValues().getFirst(), UtteranceEvent.class);
        assertEquals("CHAT", event.kind());
        assertEquals("p1", event.trackId());
        assertEquals("m1", event.segmentId());
    }
}
