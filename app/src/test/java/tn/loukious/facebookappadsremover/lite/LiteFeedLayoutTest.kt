package tn.loukious.facebookappadsremover.lite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Stand-ins with the shape of Lite's node classes. */
internal open class FakeNode(
    @JvmField var kind: Byte = 0,
    @JvmField var unit: Int = 0,
    @JvmField var height: Int = 0,
    @JvmField var y: Int = 0,
    @JvmField var x: Int = 0,
    @JvmField var width: Short = 0,
) {
    @JvmField var meta: FakeMetadata? = null
    @JvmField var parent: FakeNode? = null
    private var savedHeight: Int? = null
    private var savedY: Int? = null
    private var savedX: Int? = null

    fun setHeight(value: Int?) {
        if (value == null) { savedHeight?.let { height = it }; savedHeight = null; return }
        if (savedHeight == null) savedHeight = height
        height = value
    }

    fun setY(value: Int?) {
        if (value == null) { savedY?.let { y = it }; savedY = null; return }
        if (savedY == null) savedY = y
        y = value
    }

    fun originalY(): Int = savedY ?: y

    fun setX(value: Int?) {
        if (value == null) { savedX?.let { x = it }; savedX = null; return }
        if (savedX == null) savedX = x
        x = value
    }

    fun originalX(): Int = savedX ?: x
}

internal class FakeText(@JvmField var text: String?, unit: Int = 0) : FakeNode(0, unit, 10, 0)

internal class FakeWrapper(@JvmField var content: FakeNode?, @JvmField var next: FakeNode? = null) : FakeNode()

internal class FakeMetadata(@JvmField var key: String?, @JvmField var gap: String?)

internal class FakeContainer(
    vararg rows: FakeNode, kind: Byte = 0, height: Int = 0, y: Int = 0,
) : FakeNode(kind, 0, height, y) {
    private val list = arrayListOf(*rows)
    val queued = ArrayList<Pair<Int, Boolean>>()
    fun children(): ArrayList<FakeNode> = list
    fun notifyChild(node: FakeNode, index: Int, moved: Boolean) {
        check(list[index] === node)
        queued += index to moved
    }
}

class LiteFeedLayoutTest {
    private val node = FakeNode::class.java.name
    private val symbols = LiteFeedSymbols(
        binderClass = "b", commitMethod = "c", hostField = "h", hostClass = "H",
        bindMethod = "m", containerField = "f",
        containerClass = FakeContainer::class.java.name,
        notifyMethod = "notifyChild", childrenMethod = "children",
        nodeClass = node, kindField = "kind", unitField = "unit",
        heightField = "height", yField = "y", widthField = "width", xField = "x",
        setHeightMethod = "setHeight", setYMethod = "setY", setXMethod = "setX",
        originalYMethod = "originalY", originalXMethod = "originalX",
        metadataOwner = node, metadataField = "meta",
        metadataClass = FakeMetadata::class.java.name, metadataStrings = listOf("key", "gap"),
        preloadClass = "p", preloadMethods = listOf("a", "b"),
    )
    private val layout = LiteFeedLayout(symbols, javaClass.classLoader!!)

    private val ads = LiteFeedRules(true, setOf("SPONSORED"))

    private fun FakeContainer.boxes() = children().map { it.y to it.height }

    @Test fun sponsoredRowCollapsesAndLaterRowsMoveUp() {
        val feed = FakeContainer(
            FakeNode(1, 1, 100, 0), FakeNode(2, 2, 300, 100), FakeNode(1, 3, 200, 400),
        )
        assertEquals(1, layout.collapse(feed, ads, queue = true))
        assertEquals(listOf(0 to 100, 100 to 0, 100 to 200), feed.boxes())
        assertEquals(listOf(1 to false, 2 to true), feed.queued)
        assertEquals(100, feed.children()[2].originalY())
    }

    private fun story(unit: Int, y: Int, text: String?, kind: Byte = 0) =
        FakeContainer(FakeContainer(FakeText(text), height = 20), kind = kind, height = 100, y = y)
            .apply { this.unit = unit }

    @Test fun labelMarksAStoryTheServerDidNotTag() {
        val feed = FakeContainer(story(1, 0, "Sponsored friends"), story(2, 100, "Sponsored · "), story(3, 200, null))
        assertEquals(1, layout.collapse(feed, ads, queue = false))
        assertEquals(listOf(0 to 100, 100 to 0, 100 to 100), feed.boxes())
        assertEquals(0, layout.collapse(feed, ads, queue = false))
    }

    @Test fun labelTakesAllRowsOfItsStoryEvenWhenTaggedOrganic() {
        val feed = FakeContainer(
            story(1, 0, "a"), story(2, 100, "Sponsored", kind = 3), FakeNode(3, 2, 50, 200), FakeNode(3, 4, 30, 250),
        )
        assertEquals(2, layout.collapse(feed, ads, queue = false))
        assertEquals(listOf(0 to 100, 100 to 0, 100 to 0, 100 to 30), feed.boxes())
    }

    @Test fun labelInsideAPageOrAScrollingListHidesNothingAround() {
        val tab = FakeContainer(story(1, 0, "Sponsored"), story(2, 100, "a"), height = 200)
        val page = FakeContainer(FakeNode(1, 9, 500, 0), story(1, 500, "Sponsored"), height = 200, y = 200)
        val feed = FakeContainer(tab, page)
        assertEquals(0, layout.collapse(feed, ads, queue = false))
    }

    @Test fun labelIsFoundInsideWrappers() {
        val wrapper = FakeWrapper(FakeText("Sponsored")).apply { content!!.parent = this }
        val feed = FakeContainer(
            FakeContainer(wrapper, height = 100).apply { unit = 1 }, story(2, 100, "a"),
        )
        assertEquals(1, layout.collapse(feed, ads, queue = false))
        assertEquals(listOf(0 to 0, 0 to 100), feed.boxes())
    }

    @Test fun referencesOutOfAStoryAreNotFollowed() {
        val ad = story(2, 100, "Sponsored")
        val organic = FakeContainer(FakeWrapper(null, next = ad), height = 100).apply { unit = 1 }
        val feed = FakeContainer(organic, ad)
        ad.parent = feed
        organic.children()[0].parent = organic
        organic.parent = feed
        assertEquals(1, layout.collapse(feed, ads, queue = false))
        assertEquals(listOf(0 to 100, 100 to 0), feed.boxes())
    }

    @Test fun storiesAndReelsWithoutACategoryAreFoundByContent() {
        val reelsData = "{\"player_suborigin\":\"FB_SHORTS_NATIVE_IN_FEED_UNIT\"}"
        fun feed() = FakeContainer(
            story(1, 0, "Create story"), story(2, 100, reelsData), story(3, 200, "my stories"), story(4, 300, "Reels"),
        )
        fun hidden(vararg names: String) = feed().let {
            layout.collapse(it, LiteFeedRules(false, names.toSet()), queue = false)
            it.children().withIndex().filter { (_, row) -> row.height == 0 }.map { (i, _) -> i }
        }
        assertEquals(listOf(0), hidden("FB_STORIES"))
        assertEquals(listOf(1, 3), hidden("FB_SHORTS"))
        assertEquals(emptyList<Int>(), hidden("PYMK"))
    }

    private fun hiddenIn(rows: FakeContainer, rules: LiteFeedRules): List<Int> {
        layout.collapse(rows, rules, queue = false)
        return rows.children().withIndex().filter { (_, row) -> row.height == 0 }.map { (i, _) -> i }
    }

    @Test fun aiPostsAndKeywordsAreHidden() {
        fun feed() = FakeContainer(
            story(1, 0, "2 h · AI info"), story(2, 100, "I like AI info pages"), story(3, 200, "Win a FREE phone"),
            story(4, 300, "https://example.com/free"),
        )
        assertEquals(listOf(0), hiddenIn(feed(), LiteFeedRules(false, emptySet(), aiContent = true)))
        assertEquals(listOf(2), hiddenIn(feed(), LiteFeedRules(false, emptySet(), keywords = listOf("free"))))
        assertEquals(emptyList<Int>(), hiddenIn(feed(), LiteFeedRules(false, emptySet())))
    }

    private fun unit(y: Int, text: String) = FakeText(
        """{"layout":{"bloks_payload":{"tree":{"\u3408":{" ":[{"\u3417":{")":"$text"}}],"#":"(f43 \\"stories\\" \\"reels\\")","x":"stories"}}}}}""",
    ).also { it.height = 400; it.width = 1000; it.y = y }

    @Test fun embeddedUnitsAreReadInside() {
        fun feed() = FakeContainer(
            unit(0, "Create story"), unit(400, "Hello, a normal post"), unit(800, "Sponsored"), unit(1200, "2 h \u00b7 AI info"),
            unit(1600, "Win a FREE phone"),
        )
        assertEquals(listOf(2), hiddenIn(feed(), ads))
        assertEquals(listOf(0), hiddenIn(feed(), LiteFeedRules(false, setOf("FB_STORIES"))))
        assertEquals(listOf(3), hiddenIn(feed(), LiteFeedRules(false, emptySet(), aiContent = true)))
        assertEquals(listOf(4), hiddenIn(feed(), LiteFeedRules(false, emptySet(), keywords = listOf("free"))))
        assertEquals(emptyList<Int>(), hiddenIn(feed(), LiteFeedRules(false, setOf("FB_SHORTS"))))
    }

    @Test fun aUnitThatIsTheWholePageStays() {
        assertEquals(emptyList<Int>(), hiddenIn(FakeContainer(unit(0, "Sponsored")), ads))
    }

    @Test fun styledTextIsReadWithoutItsStyles() {
        val style = "\\8" + "x".repeat(52)
        assertEquals("Sponsored", LiteText.plain(style + "Sponsored" + "\\71f"))
        assertEquals("a\\b", LiteText.plain("a\\/b"))
        val feed = FakeContainer(story(1, 0, "a"), story(2, 100, style + "Sponsored"))
        assertEquals(1, layout.collapse(feed, ads, queue = false))
    }

    @Test fun recordingKeepsNoText() {
        assertEquals("len12", LiteRecorder.text("Jane Doe 123"))
        assertEquals("len9/AD", LiteRecorder.text("Sponsored"))
        val json = "{\"name\":\"Jane\",\"player_suborigin\":\"FB_SHORTS_IN_FEED_UNIT\"}"
        assertEquals("len${json.length}/REELS/FB_SHORTS_IN_FEED_UNIT/.name/.player_suborigin", LiteRecorder.text(json))
    }

    @Test fun tabBarsAreNotTakenForATray() {
        val bar = story(1, 0, "Reels").apply { width = 1080 }
        assertEquals(0, layout.collapse(FakeContainer(bar), LiteFeedRules(false, setOf("FB_SHORTS")), queue = false))
    }

    @Test fun labelIsIgnoredWithAdsAllowed() {
        val feed = FakeContainer(story(2, 0, "Sponsored"))
        assertEquals(0, layout.collapse(feed, LiteFeedRules(false, setOf("FB_SHORTS")), queue = false))
    }

    @Test fun labelThatArrivesLaterStillCounts() {
        val late = FakeText(null)
        val feed = FakeContainer(FakeContainer(late, height = 100).apply { unit = 5 })
        assertEquals(0, layout.collapse(feed, ads, queue = false))
        late.text = "Sponsored"
        assertEquals(1, layout.collapse(feed, ads, queue = false))
    }

    @Test fun onlyTheLabelItselfMatches() {
        for (yes in listOf("Sponsored", " Sponsored · ", "Sponsored · Paid for by X", "\u200ESponsorisé", "Được tài trợ", "広告"))
            assertEquals(yes, true, LiteAdLabel.matches(yes))
        for (no in listOf("", "·", "Sponsored by my dad", "Not sponsored", "sponsoredcontent", "Is this Sponsored"))
            assertEquals(no, false, LiteAdLabel.matches(no))
    }

    @Test fun secondPassChangesNothing() {
        val feed = FakeContainer(FakeNode(2, 1, 300, 0), FakeNode(1, 2, 200, 300))
        layout.collapse(feed, ads, queue = false)
        assertEquals(0, layout.collapse(feed, ads, queue = true))
        assertEquals(listOf(0 to 0, 0 to 200), feed.boxes())
        assertEquals(emptyList<Pair<Int, Boolean>>(), feed.queued)
    }

    @Test fun organicFeedIsUntouched() {
        val feed = FakeContainer(FakeNode(1, 1, 100, 0), FakeNode(0, 0, 50, 100), FakeNode(3, 2, 70, 150))
        assertEquals(0, layout.collapse(feed, ads, queue = true))
        assertEquals(listOf(0 to 100, 100 to 50, 150 to 70), feed.boxes())
    }

    @Test fun eitherTheServerKindOrTheCategoryMarksAnAd() {
        val byNumber = FakeNode(0, 1, 100, 0).apply { meta = FakeMetadata("k", "5") }
        val byName = FakeNode(3, 2, 100, 100).apply { meta = FakeMetadata("SPONSORED", null) }
        val other = FakeNode(0, 3, 100, 200).apply { meta = FakeMetadata("k", "1") }
        val feed = FakeContainer(byNumber, byName, other)
        assertEquals(2, layout.collapse(feed, ads, queue = false))
        assertEquals(listOf(0 to 0, 0 to 0, 0 to 100), feed.boxes())
    }

    @Test fun categorySwitchesWorkWithoutTheAdSwitch() {
        val reels = FakeNode(1, 1, 100, 0).apply { meta = FakeMetadata("k", "12") }
        val feed = FakeContainer(reels, FakeNode(2, 2, 50, 100), FakeNode(1, 3, 20, 150))
        assertEquals(0, layout.collapse(feed, LiteFeedRules(false, emptySet()), queue = false))
        assertEquals(1, layout.collapse(feed, LiteFeedRules(false, setOf("FB_SHORTS")), queue = false))
        assertEquals(listOf(0 to 0, 0 to 50, 50 to 20), feed.boxes())
    }

    @Test fun wrapperCollapsesOnlyWhenItsContentAgrees() {
        val ad = FakeContainer(FakeNode(2, 1, 80, 0), FakeNode(0, 1, 20, 80), height = 100)
        val mixed = FakeContainer(FakeNode(2, 2, 80, 0), FakeNode(1, 3, 20, 80), height = 100, y = 100)
        val feed = FakeContainer(ad, mixed)
        assertEquals(1, layout.collapse(feed, ads, queue = false))
        assertEquals(listOf(0 to 0, 0 to 100), feed.boxes())
    }

    @Test fun untypedRowsOfTheSameStoryGoWithIt() {
        val feed = FakeContainer(
            FakeNode(0, 7, 30, 0), FakeNode(2, 7, 100, 30), FakeNode(0, 7, 20, 130),
            FakeNode(0, 0, 10, 150), FakeNode(1, 7, 50, 160),
        )
        assertEquals(3, layout.collapse(feed, ads, queue = false))
        assertEquals(listOf(0 to 0, 0 to 0, 0 to 0, 0 to 10, 10 to 50), feed.boxes())
    }

    @Test fun gridNeighboursAreNeverOverlapped() {
        val feed = FakeContainer(
            FakeNode(2, 1, 100, 0, 0, 50), FakeNode(1, 2, 100, 0, 50, 50),
            FakeNode(1, 3, 100, 100, 0, 50), FakeNode(1, 4, 100, 100, 50, 50),
        )
        assertEquals(1, layout.collapse(feed, ads, queue = false))
        assertEquals(listOf(0 to 0, 0 to 100, 100 to 100, 100 to 100), feed.boxes())
        assertEquals(listOf(0, 50, 0, 50), feed.children().map { it.x })
    }

    @Test fun sidewaysRowClosesItsGap() {
        val tray = FakeContainer(
            FakeNode(1, 1, 100, 0, 0, 50), FakeNode(2, 2, 100, 0, 50, 50), FakeNode(1, 3, 100, 0, 100, 50),
        )
        layout.collapse(tray, ads, queue = false)
        assertEquals(listOf(0, 50, 50), tray.children().map { it.x })
        assertEquals(50, tray.children()[2].originalX())
    }

    @Test fun scrollingListInsideARowIsNotTakenForAnAd() {
        val list = FakeContainer(FakeNode(2, 1, 300, 0), FakeNode(0, 0, 300, 300), height = 400)
        assertEquals(0, layout.collapse(FakeContainer(list), ads, queue = false))
        assertEquals(400, list.height)
    }

    @Test fun screensAreFilteredAtAnyDepth() {
        val inner = FakeContainer(FakeNode(2, 1, 60, 0), FakeNode(1, 2, 40, 60), height = 100)
        val page = FakeContainer(inner, FakeNode(2, 3, 50, 100), FakeNode(1, 4, 50, 150))
        assertEquals(2, layout.collapseTree(page, ads))
        assertEquals(listOf(0 to 0, 0 to 40), inner.boxes())
        assertEquals(listOf(0 to 100, 100 to 0, 100 to 50), page.boxes())
        assertEquals(0, layout.collapseTree(page, ads))
    }

    @Test fun screensLeaveListsToTheirBinder() {
        val feed = FakeContainer(FakeNode(1, 1, 50, 0))
        layout.collapse(feed, ads, queue = false)
        feed.children() += FakeNode(2, 2, 70, 50)
        assertEquals(0, layout.collapseTree(feed, ads))
        assertEquals(1, layout.collapse(feed, ads, queue = true))
    }

    @Test fun activePositionOverrideMovesWithItsOriginal() {
        val moved = FakeNode(1, 2, 50, 100).apply { setY(130) }
        val feed = FakeContainer(FakeNode(2, 1, 100, 0), moved)
        layout.collapse(feed, ads, queue = false)
        assertEquals(30, moved.y)
        assertEquals(0, moved.originalY())
    }

    @Test fun nonContainersAreIgnored() {
        assertEquals(0, layout.collapse(null, ads, queue = true))
        assertEquals(0, layout.collapse(FakeNode(2, 1, 100, 0), ads, queue = true))
    }

    @Test fun symbolsSurviveTheCache() {
        assertEquals(symbols, LiteFeedSymbols.decode(symbols.encode()))
        assertNull(LiteFeedSymbols.decode("a;b"))
        assertNull(LiteFeedSymbols.decode(""))
    }
}
