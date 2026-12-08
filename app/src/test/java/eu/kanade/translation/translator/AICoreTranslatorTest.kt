package eu.kanade.translation.translator

import eu.kanade.translation.model.TranslationBlock
import eu.kanade.translation.model.TranslationContext
import eu.kanade.translation.recognizer.TextRecognizerLanguage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AICoreTranslatorTest {

    private fun createBlock(
        text: String,
        x: Float,
        y: Float,
        width: Float = 50f,
        height: Float = 30f,
    ): TranslationBlock {
        return TranslationBlock(
            text = text,
            translation = "",
            width = width,
            height = height,
            x = x,
            y = y,
            symHeight = 10f,
            symWidth = 8f,
            angle = 0f,
        )
    }

    @Test
    fun `sortBlocksInReadingOrder sorts RTL for Japanese`() {
        val blockA = createBlock("Right Balloon", x = 500f, y = 100f)
        val blockB = createBlock("Left Balloon", x = 100f, y = 105f)
        val blockC = createBlock("Bottom Balloon", x = 250f, y = 350f)

        val blocks = listOf(blockB, blockC, blockA)
        val sorted = AICoreTranslator.sortBlocksInReadingOrder(blocks, TextRecognizerLanguage.JAPANESE)

        assertEquals(3, sorted.size)
        assertEquals("Right Balloon", sorted[0].text)
        assertEquals("Left Balloon", sorted[1].text)
        assertEquals("Bottom Balloon", sorted[2].text)
    }

    @Test
    fun `sortBlocksInReadingOrder sorts LTR for Korean and Chinese`() {
        val blockA = createBlock("Right Balloon", x = 500f, y = 100f)
        val blockB = createBlock("Left Balloon", x = 100f, y = 105f)
        val blockC = createBlock("Bottom Balloon", x = 250f, y = 350f)

        val blocks = listOf(blockA, blockC, blockB)
        val sortedKorean = AICoreTranslator.sortBlocksInReadingOrder(blocks, TextRecognizerLanguage.KOREAN)
        val sortedChinese = AICoreTranslator.sortBlocksInReadingOrder(blocks, TextRecognizerLanguage.CHINESE)

        assertEquals(3, sortedKorean.size)
        assertEquals("Left Balloon", sortedKorean[0].text)
        assertEquals("Right Balloon", sortedKorean[1].text)
        assertEquals("Bottom Balloon", sortedKorean[2].text)

        assertEquals(3, sortedChinese.size)
        assertEquals("Left Balloon", sortedChinese[0].text)
        assertEquals("Right Balloon", sortedChinese[1].text)
        assertEquals("Bottom Balloon", sortedChinese[2].text)
    }

    @Test
    fun `truncateSynopsis normalizes whitespace and caps length`() {
        val messy = "  A quick    brown   fox\n\njumps over   \t the lazy dog.  "
        val normalized = AICoreTranslator.truncateSynopsis(messy, 100)
        assertEquals("A quick brown fox jumps over the lazy dog.", normalized)

        val longSynopsis = "A".repeat(500)
        val truncated = AICoreTranslator.truncateSynopsis(longSynopsis, 350)
        assertEquals(350, truncated.length)
    }

    @Test
    fun `buildContextualPrompt includes metadata, previous dialogs, and current texts`() {
        val context = TranslationContext(
            mangaTitle = "One Piece",
            chapterTitle = "Chapter 1000",
            genres = listOf("Action", "Adventure"),
            synopsis = "Luffy embarks on his journey to find the One Piece.",
        )
        val previousDialogs = listOf(
            "Hello" to "Halo",
            "Goodbye" to "Selamat tinggal",
        )
        val currentTexts = listOf("I will be the Pirate King!", "Let's go!")

        val prompt = AICoreTranslator.buildContextualPrompt(
            context = context,
            targetLanguage = "English",
            previousDialogs = previousDialogs,
            currentTexts = currentTexts,
        )

        assertTrue(prompt.contains("Title: One Piece"))
        assertTrue(prompt.contains("Chapter: Chapter 1000"))
        assertTrue(prompt.contains("Genres: Action, Adventure"))
        assertTrue(prompt.contains("Synopsis: Luffy embarks on his journey"))
        assertTrue(prompt.contains("\"Hello\" -> \"Halo\""))
        assertTrue(prompt.contains("\"Goodbye\" -> \"Selamat tinggal\""))
        assertTrue(prompt.contains("I will be the Pirate King!"))
        assertTrue(prompt.contains("Let's go!"))
    }

    @Test
    fun `parseJsonArrayResponse parses clean json array`() {
        val raw = """["Hello", "World", "Colamanga.com"]"""
        val parsed = AICoreTranslator.parseJsonArrayResponse(raw)

        assertNotNull(parsed)
        assertEquals(3, parsed!!.size)
        assertEquals("Hello", parsed[0])
        assertEquals("World", parsed[1])
        assertEquals("Colamanga.com", parsed[2])
    }

    @Test
    fun `parseJsonArrayResponse parses markdown fenced json`() {
        val raw = """
            ```json
            [
              "Translation 1",
              "Translation 2"
            ]
            ```
        """.trimIndent()
        val parsed = AICoreTranslator.parseJsonArrayResponse(raw)

        assertNotNull(parsed)
        assertEquals(2, parsed!!.size)
        assertEquals("Translation 1", parsed[0])
        assertEquals("Translation 2", parsed[1])
    }

    @Test
    fun `parseJsonArrayResponse extracts json array with surrounding text`() {
        val raw = """
            Here is the requested translation:
            ["Halo dunia", "Apa kabar?"]
            Hope this helps!
        """.trimIndent()
        val parsed = AICoreTranslator.parseJsonArrayResponse(raw)

        assertNotNull(parsed)
        assertEquals(2, parsed!!.size)
        assertEquals("Halo dunia", parsed[0])
        assertEquals("Apa kabar?", parsed[1])
    }

    @Test
    fun `parseJsonArrayResponse returns null for invalid json or empty input`() {
        assertNull(AICoreTranslator.parseJsonArrayResponse(null))
        assertNull(AICoreTranslator.parseJsonArrayResponse(""))
        assertNull(AICoreTranslator.parseJsonArrayResponse("   "))
        assertNull(AICoreTranslator.parseJsonArrayResponse("Just plain text with no array"))
        assertNull(AICoreTranslator.parseJsonArrayResponse("[unquoted, invalid json]"))
    }

    @Test
    fun `parseJsonArrayResponse handles unescaped literal newlines inside strings`() {
        val raw = "[\"Baris satu\nBaris dua\", \"Teks normal\"]"
        val parsed = AICoreTranslator.parseJsonArrayResponse(raw)

        assertNotNull(parsed)
        assertEquals(2, parsed!!.size)
        assertEquals("Baris satu Baris dua", parsed[0])
        assertEquals("Teks normal", parsed[1])
    }

    @Test
    fun `parseJsonArrayResponse parses numbered lines fallback`() {
        val raw = """
            1. Hunter Sung Jin-Woo
            2. Gerbang Dungeon Rank S
            3. Hati-hati!
        """.trimIndent()
        val parsed = AICoreTranslator.parseJsonArrayResponse(raw, expectedCount = 3)

        assertNotNull(parsed)
        assertEquals(3, parsed!!.size)
        assertEquals("Hunter Sung Jin-Woo", parsed[0])
        assertEquals("Gerbang Dungeon Rank S", parsed[1])
        assertEquals("Hati-hati!", parsed[2])
    }

    @Test
    fun `normalizeOcrText handles hyphens, linebreaks, and collapses spaces`() {
        val messy = "GERB-\nANG  DUNGEON\r\nRANK   S"
        val normalized = AICoreTranslator.normalizeOcrText(messy)
        assertEquals("GERBANG DUNGEON RANK S", normalized)
    }

    @Test
    fun `normalizeOcrText fixes comic OCR typos before prompting`() {
        val messy = "SD WH PEAL WITH VY GUILD?"
        val normalized = AICoreTranslator.normalizeOcrText(messy)
        assertEquals("SO WHY DEAL WITH MY GUILD?", normalized)
    }

    @Test
    fun `buildSystemInstruction includes idiom and pronoun rules`() {
        val instruction = AICoreTranslator.buildSystemInstruction("Indonesian")
        assertTrue(instruction.contains("Translate idioms and expressions by their true conversational meaning"))
        assertTrue(instruction.contains("Maintain consistent character pronouns and honorifics"))
        assertTrue(instruction.contains("Indonesian"))
    }

    @Test
    fun `smartMergeBlocks merges centered speech bubble lines`() {
        // Top line
        val top = TranslationBlock(
            text = "ARE YOU",
            translation = "",
            width = 60f,
            height = 20f,
            x = 50f,
            y = 100f,
            symHeight = 16f,
            symWidth = 10f,
            angle = 0f,
        )
        // Middle line (centered around x=80, wider)
        val mid = TranslationBlock(
            text = "READY FOR-",
            translation = "",
            width = 90f,
            height = 20f,
            x = 35f,
            y = 125f,
            symHeight = 16f,
            symWidth = 10f,
            angle = 0f,
        )
        // Bottom line (centered around x=80)
        val bot = TranslationBlock(
            text = "THIS?",
            translation = "",
            width = 50f,
            height = 20f,
            x = 55f,
            y = 150f,
            symHeight = 16f,
            symWidth = 10f,
            angle = 0f,
        )

        val merged = eu.kanade.translation.ChapterTranslator.smartMergeBlocks(
            blocks = listOf(top, bot, mid),
            widthThreshold = 50,
            xThreshold = 30,
            yThreshold = 30,
        )

        assertEquals(1, merged.size)
        assertEquals("ARE YOU READY FORTHIS?", merged[0].text)
        assertEquals(35f, merged[0].x)
        assertEquals(100f, merged[0].y)
        assertEquals(90f, merged[0].width)
        assertEquals(70f, merged[0].height)
    }

    @Test
    fun `AICoreModelVariant fromPref maps correct variant and defaults safely`() {
        assertEquals(AICoreModelVariant.DEFAULT_STABLE, AICoreModelVariant.fromPref(0))
        assertEquals(AICoreModelVariant.GEMMA_4_E2B, AICoreModelVariant.fromPref(1))
        assertEquals(AICoreModelVariant.GEMMA_4_E4B, AICoreModelVariant.fromPref(2))
        assertEquals(AICoreModelVariant.DEFAULT_STABLE, AICoreModelVariant.fromPref(-1))
        assertEquals(AICoreModelVariant.DEFAULT_STABLE, AICoreModelVariant.fromPref(99))
    }

    @Test
    fun `isPolicyOrSafetyError detects safety check and error code 4`() {
        val genAiError = RuntimeException(
            "com.google.mlkit.genai.common.GenAiException: [ErrorCode 4] Request doesn't pass certain policy check.",
            RuntimeException("AICore failed with error type 2-INFERENCE_ERROR: Inference failed."),
        )
        assertTrue(AICoreTranslator.isPolicyOrSafetyError(genAiError))

        val nestedSafetyError = RuntimeException(
            "Wrapper exception",
            RuntimeException("Safety check blocked request with action DELETE (statusCode = 4)"),
        )
        assertTrue(AICoreTranslator.isPolicyOrSafetyError(nestedSafetyError))

        val ordinaryError = RuntimeException(
            "Connection timed out",
            IllegalStateException("Unknown socket error"),
        )
        assertFalse(AICoreTranslator.isPolicyOrSafetyError(ordinaryError))
    }

    @Test
    fun `parseTranslationsResponse parses keyed json object correctly`() {
        val raw = """
            {
              "0": "PADA TAHUN 20XX,",
              "1": "KEMANUSIAAN TERJERUMUS...",
              "2": "*KAIJIN DAPAT DITERJEMAHKAN SEBAGAI MONSTER",
              "3": "UNTUK MELINDUNGI DUNIA..."
            }
        """.trimIndent()
        val parsed = AICoreTranslator.parseTranslationsResponse(raw, expectedCount = 4)

        assertNotNull(parsed)
        assertEquals(4, parsed!!.size)
        assertEquals("PADA TAHUN 20XX,", parsed[0])
        assertEquals("KEMANUSIAAN TERJERUMUS...", parsed[1])
        assertEquals("*KAIJIN DAPAT DITERJEMAHKAN SEBAGAI MONSTER", parsed[2])
        assertEquals("UNTUK MELINDUNGI DUNIA...", parsed[3])
    }

    @Test
    fun `parseTranslationsResponse handles omitted middle key without shifting subsequent keys`() {
        // Key 2 is omitted by LLM
        val raw = """
            {
              "0": "PADA TAHUN 20XX,",
              "1": "KEMANUSIAAN TERJERUMUS...",
              "3": "UNTUK MELINDUNGI DUNIA, SEBUAH TIM RANGER MUNCUL--"
            }
        """.trimIndent()
        val parsed = AICoreTranslator.parseTranslationsResponse(raw, expectedCount = 4)

        assertNotNull(parsed)
        assertEquals(3, parsed!!.size)
        assertEquals("PADA TAHUN 20XX,", parsed[0])
        assertEquals("KEMANUSIAAN TERJERUMUS...", parsed[1])
        assertNull(parsed[2]) // Key 2 is missing, NOT shifted!
        assertEquals("UNTUK MELINDUNGI DUNIA, SEBUAH TIM RANGER MUNCUL--", parsed[3]) // Key 3 is preserved at index 3!
    }

    @Test
    fun `buildSystemInstruction requires translating all footnotes and explanatory notes`() {
        val instruction = AICoreTranslator.buildSystemInstruction("Indonesian")
        assertTrue(instruction.contains("explanatory translation footnotes"))
        assertTrue(instruction.contains("Never omit or skip any text block"))
    }

    @Test
    fun `buildSystemInstruction tailors rules for Japanese Korean and Chinese sources`() {
        val jp = AICoreTranslator.buildSystemInstruction("Indonesian", TextRecognizerLanguage.JAPANESE)
        assertTrue(jp.contains("from Japanese manga into Indonesian"))
        assertTrue(jp.contains("Japanese-specific rules"))
        assertTrue(jp.contains("SOV"))

        val ko = AICoreTranslator.buildSystemInstruction("Indonesian", TextRecognizerLanguage.KOREAN)
        assertTrue(ko.contains("from Korean manhwa/webtoon into Indonesian"))
        assertTrue(ko.contains("Korean-specific rules"))
        assertTrue(ko.contains("banmal"))

        val zh = AICoreTranslator.buildSystemInstruction("Indonesian", TextRecognizerLanguage.CHINESE)
        assertTrue(zh.contains("from Chinese manhua into Indonesian"))
        assertTrue(zh.contains("Chinese-specific rules"))
        assertTrue(zh.contains("chengyu"))
    }

    @Test
    fun `chunkBlocks splits dense pages into manageable chunks`() {
        val blocks = (0 until 19).map { i -> createBlock("Block $i", x = 10f, y = i * 40f) }
        val chunks = AICoreTranslator.chunkBlocks(blocks, chunkSize = 8)

        assertEquals(3, chunks.size)
        assertEquals(8, chunks[0].size)
        assertEquals(8, chunks[1].size)
        assertEquals(3, chunks[2].size)
    }

    @Test
    fun `buildSingleBlockFallbackPrompt preserves comic title source language and recent context`() {
        val prompt = AICoreTranslator.buildSingleBlockFallbackPrompt(
            text = "行くぞ！",
            targetLanguage = "Indonesian",
            sourceLanguage = "Japanese",
            mangaTitle = "One Piece",
            previousDialogs = listOf("準備はいいか？" to "Sudah siap?"),
        )
        assertTrue(prompt.contains("Comic: One Piece"))
        assertTrue(prompt.contains("from Japanese into Indonesian"))
        assertTrue(prompt.contains("Sudah siap?"))
        assertTrue(prompt.contains("行くぞ！"))
    }

    @Test
    fun `smartMergeBlocks merges vertical Japanese columns right-to-left without spaces`() {
        val rightCol = TranslationBlock(
            text = "お前はもう",
            translation = "",
            width = 24f,
            height = 120f,
            x = 200f,
            y = 100f,
            symHeight = 20f,
            symWidth = 20f,
            angle = 0f,
        )
        val leftCol = TranslationBlock(
            text = "死んでいる",
            translation = "",
            width = 24f,
            height = 120f,
            x = 170f,
            y = 105f,
            symHeight = 20f,
            symWidth = 20f,
            angle = 0f,
        )

        val merged = eu.kanade.translation.ChapterTranslator.smartMergeBlocks(
            blocks = listOf(leftCol, rightCol),
            widthThreshold = 50,
            xThreshold = 30,
            yThreshold = 30,
            fromLang = TextRecognizerLanguage.JAPANESE,
        )

        assertEquals(1, merged.size)
        assertEquals("お前はもう死んでいる", merged[0].text)
    }

    @Test
    fun `filterJapaneseFurigana removes small kana ruby adjacent to larger Kanji column`() {
        val kanjiCol = TranslationBlock(
            text = "魔法少女",
            translation = "",
            width = 30f,
            height = 120f,
            x = 200f,
            y = 100f,
            symHeight = 28f,
            symWidth = 28f,
            angle = 0f,
        )
        val furigana = TranslationBlock(
            text = "まほう",
            translation = "",
            width = 12f,
            height = 60f,
            x = 234f,
            y = 102f,
            symHeight = 11f,
            symWidth = 11f,
            angle = 0f,
        )
        val normalKana = TranslationBlock(
            text = "すごい！",
            translation = "",
            width = 28f,
            height = 100f,
            x = 50f,
            y = 100f,
            symHeight = 26f,
            symWidth = 26f,
            angle = 0f,
        )

        val filtered = eu.kanade.translation.ChapterTranslator.filterJapaneseFurigana(
            listOf(kanjiCol, furigana, normalKana),
        )

        assertEquals(2, filtered.size)
        assertTrue(filtered.any { it.text == "魔法少女" })
        assertTrue(filtered.any { it.text == "すごい！" })
        assertFalse(filtered.any { it.text == "まほう" })
    }

    @Test
    fun `MLKitTranslator shouldJoinAdjacentBubbles skips CJK and respects terminal punctuation for English`() {
        val b1En = createBlock("Are you sure", x = 100f, y = 100f)
        val b2En = createBlock("about this?", x = 140f, y = 150f)
        assertTrue(
            MLKitTranslator.shouldJoinAdjacentBubbles(
                b1En,
                b2En,
                b1En.text,
                b2En.text,
                imgWidth = 800f,
                fromLang = TextRecognizerLanguage.ENGLISH,
            ),
        )

        val b1Complete = createBlock("Yes, I am.", x = 100f, y = 100f)
        assertFalse(
            MLKitTranslator.shouldJoinAdjacentBubbles(
                b1Complete,
                b2En,
                b1Complete.text,
                b2En.text,
                imgWidth = 800f,
                fromLang = TextRecognizerLanguage.ENGLISH,
            ),
        )

        // CJK should NOT use "--" delimiter joining in MLKit
        val b1Jp = createBlock("これは", x = 100f, y = 100f)
        val b2Jp = createBlock("本当ですか？", x = 140f, y = 150f)
        assertFalse(
            MLKitTranslator.shouldJoinAdjacentBubbles(
                b1Jp,
                b2Jp,
                b1Jp.text,
                b2Jp.text,
                imgWidth = 800f,
                fromLang = TextRecognizerLanguage.JAPANESE,
            ),
        )
    }

    @Test
    fun `selectBestProbeText prefers Korean Hangul over hallucinated Japanese OCR`() {
        val hallucinatedJp = "フト,フトサ景O1..! 習叫弾合しC上"
        val realKo = "진짜 뭐하는 거야..! 당장 멈춰!"
        assertEquals(realKo, eu.kanade.translation.ChapterTranslator.selectBestProbeText(hallucinatedJp, realKo))

        val realJp = "お前はもう死んでいる！何だと！？"
        val emptyKo = "O1 23"
        assertEquals(realJp, eu.kanade.translation.ChapterTranslator.selectBestProbeText(realJp, emptyKo))

        // Chinese Hanzi has kanaCount == 0; hallucinated Korean Hangul must NOT beat clean Chinese Hanzi
        val realZh = "师父！我的丹田已经恢复了！师兄，你真的突破到金丹境界了吗？"
        val hallucinatedKoOnZh = "J소! 카무HE주토7! mH, fR를 #]꽃주]숲판 류롯 74?"
        assertEquals(realZh, eu.kanade.translation.ChapterTranslator.selectBestProbeText(realZh, hallucinatedKoOnZh))
    }

    @Test
    fun `filterJapaneseFurigana also removes horizontal furigana above Kanji titles`() {
        val title = TranslationBlock(
            text = "愛とは防御力",
            translation = "",
            width = 400f,
            height = 60f,
            x = 100f,
            y = 140f,
            symHeight = 48f,
            symWidth = 36f,
            angle = 0f,
        )
        val ruby = TranslationBlock(
            text = "ほうぎょりょく",
            translation = "",
            width = 215f,
            height = 22f,
            x = 260f,
            y = 112f,
            symHeight = 20f,
            symWidth = 18f,
            angle = 0f,
        )
        val filtered = eu.kanade.translation.ChapterTranslator.filterJapaneseFurigana(listOf(title, ruby))
        assertEquals(1, filtered.size)
        assertEquals("愛とは防御力", filtered[0].text)
    }
}
