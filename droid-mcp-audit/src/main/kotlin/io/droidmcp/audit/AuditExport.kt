package io.droidmcp.audit

import io.droidmcp.core.ToolCallAudit
import java.time.Instant

/** Writes audited calls out for sharing: the JSON [RoomAuditSink.exportJson] produces, or CSV for a spreadsheet. */
object AuditExport {

    /**
     * A JSON array with one object per call: `timestamp` (epoch millis), `tool_name`,
     * `client_label`, `arguments_json` (the arguments as a JSON string), `success`,
     * `error_message` and `duration_ms`.
     */
    fun json(rows: List<ToolCallAudit>): String = rows.joinToString(",", "[", "]") { row ->
        buildString {
            append("{\"timestamp\":").append(row.timestamp)
            append(",\"tool_name\":").append(quote(row.toolName))
            append(",\"client_label\":").append(quote(row.clientLabel))
            append(",\"arguments_json\":").append(quote(row.argumentsJson))
            append(",\"success\":").append(row.success)
            append(",\"error_message\":").append(quote(row.errorMessage))
            append(",\"duration_ms\":").append(row.durationMs)
            append('}')
        }
    }

    /**
     * CSV (RFC 4180, CRLF line ends) with a header row: `time` (ISO-8601 UTC), `tool`, `client`,
     * `success`, `duration_ms`, `error`, `arguments`. A text cell that a spreadsheet would read as a
     * formula (starting with `=`, `+`, `-`, `@`, tab or carriage return) gets a leading `'`, since
     * arguments and errors come from the calling client.
     */
    fun csv(rows: List<ToolCallAudit>): String = buildString {
        append("time,tool,client,success,duration_ms,error,arguments\r\n")
        rows.forEach { row ->
            listOf(
                Instant.ofEpochMilli(row.timestamp).toString(),
                cell(row.toolName),
                cell(row.clientLabel),
                row.success.toString(),
                row.durationMs.toString(),
                cell(row.errorMessage),
                cell(row.argumentsJson),
            ).joinTo(this, ",")
            append("\r\n")
        }
    }

    private fun cell(text: String?): String {
        if (text == null) return ""
        val safe = if (text.isNotEmpty() && text[0] in FORMULA_STARTS) "'$text" else text
        return if (safe.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"${safe.replace("\"", "\"\"")}\"" else safe
    }

    private const val FORMULA_STARTS = "=+-@\t\r"

    private fun quote(text: String?): String {
        if (text == null) return "null"
        val out = StringBuilder(text.length + 2).append('"')
        text.forEach { c ->
            when (c) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                else -> if (c < ' ' || c == ' ' || c == ' ') out.append("\\u%04x".format(c.code)) else out.append(c)
            }
        }
        return out.append('"').toString()
    }
}
