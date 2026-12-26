package io.droidmcp.core

import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Lets a computer get its connection command through its browser instead of the user retyping a
 * token. While a window is open ([open]), the server answers `GET /` with a page that shows a
 * six-digit code. The host shows the same code from [requests], the user compares the two, and
 * [approve] hands that page, and no other, the commands to run.
 *
 * Nothing is served outside the window, which the user opens on the phone, nor over HTTPS: a browser
 * would warn about the self-signed certificate, and teaching people to click past that would undo
 * what HTTPS is for. Over plain HTTP the commands, token included, cross the network unencrypted,
 * like every request does then.
 *
 * Pass one instance to `DroidMcp.Builder.pairInBrowser`; it can outlive the server.
 */
class BrowserPairing internal constructor(private val now: () -> Long) {

    constructor() : this({ System.nanoTime() / 1_000_000 })

    /** A page waiting for the user's yes. */
    data class Request(
        val id: String,
        /** The six digits its page shows. */
        val code: String,
        /** The network address it came from. */
        val address: String,
        /** The host its browser reached the phone at: an IP address, `localhost` or a `.local` name. */
        val host: String,
        /** The port, likewise; over `adb forward` it may not be the server's own. */
        val port: Int,
    )

    /** Something to copy on the computer: [label] says what it's for. */
    data class Snippet(val label: String, val text: String)

    /** The page's words, so a host can show them in the user's language ([language] is its HTML code). */
    data class PageText(
        val language: String = "en",
        val title: String = "Connect this computer to your phone",
        val compare: String = "Check that the phone shows this code, then allow it there.",
        val connected: String = "Connected. Copy what your client needs:",
        val once: String = "This page shows the token only once. Close it when you're done.",
        val ended: String = "The phone said no, or the time ran out. Start again on the phone, then reload this page.",
        val copy: String = "Copy",
        val copied: String = "Copied",
        val needsScript: String = "This page needs JavaScript.",
    )

    private class Waiting(val ticket: String, val request: Request) {
        var snippets: List<Snippet>? = null
    }

    private val random = SecureRandom()
    private val waiting = ArrayList<Waiting>()
    private var closesAt: Long? = null
    private var asked = 0

    /** The request the user said yes to; no other gets in after that. */
    private var approved: Waiting? = null
    private var text = PageText()

    private val _requests = MutableStateFlow<List<Request>>(emptyList())

    /** The pages waiting for an answer, oldest first. */
    val requests: StateFlow<List<Request>> = _requests.asStateFlow()

    /** Starts a new window of [durationMillis], dropping whatever an earlier one had waiting. */
    @JvmOverloads
    @Synchronized
    fun open(text: PageText = PageText(), durationMillis: Long = DEFAULT_WINDOW_MILLIS) {
        require(durationMillis > 0) { "durationMillis must be positive" }
        close()
        this.text = text
        closesAt = now() + durationMillis
    }

    /** Ends the window: the page is gone and waiting ones are told no. */
    @Synchronized
    fun close() {
        closesAt = null
        approved = null
        asked = 0
        waiting.clear()
        publish()
    }

    /**
     * Gives the page of request [id] what [snippets] returns, and turns every other away. False,
     * without calling [snippets], when that page is no longer waiting; make the token in there, so
     * none is made for nothing. The window closes once the page has fetched them.
     */
    suspend fun approve(id: String, snippets: suspend (Request) -> List<Snippet>): Boolean {
        val chosen = synchronized(this) {
            if (!isOpen() || approved != null) return false
            val match = waiting.firstOrNull { it.request.id == id } ?: return false
            approved = match
            waiting.retainAll { it === match }
            // A yes in the last second: the time mustn't run out while the snippets are made...
            closesAt = maxOf(closesAt ?: 0, now() + FETCH_MILLIS)
            publish()
            match
        }
        val ready = try {
            snippets(chosen.request)
        } catch (e: Throwable) {
            close()
            throw e
        }
        synchronized(this) {
            if (approved !== chosen) return true
            chosen.snippets = ready
            // ...nor before the page has fetched them.
            closesAt = maxOf(closesAt ?: 0, now() + FETCH_MILLIS)
        }
        return true
    }

    /** Tells the page of request [id] no. Others keep waiting. */
    @Synchronized
    fun refuse(id: String) {
        if (waiting.removeAll { it.request.id == id && it !== approved }) publish()
    }

    // ---- For the transport ------------------------------------------------------------------

    /** The page's words while a page may be served, else null. */
    @Synchronized
    internal fun pageText(): PageText? = text.takeIf { isOpen() && approved == null }

    /** Whether a page may still ask for its answer. */
    @Synchronized
    internal fun pageOpen(): Boolean = isOpen()

    /** A page asks to connect: its secret ticket and its code, or null when it may not. */
    @Synchronized
    internal fun ask(address: String, host: String, port: Int): Pair<String, String>? {
        if (!isOpen() || approved != null || asked >= MAX_ASKED) return null
        // A reloaded page replaces itself.
        waiting.removeAll { it.request.address == address }
        if (waiting.size >= MAX_WAITING) {
            publish()
            return null
        }
        asked++
        val taken = waiting.map { it.request.code }
        val code = generateSequence { "%06d".format(Locale.ROOT, random.nextInt(1_000_000)) }.first { it !in taken }
        val entry = Waiting(secret(), Request(secret(), code, address, host, port))
        waiting += entry
        publish()
        return entry.ticket to code
    }

    internal sealed interface Answer {
        data object Wait : Answer
        data object No : Answer
        class Yes(val snippets: List<Snippet>) : Answer
    }

    /** What the page holding [ticket] should do. [Answer.Yes] comes once and ends the window. */
    @Synchronized
    internal fun answer(ticket: String?): Answer {
        if (!isOpen()) return Answer.No
        val entry = waiting.firstOrNull { it.ticket == ticket } ?: return Answer.No
        val snippets = entry.snippets ?: return Answer.Wait
        close()
        return Answer.Yes(snippets)
    }

    private fun isOpen(): Boolean {
        val end = closesAt ?: return false
        if (now() < end) return true
        close()
        return false
    }

    /** An approved request has had its answer, so it isn't among the [requests]. */
    private fun publish() {
        _requests.value = if (approved != null) emptyList() else waiting.map { it.request }
    }

    private fun secret(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))

    companion object {
        /** How long [open] keeps the window open by default: 5 minutes. */
        const val DEFAULT_WINDOW_MILLIS: Long = 5 * 60 * 1000L

        private const val FETCH_MILLIS = 30_000L

        /** Pages that may wait at once. */
        internal const val MAX_WAITING = 3

        /** Pages that may ask in one window, so nobody can keep drawing codes until one matches. */
        internal const val MAX_ASKED = 10
    }
}
