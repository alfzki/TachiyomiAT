package eu.kanade.translation

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.util.lang.compareToCaseInsensitiveNaturalOrder
import eu.kanade.tachiyomi.util.system.toast
import eu.kanade.translation.data.TranslationProvider
import eu.kanade.translation.detector.ComicLanguageDetector
import eu.kanade.translation.model.PageTranslation
import eu.kanade.translation.model.Translation
import eu.kanade.translation.model.TranslationBlock
import eu.kanade.translation.model.TranslationContext
import eu.kanade.translation.recognizer.ComicOcrEnhancer
import eu.kanade.translation.recognizer.TextRecognizer
import eu.kanade.translation.recognizer.TextRecognizerLanguage
import eu.kanade.translation.translator.AICoreModelVariant
import eu.kanade.translation.translator.AICoreTranslator
import eu.kanade.translation.translator.AICoreUnavailableException
import eu.kanade.translation.translator.TextTranslator
import eu.kanade.translation.translator.TextTranslatorLanguage
import eu.kanade.translation.translator.TextTranslators
import eu.kanade.translation.util.ComicTextPreprocessor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToStream
import logcat.LogPriority
import mihon.core.archive.archiveReader
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.translation.TranslationPreferences
import tachiyomi.i18n.at.ATMR
import java.io.File
import java.io.InputStream
import kotlin.math.abs

class ChapterTranslator(
    private val context: Context,
    private val provider: TranslationProvider,
    private val downloadProvider: DownloadProvider,
    private val sourceManager: SourceManager,
    private val translationPreferences: TranslationPreferences,
) {

    private val _queueState = MutableStateFlow<List<Translation>>(emptyList())
    val queueState = _queueState.asStateFlow()

    private val _isRunningFlow = MutableStateFlow(false)
    val isRunningFlow = _isRunningFlow.asStateFlow()

    private val _isPausedFlow = MutableStateFlow(false)
    val isPausedFlow = _isPausedFlow.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var translationJob: Job? = null

    val isRunning: Boolean
        get() = translationJob?.isActive == true

    @Volatile
    var isPaused: Boolean = false

    private var textRecognizer: TextRecognizer? = null
    private var textTranslator: TextTranslator? = null
    private var currentEngine: TextTranslators? = null
    private val languageDetector = ComicLanguageDetector
    private val translationMutex = Mutex()

    init {
        // Recognizer and translator are initialized on-demand when translation jobs execute.
    }

    fun start(): Boolean {
        if (isRunning || queueState.value.isEmpty()) {
            return false
        }

        val pending = queueState.value.filter { it.status != Translation.State.TRANSLATED }
        pending.forEach { if (it.status != Translation.State.QUEUE) it.status = Translation.State.QUEUE }
        isPaused = false
        _isPausedFlow.value = false
        _isRunningFlow.value = true
        launchTranslatorJob()
        return pending.isNotEmpty()
    }

    fun stop(reason: String? = null) {
        cancelTranslatorJob()
        queueState.value.filter { it.status == Translation.State.TRANSLATING }
            .forEach { it.status = Translation.State.ERROR }
        _isRunningFlow.value = false
        if (reason != null) return
        isPaused = false
        _isPausedFlow.value = false
    }

    fun pause() {
        cancelTranslatorJob()
        queueState.value.filter { it.status == Translation.State.TRANSLATING }
            .forEach { it.status = Translation.State.QUEUE }
        isPaused = true
        _isPausedFlow.value = true
        _isRunningFlow.value = false
    }

    fun clearQueue() {
        cancelTranslatorJob()
        internalClearQueue()
    }

    fun destroy() {
        cancelTranslatorJob()
        textRecognizer?.close()
        textRecognizer = null
        textTranslator?.close()
        textTranslator = null
    }

    private fun launchTranslatorJob() {
        if (isRunning) return

        translationJob = scope.launch {
            try {
                val activeTranslationFlow = queueState.transformLatest { queue ->
                    while (true) {
                        val activeTranslations =
                            queue.asSequence().filter { it.status.value <= Translation.State.TRANSLATING.value }
                                .groupBy {
                                    it.source
                                }.toList().take(5).map { (_, translations) -> translations.first() }
                        emit(activeTranslations)

                        if (activeTranslations.isEmpty()) break
                        val activeTranslationsErroredFlow =
                            combine(activeTranslations.map(Translation::statusFlow)) { states ->
                                states.contains(Translation.State.ERROR)
                            }.filter { it }
                        activeTranslationsErroredFlow.first()
                    }
                }.distinctUntilChanged()
                supervisorScope {
                    val translationJobs = mutableMapOf<Translation, Job>()

                    activeTranslationFlow.collectLatest { activeTranslations ->
                        val translationJobsToStop = translationJobs.filter { it.key !in activeTranslations }
                        translationJobsToStop.forEach { (download, job) ->
                            job.cancel()
                            translationJobs.remove(download)
                        }

                        val translationsToStart = activeTranslations.filter { it !in translationJobs }
                        translationsToStart.forEach { translation ->
                            translationJobs[translation] = launchTranslationJob(translation)
                        }
                    }
                }
            } finally {
                _isRunningFlow.value = false
            }
        }
    }

    private fun CoroutineScope.launchTranslationJob(translation: Translation) = launch {
        try {
            translateChapter(translation)
            if (translation.status == Translation.State.TRANSLATED) {
                removeFromQueue(translation)
            }
            if (areAllTranslationsFinished()) {
                stop()
            }
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            logcat(LogPriority.ERROR, e)
            stop()
        }
    }

    private fun cancelTranslatorJob() {
        translationJob?.cancel()
        translationJob = null
    }

    suspend fun queueChapter(manga: Manga, chapter: Chapter) {
        val source = sourceManager.get(manga.source) as? HttpSource ?: return
        val existingFile = provider.findTranslationFile(chapter.name, chapter.scanlator, manga.title, source)
        if (existingFile != null && existingFile.exists()) {
            val isComplete = try {
                if (existingFile.length() == 0L) {
                    false
                } else {
                    val content = existingFile.openInputStream()?.bufferedReader()?.use { it.readText() }
                    if (content.isNullOrBlank()) {
                        false
                    } else {
                        val parsed = Json.decodeFromString<Map<String, PageTranslation>>(content)
                        parsed.isNotEmpty() && parsed.values.any { page ->
                            page.blocks.isNotEmpty() && page.blocks.any {
                                it.translation.isNotBlank() && it.translation != it.text
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                false
            }
            if (isComplete) {
                return
            } else {
                runCatching { existingFile.delete() }
            }
        }
        val existing = queueState.value.find { it.chapter.id == chapter.id }
        if (existing != null) {
            if (existing.status == Translation.State.ERROR) {
                existing.status = Translation.State.QUEUE
                start()
            }
            return
        }
        val fromLang = TextRecognizerLanguage.fromPref(translationPreferences.translateFromLanguage())
        val toLang = TextTranslatorLanguage.fromPref(translationPreferences.translateToLanguage())
        val engine = TextTranslators.fromPref(translationPreferences.translationEngine())
        if (engine == TextTranslators.MLKIT && !TextTranslatorLanguage.mlkitSupportedLanguages().contains(toLang)) {
            withContext(Dispatchers.Main) {
                context.toast(ATMR.strings.error_mlkit_language_unsupported)
            }
            return
        }
        val translation = Translation(source, manga, chapter, fromLang, toLang)
        addToQueue(translation)
    }

    private suspend fun translateChapter(translation: Translation) = translationMutex.withLock {
        try {
            translation.error = null
            translation.status = Translation.State.TRANSLATING
            translation.stage = Translation.Stage.OCR
            translation.progress = 0

            // Directory where chapter images is stored
            val chapterPath = downloadProvider.findChapterDir(
                chapterName = translation.chapter.name,
                chapterScanlator = translation.chapter.scanlator,
                chapterUrl = translation.chapter.url,
                mangaTitle = translation.manga.title,
                source = translation.source,
            ) ?: run {
                translation.error = context.stringResource(ATMR.strings.translation_error_not_downloaded)
                translation.status = Translation.State.ERROR
                return
            }

            // Resolve effective source language (handling AUTO detection)
            val effectiveFromLang = if (translation.fromLang == TextRecognizerLanguage.AUTO) {
                val resolved = languageDetector.detectLanguage(
                    source = translation.source,
                    manga = translation.manga,
                    sampleTextProvider = { sampleChapterText(chapterPath) },
                )
                logcat(LogPriority.INFO) {
                    "Auto-detected comic language for ${translation.manga.title}: $resolved"
                }
                resolved
            } else {
                translation.fromLang
            }

            // Check if recognizer reinitialization is needed
            val recognizer = textRecognizer.takeIf { it?.language == effectiveFromLang } ?: run {
                textRecognizer?.close()
                TextRecognizer(effectiveFromLang).also { textRecognizer = it }
            }
            // Check if translator reinitialization is needed
            val selectedEngine = TextTranslators.fromPref(translationPreferences.translationEngine())

            // Validate API key if selected engine requires it
            if (selectedEngine in
                listOf(TextTranslators.GOOGLE_CLOUD, TextTranslators.GEMINI, TextTranslators.OPENROUTER)
            ) {
                val apiKey: String = when (selectedEngine) {
                    TextTranslators.GOOGLE_CLOUD -> translationPreferences.cloudTranslationApiKey().get()
                    else -> translationPreferences.translationEngineApiKey().get()
                }
                if (apiKey.isBlank()) {
                    translation.error = context.stringResource(ATMR.strings.translation_error_api_key_missing)
                    translation.status = Translation.State.ERROR
                    return
                }
            }

            val currentAICoreTranslator = textTranslator as? AICoreTranslator
            val aicoreParamsChanged = currentAICoreTranslator != null && (
                currentAICoreTranslator.modelVariant !=
                    AICoreModelVariant.fromPref(translationPreferences.aicoreModelVariant().get()) ||
                    currentAICoreTranslator.useImageContext != translationPreferences.aicoreUsePageImageContext().get()
                )
            val translator = textTranslator.takeIf {
                it != null &&
                    it.fromLang == effectiveFromLang &&
                    it.toLang == translation.toLang &&
                    currentEngine == selectedEngine &&
                    !aicoreParamsChanged
            } ?: run {
                withContext(Dispatchers.IO) {
                    textTranslator?.close()
                }
                currentEngine = selectedEngine
                selectedEngine.build(
                    translationPreferences,
                    effectiveFromLang,
                    translation.toLang,
                ).also { textTranslator = it }
            }
            // Directory where translations for a manga is stored
            val translationMangaDir = provider.getMangaDir(translation.manga.title, translation.source)

            // translations save file
            val saveFile = provider.getTranslationFileName(translation.chapter.name, translation.chapter.scanlator)

            val pages = mutableMapOf<String, PageTranslation>()
            val tmpFile = java.io.File.createTempFile("at_trans_", ".tmp", context.cacheDir)
            try {
                withContext(Dispatchers.IO) {
                    if (chapterPath.isFile) {
                        chapterPath.archiveReader(context).use { reader ->
                            val entries = reader.useEntries { entries ->
                                entries.filter {
                                    it.isFile &&
                                        ImageUtil.isImage(it.name) { reader.getInputStream(it.name)!! }
                                }
                                    .sortedWith { f1, f2 -> f1.name.compareToCaseInsensitiveNaturalOrder(f2.name) }
                                    .map { it.name }
                                    .toList()
                            }
                            translation.totalPages = entries.size
                            for ((index, entryName) in entries.withIndex()) {
                                coroutineContext.ensureActive()
                                reader.getInputStream(entryName)!!.use { inStream ->
                                    tmpFile.outputStream().use { outStream -> inStream.copyTo(outStream) }
                                }
                                val ocrResult = recognizePageBlocks(tmpFile, recognizer, effectiveFromLang)
                                val pageTranslation =
                                    buildPageTranslation(
                                        rawBlocks = ocrResult.blocks,
                                        width = ocrResult.origWidth,
                                        height = ocrResult.origHeight,
                                        fromLang = effectiveFromLang,
                                        toLang = translation.toLang,
                                        engine = selectedEngine,
                                    )
                                if (pageTranslation.blocks.isNotEmpty()) pages[entryName] = pageTranslation
                                translation.progress = index + 1
                            }

                            val translationContext = TranslationContext(
                                mangaTitle = translation.manga.title,
                                chapterTitle = translation.chapter.name,
                                genres = translation.manga.genre.orEmpty(),
                                synopsis = translation.manga.description.orEmpty(),
                                pageBitmapLoader = { pageKey ->
                                    decodeSampledBitmap(maxDimension = 768) {
                                        reader.getInputStream(pageKey)
                                    }
                                },
                                pageRegionBitmapLoader = { pageKey, topY, bottomY ->
                                    decodeRegionOrSampledBitmap(
                                        topY = topY,
                                        bottomY = bottomY,
                                        maxDimension = 768,
                                    ) {
                                        reader.getInputStream(pageKey)
                                    }
                                },
                                onPageProgress = { current, total ->
                                    translation.stage = Translation.Stage.TRANSLATING
                                    translation.progress = current
                                    translation.totalPages = total
                                },
                            )
                            translation.stage = Translation.Stage.TRANSLATING
                            translation.progress = 0
                            translation.totalPages = pages.size
                            translator.translate(pages, translationContext)
                        }
                    } else {
                        val files = chapterPath.listFiles().orEmpty()
                            .filter { ImageUtil.isImage(it.name) }
                            .sortedWith { f1, f2 ->
                                f1.name.orEmpty().compareToCaseInsensitiveNaturalOrder(f2.name.orEmpty())
                            }
                        translation.stage = Translation.Stage.OCR
                        translation.totalPages = files.size
                        for ((index, file) in files.withIndex()) {
                            coroutineContext.ensureActive()
                            file.openInputStream().use { inStream ->
                                tmpFile.outputStream().use { outStream -> inStream.copyTo(outStream) }
                            }
                            val ocrResult = recognizePageBlocks(tmpFile, recognizer, effectiveFromLang)
                            val pageTranslation =
                                buildPageTranslation(
                                    rawBlocks = ocrResult.blocks,
                                    width = ocrResult.origWidth,
                                    height = ocrResult.origHeight,
                                    fromLang = effectiveFromLang,
                                    toLang = translation.toLang,
                                    engine = selectedEngine,
                                )
                            if (pageTranslation.blocks.isNotEmpty()) pages[file.name!!] = pageTranslation
                            translation.progress = index + 1
                        }

                        val translationContext = TranslationContext(
                            mangaTitle = translation.manga.title,
                            chapterTitle = translation.chapter.name,
                            genres = translation.manga.genre.orEmpty(),
                            synopsis = translation.manga.description.orEmpty(),
                            pageBitmapLoader = { pageKey ->
                                files.find { it.name == pageKey }?.let { file ->
                                    decodeSampledBitmap(maxDimension = 768) {
                                        file.openInputStream()
                                    }
                                }
                            },
                            pageRegionBitmapLoader = { pageKey, topY, bottomY ->
                                files.find { it.name == pageKey }?.let { file ->
                                    decodeRegionOrSampledBitmap(
                                        topY = topY,
                                        bottomY = bottomY,
                                        maxDimension = 768,
                                    ) {
                                        file.openInputStream()
                                    }
                                }
                            },
                            onPageProgress = { current, total ->
                                translation.stage = Translation.Stage.TRANSLATING
                                translation.progress = current
                                translation.totalPages = total
                            },
                        )
                        translation.stage = Translation.Stage.TRANSLATING
                        translation.progress = 0
                        translation.totalPages = pages.size
                        translator.translate(pages, translationContext)
                    }
                }
            } finally {
                tmpFile.delete()
            }
            // Serialize the Map and save to translations json file
            val targetFile = translationMangaDir.findFile(saveFile) ?: translationMangaDir.createFile(saveFile)!!
            Json.encodeToStream(pages, targetFile.openOutputStream())
            translation.error = null
            translation.progress = translation.totalPages
            translation.status = Translation.State.TRANSLATED
        } catch (e: AICoreUnavailableException) {
            withContext(Dispatchers.Main) {
                context.toast(ATMR.strings.error_aicore_unavailable)
            }
            translation.error = context.stringResource(ATMR.strings.error_aicore_unavailable)
            translation.status = Translation.State.ERROR
            logcat(LogPriority.ERROR, e)
        } catch (error: Throwable) {
            val message = error.message.orEmpty()
            val userMsg = when {
                message.contains("429") || message.contains("quota", ignoreCase = true) ||
                    message.contains("rate", ignoreCase = true) ->
                    context.stringResource(ATMR.strings.translation_error_quota_exceeded)
                message.contains("network", ignoreCase = true) || message.contains("timeout", ignoreCase = true) ||
                    message.contains("connect", ignoreCase = true) ->
                    context.stringResource(ATMR.strings.translation_error_network)
                message.isNotBlank() -> message
                else -> context.stringResource(ATMR.strings.translation_error_generic, "Unknown error")
            }
            translation.error = userMsg
            translation.status = Translation.State.ERROR
            logcat(LogPriority.ERROR, error)
        }
    }

    private suspend fun sampleChapterText(chapterPath: UniFile): String? = withContext(Dispatchers.IO) {
        try {
            val tmpFile = java.io.File.createTempFile("at_sample_", ".tmp", context.cacheDir)
            try {
                if (chapterPath.isFile) {
                    chapterPath.archiveReader(context).use { reader ->
                        val entries = reader.useEntries { entries ->
                            entries.filter {
                                it.isFile && ImageUtil.isImage(it.name) { reader.getInputStream(it.name)!! }
                            }
                                .sortedWith { f1, f2 -> f1.name.compareToCaseInsensitiveNaturalOrder(f2.name) }
                                .map { it.name }
                                .toList()
                        }
                        if (entries.isEmpty()) return@withContext null
                        val candidateIndices = when {
                            entries.size > 5 -> listOf(2, 3, 4, 1, 0)
                            entries.size > 2 -> listOf(1, 2, 0)
                            entries.size > 1 -> listOf(1, 0)
                            else -> listOf(0)
                        }
                        var fallbackText: String? = null
                        for (idx in candidateIndices) {
                            val entryName = entries[idx]
                            val copied = reader.getInputStream(entryName)?.use { inStream ->
                                tmpFile.outputStream().use { outStream -> inStream.copyTo(outStream) }
                                true
                            } ?: false
                            if (copied) {
                                val image = InputImage.fromFilePath(context, android.net.Uri.fromFile(tmpFile))
                                val probed = runProbeOcr(image)
                                if (!probed.isNullOrBlank()) {
                                    if (probed.length >= 10) {
                                        return@withContext probed
                                    }
                                    if (fallbackText == null) {
                                        fallbackText = probed
                                    }
                                }
                            }
                        }
                        fallbackText
                    }
                } else {
                    val files = chapterPath.listFiles().orEmpty()
                        .filter { ImageUtil.isImage(it.name) }
                        .sortedWith { f1, f2 ->
                            f1.name.orEmpty().compareToCaseInsensitiveNaturalOrder(f2.name.orEmpty())
                        }
                    if (files.isEmpty()) return@withContext null
                    val candidateIndices = when {
                        files.size > 5 -> listOf(2, 3, 4, 1, 0)
                        files.size > 2 -> listOf(1, 2, 0)
                        files.size > 1 -> listOf(1, 0)
                        else -> listOf(0)
                    }
                    var fallbackText: String? = null
                    for (idx in candidateIndices) {
                        val file = files[idx]
                        val copied = try {
                            file.openInputStream().use { inStream ->
                                tmpFile.outputStream().use { outStream -> inStream.copyTo(outStream) }
                                true
                            }
                        } catch (_: Throwable) {
                            false
                        }
                        if (copied) {
                            val image = InputImage.fromFilePath(context, android.net.Uri.fromFile(tmpFile))
                            val probed = runProbeOcr(image)
                            if (!probed.isNullOrBlank()) {
                                if (probed.length >= 10) {
                                    return@withContext probed
                                }
                                if (fallbackText == null) {
                                    fallbackText = probed
                                }
                            }
                        }
                    }
                    fallbackText
                }
            } finally {
                tmpFile.delete()
            }
        } catch (e: Throwable) {
            logcat(LogPriority.WARN, e) { "Failed to extract sample text from chapter images" }
            null
        }
    }

    private fun runProbeOcr(image: InputImage): String? {
        val japaneseResult = try {
            TextRecognizer(TextRecognizerLanguage.JAPANESE).use { recognizer ->
                recognizer.recognize(image).text
            }
        } catch (e: Throwable) {
            logcat(LogPriority.WARN, e) { "Probe OCR with Japanese recognizer failed" }
            null
        }

        val koreanResult = try {
            TextRecognizer(TextRecognizerLanguage.KOREAN).use { recognizer ->
                recognizer.recognize(image).text
            }
        } catch (e: Throwable) {
            logcat(LogPriority.WARN, e) { "Probe OCR with Korean recognizer failed" }
            null
        }

        return selectBestProbeText(japaneseResult, koreanResult)
    }

    private fun decodeSampledBitmap(
        maxDimension: Int = 768,
        streamProvider: () -> InputStream?,
    ): Bitmap? {
        val bytes = try {
            streamProvider()?.use { it.readBytes() }
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Failed to read bytes for bitmap" }
            null
        } ?: return null

        val options = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Failed to decode image bounds" }
            return null
        }

        val origWidth = options.outWidth
        val origHeight = options.outHeight
        if (origWidth <= 0 || origHeight <= 0) return null

        var inSampleSize = 1
        val maxSide = maxOf(origWidth, origHeight)
        while (maxSide / inSampleSize > maxDimension) {
            inSampleSize *= 2
        }

        val decodeOptions = BitmapFactory.Options().apply {
            this.inSampleSize = inSampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }

        return try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOptions)
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Failed to decode sampled image bitmap" }
            null
        }
    }

    private fun decodeRegionOrSampledBitmap(
        topY: Float,
        bottomY: Float,
        maxDimension: Int = 768,
        streamProvider: () -> InputStream?,
    ): Bitmap? {
        val bytes = try {
            streamProvider()?.use { it.readBytes() }
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Failed to read bytes for region bitmap" }
            null
        } ?: return null

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Failed to decode bounds for region bitmap" }
            return null
        }

        val origWidth = bounds.outWidth
        val origHeight = bounds.outHeight
        if (origWidth <= 0 || origHeight <= 0) return null

        // For standard manga pages, full-page sampled decode is already sharp enough
        val isTallWebtoon = origHeight > (origWidth * 2.5f)
        if (!isTallWebtoon || bottomY <= topY) {
            var inSampleSize = 1
            val maxSide = maxOf(origWidth, origHeight)
            while (maxSide / inSampleSize > maxDimension) {
                inSampleSize *= 2
            }
            val decodeOptions = BitmapFactory.Options().apply {
                this.inSampleSize = inSampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            return try {
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOptions)
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "Failed to decode sampled image bitmap" }
                null
            }
        }

        // For tall webtoon strips (e.g. 800x6000), crop the vertical window covering the active chunk
        val pad = (origWidth * 0.45f).toInt().coerceAtLeast(160)
        val regionTop = (topY.toInt() - pad).coerceIn(0, origHeight - 1)
        val regionBottom = (bottomY.toInt() + pad).coerceIn(regionTop + 1, origHeight)
        val regionHeight = regionBottom - regionTop

        var inSampleSize = 1
        val maxRegionSide = maxOf(origWidth, regionHeight)
        while (maxRegionSide / inSampleSize > maxDimension) {
            inSampleSize *= 2
        }

        return try {
            @Suppress("DEPRECATION")
            val decoder = BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false)
            try {
                val rect = Rect(0, regionTop, origWidth, regionBottom)
                val decodeOptions = BitmapFactory.Options().apply {
                    this.inSampleSize = inSampleSize
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                decoder.decodeRegion(rect, decodeOptions)
            } finally {
                decoder.recycle()
            }
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Failed to decode webtoon region bitmap, falling back to full decode" }
            decodeSampledBitmap(maxDimension = maxDimension) { bytes.inputStream() }
        }
    }

    private fun isValidOcrBlockText(text: String): Boolean {
        val trimmed = text.trim()
        return trimmed.length > 1 || (trimmed.length == 1 && ComicTextPreprocessor.isValidSingleCharOcr(trimmed[0]))
    }

    private data class PageOcrResult(
        val blocks: List<TranslationBlock>,
        val origWidth: Int,
        val origHeight: Int,
    )

    /**
     * Converts ML Kit TextBlocks from a tile or full image into page-coordinate TranslationBlocks,
     * applying CJK vertical line ordering and low-confidence single-character noise filtering.
     */
    private fun extractTranslationBlocksFromOcr(
        ocrText: Text,
        fromLang: TextRecognizerLanguage,
        scaleFactor: Float,
        offsetY: Float = 0f,
    ): List<TranslationBlock> {
        val safeScale = if (scaleFactor > 0f) scaleFactor else 1.0f
        val extracted = mutableListOf<TranslationBlock>()
        for (block in ocrText.textBlocks) {
            val bounds = block.boundingBox ?: continue
            val orderedText = ComicOcrEnhancer.extractOrderedBlockText(block, fromLang)
            if (!isValidOcrBlockText(orderedText)) continue

            val cleanText = ComicTextPreprocessor.preprocessOcrBlockText(orderedText, fromLang)
            if (ComicTextPreprocessor.isLikelyOcrNoiseOrWatermark(cleanText)) continue

            // Filter low-confidence 1-character artifacts (e.g. screentone/artwork misreads)
            if (cleanText.length == 1) {
                val confidences = block.lines.mapNotNull { it.confidence }
                val avgConfidence = if (confidences.isNotEmpty()) confidences.average().toFloat() else 1.0f
                if (avgConfidence < ComicOcrEnhancer.MIN_SINGLE_CHAR_CONFIDENCE) continue
            }

            val firstLine = block.lines.firstOrNull()
            val firstElement = firstLine?.elements?.firstOrNull()
            val firstSymbol = firstElement?.symbols?.firstOrNull()
            val symBounds = firstSymbol?.boundingBox ?: firstElement?.boundingBox
            val lineCount = maxOf(1, block.lines.size)
            val rawSymWidth =
                (symBounds?.width()?.toFloat() ?: (bounds.width().toFloat() / maxOf(1, cleanText.length))) / safeScale
            val rawSymHeight =
                (symBounds?.height()?.toFloat() ?: (bounds.height().toFloat() / lineCount)) / safeScale
            val symWidth = rawSymWidth.coerceIn(8f, 36f)
            val symHeight = rawSymHeight.coerceIn(12f, 48f)
            val angle = firstLine?.angle ?: 0f

            extracted.add(
                TranslationBlock(
                    text = cleanText,
                    width = bounds.width().toFloat() / safeScale,
                    height = bounds.height().toFloat() / safeScale,
                    symWidth = symWidth,
                    symHeight = symHeight,
                    angle = angle,
                    x = bounds.left.toFloat() / safeScale,
                    y = (bounds.top.toFloat() / safeScale) + offsetY,
                ),
            )
        }
        return extracted
    }

    /**
     * Runs OCR on a single tile/page bitmap with CJK-aware upscaling, contrast enhancement,
     * and an optional inverted dark-bubble pass when normal OCR finds very little text.
     */
    private fun recognizeBitmapTile(
        sourceBitmap: Bitmap,
        recognizer: TextRecognizer,
        fromLang: TextRecognizerLanguage,
        offsetY: Float,
    ): List<TranslationBlock> {
        val scaleFactor = ComicOcrEnhancer.computeOcrScaleFactor(
            origWidth = sourceBitmap.width,
            tileHeight = sourceBitmap.height,
            fromLang = fromLang,
        )
        val isCjk = fromLang == TextRecognizerLanguage.JAPANESE ||
            fromLang == TextRecognizerLanguage.CHINESE ||
            fromLang == TextRecognizerLanguage.KOREAN

        var workingBitmap: Bitmap? = null
        var contrastBitmap: Bitmap? = null
        var invertedBitmap: Bitmap? = null
        try {
            val baseBitmap = if (scaleFactor > 1.01f) {
                val targetW = (sourceBitmap.width * scaleFactor).toInt().coerceAtLeast(1)
                val targetH = (sourceBitmap.height * scaleFactor).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(sourceBitmap, targetW, targetH, true).also {
                    workingBitmap = it
                }
            } else {
                sourceBitmap
            }

            // Slight contrast enhancement for CJK helps separate dense Kanji/Hanzi/Hangul strokes
            val primaryInput = if (isCjk) {
                try {
                    ComicOcrEnhancer.enhanceContrastBitmap(baseBitmap).also { contrastBitmap = it }
                } catch (_: Throwable) {
                    baseBitmap
                }
            } else {
                baseBitmap
            }

            val primaryResult = recognizer.recognize(InputImage.fromBitmap(primaryInput, 0))
            val primaryBlocks = extractTranslationBlocksFromOcr(
                ocrText = primaryResult,
                fromLang = fromLang,
                scaleFactor = scaleFactor,
                offsetY = offsetY,
            )

            // For CJK comics, if a tile/page yielded <= 1 block, also check inverted colors
            // to catch white-on-black narration boxes or dark speech bubbles.
            if (isCjk && primaryBlocks.size <= 1) {
                val invBlocks = try {
                    invertedBitmap = ComicOcrEnhancer.invertBitmapForDarkBubbles(baseBitmap)
                    val invResult = recognizer.recognize(InputImage.fromBitmap(invertedBitmap!!, 0))
                    extractTranslationBlocksFromOcr(
                        ocrText = invResult,
                        fromLang = fromLang,
                        scaleFactor = scaleFactor,
                        offsetY = offsetY,
                    )
                } catch (_: Throwable) {
                    emptyList()
                }
                if (invBlocks.isNotEmpty()) {
                    return ComicOcrEnhancer.deduplicateOverlappingBlocks(primaryBlocks + invBlocks)
                }
            }
            return primaryBlocks
        } finally {
            if (invertedBitmap != null && !invertedBitmap!!.isRecycled) invertedBitmap!!.recycle()
            if (contrastBitmap != null && !contrastBitmap!!.isRecycled) contrastBitmap!!.recycle()
            if (workingBitmap != null && workingBitmap !== sourceBitmap && !workingBitmap!!.isRecycled) {
                workingBitmap!!.recycle()
            }
        }
    }

    /**
     * Priority 4 CJK-enhanced OCR entry point:
     * - Slices tall webtoon strips (>2200px) into overlapping vertical tiles so ML Kit never downscales text.
     * - Applies CJK-aware upscaling, contrast enhancement, vertical line reordering, and dark-bubble pass.
     * - Falls back cleanly to direct InputImage.fromFilePath if bitmap decoding fails.
     */
    private fun recognizePageBlocks(
        file: File,
        recognizer: TextRecognizer,
        fromLang: TextRecognizerLanguage,
    ): PageOcrResult {
        val boundsOptions = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        try {
            BitmapFactory.decodeFile(file.absolutePath, boundsOptions)
        } catch (e: Throwable) {
            logcat(LogPriority.WARN, e) { "Failed to decode image bounds for OCR" }
        }
        val origWidth = boundsOptions.outWidth
        val origHeight = boundsOptions.outHeight

        if (origWidth > 0 && origHeight > 0) {
            val tileRanges = ComicOcrEnhancer.computeVerticalTileRanges(origHeight)
            if (tileRanges.size > 1) {
                // Tall webtoon strip: decode and OCR each overlapping tile at full width
                var decoder: BitmapRegionDecoder? = null
                try {
                    @Suppress("DEPRECATION")
                    decoder = BitmapRegionDecoder.newInstance(file.absolutePath, false)
                    val allTileBlocks = mutableListOf<TranslationBlock>()
                    val decodeOptions = BitmapFactory.Options().apply {
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    }
                    for (range in tileRanges) {
                        val rect = Rect(0, range.first, origWidth, range.last + 1)
                        val tileBitmap = decoder.decodeRegion(rect, decodeOptions) ?: continue
                        try {
                            val tileBlocks = recognizeBitmapTile(
                                sourceBitmap = tileBitmap,
                                recognizer = recognizer,
                                fromLang = fromLang,
                                offsetY = range.first.toFloat(),
                            )
                            allTileBlocks.addAll(tileBlocks)
                        } finally {
                            if (!tileBitmap.isRecycled) tileBitmap.recycle()
                        }
                    }
                    val deduped = ComicOcrEnhancer.deduplicateOverlappingBlocks(allTileBlocks)
                    return PageOcrResult(
                        blocks = deduped,
                        origWidth = origWidth,
                        origHeight = origHeight,
                    )
                } catch (e: Throwable) {
                    logcat(LogPriority.WARN, e) { "Webtoon tiled OCR failed, falling back to full-page OCR" }
                } finally {
                    decoder?.recycle()
                }
            } else {
                // Standard manga/comic page
                var rawBitmap: Bitmap? = null
                try {
                    val decodeOptions = BitmapFactory.Options().apply {
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    }
                    rawBitmap = BitmapFactory.decodeFile(file.absolutePath, decodeOptions)
                    if (rawBitmap != null) {
                        val blocks = recognizeBitmapTile(
                            sourceBitmap = rawBitmap,
                            recognizer = recognizer,
                            fromLang = fromLang,
                            offsetY = 0f,
                        )
                        return PageOcrResult(
                            blocks = blocks,
                            origWidth = origWidth,
                            origHeight = origHeight,
                        )
                    }
                } catch (e: Throwable) {
                    logcat(LogPriority.WARN, e) { "Enhanced bitmap OCR failed, falling back to direct InputImage" }
                } finally {
                    if (rawBitmap != null && !rawBitmap.isRecycled) rawBitmap.recycle()
                }
            }
        }

        val image = InputImage.fromFilePath(context, android.net.Uri.fromFile(file))
        val result = recognizer.recognize(image)
        val blocks = extractTranslationBlocksFromOcr(
            ocrText = result,
            fromLang = fromLang,
            scaleFactor = 1.0f,
            offsetY = 0f,
        )
        return PageOcrResult(
            blocks = blocks,
            origWidth = image.width,
            origHeight = image.height,
        )
    }

    private fun buildPageTranslation(
        rawBlocks: List<TranslationBlock>,
        width: Int,
        height: Int,
        fromLang: TextRecognizerLanguage,
        toLang: TextTranslatorLanguage = TextTranslatorLanguage.ENGLISH,
        engine: TextTranslators? = null,
    ): PageTranslation {
        val translation = PageTranslation(
            imgWidth = width.toFloat(),
            imgHeight = height.toFloat(),
            sourceLanguage = fromLang.toCloudApiCode(),
            targetLanguage = toLang.toCloudApiCode(),
            translatorType = engine?.name?.lowercase() ?: "gemini",
        )
        val dedupedBlocks = ComicOcrEnhancer.deduplicateOverlappingBlocks(rawBlocks)
        // Filter tiny furigana ruby annotations sitting next to larger Kanji columns in Japanese manga
        val preMergeBlocks = if (fromLang == TextRecognizerLanguage.JAPANESE) {
            filterJapaneseFurigana(dedupedBlocks)
        } else {
            dedupedBlocks
        }
        // Smart merge overlapping text blocks with language-specific thresholds
        val (widthThresh, xThresh, yThresh) = getLanguageSpecificMergeThresholds(fromLang)
        val mergedBlocks = smartMergeBlocks(preMergeBlocks, widthThresh, xThresh, yThresh, fromLang)
        val cleanedBlocks = mergedBlocks.mapNotNull { block ->
            val cleaned = ComicTextPreprocessor.preprocessOcrBlockText(block.text, fromLang)
            if (ComicTextPreprocessor.isLikelyOcrNoiseOrWatermark(cleaned)) {
                null
            } else {
                block.copy(text = cleaned)
            }
        }
        // Sort in comic reading order
        translation.blocks = AICoreTranslator.sortBlocksInReadingOrder(cleanedBlocks, fromLang).toMutableList()

        return translation
    }

    private fun areAllTranslationsFinished(): Boolean {
        return queueState.value.none { it.status.value <= Translation.State.TRANSLATING.value }
    }

    private fun addToQueue(translation: Translation) {
        translation.error = null
        translation.progress = 0
        translation.status = Translation.State.QUEUE
        _queueState.update {
            it + translation
        }
    }

    private fun removeFromQueue(translation: Translation) {
        _queueState.update {
            if (translation.status == Translation.State.TRANSLATING ||
                translation.status == Translation.State.QUEUE ||
                translation.status == Translation.State.ERROR
            ) {
                translation.status = Translation.State.NOT_TRANSLATED
            }
            it - translation
        }
    }

    private inline fun removeFromQueueIf(predicate: (Translation) -> Boolean) {
        _queueState.update { queue ->
            val translations = queue.filter { predicate(it) }
            translations.forEach { translation ->
                if (translation.status == Translation.State.TRANSLATING ||
                    translation.status == Translation.State.QUEUE ||
                    translation.status == Translation.State.ERROR
                ) {
                    translation.status = Translation.State.NOT_TRANSLATED
                }
            }
            queue - translations
        }
    }

    fun removeFromQueue(chapter: Chapter) {
        removeFromQueueIf { it.chapter.id == chapter.id }
    }

    fun removeFromQueue(manga: Manga) {
        removeFromQueueIf { it.manga.id == manga.id }
    }

    fun reorderQueue(translations: List<Translation>) {
        _queueState.update { currentQueue ->
            val set = translations.toSet()
            val remaining = currentQueue.filterNot { it in set }
            translations + remaining
        }
    }

    private fun internalClearQueue() {
        _queueState.update {
            it.forEach { translation ->
                if (translation.status == Translation.State.TRANSLATING ||
                    translation.status == Translation.State.QUEUE ||
                    translation.status == Translation.State.ERROR
                ) {
                    translation.status = Translation.State.NOT_TRANSLATED
                }
            }
            emptyList()
        }
    }

    companion object {
        /**
         * Get language-specific text merging thresholds.
         * Korean text has different spacing patterns than Japanese/Chinese.
         * Returns (widthThreshold, xThreshold, yThreshold)
         */
        internal fun getLanguageSpecificMergeThresholds(language: TextRecognizerLanguage): Triple<Int, Int, Int> {
            return when (language) {
                // Korean needs larger thresholds due to spacing differences in Hangul
                TextRecognizerLanguage.KOREAN -> Triple(60, 35, 40)
                // Japanese with mixed Kanji/Hiragana
                TextRecognizerLanguage.JAPANESE -> Triple(50, 30, 30)
                // Chinese characters are more uniform
                TextRecognizerLanguage.CHINESE -> Triple(45, 25, 28)
                // Default for other languages
                else -> Triple(50, 30, 30)
            }
        }

        /**
         * Selects the best probe OCR text between Japanese and Korean recognizers.
         * Always compares both results because the Japanese OCR model hallucinates Kana/Kanji
         * when fed Korean Hangul pages; real Korean pages produce clean Hangul under the Korean recognizer.
         */
        internal fun selectBestProbeText(japaneseRaw: String?, koreanRaw: String?): String? {
            val jp = japaneseRaw?.trim().orEmpty()
            val ko = koreanRaw?.trim().orEmpty()
            if (jp.isEmpty() && ko.isEmpty()) return null
            if (ko.isEmpty()) return jp
            if (jp.isEmpty()) return ko

            val hangulCount = ko.count { ComicLanguageDetector.isHangul(it) }
            val kanaCount = jp.count { ComicLanguageDetector.isKana(it) }
            val cjkCount = jp.count { ComicLanguageDetector.isCjkUnified(it) }
            val jpTotal = kanaCount + cjkCount

            val koAlnum = ko.count { it.isLetterOrDigit() }.coerceAtLeast(1)
            val jpAlnum = jp.count { it.isLetterOrDigit() }.coerceAtLeast(1)
            val hangulRatio = hangulCount.toFloat() / koAlnum
            val jpCjkRatio = jpTotal.toFloat() / jpAlnum

            // Prefer Korean only when Korean recognizer produces genuinely clean Hangul
            // (prevents Korean OCR hallucinations on Chinese Hanzi pages where kanaCount == 0)
            if (hangulCount >= 3 && hangulRatio >= 0.65f &&
                (hangulCount > jpTotal || hangulRatio > jpCjkRatio + 0.10f)
            ) {
                return ko
            }
            if (jpTotal >= 3) {
                return jp
            }
            if (hangulCount > 0) {
                return ko
            }
            return if (ko.length > jp.length) ko else jp
        }

        /**
         * Filters out tiny Japanese furigana (ruby pronunciation guides) positioned right next to
         * a significantly larger vertical Kanji column OR above/below a horizontal Kanji line.
         */
        internal fun filterJapaneseFurigana(blocks: List<TranslationBlock>): List<TranslationBlock> {
            if (blocks.size <= 1) return blocks
            val allowedRubyPunct = setOf('ー', '、', '。', '・', '…', '!', '?', '！', '？')
            return blocks.filterIndexed { idx, candidate ->
                val text = candidate.text.trim()
                val kanaCount = text.count { ComicLanguageDetector.isKana(it) }
                val isKanaOnly = kanaCount >= 2 && text.all {
                    ComicLanguageDetector.isKana(it) || it in allowedRubyPunct || it.isWhitespace()
                }
                if (!isKanaOnly) return@filterIndexed true

                val isFurigana = blocks.indices.any { otherIdx ->
                    if (otherIdx == idx) return@any false
                    val main = blocks[otherIdx]
                    val mainHasKanji = main.text.any { ComicLanguageDetector.isCjkUnified(it) }
                    if (!mainHasKanji) return@any false

                    // Case 1: Vertical furigana adjacent to the right or left edge of a larger Kanji column
                    val isSmallerVertical = candidate.symHeight <= main.symHeight * 0.65f ||
                        candidate.width <= main.symWidth * 0.70f
                    if (isSmallerVertical) {
                        val vOverlapTop = maxOf(candidate.y, main.y)
                        val vOverlapBottom = minOf(candidate.y + candidate.height, main.y + main.height)
                        val vOverlap = (vOverlapBottom - vOverlapTop).coerceAtLeast(0f)
                        val minH = minOf(candidate.height, main.height).coerceAtLeast(1f)
                        if (vOverlap / minH >= 0.45f) {
                            val rightGap = candidate.x - (main.x + main.width)
                            val leftGap = main.x - (candidate.x + candidate.width)
                            val maxEdgeDist = maxOf(main.symWidth * 1.4f, 24f)
                            if ((rightGap >= -main.symWidth * 0.35f && rightGap <= maxEdgeDist) ||
                                (leftGap >= -main.symWidth * 0.35f && leftGap <= maxEdgeDist)
                            ) {
                                return@any true
                            }
                        }
                    }

                    // Case 2: Horizontal furigana sitting directly above or below a larger Kanji line (e.g. titles)
                    val isSmallerHorizontal = candidate.height <= 30f &&
                        candidate.symHeight <= main.symHeight * 0.65f
                    if (isSmallerHorizontal) {
                        val hOverlapLeft = maxOf(candidate.x, main.x)
                        val hOverlapRight = minOf(candidate.x + candidate.width, main.x + main.width)
                        val hOverlap = (hOverlapRight - hOverlapLeft).coerceAtLeast(0f)
                        val minW = minOf(candidate.width, main.width).coerceAtLeast(1f)
                        if (hOverlap / minW >= 0.45f) {
                            val aboveGap = main.y - (candidate.y + candidate.height)
                            val belowGap = candidate.y - (main.y + main.height)
                            val maxVertDist = maxOf(main.symHeight * 1.4f, 40f)
                            if ((aboveGap >= -main.symHeight * 0.4f && aboveGap <= maxVertDist) ||
                                (belowGap >= -main.symHeight * 0.4f && belowGap <= maxVertDist)
                            ) {
                                return@any true
                            }
                        }
                    }

                    false
                }
                !isFurigana
            }
        }

        private fun isVerticalCjkBlock(block: TranslationBlock): Boolean {
            return block.height > block.width * 1.15f
        }

        private fun shouldMergeVerticalCjkBlocks(
            a: TranslationBlock,
            b: TranslationBlock,
            xThreshold: Int,
            yThreshold: Int,
        ): Boolean {
            val left = if (a.x <= b.x) a else b
            val right = if (a.x <= b.x) b else a

            val horizontalGap = right.x - (left.x + left.width)
            val maxCharWidth = maxOf(left.symWidth, right.symWidth, 16f)
            val allowedXGap = maxOf(xThreshold.toFloat(), maxCharWidth * 1.5f)
            val isXClose = horizontalGap >= -maxCharWidth * 0.5f && horizontalGap <= allowedXGap
            if (!isXClose) return false

            val overlapTop = maxOf(left.y, right.y)
            val overlapBottom = minOf(left.y + left.height, right.y + right.height)
            val overlapHeight = (overlapBottom - overlapTop).coerceAtLeast(0f)
            val minH = minOf(left.height, right.height).coerceAtLeast(1f)
            val hasVerticalOverlap = (overlapHeight / minH) >= 0.35f

            val isTopAligned =
                abs(left.y - right.y) <= maxOf(yThreshold.toFloat(), maxOf(left.symHeight, right.symHeight) * 1.5f)
            val isFontCompatible = maxOf(left.symHeight, right.symHeight) <=
                minOf(left.symHeight, right.symHeight).coerceAtLeast(1f) * 1.65f

            return (hasVerticalOverlap || isTopAligned) && isFontCompatible
        }

        internal fun smartMergeBlocks(
            blocks: List<TranslationBlock>,
            widthThreshold: Int,
            xThreshold: Int,
            yThreshold: Int,
            fromLang: TextRecognizerLanguage = TextRecognizerLanguage.ENGLISH,
        ): MutableList<TranslationBlock> {
            if (blocks.size <= 1) return blocks.toMutableList()

            val isVerticalCjkLang = fromLang == TextRecognizerLanguage.JAPANESE ||
                fromLang == TextRecognizerLanguage.CHINESE
            var list = blocks.toMutableList()
            list.sortBy { it.y }

            do {
                var mergedInPass = false
                val nextPass = mutableListOf<TranslationBlock>()
                val skip = BooleanArray(list.size)

                for (i in 0 until list.size) {
                    if (skip[i]) continue
                    var current = list[i]
                    for (j in (i + 1) until list.size) {
                        if (skip[j]) continue
                        val next = list[j]
                        val verticalMerge = isVerticalCjkLang &&
                            (isVerticalCjkBlock(current) || isVerticalCjkBlock(next)) &&
                            shouldMergeVerticalCjkBlocks(current, next, xThreshold, yThreshold)
                        if (verticalMerge) {
                            current = mergeVerticalCjkBlocks(current, next)
                            skip[j] = true
                            mergedInPass = true
                        } else if (shouldMergeTextBlock(
                                current,
                                next,
                                widthThreshold,
                                xThreshold,
                                yThreshold,
                                fromLang,
                            )
                        ) {
                            current = mergeTextBlock(current, next, fromLang)
                            skip[j] = true
                            mergedInPass = true
                        }
                    }
                    nextPass.add(current)
                }
                list = nextPass
                list.sortBy { it.y }
            } while (mergedInPass)

            return list
        }

        internal fun shouldMergeTextBlock(
            a: TranslationBlock,
            b: TranslationBlock,
            widthThreshold: Int,
            xThreshold: Int,
            yThreshold: Int,
            fromLang: TextRecognizerLanguage = TextRecognizerLanguage.ENGLISH,
        ): Boolean {
            val top = if (a.y <= b.y) a else b
            val bottom = if (a.y <= b.y) b else a

            val verticalGap = bottom.y - (top.y + top.height)
            val maxLineHeight = maxOf(top.symHeight, bottom.symHeight, 20f)
            val allowedYGap = maxOf(yThreshold.toFloat(), maxLineHeight * 1.6f)
            val isYClose = verticalGap >= -maxLineHeight * 0.6f && verticalGap <= allowedYGap

            val centerXa = top.x + top.width / 2f
            val centerXb = bottom.x + bottom.width / 2f
            val maxW = maxOf(top.width, bottom.width)
            val isCenteredAligned = kotlin.math.abs(centerXa - centerXb) <= maxOf(xThreshold.toFloat(), maxW * 0.35f)

            val overlapLeft = maxOf(top.x, bottom.x)
            val overlapRight = minOf(top.x + top.width, bottom.x + bottom.width)
            val overlapWidth = (overlapRight - overlapLeft).coerceAtLeast(0f)
            val minW = minOf(top.width, bottom.width).coerceAtLeast(1f)
            val hasHorizontalOverlap = (overlapWidth / minW) >= 0.45f

            val isLeftAligned = kotlin.math.abs(top.x - bottom.x) < xThreshold &&
                ((bottom.width < top.width) || kotlin.math.abs(top.width - bottom.width) < widthThreshold)

            val fontRatioLimit = if (fromLang == TextRecognizerLanguage.JAPANESE ||
                fromLang == TextRecognizerLanguage.CHINESE
            ) {
                1.65f
            } else {
                2.2f
            }
            val isFontCompatible = maxOf(top.symHeight, bottom.symHeight) <=
                minOf(top.symHeight, bottom.symHeight).coerceAtLeast(1f) * fontRatioLimit

            return isYClose && (isCenteredAligned || hasHorizontalOverlap || isLeftAligned) && isFontCompatible
        }

        /**
         * Merges two vertical Japanese/Chinese columns in right-to-left reading order without inserting spaces.
         */
        internal fun mergeVerticalCjkBlocks(a: TranslationBlock, b: TranslationBlock): TranslationBlock {
            val right = if (a.x >= b.x) a else b
            val left = if (a.x >= b.x) b else a

            val newX = minOf(left.x, right.x)
            val newY = minOf(left.y, right.y)
            val newWidth = maxOf(left.x + left.width, right.x + right.width) - newX
            val newHeight = maxOf(left.y + left.height, right.y + right.height) - newY

            val cleanRightText = right.text.trim().replace(Regex("\\s*\\n\\s*"), "")
            val cleanLeftText = left.text.trim().replace(Regex("\\s*\\n\\s*"), "")
            val mergedText = "$cleanRightText$cleanLeftText"

            val cleanRightTrans = right.translation.trim().replace(Regex("\\s*\\n\\s*"), " ")
            val cleanLeftTrans = left.translation.trim().replace(Regex("\\s*\\n\\s*"), " ")
            val mergedTranslation = when {
                cleanRightTrans.isBlank() -> cleanLeftTrans
                cleanLeftTrans.isBlank() -> cleanRightTrans
                else -> "$cleanRightTrans $cleanLeftTrans"
            }

            return TranslationBlock(
                text = mergedText,
                translation = mergedTranslation,
                width = newWidth,
                height = newHeight,
                x = newX,
                y = newY,
                symHeight = (left.symHeight + right.symHeight) / 2f,
                symWidth = (left.symWidth + right.symWidth) / 2f,
                angle = right.angle,
            )
        }

        internal fun mergeTextBlock(
            a: TranslationBlock,
            b: TranslationBlock,
            fromLang: TextRecognizerLanguage = TextRecognizerLanguage.ENGLISH,
        ): TranslationBlock {
            val top = if (a.y <= b.y) a else b
            val bottom = if (a.y <= b.y) b else a

            val newX = minOf(top.x, bottom.x)
            val newY = minOf(top.y, bottom.y)
            val newWidth = maxOf(top.x + top.width, bottom.x + bottom.width) - newX
            val newHeight = maxOf(top.y + top.height, bottom.y + bottom.height) - newY

            val isNoSpaceCjk = fromLang == TextRecognizerLanguage.JAPANESE ||
                fromLang == TextRecognizerLanguage.CHINESE
            val lineSep = if (isNoSpaceCjk) "" else " "
            val cleanTopText = top.text.trim().replace(Regex("\\s*\\n\\s*"), lineSep)
            val cleanBottomText = bottom.text.trim().replace(Regex("\\s*\\n\\s*"), lineSep)

            val mergedText = when {
                !isNoSpaceCjk && cleanTopText.endsWith("-") -> cleanTopText.removeSuffix("-") + cleanBottomText
                isNoSpaceCjk -> "$cleanTopText$cleanBottomText"
                else -> "$cleanTopText $cleanBottomText"
            }

            val cleanTopTrans = top.translation.trim().replace(Regex("\\s*\\n\\s*"), " ")
            val cleanBottomTrans = bottom.translation.trim().replace(Regex("\\s*\\n\\s*"), " ")
            val mergedTranslation = when {
                cleanTopTrans.isBlank() -> cleanBottomTrans
                cleanBottomTrans.isBlank() -> cleanTopTrans
                cleanTopTrans.endsWith("-") -> cleanTopTrans.removeSuffix("-") + cleanBottomTrans
                else -> "$cleanTopTrans $cleanBottomTrans"
            }

            val avgSymHeight = (top.symHeight + bottom.symHeight) / 2f
            val avgSymWidth = (top.symWidth + bottom.symWidth) / 2f

            return TranslationBlock(
                text = mergedText,
                translation = mergedTranslation,
                width = newWidth,
                height = newHeight,
                x = newX,
                y = newY,
                symHeight = avgSymHeight,
                symWidth = avgSymWidth,
                angle = top.angle,
            )
        }
    }
}
