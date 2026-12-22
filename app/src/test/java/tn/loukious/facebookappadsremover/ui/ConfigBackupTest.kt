package tn.loukious.facebookappadsremover.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import tn.loukious.facebookappadsremover.core.Settings

class ConfigBackupTest {
    private fun file(settings: String) = """{"format":"fbar-settings-1","settings":{$settings}}"""

    @Test fun everySettingSurvivesTheRoundTrip() {
        val all = (TOGGLE_SECTIONS.flatMap { it.toggles } + DEBUG_TOGGLES)
            .associate { it.key to (!it.default as Any) } +
            mapOf(Settings.FEED_KEYWORDS to "a \"b\", été\nc", Settings.VIDEO_SPEED to "1.5")
        assertEquals(all, ConfigBackup.decode(ConfigBackup.encode(all)))
    }

    @Test fun otherFilesAreRejected() {
        for (text in listOf("", "hello", "[]", "{}", """{"files":{"a":"b"}}""", file(""), file("\"x\":true")))
            assertNull(text, ConfigBackup.decode(text))
    }

    @Test fun unknownKeysAndWrongTypesAreLeftOut() {
        val text = file(
            "\"ads.reels\":false,\"ads.stories\":\"yes\",\"nope\":true,\"media.video.speed\":\"99\",\"feed.keywords\":1",
        )
        assertEquals(mapOf<String, Any>(Settings.ADS_REELS to false), ConfigBackup.decode(text))
    }
}
