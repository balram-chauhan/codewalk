package dev.codewalk.intellij

import com.intellij.execution.lineMarker.RunLineMarkerContributor
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.psi.PsiElement
import com.intellij.psi.SmartPointerManager
import com.intellij.psi.util.PsiTreeUtil

/** ▶ next to each Python `def`, in PyCharm and in IDEs with the Python plugin. */
class PythonLineMarker : RunLineMarkerContributor() {
    override fun getInfo(element: PsiElement): Info? {
        if (!CodewalkSettings.get().state.gutterIcons) return null
        if (element.firstChild != null || element.textLength == 0) return null
        if (PsiTreeUtil.prevVisibleLeaf(element)?.text != "def") return null
        PythonTargetProvider().targetAt(element) ?: return null
        val action = WalkThroughAction(SmartPointerManager.createPointer(element))
        return Info(CodewalkIcons.Walk, arrayOf<AnAction>(action)) { "Walk through with Codewalk" }
    }
}
