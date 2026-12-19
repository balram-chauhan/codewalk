# Contributing to Codewalk

Thanks for helping. Codewalk is a volunteer, non-commercial project.

- **Bugs and ideas:** open an issue with the target, the input JSON and what you expected.
- **Code:** fork, branch, and open a pull request. Keep changes focused and add a test.
- **Engine (Python):** `pip install -e ".[dev]"` then `pytest`. Tests run real walkthroughs through debugpy,
  and through the Java adapter when a JDK is installed.
- **Java adapter:** Java sources in `src/codewalk/java/src/`. `adapter/` is the DAP server on JDI (JDK 11+);
  `runner/` runs inside the user's JVM, so it must stay Java 8 compatible and dependency-free.
  Set `CODEWALK_DEBUG=/tmp/jdi.log` to log every JDI event.
- **VS Code extension:** `cd vscode && npm install && npm run compile`, then F5 in VS Code.
- **IntelliJ plugin:** `cd intellij && ./gradlew runIde` opens a test IDE with the plugin; `./gradlew buildPlugin`
  makes the zip. Java/Kotlin code that needs the Java plugin goes in the `jvm` package and `codewalk-jvm.xml`.
- **New language or editor:** the engine speaks DAP to debug adapters and JSON-RPC to editors
  (see `src/codewalk/server.py`). An editor plugin should stay thin: start `codewalk serve`,
  send requests, render steps.

By contributing you agree that your contribution is licensed under the MIT License.
