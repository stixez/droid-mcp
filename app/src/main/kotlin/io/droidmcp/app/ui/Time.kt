package io.droidmcp.app.ui

import android.text.format.DateUtils
import io.droidmcp.app.R
import io.droidmcp.app.ui.text.Strings

/** "just now" under a minute (instead of "0 minutes ago"), else "5 minutes ago", "yesterday"... */
fun relativeTime(millis: Long, now: Long = System.currentTimeMillis()): String =
    if (now - millis < DateUtils.MINUTE_IN_MILLIS) Strings.get(R.string.common_just_now)
    else DateUtils.getRelativeTimeSpanString(millis, now, DateUtils.MINUTE_IN_MILLIS).toString()
