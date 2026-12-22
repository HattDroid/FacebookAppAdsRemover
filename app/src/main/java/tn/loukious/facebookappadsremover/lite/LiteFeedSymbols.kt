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
    val widthField: String,
    val xField: String,
    /** `(Integer)`: overrides the value; null restores the original. */
    val setHeightMethod: String,
    val setYMethod: String,
    val setXMethod: String,
    /** `() -> int`: the value without any override. */
    val originalYMethod: String,
    val originalXMethod: String,
    /** Class and field of the client-side feed metadata of a story. */
    val metadataOwner: String,
    val metadataField: String,
    val metadataClass: String,
    /** Metadata fields with the story category and the gap category. */
    val metadataStrings: List<String>,
    /**
     * Collects the images and videos below a node for preloading:
     * `static (collector, context, node)`. Empty when not found.
     */
    val preloadClass: String = "",
    val preloadMethods: List<String> = emptyList(),
    /** Applies a server patch or a full tree to a screen. Empty when not found. */
    val screenReaderClass: String = "",
    val screenReaderMethods: List<String> = emptyList(),
    /**
     * Parses the raw response of a Bloks list, its first argument. Empty when
     * not found, like [actionsClass]: the class with the action name table.
     */
    val listParserClass: String = "",
    val listParserMethod: String = "",
    val actionsClass: String = "",
) {
    fun encode(): String = listOf(
        binderClass, commitMethod, hostField, hostClass, bindMethod, containerField,
        containerClass, notifyMethod, childrenMethod, nodeClass, kindField, unitField,
        heightField, yField, widthField, xField, setHeightMethod, setYMethod, setXMethod,
        originalYMethod, originalXMethod, metadataOwner, metadataField, metadataClass,
        metadataStrings.joinToString(","), preloadClass, preloadMethods.joinToString(","),
        screenReaderClass, screenReaderMethods.joinToString(","),
        listParserClass, listParserMethod, actionsClass,
    ).joinToString(";")

    companion object {
        private const val COMMIT_ANCHOR = "err = wrong start index "
        private const val ADAPTER_ANCHOR = "trying to insert item to position: "
        private const val REFLOW_ANCHOR = "nre-debug-row-cache-metadata-line"
        private const val FIELD_COUNT = 32
        private val TEXT_COLUMNS = setOf(
            "story_key", "qid", "dedup_key", "story_category", "min_gap_index", "sort_key",
        )
        private const val REQUIRED_COUNT = 25
        private const val PRELOAD_ANCHOR = "prefetch_on_prepush"
        private const val LIST_PARSER_ANCHOR = "Failed to parse component query response (isInitial="

        fun decode(text: String): LiteFeedSymbols? {
            val p = text.split(';')
            if (p.size != FIELD_COUNT || p.take(REQUIRED_COUNT).any { it.isBlank() }) return null
            return LiteFeedSymbols(
                p[0], p[1], p[2], p[3], p[4], p[5], p[6], p[7], p[8], p[9], p[10],
                p[11], p[12], p[13], p[14], p[15], p[16], p[17], p[18], p[19],
                p[20], p[21], p[22], p[23], p[24].names(), p[25], p[26].names(), p[27], p[28].names(),
                p[29], p[30], p[31],
            )
        }

        private fun String.names() = split(',').filter { it.isNotEmpty() }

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
            val originalY = node.originalGetter(yField)
            // Besides height and y, only x has both an Integer setter and a
            // getter for the value before overrides. Width is the only Short.
            val known = setOf(heightField.descriptor, yField.descriptor)
            val setX = node.methods.one("x setter") { m ->
                m.returnTypeName == "void" && m.paramTypeNames == listOf("java.lang.Integer") &&
                    m.writes().any { field ->
                        field.typeName == "int" && field.descriptor !in known &&
                            node.methods.any { it.isOriginalGetter(field) }
                    }
            }
            val xField = setX.writes().one("x field") { it.typeName == "int" }
            val widthField = node.methods.one("width setter") { m ->
                m.returnTypeName == "void" && m.paramTypeNames == listOf("java.lang.Short") &&
                    m.writes().any { it.typeName == "short" }
            }.writes().one("width field") { it.typeName == "short" }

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
            val metadataReader = bridge.findMethod {
                matcher {
                    usingStrings("top_pos_cache_score", "min_gap_index")
                    paramTypes("android.database.Cursor")
                }
            }.one("metadata reader") { true }
            val metadataType = metadataReader.returnTypeName
            val metadata = rowReads.one("metadata field") { it.typeName == metadataType }
            // The reader fills the text fields in the order it names the columns.
            val columns = metadataReader.usingStrings.filter { it in TEXT_COLUMNS }.distinct()
            val texts = metadataReader.writes().filter {
                it.declaredClassName == metadataType && it.typeName == "java.lang.String"
            }.map { it.name }
            check(columns.size == TEXT_COLUMNS.size && texts.size == columns.size) {
                "metadata columns: ${columns.size} names, ${texts.size} fields"
            }
            val strings = listOf("story_category", "min_gap_index").map { texts[columns.indexOf(it)] }
            // The row factory reads the gap category, which confirms the order.
            check(rowReads.any { it.declaredClassName == metadataType && it.name == strings[1] }) {
                "metadata columns: order differs"
            }

            val notify = container.methods.one("notify method") {
                it.returnTypeName == "void" && it.paramTypeNames.size == 3 &&
                    it.paramTypeNames[1] == "int" && it.paramTypeNames[2] == "boolean"
            }
            // Extra layers: worth having, but the feed works without them.
            val preload = runCatching { findPreload(bridge) }.getOrDefault(emptyList())
            val reader = runCatching { findScreenReader(container) }.getOrDefault(emptyList())
            val listParser = runCatching { findListParser(bridge) }.getOrNull()
            val actions = runCatching { findActions(bridge) }.getOrNull()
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
                widthField = widthField.name,
                xField = xField.name,
                setHeightMethod = setHeight.name,
                setYMethod = setY.name,
                setXMethod = setX.name,
                originalYMethod = originalY.name,
                originalXMethod = node.originalGetter(xField).name,
                metadataOwner = metadata.declaredClassName,
                metadataField = metadata.name,
                metadataClass = metadataType,
                metadataStrings = strings,
                preloadClass = preload.firstOrNull()?.declaredClassName.orEmpty(),
                preloadMethods = preload.map { it.name },
                screenReaderClass = reader.firstOrNull()?.declaredClassName.orEmpty(),
                screenReaderMethods = reader.map { it.name },
                listParserClass = listParser?.declaredClassName.orEmpty(),
                listParserMethod = listParser?.name.orEmpty(),
                actionsClass = actions.orEmpty(),
            )
        }

        /** The value before any override: reads the field and the override map. */
        private fun ClassData.originalGetter(field: FieldData) =
            methods.one("original getter of ${field.name}") { it.isOriginalGetter(field) }

        private fun MethodData.isOriginalGetter(field: FieldData) =
            returnTypeName == "int" && paramTypeNames.isEmpty() && reads().let { read ->
                read.any { it.descriptor == field.descriptor } &&
                    read.any { it.typeName == "java.util.Map" }
            }

        /** One collector for content about to show, one for content pushed ahead of time. */
        private fun findPreload(bridge: DexKitBridge): List<MethodData> {
            val ahead = bridge.methodUsing(PRELOAD_ANCHOR).one("preload") {
                it.isStatic() && it.paramTypeNames.size == 3 && it.returnTypeName == "void"
            }
            val shown = ahead.declaredClass.orFail("preload class").methods.one("preload shown") {
                it.isStatic() && it.paramTypeNames == ahead.paramTypeNames &&
                    it.returnTypeName == ahead.paramTypeNames[0]
            }
            return listOf(shown, ahead)
        }

        /**
         * The patch reader makes all positions relative, applies the patch and
         * restores them, through two container methods that call themselves.
         */
        private fun findScreenReader(container: ClassData): List<MethodData> {
            val passes = container.methods.filter { m ->
                m.returnTypeName == "void" && m.paramTypeNames.isEmpty() &&
                    m.invokes.any { it.descriptor == m.descriptor }
            }
            val patch = passes.flatMap { it.callers }.distinctBy { it.descriptor }
                .one("screen patch") { m ->
                    m.returnTypeName == "void" && m.paramTypeNames.size == 2 && passes.count { pass ->
                        m.invokes.any { it.descriptor == pass.descriptor }
                    } >= 2
                }
            val full = patch.declaredClass.orFail("screen reader").methods.one("screen tree") {
                !it.isStatic() && it.returnTypeName == "void" && it.paramTypeNames.size == 2 &&
                    it.paramTypeNames[1] == patch.paramTypeNames[1] && it.descriptor != patch.descriptor
            }
            return listOf(patch, full)
        }

        private fun findListParser(bridge: DexKitBridge): MethodData =
            bridge.methodUsing(LIST_PARSER_ANCHOR).one("list parser") {
                it.isStatic() && it.returnTypeName == "java.util.List" &&
                    it.paramTypeNames.firstOrNull() == "java.lang.String"
            }

        private fun findActions(bridge: DexKitBridge): String =
            bridge.methodUsing(LiteAdSignals.OPEN_LINK).map { it.declaredClassName }.distinct()
                .one("action table") { true }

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
