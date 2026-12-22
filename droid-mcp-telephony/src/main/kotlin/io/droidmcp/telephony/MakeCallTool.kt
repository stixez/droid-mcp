package io.droidmcp.telephony

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.telecom.TelecomManager
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import io.droidmcp.core.McpTool
import io.droidmcp.core.OutputSchema
import io.droidmcp.core.ParameterType
import io.droidmcp.core.PermissionHelper
import io.droidmcp.core.ToolAnnotations
import io.droidmcp.core.ToolParameter
import io.droidmcp.core.ToolResult
import kotlinx.coroutines.delay

/**
 * Places a call with [TelecomManager.placeCall], which shows the phone's own call screen and works
 * while the host app is in the background. Requires `CALL_PHONE`.
 *
 * Only plain numbers are dialed ([DialNumber]): codes with `*` or `#` can change carrier settings
 * such as call forwarding, and emergency numbers must be a person's decision, so both are refused.
 * A second call isn't started while one is ringing or active, as far as `READ_PHONE_STATE` lets
 * the tool see.
 *
 * Output: `number` as dialed and `status`: `calling` once the phone reports the call, `not_started`
 * when it hasn't within 5 s (the call failed at once, or it is asking which SIM to use), `unknown` without
 * `READ_PHONE_STATE`.
 */
class MakeCallTool(private val context: Context) : McpTool {

    override val name = "make_call"
    override val description = "Call a phone number right away. The person holding the phone does the talking; you can't hear or speak on the call. Refuses emergency numbers and codes with * or #. To only fill in the dialer, use send_intent."
    override val parameters = listOf(
        ToolParameter("number", "Phone number to call, e.g. +15550100", ParameterType.STRING, required = true),
        ToolParameter("speakerphone", "Start on speaker (default false)", ParameterType.BOOLEAN),
    )
    override val annotations = ToolAnnotations(destructiveHint = true)
    override val outputSchema = OutputSchema.obj {
        string("number", "The number as dialed")
        string("status", "calling, not_started (the call failed at once, or the phone is asking which SIM to use) or unknown")
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        val raw = params["number"]?.toString() ?: return ToolResult.error("number is required")
        val number = DialNumber.normalize(raw)
            ?: return ToolResult.error("Invalid phone number: use 3-15 digits with an optional leading +. Codes with * or # aren't allowed.")
        if (!PermissionHelper.hasPermissions(context, listOf(Manifest.permission.CALL_PHONE))) {
            return ToolResult.error("CALL_PHONE permission not granted")
        }
        val telephony = context.getSystemService(TelephonyManager::class.java)
        when (isEmergencyNumber(telephony, number)) {
            true -> return ToolResult.error("emergency_number_refused", "Emergency calls must be made by a person. Ask the user to dial $number.")
            // Emergency numbers are short, so an ordinary one can still be called.
            null -> if (DialNumber.digits(number).length <= DialNumber.LONGEST_EMERGENCY) {
                return ToolResult.error("emergency_number_refused", "The phone can't tell whether $number is an emergency number right now. Ask the user to dial it.")
            }
            false -> Unit
        }
        val telecom = context.getSystemService(TelecomManager::class.java)
            ?: return ToolResult.error("This device can't make calls")
        val before = callState(telephony)
        if (before != null && before != TelephonyManager.CALL_STATE_IDLE) {
            return ToolResult.error("The phone is already ringing or in a call")
        }

        val extras = Bundle().apply {
            putBoolean(TelecomManager.EXTRA_START_CALL_WITH_SPEAKERPHONE, params["speakerphone"] as? Boolean ?: false)
        }
        try {
            telecom.placeCall(Uri.fromParts("tel", number, null), extras)
        } catch (e: SecurityException) {
            return ToolResult.error("Android refused the call: ${e.message}")
        } catch (e: Exception) {
            return ToolResult.error("Failed to place the call: ${e.message}")
        }
        return ToolResult.success(mapOf("number" to number, "status" to awaitStart(telephony)))
    }

    private suspend fun awaitStart(telephony: TelephonyManager?): String {
        repeat(START_POLLS) {
            when (callState(telephony)) {
                null -> return "unknown"
                TelephonyManager.CALL_STATE_OFFHOOK -> return "calling"
            }
            delay(POLL_MS)
        }
        return "not_started"
    }

    /** The call state, or null when `READ_PHONE_STATE` is missing or the phone can't say. */
    private fun callState(telephony: TelephonyManager?): Int? {
        if (telephony == null || !PermissionHelper.hasPermissions(context, listOf(Manifest.permission.READ_PHONE_STATE))) return null
        return try {
            deviceCallState(telephony)
        } catch (_: SecurityException) {
            null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * The phone's own list, which follows the SIM and country, on top of the numbers that work
     * everywhere. Null when the phone can't say. Checked with and without a leading `+`: some
     * networks route `+112` to emergency services, and Android's list doesn't have it.
     */
    private fun isEmergencyNumber(telephony: TelephonyManager?, number: String): Boolean? {
        val digits = DialNumber.digits(number)
        if (digits in DialNumber.ALWAYS_EMERGENCY) return true
        return try {
            setOf(number, digits).any {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    (telephony ?: return null).isEmergencyNumber(it)
                } else {
                    @Suppress("DEPRECATION")
                    PhoneNumberUtils.isEmergencyNumber(it)
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private companion object {
        const val START_POLLS = 20
        const val POLL_MS = 250L
    }
}

/**
 * The call state of the whole phone. Its replacement, `callStateForSubscription`, covers one SIM only:
 * a call on the other one would look like no call. Needs `READ_PHONE_STATE`.
 */
@SuppressLint("MissingPermission") // Callers check it, and handle the SecurityException.
@Suppress("DEPRECATION")
internal fun deviceCallState(telephony: TelephonyManager): Int = telephony.callState

/** Which strings [MakeCallTool] dials. */
internal object DialNumber {
    private val allowed = Regex("^\\+?[0-9\\s\\-().]+$")

    /** Emergency numbers GSM phones accept in any country; the phone adds the local ones. */
    val ALWAYS_EMERGENCY = setOf("112", "911", "999", "000", "110", "118", "119")

    /** The most digits treated as a possible emergency number when the phone can't say. */
    const val LONGEST_EMERGENCY = 6

    /** [number] without its leading `+`. */
    fun digits(number: String): String = number.removePrefix("+")

    /**
     * [raw] as digits with an optional leading `+`, or null when it isn't a plain phone number.
     * Only ASCII digits pass, so what the user approves is what gets dialed.
     */
    fun normalize(raw: String): String? {
        val text = raw.trim()
        if (!allowed.matches(text)) return null
        val digits = text.filter { it in '0'..'9' }
        if (digits.length !in 3..15) return null
        return if (text.startsWith("+")) "+$digits" else digits
    }
}
