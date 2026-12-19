# Codewalk for VS Code

Walk through a Python function line by line with your own input data, narrated by AI.

1. Install the engine for the interpreter your project uses:
   `pip install "codewalk[ai] @ git+https://github.com/balram-chauhan/codewalk"`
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
| `codewalk.narrator` | `auto` | `claude`, `rules` (offline) or `auto` (Claude when credentials exist). |
| `codewalk.model` | empty | Claude model; default `claude-opus-5-5`. |
| `codewalk.autoPlayDelayMs` | `1800` | Pause between auto-play steps. |
| `codewalk.codeLens` | `true` | Show **▶ Walk through** above functions. |

For AI narration, sign in with `ant auth login` or set `ANTHROPIC_API_KEY` in the environment VS Code starts from.
