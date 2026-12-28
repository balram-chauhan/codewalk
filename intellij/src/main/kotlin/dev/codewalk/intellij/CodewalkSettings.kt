package dev.codewalk.intellij

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.util.SystemInfo
import com.intellij.execution.configurations.PathEnvironmentVariableUtil
import com.intellij.util.execution.ParametersListUtil

/** Codewalk settings for all projects: Settings > Tools > Codewalk. */
@Service(Service.Level.APP)
@State(name = "CodewalkSettings", storages = [Storage("codewalk.xml")])
class CodewalkSettings : PersistentStateComponent<CodewalkSettings.State> {
    class State {
        /** How to run Codewalk, without "serve". Empty: `codewalk` on PATH or in the usual install folders, else `python3 -m codewalk`. */
        var engineCommand: String = ""
        /** auto | rules | endpoint | anthropic */
        var narrator: String = "auto"
        var endpointUrl: String = ""
        var endpointModel: String = ""
        var anthropicModel: String = ""
        var autoPlayDelayMs: Int = 1800
        var maxDepth: Int = 4
        var buildBeforeWalk: Boolean = true
        var inlineNarration: Boolean = true
        var gutterIcons: Boolean = true
    }

    private var state = State()

    override fun getState(): State = state

    override fun loadState(state: State) {
        this.state = state
    }

    /** The command that starts `codewalk serve`. */
    fun engineCommand(): List<String> {
        val configured = state.engineCommand.trim()
        if (configured.isNotEmpty()) {
            return ParametersListUtil.parse(configured) + "serve"
        }
        val installed = PathEnvironmentVariableUtil.findInPath(if (SystemInfo.isWindows) "codewalk.exe" else "codewalk")
            ?: EngineLocator.find(SystemInfo.isWindows)
        if (installed != null) return listOf(installed.absolutePath, "serve")
        return listOf(if (SystemInfo.isWindows) "python" else "python3", "-m", "codewalk", "serve")
    }

    /** The narrator for `walkthrough/start` and the environment the engine needs for it. */
    fun narratorParams(): Pair<Map<String, Any?>, Map<String, String>> = when (state.narrator) {
        "rules" -> mapOf("narrator" to "rules") to emptyMap()
        "endpoint" -> {
            if (state.endpointUrl.isBlank() || state.endpointModel.isBlank()) {
                throw EngineException("Your AI model isn't set up yet. Add its base URL and model in Settings > Tools > Codewalk.")
            }
            val env = mutableMapOf("CODEWALK_LLM_BASE_URL" to state.endpointUrl, "CODEWALK_LLM_MODEL" to state.endpointModel)
            endpointKey?.let { env["CODEWALK_LLM_API_KEY"] = it }
            mapOf("narrator" to "openai", "model" to state.endpointModel.ifBlank { null }) to env
        }
        "anthropic" -> mapOf("narrator" to "anthropic", "model" to state.anthropicModel.ifBlank { null }) to emptyMap()
        else -> mapOf("narrator" to "auto") to emptyMap()
    }

    private val keyAttributes = CredentialAttributes(generateServiceName("Codewalk", "endpoint API key"))

    /** The endpoint's API key, kept in the IDE's password safe, never in settings files. */
    var endpointKey: String?
        get() = PasswordSafe.instance.getPassword(keyAttributes)
        set(value) = PasswordSafe.instance.set(keyAttributes, if (value.isNullOrBlank()) null else Credentials("codewalk", value))

    companion object {
        fun get(): CodewalkSettings = ApplicationManager.getApplication().getService(CodewalkSettings::class.java)
    }
}
