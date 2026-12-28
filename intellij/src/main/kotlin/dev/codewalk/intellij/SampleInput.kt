package dev.codewalk.intellij

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive

/** Builds the sample input that the input dialog starts with. */
object SampleInput {
    private val gson = GsonBuilder().setPrettyPrinting().serializeNulls().disableHtmlEscaping().create()

    fun format(json: JsonElement): String = gson.toJson(json)

    /** The input in one line, for the tool window. */
    fun oneLine(json: JsonElement?, limit: Int = 160): String {
        val text = json?.toString() ?: "none"
        return if (text.length <= limit) text else text.take(limit - 1) + "…"
    }

    /** Text for a string called [name]: the name itself, which reads well and is easy to replace. */
    fun text(name: String): JsonElement = JsonPrimitive(if (name.contains("email", ignoreCase = true)) "user@example.com" else name)

    private val numeric = Regex(
        "(^|_)(price|cents|qty|quantity|count|amount|total|subtotal|number|num|size|length|age|rate|percent|index|limit|year|month|day)(_|$)",
    )
    private val flag = Regex("^(is|has|can|should)_")

    /** A guess from the name alone, for Python values without a type. */
    fun guess(name: String): JsonElement = when {
        flag.containsMatchIn(name) -> JsonPrimitive(true)
        numeric.containsMatchIn(name) -> JsonPrimitive(1)
        else -> text(name)
    }
}

/**
 * Sample keyword arguments for a Python function, read from the text of its file.
 * Type hints and defaults come first. For a dict, the keys are the ones the file reads
 * from a variable of that name: `user["id"]` and `user.get("tier")` give `{"id": ..., "tier": ...}`.
 */
class PythonSample(private val lines: List<String>) {
    private data class Param(val name: String, val type: String?, val default: String?)

    private val source = lines.joinToString("\n")

    /** [defLine] is the 0-based line of the `def`. */
    fun forFunction(defLine: Int): String {
        val sample = JsonObject()
        for (param in parameters(defLine)) {
            if (param.default != null) {
                // Python already has a value for it. Show it if JSON can say it, else leave it out.
                literal(param.default)?.let { sample.add(param.name, it) }
            } else {
                sample.add(param.name, value(param.type, param.name, 0))
            }
        }
        return SampleInput.format(sample)
    }

    private fun parameters(defLine: Int): List<Param> {
        val text = lines.drop(defLine).joinToString("\n")
        val open = text.indexOf('(')
        if (open < 0) return emptyList()
        val parts = split(text, open + 1, ',')
        return parts.mapIndexedNotNull { i, part ->
            if (part.isEmpty() || part.startsWith("*") || part == "/") return@mapIndexedNotNull null
            if (i == 0 && (part == "self" || part == "cls")) return@mapIndexedNotNull null
            val equals = split(part, 0, '=')
            val declared = split(equals[0], 0, ':')
            Param(declared[0], declared.getOrNull(1), equals.drop(1).joinToString("=").ifEmpty { null })
        }
    }

    /** Splits [text] from [start] on [separator], outside brackets, strings and comments, up to the closing bracket. */
    private fun split(text: String, start: Int, separator: Char): List<String> {
        val parts = mutableListOf<String>()
        val current = StringBuilder()
        var depth = 0
        var quote: Char? = null
        var i = start
        while (i < text.length) {
            val c = text[i]
            if (quote != null) {
                current.append(c)
                if (c == '\\' && i + 1 < text.length) current.append(text[++i]) else if (c == quote) quote = null
            } else when {
                c == '#' -> {
                    while (i + 1 < text.length && text[i + 1] != '\n') i++
                }
                c == '"' || c == '\'' -> {
                    quote = c
                    current.append(c)
                }
                c in "([{" -> {
                    depth++
                    current.append(c)
                }
                c in ")]}" -> {
                    if (depth == 0) break
                    depth--
                    current.append(c)
                }
                c == separator && depth == 0 -> {
                    parts += current.toString().trim()
                    current.clear()
                }
                else -> current.append(c)
            }
            i++
        }
        parts += current.toString().trim()
        return parts
    }

    private fun literal(text: String): JsonElement? = when {
        text == "None" -> JsonNull.INSTANCE
        text == "True" -> JsonPrimitive(true)
        text == "False" -> JsonPrimitive(false)
        text == "[]" -> JsonArray()
        text == "{}" -> JsonObject()
        Regex("""-?\d+(\.\d+)?""").matches(text) -> try {
            JsonParser.parseString(text)
        } catch (e: Exception) {
            null
        }
        Regex("""'[^'\\]*'|"[^"\\]*"""").matches(text) -> JsonPrimitive(text.substring(1, text.length - 1))
        else -> null
    }

    private fun value(hint: String?, name: String, depth: Int): JsonElement {
        val type = hint?.trim()?.trim('"', '\'')?.trim()
        if (type.isNullOrEmpty()) return untyped(name, depth)
        val union = split(type, 0, '|')
        if (union.size > 1) return value(union.firstOrNull { it != "None" }, name, depth)
        val base = type.substringBefore('[').trim().substringAfterLast('.')
        val args = if ('[' in type) split(type, type.indexOf('[') + 1, ',').filter { it.isNotEmpty() } else emptyList()
        return when (base) {
            "Optional", "Annotated", "Final", "Union" -> value(args.firstOrNull { it != "None" }, name, depth)
            "str" -> SampleInput.text(name)
            "int" -> JsonPrimitive(1)
            "float" -> JsonPrimitive(1.0)
            "bool" -> JsonPrimitive(true)
            "Literal" -> args.firstOrNull()?.let { literal(it) } ?: JsonNull.INSTANCE
            "list", "List", "Sequence", "Iterable", "Collection", "MutableSequence" ->
                JsonArray().apply { add(element(args.firstOrNull(), name, Regex.escape(name), depth)) }
            "tuple", "Tuple" -> JsonArray().apply {
                args.filter { it != "..." }.forEach { add(value(it, name, depth + 1)) }
            }
            "dict", "Dict", "Mapping", "MutableMapping" -> {
                val known = fields(name, depth)
                val valueType = args.getOrNull(1)?.takeIf { it != "Any" && it != "object" }
                if (known.size() == 0 && valueType != null) known.add("key", value(valueType, "value", depth + 1))
                known
            }
            "Any", "object" -> untyped(name, depth)
            // JSON can't make this type. If the file reads keys from it, it is dict-like (a TypedDict).
            else -> fields(name, depth).takeIf { it.size() > 0 } ?: JsonNull.INSTANCE
        }
    }

    private fun untyped(name: String, depth: Int): JsonElement {
        val fields = fields(name, depth)
        if (fields.size() > 0) return fields
        if (loopVariable(Regex.escape(name)) != null) {
            return JsonArray().apply { add(element(null, name, Regex.escape(name), depth)) }
        }
        return SampleInput.guess(name)
    }

    /** One item of the list that [expression] (a regex) reads, named after the loop variable when there is a loop. */
    private fun element(type: String?, name: String, expression: String, depth: Int): JsonElement =
        value(type, loopVariable(expression) ?: name.removeSuffix("s").ifEmpty { name }, depth + 1)

    private fun loopVariable(expression: String): String? =
        Regex("""\bfor\s+([A-Za-z_]\w*)\s+in\s+$expression\s*(?::|\]|\)|\bif\b|$)""", RegexOption.MULTILINE)
            .find(source)?.groupValues?.get(1)

    /** The keys the file reads from a variable called [name]. */
    private fun fields(name: String, depth: Int): JsonObject {
        val result = JsonObject()
        if (depth > 3) return result
        val read = Regex("""(?<![\w.])${Regex.escape(name)}(?:\[|\.get\()\s*["']([^"'\\]+)["']""")
        for (key in read.findAll(source).map { it.groupValues[1] }.distinct()) {
            val expression = """${Regex.escape(name)}(?:\[|\.get\()\s*["']${Regex.escape(key)}["'][^\])]*[\])]"""
            result.add(
                key,
                if (loopVariable(expression) != null) JsonArray().apply { add(element(null, key, expression, depth)) }
                else SampleInput.guess(key),
            )
        }
        return result
    }
}
