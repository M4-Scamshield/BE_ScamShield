package scamshield.pipeline;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import scamshield.pipeline.access.CallAuth;
import scamshield.pipeline.analysis.AnalysisProgressPublisher;
import scamshield.pipeline.analysis.AnalysisResponse;
import scamshield.pipeline.delivery.EventsController;
import scamshield.pipeline.delivery.SseHub;

class AnalysisFailureTest extends PipelineTestSupport {
    static final String CALL = "failure";
    @Autowired AnalysisProgressPublisher progress;

    AnalysisResponse failed(Integer score, List<Long> seqs) {
        return new AnalysisResponse(score, score == null ? null : AnalysisResponse.WARN,
                score == null ? null : "stop", "reason", List.of(), List.of(),
                json.readTree("{\"agent\":{\"failed\":true}}"), score == null ? null : "위험", "failed",
                List.of(new AnalysisResponse.Failure("llm", "TIMEOUT", "F2", 4, seqs)), List.of(1L));
    }

    @Test
    void nullFailureIsStoredAndNeverBecomesZeroOrCoverage() {
        accept(CALL, 1, "new");
        var lease = lease();
        apply(lease, failed(null, List.of(1L)));
        assertNull(db.queryForObject("select score from analysis_result", Integer.class));
        assertNull(db.queryForObject("select status from analysis_result", String.class));
        assertNull(db.queryForObject("select current_score from call_state", Integer.class));
        assertEquals("failed", db.queryForObject("select analysis_status from analysis_result", String.class));
        assertEquals("FAILED", db.queryForObject("select state from analysis_job", String.class));
        assertEquals(List.of(1L), unanalyzed(CALL));
        assertEquals(0, analyzedTo(CALL));
        assertNull(lease());
        assertEquals(1, count("select state_version from agent_state"));
        var event = json.readTree(db.queryForObject(
                "select cast(payload as char) from outbox where event_type = 'analysis_result'", String.class));
        assertTrue(event.path("score").isNull());
        assertEquals(0, event.path("successfulSeqs").size());
        assertEquals(1, event.path("failedSeqs").get(0).asLong());
        assertEquals(4, event.path("failures").get(0).path("attempts").asInt());

        var controller = new EventsController(new SseHub(3, 10), db, mock(CallAuth.class), 1, json);
        var state = controller.state(CALL, mock(jakarta.servlet.http.HttpServletRequest.class));
        assertNull(state.get("current_score"));
        assertEquals("failed", ((tools.jackson.databind.JsonNode) state.get("analysis_result")).path("analysis_status").asString());
    }

    @Test
    void failedAnalysisCannotEraseKnownRiskButCanRaiseIt() {
        accept(CALL, 1, "risk");
        apply(lease(), new AnalysisResponse(90, AnalysisResponse.WARN, "stop", "risk", List.of(1L), null));
        for (Integer score : new Integer[]{null, 40, 100}) {
            accept(CALL, score == null ? 2 : score, "new");
            var lease = lease();
            apply(lease, failed(score, List.of(lease.coveredTo())));
            assertEquals(score != null && score == 100 ? 100 : 90, count("select current_score from call_state"));
            assertEquals(score != null && score == 100 ? 100 : 90, count("select historical_peak from call_state"));
            assertEquals(2, count("select alert_level from call_state"));
        }
    }

    @Test
    void onlySuccessfulSeqsAreCoveredAndNextJobUsesFullHistoryAndLatestState() throws Exception {
        for (int i = 1; i <= 10; i++) accept(CALL, i, "context");
        runOne();
        for (int i = 11; i <= 14; i++) accept(CALL, i, "new");
        apply(lease(), failed(null, List.of(12L)));
        assertEquals(11, analyzedTo(CALL));
        assertEquals(List.of(12L), unanalyzed(CALL));
        var payload = json.readTree(db.queryForObject("""
                select cast(payload as char) from outbox where event_type = 'analysis_result'
                order by event_seq desc limit 1""", String.class));
        assertEquals(List.of(11L, 13L, 14L), json.convertValue(payload.get("successfulSeqs"),
                new tools.jackson.core.type.TypeReference<List<Long>>() {}));
        accept(CALL, 15, "next");
        var lease = lease();
        var request = jobs.snapshot(lease);
        assertEquals(12, lease.coveredFrom());
        assertEquals(11, request.context().size(), "full history, not the previous six lines");
        assertEquals(1, request.context().getFirst().seq());
        assertEquals(15, request.turns().getLast().seq());
        assertTrue(request.state().path("agent").path("failed").asBoolean());
        apply(lease, new AnalysisResponse(10, AnalysisResponse.OBSERVE, null, null, List.of(), null));
        assertEquals(15, analyzedTo(CALL));
        assertEquals(List.of(), unanalyzed(CALL));
    }

    @Test
    void failedOlderSeqRevokesEarlierCoverageWithoutErasingOtherSuccesses() throws Exception {
        for (int i = 1; i <= 5; i++) accept(CALL, i, "context");
        runOne();
        accept(CALL, 6, "new");
        apply(lease(), failed(null, List.of(3L)));
        assertEquals(2, analyzedTo(CALL));
        assertEquals(List.of(3L), unanalyzed(CALL));
    }

    @Test
    void progressCarriesIdentityAndRejectsExpiredOrFinishedAttempts() throws Exception {
        accept(CALL, 1, "new");
        var lease = lease();
        var event = json.readTree("{\"status\":\"analyzing\",\"stage\":\"llm\",\"attempt\":2,\"seqs\":[1]}");
        progress.publish(lease, event);
        var payload = json.readTree(db.queryForObject(
                "select cast(payload as char) from outbox where event_type = 'analysis_progress'", String.class));
        assertEquals(CALL, payload.path("callId").asString());
        assertEquals(lease.jobId(), payload.path("jobId").asLong());
        assertEquals(lease.attempt(), payload.path("attempt").asInt());
        assertEquals(1, payload.path("coveredFrom").asLong());
        assertEquals(1, payload.path("coveredTo").asLong());
        assertEquals(2, payload.path("progress").path("attempt").asInt());
        expireLeases();
        progress.publish(lease, event);
        assertEquals(1, count("select count(*) from outbox where event_type = 'analysis_progress'"));
        jobs.recoverExpired();
        var replacement = lease();
        progress.publish(lease, event);
        apply(replacement, analyze(replacement));
        progress.publish(replacement, event);
        assertEquals(1, count("select count(*) from outbox where event_type = 'analysis_progress'"));
    }
}
