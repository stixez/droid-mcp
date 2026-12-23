package io.droidmcp.accessibility

import com.google.common.truth.Truth.assertThat
import io.droidmcp.core.McpTool
import io.droidmcp.core.OutputSchema
import io.droidmcp.core.ToolParameter
import io.droidmcp.core.ToolRegistry
import io.droidmcp.core.ToolResult
import io.droidmcp.core.support.ScreenChangeSupport
import io.mockk.mockk
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

class ScreenChangesTest {

    private fun element(text: String?, y: Int = 100, can: List<String> = listOf("click"), state: List<String> = emptyList()) =
        ScreenElement(text, null, null, "Button", 50, y, can, state)

    private fun screen(vararg elements: ScreenElement, pkg: String = "app", window: Int = 1) = ScreenSnapshot(pkg, window, elements.toList())

    private fun diff(before: ScreenSnapshot?, after: ScreenSnapshot?, settled: Boolean = true): Map<String, Any?> {
        val map = ScreenDiff(before, after, settled).toMap()
        // Every diff must match what the tools declare.
        val schema = OutputSchema.obj { ScreenChangeSupport.field(this) }
        assertThat(OutputSchema.violations(schema, mapOf("screen" to map))).isEmpty()
        return map
    }

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.texts() = (this["elements"] as List<Map<String, Any?>>).map { it["text"] }

    @Test
    fun `nothing changed`() {
        val map = diff(screen(element("A")), screen(element("A")))
        assertThat(map["changed"]).isEqualTo(false)
        assertThat(map.texts()).isEmpty()
        assertThat(map["gone"]).isEqualTo(emptyList<String>())
    }

    @Test
    fun `same window lists only what's new, changed or gone`() {
        val map = diff(
            screen(element("Title", 10), element("Wi-Fi", 20), element("Loading", 30)),
            screen(element("Title", 10), element("Wi-Fi", 20, state = listOf("checked")), element("Home network", 30)),
        )
        assertThat(map["changed"]).isEqualTo(true)
        assertThat(map["new_window"]).isEqualTo(false)
        assertThat(map.texts()).containsExactly("Wi-Fi", "Home network").inOrder()
        assertThat(map["gone"]).isEqualTo(listOf("Loading"))
    }

    @Test
    fun `an element that only moved is listed at its new place and not as gone`() {
        val map = diff(screen(element("A", 100)), screen(element("A", 40)))
        assertThat(map.texts()).containsExactly("A")
        assertThat(map["gone"]).isEqualTo(emptyList<String>())
    }

    @Test
    fun `repeats are counted`() {
        val map = diff(screen(element("Row")), screen(element("Row"), element("Row")))
        assertThat(map.texts()).containsExactly("Row")
    }

    @Test
    fun `another window returns the whole screen`() {
        val map = diff(screen(element("A")), screen(element("A"), element("B"), window = 2))
        assertThat(map["new_window"]).isEqualTo(true)
        assertThat(map.texts()).containsExactly("A", "B")
        assertThat(map["gone"]).isEqualTo(emptyList<String>())
    }

    @Test
    fun `unreadable before or after still fits the schema`() {
        assertThat(diff(null, screen(element("A")))["new_window"]).isEqualTo(true)
        assertThat(diff(screen(element("A")), null, settled = false)["package_name"]).isNull()
        assertThat(diff(null, null, settled = false)["changed"]).isEqualTo(false)
    }

    @Test
    fun `a long screen is cut and says so`() {
        val map = diff(screen(), screen(*Array(ScreenDiff.MAX_ELEMENTS + 1) { element("$it", it) }))
        assertThat(map["truncated"]).isEqualTo(true)
        assertThat(map.texts()).hasSize(ScreenDiff.MAX_ELEMENTS)
    }

    private suspend fun TestScope.settle(before: ScreenSnapshot?, vararg reads: ScreenSnapshot?): Pair<ScreenSnapshot?, Boolean> {
        var i = 0
        return ScreenChanges.settle(before, { currentTime }) { reads[minOf(i++, reads.size - 1)] }
    }

    @Test
    fun `settles once the reads agree after a change`() = runTest {
        val (after, settled) = settle(screen(element("A")), screen(element("B")), screen(element("B")), screen(element("C")))
        assertThat(after).isEqualTo(screen(element("C")))
        assertThat(settled).isTrue()
        assertThat(currentTime).isAtMost(600)
    }

    @Test
    fun `a focus that moved isn't yet the result of a tap`() = runTest {
        val focused = screen(element("Search", state = listOf("focused")))
        val (after, _) = settle(screen(element("Search")), focused, focused, focused, focused, screen(element("Results"), window = 2))
        assertThat(after!!.windowId).isEqualTo(2)
    }

    @Test
    fun `typing a password is a change, and stays hidden`() {
        fun field(text: String) = element(null, can = listOf("edit"), state = listOf("password")).copy(hidden = text.hashCode())
        val map = diff(screen(field("")), screen(field("hunter2")))
        assertThat(map["changed"]).isEqualTo(true)
        assertThat(map["elements"]).isEqualTo(listOf(mapOf(
            "text" to null, "class" to "Button", "center" to listOf(50, 100), "can" to listOf("edit"), "state" to listOf("password"),
        )))
    }

    @Test
    fun `an unchanged screen gets time to react`() = runTest {
        val (after, settled) = settle(screen(element("A")), screen(element("A")))
        assertThat(after).isEqualTo(screen(element("A")))
        assertThat(settled).isTrue()
        assertThat(currentTime).isAtLeast(800)
    }

    @Test
    fun `a screen that keeps moving is returned after the limit`() = runTest {
        var n = 0
        val (after, settled) = ScreenChanges.settle(screen(), { currentTime }) { screen(element("${n++}")) }
        assertThat(after).isNotNull()
        assertThat(settled).isFalse()
        assertThat(currentTime).isAtMost(3_100)
    }

    @Test
    fun `slow reads count towards the limit`() = runTest {
        var n = 0
        var readMs = 0L
        ScreenChanges.settle(screen(), { currentTime + readMs }) { readMs += 400; screen(element("${n++}")) }
        assertThat(currentTime + readMs).isAtMost(3_600)
    }

    @Test
    fun `without query_screen the action isn't done at all`() = runTest {
        var acted = false
        val acting = object : McpTool {
            override val name = "acting"
            override val description = "acts"
            override val parameters = emptyList<ToolParameter>()
            override suspend fun execute(params: Map<String, Any>) = ScreenChanges.around(params) {
                acted = true
                ToolResult.success(emptyMap())
            }
        }
        val registry = ToolRegistry().apply { register(acting); register(QueryScreenTool(mockk())) }
        registry.setToolEnabled("query_screen", false)
        val refused = registry.executeTool("acting", mapOf("return_changes" to true))
        assertThat(refused.errorMessage).contains("query_screen")
        assertThat(acted).isFalse()
        assertThat(registry.executeTool("acting", emptyMap()).isSuccess).isTrue()
        assertThat(acted).isTrue()
    }

    @Test
    fun `other modules can use it only while the service runs`() {
        assertThat(ScreenChangeSupport.observer).isNull()
        val service = mockk<DroidMcpAccessibilityService>()
        AccessibilityServiceHolder.set(service)
        assertThat(ScreenChangeSupport.observer).isEqualTo(ScreenChanges)
        AccessibilityServiceHolder.clear(mockk())
        assertThat(ScreenChangeSupport.observer).isEqualTo(ScreenChanges)
        AccessibilityServiceHolder.clear(service)
        assertThat(ScreenChangeSupport.observer).isNull()
    }

    @Test
    fun `every acting tool offers it, and declares its result`() {
        val acting = AccessibilityTools.all(mockk(relaxed = true)).filter { it.annotations.destructiveHint && it.name != "scroll_to_find" }
        assertThat(acting.map { it.name }).containsExactly(
            "click_node", "long_click_node", "set_node_text", "scroll_node", "gesture", "global_action", "tap", "long_press", "find_and_tap",
        )
        acting.forEach { tool ->
            assertThat(tool.parameters.map { it.name }).contains("return_changes")
            assertThat((tool.outputSchema!!["properties"] as Map<*, *>).keys).contains("screen")
        }
    }
}
