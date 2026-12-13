package me.uzaaft.bombadil.helper

/** Prunes, labels, assigns stable FNV-1a IDs to, and serializes accessibility trees. Pure Kotlin (JVM-testable). */
object Tree {
    data class Range(val min: Float, val max: Float, val current: Float)

    class Node {
        var resourceId = ""; var className = ""; var text = ""; var desc = ""
        var hint = ""; var error = ""; var stateDesc = ""
        var clickable = false; var longClickable = false; var scrollable = false; var enabled = false
        var checkable = false; var checked = false; var selected = false; var focused = false; var editable = false
        var password = false; var inputType = 0; var expandable = false
        var scrollDirs: List<String> = emptyList()
        var range: Range? = null
        var left = 0; var top = 0; var right = 0; var bottom = 0
        var children: MutableList<Node> = ArrayList()
        var handle: Any? = null
        internal var label = ""; internal var id = ""
        internal val isEmpty get() = right <= left || bottom <= top
        internal val informative
            get() = resourceId.isNotEmpty() || text.isNotEmpty() || desc.isNotEmpty() ||
                hint.isNotEmpty() || error.isNotEmpty() || stateDesc.isNotEmpty() ||
                clickable || longClickable || scrollable || checkable || selected || focused || editable ||
                expandable || range != null || scrollDirs.isNotEmpty()
    }

    class Window {
        var type = ""; var packageName = ""; var title = ""
        var active = false; var focused = false; var layer = 0
        var occluded = false; var truncated = false
        var left = 0; var top = 0; var right = 0; var bottom = 0
        var root: Node? = null
        internal var nodes: List<Node> = ArrayList()
    }

    private fun prune(node: Node): List<Node> {
        val children = ArrayList<Node>()
        for (child in node.children) children.addAll(prune(child))
        if (node.isEmpty) return children
        return if (node.informative) { node.children = children; listOf(node) } else children
    }

    private fun safeTake(s: String, limit: Int): String {
        if (s.length <= limit) return s
        val end = if (limit > 0 && Character.isHighSurrogate(s[limit - 1])) limit - 1 else limit
        return s.substring(0, end)
    }

    private fun label(node: Node): String {
        val parts = node.children.map(::label).filter(String::isNotEmpty)
        node.label = safeTake(node.text.ifEmpty { node.desc.ifEmpty { parts.joinToString(" ") } }, 200)
        return node.label
    }

    fun build(windows: List<Window>): Map<String, Node> {
        val byId = HashMap<String, Node>()
        val seen = HashMap<String, Int>()
        for (window in windows) {
            window.nodes = window.root?.let(::prune) ?: emptyList()
            for (node in window.nodes) {
                label(node)
                assignIds(node, "${window.type}\u0000${window.packageName}", "", "", seen, byId)
            }
        }
        return byId
    }

    private fun assignIds(
        node: Node, windowKey: String, taggedAncestor: String, clickableAncestor: String,
        seen: MutableMap<String, Int>, byId: MutableMap<String, Node>,
    ) {
        val idLabel = if (node.editable) node.desc.ifEmpty { node.hint } else node.label
        val key = "$windowKey\u0000$taggedAncestor\u0000${node.resourceId}\u0000${node.className}\u0000$idLabel\u0000$clickableAncestor"
        val hash = "%08x".format(fnv1a(key))
        val n = seen[hash] ?: 0
        seen[hash] = n + 1
        node.id = if (n == 0) hash else "$hash-$n"
        byId[node.id] = node
        val tagged = node.resourceId.ifEmpty { taggedAncestor }
        val clickable = if (node.clickable) idLabel else clickableAncestor
        for (child in node.children) assignIds(child, windowKey, tagged, clickable, seen, byId)
    }

    private fun fnv1a(s: String): Int {
        var h = 0x811c9dc5.toInt()
        for (c in s) { h = (h xor c.code) * 0x01000193 }
        return h
    }

    fun json(packageName: String?, activity: String?, focus: String?, windows: List<Window>): String =
        StringBuilder(16_384).apply {
            append("{\"package\":"); string(this, packageName)
            append(",\"activity\":"); string(this, activity)
            append(",\"focus\":"); string(this, focus)
            if (windows.any { it.truncated }) append(",\"truncated\":true")
            append(",\"windows\":[")
            windows.forEachIndexed { i, w ->
                if (i > 0) append(',')
                append("{\"type\":"); string(this, w.type)
                append(",\"package\":"); string(this, w.packageName)
                append(",\"title\":"); string(this, w.title)
                append(",\"active\":").append(w.active).append(",\"focused\":").append(w.focused).append(",\"layer\":").append(w.layer)
                if (w.occluded) append(",\"occluded\":true")
                if (w.truncated) append(",\"truncated\":true")
                bounds(this, w.left, w.top, w.right, w.bottom)
                append(",\"nodes\":"); nodes(this, w.nodes)
                append('}')
            }
            append("]}")
        }.toString()

    private fun nodes(out: StringBuilder, nodes: List<Node>) {
        out.append('[')
        nodes.forEachIndexed { i, n ->
            if (i > 0) out.append(',')
            out.append("{\"id\":"); string(out, n.id)
            out.append(",\"resourceId\":"); string(out, n.resourceId)
            out.append(",\"class\":"); string(out, n.className.substringAfterLast('.'))
            out.append(",\"text\":"); string(out, n.text)
            out.append(",\"desc\":"); string(out, n.desc)
            out.append(",\"label\":"); string(out, n.label)
            out.append(",\"clickable\":").append(n.clickable).append(",\"longClickable\":").append(n.longClickable)
                .append(",\"scrollable\":").append(n.scrollable).append(",\"enabled\":").append(n.enabled)
                .append(",\"checkable\":").append(n.checkable).append(",\"checked\":").append(n.checked)
                .append(",\"selected\":").append(n.selected).append(",\"focused\":").append(n.focused)
                .append(",\"editable\":").append(n.editable)
            if (n.hint.isNotEmpty()) { out.append(",\"hint\":"); string(out, n.hint) }
            if (n.error.isNotEmpty()) { out.append(",\"error\":"); string(out, n.error) }
            if (n.stateDesc.isNotEmpty()) { out.append(",\"stateDesc\":"); string(out, n.stateDesc) }
            if (n.password) out.append(",\"password\":true")
            if (n.inputType != 0) out.append(",\"inputType\":").append(n.inputType)
            if (n.expandable) out.append(",\"expandable\":true")
            if (n.scrollDirs.isNotEmpty()) {
                out.append(",\"scrollDirs\":[")
                n.scrollDirs.forEachIndexed { j, d -> if (j > 0) out.append(','); string(out, d) }
                out.append(']')
            }
            n.range?.let { r ->
                if (r.min.isFinite() && r.max.isFinite() && r.current.isFinite()) {
                    out.append(",\"range\":{\"min\":").append(r.min)
                        .append(",\"max\":").append(r.max)
                        .append(",\"current\":").append(r.current).append('}')
                }
            }
            bounds(out, n.left, n.top, n.right, n.bottom)
            out.append(",\"children\":"); nodes(out, n.children)
            out.append('}')
        }
        out.append(']')
    }

    private fun bounds(out: StringBuilder, l: Int, t: Int, r: Int, b: Int) {
        out.append(",\"bounds\":[").append(l).append(',').append(t).append(',').append(r).append(',').append(b).append(']')
    }

    private fun string(out: StringBuilder, s: String?) {
        if (s == null) { out.append("null"); return }
        out.append('"')
        for (c in s) when (c) {
            '"' -> out.append("\\\"")
            '\\' -> out.append("\\\\")
            '\n' -> out.append("\\n")
            '\r' -> out.append("\\r")
            '\t' -> out.append("\\t")
            else -> if (c.code < 0x20) out.append("\\u%04x".format(c.code)) else out.append(c)
        }
        out.append('"')
    }
}
