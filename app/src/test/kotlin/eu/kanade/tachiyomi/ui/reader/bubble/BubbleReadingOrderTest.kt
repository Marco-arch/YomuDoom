package eu.kanade.tachiyomi.ui.reader.bubble

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.floats.plusOrMinus
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class BubbleReadingOrderTest {

    private val detector = HeuristicBubbleDetector()
    private val fullPage = listOf(BubbleRect(0f, 0f, 1f, 1f))

    @Test
    fun `side by side bubbles are read right to left in RTL and left to right in LTR`() {
        val left = BubbleRect(0.10f, 0.20f, 0.30f, 0.40f)
        val right = BubbleRect(0.60f, 0.25f, 0.80f, 0.45f)

        detector.sortReadingOrder(listOf(left, right), fullPage, isRtl = true) shouldContainExactly
            listOf(right, left)
        detector.sortReadingOrder(listOf(left, right), fullPage, isRtl = false) shouldContainExactly
            listOf(left, right)
    }

    @Test
    fun `stacked bubbles are read top to bottom regardless of direction`() {
        val top = BubbleRect(0.10f, 0.10f, 0.30f, 0.20f)
        val bottom = BubbleRect(0.60f, 0.50f, 0.80f, 0.60f)

        detector.sortReadingOrder(listOf(bottom, top), fullPage, isRtl = true) shouldContainExactly
            listOf(top, bottom)
        detector.sortReadingOrder(listOf(bottom, top), fullPage, isRtl = false) shouldContainExactly
            listOf(top, bottom)
    }

    @Test
    fun `small vertical overlap is treated as separate rows`() {
        // Overlap of 0.02 against a min height of 0.20 is 10%, below the 25% row threshold.
        val upperLeft = BubbleRect(0.10f, 0.10f, 0.30f, 0.30f)
        val lowerRight = BubbleRect(0.60f, 0.28f, 0.80f, 0.48f)

        detector.sortReadingOrder(listOf(lowerRight, upperLeft), fullPage, isRtl = true) shouldContainExactly
            listOf(upperLeft, lowerRight)
    }

    @Test
    fun `panel order wins over vertical position`() {
        // RTL page: right column panel comes first, even though its bubble sits lower on the page.
        val rightPanel = BubbleRect(0.5f, 0f, 1f, 1f)
        val leftPanel = BubbleRect(0f, 0f, 0.5f, 1f)
        val lowBubbleRight = BubbleRect(0.60f, 0.70f, 0.80f, 0.80f)
        val highBubbleLeft = BubbleRect(0.10f, 0.10f, 0.30f, 0.20f)

        detector.sortReadingOrder(
            listOf(highBubbleLeft, lowBubbleRight),
            listOf(rightPanel, leftPanel),
            isRtl = true,
        ) shouldContainExactly listOf(lowBubbleRight, highBubbleLeft)
    }

    @Test
    fun `bubble outside every panel joins the nearest panel`() {
        val farPanel = BubbleRect(0.6f, 0.6f, 1f, 1f)
        val nearPanel = BubbleRect(0f, 0f, 0.4f, 0.4f)
        val inNear = BubbleRect(0.10f, 0.10f, 0.30f, 0.30f)
        val inFar = BubbleRect(0.65f, 0.85f, 0.75f, 0.95f)
        // Center (0.95, 0.5) is in no panel; it is closest to farPanel's center (0.8, 0.8).
        val stray = BubbleRect(0.90f, 0.45f, 1.0f, 0.55f)

        detector.sortReadingOrder(
            listOf(inNear, inFar, stray),
            listOf(farPanel, nearPanel),
            isRtl = false,
        ) shouldContainExactly listOf(stray, inFar, inNear)
    }

    @Test
    fun `zero or one bubble is returned unchanged`() {
        detector.sortReadingOrder(emptyList(), fullPage, isRtl = true).shouldBeEmpty()
        val only = BubbleRect(0.2f, 0.2f, 0.4f, 0.4f)
        detector.sortReadingOrder(listOf(only), fullPage, isRtl = true) shouldContainExactly listOf(only)
    }

    @Test
    fun `near duplicate bubbles keep only the larger one`() {
        val big = BubbleRect(0.10f, 0.10f, 0.40f, 0.40f)
        val almostSame = BubbleRect(0.11f, 0.11f, 0.40f, 0.40f)

        detector.deduplicateBubbles(listOf(almostSame, big)) shouldContainExactly listOf(big)
    }

    @Test
    fun `small bubble nested inside a larger one is dropped`() {
        val outer = BubbleRect(0.10f, 0.10f, 0.50f, 0.50f)
        val inner = BubbleRect(0.25f, 0.25f, 0.35f, 0.35f)

        detector.deduplicateBubbles(listOf(inner, outer)) shouldContainExactly listOf(outer)
    }

    @Test
    fun `separate bubbles are all kept`() {
        val a = BubbleRect(0.10f, 0.10f, 0.30f, 0.30f)
        val b = BubbleRect(0.60f, 0.60f, 0.90f, 0.90f)

        detector.deduplicateBubbles(listOf(a, b)) shouldContainExactlyInAnyOrder listOf(a, b)
    }

    @Test
    fun `iou covers identical, disjoint and partial overlap`() {
        val a = BubbleRect(0f, 0f, 0.4f, 0.4f)
        a.iou(a) shouldBe (1f plusOrMinus 0.0001f)
        a.iou(BubbleRect(0.5f, 0.5f, 0.9f, 0.9f)) shouldBe 0f
        // Intersection 0.2 x 0.4 = 0.08, union 0.16 + 0.16 - 0.08 = 0.24
        a.iou(BubbleRect(0.2f, 0f, 0.6f, 0.4f)) shouldBe (1f / 3f plusOrMinus 0.0001f)
    }

    @Test
    fun `padding is clamped to the page`() {
        val padded = BubbleRect(0.01f, 0.5f, 0.99f, 0.6f).padded(0.05f, 0.05f)
        padded.left shouldBe 0f
        padded.right shouldBe 1f
        padded.top shouldBe (0.45f plusOrMinus 0.0001f)
        padded.bottom shouldBe (0.65f plusOrMinus 0.0001f)
    }
}
