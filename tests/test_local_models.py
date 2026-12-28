"""Narration that keeps code inside the developer's sandbox."""

import io
import json
import sys
import threading
import urllib.error
from http.server import BaseHTTPRequestHandler, HTTPServer

import pytest

from codewalk.mcp import MCPServer
from codewalk.model import Step
from codewalk.narrator import (
    ClientNarrator,
    NarrationContext,
    OpenAICompatibleNarrator,
    RuleNarrator,
    describe_failure,
    make_narrator,
    parse_decision,
)
from codewalk.server import Server

from conftest import EXAMPLES


def ctx(depth=0):
    step = Step(index=0, kind="step", function="f", line=3, code="total = add(a, b)", depth=depth)
    return NarrationContext(step=step, source=">> 3 total = add(a, b)")


@pytest.fixture
def fake_llm():
    """A local OpenAI-compatible endpoint that records what it was sent."""
    seen = []

    class Handler(BaseHTTPRequestHandler):
        def do_POST(self):  # noqa: N802
            body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            seen.append({"path": self.path, "auth": self.headers.get("Authorization"), "body": body})
            answer = {"narration": "Adds the two prices.", "action": "step_over", "risk": ""}
            payload = json.dumps({"choices": [{"message": {"content": "```json\n" + json.dumps(answer) + "\n```"}}]})
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(payload.encode())

        def log_message(self, *args):
            pass

    httpd = HTTPServer(("127.0.0.1", 0), Handler)
    thread = threading.Thread(target=httpd.serve_forever, daemon=True)
    thread.start()
    yield f"http://127.0.0.1:{httpd.server_port}/v1", seen
    httpd.shutdown()


def test_auto_never_picks_a_hosted_provider(monkeypatch):
    monkeypatch.setenv("ANTHROPIC_API_KEY", "sk-test")
    monkeypatch.delenv("CODEWALK_LLM_BASE_URL", raising=False)
    assert isinstance(make_narrator("auto"), RuleNarrator)


def test_auto_uses_configured_local_endpoint(monkeypatch):
    monkeypatch.delenv("CODEWALK_LLM_BASE_URL", raising=False)
    n = make_narrator("auto", settings={"base_url": "http://localhost:11434/v1", "model": "llama3.1"})
    assert isinstance(n, OpenAICompatibleNarrator) and n.model == "llama3.1"
    with pytest.raises(ValueError):
        make_narrator("openai", settings={"base_url": "http://localhost:11434/v1"})


def test_openai_compatible_narrator(fake_llm, monkeypatch):
    base_url, seen = fake_llm
    monkeypatch.setenv("MY_GATEWAY_KEY", "secret")
    n = make_narrator("openai", settings={"base_url": base_url, "model": "gw-model", "api_key_env": "MY_GATEWAY_KEY"})
    d = n.narrate(ctx())
    assert (d.narration, d.action) == ("Adds the two prices.", "step_over")
    assert seen[0]["path"] == "/v1/chat/completions"
    assert seen[0]["auth"] == "Bearer secret"
    assert seen[0]["body"]["model"] == "gw-model"
    assert "total = add(a, b)" in seen[0]["body"]["messages"][1]["content"]


def test_openai_narrator_falls_back_when_unreachable():
    n = OpenAICompatibleNarrator("http://127.0.0.1:9/v1", "m", timeout=2)
    assert "local model narration unavailable" in n.narrate(ctx()).narration


def test_failed_narration_says_why():
    body = io.BytesIO(b'{"error": {"message": "model \\"nope\\" not found, try pulling it first"}}')
    http = urllib.error.HTTPError("http://localhost/v1", 404, "Not Found", {}, body)
    assert describe_failure(http) == 'HTTP 404: model "nope" not found, try pulling it first'
    assert describe_failure(urllib.error.HTTPError("http://localhost/v1", 502, "Bad Gateway", {}, io.BytesIO(b"<html>"))) == "HTTP 502: Bad Gateway"
    assert describe_failure(urllib.error.URLError("refused")) == "URLError: refused"

    n = OpenAICompatibleNarrator("http://127.0.0.1:9/v1", "m")
    n.complete = lambda system, prompt: "I would step over this."
    assert "not the JSON it was asked for" in n.narrate(ctx()).narration


def test_anthropic_without_its_package_says_how_to_get_it(monkeypatch):
    monkeypatch.setitem(sys.modules, "anthropic", None)
    with pytest.raises(ValueError, match="pipx inject codewalk anthropic"):
        make_narrator("anthropic")


def test_start_reports_who_narrates(vip_input, monkeypatch):
    monkeypatch.delenv("CODEWALK_LLM_BASE_URL", raising=False)
    server = Server()
    params = {"target": "shop.checkout:checkout", "cwd": str(EXAMPLES), "input": vip_input}
    offline = server.dispatch("walkthrough/start", params)
    assert (offline["narrator"], offline["model"]) == ("RuleNarrator", None)
    monkeypatch.setenv("CODEWALK_LLM_BASE_URL", "http://127.0.0.1:9/v1")
    monkeypatch.setenv("CODEWALK_LLM_MODEL", "llama3.1")
    ai = server.dispatch("walkthrough/start", params)
    assert (ai["narrator"], ai["model"]) == ("OpenAICompatibleNarrator", "llama3.1")


def test_parse_decision_is_tolerant():
    assert parse_decision('Sure! {"narration": "x", "action": "step_in", "risk": ""} done', ctx()).action == "step_in"
    assert parse_decision('{"narration": "x", "action": "step_in"}', ctx(depth=9)).action == "step_over"
    assert parse_decision("no json here", ctx()) is None
    assert parse_decision('{"action": "step_in"}', ctx()) is None


def test_client_narrator_hands_the_prompt_to_the_caller():
    d = ClientNarrator().narrate(ctx())
    assert d.narration  # rule placeholder
    assert set(d.request) == {"system", "prompt", "schema"}
    assert "total = add(a, b)" in d.request["prompt"]


def test_server_client_narration_round_trip(vip_input):
    server = Server()
    sid = server.dispatch(
        "walkthrough/start",
        {"target": "shop.checkout:checkout", "cwd": str(EXAMPLES), "input": vip_input, "narrator": "client"},
    )["sessionId"]
    step = server.dispatch("walkthrough/next", {"sessionId": sid})["step"]
    assert step["narration_request"]["prompt"]
    # The IDE's model answered: its words join the history later prompts see.
    nxt = server.dispatch(
        "walkthrough/next", {"sessionId": sid, "narration": "Checks the cart is not empty.", "action": "step_over"}
    )["step"]
    assert nxt["line"] == 29
    assert "Checks the cart is not empty." in nxt["narration_request"]["prompt"]
    # Its action is the next move: stepping out of the target ends the walk.
    done = server.dispatch("walkthrough/next", {"sessionId": sid, "narration": "Starts the total.", "action": "step_out"})["step"]
    assert done["kind"] == "done" and done["result"]["value"]["amount"] == 4763


def test_mcp_server_drives_a_walkthrough(vip_input):
    mcp = MCPServer()
    init = mcp.handle({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2025-06-18"}})
    assert init["result"]["protocolVersion"] == "2025-06-18"
    assert mcp.handle({"jsonrpc": "2.0", "method": "notifications/initialized"}) is None
    names = [t["name"] for t in mcp.handle({"jsonrpc": "2.0", "id": 2, "method": "tools/list"})["result"]["tools"]]
    assert names == ["codewalk_start", "codewalk_next", "codewalk_stop"]

    def call(name, args, i=3):
        res = mcp.handle({"jsonrpc": "2.0", "id": i, "method": "tools/call", "params": {"name": name, "arguments": args}})
        return res["result"]

    first = call("codewalk_start", {"target": "shop.checkout:checkout", "cwd": str(EXAMPLES), "input": vip_input})
    text = first["content"][0]["text"]
    assert "session_id: 1" in text and "About to run" in text and "Source:" in text
    done = call("codewalk_next", {"session_id": "1", "action": "step_out", "narration": "Starts checkout."})
    assert "Walkthrough finished." in done["content"][0]["text"] and "4763" in done["content"][0]["text"]

    bad = call("codewalk_next", {"session_id": "nope"})
    assert bad["isError"] is True
