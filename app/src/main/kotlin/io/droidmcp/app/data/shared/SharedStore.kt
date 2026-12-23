package io.droidmcp.app.data.shared

import io.droidmcp.share.SharedInbox
import io.droidmcp.share.SharedItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/** What the user shared from other apps. An interface so ViewModels can be tested without files. */
interface SharedStore {
    /** Everything waiting, newest first; emits again on each change. */
    val items: Flow<List<SharedItem>>

    suspend fun delete(ids: Set<String>)

    suspend fun clear()

    /** Deletes what is past its time. */
    suspend fun deleteExpired()
}

class InboxStore(private val inbox: SharedInbox) : SharedStore {
    override val items: Flow<List<SharedItem>> = SharedInbox.changes.map { inbox.list() }.flowOn(Dispatchers.IO)

    override suspend fun delete(ids: Set<String>) {
        withContext(Dispatchers.IO) { inbox.delete(ids) }
    }

    override suspend fun clear() {
        withContext(Dispatchers.IO) { inbox.clear() }
    }

    override suspend fun deleteExpired() = withContext(Dispatchers.IO) { inbox.deleteExpired() }
}
