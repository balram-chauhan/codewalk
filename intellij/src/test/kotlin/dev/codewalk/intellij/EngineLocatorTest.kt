package dev.codewalk.intellij

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EngineLocatorTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val root get() = tmp.root
    private val home get() = File(root, "home")

    private fun install(path: String, executable: Boolean = true): File =
        File(root, path).apply {
            parentFile.mkdirs()
            writeText("")
            setExecutable(executable)
        }

    private fun find(env: Map<String, String> = emptyMap(), windows: Boolean = false) =
        EngineLocator.find(windows, env, home, root)

    @Test
    fun findsNothingWhenNotInstalled() = assertNull(find())

    @Test
    fun prefersPipxOverHomebrew() {
        val brew = install("opt/homebrew/bin/codewalk")
        assertEquals(brew, find())
        val pipx = install("home/.local/bin/codewalk")
        assertEquals(pipx, find())
        val custom = install("custom/codewalk")
        assertEquals(custom, find(mapOf("PIPX_BIN_DIR" to custom.parent)))
    }

    @Test
    fun takesTheNewestPython() {
        install("home/Library/Python/3.9/bin/codewalk")
        val newest = install("home/Library/Python/3.12/bin/codewalk")
        assertEquals(newest, find())
    }

    @Test
    fun skipsFilesThatCannotRun() {
        install("home/.local/bin/codewalk", executable = false)
        assertNull(find())
    }

    @Test
    fun findsWindowsScripts() {
        val exe = install("local/Programs/Python/Python312/Scripts/codewalk.exe")
        assertEquals(exe, find(mapOf("LOCALAPPDATA" to File(root, "local").path), windows = true))
    }
}
