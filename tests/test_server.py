import io
import json

from codewalk.server import Server, serve

from conftest import EXAMPLES


def test_server_session_flow(vip_input):
    server = Server()
    assert server.dispatch("initialize", {})["name"] == "codewalk"
    started = server.dispatch(
        "walkthrough/start", {"target": "shop.checkout:checkout", "cwd": str(EXAMPLES), "input": vip_input, "narrator": "rules"}
    )
    sid = started["sessionId"]
    first = server.dispatch("walkthrough/next", {"sessionId": sid})["step"]
    assert first["function"] == "checkout" and first["index"] == 0
    kinds = []
    while True:
        step = server.dispatch("walkthrough/next", {"sessionId": sid, "action": "step_over"})["step"]
        kinds.append(step["kind"])
        if step["kind"] == "done":
            break
    assert step["result"]["value"]["amount"] == 4763
    assert sid not in server.sessions


def test_server_stop_mid_walk(vip_input):
    server = Server()
    sid = server.dispatch(
        "walkthrough/start", {"target": "shop.checkout:checkout", "cwd": str(EXAMPLES), "input": vip_input, "narrator": "rules"}
    )["sessionId"]
    server.dispatch("walkthrough/next", {"sessionId": sid})
    assert server.dispatch("walkthrough/stop", {"sessionId": sid}) == {}
    assert sid not in server.sessions


def test_serve_wire_format():
    inp = io.StringIO(
        json.dumps({"jsonrpc": "2.0", "id": 1, "method": "initialize"}) + "\n"
        + "not json\n"
        + json.dumps({"jsonrpc": "2.0", "id": 2, "method": "nope"}) + "\n"
        + json.dumps({"jsonrpc": "2.0", "id": 3, "method": "shutdown"}) + "\n"
    )
    out = io.StringIO()
    serve(inp, out)
    replies = [json.loads(line) for line in out.getvalue().splitlines()]
    assert replies[0]["result"]["protocolVersion"] == 1
    assert replies[1]["error"]["code"] == -32700
    assert replies[2]["error"]["code"] == -32601
    assert replies[3] == {"jsonrpc": "2.0", "id": 3, "result": {}}
