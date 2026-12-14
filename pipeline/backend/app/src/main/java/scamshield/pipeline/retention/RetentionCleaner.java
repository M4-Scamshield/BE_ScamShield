package scamshield.pipeline.retention;

import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import scamshield.pipeline.common.ExecutorRole;

/**
 * 개인정보 보유 기간(기본 365일)이 지난 통화의 발화 텍스트·채팅·입력·분석 결과를 지운다.
 * 같은 방 이름은 같은 통화 ID 를 계속 쓰므로, 통화의 "마지막 이용 시각"이 기간을 넘었을 때 통화째 지운다.
 */
@Component
@ExecutorRole
public class RetentionCleaner {

    private static final Logger log = LoggerFactory.getLogger(RetentionCleaner.class);

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final int days;

    public RetentionCleaner(JdbcTemplate db, TransactionTemplate tx,
                            @Value("${scamshield.retention.days}") int days) {
        this.db = db;
        this.tx = tx;
        this.days = days;
    }

    @Scheduled(fixedDelayString = "${scamshield.retention.interval-ms}")
    public void scheduled() {
        int n = purgeExpired();
        if (n > 0) log.info("보유 기간 지난 통화 {}건 삭제", n);
    }

    /** 지운 통화 수. */
    public int purgeExpired() {
        List<String> expired = db.queryForList("""
                select call_id from (
                    select call_id, created_at t from call_state
                    union all select call_id, created_at from call_session
                    union all select call_id, expires_at from call_token
                    union all select call_id, intake_at from utterance
                    union all select call_id, received_at from user_input
                    union all select call_id, received_at from chat_input
                    union all select call_id, created_at from analysis_job
                    union all select call_id, updated_at from agent_state
                    union all select call_id, created_at from outbox
                ) x
                group by call_id
                having max(t) < now(6) - interval ? day""", String.class, days);
        expired.forEach(this::purge);
        return expired.size();
    }

    private void purge(String callId) {
        tx.executeWithoutResult(s -> {
            // 분석 결과를 참조하는 표부터 지운다
            db.update("delete from analyzed_segment where call_id = ?", callId);
            db.update("delete from alert where call_id = ?", callId);
            db.update("delete from agent_action where call_id = ?", callId);
            db.update("delete r from analysis_result r join analysis_job j on j.job_id = r.job_id where j.call_id = ?", callId);
            for (String table : List.of("analysis_job", "outbox", "utterance", "user_input", "chat_input",
                    "agent_state", "call_state", "call_token", "call_session")) {
                db.update("delete from " + table + " where call_id = ?", callId);
            }
        });
    }
}
