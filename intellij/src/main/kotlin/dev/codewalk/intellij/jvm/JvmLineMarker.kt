package dev.codewalk.intellij.jvm

import com.intellij.execution.lineMarker.RunLineMarkerContributor
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.psi.PsiElement
import com.intellij.psi.SmartPointerManager
import dev.codewalk.intellij.CodewalkIcons
import dev.codewalk.intellij.CodewalkSettings
import dev.codewalk.intellij.WalkThroughAction
import org.jetbrains.uast.UMethod
import org.jetbrains.uast.toUElement

/** ▶ next to each Java or Kotlin method name. */
class JvmLineMarker : RunLineMarkerContributor() {
    override fun getInfo(element: PsiElement): Info? {
        if (!CodewalkSettings.get().state.gutterIcons) return null
        if (element.firstChild != null) return null // identifiers only
        val method = element.parent?.toUElement() as? UMethod ?: return null
        if (method.uastAnchor?.sourcePsi != element) return null
        val psi = method.javaPsi
        if (psi.isConstructor || psi.body == null && method.sourcePsi?.language?.id == "JAVA") return null
        val action = WalkThroughAction(SmartPointerManager.createPointer(element))
        return Info(CodewalkIcons.Walk, arrayOf<AnAction>(action)) { "Walk through with Codewalk" }
    }
}
