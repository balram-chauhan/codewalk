package dev.codewalk.intellij

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.IndexNotReadyException
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.psi.PsiElement
import com.intellij.psi.SmartPointerManager
import com.intellij.psi.SmartPsiElementPointer
import com.intellij.util.concurrency.AppExecutorUtil
import java.util.Optional

/** "Walk Through This Function": from the editor's context menu, or from the ▶ in the gutter. */
class WalkThroughAction(private val pointer: SmartPsiElementPointer<PsiElement>? = null) :
    AnAction("Walk Through This Function", "Run this function with your input and narrate every step", CodewalkIcons.Walk), DumbAware {

    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    private fun element(e: AnActionEvent): PsiElement? {
        pointer?.element?.let { return it }
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return null
        val file = e.getData(CommonDataKeys.PSI_FILE) ?: return null
        return file.findElementAt(editor.caretModel.offset)
    }

    override fun update(e: AnActionEvent) {
        val element = element(e)
        e.presentation.isEnabledAndVisible = e.project != null && element != null && TargetProvider.targetAt(element) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val element = element(e) ?: return
        if (!walkAt(project, element)) {
            Messages.showInfoMessage(project, "Put the caret inside a method or function first.", "Codewalk")
        }
    }

    companion object {
        /** Asks for the input of the function at [element] and walks through it. False if there is no function. */
        fun walkAt(project: Project, element: PsiElement): Boolean {
            val (provider, target) = TargetProvider.targetAt(element) ?: return false
            val anchor = SmartPointerManager.createPointer(element)
            // Reading the parameters' types can need the index, which must not block the UI thread.
            ReadAction.nonBlocking<Optional<String>> { Optional.ofNullable(sample(provider, anchor)) }
                .expireWith(WalkService.get(project))
                .finishOnUiThread(ModalityState.defaultModalityState()) { sample ->
                    walk(project, provider, target.copy(anchor = anchor, sample = sample.orElse(null)))
                }
                .submit(AppExecutorUtil.getAppExecutorService())
            return true
        }

        /** A sample is a convenience: without one the dialog opens empty. */
        private fun sample(provider: TargetProvider, anchor: SmartPsiElementPointer<PsiElement>): String? = try {
            anchor.element?.let { provider.sampleInput(it) }
        } catch (e: IndexNotReadyException) {
            null
        }

        fun walk(project: Project, provider: TargetProvider, target: WalkTarget) {
            val dialog = InputDialog(project, target)
            if (!dialog.showAndGet()) return
            provider.prepare(
                project,
                target,
                ready = { WalkService.get(project).start(it, dialog.input, dialog.goalText) },
                failed = { Messages.showErrorDialog(project, it, "Codewalk") },
            )
        }
    }
}

abstract class WalkControl(text: String, description: String, icon: javax.swing.Icon) : AnAction(text, description, icon), DumbAware {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        val service = e.project?.let { WalkService.get(it) }
        e.presentation.isEnabled = service != null && service.isRunning && !service.isBusy
    }
}

class NextStepAction : WalkControl("Next Step", "Take the step the narrator suggests", CodewalkIcons.Next) {
    override fun actionPerformed(e: AnActionEvent) {
        e.project?.let { WalkService.get(it).next() }
    }
}

class StepIntoAction : WalkControl("Step Into", "Follow the call on this line", com.intellij.icons.AllIcons.Actions.TraceInto) {
    override fun actionPerformed(e: AnActionEvent) {
        e.project?.let { WalkService.get(it).next(Move.STEP_IN) }
    }
}

class StepOverAction : WalkControl("Step Over", "Run this line without going into its calls", com.intellij.icons.AllIcons.Actions.TraceOver) {
    override fun actionPerformed(e: AnActionEvent) {
        e.project?.let { WalkService.get(it).next(Move.STEP_OVER) }
    }
}

class StepOutAction : WalkControl("Step Out", "Finish this function and go back to its caller", com.intellij.icons.AllIcons.Actions.StepOut) {
    override fun actionPerformed(e: AnActionEvent) {
        e.project?.let { WalkService.get(it).next(Move.STEP_OUT) }
    }
}

class AutoPlayAction : ToggleAction("Auto-Play", "Keep stepping, pausing between steps", com.intellij.icons.AllIcons.Actions.RunAll), DumbAware {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun isSelected(e: AnActionEvent) = e.project?.let { WalkService.get(it).autoPlay } ?: false

    override fun setSelected(e: AnActionEvent, state: Boolean) {
        val service = e.project?.let { WalkService.get(it) } ?: return
        service.autoPlay = state
    }

    override fun update(e: AnActionEvent) {
        super.update(e)
        e.presentation.isEnabled = e.project?.let { WalkService.get(it).isRunning } ?: false
    }
}

class StopWalkAction : WalkControl("Stop", "End the walkthrough and the program", com.intellij.icons.AllIcons.Actions.Suspend) {
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project?.let { WalkService.get(it).isRunning } ?: false
    }

    override fun actionPerformed(e: AnActionEvent) {
        e.project?.let { WalkService.get(it).stop() }
    }
}

class RestartWalkAction : WalkControl("Walk Again", "Run the last walkthrough again with the same input", com.intellij.icons.AllIcons.Actions.Restart) {
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project?.let { WalkService.get(it).canRestart } ?: false
    }

    override fun actionPerformed(e: AnActionEvent) {
        e.project?.let { WalkService.get(it).restart() }
    }
}

class EditInputAction : WalkControl("Edit Input…", "Change the input of the last walkthrough and run it again", com.intellij.icons.AllIcons.Actions.Edit) {
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project?.let { WalkService.get(it).canRestart } ?: false
    }

    override fun actionPerformed(e: AnActionEvent) {
        e.project?.let { WalkService.get(it).editInput() }
    }
}

class OpenSettingsAction : AnAction("Codewalk Settings…", "Engine and narration settings", com.intellij.icons.AllIcons.General.Settings), DumbAware {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun actionPerformed(e: AnActionEvent) {
        ShowSettingsUtil.getInstance().showSettingsDialog(e.project, CodewalkConfigurable::class.java)
    }
}
