# Codewalk

**Walk through your code like a debugger, narrated by AI, with your own input data.**

Give Codewalk a function and the data to run it with. It runs the code for real under a
debugger, stops on every line, and explains what is happening and why: which branch was
taken and because of which value, what a variable just became, what a call returned. Calls
to payment APIs, queues and databases are intercepted, so nothing real happens while you
explore. Change the input and the walk changes with it.

It is free and open source (MIT), for anyone who has to understand code they didn't
write: onboarding, code review, debugging a production payload, or learning a codebase.

![Codewalk mockup: input data on the left, highlighted code in the middle, variables and call stack on the right, narration below](docs/images/mockup.png)

*The interactive mockup that shaped the design. Open [`docs/mockup/index.html`](docs/mockup/index.html)
in a browser to try it. It is scripted in the page; the real engine is what this repo ships.*

## Quick start

```bash
pip install "codewalk[ai] @ git+https://github.com/balram-chauhan/codewalk"
git clone https://github.com/balram-chauhan/codewalk && cd codewalk/examples
codewalk run shop.checkout:checkout --input cart_vip.json
```

```text
▶ #14 apply_discount shop/checkout.py:19
    discount = int(subtotal * VIP_DISCOUNT)
    The if condition on line 18 was true, so we go inside.

  ▶ #15 apply_discount shop/checkout.py:20
    if coupon == "WELCOME5" and subtotal >= 5000:
    discount changed from 0 to 490.
...
▶ #21 checkout shop/checkout.py:38
  if receipt.get("status") != "succeeded":
  ⇄ Intercepted shop.payments.charge(["u_42", 4763]) and got back {"id": "ch_123", "status": "succeeded"}.

■ Done: returned {'status': 'ok', 'amount': 4763, 'charge_id': 'ch_123'}
```

That output is from the offline narrator. With Claude credentials the narration explains the
business logic in plain words, decides which calls are worth stepping into, and flags risks.
To turn it on, sign in with `ant auth login` (or set `ANTHROPIC_API_KEY`).

## What you can do

| You want to | Run |
|---|---|
| Walk through a function | `codewalk run app/orders.py:place_order --kwargs '{"order_id": 7}'` |
| Steer it yourself | add `-i`, then choose step in, step over or step out at each pause |
| Ask a specific question | `--goal "why does a VIP get this price?"` |
| See what happens if a service fails | `--stub-raise 'shop.payments.charge=TimeoutError: slow'` |
| Try a different response | `--stub 'shop.payments.charge={"status": "declined"}'` |
| Record real responses once | `--record calls.json` (calls really go out) |
| Replay them offline, any number of times | `--replay calls.json` |
| Share a narrated run in a PR | `--save walk.json`, then `codewalk replay walk.json` |
| Use it from VS Code | install the extension in [`vscode/`](vscode/README.md) |

Targets are `module:function`, `path/to/file.py:function` or `module:Class.method`
(for a method, walk through a small function that creates the object and calls it).
Input is JSON: `{"args": [...], "kwargs": {...}}`, or an object of keyword arguments.

## Side effects: stub, record, replay, live

Walking through code should never charge a card or publish a real message. Each boundary
you list (HTTP clients, queue producers, DB writes, anything callable) runs in one of four modes:

- **stub** (default): the real call never happens. Codewalk shows what would have gone out
  and returns the response you configured, or raises the error you configured.
- **record**: the real call runs once, and its response is saved to a file.
- **replay**: answered from that file, fully offline.
- **live**: the real call runs and is logged. For local or sandbox environments only.

Put the boundaries for a project in `codewalk.json`, next to your code or at the workspace root:

```json
{
  "python_path": ["src"],
  "goal": "explain the pricing rules",
  "boundaries": [
    {"target": "shop.payments.charge", "response": {"id": "ch_123", "status": "succeeded"}},
    {"target": "shop.events.publish"},
    {"target": "shop.inventory.reserve", "raises": "TimeoutError: inventory is slow"}
  ]
}
```

A boundary is patched where it is looked up, like `unittest.mock.patch`: if your code does
`from shop.payments import charge`, stub `yourmodule.charge`.

## How it works

```
┌──────────────┐  JSON-RPC (stdio)  ┌─────────────────────────────────┐   DAP   ┌──────────┐
│ VS Code      │ ─────────────────▶ │ codewalk engine (Python)        │ ──────▶ │ debugpy  │──▶ your code
│ CLI          │ ◀───────────────── │  step loop · boundaries · diff  │ ◀────── │ adapter  │
│ (any editor) │    narrated steps  │  narrator: Claude or rules      │         └──────────┘
└──────────────┘                    └─────────────────────────────────┘
```

- **Real execution through the Debug Adapter Protocol.** DAP is the protocol VS Code and other
  editors use to talk to debuggers. Codewalk drives `debugpy` with it, so the values you see are
  real. Supporting another language means plugging in its adapter (js-debug, java-debug, delve).
- **Only your code.** Library and framework frames are skipped (`justMyCode`), and the
  narrator can step over plumbing or out of uninteresting functions.
- **AI narrator.** At each pause Claude gets the line, the surrounding source, the variables, what
  changed, return values and boundary calls, and returns a short explanation, the next move
  (step in, over or out) and any risk it sees. The default model is `claude-opus-5-5`; change it
  with `--model` or `CODEWALK_MODEL`. Without credentials, or if a request fails, the offline
  rule narrator takes over, so a walkthrough never breaks.
- **Editor-agnostic core.** All logic lives in the engine. Editor plugins only start
  `codewalk serve`, send `walkthrough/start` and `walkthrough/next`, highlight the line and show the
  narration. The protocol is documented in [`src/codewalk/server.py`](src/codewalk/server.py).

## VS Code extension

The extension in [`vscode/`](vscode/README.md) adds a **▶ Walk through** link above every Python
function. Pick an input (a JSON file, typed JSON, or the last one you used), and a panel opens
beside your code with the narration, the variables that changed, the boundary calls and
**Next / Step in / Step over / Step out / Auto-play** buttons, while the current line is
highlighted in the editor.

## Roadmap

- JavaScript/TypeScript through js-debug, then Java/Kotlin through java-debug
- IntelliJ platform plugin (one plugin for IntelliJ, PyCharm, WebStorm, GoLand)
- "Follow this message": step from a queue publish into the consumer, with that payload
- Web viewer for saved walkthroughs, to attach to PRs
- Auto-detect common boundaries (requests, httpx, boto3, Kafka and SQS clients)

## Development

```bash
python -m venv .venv && .venv/bin/pip install -e ".[dev]"
.venv/bin/pytest                      # engine, narrators, server and CLI
cd vscode && npm install && npm run compile
```

To try the extension, open `vscode/` in VS Code and press F5, then open `examples/` in the new window.

Contributions are welcome: see [CONTRIBUTING.md](CONTRIBUTING.md).

## License

[MIT](LICENSE). Use it, change it, ship it.
