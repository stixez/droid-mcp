package io.droidmcp.ask

import com.google.common.truth.Truth.assertThat
import io.droidmcp.core.McpTool
import io.droidmcp.core.OutputSchema
import io.droidmcp.core.ToolRegistry
import io.droidmcp.core.ToolResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AskToolsTest {

    private class FakeDisplay(var works: Boolean = true) : QuestionDisplay {
        val shown = linkedSetOf<String>()
        override fun show(question: UserQuestion): Boolean = works.also { if (it) shown += question.id }
        override fun hide(id: String) { shown -= id }
    }

    private val display = FakeDisplay()

    private fun TestScope.questions() = UserQuestions(display, backgroundScope) { currentTime }

    private suspend fun McpTool.call(vararg params: Pair<String, Any>): ToolResult = execute(mapOf(*params)).also {
        if (it.isSuccess) assertThat(OutputSchema.violations(outputSchema!!, it.data)).isEmpty()
    }

    private val ToolResult.status get() = data?.get("status")

    @Test
    fun `an answer while the call waits comes back with it`() = runTest {
        val questions = questions()
        val call = async { AskUserTool(questions).call("question" to "Deploy now?", "options" to listOf("Yes", "No")) }
        runCurrent()
        val question = questions.pending.value.single()
        assertThat(question.options).containsExactly("Yes", "No").inOrder()
        assertThat(display.shown).containsExactly(question.id)
        assertThat(questions.hasPending()).isTrue()
        assertThat(questions.answer(question.id, " Yes ")).isTrue()
        assertThat(call.await().data).containsExactly("question_id", question.id, "question", "Deploy now?", "status", "answered", "answer", "Yes")
        assertThat(display.shown).isEmpty()
        assertThat(questions.hasPending()).isFalse()
        assertThat(questions.answer(question.id, "No")).isFalse()
    }

    @Test
    fun `without an answer the call returns in time and get_answer fetches it later`() = runTest {
        val questions = questions()
        val asked = AskUserTool(questions).call("question" to "Which branch?")
        assertThat(currentTime).isEqualTo(50_000)
        assertThat(asked.status).isEqualTo("waiting")
        questions.answer(questions.pending.value.single().id, "main")
        val answer = GetAnswerTool(questions).call("question_id" to asked.data!!["question_id"]!!)
        assertThat(answer.data!!["answer"]).isEqualTo("main")
    }

    @Test
    fun `a call that breaks off leaves the question, and get_answer finds it without an id`() = runTest {
        val questions = questions()
        val call = async { AskUserTool(questions).call("question" to "Still there?") }
        runCurrent()
        call.cancelAndJoin()
        val question = questions.pending.value.single()
        questions.answer(question.id, "yes")
        assertThat(GetAnswerTool(questions).call().data!!["answer"]).isEqualTo("yes")
    }

    @Test
    fun `dismissed, cancelled and expired questions say so`() = runTest {
        val questions = questions()
        suspend fun ask() = AskUserTool(questions).call("question" to "?", "wait_seconds" to 0, "expires_in_minutes" to 1).data!!["question_id"] as String
        suspend fun status(id: String) = GetAnswerTool(questions).call("question_id" to id, "wait_seconds" to 0).status

        ask().let { questions.dismiss(it); assertThat(status(it)).isEqualTo("dismissed") }
        ask().let {
            assertThat(CancelQuestionTool(questions).call("question_id" to it).data!!["cancelled"]).isEqualTo(true)
            assertThat(CancelQuestionTool(questions).call("question_id" to it).data!!["cancelled"]).isEqualTo(false)
            assertThat(status(it)).isEqualTo("cancelled")
        }
        val id = ask()
        advanceTimeBy(61_000)
        runCurrent()
        assertThat(questions.hasPending()).isFalse()
        assertThat(questions.answer(id, "late")).isFalse()
        assertThat(status(id)).isEqualTo("expired")
        // Answers are kept for an hour, not for ever.
        advanceTimeBy(UserQuestions.KEEP_ANSWERS_MS + 1)
        assertThat(GetAnswerTool(questions).call("question_id" to id).errorMessage).contains("unknown_question")
    }

    @Test
    fun `a client sees only its own questions`() = runBlocking {
        val questions = UserQuestions(display, this)
        val tools = ToolRegistry().apply { register(AskUserTool(questions)); register(GetAnswerTool(questions)); register(CancelQuestionTool(questions)) }
        val id = tools.executeTool("ask_user", mapOf("question" to "?", "wait_seconds" to 0), "Laptop").data!!["question_id"]!!
        assertThat(questions.pending.value.single().client).isEqualTo("Laptop")
        assertThat(tools.executeTool("get_answer", mapOf("question_id" to id), "Other").errorMessage).contains("unknown_question")
        assertThat(tools.executeTool("cancel_question", mapOf("question_id" to id), "Other").errorMessage).contains("unknown_question")
        assertThat(tools.executeTool("get_answer", emptyMap(), "Other").errorMessage).contains("unknown_question")
        assertThat(tools.executeTool("cancel_question", mapOf("question_id" to id), "Laptop").data!!["cancelled"]).isEqualTo(true)
        coroutineContext[kotlinx.coroutines.Job]!!.children.forEach { it.cancel() }
    }

    @Test
    fun `too many questions, too much text and no way to ask are errors`() = runTest {
        val questions = questions()
        val tool = AskUserTool(questions)
        assertThat(tool.call("question" to " \u200B ").errorMessage).contains("required")
        assertThat(tool.call("question" to "x".repeat(1001)).errorMessage).contains("longer")
        assertThat(tool.call("question" to "?", "options" to listOf("1", "2", "3", "4")).errorMessage).contains("At most 3")
        assertThat(tool.call("question" to "?", "options" to listOf("x".repeat(41))).errorMessage).contains("longer")
        display.works = false
        assertThat(tool.call("question" to "?").errorMessage).contains("cannot_ask")
        assertThat(questions.hasPending()).isFalse()
        // The host's own screen shows it, so notifications don't matter.
        questions.setShownInApp(true)
        repeat(3) { assertThat(tool.call("question" to "?", "wait_seconds" to 0).status).isEqualTo("waiting") }
        val refused = tool.call("question" to "?").errorMessage
        assertThat(refused).contains("too_many_questions")
        // A call that broke off never told its id: the error does.
        questions.pending.value.forEach { assertThat(refused).contains(it.id) }
    }

    @Test
    fun `questions move between the app and the notifications`() = runTest {
        val questions = questions()
        questions.setShownInApp(true)
        AskUserTool(questions).call("question" to "?", "wait_seconds" to 0)
        assertThat(display.shown).isEmpty()
        questions.setShownInApp(false)
        assertThat(display.shown).hasSize(1)
        questions.setShownInApp(true)
        assertThat(display.shown).isEmpty()
        assertThat(questions.hasPending()).isTrue()
    }

    @Test
    fun `an answer waits for the unlock, but never gets past the lock`() = runTest {
        var checks = 0
        assertThat(AnswerReceiver.awaitUnlocked(3_000) { ++checks < 5 }).isTrue()
        assertThat(AnswerReceiver.awaitUnlocked(3_000) { true }).isFalse()
        assertThat(AnswerReceiver.awaitUnlocked(0) { true }).isFalse()
        assertThat(AnswerReceiver.awaitUnlocked(0) { false }).isTrue()
    }

    @Test
    fun `without notifications a question ends when the app's screen goes away`() = runTest {
        val questions = questions()
        display.works = false
        questions.setShownInApp(true)
        val call = async { AskUserTool(questions).call("question" to "?") }
        runCurrent()
        questions.setShownInApp(false)
        assertThat(call.await().status).isEqualTo("not_shown")
        assertThat(questions.hasPending()).isFalse()
    }

    @Test
    fun `asking and taking back again and again runs into a limit`() = runTest {
        val questions = questions()
        suspend fun askAndCancel() = AskUserTool(questions).call("question" to "?", "wait_seconds" to 0)
            .also { result -> result.data?.let { questions.withdraw(it["question_id"] as String) } }
        repeat(UserQuestions.MAX_PER_WINDOW) { assertThat(askAndCancel().isSuccess).isTrue() }
        assertThat(askAndCancel().errorMessage).contains("too_many_questions")
        advanceTimeBy(UserQuestions.WINDOW_MS + 1)
        assertThat(askAndCancel().isSuccess).isTrue()
    }

    @Test
    fun `get_answer without an id prefers a question that still waits`() = runTest {
        val questions = questions()
        AskUserTool(questions).call("question" to "First?", "wait_seconds" to 0)
        AskUserTool(questions).call("question" to "Second?", "wait_seconds" to 0)
        questions.answer(questions.pending.value.last().id, "yes")
        val waiting = GetAnswerTool(questions).call("wait_seconds" to 0).data!!
        assertThat(waiting["question"]).isEqualTo("First?")
        assertThat(waiting["status"]).isEqualTo("waiting")
        questions.answer(questions.pending.value.single().id, "no")
        assertThat(GetAnswerTool(questions).call().data!!["question"]).isEqualTo("Second?")
    }

    @Test
    fun `a removed client's questions and answers go with it`() = runTest {
        val questions = questions()
        fun ask(client: String) = (questions.ask(client, "?", emptyList(), 60_000) as UserQuestions.AskResult.Asked).question
        val answered = ask("Laptop").also { questions.answer(it.id, "secret") }
        val open = ask("Laptop")
        val other = ask("Desktop")
        questions.forget("Laptop")
        assertThat(questions.find("Laptop", null)).isNull()
        assertThat(questions.find("Laptop", answered.id)).isNull()
        assertThat(questions.pending.value).containsExactly(other)
        assertThat(display.shown).doesNotContain(open.id)
    }

    @Test
    fun `notify_user shows clean text, up to a limit per client`() = runTest {
        var time = 0L
        val sent = mutableListOf<Pair<String, String?>>()
        val tool = NotifyUserTool(RateLimit(2, 1000) { time }) { _, title, text -> sent += title to text; true }
        assertThat(tool.call("title" to "Build\ndone\u202E", "text" to "a\r\nb").isSuccess).isTrue()
        assertThat(sent.single()).isEqualTo("Build done" to "a\nb")
        assertThat(tool.call("title" to "2").isSuccess).isTrue()
        assertThat(tool.call("title" to "3").errorMessage).contains("too_many_messages")
        time = 1000
        assertThat(tool.call("title" to "3").isSuccess).isTrue()
        assertThat(NotifyUserTool(RateLimit(2, 1000)) { _, _, _ -> false }.call("title" to "x").errorMessage).contains("cannot_notify")
    }
}
