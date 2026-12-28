package dev.codewalk.intellij

import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.module.Module
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.SmartPsiElementPointer

/** What to walk through: an engine target such as "com.acme.Checkout#checkout" or "shop/checkout.py:checkout". */
data class WalkTarget(
    val target: String,
    val language: String, // "python" or "java"
    val displayName: String,
    val file: VirtualFile?,
    /** Language-specific start parameters for `walkthrough/start` (classpath, interpreter, ...). */
    val launch: Map<String, Any?> = emptyMap(),
    val module: Module? = null,
    /** Where the function is in the code, to look at it again after an edit. */
    val anchor: SmartPsiElementPointer<PsiElement>? = null,
    /** JSON to start the input dialog with, made from the function's parameters. */
    val sample: String? = null,
)

/**
 * Finds the function at a place in the code. Java/Kotlin support registers one
 * when the IDE has the Java plugin; Python support works from the text, so it
 * runs in any JetBrains IDE.
 */
interface TargetProvider {
    fun targetAt(element: PsiElement): WalkTarget?

    /** Example input for the function at [element], as JSON text. Runs in a read action off the UI thread. */
    fun sampleInput(element: PsiElement): String? = null

    /** Gets the code ready to run (for example, compiles the module), then calls [ready] on the UI thread. */
    fun prepare(project: Project, target: WalkTarget, ready: (WalkTarget) -> Unit, failed: (String) -> Unit) = ready(target)

    fun handles(target: WalkTarget): Boolean

    companion object {
        val EP: ExtensionPointName<TargetProvider> = ExtensionPointName.create("dev.codewalk.targetProvider")

        fun targetAt(element: PsiElement): Pair<TargetProvider, WalkTarget>? {
            for (provider in EP.extensionList) {
                val target = provider.targetAt(element) ?: continue
                return provider to target
            }
            return null
        }
    }
}

/** Python functions from the text alone, like the VS Code extension: no Python plugin needed. */
object PythonFunctions {
    data class Found(val qualname: String, val line: Int)

    private val def = Regex("""^(\s*)(?:async\s+)?def\s+([A-Za-z_]\w*)\s*\(""")
    private val cls = Regex("""^(\s*)class\s+([A-Za-z_]\w*)\b""")

    private fun indentOf(text: String) = text.length - text.trimStart().length

    private fun ignorable(text: String) = text.isBlank() || text.trimStart().startsWith("#")

    /** Every def in the file with its qualified name, e.g. "Cart.total". Lines are 0-based. */
    fun list(lines: List<String>): List<Found> {
        data class Scope(val indent: Int, val name: String, val isDef: Boolean)
        val scope = ArrayDeque<Scope>()
        val found = mutableListOf<Found>()
        lines.forEachIndexed { i, text ->
            if (ignorable(text)) return@forEachIndexed
            val indent = indentOf(text)
            while (scope.isNotEmpty() && scope.last().indent >= indent) scope.removeLast()
            val d = def.find(text)
            val c = cls.find(text)
            if (d != null) {
                // Functions nested inside functions can't be called from outside.
                if (scope.none { it.isDef }) found += Found((scope.map { it.name } + d.groupValues[2]).joinToString("."), i)
                scope.addLast(Scope(indent, d.groupValues[2], true))
            } else if (c != null) {
                scope.addLast(Scope(indent, c.groupValues[2], false))
            }
        }
        return found
    }

    /** The innermost callable function that contains [line] (0-based). */
    fun at(lines: List<String>, line: Int): Found? {
        var best: Found? = null
        for (fn in list(lines)) {
            if (fn.line > line) break
            val indent = indentOf(lines[fn.line])
            var end = lines.size
            for (i in fn.line + 1 until lines.size) {
                if (!ignorable(lines[i]) && indentOf(lines[i]) <= indent) {
                    end = i
                    break
                }
            }
            if (line < end) best = fn
        }
        return best
    }
}
