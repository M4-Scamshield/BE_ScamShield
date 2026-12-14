package scamshield.pipeline;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;
import scamshield.pipeline.retention.RetentionCleaner;

class RetentionTest extends PipelineTestSupport {

    static final List<String> CALL_TABLES = List.of("call_state", "utterance", "analysis_job", "agent_state",
            "outbox", "alert", "analyzed_segment");

    /** 통화 하나의 모든 시각을 과거로 돌린다. */
    void age(String callId, int days) {
        db.update("update call_state set created_at = now(6) - interval ? day where call_id = ?", days, callId);
        db.update("update utterance set intake_at = now(6) - interval ? day where call_id = ?", days, callId);
        db.update("update analysis_job set created_at = now(6) - interval ? day where call_id = ?", days, callId);
        db.update("update agent_state set updated_at = now(6) - interval ? day where call_id = ?", days, callId);
        db.update("update outbox set created_at = now(6) - interval ? day where call_id = ?", days, callId);
    }

    long rows(String callId) {
        return CALL_TABLES.stream().mapToLong(t -> count("select count(*) from " + t + " where call_id = ?", callId)).sum()
                + count("select count(*) from analysis_result r join analysis_job j on j.job_id = r.job_id where j.call_id = ?", callId);
    }

    @Test
    void deletesOnlyCallsInactiveLongerThanRetention() throws Exception {
        for (String call : List.of("old", "recent", "reused")) {
            accept(call, 1, "송금하세요");
            runOne();
            relayOnce();
        }
        age("old", 366);
        age("recent", 364);
        age("reused", 366);
        accept("reused", 2, "방금 다시 쓴 방");   // 오래된 방이라도 최근 이용이 있으면 남긴다

        assertTrue(rows("old") > 0);
        assertTrue(count("select count(*) from analysis_result r join analysis_job j on j.job_id = r.job_id where j.call_id = 'old'") > 0);

        int purged = new RetentionCleaner(db, tx, 365).purgeExpired();

        assertEquals(1, purged);
        assertEquals(0, rows("old"));
        assertTrue(rows("recent") > 0);
        assertEquals(2, count("select count(*) from utterance where call_id = 'reused'"));
    }
}
