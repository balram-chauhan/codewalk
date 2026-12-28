"""JSON-RPC 2.0 over stdio, one JSON object per line.

This is the whole contract between the engine and an editor plugin, so a
plugin for any IDE only has to start ``codewalk serve`` and send these:

``initialize`` -> ``{"name": "codewalk", "version": ...}``

``walkthrough/start`` params::

    {"target": "shop.checkout:checkout", "cwd": "/repo", "input": {...},
     "config": "/repo/codewalk.json", "goal": "...", "narrator": "auto",
     "stubs": [{"target": "...", "response": ...}], "python": "/repo/.venv/bin/python"}

  Java and Kotlin: ``"target": "com.acme.Checkout#checkout"`` and optionally
  ``"language": "java"``, ``"classpath": [...]``, ``"sourcePaths": [...]`` and
  ``"java": "/path/to/bin/java"``. IDE plugins pass the module's classpath so no
  build tool has to run.

  -> ``{"sessionId": "1", "narrator": "RuleNarrator", "model": null}``. ``narrator`` says who
  explains the steps, so a plugin can tell the developer when no AI is connected.

``walkthrough/next`` params ``{"sessionId": "1", "action": "step_over"}`` (action optional;
  without it the narrator's choice is used) -> ``{"step": Step}``. A step with
  ``kind == "done"`` ends the walkthrough.

  With ``"narrator": "client"`` Codewalk calls no model: each step has a
  ``narration_request`` (``system``, ``prompt``, JSON ``schema``). Answer it with your
  own model and send the answer back on the next call as
  ``{"sessionId", "narration", "risk", "action"}``; it joins the history that later
  prompts see, and its action is the next move.

``walkthrough/stop`` params ``{"sessionId": "1"}`` -> ``{}``

``shutdown`` -> ``{}``
"""

from __future__ import annotations

import itertools
import json
import threading
from typing import Any, Iterator, TextIO

from . import __version__
from .config import build_config
from .engine import Walkthrough
from .model import Boundary, Step
from .narrator import make_narrator


class _Session:
    def __init__(self, walk: Walkthrough):
        self.walk = walk
        self.steps: Iterator[Step] = walk.run()
        self.started = False


class Server:
    def __init__(self) -> None:
        self.sessions: dict[str, _Session] = {}
        self._ids = itertools.count(1)
        self.running = True

    def initialize(self, params: dict[str, Any]) -> dict[str, Any]:
        return {"name": "codewalk", "version": __version__, "protocolVersion": 1}

    def start(self, params: dict[str, Any]) -> dict[str, Any]:
        stubs = [Boundary(s["target"], s.get("mode", "stub"), s.get("response"), s.get("raises")) for s in params.get("stubs", [])]
        config = build_config(
            params["target"],
            cwd=params.get("cwd", "."),
            config_path=params.get("config"),
            input_data=params.get("input"),
            stubs=stubs,
            live=params.get("live"),
            record_to=params.get("record"),
            replay=params.get("replay"),
            goal=params.get("goal"),
            max_steps=params.get("maxSteps"),
            max_depth=params.get("maxDepth"),
            python=params.get("python"),
            language=params.get("language"),
            classpath=params.get("classpath"),
            source_paths=params.get("sourcePaths"),
            java=params.get("java"),
        )
        narrator = make_narrator(params.get("narrator", "auto"), model=params.get("model"), settings=config.narrator)
        session_id = str(next(self._ids))
        self.sessions[session_id] = _Session(Walkthrough(config, narrator))
        return {"sessionId": session_id, "narrator": type(narrator).__name__, "model": getattr(narrator, "model", None)}

    def _session(self, params: dict[str, Any]) -> _Session:
        session = self.sessions.get(str(params.get("sessionId")))
        if session is None:
            raise ValueError(f"no active walkthrough '{params.get('sessionId')}' (it may have finished)")
        return session

    def next(self, params: dict[str, Any]) -> dict[str, Any]:
        session = self._session(params)
        if session.started and params.get("narration"):
            session.walk.annotate(params["narration"], params.get("risk", ""), params.get("action"))
        elif session.started and params.get("action"):
            session.walk.override(params["action"])
        session.started = True
        try:
            step = next(session.steps)
        except StopIteration:
            self.sessions.pop(params["sessionId"], None)
            return {"step": Step(index=-1, kind="done", narration="The walkthrough was stopped.").to_dict()}
        if step.kind == "done":
            self.sessions.pop(params["sessionId"], None)
        return {"step": step.to_dict()}

    def stop(self, params: dict[str, Any]) -> dict[str, Any]:
        session = self.sessions.pop(params["sessionId"], None)
        if session is not None:
            session.walk.stop()
            session.steps.close()
        return {}

    def shutdown(self, params: dict[str, Any]) -> dict[str, Any]:
        for session_id in list(self.sessions):
            self.stop({"sessionId": session_id})
        self.running = False
        return {}

    def dispatch(self, method: str, params: dict[str, Any]) -> dict[str, Any]:
        handlers = {
            "initialize": self.initialize,
            "walkthrough/start": self.start,
            "walkthrough/next": self.next,
            "walkthrough/stop": self.stop,
            "shutdown": self.shutdown,
        }
        if method not in handlers:
            raise LookupError(method)  # the only LookupError that reaches serve()
        try:
            return handlers[method](params)
        except KeyError as exc:
            raise ValueError(f"missing parameter {exc}") from exc


def serve(inp: TextIO, out: TextIO) -> None:
    server = Server()
    lock = threading.Lock()

    def reply(message: dict[str, Any]) -> None:
        with lock:
            out.write(json.dumps(message) + "\n")
            out.flush()

    for line in inp:
        line = line.strip()
        if not line:
            continue
        try:
            msg = json.loads(line)
        except ValueError:
            reply({"jsonrpc": "2.0", "id": None, "error": {"code": -32700, "message": "parse error"}})
            continue
        msg_id = msg.get("id")
        try:
            result = server.dispatch(msg.get("method", ""), msg.get("params") or {})
            reply({"jsonrpc": "2.0", "id": msg_id, "result": result})
        except LookupError as exc:
            reply({"jsonrpc": "2.0", "id": msg_id, "error": {"code": -32601, "message": f"unknown method: {exc}"}})
        except Exception as exc:  # noqa: BLE001 - reported to the client
            reply({"jsonrpc": "2.0", "id": msg_id, "error": {"code": -32000, "message": f"{type(exc).__name__}: {exc}"}})
        if not server.running:
            break
