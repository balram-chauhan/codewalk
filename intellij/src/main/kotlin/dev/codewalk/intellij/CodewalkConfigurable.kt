package dev.codewalk.intellij

import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.components.JBPasswordField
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
                        radioButton("Automatic: the endpoint in codewalk.json or CODEWALK_LLM_BASE_URL, else offline", "auto")
                    }
                    row {
                        radioButton("Your organization's gateway or a local model (OpenAI-compatible: Ollama, LM Studio, vLLM)", "endpoint")
                    }
                    indent {
                        row("Base URL:") { textField().bindText(s::endpointUrl).align(AlignX.FILL).comment("For example http://localhost:11434/v1") }
                        row("Model:") { textField().bindText(s::endpointModel) }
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
