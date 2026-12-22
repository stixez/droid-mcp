package io.droidmcp.app.data.permissions

import android.content.Context
import android.content.Intent
import androidx.annotation.StringRes
import io.droidmcp.app.R
import io.droidmcp.app.ui.text.Strings

/** Where a capability is listed on the Setup screen. */
enum class CapabilitySection(@StringRes private val titleRes: Int, @StringRes private val subtitleRes: Int) {
    Essentials(R.string.cap_section_essentials_title, R.string.cap_section_essentials_subtitle),
    PersonalData(R.string.cap_section_personal_data_title, R.string.cap_section_personal_data_subtitle),
    PhoneControl(R.string.cap_section_phone_control_title, R.string.cap_section_phone_control_subtitle),
    Advanced(R.string.cap_section_advanced_title, R.string.cap_section_advanced_subtitle),
    ;

    val title: String get() = Strings.get(titleRes)
    val subtitle: String get() = Strings.get(subtitleRes)
}

/** How the user grants a capability. Resolved to a concrete action by the UI. */
sealed interface GrantMethod {
    /** Normal runtime permission dialog. */
    data class Runtime(val permissions: List<String>) : GrantMethod

    /** A system Settings page the user toggles something on. */
    data class SystemSettings(val intent: (Context) -> Intent) : GrantMethod

    /** MediaProjection consent dialog; the token lasts until the app process ends. */
    data object ScreenCapture : GrantMethod

    /** Shizuku permission prompt, or the Shizuku app when it isn't running yet. */
    data object Shizuku : GrantMethod

    /** Superuser prompt from Magisk / KernelSU. */
    data object Root : GrantMethod
}

/**
 * One thing the user can allow, phrased for people rather than for Android: "Calendar",
 * "Screen control", "Notification access". Tool groups point at capabilities by [id].
 */
data class Capability(
    val id: String,
    @StringRes private val titleRes: Int,
    @StringRes private val descriptionRes: Int,
    val section: CapabilitySection,
    val grant: GrantMethod,
    val isGranted: (Context) -> Boolean,
    /** Lost when the app restarts (screen capture); the UI says so. */
    val sessionOnly: Boolean = false,
    /** Granted only in part (some kinds of health data): Setup keeps offering [grantMore]. */
    val isPartial: (Context) -> Boolean = { false },
    val grantMore: GrantMethod = grant,
) {
    /** Read when shown, so a language change applies without restarting the process. */
    val title: String get() = Strings.get(titleRes)
    val description: String get() = Strings.get(descriptionRes)
}
