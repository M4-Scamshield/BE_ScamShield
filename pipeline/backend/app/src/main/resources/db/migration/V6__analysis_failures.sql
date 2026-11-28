-- 실패는 정상/0점이 아니다. 기존 위험 상태는 실패 응답으로 덮어쓰지 않는다.
alter table analysis_result
    modify score int null,
    modify action varchar(16) null,
    add column status varchar(16) null,
    add column analysis_status varchar(16) not null default 'completed',
    add column failures json null,
    add column context_seqs json null,
    add column findings json null;

alter table call_state
    modify current_score int null default null,
    add column risk_status varchar(16) null;

-- 기존 통화 중 아직 판단을 채택한 적 없는 0점도 '모름'으로 바로잡는다.
update call_state set current_score = null
where current_covered_to = 0 and accepted_analysis_revision = 0 and historical_peak = 0;

-- 진행 이벤트는 결과와 같은 outbox/SSE 순번으로 전달·재생한다.
alter table outbox modify event_type varchar(32) not null;
