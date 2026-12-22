package tn.loukious.facebookappadsremover.lite

import android.util.SparseArray
import io.github.libxposed.api.XposedInterface
import tn.loukious.facebookappadsremover.core.L
import java.lang.reflect.Modifier

/** What a text has to say for the row or list item around it to be hidden. */
internal class LiteTextMatch(
    private val ads: Boolean,
    private val reels: Boolean,
    private val stories: Boolean,
    private val ai: Boolean,
    private val keywords: List<String>,
) {
    val isEmpty get() = !ads && !reels && !stories && !ai && keywords.isEmpty()

    fun text(text: String): Boolean =
        ads && LiteAdLabel.matches(text) || reels && LiteRowMarks.isReels(text) ||
            stories && LiteRowMarks.isStories(text) || ai && LiteRowMarks.isAiContent(text) ||
            keywords.isNotEmpty() && LiteRowMarks.hasKeyword(text, keywords)

    /**
     * A value from inside a Bloks payload. Internal names such as `stories` are
     * written in lower case there, headings are not.
     */
    fun value(value: String): Boolean {
        val first = value.firstOrNull { !it.isWhitespace() } ?: return false
        if (first == '(' || first == '{' || first == '[' || first in 'a'..'z' && ' ' !in value) return false
        return text(value)
    }

    /** A whole Bloks payload, which Lite keeps in one field of the row it is drawn in. */
    fun payload(json: String): Boolean =
        ads && LiteAdSignals.AD_FIELDS.containsMatchIn(json) ||
            reels && LiteRowMarks.isReels(json) || LitePayload.anyValue(json, ::value)
}

/** Reads the texts of a Bloks payload without parsing all of it. */
internal object LitePayload {
    private const val MARK = "\"bloks_payload\""
    private const val DEPTH = 3

    fun isPayload(text: String) = text.length > 40 && text.trimStart().startsWith("{") &&
        (MARK in text || "\"tree\"" in text)

    /** True when a string value matches, also one inside a string that holds JSON or a script. */
    fun anyValue(json: String, wanted: (String) -> Boolean): Boolean = scan(json, wanted, DEPTH)

    private fun scan(text: String, wanted: (String) -> Boolean, depth: Int): Boolean {
        var i = text.indexOf('"')
        while (i >= 0) {
            var end = i + 1
            var escaped = false
            while (end < text.length && text[end] != '"') {
                if (text[end] == '\\') { escaped = true; end++ }
                end++
            }
            if (end >= text.length) return false
            var next = end + 1
            while (next < text.length && text[next].isWhitespace()) next++
            val isKey = next < text.length && text[next] == ':'
            if (!isKey && end > i + 1) {
                val raw = text.substring(i + 1, end)
                val value = if (escaped) unescape(raw) else raw
                if (wanted(value) || depth > 0 && '"' in value && scan(value, wanted, depth - 1)) return true
            }
            i = text.indexOf('"', end + 1)
        }
        return false
    }

    private fun unescape(raw: String): String {
        val out = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i++]
            if (c != '\\' || i == raw.length) { out.append(c); continue }
            when (val e = raw[i++]) {
                'n' -> out.append('\n')
                't', 'r', 'b', 'f' -> out.append(' ')
                'u' -> {
                    val code = if (i + 4 <= raw.length) raw.substring(i, i + 4).toIntOrNull(16) else null
                    if (code != null) { out.append(code.toChar()); i += 4 }
                }
                else -> out.append(e)
            }
        }
        return out.toString()
    }
}

/**
 * Takes hidden items out of the lists of Lite's newer screens. All of them, whole
 * screens and units inside older ones, pass through [RESULT] before they are drawn.
 */
internal object LiteBloksTree {
    private const val TAG = "FBAR.LiteTree"
    private const val RESULT = "com.instagram.common.bloks.BloksParseResult"

    /** Bloks numbers: the list component, and the property with the content of a component. */
    private const val LIST = 13317
    private const val CHILDREN = 32
    private const val MAX_DEPTH = 60

    /** A tile or a menu entry is smaller than a post or a tray. */
    private const val POST_NODES = 10

    fun install(module: XposedInterface, loader: ClassLoader) {
        val result = Class.forName(RESULT, false, loader)
        val node = result.getDeclaredField("mUnboundModel").type
        val access = Access(node)
        // Every other constructor ends in the one with four parameters.
        val create = result.declaredConstructors.single { it.parameterCount == 4 && it.parameterTypes[0] == node }
        module.hook(create).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                runCatching {
                    val removed = access.prune(chain.args[0], LiteFeedRules.current(guard = false))
                    if (removed > 0) L.i(TAG, "took $removed item(s) out of a list")
                    LiteRecorder.hid(removed)
                }.onFailure { L.w(TAG, "list items not checked", it) }
                return chain.proceed()
            }
        })
        L.i(TAG, "newer screens filter installed")
    }

    internal class Access(private val node: Class<*>) {
        private val fields = node.declaredFields.filter { !Modifier.isStatic(it.modifiers) }.onEach { it.isAccessible = true }
        private val values = fields.single { it.type == SparseArray::class.java }
        private val type = node.getDeclaredConstructor(Int::class.javaPrimitiveType).apply { isAccessible = true }
            .newInstance(LIST).let { sample ->
                fields.single { it.type == Int::class.javaPrimitiveType && Modifier.isFinal(it.modifiers) && it.getInt(sample) == LIST }
            }

        fun prune(root: Any?, rules: LiteFeedRules): Int {
            val match = LiteTextMatch(
                rules.sponsored, "FB_SHORTS" in rules.categories, "FB_STORIES" in rules.categories,
                rules.aiContent, rules.keywords,
            )
            if (root == null || match.isEmpty && !LiteRecorder.erasing) return 0
            return walk(root, match, 0)
        }

        private fun walk(target: Any, match: LiteTextMatch, depth: Int): Int {
            if (depth > MAX_DEPTH) return 0
            val properties = values.get(target) as SparseArray<*>
            var removed = 0
            if (type.getInt(target) == LIST) {
                val items = properties.get(CHILDREN) as? List<*>
                if (items != null && items.size > 1) {
                    val kept = items.filterNot { it != null && node.isInstance(it) && isHidden(it, match) }
                    if (kept.size < items.size) {
                        @Suppress("UNCHECKED_CAST")
                        (properties as SparseArray<Any>).put(CHILDREN, ArrayList(kept))
                        removed += items.size - kept.size
                    }
                }
            }
            for (i in 0 until properties.size()) each(properties.valueAt(i)) { removed += walk(it, match, depth + 1) }
            return removed
        }

        private inline fun each(value: Any?, action: (Any) -> Unit) {
            if (value is List<*>) { for (item in value) if (item != null && node.isInstance(item)) action(item) }
            else if (value != null && node.isInstance(value)) action(value)
        }

        private fun isHidden(item: Any, match: LiteTextMatch): Boolean =
            LiteRecorder.erasing || count(item, POST_NODES, 0) >= POST_NODES && has(item, match, 0)

        private fun count(target: Any, limit: Int, depth: Int): Int {
            var total = 1
            val properties = values.get(target) as SparseArray<*>
            if (depth < MAX_DEPTH) for (i in 0 until properties.size()) {
                each(properties.valueAt(i)) { if (total < limit) total += count(it, limit - total, depth + 1) }
            }
            return total
        }

        private fun has(target: Any, match: LiteTextMatch, depth: Int): Boolean {
            if (depth > MAX_DEPTH) return false
            val properties = values.get(target) as SparseArray<*>
            for (i in 0 until properties.size()) {
                val value = properties.valueAt(i)
                if (value is String && match.value(value)) return true
                each(value) { if (has(it, match, depth + 1)) return true }
            }
            return false
        }
    }
}
