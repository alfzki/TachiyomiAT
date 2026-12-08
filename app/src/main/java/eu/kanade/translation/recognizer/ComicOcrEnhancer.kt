package eu.kanade.translation.recognizer

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import com.google.mlkit.vision.text.Text
import eu.kanade.translation.model.TranslationBlock

/**
 * Priority 4 CJK Comic OCR Enhancer:
 * - Overlapping vertical tiling for tall Korean/Chinese webtoon strips so ML Kit never downscales text to unreadable sizes.
 * - CJK-aware upscaling & ColorMatrix contrast enhancement for dense Kanji/Hanzi/Hangul strokes.
 * - Inverted-color pass for white-on-black narration boxes and dark comic speech bubbles.
 * - Right-to-left vertical line reordering inside Japanese/Chinese TextBlocks.
 * - IoU / containment deduplication across tile seams and multi-pass OCR detections.
 */
object ComicOcrEnhancer {

    const val WEBTOON_TILING_MIN_HEIGHT = 2200
    const val DEFAULT_TILE_HEIGHT = 1600
    const val DEFAULT_TILE_OVERLAP = 240
    const val MIN_SINGLE_CHAR_CONFIDENCE = 0.35f

    /**
     * Slices a tall image into overlapping vertical Y-ranges [top, bottom) so no bubble at a tile seam is lost.
     */
    fun computeVerticalTileRanges(
        imgHeight: Int,
        tileHeight: Int = DEFAULT_TILE_HEIGHT,
        overlap: Int = DEFAULT_TILE_OVERLAP,
    ): List<IntRange> {
        if (imgHeight <= 0) return emptyList()
        if (imgHeight <= WEBTOON_TILING_MIN_HEIGHT || tileHeight <= overlap) {
            return listOf(0 until imgHeight)
        }

        val step = (tileHeight - overlap).coerceAtLeast(1)
        val ranges = mutableListOf<IntRange>()
        var top = 0
        while (top < imgHeight) {
            val bottom = (top + tileHeight).coerceAtMost(imgHeight)
            ranges.add(top until bottom)
            if (bottom >= imgHeight) break
            top += step
        }
        return ranges
    }

    /**
     * Computes optimal upscaling factor before OCR.
     * Dense CJK strokes (Kanji/Hanzi/Hangul) benefit from upscaling even on medium-width scans (600-850px).
     */
    fun computeOcrScaleFactor(
        origWidth: Int,
        tileHeight: Int,
        fromLang: TextRecognizerLanguage,
    ): Float {
        if (origWidth <= 0 || tileHeight <= 0 || tileHeight > 4096) return 1.0f
        val isCjk = fromLang == TextRecognizerLanguage.JAPANESE ||
            fromLang == TextRecognizerLanguage.CHINESE ||
            fromLang == TextRecognizerLanguage.KOREAN

        return when {
            origWidth < 600 -> 2.0f
            isCjk && origWidth in 600..850 && tileHeight <= 2400 -> 1.5f
            else -> 1.0f
        }
    }

    /**
     * Enhances contrast slightly using Android ColorMatrix to sharpen faded scans and screentone text.
     */
    fun enhanceContrastBitmap(
        source: Bitmap,
        contrast: Float = 1.22f,
        brightness: Float = -10f,
    ): Bitmap {
        val output = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val translate = (-.5f * contrast + .5f) * 255f + brightness
        val matrix = ColorMatrix(
            floatArrayOf(
                contrast, 0f, 0f, 0f, translate,
                0f, contrast, 0f, 0f, translate,
                0f, 0f, contrast, 0f, translate,
                0f, 0f, 0f, 1f, 0f,
            ),
        )
        val paint = Paint().apply {
            colorFilter = ColorMatrixColorFilter(matrix)
            isFilterBitmap = true
        }
        canvas.drawBitmap(source, 0f, 0f, paint)
        return output
    }

    /**
     * Creates a color-inverted high-contrast copy to detect white text on dark/black comic bubbles.
     */
    fun invertBitmapForDarkBubbles(source: Bitmap): Bitmap {
        val output = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val matrix = ColorMatrix(
            floatArrayOf(
                -1f, 0f, 0f, 0f, 255f,
                0f, -1f, 0f, 0f, 255f,
                0f, 0f, -1f, 0f, 255f,
                0f, 0f, 0f, 1f, 0f,
            ),
        )
        val paint = Paint().apply {
            colorFilter = ColorMatrixColorFilter(matrix)
            isFilterBitmap = true
        }
        canvas.drawBitmap(source, 0f, 0f, paint)
        return output
    }

    /**
     * Reorders vertical lines right-to-left inside a single ML Kit TextBlock for Japanese/Chinese manga.
     * Also detects when ML Kit mis-clustered a tall vertical CJK block into horizontal 2-3 char rows
     * (e.g. reading "死お / ん前 / では" across two vertical columns) and reconstructs the true
     * right-to-left vertical columns directly from character symbol coordinates.
     */
    fun extractOrderedBlockText(
        block: Text.TextBlock,
        fromLang: TextRecognizerLanguage,
    ): String {
        val isVerticalCjk = fromLang == TextRecognizerLanguage.JAPANESE ||
            fromLang == TextRecognizerLanguage.CHINESE
        if (!isVerticalCjk || block.lines.size <= 1) {
            return block.text
        }

        val linesWithBounds = block.lines.mapNotNull { line ->
            val rect = line.boundingBox ?: return@mapNotNull null
            line to rect
        }
        if (linesWithBounds.size <= 1) return block.text

        val verticalCount = linesWithBounds.count { (_, rect) ->
            rect.height() > rect.width() * 1.15f
        }
        if (verticalCount * 2 >= linesWithBounds.size) {
            // Vertical CJK columns inside one bubble: read right-to-left, no spaces between columns
            return linesWithBounds
                .sortedWith(
                    compareByDescending<Pair<Text.Line, android.graphics.Rect>> {
                        it.second.left
                    }.thenBy { it.second.top },
                )
                .joinToString("") { it.first.text.trim() }
        }

        // Check if ML Kit mis-clustered a tall vertical CJK bubble into short horizontal rows
        val blockBounds = block.boundingBox
        if (blockBounds != null &&
            blockBounds.height() > blockBounds.width() * 1.15f &&
            linesWithBounds.size >= 2
        ) {
            val symbolBoxes = block.lines.flatMap { line ->
                line.elements.flatMap { elem ->
                    val syms = elem.symbols
                    if (syms.isNotEmpty()) {
                        syms.mapNotNull { sym ->
                            val r = sym.boundingBox ?: return@mapNotNull null
                            LineBox(
                                text = sym.text,
                                left = r.left.toFloat(),
                                top = r.top.toFloat(),
                                width = r.width().toFloat(),
                                height = r.height().toFloat(),
                            )
                        }
                    } else {
                        val r = elem.boundingBox
                        if (r != null) {
                            listOf(
                                LineBox(
                                    text = elem.text,
                                    left = r.left.toFloat(),
                                    top = r.top.toFloat(),
                                    width = r.width().toFloat(),
                                    height = r.height().toFloat(),
                                ),
                            )
                        } else {
                            emptyList()
                        }
                    }
                }
            }
            val reconstructed = reconstructVerticalColumnsFromSymbols(symbolBoxes)
            if (reconstructed != null) {
                return reconstructed
            }
        }

        // Horizontal CJK lines: read top-to-bottom
        return linesWithBounds
            .sortedWith(compareBy<Pair<Text.Line, android.graphics.Rect>> { it.second.top }.thenBy { it.second.left })
            .joinToString("") { it.first.text.trim() }
    }

    /**
     * Reconstructs right-to-left vertical CJK columns from individual character bounding boxes.
     * Returns null if symbols do not form at least 2 distinct vertical columns.
     */
    internal fun reconstructVerticalColumnsFromSymbols(symbols: List<LineBox>): String? {
        val valid = symbols.filter { it.text.isNotBlank() && it.width > 0f && it.height > 0f }
        if (valid.size < 4) return null

        val sortedWidths = valid.map { it.width }.sorted()
        val medianWidth = sortedWidths[sortedWidths.size / 2].coerceAtLeast(8f)
        val colTolerance = medianWidth * 0.55f

        val columns = mutableListOf<MutableList<LineBox>>()
        // Group symbols into vertical columns by centerX
        for (sym in valid.sortedByDescending { it.left + it.width / 2f }) {
            val symCenterX = sym.left + sym.width / 2f
            val matchingCol = columns.find { col ->
                val colCenterX = col.map { it.left + it.width / 2f }.average().toFloat()
                kotlin.math.abs(symCenterX - colCenterX) <= colTolerance
            }
            if (matchingCol != null) {
                matchingCol.add(sym)
            } else {
                columns.add(mutableListOf(sym))
            }
        }

        // Only apply column reconstruction if we actually found >= 2 vertical columns
        // and the average column has >= 2 characters stacked vertically
        if (columns.size < 2) return null
        val multiCharCols = columns.count { it.size >= 2 }
        if (multiCharCols * 2 < columns.size) return null

        return columns
            .sortedByDescending { col -> col.map { it.left + it.width / 2f }.average() }
            .joinToString("") { col ->
                col.sortedBy { it.top }.joinToString("") { it.text.trim() }
            }
    }

    /**
     * Pure-Kotlin helper for testing vertical line reordering without Android Rect / MLKit mocks.
     */
    internal fun orderLinesForCjk(
        lines: List<LineBox>,
        fromLang: TextRecognizerLanguage,
    ): String {
        if (lines.isEmpty()) return ""
        val isVerticalCjk = fromLang == TextRecognizerLanguage.JAPANESE ||
            fromLang == TextRecognizerLanguage.CHINESE
        if (!isVerticalCjk) {
            return lines.sortedWith(compareBy<LineBox> { it.top }.thenBy { it.left })
                .joinToString(" ") { it.text.trim() }
        }
        val verticalCount = lines.count { it.height > it.width * 1.15f }
        return if (verticalCount * 2 >= lines.size) {
            lines.sortedWith(compareByDescending<LineBox> { it.left }.thenBy { it.top })
                .joinToString("") { it.text.trim() }
        } else {
            lines.sortedWith(compareBy<LineBox> { it.top }.thenBy { it.left })
                .joinToString("") { it.text.trim() }
        }
    }

    internal data class LineBox(
        val text: String,
        val left: Float,
        val top: Float,
        val width: Float,
        val height: Float,
    )

    /**
     * Computes Intersection-over-Union (IoU) and max containment ratio between two blocks.
     */
    fun computeOverlapScore(a: TranslationBlock, b: TranslationBlock): Float {
        val interLeft = maxOf(a.x, b.x)
        val interTop = maxOf(a.y, b.y)
        val interRight = minOf(a.x + a.width, b.x + b.width)
        val interBottom = minOf(a.y + a.height, b.y + b.height)
        val interW = (interRight - interLeft).coerceAtLeast(0f)
        val interH = (interBottom - interTop).coerceAtLeast(0f)
        val interArea = interW * interH
        if (interArea <= 0f) return 0f

        val areaA = (a.width * a.height).coerceAtLeast(1f)
        val areaB = (b.width * b.height).coerceAtLeast(1f)
        val unionArea = (areaA + areaB - interArea).coerceAtLeast(1f)
        val iou = interArea / unionArea
        val containment = interArea / minOf(areaA, areaB)
        return maxOf(iou, containment * 0.85f)
    }

    /**
     * Deduplicates overlapping detections produced across vertical tile seams or dual-pass OCR.
     * Prefers the block with longer recognized text (less likely to be cut off at a tile edge).
     */
    fun deduplicateOverlappingBlocks(
        blocks: List<TranslationBlock>,
        overlapThreshold: Float = 0.45f,
    ): MutableList<TranslationBlock> {
        if (blocks.size <= 1) return blocks.toMutableList()
        val kept = mutableListOf<TranslationBlock>()
        for (candidate in blocks) {
            val matchIdx = kept.indexOfFirst { existing ->
                computeOverlapScore(existing, candidate) >= overlapThreshold
            }
            if (matchIdx == -1) {
                kept.add(candidate)
            } else {
                val existing = kept[matchIdx]
                if (candidate.text.length > existing.text.length) {
                    kept[matchIdx] = candidate
                }
            }
        }
        return kept
    }
}
