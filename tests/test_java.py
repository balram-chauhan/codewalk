"""Java walkthroughs through the bundled JDI debug adapter. Skipped without a JDK."""

import json
import shutil
import subprocess

import pytest

from codewalk.config import build_config, detect_language
from codewalk.engine import Walkthrough
from codewalk.java import normalize_target
from codewalk.model import Boundary
from codewalk.narrator import RuleNarrator

from conftest import EXAMPLES

needs_jdk = pytest.mark.skipif(not shutil.which("javac"), reason="needs a JDK")

CALC = """package demo;

import java.util.HashMap;
import java.util.Map;

public class Calc {
    public static Map<String, Integer> fetch(int x) {
        Map<String, Integer> m = new HashMap<>();
        m.put("v", x * 2);
        return m;
    }

    public int run(int x) {
        Map<String, Integer> r = fetch(x);
        return r.get("v") + 1;
    }

    public static int parse(String s) {
        int n = Integer.parseInt(s);
        return n * 10;
    }
}
"""


def compile_java(root, release="17"):
    sources = [str(p) for p in root.rglob("*.java")]
    out = root / "target" / "classes"
    out.mkdir(parents=True, exist_ok=True)
    subprocess.run(["javac", "-g", "--release", release, "-d", str(out), *sources], check=True, capture_output=True)


@pytest.fixture(scope="module")
def shop(tmp_path_factory):
    root = tmp_path_factory.mktemp("java-shop")
    shutil.copytree(EXAMPLES / "java-shop", root, dirs_exist_ok=True, ignore=shutil.ignore_patterns("target", ".codewalk"))
    compile_java(root)
    return root


@pytest.fixture(scope="module")
def calc(tmp_path_factory):
    root = tmp_path_factory.mktemp("calc")
    (root / "src" / "demo").mkdir(parents=True)
    (root / "src" / "demo" / "Calc.java").write_text(CALC)
    compile_java(root)
    (root / "codewalk.json").write_text(json.dumps({"language": "java", "classpath": ["target/classes"], "source_paths": ["src"]}))
    return root


def walk(config):
    return list(Walkthrough(config, RuleNarrator()).run())


def shop_input(root):
    return json.loads((root / "cart_vip.json").read_text())


@needs_jdk
def test_java_checkout_with_stubs(shop):
    steps = walk(build_config("com.example.shop.CheckoutService#checkout", cwd=str(shop), input_data=shop_input(shop)))

    done = steps[-1]
    assert done.kind == "done"
    assert done.result["ok"] is True, done.result
    assert done.result["value"] == {"status": "ok", "amount": 4763, "chargeId": "ch_123"}

    functions = {s.function for s in steps}
    assert {"CheckoutService.checkout", "CheckoutService.lineTotal", "CheckoutService.applyDiscount"} <= functions
    # Record accessors are skipped, like "skip simple getters" in an IDE debugger.
    assert "CheckoutService.Item.qty" not in functions

    calls = [c for s in steps for c in s.boundary_calls]
    assert [c["target"] for c in calls] == ["com.example.shop.PaymentGateway.charge", "com.example.shop.EventPublisher.publish"]
    assert calls[0]["args"] == ["u_42", 4763]
    assert calls[1]["args"][1] == {"user": "u_42", "amount": 4763, "charge": "ch_123"}

    vip = next(s for s in steps if s.function == "CheckoutService.applyDiscount" and any(c.name == "discount" and c.new == "490" for c in s.changes))
    assert vip.depth == 1
    assert vip.file.endswith("CheckoutService.java")
    assert any("was true" in s.narration for s in steps if s.function == "CheckoutService.applyDiscount")


@needs_jdk
def test_java_stubbed_failure(shop):
    cfg = build_config(
        "com.example.shop.CheckoutService#checkout",
        cwd=str(shop),
        input_data=shop_input(shop),
        stubs=[Boundary("com.example.shop.PaymentGateway#charge", raises="ConnectionError: payments is down")],
    )
    steps = walk(cfg)
    exc = next(s for s in steps if s.kind == "exception")
    assert "ConnectException: payments is down" in exc.exception
    assert steps[-1].result["ok"] is False


@needs_jdk
def test_java_file_target(shop):
    target = "src/main/java/com/example/shop/CheckoutService.java:applyDiscount"
    cfg = build_config(target, cwd=str(shop), input_data={"args": [6000, {"id": "u", "tier": "regular"}, "WELCOME5"]})
    assert cfg.language == "java"
    done = walk(cfg)[-1]
    assert done.result["value"] == 5500


@needs_jdk
def test_java_record_then_replay(calc, tmp_path):
    recording = tmp_path / "rec.json"
    cfg = build_config("demo.Calc#run", cwd=str(calc), input_data=[3], stubs=[Boundary("demo.Calc#fetch")], record_to=str(recording))
    steps = walk(cfg)
    assert steps[-1].result["value"] == 7
    saved = json.loads(recording.read_text())
    assert saved["calls"] == [{"target": "demo.Calc.fetch", "response": {"v": 6}}]

    steps = walk(build_config("demo.Calc#run", cwd=str(calc), input_data=[3], replay=str(recording)))
    calls = [c for s in steps for c in s.boundary_calls]
    assert calls[0]["mode"] == "replay" and calls[0]["response"] == {"v": 6}
    assert steps[-1].result["value"] == 7


@needs_jdk
def test_java_uncaught_exception(calc):
    steps = walk(build_config("demo.Calc#parse", cwd=str(calc), input_data=["x1"]))
    exc = next(s for s in steps if s.kind == "exception")
    assert exc.function == "Calc.parse" and exc.line == 19
    assert "NumberFormatException" in exc.exception
    assert steps[-1].result["ok"] is False


def test_detect_language(tmp_path):
    assert detect_language("shop.checkout:checkout", str(tmp_path)) == "python"
    assert detect_language("com.acme.Checkout#checkout", str(tmp_path)) == "java"
    assert detect_language("src/Checkout.java:checkout", str(tmp_path)) == "java"
    assert detect_language("shop.checkout:checkout", str(tmp_path), "kotlin") == "java"
    (tmp_path / "pom.xml").write_text("<project/>")
    assert detect_language("com.acme.Checkout:checkout", str(tmp_path)) == "java"
    (tmp_path / "tools.py").write_text("def main():\n    pass\n")
    assert detect_language("tools:main", str(tmp_path)) == "python"


def test_normalize_target(tmp_path):
    assert normalize_target("com.acme.Checkout#checkout", str(tmp_path)) == "com.acme.Checkout#checkout"
    assert normalize_target("com.acme.Checkout:checkout", str(tmp_path)) == "com.acme.Checkout#checkout"
    assert normalize_target("com.acme.Checkout.checkout", str(tmp_path)) == "com.acme.Checkout#checkout"
    (tmp_path / "Cart.kt").write_text("package com.acme.cart\n\nfun total(x: Int) = x\n")
    assert normalize_target("Cart.kt:total", str(tmp_path)) == "com.acme.cart.CartKt#total"
