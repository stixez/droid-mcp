package io.droidmcp.camera

import android.Manifest
import android.content.Context
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraDevice
import android.os.Build
import io.droidmcp.core.McpTool
import io.droidmcp.core.PermissionHelper

/**
 * Provider for the camera module: [GetCameraCapabilitiesTool], [TakePhotoTool], and [CaptureVideoTool].
 * Headless Camera2-based capture; the back camera is preferred when present. Requires camera hardware
 * (the manifest marks the feature non-required).
 */
object CameraTools {

    /** All tools in this module: [GetCameraCapabilitiesTool], [TakePhotoTool], [CaptureVideoTool]. */
    fun all(context: Context): List<McpTool> = listOf(
        GetCameraCapabilitiesTool(context),
        TakePhotoTool(context),
        CaptureVideoTool(context),
    )

    /**
     * [Manifest.permission.CAMERA], always. Below API 29, [TakePhotoTool] and [CaptureVideoTool]
     * also need `WRITE_EXTERNAL_STORAGE` to insert into `MediaStore` — the scoped-storage
     * exemption for an app's own MediaStore inserts only applies on API 29+.
     */
    fun requiredPermissions(): List<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            listOf(Manifest.permission.CAMERA)
        } else {
            listOf(Manifest.permission.CAMERA, Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }

    /** `true` when [Manifest.permission.CAMERA] is granted. */
    fun hasPermissions(context: Context): Boolean =
        PermissionHelper.hasPermissions(context, requiredPermissions())

    /**
     * Why a capture failed. Android refuses the camera to an app in the background, with a security
     * exception, `CAMERA_DISABLED` or the device error of the same meaning, none of which say so.
     */
    internal fun failure(action: String, e: Exception): String {
        val blocked = e is SecurityException || e is CameraBlockedException ||
            (e is CameraAccessException && e.reason == CameraAccessException.CAMERA_DISABLED)
        return if (blocked) {
            "Failed to $action: Android blocks the camera while the app is in the background. Open the app on the phone and try again."
        } else {
            "Failed to $action: ${e.message}"
        }
    }

    /** The exception for a `CameraDevice.StateCallback.onError` [code]. */
    internal fun deviceError(code: Int): Exception =
        if (code == CameraDevice.StateCallback.ERROR_CAMERA_DISABLED) CameraBlockedException() else RuntimeException("Camera error: $code")

    private class CameraBlockedException : RuntimeException("Camera disabled")
}
