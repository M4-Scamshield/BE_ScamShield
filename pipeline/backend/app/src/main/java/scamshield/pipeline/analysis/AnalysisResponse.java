package scamshield.pipeline.analysis;

import tools.jackson.databind.JsonNode;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * AI 응답 (계약 ②). action = OBSERVE | ACQUIRE | VERIFY | WARN (이름은 AI 합의 전).
 * message = 사용자 안내, reason = 탐지 근거(의심일 때만, 없으면 null).
 * findings = 위험으로 판정된 수법 하나하나(먼저 잡힌 순서). 없으면 빈 목록. 점수는 이 수법들의 점수 합에서 온다.
 * status·score는 판단 실패 시 null이다. analysis_status·failures는 위험 판정과 별도로 보존한다.
 * context_seqs는 직접 위험 근거와 구분되는 보조 맥락이다.
 * newState 는 실패 내역을 포함해 다음 호출에 그대로 돌려줄 상태. null 이면 상태를 바꾸지 않는다.
 * 응답 예시는 backend/agent-bridge/contract/*.json (AgentContractTest 가 이 record 로 읽는다).
 */
public record AnalysisResponse(
        Integer score,
        String action,
        String message,
        String reason,
        List<Long> evidenceSeqs,
        List<Finding> findings,
        JsonNode newState,
        String status,
        @JsonProperty("analysis_status") String analysisStatus,
        List<Failure> failures,
        @JsonProperty("context_seqs") List<Long> contextSeqs) {

    public static final String OBSERVE = "OBSERVE";
    public static final String ACQUIRE = "ACQUIRE";
    public static final String VERIFY = "VERIFY";
    public static final String WARN = "WARN";

    public AnalysisResponse {
        findings = findings == null ? List.of() : List.copyOf(findings);
        evidenceSeqs = evidenceSeqs == null ? List.of() : List.copyOf(evidenceSeqs);
        failures = failures == null ? List.of() : List.copyOf(failures);
        contextSeqs = contextSeqs == null ? List.of() : List.copyOf(contextSeqs);
        analysisStatus = analysisStatus == null ? "completed" : analysisStatus;
        if (!List.of("completed", "failed").contains(analysisStatus))
            throw new IllegalArgumentException("Unknown analysis_status");
        if (!failures.isEmpty() || score == null) analysisStatus = "failed";
        if (score != null && (score < 0 || score > 100)) throw new IllegalArgumentException("Invalid score");
    }

    public boolean completed() { return "completed".equals(analysisStatus); }

    public static AnalysisResponse failed(AnalysisRequest request) {
        return new AnalysisResponse(null, null, null, null, List.of(), List.of(), null, null, "failed",
                List.of(new Failure("bridge", "REQUEST_FAILED", null, 1,
                        request.turns().stream().map(AnalysisRequest.Turn::seq).toList())), List.of());
    }

    public record Failure(String stage, String code, String state, int attempts, List<Long> seqs) {
        public Failure { seqs = seqs == null ? List.of() : List.copyOf(seqs); }
    }

    public AnalysisResponse(Integer score, String action, String message, String reason, List<Long> evidenceSeqs,
                            List<Finding> findings, JsonNode newState) {
        this(score, action, message, reason, evidenceSeqs, findings, newState, null, "completed", List.of(), List.of());
    }

    /** 수법 목록이 없는 응답(가짜 분석기·테스트). */
    public AnalysisResponse(Integer score, String action, String message, String reason, List<Long> evidenceSeqs,
                            JsonNode newState) {
        this(score, action, message, reason, evidenceSeqs, List.of(), newState);
    }

    /**
     * 위험으로 판정된 수법 하나. code = agent 상태 코드(F1~F6), name = 수법 이름, points = 점수 몫,
     * reason = 이 수법의 근거, message = 이 수법의 대응 안내, evidenceSeqs = 이 수법이 잡힌 줄.
     */
    public record Finding(String code, String name, int points, String reason, String message, List<Long> evidenceSeqs,
                          @JsonProperty("context_seqs") List<Long> contextSeqs) {
        public Finding {
            evidenceSeqs = evidenceSeqs == null ? List.of() : List.copyOf(evidenceSeqs);
            contextSeqs = contextSeqs == null ? List.of() : List.copyOf(contextSeqs);
        }
        public Finding(String code, String name, int points, String reason, String message, List<Long> evidenceSeqs) {
            this(code, name, points, reason, message, evidenceSeqs, List.of());
        }
    }
}
