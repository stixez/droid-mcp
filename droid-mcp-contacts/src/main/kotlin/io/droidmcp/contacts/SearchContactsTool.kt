package io.droidmcp.contacts

import android.content.Context
import android.net.Uri
import android.provider.ContactsContract
import io.droidmcp.core.*
import io.droidmcp.core.support.SqlLike

/**
 * Searches contacts by name, phone number or email address, then attaches every match's phone
 * numbers and email addresses with a single `ContactsContract.Data` query (`CONTACT_ID IN (...)`).
 * Requires `READ_CONTACTS`.
 *
 * Names and emails match as a SQL `LIKE` substring (`%`, `_` and `\` in `query` match literally).
 * A query that reads as a phone number (see [ContactsUtils.phoneQueryDigits]) also matches numbers by
 * their digits, whatever the formatting, and through `PhoneLookup`, which knows that `091 234 5678`
 * and `+385 91 234 5678` are the same number. Name matches come first; each group is sorted by name.
 *
 * Output: `contacts` (list of {id, name, phones (list of strings), emails (list of strings)}),
 * `count`, and the echoed `query`, capped at `limit` (1–100, default 10).
 */
class SearchContactsTool(private val context: Context) : McpTool {

    override val name = "search_contacts"
    override val description = "Find contacts by name, phone number or email address, or part of one. Returns each match's id, name, phone numbers and emails. Start here to look someone up, or to find out whose number or address it is."
    override val parameters = listOf(
        ToolParameter("query", "Part of a name, phone number (any formatting) or email address", ParameterType.STRING, required = true),
        ToolParameter("limit", "Max results. Default 10.", ParameterType.INTEGER, minimum = 1.0, maximum = 100.0),
    )
    override val annotations = ToolAnnotations(readOnlyHint = true, idempotentHint = true)
    override val outputSchema = OutputSchema.obj {
        array("contacts") {
            integer("id")
            string("name", nullable = true)
            arrayOf("phones", OutputSchema.string())
            arrayOf("emails", OutputSchema.string())
        }
        integer("count")
        string("query")
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        val query = params["query"]?.toString()
            ?: return ToolResult.error("query is required")
        if (query.isBlank()) return ToolResult.error("query must not be blank")
        val limit = (params["limit"] as? Number)?.toInt()?.coerceIn(1, 100) ?: 10

        val projection = arrayOf(
            ContactsContract.Contacts._ID,
            ContactsContract.Contacts.DISPLAY_NAME_PRIMARY,
        )

        val selection = "${ContactsContract.Contacts.DISPLAY_NAME_PRIMARY} LIKE ? ESCAPE '\\'"
        val selectionArgs = arrayOf("%${SqlLike.escape(query)}%")
        val sortOrder = "${ContactsContract.Contacts.DISPLAY_NAME_PRIMARY} ASC"

        // Pass 1: collect up to `limit` matching contacts (id + name), preserving sort order.
        val matches = LinkedHashMap<Long, String?>()
        context.contentResolver.query(
            ContactsContract.Contacts.CONTENT_URI, projection, selection, selectionArgs, sortOrder
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndexOrThrow(ContactsContract.Contacts._ID)
            val nameIdx = cursor.getColumnIndexOrThrow(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY)
            while (cursor.moveToNext() && matches.size < limit) {
                matches[cursor.getLong(idIdx)] = cursor.getString(nameIdx)
            }
        }

        // Numbers and addresses only fill what the names left free.
        if (matches.size < limit) {
            val others = LinkedHashMap<Long, String?>()
            ContactsUtils.phoneQueryDigits(query)?.let { digits ->
                addPhoneLookup(query, digits, others)
                addPhonesContaining(digits, others)
            }
            addEmailsContaining(query, others)
            others.entries
                .filter { it.key !in matches }
                .sortedBy { it.value?.lowercase().orEmpty() }
                .take(limit - matches.size)
                .forEach { matches[it.key] = it.value }
        }

        // Pass 2: one Data query for all phones + emails of those contacts, grouped in memory
        // (previously two sub-queries per contact — up to 200 extra queries at limit=100).
        val phones = HashMap<Long, MutableList<String>>()
        val emails = HashMap<Long, MutableList<String>>()
        if (matches.isNotEmpty()) {
            val ids = matches.keys.toList()
            val placeholders = ids.joinToString(",") { "?" }
            val dataSelection = "${ContactsContract.Data.CONTACT_ID} IN ($placeholders) AND " +
                "${ContactsContract.Data.MIMETYPE} IN (?, ?)"
            val dataArgs = ids.map { it.toString() } + listOf(
                ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE,
                ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE,
            )
            context.contentResolver.query(
                ContactsContract.Data.CONTENT_URI,
                arrayOf(
                    ContactsContract.Data.CONTACT_ID,
                    ContactsContract.Data.MIMETYPE,
                    // Phone.NUMBER and Email.ADDRESS are both aliases of DATA1.
                    ContactsContract.Data.DATA1,
                ),
                dataSelection,
                dataArgs.toTypedArray(),
                null
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val contactId = cursor.getLong(0)
                    val value = cursor.getString(2) ?: continue
                    when (cursor.getString(1)) {
                        ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE ->
                            phones.getOrPut(contactId) { mutableListOf() }.add(value)
                        ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE ->
                            emails.getOrPut(contactId) { mutableListOf() }.add(value)
                    }
                }
            }
        }

        val contacts = matches.map { (id, name) ->
            mapOf(
                "id" to id,
                "name" to name,
                "phones" to (phones[id] ?: emptyList<String>()),
                "emails" to (emails[id] ?: emptyList<String>()),
            )
        }

        return ToolResult.success(mapOf(
            "contacts" to contacts,
            "count" to contacts.size,
            "query" to query,
        ))
    }

    /** Adds whoever Android would show for a call from [query]: the same number with or without a country code. */
    private fun addPhoneLookup(query: String, digits: String, into: MutableMap<Long, String?>) {
        if (digits.length < MIN_LOOKUP_DIGITS) return
        val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(query.trim()))
        context.contentResolver.query(
            uri,
            arrayOf(ContactsContract.PhoneLookup.CONTACT_ID, ContactsContract.PhoneLookup.DISPLAY_NAME),
            null, null, null,
        )?.use { cursor ->
            while (cursor.moveToNext()) into[cursor.getLong(0)] = cursor.getString(1)
        }
    }

    /** Adds contacts with a number that has [digits] in it. Formatting is stored as typed, so the comparison happens here. */
    private fun addPhonesContaining(digits: String, into: MutableMap<Long, String?>) {
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY,
                ContactsContract.CommonDataKinds.Phone.NUMBER,
            ),
            null, null, null,
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val number = cursor.getString(2) ?: continue
                if (ContactsUtils.digits(number).contains(digits)) into[cursor.getLong(0)] = cursor.getString(1)
            }
        }
    }

    private fun addEmailsContaining(query: String, into: MutableMap<Long, String?>) {
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Email.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Email.CONTACT_ID,
                ContactsContract.CommonDataKinds.Email.DISPLAY_NAME_PRIMARY,
            ),
            "${ContactsContract.CommonDataKinds.Email.ADDRESS} LIKE ? ESCAPE '\\'",
            arrayOf("%${SqlLike.escape(query.trim())}%"),
            null,
        )?.use { cursor ->
            while (cursor.moveToNext()) into[cursor.getLong(0)] = cursor.getString(1)
        }
    }

    private companion object {
        /** `PhoneLookup` matches loosely from about this length; shorter queries are left to the digit comparison. */
        const val MIN_LOOKUP_DIGITS = 7
    }
}
