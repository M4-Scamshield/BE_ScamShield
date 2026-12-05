-- 분석 결과마다 상태(F1~F6)별 판단 기록. 예전 결과와 기록 없는 응답은 null.
alter table analysis_result add column trace json null;
