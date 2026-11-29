package scamshield.pipeline.analysis;

import tools.jackson.databind.JsonNode;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * AI 에 보내는 요청 (계약 ②, 명세 2.2). 필드 이름은 AI 담당과 합의 전 초안(AI5).
 *
 * @param turns     이번 구간 [coveredFrom, coveredTo] 의 발화·입력
 * @param context   이번 구간 앞의 전체 대화. seq는 원래 발화·입력 번호를 유지한다
 * @param state     Agent 상태 원본. 서버는 해석하지 않고 그대로 돌려준다
 */
public record AnalysisRequest(
        String callId,
        long jobId,
        int attempt,
        long coveredFrom,
        long coveredTo,
        List<Turn> context,
        List<Turn> turns,
        JsonNode state,
        long stateVersion) {

    /** kind = SPEECH | INPUT | CHAT. CHAT의 messageId는 원래 WebRTC 채팅 ID다. */
    public record Turn(long seq, String kind, String trackId, String text, String inputType, String messageId) {
        public Turn(long seq, String kind, String trackId, String text, String inputType) {
            this(seq, kind, trackId, text, inputType, null);
        }
    }

    public record Chat(String id, long seq, String text) {}

    /** Agent IDs are namespaced by sender; seq is shared with STT and issued by the server. */
    @JsonProperty("chat")
    public List<Chat> chat() {
        return turns.stream().filter(t -> "CHAT".equals(t.kind()))
                .map(t -> new Chat(t.trackId() + ":" + t.messageId(), t.seq(), t.text())).toList();
    }
}
