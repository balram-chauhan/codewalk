package dev.codewalk.intellij

import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.InetSocketAddress

class AiSetupTest {
    private fun explainer(started: String, configured: String? = null) =
        Explainer.from(JsonParser.parseString(started).asJsonObject, configured)

    @Test
    fun saysWhoExplains() {
        assertEquals(Explainer(false, "offline rules"), explainer("""{"sessionId": "1", "narrator": "RuleNarrator", "model": null}"""))
        assertEquals(Explainer(true, "llama3.1"), explainer("""{"narrator": "OpenAICompatibleNarrator", "model": "llama3.1"}"""))
        // An engine from before "model" was in the answer.
        assertEquals(Explainer(true, "qwen"), explainer("""{"narrator": "OpenAICompatibleNarrator"}""", "qwen"))
        assertEquals("Claude through the Anthropic API", explainer("""{"narrator": "ClaudeNarrator"}""").label)
    }

    @Test
    fun findsAModelServer() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/models") { exchange ->
            val body = """{"data": [{"id": "nomic-embed-text"}, {"id": "llama3.1:latest"}]}""".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}/v1"
            val found = LocalModels.find(listOf("Nothing" to "http://127.0.0.1:9/v1", "Ollama" to url))
            assertEquals(LocalModels.Found("Ollama", url, listOf("llama3.1:latest")), found)
        } finally {
            server.stop(0)
        }
        assertNull(LocalModels.find(listOf("Nothing" to "http://127.0.0.1:9/v1")))
    }
}
