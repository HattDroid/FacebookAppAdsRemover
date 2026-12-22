package tn.loukious.facebookappadsremover.lite

import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedInterface.Hooker
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.result.MethodData
import tn.loukious.facebookappadsremover.core.L
import tn.loukious.facebookappadsremover.core.Settings
import java.lang.reflect.Modifier

/**
 * Turns on Lite's own dark theme.
 *
 * Lite asks two methods: one for the theme in use, and one for the theme of
 * the system, which it also reports to the server that draws most screens.
 * Both answer "dark" while the switch is on, and the truth otherwise.
 */
internal object LiteDarkMode {
    private const val TAG = "FBAR.LiteDark"

    /** The methods as `class#name`. */
    fun find(bridge: DexKitBridge): List<String> {
        fun checksIn(literal: String): List<Set<String>> =
            bridge.findMethod { matcher { usingStrings(listOf(literal), org.luckypray.dexkit.query.enums.StringMatchType.Equals) } }
                .map { user -> user.invokes.filter(::isCheck).map { "${it.className}#${it.name}" }.toSet() }
                .filter { it.isNotEmpty() }
        val theme = checksIn("in_dark_mode").flatten().toSet() intersect checksIn("_is_dark_mode_known").flatten().toSet()
        val system = checksIn("Is DarkMode: ").flatten()
            .filter { it.startsWith("com.facebook.lite.common.AndroidDeviceUtil#") }
        val found = theme.toList() + system
        check(theme.size == 1 && system.size == 1) { "dark mode checks not clear: $theme $system" }
        return found
    }

    private fun isCheck(method: MethodData) =
        method.isMethod && Modifier.isStatic(method.modifiers) && method.returnTypeName == "boolean" &&
            method.paramTypeNames.isEmpty()

    fun install(module: XposedInterface, methods: List<String>, loader: ClassLoader) {
        for (entry in methods) runCatching {
            val (owner, name) = entry.split('#')
            module.hook(Class.forName(owner, false, loader).getDeclaredMethod(name)).intercept(Dark)
            L.i(TAG, "dark mode check hooked: $entry")
        }.onFailure { L.w(TAG, "dark mode check not hooked: $entry", it) }
    }

    private object Dark : Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? =
            if (Settings.getBoolean(Settings.APPEARANCE_DARK, false)) true else chain.proceed()
    }
}
