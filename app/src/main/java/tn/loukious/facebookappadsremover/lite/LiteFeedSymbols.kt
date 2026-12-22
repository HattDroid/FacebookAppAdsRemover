package tn.loukious.facebookappadsremover.lite

import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.result.ClassData
import org.luckypray.dexkit.result.FieldData
import org.luckypray.dexkit.result.FieldUsingType
import org.luckypray.dexkit.result.MethodData

/**
 * Names of the Facebook Lite members the feed filter touches.
 *
 * Lite obfuscates every name and reshuffles them per release, so they are
 * found from log literals that survive obfuscation and from the shape of the
 * code around them. Checked against Lite 539, 543 and 544.
 *
 * Vocabulary: a *node* is one element of Lite's server-driven UI tree, a
 * *container* is a node with children, and a *binder* mirrors the children of
 * one scrolling container into a RecyclerView.
 */
internal data class LiteFeedSymbols(
    /** Batches child changes; [commitMethod] flushes them to the RecyclerView. */
    val binderClass: String,
    val commitMethod: String,
    /** Binder field holding its [hostClass]. */
    val hostField: String,
    val hostClass: String,
    /** `static (host, int, int)`: rebinds every child from scratch. */
    val bindMethod: String,
    /** Host field holding the scrolling container. */
    val containerField: String,
    val containerClass: String,
    /** `(node, int index, boolean moved)`: queues a rebind of one child. */
    val notifyMethod: String,
    /** `() -> ArrayList`; null on nodes that are not containers. */
    val childrenMethod: String,
    /** Base class of all nodes; declares the fields below. */
    val nodeClass: String,
    /** Story kind sent by the server; see [LiteFeedLayout.SPONSORED]. */
    val kindField: String,
    /** Id shared by the rows that make up one story, 0 when unset. */
    val unitField: String,
    val heightField: String,
    val yField: String,
    /** `(Integer)`: overrides the value; null restores the original. */
    val setHeightMethod: String,
    val setYMethod: String,
    /** `() -> int`: the value without any override. */
    val originalYMethod: String,
    /** Class and field of the client-side feed metadata of a story. */
    val metadataOwner: String,
    val metadataField: String,
    val metadataClass: String,
    /** String fields of the metadata, one of which is the gap category. */
    val metadataStrings: List<String>,
) {
    fun encode(): String = listOf(
        binderClass, commitMethod, hostField, hostClass, bindMethod, containerField,
        containerClass, notifyMethod, childrenMethod, nodeClass, kindField, unitField,
        heightField, yField, setHeightMethod, setYMethod, originalYMethod,
        metadataOwner, metadataField, metadataClass, metadataStrings.joinToString(","),
    ).joinToString(";")

    companion object {
        private const val COMMIT_ANCHOR = "err = wrong start index "
        private const val ADAPTER_ANCHOR = "trying to insert item to position: "
        private const val REFLOW_ANCHOR = "nre-debug-row-cache-metadata-line"
        private const val FIELD_COUNT = 21

        fun decode(text: String): LiteFeedSymbols? {
            val p = text.split(';')
            if (p.size != FIELD_COUNT || p.any { it.isBlank() }) return null
            return LiteFeedSymbols(
                p[0], p[1], p[2], p[3], p[4], p[5], p[6], p[7], p[8], p[9], p[10],
                p[11], p[12], p[13], p[14], p[15], p[16], p[17], p[18], p[19],
                p[20].split(','),
            )
        }

        /** Throws [IllegalStateException] naming the first step that did not match. */
        fun find(bridge: DexKitBridge): LiteFeedSymbols {
            val commit = bridge.methodUsing(COMMIT_ANCHOR).one("commit") {
                it.returnTypeName == "void" && it.paramTypeNames.size == 1
            }
            val binder = commit.declaredClass.orFail("binder class")
            val bind = commit.invokes.distinctBy { it.descriptor }.one("bind") {
                it.isStatic() && it.paramTypeNames == listOf(it.declaredClassName, "int", "int")
            }
            val host = bind.declaredClass.orFail("host class")
            val hostField = binder.fields.one("host field") { it.typeName == host.name }
            // The host keeps two containers of the same type, its own and the
            // outer scroller. Only its own is read while binding.
            val containerType = host.methods.one("host constructor") { it.isConstructor }
                .paramTypeNames.last()
            val containerField = bind.reads().one("container field") {
                it.declaredClassName == host.name && it.typeName == containerType
            }

            // Lite's own "shrink a container and pull up what follows" helper
            // names every geometry accessor in one place.
            val reflow = bridge.methodUsing(REFLOW_ANCHOR)
                .mapNotNull { it.declaredClass }.distinctBy { it.name }
                .flatMap { it.methods }
                .one("reflow helper") { m ->
                    m.isStatic() && m.returnTypeName == "void" &&
                        m.paramTypeNames.size == 2 && m.paramTypeNames[1] == "int" &&
                        m.invokes.any { it.descriptor == m.descriptor }
                }
            val container = bridge.getClassData(reflow.paramTypeNames[0]).orFail("container class")
            val calls = reflow.invokes.distinctBy { it.descriptor }
            val setters = calls.filter {
                it.returnTypeName == "void" && it.paramTypeNames == listOf("java.lang.Integer")
            }
            val setHeight = setters.one("height setter") { !it.declaredClass.isInterface() }
            val setY = setters.one("position setter") { it.declaredClass.isInterface() }
            val children = calls.one("children getter") {
                it.returnTypeName == "java.util.ArrayList" && it.paramTypeNames.isEmpty()
            }
            val node = setHeight.declaredClass.orFail("node class")
            val heightField = setHeight.writes().one("height field") { it.typeName == "int" }
            val yField = node.methods.one("position setter body") {
                it.name == setY.name && it.paramTypeNames == setY.paramTypeNames
            }.writes().one("position field") { it.typeName == "int" }
            val originalY = node.methods.one("original position getter") { m ->
                m.returnTypeName == "int" && m.paramTypeNames.isEmpty() &&
                    m.reads().let { read ->
                        read.any { it.descriptor == yField.descriptor } &&
                            read.any { it.typeName == "java.util.Map" }
                    }
            }

            // The adapter turns one node into one row and works out the story
            // kind: the byte from the server, else the feed metadata.
            val makeRow = bridge.methodUsing(ADAPTER_ANCHOR)
                .mapNotNull { it.declaredClass }.distinctBy { it.name }
                .flatMap { it.methods }
                .one("row factory") { m ->
                    m.paramTypeNames.size == 3 && m.paramTypeNames[2] == "short" &&
                        m.reads().any { it.isKind(node) }
                }
            val rowReads = makeRow.reads()
            val kind = rowReads.one("kind field") { it.isKind(node) }
            // Lists the descendants that have a story id, so that id is the
            // only int it reads.
            val unit = container.methods.one("descendant getter") {
                it.returnTypeName == "java.util.ArrayList" && it.paramTypeNames == listOf("boolean")
            }.reads().one("unit field") {
                it.declaredClassName == node.name && it.typeName == "int"
            }
            val metadataType = bridge.findMethod {
                matcher {
                    usingStrings("top_pos_cache_score", "min_gap_index")
                    paramTypes("android.database.Cursor")
                }
            }.one("metadata reader") { true }.returnTypeName
            val metadata = rowReads.one("metadata field") { it.typeName == metadataType }
            val strings = rowReads.filter {
                it.declaredClassName == metadataType && it.typeName == "java.lang.String"
            }.map { it.name }.distinct().sorted()
            check(strings.isNotEmpty()) { "metadata strings: no match" }

            val notify = container.methods.one("notify method") {
                it.returnTypeName == "void" && it.paramTypeNames.size == 3 &&
                    it.paramTypeNames[1] == "int" && it.paramTypeNames[2] == "boolean"
            }
            return LiteFeedSymbols(
                binderClass = binder.name,
                commitMethod = commit.name,
                hostField = hostField.name,
                hostClass = host.name,
                bindMethod = bind.name,
                containerField = containerField.name,
                containerClass = container.name,
                notifyMethod = notify.name,
                childrenMethod = children.name,
                nodeClass = node.name,
                kindField = kind.name,
                unitField = unit.name,
                heightField = heightField.name,
                yField = yField.name,
                setHeightMethod = setHeight.name,
                setYMethod = setY.name,
                originalYMethod = originalY.name,
                metadataOwner = metadata.declaredClassName,
                metadataField = metadata.name,
                metadataClass = metadataType,
                metadataStrings = strings,
            )
        }

        private fun DexKitBridge.methodUsing(literal: String): List<MethodData> =
            findMethod { matcher { usingStrings(literal) } }

        private fun FieldData.isKind(node: ClassData) =
            declaredClassName == node.name && typeName == "byte"

        private fun MethodData.reads() = fields(FieldUsingType.Read)
        private fun MethodData.writes() = fields(FieldUsingType.Write)
        private fun MethodData.fields(type: FieldUsingType): List<FieldData> =
            usingFields.filter { it.usingType == type }.map { it.field }.distinctBy { it.descriptor }

        private fun MethodData.isStatic() = java.lang.reflect.Modifier.isStatic(modifiers)
        private fun ClassData?.isInterface() =
            this != null && java.lang.reflect.Modifier.isInterface(modifiers)

        private fun <T> T?.orFail(step: String): T = checkNotNull(this) { "$step: no match" }

        private inline fun <T> Iterable<T>.one(step: String, match: (T) -> Boolean): T {
            val hits = filter(match)
            check(hits.size == 1) { "$step: ${hits.size} matches" }
            return hits[0]
        }
    }
}
