package dev.codewalk.intellij

import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorCustomElementRenderer
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.LogicalPosition
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.JBColor
import com.intellij.xdebugger.ui.DebuggerColors
import java.awt.Graphics
import java.awt.Rectangle

/** The moving highlight on the current line, and the narration at the end of it. */
class EditorDecor(private val project: Project) {
    private var highlighter: RangeHighlighter? = null
    private var highlightedEditor: Editor? = null
    private var inlay: Inlay<*>? = null

    fun show(step: Step, inlineNarration: Boolean) {
        clear()
        val path = step.file ?: return
        val line = (step.line ?: return) - 1
        val file = LocalFileSystem.getInstance().findFileByPath(path)
            ?: LocalFileSystem.getInstance().refreshAndFindFileByPath(path)
            ?: return
        val editor = FileEditorManager.getInstance(project)
            .openTextEditor(OpenFileDescriptor(project, file, line, 0), false) ?: return
        if (line < 0 || line >= editor.document.lineCount) return
        val attributes = EditorColorsManager.getInstance().globalScheme.getAttributes(DebuggerColors.EXECUTIONPOINT_ATTRIBUTES)
        highlighter = editor.markupModel.addLineHighlighter(line, DebuggerColors.EXECUTION_LINE_HIGHLIGHTERLAYER, attributes)
        highlightedEditor = editor
        editor.caretModel.moveToLogicalPosition(LogicalPosition(line, 0))
        editor.scrollingModel.scrollTo(LogicalPosition(line, 0), ScrollType.MAKE_VISIBLE)
        val text = step.exception?.let { "✖ $it" } ?: step.narration
        if (inlineNarration && text.isNotBlank()) {
            val shown = if (text.length > 160) text.take(159) + "…" else text
            inlay = editor.inlayModel.addAfterLineEndElement(
                editor.document.getLineEndOffset(line), true, NarrationRenderer(shown, step.risk.isNotBlank() || step.exception != null),
            )
        }
    }

    fun clear() {
        highlighter?.let { h -> highlightedEditor?.markupModel?.removeHighlighter(h) }
        highlighter = null
        highlightedEditor = null
        inlay?.dispose()
        inlay = null
    }
}

private class NarrationRenderer(private val text: String, private val warn: Boolean) : EditorCustomElementRenderer {
    private val color = JBColor(0x5B6B7E, 0x8FA1B3)
    private val warnColor = JBColor(0xB35C00, 0xE0A050)

    private fun font(editor: Editor) = editor.colorsScheme.getFont(EditorFontType.ITALIC)

    override fun calcWidthInPixels(inlay: Inlay<*>): Int {
        val editor = inlay.editor
        return editor.contentComponent.getFontMetrics(font(editor)).stringWidth(text) + 32
    }

    override fun paint(inlay: Inlay<*>, g: Graphics, targetRegion: Rectangle, textAttributes: TextAttributes) {
        val editor = inlay.editor
        val font = font(editor)
        val metrics = g.getFontMetrics(font)
        g.font = font
        g.color = if (warn) warnColor else color
        val baseline = targetRegion.y + (targetRegion.height + metrics.ascent - metrics.descent) / 2
        g.drawString(text, targetRegion.x + 24, baseline)
    }
}
