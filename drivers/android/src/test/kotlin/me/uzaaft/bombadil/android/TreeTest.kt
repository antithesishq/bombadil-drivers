package me.uzaaft.bombadil.android

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.uzaaft.bombadil.helper.Tree
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TreeTest {
    private fun node(
        bounds: List<Int>,
        text: String = "",
        desc: String = "",
        resourceId: String = "",
        clickable: Boolean = false,
        children: List<Tree.Node> = emptyList(),
    ) = Tree.Node().also {
        it.className = "android.view.View"
        it.text = text
        it.desc = desc
        it.resourceId = resourceId
        it.clickable = clickable
        it.enabled = true
        it.left = bounds[0]; it.top = bounds[1]; it.right = bounds[2]; it.bottom = bounds[3]
        it.children = children.toMutableList()
    }

    /** An Interests-like list: rows, each with an identical "Follow" button, scrolled by [dy]. */
    private fun screen(dy: Int, vararg topics: String): Tree.Window {
        val rows = topics.mapIndexed { i, topic ->
            val top = 300 + 150 * i - dy
            node(
                listOf(0, top, 1080, top + 150), clickable = true,
                children = listOf(
                    node(listOf(40, top + 50, 600, top + 100), text = topic),
                    node(listOf(900, top + 20, 1040, top + 130), desc = "Follow", clickable = true),
                ),
            )
        }
        val list = node(listOf(0, 300, 1080, 2000), resourceId = "interests:topics", children = rows)
        // A layout-only wrapper and an empty node, both pruned.
        val root = node(listOf(0, 0, 1080, 2400), children = listOf(list, node(listOf(0, 0, 0, 0), text = "gone")))
        return Tree.Window().also {
            it.type = "application"
            it.packageName = "app"
            it.root = root
            it.right = 1080; it.bottom = 2400
        }
    }

    private fun state(window: Tree.Window): JsonObject {
        Tree.build(listOf(window))
        return Json.parseToJsonElement(Tree.json("app", "app.Main", "App", listOf(window))).jsonObject
    }

    private fun JsonObject.flatten(): List<JsonObject> {
        fun walk(nodes: JsonArray): List<JsonObject> =
            nodes.flatMap { listOf(it.jsonObject) + walk(it.jsonObject.getValue("children").jsonArray) }
        return getValue("windows").jsonArray.flatMap { walk(it.jsonObject.getValue("nodes").jsonArray) }
    }

    private fun JsonObject.str(key: String) = getValue(key).jsonPrimitive.content

    @Test
    fun prunesLabelsAndSerializes() {
        val state = state(screen(0, "Compose", "Games \"2\""))
        assertEquals("app", state.str("package"))
        val (list) = state.getValue("windows").jsonArray[0].jsonObject.getValue("nodes").jsonArray.map { it.jsonObject }
        assertEquals("interests:topics", list.str("resourceId"))
        assertEquals("View", list.str("class"))
        assertEquals("Compose Follow Games \"2\" Follow", list.str("label"))
        val labels = state.flatten().map { it.str("label") }
        assertEquals(listOf("Compose Follow Games \"2\" Follow", "Compose Follow", "Compose", "Follow", "Games \"2\" Follow", "Games \"2\"", "Follow"), labels)
    }

    @Test
    fun idsTellIdenticalButtonsApartAndSurviveScrollingAndOtherContent() {
        fun followIds(state: JsonObject) =
            state.flatten().filter { it.str("label") == "Follow" }.map { it.str("id") }

        val before = followIds(state(screen(0, "Compose", "Games")))
        assertEquals(2, before.toSet().size)
        // Scrolled, and with another row above: same ids for the same rows.
        val after = followIds(state(screen(400, "Accessibility", "Compose", "Games")))
        assertEquals(before, after.drop(1))
        assertNotEquals(after[0], after[1])
    }

    @Test
    fun numbersNodesThatLookAlike() {
        val window = screen(0, "Same", "Same")
        val ids = state(window).flatten().filter { it.str("label") == "Follow" }.map { it.str("id") }
        assertEquals(ids[0] + "-1", ids[1])
    }

    @Test
    fun prunePreservesVisibleChildrenUnderEmptyBoundsParent() {
        val visibleChild = node(listOf(20, 40, 200, 120), text = "Clipped child", clickable = true)
        val emptyParent = node(listOf(0, 0, 0, 0), text = "Hidden wrapper", children = listOf(visibleChild))
        val emptyLeaf = node(listOf(10, 10, 10, 10), text = "Zero area leaf")
        val root = node(listOf(0, 0, 1080, 2400), children = listOf(emptyParent, emptyLeaf))
        val window = Tree.Window().apply {
            type = "application"; packageName = "app"; this.root = root; right = 1080; bottom = 2400
        }
        val json = state(window)
        val labels = json.flatten().map { it.str("label") }
        assertEquals(listOf("Clipped child"), labels)
    }

    @Test
    fun keepsRangeSlidersExpandableScrollDirsAndSemanticFields() {
        val slider = Tree.Node().apply {
            className = "android.widget.SeekBar"
            enabled = true
            range = Tree.Range(0f, 100f, 42.5f)
            left = 40; top = 100; right = 900; bottom = 180
        }
        val nanSlider = Tree.Node().apply {
            className = "android.widget.SeekBar"
            enabled = true
            resourceId = "nan_slider"
            range = Tree.Range(0f, Float.POSITIVE_INFINITY, Float.NaN)
            left = 40; top = 200; right = 900; bottom = 280
        }
        val carousel = Tree.Node().apply {
            className = "androidx.recyclerview.widget.RecyclerView"
            enabled = true
            scrollable = true
            scrollDirs = listOf("left", "right")
            expandable = true
            stateDesc = "Expanded"
            left = 0; top = 300; right = 1080; bottom = 700
        }
        val passwordField = Tree.Node().apply {
            className = "android.widget.EditText"
            enabled = true; editable = true; password = true; inputType = 129
            hint = "Password"; error = "Too short"
            left = 40; top = 750; right = 1000; bottom = 850
        }
        val root = node(listOf(0, 0, 1080, 2400), children = listOf(slider, nanSlider, carousel, passwordField))
        val foreground = Tree.Window().apply {
            type = "application"; packageName = "app"; active = true; focused = true
            truncated = true; this.root = root; right = 1080; bottom = 2400
        }
        val background = Tree.Window().apply {
            type = "application"; packageName = "app"; active = false; focused = false
            occluded = true; right = 1080; bottom = 2400
        }
        Tree.build(listOf(foreground, background))
        val json = Json.parseToJsonElement(Tree.json("app", "app.Main", "App", listOf(foreground, background))).jsonObject

        assertEquals(JsonPrimitive(true), json["truncated"])
        val windows = json.getValue("windows").jsonArray
        assertEquals(JsonPrimitive(true), windows[0].jsonObject["truncated"])
        assertNull(windows[0].jsonObject["occluded"])
        assertEquals(JsonPrimitive(true), windows[1].jsonObject["occluded"])
        assertNull(windows[1].jsonObject["truncated"])

        val nodes = json.flatten()
        assertEquals(4, nodes.size, "range-only slider must not be pruned: $nodes")
        val sliderJson = nodes[0]
        assertEquals("SeekBar", sliderJson.str("class"))
        val rangeObj = sliderJson.getValue("range").jsonObject
        assertEquals(JsonPrimitive(0.0f), rangeObj["min"])
        assertEquals(JsonPrimitive(100.0f), rangeObj["max"])
        assertEquals(JsonPrimitive(42.5f), rangeObj["current"])

        assertNull(nodes[1]["range"], "non-finite range must be omitted from JSON")

        val carouselJson = nodes[2]
        assertEquals(JsonPrimitive(true), carouselJson["expandable"])
        assertEquals(JsonPrimitive("Expanded"), carouselJson["stateDesc"])
        assertEquals(listOf(JsonPrimitive("left"), JsonPrimitive("right")), carouselJson.getValue("scrollDirs").jsonArray.toList())

        val pwJson = nodes[3]
        assertEquals(JsonPrimitive("Password"), pwJson["hint"])
        assertEquals(JsonPrimitive("Too short"), pwJson["error"])
        assertEquals(JsonPrimitive(true), pwJson["password"])
        assertEquals(JsonPrimitive(129), pwJson["inputType"])
    }

    @Test
    fun editableNodeIdRemainsStableWhenTextChanges() {
        fun editId(typed: String): String {
            val edit = Tree.Node().apply {
                className = "android.widget.EditText"
                resourceId = "search:input"
                hint = "Search topics"
                text = typed
                editable = true; enabled = true; clickable = true
                left = 40; top = 100; right = 1000; bottom = 200
            }
            val window = Tree.Window().apply {
                type = "application"; packageName = "app"; root = edit; right = 1080; bottom = 2400
            }
            return state(window).flatten().single().str("id")
        }

        val idEmpty = editId("")
        val idTyped = editId("jetpack compose")
        val idReplaced = editId("android")
        assertEquals(idEmpty, idTyped)
        assertEquals(idEmpty, idReplaced)
        assertTrue(idEmpty.isNotEmpty())
    }

    @Test
    fun labelTruncationDoesNotSplitSurrogatePairs() {
        val text = "a".repeat(199) + "\uD83D\uDE80" + "z"
        val n = node(listOf(0, 0, 200, 100), text = text)
        val window = Tree.Window().apply {
            type = "application"; packageName = "app"; root = n; right = 1080; bottom = 2400
        }
        val label = state(window).flatten().single().str("label")
        assertEquals(199, label.length)
        assertTrue(!Character.isHighSurrogate(label.last()))
    }
}
