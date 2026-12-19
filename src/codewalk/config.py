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

Input file: ``{"args": [...], "kwargs": {...}}``, or a plain object used as kwargs.
"""

from __future__ import annotations

import json
import os
from pathlib import Path
from typing import Any

from .model import Boundary, WalkConfig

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
    left = (target or "").rpartition(":")[0]
    if left.endswith(".py"):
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
    )
