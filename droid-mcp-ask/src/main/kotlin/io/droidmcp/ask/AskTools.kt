package io.droidmcp.ask

import android.Manifest
import android.content.Context
import android.os.Build
import io.droidmcp.core.McpTool
import io.droidmcp.core.PermissionHelper

/**
 * Provider for the ask module: a client asks the phone's user something ([AskUserTool],
 * [GetAnswerTool], [CancelQuestionTool]) or tells them something ([NotifyUserTool]).
 *
 * Questions are notifications; see [UserQuestions] for showing them in the host's own screen and
 * for keeping a model from answering itself.
 */
object AskTools {

    fun all(context: Context): List<McpTool> {
        val questions = UserQuestions.shared(context)
        return listOf(AskUserTool(questions), GetAnswerTool(questions), CancelQuestionTool(questions), NotifyUserTool(context))
    }

    /** `POST_NOTIFICATIONS` on Android 13+. Without it only a host that shows the questions itself can ask. */
    fun requiredPermissions(): List<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) listOf(Manifest.permission.POST_NOTIFICATIONS) else emptyList()

    /** True if all [requiredPermissions] are currently granted. */
    fun hasPermissions(context: Context): Boolean = PermissionHelper.hasPermissions(context, requiredPermissions())
}
