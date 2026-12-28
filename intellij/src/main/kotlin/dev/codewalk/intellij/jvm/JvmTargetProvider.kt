package dev.codewalk.intellij.jvm

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.module.Module
import com.intellij.openapi.module.ModuleUtilCore
import com.intellij.openapi.project.Project
import com.intellij.openapi.projectRoots.JavaSdkType
import com.intellij.openapi.roots.ModuleRootManager
import com.intellij.openapi.roots.OrderEnumerator
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiModifier
import com.intellij.psi.util.ClassUtil
import com.intellij.task.ProjectTaskManager
import dev.codewalk.intellij.CodewalkSettings
import dev.codewalk.intellij.SampleInput
import dev.codewalk.intellij.TargetProvider
import dev.codewalk.intellij.WalkTarget
import org.jetbrains.uast.UClass
import org.jetbrains.uast.UMethod
import org.jetbrains.uast.toUElement

/**
 * Java and Kotlin methods, through UAST, so one implementation covers both.
 * The IDE knows the module's classpath and JDK, so no build tool has to run.
 */
class JvmTargetProvider : TargetProvider {
    override fun handles(target: WalkTarget) = target.language == "java"

    override fun targetAt(element: PsiElement): WalkTarget? {
        val method = enclosingMethod(element) ?: return null
        return targetFor(method, element)
    }

    override fun sampleInput(element: PsiElement): String? =
        enclosingMethod(element)?.let { SampleInput.format(JvmSample.forMethod(it.javaPsi)) }

    companion object {
        fun enclosingMethod(element: PsiElement): UMethod? {
            var current: PsiElement? = element
            while (current != null && current !is PsiFile) {
                when (val u = current.toUElement()) {
                    is UMethod -> return u
                    is UClass -> return null
                    else -> {}
                }
                current = current.parent
            }
            return null
        }

        fun targetFor(method: UMethod, element: PsiElement): WalkTarget? {
            val psi = method.javaPsi
            if (psi.isConstructor || psi.hasModifierProperty(PsiModifier.ABSTRACT)) return null
            val cls = psi.containingClass ?: return null
            if (cls.isInterface && psi.body == null && method.sourcePsi?.language?.id == "JAVA") return null
            val className = ClassUtil.getJVMClassName(cls) ?: return null
            val module = ModuleUtilCore.findModuleForPsiElement(element) ?: return null
            val launch = mapOf(
                "classpath" to OrderEnumerator.orderEntries(module).recursively().withoutSdk().classes().pathsList.pathList,
                "sourcePaths" to OrderEnumerator.orderEntries(module).recursively().withoutSdk().withoutLibraries().sources().pathsList.pathList,
                "java" to javaExecutable(module),
            )
            return WalkTarget(
                target = "$className#${psi.name}",
                language = "java",
                displayName = "${cls.name}.${psi.name}",
                file = element.containingFile?.virtualFile,
                launch = launch,
                module = module,
            )
        }

        private fun javaExecutable(module: Module): String? {
            val sdk = ModuleRootManager.getInstance(module).sdk ?: ProjectRootManager.getInstance(module.project).projectSdk ?: return null
            val type = sdk.sdkType as? JavaSdkType ?: return null
            return type.getVMExecutablePath(sdk)
        }
    }

    /** Compiles the module first, so the walkthrough runs the code you see. */
    override fun prepare(project: Project, target: WalkTarget, ready: (WalkTarget) -> Unit, failed: (String) -> Unit) {
        val module = target.module
        if (module == null || !CodewalkSettings.get().state.buildBeforeWalk) {
            ready(target)
            return
        }
        ProjectTaskManager.getInstance(project).build(module)
            .onSuccess { result ->
                ApplicationManager.getApplication().invokeLater {
                    when {
                        result.isAborted -> {}
                        result.hasErrors() -> failed("The build has errors. Fix them, then walk through again.")
                        else -> ready(target)
                    }
                }
            }
            .onError { error -> ApplicationManager.getApplication().invokeLater { failed("The build failed: ${error.message}") } }
    }
}
