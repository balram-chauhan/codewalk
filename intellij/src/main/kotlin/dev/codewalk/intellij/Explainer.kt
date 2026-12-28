package dev.codewalk.intellij

import com.google.gson.JsonObject

/** Who explains the steps of a walkthrough, from the engine's answer to `walkthrough/start`. */
data class Explainer(val isAi: Boolean, val label: String) {
    companion object {
        fun from(started: JsonObject, configuredModel: String?): Explainer {
            fun text(key: String) = started.get(key)?.takeIf { it.isJsonPrimitive }?.asString
            // An engine older than this plugin doesn't send the model.
            val model = text("model") ?: configuredModel?.ifBlank { null }
            return when (text("narrator")) {
                "OpenAICompatibleNarrator" -> Explainer(true, model ?: "your model")
                "ClaudeNarrator" -> Explainer(true, listOfNotNull(model ?: "Claude", "through the Anthropic API").joinToString(" "))
                else -> Explainer(false, "offline rules")
            }
        }
    }
}
