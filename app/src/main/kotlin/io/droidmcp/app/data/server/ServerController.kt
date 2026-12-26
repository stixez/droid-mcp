package io.droidmcp.app.data.server

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.LocationManager
import android.util.Log
import com.topjohnwu.superuser.Shell
import androidx.core.content.ContextCompat
import io.droidmcp.app.R
import io.droidmcp.app.confirm.ConfirmationCenter
import io.droidmcp.app.data.permissions.Capabilities
import io.droidmcp.app.data.permissions.PermissionSource
import io.droidmcp.app.data.settings.AccessLevel
import io.droidmcp.app.data.settings.AppSettings
import io.droidmcp.app.data.settings.ApprovalLevel
import io.droidmcp.app.data.settings.PairedComputer
import io.droidmcp.app.data.settings.SettingsRepository
import io.droidmcp.app.data.settings.SettingsStore
import io.droidmcp.app.data.tools.ToolCatalog
import io.droidmcp.app.service.McpServerService
import io.droidmcp.app.ui.text.Strings
import io.droidmcp.calendar.CalendarTools
import io.droidmcp.contacts.ContactsTools
import io.droidmcp.core.AuditSink
import io.droidmcp.core.BrowserPairing
import io.droidmcp.core.DroidMcp
import io.droidmcp.core.McpTool
import io.droidmcp.core.ToolCallConfirmer
import io.droidmcp.core.ToolRegistry
import io.droidmcp.core.transport.HttpTransport
import io.droidmcp.core.transport.TokenStore
import io.droidmcp.files.FilesTools
import io.droidmcp.media.MediaTools
import io.droidmcp.notification.NotificationListenerBus
import io.droidmcp.notificationsreply.NotificationsReplyTools
import io.droidmcp.notificationsreply.NotificationsResourceProvider
import io.droidmcp.sms.SmsResourceProvider
import io.droidmcp.sms.SmsTools
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import io.droidmcp.server.DroidMcpServerService
import io.droidmcp.tls.SelfSignedCert
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Duration
import java.time.ZoneId
import android.os.SystemClock
import java.time.LocalDateTime
import java.net.BindException

/** What the server is doing right now. */
sealed interface ServerStatus {
    data object Stopped : ServerStatus
    data object Starting : ServerStatus

    /** [port], [tls] and [token] are what the live server uses, which may differ from saved settings. */
    data class Running(
        val port: Int,
        val tls: Boolean,
        val token: String,
        val toolCount: Int,
        val startedAt: Long,
        /** Listening on loopback only, reached through `adb forward`. */
        val usbOnly: Boolean = false,
    ) : ServerStatus

    /**
     * The service is up but not listening, because of the network the phone is on. With
     * [canServeHere] the user can serve on it anyway ([ServerControl.serveOnThisNetwork]).
     */
    data class Paused(
        val reason: String,
        val canServeHere: Boolean = false,
        /** Only opening the app can end it: Android hides the Wi-Fi name from background apps. */
        val needsAppOpen: Boolean = false,
        /** Outside the active hours; ends on its own when they start. */
        val outsideHours: Boolean = false,
    ) : ServerStatus {
        /** [reason] without its "Paused: " prefix, capitalised, for places that already say it's paused. */
        val detail: String
            get() = reason.removePrefix(Strings.get(R.string.server_paused_reason, "")).replaceFirstChar { it.uppercase() }
    }

    data class Failed(val reason: String) : ServerStatus
}

/** The settings that are baked into a server when it's built; changing them restarts it ([ServerController]). */
private data class BakedSettings(
    val port: Int,
    val readOnly: Boolean,
    val tls: Boolean,
    val strictShellPolicy: Boolean,
    val allowFileWrites: Boolean,
    val keepNotificationHistory: Boolean,
    val confirmRiskyCalls: Boolean,
    val token: String?,
    val usbOnly: Boolean,
    /** The names in the HTTPS certificate; only matter while HTTPS is on. */
    val certificateHosts: List<String>?,
    /** The IP addresses in the HTTPS certificate, likewise. */
    val certificateAddresses: List<String>?,
) {
    // With HTTPS the server always binds the HTTPS port, so the HTTP port doesn't matter then.
    constructor(s: AppSettings) : this(
        s.activePort,
        s.readOnly, s.tlsEnabled, s.strictShellPolicy, s.allowFileWrites, s.keepNotificationHistory,
        s.confirmRiskyCalls, s.token, s.usbOnly,
        s.certificateHosts(localNameSupported).takeIf { s.tlsEnabled },
        s.certificateAddresses().takeIf { s.tlsEnabled },
    )
}

/** What the features need from the server; [ServerController] is the real one. */
interface ServerControl {
    val status: StateFlow<ServerStatus>

    /**
     * True while running with saved settings the server wasn't built with. The controller
     * restarts the server on its own a moment later, so screens show this as "applying".
     */
    val restartNeeded: StateFlow<Boolean>

    /** SHA-256 of the TLS certificate while TLS is on, for clients that pin it. */
    val tlsFingerprint: StateFlow<String?>

    /** The TLS certificate (PEM) while TLS is on, for clients that trust it as a file. */
    val tlsCertificate: StateFlow<String?>

    /**
     * Trusted Wi-Fi paused the server while the app was closed, only because Android hid the
     * Wi-Fi name from a background app. "All the time" location would have avoided it.
     */
    val pausedWhileClosed: StateFlow<Boolean>

    fun dismissPausedWhileClosed()

    /** Minutes without use after which the server stopped on its own; null once it starts again. */
    val stoppedWhenIdle: StateFlow<Int?>

    fun dismissStoppedWhenIdle()

    /**
     * Paused on a Wi-Fi without HTTPS that the user hasn't served on: serve on it. A readable
     * name joins the trusted networks; a hidden one is allowed until the network changes.
     */
    fun serveOnThisNetwork()

    fun start()
    fun stop()

    /** Restart a running server so saved settings apply; starts a stopped one. */
    fun restart()

    /** Restart only if running (e.g. after the token changed); a stopped server stays stopped. */
    fun restartIfRunning()

    /** Switch tools on or off. Persisted, and applied to a running server at once. */
    fun setToolsEnabled(names: Set<String>, enabled: Boolean)
}

/** Computers with their own tokens. */
interface PairingControl {
    /** Lets a computer fetch its command with a browser; open it with [openBrowserPairing]. */
    val browserPairing: BrowserPairing

    /** Opens [browserPairing] for [BrowserPairing.DEFAULT_WINDOW_MILLIS], in the user's language. */
    fun openBrowserPairing()

    /** Create a token for a new computer named [name]; replaces one with the same name. */
    suspend fun addComputer(name: String): PairedComputer

    /** The computer's token stops working at once. */
    suspend fun revokeComputer(name: String)

    /**
     * Give [name] a new token and stop the old one at once, keeping the name (and so its activity).
     * Null if there's no such computer.
     */
    suspend fun replaceToken(name: String): PairedComputer?

    /**
     * Limit what [name] may use. Applies to its open connections at once: they're told to list
     * their tools again. [tools] matters only for [AccessLevel.Chosen].
     */
    suspend fun setComputerAccess(name: String, access: AccessLevel, tools: Set<String>)

    /** When the phone asks before [name]'s calls run. Applies to its next call. */
    suspend fun setComputerApprovals(name: String, approvals: ApprovalLevel)
}

/**
 * Pure: whether the client with [label] may see and call [toolName]. The shared token ("primary")
 * and an open server ("anonymous") get everything the phone offers; a paired computer gets what
 * its access allows; any other label (a computer removed a moment ago) gets nothing.
 */
fun clientAllows(computers: Map<String, PairedComputer>, label: String, toolName: String, readOnly: Boolean): Boolean {
    // A paired computer's limits come first, whatever its name (a restored backup isn't checked by the UI).
    computers[label]?.let { return it.allows(toolName, readOnly) }
    return label == TokenStore.PRIMARY_LABEL || label == HttpTransport.ANONYMOUS_LABEL
}

/**
 * Pure: whether a call from [label] to [tool] waits for the user. [askFirst] is "Ask before risky
 * actions" as the server was built with; [risky] says whether the tool sends, changes, deletes or
 * goes online (or taps while an approval waits). A paired computer's own level comes first;
 * everyone else (the shared token, in-process calls) follows [askFirst].
 */
fun needsApproval(computers: Map<String, PairedComputer>, label: String?, askFirst: Boolean, risky: Boolean): Boolean =
    when (label?.let { computers[it] }?.approvals) {
        ApprovalLevel.Every -> true
        ApprovalLevel.Risky -> risky
        ApprovalLevel.Phone, null -> askFirst && risky
    }

/**
 * Owns the one [DroidMcp] instance for the whole app. It lives in the app graph rather than in a
 * ViewModel, so the server outlives every screen, and the foreground service can rebuild it on
 * its own when Android restarts the process.
 *
 * Flow: [start] launches [McpServerService]; the service registers itself ([onServiceCreated]),
 * calls [createServer] on a background thread and reports back through [onServiceStarted] /
 * [onServiceFailed] / [onServiceStopped]. Every callback names its service instance, and only the
 * newest one counts, so a slow build from a service that was already stopped can't publish itself.
 *
 * The controller pauses the listener whenever [trustVerdict] says the network isn't fine to
 * serve on ("trusted Wi-Fi only", or a new Wi-Fi without HTTPS) and resumes when it is. The
 * service stays up meanwhile, so it can resume without a background service start, which
 * Android forbids.
 */
class ServerController(
    private val context: Context,
    private val settings: SettingsStore,
    private val catalog: ToolCatalog,
    private val permissions: PermissionSource,
    /** Called on the build thread, so a lazily built sink isn't created on the main thread. */
    private val auditSink: () -> AuditSink,
    private val confirmer: ToolCallConfirmer,
    /** Whether an approval is waiting for the user; see [ConfirmationCenter.UI_DRIVERS]. */
    private val pendingApproval: () -> Boolean = { false },
    private val scope: CoroutineScope,
    private val network: Flow<LocalNetwork>,
    private val currentNetwork: () -> LocalNetwork,
) : ServerControl, PairingControl {

    override val browserPairing = BrowserPairing()

    override fun openBrowserPairing() {
        // The user is at it: "Stop when unused" shouldn't end it halfway.
        markUsed()
        browserPairing.open(pairingPageText())
    }

    private val _status = MutableStateFlow<ServerStatus>(ServerStatus.Stopped)
    override val status: StateFlow<ServerStatus> = _status.asStateFlow()

    private val _tlsFingerprint = MutableStateFlow<String?>(null)
    override val tlsFingerprint: StateFlow<String?> = _tlsFingerprint.asStateFlow()

    private val _tlsCertificate = MutableStateFlow<String?>(null)
    override val tlsCertificate: StateFlow<String?> = _tlsCertificate.asStateFlow()

    private val _pausedWhileClosed = MutableStateFlow(false)
    override val pausedWhileClosed: StateFlow<Boolean> = _pausedWhileClosed.asStateFlow()

    private val _stoppedWhenIdle = MutableStateFlow<Int?>(null)
    override val stoppedWhenIdle: StateFlow<Int?> = _stoppedWhenIdle.asStateFlow()

    /**
     * `elapsedRealtime` of the last tool call starting or ending, or of the server starting or
     * resuming; for [AppSettings.idleStopMinutes].
     */
    @Volatile
    private var lastUse = 0L

    /** Ticks when [ServerAlarm] fires, restarting the matching watcher. */
    private val hoursWake = MutableStateFlow(0L)
    private val idleWake = MutableStateFlow(0L)

    /** Watches the SMS store while a server exists; see [SmsTools.observeInbox]. */
    private var smsObserver: AutoCloseable? = null
    private val smsChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Moves on at each active-hours boundary, so the verdict is worked out again. */
    private val clock = MutableStateFlow(System.currentTimeMillis())

    /** Latest saved settings, for quick synchronous reads. Starts with defaults until DataStore loads. */
    val currentSettings: StateFlow<AppSettings> =
        settings.settings.stateIn(scope, SharingStarted.Eagerly, AppSettings())

    /** The full settings the running server was built with; null when no server. */
    private val built = MutableStateFlow<AppSettings?>(null)

    override val restartNeeded: StateFlow<Boolean> =
        combine(currentSettings, built, _status) { current, used, status ->
            // Paused counts too: turning on HTTPS or USB only is how to serve on a network that paused it.
            (status is ServerStatus.Running || status is ServerStatus.Paused) &&
                used != null && BakedSettings(used) != BakedSettings(current)
        }.stateIn(scope, SharingStarted.Eagerly, false)

    @Volatile
    private var server: DroidMcp? = null

    /** The service instance that currently owns the server; older instances are ignored. */
    @Volatile
    private var activeOwner: Any? = null

    /** Port the last build tried to bind, for error messages. */
    @Volatile
    private var attemptedPort: Int = AppSettings.DEFAULT_PORT

    /** Serialises builds, tool syncs and gating so they can't interleave. */
    private val buildLock = Mutex()

    private var restartPending = false

    /**
     * The user stopped the server and it hasn't started since. Status stays Running until the old
     * instance finishes shutting down (up to ~2 s), and a settings change landing in that window
     * mustn't restart what the user just turned off.
     */
    @Volatile private var stopRequested = false

    /** A restart was asked for while starting (e.g. the token changed); do it once running. */
    private var restartAfterStart = false

    /**
     * The service instance the app itself stopped (user, restart, failed resume). Its end isn't a
     * refused start, even while a newer start() already says Starting.
     */
    @Volatile
    private var stoppedOwner: Any? = null

    /** Counts start() calls; compared with [startsAtStop] to see a start that came after a stop. */
    @Volatile
    private var starts = 0

    @Volatile
    private var startsAtStop = 0

    /** Guards [activeOwner] together with the server fields, against a build finishing during a stop. */
    private val ownerLock = Any()

    /** When the last service stopped, to tell a port still held by it from a real conflict. */
    @Volatile
    private var lastStopAt = 0L

    private var bindRetried = false

    /** Which shell backend the registered shell tools use; a switch needs new instances. */
    private var builtShellBackend: String? = null

    /**
     * The service that has reached the foreground, if any. Stopping a service started with
     * startForegroundService before it gets there crashes the app, so such a stop waits.
     */
    private var foregroundOwner: Any? = null
    private var stopWhenForeground = false

    /** The trust verdict the network flow last produced, for a server that starts later. */
    @Volatile
    private var latestVerdict: TrustVerdict? = null
    @Volatile
    private var verdictKnown = false

    /** The VPNs the network flow last saw, read on every request by [servesLocalAddress]. */
    @Volatile
    private var vpnLinks = VpnLinks()

    /** The connection the user chose to serve on ([LocalNetwork.hereKey]); cleared when the phone reconnects. */
    private val servedHere = MutableStateFlow<String?>(null)

    /**
     * Paired computers by name, as the client policy reads them on every request. Kept here and
     * updated in the same step as the token store, rather than read from [currentSettings], which
     * catches up with a save a moment later: a computer added a moment ago must get its tools.
     */
    @Volatile
    private var computers: Map<String, PairedComputer> = emptyMap()

    /** A paired computer set to its own approval level rather than the phone's; see [needsApproval]. */
    fun hasOwnApprovals(label: String?): Boolean =
        label?.let { computers[it] }?.approvals.let { it != null && it != ApprovalLevel.Phone }

    private fun rememberComputers(list: List<PairedComputer>) {
        computers = list.associateBy { it.name }
    }

    init {
        watchActiveHours()
        watchClockChanges()
        watchIdle()
        watchResourceUpdates()
        // Turning VPN access off must also drop clients already connected over one (an open
        // event stream would keep getting updates): a restart closes every connection, and the
        // filter refuses those that come back over the VPN.
        scope.launch {
            currentSettings.map { it.vpnEnabled }.distinctUntilChanged().drop(1).filter { !it }
                .collect { if (_status.value is ServerStatus.Running) restart() }
        }
        // Grants and revocations while running: add or drop the affected tools in place. The SDK
        // announces the change to connected clients (notifications/tools/list_changed).
        scope.launch {
            permissions.granted.drop(1).collect { granted ->
                rememberRoot(granted)
                syncTools()
            }
        }
        // The Tailscale address, for requests to check against and for the HTTPS certificate.
        scope.launch {
            combine(network, currentSettings) { net, s -> vpnLinks = net.vpn; net.takeIf { learnVpnAddress(it, s) != null } }
                .collect { net -> if (net != null) settings.update { s -> learnVpnAddress(net, s) ?: s } }
        }
        // Keep trusted networks recognisable while Android hides their names (see learnTrust).
        scope.launch {
            combine(network, currentSettings) { net, s -> net.takeIf { learnTrust(it, s, servedHere.value) != null } }
                .collect { net -> if (net != null) settings.update { s -> learnTrust(net, s, servedHere.value) ?: s } }
        }
        // Settings baked into the server (port, HTTPS, read-only, approvals…) apply by restarting
        // it. The pause lets a burst of changes (a few switches in a row) cost one restart.
        @OptIn(kotlinx.coroutines.FlowPreview::class)
        scope.launch {
            restartNeeded.debounce(APPLY_DELAY_MS).filter { it }.collect { restartIfRunning() }
        }
        // Pause and resume as the network changes (trusted Wi-Fi only, or unencrypted on a new
        // Wi-Fi) and as the active hours start and end.
        scope.launch {
            combine(network, currentSettings, built, servedHere, clock) { net, s, used, here, _ ->
                if (here != null && net.hereKey != here) servedHere.value = null
                verdict(net, s, used, here)
            }
                .onEach { latestVerdict = it; verdictKnown = true }
                .distinctUntilChanged()
                .collect { reason -> applyTrust(reason) }
        }
    }

    /**
     * Wake at each active-hours boundary. The timer counts only while the phone is awake, so an
     * alarm covers a sleeping one; when it fires ([onAlarm]) this starts over and sets the next.
     */
    private fun watchActiveHours() = scope.launch {
        combine(currentSettings.map { it.activeHours() }.distinctUntilChanged(), hoursWake) { hours, _ -> hours }
            .collectLatest { hours ->
                clock.value = System.currentTimeMillis()
                ServerAlarm.cancel(context, ServerAlarm.Kind.ActiveHours)
                if (hours == null) return@collectLatest
                while (true) {
                    val now = LocalDateTime.now()
                    val next = hours.nextChange(now) ?: break
                    ServerAlarm.setAt(context, ServerAlarm.Kind.ActiveHours, next.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli())
                    delay(Duration.between(now, next).toMillis() + BOUNDARY_SLACK_MS)
                    clock.value = System.currentTimeMillis()
                }
            }
    }

    /**
     * A new time zone or a clock set by hand moves the active hours' boundaries: work them out
     * again rather than wait for an alarm set in the old time.
     */
    private fun watchClockChanges() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                hoursWake.value = SystemClock.elapsedRealtime()
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_TIME_CHANGED)
        }
        // Lives as long as the app: the controller does too.
        runCatching { ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED) }
    }

    /**
     * Tell clients subscribed to the notifications or SMS resource when that data changes, at most
     * once per [RESOURCE_UPDATE_DELAY_MS]. Sampled rather than debounced, so a steady stream of
     * changes still gets through.
     */
    @OptIn(kotlinx.coroutines.FlowPreview::class)
    private fun watchResourceUpdates() {
        scope.launch {
            NotificationListenerBus.changes.sample(RESOURCE_UPDATE_DELAY_MS)
                .collect { server?.notifyResourceUpdated(NotificationsResourceProvider.URI) }
        }
        scope.launch {
            smsChanged.sample(RESOURCE_UPDATE_DELAY_MS)
                .collect { server?.notifyResourceUpdated(SmsResourceProvider.URI) }
        }
    }

    /**
     * Watch the SMS store for the inbox resource, once there's a server and SMS access. Registering
     * without `READ_SMS` throws, so this runs again whenever permissions change ([syncTools]).
     */
    private fun observeSms() = synchronized(ownerLock) {
        if (server == null || smsObserver != null) return@synchronized
        smsObserver = runCatching { SmsTools.observeInbox(context) { smsChanged.tryEmit(Unit) } }.getOrNull()
    }

    /** A [ServerAlarm] went off, maybe on a phone that slept through the timer: check again. */
    fun onAlarm(kind: ServerAlarm.Kind) {
        when (kind) {
            ServerAlarm.Kind.ActiveHours -> hoursWake.value = SystemClock.elapsedRealtime()
            ServerAlarm.Kind.IdleStop -> idleWake.value = SystemClock.elapsedRealtime()
        }
    }

    /** A tool call, resource read or completion started or ended now; see [watchIdle]. */
    private fun markUsed() {
        lastUse = maxOf(lastUse, SystemClock.elapsedRealtime())
    }

    /**
     * "Stop when unused" has run out while the server serves; true also stops it. Checked on every
     * request too, since a phone that slept through the timer and the alarm's delay must not serve
     * a request that arrives after the limit.
     */
    private fun idleExpired(): Boolean {
        val minutes = currentSettings.value.idleStopMinutes
        if (minutes <= 0 || _status.value !is ServerStatus.Running) return false
        if (transferring() || SystemClock.elapsedRealtime() - lastUse < minutes * MS_PER_MINUTE) return false
        scope.launch { stopWhenIdle(minutes) }
        return true
    }

    /** A file is on its way to or from a client, which counts as use for as long as it takes. */
    private fun transferring(): Boolean = ((server?.activeTransfers ?: 0) > 0).also { if (it) markUsed() }

    private fun stopWhenIdle(minutes: Int) {
        if (_status.value !is ServerStatus.Running) return
        stop()
        _stoppedWhenIdle.value = minutes
    }

    /**
     * Stop after [AppSettings.idleStopMinutes] without a tool call, counted only while running, on
     * the clock that keeps going in sleep. An alarm wakes a sleeping phone when it runs out.
     */
    private fun watchIdle() = scope.launch {
        combine(currentSettings.map { it.idleStopMinutes }, _status.map { it is ServerStatus.Running }) { m, up -> m to up }
            .distinctUntilChanged()
            .collectLatest { (minutes, running) ->
                ServerAlarm.cancel(context, ServerAlarm.Kind.IdleStop)
                if (minutes <= 0 || !running) return@collectLatest
                // Starting, resuming or turning this on starts the count.
                markUsed()
                val limit = minutes * MS_PER_MINUTE
                idleWake.collectLatest {
                    while (true) {
                        transferring()
                        val idle = SystemClock.elapsedRealtime() - lastUse
                        if (idle >= limit) {
                            stopWhenIdle(minutes)
                            break
                        }
                        ServerAlarm.setElapsed(context, ServerAlarm.Kind.IdleStop, lastUse + limit + BOUNDARY_SLACK_MS)
                        delay(limit - idle + BOUNDARY_SLACK_MS)
                    }
                }
            }
    }

    override fun dismissStoppedWhenIdle() {
        _stoppedWhenIdle.value = null
    }

    override fun start() {
        _stoppedWhenIdle.value = null
        val current = _status.value
        if (current is ServerStatus.Running || current is ServerStatus.Starting || current is ServerStatus.Paused) return
        starts++
        stopRequested = false
        stopWhenForeground = false
        _status.value = ServerStatus.Starting
        try {
            DroidMcpServerService.start(context, McpServerService::class.java)
        } catch (e: Exception) {
            // ForegroundServiceStartNotAllowedException when started from the background.
            Log.e(TAG, "Couldn't start the server service", e)
            _status.value = ServerStatus.Failed(Strings.get(R.string.server_error_background_start))
        }
    }

    override fun stop() {
        stopRequested = true
        restartPending = false
        restartAfterStart = false
        stopService()
    }

    private fun stopService() {
        if (_status.value == ServerStatus.Starting && foregroundOwner == null) {
            // Asked to stop before the service reached the foreground; stop when it does.
            stopWhenForeground = true
            return
        }
        stoppedOwner = activeOwner
        startsAtStop = starts
        DroidMcpServerService.stop(context, McpServerService::class.java)
        if (_status.value !is ServerStatus.Running) _status.value = ServerStatus.Stopped
    }

    override fun restart() {
        val current = _status.value
        if (current !is ServerStatus.Running && current !is ServerStatus.Paused) {
            start()
            return
        }
        restartPending = true
        stopService()
    }

    override fun restartIfRunning() {
        if (stopRequested) return
        when (_status.value) {
            is ServerStatus.Running, is ServerStatus.Paused -> restart()
            // A build in progress may already hold the old settings (e.g. the old token).
            ServerStatus.Starting -> restartAfterStart = true
            else -> Unit
        }
    }

    override fun setToolsEnabled(names: Set<String>, enabled: Boolean) {
        scope.launch {
            settings.update { s ->
                s.copy(disabledTools = if (enabled) s.disabledTools - names else s.disabledTools + names)
            }
            buildLock.withLock {
                val running = server ?: return@withLock
                running.setDisabledTools(settings.snapshot().disabledTools intersect running.registeredNames())
                refreshToolCount(running)
            }
        }
    }

    override suspend fun addComputer(name: String): PairedComputer {
        val computer = PairedComputer(name.trim(), SettingsRepository.newToken(), System.currentTimeMillis())
        // Under the build lock: a build in progress either sees this computer in its snapshot or
        // has finished, so the live server gets it here. Never neither.
        buildLock.withLock {
            settings.update { s -> s.copy(pairedComputers = s.pairedComputers.filterNot { it.name == computer.name } + computer) }
            rememberComputers(settings.snapshot().pairedComputers)
            server?.restoreClient(computer.toClient())
        }
        return computer
    }

    override suspend fun setComputerAccess(name: String, access: AccessLevel, tools: Set<String>) {
        buildLock.withLock {
            settings.update { s ->
                s.copy(
                    pairedComputers = s.pairedComputers.map {
                        if (it.name == name) it.copy(access = access, allowedTools = tools) else it
                    },
                )
            }
            rememberComputers(settings.snapshot().pairedComputers)
            server?.clientAccessChanged()
        }
    }

    override suspend fun setComputerApprovals(name: String, approvals: ApprovalLevel) {
        buildLock.withLock {
            settings.update { s ->
                s.copy(pairedComputers = s.pairedComputers.map { if (it.name == name) it.copy(approvals = approvals) else it })
            }
            // Read on every call, so the next one already follows it.
            rememberComputers(settings.snapshot().pairedComputers)
        }
    }

    override suspend fun replaceToken(name: String): PairedComputer? = buildLock.withLock {
        val old = settings.snapshot().pairedComputers.firstOrNull { it.name == name } ?: return@withLock null
        val fresh = old.copy(token = SettingsRepository.newToken())
        settings.update { s -> s.copy(pairedComputers = s.pairedComputers.map { if (it.name == name) fresh else it }) }
        rememberComputers(settings.snapshot().pairedComputers)
        // Same label: replaces the old token in the live server.
        server?.restoreClient(fresh.toClient())
        fresh
    }

    override suspend fun revokeComputer(name: String) {
        buildLock.withLock {
            settings.update { s -> s.copy(pairedComputers = s.pairedComputers.filterNot { it.name == name }) }
            rememberComputers(settings.snapshot().pairedComputers)
            server?.revokeClient(name)
        }
    }

    // ---- Called by McpServerService -------------------------------------------------------

    fun onServiceCreated(owner: Any) {
        synchronized(ownerLock) { activeOwner = owner }
    }

    /** The service is in the foreground now, so stopping it is safe. */
    fun onServiceForeground(owner: Any) {
        if (owner !== activeOwner) return
        foregroundOwner = owner
        if (stopWhenForeground) {
            stopWhenForeground = false
            stopService()
        }
    }

    /** Build the server from the saved settings. Runs on [owner]'s background thread. */
    fun createServer(owner: Any): DroidMcp = runBlocking(Dispatchers.IO) {
        buildLock.withLock {
            // A stopped service's build must not run: it would bind the port its successor needs.
            if (owner !== activeOwner) throw CancellationException("superseded")
            _status.value = ServerStatus.Starting
            val token = settings.ensureToken()
            val snapshot = settings.snapshot()
            attemptedPort = snapshot.activePort

            // After a process restart nothing has opened a root shell yet, so root reads as "not
            // granted". Re-open it when the user granted root before; Magisk remembers the answer.
            if (snapshot.rootGranted) runCatching { Shell.getShell() }
            permissions.refresh()

            val tools = catalog.availableTools(snapshot, permissions.granted.value)
            rememberComputers(snapshot.pairedComputers)
            val builder = DroidMcp.builder()
                .addTools(tools)
                .enableHttpServer(
                    port = snapshot.port,
                    token = token,
                    readOnly = snapshot.readOnly,
                    context = context,
                    // USB only: adb forward reaches loopback; Wi-Fi can't reach it at all.
                    host = if (snapshot.usbOnly) HttpTransport.LOOPBACK else HttpTransport.ALL_INTERFACES,
                )
                .withAuditSink(auditSink().let { sink -> AuditSink { markUsed(); sink.record(it) } })
                .addBuiltInPrompts()
                .pairInBrowser(browserPairing)
                // Read on every request, so access changes apply without a restart.
                .restrictClientTools { label, tool -> clientAllows(computers, label, tool.name, tool.annotations.readOnlyHint) }
                // Read on every request, so turning VPN access on or off applies at once.
                .acceptConnectionsOn { local ->
                    if (idleExpired()) return@acceptConnectionsOn false
                    val vpnEnabled = currentSettings.value.vpnEnabled
                    // The interface lookup only matters while VPN access is off.
                    vpnEnabled || servesLocalAddress(local, localInterfaceName(local), vpnEnabled = false, vpn = vpnLinks)
                }
            // Providers check their own permissions and stay empty without them.
            listOf(
                MediaTools.resources(context),
                FilesTools.resources(),
                ContactsTools.resources(context),
                CalendarTools.resources(context),
                NotificationsReplyTools.resources(context),
                SmsTools.resources(context),
            ).forEach(builder::addResourceProvider)
            // Always installed: a computer can ask for approvals with "Ask before risky actions" off.
            val askFirst = snapshot.confirmRiskyCalls
            builder.confirmClientToolCalls(
                // Asked as every call, read or completion starts: so idle time never counts a call in progress.
                requiresConfirmation = { tool, label ->
                    markUsed()
                    // Whatever the level: the confirmer refuses these while another approval
                    // waits, so no model can tap "Allow" on someone else's request.
                    drivesUiWhilePending(tool) || tool.name in ConfirmationCenter.ALWAYS_ASK ||
                        needsApproval(computers, label, askFirst, isRisky(tool))
                },
                confirmer = confirmer,
            )
            var certificate: String? = null
            if (snapshot.tlsEnabled) {
                // The names let clients that check them (Claude Code via NODE_EXTRA_CA_CERTS)
                // accept the certificate. A certificate missing one is made again, new fingerprint.
                val keystore = tlsKeystoreFile(context)
                val before = keystore.takeIf { it.exists() }?.lastModified()
                val tls = SelfSignedCert.loadOrCreate(
                    keystore,
                    httpsPort = AppSettings.TLS_PORT,
                    dnsNames = snapshot.certificateHosts(localNameSupported),
                    ipAddresses = snapshot.certificateAddresses(),
                )
                certificate = tls.certificatePem
                builder.enableTls(tls)
                // An existing certificate was replaced: clients holding the old one stop connecting.
                if (before != null && keystore.lastModified() != before) {
                    scope.launch { settings.update { it.copy(certificateChanged = true) } }
                }
            }

            val fresh = builder.build()
            fresh.setDisabledTools(snapshot.disabledTools intersect tools.map { it.name }.toSet())
            snapshot.pairedComputers.forEach { runCatching { fresh.restoreClient(it.toClient()) } }
            // Checked again after the slow part (TLS key, root shell): a stop may have come in. The
            // check and the writes are one step, so onServiceStopped can't clear in between.
            synchronized(ownerLock) {
                if (owner !== activeOwner) throw CancellationException("superseded")
                server = fresh
                // Subscribers to the inbox resource hear about new messages.
                smsObserver?.close()
                smsObserver = null
                observeSms()
                built.value = snapshot.copy(token = token)
                _tlsFingerprint.value = fresh.tlsFingerprint
                _tlsCertificate.value = certificate
                builtShellBackend = shellBackend()
            }
            fresh
        }
    }

    fun onServiceStarted(owner: Any, started: DroidMcp) {
        if (owner !== activeOwner || started !== server) return
        bindRetried = false
        val s = built.value ?: return
        markUsed()
        _status.value = runningStatus(started, s)
        if (restartAfterStart) {
            restartAfterStart = false
            restart()
            return
        }
        // Started (by hand, at boot or by Android) on a network that isn't trusted: pause at once.
        // Use the verdict the network flow last produced, not a fresh read: a pause it didn't see
        // could never be undone by it, as a repeat of that verdict is filtered out.
        val verdict = if (verdictKnown) latestVerdict else verdict(currentNetwork(), currentSettings.value, s, servedHere.value)
        verdict?.let { scope.launch { pause(it) } }
    }

    fun onServiceFailed(owner: Any, error: Exception) {
        if (owner !== activeOwner) return
        clearServer()
        restartPending = false
        restartAfterStart = false
        // The previous instance may still be releasing the port; one quiet retry covers that.
        val portBusy = error is BindException || error.cause is BindException
        if (portBusy && !bindRetried && System.currentTimeMillis() - lastStopAt < PORT_RELEASE_WINDOW_MS) {
            bindRetried = true
            _status.value = ServerStatus.Stopped
            scope.launch {
                delay(PORT_RETRY_DELAY_MS)
                start()
            }
            return
        }
        bindRetried = false
        _status.value = ServerStatus.Failed(describe(error))
    }

    fun onServiceStopped(owner: Any) {
        synchronized(ownerLock) {
            if (owner !== activeOwner) return
            activeOwner = null
            if (foregroundOwner === owner) foregroundOwner = null
            clearServer()
        }
        lastStopAt = System.currentTimeMillis()
        val stoppedOnPurpose = owner === stoppedOwner
        when {
            _status.value is ServerStatus.Failed -> Unit
            // Stopped, then started again before this instance finished: the new one is on its way.
            stoppedOnPurpose && starts != startsAtStop && _status.value == ServerStatus.Starting -> Unit
            // The service ended before it ever ran and nobody asked it to: Android refused it.
            _status.value == ServerStatus.Starting && !stoppedOnPurpose && !restartPending ->
                _status.value = ServerStatus.Failed(Strings.get(R.string.server_error_background_start))
            else -> _status.value = ServerStatus.Stopped
        }
        if (restartPending) {
            restartPending = false
            start()
        }
    }

    // ---- Internals -------------------------------------------------------------------------

    /**
     * Sends, changes, deletes or goes online. UI tools that never ask (guide_user) count while an
     * approval waits, so the confirmer can refuse them then.
     */
    private fun isRisky(tool: McpTool): Boolean = ToolRegistry.CONFIRM_BY_DEFAULT(tool) || drivesUiWhilePending(tool)

    private fun drivesUiWhilePending(tool: McpTool): Boolean =
        tool.name in ConfirmationCenter.UI_DRIVERS && pendingApproval()

    private fun clearServer() {
        server = null
        synchronized(ownerLock) {
            smsObserver?.close()
            smsObserver = null
        }
        built.value = null
        _tlsFingerprint.value = null
        _tlsCertificate.value = null
    }

    /**
     * Null when the server may serve now, else why not: the active hours first, then the network.
     * HTTPS and USB only as built, if running.
     */
    private fun verdict(net: LocalNetwork, s: AppSettings, used: AppSettings?, here: String?): TrustVerdict? =
        s.activeHours()?.let { hoursVerdict(it, LocalDateTime.now()) } ?: trustVerdict(
            net,
            saved = s,
            bound = used ?: s,
            servedHere = here,
            hiddenInBackground = { hiddenSsidCause() == HiddenSsid.IN_BACKGROUND },
            hiddenName = ::hiddenSsidReason,
        )

    override fun serveOnThisNetwork() {
        val net = currentNetwork()
        // For this connection at once. It also covers a network with nothing to remember it by (no
        // name, no router) and lets a hidden name be saved when it shows (learnTrust).
        servedHere.value = net.hereKey
        if (trustNetwork(net, currentSettings.value) == null) return
        scope.launch { settings.update { s -> trustNetwork(net, s) ?: s } }
    }

    /** Why the Wi-Fi name can't be read. */
    private enum class HiddenSsid { NO_PERMISSION, LOCATION_OFF, IN_BACKGROUND }

    private fun hiddenSsidCause(): HiddenSsid = when {
        Capabilities.WIFI !in permissions.granted.value -> HiddenSsid.NO_PERMISSION
        context.getSystemService(LocationManager::class.java)?.isLocationEnabled == false -> HiddenSsid.LOCATION_OFF
        // Android shows the name only to an app in use; after a restart or a network change in the
        // background that isn't us yet. Opening the app reads it again.
        else -> HiddenSsid.IN_BACKGROUND
    }

    /** Why the Wi-Fi name can't be read, in words the user can act on. */
    private fun hiddenSsidReason(): String = pausedReason(
        when (hiddenSsidCause()) {
            HiddenSsid.NO_PERMISSION -> R.string.server_pause_no_wifi_permission
            HiddenSsid.LOCATION_OFF -> R.string.server_pause_location_off
            HiddenSsid.IN_BACKGROUND -> R.string.server_pause_hidden_in_background
        },
    )

    private fun paused(verdict: TrustVerdict): ServerStatus.Paused {
        if (verdict.needsAppOpen && !Capabilities.BACKGROUND_LOCATION.isGranted(context)) {
            _pausedWhileClosed.value = true
        }
        return ServerStatus.Paused(verdict.reason, verdict.canServeHere, needsAppOpen = verdict.needsAppOpen, outsideHours = verdict.outsideHours)
    }

    override fun dismissPausedWhileClosed() {
        _pausedWhileClosed.value = false
    }

    private suspend fun applyTrust(verdict: TrustVerdict?) {
        val current = _status.value
        when {
            verdict != null && current is ServerStatus.Running -> pause(verdict)
            verdict != null && current is ServerStatus.Paused -> _status.value = paused(verdict)
            verdict == null && current is ServerStatus.Paused -> resume()
        }
    }

    private suspend fun pause(verdict: TrustVerdict) = withContext(Dispatchers.IO) {
        buildLock.withLock {
            val running = server ?: return@withLock
            runCatching { running.stopServer() }
            _status.value = paused(verdict)
        }
    }

    private suspend fun resume() = withContext(Dispatchers.IO) {
        buildLock.withLock {
            val paused = server ?: return@withLock
            val s = built.value ?: return@withLock
            try {
                paused.startServer()
                // The idle time starts now, not before the pause: set before Running, so no
                // request in between finds it run out.
                markUsed()
                _status.value = runningStatus(paused, s)
            } catch (e: Exception) {
                // End the service too: it still holds the dead server and would swallow the next
                // start (its onStartCommand returns early while it has one), stuck at Starting.
                withContext(Dispatchers.Main) { stopService() }
                _status.value = ServerStatus.Failed(describe(e))
            }
        }
    }

    private fun runningStatus(running: DroidMcp, s: AppSettings) = ServerStatus.Running(
        port = s.activePort,
        tls = s.tlsEnabled,
        token = s.token.orEmpty(),
        toolCount = visibleToolCount(running, s),
        startedAt = System.currentTimeMillis(),
        usbOnly = s.usbOnly,
    )

    /** What clients see in tools/list: read-only mode hides every tool that changes something. */
    private fun visibleToolCount(running: DroidMcp, s: AppSettings): Int =
        running.listTools().count { !s.readOnly || it.annotations.readOnlyHint }

    /**
     * Register newly allowed tools and drop ones whose permission went away. Uses the settings
     * the server was built with, so changes that wait for a restart stay waiting.
     */
    private suspend fun syncTools() = withContext(Dispatchers.Default) {
        buildLock.withLock {
            val running = server ?: return@withLock
            // SMS access may have just been granted: start watching for the inbox resource.
            observeSms()
            val usedSettings = built.value ?: return@withLock
            val disabled = settings.snapshot().disabledTools
            val wanted = catalog.availableTools(usedSettings, permissions.granted.value)
            val wantedNames = wanted.map { it.name }.toSet()
            val current = running.registeredNames()
            val backend = shellBackend()
            // Same tools as before: nothing to tell clients (each change sends list_changed).
            if (wantedNames == current && backend == builtShellBackend) return@withLock
            builtShellBackend = backend
            // Gate first, so a tool the user switched off is never listed, even for a moment.
            running.setDisabledTools(disabled intersect wantedNames)
            (current - wantedNames).forEach(running::unregisterTool)
            // Register every wanted tool, not only new names: instances can change behind the same
            // name (the shell tools switch between Shizuku and root).
            running.registerTools(wanted)
            refreshToolCount(running)
        }
    }

    private fun refreshToolCount(running: DroidMcp) {
        val status = _status.value
        val s = built.value ?: return
        if (status is ServerStatus.Running) _status.value = status.copy(toolCount = visibleToolCount(running, s))
    }

    /** Must match the shell group in [ToolCatalog], which builds the root tools when root is granted. */
    private fun shellBackend(): String? = permissions.granted.value.let {
        when {
            Capabilities.ROOT in it -> Capabilities.ROOT
            Capabilities.SHIZUKU in it -> Capabilities.SHIZUKU
            else -> null
        }
    }

    /** Remember a root grant so a restarted process can re-open the root shell on its own. */
    private suspend fun rememberRoot(granted: Set<String>) {
        if (Capabilities.ROOT in granted && !currentSettings.value.rootGranted) {
            settings.update { it.copy(rootGranted = true) }
        }
    }

    private fun describe(error: Exception): String = when {
        error is BindException || error.cause is BindException ->
            if (attemptedPort == AppSettings.TLS_PORT) {
                Strings.get(R.string.server_error_https_port_busy, AppSettings.TLS_PORT)
            } else {
                Strings.get(R.string.server_error_port_busy, attemptedPort)
            }
        else -> error.message ?: Strings.get(R.string.server_error_could_not_start)
    }

    private companion object {
        const val TAG = "ServerController"
        const val PORT_RELEASE_WINDOW_MS = 5_000L
        const val PORT_RETRY_DELAY_MS = 800L
        /** How long settings must stay unchanged before the server restarts to apply them. */
        const val APPLY_DELAY_MS = 1_500L

        /** Changes closer together than this reach subscribers as one `resources/updated`. */
        const val RESOURCE_UPDATE_DELAY_MS = 500L

        const val MS_PER_MINUTE = 60_000L

        /** Past a boundary by this much when waking for it, so the check lands on the far side. */
        const val BOUNDARY_SLACK_MS = 1_000L
    }
}

/** The words of the page a computer's browser shows, from the app's own translations. */
private fun pairingPageText() = BrowserPairing.PageText(
    language = Strings.get(R.string.pairing_page_language),
    title = Strings.get(R.string.pairing_page_title),
    compare = Strings.get(R.string.pairing_page_compare),
    connected = Strings.get(R.string.pairing_page_connected),
    once = Strings.get(R.string.pairing_page_once),
    ended = Strings.get(R.string.pairing_page_ended),
    copy = Strings.get(R.string.pairing_page_copy),
    copied = Strings.get(R.string.pairing_page_copied),
    needsScript = Strings.get(R.string.pairing_page_needs_script),
)

/** Where the HTTPS key and certificate live; a backup with secrets carries this file. */
fun tlsKeystoreFile(context: Context): File = File(context.filesDir, "droid-mcp-tls.p12")

private fun PairedComputer.toClient() = TokenStore.PairedClient(label = name, token = token, createdAt = createdAt)

/**
 * Every tool name in the registry. Gating only ever disables registered names (callers intersect),
 * so enabled + disabled is the whole registry.
 */
private fun DroidMcp.registeredNames(): Set<String> = listTools().map { it.name }.toSet() + disabledTools()
