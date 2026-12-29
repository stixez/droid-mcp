package io.droidmcp.app.data.tools

import android.app.Activity
import android.content.Context
import androidx.annotation.StringRes
import io.droidmcp.accessibility.AccessibilityTools
import io.droidmcp.alarms.AlarmsTools
import io.droidmcp.app.R
import io.droidmcp.app.data.permissions.Capabilities
import io.droidmcp.app.data.settings.AppSettings
import io.droidmcp.app.ui.text.Strings
import io.droidmcp.apps.AppsTools
import io.droidmcp.ask.AskTools
import io.droidmcp.audio.AudioTools
import io.droidmcp.biometric.BiometricTools
import io.droidmcp.bluetooth.BluetoothTools
import io.droidmcp.calendar.CalendarTools
import io.droidmcp.calllog.CallLogTools
import io.droidmcp.camera.CameraTools
import io.droidmcp.clipboard.ClipboardTools
import io.droidmcp.contacts.ContactsTools
import io.droidmcp.core.McpTool
import io.droidmcp.device.DeviceTools
import io.droidmcp.dnd.DndTools
import io.droidmcp.downloads.DownloadsTools
import io.droidmcp.files.FilesTools
import io.droidmcp.flashlight.FlashlightTools
import io.droidmcp.health.HealthTools
import io.droidmcp.healthconnect.HealthConnectTools
import io.droidmcp.ime.ImeTools
import io.droidmcp.intent.IntentTools
import io.droidmcp.keyguard.KeyguardTools
import io.droidmcp.location.LocationTools
import io.droidmcp.media.MediaTools
import io.droidmcp.mlkit.MlKitTools
import io.droidmcp.network.NetworkTools
import io.droidmcp.nfc.NfcTools
import io.droidmcp.notifications.NotificationsTools
import io.droidmcp.notificationsreply.NotificationsReplyTools
import io.droidmcp.notificationwatch.NotificationWatchTools
import io.droidmcp.overlay.OverlayTools
import io.droidmcp.playback.PlaybackTools
import io.droidmcp.print.PrintTools
import io.droidmcp.qr.QrTools
import io.droidmcp.ringtone.RingtoneTools
import io.droidmcp.root.RootTools
import io.droidmcp.screen.ScreenTools
import io.droidmcp.screenshot.ScreenshotTools
import io.droidmcp.sensors.SensorTools
import io.droidmcp.settings.SettingsTools
import io.droidmcp.share.ShareTools
import io.droidmcp.shell.ShellPolicy
import io.droidmcp.shizuku.ShizukuTools
import io.droidmcp.sms.SmsTools
import io.droidmcp.telephony.TelephonyTools
import io.droidmcp.tts.TtsTools
import io.droidmcp.usb.UsbTools
import io.droidmcp.vibration.VibrationTools
import io.droidmcp.wallpaper.WallpaperTools
import io.droidmcp.web.WebTools
import io.droidmcp.wifi.WifiTools

/** Sections of the Tools screen. */
enum class ToolSection(@StringRes private val titleRes: Int) {
    PersonalData(R.string.tools_section_personal_data),
    Phone(R.string.tools_section_phone),
    Control(R.string.tools_section_control),
    Notifications(R.string.tools_section_notifications),
    Vision(R.string.tools_section_vision),
    Advanced(R.string.tools_section_advanced),
    ;

    val title: String get() = Strings.get(titleRes)
}

/** Inputs a group needs to build its tools. */
class BuildInputs(
    val context: Context,
    val settings: AppSettings,
    val currentActivity: () -> Activity?,
)

/**
 * One droid-mcp module as the user sees it: a named group of tools, gated by at most one
 * [capability][Capabilities] (plus the module's own install-time check).
 */
class ToolGroup(
    val id: String,
    @StringRes private val titleRes: Int,
    val section: ToolSection,
    /** Capability the user must grant before these tools are offered; null = always offered. */
    val capabilityId: String? = null,
    /** Alternative capabilities: any one of them is enough (Shizuku or root). */
    val anyOfCapabilities: List<String> = emptyList(),
    /** The module's own install-time permission check (normal permissions). */
    val moduleCheck: (Context) -> Boolean = { true },
    val build: (BuildInputs) -> List<McpTool>,
) {
    fun isAvailable(context: Context, granted: Set<String>): Boolean {
        if (capabilityId != null && Capabilities.exists(capabilityId) && capabilityId !in granted) return false
        if (anyOfCapabilities.isNotEmpty() && anyOfCapabilities.none { it in granted }) return false
        return moduleCheck(context)
    }

    /** Read when shown, so a language change applies without restarting the process. */
    val title: String get() = Strings.get(titleRes)

    /** The capability to send the user to when this group isn't available. */
    val requiredCapability: String? get() = capabilityId?.takeIf(Capabilities::exists) ?: anyOfCapabilities.firstOrNull()
}

/** A group resolved against the current permissions and settings. */
data class ResolvedGroup(
    val group: ToolGroup,
    val available: Boolean,
    val tools: List<McpTool>,
)

/** Every tool module the app ships, grouped for people. */
class ToolCatalog(private val context: Context, private val currentActivity: () -> Activity?) {

    val groups: List<ToolGroup> = listOfNotNull(
        // Your data
        ToolGroup("calendar", R.string.group_calendar, ToolSection.PersonalData, Capabilities.CALENDAR) { CalendarTools.all(it.context) },
        ToolGroup("contacts", R.string.group_contacts, ToolSection.PersonalData, Capabilities.CONTACTS) { ContactsTools.all(it.context) },
        ToolGroup("sms", R.string.group_sms, ToolSection.PersonalData, Capabilities.SMS) { SmsTools.all(it.context) },
        ToolGroup("calllog", R.string.group_calllog, ToolSection.PersonalData, Capabilities.CALL_LOG) { CallLogTools.all(it.context) },
        ToolGroup("media", R.string.group_media, ToolSection.PersonalData, Capabilities.PHOTOS, moduleCheck = MediaTools::hasPermissions) {
            MediaTools.all(it.context)
        },
        ToolGroup("files", R.string.group_files, ToolSection.PersonalData, Capabilities.FILES, moduleCheck = FilesTools::hasPermissions) {
            FilesTools.all(it.context, includeWriteTools = it.settings.allowFileWrites)
        },
        ToolGroup("downloads", R.string.group_downloads, ToolSection.PersonalData, Capabilities.FILES, moduleCheck = DownloadsTools::hasPermissions) {
            DownloadsTools.all(it.context)
        },
        // The user hands over each item, so there's no permission to ask for.
        ToolGroup("share", R.string.group_share, ToolSection.PersonalData) { ShareTools.all(it.context) },
        ToolGroup("location", R.string.group_location, ToolSection.PersonalData, Capabilities.LOCATION) { LocationTools.all(it.context) },
        ToolGroup("health", R.string.group_health, ToolSection.PersonalData, Capabilities.ACTIVITY) { HealthTools.all(it.context) },
        // Health Connect is part of the system from Android 14 on; before that there's nothing to offer.
        if (HealthConnectTools.isSupported()) {
            ToolGroup("health-connect", R.string.group_health_connect, ToolSection.PersonalData, Capabilities.HEALTH) { HealthConnectTools.all(it.context) }
        } else {
            null
        },

        // Phone and system
        ToolGroup("device", R.string.group_device, ToolSection.Phone, moduleCheck = DeviceTools::hasPermissions) { DeviceTools.all(it.context) },
        ToolGroup("screen", R.string.group_screen, ToolSection.Phone) { ScreenTools.all(it.context) },
        ToolGroup("settings", R.string.group_settings, ToolSection.Phone) { SettingsTools.all(it.context) },
        ToolGroup("network", R.string.group_network, ToolSection.Phone) { NetworkTools.all(it.context) },
        ToolGroup("wifi", R.string.group_wifi, ToolSection.Phone, Capabilities.WIFI) { WifiTools.all(it.context) },
        ToolGroup("bluetooth", R.string.group_bluetooth, ToolSection.Phone, Capabilities.BLUETOOTH) { BluetoothTools.all(it.context) },
        ToolGroup("telephony", R.string.group_telephony, ToolSection.Phone, Capabilities.PHONE) { TelephonyTools.readTools(it.context) },
        ToolGroup("calls", R.string.group_calls, ToolSection.Phone, Capabilities.CALLS) { TelephonyTools.callTools(it.context) },
        ToolGroup("audio", R.string.group_audio, ToolSection.Phone) { AudioTools.all(it.context) },
        ToolGroup("sensors", R.string.group_sensors, ToolSection.Phone) { SensorTools.all(it.context) },
        ToolGroup("biometric", R.string.group_biometric, ToolSection.Phone) { BiometricTools.all(it.context) },
        ToolGroup("keyguard", R.string.group_keyguard, ToolSection.Phone) { KeyguardTools.all(it.context) },
        ToolGroup("flashlight", R.string.group_flashlight, ToolSection.Phone) { FlashlightTools.all(it.context) },
        ToolGroup("vibration", R.string.group_vibration, ToolSection.Phone, moduleCheck = VibrationTools::hasPermissions) { VibrationTools.all(it.context) },
        ToolGroup("dnd", R.string.group_dnd, ToolSection.Phone, Capabilities.DND) { DndTools.all(it.context) },
        ToolGroup("wallpaper", R.string.group_wallpaper, ToolSection.Phone, moduleCheck = WallpaperTools::hasPermissions) { WallpaperTools.all(it.context) },
        ToolGroup("ringtone", R.string.group_ringtone, ToolSection.Phone) { RingtoneTools.all(it.context) },
        ToolGroup("usb", R.string.group_usb, ToolSection.Phone) { UsbTools.all(it.context) },
        ToolGroup("nfc", R.string.group_nfc, ToolSection.Phone, moduleCheck = NfcTools::hasPermissions) { NfcTools.all(it.context) },

        // Apps and screen
        ToolGroup("apps", R.string.group_apps, ToolSection.Control) { AppsTools.all(it.context) },
        ToolGroup("intent", R.string.group_intent, ToolSection.Control) { IntentTools.all(it.context) },
        ToolGroup("alarms", R.string.group_alarms, ToolSection.Control, moduleCheck = AlarmsTools::hasPermissions) { AlarmsTools.all(it.context) },
        ToolGroup("clipboard", R.string.group_clipboard, ToolSection.Control) { ClipboardTools.all(it.context) },
        ToolGroup("accessibility", R.string.group_accessibility, ToolSection.Control, Capabilities.SCREEN_CONTROL) { AccessibilityTools.all(it.context) },
        ToolGroup("ime", R.string.group_ime, ToolSection.Control, Capabilities.KEYBOARD) { ImeTools.all(it.context) },
        ToolGroup("screenshot", R.string.group_screenshot, ToolSection.Control, Capabilities.SCREEN_CAPTURE) { ScreenshotTools.all(it.context) },
        ToolGroup("print", R.string.group_print, ToolSection.Control) { PrintTools.all(it.context) { currentActivity() } },
        // Draws on top of other apps, so it needs the same permission as opening apps.
        ToolGroup("guide", R.string.group_guide, ToolSection.Control, Capabilities.OPEN_APPS) { OverlayTools.all(it.context) },

        // Notifications and media
        // Without notification permission questions still show while the app is open.
        ToolGroup("ask", R.string.group_ask, ToolSection.Notifications) { AskTools.all(it.context) },
        ToolGroup("notifications", R.string.group_notifications, ToolSection.Notifications) { NotificationsTools.all(it.context) },
        ToolGroup("notifications-reply", R.string.group_notifications_reply, ToolSection.Notifications, Capabilities.NOTIFICATION_ACCESS) {
            NotificationsReplyTools.all(it.context, includeHistory = it.settings.keepNotificationHistory)
        },
        ToolGroup("notification-watch", R.string.group_notification_watch, ToolSection.Notifications, Capabilities.NOTIFICATION_ACCESS) {
            NotificationWatchTools.all(it.context)
        },
        ToolGroup("playback", R.string.group_playback, ToolSection.Notifications, Capabilities.NOTIFICATION_ACCESS) { PlaybackTools.all(it.context) },

        // Camera, vision and web
        ToolGroup("camera", R.string.group_camera, ToolSection.Vision, Capabilities.CAMERA) { CameraTools.all(it.context) },
        ToolGroup("qr", R.string.group_qr, ToolSection.Vision) { QrTools.all(it.context) },
        ToolGroup("mlkit", R.string.group_mlkit, ToolSection.Vision) { MlKitTools.all(it.context) },
        ToolGroup("web", R.string.group_web, ToolSection.Vision) { WebTools.all(it.context) },
        ToolGroup("tts", R.string.group_tts, ToolSection.Vision) { TtsTools.all(it.context) },

        // Advanced: Shizuku and root expose the same tool names, so exactly one set is built.
        ToolGroup(
            "shell", R.string.group_shell, ToolSection.Advanced,
            anyOfCapabilities = listOf(Capabilities.SHIZUKU, Capabilities.ROOT),
        ) { inputs ->
            val policy = if (inputs.settings.strictShellPolicy) ShellPolicy.RECOMMENDED else ShellPolicy.PERMISSIVE
            if (RootTools.isRootAvailable()) RootTools.all(inputs.context, policy) else ShizukuTools.all(inputs.context, policy)
        },
    )

    /** Every group with its tools and whether it's offered right now. */
    fun resolve(settings: AppSettings, granted: Set<String>): List<ResolvedGroup> {
        val inputs = BuildInputs(context, settings, currentActivity)
        return groups.map { group ->
            ResolvedGroup(
                group = group,
                available = group.isAvailable(context, granted),
                tools = group.build(inputs),
            )
        }
    }

    /** How many tools each capability unlocks, for the Setup screen. */
    fun toolCountsByCapability(settings: AppSettings): Map<String, Int> {
        val inputs = BuildInputs(context, settings, currentActivity)
        val counts = mutableMapOf<String, Int>()
        groups.forEach { group ->
            val ids = listOfNotNull(group.capabilityId?.takeIf(Capabilities::exists)) + group.anyOfCapabilities
            if (ids.isEmpty()) return@forEach
            val size = group.build(inputs).size
            ids.forEach { id -> counts[id] = (counts[id] ?: 0) + size }
        }
        return counts
    }

    /** The tools to register on the server: every available group's tools. */
    fun availableTools(settings: AppSettings, granted: Set<String>): List<McpTool> {
        val inputs = BuildInputs(context, settings, currentActivity)
        return groups.filter { it.isAvailable(context, granted) }.flatMap { it.build(inputs) }
    }
}
