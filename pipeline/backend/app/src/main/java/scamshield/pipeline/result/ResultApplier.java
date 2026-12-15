package scamshield.pipeline.result;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import scamshield.pipeline.analysis.AnalysisRequest;
import scamshield.pipeline.analysis.AnalysisResponse;
import scamshield.pipeline.analysis.Lease;

/**
 * T3 채택 트랜잭션. 결과 저장 + 세 갈래 반영 + Agent 상태 CAS + 경고·행동 + outbox 를 한 번에 커밋한다.
 *
 *  1) 토큰 확인: 이 시도가 아직 임대 주인인가 (회수된 늦은 시도는 버린다)
 *  2) 현재 점수: 이 결과가 덮은 끝(to)이 지금 점수의 끝보다 뒤일 때만 바꾼다 (더 넓게 본 쪽이 이긴다)
 *  3) 성공 seq만 구간 기록, 실패 seq는 제외 → analyzedTo = 빈틈없이 성공한 끝
 *  4) 경고: 이력 기준. 늦게 와도 올린다 (한 번 위험은 위험). 단계는 내려가지 않는다
 *     이미 WARN 인데 WARN 결과의 점수가 지금까지 최고점보다 높거나, 직전에 알린 경고에 없던 수법이 잡히면
 *     warning 으로 다시 알린다 (점수가 100 에 닿았거나 '주의' 몫이 줄어 점수가 안 올라도 새 수법은 알린다.
 *     단계는 그대로라 alert 표에는 남기지 않는다). 경고 payload 에는 수법별 목록(findings)이 실린다
 *  5) Agent 상태: state_version CAS. 성공했을 때만 newState 적용 + ACQUIRE/VERIFY 행동 발행
 *     (직전 행동과 action·message 가 같으면 발행하지 않는다)
 */
@Service
public class ResultApplier {

    private static final Logger log = LoggerFactory.getLogger(ResultApplier.class);
    static final int SUSPECT = 40;
    static final int WARN = 70;

    private final JdbcTemplate db;
    private final ObjectMapper json;

    public ResultApplier(JdbcTemplate db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    @Transactional
    public void apply(Lease l, AnalysisRequest req, AnalysisResponse res, Instant agentStarted, Instant agentFinished) {
        List<Long> mine = db.queryForList("""
                select job_id from analysis_job where job_id = ? and owner_token = ? and state = 'LEASED'
                for update""", Long.class, l.jobId(), l.token());
        if (mine.isEmpty()) {
            log.info("늦은 결과 버림 job={} attempt={}", l.jobId(), l.attempt());
            return;
        }
        Map<String, Object> cs = db.queryForMap("select * from call_state where call_id = ? for update", l.callId());
        long currentCoveredTo = ((Number) cs.get("current_covered_to")).longValue();
        int peak = ((Number) cs.get("historical_peak")).intValue();
        int alertLevel = ((Number) cs.get("alert_level")).intValue();
        long eventSeq = ((Number) cs.get("last_event_seq")).longValue();

        boolean hasScore = res.score() != null && (res.completed() || AnalysisResponse.WARN.equals(res.action()));
        Number currentScore = (Number) cs.get("current_score");
        boolean adoptCurrent = hasScore && l.coveredTo() > currentCoveredTo
                && (res.completed() || currentScore == null || res.score() > currentScore.intValue());
        boolean stateApplied = res.newState() == null || db.update("""
                update agent_state set state = cast(? as json), state_version = state_version + 1, updated_at = now(6)
                where call_id = ? and state_version = ?""",
                write(res.newState()), l.callId(), l.baseStateVersion()) == 1;

        List<Long> evidence = res.evidenceSeqs() == null ? List.of() : res.evidenceSeqs();
        db.update("""
                insert into analysis_result(job_id, attempt, attempt_token, covered_from_seq, covered_to_seq, score,
                    action, message, reason, evidence_seqs, adopted_current, state_applied, agent_started_at, agent_finished_at,
                    status, analysis_status, failures, context_seqs, findings, url_analyses, lookup_analyses, call_analyzed, trace)
                values (?,?,?,?,?,?,?,?,?,cast(? as json),?,?,?,?,?,?,cast(? as json),cast(? as json),cast(? as json),cast(? as json),cast(? as json),?,cast(? as json))""",
                l.jobId(), l.attempt(), l.token(), l.coveredFrom(), l.coveredTo(), res.score(), res.action(),
                res.message(), res.reason(), write(evidence), adoptCurrent, stateApplied,
                Timestamp.from(agentStarted), Timestamp.from(agentFinished), res.status(), res.analysisStatus(),
                write(res.failures()), write(res.contextSeqs()), write(res.findings()), write(res.urlAnalyses()), write(res.lookupAnalyses()),
                res.callAnalyzed(), res.trace() == null ? null : write(res.trace()));
        // last_insert_id() 는 연결 단위라 같은 트랜잭션(같은 연결) 안에서 안전하다
        Long resultId = db.queryForObject("select last_insert_id()", Long.class);

        Set<Long> failedSeqs = res.failures().stream().flatMap(f -> f.seqs().stream()).collect(Collectors.toSet());
        boolean unknownFailure = !res.completed() && (res.failures().isEmpty()
                || res.failures().stream().anyMatch(f -> f.seqs().isEmpty()));
        List<Long> successfulSeqs = req.turns().stream().map(AnalysisRequest.Turn::seq)
                .filter(seq -> !unknownFailure && !failedSeqs.contains(seq)).sorted().toList();
        if (unknownFailure) req.turns().forEach(t -> failedSeqs.add(t.seq()));
        recordCoverage(l.callId(), resultId, successfulSeqs, failedSeqs);
        long analyzedTo = Coverage.analyzedTo(db, l.callId());

        int level = hasScore ? Math.max(levelOf(res.score()), AnalysisResponse.WARN.equals(res.action()) ? 2 : 0) : 0;
        db.update("""
                update call_state set analyzed_to = ?, historical_peak = ?,
                    current_score = case when ? then ? else current_score end,
                    risk_status = case when ? then ? else risk_status end,
                    current_covered_to = case when ? then ? else current_covered_to end,
                    accepted_analysis_revision = case when ? then ? else accepted_analysis_revision end
                where call_id = ?""",
                analyzedTo, hasScore ? Math.max(peak, res.score()) : peak,
                adoptCurrent, res.score(), adoptCurrent, res.status(),
                adoptCurrent, l.coveredTo(), adoptCurrent, l.coveredTo(), l.callId());

        if (level > alertLevel) {
            eventSeq++;
            db.update("""
                    insert into alert(call_id, event_seq, result_id, level, score, evidence_seqs)
                    values (?,?,?,?,?,cast(? as json))""",
                    l.callId(), eventSeq, resultId, level, res.score(), write(evidence));
            outbox(l.callId(), eventSeq, "alert", payload(
                    "eventSeq", eventSeq, "level", level == 2 ? "WARN" : "SUSPECT", "score", res.score(),
                    "message", res.message(), "reason", res.reason(), "evidenceSeqs", evidence,
                    "findings", res.findings(), "context_seqs", res.contextSeqs(), "coveredTo", l.coveredTo()));
            db.update("update call_state set alert_level = ? where call_id = ?", level, l.callId());
        } else if (hasScore && alertLevel == 2 && AnalysisResponse.WARN.equals(res.action())
                && (res.score() > peak || hasNewFinding(l.callId(), res))) {
            eventSeq++;
            outbox(l.callId(), eventSeq, "warning", payload(
                    "eventSeq", eventSeq, "level", "WARN", "score", res.score(),
                    "message", res.message(), "reason", res.reason(), "evidenceSeqs", evidence,
                    "findings", res.findings(), "context_seqs", res.contextSeqs(), "coveredTo", l.coveredTo()));
        }

        boolean visible = AnalysisResponse.ACQUIRE.equals(res.action()) || AnalysisResponse.VERIFY.equals(res.action());
        if (visible && res.completed() && stateApplied && !sameAsLastAction(l.callId(), res)) {
            eventSeq++;
            db.update("insert into agent_action(call_id, event_seq, result_id, action, message) values (?,?,?,?,?)",
                    l.callId(), eventSeq, resultId, res.action(), res.message());
            outbox(l.callId(), eventSeq, "action", payload(
                    "eventSeq", eventSeq, "action", res.action(), "message", res.message(), "coveredTo", l.coveredTo()));
        }

        eventSeq++;
        outbox(l.callId(), eventSeq, "analysis_result", payload(
                "eventSeq", eventSeq, "callId", l.callId(), "jobId", l.jobId(), "attempt", l.attempt(),
                "stateVersion", req.stateVersion(), "coveredFrom", l.coveredFrom(), "coveredTo", l.coveredTo(),
                "analysis_status", res.analysisStatus(), "status", res.status(), "score", res.score(),
                "action", res.action(), "message", res.message(), "reason", res.reason(),
                "failures", res.failures(), "context_seqs", res.contextSeqs(), "evidenceSeqs", evidence,
                "findings", res.findings(), "url_analyses", res.urlAnalyses(), "lookup_analyses", res.lookupAnalyses(),
                "call_analyzed", res.callAnalyzed(), "trace", res.trace(), "successfulSeqs", successfulSeqs,
                "failedSeqs", failedSeqs.stream().sorted().toList(), "analyzedTo", analyzedTo,
                "adoptedCurrent", adoptCurrent, "stateApplied", stateApplied));
        db.update("update call_state set last_event_seq = ? where call_id = ?", eventSeq, l.callId());
        db.update("""
                update analysis_job set state = ?, done_at = now(6), lease_until = null
                where job_id = ?""", res.completed() ? "DONE" : "FAILED", l.jobId());
    }

    /** Revoke failed seqs even if an earlier deferred judgment had marked them covered. */
    private void recordCoverage(String callId, long resultId, List<Long> successful, Set<Long> failed) {
        if (!failed.isEmpty()) {
            var segments = db.query("select from_seq, to_seq, result_id from analyzed_segment where call_id = ?",
                    (rs, i) -> new long[]{rs.getLong(1), rs.getLong(2), rs.getLong(3)}, callId);
            for (long[] segment : segments) {
                List<Long> holes = failed.stream().filter(s -> s >= segment[0] && s <= segment[1]).sorted().toList();
                if (holes.isEmpty()) continue;
                db.update("delete from analyzed_segment where call_id = ? and from_seq = ? and to_seq = ?",
                        callId, segment[0], segment[1]);
                long start = segment[0];
                for (long hole : holes) {
                    if (start < hole) segment(callId, start, hole - 1, segment[2]);
                    start = hole + 1;
                }
                if (start <= segment[1]) segment(callId, start, segment[1], segment[2]);
            }
        }
        long start = -1, end = -1;
        for (long seq : successful) {
            if (start != -1 && seq != end + 1) {
                segment(callId, start, end, resultId);
                start = -1;
            }
            if (start == -1) start = seq;
            end = seq;
        }
        if (start != -1) segment(callId, start, end, resultId);
    }

    private void segment(String callId, long from, long to, long resultId) {
        db.update("insert into analyzed_segment values (?,?,?,?) on duplicate key update result_id = result_id",
                callId, from, to, resultId);
    }

    /** 직전에 알린 경고(alert·warning)의 수법 목록에 없는 수법이 이번 결과에 있는가. */
    private boolean hasNewFinding(String callId, AnalysisResponse res) {
        if (res.findings().isEmpty()) return false;
        List<String> last = db.queryForList("""
                select cast(payload as char) from outbox
                where call_id = ? and event_type in ('alert', 'warning') order by event_seq desc limit 1""",
                String.class, callId);
        Set<String> told = last.isEmpty() ? Set.of() : codes(last.get(0));
        return res.findings().stream().anyMatch(f -> !told.contains(f.code()));
    }

    private Set<String> codes(String payload) {
        JsonNode findings = json.readTree(payload).path("findings");
        return findings.valueStream().map(f -> f.path("code").asString()).collect(Collectors.toSet());
    }

    /** Agent 가 같은 판단을 되풀이해도 화면에는 한 번만. 결과는 analysis_result 에 그대로 남는다. */
    private boolean sameAsLastAction(String callId, AnalysisResponse res) {
        List<Map<String, Object>> last = db.queryForList(
                "select action, message from agent_action where call_id = ? order by event_seq desc limit 1", callId);
        return !last.isEmpty() && res.action().equals(last.get(0).get("action"))
                && Objects.equals(res.message(), last.get(0).get("message"));
    }

    static int levelOf(int score) {
        return score >= WARN ? 2 : score >= SUSPECT ? 1 : 0;
    }

    private void outbox(String callId, long eventSeq, String type, Map<String, Object> payload) {
        db.update("insert into outbox(call_id, event_seq, event_type, payload) values (?,?,?,cast(? as json))",
                callId, eventSeq, type, write(payload));
    }

    private static Map<String, Object> payload(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    private String write(Object o) {
        try { return json.writeValueAsString(o); } catch (JacksonException e) { throw new IllegalStateException(e); }
    }
}
