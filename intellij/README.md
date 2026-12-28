# Codewalk for IntelliJ IDEA and other JetBrains IDEs

Walk through a Java, Kotlin or Python function line by line with your own input data, narrated by AI.
Works in IntelliJ IDEA (Community and Ultimate), PyCharm, Android Studio and the other JetBrains IDEs,
version 2024.3 or newer. Java and Kotlin need the Java plugin, which IntelliJ IDEA and Android Studio have.

1. Install the engine: `pipx install "git+https://github.com/balram-chauhan/codewalk"`.
2. Install the plugin: **Settings > Plugins > ⚙ > Install Plugin from Disk**, and pick the zip
   (from a CI run, or `./gradlew buildPlugin`, which writes `build/distributions/`).
3. Click **▶** next to a method, or right-click inside one and choose **Walk Through This Function**.
4. Change the sample input to the case you want to see. Codewalk builds the module, runs the method with the module's classpath and
   JDK, and opens the **Codewalk** tool window.
5. **Edit Input** in the tool window changes the input and runs again.

**Settings > Tools > Codewalk** sets the engine command and who explains the code. The default is offline rules,
without AI. **Find a Model on This Computer** fills in a running Ollama or LM Studio. You can also use your
organization's gateway or a local model, offline rules, or the Anthropic API if you opt in.
To use the model of an AI assistant instead, add `codewalk mcp` as an MCP server in that assistant.

Boundaries (HTTP, queues, DB writes) are stubbed from `codewalk.json` at the project root. See the
[main README](../README.md#side-effects-stub-record-replay-live).

## Development

`./gradlew runIde` starts a test IDE with the plugin. `./gradlew test buildPlugin` runs the tests and
builds the zip. The plugin is a thin client of `codewalk serve`; see `src/codewalk/server.py`.
