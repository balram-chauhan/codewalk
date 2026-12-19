# Codewalk for VS Code

Walk through a Python function or a Java or Kotlin method line by line with your own input data, narrated by AI.

Narration uses the language model **already in VS Code**, such as GitHub Copilot, through the
VS Code Language Model API. Codewalk sends your code nowhere itself. The first time, VS Code asks
you to allow Codewalk to use that model.

1. Install the engine for the interpreter your project uses:
   `pip install "codewalk @ git+https://github.com/balram-chauhan/codewalk"`.
   For Java and Kotlin you also need a JDK 11+, and the project compiled (`mvn compile` or
   `gradle classes`). Codewalk reads the classpath from Maven or Gradle, or from `"classpath"` in
   `codewalk.json`.
2. Click **▶ Walk through** above a function (or right-click inside it and choose
   **Codewalk: Walk through this function**).
3. Pick the input: a JSON file, typed JSON, or the input you used last time. Optionally say what
   you want to understand.
4. Use **Next** to follow the narrator, or **Step in / Step over / Step out** to steer.
   **Auto-play** steps on its own.

Boundaries (HTTP, queues, DB writes) are stubbed from `codewalk.json` in your workspace. See the
[main README](https://github.com/balram-chauhan/codewalk#side-effects-stub-record-replay-live).

## Settings

| Setting | Default | |
|---|---|---|
| `codewalk.python` | empty | Interpreter with codewalk installed. Empty: `python.defaultInterpreterPath`, then `python3`. |
| `codewalk.narrator` | `ide` | `ide`: VS Code's own model. `endpoint`: your gateway or local model from `codewalk.json`. `rules`: offline. `anthropic`: opt in to the Anthropic API. |
| `codewalk.ideModelFamily` | empty | With `ide`: prefer this model family, such as `gpt-4o` or `claude-sonnet`. |
| `codewalk.model` | empty | Model name for `endpoint` or `anthropic`. |
| `codewalk.autoPlayDelayMs` | `1800` | Pause between auto-play steps. |
| `codewalk.codeLens` | `true` | Show **▶ Walk through** above Python functions and Java/Kotlin methods. |

With no model in VS Code, Codewalk falls back to offline narration, so the walkthrough still works.
