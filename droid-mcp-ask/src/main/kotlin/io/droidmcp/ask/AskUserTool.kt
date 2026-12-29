package io.droidmcp.ask

import io.droidmcp.core.McpTool
import io.droidmcp.core.OutputSchema
import io.droidmcp.core.ParameterType
import io.droidmcp.core.ToolAnnotations
import io.droidmcp.core.ToolParameter
import io.droidmcp.core.ToolResult
import io.droidmcp.core.callingClient

/**
 * Asks the phone's user a question and waits a moment for the answer. Many MCP clients give up on a
 * call after about a minute, so it returns `waiting` before that; the question stays and
 * [GetAnswerTool] fetches the answer. A call that breaks off leaves the question too.
 *
 * Output: `question_id`, `question`, `status` (see [GetAnswerTool]), `answer`.
 */
class AskUserTool(private val questions: UserQuestions) : McpTool {

    override val name = "ask_user"
    override val description = "Ask the phone's user a question and wait for the answer. They answer from a notification by tapping an option or typing. If the status is waiting, nobody has answered yet: call get_answer. Never ask for passwords or codes. To tell them something without a question, use notify_user."
    override val parameters = listOf(
        ToolParameter("question", "The question, up to $MAX_QUESTION_CHARS characters. Say what it's about: the user may not be at the computer.", ParameterType.STRING, required = true),
        ToolParameter("options", "Up to ${UserQuestions.MAX_OPTIONS} short answers to offer as buttons, up to $MAX_OPTION_CHARS characters each. The user can also type their own.", ParameterType.ARRAY, itemsType = ParameterType.STRING),
        WAIT_PARAMETER,
        ToolParameter("expires_in_minutes", "How long the question can be answered. Default 10. Screen control is blocked meanwhile.", ParameterType.INTEGER, minimum = 1.0, maximum = 60.0),
    )
    override val annotations = ToolAnnotations()
    override val outputSchema = ANSWER_SCHEMA

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        val question = clean(params["question"]?.toString().orEmpty(), keepLines = true)
        if (question.isEmpty()) return ToolResult.error("question is required")
        if (question.length > MAX_QUESTION_CHARS) return ToolResult.error("question is longer than $MAX_QUESTION_CHARS characters")
        val options = (params["options"] as? List<*>).orEmpty().map { clean(it?.toString().orEmpty()) }.filter { it.isNotEmpty() }.distinct()
        if (options.size > UserQuestions.MAX_OPTIONS) return ToolResult.error("At most ${UserQuestions.MAX_OPTIONS} options")
        options.firstOrNull { it.length > MAX_OPTION_CHARS }?.let { return ToolResult.error("Option longer than $MAX_OPTION_CHARS characters: $it") }
        val minutes = (params["expires_in_minutes"] as? Number)?.toInt()?.coerceIn(1, 60) ?: 10
        return when (val asked = questions.ask(callingClient(), question, options, minutes * 60_000L)) {
            is UserQuestions.AskResult.Asked -> answerResult(asked.question, questions.await(asked.question.id, waitMs(params)))
            is UserQuestions.AskResult.TooMany -> ToolResult.error("too_many_questions", tooMany(asked.waiting))
            UserQuestions.AskResult.CannotShow ->
                ToolResult.error("cannot_ask", "Notifications are off for this app and it isn't open on the phone")
        }
    }

    /** With the ids, since a call that broke off never told the client its own. */
    private fun tooMany(waiting: List<UserQuestion>): String =
        if (waiting.isEmpty()) {
            "Too many questions, from this client in the last 5 minutes or from all clients together. Try again later."
        } else {
            "These still wait for an answer; use get_answer or cancel_question first: " +
                waiting.joinToString("; ") { "${it.id} (${it.text.take(60)})" }
        }

    internal companion object {
        const val MAX_QUESTION_CHARS = 1000
        const val MAX_OPTION_CHARS = 40
    }
}

/**
 * Fetches the answer to an [AskUserTool] question of the same client, waiting for it like
 * `ask_user` does. Answers are kept for an hour.
 *
 * Output: `question_id`, `question`, `status`, and `answer`, which is null unless the status is `answered`.
 */
class GetAnswerTool(private val questions: UserQuestions) : McpTool {

    override val name = "get_answer"
    override val description = "Wait for the answer to a question asked with ask_user. Returns the status and, once answered, the answer. While the status is waiting, call it again."
    override val parameters = listOf(
        ToolParameter("question_id", "From ask_user. Default: your newest question that still waits, else the newest. Check `question` in the result: clients that share a token share their questions.", ParameterType.STRING),
        WAIT_PARAMETER,
    )
    override val annotations = ToolAnnotations(readOnlyHint = true)
    override val outputSchema = ANSWER_SCHEMA

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        val question = questions.find(callingClient(), params["question_id"]?.toString()) ?: return unknownQuestion()
        return answerResult(question, questions.await(question.id, waitMs(params)))
    }
}

/** Takes back a question of the same client that no longer needs an answer. Output: `question_id`, `cancelled`. */
class CancelQuestionTool(private val questions: UserQuestions) : McpTool {

    override val name = "cancel_question"
    override val description = "Take back a question asked with ask_user that no longer needs an answer. Returns whether it was still waiting."
    override val parameters = listOf(
        ToolParameter("question_id", "From ask_user", ParameterType.STRING, required = true),
    )
    override val annotations = ToolAnnotations(idempotentHint = true)
    override val outputSchema = OutputSchema.obj {
        string("question_id")
        boolean("cancelled")
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        val id = params["question_id"]?.toString() ?: return ToolResult.error("question_id is required")
        val question = questions.find(callingClient(), id) ?: return unknownQuestion()
        return ToolResult.success(mapOf("question_id" to question.id, "cancelled" to questions.withdraw(question.id)))
    }
}

private val ANSWER_SCHEMA = OutputSchema.obj {
    string("question_id")
    string("question")
    string("status", "answered, waiting (no answer yet), dismissed (the user doesn't want to answer), expired, cancelled or not_shown (the user can't see it any more)")
    string("answer", nullable = true)
}

private val WAIT_PARAMETER =
    ToolParameter("wait_seconds", "How long to wait for the answer before returning. Default 50.", ParameterType.INTEGER, minimum = 0.0, maximum = 55.0)

private fun waitMs(params: Map<String, Any>): Long = ((params["wait_seconds"] as? Number)?.toInt()?.coerceIn(0, 55) ?: 50) * 1000L

private fun unknownQuestion() = ToolResult.error("unknown_question", "No such question from this client. Questions end when the app restarts.")

private fun answerResult(question: UserQuestion, outcome: Outcome?): ToolResult = ToolResult.success(mapOf(
    "question_id" to question.id,
    "question" to question.text,
    "status" to when (outcome) {
        null -> "waiting"
        is Outcome.Answered -> "answered"
        Outcome.Dismissed -> "dismissed"
        Outcome.Expired -> "expired"
        Outcome.Withdrawn -> "cancelled"
        Outcome.NotShown -> "not_shown"
    },
    "answer" to (outcome as? Outcome.Answered)?.answer,
))
