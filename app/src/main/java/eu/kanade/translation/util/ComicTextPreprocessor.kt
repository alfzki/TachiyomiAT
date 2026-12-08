package eu.kanade.translation.util

import eu.kanade.translation.detector.ComicLanguageDetector
import eu.kanade.translation.recognizer.TextRecognizerLanguage
import eu.kanade.translation.translator.TextTranslatorLanguage

object ComicTextPreprocessor {

    private val terminalPunctuation = setOf(
        '.', '?', '!', '…', '"', '\'', '”', '’', ':', ';', ')', ']', '}',
        '。', '？', '！', '」', '』', '】', '）', '〜', '～',
    )

    fun isCjkChar(c: Char): Boolean {
        return ComicLanguageDetector.isHangul(c) ||
            ComicLanguageDetector.isKana(c) ||
            ComicLanguageDetector.isCjkUnified(c)
    }

    fun isNoSpaceCjkChar(c: Char): Boolean {
        return ComicLanguageDetector.isKana(c) || ComicLanguageDetector.isCjkUnified(c)
    }

    fun isValidSingleCharOcr(c: Char): Boolean {
        return c.isDigit() ||
            c == '?' ||
            c == '!' ||
            c == '？' ||
            c == '！' ||
            c == '…' ||
            isCjkChar(c)
    }

    fun isTerminalPunctuation(char: Char?): Boolean {
        return char != null && char in terminalPunctuation
    }

    fun isLikelyOcrNoiseOrWatermark(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return true
        if (trimmed.equals("RTMTH", ignoreCase = true)) return true

        // Filter punctuation-only noise unless it's valid comic speech punctuation
        if (trimmed.none { it.isLetterOrDigit() }) {
            val allowedPunctuation = setOf(
                "...", "!?", "?!", "!", "?", "!!", "???", "??", "--",
                "…", "……", "！？", "？！", "！", "？", "！！", "？？",
            )
            if (trimmed !in allowedPunctuation) {
                return true
            }
        }

        // Single character artifacts (e.g. speed line or edge artifact misread as 'I', 'l', '|', 'A')
        // Preserve single CJK characters because 1 Hangul/Kana/Kanji/Hanzi can be a complete word
        if (trimmed.length == 1 && !isValidSingleCharOcr(trimmed[0])) {
            return true
        }

        // Pseudo-hex / zero-heavy background pattern noise
        val pseudoHexNoiseChars = setOf('0', 'o', 'O', 'e', 'E', 's', 'S', 'd', 'D', '4', ' ')
        if (trimmed.all { it in pseudoHexNoiseChars } && trimmed.count { it == '0' } >= 3) {
            return true
        }

        if (trimmed.length >= 4) {
            val nonWhitespace = trimmed.filterNot { it.isWhitespace() }
            if (nonWhitespace.isNotEmpty()) {
                val digitCount = nonWhitespace.count { it.isDigit() }
                if (digitCount.toFloat() / nonWhitespace.length.toFloat() >= 0.40f) {
                    val hasDigitContextWord = Regex(
                        "(?i)\\b(?:chapter|ch|volume|vol|page|lvl|level|hp|mp|exp|episode|ep|season|part|pt|rank|years?|number|no|am|pm|days?|hours?|mins?|minutes?|secs?|seconds?)\\b",
                    ).containsMatchIn(trimmed)
                    if (!hasDigitContextWord) {
                        return true
                    }
                }
            }
        }

        // Obvious website watermarks / scanlation URLs
        val urlPattern =
            Regex(
                "(?i)\\b(?:www\\.[a-z0-9-]+\\.[a-z]{2,}|[a-z0-9-]+\\.(?:com|net|org|gg|io|me|to|xyz|site|online|manga|scans))\\b",
            )
        if (urlPattern.containsMatchIn(trimmed)) {
            if (trimmed.length < 80 || trimmed.lines().size <= 2) {
                return true
            }
        }

        // Scanlation credits & common webtoon site watermarks
        val creditPattern =
            Regex(
                "(?i)\\b(?:read\\s+(?:manga|first|at)|uploaded\\s+by|scanlated\\s+by|translated\\s+by|newtoki|manatoki|blacktoon|booktoki)\\b",
            )
        if (creditPattern.containsMatchIn(trimmed) && trimmed.length < 80) {
            return true
        }

        // Standalone short webtoon watermark badges (e.g. "TOON", "BTOON", "STOON", "PTOON")
        if (Regex("(?i)^[a-z]{0,2}toon\\d*$").matches(trimmed)) {
            return true
        }

        return false
    }

    fun normalizeWhitespaceAndHyphens(
        text: String,
        fromLang: TextRecognizerLanguage = TextRecognizerLanguage.ENGLISH,
    ): String {
        val isNoSpaceCjk = fromLang == TextRecognizerLanguage.JAPANESE ||
            fromLang == TextRecognizerLanguage.CHINESE ||
            (
                fromLang == TextRecognizerLanguage.AUTO &&
                    text.any { isNoSpaceCjkChar(it) } &&
                    text.none { ComicLanguageDetector.isHangul(it) }
                )

        if (isNoSpaceCjk) {
            val linesJoined = text
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .split('\n')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .fold(StringBuilder()) { acc, line ->
                    if (acc.isNotEmpty()) {
                        val prevChar = acc.last()
                        val nextChar = line.first()
                        // Only insert space when both sides are Latin/digits
                        if (!isNoSpaceCjkChar(prevChar) && !isNoSpaceCjkChar(nextChar) &&
                            prevChar.isLetterOrDigit() && nextChar.isLetterOrDigit()
                        ) {
                            acc.append(' ')
                        }
                    }
                    acc.append(line)
                }
                .toString()

            return removeSpuriousCjkSpaces(linesJoined).trim()
        }

        return text
            .replace(Regex("([A-Za-z])-\\s*\\n\\s*([A-Za-z])"), "$1$2")
            .replace(Regex("-\\s*\\n\\s*"), "")
            .replace('\r', ' ')
            .replace('\n', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    /**
     * Removes stray spaces inserted by OCR between Japanese/Chinese characters
     * while preserving spaces between Latin words or numbers.
     */
    internal fun removeSpuriousCjkSpaces(text: String): String {
        val sb = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == ' ' || c == '\u3000') {
                // Find previous non-space and next non-space
                val prev = sb.lastOrNull()
                var nextIdx = i + 1
                while (nextIdx < text.length && (text[nextIdx] == ' ' || text[nextIdx] == '\u3000')) {
                    nextIdx++
                }
                val next = if (nextIdx < text.length) text[nextIdx] else null
                if (prev != null && next != null && isNoSpaceCjkChar(prev) && isNoSpaceCjkChar(next)) {
                    i = nextIdx
                    continue
                }
                // Collapse multiple spaces into one
                if (sb.isNotEmpty() && sb.last() != ' ') {
                    sb.append(' ')
                }
                i = nextIdx
                continue
            }
            sb.append(c)
            i++
        }
        return sb.toString()
    }

    fun fixCommonCjkOcrTypos(
        text: String,
        fromLang: TextRecognizerLanguage,
    ): String {
        var result = text

        // Normalize repeated CJK ellipsis dots
        result = result.replace(Regex("[・·]{3,}"), "…")
            .replace(Regex("。{3,}"), "…")
            .replace(Regex("…{3,}"), "……")

        if (fromLang == TextRecognizerLanguage.JAPANESE ||
            (fromLang == TextRecognizerLanguage.AUTO && result.any { ComicLanguageDetector.isKana(it) })
        ) {
            // Prolonged sound mark 'ー' often misread as Kanji '一' (U+4E00), '-', '|', or '1' next to Katakana
            result =
                result.replace(Regex("([\\u30A1-\\u30FA])\\s*[一\\-|1]\\s*(?=[\\u30A1-\\u30FA！？!?.。…\\s]|$)"), "$1ー")
            result = result.replace(Regex("(?<=[\\u30A1-\\u30FA])\\s*[一\\-|1]\\s*([\\u30A1-\\u30FA])"), "ー$1")
            // Stray vertical bar artifact from speech bubble border/speedline between CJK characters
            result =
                result.replace(Regex("([\\u3040-\\u30FF\\u4E00-\\u9FFF])\\|([\\u3040-\\u30FF\\u4E00-\\u9FFF])"), "$1$2")
        }

        if (fromLang == TextRecognizerLanguage.CHINESE) {
            // Stray vertical bar artifact between Hanzi
            result = result.replace(Regex("([\\u4E00-\\u9FFF])\\|([\\u4E00-\\u9FFF])"), "$1$2")
        }

        return result.trim()
    }

    private fun replacePreservingCase(text: String, pattern: String, replacementUpper: String): String {
        val regex = Regex(pattern, RegexOption.IGNORE_CASE)
        return regex.replace(text) { match ->
            val matched = match.value
            val letters = matched.filter { it.isLetter() }
            when {
                letters.isNotEmpty() && letters.all { it.isUpperCase() } -> replacementUpper
                letters.isNotEmpty() && letters.all { it.isLowerCase() } -> replacementUpper.lowercase()
                matched.firstOrNull()?.isUpperCase() == true -> {
                    val words = replacementUpper.split(" ")
                    words.joinToString(" ") { word ->
                        if (word.isNotEmpty()) {
                            word.lowercase().replaceFirstChar {
                                if (it.isLowerCase()) it.titlecase() else it.toString()
                            }
                        } else {
                            ""
                        }
                    }
                }
                else -> replacementUpper
            }
        }
    }

    fun fixCommonComicOcrTypos(text: String): String {
        var result = text

        // P! misread as ?! in comic all-caps fonts
        result = result.replace(Regex("\\b([A-Z]{2,})P!\\b"), "$1?!")

        // Specific comic vocabulary typos
        result = result.replace(Regex("(?i)\\bANYNATSP\\b"), "ANYWAYS?")
            .replace(Regex("(?i)\\bANYNATS\\b"), "ANYWAYS")
            .replace(Regex("(?i)\\bCONSERUENCESP\\b"), "CONSEQUENCES?")
            .replace(Regex("(?i)\\bCONSERUENCES\\b"), "CONSEQUENCES")
            .replace(Regex("\\bSD\\s+WH(?:Y)?\\b"), "SO WHY")
            .replace(Regex("\\bSD\\s+(?=I\\b|YOU\\b|HE\\b|SHE\\b|WE\\b|THEY\\b|IT\\b|THAT\\b)"), "SO ")
            .replace(Regex("(?i)\\bSLDNLH\\b"), "SLOWLY")
            .replace(
                Regex(
                    "(?i)\\bVY\\s+(?=TEAM|GOD|LIFE|HAND|HEAD|EYES|HEART|BODY|FAULT|OWN|SELF|SON|KID|WIFE|FAMILY|GUILD|RANK|MANA)\\b",
                ),
                "MY ",
            )
            .replace(
                Regex(
                    "(?i)\\bHON\\s+(?=AM|ARE|IS|WAS|WERE|CAN|COULD|DO|DOES|DID|WILL|WOULD|SHOULD|MUCH|MANY|LONG|FAR)\\b",
                ),
                "HOW ",
            )
            .replace(Regex("(?i)\\bPEAL\\s+WITH\\b"), "DEAL WITH")

        // Number/letter substitutions in contractions
        result = result.replace(Regex("\\b1'M\\b|\\bI'V\\b"), "I'M")
            .replace(Regex("\\b1'LL\\b"), "I'LL")
            .replace(Regex("\\b1'VE\\b"), "I'VE")
            .replace(Regex("\\b1'D\\b"), "I'D")

        // Standalone OCR word corruptions
        result = result.replace(Regex("\\bY0U\\b|\\bYOL\\b"), "YOU")
            .replace(Regex("\\bT0\\b"), "TO")
            .replace(Regex("\\bD0\\b"), "DO")
            .replace(Regex("\\bG0\\b"), "GO")
            .replace(Regex("\\bN0\\b"), "NO")
            .replace(Regex("\\bS0\\b"), "SO")

        // 0/1 inside uppercase words
        result = result.replace(Regex("(?<=[A-Z])0(?=[A-Z])"), "O")
            .replace(Regex("(?<=[A-Z])1(?=[A-Z])"), "I")

        // Missing-apostrophe contractions
        result = replacePreservingCase(result, "\\bDONT\\b", "DON'T")
        result = replacePreservingCase(result, "\\bDOESNT\\b", "DOESN'T")
        result = replacePreservingCase(result, "\\bDIDNT\\b", "DIDN'T")
        result = replacePreservingCase(result, "\\bCANT\\b", "CAN'T")
        result = replacePreservingCase(result, "\\bWONT\\b", "WON'T")
        result = replacePreservingCase(result, "\\bISNT\\b", "ISN'T")
        result = replacePreservingCase(result, "\\bARENT\\b", "AREN'T")
        result = replacePreservingCase(result, "\\bWASNT\\b", "WASN'T")
        result = replacePreservingCase(result, "\\bWERENT\\b", "WEREN'T")
        result = replacePreservingCase(result, "\\bHAVENT\\b", "HAVEN'T")
        result = replacePreservingCase(result, "\\bHASNT\\b", "HASN'T")
        result = replacePreservingCase(result, "\\bHADNT\\b", "HADN'T")
        result = replacePreservingCase(result, "\\bYOURE\\b", "YOU'RE")
        result = replacePreservingCase(result, "\\bTHEYRE\\b", "THEY'RE")
        result = replacePreservingCase(result, "\\bTHEYVE\\b|\\bTHEYVB\\b", "THEY'VE")
        result = replacePreservingCase(result, "\\bTHEYLL\\b", "THEY'LL")
        result = replacePreservingCase(result, "\\bYOULL\\b", "YOU'LL")
        result = replacePreservingCase(result, "\\bTHATS\\b", "THAT'S")
        result = replacePreservingCase(result, "\\bWHATS\\b", "WHAT'S")
        result =
            replacePreservingCase(
                result,
                "\\bLTS\\s+(?=THE\\b|A\\b|AN\\b|GO\\b|NOT\\b|ONLY\\b|JUST\\b|TOO\\b|SO\\b|VERY\\b|PRETTY\\b)",
                "IT'S ",
            )

        // Comic / manhua / martial arts OCR stroke confusions
        result = replacePreservingCase(result, "\\bOTHEER\\b", "OTHER")
        result = replacePreservingCase(result, "\\bSEGTSAT\\b|\\bSBGTS\\s+AT\\b", "SECTS AT")
        result = replacePreservingCase(result, "\\bSBGTS\\b|\\bSEGTS\\b", "SECTS")
        result = replacePreservingCase(result, "\\bSEGT\\b", "SECT")
        result = replacePreservingCase(result, "\\bDISGIPLES\\b|\\bDICIPLES\\b|\\bDISCPLES\\b", "DISCIPLES")
        result = replacePreservingCase(result, "\\bDISGIPLE\\b|\\bDICIPLE\\b|\\bDISCPLE\\b", "DISCIPLE")
        result = replacePreservingCase(result, "\\bSTL\\b|\\bSTIL\\b|\\bSULL\\b", "STILL")
        result = replacePreservingCase(result, "\\bEXUEND\\b", "EXTEND")
        result = replacePreservingCase(result, "\\bA\\s+CHAND\\b", "A HAND")
        result = replacePreservingCase(result, "\\bFRENDSHIP\\b", "FRIENDSHIP")
        result = replacePreservingCase(result, "\\bFRENDS\\b", "FRIENDS")
        result = replacePreservingCase(result, "\\bFREND\\b", "FRIEND")
        result = replacePreservingCase(result, "\\bPAVLION\\b", "PAVILION")
        result = replacePreservingCase(result, "\\bMEAVEN\\b", "HEAVEN")
        result = replacePreservingCase(result, "\\bAIGH\\s+HEAVEN\\b", "HIGH HEAVEN")
        result = replacePreservingCase(result, "\\bLAMA\\s+DISCIPLE\\b|\\bIAMADISCIPLE\\b", "I AM A DISCIPLE")
        result = replacePreservingCase(result, "\\bHASA\\b", "HAS A")
        result = replacePreservingCase(result, "\\bBYTHE\\b", "BY THE")
        result = replacePreservingCase(result, "\\bACCEPTA\\b", "ACCEPT A")
        result = replacePreservingCase(result, "\\bTHEY\\s+LL\\b", "THEY'LL")
        result = replacePreservingCase(result, "\\bONES\\s+(?=HAND\\b)", "ONE'S ")
        result = replacePreservingCase(result, "\\bCOMPORTIS\\b", "COMFORT IS")
        result = replacePreservingCase(result, "\\bOBVIOUSLYI\\b", "OBVIOUSLY I")
        result = replacePreservingCase(result, "\\bHAPPENAGAIN\\b", "HAPPEN AGAIN")
        result = replacePreservingCase(result, "\\bSPECAL\\b", "SPECIAL")
        result = replacePreservingCase(result, "\\bREQURED\\b", "REQUIRED")
        result = replacePreservingCase(result, "\\bTO\\s+TRAN\\b", "TO TRAIN")
        result = replacePreservingCase(result, "\\bNAMB\\b", "NAME")
        result = replacePreservingCase(result, "\\bEVIGT\\b", "EVICT")
        result = Regex(
            "\\b(EVICT|EVIGT|TO|LET|GIVE|TELL|WITH|FOR|HELP|BEAT|SAVING)(\\s+)(MB|MEB)\\b",
            RegexOption.IGNORE_CASE,
        ).replace(result) { m ->
            val prefix = m.groupValues[1] + m.groupValues[2]
            val mb = m.groupValues[3]
            val me = if (mb.all { it.isLowerCase() }) "me" else "ME"
            prefix + me
        }
        result = replacePreservingCase(result, "\\bBEFOR[ÉÈÊéèê](?=[^a-zA-Z0-9]|$)", "BEFORE")
        result = replacePreservingCase(result, "\\bOBMOUSLY\\b", "OBVIOUSLY")
        result = replacePreservingCase(result, "\\bCAPPEN\\b", "HAPPEN")
        result = replacePreservingCase(result, "\\bCOMPORT\\b", "COMFORT")
        result = replacePreservingCase(result, "\\bITIS\\b", "IT IS")
        result = replacePreservingCase(result, "\\bMISSEDA\\b", "MISSED A")
        result = replacePreservingCase(result, "\\bUPA\\s+(?=BIT\\b|LITTLE\\b|LOT\\b)", "UP A ")
        result = replacePreservingCase(result, "\\bBEDEMOTED\\b", "BE DEMOTED")
        result = replacePreservingCase(result, "\\bTOTRIAL\\b", "TO TRIAL")
        result = Regex(
            "\\b(OF|IN|FOR|WITH|FROM)(\\s+)(TS)(?=\\s+(?:DISCIPLES|MEMBERS|RULES|POWER|SECT)\\b)",
            RegexOption.IGNORE_CASE,
        ).replace(result) { m ->
            val prefix = m.groupValues[1] + m.groupValues[2]
            val ts = m.groupValues[3]
            val its = when {
                ts.all { it.isLowerCase() } -> "its"
                ts.first().isUpperCase() && ts.drop(1).all { it.isLowerCase() } -> "Its"
                else -> "ITS"
            }
            prefix + its
        }
        result = result.replace(Regex("([A-Za-z]{2,})ooo\\b"), "$1...")
        result = replacePreservingCase(result, "\\bYANG\\s+KA\\b", "YANG KAI")
        result = replacePreservingCase(result, "\\bMORNINGI\\b", "MORNING")
        result = replacePreservingCase(result, "\\bTRYNG\\b", "TRYING")
        result = replacePreservingCase(result, "\\bCONMPARED\\b", "COMPARED")
        result = replacePreservingCase(result, "\\bNON\\s+EXISTENT\\b", "NON-EXISTENT")

        return result
    }

    fun preprocessOcrBlockText(
        rawText: String,
        fromLang: TextRecognizerLanguage = TextRecognizerLanguage.ENGLISH,
    ): String {
        val normalized = normalizeWhitespaceAndHyphens(rawText, fromLang)
        return when (fromLang) {
            TextRecognizerLanguage.JAPANESE,
            TextRecognizerLanguage.CHINESE,
            TextRecognizerLanguage.KOREAN,
            -> fixCommonCjkOcrTypos(normalized, fromLang)
            TextRecognizerLanguage.AUTO -> {
                if (normalized.any { isCjkChar(it) }) {
                    fixCommonCjkOcrTypos(normalized, fromLang)
                } else {
                    fixCommonComicOcrTypos(normalized)
                }
            }
            TextRecognizerLanguage.ENGLISH -> fixCommonComicOcrTypos(normalized)
        }
    }

    fun toSentenceCaseForNmt(text: String): String {
        val totalLetters = text.count { it.isLetter() }
        if (totalLetters == 0) return text

        val upperLetters = text.count { it.isUpperCase() }
        if (upperLetters.toFloat() / totalLetters.toFloat() <= 0.60f) {
            return text
        }

        var lower = text.lowercase()

        // 1. Capitalize first letter of string
        lower = lower.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }

        // 2. Capitalize letter at the very start even if preceded by punctuation/quotes/whitespace
        lower = lower.replace(Regex("""^(\s*["'“‘(]*)([a-z])""")) { m ->
            m.groupValues[1] + m.groupValues[2].uppercase()
        }

        // 3. Capitalize first letter after sentence-ending punctuation [.?!…:;]
        lower = lower.replace(Regex("""([.?!…:;]["'”’)]?\s+["'“‘(]?)([a-z])""")) { m ->
            m.groupValues[1] + m.groupValues[2].uppercase()
        }

        // 4. Standalone pronoun 'i' and contractions
        lower = lower.replace(Regex("""\bi\b"""), "I")
            .replace(Regex("""\bi'm\b""", RegexOption.IGNORE_CASE), "I'm")
            .replace(Regex("""\bi'll\b""", RegexOption.IGNORE_CASE), "I'll")
            .replace(Regex("""\bi've\b""", RegexOption.IGNORE_CASE), "I've")
            .replace(Regex("""\bi'd\b""", RegexOption.IGNORE_CASE), "I'd")

        // 5. Common honorifics
        lower = lower.replace(Regex("""\bmr(?:\.|\b)""", RegexOption.IGNORE_CASE), "Mr.")
            .replace(Regex("""\bmrs(?:\.|\b)""", RegexOption.IGNORE_CASE), "Mrs.")
            .replace(Regex("""\bms(?:\.|\b)""", RegexOption.IGNORE_CASE), "Ms.")
            .replace(Regex("""\bdr(?:\.|\b)""", RegexOption.IGNORE_CASE), "Dr.")

        // 6. Common manhwa names
        lower = lower.replace(Regex("""\bsung\b""", RegexOption.IGNORE_CASE), "Sung")
            .replace(Regex("""\bjinwoo\b""", RegexOption.IGNORE_CASE), "Jinwoo")
            .replace(Regex("""\bjin-woo\b""", RegexOption.IGNORE_CASE), "Jin-Woo")

        return lower
    }

    fun prepareForNmt(
        text: String,
        fromLang: TextRecognizerLanguage,
    ): String {
        val preprocessed = preprocessOcrBlockText(text, fromLang)
        return if (fromLang == TextRecognizerLanguage.ENGLISH) {
            toSentenceCaseForNmt(preprocessed)
        } else {
            preprocessed
        }
    }

    fun postProcessNmtOutput(
        sourceText: String,
        translatedText: String,
        toLang: TextTranslatorLanguage,
    ): String {
        var result = translatedText.trim()
        if (result.isEmpty() || result.equals("RTMTH", ignoreCase = true)) return result

        result = result.replace(Regex("^[-–—]+\\s*"), "").replace(Regex("\\s+[-–—]+$"), "").trim()

        if (toLang == TextTranslatorLanguage.INDONESIAN) {
            // Hunter (EN / KO / JA / ZH)
            if (Regex("(?i)\\bhunters?\\b").containsMatchIn(sourceText) ||
                sourceText.contains("헌터") || sourceText.contains("ハンター") || sourceText.contains("猎人")
            ) {
                result = result.replace(Regex("(?i)\\bpemburu-pemburu\\b"), "Hunter")
                    .replace(Regex("(?i)\\bpemburu\\b"), "Hunter")
            }
            // Dungeon (EN / KO / JA / ZH)
            if (Regex("(?i)\\bdungeons?\\b").containsMatchIn(sourceText) ||
                sourceText.contains("던전") || sourceText.contains("ダンジョン") || sourceText.contains("地下城")
            ) {
                result = result.replace(Regex("(?i)\\bpenjara bawah tanah\\b"), "Dungeon")
                    .replace(Regex("(?i)\\bruang bawah tanah\\b"), "Dungeon")
            }
            // Guild (EN / KO / JA / ZH)
            if (Regex("(?i)\\bguilds?\\b").containsMatchIn(sourceText) ||
                sourceText.contains("길드") || sourceText.contains("ギルド") || sourceText.contains("公会")
            ) {
                result = result.replace(Regex("(?i)\\bserikat pekerja\\b"), "Guild")
                    .replace(Regex("(?i)\\bserikat\\b"), "Guild")
            }
            // Raid (EN / KO / JA)
            if (Regex("(?i)\\braids?\\b").containsMatchIn(sourceText) ||
                sourceText.contains("레이드") || sourceText.contains("レイド")
            ) {
                result = result.replace(Regex("(?i)\\bpenggerebekan\\b"), "Raid")
                    .replace(Regex("(?i)\\bserbuan\\b"), "Raid")
            }
            // Mana (EN / KO / JA)
            if (Regex("(?i)\\bmana\\b").containsMatchIn(sourceText) ||
                sourceText.contains("마나") || sourceText.contains("マナ")
            ) {
                result = result.replace(Regex("(?i)\\bmana\\b"), "Mana")
            }
            // Gate (EN / KO / JA)
            if (Regex("(?i)\\bgates?\\b").containsMatchIn(sourceText) ||
                sourceText.contains("게이트") || sourceText.contains("ゲート")
            ) {
                result = result.replace(Regex("(?i)\\bpintu gerbang\\b"), "Gerbang")
                    .replace(Regex("(?i)\\bgerbang\\b"), "Gerbang")
            }
            // Rank (EN / KO / JA)
            if (Regex("(?i)\\brank\\b").containsMatchIn(sourceText) ||
                sourceText.contains("랭크") || sourceText.contains("ランク")
            ) {
                result = result.replace(Regex("(?i)\\bperingkat\\s+([A-Za-z0-9]+)\\b"), "Rank $1")
                    .replace(Regex("(?i)\\bperingkat\\b"), "Rank")
            }
            // Awakening (EN / KO / JA)
            if (Regex("(?i)\\bawakening\\b").containsMatchIn(sourceText) ||
                sourceText.contains("각성") || sourceText.contains("覚醒")
            ) {
                result = result.replace(Regex("(?i)\\bkebangkitan\\b"), "Awakening")
            }
            // Tempered Body
            if (Regex("(?i)\\btempered\\s+body\\b").containsMatchIn(sourceText)) {
                result = result.replace(Regex("(?i)\\btubuh\\s+yang\\s+marah\\b"), "Tempered Body")
                    .replace(Regex("(?i)\\btubuh\\s+marah\\s+tubuh\\s+marah\\b"), "Tempered Body")
                    .replace(Regex("(?i)\\btubuh\\s+marah\\b"), "Tempered Body")
            }
        }

        return result
    }

    /**
     * Cleans up minor artifacts from small on-device LLMs (AICore / Gemini Nano / Gemma 4):
     * - Strips unsolicited parenthetical English glosses like "(awakened)" or "(Golden Core)"
     *   when the source text did not contain parentheses.
     * - Replaces or strips stray leaked CJK characters inside Latin-script translations (e.g. "menembus境界 Inti Emas").
     * - Fixes common CJK cultivation/manhwa mistranslations in Indonesian (e.g. 丹田 -> Dantian, 각성자 -> Awakened).
     */
    fun postProcessAiOutput(
        sourceText: String,
        translatedText: String,
        toLang: TextTranslatorLanguage,
    ): String {
        var result = translatedText.trim()
        if (result.isEmpty() || result.equals("RTMTH", ignoreCase = true)) return result

        val baseTargetCode = toLang.code.lowercase().substringBefore("-").substringBefore("_")
        val isLatinTarget = baseTargetCode !in setOf("zh", "ja", "ko")

        if (isLatinTarget) {
            // 1. Remove unsolicited parenthetical English glosses e.g. "Inti Emas (Golden Core)" -> "Inti Emas"
            val sourceHasParens = sourceText.contains('(') || sourceText.contains('（')
            if (!sourceHasParens) {
                result = result.replace(Regex("\\s*\\([A-Za-z][A-Za-z\\s-]{1,30}\\)"), "")
            }

            // 2. Replace well-known leaked CJK terms in Indonesian output before stripping stray CJK chars
            if (toLang == TextTranslatorLanguage.INDONESIAN) {
                result = result
                    .replace("境界", " ranah ")
                    .replace("丹田", " Dantian ")
                    .replace("宗门", " Sekte ")
                    .replace("金丹", " Inti Emas ")
                    .replace("각성자", " Awakened ")

                if (sourceText.contains("丹田")) {
                    result = result.replace(Regex("(?i)\\bmeridian\\s+intii?ku\\b"), "Dantianku")
                        .replace(Regex("(?i)\\bmeridian\\s+intii?\\b"), "Dantian")
                }
                if (sourceText.contains("각성자")) {
                    result = result.replace(Regex("(?i)\\borang\\s+yang\\s+telah\\s+bereinkarnasi\\b"), "Awakened")
                        .replace(Regex("(?i)\\byang\\s+telah\\s+bereinkarnasi\\b"), "yang telah Awakening")
                }
            }

            // 3. Strip any remaining stray CJK characters leaked inside a Latin-script sentence
            val hasLatinLetters = result.any { it in 'a'..'z' || it in 'A'..'Z' }
            if (hasLatinLetters && result.any { isCjkChar(it) }) {
                result = result.replace(Regex("[\\u3040-\\u30FF\\u4E00-\\u9FFF\\uAC00-\\uD7AF]+"), " ")
            }

            // Collapse extra spaces and clean space before punctuation
            result = result.replace(Regex("\\s+"), " ")
                .replace(Regex("\\s+([,.!?;:])"), "$1")
                .trim()
        }

        return result
    }

    fun splitJoinedTranslation(
        joinedTranslation: String,
        lenA: Int,
        lenB: Int,
        delimiter: String = " -- ",
    ): Pair<String, String> {
        val trimmed = joinedTranslation.trim()
        if (trimmed.contains(delimiter)) {
            val parts = trimmed.split(delimiter, limit = 2)
            return parts[0].trim() to parts[1].trim()
        }
        for (alt in listOf(" -- ", "--", " || ", "||", " | ", "|", " <#> ", "<#>", " // ", "//", " - ", " — ", " – ")) {
            if (trimmed.contains(alt)) {
                val parts = trimmed.split(alt, limit = 2)
                return parts[0].trim() to parts[1].trim()
            }
        }
        // Fallback: split words proportionally based on source text lengths
        val words = trimmed.split(Regex("""\s+""")).filter { it.isNotBlank() }
        if (words.size <= 1) {
            return trimmed to ""
        }
        val totalLen = (lenA + lenB).coerceAtLeast(1).toFloat()
        val ratioA = lenA.toFloat() / totalLen
        val splitIndex = (words.size * ratioA).toInt().coerceIn(1, words.size - 1)
        val partA = words.subList(0, splitIndex).joinToString(" ")
        val partB = words.subList(splitIndex, words.size).joinToString(" ")
        return partA to partB
    }
}
