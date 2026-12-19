"""Codewalk as an MCP server (``codewalk mcp``).

Agents such as Claude Code, Cursor, Copilot agent mode or Windsurf start this
over stdio and drive the walkthrough with the model they already run. Codewalk
itself calls no model here, so your code only goes where your agent already
sends it.

Tools: ``codewalk_start``, ``codewalk_next``, ``codewalk_stop``.
"""

from __future__ import annotations

import json
import os
from typing import Any, TextIO

from . import __version__
from .server import Server

PROTOCOL_VERSIONS = ("2025-06-18", "2025-03-26", "2024-11-05")

_HOW_TO = (
    "After each step, explain it to the user in one to three plain sentences: why the program is on this "
    "line (which branch and because of which value), what changed, and what side effects (boundary calls) "
    "would have happened. Then call codewalk_next with the action you choose: step_in for the user's own "
    "logic, step_over for plumbing, step_out when the rest of the function doesn't matter. Mention risks "
    "you see at boundaries, such as a publish before a commit or a call with no timeout."
)

TOOLS = [
    {
        "name": "codewalk_start",
        "description": (
            "Run a Python, Java or Kotlin function under a real debugger with the given input and pause on its first line. "
            "Calls listed in codewalk.json or in `stubs` (HTTP, queues, DB writes) are intercepted, so nothing "
            "real happens. Returns the first step. " + _HOW_TO
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "target": {
                    "type": "string",
                    "description": "Python: module:function, path/to/file.py:function or module:Class.method. "
                    "Java/Kotlin: com.acme.Class#method (the project must be compiled)",
                },
                "input": {
                    "description": "Arguments as {\"args\": [...], \"kwargs\": {...}}, or an object of keyword arguments. "
                    "For Java, use args: JSON is bound to the parameter types (records, beans, lists, enums...)"
                },
                "classpath": {"type": "array", "items": {"type": "string"}, "description": "Java: classpath entries, if not detected"},
                "cwd": {"type": "string", "description": "Workspace folder. Default: the server's working folder"},
                "goal": {"type": "string", "description": "What the user wants to understand"},
                "stubs": {
                    "type": "array",
                    "description": "Extra boundaries to intercept",
                    "items": {
                        "type": "object",
                        "properties": {
                            "target": {"type": "string"},
                            "response": {},
                            "raises": {"type": "string", "description": "e.g. 'TimeoutError: slow'"},
                        },
                        "required": ["target"],
                    },
                },
                "max_depth": {"type": "integer", "description": "How many calls deep to step into (default 4)"},
            },
            "required": ["target"],
        },
    },
    {
        "name": "codewalk_next",
        "description": "Advance the walkthrough by one step and return it. " + _HOW_TO,
        "inputSchema": {
            "type": "object",
            "properties": {
                "session_id": {"type": "string"},
                "action": {"type": "string", "enum": ["step_in", "step_over", "step_out"]},
                "narration": {"type": "string", "description": "Your explanation of the previous step, kept in the saved history"},
            },
            "required": ["session_id"],
        },
    },
    {
        "name": "codewalk_stop",
        "description": "Stop a walkthrough and end the debugged program.",
        "inputSchema": {"type": "object", "properties": {"session_id": {"type": "string"}}, "required": ["session_id"]},
    },
]


def format_step(step: dict[str, Any], session_id: str) -> str:
    """Compact, model-friendly text for one step."""
    if step["kind"] == "done":
        result = step.get("result") or {}
        lines = ["Walkthrough finished."]
        lines.append(f"Returned: {result.get('repr')}" if result.get("ok") else f"Failed: {result.get('error')}")
        lines += [f"Boundary call: {json.dumps(c)}" for c in step.get("boundary_calls", [])]
        lines.append("Summarize the whole run for the user: the path the input took and why.")
        return "\n".join(lines)
    lines = [
        f"session_id: {session_id}",
        f"Step {step['index']} · {' > '.join(step.get('stack') or [])} · {step.get('file')}:{step.get('line')}",
    ]
    if step["kind"] == "exception":
        lines.append(f"EXCEPTION escaping here: {step.get('exception')}")
    lines.append(f"About to run: {step.get('code', '').strip()}")
    if step.get("changes"):
        lines.append("Changed: " + "; ".join(f"{c['name']}: {c['old']} -> {c['new']}" for c in step["changes"]))
    if step.get("returned"):
        lines.append("Just returned: " + "; ".join(f"{k}() -> {v}" for k, v in step["returned"].items()))
    for call in step.get("boundary_calls", []):
        lines.append(f"Boundary call (intercepted unless mode is live): {json.dumps(call)}")
    if step.get("output"):
        lines.append(f"Program printed: {step['output'][-500:]}")
    lines.append(f"Locals: {json.dumps(step.get('locals', {}))}")
    lines.append(f"Hint from the offline narrator: {step.get('narration')} (suggested next: {step.get('action')})")
    lines.append(f"Source:\n{step.get('source', '')}")
    return "\n".join(lines)


class MCPServer:
    def __init__(self) -> None:
        self.walks = Server()
        self.running = True

    def call_tool(self, name: str, args: dict[str, Any]) -> str:
        if name == "codewalk_start":
            started = self.walks.start(
                {
                    "target": args["target"],
                    "input": args.get("input"),
                    "cwd": args.get("cwd") or os.getcwd(),
                    "goal": args.get("goal"),
                    "stubs": args.get("stubs", []),
                    "maxDepth": args.get("max_depth"),
                    "classpath": args.get("classpath"),
                    "narrator": "rules",  # the agent's own model narrates
                }
            )
            sid = started["sessionId"]
            return format_step(self.walks.next({"sessionId": sid})["step"], sid)
        if name == "codewalk_next":
            sid = str(args["session_id"])
            params: dict[str, Any] = {"sessionId": sid}
            if args.get("narration"):
                params.update(narration=args["narration"], action=args.get("action"))
            elif args.get("action"):
                params["action"] = args["action"]
            return format_step(self.walks.next(params)["step"], sid)
        if name == "codewalk_stop":
            self.walks.stop({"sessionId": str(args["session_id"])})
            return "Stopped."
        raise LookupError(name)

    def handle(self, msg: dict[str, Any]) -> dict[str, Any] | None:
        method, params, msg_id = msg.get("method"), msg.get("params") or {}, msg.get("id")
        if msg_id is None:  # notification, e.g. notifications/initialized
            return None
        if method == "initialize":
            asked = params.get("protocolVersion")
            result: dict[str, Any] = {
                "protocolVersion": asked if asked in PROTOCOL_VERSIONS else PROTOCOL_VERSIONS[0],
                "capabilities": {"tools": {}},
                "serverInfo": {"name": "codewalk", "version": __version__},
                "instructions": "Codewalk runs code under a real debugger with the user's input. " + _HOW_TO,
            }
        elif method == "ping":
            result = {}
        elif method == "tools/list":
            result = {"tools": TOOLS}
        elif method == "tools/call":
            try:
                text = self.call_tool(params.get("name", ""), params.get("arguments") or {})
                result = {"content": [{"type": "text", "text": text}]}
            except LookupError:
                return {"jsonrpc": "2.0", "id": msg_id, "error": {"code": -32602, "message": f"unknown tool {params.get('name')}"}}
            except Exception as exc:  # noqa: BLE001 - tool errors go back to the model
                result = {"content": [{"type": "text", "text": f"{type(exc).__name__}: {exc}"}], "isError": True}
        else:
            return {"jsonrpc": "2.0", "id": msg_id, "error": {"code": -32601, "message": f"method not found: {method}"}}
        return {"jsonrpc": "2.0", "id": msg_id, "result": result}


def serve_mcp(inp: TextIO, out: TextIO) -> None:
    server = MCPServer()
    for line in inp:
        line = line.strip()
        if not line:
            continue
        try:
            msg = json.loads(line)
        except ValueError:
            reply: dict[str, Any] | None = {"jsonrpc": "2.0", "id": None, "error": {"code": -32700, "message": "parse error"}}
        else:
            reply = server.handle(msg)
        if reply is not None:
            out.write(json.dumps(reply) + "\n")
            out.flush()
    server.walks.shutdown({})
