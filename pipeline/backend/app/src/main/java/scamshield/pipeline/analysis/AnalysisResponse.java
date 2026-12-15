package scamshield.pipeline.analysis;

import tools.jackson.databind.JsonNode;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * AI 응답 (계약 ②). action = OBSERVE | ACQUIRE | VERIFY | WARN (이름은 AI 합의 전).
 * message = 사용자 안내, reason = 탐지 근거(의심일 때만, 없으면 null).
 * findings = 위험으로 판정된 수법 하나하나(먼저 잡힌 순서). 없으면 빈 목록. 점수는 이 수법들의 점수 합에서 온다.
 * status·score는 판단 실패 또는 통화 분석 없는 URL 전용 결과에서 null이다.
 * call_analyzed=false인 URL 전용 결과는 기존 통화 점수를 갱신하지 않는다.
 * url_analyses는 메시지·발신자 ID와 seq로 원래 채팅에 연결한다. Mock 여부도 보존한다.
 * lookup_analyses는 채팅의 계좌·전화번호 조회 결과다. url_analyses처럼 원래 채팅에 연결하고 점수에는 넣지 않는다.
 * context_seqs는 직접 위험 근거와 구분되는 보조 맥락이다.
 * trace = 상태(F1~F6)별 판단 기록(Jev 감지·Haiku 호출 이유·보정 전후 판단·점수 칸). 해석하지 않고 저장·전달만 한다.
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
        @JsonProperty("context_seqs") List<Long> contextSeqs,
        @JsonProperty("url_analyses") List<UrlAnalysis> urlAnalyses,
        @JsonProperty("lookup_analyses") List<LookupAnalysis> lookupAnalyses,
        @JsonProperty("call_analyzed") Boolean callAnalyzed,
        JsonNode trace) {

    public static final String OBSERVE = "OBSERVE";
    public static final String ACQUIRE = "ACQUIRE";
    public static final String VERIFY = "VERIFY";
    public static final String WARN = "WARN";

    public AnalysisResponse {
        findings = findings == null ? List.of() : List.copyOf(findings);
        evidenceSeqs = evidenceSeqs == null ? List.of() : List.copyOf(evidenceSeqs);
        failures = failures == null ? List.of() : List.copyOf(failures);
        contextSeqs = contextSeqs == null ? List.of() : List.copyOf(contextSeqs);
        urlAnalyses = urlAnalyses == null ? List.of() : List.copyOf(urlAnalyses);
        lookupAnalyses = lookupAnalyses == null ? List.of() : List.copyOf(lookupAnalyses);
        callAnalyzed = callAnalyzed == null ? true : callAnalyzed;
        analysisStatus = analysisStatus == null ? "completed" : analysisStatus;
        if (!List.of("completed", "failed").contains(analysisStatus))
            throw new IllegalArgumentException("Unknown analysis_status");
        if (!failures.isEmpty() || (callAnalyzed && score == null)) analysisStatus = "failed";
        if (!callAnalyzed && (score != null || action != null || status != null))
            throw new IllegalArgumentException("URL-only response cannot change call risk");
        if (score != null && (score < 0 || score > 100)) throw new IllegalArgumentException("Invalid score");
    }

    public boolean completed() { return "completed".equals(analysisStatus); }

    public AnalysisResponse(Integer score, String action, String message, String reason, List<Long> evidenceSeqs,
                            List<Finding> findings, JsonNode newState, String status, String analysisStatus,
                            List<Failure> failures, List<Long> contextSeqs, List<UrlAnalysis> urlAnalyses,
                            Boolean callAnalyzed) {
        this(score, action, message, reason, evidenceSeqs, findings, newState, status, analysisStatus,
                failures, contextSeqs, urlAnalyses, List.of(), callAnalyzed, null);
    }

    public AnalysisResponse(Integer score, String action, String message, String reason, List<Long> evidenceSeqs,
                            List<Finding> findings, JsonNode newState, String status, String analysisStatus,
                            List<Failure> failures, List<Long> contextSeqs, List<UrlAnalysis> urlAnalyses,
                            List<LookupAnalysis> lookupAnalyses, Boolean callAnalyzed) {
        this(score, action, message, reason, evidenceSeqs, findings, newState, status, analysisStatus,
                failures, contextSeqs, urlAnalyses, lookupAnalyses, callAnalyzed, null);
    }

    public AnalysisResponse(Integer score, String action, String message, String reason, List<Long> evidenceSeqs,
                            List<Finding> findings, JsonNode newState, String status, String analysisStatus,
                            List<Failure> failures, List<Long> contextSeqs) {
        this(score, action, message, reason, evidenceSeqs, findings, newState, status, analysisStatus,
                failures, contextSeqs, List.of(), List.of(), true, null);
    }

    public record UrlAnalysis(String messageId, String senderId, long seq, String url, String judgment,
                              String reason, JsonNode tool) {
        public UrlAnalysis {
            if (messageId == null || senderId == null || seq < 1 || url == null
                    || !List.of("risky", "unknown", "error").contains(judgment))
                throw new IllegalArgumentException("Invalid URL analysis");
        }
    }

    public record LookupAnalysis(String messageId, String senderId, long seq, String type, String value,
                                 String judgment, String reason, JsonNode tool) {
        public LookupAnalysis {
            if (messageId == null || senderId == null || seq < 1 || value == null
                    || !List.of("account", "phone").contains(type)
                    || !List.of("risky", "unknown", "error").contains(judgment))
                throw new IllegalArgumentException("Invalid lookup analysis");
        }
    }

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
