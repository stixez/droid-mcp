package io.droidmcp.healthconnect

import android.content.Context
import android.health.connect.datatypes.ExerciseSessionRecord
import android.health.connect.datatypes.ExerciseSessionType
import android.health.connect.datatypes.HeartRateRecord
import android.health.connect.datatypes.InstantRecord
import android.health.connect.datatypes.IntervalRecord
import android.health.connect.datatypes.Record
import android.health.connect.datatypes.SleepSessionRecord
import android.health.connect.datatypes.SleepSessionRecord.StageType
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
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * Single entries from Health Connect, newest first: nights of sleep with their stages, workouts,
 * heart-rate series, weigh-ins or step entries. Needs Android 14 and the permission for the chosen
 * `type`.
 *
 * Several apps can save the same thing (a watch and a phone both counting steps), so entries can
 * overlap and shouldn't be added up; [GetHealthSummaryTool] gives totals. `source` is the package of
 * the app that saved the entry. Entries are picked by the day they begin, nights of sleep by the day
 * they end, so last night is found under today. Times are local to where the entry was recorded.
 */
class ReadHealthRecordsTool(private val context: Context) : McpTool {

    override val name = "read_health_records"
    override val description = "List single entries from Health Connect, newest first: nights of sleep with stages, workouts, heart rate, weigh-ins or steps. Entries from different apps can overlap, so don't add them up; for daily totals use get_health_summary."
    override val parameters = listOf(
        ToolParameter("type", "Kind of entry", ParameterType.STRING, required = true, enumValues = TYPES.keys.toList()),
        ToolParameter("start_date", "First day, YYYY-MM-DD (default: 6 days before end_date). A night of sleep counts for the day it ends.", ParameterType.STRING),
        ToolParameter("end_date", "Last day, YYYY-MM-DD (default: today)", ParameterType.STRING),
        ToolParameter("limit", "Max entries (1-100, default 20)", ParameterType.INTEGER, minimum = 1.0, maximum = 100.0),
    )
    override val annotations = ToolAnnotations(readOnlyHint = true, idempotentHint = true)
    override val outputSchema = OutputSchema.obj {
        string("type")
        integer("count")
        array("records") {
            string("start", "Local time, YYYY-MM-DD HH:mm")
            string("end", "Left out for weight", optional = true)
            integer("minutes", "Length; left out for weight", optional = true)
            string("title", "Name given to a night or workout", optional = true)
            string("notes", optional = true)
            string("exercise", "Kind of workout, e.g. running", optional = true)
            obj("stage_minutes", "Minutes per sleep stage, for apps that record stages", optional = true) {
                integer("deep", optional = true)
                integer("light", optional = true)
                integer("rem", optional = true)
                integer("sleeping", "Asleep, stage not known", optional = true)
                integer("awake", optional = true)
            }
            integer("bpm_avg", optional = true)
            integer("bpm_min", optional = true)
            integer("bpm_max", optional = true)
            number("kg", optional = true)
            integer("steps", optional = true)
            string("source", "App that saved it")
        }
        string(
            "incomplete_before",
            "Set when the user hasn't allowed older data: entries from before this day may be missing, so don't read them as zero",
            optional = true,
        )
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        val type = params["type"]?.toString()?.trim()?.lowercase() ?: return ToolResult.error("type is required")
        val permission = TYPES[type] ?: return ToolResult.error("type must be one of: ${TYPES.keys.joinToString()}")
        val range = DateRange.parse(params, defaultDays = 7, maxDays = MAX_DAYS).getOrElse { return ToolResult.error(it.message ?: "Invalid dates") }
        val limit = (params["limit"] as? Number)?.toInt()?.coerceIn(1, 100) ?: 20
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return ToolResult.error(NEEDS_ANDROID_14)
        if (!permission.isGranted(context)) return ToolResult.error("No access to $type data. The user must allow it in the host app.")
        HealthReader.backgroundError(context)?.let { return it }
        val reader = HealthReader.of(context) ?: return ToolResult.error(UNAVAILABLE)
        return try {
            val records = when (permission) {
                HealthPermission.Sleep -> reader.nights(range, limit).map { sleep(it) }
                HealthPermission.Exercise -> reader.newest(ExerciseSessionRecord::class.java, range, limit).map { exercise(it) }
                HealthPermission.HeartRate -> reader.newest(HeartRateRecord::class.java, range, limit).map { heartRate(it) }
                HealthPermission.Weight -> reader.newest(WeightRecord::class.java, range, limit).map { weight(it) }
                HealthPermission.Steps -> reader.newest(StepsRecord::class.java, range, limit).map { r -> times(r) + ("steps" to r.count) + source(r) }
                HealthPermission.Distance -> emptyList() // not offered as a type
            }
            ToolResult.success(buildMap {
                put("type", type)
                put("count", records.size)
                put("records", records)
                range.incompleteBefore(HealthConnectTools.mayReadHistory(context))?.let { put("incomplete_before", it.toString()) }
            })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            HealthReader.error(context, e)
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun sleep(r: SleepSessionRecord): Map<String, Any?> = buildMap {
        putAll(times(r))
        r.title?.let { put("title", it.toString()) }
        r.notes?.let { put("notes", it.toString()) }
        val stages = r.stages.mapNotNull { stage -> stageName(stage.type)?.let { it to Duration.between(stage.startTime, stage.endTime) } }
        if (stages.isNotEmpty()) put("stage_minutes", minutesByStage(stages))
        putAll(source(r))
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun exercise(r: ExerciseSessionRecord): Map<String, Any?> = buildMap {
        putAll(times(r))
        put("exercise", ExerciseNames.byType[r.exerciseType] ?: "other")
        r.title?.let { put("title", it.toString()) }
        r.notes?.let { put("notes", it.toString()) }
        putAll(source(r))
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun heartRate(r: HeartRateRecord): Map<String, Any?> = buildMap {
        putAll(times(r))
        val bpm = r.samples.map { it.beatsPerMinute }
        if (bpm.isNotEmpty()) {
            put("bpm_avg", Math.round(bpm.average()))
            put("bpm_min", bpm.min())
            put("bpm_max", bpm.max())
        }
        putAll(source(r))
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun weight(r: WeightRecord): Map<String, Any?> = instant(r) + ("kg" to rounded(r.weight.inGrams / 1_000, 1)) + source(r)

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun times(r: IntervalRecord): Map<String, Any?> = mapOf(
        "start" to local(r.startTime, r.startZoneOffset),
        "end" to local(r.endTime, r.endZoneOffset),
        "minutes" to Duration.between(r.startTime, r.endTime).toMinutes(),
    )

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun instant(r: InstantRecord): Map<String, Any?> = mapOf("start" to local(r.time, r.zoneOffset))

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun source(r: Record): Map<String, Any?> = mapOf("source" to r.metadata.dataOrigin.packageName.orEmpty())

    private fun local(at: Instant, offset: ZoneOffset?): String = TIME.format(at.atZone(offset ?: ZoneId.systemDefault()))

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun stageName(type: Int): String? = when (type) {
        StageType.STAGE_TYPE_SLEEPING_DEEP -> "deep"
        StageType.STAGE_TYPE_SLEEPING_LIGHT -> "light"
        StageType.STAGE_TYPE_SLEEPING_REM -> "rem"
        StageType.STAGE_TYPE_SLEEPING -> "sleeping"
        StageType.STAGE_TYPE_AWAKE, StageType.STAGE_TYPE_AWAKE_IN_BED, StageType.STAGE_TYPE_AWAKE_OUT_OF_BED -> "awake"
        else -> null
    }

    internal companion object {
        /** Values of `type`. Distance has only totals. */
        val TYPES: Map<String, HealthPermission> =
            (HealthPermission.entries - HealthPermission.Distance).associateBy { it.key }

        private const val MAX_DAYS = 366L
        private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

        /** Adds up the time per stage, rounding only the sums. */
        fun minutesByStage(stages: List<Pair<String, Duration>>): Map<String, Long> =
            stages.groupBy({ it.first }, { it.second })
                .mapValues { (_, times) -> Math.round(times.sumOf { it.toMillis() } / 60_000.0) }
    }
}

/** Android's exercise constants by value: `EXERCISE_SESSION_TYPE_RUNNING` is `running`. */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
private object ExerciseNames {
    private const val PREFIX = "EXERCISE_SESSION_TYPE_"

    val byType: Map<Int, String> = ExerciseSessionType::class.java.fields
        .filter { it.name.startsWith(PREFIX) && it.type == Int::class.javaPrimitiveType }
        .associate { it.getInt(null) to it.name.removePrefix(PREFIX).lowercase() }
}
