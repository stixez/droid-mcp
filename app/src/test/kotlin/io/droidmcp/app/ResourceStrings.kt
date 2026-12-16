package io.droidmcp.app

import io.droidmcp.app.ui.text.StringSource
import org.w3c.dom.Element
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

/**
 * The app's English text for unit tests, read from `src/main/res/values` the way Android reads it,
 * so tests assert what users see. Registered in `META-INF/services`; [io.droidmcp.app.ui.text.Strings]
 * finds it when no Context installed one.
 */
class ResourceStrings : StringSource {

    override fun get(id: Int, args: Array<out Any>): String {
        val text = strings[names.getValue(id)] ?: error("No string ${names[id]} in res/values")
        return if (args.isEmpty()) text else String.format(Locale.US, text, *args)
    }

    override fun plural(id: Int, count: Int, args: Array<out Any>): String {
        val forms = plurals[pluralNames.getValue(id)] ?: error("No plurals ${pluralNames[id]} in res/values")
        val text = forms[if (count == 1) "one" else "other"] ?: forms.getValue("other")
        return if (args.isEmpty()) text else String.format(Locale.US, text, *args)
    }

    private companion object {
        val names: Map<Int, String> = ids("string")
        val pluralNames: Map<Int, String> = ids("plurals")
        val strings = mutableMapOf<String, String>()
        val plurals = mutableMapOf<String, Map<String, String>>()

        init {
            val dir = listOf(File("src/main/res/values"), File("app/src/main/res/values")).first { it.isDirectory }
            val factory = DocumentBuilderFactory.newInstance()
            dir.listFiles { f -> f.name.endsWith(".xml") }!!.forEach { file ->
                val root = factory.newDocumentBuilder().parse(file).documentElement
                val nodes = root.childNodes
                for (i in 0 until nodes.length) {
                    val e = nodes.item(i) as? Element ?: continue
                    when (e.tagName) {
                        "string" -> strings[e.getAttribute("name")] = unescape(e.textContent)
                        "plurals" -> {
                            val items = e.getElementsByTagName("item")
                            plurals[e.getAttribute("name")] = (0 until items.length).associate {
                                val item = items.item(it) as Element
                                item.getAttribute("quantity") to unescape(item.textContent)
                            }
                        }
                    }
                }
            }
        }

        fun ids(type: String): Map<Int, String> =
            Class.forName("io.droidmcp.app.R\$$type").fields.associate { it.getInt(null) to it.name }

        /** Android's rules: whitespace runs collapse outside double quotes, quotes vanish, backslash escapes. */
        fun unescape(raw: String): String {
            val out = StringBuilder()
            var quoted = false
            var space = false
            var i = 0
            while (i < raw.length) {
                val c = raw[i]
                when {
                    c == '\\' && i + 1 < raw.length -> {
                        val next = raw[++i]
                        out.append(
                            when (next) {
                                'n' -> '\n'
                                't' -> '\t'
                                'u' -> raw.substring(i + 1, i + 5).toInt(16).toChar().also { i += 4 }
                                else -> next
                            },
                        )
                        space = false
                    }
                    c == '"' -> quoted = !quoted
                    c.isWhitespace() && !quoted -> {
                        if (!space) out.append(' ')
                        space = true
                    }
                    else -> {
                        out.append(c)
                        space = false
                    }
                }
                i++
            }
            return out.toString().trim()
        }
    }
}
