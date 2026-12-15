# scamshield-pipeline (내 파트 뼈대)

발화 수신 → Kafka → 작업 스케줄링 → Agent 호출 → 채택(정합성) → SSE.
설계·계약은 `docs/내_파트_명세.md`, 구조 그림은 `docs/diagrams/내_파트_구조.png`.

## 실행

```bash
# 1. Kafka·MySQL (포트는 127.0.0.1 에만 열린다: MySQL 53306, Kafka 59092)
cd infra && docker compose up -d

# 2. 앱 (JDK 21)
cd backend/app
export JAVA_HOME=/Library/Java/JavaVirtualMachines/jdk-21.jdk/Contents/Home
./gradlew bootRun            # 또는 ./gradlew bootJar && java -jar build/libs/scamshield-pipeline-0.1.0.jar
```

Flyway가 시작할 때 `V1__pipeline.sql`, `V2__call_session.sql`을 적용한다. 개발 페이지: http://localhost:8081/
(개발용 텍스트 입구 `/api/dev/**`는 `DEV_ENDPOINTS=true ./gradlew bootRun` 일 때만 열린다)

## 손으로 확인

통화마다 `POST /api/analysis/calls`로 callId·토큰을 받는다. 이후 요청은 `Authorization: Bearer <토큰>`
(EventSource·WebSocket 은 `?token=`). 토큰이 틀리면 401. SSE 는 통화당 8개를 넘으면 가장 오래된 연결을 닫고, 인스턴스 전체 상한(500)을 넘으면 429.

```bash
read C T < <(curl -s -XPOST localhost:8081/api/analysis/calls | python3 -c "import json,sys;d=json.load(sys.stdin);print(d['callId'],d['token'])")
A="Authorization: Bearer $T"
curl -N -H "$A" localhost:8081/api/analysis/calls/$C/events &                 # SSE
curl -XPOST localhost:8081/api/dev/calls/$C/utterances -H 'Content-Type: application/json' \
     -d '{"trackId":"caller","text":"검찰입니다 통장이 연루됐습니다"}'              # → alert WARN (DEV_ENDPOINTS)
curl -XPOST localhost:8081/api/dev/calls/$C/utterances -H 'Content-Type: application/json' \
     -d '{"trackId":"caller","text":"보내드린 링크로 앱 설치하세요"}'                # → action ACQUIRE
curl -XPOST -H "$A" localhost:8081/api/analysis/calls/$C/inputs -H 'Content-Type: application/json' \
     -d '{"inputType":"LINK","value":"http://x.invalid/a.apk","replyToEvent":2}'   # → action VERIFY
curl -H "$A" localhost:8081/api/analysis/calls/$C                              # 현재 상태
curl -N -H "$A" -H 'Last-Event-ID: 1' localhost:8081/api/analysis/calls/$C/events  # 2번부터 재생
```

## 전체채팅 수신 계약

`POST /api/analysis/calls/{callId}/chats`에 통화 토큰(`Authorization: Bearer ...`)과 아래 JSON을 보낸다.
프론트 연동 시에는 발신자가 전체채팅 한 건당 한 번 제출하고, 재시도할 때도 같은 `messageId`를 사용한다.
기존 WebRTC 채팅 전송은 그대로 유지하며, 이 API는 분석용 복사본을 받는다.

```json
{"messageId":"webrtc-message-123","senderId":"p1","text":"여기서 확인하세요 https://example.com"}
```

- `messageId`, `senderId`: 영문·숫자·`_`·`-`, 1~64자. `text`: 공백이 아닌 1~2,000자 원문.
- 모든 전체채팅을 에이전트로 보낸다. Kafka 확인 후 `202 {eventId, messageId}`다.
  URL·계좌·전화번호 추출과 통화 분석 여부(Jev 라우팅)는 에이전트가 정한다.
  잘못된 형식은 `400`, 유효한 통화 토큰이 없으면 `401`이다.
- `(callId, senderId, messageId)`가 같으면 같은 eventId다. 소비 단계에서 한 번만 저장·작업 생성한다.
  같은 ID의 원문은 불변으로 취급하며 처음 접수한 내용이 유지된다. 수정한 메시지는 새 ID를 사용한다.
- `senderId`는 클라이언트가 제공하는 식별자다. 통화 토큰은 방 접근을 확인하며 시그널링 참가자 신원과의 바인딩은 하지 않는다.
- 이 입구는 **전체채팅 전용**이다. `recipientId`가 있는 개인채팅은 `400`으로 거절한다.
  결과가 방 전체 SSE로 공유되므로 개인채팅의 분석·전달 범위는 별도 설계가 필요하다.

서버는 `chat_input`에 원문을 저장하고 STT·기존 사용자 입력과 공통 `seq`를 부여한다.
동일한 통화별 작업 임대·상태 버전 검사를 사용하며, Java → 브리지 요청의 `chat`은 다음 형태다.

```json
{"chat":[{"id":"p1:webrtc-message-123","seq":42,"text":"여기서 확인하세요 https://example.com"}]}
```

브리지는 `build_supervisor_pipeline`을 사용한다. 음성이 없는 채팅 전용 요청도 처리하며,
기존 `state.agent` 통화 기억을 Supervisor의 `call_state`로 이어받는다.
다음 요청에는 `newState` 전체를 전달한다. 서버는 이를 `agent_state`에 저장한다.
URL·번호 조회만으로 처리된 채팅은 통화 history에 임의로 추가하지 않고, 실제 `line_refs` 기준으로 복원한다.

접수 이벤트는 `chat_received`, 분석 결과는 기존 `analysis_result` SSE에 보존된다.
`url_analyses`의 `messageId`·`senderId`·`seq`로 원래 채팅을 찾고 URL별 `judgment`·`reason`·`tool`을 표시할 수 있다.
계좌·전화번호 조회 결과는 `lookup_analyses`에 같은 형태로 오며 `type`(`account`|`phone`)·`value`(숫자만)가 붙는다.
조회 결과는 채팅 옆에 따로 표시한다. 결과가 `risky`이면 에이전트가 통화 상태(계좌 F1, 전화번호·URL F3)를 위험으로 올려 `call_analyzed=true`와 다시 계산한 통화 점수·경고가 함께 온다.
`call_analyzed=false`이면 `score/status/action`은 null이고 기존 통화 위험 점수·경고는 유지된다.
조회 오류는 `failures`에 `stage=url`(번호는 `stage=lookup`), `code=LOOKUP_FAILED`, 해당 seq로 남으며 성공한 STT 구간은 유지된다.
SSE 재접속 시 `Last-Event-ID`로 URL 결과도 재생하고, 현재 상태 API는 최신 `analysis_result`를 반환한다.

**현재 에이전트의 조회 도구는 Mock이다.** `risky | unknown | error`만 반환하며 `tool.is_mock=true`를 보존한다.
`unknown`은 안전 판정이 아니다. 실제 사이트 존재 확인·평판 조회·안전/위험 배지 UI·프론트 자동 제출은 후속 작업이다.
Java 가짜 분석기(`agent.mode=fake`)는 채팅을 명시적 실패로 처리한다. 로컬 채팅 경로 시험은
`agent.mode=http`와 브리지 `--offline`을 사용한다. 키 없이도 실제 Supervisor 연결 계약을 확인할 수 있다.

## 테스트 명령

```bash
./gradlew test     # Docker 필요 — Testcontainers 가 MySQL 8.4 를 띄운다 (Kafka 는 안 씀)
# colima 면:
DOCKER_HOST=unix://$HOME/.colima/default/docker.sock TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock ./gradlew test
```

| 클래스 | 보는 것 |
|---|---|
| `CoverageTest` | 분석 중 들어온 발화가 빠지지 않는가, 구멍에서 analyzedTo 가 멈추는가, FAILED·SUPERSEDED 구간을 다음 작업이 덮는가 |
| `CrashRecoveryTest` | 접수 커밋 전·후, 임대 뒤, AI 호출 뒤, 채택 뒤에 죽어도 수렴하는가. 좀비 토큰 거절, 재전송과 중복 생성 구분 |
| `WindowTest` | 한 번에 보내는 구간이 언제 수렴하고 언제 발산하는가 |
| `AgentStateTest` | 상태 CAS, 같은 안내 반복 억제, 경고·행동 eventSeq 순번, WARN 안 점수 상승·새 수법 → warning |
| `AgentContractTest` | 다리 응답 예시(contract/*.json)를 그대로 읽는가, 근거·수법별 목록(findings)이 경고에 실리는가 |
| `UrlChatTest` | 채팅 중복 접수·공통 seq·URL 전용 결과의 점수 보존·URL 실패 시 coverage |
| `ChatControllerTest` / `ChatPublisherTest` | 토큰 확인·URL 후보·본문 제한·개인채팅 거절·재시도 eventId |

실행기·릴레이는 끄고(`scamshield.roles=none`) 단계를 직접 부른다. lease 만료는 기다리지 않고 `lease_until` 을 과거로 돌린다.

## 부하·지연 분해

```bash
python3 sql/load.py run1 30 5          # 30통화 × 화자 2 × 5발화 (DEV_ENDPOINTS=true 필요)
(echo "set @prefix='run1-%';"; cat sql/latency.sql) | docker exec -i scamshield-mysql-1 mysql -t -uscamshield -plocaldev scamshield
```

## 설정 손잡이 (`application.yml` 의 `scamshield.*`, 실행 인자로 덮어쓰기)

| 키 | 기본 | 뜻 |
|---|---|---|
| `roles` | `api,executor` | 이 프로세스가 맡을 역할 |
| `kafka.partitions` | 6 | 토픽 파티션 = 소비 스레드 수 |
| `executor.workers` | 4 | 동시에 도는 작업 수 (가상 스레드) |
| `executor.lease-seconds` / `max-attempts` | 210 / 1 | 임대 시간 / 작업 시도 한도. 에이전트 요청 전체를 반복하지 않음 |
| `agent.mode` | `fake` | `http`면 `agent.url`로 POST |
| `agent.fake.failure-rate` | 0.0 | 가짜 AI 실패 주입 |
| `agent.timeout-ms` | 180000 | 진행 이벤트를 포함한 HTTP 요청 전체 시간 한도 |
| `stt.mode` | `fake` | `rtzr`면 리턴제로 스트리밍. `.env`의 `STT_MODE`로도 켠다 |
| `stt.rtzr.keywords` | 사기 용어 7개 | 키워드 부스팅 (쉼표 구분, 한글·공백만) |
| `stt.max-sessions` | 5 | 동시 STT 세션(화자) 상한. 넘으면 업로드 WS 를 1013 으로 닫는다 |
| `stt.max-sessions-per-ip` | 5 | IP 하나의 동시 STT 세션(넘으면 1008). `STT_MAX_SESSIONS_PER_IP` |
| `stt.max-tracks-per-call` / `idle-seconds` | 5 / 30 | 통화당 화자 수(넘으면 1008, 같은 trackId 는 교체) / 음성이 안 오면 닫는 시간 |
| `access.create-per-minute` | 10 | IP 당 분당 통화 생성 수. 넘으면 429 |
| `sse.max-per-call` / `max-total` / `timeout-minutes` | 8 / 500 / 30 | SSE 연결 상한·수명 |
| `web.allowed-origins` | localhost + Discord 확장 | 업로드 WS 허용 Origin. `ALLOWED_ORIGINS` 로 덮어쓴다. 확장은 `chrome-extension://opdocepfbahoocfkahckhnbhdedkibim` |
| `dev.enabled` | false | 토큰 없는 개발용 입구. `DEV_ENDPOINTS=true` |

예: `java -jar ... --scamshield.executor.workers=16 --scamshield.agent.fake.failure-rate=0.3`

## 실제 STT (리턴제로)

`backend/app/.env` 에 키를 넣는다 (커밋 안 됨, 채팅·코드에 붙이지 않는다).

```
RTZR_CLIENT_ID=...
RTZR_CLIENT_SECRET=...
STT_MODE=rtzr
```

음성 파일로 확인 (마이크 없이):

```bash
say -v Yuna -o /tmp/a.aiff "서울중앙지검입니다. [[slnc 1500]] 안전계좌로 이체하세요." \
  && afconvert -f WAVE -d LEI16@16000 -c 1 /tmp/a.aiff /tmp/a.wav
python3 -c "import wave;w=wave.open('/tmp/a.wav');open('/tmp/a.pcm','wb').write(w.readframes(w.getnframes()))"
node tools/stream_pcm.mjs /tmp/a.pcm           # 통화 만들고 실시간 속도로 업로드 + SSE 출력
```

마이크로 확인: `http://localhost:8081/` 시험 페이지. 무료 계정은 동시 5채널(= 화자 5명).

웹 통화에서는 각 참가자가 자기 마이크만 올린다. 5명이 모두 분석을 켜면 STT 5채널을 사용한다.
리턴제로의 동시 채널 한도는 계정 전체에 적용되므로, 무료 계정으로 5인 통화를 분석하는 동안에는
같은 계정을 쓰는 다른 통화·개발 서버·Discord 확장에서 STT를 함께 사용할 여유가 없다.

## 아직 없는 것

계정 단위 제한(지금 통화 생성 제한은 IP 기준, 인스턴스 메모리), 다중 api 인스턴스 SSE 전달.

## 에이전트 분석·실패·진행 이벤트 계약

브리지는 `CallPipeline.analyze(history, new_lines, state, now, on_progress=...)`를 한 번 호출한다.
BE의 `context`는 대상 구간 앞의 **전체 대화**, `turns`는 대상 구간의 발화·사용자 입력이다.
둘 다 DB의 원래 `seq`를 유지하고 브리지에서 `NewLine`으로 변환한다. `state.agent`는 최신 저장 상태를 그대로 전달한다.
`state.transcript`는 이전 응답과의 호환을 위해 남기며, 분석 문맥은 DB에서 읽은 `context`로 구성한다.
실패 뒤에는 대상 구간에 이미 읽은 발화가 포함될 수 있으므로, 브리지는 최신 `state.agent.line_refs` 길이까지를
DB 원본에서 복원한 `history`로, 그 뒤를 `new_lines`로 전달한다. 상태를 초기화하거나 같은 발화를 중복 추가하지 않는다.

브리지 HTTP는 기존 JSON 응답과 `Accept: application/x-ndjson`을 지원한다. 스트림은 줄마다
`{"type":"progress","data":{...}}`를 즉시 flush하고, 마지막에 `result` 또는 `error` 프레임을 보낸다.
BE는 진행·결과를 기존 outbox에 저장하므로 SSE 재접속 시 `Last-Event-ID`로 재생할 수 있다.

| SSE 이벤트 | 주요 필드 |
|---|---|
| `analysis_progress` | `eventSeq`, `callId`, `jobId`, `attempt`, `stateVersion`, `coveredFrom`, `coveredTo`, `progress` |
| `analysis_result` | 같은 식별 필드와 `analysis_status`, nullable `status`·`score`·`action`, `failures`, `successfulSeqs`, `failedSeqs`, `analyzedTo`, `adoptedCurrent`, `stateApplied`, `context_seqs`, `evidenceSeqs`, `findings`, `trace`(상태 F1~F6별 Jev 감지·Haiku 호출 이유·보정 전후 판단·점수 칸. 브리지가 만들고 서버는 해석 없이 `analysis_result.trace`에 저장·전달, 없으면 null) |

`progress`는 에이전트 이벤트 원본이다. `status`는 `analyzing|completed|failed`, `stage`는 `pipeline|jev|llm`,
`state`는 수법 코드 또는 null, `attempt`는 해당 단계의 시도 번호(최대 4), `seqs`는 해당 단계의 대상 발화 번호다.
바깥 `attempt`는 BE 작업 임대 시도 번호이며, 안쪽 `progress.attempt`와 구분해야 한다.
`failures` 항목은 `{stage, code, state, attempts, seqs}`이며 원문·예외 메시지를 포함하지 않는다.
`context_seqs`는 보조 맥락 번호로 직접 위험 근거인 `evidenceSeqs`와 구분한다. 수법별 `findings`에도 포함된다.

프론트는 통화·작업·시도·대상 구간을 함께 비교하고, 같은 작업에서는 `eventSeq`가 큰 이벤트만 반영한다.
`analysis_result`를 받은 뒤 같은 작업의 진행 이벤트로 되돌아가지 않는다. 분석 완료 표시는 결과의 `successfulSeqs` 또는
연속 성공 지점인 `analyzedTo`를 기준으로 한다. `coveredTo`나 단계별 `progress` 수신만으로 완료 처리하지 않는다.
실패한 번호는 성공 구간에서 제외하고 기존 구간에 포함되어 있었다면 구간을 나누어 제거한다.

실패는 HTTP 200 결과에서도 `analysis_status=failed`로 올 수 있다. 실패 결과도 상태·실패 내역을 저장하되,
점수가 null이면 현재 위험 점수를 유지한다. 부분 실패의 위험 점수는 기존 점수를 올릴 수 있고 낮추지는 않는다.
작업은 `FAILED`로 끝내며 자동 재요청하지 않는다. 새 입력으로 생성되는 다음 작업은 미완료 구간부터 요청하되,
이미 읽은 발화는 에이전트의 대화 이력으로 유지한다. 이전 실패가 에이전트 응답에 남아 있으면 해당 발화도 계속 미완료다.
HTTP 오류·스트림 단절·시간 초과도 동일하게 실패 결과로 저장하며 점수를 0으로 대체하지 않는다.

`GET /api/analysis/calls/{callId}`는 `current_score`·`risk_status`와 마지막 `analysis_progress`·`analysis_result`를 반환한다.
마지막 진행·결과의 작업과 `eventSeq`를 비교하면 재접속 후에도 진행 상태를 복원할 수 있다.
저장 구조 변경은 Flyway `V6__analysis_failures.sql`에서 적용한다. 분석 전 점수는 null이다.

에이전트가 단계마다 최초 1회 + 추가 3회 시도한다. 기본 HTTP 180초는 Jev 4×10초,
병렬 Haiku 4×(최대 2×12초)와 재시도 대기(두 단계 합계 7초), 여유 시간을 포함한다.
임대 210초는 HTTP 전체 한도보다 길어야 하며 잘못 설정하면 시작 시 거부한다.
`max-attempts`를 늘리면 임대 만료·저장 실패 뒤 요청이 다시 실행될 수 있으므로 운영 기본값 1을 유지한다.
