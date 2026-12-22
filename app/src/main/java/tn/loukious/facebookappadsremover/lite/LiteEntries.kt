package tn.loukious.facebookappadsremover.lite

import tn.loukious.facebookappadsremover.core.Settings
import tn.loukious.facebookappadsremover.ui.TOGGLE_SECTIONS

/** Tabs and menu entries to hide, by the bookmark id in their action or by their name. */
internal class LiteEntries(private val tabs: List<Entry>, private val menu: List<Entry>) {
    class Entry(val id: String?, val names: Set<String>)

    val isEmpty: Boolean get() = tabs.isEmpty() && menu.isEmpty()

    /** Whether [text] belongs to a hidden entry. A tab reads "Reels" or "Reels, tab 2 of 6". */
    fun matches(text: String, inBar: Boolean): Boolean = (if (inBar) tabs else menu).any { entry ->
        entry.id != null && Regex("(?<!\\d)${entry.id}(?!\\d)").containsMatchIn(text) ||
            text.length <= 60 && text.substringBefore(',').trim().lowercase() in entry.names
    }

    companion object {
        private val TABS = listOf(
            Settings.NAV_HIDE_REELS_TAB to Entry("2392950137", setOf("reels", "video", "watch")),
            Settings.NAV_HIDE_MARKETPLACE_TAB to Entry("1606854132932955", setOf("marketplace")),
            Settings.NAV_HIDE_GAMES_TAB to Entry("513746992167374", setOf("gaming", "games")),
        )

        private val MENU by lazy {
            TOGGLE_SECTIONS.flatMap { it.toggles }.filter { it.key.startsWith(Settings.MENU_HIDE_PREFIX) }.map {
                it.key to Entry(it.key.removePrefix(Settings.MENU_HIDE_PREFIX), setOf(it.title.removePrefix("Hide ").lowercase()))
            }
        }

        fun current(): LiteEntries {
            fun on(all: List<Pair<String, Entry>>) = all.filter { Settings.getBoolean(it.first, false) }.map { it.second }
            return LiteEntries(on(TABS), on(MENU))
        }
    }
}
