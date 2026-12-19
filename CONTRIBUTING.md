# Contributing to Codewalk

Thanks for helping. Codewalk is a volunteer, non-commercial project.

- **Bugs and ideas:** open an issue with the target, the input JSON and what you expected.
- **Code:** fork, branch, and open a pull request. Keep changes focused and add a test.
- **Engine (Python):** `pip install -e ".[dev]"` then `pytest`. Tests run real walkthroughs through debugpy.
- **VS Code extension:** `cd vscode && npm install && npm run compile`, then F5 in VS Code.
- **New language or editor:** the engine speaks DAP to debug adapters and JSON-RPC to editors
  (see `src/codewalk/server.py`). An editor plugin should stay thin: start `codewalk serve`,
  send requests, render steps.

By contributing you agree that your contribution is licensed under the MIT License.
