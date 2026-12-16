package io.droidmcp.app.ui.text

import android.content.Context
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import java.util.ServiceLoader

/** Looks up the app's text resources; the app installs one from its context, unit tests their own. */
interface StringSource {
    fun get(@StringRes id: Int, args: Array<out Any>): String
    fun plural(@PluralsRes id: Int, count: Int, args: Array<out Any>): String
}

/**
 * Translated text for code outside Compose: ViewModels, contracts, notifications. Composables use
 * `stringResource` instead. Read text when it's shown, not once at start-up, so a language change
 * in the system's per-app settings applies without restarting the process.
 */
object Strings {

    @Volatile private var source: StringSource? = null

    fun install(context: Context) {
        val app = context.applicationContext
        source = object : StringSource {
            override fun get(id: Int, args: Array<out Any>) =
                if (args.isEmpty()) app.getString(id) else app.getString(id, *args)

            override fun plural(id: Int, count: Int, args: Array<out Any>) =
                if (args.isEmpty()) app.resources.getQuantityString(id, count) else app.resources.getQuantityString(id, count, *args)
        }
    }

    fun get(@StringRes id: Int, vararg args: Any): String = source().get(id, args)

    /** [count] picks the plural form; pass it again in [args] when the text shows it. */
    fun plural(@PluralsRes id: Int, count: Int, vararg args: Any): String = source().plural(id, count, args)

    // Unit tests have no Context: they register a source that reads res/values (META-INF/services).
    private fun source(): StringSource = source
        ?: ServiceLoader.load(StringSource::class.java).firstOrNull()?.also { source = it }
        ?: error("Strings.install(context) wasn't called")
}
