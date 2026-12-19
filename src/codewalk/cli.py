"""``codewalk`` command line.

    codewalk run shop.checkout:checkout --input cart.json
    codewalk run app/orders.py:place_order --kwargs '{"order_id": 7}' -i
    codewalk run com.acme.shop.CheckoutService#checkout --input cart.json     # Java / Kotlin
    codewalk replay walk.json
    codewalk serve          # JSON-RPC over stdio, used by editor plugins
    codewalk mcp            # MCP server for Claude Code, Cursor, Copilot and other agents
"""

from __future__ import annotations

import argparse
import json
import os
import sys
from typing import Any, TextIO

from . import __version__
from .config import build_config, load_json_arg
from .engine import TargetError, Walkthrough
from .model import Boundary, Step
from .narrator import NARRATORS, describe_boundary, make_narrator

_COLOR = sys.stdout.isatty() and not os.environ.get("NO_COLOR")


def _c(code: str, text: str) -> str:
    return f"\033[{code}m{text}\033[0m" if _COLOR else text


def print_step(step: Step, out: TextIO | None = None) -> None:
    out = out or sys.stdout
    if step.kind == "done":
        result = step.result or {}
        status = _c("32", "returned") if result.get("ok") else _c("31", "failed")
        detail = result.get("repr") if result.get("ok") else result.get("error")
        for call in step.boundary_calls:
            print(_c("35", f"  ⇄ {describe_boundary(call)}"), file=out)
        print(f"\n{_c('1', '■ Done')}: {status} {detail}", file=out)
        if step.narration:
            print(f"  {step.narration}", file=out)
        return
    where = f"{os.path.relpath(step.file or '?')}:{step.line}"
    indent = "  " * step.depth
    marker = _c("31", "✖") if step.kind == "exception" else _c("36", "▶")
    print(f"\n{indent}{marker} {_c('2', f'#{step.index}')} {_c('1', step.function or '?')} {_c('2', where)}", file=out)
    print(f"{indent}  {_c('33', step.code.strip())}", file=out)
    if step.output:
        for line in step.output.rstrip().splitlines():
            print(f"{indent}  {_c('2', '│ ' + line)}", file=out)
    for call in step.boundary_calls:
        print(f"{indent}  {_c('35', '⇄ ' + describe_boundary(call))}", file=out)
    if step.narration:
        print(f"{indent}  {step.narration}", file=out)
    if step.risk:
        print(f"{indent}  {_c('31', '⚠ ' + step.risk)}", file=out)


def _parse_stub(value: str, raises: bool = False) -> Boundary:
    target, sep, payload = value.partition("=")
    if raises:
        return Boundary(target, raises=payload or "RuntimeError: stubbed failure")
    return Boundary(target, response=load_json_arg(payload) if sep else None)


def _prompt_action(walk: Walkthrough, step: Step) -> str | None:
    """Returns 'quit', 'auto' or None (keep going)."""
    hint = f"[enter] {step.action}  [i] step in  [o] step over  [u] step out  [a] auto  [q] quit: "
    try:
        choice = input(_c("2", hint)).strip().lower()
    except EOFError:
        return "auto"
    mapping = {"i": "step_in", "o": "step_over", "u": "step_out"}
    if choice in mapping:
        walk.override(mapping[choice])
    elif choice == "a":
        return "auto"
    elif choice == "q":
        return "quit"
    return None


def cmd_run(ns: argparse.Namespace) -> int:
    input_data: Any = load_json_arg(ns.input)
    if ns.args is not None or ns.kwargs is not None:
        input_data = {"args": load_json_arg(ns.args) or [], "kwargs": load_json_arg(ns.kwargs) or {}}
    stubs = [_parse_stub(s) for s in ns.stub or []] + [_parse_stub(s, raises=True) for s in ns.stub_raise or []]
    try:
        config = build_config(
            ns.target,
            cwd=ns.cwd,
            config_path=ns.config,
            input_data=input_data,
            stubs=stubs,
            live=ns.live,
            record_to=ns.record,
            replay=ns.replay,
            goal=ns.goal,
            max_steps=ns.max_steps,
            max_depth=ns.max_depth,
            python=ns.python,
            language=ns.lang,
            classpath=ns.classpath.split(os.pathsep) if ns.classpath else None,
            java=ns.java,
        )
    except (OSError, ValueError) as exc:
        print(f"codewalk: {exc}", file=sys.stderr)
        return 2
    try:
        narrator = make_narrator(ns.narrator, model=ns.model, settings=config.narrator)
    except (ValueError, ImportError) as exc:
        print(f"codewalk: {exc}", file=sys.stderr)
        return 2
    walk = Walkthrough(config, narrator)
    steps: list[Step] = []
    interactive = ns.interactive and sys.stdin.isatty()
    print(_c("2", f"Codewalk {__version__} · {config.target} · narrator: {type(narrator).__name__}"))
    try:
        for step in walk.run():
            steps.append(step)
            print_step(step)
            if interactive and step.kind == "step":
                answer = _prompt_action(walk, step)
                if answer == "quit":
                    walk.stop()
                    break
                if answer == "auto":
                    interactive = False
    except TargetError as exc:
        print(f"codewalk: {exc}", file=sys.stderr)
        return 2
    except KeyboardInterrupt:
        walk.stop()
    if ns.save:
        with open(ns.save, "w", encoding="utf-8") as fh:
            json.dump({"version": 1, "target": config.target, "steps": [s.to_dict() for s in steps]}, fh, indent=1)
        print(_c("2", f"\nSaved this walkthrough to {ns.save}. Replay it with: codewalk replay {ns.save}"))
    if ns.record:
        print(_c("2", f"Recorded boundary responses to {ns.record}. Replay offline with --replay {ns.record}"))
    done = steps[-1] if steps and steps[-1].kind == "done" else None
    return 0 if done and (done.result or {}).get("ok") else 1


def cmd_replay(ns: argparse.Namespace) -> int:
    with open(ns.file, encoding="utf-8") as fh:
        data = json.load(fh)
    for raw in data.get("steps", []):
        print_step(Step.from_dict(raw))
    return 0


def cmd_serve(ns: argparse.Namespace) -> int:
    from .server import serve

    serve(sys.stdin, sys.stdout)
    return 0


def cmd_mcp(ns: argparse.Namespace) -> int:
    from .mcp import serve_mcp

    serve_mcp(sys.stdin, sys.stdout)
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="codewalk", description="Walk through your code like a debugger, narrated by AI.")
    parser.add_argument("--version", action="version", version=f"codewalk {__version__}")
    sub = parser.add_subparsers(dest="command", required=True)

    run = sub.add_parser("run", help="run a function with your input and narrate every step")
    run.add_argument(
        "target",
        help="Python: module:function or path/file.py:function (Class.method works too). "
        "Java/Kotlin: com.acme.Class#method or path/to/Class.java:method",
    )
    run.add_argument("--input", help="input as JSON, @file or file.json: {'args': [...], 'kwargs': {...}} or kwargs")
    run.add_argument("--args", help="positional arguments as a JSON list")
    run.add_argument("--kwargs", help="keyword arguments as a JSON object")
    run.add_argument("--config", help="config file (default: ./codewalk.json if present)")
    run.add_argument("--cwd", default=".", help="workspace folder (default: current folder)")
    run.add_argument("--python", help="interpreter for your code (default: this one)")
    run.add_argument("--lang", choices=["python", "java", "kotlin"], help="language of the target (default: detected)")
    run.add_argument("--classpath", "--cp", help="Java: classpath (default: target/classes or build/classes plus Maven/Gradle dependencies)")
    run.add_argument("--java", help="Java: the java executable that runs your code (default: JAVA_HOME, then PATH)")
    run.add_argument("--stub", action="append", metavar="TARGET[=JSON]", help="intercept a call and return JSON instead")
    run.add_argument("--stub-raise", action="append", metavar="TARGET=Exc:msg", help="intercept a call and raise")
    run.add_argument("--live", action="append", metavar="TARGET", help="let this boundary really run (sandbox only)")
    run.add_argument("--record", metavar="FILE", help="call boundaries for real and save their responses")
    run.add_argument("--replay", metavar="FILE", help="answer boundaries from a recording, fully offline")
    run.add_argument("--goal", help="what you want to understand, e.g. 'why is the discount 10%%?'")
    run.add_argument(
        "--narrator",
        choices=[n for n in NARRATORS if n != "client"] + ["claude"],
        default="auto",
        help="auto: your configured local/gateway model, else offline rules. anthropic: opt in to the Anthropic API",
    )
    run.add_argument("--model", help="model name for the openai or anthropic narrator")
    run.add_argument("--max-steps", type=int)
    run.add_argument("--max-depth", type=int, help="how many calls deep to step into")
    run.add_argument("-i", "--interactive", action="store_true", help="pause after every step")
    run.add_argument("--save", metavar="FILE", help="save the narrated walkthrough to share or replay")
    run.set_defaults(func=cmd_run)

    replay = sub.add_parser("replay", help="print a saved walkthrough")
    replay.add_argument("file")
    replay.set_defaults(func=cmd_replay)

    serve = sub.add_parser("serve", help="JSON-RPC over stdio for editor plugins")
    serve.set_defaults(func=cmd_serve)

    mcp = sub.add_parser("mcp", help="MCP server over stdio, for agents that narrate with their own model")
    mcp.set_defaults(func=cmd_mcp)
    return parser


def main(argv: list[str] | None = None) -> int:
    ns = build_parser().parse_args(argv)
    return ns.func(ns)


if __name__ == "__main__":
    sys.exit(main())
