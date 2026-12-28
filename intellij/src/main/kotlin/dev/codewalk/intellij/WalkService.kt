package dev.codewalk.intellij

import com.google.gson.JsonElement
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindowManager
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.Timer

/**
 * One walkthrough at a time per project: starts the engine, asks it for each
 * step and shows the step in the editor and the Codewalk tool window.
 */
@Service(Service.Level.PROJECT)
class WalkService(private val project: Project) : Disposable {
    private class Session(val client: EngineClient, val id: String, val target: WalkTarget)

    private val log = Logger.getInstance(WalkService::class.java)
    private val decor = EditorDecor(project)
    private val busyFlag = AtomicBoolean(false)
    @Volatile private var session: Session? = null
    private var timer: Timer? = null
    private var panel: WalkPanel? = null
    private var lastStart: Triple<WalkTarget, JsonElement?, String?>? = null

    /** Who explains the current steps, once the engine has started. */
    @Volatile var explainer: Explainer? = null
        private set
    val lastInput: JsonElement? get() = lastStart?.second

    val steps = mutableListOf<Step>()
    val isRunning: Boolean get() = session != null
    val isBusy: Boolean get() = busyFlag.get()
    val canRestart: Boolean get() = lastStart != null && !isBusy
    var autoPlay: Boolean = false
        set(value) {
            field = value
            if (value) scheduleNext() else timer?.stop()
        }

    fun attach(panel: WalkPanel) {
        this.panel = panel
    }

    fun start(target: WalkTarget, input: JsonElement?, goal: String?) {
        stop()
        lastStart = Triple(target, input, goal)
        steps.clear()
        explainer = null
        ToolWindowManager.getInstance(project).getToolWindow("Codewalk")?.show()
        panel?.starting(target)
        busyFlag.set(true)
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val settings = CodewalkSettings.get()
                val (narrator, env) = settings.narratorParams()
                val base = project.basePath ?: throw EngineException("open a project folder first")
                val client = EngineClient(settings.engineCommand(), base, env) { log.info("codewalk: $it") }
                client.request("initialize")
                val params = mutableMapOf<String, Any?>(
                    "target" to target.target,
                    "cwd" to base,
                    "input" to input,
                    "goal" to goal?.ifBlank { null },
                    "language" to target.language,
                    "maxDepth" to settings.state.maxDepth,
                )
                params.putAll(narrator)
                params.putAll(target.launch)
                val started = client.request("walkthrough/start", params)
                explainer = Explainer.from(started, narrator["model"] as? String)
                session = Session(client, started.get("sessionId").asString, target)
                fetch(null)
            } catch (e: Throwable) {
                fail(e)
            }
        }
    }

    fun restart() {
        val (target, input, goal) = lastStart ?: return
        start(target, input, goal)
    }

    /** Opens the input dialog for the last walkthrough, with the input it ran with. */
    fun editInput() {
        if (!canRestart) return
        val target = lastStart?.first ?: return
        autoPlay = false
        val element = target.anchor?.element
        if (element != null && WalkThroughAction.walkAt(project, element)) return
        // The function was moved or renamed since: run it as it was found the first time.
        val provider = TargetProvider.EP.extensionList.firstOrNull { it.handles(target) } ?: return
        WalkThroughAction.walk(project, provider, target)
    }

    /** The next step: the narrator's choice of move, or [move]. */
    fun next(move: Move? = null) {
        if (session == null || !busyFlag.compareAndSet(false, true)) return
        panel?.refreshToolbar()
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                fetch(move)
            } catch (e: Throwable) {
                fail(e)
            }
        }
    }

    /** Runs on a pooled thread with the busy flag set. */
    private fun fetch(move: Move?) {
        val current = session ?: return
        val step = current.client.step(
            current.client.request("walkthrough/next", mapOf("sessionId" to current.id, "action" to move?.wire)),
        )
        ApplicationManager.getApplication().invokeLater {
            busyFlag.set(false)
            if (project.isDisposed) return@invokeLater
            show(step)
        }
    }

    private fun show(step: Step) {
        steps += step
        panel?.show(step, steps)
        if (step.isDone) {
            decor.clear()
            finish()
            autoPlay = false
        } else {
            decor.show(step, CodewalkSettings.get().state.inlineNarration)
            if (autoPlay) scheduleNext()
        }
        panel?.refreshToolbar()
    }

    private fun scheduleNext() {
        timer?.stop()
        if (session == null) return
        timer = Timer(CodewalkSettings.get().state.autoPlayDelayMs) { if (autoPlay && !isBusy) next() }.apply {
            isRepeats = false
            start()
        }
    }

    private fun fail(e: Throwable) {
        log.warn("Codewalk walkthrough failed", e)
        ApplicationManager.getApplication().invokeLater {
            busyFlag.set(false)
            autoPlay = false
            finish()
            decor.clear()
            val message = e.message ?: e.javaClass.simpleName
            panel?.error(message)
            panel?.refreshToolbar()
            NotificationGroupManager.getInstance().getNotificationGroup("Codewalk")
                .createNotification("Codewalk", message, NotificationType.ERROR)
                .notify(project)
        }
    }

    private fun finish() {
        val current = session ?: return
        session = null
        Disposer.dispose(current.client)
    }

    fun stop() {
        timer?.stop()
        autoPlay = false
        val current = session
        if (current != null) {
            session = null
            ApplicationManager.getApplication().executeOnPooledThread {
                try {
                    current.client.request("walkthrough/stop", mapOf("sessionId" to current.id), timeoutMinutes = 1)
                } catch (_: Throwable) {
                    // stopping anyway
                }
                Disposer.dispose(current.client)
            }
        }
        busyFlag.set(false)
        decor.clear()
        panel?.refreshToolbar()
    }

    fun reveal(step: Step) = decor.show(step, CodewalkSettings.get().state.inlineNarration)

    override fun dispose() = stop()

    companion object {
        fun get(project: Project): WalkService = project.getService(WalkService::class.java)
    }
}
