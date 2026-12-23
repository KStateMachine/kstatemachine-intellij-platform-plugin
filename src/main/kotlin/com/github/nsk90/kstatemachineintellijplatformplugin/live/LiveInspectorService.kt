package com.github.nsk90.kstatemachineintellijplatformplugin.live

import com.github.nsk90.kstatemachineintellijplatformplugin.live.server.LiveTraceServer
import com.github.nsk90.kstatemachineintellijplatformplugin.live.server.ServerStatus
import com.github.nsk90.kstatemachineintellijplatformplugin.live.session.SessionRegistry
import com.github.nsk90.kstatemachineintellijplatformplugin.MyBundle
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.util.text.StringUtil
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.messages.Topic
import ru.nsk.kstatemachine.trace.format.TRACE_FORMAT_VERSION
import ru.nsk.kstatemachine.trace.format.WelcomeRecord
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Notified when sessions or the server status change, at most [LiveInspectorService.NOTIFY_DELAY_MS] apart */
fun interface LiveInspectorListener {
    fun changed()

    companion object {
        @Topic.AppLevel
        val TOPIC = Topic(LiveInspectorListener::class.java, Topic.BroadcastDirection.NONE)
    }
}

/** Owns the live trace server and the sessions, for the whole IDE */
@Service(Service.Level.APP)
class LiveInspectorService : Disposable {
    private val settings get() = LiveInspectorSettings.getInstance()
    private val notifyScheduled = AtomicBoolean()

    val registry = SessionRegistry(
        maxActionsPerMachine = { settings.state.maxActions },
        maxEndedMachinesPerSession = { settings.state.maxEndedMachines },
        onChanged = ::scheduleNotify,
    )

    @Volatile
    var status: ServerStatus = ServerStatus.Stopped
        private set

    private var server: LiveTraceServer? = null

    /** Starts the server if it is enabled in the settings and not running */
    @Synchronized
    fun startIfEnabled() {
        if (!settings.state.enabled || server != null) return
        start(settings.state.port)
    }

    /** Applies changed settings: stops the server and starts it again if it is enabled */
    @Synchronized
    fun restart() {
        stop()
        startIfEnabled()
    }

    @Synchronized
    fun stop() {
        val current = server ?: return
        server = null
        try {
            current.stop(STOP_TIMEOUT_MS)
        } catch (e: Exception) {
            thisLogger().warn("stopping the live trace server failed", e)
        }
        updateStatus(ServerStatus.Stopped)
    }

    private fun start(port: Int) {
        val welcome = WelcomeRecord(TRACE_FORMAT_VERSION, serverName = SERVER_NAME)
        lateinit var newServer: LiveTraceServer
        newServer = LiveTraceServer(port, registry, welcome, ::notifyIncompatible) { newStatus ->
            if (newStatus !is ServerStatus.Running) {
                thisLogger().info("live trace server: $newStatus")
                forget(newServer) // not running: the next startIfEnabled tries again
            }
            updateStatus(newStatus)
        }
        server = newServer
        newServer.start()
    }

    @Synchronized
    private fun forget(failed: LiveTraceServer) {
        if (server === failed) server = null
    }

    /** The app stops sending after a reject, so this is shown once per app run */
    private fun notifyIncompatible(appName: String, message: String) {
        NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP)
            .createNotification(
                MyBundle.message("live.notification.incompatible.title", appName),
                StringUtil.escapeXmlEntities(message),
                NotificationType.WARNING,
            )
            .notify(null)
    }

    private fun updateStatus(newStatus: ServerStatus) {
        status = newStatus
        scheduleNotify()
    }

    /** Coalesces change notifications, the server may deliver thousands of records per second */
    private fun scheduleNotify() {
        if (!notifyScheduled.compareAndSet(false, true)) return
        AppExecutorUtil.getAppScheduledExecutorService().schedule({
            notifyScheduled.set(false)
            val application = ApplicationManager.getApplication()
            if (!application.isDisposed) application.messageBus.syncPublisher(LiveInspectorListener.TOPIC).changed()
        }, NOTIFY_DELAY_MS, TimeUnit.MILLISECONDS)
    }

    override fun dispose() = stop()

    companion object {
        const val NOTIFY_DELAY_MS = 50L
        private const val STOP_TIMEOUT_MS = 1_000
        private const val SERVER_NAME = "KStateMachine IntelliJ plugin"
        private const val NOTIFICATION_GROUP = "KStateMachine Live Inspector"

        fun getInstance(): LiveInspectorService = service()
    }
}
