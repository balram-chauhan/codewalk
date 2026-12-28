package dev.codewalk.intellij

import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.util.io.FileUtil
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement

/** Python functions, found from the text so it works in PyCharm and in any other JetBrains IDE. */
class PythonTargetProvider : TargetProvider {
    override fun handles(target: WalkTarget) = target.language == "python"

    override fun targetAt(element: PsiElement): WalkTarget? {
        val psiFile = element.containingFile ?: return null
        val file = psiFile.virtualFile ?: return null
        if (file.extension != "py") return null
        val document = PsiDocumentManager.getInstance(element.project).getDocument(psiFile) ?: return null
        val line = document.getLineNumber(element.textOffset.coerceIn(0, document.textLength))
        val fn = PythonFunctions.at(document.text.lines(), line) ?: return null
        val base = element.project.basePath ?: return null
        val relative = FileUtil.getRelativePath(base, file.path, '/') ?: file.path
        return WalkTarget("$relative:${fn.qualname}", "python", fn.qualname, file, mapOf("python" to pythonInterpreter(element.project)))
    }

    override fun sampleInput(element: PsiElement): String? {
        val psiFile = element.containingFile ?: return null
        val document = PsiDocumentManager.getInstance(element.project).getDocument(psiFile) ?: return null
        val lines = document.text.lines()
        val fn = PythonFunctions.at(lines, document.getLineNumber(element.textOffset.coerceIn(0, document.textLength))) ?: return null
        return PythonSample(lines).forFunction(fn.line)
    }

    /** The project's Python interpreter, if the project has one, to run the code with. */
    private fun pythonInterpreter(project: Project): String? {
        val sdk = ProjectRootManager.getInstance(project).projectSdk ?: return null
        return sdk.homePath?.takeIf { sdk.sdkType.name.contains("Python", ignoreCase = true) }
    }
}
