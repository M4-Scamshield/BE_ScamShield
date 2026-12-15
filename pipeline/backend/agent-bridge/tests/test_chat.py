"""Use the actual offline Supervisor to verify chat-only, mixed input and state migration."""
import json
import sys
from copy import deepcopy
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import server
from scamshield.graph import build_pipeline, build_supervisor_pipeline, SupervisorPipeline
from scamshield.agents.call_agent import CallPipeline, OfflineAnalyst, OfflineDetector
from scamshield.agents.supervisor import OfflineSupervisor
from scamshield.agents.url_agent import OfflineURLAnalyst, failed_number
from scamshield.state import URLToolResult


def speech(seq, text="hello"):
    return {"seq": seq, "kind": "SPEECH", "trackId": "p1", "text": text}


def chat(seq, message_id="m1", text="https://example.com"):
    return {"seq": seq, "kind": "CHAT", "trackId": "p2", "messageId": message_id, "text": text}


def request(turns, context=None, state=None):
    return {"turns": turns, "context": context or [], "state": state,
            "chat": [{"id": t["trackId"] + ":" + t["messageId"], "seq": t["seq"], "text": t["text"]}
                     for t in turns if t["kind"] == "CHAT"]}


def bridge():
    return server.SupervisorBridge(build_supervisor_pipeline(offline=True))


def test_url_only_chat_preserves_message_identity_and_is_not_a_safe_verdict():
    code, result = bridge().analyze(request([chat(1)]))
    assert code == 200
    assert result["analysis_status"] == "completed"
    assert result["call_analyzed"] is False
    assert result["score"] is None and result["action"] is None
    assert result["newState"]["agent"]["line_refs"] == []
    assert result["newState"]["transcript"] == []
    item = result["url_analyses"][0]
    assert (item["messageId"], item["senderId"], item["seq"]) == ("m1", "p2", 1)
    assert item["judgment"] == "unknown" and item["tool"]["is_mock"] is True
    fixture = Path(__file__).resolve().parents[1] / "contract/response_url_chat.json"
    assert result == json.loads(fixture.read_text(encoding="utf-8"))


def test_chat_without_turns_is_valid_and_completed_chat_is_not_queried_again():
    req = request([chat(1)])
    req["turns"] = []
    service = bridge()
    code, first = service.analyze(req)
    assert code == 200
    req["state"] = json.loads(json.dumps(first["newState"]))
    code, second = service.analyze(req)
    assert code == 200 and second["url_analyses"] == []


def test_url_only_chat_does_not_corrupt_next_speech_history_or_numbering():
    service = bridge()
    _, first = service.analyze(request([chat(1)]))
    _, second = service.analyze(request([speech(2)], [chat(1)], first["newState"]))
    assert second["analysis_status"] == "completed"
    assert [ref["seq"] for ref in second["newState"]["agent"]["line_refs"]] == [2]
    _, third = service.analyze(request([speech(3)], [chat(1), speech(2)], second["newState"]))
    assert third["analysis_status"] == "completed"
    assert [ref["seq"] for ref in third["newState"]["agent"]["line_refs"]] == [2, 3]


def test_existing_call_state_migrates_and_mixed_chat_remains_in_next_history():
    _, old = server.Bridge(build_pipeline(offline=True)).analyze(request([speech(1)]))
    mixed = [speech(2), chat(3, text="송금하세요 https://example.com")]
    code, result = bridge().analyze(request(mixed, [speech(1)], deepcopy(old["newState"])))
    assert code == 200 and result["call_analyzed"]
    assert [ref["seq"] for ref in result["newState"]["agent"]["line_refs"]] == [1, 2, 3]
    assert result["newState"]["transcript"][-1] == "[사용자 입력] 송금하세요 https://example.com"
    _, next_result = bridge().analyze(request([speech(4)], [speech(1)] + mixed, result["newState"]))
    assert next_result["analysis_status"] == "completed"
    assert [ref["seq"] for ref in next_result["newState"]["agent"]["line_refs"]] == [1, 2, 3, 4]


def test_lookup_failure_is_not_reported_as_completed_and_can_retry():
    class Lookup:
        fail = True
        def check(self, url):
            return URLToolResult(status="error" if self.fail else "not_found", detail="test", is_mock=True)
    lookup = Lookup()
    service = server.SupervisorBridge(SupervisorPipeline(build_pipeline(offline=True), OfflineSupervisor(), OfflineURLAnalyst(lookup)))
    events = []
    req = request([chat(1)])
    code, first = service.analyze(req, on_progress=events.append)
    assert code == 200 and first["analysis_status"] == "failed"
    assert first["failures"][-1]["seqs"] == [1]
    assert events[-1].status == "failed"
    assert not any(event.status == "completed" for event in events)
    lookup.fail = False
    req["state"] = first["newState"]
    _, second = service.analyze(req)
    assert second["analysis_status"] == "completed"


def test_failed_speech_is_not_consumed_again_when_url_chat_arrives():
    class Detector:
        fail = True
        windows = []
        def detect_states(self, lines, n_new):
            self.windows.append((list(lines), n_new))
            if self.fail:
                raise RuntimeError("test outage")
            return OfflineDetector().detect_states(lines, n_new)
    detector = Detector()
    service = server.SupervisorBridge(SupervisorPipeline(
        CallPipeline(detector, OfflineAnalyst(), retry_wait=lambda _: None), OfflineSupervisor(), OfflineURLAnalyst()))
    _, first = service.analyze(request([speech(1)]))
    assert first["analysis_status"] == "failed"
    detector.fail = False
    _, second = service.analyze(request([speech(1), chat(2), speech(3)], state=first["newState"]))
    # The mixed call route appends the new chat and new speech, not failed speech 1 again.
    assert detector.windows[-1][1] == 2
    assert second["analysis_status"] == "failed"
    assert [r["seq"] for r in second["newState"]["agent"]["line_refs"]] == [1, 2, 3]


def test_risky_number_only_chat_returns_lookup_and_raises_call_score():
    code, result = bridge().analyze(request([chat(1, text="111-222-3333-4444 010-0000-1111")]))
    assert code == 200 and result["analysis_status"] == "completed"
    # 위험 계좌(F1)·전화번호(F3)는 통화 상태에 들어가 점수가 된다.
    assert result["call_analyzed"] is True and result["score"] == 80
    assert result["action"] == "WARN" and result["evidenceSeqs"] == [1]
    assert result["url_analyses"] == []
    items = {(i["type"], i["value"]): i for i in result["lookup_analyses"]}
    assert set(items) == {("account", "11122233334444"), ("phone", "01000001111")}
    for item in items.values():
        assert (item["messageId"], item["senderId"], item["seq"]) == ("m1", "p2", 1)
        assert item["judgment"] == "risky" and item["tool"]["is_mock"] is True
    fixture = Path(__file__).resolve().parents[1] / "contract/response_lookup_chat.json"
    # newState에는 판단 시각(judged_at)이 들어가 매번 달라지므로 계약 비교에서 뺀다.
    assert {k: v for k, v in result.items() if k != "newState"} == json.loads(fixture.read_text(encoding="utf-8"))


def test_unknown_number_only_chat_keeps_call_score():
    code, result = bridge().analyze(request([chat(1, text="02-123-4567")]))
    assert code == 200 and result["call_analyzed"] is False and result["score"] is None
    assert [i["judgment"] for i in result["lookup_analyses"]] == ["unknown"]


def test_plain_chat_is_call_analyzed_without_lookups():
    code, result = bridge().analyze(request([chat(1, text="지금 바로 송금하세요")]))
    assert code == 200 and result["call_analyzed"] is True
    assert result["lookup_analyses"] == [] and result["url_analyses"] == []


def test_number_lookup_failure_is_reported_as_failed_lookup():
    class Analyst(OfflineURLAnalyst):
        def analyze_number(self, kind, value):
            return failed_number(kind, value)
    service = server.SupervisorBridge(SupervisorPipeline(build_pipeline(offline=True), OfflineSupervisor(), Analyst()))
    _, result = service.analyze(request([chat(1, text="111-222-3333-4444")]))
    assert result["analysis_status"] == "failed"
    assert result["lookup_analyses"][0]["judgment"] == "error"
    assert result["failures"][-1] == {"stage": "lookup", "code": "LOOKUP_FAILED", "state": None, "attempts": 1, "seqs": [1]}
