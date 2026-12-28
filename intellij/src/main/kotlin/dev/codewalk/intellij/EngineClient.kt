package dev.codewalk.intellij

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.ProcessNotCreatedException
import com.intellij.openapi.Disposable
import java.io.BufferedWriter
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Talks to `codewalk serve`: JSON-RPC 2.0, one JSON object per line.
 * All the smarts live in that engine; this class only moves messages.
 */
class EngineClient(
    command: List<String>,
    workDir: String,
    env: Map<String, String>,
    private val log: (String) -> Unit,
) : Disposable {
    private val gson = Gson()
    private val process: Process
    private val writer: BufferedWriter
    private val ids = AtomicInteger(1)
    private val pending = ConcurrentHashMap<Int, CompletableFuture<JsonObject>>()
    private val stderr = StringBuffer()

    init {
        val cmd = GeneralCommandLine(command)
            .withWorkDirectory(workDir)
            .withEnvironment(env)
            .withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.CONSOLE)
            .withCharset(StandardCharsets.UTF_8)
        process = try {
            cmd.createProcess()
        } catch (e: ProcessNotCreatedException) {
            throw EngineException("Could not start \"${command.first()}\". ${EngineLocator.NOT_INSTALLED}")
        }
        writer = process.outputStream.bufferedWriter(StandardCharsets.UTF_8)
        thread(isDaemon = true, name = "codewalk-engine-stdout") {
            process.inputStream.bufferedReader(StandardCharsets.UTF_8).forEachLine { onLine(it) }
            failAll(exitMessage())
        }
        thread(isDaemon = true, name = "codewalk-engine-stderr") {
            process.errorStream.bufferedReader(StandardCharsets.UTF_8).forEachLine {
                stderr.append(it).append('\n')
                log(it)
            }
        }
    }

    private fun exitMessage(): String {
        val err = stderr.toString()
        return when {
            "No module named codewalk" in err ->
                EngineLocator.NOT_INSTALLED
            else -> "The Codewalk engine stopped. ${err.takeLast(600)}"
        }
    }

    private fun onLine(line: String) {
        if (line.isBlank()) return
        val msg = try {
            JsonParser.parseString(line).asJsonObject
        } catch (e: Exception) {
            log("unparsable engine output: $line")
            return
        }
        val id = msg.get("id")?.takeIf { !it.isJsonNull }?.asInt ?: return
        val waiter = pending.remove(id) ?: return
        val error = msg.getAsJsonObject("error")
        if (error != null) {
            waiter.completeExceptionally(EngineException(error.get("message")?.asString ?: "engine error"))
        } else {
            waiter.complete(msg.getAsJsonObject("result") ?: JsonObject())
        }
    }

    private fun failAll(message: String) {
        val error = EngineException(message)
        pending.values.forEach { it.completeExceptionally(error) }
        pending.clear()
    }

    /** Sends a request and waits for its result. Call it off the UI thread. */
    fun request(method: String, params: Map<String, Any?> = emptyMap(), timeoutMinutes: Long = 10): JsonObject {
        val id = ids.getAndIncrement()
        val future = CompletableFuture<JsonObject>()
        pending[id] = future
        val message = mapOf("jsonrpc" to "2.0", "id" to id, "method" to method, "params" to params.filterValues { it != null })
        synchronized(writer) {
            try {
                writer.write(gson.toJson(message))
                writer.write("\n")
                writer.flush()
            } catch (e: Exception) {
                pending.remove(id)
                throw EngineException(exitMessage())
            }
        }
        try {
            return future.get(timeoutMinutes, TimeUnit.MINUTES)
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }

    fun step(json: JsonObject): Step = gson.fromJson(json.get("step"), Step::class.java)

    override fun dispose() {
        try {
            synchronized(writer) {
                writer.write("{\"jsonrpc\":\"2.0\",\"id\":0,\"method\":\"shutdown\"}\n")
                writer.flush()
            }
        } catch (_: Exception) {
            // already gone
        }
        thread(isDaemon = true) {
            if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly()
        }
    }
}

class EngineException(message: String) : RuntimeException(message)
