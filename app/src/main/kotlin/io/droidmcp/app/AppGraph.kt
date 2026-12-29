package io.droidmcp.app

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import io.droidmcp.app.data.shared.InboxStore
import io.droidmcp.app.data.shared.SharedStore
import io.droidmcp.share.SharedInbox
import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Context
import io.droidmcp.app.confirm.ApprovalPolicy
import io.droidmcp.app.confirm.ConfirmationCenter
import io.droidmcp.app.data.update.UpdateChecker
import io.droidmcp.app.data.update.UpdateNotification
import io.droidmcp.app.data.permissions.Capabilities
import io.droidmcp.app.data.permissions.PermissionRepository
import io.droidmcp.app.data.backup.BackupManager
import io.droidmcp.app.ui.text.Strings
import io.droidmcp.app.data.backup.DocumentIo
import io.droidmcp.app.data.server.LocalNameResponder
import io.droidmcp.app.data.server.tlsKeystoreFile
import androidx.core.net.toUri
import kotlinx.coroutines.withContext
import io.droidmcp.app.data.server.LocalNetwork
import io.droidmcp.app.data.server.localNameTarget
import io.droidmcp.app.data.server.NetworkAddress
import io.droidmcp.app.data.server.ServerController
import io.droidmcp.app.data.settings.AppSettings
import io.droidmcp.app.data.settings.SettingsRepository
import io.droidmcp.app.data.tools.ToolCatalog
import io.droidmcp.app.service.McpNotificationListenerService
import io.droidmcp.ask.UserQuestions
import io.droidmcp.audit.RoomAuditSink
import io.droidmcp.core.transport.TokenStore
import io.droidmcp.notification.NotificationHistory
import io.droidmcp.overlay.GuideOverlay
import io.droidmcp.playback.NotificationListenerHolder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import java.lang.ref.WeakReference

/**
 * The app's object graph, built once in [DroidMcpApp]. Plain constructor injection: every
 * dependency is visible here, and tests build the pieces with fakes instead.
 */
class AppGraph(app: Application) {

    init {
        // Before anything checks permissions: notification-access checks read this holder.
        NotificationListenerHolder.set(ComponentName(app, McpNotificationListenerService::class.java))
    }

    /** Lives as long as the process; owns the server and the settings cache. */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val foreground = ForegroundTracker()

    val settings = SettingsRepository(app)
    val permissions = PermissionRepository(app)
    val network = NetworkAddress(app)

    private val shareScreenShown = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /**
     * The Share screen is in front, so the Wi-Fi name can be read again. It isn't [foreground]:
     * approvals would then wait for a dialog that only MainActivity shows.
     */
    fun onShareScreenShown() {
        shareScreenShown.tryEmit(Unit)
    }

    /**
     * One network callback for everyone (server, notification, screens) instead of one each. Also
     * re-read when Wi-Fi details access changes: the Wi-Fi name becomes readable without any network
     * event, and a server paused for "can't read the Wi-Fi name" must notice. And re-read when the
     * app comes to the front: Android hides the name from background apps, and the network callback
     * doesn't fire again just because it became readable.
     */
    val networkUpdates: Flow<LocalNetwork> = merge(
        network.observe(),
        permissions.granted
            .map { Capabilities.WIFI in it }
            .distinctUntilChanged()
            .drop(1)
            .map { network.current() },
        foreground.isForeground
            .drop(1)
            .filter { it }
            .map { network.current() },
        shareScreenShown.map { network.current() },
    )
        .distinctUntilChanged()
        .flowOn(Dispatchers.Default)
        .shareIn(appScope, SharingStarted.WhileSubscribed(SHARE_STOP_MS), replay = 1)

    /**
     * Every HTTP tools/call, kept for 7 days. Backs the Activity screen. Built on first use, not in
     * Application.onCreate: right after boot a busy phone can take long enough setting up the
     * database that Android gives up on starting the process (seen as an ANR on Android 15).
     */
    val audit: RoomAuditSink by lazy { RoomAuditSink(app) }

    val approvals = ApprovalPolicy(settings, appScope)

    /** What clients ask with `ask_user`: a dialog while the app is open, otherwise a notification. */
    val questions = UserQuestions.shared(app)

    val confirmations = ConfirmationCenter(
        app,
        isAppInForeground = { foreground.isForeground.value },
        policy = approvals,
        clientQuestion = questions::hasPending,
    )

    // Home's banner says it while the app is open; the notification is for when it isn't.
    val updates = UpdateChecker(
        settings,
        BuildConfig.VERSION_NAME,
        notify = { version -> if (!foreground.isForeground.value) UpdateNotification.show(app, version) },
    )

    val catalog = ToolCatalog(app, currentActivity = { foreground.currentActivity() })

    val server = ServerController(
        context = app,
        settings = settings,
        catalog = catalog,
        permissions = permissions,
        auditSink = { audit },
        confirmer = confirmations,
        pendingApproval = confirmations::hasPending,
        scope = appScope,
        network = networkUpdates,
        currentNetwork = network::current,
    )

    init {
        confirmations.hasOwnApprovals = server::hasOwnApprovals
    }

    val backups = BackupManager(settings, server, tlsKeystoreFile(app))

    /** Reads and writes the files the user picks for backups. */
    val documents = object : DocumentIo {
        override suspend fun read(uri: String): ByteArray = withContext(Dispatchers.IO) {
            app.contentResolver.openInputStream(uri.toUri())?.use { input ->
                // A backup is a few KB; refuse anything absurd instead of filling memory.
                val bytes = input.readNBytesCompat(MAX_BACKUP_BYTES + 1)
                require(bytes.size <= MAX_BACKUP_BYTES) { "File too large" }
                bytes
            } ?: error("Couldn't open $uri")
        }

        override suspend fun write(uri: String, bytes: ByteArray) = withContext(Dispatchers.IO) {
            app.contentResolver.openOutputStream(uri.toUri(), "wt")?.use { it.write(bytes) } ?: error("Couldn't open $uri")
        }
    }

    /** What the user shared from other apps, for computers to fetch. */
    val shared: SharedStore by lazy { InboxStore(SharedInbox(app)) }

    /** Answers for `<name>.local` while the server serves on Wi-Fi; see [localNameTarget]. */
    val localName = LocalNameResponder(app)

    init {
        // Shizuku's binder arrives asynchronously after process start, and can die with the
        // Shizuku app. Re-check so the shell tools appear or disappear on their own.
        Shizuku.addBinderReceivedListenerSticky { permissions.refresh() }
        Shizuku.addBinderDeadListener { permissions.refresh() }

        // An approval shown as an in-app dialog follows the user out of the app as a notification,
        // and the notification goes away again when they come back to the dialog.
        appScope.launch {
            foreground.isForeground.drop(1).collect { visible ->
                if (visible) confirmations.onAppForegrounded() else confirmations.onAppBackgrounded()
                questions.setShownInApp(visible)
            }
        }
        // Answer for <name>.local while the server is reachable over Wi-Fi. collectLatest stops the
        // old responder (which says goodbye) whenever the name, the address or the server changes.
        appScope.launch {
            combine(server.status, server.currentSettings, networkUpdates) { status, s, net -> localNameTarget(status, s, net) }
                .distinctUntilChanged()
                .collectLatest { target -> if (target != null) localName.run(target.first, target.second) else localName.idle() }
        }
        // Keep a day of notifications only while the user wants that; switching it off deletes them.
        appScope.launch {
            settings.settings.map { it.keepNotificationHistory }.distinctUntilChanged().collect { keep ->
                withContext(Dispatchers.IO) { if (keep) NotificationHistory.start(app) else NotificationHistory.stop(app) }
            }
        }
        // Whoever gets a computer's name or the main token next must not read the answers to the old one's questions.
        appScope.launch {
            var before = emptyMap<String, String>()
            server.currentSettings.map { it.clientTokens() }.distinctUntilChanged().collect { after ->
                before.filter { (label, token) -> after[label] != token }.keys.forEach(questions::forget)
                before = after
            }
        }
        // A guide on screen could cover an approval's details or a question; take it down when one appears.
        appScope.launch {
            combine(confirmations.pending, questions.pending) { approvals, asked -> approvals.isNotEmpty() || asked.isNotEmpty() }
                .distinctUntilChanged()
                .collect { waiting -> if (waiting) GuideOverlay.shared(app).hide() }
        }
    }
}

/** Pure: every client label with the token it has now. */
internal fun AppSettings.clientTokens(): Map<String, String> = buildMap {
    token?.let { put(TokenStore.PRIMARY_LABEL, it) }
    pairedComputers.forEach { put(it.name, it.token) }
}

private const val SHARE_STOP_MS = 5_000L
private const val MAX_BACKUP_BYTES = 4 * 1024 * 1024

/** InputStream.readNBytes needs API 33; this reads up to [limit] bytes on any version. */
private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (out.size() < limit) {
        val n = read(buffer, 0, minOf(buffer.size, limit - out.size()))
        if (n < 0) break
        out.write(buffer, 0, n)
    }
    return out.toByteArray()
}

/** Whether an activity of ours is on screen, and which one (printing needs an Activity). */
class ForegroundTracker {
    private val _isForeground = MutableStateFlow(false)
    val isForeground: StateFlow<Boolean> = _isForeground.asStateFlow()

    @Volatile
    private var resumed: WeakReference<Activity>? = null

    fun onStart() {
        _isForeground.value = true
    }

    fun onStop() {
        _isForeground.value = false
    }

    fun onResume(activity: Activity) {
        resumed = WeakReference(activity)
    }

    fun onPause(activity: Activity) {
        if (resumed?.get() === activity) resumed = null
    }

    fun currentActivity(): Activity? = resumed?.get()?.takeUnless { it.isFinishing || it.isDestroyed }
}

class DroidMcpApp : Application() {
    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        Strings.install(this)
        graph = AppGraph(this)
    }
}

/** The graph from any context: `context.appGraph.server`. */
val Context.appGraph: AppGraph get() = (applicationContext as DroidMcpApp).graph
