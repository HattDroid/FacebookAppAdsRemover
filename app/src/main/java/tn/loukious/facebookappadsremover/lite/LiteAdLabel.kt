package tn.loukious.facebookappadsremover.lite

import java.lang.reflect.Field
import java.lang.reflect.Modifier

/** The "Sponsored" label Facebook prints on an ad, in the languages it uses. */
internal object LiteAdLabel {
    private val LABELS = setOf(
        "sponsored", "publicidad", "sponsorisé", "gesponsert", "anzeige", "sponsorizzato",
        "patrocinado", "gesponsord", "sponsorlu", "bersponsor", "disponsori", "được tài trợ",
        "sponsorowane", "sponsorizat", "реклама", "प्रायोजित", "ได้รับการสนับสนุน", "χορηγούμενη",
        "sponzorováno", "sponzorované", "hirdetés", "sponsrad", "sponsoreret", "sponset",
        "sponsoroitu", "may sponsor", "広告", "광고", "赞助内容", "贊助", "ממומן", "ditaja",
        "স্পনসর্ড", "স্পনসর করা", "sponzorirano", "спонсорирано", "спонзорисано",
        "مُموَّل", "ممول", "إعلان مُموَّل", "حمایت‌شده",
    )
    private val LONGEST = LABELS.maxOf { it.length }

    /** True for the label alone or followed by a separator, not for a sentence with the word. */
    fun matches(text: String): Boolean {
        val from = text.indexOfFirst { it.isLetter() }
        // Icons and invisible marks may come first, words may not.
        if (from < 0 || from > 4) return false
        val end = text.indexOfAny(SEPARATORS, from).let { if (it < 0) text.length else it }
        if (end - from > LONGEST + 4) return false
        val label = text.substring(from, end).trim { it.isWhitespace() || it.category == CharCategory.FORMAT }
        return label.lowercase() in LABELS
    }

    private val SEPARATORS = charArrayOf('·', '•', '∙', '⋅', '|', '\n')

    /** The same label as a complete string inside a Bloks item, at any depth of escaping. */
    val QUOTED = Regex(
        "\"\\s*(?:" + LABELS.joinToString("|", transform = Regex::escape) + ")\\s*[·•]?\\s*\\\\*\"",
        RegexOption.IGNORE_CASE,
    )
}

/** Lite writes styles into its texts: a backslash, a code and the values of that code. */
internal object LiteText {
    fun plain(text: String): String {
        if ('\\' !in text) return text
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c != '\\' || i == text.length - 1) {
                out.append(c)
            } else {
                i++
                if (text[i] == '/') out.append('\\')
                i += when (text[i]) {
                    '\u0001', '3', ':' -> 1
                    '7' -> 2
                    '8' -> 52
                    '9' -> 51
                    else -> 0
                }
            }
            i++
        }
        return out.toString()
    }
}

/** Marks of Stories and Reels rows that came without a category. */
internal object LiteRowMarks {
    /** Where Lite says a video plays, part of the data of the video itself. */
    private val REELS_PLAYER = Regex("FB_SHORTS\\w*IN_FEED_UNIT")

    private val REELS = setOf(
        "reels", "reels and short videos", "reels et vidéos courtes", "reels und kurze videos",
        "reel e video brevi", "reels y videos cortos", "reels e vídeos curtos",
    )
    private val STORIES = setOf(
        "stories", "create story", "create a story", "add to story", "your story",
        "créer une story", "ajouter à la story", "votre story", "story erstellen",
        "zu story hinzufügen", "deine story", "crea una storia", "crea storia", "aggiungi alla storia",
        "la tua storia", "crear historia", "agregar a historia", "añadir a historia", "tu historia", "historias",
        "criar story", "adicionar ao story", "seu story", "verhaal maken", "je verhaal",
    )

    fun isReels(text: String) = REELS_PLAYER.containsMatchIn(text) || heading(text) in REELS

    fun isStories(text: String) = heading(text) in STORIES

    private val AI = setOf(
        "ai info", "ai content", "made with ai", "ai-generated", "ai generated", "infos ia", "contenu ia",
        "ki-info", "ki-infos", "información de ia", "contenido de ia", "info ia", "contenuti ia", "informações de ia",
    )

    /** The label Facebook puts next to the date of a post. */
    fun isAiContent(text: String) = text.length <= 120 && text.split('·', '•', '∙', '⋅', '|', '\n').any { heading(it) in AI }

    /** Data such as links and JSON is not something the reader sees. */
    fun hasKeyword(text: String, keywords: List<String>): Boolean {
        if (text.startsWith("http") || text.startsWith("{") || text.startsWith("[{")) return false
        val lower = text.lowercase()
        return keywords.any(lower::contains)
    }

    private fun heading(text: String) = if (text.length > 40) "" else text.trim().lowercase()
}

/**
 * Reads the texts of a node and the nodes it wraps. Both sit in different
 * fields per node type: a wrapper holds its content in a field of its own
 * instead of in the child list of a container.
 */
internal class LiteLabelFinder(private val node: Class<*>) {
    private class Fields(val texts: List<Field>, val links: List<Field>)

    private val fields = HashMap<Class<*>, Fields>()

    /** The link from a node to the one around it, the only node the base class refers to. */
    private val parent = instanceFields(node).filter { isNode(it.type) }.toList().singleOrNull()

    private fun isNode(type: Class<*>) =
        node.isAssignableFrom(type) || type.isInterface && type.isAssignableFrom(node)

    private fun instanceFields(type: Class<*>) = type.declaredFields.asSequence()
        .filter { !Modifier.isStatic(it.modifiers) }.onEach { it.isAccessible = true }

    @Synchronized
    private fun fieldsOf(type: Class<*>): Fields = fields.getOrPut(type) {
        val all = generateSequence<Class<*>>(type) { it.superclass }.takeWhile { node.isAssignableFrom(it) }
            .flatMap(::instanceFields).toList()
        Fields(
            all.filter { it.type == String::class.java },
            if (parent == null) emptyList() else all.filter { it != parent && isNode(it.type) },
        )
    }

    /** What [target] wraps. A node that belongs to another one is only referred to, not wrapped. */
    fun wrappedBy(target: Any): List<Any> = fieldsOf(target.javaClass).links.mapNotNull { link ->
        link.get(target)?.takeIf { child ->
            child !== target && node.isInstance(child) && parent?.get(child).let { it == null || it === target }
        }
    }

    /** The filled texts of [target] by field name. */
    fun texts(target: Any): List<Pair<String, String>> = fieldsOf(target.javaClass).texts.mapNotNull { field ->
        (field.get(target) as String?)?.takeIf { it.isNotEmpty() }?.let { field.name to it }
    }

    fun hasText(target: Any, wanted: (String) -> Boolean): Boolean =
        fieldsOf(target.javaClass).texts.any { field -> (field.get(target) as String?)?.let { wanted(it) || wanted(LiteText.plain(it)) } == true }
}
