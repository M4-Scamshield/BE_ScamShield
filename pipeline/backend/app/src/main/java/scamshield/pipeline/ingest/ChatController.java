package scamshield.pipeline.ingest;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import scamshield.pipeline.access.CallAuth;
import scamshield.pipeline.common.ApiRole;

/** Public room chat only. The sender submits once; repeated submissions keep the same event ID. */
@RestController
@ApiRole
public class ChatController {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private final UtterancePublisher publisher;
    private final CallAuth auth;

    public ChatController(UtterancePublisher publisher, CallAuth auth) {
        this.publisher = publisher;
        this.auth = auth;
    }

    public record ChatRequest(String messageId, String senderId, String text, String recipientId) {
        public ChatRequest(String messageId, String senderId, String text) {
            this(messageId, senderId, text, null);
        }
    }

    @PostMapping("/api/analysis/calls/{callId}/chats")
    public ResponseEntity<Map<String, String>> chat(@PathVariable String callId, @RequestBody ChatRequest body,
                                                   HttpServletRequest request) {
        auth.require(callId, request);
        if (body.recipientId() != null || body.messageId() == null || !ID.matcher(body.messageId()).matches()
                || body.senderId() == null || !ID.matcher(body.senderId()).matches()
                || body.text() == null || body.text().isBlank() || body.text().length() > 2000)
            return ResponseEntity.badRequest().build();
        String eventId = publisher.publishChat(callId, body.senderId(), body.messageId(), body.text());
        return ResponseEntity.accepted().body(Map.of("eventId", eventId, "messageId", body.messageId()));
    }
}
