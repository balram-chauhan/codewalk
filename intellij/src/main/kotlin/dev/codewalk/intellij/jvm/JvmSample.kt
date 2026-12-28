package dev.codewalk.intellij.jvm

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.intellij.psi.PsiArrayType
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiEnumConstant
import com.intellij.psi.PsiField
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiPrimitiveType
import com.intellij.psi.PsiSubstitutor
import com.intellij.psi.PsiType
import com.intellij.psi.PsiTypeParameter
import com.intellij.psi.PsiWildcardType
import com.intellij.psi.util.InheritanceUtil
import com.intellij.psi.util.TypeConversionUtil
import dev.codewalk.intellij.SampleInput

/**
 * Sample arguments for a Java or Kotlin method, from its parameter types.
 * It writes the JSON that the engine's Binder.java can turn back into those types.
 */
object JvmSample {
    private const val MAX_DEPTH = 5

    fun forMethod(method: PsiMethod): JsonArray {
        val args = JsonArray()
        method.parameterList.parameters
            .filter { it.type.canonicalText.substringBefore('<') != "kotlin.coroutines.Continuation" }
            .forEach { args.add(value(it.type, it.name, emptySet())) }
        return args
    }

    /** [parents] holds the classes this value is nested in, so a class that contains itself ends. */
    private fun value(type: PsiType?, name: String, parents: Set<String>): JsonElement = when (type) {
        is PsiPrimitiveType -> scalar(type.canonicalText, name) ?: JsonNull.INSTANCE
        is PsiArrayType -> list(type.componentType, name, parents)
        is PsiWildcardType -> value(type.extendsBound, name, parents)
        is PsiClassType -> classValue(type, name, parents)
        else -> JsonNull.INSTANCE
    }

    private fun classValue(type: PsiClassType, name: String, parents: Set<String>): JsonElement {
        val resolved = type.resolveGenerics()
        val cls = resolved.element
        val qualified = cls?.qualifiedName ?: type.canonicalText.substringBefore('<')
        scalar(qualified, name)?.let { return it }
        if (cls == null || cls is PsiTypeParameter) return JsonNull.INSTANCE
        val args = type.parameters
        return when {
            qualified == "java.util.Optional" -> value(args.getOrNull(0), name, parents)
            InheritanceUtil.isInheritor(cls, "java.util.Collection") || qualified == "java.lang.Iterable" ->
                list(args.getOrNull(0), name, parents)
            InheritanceUtil.isInheritor(cls, "java.util.Map") -> JsonObject().apply {
                val key = value(args.getOrNull(0), "key", parents)
                add(if (key is JsonPrimitive) key.asString else "key", value(args.getOrNull(1), "value", parents))
            }
            cls.isEnum -> cls.fields.firstOrNull { it is PsiEnumConstant }?.let { JsonPrimitive(it.name) } ?: JsonNull.INSTANCE
            // Left for the developer: the binder can't create these, or they aren't data.
            cls.isInterface || cls.hasModifierProperty(PsiModifier.ABSTRACT) -> JsonNull.INSTANCE
            LIBRARY.any { qualified.startsWith(it) } -> JsonNull.INSTANCE
            qualified in parents || parents.size >= MAX_DEPTH -> JsonNull.INSTANCE
            else -> members(cls, resolved.substitutor, parents + qualified)
        }
    }

    private fun list(item: PsiType?, name: String, parents: Set<String>): JsonArray {
        val array = JsonArray()
        val sample = value(item, name.removeSuffix("s").ifEmpty { name }, parents)
        // A null item would only cause a NullPointerException, for example in a tree's list of children.
        if (!sample.isJsonNull) array.add(sample)
        return array
    }

    private fun members(cls: PsiClass, substitutor: PsiSubstitutor, parents: Set<String>): JsonObject {
        val result = JsonObject()
        val components = cls.recordComponents
        val constructors = cls.constructors
        if (cls.isRecord) {
            components.forEach { result.add(it.name, value(substitutor.substitute(it.type), it.name, parents)) }
        } else if (constructors.isEmpty() || constructors.any { it.parameterList.isEmpty }) {
            for (field in cls.allFields) {
                if (field.hasModifierProperty(PsiModifier.STATIC) || field.hasModifierProperty(PsiModifier.TRANSIENT)) continue
                val owner = field.containingClass ?: continue
                val inherited = if (owner == cls) substitutor else TypeConversionUtil.getSuperClassSubstitutor(owner, cls, substitutor)
                val name = jsonName(field)
                if (!result.has(name)) result.add(name, value(inherited.substitute(field.type), field.name, parents))
            }
        } else {
            constructors.maxByOrNull { it.parameterList.parametersCount }?.parameterList?.parameters?.forEach {
                result.add(it.name, value(substitutor.substitute(it.type), it.name, parents))
            }
        }
        return result
    }

    /** The name in @JsonProperty or @SerializedName, else the field's own. */
    private fun jsonName(field: PsiField): String {
        for (annotation in field.annotations) {
            if (annotation.qualifiedName?.substringAfterLast('.') !in setOf("JsonProperty", "SerializedName")) continue
            val text = annotation.findAttributeValue("value")?.text ?: continue
            if (text.length > 2 && text.startsWith("\"") && text.endsWith("\"")) return text.substring(1, text.length - 1)
        }
        return field.name
    }

    private fun scalar(type: String, name: String): JsonElement? = when (type) {
        "java.lang.String", "java.lang.CharSequence" -> SampleInput.text(name)
        "int", "long", "short", "byte",
        "java.lang.Integer", "java.lang.Long", "java.lang.Short", "java.lang.Byte", "java.lang.Number", "java.math.BigInteger",
        -> JsonPrimitive(1)
        "double", "float", "java.lang.Double", "java.lang.Float", "java.math.BigDecimal" -> JsonPrimitive(1.5)
        "boolean", "java.lang.Boolean" -> JsonPrimitive(true)
        "char", "java.lang.Character" -> JsonPrimitive("a")
        "java.util.UUID" -> JsonPrimitive("123e4567-e89b-12d3-a456-426614174000")
        "java.time.LocalDate" -> JsonPrimitive("2025-01-15")
        "java.time.LocalTime" -> JsonPrimitive("10:30:00")
        "java.time.LocalDateTime" -> JsonPrimitive("2025-01-15T10:30:00")
        "java.time.Instant", "java.time.OffsetDateTime", "java.time.ZonedDateTime" -> JsonPrimitive("2025-01-15T10:30:00Z")
        "java.time.Duration" -> JsonPrimitive("PT1H")
        "java.time.Year" -> JsonPrimitive("2025")
        "java.time.YearMonth" -> JsonPrimitive("2025-01")
        "java.net.URI", "java.net.URL" -> JsonPrimitive("https://example.com")
        else -> null
    }

    private val LIBRARY = listOf("java.", "javax.", "jakarta.", "kotlin.", "kotlinx.", "scala.", "org.springframework.")
}
