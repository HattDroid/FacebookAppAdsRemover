package tn.loukious.facebookappadsremover.lite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tn.loukious.facebookappadsremover.hooks.FeedFilterConfig

class LiteFeedRulesTest {
    private fun rules(
        ads: Boolean = true, guardOn: Boolean = true, guard: Boolean = false, vararg names: String,
    ) = LiteFeedRules.from(FeedFilterConfig(ads, guardOn, names.toSet(), false, emptyList()), guard)

    @Test fun adsFollowTheMainAppSwitches() {
        assertTrue(rules().sponsored)
        assertEquals(setOf("5"), rules().ids)
        assertTrue(rules(ads = false).isEmpty)
        assertTrue(rules(guardOn = false, guard = true).isEmpty)
        assertFalse(rules(guardOn = false, guard = false).isEmpty)
    }

    @Test fun mainAppCategoriesMapToLite() {
        val all = rules(false, true, false, "PROMOTION", "FB_SHORTS", "ENGAGEMENT", "ENGAGEMENT_QP", "MULTI_FB_STORIES_TRAY")
        assertEquals(setOf("4", "12", "2", "15", "10", "7"), all.ids)
        assertFalse(all.sponsored)
    }

    @Test fun rankedQueriesSkipHiddenStories() {
        assertEquals(
            "SELECT a FROM feed_units WHERE (x = ? OR y = ?) AND " +
                "(story_category IS NULL OR story_category NOT IN ('SPONSORED','5')) AND " +
                "(min_gap_index IS NULL OR min_gap_index NOT IN ('SPONSORED','5'))" +
                " ORDER BY z DESC LIMIT 1",
            LiteFeedCache.filterQuery("SELECT a FROM feed_units WHERE x = ? OR y = ? ORDER BY z DESC LIMIT 1", rules()),
        )
    }

    @Test fun otherQueriesAreLeftAlone() {
        for (sql in listOf(
            "SELECT * FROM feed_units WHERE dedup_key = ?",
            "SELECT COUNT(*) FROM feed_units",
            "SELECT a FROM other WHERE b = 1 ORDER BY c",
            "DELETE FROM feed_units WHERE dedup_key IN (SELECT dedup_key FROM feed_units ORDER BY x LIMIT 3)",
        )) assertNull(sql, LiteFeedCache.filterQuery(sql, rules()))
        assertNull(LiteFeedCache.filterQuery("SELECT a FROM feed_units WHERE x ORDER BY y", rules(ads = false)))
    }

    @Test fun hiddenStoriesAreNotStored() {
        assertTrue(LiteFeedCache.isHidden("SPONSORED", null, rules()))
        assertTrue(LiteFeedCache.isHidden(null, "5", rules()))
        assertFalse(LiteFeedCache.isHidden("ORGANIC", "1", rules()))
        assertFalse(LiteFeedCache.isHidden(null, null, rules()))
    }
}
