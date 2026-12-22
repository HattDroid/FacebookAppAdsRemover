package tn.loukious.facebookappadsremover.lite

import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * Collapses the sponsored children of one of Lite's scrolling containers.
 *
 * Every row carries a story kind. Lite uses it to report viewing time, and
 * fills it from the client-side feed metadata only when the server did not
 * send one, so it also covers ads that arrive without that metadata.
 *
 * A sponsored child is given height 0, which Lite does not render, and what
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
    private val y = field(node, symbols.yField)
    private val meta = field(load(symbols.metadataOwner, loader), symbols.metadataField)
    private val metaStrings = symbols.metadataStrings.map { field(metadata, it) }

    private val setHeight = method(node, symbols.setHeightMethod, Int::class.javaObjectType)
    private val setY = method(node, symbols.setYMethod, Int::class.javaObjectType)
    private val originalY = method(node, symbols.originalYMethod)
    private val children = inherited(container, symbols.childrenMethod)
    private val notify = container.declaredMethods.single {
        it.name == symbols.notifyMethod && it.parameterTypes.size == 3
    }.apply { isAccessible = true }

    /** Story kinds seen so far, for the log. */
    val seenKinds: MutableSet<Int> = java.util.Collections.synchronizedSet(sortedSetOf())

    /**
     * Collapses the sponsored children of [target] and returns how many were
     * newly collapsed. With [queue] the changes are also queued for the
     * container's binders, which a commit needs and a full bind does not.
     */
    fun collapse(target: Any?, queue: Boolean): Int {
        if (!container.isInstance(target)) return 0
        val rows = childrenOf(target)
        if (rows.isEmpty()) return 0
        val sponsored = sponsoredRows(rows)
        var collapsed = 0
        val moved = sortedSetOf<Int>()
        for (index in sponsored) {
            val row = rows[index]
            val size = height.getInt(row)
            if (size <= 0) continue
            val bottom = y.getInt(row) + size
            setHeight.invoke(row, null)
            height.setInt(row, 0)
            for (other in rows.indices) {
                if (other != index && y.getInt(rows[other]) >= bottom) {
                    moveUp(rows[other], size)
                    moved += other
                }
            }
            collapsed++
            if (queue) notify.invoke(target, row, index, false)
        }
        if (queue) for (index in moved) notify.invoke(target, rows[index], index, true)
        return collapsed
    }

    private fun moveUp(row: Any, by: Int) {
        val current = y.getInt(row)
        val original = originalY.invoke(row) as Int
        // Drops the override, if any, and leaves the original in the field.
        setY.invoke(row, null)
        y.setInt(row, original - by)
        if (current != original) setY.invoke(row, current - by)
    }

    private fun sponsoredRows(rows: List<Any>): Set<Int> {
        val kinds = rows.map { kindOf(it, NESTING) }
        seenKinds += kinds
        val hits = sortedSetOf<Int>()
        for (index in rows.indices) {
            if (kinds[index] != SPONSORED) continue
            hits += index
            // A story can span several rows of which only some have a kind.
            val id = unit.getInt(rows[index])
            if (id == 0) continue
            for (step in intArrayOf(-1, 1)) {
                var next = index + step
                while (next in rows.indices && kinds[next] == UNSET &&
                    unit.getInt(rows[next]) == id && metadataOf(rows[next]) == null
                ) {
                    hits += next
                    next += step
                }
            }
        }
        return hits
    }

    /** The row's own kind, else the one its content agrees on. */
    private fun kindOf(row: Any, depth: Int): Int {
        val own = kind.getByte(row).toInt()
        if (own != UNSET) return own
        metadataOf(row)?.let { data ->
            // The other string is a story key, which is never a bare "5".
            return if (metaStrings.any { it.get(data) == GAP_SPONSORED }) SPONSORED else OTHER
        }
        if (depth == 0) return UNSET
        val inner = childrenOf(row).mapTo(HashSet()) { kindOf(it, depth - 1) }
        inner -= UNSET
        return when (inner.size) {
            0 -> UNSET
            1 -> inner.single()
            else -> OTHER
        }
    }

    private fun metadataOf(row: Any): Any? =
        if (meta.declaringClass.isInstance(row)) meta.get(row) else null

    private fun childrenOf(row: Any?): List<Any> =
        if (container.isInstance(row)) (children.invoke(row) as? List<*>)?.filterNotNull().orEmpty()
        else emptyList()

    companion object {
        const val UNSET = 0
        const val SPONSORED = 2
        private const val OTHER = 3

        /** `SPONSORED` in the metadata's own category enum. */
        private const val GAP_SPONSORED = "5"

        /** Levels of wrapper to look through for a kind. */
        private const val NESTING = 3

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
