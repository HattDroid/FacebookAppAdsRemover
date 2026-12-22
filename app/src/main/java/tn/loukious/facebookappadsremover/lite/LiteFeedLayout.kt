package tn.loukious.facebookappadsremover.lite

import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap

/**
 * Collapses hidden children of Lite's containers.
 *
 * Every row carries a story kind from the server, and feed stories also carry
 * client-side metadata with a category. Either one can mark a row as hidden.
 * Rows without such a mark are still recognised by what they contain: the
 * "Sponsored" label, a Reels player or the heading of the Stories tray.
 *
 * A hidden child is given height 0, which Lite does not render, and what
 * follows moves up by the same amount. Children are never removed: server
 * patches address them by index.
 *
 * Lite rebuilds positions from the original geometry after each patch, so the
 * original values have to change too. An override alone would leave a gap
 * again as soon as the next page of the feed loads.
 */
internal class LiteFeedLayout(symbols: LiteFeedSymbols, loader: ClassLoader) {

    private val node = load(symbols.nodeClass, loader)
    private val container = load(symbols.containerClass, loader)
    private val metadata = load(symbols.metadataClass, loader)

    private val kind = field(node, symbols.kindField)
    private val unit = field(node, symbols.unitField)
    private val height = field(node, symbols.heightField)
    private val width = field(node, symbols.widthField)
    private val meta = field(load(symbols.metadataOwner, loader), symbols.metadataField)

    /** The story category and the gap category, as a name or a number. */
    private val categoryNumbers = symbols.metadataStrings.map { field(metadata, it) }
    private val metadataTexts = metadata.declaredFields
        .filter { it.type == String::class.java && !Modifier.isStatic(it.modifiers) }
        .onEach { it.isAccessible = true }

    private val setHeight = method(node, symbols.setHeightMethod, Int::class.javaObjectType)
    private val vertical = Axis(symbols.yField, symbols.setYMethod, symbols.originalYMethod)
    private val horizontal = Axis(symbols.xField, symbols.setXMethod, symbols.originalXMethod)
    private val children = inherited(container, symbols.childrenMethod)
    private val notify = container.declaredMethods.single {
        it.name == symbols.notifyMethod && it.parameterTypes.size == 3
    }.apply { isAccessible = true }

    private val labels = LiteLabelFinder(node)

    /** Rows searched for a label without a hit: their size then and the number of tries. */
    private val unlabeled = Collections.synchronizedMap(WeakHashMap<Any, IntArray>())

    /** Containers shown through a binder, which collapses them itself. */
    private val bound = Collections.synchronizedSet(
        Collections.newSetFromMap(WeakHashMap<Any, Boolean>())
    )

    /** Story kinds seen so far, for the log. */
    val seenKinds: MutableSet<Int> = Collections.synchronizedSet(sortedSetOf())

    private inner class Axis(position: String, setter: String, original: String) {
        private val position = field(node, position)
        private val set = method(node, setter, Int::class.javaObjectType)
        private val original = method(node, original)

        fun of(row: Any): Int = position.getInt(row)

        fun moveBack(row: Any, by: Int) {
            val current = position.getInt(row)
            val source = original.invoke(row) as Int
            // Drops the override, if any, and leaves the original in the field.
            set.invoke(row, null)
            position.setInt(row, source - by)
            if (current != source) set.invoke(row, current - by)
        }
    }

    /**
     * Collapses the hidden children of [target], a container shown by a
     * binder, and returns how many were newly collapsed. With [queue] the
     * changes are also queued for its binders, which a commit needs and a full
     * bind does not.
     */
    fun collapse(target: Any?, rules: LiteFeedRules, queue: Boolean): Int {
        if (target == null || !container.isInstance(target)) return 0
        bound += target
        return collapse(target, rules, queue, NESTING)
    }

    /**
     * Collapses hidden nodes anywhere below [root], for screens that are not a
     * feed list. Only rows that are marked themselves count here: a guess from
     * their content could take out a whole page.
     */
    fun collapseTree(root: Any?, rules: LiteFeedRules): Int {
        if (root == null || !container.isInstance(root)) return 0
        var collapsed = if (root in bound) 0 else collapse(root, rules, queue = false, nesting = 0)
        for (child in childrenOf(root)) {
            if (container.isInstance(child) && height.getInt(child) > 0) {
                collapsed += collapseTree(child, rules)
            }
        }
        return collapsed
    }

    /** True when [row] itself is marked as something to hide. */
    fun isHidden(row: Any?, rules: LiteFeedRules): Boolean =
        node.isInstance(row) && verdict(row!!, rules, 0) == Verdict.HIDE

    private fun collapse(target: Any, rules: LiteFeedRules, queue: Boolean, nesting: Int): Int {
        if (rules.isEmpty) return 0
        val rows = childrenOf(target)
        if (rows.isEmpty()) return 0
        var collapsed = 0
        val moved = sortedSetOf<Int>()
        for (index in hiddenRows(rows, rules, nesting)) {
            if (height.getInt(rows[index]) <= 0) continue
            moved += close(rows, index)
            collapsed++
            if (queue) notify.invoke(target, rows[index], index, false)
        }
        if (queue) for (index in moved) notify.invoke(target, rows[index], index, true)
        return collapsed
    }

    /** Gives a row height 0, closes the gap and returns the rows that moved. */
    private fun close(rows: List<Any>, index: Int): List<Int> {
        val row = rows[index]
        val top = vertical.of(row)
        val bottom = top + height.getInt(row)
        val left = horizontal.of(row)
        val right = left + width.getShort(row)
        setHeight.invoke(row, null)
        height.setInt(row, 0)

        val others = rows.indices.filter { it != index }
        val visible = others.filter { height.getInt(rows[it]) > 0 }
        fun sharesBand(i: Int) = vertical.of(rows[i]).let { it < bottom && it + height.getInt(rows[i]) > top }
        fun isBeside(i: Int) = horizontal.of(rows[i]).let { x ->
            val size = width.getShort(rows[i])
            size > 0 && right > left && (x >= right || x + size <= left)
        }
        val beside = visible.filter { sharesBand(it) && isBeside(it) }
        return when {
            beside.isEmpty() -> others.filter { vertical.of(rows[it]) >= bottom }
                .onEach { vertical.moveBack(rows[it], bottom - top) }
            // One sideways row, such as a story tray.
            visible.all(::sharesBand) -> beside.filter { horizontal.of(rows[it]) >= right }
                .onEach { horizontal.moveBack(rows[it], right - left) }
            // A grid: moving anything would overlap the neighbours.
            else -> emptyList()
        }
    }

    private fun hiddenRows(rows: List<Any>, rules: LiteFeedRules, nesting: Int): Set<Int> {
        if (LiteRecorder.erasing) return rows.indices.toSet()
        val verdicts = rows.map { verdict(it, rules, nesting) }
        val isOneOfMany = nesting > 0 && rows.count { height.getInt(it) > 0 } > 1
        val hits = sortedSetOf<Int>()
        if (!rules.entries.isEmpty) hits += entriesIn(rows, rules.entries)
        for (index in rows.indices) {
            if (verdicts[index] != Verdict.HIDE) {
                if (isLabeled(rows[index], rules, inList = nesting > 0, isOneOfMany)) hits += storyAround(rows, index)
                continue
            }
            hits += index
            // A story can span several rows of which only some are marked.
            val id = unit.getInt(rows[index])
            if (id == 0) continue
            for (step in intArrayOf(-1, 1)) {
                var next = index + step
                while (next in rows.indices && verdicts[next] == Verdict.UNKNOWN &&
                    unit.getInt(rows[next]) == id
                ) {
                    hits += next
                    next += step
                }
            }
        }
        return hits
    }

    /**
     * Tabs and menu entries. An entry is one of several of the same size and
     * holds a few texts at most, unlike the title of the page it opens.
     */
    private fun entriesIn(rows: List<Any>, entries: LiteEntries): List<Int> {
        fun sizeOf(row: Any) = width.getShort(row) to height.getInt(row)
        val visible = rows.filter { height.getInt(it) > 0 && width.getShort(it) > 0 }
        val sizes = visible.groupingBy(::sizeOf).eachCount()
        val inBar = visible.count { row -> vertical.of(row) == vertical.of(visible.first()) } == visible.size
        return rows.indices.filter { index ->
            val row = rows[index]
            height.getInt(row) > 0 && (sizes[sizeOf(row)] ?: 0) >= (if (inBar) 4 else 2) &&
                kind.getByte(row).toInt() == UNSET && textsIn(row, ENTRY_DEPTH).let { texts ->
                    texts.size <= ENTRY_TEXTS && texts.any { entries.matches(it, inBar) }
                }
        }
    }

    private fun textsIn(target: Any, depth: Int): List<String> =
        labels.texts(target).map { LiteText.plain(it.second) } +
            if (depth > 0) contentOf(target).flatMap { textsIn(it, depth - 1) } else emptyList()

    /** All rows next to [index] that belong to the same story, and the row itself. */
    private fun storyAround(rows: List<Any>, index: Int): List<Int> {
        val id = unit.getInt(rows[index])
        if (id == 0) return listOf(index)
        fun same(i: Int) = unit.getInt(rows[i]) == id
        return (index downTo 0).takeWhile(::same) + (index..rows.lastIndex).takeWhile(::same)
    }

    /**
     * True when [row] is a story with something to hide in it. A row that is
     * not a story, such as a whole tab, never counts, whatever it contains.
     * One that draws a Bloks unit has no story marks: there it has to be one of
     * several rows, since a whole page can be such a unit as well.
     */
    private fun isLabeled(row: Any, rules: LiteFeedRules, inList: Boolean, isOneOfMany: Boolean): Boolean {
        if (height.getInt(row) <= 0) return false
        // A bar with tabs called Stories and Reels is far flatter than a tray.
        val tray = inList && height.getInt(row) * 5 >= width.getShort(row)
        val reels = tray && "FB_SHORTS" in rules.categories
        val stories = tray && "FB_STORIES" in rules.categories
        val ai = inList && rules.aiContent
        val keywords = if (inList) rules.keywords else emptyList()
        val match = LiteTextMatch(rules.sponsored, reels, stories, ai, keywords)
        if (match.isEmpty) return false
        val wanted = { text: String -> if (LitePayload.isPayload(text)) match.payload(text) else match.text(text) }
        val size = childrenOf(row).size
        val before = unlabeled[row]
        // Texts can arrive after the row, but a scrolling list is bound often.
        if (before != null && before[0] == size && before[1] >= LABEL_TRIES) return false
        if ((isStory(row, NESTING) || isOneOfMany && drawsUnit(row, NESTING)) && findLabel(row, LABEL_DEPTH, wanted)) return true
        unlabeled[row] = intArrayOf(size, if (before?.get(0) == size) before[1] + 1 else 1)
        return false
    }

    private fun isStory(row: Any, nesting: Int): Boolean {
        if (kind.getByte(row).toInt() != UNSET || unit.getInt(row) != 0 || metadataOf(row) != null) return true
        if (nesting == 0 || scrolls(row)) return false
        // One story in wrappers. Several of them are a list.
        val content = contentOf(row)
        return content.map { unit.getInt(it) }.filter { it != 0 }.distinct().size <= 1 &&
            content.any { isStory(it, nesting - 1) }
    }

    /** True when [row] holds a Bloks unit, itself or in its wrappers. */
    private fun drawsUnit(row: Any, nesting: Int): Boolean =
        labels.texts(row).any { LitePayload.isPayload(it.second) } ||
            nesting > 0 && !scrolls(row) && contentOf(row).let { it.size <= UNIT_SIBLINGS && it.any { inner -> drawsUnit(inner, nesting - 1) } }

    private fun findLabel(target: Any, depth: Int, wanted: (String) -> Boolean): Boolean =
        labels.hasText(target, wanted) ||
            depth > 0 && target !in bound && !scrolls(target) &&
            contentOf(target).any { findLabel(it, depth - 1, wanted) }

    /** Content taller than its frame scrolls: a list, not a story. */
    private fun scrolls(target: Any): Boolean =
        childrenOf(target).any { vertical.of(it) + height.getInt(it) > height.getInt(target) }

    private enum class Verdict { HIDE, KEEP, UNKNOWN }

    /** From the row's own marks, else from what its content agrees on. */
    private fun verdict(row: Any, rules: LiteFeedRules, nesting: Int): Verdict {
        val own = kind.getByte(row).toInt()
        seenKinds += own
        if (own == SPONSORED && rules.sponsored) return Verdict.HIDE
        val data = metadataOf(row)
        if (data != null && isHiddenCategory(data, rules)) return Verdict.HIDE
        if (own != UNSET || data != null) return Verdict.KEEP
        if (nesting == 0) return Verdict.UNKNOWN
        if (scrolls(row)) return Verdict.UNKNOWN
        val inner = childrenOf(row).mapTo(HashSet()) { verdict(it, rules, nesting - 1) } - Verdict.UNKNOWN
        return when (inner.size) {
            0 -> Verdict.UNKNOWN
            1 -> inner.single()
            else -> Verdict.KEEP
        }
    }

    private fun isHiddenCategory(data: Any, rules: LiteFeedRules): Boolean =
        metadataTexts.any { it.get(data) in rules.categories } ||
            categoryNumbers.any { it.get(data) in rules.ids }

    private fun metadataOf(row: Any): Any? =
        if (meta.declaringClass.isInstance(row)) meta.get(row) else null

    private fun childrenOf(row: Any?): List<Any> =
        if (container.isInstance(row)) (children.invoke(row) as? List<*>)?.filterNotNull().orEmpty()
        else emptyList()

    private fun contentOf(row: Any): List<Any> =
        (childrenOf(row) + labels.wrappedBy(row)).distinctBy(System::identityHashCode)

    companion object {
        const val UNSET = 0
        const val SPONSORED = 2

        /** Levels of wrapper to look through for a mark. */
        private const val NESTING = 3

        /** Levels to search for the label, and how often to look at an unchanged row. */
        private const val LABEL_DEPTH = 12
        private const val LABEL_TRIES = 4
        private const val ENTRY_DEPTH = 4
        private const val UNIT_SIBLINGS = 6
        private const val ENTRY_TEXTS = 8

        private fun load(name: String, loader: ClassLoader) = Class.forName(name, false, loader)

        private fun field(owner: Class<*>, name: String): Field =
            owner.getDeclaredField(name).apply { isAccessible = true }

        private fun method(owner: Class<*>, name: String, vararg params: Class<*>): Method =
            owner.getDeclaredMethod(name, *params).apply { isAccessible = true }

        private fun inherited(owner: Class<*>, name: String): Method =
            generateSequence(owner) { it.superclass }
                .firstNotNullOf { cls ->
                    cls.declaredMethods.firstOrNull { it.name == name && it.parameterTypes.isEmpty() }
                }.apply { isAccessible = true }
    }
}
