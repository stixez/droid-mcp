package io.droidmcp.core

import io.droidmcp.core.support.CompletionSupport
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.time.temporal.ChronoUnit

/**
 * Ready-made prompts built on the standard tool modules. Add them with
 * [DroidMcp.Builder.addBuiltInPrompts]. Each one is listed only while the tools it names are
 * registered and enabled (see [McpPrompt.requiredTools]), so hosts can add all of them safely.
 */
object BuiltInPrompts {

    fun all(): List<McpPrompt> = listOf(DailyBriefing, WhatDidIMiss, TriageNotifications, MessageContact, DeviceHealthCheck)

    /** Today's (or a given day's) calendar, notifications and messages, summarised. */
    object DailyBriefing : McpPrompt {
        override val name = "daily_briefing"
        override val title = "Daily briefing"
        override val description = "Summarise a day: calendar events, unread notifications and recent messages."
        override val arguments = listOf(
            PromptArgument("date", "Day to brief on, as yyyy-MM-dd. Defaults to today."),
        )
        override val requiredTools = setOf("read_calendar")

        override suspend fun render(arguments: Map<String, String>): PromptResult {
            val date = arguments["date"]?.takeIf { it.isNotBlank() }?.let(::parseDate) ?: LocalDate.now()
            return PromptResult(
                description = "Briefing for $date",
                messages = listOf(
                    PromptMessage(
                        PromptMessage.Role.USER,
                        """
                        Give me a short briefing for $date.
                        1. Call read_calendar with start_date "$date" and list the events in time order, flagging overlaps.
                        2. If list_notifications is available, call it with limit 50 and group what needs my attention by app.
                        3. If read_messages is available, call it with since "$date" and mention anything that looks like it needs a reply.
                        Keep it under 15 lines and lead with the most time-sensitive item.
                        """.trimIndent(),
                    ),
                ),
            )
        }

        /** Dates around today ([CompletionSupport.upcomingDates]). */
        override suspend fun complete(argument: String, value: String, context: CompletionContext): List<String> =
            if (argument == "date") CompletionSupport.upcomingDates(value) else emptyList()
    }

    /** Notifications (dismissed ones too, with the history on), missed calls and messages since some time. */
    object WhatDidIMiss : McpPrompt {
        override val name = "what_did_i_miss"
        override val title = "What did I miss?"
        override val description = "Catch up on notifications, missed calls and messages since you last looked at the phone."
        override val arguments = listOf(
            PromptArgument("since", "When you last looked, as HH:mm (the last time it was that late) or yyyy-MM-dd HH:mm. Defaults to $DEFAULT_HOURS hours ago."),
        )
        override val requiredTools = setOf("list_notifications")

        override suspend fun render(arguments: Map<String, String>): PromptResult {
            val now = LocalDateTime.now().truncatedTo(ChronoUnit.MINUTES)
            val since = arguments["since"]?.takeIf { it.isNotBlank() }?.let { parseSince(it.trim(), now) } ?: now.minusHours(DEFAULT_HOURS)
            val time = since.format(DATE_TIME)
            val millis = since.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            val tooFarBack = if (since < now.minusHours(HISTORY_HOURS)) " Mention that ones I dismissed more than $HISTORY_HOURS hours ago are missing." else ""
            return PromptResult(
                description = "Missed since $time",
                messages = listOf(
                    PromptMessage(
                        PromptMessage.Role.USER,
                        """
                        Tell me what I missed on this phone since $time, its local time ($millis in epoch milliseconds).
                        1. Call list_notifications with limit 100 for what is still showing. If list_notification_history is available, call it with limit 100 too:
                           it has the ones I already dismissed. If it isn't, or the history is off, mention that dismissed ones are missing.$tooFarBack
                           If has_more is true and the oldest one returned is newer than $millis, one busy app may be hiding the rest: call it again
                           with package_name for the other apps you saw, and mention that some older notifications may be missing.
                           Skip those with posted_at below $millis.
                        2. If read_call_log is available, call it with type "missed" and limit 20.
                        3. If read_messages is available, call it with box "inbox", since "${since.toLocalDate()}" and limit 50.
                        Leave out calls and messages from before $time, and mention only once what shows up in more than one place.
                        Lead with people who are waiting for an answer, then anything with a deadline, then the rest in one line per app. Skip ads.
                        Don't reply to, call or dismiss anything unless I ask.
                        """.trimIndent(),
                    ),
                ),
            )
        }

        /** [value] as a moment before [now]; a time alone is the last time it was that late, maybe yesterday. */
        internal fun parseSince(value: String, now: LocalDateTime): LocalDateTime {
            val since = try {
                if (value.length <= TIME_LENGTH) {
                    val today = now.toLocalDate().atTime(LocalTime.parse(value.padStart(TIME_LENGTH, '0')))
                    if (today > now) today.minusDays(1) else today
                } else {
                    LocalDateTime.parse(value, DATE_TIME)
                }
            } catch (e: DateTimeParseException) {
                throw IllegalArgumentException("since must be HH:mm or yyyy-MM-dd HH:mm, got '$value'")
            }
            require(since <= now) { "since must be in the past, got '$value'" }
            return since
        }

        private const val DEFAULT_HOURS = 8L

        /** How long `NotificationHistory` keeps them. */
        private const val HISTORY_HOURS = 24L

        /** `HH:mm`. */
        private const val TIME_LENGTH = 5

        // Strict, or 31 February would quietly become the 28th.
        private val DATE_TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm").withResolverStyle(ResolverStyle.STRICT)
    }

    /** Sort active notifications into act-now / later / ignore. */
    object TriageNotifications : McpPrompt {
        override val name = "triage_notifications"
        override val title = "Triage notifications"
        override val description = "Sort the current notifications into act now, later and safe to ignore."
        override val requiredTools = setOf("list_notifications")

        override suspend fun render(arguments: Map<String, String>): PromptResult = PromptResult(
            listOf(
                PromptMessage(
                    PromptMessage.Role.USER,
                    """
                    Call list_notifications with limit 100, then sort every notification into three groups:
                    "Act now", "Later" and "Safe to ignore". Give each a one-line reason.
                    Don't dismiss or reply to anything unless I ask.
                    """.trimIndent(),
                ),
            ),
        )
    }

    /** Find a contact and draft (not send) a text to them. */
    object MessageContact : McpPrompt {
        override val name = "message_contact"
        override val title = "Message a contact"
        override val description = "Look up a contact and draft a text message to them, sending only after confirmation."
        override val arguments = listOf(
            PromptArgument("contact", "Name (or part of it) of the person to message.", required = true),
            PromptArgument("intent", "What the message should say or achieve.", required = true),
        )
        override val requiredTools = setOf("search_contacts", "send_message")

        override suspend fun render(arguments: Map<String, String>): PromptResult {
            val contact = arguments.getValue("contact")
            val intent = arguments.getValue("intent")
            return PromptResult(
                listOf(
                    PromptMessage(
                        PromptMessage.Role.USER,
                        """
                        I want to text "$contact". The message should: $intent
                        1. Call search_contacts with query "$contact". If several people match, ask me which one.
                        2. Draft the message and show it to me with the number it will go to.
                        3. Only after I confirm, call send_message with that number and the final text.
                        """.trimIndent(),
                    ),
                ),
            )
        }

        /** Contact names matching what was typed, via `search_contacts`. */
        override suspend fun complete(argument: String, value: String, context: CompletionContext): List<String> {
            if (argument != "contact" || value.isBlank()) return emptyList()
            val typed = value.trim()
            val result = context.callTool("search_contacts", mapOf("query" to typed, "limit" to 10))
            val contacts = result?.data?.get("contacts") as? List<*> ?: return emptyList()
            // It also finds people by number and email address, who don't belong under a typed name.
            return contacts.mapNotNull { (it as? Map<*, *>)?.get("name") as? String }.filter { it.contains(typed, ignoreCase = true) }.distinct()
        }
    }

    /** Battery, storage and connectivity in one report. */
    object DeviceHealthCheck : McpPrompt {
        override val name = "device_health_check"
        override val title = "Device health check"
        override val description = "Report battery, storage and connectivity, and suggest fixes for anything off."
        override val requiredTools = setOf("get_battery_info", "get_storage_info", "get_connectivity")

        override suspend fun render(arguments: Map<String, String>): PromptResult = PromptResult(
            listOf(
                PromptMessage(
                    PromptMessage.Role.USER,
                    """
                    Check this phone's health: call get_battery_info, get_storage_info and get_connectivity.
                    Report each in one line, then list concrete suggestions for anything that looks wrong
                    (battery under 20% or hot, storage over 90% full, no network).
                    """.trimIndent(),
                ),
            ),
        )
    }

    private fun parseDate(value: String): LocalDate = try {
        LocalDate.parse(value)
    } catch (e: DateTimeParseException) {
        throw IllegalArgumentException("date must be yyyy-MM-dd, got '$value'")
    }
}
