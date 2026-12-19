"""Bootstrap that runs inside the debugged process.

The engine launches this file under the debug adapter with the path of a JSON
spec. It installs the side-effect boundaries (stubs, recordings), imports the
target function, calls it with the user's input and writes the result.

This file is excluded from stepping (debugpy ``rules``), so the walkthrough only
ever shows the user's own code. It must stay self-contained: it is run by path
with the user's interpreter, which may not have codewalk installed.
"""

from __future__ import annotations

import asyncio
import functools
import importlib
import importlib.util
import inspect
import json
import os
import sys
import time
import traceback
from typing import Any

_BOUNDARY_LOG: str | None = None
_RECORDING: list[dict[str, Any]] = []
_REPLAY: dict[str, list[dict[str, Any]]] = {}


def _jsonable(value: Any) -> Any:
    """Best-effort conversion of a Python value to JSON."""
    try:
        json.dumps(value)
        return value
    except (TypeError, ValueError):
        pass
    if isinstance(value, dict):
        return {str(k): _jsonable(v) for k, v in value.items()}
    if isinstance(value, (list, tuple, set, frozenset)):
        return [_jsonable(v) for v in value]
    if hasattr(value, "__dict__"):
        return {"__type__": type(value).__name__, **{k: _jsonable(v) for k, v in vars(value).items() if not k.startswith("_")}}
    return repr(value)


def _log_boundary(event: dict[str, Any]) -> None:
    if not _BOUNDARY_LOG:
        return
    event["ts"] = time.time()
    with open(_BOUNDARY_LOG, "a", encoding="utf-8") as fh:
        fh.write(json.dumps(event) + "\n")


def _resolve_attr(dotted: str) -> tuple[Any, str]:
    """Split ``pkg.mod.Obj.attr`` into (owner object, attribute name).

    Imports the longest importable module prefix, then walks attributes.
    """
    parts = dotted.split(".")
    for i in range(len(parts) - 1, 0, -1):
        module_name = ".".join(parts[:i])
        try:
            owner: Any = importlib.import_module(module_name)
        except ImportError:
            continue
        for name in parts[i:-1]:
            owner = getattr(owner, name)
        return owner, parts[-1]
    raise ImportError(f"cannot import anything from '{dotted}'")


def _raise_from_spec(spec: str | dict[str, Any]) -> None:
    if isinstance(spec, dict):
        exc_type, message = spec.get("type", "RuntimeError"), spec.get("message", "")
    else:
        exc_type, _, message = str(spec).partition(":")
    import builtins

    cls = getattr(builtins, exc_type.strip(), None)
    if not (isinstance(cls, type) and issubclass(cls, BaseException)):
        cls = type(exc_type.strip() or "StubError", (RuntimeError,), {})
    raise cls(message.strip())


def _install_boundary(stub: dict[str, Any]) -> None:
    target = stub["target"]
    mode = stub.get("mode", "stub")
    owner, attr = _resolve_attr(target)
    original = getattr(owner, attr)

    @functools.wraps(original)
    def _codewalk_boundary(*args: Any, **kwargs: Any) -> Any:
        call = {"target": target, "mode": mode, "args": _jsonable(list(args)), "kwargs": _jsonable(kwargs)}
        if mode == "stub":
            if "raises" in stub:
                _log_boundary({**call, "raised": stub["raises"]})
                _raise_from_spec(stub["raises"])
            response = stub.get("response")
            _log_boundary({**call, "response": response})
            return response
        if mode == "replay":
            queue = _REPLAY.get(target) or []
            if not queue:
                _log_boundary({**call, "raised": "no recorded response left"})
                raise RuntimeError(f"codewalk: recording has no more responses for {target}")
            entry = queue.pop(0)
            _log_boundary({**call, "response": entry.get("response"), "raised": entry.get("raised")})
            if entry.get("raised"):
                _raise_from_spec(entry["raised"])
            return entry.get("response")
        # record and live both make the real call.
        try:
            result = original(*args, **kwargs)
        except Exception as exc:  # noqa: BLE001 - recorded, then re-raised
            raised = f"{type(exc).__name__}: {exc}"
            _log_boundary({**call, "raised": raised})
            if mode == "record":
                _RECORDING.append({"target": target, "raised": raised})
            raise
        _log_boundary({**call, "response": _jsonable(result)})
        if mode == "record":
            _RECORDING.append({"target": target, "response": _jsonable(result)})
        return result

    _codewalk_boundary.__codewalk_original__ = original  # type: ignore[attr-defined]
    setattr(owner, attr, _codewalk_boundary)


def _load_target(target: str, cwd: str) -> Any:
    left, sep, func_path = target.rpartition(":")
    if not sep:
        raise ValueError(f"target must look like 'module:function' or 'file.py:function', got '{target}'")
    if left.endswith(".py"):
        path = os.path.abspath(os.path.join(cwd, left))
        sys.path.insert(0, os.path.dirname(path))
        name = os.path.splitext(os.path.basename(path))[0]
        spec = importlib.util.spec_from_file_location(name, path)
        if spec is None or spec.loader is None:
            raise ImportError(f"cannot load {path}")
        module = importlib.util.module_from_spec(spec)
        sys.modules[name] = module
        spec.loader.exec_module(module)
    else:
        module = importlib.import_module(left)
    obj: Any = module
    for name in func_path.split("."):
        obj = getattr(obj, name)
    return obj


def main(spec_path: str) -> int:
    global _BOUNDARY_LOG
    with open(spec_path, encoding="utf-8") as fh:
        spec = json.load(fh)
    cwd = spec.get("cwd") or os.getcwd()
    os.chdir(cwd)
    for extra in reversed(spec.get("python_path") or [cwd]):
        sys.path.insert(0, extra)
    _BOUNDARY_LOG = spec.get("boundary_log")
    if spec.get("replay"):
        with open(spec["replay"], encoding="utf-8") as fh:
            for entry in json.load(fh).get("calls", []):
                _REPLAY.setdefault(entry["target"], []).append(entry)

    result: dict[str, Any]
    try:
        func = _load_target(spec["target"], cwd)
        for stub in spec.get("boundaries", []):
            _install_boundary(stub)
        value = func(*spec.get("args", []), **spec.get("kwargs", {}))
        if inspect.isawaitable(value):
            value = asyncio.run(value) if inspect.iscoroutine(value) else value
        result = {"ok": True, "value": _jsonable(value), "repr": repr(value)}
    except BaseException as exc:  # noqa: BLE001 - reported to the engine
        result = {
            "ok": False,
            "error": f"{type(exc).__name__}: {exc}",
            "traceback": traceback.format_exc(),
        }
    if spec.get("record_to"):
        with open(spec["record_to"], "w", encoding="utf-8") as fh:
            json.dump({"target": spec["target"], "calls": _RECORDING}, fh, indent=2)
    with open(spec["result_path"], "w", encoding="utf-8") as fh:
        json.dump(result, fh)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1]))
