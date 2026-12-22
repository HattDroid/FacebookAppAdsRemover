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
import java.lang.reflect.Field
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Hides sponsored posts in Facebook Lite (`com.facebook.lite`).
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

    private const val TAG = "FBAR.Lite"
    private const val PREFS = "fbar_lite_cache"
    private const val KEY_VERSION = "version"
    private const val KEY_SYMBOLS = "symbols"
    private val RETRY_DELAYS = longArrayOf(250, 1000, 3000, 7000, 15000, 30000, 60000, 120000)

    private var started = false
    private val hidden = AtomicInteger()
    private val loggedKinds = HashSet<Int>()

    /** Waits for the secondary dex, then installs. [dexZip] is its extracted archive. */
    fun start(module: XposedInterface, context: Context, dexZip: () -> String?) {
        val handler = Handler(Looper.getMainLooper())
        val attempt = Runnable { tryStart(module, context, dexZip) }
        for (delay in RETRY_DELAYS) handler.postDelayed(attempt, delay)
        attempt.run()
    }

    @Synchronized
    private fun tryStart(module: XposedInterface, context: Context, dexZip: () -> String?) {
        if (started) return
        val loader = context.classLoader ?: return
        if (runCatching { Class.forName(SECONDARY_CLASS, false, loader) }.isFailure) return
        started = true
        val cached = load(context)
        if (cached != null && install(module, cached, loader)) return
        // Off the main thread: this can run inside Application.onCreate.
        thread(name = "FBAR-LiteDiscovery", isDaemon = true) {
            val symbols = discover(loader, dexZip()) ?: return@thread
            if (install(module, symbols, loader)) store(context, symbols)
        }
    }

    private fun discover(loader: ClassLoader, dexZip: String?): LiteFeedSymbols? {
        runCatching { System.loadLibrary("dexkit") }
            .onFailure { L.e(TAG, "dexkit native library failed to load", it); return null }
        val sources = listOfNotNull<Pair<String, () -> DexKitBridge>>(
            dexZip?.let { path -> path to { DexKitBridge.create(path) } },
            "loaded dex files" to { DexKitBridge.create(loader, true) },
        )
        for ((name, open) in sources) {
            runCatching { open().use(LiteFeedSymbols::find) }
                .onSuccess { L.i(TAG, "feed resolved from $name"); return it }
                .onFailure { L.w(TAG, "feed not resolved from $name: ${it.message}") }
        }
        L.e(TAG, "This Lite version is not supported: ads stay visible")
        return null
    }

    private fun install(module: XposedInterface, symbols: LiteFeedSymbols, loader: ClassLoader): Boolean =
        runCatching {
            val layout = LiteFeedLayout(symbols, loader)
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
        }.onFailure { L.e(TAG, "sponsored post filter failed to install", it) }.isSuccess

    private fun hide(layout: LiteFeedLayout, container: Field, host: Any?, queue: Boolean) {
        if (host == null || !Settings.getBoolean(Settings.ADS_NEWS_FEED, true)) return
        val count = layout.collapse(container.get(host), queue)
        if (count > 0) L.i(TAG, "hid $count sponsored row(s), ${hidden.addAndGet(count)} in total")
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
        else prefs.getString(KEY_SYMBOLS, null)?.let(LiteFeedSymbols::decode)
    }.getOrNull()

    private fun store(context: Context, symbols: LiteFeedSymbols) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_VERSION, version(context))
            .putString(KEY_SYMBOLS, symbols.encode())
            .apply()
    }

    private fun version(context: Context) = "${HostVersion.code(context)}/${BuildConfig.VERSION_CODE}"
}
