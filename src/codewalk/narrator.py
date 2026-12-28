"""Narrators explain each step and choose the next move.

Codewalk is built so that your code never has to leave your sandbox:

- ``RuleNarrator``: offline, deterministic, no model at all.
- ``ClientNarrator``: Codewalk calls no model. Each step carries a ready-made
  prompt, and the caller answers it with the model it already has: the IDE's
  model (VS Code Language Model API, e.g. Copilot), or the agent driving
  Codewalk over MCP (Claude Code, Cursor, Copilot agent mode).
- ``OpenAICompatibleNarrator``: any OpenAI-compatible endpoint you control, such
  as your organization's LLM gateway or a local model (Ollama, LM Studio, vLLM).
- ``ClaudeNarrator``: the Anthropic API directly. Opt-in only.
"""

from __future__ import annotations

import json
import os
import re
import urllib.error
import urllib.request
from dataclasses import dataclass, field
from typing import Any

from .model import ACTIONS, Step

# Python and Java/Kotlin/JS-style block openers: "if x:", "} else if (x) {", "for (Item i : items) {".
_BLOCK_START = re.compile(r"^\s*(?:\}\s*)?(?:else\s+)?(if|elif|while|for|async for|switch|when)\b")
_CALL = re.compile(r"\b([A-Za-z_][\w.]*)\s*\(")


@dataclass
class Decision:
    narration: str
    action: str = "step_in"
    risk: str = ""
    # Set by ClientNarrator: the prompt for the caller's own model to answer.
    request: dict[str, Any] | None = None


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
                inputs = ", ".join(f"{k}={_short(v, 60)}" for k, v in step.locals.items() if k not in ("this", "self"))
                parts.append(f"Entered {step.function}({inputs}).")
            else:
                parts.append(f"Stepped into {step.function}().")
        elif ctx.previous_code and _BLOCK_START.match(ctx.previous_code):
            keyword = _BLOCK_START.match(ctx.previous_code).group(1)  # type: ignore[union-attr]
            loop = keyword in ("for", "while", "async for")
            if keyword in ("switch", "when"):
                keyword = "switch"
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
money computed with floats. Otherwise set it to an empty string.

Reply with only a JSON object: {"narration": "...", "action": "step_in" | "step_over" | "step_out", "risk": "..."}"""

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


def build_prompt(ctx: NarrationContext) -> str:
    """The user message every model-backed narrator sends. Facts only, no secrets added."""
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


def parse_decision(text: str, ctx: NarrationContext) -> Decision | None:
    """Read a model's JSON answer. Tolerates code fences and prose around the object."""
    text = text.strip()
    start, end = text.find("{"), text.rfind("}")
    if start < 0 or end <= start:
        return None
    try:
        data = json.loads(text[start : end + 1])
    except ValueError:
        return None
    if not isinstance(data, dict) or not str(data.get("narration", "")).strip():
        return None
    action = data.get("action") if data.get("action") in ACTIONS else "step_over"
    if ctx.step.depth >= ctx.max_depth and action == "step_in":
        action = "step_over"
    return Decision(str(data["narration"]).strip(), action, str(data.get("risk") or "").strip())


def describe_failure(exc: Exception) -> str:
    """Why a model could not be asked, short enough to show next to the narration."""
    detail = ""
    if isinstance(exc, urllib.error.HTTPError):
        # OpenAI-compatible servers explain themselves in the body, e.g. "model 'x' not found".
        try:
            error = json.loads(exc.read()).get("error")
            detail = str(error.get("message") if isinstance(error, dict) else error or "")
        except Exception:  # noqa: BLE001 - the status alone will do
            pass
        return f"HTTP {exc.code}: {_short(detail or str(exc.reason), 160)}"
    if isinstance(exc, urllib.error.URLError):
        detail = str(exc.reason)
    else:
        detail = str(exc).split("\n")[0]
    return f"{type(exc).__name__}: {_short(detail, 160)}" if detail else type(exc).__name__


class ModelNarrator(Narrator):
    """Shared shape: ask a model, fall back to the rules on any failure."""

    label = "model"

    def __init__(self) -> None:
        self.fallback = RuleNarrator()

    def complete(self, system: str, prompt: str) -> str:  # pragma: no cover - interface
        raise NotImplementedError

    def narrate(self, ctx: NarrationContext) -> Decision:
        try:
            text = self.complete(SYSTEM_PROMPT, build_prompt(ctx))
        except Exception as exc:  # noqa: BLE001 - narration must never break the walkthrough
            decision = self.fallback.narrate(ctx)
            decision.narration += f" ({self.label} narration unavailable: {describe_failure(exc)})"
            return decision
        decision = parse_decision(text, ctx)
        if decision is None:
            decision = self.fallback.narrate(ctx)
            decision.narration += f" ({self.label} narration unavailable: the model's answer was not the JSON it was asked for)"
        return decision


class ClientNarrator(Narrator):
    """Calls no model. Hands the prompt to the caller, who answers it with its own model.

    The rule narration is filled in as a placeholder, so a caller with no model
    still has something to show.
    """

    def __init__(self) -> None:
        self.rules = RuleNarrator()

    def narrate(self, ctx: NarrationContext) -> Decision:
        decision = self.rules.narrate(ctx)
        decision.request = {"system": SYSTEM_PROMPT, "prompt": build_prompt(ctx), "schema": OUTPUT_SCHEMA}
        return decision


class OpenAICompatibleNarrator(ModelNarrator):
    """Any ``/chat/completions`` endpoint: an org gateway, Ollama, LM Studio, vLLM, Azure OpenAI.

    Uses only the standard library, so no extra dependency and nothing is sent
    anywhere except ``base_url``.
    """

    label = "local model"

    def __init__(self, base_url: str, model: str, api_key: str | None = None, timeout: float = 60.0):
        super().__init__()
        self.base_url = base_url.rstrip("/")
        self.model = model
        self.api_key = api_key
        self.timeout = timeout

    def complete(self, system: str, prompt: str) -> str:
        body = {
            "model": self.model,
            "messages": [{"role": "system", "content": system}, {"role": "user", "content": prompt}],
            "response_format": {"type": "json_object"},
            "temperature": 0.2,
        }
        headers = {"Content-Type": "application/json"}
        if self.api_key:
            headers["Authorization"] = f"Bearer {self.api_key}"
        req = urllib.request.Request(
            f"{self.base_url}/chat/completions", data=json.dumps(body).encode(), headers=headers, method="POST"
        )
        with urllib.request.urlopen(req, timeout=self.timeout) as resp:
            data = json.load(resp)
        return data["choices"][0]["message"]["content"] or ""


class ClaudeNarrator(ModelNarrator):
    """The Anthropic API directly. Opt-in: ``--narrator anthropic``. Sends code to Anthropic."""

    label = "Claude"

    def __init__(self, model: str | None = None, effort: str = "low", client: Any = None):
        super().__init__()
        self.model = model or os.environ.get("CODEWALK_MODEL", "claude-opus-5-5")
        self.effort = effort
        if client is None:
            try:
                import anthropic  # optional dependency: pip install codewalk[anthropic]
            except ImportError as exc:
                raise ValueError(
                    "the anthropic narrator needs the anthropic package next to Codewalk. "
                    "Run: pipx inject codewalk anthropic (or pip install anthropic)"
                ) from exc

            client = anthropic.Anthropic()
        self.client = client

    def complete(self, system: str, prompt: str) -> str:
        response = self.client.beta.messages.create(
            model=self.model,
            max_tokens=2000,
            system=system,
            messages=[{"role": "user", "content": prompt}],
            output_config={"effort": self.effort, "format": {"type": "json_schema", "schema": OUTPUT_SCHEMA}},
            betas=["server-side-fallback-2026-07-01"],
            fallbacks="default",
        )
        if response.stop_reason != "end_turn":
            return ""
        return next((b.text for b in response.content if b.type == "text"), "")


NARRATORS = ("auto", "rules", "client", "openai", "anthropic")


def make_narrator(kind: str = "auto", model: str | None = None, settings: dict[str, Any] | None = None) -> Narrator:
    """Pick a narrator. Nothing leaves the machine unless you configure where it goes.

    ``auto``: an OpenAI-compatible endpoint when one is configured (``base_url`` in the
    ``narrator`` section of codewalk.json, or ``CODEWALK_LLM_BASE_URL``), otherwise rules.
    It never picks a hosted provider on its own.
    """
    settings = dict(settings or {})
    kind = {"claude": "anthropic", "openai-compatible": "openai", "local": "openai"}.get(kind, kind)
    if kind == "auto":
        kind = settings.get("provider") or ("openai" if (settings.get("base_url") or os.environ.get("CODEWALK_LLM_BASE_URL")) else "rules")
        kind = {"claude": "anthropic", "openai-compatible": "openai", "local": "openai"}.get(kind, kind)
    if kind == "rules":
        return RuleNarrator()
    if kind == "client":
        return ClientNarrator()
    if kind == "openai":
        base_url = settings.get("base_url") or os.environ.get("CODEWALK_LLM_BASE_URL")
        llm_model = model or settings.get("model") or os.environ.get("CODEWALK_LLM_MODEL")
        if not base_url or not llm_model:
            raise ValueError(
                "the openai narrator needs a base_url and a model: set them in the \"narrator\" section of "
                "codewalk.json or as CODEWALK_LLM_BASE_URL and CODEWALK_LLM_MODEL"
            )
        key_env = settings.get("api_key_env", "CODEWALK_LLM_API_KEY")
        return OpenAICompatibleNarrator(base_url, llm_model, os.environ.get(key_env), float(settings.get("timeout", 60)))
    if kind == "anthropic":
        return ClaudeNarrator(model=model or settings.get("model"))
    raise ValueError(f"unknown narrator '{kind}', expected one of {', '.join(NARRATORS)}")
