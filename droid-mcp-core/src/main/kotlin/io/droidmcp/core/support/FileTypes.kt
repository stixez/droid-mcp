package io.droidmcp.core.support

import java.net.URLConnection

/** MIME types from file names. */
object FileTypes {

    /**
     * The type [fileName]'s extension stands for, or null. `guessContentTypeFromName` alone takes a
     * `#` for the start of a URL fragment, so "Report #3.pdf" would have no extension.
     */
    fun guess(fileName: String): String? =
        runCatching { URLConnection.guessContentTypeFromName(fileName.replace('#', '_')) }.getOrNull()
}
