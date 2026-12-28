package dev.codewalk.intellij

import com.google.gson.JsonParser
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** Finds a model server that already runs on this computer. Only asks localhost, and sends no code. */
object LocalModels {
    data class Found(val server: String, val baseUrl: String, val models: List<String>)

    private val servers = listOf(
        "Ollama" to "http://localhost:11434/v1",
        "LM Studio" to "http://localhost:1234/v1",
    )

    /** The first server that answers and has a model. Call it off the UI thread. */
    fun find(servers: List<Pair<String, String>> = this.servers): Found? {
        val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()
        for ((server, baseUrl) in servers) {
            val models = try {
                val request = HttpRequest.newBuilder(URI("$baseUrl/models")).timeout(Duration.ofSeconds(4)).build()
                chatModels(http.send(request, HttpResponse.BodyHandlers.ofString()).body())
            } catch (e: Exception) {
                continue // not running, or not a model server
            }
            if (models.isNotEmpty()) return Found(server, baseUrl, models)
        }
        return null
    }

    /** The model names in an OpenAI-style `/models` answer, without the ones that can't write text. */
    fun chatModels(json: String): List<String> =
        JsonParser.parseString(json).asJsonObject.get("data")?.takeIf { it.isJsonArray }?.asJsonArray.orEmpty()
            .mapNotNull { it.asJsonObject.get("id")?.asString }
            .filterNot { it.contains("embed", ignoreCase = true) }

    private fun com.google.gson.JsonArray?.orEmpty(): Iterable<com.google.gson.JsonElement> = this ?: emptyList()
}
