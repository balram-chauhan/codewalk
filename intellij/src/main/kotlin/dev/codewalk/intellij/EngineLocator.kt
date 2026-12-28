package dev.codewalk.intellij

import java.io.File

/**
 * Finds an installed `codewalk` that isn't on the IDE's PATH. An IDE opened from the macOS Dock
 * or a desktop launcher can miss the folders a terminal has, such as `~/.local/bin`, where pipx installs.
 */
object EngineLocator {
    /** Codewalk isn't on PyPI, so it installs from the repository. */
    const val PACKAGE_URL = "git+https://github.com/balram-chauhan/codewalk"
    const val INSTALL_COMMAND = "pipx install \"$PACKAGE_URL\""

    const val NOT_INSTALLED = "The Codewalk engine was not found. Run this in a terminal (it needs Python 3.10 or newer): " +
        "$INSTALL_COMMAND. Then start the walkthrough again. If it is installed already, set the full path of " +
        "codewalk in Settings > Tools > Codewalk."

    /** The first executable `codewalk` in the usual install folders, or null. */
    fun find(
        windows: Boolean,
        env: Map<String, String> = System.getenv(),
        home: File = File(System.getProperty("user.home")),
        root: File = File("/"),
    ): File? {
        val name = if (windows) "codewalk.exe" else "codewalk"
        return folders(windows, env, home, root).map { File(it, name) }.firstOrNull { it.isFile && it.canExecute() }
    }

    private fun folders(windows: Boolean, env: Map<String, String>, home: File, root: File): List<File> {
        // pipx and uv
        val tools = listOfNotNull(env["PIPX_BIN_DIR"]?.takeIf { it.isNotBlank() }?.let(::File), File(home, ".local/bin"))
        if (windows) {
            // pip install --user, then the python.org installer
            return tools +
                versions(env["APPDATA"]?.let { File(it, "Python") }, "Scripts") +
                versions(env["LOCALAPPDATA"]?.let { File(it, "Programs/Python") }, "Scripts")
        }
        return tools +
            File(root, "opt/homebrew/bin") +
            File(root, "usr/local/bin") +
            // macOS: pip install --user, then the python.org installer
            versions(File(home, "Library/Python"), "bin") +
            versions(File(root, "Library/Frameworks/Python.framework/Versions"), "bin")
    }

    /** [sub] of each Python version folder in [parent] ("3.12", "Python312"), newest first. */
    private fun versions(parent: File?, sub: String): List<File> =
        parent?.listFiles { f -> f.isDirectory }.orEmpty()
            .mapNotNull { dir -> minorVersion(dir.name)?.let { it to File(dir, sub) } }
            .sortedByDescending { it.first }
            .map { it.second }

    private fun minorVersion(name: String): Int? =
        Regex("""(?:Python)?3\.?(\d+)(?:-\d+)?""").matchEntire(name)?.groupValues?.get(1)?.toIntOrNull()
}
