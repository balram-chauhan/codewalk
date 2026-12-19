package dev.codewalk.intellij

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import java.awt.Font
import javax.swing.JComponent

/** Asks for the input the function runs with. Remembers it per function. */
class InputDialog(private val project: Project, private val target: WalkTarget) : DialogWrapper(project) {
    private val key = "codewalk.input." + target.target
    private val goalKey = "codewalk.goal." + target.target
    private val area = JBTextArea(12, 70)
    private val goal = JBTextField()

    var input: JsonElement? = null
        private set
    val goalText: String get() = goal.text.trim()

    init {
        title = "Walk Through ${target.displayName}"
        val props = PropertiesComponent.getInstance(project)
        area.text = props.getValue(key) ?: if (target.language == "java") "[\n  \n]" else "{\n  \n}"
        area.font = EditorColorsManager.getInstance().globalScheme.getFont(com.intellij.openapi.editor.colors.EditorFontType.PLAIN)
            .deriveFont(Font.PLAIN)
        goal.text = props.getValue(goalKey).orEmpty()
        setOKButtonText("Walk Through")
        init()
    }

    override fun createCenterPanel(): JComponent = panel {
        row {
            val hint = if (target.language == "java") {
                "The arguments as a JSON list, for example [{\"items\": [...]}, \"VIP\"]. Objects become records, beans, maps or lists."
            } else {
                "Keyword arguments as a JSON object, a list of positional arguments, or {\"args\": [...], \"kwargs\": {...}}."
            }
            comment(hint)
        }
        row {
            scrollCell(area).align(Align.FILL)
        }.resizableRow()
        row {
            button("Load from JSON File…") {
                val descriptor = FileChooserDescriptorFactory.createSingleFileDescriptor("json")
                FileChooser.chooseFile(descriptor, project, null)?.let { area.text = VfsUtilCore.loadText(it) }
            }
        }
        row("What do you want to understand? (optional)") {}
        row {
            cell(goal).align(AlignX.FILL).comment("For example: why does a VIP get this price?")
        }
    }

    override fun getPreferredFocusedComponent(): JComponent = area

    override fun doValidate(): ValidationInfo? {
        val text = area.text.trim()
        if (text.isEmpty()) return null
        return try {
            JsonParser.parseString(text)
            null
        } catch (e: Exception) {
            ValidationInfo("This isn't valid JSON: ${e.cause?.message ?: e.message}", area)
        }
    }

    override fun doOKAction() {
        val text = area.text.trim()
        input = if (text.isEmpty()) null else JsonParser.parseString(text)
        val props = PropertiesComponent.getInstance(project)
        props.setValue(key, area.text)
        props.setValue(goalKey, goal.text)
        super.doOKAction()
    }
}
