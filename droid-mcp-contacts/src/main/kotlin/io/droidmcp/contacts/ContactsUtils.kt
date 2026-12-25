package io.droidmcp.contacts

import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Phone

/** Pure validation and type-mapping helpers for the contacts write tools. */
internal object ContactsUtils {

    /** Accepted `phone_type` values, mapped to `Phone.TYPE_*` (same labels `read_contact` reports). */
    val PHONE_TYPES: Map<String, Int> = linkedMapOf(
        "mobile" to Phone.TYPE_MOBILE,
        "home" to Phone.TYPE_HOME,
        "work" to Phone.TYPE_WORK,
        "other" to Phone.TYPE_OTHER,
    )

    /** Accepted `email_type` values, mapped to `Email.TYPE_*` (same labels `read_contact` reports). */
    val EMAIL_TYPES: Map<String, Int> = linkedMapOf(
        "home" to Email.TYPE_HOME,
        "work" to Email.TYPE_WORK,
        "other" to Email.TYPE_OTHER,
    )

    // Leading +, digits and dialler punctuation (spaces, - ( ) . and the * # , ; pause/wait
    // characters). The digit count is checked separately so "((((" is rejected.
    private val phoneCharset = Regex("^\\+?[0-9\\s\\-().*#,;]+$")

    // What a search accepts as a number: the slash of "091/234-567" too.
    private val phoneQueryCharset = Regex("^\\+?[0-9\\s\\-().*#,;/]+$")

    // Deliberately loose: one @, no whitespace, a dot in the domain. The provider stores any string.
    private val emailShape = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")

    /** True if [input] looks like a dialable number: allowed characters and 3-20 digits. */
    fun isValidPhone(input: String): Boolean =
        phoneCharset.matches(input) && input.count { it.isDigit() } in 3..20

    /** True if [input] has the basic `local@domain.tld` shape. */
    fun isValidEmail(input: String): Boolean = emailShape.matches(input)

    /** Maps a case-insensitive type label via [types]; [default] when [input] is null, null when unknown. */
    fun resolveType(input: String?, types: Map<String, Int>, default: String): Int? =
        types[(input ?: default).trim().lowercase()]

    /** A positive id from a number or numeric string, else null. */
    fun parseId(value: Any?): Long? =
        ((value as? Number)?.toLong() ?: value?.toString()?.trim()?.toLongOrNull())?.takeIf { it > 0 }

    /**
     * Whether two phone numbers have the same digits, ignoring formatting and a leading `+`:
     * "+1 555-0100" matches "15550100" but not "5550100".
     */
    fun samePhone(a: String, b: String): Boolean {
        val digitsA = digits(a)
        val digitsB = digits(b)
        return digitsA.isNotEmpty() && digitsA == digitsB
    }

    private val birthdayShape = Regex("""^(\d{4}|-)-?(\d{2})-?(\d{2})(?:T.*)?$""")

    /**
     * The birthday to report when a contact has [known] and another row says [stored]: one with a year
     * wins, else the first. Written `YYYY-MM-DD`, or `--MM-DD` without a year, whichever of the ISO
     * forms the contact's account uses; anything else (some apps store free text) comes back unchanged.
     */
    fun birthday(known: String?, stored: String?): String? {
        if (stored == null) return known
        val date = birthdayShape.matchEntire(stored)?.destructured?.let { (year, month, day) -> "$year-$month-$day" } ?: stored
        return if (known == null || (known.startsWith("--") && date.first().isDigit())) date else known
    }

    /** Only the digits of [number]. */
    fun digits(number: String): String = number.filter { it.isDigit() }

    /**
     * The digits to look for when a search [query] reads as (part of) a phone number: only digits and
     * the punctuation numbers are written with, at least 3 digits. Null for anything else, so "Studio 54"
     * and "4you" stay name searches.
     */
    fun phoneQueryDigits(query: String): String? {
        if (!phoneQueryCharset.matches(query.trim())) return null
        return digits(query).takeIf { it.length >= 3 }
    }
}
