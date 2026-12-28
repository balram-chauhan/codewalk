"""The walkthrough engine.

It launches the target function under a debug adapter, stops on its first
line, and then steps through it. At every stop it collects the line, the local
variables, what changed, which side-effect boundaries were crossed and what the
program printed. A narrator explains the step and picks the next move: step
into a call, step over it, or step out of the current function.

The engine knows nothing about IDEs. The CLI, the JSON-RPC server (used by the
VS Code and IntelliJ plugins) and saved recordings all consume the same ``Step``
objects. It knows little about languages either: a ``Backend`` says which debug
adapter to start and how to enter the target (debugpy for Python, Codewalk's own
JDI adapter for Java and Kotlin); everything after that is plain DAP.
"""

from __future__ import annotations

import ast
import json
import os
import sys
import tempfile
from pathlib import Path
from typing import Any, Iterator

from .dap import DAPClient, DAPError
from .model import ACTIONS, Step, VarChange, WalkConfig
from .narrator import Narrator, NarrationContext

RUNNER = str(Path(__file__).with_name("runner.py").resolve())
_DAP_COMMAND = {"step_in": "stepIn", "step_over": "next", "step_out": "stepOut"}


def _frame_name(frame: dict[str, Any]) -> str:
    # debugpy decorates the paused frame on exceptions, e.g. "checkout (Current frame)".
    return frame.get("name", "?").replace(" (Current frame)", "")


class TargetError(ValueError):
    """The target could not be found."""


def _find_function(tree: ast.AST, qualname: str) -> ast.FunctionDef | ast.AsyncFunctionDef | None:
    node: Any = tree
    for part in qualname.split("."):
        found = None
        for child in getattr(node, "body", []):
            if isinstance(child, (ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef)) and child.name == part:
                found = child
                break
        if found is None:
            return None
        node = found
    return node if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef)) else None


def resolve_target(target: str, cwd: str, python_path: list[str] | None = None) -> tuple[str, int]:
    """Return (file, first body line) of ``module:function`` or ``file.py:function``.

    Resolution is static (no imports), so it is safe and fast. It covers code in
    the workspace, which is what people walk through.
    """
    left, sep, qualname = target.rpartition(":")
    if not sep or not left or not qualname:
        raise TargetError(f"target must look like 'module:function' or 'path/file.py:function', got '{target}'")
    candidates: list[Path] = []
    if left.endswith(".py"):
        candidates.append(Path(cwd, left))
    else:
        rel = Path(*left.split("."))
        for root in (python_path or []) + [cwd, os.path.join(cwd, "src")]:
            candidates += [Path(root, rel.with_suffix(".py")), Path(root, rel, "__init__.py")]
    for path in candidates:
        if path.is_file():
            tree = ast.parse(path.read_text(encoding="utf-8"), filename=str(path))
            func = _find_function(tree, qualname)
            if func is None:
                raise TargetError(f"no function '{qualname}' in {path}")
            body = func.body
            first = body[0]
            if (
                len(body) > 1
                and isinstance(first, ast.Expr)
                and isinstance(first.value, ast.Constant)
                and isinstance(first.value.value, str)
            ):
                first = body[1]  # skip the docstring
            return str(path.resolve()), first.lineno
    raise TargetError(f"could not find '{left}' from {cwd}")


class Backend:
    """What differs between languages. Everything else is plain DAP."""

    adapter_id = ""
    exception_filters: list[str] = []

    def spec(self) -> dict[str, Any]:
        return {}

    def adapter_command(self) -> list[str]:
        raise NotImplementedError

    def launch_arguments(self, spec_path: str) -> dict[str, Any]:
        raise NotImplementedError

    def set_entry(self, client: DAPClient, enabled: bool) -> None:
        raise NotImplementedError

    def keep_frame(self, frame: dict[str, Any]) -> bool:
        return True


class PythonBackend(Backend):
    adapter_id = "debugpy"
    exception_filters = ["uncaught", "userUnhandled"]

    def __init__(self, config: WalkConfig, cwd: str):
        self.config = config
        self.cwd = cwd
        self.bp_file, self.bp_line = resolve_target(config.target, cwd, config.python_path)

    def spec(self) -> dict[str, Any]:
        return {"python_path": self.config.python_path or [self.cwd]}

    def adapter_command(self) -> list[str]:
        return [sys.executable, "-m", "debugpy.adapter"]

    def launch_arguments(self, spec_path: str) -> dict[str, Any]:
        return {
            "name": "codewalk",
            "type": "python",
            "request": "launch",
            "program": RUNNER,
            "args": [spec_path],
            "cwd": self.cwd,
            "python": [self.config.python or sys.executable],
            "console": "internalConsole",
            "redirectOutput": True,
            "justMyCode": True,
            "showReturnValue": True,
            "rules": [{"path": RUNNER, "include": False}],
            "variablePresentation": {"special": "hide", "function": "hide", "class": "hide", "protected": "inline"},
        }

    def set_entry(self, client: DAPClient, enabled: bool) -> None:
        points = [{"line": self.bp_line}] if enabled else []
        client.request("setBreakpoints", {"source": {"path": self.bp_file}, "breakpoints": points})

    def keep_frame(self, frame: dict[str, Any]) -> bool:
        return (frame.get("source") or {}).get("path") != RUNNER


class JavaBackend(Backend):
    """Java, Kotlin and other JVM code, through Codewalk's JDI debug adapter."""

    adapter_id = "codewalk-java"
    exception_filters = ["uncaught"]

    def __init__(self, config: WalkConfig, cwd: str):
        from . import java

        self.config = config
        self.cwd = cwd
        jvm = config.jvm or {}
        try:
            self.target = java.normalize_target(config.target, cwd)
            self.java = java.find_java(jvm.get("java"))
            self.adapter_java = os.environ.get("CODEWALK_ADAPTER_JAVA") or self.java
            self.classes = java.ensure_compiled(self.adapter_java)
        except java.JavaSetupError as exc:
            raise TargetError(str(exc)) from exc
        classpath = jvm.get("classpath")
        if not classpath:
            classpath = java.default_class_dirs(cwd)
            if not classpath:
                raise TargetError(
                    f"no compiled classes found under {cwd}. Build the project first (mvn compile or gradle classes), "
                    "or set \"classpath\" in codewalk.json"
                )
            classpath += java.dependency_classpath(cwd, log=lambda m: print(m, file=sys.stderr))
        self.classpath = list(classpath) + [self.classes]
        self.source_paths = jvm.get("source_paths") or java.default_source_paths(cwd)

    def spec(self) -> dict[str, Any]:
        jvm = self.config.jvm or {}
        return {
            "target": self.target,
            "java": self.java,
            "classpath": self.classpath,
            "source_paths": self.source_paths,
            "vm_args": jvm.get("vm_args") or [],
            "step_filters": jvm.get("step_filters") or [],
        }

    def adapter_command(self) -> list[str]:
        return [self.adapter_java, "-cp", self.classes, "dev.codewalk.adapter.JavaDebugAdapter"]

    def launch_arguments(self, spec_path: str) -> dict[str, Any]:
        return {"name": "codewalk", "type": "java", "request": "launch", "spec": spec_path}

    def set_entry(self, client: DAPClient, enabled: bool) -> None:
        points = [{"name": self.target}] if enabled else []
        client.request("setFunctionBreakpoints", {"breakpoints": points})

    def keep_frame(self, frame: dict[str, Any]) -> bool:
        # JDK, library and Codewalk frames come without a source path.
        return bool((frame.get("source") or {}).get("path"))


def make_backend(config: WalkConfig, cwd: str) -> Backend:
    return JavaBackend(config, cwd) if config.language == "java" else PythonBackend(config, cwd)


class Walkthrough:
    """One narrated run of one function with one input."""

    def __init__(self, config: WalkConfig, narrator: Narrator):
        self.config = config
        self.narrator = narrator
        self._override: str | None = None
        self._output: list[str] = []
        self._client: DAPClient | None = None
        self._stopped = False
        self._last: Step | None = None
        self._source_cache: dict[str, list[str]] = {}

    # -- public API --------------------------------------------------------

    def override(self, action: str) -> None:
        """Replace the narrator's choice for the next move."""
        if action not in ACTIONS:
            raise ValueError(f"action must be one of {ACTIONS}")
        self._override = action

    def annotate(self, narration: str, risk: str = "", action: str | None = None) -> None:
        """Record the caller's own narration of the last step (client narrator).

        It becomes part of the history later prompts see, and its action is used
        for the next move unless ``override`` says otherwise.
        """
        if self._last is not None:
            self._last.narration, self._last.risk = narration, risk
            if action in ACTIONS:
                self._last.action = action

    def stop(self) -> None:
        self._stopped = True
        if self._client is not None:
            self._client.close()

    def run(self) -> Iterator[Step]:
        cfg = self.config
        cwd = os.path.abspath(cfg.cwd)
        backend = make_backend(cfg, cwd)
        with tempfile.TemporaryDirectory(prefix="codewalk-") as tmp:
            boundary_log = os.path.join(tmp, "boundaries.jsonl")
            result_path = os.path.join(tmp, "result.json")
            spec_path = os.path.join(tmp, "spec.json")
            Path(boundary_log).touch()
            spec = {
                "target": cfg.target,
                "args": cfg.args,
                "kwargs": cfg.kwargs,
                "cwd": cwd,
                "boundaries": [b.to_spec() for b in cfg.boundaries],
                "boundary_log": boundary_log,
                "result_path": result_path,
                "replay": os.path.abspath(cfg.replay) if cfg.replay else None,
                "record_to": os.path.abspath(cfg.record_to) if cfg.record_to else None,
            }
            spec.update(backend.spec())
            Path(spec_path).write_text(json.dumps(spec), encoding="utf-8")
            yield from self._drive(backend, spec_path, boundary_log, result_path, cwd)

    # -- internals ---------------------------------------------------------

    def _on_event(self, evt: dict[str, Any]) -> None:
        if evt.get("event") == "output":
            body = evt.get("body", {})
            if body.get("category") in ("stdout", "stderr"):
                self._output.append(body.get("output", ""))

    def _source(self, path: str) -> list[str]:
        if path not in self._source_cache:
            try:
                self._source_cache[path] = Path(path).read_text(encoding="utf-8").splitlines()
            except OSError:
                self._source_cache[path] = []
        return self._source_cache[path]

    def _code_line(self, path: str | None, line: int | None) -> str:
        if not path or not line:
            return ""
        lines = self._source(path)
        return lines[line - 1].rstrip() if 0 < line <= len(lines) else ""

    def source_window(self, path: str | None, line: int | None, radius: int = 12) -> str:
        if not path or not line:
            return ""
        lines = self._source(path)
        lo, hi = max(1, line - radius), min(len(lines), line + radius)
        return "\n".join(
            f"{'>>' if n == line else '  '} {n:4d}  {lines[n - 1]}" for n in range(lo, hi + 1)
        )

    def _locals(self, client: DAPClient, frame_id: int) -> tuple[dict[str, str], dict[str, str]]:
        scopes = client.request("scopes", {"frameId": frame_id}).get("scopes", [])
        scope = next((s for s in scopes if s.get("presentationHint") == "locals" or s.get("name") == "Locals"), None)
        if scope is None:
            return {}, {}
        variables = client.request("variables", {"variablesReference": scope["variablesReference"]}).get("variables", [])
        values: dict[str, str] = {}
        returned: dict[str, str] = {}
        for var in variables:
            name = var.get("name", "")
            if name.startswith("(return) "):
                fn = name[len("(return) "):]
                if fn != "_codewalk_boundary":  # boundary calls are reported on their own
                    returned[fn] = var.get("value", "")
            elif not name.startswith("__") and not name.endswith(" variables"):
                values[name] = var.get("value", "")
        return values, returned

    def _new_boundary_calls(self, path: str, offset: int) -> tuple[list[dict[str, Any]], int]:
        with open(path, encoding="utf-8") as fh:
            fh.seek(offset)
            data = fh.read()
            new_offset = fh.tell()
        calls = [json.loads(line) for line in data.splitlines() if line.strip()]
        return calls, new_offset

    def _drive(self, backend: Backend, spec_path: str, boundary_log: str, result_path: str, cwd: str) -> Iterator[Step]:
        cfg = self.config
        client = DAPClient(backend.adapter_command(), cwd=cwd)
        self._client = client
        try:
            client.request(
                "initialize",
                {
                    "clientID": "codewalk",
                    "clientName": "Codewalk",
                    "adapterID": backend.adapter_id,
                    "linesStartAt1": True,
                    "columnsStartAt1": True,
                    "pathFormat": "path",
                    "supportsVariableType": True,
                },
            )
            launch = client.send("launch", backend.launch_arguments(spec_path))
            client.wait_event({"initialized"}, on_other=self._on_event, timeout=60)
            backend.set_entry(client, True)
            client.request("setExceptionBreakpoints", {"filters": backend.exception_filters})
            client.request("configurationDone")
            client.wait(launch, "launch")

            index = 0
            base_depth: int | None = None
            boundary_offset = 0
            snapshots: dict[int, tuple[str, str, dict[str, str], dict[str, str]]] = {}
            last_line: dict[int, tuple[str, int]] = {}
            history: list[Step] = []
            truncated = False

            while not self._stopped:
                evt = client.wait_event({"stopped", "terminated", "exited"}, timeout=300, on_other=self._on_event)
                if evt.get("event") != "stopped":
                    break
                body = evt.get("body", {})
                thread_id = body.get("threadId")
                if base_depth is None:
                    # Only the first entry is a breakpoint; recursion is stepped naturally.
                    backend.set_entry(client, False)

                frames = client.request("stackTrace", {"threadId": thread_id}).get("stackFrames", [])
                frames = [f for f in frames if backend.keep_frame(f)]
                if not frames:
                    client.request("continue", {"threadId": thread_id})
                    continue
                top = frames[0]
                if base_depth is None:
                    base_depth = len(frames)
                depth = max(0, len(frames) - base_depth)
                path = (top.get("source") or {}).get("path")
                line = top.get("line")
                func = _frame_name(top)

                locals_, all_returned = self._locals(client, top["id"])
                returned = dict(all_returned)
                for d in [d for d in snapshots if d > depth]:
                    snapshots.pop(d)
                    last_line.pop(d, None)
                prev = snapshots.get(depth)
                changes: list[VarChange] = []
                prev_line: tuple[str, int] | None = None
                if prev and prev[0] == path and prev[1] == func:
                    old = prev[2]
                    for name, value in locals_.items():
                        if old.get(name) != value:
                            changes.append(VarChange(name, old.get(name), value))
                    for name in old.keys() - locals_.keys():
                        changes.append(VarChange(name, old[name], None))
                    prev_line = last_line.get(depth)
                    # debugpy keeps every "(return) f" around; report only fresh ones.
                    returned = {k: v for k, v in returned.items() if prev[3].get(k) != v}
                else:
                    changes = [VarChange(n, None, v) for n, v in locals_.items()]
                    last_line.pop(depth, None)
                snapshots[depth] = (path or "", func, locals_, all_returned)

                calls, boundary_offset = self._new_boundary_calls(boundary_log, boundary_offset)
                output, self._output = "".join(self._output), []

                step = Step(
                    index=index,
                    kind="exception" if body.get("reason") == "exception" else "step",
                    file=path,
                    line=line,
                    function=func,
                    code=self._code_line(path, line),
                    depth=depth,
                    stack=[_frame_name(f) for f in reversed(frames[: depth + 1])],
                    locals=locals_,
                    changes=changes,
                    returned=returned,
                    boundary_calls=calls,
                    output=output,
                )
                if step.kind == "exception":
                    info = client.request("exceptionInfo", {"threadId": thread_id})
                    exc_id = (info.get("exceptionId") or "Exception").split()[0]
                    step.exception = f"{exc_id}: {info.get('description', '')}".rstrip(": ")

                prev_code = self._code_line(prev_line[0], prev_line[1]) if prev_line else None
                decision = self.narrator.narrate(
                    NarrationContext(
                        step=step,
                        source=self.source_window(path, line),
                        previous_line=prev_line[1] if prev_line else None,
                        previous_code=prev_code,
                        goal=cfg.goal,
                        history=history[-8:],
                        max_depth=cfg.max_depth,
                    )
                )
                step.narration, step.risk, step.action = decision.narration, decision.risk, decision.action
                step.narration_request = decision.request
                step.source = self.source_window(path, line, radius=8)
                if path and line:
                    last_line[depth] = (path, line)
                history.append(step)
                index += 1
                self._last = step

                yield step

                if step.kind == "exception" or index >= cfg.max_steps:
                    truncated = index >= cfg.max_steps and step.kind != "exception"
                    if truncated:
                        # Let the program finish without stopping again. Clear the
                        # exception filters before resuming: once resumed, the program
                        # may end before another request can reach it.
                        client.request("setExceptionBreakpoints", {"filters": []})
                    try:
                        client.request("continue", {"threadId": thread_id})
                    except DAPError:
                        break  # the program ended while resuming
                    if truncated:
                        break
                    continue
                action = self._override or step.action or "step_in"
                self._override = None
                client.request(_DAP_COMMAND[action], {"threadId": thread_id})

            if not self._stopped:
                if truncated:
                    client.wait_event({"terminated", "exited"}, timeout=300, on_other=self._on_event)
                result = self._read_result(result_path)
                calls, boundary_offset = self._new_boundary_calls(boundary_log, boundary_offset)
                done = Step(index=index, kind="done", result=result, boundary_calls=calls, output="".join(self._output))
                if truncated:
                    done.narration = f"Stopped narrating after {cfg.max_steps} steps; the rest ran without pausing."
                done.narration = (done.narration + " " + self.narrator.summarize(history, result)).strip()
                yield done
        except DAPError:
            if not self._stopped:
                raise
        finally:
            client.close()
            self._client = None

    @staticmethod
    def _read_result(path: str) -> dict[str, Any]:
        try:
            return json.loads(Path(path).read_text(encoding="utf-8"))
        except (OSError, ValueError):
            return {"ok": False, "error": "the program ended without reporting a result"}
