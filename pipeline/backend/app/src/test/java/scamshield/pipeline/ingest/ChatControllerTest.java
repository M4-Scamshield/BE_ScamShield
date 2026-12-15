package scamshield.pipeline.ingest;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import scamshield.pipeline.access.CallAuth;

class ChatControllerTest {
    final UtterancePublisher publisher = mock(UtterancePublisher.class);
    final CallAuth auth = mock(CallAuth.class);
    final ChatController controller = new ChatController(publisher, auth);
    final MockHttpServletRequest request = new MockHttpServletRequest();

    @Test
    void acceptsOriginalTextAndMessageIdentityAfterAuthentication() {
        String text = "인증하세요 https://example.com/account";
        when(publisher.publishChat("call", "p1", "message-1", text)).thenReturn("event-1");
        var result = controller.chat("call", new ChatController.ChatRequest("message-1", "p1", text), request);
        assertEquals(202, result.getStatusCode().value());
        assertEquals("event-1", result.getBody().get("eventId"));
        assertEquals("message-1", result.getBody().get("messageId"));
        verify(auth).require("call", request);
        verify(publisher).publishChat("call", "p1", "message-1", text);
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://example.com", "안녕하세요", "이 계좌로 보내래요 111-222-3333-4444", "010-0000-1111로 전화하래요"})
    void everyChatEntersTheQueueForAgentAnalysis(String text) {
        when(publisher.publishChat("call", "p1", "m1", text)).thenReturn("event");
        assertEquals(202, controller.chat("call", new ChatController.ChatRequest("m1", "p1", text), request)
                .getStatusCode().value());
        verify(publisher).publishChat("call", "p1", "m1", text);
    }

    @Test
    void rejectsMalformedIdentityAndOversizedText() {
        for (var body : new ChatController.ChatRequest[] {
                new ChatController.ChatRequest(null, "p1", "https://example.com"),
                new ChatController.ChatRequest("m1", "p1:spoof", "https://example.com"),
                new ChatController.ChatRequest("m1", "p1", "https://example.com", "p2"),
                new ChatController.ChatRequest("m1", "p1", "x".repeat(2001)),
                new ChatController.ChatRequest("m1", "p1", null)}) {
            assertEquals(400, controller.chat("call", body, request).getStatusCode().value());
        }
        verifyNoInteractions(publisher);
    }

    @Test
    void authenticationFailureNeverPublishesChat() {
        doThrow(new ResponseStatusException(HttpStatus.UNAUTHORIZED)).when(auth).require("call", request);
        assertThrows(ResponseStatusException.class, () -> controller.chat("call",
                new ChatController.ChatRequest("m1", "p1", "https://example.com"), request));
        verifyNoInteractions(publisher);
    }
}
