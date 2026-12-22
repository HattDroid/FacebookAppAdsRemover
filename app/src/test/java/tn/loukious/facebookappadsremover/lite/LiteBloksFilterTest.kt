package tn.loukious.facebookappadsremover.lite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiteBloksFilterTest {
    private val signals = LiteAdSignals(listOf("jst", "jr4"))
    private val ad = "(jst, \"https://example.com\", \"{}\")"

    private fun quote(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""
    private fun item(id: String, script: String) = """{"id":"$id","payload":{"n":1.0,"on":${quote(script)}}}"""
    private fun page(vararg items: Pair<String, String>) =
        """{"path":"p/1","templates":[${items.joinToString(",") { item(it.first, it.second) }}],""" +
            """"children":[${items.joinToString(",") { "\"${it.first}\"" }}]}"""
    private fun response(app: String, vararg pages: String) =
        """{"component_query_responses":[{"metadata":{"app_id":"$app"},"initial_response":{"payload":"{}"},""" +
            """"extensions":{"edges":[${pages.withIndex().joinToString(",") { (i, p) ->
                """{"node":{"is_final":${i == pages.lastIndex},"components":${quote(p)}}}"""
            }}]}}]}"""

    private fun filter(text: String, enabled: (String?) -> Boolean = { true }) =
        LiteBloksFilter.filter(text, enabled, signals::isAd)

    @Test fun `an ad between reels is cut and the rest is untouched`() {
        val before = response("x.reels", page("a" to "(f 1)", "b" to ad, "c" to "(f \"é\\n\")"))
        val result = filter(before)!!
        assertEquals(1, result.removed)
        assertEquals(response("x.reels", page("a" to "(f 1)", "c" to "(f \"é\\n\")")), result.text)
    }

    @Test fun `an entry with only an ad stays, empty, with its final flag`() {
        val result = filter(response("x.reels", page("a" to "(f 1)"), page("b" to ad)))!!
        assertEquals(response("x.reels", page("a" to "(f 1)"), page()), result.text)
        assertTrue("\"is_final\":true" in result.text)
    }

    @Test fun `follow-up messages are filtered in both shapes`() {
        val items = quote(page("a" to "(f 1)", "b" to ad))
        val left = quote(page("a" to "(f 1)"))
        assertEquals("""{"is_final":false,"components":$left}""",
            filter("""{"is_final":false,"components":$items}""")!!.text)
        assertEquals("""{"components":{"is_final":true,"components":$left}}""",
            filter("""{"components":{"is_final":true,"components":$items}}""")!!.text)
    }

    @Test fun `nothing to remove or switched off returns null`() {
        assertNull(filter(response("x.reels", page("a" to "(f 1)"))))
        assertNull(filter(response("x.reels", page("b" to ad))) { false })
        assertNull(filter("""{"other":[1,true,null]}"""))
    }

    @Test fun `a shared template that is not an item stays`() {
        val text = page("a" to "(f 1)").replace("\"templates\":[", "\"templates\":[" + item("shared", ad) + ",")
        assertNull(filter(response("x.reels", text)))
    }

    @Test(expected = RuntimeException::class)
    fun `cut off input throws`() {
        filter(response("x.reels", page("b" to ad)).dropLast(20))
    }

    @Test fun `ad actions and ad fields count, look-alikes do not`() {
        fun isAd(s: String) = LiteAdSignals(listOf("jst")).isAd(s)
        assertTrue(isAd("(jst \\\"https://x\\\")"))
        assertTrue(isAd("(bk.action.fblite.ads.OpenUrlWithLaunchSource, (f 1), \"\")"))
        assertTrue(isAd("""{\"is_ad\":true}"""))
        assertTrue(isAd("""{"ad_id":"120210000000"}"""))
        assertTrue(isAd("""{\\"text\\":\\"Sponsored\\"}"""))
        assertFalse(isAd("""{\\"text\\":\\"Sponsored by my dad\\"}"""))
        assertFalse(isAd("that was close (jst kidding)"))
        assertFalse(isAd("(jstx \"a\")"))
        assertFalse(isAd("""{"is_ad":false,"ad_id":"","thread_id":"120210000000"}"""))
        assertFalse(isAd("""{"ad_id":null}"""))
    }

    @Test fun `signals that match most items are no longer trusted`() {
        val s = LiteAdSignals(listOf("jst"))
        repeat(10) { s.isAd(ad) }
        assertTrue(s.distrusted)
        assertFalse(s.isAd(ad))
        val normal = LiteAdSignals(listOf("jst"))
        repeat(40) { normal.isAd(if (it % 5 == 0) ad else "(f 1)") }
        assertFalse(normal.distrusted)
        // One signal that wears out does not take the others with it.
        val mixed = LiteAdSignals(listOf("jst"))
        repeat(10) { mixed.isAd("""{"text":"Sponsored"}""") }
        assertFalse(mixed.isAd("""{"text":"Sponsored"}"""))
        assertTrue(mixed.isAd(ad))
    }
}
