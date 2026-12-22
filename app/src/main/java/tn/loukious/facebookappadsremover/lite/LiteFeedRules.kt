package tn.loukious.facebookappadsremover.lite

import tn.loukious.facebookappadsremover.hooks.FeedContentRules
import tn.loukious.facebookappadsremover.hooks.FeedFilterConfig

/**
 * What to hide in Lite, taken from the same switches and category names as the
 * main app's [FeedContentRules]. Lite has the same category enum, but writes
 * a category either by name or as its number.
 */
internal class LiteFeedRules(val sponsored: Boolean, val categories: Set<String>) {
    /** The numbers Lite uses for [categories]. */
    val ids: Set<String> = categories.mapNotNullTo(LinkedHashSet()) { IDS[it] }

    val isEmpty: Boolean get() = !sponsored && categories.isEmpty()

    companion object {
        private const val SPONSORED = "SPONSORED"

        /** Numbers of the categories that have a switch, from Lite's enum. */
        private val IDS = mapOf(
            "ENGAGEMENT" to "2",
            "PROMOTION" to "4",
            SPONSORED to "5",
            "FB_STORIES" to "7",
            "PYMK" to "10",
            "FB_SHORTS" to "12",
            "ENGAGEMENT_QP" to "15",
        )

        /** Lite's names for categories the main app calls something else. */
        private val LITE_NAMES = mapOf(
            "MULTI_FB_STORIES_TRAY" to setOf("FB_STORIES"),
            "ENGAGEMENT_QP" to setOf("ENGAGEMENT_QP", "PYMK"),
        )

        /**
         * [guard] marks the layers beyond the feed list itself. As in the main
         * app, those drop ads only while "Extra feed protection" is on.
         */
        fun from(config: FeedFilterConfig, guard: Boolean): LiteFeedRules {
            val ads = config.ads && (!guard || config.feedGuard)
            val names = config.enabledCategories.flatMapTo(LinkedHashSet()) {
                LITE_NAMES[it] ?: setOf(it)
            }
            if (ads) names += SPONSORED
            return LiteFeedRules(ads, names)
        }

        fun current(guard: Boolean): LiteFeedRules = from(FeedContentRules.config(), guard)
    }
}
