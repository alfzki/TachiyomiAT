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
}
