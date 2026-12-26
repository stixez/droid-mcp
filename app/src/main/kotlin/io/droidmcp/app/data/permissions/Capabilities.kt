package io.droidmcp.app.data.permissions

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import androidx.annotation.RequiresApi
import androidx.annotation.StringRes
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import io.droidmcp.accessibility.AccessibilityTools
import io.droidmcp.app.R
import io.droidmcp.bluetooth.BluetoothTools
import io.droidmcp.calendar.CalendarTools
import io.droidmcp.calllog.CallLogTools
import io.droidmcp.camera.CameraTools
import io.droidmcp.contacts.ContactsTools
import io.droidmcp.core.support.UsageAccess
import io.droidmcp.downloads.DownloadsTools
import io.droidmcp.files.FilesTools
import io.droidmcp.health.HealthTools
import io.droidmcp.healthconnect.HealthConnectTools
import io.droidmcp.location.LocationTools
import io.droidmcp.wifi.WifiTools
import io.droidmcp.media.MediaTools
import io.droidmcp.overlay.OverlayController
import io.droidmcp.playback.PlaybackTools
import io.droidmcp.root.RootTools
import io.droidmcp.screenshot.MediaProjectionHolder
import io.droidmcp.shizuku.ShizukuTools
import io.droidmcp.sms.SmsTools
import io.droidmcp.telephony.TelephonyTools

/** Every capability the app can ask for, in Setup order. */
object Capabilities {

    const val NOTIFICATIONS = "notifications"
    const val SCREEN_CONTROL = "screen_control"
    const val BACKGROUND = "background"
    const val CALENDAR = "calendar"
    const val CONTACTS = "contacts"
    const val SMS = "sms"
    const val CALL_LOG = "call_log"
    const val PHOTOS = "photos"
    const val FILES = "files"
    const val ALL_FILES = "all_files"
    const val LOCATION = "location"
    const val WIFI = "wifi"
    const val CAMERA = "camera"
    const val PHONE = "phone"
    const val CALLS = "calls"
    const val ACTIVITY = "activity"
    const val HEALTH = "health"
    const val BLUETOOTH = "bluetooth"
    const val NOTIFICATION_ACCESS = "notification_access"
    const val OPEN_APPS = "open_apps"
    const val USAGE_ACCESS = "usage_access"
    const val DND = "dnd"
    const val MODIFY_SETTINGS = "modify_settings"
    const val SCREEN_CAPTURE = "screen_capture"
    const val KEYBOARD = "keyboard"
    const val SHIZUKU = "shizuku"
    const val ROOT = "root"

    /**
     * "Allow all the time" location, so trusted Wi-Fi can read the network name from the
     * background. Not in [all]: Setup never asks for it, only the paused-server card offers it.
     */
    val BACKGROUND_LOCATION = Capability(
        id = "background_location",
        titleRes = R.string.cap_background_location_title,
        descriptionRes = R.string.cap_background_location_description,
        section = CapabilitySection.Advanced,
        grant = GrantMethod.Runtime(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) listOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION) else emptyList(),
        ),
        isGranted = { context ->
            Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED
        },
    )

    val all: List<Capability> = listOfNotNull(
        Capability(
            id = NOTIFICATIONS,
            titleRes = R.string.cap_notifications_title,
            descriptionRes = R.string.cap_notifications_description,
            section = CapabilitySection.Essentials,
            grant = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                GrantMethod.Runtime(listOf(Manifest.permission.POST_NOTIFICATIONS))
            } else {
                GrantMethod.SystemSettings(::appNotificationSettings)
            },
            isGranted = { NotificationManagerCompat.from(it).areNotificationsEnabled() },
        ),
        Capability(
            id = SCREEN_CONTROL,
            titleRes = R.string.cap_screen_control_title,
            descriptionRes = R.string.cap_screen_control_description,
            section = CapabilitySection.Essentials,
            grant = GrantMethod.SystemSettings { Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS) },
            isGranted = { AccessibilityTools.permissionStatus(it).granted },
        ),
        Capability(
            id = BACKGROUND,
            titleRes = R.string.cap_background_title,
            descriptionRes = R.string.cap_background_description,
            section = CapabilitySection.Essentials,
            grant = GrantMethod.SystemSettings { ctx ->
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:${ctx.packageName}".toUri())
            },
            isGranted = { ctx ->
                ctx.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(ctx.packageName) == true
            },
        ),

        // Read and write together: the module lists cover only the read tools, and the write tools
        // register only once the write permission is granted (same permission group, one dialog).
        runtime(
            CALENDAR,
            R.string.cap_calendar_title,
            R.string.cap_calendar_description,
            (CalendarTools.requiredPermissions() + Manifest.permission.WRITE_CALENDAR).distinct(),
        ),
        runtime(
            CONTACTS,
            R.string.cap_contacts_title,
            R.string.cap_contacts_description,
            (ContactsTools.requiredPermissions() + Manifest.permission.WRITE_CONTACTS).distinct(),
        ),
        runtime(SMS, R.string.cap_sms_title, R.string.cap_sms_description, SmsTools.requiredPermissions()),
        runtime(CALL_LOG, R.string.cap_call_log_title, R.string.cap_call_log_description, CallLogTools.requiredPermissions()),
        runtime(PHOTOS, R.string.cap_photos_title, R.string.cap_photos_description, MediaTools.requiredPermissions()),
        // Android 13+ needs no permission for files and downloads, so this row only exists before it.
        runtime(
            FILES,
            R.string.cap_files_title,
            R.string.cap_files_description,
            (FilesTools.requiredPermissions() + DownloadsTools.requiredPermissions()).distinct(),
        ),
        runtime(LOCATION, R.string.cap_location_title, R.string.cap_location_description, LocationTools.requiredPermissions())
            // Approximate location alone is enough for the location tools.
            ?.copy(isGranted = LocationTools::hasPermissions),
        // Android shows the Wi-Fi name only to apps with precise location (and Location switched on).
        runtime(
            WIFI,
            R.string.cap_wifi_title,
            R.string.cap_wifi_description,
            WifiTools.requiredPermissions(),
        ),
        runtime(CAMERA, R.string.cap_camera_title, R.string.cap_camera_description, CameraTools.requiredPermissions()),
        runtime(PHONE, R.string.cap_phone_title, R.string.cap_phone_description, TelephonyTools.requiredPermissions()),
        // Apart from reading the SIM: someone who allows that hasn't agreed to calls being placed.
        runtime(CALLS, R.string.cap_calls_title, R.string.cap_calls_description, listOf(Manifest.permission.CALL_PHONE)),
        runtime(ACTIVITY, R.string.cap_activity_title, R.string.cap_activity_description, HealthTools.requiredPermissions()),
        // Android 14+. The user picks the kinds of data one by one; any of them is enough.
        runtime(
            HEALTH,
            R.string.cap_health_title,
            R.string.cap_health_description,
            HealthConnectTools.requiredPermissions() + HealthConnectTools.optionalPermissions(),
        )?.copy(
            isGranted = HealthConnectTools::hasPermissions,
            isPartial = { !HealthConnectTools.hasAllPermissions(it) },
            // Its own page rather than the dialog, which Android stops showing after two refusals.
            grantMore = GrantMethod.SystemSettings { healthConnectHome() },
        ),
        runtime(BLUETOOTH, R.string.cap_bluetooth_title, R.string.cap_bluetooth_description, BluetoothTools.requiredPermissions()),

        Capability(
            id = NOTIFICATION_ACCESS,
            titleRes = R.string.cap_notification_access_title,
            descriptionRes = R.string.cap_notification_access_description,
            section = CapabilitySection.PhoneControl,
            grant = GrantMethod.SystemSettings { Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS) },
            isGranted = { PlaybackTools.permissionStatus(it).granted },
        ),
        // Android 11+ only: before it, the storage permission already covers every shared file. The file
        // tools work without this, so no tool group depends on it; they just see more.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) allFiles() else null,
        Capability(
            id = OPEN_APPS,
            titleRes = R.string.cap_open_apps_title,
            descriptionRes = R.string.cap_open_apps_description,
            section = CapabilitySection.PhoneControl,
            grant = GrantMethod.SystemSettings { OverlayController(it).permissionIntent() },
            isGranted = { Settings.canDrawOverlays(it) },
        ),
        Capability(
            id = USAGE_ACCESS,
            titleRes = R.string.cap_usage_access_title,
            descriptionRes = R.string.cap_usage_access_description,
            section = CapabilitySection.PhoneControl,
            grant = GrantMethod.SystemSettings { Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS) },
            isGranted = { UsageAccess.isGranted(it) },
        ),
        Capability(
            id = DND,
            titleRes = R.string.cap_dnd_title,
            descriptionRes = R.string.cap_dnd_description,
            section = CapabilitySection.PhoneControl,
            grant = GrantMethod.SystemSettings { Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS) },
            isGranted = { it.getSystemService(NotificationManager::class.java)?.isNotificationPolicyAccessGranted == true },
        ),
        Capability(
            id = MODIFY_SETTINGS,
            titleRes = R.string.cap_modify_settings_title,
            descriptionRes = R.string.cap_modify_settings_description,
            section = CapabilitySection.PhoneControl,
            grant = GrantMethod.SystemSettings { ctx ->
                Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, "package:${ctx.packageName}".toUri())
            },
            isGranted = { Settings.System.canWrite(it) },
        ),
        Capability(
            id = SCREEN_CAPTURE,
            titleRes = R.string.cap_screen_capture_title,
            descriptionRes = R.string.cap_screen_capture_description,
            section = CapabilitySection.PhoneControl,
            grant = GrantMethod.ScreenCapture,
            isGranted = { MediaProjectionHolder.projection != null },
            sessionOnly = true,
        ),

        Capability(
            id = KEYBOARD,
            titleRes = R.string.cap_keyboard_title,
            descriptionRes = R.string.cap_keyboard_description,
            section = CapabilitySection.Advanced,
            grant = GrantMethod.SystemSettings { Intent(Settings.ACTION_INPUT_METHOD_SETTINGS) },
            isGranted = ::isOurKeyboardEnabled,
        ),
        Capability(
            id = SHIZUKU,
            titleRes = R.string.cap_shizuku_title,
            descriptionRes = R.string.cap_shizuku_description,
            section = CapabilitySection.Advanced,
            grant = GrantMethod.Shizuku,
            isGranted = { ShizukuTools.isShizukuReady() },
        ),
        Capability(
            id = ROOT,
            titleRes = R.string.cap_root_title,
            descriptionRes = R.string.cap_root_description,
            section = CapabilitySection.Advanced,
            grant = GrantMethod.Root,
            isGranted = { RootTools.permissionStatus(it).granted },
        ),
    )

    private val byId = all.associateBy { it.id }

    fun get(id: String): Capability = byId.getValue(id)

    /** Whether [id] is asked for on this device (some rows only exist on older Android). */
    fun exists(id: String): Boolean = id in byId

    /** A runtime-permission row, or null when this Android version needs no permission for it. */
    private fun runtime(id: String, @StringRes titleRes: Int, @StringRes descriptionRes: Int, permissions: List<String>) =
        if (permissions.isEmpty()) null else Capability(
        id = id,
        titleRes = titleRes,
        descriptionRes = descriptionRes,
        section = CapabilitySection.PersonalData,
        grant = GrantMethod.Runtime(permissions),
        isGranted = { ctx ->
            permissions.all { ContextCompat.checkSelfPermission(ctx, it) == PackageManager.PERMISSION_GRANTED }
        },
    )

    @RequiresApi(Build.VERSION_CODES.R)
    private fun allFiles() = Capability(
        id = ALL_FILES,
        titleRes = R.string.cap_all_files_title,
        descriptionRes = R.string.cap_all_files_description,
        section = CapabilitySection.PhoneControl,
        grant = GrantMethod.SystemSettings { ctx ->
            Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, "package:${ctx.packageName}".toUri())
        },
        isGranted = { Environment.isExternalStorageManager() },
    )

    private fun appNotificationSettings(context: Context): Intent =
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)

    /** From there the user picks "App permissions": the page for one app is reserved for the system. */
    private fun healthConnectHome(): Intent =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            Intent("android.health.connect.action.HEALTH_HOME_SETTINGS")
        } else {
            Intent(Settings.ACTION_SETTINGS)
        }

    private fun isOurKeyboardEnabled(context: Context): Boolean =
        context.getSystemService(InputMethodManager::class.java)
            ?.enabledInputMethodList
            ?.any { it.packageName == context.packageName } == true
}
