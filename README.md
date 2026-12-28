# Codewalk

**Walk through your code like a debugger, narrated by AI, with your own input data.**

You pick a function and give it some input. Codewalk runs the real code under a debugger, stops
on each line and tells you in plain words what is happening: which branch it took and why, what a
variable just became, what a call returned. Calls to payment APIs, queues and databases are
intercepted, so nothing real happens while you explore.

It's free and open source (MIT). It's for anyone who has to understand code they didn't write:
onboarding, code review, debugging a production payload, or learning a new codebase.

![Codewalk mockup: input data on the left, highlighted code in the middle, variables and call stack on the right, narration below](docs/images/mockup.png)

*The design mockup. Open [`docs/mockup/index.html`](docs/mockup/index.html) in a browser to click
through it.*

## What's supported

| | Python | Java | Kotlin |
|---|:---:|:---:|:---:|
| Command line (`codewalk run`) | ✅ | ✅ | ✅ |
| IntelliJ IDEA, PyCharm and other JetBrains IDEs | ✅ | ✅ | ✅ |
| VS Code | ✅ | ✅ | ✅ |
| AI agents over MCP (Claude Code, Cursor, Copilot, JetBrains AI) | ✅ | ✅ | ✅ |

**You need:** Python 3.10 or newer for the Codewalk engine, on every platform. For Java and
Kotlin you also need a JDK 11 or newer. The code you walk through can target Java 8 or newer.

Kotlin goes through the same Java support. It's newer and less tested than Java and Python.

## Features

**Runs your real code**
- Your function runs for real under a debugger, with the input you give it as JSON
- Pauses on every line and shows the line, the local variables, what changed and what calls returned
- Step into, step over, step out, or let the narrator pick the next move; auto-play steps on its own
- Skips library and framework code, and in Java also simple getters and record accessors
- Stops and explains exceptions that your code doesn't catch
- A step limit, so a long loop can't run forever

**Explains it in plain words**
- Says why the code took each branch, using the actual values
- Decides which calls are worth stepping into and which are plumbing
- Points out risks it can see, like publishing a message before saving, or money stored as a float
- Tell it what you want to understand ("why does a VIP get this price?") and it focuses on that
- Without any AI, an offline narrator still describes every step

**Never touches real systems by accident**
- Intercepts payment calls, HTTP clients, queue producers and database writes, and shows what would have been sent
- Returns the responses you set up, or raises the errors you set up, to try failure paths
- Records real responses once and replays them offline, as often as you like
- Live mode, for local or sandbox environments only
- Java: instance methods get their dependencies made for them, and any interface dependency becomes a stand-in whose calls are intercepted

**Keeps your code private**
- Codewalk has no AI service of its own; it uses the model you already have
- In VS Code: the model already in your editor, such as GitHub Copilot
- In AI agents: the agent's own model, over MCP
- Your company's LLM gateway or a local model such as Ollama or LM Studio
- The Anthropic API only if you turn it on

**Fits your project**
- Java and Kotlin: uses the module classpath and JDK from IntelliJ, or reads them from Maven or Gradle
- Java input binding uses Jackson when your project has it, and handles records, beans, enums, lists, maps and dates otherwise
- One `codewalk.json` per project for stubs, classpath and narration settings
- Save a narrated walkthrough and replay it later, for example in a pull request

## Install

```bash
pipx install "git+https://github.com/balram-chauhan/codewalk"
# or: pip install "codewalk @ git+https://github.com/balram-chauhan/codewalk"
```

That gives you the `codewalk` command. The IDE plugins use it too.

- **IntelliJ / PyCharm / other JetBrains IDEs:** download `codewalk-intellij-*.zip` from the latest
  [CI run](https://github.com/balram-chauhan/codewalk/actions) (or build it with
  `cd intellij && ./gradlew buildPlugin`), then **Settings > Plugins > ⚙ > Install Plugin from Disk**.
- **VS Code:** see [`vscode/README.md`](vscode/README.md).

## How to use it

### In IntelliJ IDEA (and other JetBrains IDEs)

1. Click the **▶** in the gutter next to a method, or right-click inside a method and choose
   **Walk Through This Function**.
2. The input box starts with a sample made from the method's parameters. Change the values to the case
   you want to see, and optionally say what you want to understand. Your input is remembered.
3. Codewalk builds the module, then the **Codewalk** tool window opens. The current line is
   highlighted in the editor with the narration at the end of it.
4. Click **Next Step** to follow the narrator, or **Step Into / Step Over / Step Out** to steer.
   **Auto-Play** keeps going on its own. Click any earlier step to jump back to that line.
5. Click **Edit Input** (the pencil, or the link under the explanation) to change the input and run again.
   **Walk Again** repeats the last run with the same input.

The line under each explanation says who wrote it. Until you connect a model, that is the offline
rules, not AI. To turn AI on, open **Settings > Tools > Codewalk** and click **Find a Model on This
Computer** if you run Ollama or LM Studio, or fill in your company's gateway. Then click **Walk Again**.

### In VS Code

Click **▶ Walk through** above a Python function or a Java or Kotlin method. Pick the input, and a
panel opens beside your code. Details are in [`vscode/README.md`](vscode/README.md).

### On the command line

Python:

```bash
git clone https://github.com/balram-chauhan/codewalk && cd codewalk/examples
codewalk run shop.checkout:checkout --input cart_vip.json
```

Java (compile first, with `mvn compile` or `gradle classes`):

```bash
cd codewalk/examples/java-shop && mvn -q compile
codewalk run com.example.shop.CheckoutService#checkout --input cart_vip.json
```

```text
  ▶ #16 CheckoutService.applyDiscount src/main/java/com/example/shop/CheckoutService.java:42
    discount = (long) (subtotal * VIP_DISCOUNT);
    The if condition on line 41 was true, so we go inside. CheckoutService.User.tier() returned "vip".

  ▶ #17 CheckoutService.applyDiscount src/main/java/com/example/shop/CheckoutService.java:44
    if ("WELCOME5".equals(coupon) && subtotal >= 5000) {
    discount changed from 0 to 490.
...
▶ #24 CheckoutService.checkout src/main/java/com/example/shop/CheckoutService.java:65
  if (!"succeeded".equals(receipt.status())) {
  receipt is now Receipt[id=ch_123, status=succeeded].

■ Done: returned Result[status=ok, amount=4763, chargeId=ch_123]
```

That output comes from the offline narrator. With a model connected, the narration explains the
business logic instead of just the mechanics.

| You want to | Add this |
|---|---|
| Steer it yourself | `-i`, then pick step in, over or out at each pause |
| Ask a specific question | `--goal "why does a VIP get this price?"` |
| See what happens if a service fails | `--stub-raise 'com.example.shop.PaymentGateway#charge=TimeoutError: slow'` |
| Try a different response | `--stub 'shop.payments.charge={"status": "declined"}'` |
| Record real responses once | `--record calls.json` (the calls really go out) |
| Replay them offline | `--replay calls.json` |
| Share a narrated run | `--save walk.json`, then `codewalk replay walk.json` |
| Pick the language yourself | `--lang java` (it's usually detected) |
| Give the Java classpath | `--classpath target/classes:libs/*` |

### From an AI agent (MCP)

`codewalk mcp` is an MCP server. Your agent runs the walkthrough and explains it with its own model,
so Codewalk calls no model at all.

```bash
claude mcp add codewalk -- codewalk mcp          # Claude Code
```

```jsonc
// Cursor: .cursor/mcp.json
{ "mcpServers": { "codewalk": { "command": "codewalk", "args": ["mcp"] } } }

// VS Code (Copilot agent mode): .vscode/mcp.json
{ "servers": { "codewalk": { "type": "stdio", "command": "codewalk", "args": ["mcp"] } } }
```

In JetBrains AI Assistant or Junie, add an MCP server with the command `codewalk mcp`.

Then ask something like *"walk me through `CheckoutService#checkout` with a VIP cart and a declined payment"*.

## Choosing what to run

**Targets**

| Language | Write the target as |
|---|---|
| Python | `module:function`, `path/to/file.py:function` or `module:Class.method` |
| Java | `com.acme.Checkout#checkout` or `src/main/java/com/acme/Checkout.java:checkout` |
| Kotlin | `com.acme.Checkout#checkout`, or `com.acme.CartKt#total` for a top-level function |

**Input** is JSON:

- **Python:** an object of keyword arguments, a list of positional arguments, or `{"args": [...], "kwargs": {...}}`.
- **Java and Kotlin:** a list with one JSON value per parameter, like `[{"items": [...]}, "VIP"]`.
  Each value becomes the parameter's type: records, classes with fields, enums, lists, maps,
  `BigDecimal`, `LocalDate` and so on. If your project has Jackson, Codewalk uses it, so your
  `@JsonProperty` names and custom deserializers apply.
- **Java instance methods:** Codewalk creates the object through its constructor. Each interface
  dependency, such as a repository or an API client, gets a stand-in whose calls are intercepted.
  Each class dependency is created the same way.

## Side effects: stub, record, replay, live

Walking through code should never charge a card or publish a real message. List the calls that
reach the outside world in `codewalk.json` as boundaries. Each one runs in one of four modes:

- **stub** (the default): the real call never happens. Codewalk shows what would have gone out and
  returns the response you set, or raises the error you set.
- **record**: the real call runs once, and its response is saved to a file.
- **replay**: answers come from that file, fully offline.
- **live**: the real call runs and is logged. For local or sandbox environments only.

```json
{
  "boundaries": [
    {"target": "com.example.shop.PaymentGateway#charge", "response": {"id": "ch_123", "status": "succeeded"}},
    {"target": "com.example.shop.EventPublisher#publish"},
    {"target": "com.example.shop.Inventory#reserve", "raises": "TimeoutException: inventory is slow"}
  ]
}
```

- **Python:** a boundary is replaced where it is looked up, like `unittest.mock.patch`. If your code
  does `from shop.payments import charge`, stub `yourmodule.charge`.
- **Java:** name the method on the class or interface. Codewalk intercepts it in every class that
  implements or overrides it. A stubbed checked exception that the method doesn't declare is
  wrapped the way real code would wrap it.

## Choosing the model

Codewalk runs your code on your machine. The only thing that reads it is the model you choose:

| You use | Who explains the code | What Codewalk sends, and where |
|---|---|---|
| **VS Code** (default there) | The model already in VS Code, such as GitHub Copilot | Nothing itself. VS Code routes the request as it does for your other chats. |
| **An AI agent** over MCP | The agent's own model | Nothing itself. The agent narrates. |
| **Company gateway or local model** | That model (any OpenAI-compatible endpoint: Ollama, LM Studio, vLLM, an internal gateway) | Each step's facts go to the URL you configure, and nowhere else. |
| **Nothing configured** | The offline narrator | Nothing. |
| **Anthropic API** (opt-in) | Claude | Each step's facts go to Anthropic. Only with `--narrator anthropic` or the setting. |

"Each step's facts" means the current line, about 25 lines of source around it, the local
variables and the intercepted calls for that step.

To use a gateway or local model, add this to `codewalk.json` (or set `CODEWALK_LLM_BASE_URL`,
`CODEWALK_LLM_MODEL` and, if needed, `CODEWALK_LLM_API_KEY`). In IntelliJ you can set it in
**Settings > Tools > Codewalk** instead.

```json
{ "narrator": { "base_url": "http://localhost:11434/v1", "model": "llama3.1", "api_key_env": "CODEWALK_LLM_API_KEY" } }
```

For the Anthropic API: `pip install "codewalk[anthropic] @ git+https://github.com/balram-chauhan/codewalk"`,
sign in with `ant auth login` (or set `ANTHROPIC_API_KEY`), and run with `--narrator anthropic`.

## `codewalk.json` reference

Put it at the project root, or next to the code. Every key is optional.

| Key | What it does |
|---|---|
| `boundaries` | Calls to intercept, see above |
| `goal` | What you usually want to understand |
| `max_steps`, `max_depth` | Stop after this many steps (300); step into calls up to this depth (4) |
| `narrator` | Model settings, see above |
| `language` | `python` or `java` (`kotlin` works too). Usually detected. |
| `python_path` | Python: folders to import from, such as `["src"]` |
| `python` | Python: the interpreter that runs your code |
| `classpath` | Java: classpath entries, globs allowed. Default: `target/classes` or `build/classes/...` plus the dependencies Maven or Gradle report |
| `source_paths` | Java: source folders. Default: `src/main/java`, `src/main/kotlin` and the test folders |
| `java` | Java: the `java` that runs your code. Default: `JAVA_HOME`, then `PATH` |
| `vm_args` | Java: extra JVM options, such as `["-Dspring.profiles.active=dev"]` |
| `step_filters` | Java: more packages to never step into, such as `["com.acme.generated.*"]` |

## How it works

```
┌────────────────┐  JSON-RPC  ┌──────────────────────────────┐  DAP  ┌───────────────────────┐
│ IntelliJ       │ ─────────▶ │ codewalk engine (Python)     │ ────▶ │ debugpy      (Python) │──▶ your code
│ VS Code · CLI  │ ◀───────── │  step loop · boundaries      │ ◀──── │ Codewalk JDI (Java,   │
│ agents (MCP)   │   steps    │  narrator: yours, or offline │       │   Kotlin)             │
└────────────────┘            └──────────────────────────────┘       └───────────────────────┘
```

- **Real execution through the Debug Adapter Protocol (DAP).** Python runs under `debugpy`. Java
  and Kotlin run under Codewalk's own small debug adapter, built on the JDK's debugger interface
  (JDI). It ships as source and is compiled once with your JDK, so nothing is downloaded.
- **One engine, thin plugins.** All the logic is in the engine. The IntelliJ and VS Code plugins only
  start `codewalk serve`, ask for steps, move the highlight and show the narration. The protocol is
  documented in [`src/codewalk/server.py`](src/codewalk/server.py), so a plugin for another editor
  is a few hundred lines.
- **Narration never breaks a walkthrough.** If a model is missing or a request fails, the offline
  narrator takes over for that step.

## Roadmap

- JavaScript and TypeScript through js-debug
- "Follow this message": step from a queue publish into the consumer, with that payload
- A web viewer for saved walkthroughs, to attach to pull requests
- Detect common boundaries on its own (HTTP clients, AWS SDK, Kafka and SQS clients, JDBC)
- Spring: create beans from the application context instead of the built-in wiring
- Publish to PyPI, the JetBrains Marketplace and the VS Code Marketplace

## Development

```bash
python -m venv .venv && .venv/bin/pip install -e ".[dev]"
.venv/bin/pytest                       # engine, Java adapter (needs a JDK), server and CLI
cd vscode && npm install && npm test   # VS Code extension
cd intellij && ./gradlew buildPlugin   # IntelliJ plugin; ./gradlew runIde opens a test IDE
```

Contributions are welcome: see [CONTRIBUTING.md](CONTRIBUTING.md).

## License

[MIT](LICENSE). Use it, change it, ship it.
