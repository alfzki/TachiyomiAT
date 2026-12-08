package eu.kanade.translation.translator

import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import eu.kanade.translation.model.PageTranslation
import eu.kanade.translation.model.TranslationBlock
import eu.kanade.translation.recognizer.TextRecognizerLanguage
import eu.kanade.translation.util.ComicTextPreprocessor
import kotlin.math.hypot

class MLKitTranslator(
    override val fromLang: TextRecognizerLanguage,
    override val toLang: TextTranslatorLanguage,
) : TextTranslator {

    private var translator = Translation.getClient(
        TranslatorOptions.Builder().setSourceLanguage(fromLang.code)
            .setTargetLanguage(TranslateLanguage.fromLanguageTag(toLang.code) ?: TranslateLanguage.ENGLISH)
            .build(),
    )

    private var conditions = DownloadConditions.Builder().build()

    @Volatile
    private var modelReady = false

    private fun ensureModelDownloaded() {
        if (!modelReady) {
            Tasks.await(translator.downloadModelIfNeeded(conditions))
            modelReady = true
        }
    }

    /**
     * Translates a single text string on-device with CJK-aware preprocessing and post-processing.
     * Also used as a safety fallback when AICore blocks a bubble.
     */
    suspend fun translateSingleText(text: String): String {
        val cleanText = ComicTextPreprocessor.preprocessOcrBlockText(text, fromLang)
        if (cleanText.isBlank()) return ""
        ensureModelDownloaded()
        val prepared = ComicTextPreprocessor.prepareForNmt(cleanText, fromLang)
        val rawTranslated = Tasks.await(translator.translate(prepared))
        return ComicTextPreprocessor.postProcessNmtOutput(
            sourceText = cleanText,
            translatedText = rawTranslated,
            toLang = toLang,
        )
    }

    override suspend fun translate(pages: MutableMap<String, PageTranslation>) {
        translate(pages, eu.kanade.translation.model.TranslationContext())
    }

    override suspend fun translate(
        pages: MutableMap<String, PageTranslation>,
        context: eu.kanade.translation.model.TranslationContext,
    ) {
        ensureModelDownloaded()

        var pageIdx = 0
        for ((_, page) in pages) {
            val blocks = page.blocks
            var i = 0
            while (i < blocks.size) {
                val current = blocks[i]
                val cleanA = ComicTextPreprocessor.preprocessOcrBlockText(current.text, fromLang)
                if (cleanA.isBlank()) {
                    i++
                    continue
                }

                // Join adjacent bubbles that split a single sentence for Latin/English.
                // Skip delimiter joining for CJK because MLKit CJK NMT frequently mutates "--"
                // and bleeds words across the two bubbles.
                if (i + 1 < blocks.size) {
                    val next = blocks[i + 1]
                    val cleanB = ComicTextPreprocessor.preprocessOcrBlockText(next.text, fromLang)
                    if (cleanB.isNotBlank() &&
                        shouldJoinAdjacentBubbles(current, next, cleanA, cleanB, page.imgWidth, fromLang)
                    ) {
                        val prepA = ComicTextPreprocessor.prepareForNmt(cleanA, fromLang)
                        val prepB = ComicTextPreprocessor.prepareForNmt(cleanB, fromLang)
                        val joinedSource = "$prepA$JOIN_DELIMITER$prepB"
                        val rawJoined = Tasks.await(translator.translate(joinedSource))
                        val (partA, partB) = ComicTextPreprocessor.splitJoinedTranslation(
                            joinedTranslation = rawJoined,
                            lenA = prepA.length,
                            lenB = prepB.length,
                            delimiter = JOIN_DELIMITER,
                        )
                        current.translation = ComicTextPreprocessor.postProcessNmtOutput(
                            sourceText = cleanA,
                            translatedText = partA,
                            toLang = toLang,
                        )
                        next.translation = ComicTextPreprocessor.postProcessNmtOutput(
                            sourceText = cleanB,
                            translatedText = partB,
                            toLang = toLang,
                        )
                        i += 2
                        continue
                    }
                }

                val prepared = ComicTextPreprocessor.prepareForNmt(cleanA, fromLang)
                val rawTranslated = Tasks.await(translator.translate(prepared))
                current.translation = ComicTextPreprocessor.postProcessNmtOutput(
                    sourceText = cleanA,
                    translatedText = rawTranslated,
                    toLang = toLang,
                )
                i++
            }

            // Filter out blocks marked as "RTMTH" or blank
            page.blocks = page.blocks.filterNot {
                it.translation.isBlank() || it.translation.contains("RTMTH")
            }.toMutableList()

            pageIdx++
            context.onPageProgress?.invoke(pageIdx, pages.size)
        }
    }

    override fun close() {
        translator.close()
    }

    companion object {
        private const val JOIN_DELIMITER = " -- "

        internal fun shouldJoinAdjacentBubbles(
            a: TranslationBlock,
            b: TranslationBlock,
            cleanA: String,
            cleanB: String,
            imgWidth: Float,
            fromLang: TextRecognizerLanguage = TextRecognizerLanguage.ENGLISH,
        ): Boolean {
            if (fromLang == TextRecognizerLanguage.JAPANESE ||
                fromLang == TextRecognizerLanguage.KOREAN ||
                fromLang == TextRecognizerLanguage.CHINESE
            ) {
                return false
            }
            if (cleanA.isBlank() || cleanB.isBlank()) return false
            // If the first bubble already ends with sentence-ending punctuation, translate independently
            if (ComicTextPreprocessor.isTerminalPunctuation(cleanA.lastOrNull())) return false
            // Keep joined prompt concise so MLKit NMT stays accurate
            if (cleanA.length + cleanB.length > 140) return false

            val centerAx = a.x + a.width / 2f
            val centerAy = a.y + a.height / 2f
            val centerBx = b.x + b.width / 2f
            val centerBy = b.y + b.height / 2f
            val distance = hypot((centerBx - centerAx).toDouble(), (centerBy - centerAy).toDouble()).toFloat()
            val maxDist = if (imgWidth > 0f) imgWidth * 0.45f else 350f
            return distance <= maxDist
        }
    }
}
