package tn.loukious.facebookappadsremover.lite

import android.app.Activity
import android.app.Application
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.MediaController.MediaPlayerControl
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedInterface.Hooker
import tn.loukious.facebookappadsremover.core.L
import tn.loukious.facebookappadsremover.core.ResumeStore
import tn.loukious.facebookappadsremover.core.Settings
import tn.loukious.facebookappadsremover.hooks.DownloadHook
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.WeakHashMap

/**
 * Speed, resume and background playback in Lite.
 *
 * Lite's video view and the methods used here keep their real names, and the
 * player behind it is a standard [MediaPlayerControl].
 */
internal object LiteVideo {
    private const val TAG = "FBAR.LiteVideo"
    private const val VIDEO_VIEW = "com.facebook.lite.widget.video.FbVideoView"
    private const val BUTTONS = "fbar-buttons"
    private const val SAMPLE_MS = 1_500L

    /** Too close to either end, there is nothing to resume. */
    private const val MARGIN_MS = 5_000

    private val SPEEDS = mapOf("1.25" to 1.25f, "1.5" to 1.5f, "1.75" to 1.75f, "2" to 2f, "2.5" to 2.5f, "3" to 3f)

    private class Playback(val videoId: String, var speedDone: Boolean = false, var resumeDone: Boolean = false)

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val playbacks = WeakHashMap<View, Playback>()
    private var sampled = WeakReference<View>(null)
    private val pauseHooked = HashSet<Class<*>>()
    private lateinit var module: XposedInterface
    private lateinit var getPlayer: Method
    @Volatile private var visibleActivities = 0
    private val inBackground get() = visibleActivities == 0

    fun install(module: XposedInterface, context: Context, loader: ClassLoader) {
        this.module = module
        val view = Class.forName(VIDEO_VIEW, false, loader)
        getPlayer = view.getMethod("getVideoPlayer")
        ResumeStore.init(context)
        (context.applicationContext as? Application)?.registerActivityLifecycleCallbacks(Visibility)
        val play = view.declaredMethods.single { it.name == "setRequestedPlayingState" }
        module.hook(play).intercept(object : Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val result = chain.proceed()
                runCatching { started(chain.thisObject as View) }.onFailure { L.w(TAG, "video start not handled", it) }
                return result
            }
        })
        // The video view is a group: this reaches it before its own handler stops the video.
        val dispatch = ViewGroup::class.java
            .getDeclaredMethod("dispatchWindowVisibilityChanged", Int::class.javaPrimitiveType)
        module.hook(dispatch).intercept(object : Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? =
                if (chain.args[0] != View.VISIBLE && view.isInstance(chain.thisObject) && keepsPlaying(chain.thisObject)) null
                else chain.proceed()
        })
        L.i(TAG, "video hooks installed")
    }

    private fun playerOf(view: Any?): MediaPlayerControl? =
        runCatching { getPlayer.invoke(view) as? MediaPlayerControl }.getOrNull()

    private fun idOf(view: View): String? {
        return runCatching { view.javaClass.getMethod("getVideoId").invoke(view) as? String }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private fun backgroundOn() = Settings.getBoolean(Settings.VIDEO_BACKGROUND, false)

    private fun keepsPlaying(view: Any?): Boolean = backgroundOn() && playerOf(view)?.isPlaying == true

    private fun started(view: View) {
        val id = idOf(view) ?: return
        if (playbacks[view]?.videoId != id) playbacks[view] = Playback(id)
        playerOf(view)?.let(::guardPause)
        sampled = WeakReference(view)
        main.removeCallbacks(sample)
        main.post(sample)
        runCatching { buttons(view as FrameLayout, id) }.onFailure { L.w(TAG, "buttons not added", it) }
    }

    /** A small column at the left edge: Lite has its own controls on the right and at the bottom. */
    private fun buttons(view: FrameLayout, id: String) {
        view.findViewWithTag<View>(BUTTONS)?.let(view::removeView)
        if (!DownloadHook.hasLiteVideo(id)) return
        val density = view.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val column = LinearLayout(view.context).apply { tag = BUTTONS; orientation = LinearLayout.VERTICAL }
        fun add(icon: Int, name: String, repost: Boolean) = column.addView(
            ImageView(view.context).apply {
                setImageResource(icon)
                setColorFilter(Color.WHITE)
                contentDescription = name
                setPadding(dp(9), dp(9), dp(9), dp(9))
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x80000000.toInt()) }
                setOnClickListener { DownloadHook.openLiteVideo(id, repost) }
            },
            LinearLayout.LayoutParams(dp(40), dp(40)).apply { bottomMargin = dp(8) },
        )
        if (Settings.getBoolean(Settings.DOWNLOAD_SHOW_ICON, true)) add(android.R.drawable.stat_sys_download_done, "Download", false)
        if (Settings.getBoolean(Settings.DOWNLOAD_SHOW_REPOST, false)) add(android.R.drawable.ic_menu_share, "Repost", true)
        if (column.childCount == 0) return
        view.addView(column, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.START or Gravity.CENTER_VERTICAL,
        ).apply { leftMargin = dp(10) })
    }

    /** Runs while a video plays: applies the speed and position once, then notes the position. */
    private val sample = object : Runnable {
        override fun run() {
            val view = sampled.get() ?: return
            runCatching { tick(view) }.onFailure { L.w(TAG, "video not followed", it); return }
            if (view.isAttachedToWindow) main.postDelayed(this, SAMPLE_MS)
        }
    }

    private fun tick(view: View) {
        val playback = playbacks[view] ?: return
        val player = playerOf(view) ?: return
        if (idOf(view) != playback.videoId || !player.isPlaying) return
        if (!playback.speedDone) {
            playback.speedDone = true
            SPEEDS[Settings.getString(Settings.VIDEO_SPEED, "off")]?.let { speed ->
                player.javaClass.getMethod("setPlaybackSpeed", Float::class.javaPrimitiveType).invoke(player, speed)
                L.i(TAG, "speed set to $speed")
            }
        }
        if (!Settings.getBoolean(Settings.VIDEO_RESUME, false)) return
        val duration = player.duration
        val position = player.currentPosition
        if (!playback.resumeDone) {
            if (duration <= 0) return
            playback.resumeDone = true
            val saved = ResumeStore.get(playback.videoId)?.positionMs ?: 0
            if (saved > MARGIN_MS && saved < duration - MARGIN_MS && saved > position + MARGIN_MS) {
                player.seekTo(saved.toInt())
                L.i(TAG, "resumed at ${saved / 1000} s")
                return
            }
        }
        if (duration > 0 && position >= duration - MARGIN_MS) ResumeStore.remove(playback.videoId)
        else if (position > MARGIN_MS) ResumeStore.put(playback.videoId, position.toLong())
    }

    /** Lite pauses from several places when it leaves the screen. All of them end here. */
    @Synchronized
    private fun guardPause(player: MediaPlayerControl) {
        if (!pauseHooked.add(player.javaClass)) return
        runCatching {
            module.hook(player.javaClass.getMethod("pause")).intercept(object : Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? =
                    if (inBackground && backgroundOn()) null else chain.proceed()
            })
            L.i(TAG, "pause guarded: ${player.javaClass.name}")
        }.onFailure { L.w(TAG, "pause not guarded", it) }
    }

    /** Counts as hidden from onPause on: Lite pauses its videos in there. */
    private object Visibility : Application.ActivityLifecycleCallbacks {
        override fun onActivityResumed(activity: Activity) { visibleActivities++ }
        override fun onActivityPrePaused(activity: Activity) { leave() }
        override fun onActivityPaused(activity: Activity) { if (android.os.Build.VERSION.SDK_INT < 29) leave() }
        private fun leave() { visibleActivities = maxOf(0, visibleActivities - 1) }
        override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }
}
