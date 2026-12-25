package io.droidmcp.contacts

import android.content.Context
import android.provider.ContactsContract
import io.droidmcp.core.*

/**
 * Reads full details for one contact identified by `contact_id` (accepts a number or numeric
 * string) via `ContactsContract`, aggregating name, phones, emails, postal addresses, companies, birthday and note.
 * Requires `READ_CONTACTS`; returns an error if the id is missing/non-numeric or no contact
 * matches. Output: `id`, `name`, `phones` (list of {number, type}), `emails` (list of
 * {address, type}), `addresses` (list of formatted-address strings),
 * `organizations` (list of {company, title}), `birthday` (as stored, see [ContactsUtils.birthday])
 * and `note`. Phone/email `type`
 * is mapped to home/mobile/work/other.
 */
class ReadContactTool(private val context: Context) : McpTool {

    override val name = "read_contact"
    override val description = "Get one contact's full details by id: name, phone numbers and emails with their labels, postal addresses, company and job title, birthday and note."
    override val parameters = listOf(
        ToolParameter("contact_id", "The contact ID", ParameterType.INTEGER, required = true),
    )
    override val annotations = ToolAnnotations(readOnlyHint = true, idempotentHint = true)
    override val outputSchema = OutputSchema.obj {
        integer("id")
        string("name")
        array("phones") {
            string("number")
            string("type")
        }
        array("emails") {
            string("address")
            string("type")
        }
        arrayOf("addresses", OutputSchema.string())
        array("organizations") {
            string("company", nullable = true)
            string("title", "Job title", nullable = true)
        }
        string("birthday", "YYYY-MM-DD, or --MM-DD when the year isn't known", nullable = true)
        string("note", nullable = true)
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        val contactId = (params["contact_id"] as? Number)?.toLong()
            ?: params["contact_id"]?.toString()?.toLongOrNull()
            ?: return ToolResult.error("contact_id is required and must be a number")

        val projection = arrayOf(
            ContactsContract.Contacts._ID,
            ContactsContract.Contacts.DISPLAY_NAME_PRIMARY,
        )

        val contact = context.contentResolver.query(
            ContactsContract.Contacts.CONTENT_URI,
            projection,
            "${ContactsContract.Contacts._ID} = ?",
            arrayOf(contactId.toString()),
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                cursor.getString(cursor.getColumnIndexOrThrow(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY))
            } else null
        } ?: return ToolResult.error("Contact not found with ID: $contactId")

        val phones = getPhoneNumbers(contactId)
        val emails = getEmails(contactId)
        val addresses = getAddresses(contactId)
        val more = getMore(contactId)

        return ToolResult.success(mapOf(
            "id" to contactId,
            "name" to contact,
            "phones" to phones,
            "emails" to emails,
            "addresses" to addresses,
            "organizations" to more.organizations,
            "birthday" to more.birthday,
            "note" to more.notes.joinToString("\n").ifEmpty { null },
        ))
    }

    /** Returns the contact's phone numbers as {number, type} maps (type: home/mobile/work/other). */
    private fun getPhoneNumbers(contactId: Long): List<Map<String, String>> {
        val phones = mutableListOf<Map<String, String>>()
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Phone.NUMBER,
                ContactsContract.CommonDataKinds.Phone.TYPE,
            ),
            "${ContactsContract.CommonDataKinds.Phone.CONTACT_ID} = ?",
            arrayOf(contactId.toString()),
            null
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val number = cursor.getString(0) ?: continue
                val type = when (cursor.getInt(1)) {
                    ContactsContract.CommonDataKinds.Phone.TYPE_HOME -> "home"
                    ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE -> "mobile"
                    ContactsContract.CommonDataKinds.Phone.TYPE_WORK -> "work"
                    else -> "other"
                }
                phones.add(mapOf("number" to number, "type" to type))
            }
        }
        return phones
    }

    /** Returns the contact's email addresses as {address, type} maps (type: home/work/other). */
    private fun getEmails(contactId: Long): List<Map<String, String>> {
        val emails = mutableListOf<Map<String, String>>()
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Email.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Email.ADDRESS,
                ContactsContract.CommonDataKinds.Email.TYPE,
            ),
            "${ContactsContract.CommonDataKinds.Email.CONTACT_ID} = ?",
            arrayOf(contactId.toString()),
            null
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val address = cursor.getString(0) ?: continue
                val type = when (cursor.getInt(1)) {
                    ContactsContract.CommonDataKinds.Email.TYPE_HOME -> "home"
                    ContactsContract.CommonDataKinds.Email.TYPE_WORK -> "work"
                    else -> "other"
                }
                emails.add(mapOf("address" to address, "type" to type))
            }
        }
        return emails
    }

    private class More {
        val organizations = mutableListOf<Map<String, String?>>()
        var birthday: String? = null
        val notes = mutableListOf<String>()
    }

    /** Company, birthday and note. A contact merged from several accounts can have each more than once. */
    private fun getMore(contactId: Long): More {
        val more = More()
        context.contentResolver.query(
            ContactsContract.Data.CONTENT_URI,
            arrayOf(
                ContactsContract.Data.MIMETYPE,
                // Organization.COMPANY, Event.START_DATE and Note.NOTE.
                ContactsContract.Data.DATA1,
                // Event.TYPE.
                ContactsContract.Data.DATA2,
                // Organization.TITLE.
                ContactsContract.Data.DATA4,
            ),
            "${ContactsContract.Data.CONTACT_ID} = ? AND ${ContactsContract.Data.MIMETYPE} IN (?, ?, ?)",
            arrayOf(
                contactId.toString(),
                ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE,
                ContactsContract.CommonDataKinds.Event.CONTENT_ITEM_TYPE,
                ContactsContract.CommonDataKinds.Note.CONTENT_ITEM_TYPE,
            ),
            null,
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val value = cursor.getString(1)?.trim()?.ifEmpty { null }
                when (cursor.getString(0)) {
                    ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE -> {
                        val organization = mapOf("company" to value, "title" to cursor.getString(3)?.trim()?.ifEmpty { null })
                        if (organization.values.any { it != null } && organization !in more.organizations) more.organizations += organization
                    }
                    ContactsContract.CommonDataKinds.Event.CONTENT_ITEM_TYPE ->
                        if (cursor.getInt(2) == ContactsContract.CommonDataKinds.Event.TYPE_BIRTHDAY) {
                            more.birthday = ContactsUtils.birthday(more.birthday, value)
                        }
                    ContactsContract.CommonDataKinds.Note.CONTENT_ITEM_TYPE ->
                        if (value != null && value !in more.notes) more.notes += value
                }
            }
        }
        return more
    }

    /** Returns the contact's postal addresses as formatted-address strings. */
    private fun getAddresses(contactId: Long): List<String> {
        val addresses = mutableListOf<String>()
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.StructuredPostal.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.StructuredPostal.FORMATTED_ADDRESS),
            "${ContactsContract.CommonDataKinds.StructuredPostal.CONTACT_ID} = ?",
            arrayOf(contactId.toString()),
            null
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                cursor.getString(0)?.let { addresses.add(it) }
            }
        }
        return addresses
    }
}
