import { strict as assert } from "assert";
import { test } from "node:test";
import { parseNarration } from "../narration";
import { functionAt, listFunctions } from "../targets";

test("parses a fenced JSON answer", () => {
  const n = parseNarration('```json\n{"narration": "VIPs get 10% off.", "action": "step_in", "risk": ""}\n```', { depth: 0 });
  assert.deepEqual(n, { narration: "VIPs get 10% off.", action: "step_in", risk: "" });
});

test("caps step_in at the depth limit and rejects junk", () => {
  assert.equal(parseNarration('{"narration": "x", "action": "step_in"}', { depth: 4 })?.action, "step_over");
  assert.equal(parseNarration('{"narration": "x", "action": "jump"}', { depth: 0 })?.action, "step_over");
  assert.equal(parseNarration("I can't help with that.", { depth: 0 }), undefined);
  assert.equal(parseNarration('{"action": "step_in"}', { depth: 0 }), undefined);
});

test("finds functions and the one around the cursor", () => {
  const src = ["class Cart:", "    def total(self):", "        def inner():", "            return 1", "        return inner()", "", "async def top():", "    pass"];
  assert.deepEqual(listFunctions(src).map((f) => f.qualname), ["Cart.total", "top"]);
  assert.equal(functionAt(src, 3)?.qualname, "Cart.total");
  assert.equal(functionAt(src, 7)?.qualname, "top");
  assert.equal(functionAt(["x = 1", "def f():", "    pass"], 0), undefined);
});
