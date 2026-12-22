package io.droidmcp.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import io.droidmcp.app.MainActivity
import io.droidmcp.app.R
import io.droidmcp.app.appGraph
import io.droidmcp.app.data.server.LocalNetwork
import io.droidmcp.app.data.server.ServerStatus
import io.droidmcp.app.ui.text.Strings
import io.droidmcp.camera.CameraTools
import io.droidmcp.core.DroidMcp
import io.droidmcp.location.LocationTools
import io.droidmcp.server.DroidMcpServerService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Keeps the MCP server alive while the screen is off or the app is closed. The server itself is
 * built by the app-wide ServerController, so this also works when Android restarts the service
 * on its own (START_STICKY) with no activity around.
 */
class McpServerService : DroidMcpServerService() {

    private val controller get() = appGraph.server

    /** Refreshes the notification while the service lives: address changes, pauses. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        controller.onServiceCreated(this)
        scope.launch {
            combine(controller.status, appGraph.networkUpdates) { status, net -> status to net }
                .drop(1)
                .collect { (status, net) -> refreshNotification(status, net) }
        }
        // Android hands out camera and location access only while the app is on screen.
        scope.launch {
            combine(appGraph.foreground.isForeground, appGraph.permissions.granted) { visible, granted -> visible to granted }
                .collect { (visible, _) -> if (visible) refreshForegroundTypes() }
        }
        scope.launch {
            controller.status
                .map { (it as? ServerStatus.Paused)?.needsAppOpen == true }
                .distinctUntilChanged()
                .collect { waiting ->
                    // In the app already: the Home card says it, and the name is read again anyway.
                    if (waiting && !appGraph.foreground.isForeground.value) PausedAlert.show(this@McpServerService)
                    if (!waiting) PausedAlert.cancel(this@McpServerService)
                }
        }
    }

    /** Camera and location for their tools while the app is closed, as far as the user granted them. */
    override fun extraForegroundTypes(): Int {
        var types = 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && CameraTools.hasPermissions(this)) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && LocationTools.hasPermissions(this)) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        }
        return types
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Before the SDK's own channel setup, which then finds the channel and keeps its text.
        nameNotificationChannel(
            CHANNEL_ID,
            R.string.service_channel_server_name,
            R.string.service_channel_server_description,
            NotificationManager.IMPORTANCE_MIN,
        )
        val result = super.onStartCommand(intent, flags, startId)
        // START_NOT_STICKY means it couldn't enter the foreground and is stopping itself.
        if (result != START_NOT_STICKY) controller.onServiceForeground(this)
        return result
    }

    override fun onDestroy() {
        scope.cancel()
        PausedAlert.cancel(this)
        super.onDestroy()
    }

    private fun refreshNotification(status: ServerStatus, net: LocalNetwork) {
        if (status is ServerStatus.Stopped || status is ServerStatus.Failed) return
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, buildNotification(status, net))
    }

    override fun createServer(): DroidMcp = controller.createServer(owner = this)

    override fun onServerStarted(server: DroidMcp) = controller.onServiceStarted(this, server)

    override fun onServerStartFailed(error: Exception) = controller.onServiceFailed(this, error)

    override fun onServerStopped() = controller.onServiceStopped(this)

    override val smallIconRes: Int get() = R.drawable.ic_stat_server

    override fun buildNotification(): Notification =
        buildNotification(controller.status.value, appGraph.network.current())

    private fun buildNotification(status: ServerStatus, net: LocalNetwork): Notification {
        val running = status as? ServerStatus.Running
        val address = net.address
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getBroadcast(
            this,
            0,
            Intent(this, StopServerReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(smallIconRes)
            .setContentTitle(
                Strings.get(
                    if (status is ServerStatus.Paused) R.string.service_notification_title_paused else R.string.service_notification_title_on,
                ),
            )
            .setContentText(
                when {
                    status is ServerStatus.Paused -> status.detail
                    running == null -> Strings.get(R.string.service_notification_starting)
                    // Loopback only: the Wi-Fi address would look reachable but isn't.
                    running.usbOnly -> Strings.get(R.string.service_notification_usb_only, running.port)
                    address != null -> Strings.get(R.string.service_notification_listening, address, running.port)
                    else -> Strings.get(R.string.service_notification_no_network)
                },
            )
            .setContentIntent(open)
            .addAction(0, Strings.get(R.string.service_notification_stop), stop)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }
}

/**
 * Creates the notification channel [id], or renames it, in the current language. Android keeps
 * the importance of a channel that exists, so this only changes its name and description.
 */
internal fun Context.nameNotificationChannel(id: String, @StringRes name: Int, @StringRes description: Int, importance: Int) {
    val manager = getSystemService(NotificationManager::class.java) ?: return
    manager.createNotificationChannel(
        NotificationChannel(id, Strings.get(name), importance).apply { this.description = Strings.get(description) },
    )
}

/** "Stop" action on the server notification. */
class StopServerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        context.appGraph.server.stop()
    }
}
