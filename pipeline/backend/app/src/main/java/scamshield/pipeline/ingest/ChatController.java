package scamshield.pipeline.ingest;

import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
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
    // A deterministic admission check, not a safety verdict. Agent owns extraction/normalization.
    private static final Pattern URL = Pattern.compile(
            "https?://[^\\s<>\"']+|www\\.[^\\s<>\"']+|"
            + "(?<![\\w@./-])(?:[a-zA-Z0-9](?:[a-zA-Z0-9-]*[a-zA-Z0-9])?\\.)+"
            + "[a-zA-Z]{2,63}(?![\\w@.-])(?::\\d+)?(?:[/\\?#][^\\s<>\"']*)?",
            Pattern.CASE_INSENSITIVE);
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
        if (!containsUrl(body.text())) return ResponseEntity.noContent().build();
        String eventId = publisher.publishChat(callId, body.senderId(), body.messageId(), body.text());
        return ResponseEntity.accepted().body(Map.of("eventId", eventId, "messageId", body.messageId()));
    }

    static boolean containsUrl(String text) {
        var matches = URL.matcher(text);
        while (matches.find()) {
            String candidate = matches.group().replaceAll("[.,!?;:，。！？、)\\]}]+$", "");
            try {
                URI url = URI.create(candidate.contains("://") ? candidate : "https://" + candidate);
                if (url.getHost() != null && url.getUserInfo() == null && !candidate.contains("\\")
                        && ("http".equalsIgnoreCase(url.getScheme()) || "https".equalsIgnoreCase(url.getScheme()))
                        && url.getPort() <= 65535) return true;
            } catch (IllegalArgumentException ignored) { }
        }
        return false;
    }
}
