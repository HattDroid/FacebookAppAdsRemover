package tn.loukious.facebookappadsremover.lite

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import io.github.libxposed.api.XposedInterface
import org.json.JSONArray
import org.json.JSONObject
import tn.loukious.facebookappadsremover.core.L
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap

/**
 * Temporary: records how Lite's rows are built, to find what sets ads apart.
 *
 * Volume down marks the moment an ad is on screen. The file holds structure
 * only. Of a text it keeps the length, whether a filter would match it, JSON
 * keys and constants such as FB_SHORTS_IN_FEED_UNIT, never the text itself.
 */
internal object LiteRecorder {
    private const val TAG = "FBAR.LiteRecorder"
    private const val MAX_CHARS = 12_000_000
    private const val MAX_NODES = 120
    private const val MAX_VIEWS = 800
    private val CONSTANT = Regex("\\b[A-Z][A-Z0-9]*_[A-Z0-9_]{2,60}\\b")
    private val JSON_KEY = Regex("\"([a-z][a-z_]{1,40})\\\\*\"\\s*:")
    private val CATEGORY = Regex("-?[0-9]{1,3}|[A-Z][A-Z_]{2,50}")

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val io by lazy { Handler(HandlerThread("fbar-recorder").apply { start() }.looper) }
    private val started by lazy { SystemClock.elapsedRealtime() }
    private var lastScreen = WeakReference<Any>(null)
    private val log = StringBuilder()
    private val rows = WeakHashMap<Any, IntArray>()
    private val lists = Collections.newSetFromMap(WeakHashMap<Any, Boolean>())
    private var nextRow = 1
    private var marks = 0

    /** Test switch: every row counts as hidden, to see whether hiding works at all. */
    @Volatile
    var erasing = false
        private set
    private var erased = 0
    private var file: Uri? = null
    private lateinit var app: Context
    private var shape: Shape? = null

    /** First thing in Lite, before any hook that could fail. */
    fun loaded(context: Context) = guarded {
        main.post { guarded { Toast.makeText(context, "Ads Remover: loaded in Lite", Toast.LENGTH_LONG).show() } }
    }

    fun start(module: XposedInterface, context: Context, status: String) = guarded {
        if (::app.isInitialized) return@guarded
        app = context.applicationContext ?: context
        add(JSONObject().put("lite", context.packageManager.getPackageInfo(context.packageName, 0).versionName)
            .put("android", Build.VERSION.SDK_INT).put("status", status))
        val decor = Class.forName("com.android.internal.policy.DecorView")
        module.hook(decor.getDeclaredMethod("dispatchKeyEvent", KeyEvent::class.java)).intercept { chain ->
            val event = chain.args[0] as KeyEvent
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) when (event.keyCode) {
                KeyEvent.KEYCODE_VOLUME_DOWN -> mark(chain.thisObject as View)
                KeyEvent.KEYCODE_VOLUME_UP -> toggleErase(chain.thisObject as View)
            }
            chain.proceed()
        }
        toast("Ads Remover: $status. Press volume down when an ad is on screen.")
        save()
    }

    fun use(symbols: LiteFeedSymbols, loader: ClassLoader) = guarded { shape = Shape(symbols, loader) }

    fun list(container: Any?) = guarded {
        val shape = shape ?: return@guarded
        if (container == null || !shape.isContainer(container)) return@guarded
        lists += container
        describeNew(shape, shape.children(container), "list")
    }

    fun screen(root: Any?) = guarded {
        val shape = shape ?: return@guarded
        if (root == null || root in lists) return@guarded
        lastScreen = WeakReference(root)
        fun walk(target: Any, depth: Int) {
            val content = shape.children(target)
            describeNew(shape, content.filter(shape::isMarked), "screen")
            if (depth < 6) content.forEach { walk(it, depth + 1) }
        }
        walk(root, 0)
    }

    fun response(appId: String?, length: Int, removed: Int) = guarded {
        add(JSONObject().put("response", appId ?: "none").put("chars", length).put("cut", removed))
    }

    private fun describeNew(shape: Shape, found: List<Any>, source: String) {
        for (row in found) {
            val size = shape.count(row, MAX_NODES)
            val known = rows[row]
            // Again only when content arrived later.
            if (known != null && (known[1] >= size || known[2] >= 3)) continue
            val id = known?.get(0) ?: nextRow++
            rows[row] = intArrayOf(id, size, (known?.get(2) ?: 0) + 1)
            add(JSONObject().put("row", id).put("from", source).put("node", shape.describe(row, IntArray(1))))
        }
    }

    fun hid(count: Int) = guarded { if (erasing) erased += count }

    /** Says how many rows were hidden and which of Lite's two renderers drew the screen. */
    private fun toggleErase(root: View) = guarded {
        var texts = 0
        fun walk(view: View) {
            if (view.visibility != View.VISIBLE) return
            if (view.javaClass.name.startsWith("com.facebook.rendercore.")) texts++
            if (view is ViewGroup) for (i in 0 until view.childCount) walk(view.getChildAt(i))
        }
        walk(root)
        val on = !erasing
        if (on) erased = 0
        erasing = on
        add(JSONObject().put("erase", on).put("erased", erased).put("bloksTexts", texts))
        toast(if (on) "Erase ON, scroll now. Bloks texts: $texts" else "Erase OFF. Rows erased: $erased, Bloks texts: $texts")
        save()
    }

    private fun mark(root: View) = guarded {
        marks++
        val shape = shape
        val entry = JSONObject().put("mark", marks)
        if (shape != null) entry.put("lists", JSONArray(lists.toList().map { list ->
            JSONArray(shape.children(list).map { row -> "${rows[row]?.get(0) ?: 0}:${shape.top(row)}+${shape.height(row)}" })
        }))
        // Counts up from below zero, so a whole screen gets more room than a row.
        lastScreen.get()?.let { screen -> shape?.let { entry.put("screen", it.describe(screen, intArrayOf(-800))) } }
        val views = JSONArray()
        fun walk(view: View, depth: Int) {
            if (views.length() >= MAX_VIEWS || view.visibility != View.VISIBLE) return
            val at = IntArray(2).also(view::getLocationOnScreen)
            if (at[1] + view.height < 0 || at[1] > view.resources.displayMetrics.heightPixels) return
            val texts = listOfNotNull(view.contentDescription, (view as? TextView)?.text)
                .filter { it.isNotEmpty() }.joinToString(",") { text(it.toString()) }
            views.put("$depth ${view.javaClass.name} ${at[0]},${at[1]} ${view.width}x${view.height} $texts".trim())
            if (view is ViewGroup) for (i in 0 until view.childCount) walk(view.getChildAt(i), depth + 1)
        }
        walk(root, 0)
        add(entry.put("views", views))
        toast("Ads Remover: ad $marks marked, rows recorded: ${nextRow - 1}")
        save()
    }

    /** What is kept of a text. */
    fun text(value: String): String {
        val plain = LiteText.plain(value)
        val flags = buildList {
            if (LiteAdLabel.matches(plain)) add("AD")
            if (LiteRowMarks.isReels(plain)) add("REELS")
            if (LiteRowMarks.isStories(plain)) add("STORIES")
            if (plain.length != value.length) add("styled")
            if ("http" in plain) add("url")
            CONSTANT.findAll(value).map { it.value }.distinct().take(8).forEach(::add)
            JSON_KEY.findAll(value).map { "." + it.groupValues[1] }.distinct().take(40).forEach(::add)
        }
        return (listOf("len${plain.length}") + flags).joinToString("/")
    }

    private class Shape(private val s: LiteFeedSymbols, loader: ClassLoader) {
        private val node = Class.forName(s.nodeClass, false, loader)
        private val container = Class.forName(s.containerClass, false, loader)
        private val finder = LiteLabelFinder(node)
        private val kind = field(node, s.kindField)
        private val unit = field(node, s.unitField)
        private val top = field(node, s.yField)
        private val height = field(node, s.heightField)
        private val width = field(node, s.widthField)
        private val meta = field(Class.forName(s.metadataOwner, false, loader), s.metadataField)
        private val metaTexts = s.metadataStrings.map { field(meta.type, it) }
        private val children = generateSequence<Class<*>>(container) { it.superclass }
            .flatMap { it.declaredMethods.asSequence() }
            .first { it.name == s.childrenMethod && it.parameterCount == 0 && !Modifier.isAbstract(it.modifiers) }
            .apply { isAccessible = true }
        private val small = HashMap<Class<*>, List<Field>>()

        private fun field(owner: Class<*>, name: String) =
            owner.getDeclaredField(name).apply { isAccessible = true }

        fun isContainer(target: Any) = container.isInstance(target)
        fun top(row: Any) = top.getInt(row)
        fun height(row: Any) = height.getInt(row)
        fun children(target: Any): List<Any> =
            if (isContainer(target)) (children.invoke(target) as? List<*>)?.filterNotNull().orEmpty() else emptyList()

        private fun metadata(row: Any): Any? = if (meta.declaringClass.isInstance(row)) meta.get(row) else null

        fun isMarked(row: Any) = kind.getByte(row).toInt() != 0 || metadata(row) != null

        private fun content(target: Any) = children(target) + finder.wrappedBy(target)

        fun count(target: Any, limit: Int, depth: Int = 0): Int {
            var total = 1
            if (depth < 14) for (child in content(target)) {
                if (total >= limit) break
                total += count(child, limit - total, depth + 1)
            }
            return total
        }

        fun describe(target: Any, seen: IntArray, depth: Int = 0): JSONObject {
            seen[0]++
            val out = JSONObject().put("c", target.javaClass.name)
                .put("k", kind.getByte(target).toInt()).put("unit", unit.getInt(target) != 0)
                .put("box", "${width.getShort(target)}x${height(target)}")
            metadata(target)?.let { data ->
                out.put("cat", metaTexts.joinToString("|") { f ->
                    (f.get(data) as String?).let { if (it == null || CATEGORY.matches(it)) "$it" else "len${it.length}" }
                })
            }
            val texts = finder.texts(target)
            if (texts.isNotEmpty()) out.put("s", JSONObject().apply { texts.forEach { (name, value) -> put(name, text(value)) } })
            val flags = flags(target)
            if (flags.isNotEmpty()) out.put("f", flags)
            if (depth < 14 && seen[0] < MAX_NODES) {
                val inner = JSONArray()
                for (child in content(target)) if (seen[0] < MAX_NODES) inner.put(describe(child, seen, depth + 1))
                if (inner.length() > 0) out.put("in", inner)
            }
            return out
        }

        /** Set switches and small numbers. Larger ones could be ids of people or posts. */
        private fun flags(target: Any): String = small.getOrPut(target.javaClass) {
            generateSequence<Class<*>>(target.javaClass) { it.superclass }.takeWhile { node.isAssignableFrom(it) }
                .flatMap { it.declaredFields.asSequence() }
                .filter { !Modifier.isStatic(it.modifiers) && it.type in NUMBERS }
                .onEach { it.isAccessible = true }.toList()
        }.mapNotNull { f ->
            val value = when (val v = f.get(target)) {
                is Boolean -> if (v) 1 else 0
                else -> (v as Number).toInt()
            }
            if (value in UNSET || value !in -999..99_999) null else "${f.declaringClass.simpleName}.${f.name}=$value"
        }.joinToString(" ")
    }

    private val UNSET = setOf(0, -1, -127, -128, 127)
    private val NUMBERS = setOf<Class<*>?>(
        Boolean::class.javaPrimitiveType, Byte::class.javaPrimitiveType,
        Short::class.javaPrimitiveType, Int::class.javaPrimitiveType,
    )

    private fun add(entry: JSONObject) = synchronized(log) {
        if (log.length > MAX_CHARS && !entry.has("mark")) return@synchronized
        entry.put("t", (SystemClock.elapsedRealtime() - started) / 100)
        log.append(entry).append('\n')
        io.removeCallbacksAndMessages(null)
        io.postDelayed(::write, 4000)
    }

    private fun save() {
        io.removeCallbacksAndMessages(null)
        io.post(::write)
    }

    private fun write() = guarded {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return@guarded
        val resolver = app.contentResolver
        val target = file ?: resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "FBAR-recording.txt")
            put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/FacebookAppAdsRemover")
        }).also { file = it }
        val bytes = synchronized(log) { log.toString() }.toByteArray()
        resolver.openOutputStream(target!!, "wt")!!.use { it.write(bytes) }
    }

    private fun toast(message: String) {
        main.post { guarded { Toast.makeText(app, message, Toast.LENGTH_LONG).show() } }
    }

    /** Recording must never get in the way of Lite. */
    private inline fun guarded(action: () -> Unit) {
        try {
            synchronized(this) { action() }
        } catch (e: Throwable) {
            L.w(TAG, "recording failed", e)
        }
    }
}
