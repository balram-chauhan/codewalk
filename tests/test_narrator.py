import json
from types import SimpleNamespace

from codewalk.model import Step, VarChange
from codewalk.narrator import ClaudeNarrator, NarrationContext, RuleNarrator, describe_boundary


def ctx(**kw):
    step = kw.pop("step", Step(index=3, kind="step", function="f", line=11, code="    total = add(a, b)"))
    return NarrationContext(step=step, source=">> 11  total = add(a, b)", **kw)


def test_rule_narrator_branch_and_changes():
    step = Step(index=2, kind="step", function="f", line=12, code="x = 1", changes=[VarChange("n", "1", "2")])
    d = RuleNarrator().narrate(ctx(step=step, previous_line=11, previous_code="    if n > 1:"))
    assert "was true" in d.narration and "n changed from 1 to 2" in d.narration
    assert d.action == "step_over"  # no call on the line

    skipped = Step(index=2, kind="step", function="f", line=15, code="y = g()")
    d = RuleNarrator().narrate(ctx(step=skipped, previous_line=11, previous_code="if n > 1:"))
    assert "was false" in d.narration and d.action == "step_in"


def test_rule_narrator_respects_max_depth():
    deep = Step(index=9, kind="step", function="g", line=3, code="h()", depth=4)
    assert RuleNarrator().narrate(ctx(step=deep, max_depth=4)).action == "step_over"


def test_describe_boundary():
    text = describe_boundary({"target": "q.publish", "mode": "stub", "args": ["t", {"a": 1}], "kwargs": {}, "response": None})
    assert text.startswith("Intercepted q.publish(") and "null" in text


class FakeMessages:
    def __init__(self, payload=None, error=None, stop_reason="end_turn"):
        self.payload, self.error, self.stop_reason, self.calls = payload, error, stop_reason, []

    def create(self, **kwargs):
        self.calls.append(kwargs)
        if self.error:
            raise self.error
        return SimpleNamespace(
            stop_reason=self.stop_reason,
            content=[SimpleNamespace(type="text", text=json.dumps(self.payload))],
        )


def fake_client(messages):
    return SimpleNamespace(beta=SimpleNamespace(messages=messages))


def test_claude_narrator_uses_structured_output():
    messages = FakeMessages({"narration": "VIPs get 10% off.", "action": "step_out", "risk": "Money as float."})
    n = ClaudeNarrator(client=fake_client(messages))
    d = n.narrate(ctx(goal="why this price?"))
    assert (d.narration, d.action, d.risk) == ("VIPs get 10% off.", "step_out", "Money as float.")
    call = messages.calls[0]
    assert call["model"] == "claude-opus-5-5"
    assert call["output_config"]["format"]["type"] == "json_schema"
    assert "why this price?" in call["messages"][0]["content"]


def test_claude_narrator_caps_depth_and_falls_back():
    messages = FakeMessages({"narration": "x", "action": "step_in", "risk": ""})
    deep = Step(index=1, kind="step", function="g", line=2, code="h()", depth=4)
    assert ClaudeNarrator(client=fake_client(messages)).narrate(ctx(step=deep, max_depth=4)).action == "step_over"

    broken = ClaudeNarrator(client=fake_client(FakeMessages(error=ConnectionError("offline"))))
    d = broken.narrate(ctx())
    assert "Claude narration unavailable" in d.narration

    refused = ClaudeNarrator(client=fake_client(FakeMessages({"narration": "x", "action": "step_in", "risk": ""}, stop_reason="refusal")))
    assert "AI narration" not in refused.narrate(ctx()).narration
