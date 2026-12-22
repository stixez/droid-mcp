package io.droidmcp.healthconnect

import android.app.ActivityManager
import android.content.Context
import android.health.connect.AggregateRecordsGroupedByPeriodResponse
import android.health.connect.AggregateRecordsRequest
import android.health.connect.HealthConnectException
import android.health.connect.HealthConnectManager
import android.health.connect.LocalTimeRangeFilter
import android.health.connect.ReadRecordsRequestUsingFilters
import android.health.connect.ReadRecordsResponse
import android.health.connect.datatypes.AggregationType
import android.health.connect.datatypes.Record
import android.health.connect.datatypes.SleepSessionRecord
import android.os.Build
import android.os.OutcomeReceiver
import androidx.annotation.RequiresApi
import io.droidmcp.core.PermissionHelper
import io.droidmcp.core.ToolResult
import kotlinx.coroutines.suspendCancellableCoroutine
import java.time.LocalDate
import java.time.Period
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** The platform's Health Connect API as suspend functions. Throws [HealthConnectException]. */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
internal class HealthReader(private val manager: HealthConnectManager) {

    private val direct = Executor { it.run() }

    /** [types] added up per day of [range]; days without data are missing or hold nulls. */
    suspend fun <T> perDay(range: DateRange, types: List<AggregationType<T>>): Map<LocalDate, AggregateRecordsGroupedByPeriodResponse<T>> {
        val request = AggregateRecordsRequest.Builder<T>(filter(range))
            .apply { types.forEach { addAggregationType(it) } }
            .build()
        val groups = await<List<AggregateRecordsGroupedByPeriodResponse<T>>> { receiver ->
            manager.aggregateGroupByPeriod(request, Period.ofDays(1), direct, receiver)
        }
        return groups.associateBy { it.startTime.toLocalDate() }
    }

    /** The newest [limit] records of [type] that begin in [range]. */
    suspend fun <T : Record> newest(type: Class<T>, range: DateRange, limit: Int): List<T> {
        val request = ReadRecordsRequestUsingFilters.Builder(type)
            .setTimeRangeFilter(filter(range))
            .setAscending(false)
            .setPageSize(limit)
            .build()
        return await<ReadRecordsResponse<T>> { receiver -> manager.readRecords(request, direct, receiver) }.records
    }

    /**
     * The newest [limit] nights that end in [range]. Health Connect goes by the start, which for most
     * nights is the day before, so this reads from a day earlier and drops the nights outside.
     */
    suspend fun nights(range: DateRange, limit: Int): List<SleepSessionRecord> =
        newest(SleepSessionRecord::class.java, range.copy(start = range.start.minusDays(1)), limit + NIGHTS_OUTSIDE)
            .filter { endsIn(range, it.endTime, it.endZoneOffset) }
            .take(limit)

    private fun filter(range: DateRange) = LocalTimeRangeFilter.Builder()
        .setStartTime(range.start.atStartOfDay())
        .setEndTime(range.end.plusDays(1).atStartOfDay())
        .build()

    private suspend fun <R : Any> await(call: (OutcomeReceiver<R, HealthConnectException>) -> Unit): R =
        suspendCancellableCoroutine { cont ->
            call(object : OutcomeReceiver<R, HealthConnectException> {
                override fun onResult(result: R) {
                    if (cont.isActive) cont.resume(result)
                }

                override fun onError(error: HealthConnectException) {
                    if (cont.isActive) cont.resumeWithException(error)
                }
            })
        }

    companion object {
        /** Extra nights to read, for those that begin on the last day and end after it. */
        private const val NIGHTS_OUTSIDE = 20

        /** Null when this phone has no Health Connect (a work profile, for example). */
        fun of(context: Context): HealthReader? =
            context.getSystemService(HealthConnectManager::class.java)?.let(::HealthReader)

        private fun mayReadInBackground(context: Context): Boolean =
            PermissionHelper.hasPermissions(context, listOf(HealthConnectTools.READ_IN_BACKGROUND))

        /**
         * An error when the app is in the background and may not read there, else null. Without this
         * check, single records come back empty instead of failing: Health Connect then shows an app
         * only what it wrote itself.
         */
        fun backgroundError(context: Context): ToolResult? {
            if (mayReadInBackground(context)) return null
            val process = ActivityManager.RunningAppProcessInfo().also(ActivityManager::getMyMemoryState)
            // A foreground service counts as being in use.
            return if (process.importance > ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE) refused() else null
        }

        private fun refused() = ToolResult.error(
            "health_access_refused",
            "Health Connect refused the read. Open the host app on the phone, or allow it to read health data in the background.",
        )

        /** What to tell the client about a failed read. */
        fun error(context: Context, e: Exception): ToolResult {
            val security = e is SecurityException || (e as? HealthConnectException)?.errorCode == HealthConnectException.ERROR_SECURITY
            return if (security && !mayReadInBackground(context)) refused() else ToolResult.error("Failed to read Health Connect: ${e.message}")
        }
    }
}
