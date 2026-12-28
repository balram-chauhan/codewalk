"""Builds a WalkConfig from a config file, an input file and overrides.

Config file (``codewalk.json`` in the workspace, optional)::

    {
      "python_path": ["src"],
      "goal": "why does a VIP get this price?",
      "max_depth": 4,
      "boundaries": [
        {"target": "shop.payments.charge", "response": {"id": "ch_1", "status": "succeeded"}},
        {"target": "shop.events.publish"},
        {"target": "shop.inventory.reserve", "raises": "TimeoutError: inventory is slow"}
      ]
    }

For Java and Kotlin, the same file also takes (all optional)::

    {
      "language": "java",
      "classpath": ["target/classes", "libs/*.jar"],
      "source_paths": ["src/main/java"],
      "java": "/usr/lib/jvm/temurin-21/bin/java",
      "vm_args": ["-Dspring.profiles.active=walkthrough"],
      "step_filters": ["com.acme.generated.*"],
      "boundaries": [{"target": "com.acme.payments.PaymentGateway#charge", "response": {"status": "succeeded"}}]
    }

Without "classpath", Codewalk uses the compiled classes (target/classes,
build/classes/...) plus the dependencies Maven or Gradle report.

Input file: ``{"args": [...], "kwargs": {...}}``, or a plain object used as kwargs.
"""

from __future__ import annotations

import glob
import json
import os
from pathlib import Path
from typing import Any

from .java import is_java_project, looks_like_java_target
from .model import Boundary, WalkConfig

LANGUAGES = {"python": "python", "py": "python", "java": "java", "kotlin": "java", "jvm": "java", "scala": "java"}


def detect_language(target: str, cwd: str, configured: str | None = None, python_path: list[str] | None = None) -> str:
    """Python or Java. An explicit setting wins; otherwise the target and the project decide."""
    if configured:
        if configured.lower() not in LANGUAGES:
            raise ValueError(f"unknown language '{configured}', expected python or java")
        return LANGUAGES[configured.lower()]
    if looks_like_java_target(target):
        return "java"
    left = target.rpartition(":")[0]
    if left.endswith(".py"):
        return "python"
    if is_java_project(cwd):
        rel = os.path.join(*left.split(".")) if left else ""
        roots = (python_path or []) + [cwd, os.path.join(cwd, "src")]
        has_python = rel and any(
            os.path.isfile(os.path.join(r, rel + ".py")) or os.path.isfile(os.path.join(r, rel, "__init__.py")) for r in roots
        )
        return "python" if has_python else "java"
    return "python"


def _paths(base: str, entries: Any) -> list[str]:
    """Resolve config paths against the config file's folder. Globs like libs/*.jar are expanded."""
    if isinstance(entries, str):
        entries = entries.split(os.pathsep)
    out: list[str] = []
    for entry in entries or []:
        full = os.path.normpath(os.path.join(base, os.path.expanduser(str(entry))))
        out += sorted(glob.glob(full)) if any(c in full for c in "*?[") else [full]
    return out

CONFIG_NAMES = ("codewalk.json", ".codewalk.json")


def load_json_arg(value: str | None) -> Any:
    """Accept inline JSON, ``@path`` or a path to a .json file."""
    if value is None:
        return None
    if value.startswith("@"):
        return json.loads(Path(value[1:]).read_text(encoding="utf-8"))
    if value.endswith(".json") and Path(value).is_file():
        return json.loads(Path(value).read_text(encoding="utf-8"))
    return json.loads(value)


def split_input(data: Any) -> tuple[list[Any], dict[str, Any]]:
    if data is None:
        return [], {}
    if isinstance(data, list):
        return data, {}
    if isinstance(data, dict) and set(data) <= {"args", "kwargs"} and data:
        return list(data.get("args", [])), dict(data.get("kwargs", {}))
    if isinstance(data, dict):
        return [], data
    return [data], {}


def find_config(cwd: str, target: str | None = None) -> str | None:
    """Look next to a ``file.py`` target first, then in each parent up to ``cwd``."""
    folders: list[str] = []
    head = (target or "").split("#")[0]
    left = head.rpartition(":")[0] or head
    if left.endswith((".py", ".java", ".kt")):
        folder = os.path.dirname(os.path.abspath(os.path.join(cwd, left)))
        while folder.startswith(cwd) and folder not in folders:
            folders.append(folder)
            folder = os.path.dirname(folder)
    if cwd not in folders:
        folders.append(cwd)
    for folder in folders:
        for name in CONFIG_NAMES:
            path = os.path.join(folder, name)
            if os.path.isfile(path):
                return path
    return None


def parse_boundary(entry: dict[str, Any]) -> Boundary:
    mode = entry.get("mode", "stub")
    return Boundary(target=entry["target"], mode=mode, response=entry.get("response"), raises=entry.get("raises"))


def build_config(
    target: str,
    *,
    cwd: str = ".",
    config_path: str | None = None,
    input_data: Any = None,
    stubs: list[Boundary] | None = None,
    live: list[str] | None = None,
    record_to: str | None = None,
    replay: str | None = None,
    goal: str | None = None,
    max_steps: int | None = None,
    max_depth: int | None = None,
    python: str | None = None,
    language: str | None = None,
    classpath: list[str] | None = None,
    source_paths: list[str] | None = None,
    java: str | None = None,
) -> WalkConfig:
    cwd = os.path.abspath(cwd)
    config_path = config_path or find_config(cwd, target)
    file_cfg: dict[str, Any] = {}
    if config_path:
        file_cfg = json.loads(Path(config_path).read_text(encoding="utf-8"))
    base = os.path.dirname(os.path.abspath(config_path)) if config_path else cwd

    boundaries = {b.target: b for b in map(parse_boundary, file_cfg.get("boundaries", []))}
    for stub in stubs or []:
        boundaries[stub.target] = stub
    for target_name in live or []:
        boundaries[target_name] = Boundary(target_name, mode="live")
    if record_to:
        for b in boundaries.values():
            b.mode = "record"
    if replay:
        recorded = json.loads(Path(replay).read_text(encoding="utf-8"))
        for call in recorded.get("calls", []):
            boundaries.setdefault(call["target"], Boundary(call["target"]))
        for b in boundaries.values():
            b.mode = "replay"

    args, kwargs = split_input(input_data)
    python_path = [os.path.normpath(os.path.join(base, p)) for p in file_cfg.get("python_path", [])] + [cwd]
    lang = detect_language(target, cwd, language or file_cfg.get("language"), python_path)
    jvm: dict[str, Any] = {}
    if lang == "java":
        jvm = {
            "classpath": _paths(cwd, classpath) if classpath else _paths(base, file_cfg.get("classpath")) or None,
            "source_paths": _paths(cwd, source_paths) if source_paths else _paths(base, file_cfg.get("source_paths")) or None,
            "java": java or file_cfg.get("java"),
            "vm_args": list(file_cfg.get("vm_args", [])),
            "step_filters": list(file_cfg.get("step_filters", [])),
        }
    return WalkConfig(
        target=target,
        args=args,
        kwargs=kwargs,
        cwd=cwd,
        python=python or file_cfg.get("python"),
        boundaries=list(boundaries.values()),
        replay=replay,
        record_to=record_to,
        goal=goal or file_cfg.get("goal"),
        max_steps=max_steps or int(file_cfg.get("max_steps", 300)),
        max_depth=max_depth or int(file_cfg.get("max_depth", 4)),
        python_path=python_path,
        narrator=dict(file_cfg.get("narrator") or {}),
        language=lang,
        jvm=jvm,
    )
