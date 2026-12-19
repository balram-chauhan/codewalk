"""Narrators explain each step and choose the next move.

``RuleNarrator`` works offline with no API key: it describes what changed and
which way a branch went. ``ClaudeNarrator`` asks Claude to explain the step in
plain words, decide whether a call is worth stepping into, and flag risks at
side-effect boundaries (a publish before a commit, a call with no timeout).
"""

from __future__ import annotations

import json
import os
import re
from dataclasses import dataclass, field
from typing import Any

from .model import ACTIONS, Step

_BLOCK_START = re.compile(r"^\s*(if|elif|while|for|async for)\b")
_CALL = re.compile(r"\b([A-Za-z_][\w.]*)\s*\(")


@dataclass
class Decision:
    narration: str
    action: str = "step_in"
    risk: str = ""


@dataclass
class NarrationContext:
    step: Step
    source: str
    previous_line: int | None = None
    previous_code: str | None = None
    goal: str | None = None
    history: list[Step] = field(default_factory=list)
    max_depth: int = 4


class Narrator:
    def narrate(self, ctx: NarrationContext) -> Decision:  # pragma: no cover - interface
        raise NotImplementedError

    def summarize(self, history: list[Step], result: dict[str, Any]) -> str:
        if result.get("ok"):
            return f"Finished after {len(history)} steps and returned {result.get('repr')}."
        return f"Finished after {len(history)} steps with an error: {result.get('error')}."


def _short(value: str | None, limit: int = 80) -> str:
    if value is None:
        return "nothing"
    return value if len(value) <= limit else value[: limit - 1] + "…"


def describe_boundary(call: dict[str, Any]) -> str:
    target = call.get("target", "?")
    payload = call.get("kwargs") or call.get("args")
    mode = call.get("mode", "stub")
    verb = {"stub": "Intercepted", "replay": "Replayed", "record": "Recorded", "live": "Really called"}.get(mode, "Called")
    text = f"{verb} {target}({_short(json.dumps(payload), 120)})"
    if call.get("raised"):
        return f"{text}, which raised {call['raised']}."
    return f"{text} and got back {_short(json.dumps(call.get('response')), 120)}."


class RuleNarrator(Narrator):
    """Deterministic narration from the facts alone. Always available."""

    def narrate(self, ctx: NarrationContext) -> Decision:
        step = ctx.step
        parts: list[str] = []
        if step.kind == "exception":
            return Decision(f"An exception escaped here: {step.exception}.", "step_over")
        if ctx.previous_line is None:
            if step.depth == 0 and step.index == 0:
                inputs = ", ".join(f"{k}={_short(v, 60)}" for k, v in step.locals.items())
                parts.append(f"Entered {step.function}({inputs}).")
            else:
                parts.append(f"Stepped into {step.function}().")
        elif ctx.previous_code and _BLOCK_START.match(ctx.previous_code):
            keyword = _BLOCK_START.match(ctx.previous_code).group(1)  # type: ignore[union-attr]
            loop = keyword in ("for", "while", "async for")
            went_inside = step.line is not None and step.line == ctx.previous_line + 1
            if loop and went_inside:
                parts.append(f"The loop on line {ctx.previous_line} runs another iteration.")
            elif loop and step.line is not None and step.line > ctx.previous_line:
                parts.append(f"The loop on line {ctx.previous_line} is done.")
            elif went_inside:
                parts.append(f"The {keyword} condition on line {ctx.previous_line} was true, so we go inside.")
            elif step.line is not None and step.line > ctx.previous_line:
                parts.append(f"The {keyword} condition on line {ctx.previous_line} was false, so that block was skipped.")
        for name, value in step.returned.items():
            parts.append(f"{name}() returned {_short(value)}.")
        changed = [c for c in step.changes if c.old is not None or ctx.previous_line is not None]
        for change in changed[:6]:
            if change.old is None:
                parts.append(f"{change.name} is now {_short(change.new)}.")
            elif change.new is None:
                parts.append(f"{change.name} went out of scope.")
            else:
                parts.append(f"{change.name} changed from {_short(change.old, 40)} to {_short(change.new, 40)}.")
        for call in step.boundary_calls:
            status = "raised " + str(call["raised"]) if call.get("raised") else "returned"
            how = "was intercepted" if call.get("mode", "stub") in ("stub", "replay") else "really ran"
            parts.append(f"The call to {call.get('target')} {how} and {status}.")
        if not parts:
            parts.append("Nothing changed on that line.")

        action = "step_in" if step.depth < ctx.max_depth else "step_over"
        if not _CALL.search(step.code or ""):
            action = "step_over"
        return Decision(" ".join(parts), action)


SYSTEM_PROMPT = """You are Codewalk, a senior engineer walking a colleague through code as it runs \
in a debugger with real input data. At each pause you see the line about to run, \
the source around it, the local variables, what changed since the last pause, \
values returned by calls that just finished, and side-effect boundaries the program crossed \
(HTTP calls, queue publishes, DB writes). Boundaries are usually stubbed, so nothing real happened.

Write "narration": one to three short sentences in plain words. Explain why the program \
is here (which branch was taken and why, using the actual values), what the next line will do, \
and what any changed value means for the business logic. Do not repeat the code verbatim and do not \
list every variable. Skip plumbing like logging.

Choose "action" for the next move:
- step_in when the next line calls the user's own function whose logic matters to understanding this run.
- step_over for plumbing, logging, simple helpers, builtins, or calls already understood.
- step_out when the rest of the current function is uninteresting for the goal.

Set "risk" to one short sentence only when you see a real hazard visible in this run, such as \
a side effect before a commit, a missing timeout, unvalidated input reaching a boundary, or \
money computed with floats. Otherwise set it to an empty string."""

OUTPUT_SCHEMA = {
    "type": "object",
    "properties": {
        "narration": {"type": "string"},
        "action": {"type": "string", "enum": list(ACTIONS)},
        "risk": {"type": "string"},
    },
    "required": ["narration", "action", "risk"],
    "additionalProperties": False,
}


class ClaudeNarrator(Narrator):
    """Narration and step decisions from Claude, with the rule narrator as a safety net."""

    def __init__(self, model: str | None = None, effort: str = "low", client: Any = None):
        self.model = model or os.environ.get("CODEWALK_MODEL", "claude-opus-5-5")
        self.effort = effort
        self.fallback = RuleNarrator()
        if client is None:
            import anthropic  # optional dependency: pip install codewalk[ai]

            client = anthropic.Anthropic()
        self.client = client

    def _prompt(self, ctx: NarrationContext) -> str:
        step = ctx.step
        facts: dict[str, Any] = {
            "function": step.function,
            "call_stack": step.stack,
            "depth_below_target": step.depth,
            "max_depth": ctx.max_depth,
            "line_about_to_run": step.line,
            "code": step.code.strip(),
            "previous_line_in_this_function": ctx.previous_line,
            "previous_code": (ctx.previous_code or "").strip() or None,
            "locals": step.locals,
            "changed": [c.__dict__ for c in step.changes] if ctx.previous_line is not None else "just entered",
            "returned_from_calls": step.returned,
            "boundary_calls": step.boundary_calls,
            "program_output": step.output[-500:],
        }
        if step.kind == "exception":
            facts["exception"] = step.exception
        recent = [f"{s.function}:{s.line} {s.narration}" for s in ctx.history[-6:]]
        parts = []
        if ctx.goal:
            parts.append(f"The developer's goal for this walkthrough: {ctx.goal}")
        if recent:
            parts.append("What you said at the last few pauses:\n" + "\n".join(recent))
        parts.append(f"Source (>> marks the line about to run):\n{ctx.source}")
        parts.append("Facts at this pause:\n" + json.dumps(facts, indent=1, default=str))
        return "\n\n".join(parts)

    def narrate(self, ctx: NarrationContext) -> Decision:
        try:
            response = self.client.beta.messages.create(
                model=self.model,
                max_tokens=2000,
                system=SYSTEM_PROMPT,
                messages=[{"role": "user", "content": self._prompt(ctx)}],
                output_config={"effort": self.effort, "format": {"type": "json_schema", "schema": OUTPUT_SCHEMA}},
                betas=["server-side-fallback-2026-07-01"],
                fallbacks="default",
            )
        except Exception as exc:  # noqa: BLE001 - narration must never break the walkthrough
            decision = self.fallback.narrate(ctx)
            decision.narration += f" (AI narration unavailable: {type(exc).__name__})"
            return decision
        if response.stop_reason != "end_turn":
            return self.fallback.narrate(ctx)
        text = next((b.text for b in response.content if b.type == "text"), "")
        try:
            data = json.loads(text)
        except ValueError:
            return self.fallback.narrate(ctx)
        action = data.get("action") if data.get("action") in ACTIONS else "step_over"
        if ctx.step.depth >= ctx.max_depth and action == "step_in":
            action = "step_over"
        return Decision(data.get("narration", ""), action, data.get("risk", ""))


def make_narrator(kind: str = "auto", model: str | None = None) -> Narrator:
    """``auto`` uses Claude when the anthropic SDK and credentials are present."""
    if kind == "rules":
        return RuleNarrator()
    if kind == "claude":
        return ClaudeNarrator(model=model)
    try:
        import anthropic  # noqa: F401
    except ImportError:
        return RuleNarrator()
    has_creds = any(os.environ.get(v) for v in ("ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN", "ANTHROPIC_PROFILE"))
    has_creds = has_creds or os.path.isdir(os.path.expanduser("~/.config/anthropic"))
    return ClaudeNarrator(model=model) if has_creds else RuleNarrator()
