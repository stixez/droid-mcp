package io.droidmcp.core.transport

import io.droidmcp.core.FileTransfer
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The transfer addresses handed out by one server. An id is random and names one [FileTransfer] for
 * one client; the transport checks that client's token and access again on every use.
 */
internal class TransferLinks(private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {

    class Link(
        val id: String,
        val clientLabel: String,
        val toolName: String,
        val transfer: FileTransfer,
        val expiresAt: Long,
        /** Whether the token that asked for this link still works. */
        val clientStillValid: () -> Boolean,
    ) {
        /** Held by the one upload that may run at a time. */
        val busy = AtomicBoolean(false)
    }

    private val random = SecureRandom()

    /** Oldest first. Guarded by itself. */
    private val links = LinkedHashMap<String, Link>()

    fun create(clientLabel: String, toolName: String, transfer: FileTransfer, clientStillValid: () -> Boolean): Link {
        val id = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(ID_BYTES).also(random::nextBytes))
        val link = Link(id, clientLabel, toolName, transfer, now() + TTL_MS, clientStillValid)
        synchronized(links) {
            dropExpired()
            links[id] = link
            links.values.filter { it.clientLabel == clientLabel }.dropLast(MAX_PER_CLIENT).forEach { links.remove(it.id) }
        }
        return link
    }

    /** The live link [id] made for [clientLabel], or null: another client's looks like none at all. */
    fun find(id: String, clientLabel: String): Link? = synchronized(links) {
        dropExpired()
        links[id]?.takeIf { it.clientLabel == clientLabel }
    }

    fun remove(link: Link) {
        synchronized(links) { links.remove(link.id) }
    }

    fun removeIf(matching: (String) -> Boolean) {
        synchronized(links) { links.values.removeAll { matching(it.clientLabel) } }
    }

    private fun dropExpired() {
        val time = now()
        links.values.removeAll { it.expiresAt <= time }
    }

    companion object {
        const val TTL_MS = 10 * 60 * 1000L
        const val MAX_PER_CLIENT = 32
        private const val ID_BYTES = 24
    }
}
