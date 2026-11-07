package eu.kanade.translation.translator

import android.graphics.Bitmap
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.prompt.Feature
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerativeModel
import com.google.mlkit.genai.prompt.ImagePart
import com.google.mlkit.genai.prompt.ModelPreference
import com.google.mlkit.genai.prompt.ModelReleaseStage
import com.google.mlkit.genai.prompt.SystemInstruction
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.prompt.generateContentRequest
import com.google.mlkit.genai.prompt.generationConfig
import com.google.mlkit.genai.prompt.modelConfig
import eu.kanade.tachiyomi.util.lang.compareToCaseInsensitiveNaturalOrder
import eu.kanade.translation.model.PageTranslation
import eu.kanade.translation.model.TranslationBlock
import eu.kanade.translation.model.TranslationContext
import eu.kanade.translation.recognizer.TextRecognizerLanguage
import eu.kanade.translation.util.ComicTextPreprocessor
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import logcat.LogPriority
import org.json.JSONArray
import org.json.JSONObject
import tachiyomi.core.common.util.system.logcat
import kotlin.math.abs

enum class AICoreModelVariant(
    val label: String,
    val releaseStage: Int,
    val preference: Int,
) {
    DEFAULT_STABLE(
        label = "Default (Gemini Nano Stable)",
        releaseStage = ModelReleaseStage.STABLE,
        preference = ModelPreference.FULL,
    ),
    GEMMA_4_E2B(
        label = "Gemma 4 E2B (Fast NPU)",
        releaseStage = ModelReleaseStage.PREVIEW,
        preference = ModelPreference.FAST,
    ),
    GEMMA_4_E4B(
        label = "Gemma 4 E4B (Full NPU)",
        releaseStage = ModelReleaseStage.PREVIEW,
        preference = ModelPreference.FULL,
    ),
    ;

    companion object {
        fun fromPref(index: Int): AICoreModelVariant =
            entries.getOrElse(index) { DEFAULT_STABLE }
    }
}

class AICoreUnavailableException(
    message: String = "AICore is unavailable on this device",
    cause: Throwable? = null,
) : Exception(message, cause)

class AICoreTranslator(
    override val fromLang: TextRecognizerLanguage,
    override val toLang: TextTranslatorLanguage,
    maxOutputTokens: Int,
    temperature: Float,
    val useImageContext: Boolean = false,
    val modelVariant: AICoreModelVariant = AICoreModelVariant.GEMMA_4_E4B,
) : TextTranslator {

    private val clampedMaxOutputTokens = maxOutputTokens.coerceIn(128, 1024)
    private val clampedTemperature = temperature.coerceIn(0.0f, 1.0f)

    private var model: GenerativeModel? = null
    private var multimediaSupported = true
    private var systemPromptSupported: Boolean? = null

    override suspend fun translate(pages: MutableMap<String, PageTranslation>) {
        translate(pages, TranslationContext())
    }

    override suspend fun translate(
        pages: MutableMap<String, PageTranslation>,
        context: TranslationContext,
    ) {
        logcat(LogPriority.INFO) { "AICore: translate called for ${pages.size} pages" }
        val generativeModel = getOrInitModel()
        logcat(LogPriority.INFO) { "AICore: model obtained successfully" }
        val canUseSystemPrompt = systemPromptSupported ?: checkSystemPromptAvailable(generativeModel).also {
            systemPromptSupported = it
        }
        logcat(LogPriority.INFO) { "AICore: canUseSystemPrompt = $canUseSystemPrompt" }

        val systemInstructionText = buildSystemInstruction(toLang.label)

        val systemInstruction = if (canUseSystemPrompt) {
            SystemInstruction(systemInstructionText)
        } else {
            null
        }

        val sortedPageKeys = pages.keys.sortedWith { f1, f2 ->
            f1.compareToCaseInsensitiveNaturalOrder(f2)
        }

        var previousDialogs = emptyList<Pair<String, String>>()

        for ((pageIndex, pageKey) in sortedPageKeys.withIndex()) {
            context.onPageProgress?.invoke(pageIndex + 1, sortedPageKeys.size)
            val pageTranslation = pages[pageKey] ?: continue
            val sortedBlocks = sortBlocksInReadingOrder(pageTranslation.blocks, fromLang)
            if (sortedBlocks.isEmpty()) continue

            val currentTexts = sortedBlocks.map { normalizeOcrText(it.text) }
            val prompt = buildContextualPrompt(
                context = context,
                targetLanguage = toLang.label,
                previousDialogs = previousDialogs,
                currentTexts = currentTexts,
            )

            val fullPrompt = if (systemInstruction == null) {
                "$systemInstructionText\n\n$prompt"
            } else {
                prompt
            }

            val pageBitmap = if (useImageContext && multimediaSupported) {
                logcat(LogPriority.INFO) { "AICore: loading page bitmap for $pageKey..." }
                try {
                    context.pageBitmapLoader?.invoke(pageKey).also {
                        logcat(LogPriority.INFO) { "AICore: page bitmap loaded: ${it?.width}x${it?.height}" }
                    }
                } catch (e: Exception) {
                    logcat(LogPriority.WARN, e) { "Failed to load page bitmap for $pageKey" }
                    null
                }
            } else {
                null
            }

            try {
                val parsedMap = try {
                    logcat(LogPriority.INFO) {
                        "AICore: executing page translation for $pageKey (${sortedBlocks.size} blocks)..."
                    }
                    val response = executePrompt(
                        prompt = fullPrompt,
                        pageBitmap = pageBitmap,
                        systemInstruction = systemInstruction,
                    )
                    val rawOutput = response?.candidates?.firstOrNull()?.text
                    logcat(LogPriority.INFO) { "AICore: page translation raw output: $rawOutput" }
                    parseTranslationsResponse(rawOutput, expectedCount = sortedBlocks.size)
                } catch (e: Throwable) {
                    logcat(LogPriority.WARN, e) { "AICore page translation failed, falling back to per-block" }
                    null
                }

                for ((index, block) in sortedBlocks.withIndex()) {
                    val batchTrans = parsedMap?.get(index)?.takeIf { it.isNotBlank() }
                    if (batchTrans != null) {
                        block.translation = batchTrans
                        continue
                    }

                    // Only fall back to single-block prompt if missing from batch output
                    val normalizedText = normalizeOcrText(block.text)
                    val singlePrompt = "Translate the following comic dialog or explanatory note into ${toLang.label}. " +
                        "Translate all side notes and explanatory footnotes accurately. " +
                        "Replace watermarks or site links with \"RTMTH\". " +
                        "Output ONLY the translation without quotes:\n$normalizedText"
                    val blockPrompt = if (systemInstruction == null) {
                        "$systemInstructionText\n\n$singlePrompt"
                    } else {
                        singlePrompt
                    }
                    try {
                        val blockResponse = executePrompt(
                            prompt = blockPrompt,
                            pageBitmap = pageBitmap,
                            systemInstruction = systemInstruction,
                        )
                        val trans = blockResponse?.candidates?.firstOrNull()?.text?.trim()
                        block.translation = if (!trans.isNullOrBlank()) trans else block.text
                    } catch (e: Exception) {
                        logcat(LogPriority.WARN, e) { "AICore fallback block translation failed for index $index" }
                        block.translation = block.text
                    }
                }

                pageTranslation.blocks = sortedBlocks.filterNot {
                    it.translation.contains("RTMTH")
                }.toMutableList()

                val validDialogs = pageTranslation.blocks.filterNot {
                    it.translation.isBlank()
                }.map { it.text to it.translation }
                if (validDialogs.isNotEmpty()) {
                    previousDialogs = validDialogs.takeLast(4)
                }
            } finally {
                pageBitmap?.recycle()
                runCatching { generativeModel.clearImplicitCaches() }
                delay(100L)
            }
        }
    }

    private suspend fun checkSystemPromptAvailable(model: GenerativeModel): Boolean {
        logcat(LogPriority.INFO) { "AICore: checkSystemPromptAvailable start" }
        val result = try {
            model.getAvailableFeatures().contains(Feature.SYSTEM_PROMPT)
        } catch (t: Throwable) {
            logcat(LogPriority.WARN, t) { "AICore: getAvailableFeatures threw, trying fallback" }
            try {
                @Suppress("DEPRECATION")
                model.isSystemPromptAvailable()
            } catch (t2: Throwable) {
                logcat(LogPriority.WARN, t2) { "AICore: isSystemPromptAvailable threw, defaulting to false" }
                false
            }
        }
        logcat(LogPriority.INFO) { "AICore: checkSystemPromptAvailable result = $result" }
        return result
    }

    private fun createClient(variant: AICoreModelVariant): GenerativeModel {
        return if (variant == AICoreModelVariant.DEFAULT_STABLE) {
            Generation.getClient()
        } else {
            val config = generationConfig {
                modelConfig = modelConfig {
                    releaseStage = variant.releaseStage
                    preference = variant.preference
                }
            }
            Generation.getClient(config)
        }
    }

    private suspend fun getOrInitModel(): GenerativeModel {
        val existing = model
        if (existing != null) return existing

        logcat(LogPriority.INFO) {
            "AICore: getOrInitModel - variant=${modelVariant.name}, releaseStage=${modelVariant.releaseStage}, preference=${modelVariant.preference}"
        }

        var generativeModel = try {
            createClient(modelVariant)
        } catch (t: Throwable) {
            logcat(LogPriority.ERROR, t) { "AICore: createClient($modelVariant) failed" }
            throw AICoreUnavailableException("Failed to initialize AICore client", t)
        }

        var status = try {
            generativeModel.checkStatus()
        } catch (t: Throwable) {
            logcat(LogPriority.ERROR, t) { "AICore: checkStatus() failed for $modelVariant" }
            throw AICoreUnavailableException("Failed to check AICore status", t)
        }
        logcat(LogPriority.INFO) { "AICore: getOrInitModel - status for $modelVariant = $status" }

        // Fallback to default stable if requested variant is UNAVAILABLE
        if (status == FeatureStatus.UNAVAILABLE && modelVariant != AICoreModelVariant.DEFAULT_STABLE) {
            logcat(LogPriority.WARN) {
                "AICore: $modelVariant is UNAVAILABLE on this device, falling back to DEFAULT_STABLE..."
            }
            runCatching { generativeModel.close() }
            generativeModel = try {
                createClient(AICoreModelVariant.DEFAULT_STABLE)
            } catch (t: Throwable) {
                logcat(LogPriority.ERROR, t) { "AICore: fallback to DEFAULT_STABLE failed" }
                throw AICoreUnavailableException("Failed to initialize fallback AICore client", t)
            }
            status = try {
                generativeModel.checkStatus()
            } catch (t: Throwable) {
                logcat(LogPriority.ERROR, t) { "AICore: checkStatus() failed for DEFAULT_STABLE" }
                throw AICoreUnavailableException("Failed to check fallback AICore status", t)
            }
            logcat(LogPriority.INFO) { "AICore: getOrInitModel - status for DEFAULT_STABLE = $status" }
        }

        if (status == FeatureStatus.UNAVAILABLE) {
            throw AICoreUnavailableException()
        }

        if (status == FeatureStatus.DOWNLOADABLE || status == FeatureStatus.DOWNLOADING) {
            logcat(LogPriority.INFO) { "AICore: getOrInitModel - downloading model..." }
            try {
                generativeModel.download().first { downloadStatus ->
                    logcat(LogPriority.INFO) { "AICore: download status: $downloadStatus" }
                    if (downloadStatus is DownloadStatus.DownloadFailed) {
                        throw AICoreUnavailableException("Failed to download AICore model", downloadStatus.e)
                    }
                    downloadStatus is DownloadStatus.DownloadCompleted
                }
            } catch (t: Throwable) {
                if (t is AICoreUnavailableException) throw t
                logcat(LogPriority.ERROR, t) { "AICore: download failed" }
                throw AICoreUnavailableException("Failed to download AICore model", t)
            }
        }

        logcat(LogPriority.INFO) { "AICore: getOrInitModel - calling warmup()..." }
        try {
            generativeModel.warmup()
            logcat(LogPriority.INFO) { "AICore: getOrInitModel - warmup() finished successfully" }
        } catch (t: Throwable) {
            logcat(LogPriority.WARN, t) { "AICore: warmup() threw exception, continuing without warmup" }
        }

        val baseModelName = runCatching { generativeModel.getBaseModelName() }.getOrNull()
        logcat(LogPriority.INFO) { "AICore: active base model name = $baseModelName" }

        model = generativeModel
        return generativeModel
    }

    private suspend fun generateWithRetry(
        request: com.google.mlkit.genai.prompt.GenerateContentRequest,
        isMultimodal: Boolean = false,
    ): com.google.mlkit.genai.prompt.GenerateContentResponse? {
        var lastError: Throwable? = null
        for (attempt in 0..2) {
            if (attempt > 0) {
                delay(600L * attempt)
                val currentModel = model
                if (currentModel != null) {
                    runCatching { currentModel.clearImplicitCaches() }
                }
                if (attempt == 2) {
                    runCatching { model?.close() }
                    model = null
                }
            }
            try {
                val m = getOrInitModel()
                return m.generateContent(request)
            } catch (t: Throwable) {
                lastError = t
                if (isPolicyOrSafetyError(t)) {
                    logcat(LogPriority.INFO) {
                        "AICore: request blocked by AICore on-device safety policy ([ErrorCode 4]), skipping retry"
                    }
                    return null
                }
                logcat(LogPriority.WARN, t) { "AICore generateWithRetry attempt $attempt failed" }
            }
        }
        if (lastError != null) {
            logcat(LogPriority.ERROR, lastError) { "AICore generateWithRetry all attempts failed" }
        }
        return null
    }

    private suspend fun executePrompt(
        prompt: String,
        pageBitmap: Bitmap?,
        systemInstruction: SystemInstruction?,
    ): com.google.mlkit.genai.prompt.GenerateContentResponse? {
        logcat(LogPriority.INFO) {
            "AICore: executePrompt - prompt length=${prompt.length}, bitmap=${pageBitmap != null}"
        }
        val textPart = TextPart(prompt)
        if (pageBitmap != null && multimediaSupported) {
            logcat(LogPriority.INFO) { "AICore: attempting multimodal call..." }
            val imagePart = ImagePart(pageBitmap)
            val request = if (systemInstruction != null) {
                generateContentRequest(systemInstruction, imagePart, textPart) {
                    temperature = clampedTemperature
                    maxOutputTokens = clampedMaxOutputTokens
                }
            } else {
                generateContentRequest(imagePart, textPart) {
                    temperature = clampedTemperature
                    maxOutputTokens = clampedMaxOutputTokens
                }
            }
            val resp = generateWithRetry(request, isMultimodal = true)
            if (resp != null) {
                logcat(LogPriority.INFO) { "AICore: multimodal call succeeded!" }
                return resp
            }
            logcat(LogPriority.WARN) { "AICore multimodal call failed with retry, falling back to text-only" }
        }

        logcat(LogPriority.INFO) { "AICore: attempting text-only call..." }
        val request = if (systemInstruction != null) {
            generateContentRequest(systemInstruction, textPart) {
                temperature = clampedTemperature
                maxOutputTokens = clampedMaxOutputTokens
            }
        } else {
            generateContentRequest(textPart) {
                temperature = clampedTemperature
                maxOutputTokens = clampedMaxOutputTokens
            }
        }
        val resp = generateWithRetry(request, isMultimodal = false)
        if (resp != null) {
            logcat(LogPriority.INFO) { "AICore: text-only call succeeded!" }
        }
        return resp
    }

    override fun close() {
        model?.close()
        model = null
    }

    companion object {
        private val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

        internal fun isPolicyOrSafetyError(t: Throwable): Boolean {
            var curr: Throwable? = t
            while (curr != null) {
                val msg = curr.message.orEmpty()
                if (msg.contains("ErrorCode 4", ignoreCase = true) ||
                    msg.contains("policy check", ignoreCase = true) ||
                    msg.contains("Safety check", ignoreCase = true)
                ) {
                    return true
                }
                curr = curr.cause
            }
            return false
        }

        fun normalizeOcrText(text: String): String {
            return ComicTextPreprocessor.preprocessOcrBlockText(text)
        }

        fun buildSystemInstruction(targetLangName: String): String {
            return """
                You are an expert comic translator specialized in manga, manhwa, and manhua.
                Translate dialog accurately, naturally, and in character into $targetLangName.

                Strict rules:
                1. Automatically infer and fix comic OCR character misreads (e.g. "SD WH" -> "SO WHY", "ANYNATSP" -> "ANYWAYS?", "VY" -> "MY", "HON" -> "HOW", "PEAL" -> "DEAL", "SLDNLH" -> "SLOWLY", confusing '0'/'O', '1'/'I'/'l').
                2. Translate idioms and expressions by their true conversational meaning, NEVER word-for-word literal calques (e.g., "Grab any student on the street and ask" -> "Coba tanya siswa mana pun di jalanan", NOT "Ambil semua siswa di jalanan"; "He got hurt this badly?" -> "Dia terluka separah ini?", NOT "Dia sangat sertai luka?"; "At this point, it's a miracle he's still alive" -> "Sampai tahap ini, bisa selamat saja sudah keajaiban").
                3. Maintain consistent character pronouns and honorifics within each scene (e.g., "aku/kamu" for casual speech, inner thoughts, and peers; "saya/Anda" or "Tuan/Pak" for formal and respectful dialogue).
                4. Keep established comic/manhwa terminology natural and consistent (e.g., Hunter, Gate, Dungeon, Raid, Guild, Rank, Mana, Boss, Awakening, Status Window).
                5. Ensure every output sentence uses natural, grammatically correct $targetLangName vocabulary (never invent non-existent verb-noun combinations).
                6. Replace any scanlation watermarks or website URLs (e.g. "colamanga.com") with "RTMTH".
                7. Output a valid JSON object where keys match the exact numeric input keys ("0", "1", "2", ...). Every single input key MUST be present in the output.
                8. Translate ALL text blocks without exception: speech bubbles, narration boxes, sound effects, side notes, and explanatory translation footnotes (e.g. "*KAIJIN CAN BE TRANSLATED AS 'MONSTER'" -> "*KAIJIN DAPAT DITERJEMAHKAN SEBAGAI MONSTER", "*TORI" -> "*TORI / BURUNG"). Never omit or skip any text block.
                9. Do NOT include markdown formatting, code fences (```), or explanations. Never include raw unescaped newlines inside JSON string values.
            """.trimIndent()
        }

        fun sanitizeJsonStringLiterals(raw: String): String {
            val sb = StringBuilder(raw.length)
            var inString = false
            var escaped = false
            for (i in 0 until raw.length) {
                val c = raw[i]
                if (escaped) {
                    sb.append(c)
                    escaped = false
                    continue
                }
                if (c == '\\') {
                    sb.append(c)
                    escaped = true
                    continue
                }
                if (c == '"') {
                    inString = !inString
                    sb.append(c)
                    continue
                }
                if (inString) {
                    when (c) {
                        '\n', '\r', '\t' -> sb.append(' ')
                        else -> sb.append(c)
                    }
                } else {
                    sb.append(c)
                }
            }
            return sb.toString()
        }

        fun parseNumberedLinesResponse(rawText: String?, expectedCount: Int): List<String>? {
            if (rawText.isNullOrBlank()) return null
            val lines = rawText.lines().map { it.trim() }.filter { it.isNotBlank() }
            val lineRegex = Regex("^(?:\\[?(\\d+)\\]?[:.]?|-|\\*)\\s*(.*)$")
            val items = mutableListOf<String>()
            for (line in lines) {
                val match = lineRegex.find(line)
                if (match != null) {
                    val content = match.groupValues[2].trim().removeSurrounding("\"")
                    items.add(content)
                }
            }
            return if (items.size == expectedCount) items else null
        }

        fun truncateSynopsis(synopsis: String, maxLength: Int = 350): String {
            val normalized = synopsis.replace(Regex("\\s+"), " ").trim()
            return if (normalized.length <= maxLength) {
                normalized
            } else {
                normalized.take(maxLength).trimEnd()
            }
        }

        fun sortBlocksInReadingOrder(
            blocks: List<TranslationBlock>,
            fromLang: TextRecognizerLanguage,
        ): List<TranslationBlock> {
            if (blocks.size <= 1) return blocks

            val sortedByY = blocks.sortedBy { it.y }
            val rows = mutableListOf<MutableList<TranslationBlock>>()

            for (block in sortedByY) {
                val matchingRow = rows.find { row ->
                    row.any { abs(it.y - block.y) <= minOf(it.height, block.height) * 0.5f }
                }
                if (matchingRow != null) {
                    matchingRow.add(block)
                } else {
                    rows.add(mutableListOf(block))
                }
            }

            rows.sortBy { row -> row.minOf { it.y } }

            val isRtl = fromLang == TextRecognizerLanguage.JAPANESE
            return rows.flatMap { row ->
                if (isRtl) {
                    row.sortedWith { a, b -> b.x.compareTo(a.x) }
                } else {
                    row.sortedWith { a, b -> a.x.compareTo(b.x) }
                }
            }
        }

        fun buildContextualPrompt(
            context: TranslationContext,
            targetLanguage: String,
            previousDialogs: List<Pair<String, String>>,
            currentTexts: List<String>,
        ): String {
            val builder = StringBuilder()

            val truncatedSynopsis = truncateSynopsis(context.synopsis)
            val hasComicContext = context.mangaTitle.isNotBlank() ||
                context.chapterTitle.isNotBlank() ||
                context.genres.isNotEmpty() ||
                truncatedSynopsis.isNotBlank()

            if (hasComicContext) {
                builder.append("### Comic Context:\n")
                if (context.mangaTitle.isNotBlank()) {
                    builder.append("- Title: ").append(context.mangaTitle).append("\n")
                }
                if (context.chapterTitle.isNotBlank()) {
                    builder.append("- Chapter: ").append(context.chapterTitle).append("\n")
                }
                if (context.genres.isNotEmpty()) {
                    builder.append("- Genres: ").append(context.genres.joinToString(", ")).append("\n")
                }
                if (truncatedSynopsis.isNotBlank()) {
                    builder.append("- Synopsis: ").append(truncatedSynopsis).append("\n")
                }
                builder.append("\n")
            }

            if (previousDialogs.isNotEmpty()) {
                builder.append("### Previous Page Dialogs (for story continuity):\n")
                for ((orig, trans) in previousDialogs.takeLast(4)) {
                    builder.append("- \"").append(orig).append("\" -> \"").append(trans).append("\"\n")
                }
                builder.append("\n")
            }

            val keyedMap = currentTexts.mapIndexed { index, text -> index.toString() to text }.toMap()
            val jsonObjectString = json.encodeToString(keyedMap)
            builder.append("### Current Page Texts (Translate to ").append(targetLanguage).append("):\n")
            builder.append("Translate each numbered text into ").append(targetLanguage)
                .append(", replace watermarks/URLs with \"RTMTH\", and output ONLY a JSON object with keys from \"0\" to \"")
                .append(currentTexts.size - 1).append("\":\n")
            builder.append(jsonObjectString)

            return builder.toString()
        }

        fun parseTranslationsResponse(rawText: String?, expectedCount: Int): Map<Int, String>? {
            if (rawText.isNullOrBlank()) return null
            var cleaned = rawText.trim()

            if (cleaned.startsWith("```")) {
                cleaned = cleaned.removePrefix("```json").removePrefix("```").trim()
                if (cleaned.endsWith("```")) {
                    cleaned = cleaned.removeSuffix("```").trim()
                }
            }

            // 1. Try parsing JSON Object: {"0": "...", "1": "..."}
            val objStart = cleaned.indexOf('{')
            val objEnd = cleaned.lastIndexOf('}')
            if (objStart != -1 && objEnd != -1 && objEnd > objStart) {
                val jsonSubstr = sanitizeJsonStringLiterals(cleaned.substring(objStart, objEnd + 1))
                try {
                    val element = json.parseToJsonElement(jsonSubstr)
                    if (element is JsonObject) {
                        val map = mutableMapOf<Int, String>()
                        for ((key, value) in element) {
                            val idx = key.toIntOrNull()
                            if (idx != null) {
                                val text = if (value is JsonPrimitive) value.content else value.toString()
                                map[idx] = text
                            }
                        }
                        if (map.isNotEmpty()) return map
                    }
                } catch (_: Throwable) {
                    try {
                        val jsonObj = JSONObject(jsonSubstr)
                        val map = mutableMapOf<Int, String>()
                        val keys = jsonObj.keys()
                        while (keys.hasNext()) {
                            val key = keys.next()
                            val idx = key.toIntOrNull()
                            if (idx != null) {
                                map[idx] = jsonObj.optString(key, "")
                            }
                        }
                        if (map.isNotEmpty()) return map
                    } catch (_: Throwable) {}
                }
            }

            // 2. Fallback: JSON Array ["...", "..."]
            val arrStart = cleaned.indexOf('[')
            val arrEnd = cleaned.lastIndexOf(']')
            if (arrStart != -1 && arrEnd != -1 && arrEnd > arrStart) {
                val jsonSubstr = sanitizeJsonStringLiterals(cleaned.substring(arrStart, arrEnd + 1))
                val list = try {
                    val element = json.parseToJsonElement(jsonSubstr)
                    if (element is JsonArray) {
                        element.map { if (it is JsonPrimitive) it.content else it.toString() }
                    } else null
                } catch (_: Throwable) {
                    try {
                        val jsonArr = JSONArray(jsonSubstr)
                        (0 until jsonArr.length()).map { jsonArr.optString(it, "") }
                    } catch (_: Throwable) { null }
                }

                // If array size matches exactly, we can map 1-to-1 safely without any shifting risks
                if (list != null && list.size == expectedCount) {
                    return list.mapIndexed { i, s -> i to s }.toMap()
                }
            }

            // 3. Numbered lines fallback (e.g. "1. translation\n2. translation")
            val numbered = parseNumberedLinesResponse(cleaned, expectedCount)
            if (numbered != null && numbered.size == expectedCount) {
                return numbered.mapIndexed { i, s -> i to s }.toMap()
            }

            return null
        }

        fun parseJsonArrayResponse(rawText: String?, expectedCount: Int? = null): List<String>? {
            if (rawText.isNullOrBlank()) return null
            var cleaned = rawText.trim()

            if (cleaned.startsWith("```")) {
                cleaned = cleaned.removePrefix("```json").removePrefix("```").trim()
                if (cleaned.endsWith("```")) {
                    cleaned = cleaned.removeSuffix("```").trim()
                }
            }

            val startIndex = cleaned.indexOf('[')
            val endIndex = cleaned.lastIndexOf(']')
            if (startIndex != -1 && endIndex != -1 && endIndex > startIndex) {
                val jsonSubstr = sanitizeJsonStringLiterals(cleaned.substring(startIndex, endIndex + 1))
                val jsonResult = try {
                    val element = json.parseToJsonElement(jsonSubstr)
                    if (element is JsonArray) {
                        element.map { if (it is JsonPrimitive) it.content else it.toString() }
                    } else null
                } catch (_: Throwable) {
                    try {
                        val jsonArray = JSONArray(jsonSubstr)
                        (0 until jsonArray.length()).map { jsonArray.optString(it, "") }
                    } catch (_: Throwable) { null }
                }
                if (jsonResult != null) {
                    if (expectedCount == null || jsonResult.size == expectedCount) {
                        return jsonResult
                    }
                }
            }

            if (expectedCount != null) {
                val numbered = parseNumberedLinesResponse(cleaned, expectedCount)
                if (numbered != null) return numbered
            }

            return null
        }
    }
}
