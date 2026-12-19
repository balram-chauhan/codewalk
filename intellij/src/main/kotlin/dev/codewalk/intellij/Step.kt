package dev.codewalk.intellij

/** One pause of a walkthrough, as `codewalk serve` sends it. Mirrors codewalk.model.Step. */
class Step {
    var index: Int = 0
    var kind: String = "step" // step | exception | done
    var file: String? = null
    var line: Int? = null
    var function: String? = null
    var code: String = ""
    var depth: Int = 0
    var stack: List<String>? = null
    var locals: Map<String, String>? = null
    var changes: List<VarChange>? = null
    var returned: Map<String, String>? = null
    var boundary_calls: List<Map<String, Any?>>? = null
    var output: String = ""
    var exception: String? = null
    var narration: String = ""
    var risk: String = ""
    var action: String? = null
    var result: Map<String, Any?>? = null

    val isDone: Boolean get() = kind == "done"

    val changedNames: Set<String> get() = changes.orEmpty().map { it.name }.toSet()
}

class VarChange {
    var name: String = ""
    var old: String? = null
    var new: String? = null
}

/** The three moves a walkthrough can make, as the engine names them. */
enum class Move(val wire: String, val label: String) {
    STEP_IN("step_in", "Step Into"),
    STEP_OVER("step_over", "Step Over"),
    STEP_OUT("step_out", "Step Out"),
}
