"""Stateless HTTP adapter for the call and Supervisor chat contracts.

The request context contains the complete conversation before turns, with original
seqs. Agent state is round-tripped without interpretation. Accept application/x-ndjson
for live progress frames followed by one result (or error); JSON remains supported.
Retries belong to the agent (up to four attempts per stage), never to this bridge.
"""
import argparse
import json
import os
import sys
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from threading import Lock

# 기본값은 env 가 없을 때만 계산한다 — 컨테이너(/bridge/server.py)에는 parents[2] 가 없다
AGENT_DIR = Path(os.environ.get("AGENT_DIR") or Path(__file__).resolve().parents[2] / "team" / "scam-agent")
sys.path.insert(0, str(AGENT_DIR))

from scamshield.graph import CallPipeline, build_pipeline  # noqa: E402
from scamshield.graph import SupervisorPipeline, build_supervisor_pipeline  # noqa: E402
from scamshield.agents.url_agent import extract_numbers, extract_urls  # noqa: E402
from scamshield.state import AnalysisProgress, NewLine, PipelineError  # noqa: E402
from scamshield.tactics import POINTS, PRIORITY, STATES  # noqa: E402


def turn_text(t: dict) -> str:
    """agent 에 넘기고 newState 에 남기는 줄. 화자는 trackId(참가자 id) 로 표시한다."""
    if t.get("kind") == "CHAT":
        return f"[사용자 입력] {t['text']}"
    if t.get("kind") == "INPUT":
        return f"[사용자 입력 {t.get('inputType')}] {t['text']}"
    return f"[{t.get('trackId')}] {t['text']}"


# 파이프라인은 score 만으로도 경고 단계를 정한다(ResultApplier: 40 이상 SUSPECT, 70 이상 WARN)
NOT_DANGER_MAX_SCORE = 39


def findings(agent_state: dict | None) -> list[dict]:
    """위험으로 판정된 수법 목록. 먼저 판정된 것부터(같은 시각이면 agent 의 우선순위)."""
    handled = (agent_state or {}).get("handled") or {}
    risky = [(code, h) for code, h in handled.items() if h.get("judgment") == "risky"]
    order = {code: i for i, code in enumerate(PRIORITY)}
    risky.sort(key=lambda kv: (kv[1].get("judged_at") or 0, order.get(kv[0], len(order))))
    return [{
        "code": code,
        "name": STATES[code][0] if code in STATES else code,
        "points": POINTS[code][0] if code in POINTS else 0,
        "reason": h.get("reason") or None,
        "message": h.get("response") or None,
        "evidenceSeqs": sorted(h.get("evidence_seqs") or []),
        "context_seqs": sorted(h.get("context_seqs") or []),
    } for code, h in risky]


def _dump(item):
    return item.model_dump(mode="json") if hasattr(item, "model_dump") else item


def trace(outcome) -> list[dict]:
    """상태별 판단 기록. 점수가 오르지 않은 이유를 Jev 감지 → Haiku 호출 이유 → 보정 전후 판단 → 현재 점수 칸으로 본다.
    route·points 가 없는 예전 agent 결과면 None 으로 둔다. 원문·조회 값은 넣지 않는다."""
    states = {code: _dump(d) for code, d in (getattr(outcome, "states", None) or {}).items()}
    analyses = {a["state"]: a for a in map(_dump, getattr(outcome, "state_analyses", None) or [])}
    routing = getattr(outcome, "routing", None) or {}
    points = getattr(outcome, "points", None) or {}
    handled = (outcome.state or {}).get("handled") or {}
    failures = {f["state"]: f for f in map(_dump, outcome.failures) if f.get("state")}
    rows = []
    for code in PRIORITY:
        a, f = analyses.get(code) or {}, failures.get(code)
        rows.append({
            "code": code,
            "name": STATES[code][0],
            "jev": states.get(code),
            "route": routing.get(code),
            "judgment": a.get("judgment"),
            "modelJudgment": a.get("model_judgment"),
            "corrections": list(a.get("corrections") or []),
            "reason": a.get("reason") or None,
            "tools": [{"name": t["name"], "status": t["status"]} for t in a.get("tools") or []],
            "evidenceSeqs": sorted(a.get("evidence_seqs") or []),
            "context_seqs": sorted(a.get("context_seqs") or []),
            "current": (handled.get(code) or {}).get("judgment"),
            "points": points.get(code),
            "failure": {"stage": f["stage"], "code": f["code"], "attempts": f["attempts"]} if f else None,
        })
    return rows


def to_response(outcome) -> dict:
    """agent 결과 → 계약 ② 응답. newState 는 호출한 쪽이 채운다."""
    warn = outcome.status == "위험"
    return {
        "status": outcome.status,
        "score": None if outcome.score is None else outcome.score if warn else min(outcome.score, NOT_DANGER_MAX_SCORE),
        "action": None if outcome.status is None else "WARN" if warn else "OBSERVE",
        "analysis_status": outcome.analysis_status,
        "failures": [failure.model_dump(mode="json") if hasattr(failure, "model_dump") else failure for failure in outcome.failures],
        "context_seqs": list(outcome.context_seqs),
        "message": outcome.message,
        "reason": outcome.reason,
        "evidenceSeqs": list(outcome.evidence_seqs),
        "findings": findings(outcome.state),
        "trace": trace(outcome),
    }


class Bridge:
    def __init__(self, pipeline: CallPipeline):
        self.pipeline = pipeline

    def analyze(self, req: dict, on_progress=None) -> tuple[int, dict]:
        now = time.time()  # 발화 시각 대신 요청을 받은 시각
        turns = req.get("turns") or []
        if not turns:
            return 400, {"error": "turns 가 비어 있다"}
        state = req.get("state") or {}
        # Failed seqs can be requested again although the agent already consumed them.
        # Its line_refs describe ALL consumed lines, not just successfully analyzed lines.
        # Preserve the latest memory verbatim and rebuild that history from DB rows.
        context = req.get("context") or []
        conversation = [NewLine(seq=t["seq"], text=turn_text(t)) for t in context + turns]
        agent = state.get("agent") or {}
        consumed = len(agent["line_refs"]) if "line_refs" in agent else len(context)
        if consumed >= len(conversation):
            return 400, {"error": "no new conversation lines"}
        history, new_lines = conversation[:consumed], conversation[consumed:]
        prior = [line.text for line in history]
        lines = [line.text for line in new_lines]
        try:
            outcome = self.pipeline.analyze(history, new_lines, state.get("agent"), now, on_progress=on_progress)
        except PipelineError as exc:
            return 502, {"error": {"stage": exc.stage, "code": exc.code}}
        return 200, {**to_response(outcome), "newState": {"transcript": prior + lines, "agent": outcome.state}}


class SupervisorBridge:
    """Adapt the additive chat contract while retaining legacy call state/history.

    Rebuild only the lines actually consumed by the call agent. URL-only chat does
    not enter its line_refs, so counting all input rows would corrupt later STT.
    """
    def __init__(self, pipeline: SupervisorPipeline):
        self.pipeline = pipeline

    def analyze(self, req: dict, on_progress=None) -> tuple[int, dict]:
        turns, chat = req.get("turns") or [], req.get("chat") or []
        if not turns and not chat:
            return 400, {"error": "turns or chat must not be empty"}
        state = req.get("state") or {}
        context = req.get("context") or []
        rows = {t["seq"]: t for t in context + turns}
        # chat-only HTTP clients can omit turns. Java includes CHAT rows for coverage.
        for message in chat:
            rows.setdefault(message["seq"], {"seq": message["seq"], "kind": "CHAT", "text": message["text"]})
        agent = state.get("agent") or {}
        memory = dict(state.get("supervisor") or {})
        if agent:
            memory["call_state"] = agent
        refs = agent.get("line_refs")
        if refs is not None:
            if any(ref.get("seq") not in rows for ref in refs):
                return 400, {"error": "context must contain consumed call lines"}
            history = [NewLine(seq=ref["seq"], text=turn_text(rows[ref["seq"]])) for ref in refs]
        else:
            history = [NewLine(seq=t["seq"], text=turn_text(t)) for t in context if t.get("kind") != "CHAT"]
        consumed = {line.seq for line in history}
        new_lines = [NewLine(seq=t["seq"], text=turn_text(t)) for t in sorted(rows.values(), key=lambda t: t["seq"])
                     if t.get("kind") != "CHAT" and t["seq"] not in consumed]
        def progress(event):
            if on_progress and event.status == "analyzing":
                on_progress(event)
        try:
            outcome = self.pipeline.analyze(history, new_lines, memory or None, time.time(), chat=chat, on_progress=progress)
        except PipelineError as exc:
            return 502, {"error": {"stage": exc.stage, "code": exc.code}}
        call_state = outcome.state["call_state"]
        appended = [line.model_dump() if hasattr(line, "model_dump") else line for line in outcome.appended_lines]
        transcript = [line.text for line in history] + [line["text"] for line in appended]
        body = to_response(outcome.call) if outcome.call is not None else {
            "status": None, "score": None, "action": None, "message": None, "reason": None,
            "evidenceSeqs": [], "context_seqs": [], "findings": [], "trace": [],
        }
        analyses = [item.model_dump(mode="json") if hasattr(item, "model_dump") else item for item in outcome.url_analyses]
        by_url = {item["url"]: item for item in analyses}
        by_number = {(item["type"], item["value"]): item for item in
                     (i.model_dump(mode="json") if hasattr(i, "model_dump") else i for i in outcome.lookup_analyses)}
        lookups = []
        results, failures = [], [f.model_dump(mode="json") if hasattr(f, "model_dump") else f for f in outcome.failures]
        for message in chat:
            source = rows[message["seq"]]
            sender, _, client_id = message["id"].partition(":")
            sender = source.get("trackId") or sender
            client_id = source.get("messageId") or client_id or message["id"]
            for url in extract_urls(message["text"]):
                if url not in by_url:
                    continue  # already completed message, suppressed by agent receipts
                result = by_url[url]
                results.append({"messageId": client_id, "senderId": sender, "seq": message["seq"], **result})
                if result["judgment"] == "error":
                    failures.append({"stage": "url", "code": "LOOKUP_FAILED", "state": None, "attempts": 1,
                                     "seqs": [message["seq"]]})
            for number in extract_numbers(message["text"]):
                result = by_number.get((number["type"], number["value"]))
                if result is None:
                    continue  # already completed message, suppressed by agent receipts
                lookups.append({"messageId": client_id, "senderId": sender, "seq": message["seq"], **result})
                if result["judgment"] == "error":
                    failures.append({"stage": "lookup", "code": "LOOKUP_FAILED", "state": None, "attempts": 1,
                                     "seqs": [message["seq"]]})
        body.update({"analysis_status": "failed" if failures else outcome.analysis_status, "failures": failures,
                     "call_analyzed": outcome.call is not None, "url_analyses": results,
                     "lookup_analyses": lookups,
                     "newState": {"transcript": transcript, "agent": call_state, "supervisor": outcome.state}})
        if on_progress:
            # URL lookup failures belong to the final result too; don't emit completed early.
            # AnalysisProgress's failure schema is call-specific, so URL detail stays in result.failures.
            on_progress(AnalysisProgress(status=body["analysis_status"], seqs=sorted(t["seq"] for t in turns)))
        return 200, body


def make_handler(bridge: Bridge):
    class Handler(BaseHTTPRequestHandler):
        def do_POST(self):
            if self.path != "/analyze":
                return self._send(404, {"error": "not found"})
            t0, req = time.monotonic(), None
            streaming = False
            lock = Lock()

            def frame(kind, data, **extra):
                encoded = json.dumps({"type": kind, "data": data, **extra}, ensure_ascii=False).encode() + b"\n"
                with lock:
                    self.wfile.write(encoded)
                    self.wfile.flush()

            try:
                req = json.loads(self._body())
                if not isinstance(req, dict) or not (req.get("turns") or req.get("chat")):
                    return self._send(400, {"error": "turns or chat must not be empty"})
                streaming = "application/x-ndjson" in self.headers.get("Accept", "")
                if streaming:
                    self.send_response(200)
                    self.send_header("Content-Type", "application/x-ndjson; charset=utf-8")
                    self.send_header("Connection", "close")
                    self.end_headers()
                    self.wfile.flush()

                def progress(event):
                    frame("progress", event.model_dump(mode="json"))

                code, body = bridge.analyze(req, on_progress=progress if streaming else None)
            except (BrokenPipeError, ConnectionResetError):
                return
            except Exception as exc:
                code, body = 500, {"error": type(exc).__name__}
            err = body.get("error")
            self.log_message("analyze call=%s job=%s -> %d %s %.0fms", (req or {}).get("callId"),
                             (req or {}).get("jobId"), code,
                             body.get("action") or (err.get("code") if isinstance(err, dict) else err or ""),
                             (time.monotonic() - t0) * 1000)
            if streaming:
                try:
                    frame("result" if code == 200 else "error", body, status=code)
                except (BrokenPipeError, ConnectionResetError):
                    pass
            else:
                self._send(code, body)

        def _body(self) -> bytes:
            if self.headers.get("Transfer-Encoding", "").lower() == "chunked":
                out = b""
                while (size := int(self.rfile.readline().split(b";")[0], 16)) > 0:
                    out += self.rfile.read(size)
                    self.rfile.readline()
                self.rfile.readline()
                return out
            return self.rfile.read(int(self.headers.get("Content-Length", 0)))

        def _send(self, code: int, body: dict):
            data = json.dumps(body, ensure_ascii=False).encode()
            self.send_response(code)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def log_request(self, code="-", size="-"):
            pass  # 기본 접근 로그 대신 위의 한 줄만

    return Handler


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--offline", action="store_true", help="Jev·Haiku 대신 agent 의 오프라인 대역 (키 없이)")
    p.add_argument("--host", default="127.0.0.1")
    p.add_argument("--port", type=int, default=9000)
    a = p.parse_args()
    try:
        pipeline = build_supervisor_pipeline(offline=a.offline)
    except PipelineError as exc:  # 키 값은 찍지 않는다
        sys.exit(f"agent 설정 오류: {exc.message} (키 없이 시험하려면 --offline)")
    bridge = SupervisorBridge(pipeline)
    server = ThreadingHTTPServer((a.host, a.port), make_handler(bridge))
    mode = "offline" if a.offline else "jev+haiku"
    print(f"agent-bridge {mode} http://{a.host}:{a.port}/analyze (agent={AGENT_DIR})", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
