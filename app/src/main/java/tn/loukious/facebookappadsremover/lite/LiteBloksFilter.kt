package tn.loukious.facebookappadsremover.lite

/**
 * Cuts ads out of the lists Lite loads as Bloks component queries, such as the
 * Reels viewer, while they are still the raw server response.
 *
 * Every entry of such a list carries `templates`, one per item, and `children`,
 * the ids of the items to show. Lite skips ids it has no template for, so an ad
 * is dropped by taking out both, before any of its media is requested. The
 * entry itself stays, because the last one also says whether more will follow.
 *
 * Works on the text directly: everything that is kept stays byte for byte what
 * the server sent. Malformed input throws, and the caller then keeps the original.
 */
internal object LiteBloksFilter {
    class Result(val text: String, val removed: Int)

    /**
     * [text] without its ads, or null when there is nothing to remove.
     * [enabled] receives the app id of a list, null for a follow-up message.
     */
    fun filter(text: String, enabled: (String?) -> Boolean, isAd: (String) -> Boolean): Result? {
        val json = JsonText(text)
        val root = json.fields(json.start(0))
        val edits = ArrayList<Edit>()
        var removed = 0
        fun entry(at: Int) {
            val (span, result) = entry(json, at, isAd) ?: return
            edits += Edit(span, JsonText.quote(result.text))
            removed += result.removed
        }
        val responses = root["component_query_responses"]
        if (responses != null) {
            for (response in json.items(responses.first)) {
                val fields = json.fields(response.first)
                val appId = fields["metadata"]?.let { json.fields(it.first)["app_id"] }?.let(json::string)
                if (!enabled(appId)) continue
                val edges = fields["extensions"]?.let { json.fields(it.first)["edges"] } ?: continue
                for (edge in json.items(edges.first)) json.fields(edge.first)["node"]?.let { entry(it.first) }
            }
        } else if ("components" in root && enabled(null)) {
            entry(json.start(0))
        }
        return if (removed == 0) null else Result(json.edited(edits), removed)
    }

    /** The items sit in a string of their own, sometimes one object further down. */
    private fun entry(json: JsonText, at: Int, isAd: (String) -> Boolean): Pair<IntRange, Result>? {
        var span = json.fields(at)["components"] ?: return null
        if (json.isObject(span)) span = json.fields(span.first)["components"] ?: return null
        val items = json.string(span)?.takeIf { it.isNotEmpty() } ?: return null
        return items(items, isAd)?.let { span to it }
    }

    private fun items(text: String, isAd: (String) -> Boolean): Result? {
        val json = JsonText(text)
        val fields = json.fields(json.start(0))
        val templates = fields["templates"] ?: return null
        val children = fields["children"] ?: return null
        val shown = json.items(children.first)
        val shownIds = shown.mapNotNullTo(HashSet(), json::string)
        val ads = HashSet<String>()
        val kept = json.items(templates.first).filter { template ->
            val id = json.fields(template.first)["id"]?.let(json::string)
            val drop = id != null && id in shownIds && isAd(text.substring(template))
            if (drop) ads += id
            !drop
        }
        if (ads.isEmpty()) return null
        val left = shown.filter { json.string(it) !in ads }
        return Result(
            json.edited(listOf(Edit(templates, json.array(kept)), Edit(children, json.array(left)))),
            ads.size,
        )
    }

    private class Edit(val span: IntRange, val text: String)

    /** Finds the spans of JSON values without building objects from them. */
    private class JsonText(private val text: String) {
        fun start(from: Int): Int {
            var i = from
            while (text[i] == ' ' || text[i] == '\n' || text[i] == '\r' || text[i] == '\t') i++
            return i
        }

        fun isObject(span: IntRange) = text[span.first] == '{'

        fun fields(open: Int): Map<String, IntRange> {
            if (text[open] != '{') return emptyMap()
            val out = HashMap<String, IntRange>()
            var i = start(open + 1)
            while (text[i] != '}') {
                val name = i..end(i)
                i = start(name.last + 1)
                require(text[i] == ':') { "expected ':' at $i" }
                val from = start(i + 1)
                val value = from..end(from)
                string(name)?.let { out[it] = value }
                i = next(value.last + 1, '}')
            }
            return out
        }

        fun items(open: Int): List<IntRange> {
            if (text[open] != '[') return emptyList()
            val out = ArrayList<IntRange>()
            var i = start(open + 1)
            while (text[i] != ']') {
                out += i..end(i)
                i = next(out.last().last + 1, ']')
            }
            return out
        }

        private fun next(from: Int, close: Char): Int {
            val i = start(from)
            if (text[i] == close) return i
            require(text[i] == ',') { "expected ',' at $i" }
            return start(i + 1)
        }

        /** Index of the last character of the value that starts at [from]. */
        private fun end(from: Int): Int {
            var i = from
            when (text[from]) {
                '"' -> return stringEnd(from)
                '{', '[' -> {
                    var depth = 0
                    while (true) {
                        when (text[i]) {
                            '"' -> i = stringEnd(i)
                            '{', '[' -> depth++
                            '}', ']' -> if (--depth == 0) return i
                        }
                        i++
                    }
                }
                else -> {
                    while (i < text.length && text[i] !in ",}] \n\r\t") i++
                    require(i > from) { "expected a value at $from" }
                    return i - 1
                }
            }
        }

        private fun stringEnd(from: Int): Int {
            var i = from + 1
            while (text[i] != '"') i += if (text[i] == '\\') 2 else 1
            return i
        }

        /** The decoded string at [span], or null when it is another kind of value. */
        fun string(span: IntRange): String? {
            if (text[span.first] != '"') return null
            val out = StringBuilder(span.last - span.first)
            var i = span.first + 1
            while (i < span.last) {
                val c = text[i++]
                if (c != '\\') {
                    out.append(c)
                    continue
                }
                when (val escaped = text[i++]) {
                    'n' -> out.append('\n')
                    't' -> out.append('\t')
                    'r' -> out.append('\r')
                    'b' -> out.append('\b')
                    'f' -> out.append('\u000C')
                    'u' -> {
                        out.append(text.substring(i, i + 4).toInt(16).toChar())
                        i += 4
                    }
                    else -> out.append(escaped)
                }
            }
            return out.toString()
        }

        fun array(spans: List<IntRange>) = spans.joinToString(",", "[", "]") { text.substring(it) }

        fun edited(edits: List<Edit>): String {
            val out = StringBuilder(text.length)
            var from = 0
            for (edit in edits.sortedBy { it.span.first }) {
                out.append(text, from, edit.span.first).append(edit.text)
                from = edit.span.last + 1
            }
            return out.append(text, from, text.length).toString()
        }

        companion object {
            fun quote(value: String): String {
                val out = StringBuilder(value.length + value.length / 8 + 2).append('"')
                for (c in value) when {
                    c == '"' || c == '\\' -> out.append('\\').append(c)
                    c == '\n' -> out.append("\\n")
                    c < ' ' || c == '\u2028' || c == '\u2029' ->
                        out.append("\\u").append(c.code.toString(16).padStart(4, '0'))
                    else -> out.append(c)
                }
                return out.append('"').toString()
            }
        }
    }
}

/**
 * Tells whether a Bloks item is an ad, from what only ads carry: the actions
 * that open an advertiser's link, the ad fields of a video, or the ad label.
 *
 * [actionCodes] are the short codes of [ACTIONS] in the running Lite version.
 * The server writes an action as `(code, arguments)`; a string, a nested call or
 * a reference has to follow, so the same letters in a caption do not count.
 */
internal class LiteAdSignals(actionCodes: Collection<String>) {
    private val signals = listOf(
        Signal(
            Regex(
                "\\((?:" + (ACTIONS + actionCodes).joinToString("|", transform = Regex::escape) +
                    ")[\\s,]+[\\\\\"(#]",
                RegexOption.IGNORE_CASE,
            ),
        ),
        Signal(AD_FIELDS),
        Signal(LiteAdLabel.QUOTED),
    )

    /** Set once one of the signals matched most items, which means it no longer tells ads apart. */
    val distrusted: Boolean get() = signals.any { it.distrusted }

    // Every signal has to see every item, so no short cut here.
    fun isAd(item: String): Boolean = signals.map { it.matches(item) }.any { it }

    private class Signal(private val pattern: Regex) {
        private var seen = 0
        private var ads = 0

        @Volatile
        var distrusted = false
            private set

        fun matches(item: String): Boolean {
            if (distrusted) return false
            val ad = pattern.containsMatchIn(item)
            synchronized(this) {
                seen++
                if (ad) ads++
                if (seen >= MIN_SEEN && ads * 2 > seen) distrusted = true
            }
            return ad && !distrusted
        }
    }

    companion object {
        const val OPEN_LINK = "bk.action.fblite.ads.OpenUrlWithLaunchSource"
        val ACTIONS = listOf(OPEN_LINK, "bk.action.fblite.ads.OpenNativeWatchAndBrowse")
        private const val MIN_SEEN = 6

        /** `"is_ad": true` or a filled `"ad_id"`, at any depth of string escaping. */
        private val AD_FIELDS = Regex(
            "\"is_ad\\\\*\"\\s*:\\s*true|\"ad_id\\\\*\"\\s*:\\s*(?:\\\\*\")?[1-9][0-9]{4,}",
        )
    }
}
