package dev.codewalk.intellij

import com.google.gson.Gson

/** Plain-words description of one intercepted call, like the CLI prints. */
object Boundaries {
    private val gson = Gson()

    private fun short(value: Any?, limit: Int = 120): String {
        val text = if (value is String) "\"$value\"" else gson.toJson(value)
        return if (text.length > limit) text.take(limit - 1) + "…" else text
    }

    fun describe(call: Map<String, Any?>): String {
        val target = call["target"]?.toString() ?: "?"
        val args = (call["args"] as? List<*>).orEmpty().joinToString(", ") { short(it, 60) }
        val raised = call["raised"]?.toString()
        val outcome = if (raised != null) "raised $raised" else "got back ${short(call["response"])}"
        return when (call["mode"]?.toString() ?: "stub") {
            "replay" -> "Replayed $target($args) and $outcome."
            "record" -> "Recorded $target($args) and $outcome."
            "live" -> "Really called $target($args) and $outcome."
            "auto" -> "Called $target($args) on a stand-in: nothing real is wired in, so it did nothing."
            else -> "Intercepted $target($args) and $outcome."
        }
    }
}
