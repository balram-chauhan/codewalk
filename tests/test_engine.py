import json

import pytest

from codewalk.config import build_config
from codewalk.engine import TargetError, Walkthrough, resolve_target
from codewalk.model import Boundary
from codewalk.narrator import RuleNarrator

from conftest import EXAMPLES


def walk(config, narrator=None):
    w = Walkthrough(config, narrator or RuleNarrator())
    return w, list(w.run())


def test_checkout_walkthrough_with_stubs(vip_input):
    cfg = build_config("shop.checkout:checkout", cwd=str(EXAMPLES), input_data=vip_input)
    _, steps = walk(cfg)

    done = steps[-1]
    assert done.kind == "done"
    assert done.result["ok"] is True
    assert done.result["value"] == {"status": "ok", "amount": 4763, "charge_id": "ch_123"}

    functions = {s.function for s in steps}
    assert {"checkout", "line_total", "apply_discount"} <= functions

    calls = [c for s in steps for c in s.boundary_calls]
    assert [c["target"] for c in calls] == ["shop.payments.charge", "shop.events.publish"]
    assert calls[0]["args"] == ["u_42", 4763]
    assert calls[0]["mode"] == "stub"

    vip = next(s for s in steps if s.function == "apply_discount" and any(c.name == "discount" and c.new == "490" for c in s.changes))
    assert vip.depth == 1
    assert any("true" in s.narration for s in steps if s.function == "apply_discount")


def test_stubbed_failure_stops_on_exception(vip_input):
    cfg = build_config(
        "shop.checkout:checkout",
        cwd=str(EXAMPLES),
        input_data=vip_input,
        stubs=[Boundary("shop.payments.charge", raises="ConnectionError: payments is down")],
    )
    _, steps = walk(cfg)
    exc = [s for s in steps if s.kind == "exception"]
    assert exc and exc[0].exception.startswith("ConnectionError")
    assert steps[-1].result == {"ok": False, "error": "ConnectionError: payments is down", "traceback": steps[-1].result["traceback"]}


def test_declined_payment_takes_the_other_branch(vip_input):
    cfg = build_config(
        "shop.checkout:checkout",
        cwd=str(EXAMPLES),
        input_data=vip_input,
        stubs=[Boundary("shop.payments.charge", response={"status": "declined", "error": "card expired"})],
    )
    _, steps = walk(cfg)
    assert steps[-1].result["value"] == {"status": "payment_failed", "reason": "card expired"}
    assert all(c["target"] != "shop.events.publish" for s in steps for c in s.boundary_calls)


def test_override_steps_over_calls(vip_input):
    cfg = build_config("shop.checkout:checkout", cwd=str(EXAMPLES), input_data=vip_input)
    w = Walkthrough(cfg, RuleNarrator())
    seen = []
    for step in w.run():
        seen.append(step)
        if step.kind == "step":
            w.override("step_over")
    assert {s.function for s in seen if s.kind == "step"} == {"checkout"}
    assert seen[-1].result["ok"]


def test_record_then_replay_offline(tmp_project):
    recording = tmp_project / "rec.json"
    cfg = build_config(
        "svc:main", cwd=str(tmp_project), input_data=[20], stubs=[Boundary("svc.fetch")], record_to=str(recording)
    )
    _, steps = walk(cfg)
    assert steps[-1].result["value"] == 41
    saved = json.loads(recording.read_text())
    assert saved["calls"] == [{"target": "svc.fetch", "response": {"v": 40}}]

    # Break the real dependency: replay must not call it.
    src = (tmp_project / "svc.py").read_text().replace("return {'v': x * 2}", "raise RuntimeError('network!')")
    (tmp_project / "svc.py").write_text(src)
    cfg = build_config("svc:main", cwd=str(tmp_project), input_data=[20], replay=str(recording))
    _, steps = walk(cfg)
    assert steps[-1].result["value"] == 41
    assert [c["mode"] for s in steps for c in s.boundary_calls] == ["replay"]


def test_max_steps_lets_the_program_finish(tmp_project):
    (tmp_project / "wrap.py").write_text("from svc import Calc\n\ndef go(x):\n    c = Calc()\n    return c.run(x)\n")
    cfg = build_config("wrap:go", cwd=str(tmp_project), input_data={"x": 1}, max_steps=2)
    _, steps = walk(cfg)
    assert len([s for s in steps if s.kind == "step"]) == 2
    assert steps[-1].kind == "done" and steps[-1].result["value"] == 3
    assert "Stopped narrating after 2 steps" in steps[-1].narration


def test_resolve_target(tmp_project):
    path, line = resolve_target("svc:Calc.run", str(tmp_project))
    assert path.endswith("svc.py") and line == 8  # docstring skipped
    path, line = resolve_target("svc.py:main", str(tmp_project))
    assert line == 13
    with pytest.raises(TargetError):
        resolve_target("svc:nope", str(tmp_project))
    with pytest.raises(TargetError):
        resolve_target("missing_module:f", str(tmp_project))
    with pytest.raises(TargetError):
        resolve_target("no_colon", str(tmp_project))
