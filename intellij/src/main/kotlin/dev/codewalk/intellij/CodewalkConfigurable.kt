package dev.codewalk.intellij

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.components.JBRadioButton
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.bind
import com.intellij.ui.dsl.builder.bindIntText
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.columns
import com.intellij.ui.dsl.builder.panel

/** Settings > Tools > Codewalk. */
class CodewalkConfigurable : BoundConfigurable("Codewalk") {
    private val settings = CodewalkSettings.get()
    private val keyField = JBPasswordField()
    private lateinit var endpointButton: JBRadioButton
    private lateinit var urlField: JBTextField
    private lateinit var modelField: JBTextField
    private val findStatus = JBLabel()

    override fun createPanel(): DialogPanel {
        val s = settings.state
        keyField.text = settings.endpointKey.orEmpty()
        return panel {
            group("Engine") {
                row("Codewalk command:") {
                    textField().bindText(s::engineCommand).align(AlignX.FILL)
                        .comment("Without \"serve\". Empty: <code>codewalk</code> on PATH or in the usual install folders, else <code>python3 -m codewalk</code>. " +
                            "Install with <code>${EngineLocator.INSTALL_COMMAND}</code>.")
                }
            }
            group("Narration") {
                buttonsGroup {
                    row {
                        radioButton("Automatic: the endpoint in codewalk.json or CODEWALK_LLM_BASE_URL, else offline rules without AI", "auto")
                    }
                    row {
                        radioButton("Your organization's gateway or a local model (OpenAI-compatible: Ollama, LM Studio, vLLM)", "endpoint")
                            .applyToComponent { endpointButton = this }
                    }
                    indent {
                        row {
                            button("Find a Model on This Computer") { findLocalModel() }
                                .comment("Looks for Ollama and LM Studio on localhost. No code is sent.")
                            cell(findStatus)
                        }
                        row("Base URL:") {
                            textField().bindText(s::endpointUrl).align(AlignX.FILL).comment("For example http://localhost:11434/v1")
                                .applyToComponent { urlField = this }
                        }
                        row("Model:") { textField().bindText(s::endpointModel).applyToComponent { modelField = this } }
                        row("API key:") { cell(keyField).columns(30).comment("Optional. Kept in the IDE's password safe.") }
                    }
                    row {
                        radioButton("Offline rules: no model at all", "rules")
                    }
                    row {
                        radioButton("Anthropic API (opt-in: sends the code to Anthropic)", "anthropic")
                    }
                    indent {
                        row("Model:") { textField().bindText(s::anthropicModel).comment("Empty: claude-opus-5-5") }
                    }
                }.bind(s::narrator)
                row {
                    comment("To narrate with an AI assistant's own model instead, add <code>codewalk mcp</code> as an MCP server " +
                        "in JetBrains AI Assistant, Junie, Claude Code or Copilot.")
                }
            }
            group("Walkthrough") {
                row("Auto-play pause (ms):") { intTextField(200..20000).bindIntText(s::autoPlayDelayMs) }
                row("Step into calls up to depth:") { intTextField(0..20).bindIntText(s::maxDepth) }
                row { checkBox("Build the module before a Java or Kotlin walkthrough").bindSelected(s::buildBeforeWalk) }
                row { checkBox("Show the narration at the end of the current line").bindSelected(s::inlineNarration) }
                row { checkBox("Show ▶ Walk through next to methods and functions").bindSelected(s::gutterIcons) }
            }
        }
    }

    /** Fills in the endpoint from a model server on localhost. Nothing is saved until the developer clicks OK. */
    private fun findLocalModel() {
        findStatus.text = "Looking…"
        val modality = ModalityState.stateForComponent(keyField)
        ApplicationManager.getApplication().executeOnPooledThread {
            val found = LocalModels.find()
            ApplicationManager.getApplication().invokeLater({
                if (found == null) {
                    findStatus.text = "None running. Start Ollama or LM Studio with a model, then try again."
                    return@invokeLater
                }
                endpointButton.isSelected = true
                urlField.text = found.baseUrl
                if (modelField.text !in found.models) modelField.text = found.models.first()
                val others = found.models.filter { it != modelField.text }.take(4)
                findStatus.text = "Found ${found.server}." + if (others.isEmpty()) "" else " Other models: ${others.joinToString(", ")}"
            }, modality)
        }
    }

    override fun isModified(): Boolean =
        super.isModified() || String(keyField.password) != settings.endpointKey.orEmpty()

    override fun apply() {
        super.apply()
        settings.endpointKey = String(keyField.password)
    }

    override fun reset() {
        super.reset()
        keyField.text = settings.endpointKey.orEmpty()
    }
}
