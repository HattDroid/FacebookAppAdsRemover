package tn.loukious.facebookappadsremover.lite

import android.content.Context
import android.os.Handler
import android.os.Looper
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedInterface.Hooker
import org.luckypray.dexkit.DexKitBridge
import tn.loukious.facebookappadsremover.BuildConfig
import tn.loukious.facebookappadsremover.core.HostVersion
import tn.loukious.facebookappadsremover.core.L
import tn.loukious.facebookappadsremover.core.Settings
import tn.loukious.facebookappadsremover.hooks.BloksMenuFilter
import tn.loukious.facebookappadsremover.hooks.DownloadHook
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile
import kotlin.concurrent.thread

/**
 * Hides sponsored and other unwanted posts in Facebook Lite (`com.facebook.lite`).
 *
 * Lite shares no feed code with the main app, so none of the other feed hooks
 * apply. See [LiteFeedLayout] for how ads are told apart and hidden.
 */
internal object LiteAdsHook {
    const val PACKAGE = "com.facebook.lite"

    /** In the bootstrap dex, under its real name. */
    const val APP_CLASS = "com.facebook.lite.ClientApplicationSplittedShell"

    /** In the secondary dex: resolvable once that has been attached. */
    private const val SECONDARY_CLASS = "com.facebook.lite.MainActivity"

    private const val DEX_METADATA = "secondary-program-dex-jars/metadata.txt"
    private const val TAG = "FBAR.Lite"
    private const val PREFS = "fbar_lite_cache"
    private const val KEY_VERSION = "version"
    private const val KEY_SYMBOLS = "symbols"
    private const val KEY_DARK = "darkMode"
    private const val KEY_VIDEO = "videoClass"
    private val RETRY_DELAYS = longArrayOf(250, 1000, 3000, 7000, 15000, 30000, 60000, 120000)

    private var started = false
    private var darkMode = emptyList<String>()
    private var videoClass = ""
    private val hidden = AtomicInteger()
    private val loggedKinds = HashSet<Int>()

    /** Waits for the secondary dex, then installs. */
    fun start(module: XposedInterface, context: Context) {
        val handler = Handler(Looper.getMainLooper())
        val attempt = Runnable { tryStart(module, context) }
        for (delay in RETRY_DELAYS) handler.postDelayed(attempt, delay)
        attempt.run()
    }

    @Synchronized
    private fun tryStart(module: XposedInterface, context: Context) {
        if (started) return
        val loader = context.classLoader ?: return
        if (runCatching { Class.forName(SECONDARY_CLASS, false, loader) }.isFailure) return
        started = true
        runCatching { LiteVideo.install(module, context, loader) }
            .onFailure { L.w(TAG, "video hooks not installed", it) }
        val cached = load(context)
        if (cached != null) installExtras(module, loader)
        if (cached != null && install(module, cached, loader)) {
            LiteRecorder.start(module, context, "filters running")
            return
        }
        // Off the main thread: this can run inside Application.onCreate.
        thread(name = "FBAR-LiteDiscovery", isDaemon = true) {
            val symbols = discover(context)
            installExtras(module, loader)
            val ok = symbols != null && install(module, symbols, loader)
            LiteRecorder.start(module, context, if (ok) "filters running" else "filters could not start")
            if (ok) store(context, symbols!!)
        }
    }

    /** Everything that does not depend on the feed. */
    private fun installExtras(module: XposedInterface, loader: ClassLoader) {
        LiteDarkMode.install(module, darkMode, loader)
        runCatching { LiteBloksTree.install(module, loader) }
            .onFailure { L.w(TAG, "newer screens filter not installed", it) }
        if (videoClass.isEmpty()) return
        runCatching {
            val read = Class.forName(videoClass, false, loader).getDeclaredConstructor(String::class.java)
            module.hook(read).intercept(Before { chain -> (chain.args[0] as? String)?.let(DownloadHook::onLiteVideo) })
            L.i(TAG, "video data hooked")
        }.onFailure { L.w(TAG, "video data not hooked", it) }
    }

    private fun discover(context: Context): LiteFeedSymbols? {
        runCatching { System.loadLibrary("dexkit") }
            .onFailure { L.e(TAG, "dexkit native library failed to load", it); return null }
        return runCatching {
            val dex = secondaryDex(context)
            check(dex.isNotEmpty()) { "no secondary dex files, found: ${dexDir(context).list()?.toList()}" }
            DexKitBridge.create(dex.toTypedArray()).use { bridge ->
                darkMode = runCatching { LiteDarkMode.find(bridge) }
                    .onFailure { L.w(TAG, "dark mode not available: ${it.message}") }.getOrDefault(emptyList())
                videoClass = runCatching {
                    bridge.findMethod { matcher { name = "<init>"; paramTypes("java.lang.String"); usingStrings("video_url", "dash_manifest", "video_id") } }
                        .single().className
                }.onFailure { L.w(TAG, "video data not found: ${it.message}") }.getOrDefault("")
                LiteFeedSymbols.find(bridge)
            }
        }.onSuccess { L.i(TAG, "feed resolved") }
            .onFailure { L.e(TAG, "This Lite version is not supported, ads stay visible: ${it.message}", it) }
            .getOrNull()
    }

    /**
     * Lite unpacks its code to `dex/prog-<sha1>.dex`, or into one `dex/z-<id>.zip`:
     * always on Android 10 to 13, and on newer ones when the server asks for it.
     */
    private fun secondaryDex(context: Context): List<ByteArray> {
        val hashes = context.assets.open(DEX_METADATA).bufferedReader().use { it.readText() }.let(::dexHashes)
        return readDex(dexDir(context), hashes)
    }

    private fun dexDir(context: Context) = File(context.dataDir, "dex")

    /** The hashes come from the APK, so files left behind by an earlier version are not picked up. */
    internal fun readDex(dir: File, hashes: List<String>): List<ByteArray> {
        val plain = hashes.map { File(dir, "prog-$it.dex") }.filter { it.canRead() }
        if (hashes.isNotEmpty() && plain.size == hashes.size) return plain.map { it.readBytes() }
        val archives = dir.listFiles { file -> file.name.startsWith("z-") && file.name.endsWith(".zip") }
            .orEmpty().sortedByDescending { it.lastModified() }
        for (archive in archives) {
            val dex = runCatching {
                ZipFile(archive).use { zip ->
                    zip.entries().asSequence().filter { it.name.endsWith(".dex") }
                        .map { entry -> zip.getInputStream(entry).use { it.readBytes() } }.toList()
                }
            }.getOrDefault(emptyList()).filter { sha1(it) in hashes }
            if (dex.isNotEmpty()) return dex
        }
        return plain.map { it.readBytes() }
    }

    private fun sha1(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-1").digest(bytes).joinToString("") { "%02x".format(it) }

    /** Lines look like `secondary-1.dex <sha1> secondary.dex01.Canary`. */
    internal fun dexHashes(metadata: String): List<String> =
        metadata.lines().map { it.trim().split(' ') }
            .filter { it.size == 3 && it[0].endsWith(".dex") }
            .map { it[1] }

    private fun install(module: XposedInterface, symbols: LiteFeedSymbols, loader: ClassLoader): Boolean =
        runCatching {
            val layout = LiteFeedLayout(symbols, loader)
            LiteRecorder.use(symbols, loader)
            val binder = Class.forName(symbols.binderClass, false, loader)
            val host = Class.forName(symbols.hostClass, false, loader)
            val hostField = binder.getDeclaredField(symbols.hostField).apply { isAccessible = true }
            val containerField =
                host.getDeclaredField(symbols.containerField).apply { isAccessible = true }
            val commit = binder.declaredMethods.single {
                it.name == symbols.commitMethod && it.parameterTypes.size == 1
            }
            val int = Int::class.javaPrimitiveType
            val bind = host.getDeclaredMethod(symbols.bindMethod, host, int, int)
            module.hook(bind).intercept(Before { chain ->
                hide(layout, containerField, chain.args[0], queue = false)
            })
            module.hook(commit).intercept(Before { chain ->
                hide(layout, containerField, hostField.get(chain.thisObject), queue = true)
            })
            L.i(TAG, "sponsored post filter installed")
            runCatching { installPreload(module, symbols, loader, layout) }
                .onFailure { L.w(TAG, "preload filter failed to install", it) }
            runCatching { installScreens(module, symbols, loader, layout) }
                .onFailure { L.w(TAG, "screen filter failed to install", it) }
            runCatching { installLists(module, symbols, loader) }
                .onFailure { L.w(TAG, "list filter failed to install", it) }
        }.onFailure { L.e(TAG, "sponsored post filter failed to install", it) }.isSuccess

    private fun hide(layout: LiteFeedLayout, container: Field, host: Any?, queue: Boolean) {
        if (host == null) return
        LiteRecorder.list(container.get(host))
        report(layout, layout.collapse(container.get(host), LiteFeedRules.current(guard = false), queue), "list")
    }

    /** Skips the media of hidden rows, which Lite would otherwise download ahead of time. */
    private fun installPreload(
        module: XposedInterface, symbols: LiteFeedSymbols, loader: ClassLoader, layout: LiteFeedLayout,
    ) {
        if (symbols.preloadMethods.isEmpty()) return L.w(TAG, "preload filter not available")
        val owner = Class.forName(symbols.preloadClass, false, loader)
        for (method in owner.declaredMethods) {
            if (method.name !in symbols.preloadMethods || method.parameterCount != 3 ||
                !Modifier.isStatic(method.modifiers)
            ) continue
            val collector = method.parameterTypes[0]
            val returnsCollector = method.returnType == collector
            if (!returnsCollector && method.returnType != Void.TYPE) continue
            module.hook(method).intercept(object : Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val skip = runCatching {
                        layout.isHidden(chain.args[2], LiteFeedRules.current(guard = true))
                    }.getOrDefault(false)
                    return if (!skip) chain.proceed() else if (returnsCollector) chain.args[0] else null
                }
            })
        }
        L.i(TAG, "preload filter installed")
    }

    /** Filters every screen after the server sent or changed it, before it is shown. */
    private fun installScreens(
        module: XposedInterface, symbols: LiteFeedSymbols, loader: ClassLoader, layout: LiteFeedLayout,
    ) {
        if (symbols.screenReaderMethods.isEmpty()) return L.w(TAG, "screen filter not available")
        val owner = Class.forName(symbols.screenReaderClass, false, loader)
        for (method in owner.declaredMethods) {
            if (method.name !in symbols.screenReaderMethods || method.parameterCount != 2 ||
                method.returnType != Void.TYPE || Modifier.isStatic(method.modifiers)
            ) continue
            module.hook(method).intercept(object : Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    LiteRecorder.screen(chain.args[0])
                    runCatching {
                        val rules = LiteFeedRules.current(guard = true)
                        report(layout, layout.collapseTree(chain.args[0], rules), "screen")
                    }.onFailure { L.w(TAG, "screen filter failed", it) }
                    return result
                }
            })
        }
        L.i(TAG, "screen filter installed")
    }

    /** Cuts ads out of Reels and other Bloks lists before Lite parses the response. */
    private fun installLists(module: XposedInterface, symbols: LiteFeedSymbols, loader: ClassLoader) {
        if (symbols.listParserMethod.isEmpty()) return L.w(TAG, "list filter not available")
        val owner = Class.forName(symbols.listParserClass, false, loader)
        val method = owner.declaredMethods.single {
            it.name == symbols.listParserMethod && it.returnType == List::class.java &&
                it.parameterTypes.firstOrNull() == String::class.java
        }
        // The table is large: read it with the first response, off the main thread.
        val signals = lazy { LiteAdSignals(actionCodes(symbols.actionsClass, loader)) }
        val warned = AtomicBoolean()
        module.hook(method).intercept(object : Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val original = chain.args[0] as? String ?: return chain.proceed()
                val response = runCatching { withoutMenuEntries(original) }
                    .onFailure { L.w(TAG, "menu filter failed", it) }.getOrDefault(original)
                var list: String? = null
                val result = runCatching {
                    LiteBloksFilter.filter(response, { list = it; listAdsBlocked(it) }, signals.value::isAd)
                }.onFailure { L.w(TAG, "list filter failed", it) }.getOrNull()
                if (signals.isInitialized() && signals.value.distrusted && warned.compareAndSet(false, true)) {
                    L.w(TAG, "one ad signal is off: it matched most items")
                }
                LiteRecorder.response(list, response.length, result?.removed ?: 0)
                if (result == null) {
                    return if (response === original) chain.proceed()
                    else chain.proceed(chain.args.toTypedArray().also { it[0] = response })
                }
                L.i(TAG, "cut ${result.removed} ad(s) from a list, ${hidden.addAndGet(result.removed)} in total")
                return chain.proceed(chain.args.toTypedArray().also { it[0] = result.text })
            }
        })
        L.i(TAG, "list filter installed")
    }

    /** Menus that come as Bloks look the same as in the main app. */
    private fun withoutMenuEntries(text: String): String = BloksMenuFilter.filter(text, BloksMenuFilter.Rules(
        bookmark = { id -> Settings.getBoolean(Settings.MENU_HIDE_PREFIX + id, false) },
        section = { key -> Settings.getBoolean(Settings.MENU_SECTION_PREFIX + key, false) },
        expand = Settings.getBoolean(Settings.MENU_EXPAND, false),
    ))

    /** The codes this Lite version uses for the ad actions, as the server writes them. */
    private fun actionCodes(actionsClass: String, loader: ClassLoader): List<String> = runCatching {
        Class.forName(actionsClass, true, loader).declaredFields
            .filter { Modifier.isStatic(it.modifiers) && Map::class.java.isAssignableFrom(it.type) }
            .flatMap { field ->
                field.isAccessible = true
                val table = field.get(null) as? Map<*, *>
                LiteAdSignals.ACTIONS.mapNotNull { (table?.get(it) as? Int)?.toString(36) }
            }.distinct()
    }.onFailure { L.w(TAG, "action table not readable", it) }.getOrDefault(emptyList())
        .also { L.i(TAG, "ad actions: $it") }

    /** Follow-up messages carry no app id; only the Reels viewer streams them. */
    private fun listAdsBlocked(appId: String?): Boolean = Settings.getBoolean(
        when {
            appId == null || "reels" in appId || "shorts" in appId -> Settings.ADS_REELS
            "stories" in appId || "story" in appId -> Settings.ADS_STORIES
            "marketplace" in appId -> Settings.ADS_MARKETPLACE
            else -> Settings.ADS_NEWS_FEED
        },
        true,
    )

    private fun report(layout: LiteFeedLayout, count: Int, source: String) {
        LiteRecorder.hid(count)
        if (count > 0) L.i(TAG, "hid $count row(s) in a $source, ${hidden.addAndGet(count)} in total")
        val kinds = synchronized(layout.seenKinds) { layout.seenKinds.toList() }
        synchronized(loggedKinds) {
            if (loggedKinds.addAll(kinds)) L.i(TAG, "story kinds seen so far: $loggedKinds")
        }
    }

    /** Runs [action] first; the original always runs, whatever happens to it. */
    private class Before(private val action: (XposedInterface.Chain) -> Unit) : Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            runCatching { action(chain) }.onFailure { L.w(TAG, "feed filter failed", it) }
            return chain.proceed()
        }
    }

    private fun load(context: Context): LiteFeedSymbols? = runCatching {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getString(KEY_VERSION, null) != version(context)) null
        else prefs.getString(KEY_SYMBOLS, null)?.let(LiteFeedSymbols::decode)?.also {
            videoClass = prefs.getString(KEY_VIDEO, "").orEmpty()
            darkMode = prefs.getString(KEY_DARK, "").orEmpty().split('\n').filter(String::isNotEmpty)
        }
    }.getOrNull()

    private fun store(context: Context, symbols: LiteFeedSymbols) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_VERSION, version(context))
            .putString(KEY_SYMBOLS, symbols.encode())
            .putString(KEY_VIDEO, videoClass)
            .putString(KEY_DARK, darkMode.joinToString("\n"))
            .apply()
    }

    /** Raise when the lookup itself changes, so that results of an older build are not reused. */
    private const val SYMBOLS_REVISION = 4

    private fun version(context: Context) = "${HostVersion.code(context)}/${BuildConfig.VERSION_CODE}/$SYMBOLS_REVISION"
}
