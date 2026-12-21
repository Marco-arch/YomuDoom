package eu.kanade.tachiyomi.ui.reader.bubble

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.floats.plusOrMinus
import io.kotest.matchers.floats.shouldBeGreaterThan
import io.kotest.matchers.floats.shouldBeLessThan
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class DarkBubbleDetectionTest {

    private val detector = HeuristicBubbleDetector()
    private val w = 400
    private val h = 600

    @Test
    fun `dark bubble with light text is detected`() {
        val luma = grayPage()
        drawDarkBubbleWithText(luma, 60, 80, 200, 180)

        val bubbles = detector.detectBubblesFromLuma(luma, w, h)

        bubbles shouldHaveSize 1
        // Bounds are the component box plus the detector's 1.5% / 1.2% padding.
        val b = bubbles.single()
        b.left shouldBe (60f / w - 0.015f plusOrMinus 0.003f)
        b.top shouldBe (80f / h - 0.012f plusOrMinus 0.003f)
        b.right shouldBe (200f / w + 0.015f plusOrMinus 0.003f)
        b.bottom shouldBe (180f / h + 0.012f plusOrMinus 0.003f)
    }

    @Test
    fun `dark blob without text is ignored`() {
        val luma = grayPage()
        fillRect(luma, 60, 80, 200, 180, 15)

        detector.detectBubblesFromLuma(luma, w, h).shouldBeEmpty()
    }

    @Test
    fun `white blob without text is ignored`() {
        val luma = grayPage()
        fillRect(luma, 60, 80, 200, 180, 250)

        detector.detectBubblesFromLuma(luma, w, h).shouldBeEmpty()
    }

    @Test
    fun `white and dark bubbles on the same page are both detected`() {
        val luma = grayPage()
        drawWhiteBubbleWithText(luma, 50, 60, 150, 150)
        drawDarkBubbleWithText(luma, 230, 350, 360, 450)

        val bubbles = detector.detectBubblesFromLuma(luma, w, h)

        bubbles shouldHaveSize 2
        bubbles.count { it.centerX < 0.5f && it.centerY < 0.5f } shouldBe 1
        bubbles.count { it.centerX > 0.5f && it.centerY > 0.5f } shouldBe 1
    }

    @Test
    fun `dark bubbles follow panel reading order`() {
        // White page, two gray panels side by side split by a 20px gutter.
        val luma = IntArray(w * h) { 255 }
        fillRect(luma, 20, 20, 190, 580, 110)
        fillRect(luma, 210, 20, 380, 580, 110)
        // Left bubble sits higher than the right one, so plain top-to-bottom would read it first.
        drawDarkBubbleWithText(luma, 40, 60, 170, 160)
        drawDarkBubbleWithText(luma, 230, 300, 360, 400)

        val rtl = detector.detectFromLuma(luma, w, h, isRtl = true)
        rtl shouldHaveSize 2
        rtl[0].centerX shouldBeGreaterThan 0.5f
        rtl[1].centerX shouldBeLessThan 0.5f

        val ltr = detector.detectFromLuma(luma, w, h, isRtl = false)
        ltr shouldHaveSize 2
        ltr[0].centerX shouldBeLessThan 0.5f
        ltr[1].centerX shouldBeGreaterThan 0.5f
    }

    /** Mid-gray artwork: neither a white nor a dark bubble candidate. */
    private fun grayPage() = IntArray(w * h) { 110 }

    private fun fillRect(luma: IntArray, l: Int, t: Int, r: Int, b: Int, value: Int) {
        for (y in t until b) {
            val row = y * w
            for (x in l until r) {
                luma[row + x] = value
            }
        }
    }

    private fun drawDarkBubbleWithText(luma: IntArray, l: Int, t: Int, r: Int, b: Int) {
        fillRect(luma, l, t, r, b, 15)
        // Light "text" strokes, too thin to be bubbles themselves
        fillRect(luma, l + 15, t + 18, r - 15, t + 26, 240)
        fillRect(luma, l + 15, t + 34, r - 20, t + 42, 240)
        fillRect(luma, l + 15, t + 50, r - 25, t + 58, 240)
    }

    private fun drawWhiteBubbleWithText(luma: IntArray, l: Int, t: Int, r: Int, b: Int) {
        fillRect(luma, l, t, r, b, 20)
        fillRect(luma, l + 3, t + 3, r - 3, b - 3, 250)
        fillRect(luma, l + 15, t + 18, r - 15, t + 26, 20)
        fillRect(luma, l + 15, t + 34, r - 20, t + 42, 20)
        fillRect(luma, l + 15, t + 50, r - 25, t + 58, 20)
    }
}
