package dev.codewalk.intellij

import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionToolbar
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.JBSplitter
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.Component
import java.awt.Font
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.DefaultListModel
import javax.swing.JEditorPane
import javax.swing.JList
import javax.swing.JTable
import javax.swing.event.HyperlinkEvent
import javax.swing.table.DefaultTableCellRenderer
import javax.swing.table.DefaultTableModel

/** The Codewalk tool window: controls, the narration, the steps so far and the variables. */
class WalkPanel(private val project: Project) : SimpleToolWindowPanel(true, true), Disposable {
    private val narration = JEditorPane("text/html", "").apply {
        isEditable = false
        border = JBUI.Borders.empty(8)
    }
    private val stepsModel = DefaultListModel<Step>()
    private val stepsList = JBList(stepsModel)
    private val variables = object : DefaultTableModel(arrayOf("Name", "Value"), 0) {
        override fun isCellEditable(row: Int, column: Int) = false
    }
    private val table = JBTable(variables)
    private var changed: Set<String> = emptySet()
    private val toolbar: ActionToolbar

    init {
        val group = ActionManager.getInstance().getAction("Codewalk.Toolbar") as ActionGroup
        toolbar = ActionManager.getInstance().createActionToolbar("CodewalkToolWindow", group, true)
        toolbar.targetComponent = this
        setToolbar(toolbar.component)

        stepsList.cellRenderer = object : ColoredListCellRenderer<Step>() {
            override fun customizeCellRenderer(list: JList<out Step>, value: Step, index: Int, selected: Boolean, hasFocus: Boolean) {
                if (value.isDone) {
                    append("■ Done", SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                    return
                }
                append("  ".repeat(value.depth))
                append("#${value.index} ", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                append(value.function ?: "?", if (value.exception != null) SimpleTextAttributes.ERROR_ATTRIBUTES else SimpleTextAttributes.REGULAR_ATTRIBUTES)
                append(":${value.line ?: ""}  ", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                append(value.narration.take(90), SimpleTextAttributes.GRAY_ITALIC_ATTRIBUTES)
            }
        }
        stepsList.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                val step = stepsList.selectedValue ?: return
                if (!step.isDone) {
                    WalkService.get(project).reveal(step)
                    render(step)
                }
            }
        })
        table.setDefaultRenderer(Any::class.java, object : DefaultTableCellRenderer() {
            override fun getTableCellRendererComponent(t: JTable, value: Any?, selected: Boolean, focus: Boolean, row: Int, column: Int): Component {
                val c = super.getTableCellRendererComponent(t, value, selected, focus, row, column)
                val name = t.model.getValueAt(row, 0) as String
                c.font = c.font.deriveFont(if (name in changed) Font.BOLD else Font.PLAIN)
                toolTipText = value?.toString()
                return c
            }
        })

        narration.addHyperlinkListener { e ->
            if (e.eventType != HyperlinkEvent.EventType.ACTIVATED) return@addHyperlinkListener
            when (e.description) {
                EDIT_INPUT -> WalkService.get(project).editInput()
                SET_UP_AI -> ShowSettingsUtil.getInstance().showSettingsDialog(project, CodewalkConfigurable::class.java)
            }
        }

        val lower = JBSplitter(false, 0.5f).apply {
            firstComponent = JBScrollPane(stepsList)
            secondComponent = JBScrollPane(table)
        }
        val main = JBSplitter(true, 0.45f).apply {
            firstComponent = JBScrollPane(narration)
            secondComponent = lower
        }
        setContent(main)
        idle()
        val service = WalkService.get(project)
        service.attach(this)
        // The tool window may open after the first steps arrived.
        service.steps.toList().forEach { show(it, service.steps) }
    }

    private fun idle() {
        narration.text = html(
            "<p><b>Codewalk</b> runs a function with your input under a real debugger and explains each step.</p>" +
                "<p>Click <b>▶</b> next to a method, or right-click inside one and choose <b>Walk Through This Function</b>.</p>",
        )
    }

    fun starting(target: WalkTarget) {
        stepsModel.clear()
        variables.rowCount = 0
        narration.text = html("<p>Starting <b>${esc(target.displayName)}</b>…</p>")
    }

    fun show(step: Step, all: List<Step>) {
        stepsModel.addElement(step)
        stepsList.ensureIndexIsVisible(stepsModel.size() - 1)
        render(step)
    }

    private fun render(step: Step) {
        changed = step.changedNames
        variables.rowCount = 0
        step.locals.orEmpty().forEach { (name, value) -> variables.addRow(arrayOf(name, value)) }
        step.returned.orEmpty().forEach { (name, value) -> variables.addRow(arrayOf("↩ $name()", value)) }

        val body = StringBuilder()
        if (step.isDone) {
            val result = step.result.orEmpty()
            val ok = result["ok"] == true
            val detail = if (ok) result["repr"] else result["error"]
            body.append("<p><b>■ Done</b>: ").append(if (ok) "returned " else "<span style='color:#c0392b'>failed</span> ")
                .append("<code>").append(esc(detail?.toString() ?: "")).append("</code></p>")
        } else {
            body.append("<p style='color:gray'>Step ${step.index} · ${esc(step.function ?: "?")} · line ${step.line ?: "?"}</p>")
            body.append("<pre>").append(esc(step.code.trim())).append("</pre>")
        }
        step.boundary_calls.orEmpty().forEach { body.append("<p>⇄ ").append(esc(Boundaries.describe(it))).append("</p>") }
        if (step.output.isNotBlank()) body.append("<pre style='color:gray'>").append(esc(step.output.trimEnd().takeLast(800))).append("</pre>")
        step.exception?.let { body.append("<p style='color:#c0392b'><b>✖ ").append(esc(it)).append("</b></p>") }
        if (step.narration.isNotBlank()) body.append("<p>").append(esc(step.narration)).append("</p>")
        if (step.risk.isNotBlank()) body.append("<p style='color:#b35c00'>⚠ ").append(esc(step.risk)).append("</p>")
        body.append(footer())
        narration.text = html(body.toString())
        narration.caretPosition = 0
    }

    fun error(message: String) {
        narration.text = html("<p style='color:#c0392b'><b>Codewalk couldn't run this walkthrough.</b></p><p>${esc(message)}</p>" + footer())
    }

    /** The input of this walkthrough and who explains it, each with a way to change it. */
    private fun footer(): String {
        val service = WalkService.get(project)
        val text = StringBuilder("<hr><p style='color:gray'>Input: <code>")
            .append(esc(SampleInput.oneLine(service.lastInput))).append("</code> <a href='$EDIT_INPUT'>Edit input</a></p>")
        val explainer = service.explainer
        if (explainer == null || !explainer.isAi) {
            val who = if (explainer == null) "" else "Explained by offline rules, not AI, so your code stays on this computer. "
            text.append("<p style='color:gray'>").append(who)
                .append("<a href='$SET_UP_AI'>Set up AI explanations</a>, then click Walk Again.</p>")
        } else {
            text.append("<p style='color:gray'>Explained by AI: ").append(esc(explainer.label))
                .append(". <a href='$SET_UP_AI'>Change</a></p>")
        }
        return text.toString()
    }

    fun refreshToolbar() = toolbar.updateActionsAsync()

    private fun esc(text: String) = StringUtil.escapeXmlEntities(text).replace("\n", "<br>")

    private fun html(body: String): String {
        val font = UIUtil.getLabelFont()
        return "<html><body style='font-family:${font.family}; font-size:${font.size}pt'>$body</body></html>"
    }

    override fun dispose() {}

    private companion object {
        const val EDIT_INPUT = "codewalk:edit-input"
        const val SET_UP_AI = "codewalk:set-up-ai"
    }
}
