package io.droidmcp.app

import com.google.common.truth.Truth.assertThat
import io.droidmcp.app.data.server.ConnectionInfo
import io.droidmcp.app.data.server.ServerStatus
import io.droidmcp.app.data.shared.SharedStore
import io.droidmcp.app.feature.home.TrustShell
import io.droidmcp.app.feature.home.tokenVariableCommand
import io.droidmcp.app.feature.shared.SharedIntent
import io.droidmcp.app.feature.shared.SharedState
import io.droidmcp.app.feature.shared.SharedViewModel
import io.droidmcp.share.ShareProblem
import io.droidmcp.share.ShareProgress
import io.droidmcp.share.ShareResult
import io.droidmcp.share.SharedItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

/** Sharing from other apps, and the command that sets up file links. */
@OptIn(ExperimentalCoroutinesApi::class)
class SharedTest {
    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)

    @After fun tearDown() = Dispatchers.resetMain()

    private class FakeStore(vararg ids: String) : SharedStore {
        override val items = MutableStateFlow(ids.map(::item))
        override suspend fun delete(ids: Set<String>) = items.update { list -> list.filterNot { it.id in ids } }
        override suspend fun clear() = items.update { emptyList() }
        override suspend fun deleteExpired() = Unit
    }

    @Test fun `a share shows its progress, then what came of it`() = runTest(dispatcher) {
        val finish = CompletableDeferred<ShareResult>()
        val store = FakeStore()
        val vm = SharedViewModel(store, FakeServer(), receive = { _, onProgress ->
            onProgress(ShareProgress(0, 1, "a.mp4", 50, 200))
            finish.await()
        })
        assertThat(vm.state.value.saving).isTrue()
        advanceUntilIdle()
        assertThat(vm.state.value.fraction).isEqualTo(0.25f)

        store.items.value = listOf(item("a"))
        finish.complete(ShareResult(listOf(item("a")), listOf(ShareProblem.NoSpace, ShareProblem.NoSpace)))
        advanceUntilIdle()
        assertThat(vm.state.value.saving).isFalse()
        assertThat(vm.state.value.items).hasSize(1)
        assertThat(vm.state.value.problems).containsExactly(R.string.shared_problem_space)
    }

    @Test fun `asks about files the sender may not read, and saves nothing until answered`() = runTest(dispatcher) {
        var saved: Boolean? = null
        val vm = SharedViewModel(FakeStore(), FakeServer(), receive = { confirm, _ ->
            saved = confirm(listOf("Ana.vcf"))
            ShareResult(emptyList(), listOf(ShareProblem.NotConfirmed))
        })
        runCurrent()
        assertThat(vm.state.value.unsure).containsExactly("Ana.vcf")
        assertThat(saved).isNull()
        vm.onIntent(SharedIntent.AnswerUnsure(save = false))
        advanceUntilIdle()
        assertThat(saved).isFalse()
        assertThat(vm.state.value.unsure).isNull()
        assertThat(vm.state.value.problems).containsExactly(R.string.shared_problem_not_confirmed)
    }

    @Test fun `no answer means no, so screen control isn't blocked forever`() = runTest(dispatcher) {
        var saved: Boolean? = null
        val vm = SharedViewModel(FakeStore(), FakeServer(), receive = { confirm, _ ->
            saved = confirm(listOf("Ana.vcf"))
            ShareResult(emptyList(), listOf(ShareProblem.NotConfirmed))
        })
        advanceUntilIdle()
        assertThat(saved).isFalse()
        assertThat(vm.state.value.unsure).isNull()
    }

    @Test fun `opened from Home it only shows, deletes and clears after asking`() = runTest(dispatcher) {
        val store = FakeStore("a", "b", "c")
        val vm = SharedViewModel(store, FakeServer())
        advanceUntilIdle()
        assertThat(vm.state.value.saving).isFalse()
        assertThat(vm.state.value.problems).isEmpty()
        vm.onIntent(SharedIntent.Delete("b"))
        vm.onIntent(SharedIntent.AskClear)
        advanceUntilIdle()
        assertThat(vm.state.value.items!!.map { it.id }).containsExactly("a", "c")
        assertThat(vm.state.value.confirmClear).isTrue()
        vm.onIntent(SharedIntent.ConfirmClear)
        advanceUntilIdle()
        assertThat(vm.state.value.items).isEmpty()
        assertThat(vm.state.value.confirmClear).isFalse()
    }

    @Test fun `says so when the share was empty or the server is off`() {
        assertThat(SharedState(result = ShareResult(emptyList(), emptyList())).problems).containsExactly(R.string.shared_nothing)
        assertThat(SharedState(status = ServerStatus.Stopped).serverOff).isTrue()
        assertThat(SharedState(status = ServerStatus.Starting).serverOff).isFalse()
        val paused = SharedState(status = ServerStatus.Paused("Paused: \"Cafe\" isn't trusted."))
        assertThat(paused.serverOff).isFalse()
        assertThat(paused.pausedReason).isEqualTo("\"Cafe\" isn't trusted")
        assertThat(SharedState(progress = ShareProgress(0, 1, "a", 5, null)).fraction).isNull()
    }

    @Test fun `the token command quotes for its shell`() {
        val info = ConnectionInfo("192.168.1.20", 8080, tls = false, token = "it's-a-token-\$HOME")
        assertThat(info.tokenVariableCommand(TrustShell.Posix)).isEqualTo("export DROID_MCP_TOKEN='it'\\''s-a-token-\$HOME'")
        assertThat(info.tokenVariableCommand(TrustShell.PowerShell)).isEqualTo("\$env:DROID_MCP_TOKEN = 'it''s-a-token-\$HOME'")
    }
}

private fun item(id: String) = SharedItem(id, SharedItem.Kind.File, "$id.jpg", "image/jpeg", 10, 1, null)
