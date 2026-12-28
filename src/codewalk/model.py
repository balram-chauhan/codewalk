"""Data shapes shared by the engine, the narrators, the CLI and the server."""

from __future__ import annotations

from dataclasses import asdict, dataclass, field
from typing import Any, Literal

Action = Literal["step_in", "step_over", "step_out"]
ACTIONS: tuple[str, ...] = ("step_in", "step_over", "step_out")


@dataclass
class Boundary:
    """A side-effect boundary: a call Codewalk intercepts instead of (or while) running it.

    mode:
      stub    - never call the real thing; return ``response`` or raise ``raises``.
      record  - call the real thing and save the response for later replay.
      replay  - answer from a saved recording.
      live    - call the real thing, only log it. Opt in, for sandboxes.
    """

    target: str
    mode: str = "stub"
    response: Any = None
    raises: Any = None

    def to_spec(self) -> dict[str, Any]:
        spec: dict[str, Any] = {"target": self.target, "mode": self.mode}
        if self.mode == "stub":
            if self.raises is not None:
                spec["raises"] = self.raises
            else:
                spec["response"] = self.response
        return spec


@dataclass
class WalkConfig:
    target: str
    args: list[Any] = field(default_factory=list)
    kwargs: dict[str, Any] = field(default_factory=dict)
    cwd: str = "."
    python: str | None = None
    boundaries: list[Boundary] = field(default_factory=list)
    replay: str | None = None
    record_to: str | None = None
    goal: str | None = None
    max_steps: int = 300
    max_depth: int = 4
    python_path: list[str] | None = None
    narrator: dict[str, Any] = field(default_factory=dict)
    # "python" or "java" (Java, Kotlin and other JVM languages).
    language: str = "python"
    # JVM settings: classpath, source_paths, java, vm_args, step_filters.
    jvm: dict[str, Any] = field(default_factory=dict)


@dataclass
class VarChange:
    name: str
    old: str | None
    new: str | None


@dataclass
class Step:
    index: int
    kind: Literal["step", "exception", "done"]
    file: str | None = None
    line: int | None = None
    function: str | None = None
    code: str = ""
    depth: int = 0
    stack: list[str] = field(default_factory=list)
    locals: dict[str, str] = field(default_factory=dict)
    changes: list[VarChange] = field(default_factory=list)
    returned: dict[str, str] = field(default_factory=dict)
    boundary_calls: list[dict[str, Any]] = field(default_factory=list)
    output: str = ""
    exception: str | None = None
    narration: str = ""
    risk: str = ""
    action: str | None = None
    result: dict[str, Any] | None = None
    source: str = ""
    # With the "client" narrator: {"system", "prompt", "schema"} for the caller's own model.
    narration_request: dict[str, Any] | None = None

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> "Step":
        data = dict(data)
        data["changes"] = [VarChange(**c) for c in data.get("changes", [])]
        return cls(**data)
