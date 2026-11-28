package scamshield.pipeline.analysis;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/** Durable progress uses the same call lock and event sequence as transcript/results. */
@Service
public class AnalysisProgressPublisher {
    private final JdbcTemplate db;
    private final ObjectMapper json;

    public AnalysisProgressPublisher(JdbcTemplate db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    @Transactional
    public void publish(Lease lease, JsonNode event) {
        var mine = db.queryForList("""
                select job_id from analysis_job
                where job_id = ? and owner_token = ? and state = 'LEASED' and lease_until > now(6)
                for update""", Long.class, lease.jobId(), lease.token());
        if (mine.isEmpty()) return;
        long seq = db.queryForObject("select last_event_seq from call_state where call_id = ? for update",
                Long.class, lease.callId()) + 1;
        ObjectNode payload = json.createObjectNode();
        payload.set("progress", event);
        payload.put("eventSeq", seq).put("callId", lease.callId()).put("jobId", lease.jobId())
                .put("attempt", lease.attempt()).put("stateVersion", lease.baseStateVersion())
                .put("coveredFrom", lease.coveredFrom()).put("coveredTo", lease.coveredTo());
        db.update("insert into outbox(call_id, event_seq, event_type, payload) values (?,?,'analysis_progress',cast(? as json))",
                lease.callId(), seq, json.writeValueAsString(payload));
        db.update("update call_state set last_event_seq = ? where call_id = ?", seq, lease.callId());
    }
}
