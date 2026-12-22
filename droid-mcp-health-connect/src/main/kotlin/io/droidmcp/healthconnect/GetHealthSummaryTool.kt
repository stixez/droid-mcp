package io.droidmcp.healthconnect

import android.content.Context
import android.health.connect.datatypes.DistanceRecord
import android.health.connect.datatypes.ExerciseSessionRecord
import android.health.connect.datatypes.HeartRateRecord
import android.health.connect.datatypes.SleepSessionRecord
import android.health.connect.datatypes.StepsRecord
import android.health.connect.datatypes.WeightRecord
import android.os.Build
import androidx.annotation.RequiresApi
import io.droidmcp.core.McpTool
import io.droidmcp.core.OutputSchema
import io.droidmcp.core.ParameterType
import io.droidmcp.core.ToolAnnotations
import io.droidmcp.core.ToolParameter
import io.droidmcp.core.ToolResult
import kotlinx.coroutines.CancellationException
import java.math.RoundingMode
import java.time.LocalDate

/**
 * Totals per day from Health Connect, which merges overlapping data from several apps so steps
 * counted by both a phone and a watch aren't added twice. Needs Android 14.
 *
 * Each kind of data is read only if its permission is granted; the others are listed in
 * `not_allowed`, so a missing number can be told apart from a day without data. Output: `days`,
 * oldest first, each with `date` and the keys that have data. `incomplete_before` marks days that
 * Health Connect may have left out because access to older data isn't allowed.
 */
class GetHealthSummaryTool(private val context: Context) : McpTool {

    override val name = "get_health_summary"
    override val description = "Get daily totals from Health Connect: steps, distance, sleep, exercise, heart rate and weight. Days run from midnight to midnight, so a night's sleep is split over two; for whole nights or single workouts use read_health_records."
    override val parameters = listOf(
        ToolParameter("start_date", "First day, YYYY-MM-DD (default: end_date)", ParameterType.STRING),
        ToolParameter("end_date", "Last day, YYYY-MM-DD (default: today). At most 31 days in all.", ParameterType.STRING),
    )
    override val annotations = ToolAnnotations(readOnlyHint = true, idempotentHint = true)
    override val outputSchema = OutputSchema.obj {
        array("days", "One entry per day, oldest first. A key is left out when there is no data.") {
            string("date")
            integer("steps", optional = true)
            number("distance_km", optional = true)
            integer("sleep_minutes", optional = true)
            integer("exercise_minutes", optional = true)
            integer("heart_rate_avg", optional = true)
            integer("heart_rate_min", optional = true)
            integer("heart_rate_max", optional = true)
            number("weight_kg", optional = true)
        }
        arrayOf("not_allowed", OutputSchema.string(), "Kinds of data the user hasn't given access to")
        string(
            "incomplete_before",
            "Set when the user hasn't allowed older data: entries from before this day may be missing, so don't read them as zero",
            optional = true,
        )
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        val range = DateRange.parse(params, defaultDays = 1, maxDays = MAX_DAYS).getOrElse { return ToolResult.error(it.message ?: "Invalid dates") }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return ToolResult.error(NEEDS_ANDROID_14)
        if (!HealthConnectTools.hasPermissions(context)) return ToolResult.error(NO_ACCESS)
        HealthReader.backgroundError(context)?.let { return it }
        val reader = HealthReader.of(context) ?: return ToolResult.error(UNAVAILABLE)
        return try {
            summary(reader, range)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            HealthReader.error(context, e)
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private suspend fun summary(reader: HealthReader, range: DateRange): ToolResult {
        val days = generateSequence(range.start) { it.plusDays(1) }.takeWhile { !it.isAfter(range.end) }
            .associateWith { linkedMapOf<String, Any?>("date" to it.toString()) }
        fun put(day: LocalDate, key: String, value: Any?) {
            if (value != null) days[day]?.put(key, value)
        }
        val granted = HealthPermission.entries.filter { it.isGranted(context) }
        for (kind in granted) {
            when (kind) {
                HealthPermission.Steps -> reader.perDay(range, listOf(StepsRecord.STEPS_COUNT_TOTAL))
                    .forEach { (day, r) -> put(day, "steps", r.get(StepsRecord.STEPS_COUNT_TOTAL)) }
                HealthPermission.Distance -> reader.perDay(range, listOf(DistanceRecord.DISTANCE_TOTAL))
                    .forEach { (day, r) -> put(day, "distance_km", r.get(DistanceRecord.DISTANCE_TOTAL)?.let { rounded(it.inMeters / 1_000, 2) }) }
                HealthPermission.Sleep -> reader.perDay(range, listOf(SleepSessionRecord.SLEEP_DURATION_TOTAL))
                    .forEach { (day, r) -> put(day, "sleep_minutes", r.get(SleepSessionRecord.SLEEP_DURATION_TOTAL)?.let { it / 60_000 }) }
                HealthPermission.Exercise -> reader.perDay(range, listOf(ExerciseSessionRecord.EXERCISE_DURATION_TOTAL))
                    .forEach { (day, r) -> put(day, "exercise_minutes", r.get(ExerciseSessionRecord.EXERCISE_DURATION_TOTAL)?.let { it / 60_000 }) }
                HealthPermission.HeartRate ->
                    reader.perDay(range, listOf(HeartRateRecord.BPM_AVG, HeartRateRecord.BPM_MIN, HeartRateRecord.BPM_MAX)).forEach { (day, r) ->
                        put(day, "heart_rate_avg", r.get(HeartRateRecord.BPM_AVG))
                        put(day, "heart_rate_min", r.get(HeartRateRecord.BPM_MIN))
                        put(day, "heart_rate_max", r.get(HeartRateRecord.BPM_MAX))
                    }
                HealthPermission.Weight -> reader.perDay(range, listOf(WeightRecord.WEIGHT_AVG))
                    .forEach { (day, r) -> put(day, "weight_kg", r.get(WeightRecord.WEIGHT_AVG)?.let { rounded(it.inGrams / 1_000, 1) }) }
            }
        }
        return ToolResult.success(buildMap {
            put("days", days.values.toList())
            put("not_allowed", (HealthPermission.entries - granted.toSet()).map { it.key })
            range.incompleteBefore(HealthConnectTools.mayReadHistory(context))?.let { put("incomplete_before", it.toString()) }
        })
    }

    private companion object {
        const val MAX_DAYS = 31L
    }
}

internal const val NEEDS_ANDROID_14 = "Health Connect tools need Android 14 or later"
internal const val NO_ACCESS = "No access to health data. The user must allow it in the host app."
internal const val UNAVAILABLE = "Health Connect isn't available on this phone"

internal fun rounded(value: Double, decimals: Int): Double =
    value.toBigDecimal().setScale(decimals, RoundingMode.HALF_UP).toDouble()
