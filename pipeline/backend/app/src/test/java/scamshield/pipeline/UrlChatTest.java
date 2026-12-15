package scamshield.pipeline;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import scamshield.pipeline.analysis.AnalysisResponse;
import scamshield.pipeline.common.UtteranceEvent;

class UrlChatTest extends PipelineTestSupport {
    static final String CALL = "url-chat";

    void chat(String sender, String id, String text) {
        Instant now = Instant.now();
        intake.accept(new UtteranceEvent(CALL + "-" + sender + "-" + id, UtteranceEvent.CHAT, CALL, sender,
                0, id, 1, null, null, text, true, null, null, null, now, now, now));
    }

    @Test
    void duplicateChatIsStoredOnceAndSharesSequenceWithSpeech() throws Exception {
        accept(CALL, 1, "hello");
        chat("p1", "m1", "https://example.com");
        chat("p1", "m1", "https://example.com");
        chat("p2", "m1", "https://example.org");
        assertEquals(2, count("select count(*) from chat_input"));
        assertEquals(3, count("select latest_input_seq from call_state where call_id = ?", CALL));
        assertEquals(1, count("select count(*) from analysis_job where state = 'READY'"));
        var req = jobs.snapshot(lease());
        assertEquals(List.of(1L, 2L, 3L), req.turns().stream().map(t -> t.seq()).toList());
        var wire = json.readTree(json.writeValueAsString(req));
        assertEquals("p1:m1", wire.path("chat").get(0).path("id").asString());
        assertEquals(2, wire.path("chat").get(0).path("seq").asLong());
        assertEquals(2, count("select count(*) from outbox where event_type = 'chat_received'"));
    }

    @Test
    void urlOnlyResultAdvancesCoverageAndPreservesExistingCallRisk() throws Exception {
        accept(CALL, 1, "송금");
        runOne();
        chat("p1", "m1", "https://example.com");
        var lease = lease();
        var result = new AnalysisResponse(null, null, null, null, List.of(), List.of(),
                json.readTree("{\"agent\":{},\"supervisor\":{}}"), null, "completed", List.of(), List.of(),
                List.of(new AnalysisResponse.UrlAnalysis("m1", "p1", 2, "https://example.com/", "unknown",
                        "Mock lookup", json.readTree("{\"status\":\"not_found\",\"is_mock\":true}"))), false);
        apply(lease, result);
        assertEquals(2, analyzedTo(CALL));
        assertEquals(90, count("select current_score from call_state where call_id = ?", CALL));
        assertEquals(1, count("select count(*) from alert"));
        assertEquals(1, count("select count(*) from analysis_result where call_analyzed = false"));
        String raw = db.queryForObject("select cast(payload as char) from outbox where event_type = 'analysis_result' order by event_seq desc limit 1", String.class);
        var payload = json.readTree(raw);
        assertFalse(payload.path("call_analyzed").asBoolean());
        assertEquals("m1", payload.path("url_analyses").get(0).path("messageId").asString());
        assertTrue(payload.path("url_analyses").get(0).path("tool").path("is_mock").asBoolean());
    }

    @Test
    void failedUrlLookupLeavesChatUncoveredWithoutLosingVoiceCoverage() throws Exception {
        accept(CALL, 1, "hello");
        runOne();
        chat("p1", "m1", "https://example.com");
        apply(lease(), new AnalysisResponse(null, null, null, null, List.of(), List.of(), null, null, "failed",
                List.of(new AnalysisResponse.Failure("url", "LOOKUP_FAILED", null, 1, List.of(2L))),
                List.of(), List.of(), false));
        assertEquals(1, analyzedTo(CALL));
        assertEquals(1, count("select count(*) from analysis_job where state = 'FAILED'"));
    }

    @Test
    void lookupOnlyResultIsStoredAndSentWithoutChangingCallRisk() throws Exception {
        accept(CALL, 1, "송금");
        runOne();
        chat("p1", "m1", "111-222-3333-4444");
        var result = new AnalysisResponse(null, null, null, null, List.of(), List.of(),
                json.readTree("{\"agent\":{},\"supervisor\":{}}"), null, "completed", List.of(), List.of(),
                List.of(), List.of(new AnalysisResponse.LookupAnalysis("m1", "p1", 2, "account", "11122233334444",
                        "risky", "사기 신고 이력이 있는 계좌입니다.", json.readTree("{\"status\":\"flagged\",\"is_mock\":true}"))),
                false);
        apply(lease(), result);
        assertEquals(2, analyzedTo(CALL));
        assertEquals(90, count("select current_score from call_state where call_id = ?", CALL));
        assertEquals(1, count("select count(*) from analysis_result where json_length(lookup_analyses) = 1"));
        String raw = db.queryForObject("select cast(payload as char) from outbox where event_type = 'analysis_result' order by event_seq desc limit 1", String.class);
        var lookup = json.readTree(raw).path("lookup_analyses").get(0);
        assertEquals("m1", lookup.path("messageId").asString());
        assertEquals("account", lookup.path("type").asString());
        assertEquals("risky", lookup.path("judgment").asString());
    }
}
