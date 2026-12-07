package eu.kanade.translation.recognizer

import eu.kanade.translation.model.TranslationBlock
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ComicOcrEnhancerTest {

    private fun block(text: String, x: Float, y: Float, w: Float, h: Float) = TranslationBlock(
        text = text,
        translation = "",
        width = w,
        height = h,
        x = x,
        y = y,
        symHeight = 20f,
        symWidth = 18f,
        angle = 0f,
    )

    @Test
    fun `computeVerticalTileRanges keeps standard manga pages as single tile and slices tall webtoons with overlap`() {
        val standard = ComicOcrEnhancer.computeVerticalTileRanges(imgHeight = 1400)
        assertEquals(1, standard.size)
        assertEquals(0 until 1400, standard[0])

        val webtoon = ComicOcrEnhancer.computeVerticalTileRanges(imgHeight = 5000, tileHeight = 1600, overlap = 240)
        assertTrue(webtoon.size >= 4)
        assertEquals(0, webtoon.first().first)
        assertEquals(4999, webtoon.last().last)
        for (i in 0 until webtoon.size - 1) {
            val overlap = (webtoon[i].last + 1) - webtoon[i + 1].first
            assertTrue(overlap >= 240, "Expected overlap >= 240, got $overlap")
        }
    }

    @Test
    fun `computeOcrScaleFactor upscales dense CJK scans up to 850px`() {
        assertEquals(2.0f, ComicOcrEnhancer.computeOcrScaleFactor(500, 1200, TextRecognizerLanguage.JAPANESE))
        assertEquals(1.5f, ComicOcrEnhancer.computeOcrScaleFactor(750, 1400, TextRecognizerLanguage.JAPANESE))
        assertEquals(1.5f, ComicOcrEnhancer.computeOcrScaleFactor(800, 1600, TextRecognizerLanguage.KOREAN))
        assertEquals(1.0f, ComicOcrEnhancer.computeOcrScaleFactor(750, 1400, TextRecognizerLanguage.ENGLISH))
        assertEquals(1.0f, ComicOcrEnhancer.computeOcrScaleFactor(1200, 1600, TextRecognizerLanguage.CHINESE))
    }

    @Test
    fun `orderLinesForCjk orders vertical Japanese columns right-to-left without spaces`() {
        val lines = listOf(
            ComicOcrEnhancer.LineBox("死んでいる", left = 100f, top = 50f, width = 24f, height = 140f),
            ComicOcrEnhancer.LineBox("お前はもう", left = 140f, top = 48f, width = 24f, height = 140f),
        )
        val ordered = ComicOcrEnhancer.orderLinesForCjk(lines, TextRecognizerLanguage.JAPANESE)
        assertEquals("お前はもう死んでいる", ordered)
    }

    @Test
    fun `deduplicateOverlappingBlocks merges seam duplicates keeping longer text and keeps distinct bubbles`() {
        val partialAtSeam = block("これは", x = 100f, y = 1580f, w = 80f, h = 40f)
        val completeInNextTile = block("これは本当だ！", x = 98f, y = 1575f, w = 88f, h = 50f)
        val separateBubble = block("何！？", x = 400f, y = 1600f, w = 70f, h = 45f)

        val deduped = ComicOcrEnhancer.deduplicateOverlappingBlocks(
            listOf(partialAtSeam, completeInNextTile, separateBubble),
        )

        assertEquals(2, deduped.size)
        assertEquals("これは本当だ！", deduped[0].text)
        assertEquals("何！？", deduped[1].text)
    }

    @Test
    fun `reconstructVerticalColumnsFromSymbols fixes MLKit horizontal row misclustering in vertical manga`() {
        val symbols = listOf(
            // Row 1 (mis-clustered horizontally by MLKit: 死お)
            ComicOcrEnhancer.LineBox("死", left = 490f, top = 100f, width = 36f, height = 38f),
            ComicOcrEnhancer.LineBox("お", left = 560f, top = 100f, width = 36f, height = 38f),
            // Row 2 (ん前)
            ComicOcrEnhancer.LineBox("ん", left = 490f, top = 146f, width = 36f, height = 38f),
            ComicOcrEnhancer.LineBox("前", left = 560f, top = 146f, width = 36f, height = 38f),
            // Row 3 (では)
            ComicOcrEnhancer.LineBox("で", left = 490f, top = 192f, width = 36f, height = 38f),
            ComicOcrEnhancer.LineBox("は", left = 560f, top = 192f, width = 36f, height = 38f),
            // Row 4 (いも)
            ComicOcrEnhancer.LineBox("い", left = 490f, top = 238f, width = 36f, height = 38f),
            ComicOcrEnhancer.LineBox("も", left = 560f, top = 238f, width = 36f, height = 38f),
            // Row 5 (るう)
            ComicOcrEnhancer.LineBox("る", left = 490f, top = 284f, width = 36f, height = 38f),
            ComicOcrEnhancer.LineBox("う", left = 560f, top = 284f, width = 36f, height = 38f),
        )
        val reconstructed = ComicOcrEnhancer.reconstructVerticalColumnsFromSymbols(symbols)
        assertEquals("お前はもう死んでいる", reconstructed)
    }
}
