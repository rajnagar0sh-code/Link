package com.example.foliodesk.core.shared.ocr

/**
 * Distinguishes user-selectable language packs, script-level recognition models,
 * and internal engine support data (`osd.traineddata`).
 */
enum class OcrModelType {
    LANGUAGE,
    SCRIPT,
    OSD_SUPPORT
}

/**
 * OCR language selection strategy.
 * [AUTO_DETECT] is the product default so multilingual and mixed-script PDFs work without
 * requiring users to pre-configure English or hunt through language lists.
 */
enum class OcrLanguageMode {
    AUTO_DETECT,
    MANUAL
}

/**
 * Canonical downloadable model descriptor pinned to official `tesseract-ocr/tessdata_fast` 4.1.0.
 *
 * Integrity policy:
 * - Every URL is pinned to HTTPS `raw.githubusercontent.com/tesseract-ocr/tessdata_fast/4.1.0/...`.
 * - [expectedSha256] is `null` unless genuinely verified from the upstream release; we never invent
 *   placeholder checksums. Local tamper protection is handled via post-download SHA-256 sidecars,
 *   minimum byte checks, and binary header validation.
 */
data class OcrModelDefinition(
    val code: String,
    val displayName: String,
    val nativeName: String,
    val scriptName: String,
    val modelType: OcrModelType,
    val relativePathInTessdata: String,
    val downloadUrl: String,
    val approximateSizeBytes: Long,
    val minValidFileBytes: Long,
    val licenseName: String = "Apache-2.0",
    val expectedSha256: String? = null
) {
    val isUserSelectableLanguage: Boolean
        get() = modelType == OcrModelType.LANGUAGE

    /** Value passed into `TessBaseAPI.init(parentPath, tesseractInitCode)`. */
    val tesseractInitCode: String
        get() = relativePathInTessdata.removeSuffix(".traineddata")

    val trainedDataFileName: String
        get() = relativePathInTessdata
}

/**
 * User-selectable OCR language backed by an official `tessdata_fast` 4.1.0 `<code >.traineddata` file.
 */
data class OcrLanguageDefinition(
    val tessCode: String,
    val displayName: String,
    val nativeName: String,
    val scriptName: String,
    val approximateSizeBytes: Long,
    val minValidFileBytes: Long = (approximateSizeBytes / 3L).coerceIn(64_000L, 500_000L),
    val licenseName: String = "Apache-2.0",
    val expectedSha256: String? = null
) {
    val relativePathInTessdata: String get() = "$tessCode.traineddata"
    val downloadUrl: String get() = "${OcrLanguageCatalog.TESSDATA_FAST_BASE_URL}/$relativePathInTessdata"

    fun toModelDefinition(): OcrModelDefinition = OcrModelDefinition(
        code = tessCode,
        displayName = displayName,
        nativeName = nativeName,
        scriptName = scriptName,
        modelType = OcrModelType.LANGUAGE,
        relativePathInTessdata = relativePathInTessdata,
        downloadUrl = downloadUrl,
        approximateSizeBytes = approximateSizeBytes,
        minValidFileBytes = minValidFileBytes,
        licenseName = licenseName,
        expectedSha256 = expectedSha256
    )
}

/**
 * Writing-system script model from `tesseract-ocr/tessdata_fast` 4.1.0 `script/<Script>.traineddata`.
 * Script models recognize multiple languages written in the same script and are ideal for
 * automatic multilingual OCR with minimal downloads.
 */
data class OcrScriptDefinition(
    val scriptName: String,
    val displayName: String,
    val osdAliases: Set<String>,
    val primaryLanguageCodes: List<String>,
    val approximateSizeBytes: Long,
    val minValidFileBytes: Long = (approximateSizeBytes / 3L).coerceIn(64_000L, 500_000L),
    val licenseName: String = "Apache-2.0",
    val expectedSha256: String? = null
) {
    val code: String get() = "script/$scriptName"
    val relativePathInTessdata: String get() = "script/$scriptName.traineddata"
    val downloadUrl: String get() = "${OcrLanguageCatalog.TESSDATA_FAST_BASE_URL}/$relativePathInTessdata"

    fun toModelDefinition(): OcrModelDefinition = OcrModelDefinition(
        code = code,
        displayName = "$displayName script",
        nativeName = displayName,
        scriptName = scriptName,
        modelType = OcrModelType.SCRIPT,
        relativePathInTessdata = relativePathInTessdata,
        downloadUrl = downloadUrl,
        approximateSizeBytes = approximateSizeBytes,
        minValidFileBytes = minValidFileBytes,
        licenseName = licenseName,
        expectedSha256 = expectedSha256
    )
}

/**
 * Version-pinned catalogue of all verified `tesseract-ocr/tessdata_fast` 4.1.0 language models,
 * writing-system script models, and internal OSD support data.
 */
object OcrLanguageCatalog {
    const val TESSDATA_FAST_VERSION: String = "4.1.0"
    const val TESSDATA_FAST_BASE_URL: String =
        "https://raw.githubusercontent.com/tesseract-ocr/tessdata_fast/$TESSDATA_FAST_VERSION"

    /**
     * Internal Orientation and Script Detection support data (`osd.traineddata`).
     * Never exposed in user-facing language pickers.
     */
    val OSD_MODEL: OcrModelDefinition = OcrModelDefinition(
        code = "osd",
        displayName = "Automatic Script Detection",
        nativeName = "OSD",
        scriptName = "Orientation & Script Detection",
        modelType = OcrModelType.OSD_SUPPORT,
        relativePathInTessdata = "osd.traineddata",
        downloadUrl = "$TESSDATA_FAST_BASE_URL/osd.traineddata",
        approximateSizeBytes = 10_562_727L,
        minValidFileBytes = 500_000L
    )

    /**
     * Complete verified language catalogue from official `tesseract-ocr/tessdata_fast` 4.1.0.
     * Sorted alphabetically by English display name for fast visual scanning.
     */
    val allLanguages: List<OcrLanguageDefinition> = listOf(
        OcrLanguageDefinition("afr", "Afrikaans", "Afrikaans", "Latin", 2_017_000L),
        OcrLanguageDefinition("sqi", "Albanian", "Shqip", "Latin", 1_960_000L),
        OcrLanguageDefinition("amh", "Amharic", "አማርኛ", "Ethiopic", 2_040_000L),
        OcrLanguageDefinition("ara", "Arabic", "العربية", "Arabic", 1_430_000L),
        OcrLanguageDefinition("hye", "Armenian", "Հայերեն", "Armenian", 2_120_000L),
        OcrLanguageDefinition("asm", "Assamese", "অসমীয়া", "Bengali", 1_470_000L),
        OcrLanguageDefinition("aze", "Azerbaijani", "Azərbaycan", "Latin", 2_380_000L),
        OcrLanguageDefinition("aze_cyrl", "Azerbaijani (Cyrillic)", "Азәрбајҹан", "Cyrillic", 1_240_000L),
        OcrLanguageDefinition("eus", "Basque", "Euskara", "Latin", 2_700_000L),
        OcrLanguageDefinition("bel", "Belarusian", "Беларуская", "Cyrillic", 1_890_000L),
        OcrLanguageDefinition("ben", "Bengali", "বাংলা", "Bengali", 855_841L),
        OcrLanguageDefinition("bos", "Bosnian", "Bosanski", "Latin", 1_650_000L),
        OcrLanguageDefinition("bre", "Breton", "Brezhoneg", "Latin", 3_160_000L),
        OcrLanguageDefinition("bul", "Bulgarian", "Български", "Cyrillic", 1_760_000L),
        OcrLanguageDefinition("mya", "Burmese", "မြန်မာဘာသာ", "Myanmar", 2_540_000L),
        OcrLanguageDefinition("cat", "Catalan", "Català", "Latin", 1_630_000L),
        OcrLanguageDefinition("ceb", "Cebuano", "Cebuano", "Latin", 680_000L),
        OcrLanguageDefinition("chr", "Cherokee", "ᏣᎳᎩ", "Cherokee", 450_000L),
        OcrLanguageDefinition("chi_sim", "Chinese (Simplified)", "简体中文", "HanS", 2_450_000L),
        OcrLanguageDefinition("chi_sim_vert", "Chinese (Simplified, Vertical)", "简体中文（竖排）", "HanS_vert", 1_900_000L),
        OcrLanguageDefinition("chi_tra", "Chinese (Traditional)", "繁體中文", "HanT", 2_350_000L),
        OcrLanguageDefinition("chi_tra_vert", "Chinese (Traditional, Vertical)", "繁體中文（直排）", "HanT_vert", 1_850_000L),
        OcrLanguageDefinition("cos", "Corsican", "Corsu", "Latin", 1_310_000L),
        OcrLanguageDefinition("hrv", "Croatian", "Hrvatski", "Latin", 2_330_000L),
        OcrLanguageDefinition("ces", "Czech", "Čeština", "Latin", 2_590_000L),
        OcrLanguageDefinition("dan", "Danish", "Dansk", "Latin", 2_440_000L),
        OcrLanguageDefinition("div", "Divehi", "ދިވެހި", "Thaana", 1_190_000L),
        OcrLanguageDefinition("nld", "Dutch", "Nederlands", "Latin", 3_340_000L),
        OcrLanguageDefinition("dzo", "Dzongkha", "རྫོང་ཁ", "Tibetan", 420_000L),
        OcrLanguageDefinition("eng", "English", "English", "Latin", 4_113_088L),
        OcrLanguageDefinition("enm", "English (Middle)", "Middle English", "Latin", 2_260_000L),
        OcrLanguageDefinition("epo", "Esperanto", "Esperanto", "Latin", 2_770_000L),
        OcrLanguageDefinition("est", "Estonian", "Eesti", "Latin", 2_610_000L),
        OcrLanguageDefinition("fao", "Faroese", "Føroyskt", "Latin", 1_940_000L),
        OcrLanguageDefinition("fil", "Filipino", "Filipino", "Latin", 1_050_000L),
        OcrLanguageDefinition("fin", "Finnish", "Suomi", "Latin", 3_190_000L),
        OcrLanguageDefinition("fra", "French", "Français", "Latin", 1_110_000L),
        OcrLanguageDefinition("frm", "French (Middle)", "Moyen français", "Latin", 1_970_000L),
        OcrLanguageDefinition("glg", "Galician", "Galego", "Latin", 1_780_000L),
        OcrLanguageDefinition("kat", "Georgian", "ქართული", "Georgian", 1_970_000L),
        OcrLanguageDefinition("kat_old", "Georgian (Old)", "ძველი ქართული", "Georgian", 520_000L),
        OcrLanguageDefinition("deu", "German", "Deutsch", "Latin", 1_530_000L),
        OcrLanguageDefinition("frk", "German (Fraktur)", "Deutsch (Fraktur)", "Fraktur", 4_290_000L),
        OcrLanguageDefinition("ell", "Greek", "Ελληνικά", "Greek", 1_240_000L),
        OcrLanguageDefinition("grc", "Greek (Ancient)", "Ἀρχαία ἑλληνική", "Greek", 1_770_000L),
        OcrLanguageDefinition("guj", "Gujarati", "ગુજરાતી", "Gujarati", 1_090_000L),
        OcrLanguageDefinition("hat", "Haitian Creole", "Kreyòl ayisyen", "Latin", 1_470_000L),
        OcrLanguageDefinition("heb", "Hebrew", "עברית", "Hebrew", 880_000L),
        OcrLanguageDefinition("hin", "Hindi", "हिन्दी", "Devanagari", 1_122_751L),
        OcrLanguageDefinition("hun", "Hungarian", "Magyar", "Latin", 3_120_000L),
        OcrLanguageDefinition("isl", "Icelandic", "Íslenska", "Latin", 1_770_000L),
        OcrLanguageDefinition("ind", "Indonesian", "Bahasa Indonesia", "Latin", 1_090_000L),
        OcrLanguageDefinition("iku", "Inuktitut", "ᐃᓄᒃᑎᑐᑦ", "Canadian_Aboriginal", 1_400_000L),
        OcrLanguageDefinition("gle", "Irish", "Gaeilge", "Latin", 1_180_000L),
        OcrLanguageDefinition("ita", "Italian", "Italiano", "Latin", 1_760_000L),
        OcrLanguageDefinition("ita_old", "Italian (Old)", "Italiano antico", "Latin", 2_310_000L),
        OcrLanguageDefinition("jpn", "Japanese", "日本語", "Japanese", 2_480_000L),
        OcrLanguageDefinition("jpn_vert", "Japanese (Vertical)", "日本語（縦書き）", "Japanese_vert", 2_760_000L),
        OcrLanguageDefinition("jav", "Javanese", "Basa Jawa", "Latin", 1_760_000L),
        OcrLanguageDefinition("kan", "Kannada", "ಕನ್ನಡ", "Kannada", 1_720_000L),
        OcrLanguageDefinition("kaz", "Kazakh", "Қазақ тілі", "Cyrillic", 2_340_000L),
        OcrLanguageDefinition("khm", "Khmer", "ភាសាខ្មែរ", "Khmer", 1_420_000L),
        OcrLanguageDefinition("kor", "Korean", "한국어", "Hangul", 1_670_000L),
        OcrLanguageDefinition("kor_vert", "Korean (Vertical)", "한국어 (세로)", "Hangul_vert", 1_090_000L),
        OcrLanguageDefinition("kmr", "Kurdish (Kurmanji)", "Kurmancî", "Latin", 1_780_000L),
        OcrLanguageDefinition("kir", "Kyrgyz", "Кыргызча", "Cyrillic", 4_060_000L),
        OcrLanguageDefinition("lao", "Lao", "ພາສາລາວ", "Lao", 3_540_000L),
        OcrLanguageDefinition("lat", "Latin", "Latina", "Latin", 1_770_000L),
        OcrLanguageDefinition("lav", "Latvian", "Latviešu", "Latin", 1_770_000L),
        OcrLanguageDefinition("lit", "Lithuanian", "Lietuvių", "Latin", 2_010_000L),
        OcrLanguageDefinition("ltz", "Luxembourgish", "Lëtzebuergesch", "Latin", 1_780_000L),
        OcrLanguageDefinition("mkd", "Macedonian", "Македонски", "Cyrillic", 1_530_000L),
        OcrLanguageDefinition("msa", "Malay", "Bahasa Melayu", "Latin", 1_750_000L),
        OcrLanguageDefinition("mal", "Malayalam", "മലയാളം", "Malayalam", 1_720_000L),
        OcrLanguageDefinition("mlt", "Maltese", "Malti", "Latin", 1_770_000L),
        OcrLanguageDefinition("mri", "Maori", "Te Reo Māori", "Latin", 780_000L),
        OcrLanguageDefinition("mar", "Marathi", "मराठी", "Devanagari", 1_310_000L),
        OcrLanguageDefinition("mon", "Mongolian", "Монгол", "Cyrillic", 1_770_000L),
        OcrLanguageDefinition("nep", "Nepali", "नेपाली", "Devanagari", 1_050_000L),
        OcrLanguageDefinition("nor", "Norwegian", "Norsk", "Latin", 2_370_000L),
        OcrLanguageDefinition("oci", "Occitan", "Occitan", "Latin", 2_840_000L),
        OcrLanguageDefinition("ori", "Odia (Oriya)", "ଓଡ଼ିଆ", "Oriya", 1_360_000L),
        OcrLanguageDefinition("pus", "Pashto", "پښتو", "Arabic", 1_470_000L),
        OcrLanguageDefinition("fas", "Persian (Farsi)", "فارسی", "Arabic", 1_240_000L),
        OcrLanguageDefinition("pol", "Polish", "Polski", "Latin", 2_690_000L),
        OcrLanguageDefinition("por", "Portuguese", "Português", "Latin", 1_900_000L),
        OcrLanguageDefinition("pan", "Punjabi", "ਪੰਜਾਬੀ", "Gurmukhi", 960_000L),
        OcrLanguageDefinition("que", "Quechua", "Runasimi", "Latin", 2_590_000L),
        OcrLanguageDefinition("ron", "Romanian", "Română", "Latin", 1_920_000L),
        OcrLanguageDefinition("rus", "Russian", "Русский", "Cyrillic", 3_810_000L),
        OcrLanguageDefinition("san", "Sanskrit", "संस्कृतम्", "Devanagari", 4_900_000L),
        OcrLanguageDefinition("gla", "Scottish Gaelic", "Gàidhlig", "Latin", 1_770_000L),
        OcrLanguageDefinition("srp", "Serbian (Cyrillic)", "Српски", "Cyrillic", 1_690_000L),
        OcrLanguageDefinition("srp_latn", "Serbian (Latin)", "Srpski", "Latin", 2_010_000L),
        OcrLanguageDefinition("snd", "Sindhi", "سنڌي", "Arabic", 1_450_000L),
        OcrLanguageDefinition("sin", "Sinhala", "සිංහල", "Sinhala", 1_450_000L),
        OcrLanguageDefinition("slk", "Slovak", "Slovenčina", "Latin", 2_760_000L),
        OcrLanguageDefinition("slv", "Slovenian", "Slovenščina", "Latin", 1_810_000L),
        OcrLanguageDefinition("spa", "Spanish", "Español", "Latin", 2_190_000L),
        OcrLanguageDefinition("spa_old", "Spanish (Old)", "Español antiguo", "Latin", 2_420_000L),
        OcrLanguageDefinition("sun", "Sundanese", "Basa Sunda", "Latin", 1_280_000L),
        OcrLanguageDefinition("swa", "Swahili", "Kiswahili", "Latin", 1_450_000L),
        OcrLanguageDefinition("swe", "Swedish", "Svenska", "Latin", 2_380_000L),
        OcrLanguageDefinition("syr", "Syriac", "ܣܘܪܝܝܐ", "Syriac", 1_530_000L),
        OcrLanguageDefinition("tgk", "Tajik", "Тоҷикӣ", "Cyrillic", 1_850_000L),
        OcrLanguageDefinition("tam", "Tamil", "தமிழ்", "Tamil", 1_470_000L),
        OcrLanguageDefinition("tat", "Tatar", "Татарча", "Cyrillic", 1_240_000L),
        OcrLanguageDefinition("tel", "Telugu", "తెలుగు", "Telugu", 1_490_000L),
        OcrLanguageDefinition("tha", "Thai", "ไทย", "Thai", 1_090_000L),
        OcrLanguageDefinition("bod", "Tibetan", "བོད་ཡིག", "Tibetan", 1_290_000L),
        OcrLanguageDefinition("tir", "Tigrinya", "ትግርኛ", "Ethiopic", 960_000L),
        OcrLanguageDefinition("ton", "Tongan", "Lea faka-Tonga", "Latin", 780_000L),
        OcrLanguageDefinition("tur", "Turkish", "Türkçe", "Latin", 2_440_000L),
        OcrLanguageDefinition("ukr", "Ukrainian", "Українська", "Cyrillic", 2_590_000L),
        OcrLanguageDefinition("urd", "Urdu", "اردو", "Arabic", 1_470_000L),
        OcrLanguageDefinition("uig", "Uyghur", "ئۇيغۇرچە", "Arabic", 1_960_000L),
        OcrLanguageDefinition("uzb", "Uzbek (Latin)", "Oʻzbek", "Latin", 2_760_000L),
        OcrLanguageDefinition("uzb_cyrl", "Uzbek (Cyrillic)", "Ўзбек", "Cyrillic", 1_470_000L),
        OcrLanguageDefinition("vie", "Vietnamese", "Tiếng Việt", "Vietnamese", 1_140_000L),
        OcrLanguageDefinition("cym", "Welsh", "Cymraeg", "Latin", 1_780_000L),
        OcrLanguageDefinition("fry", "Western Frisian", "Frysk", "Latin", 1_470_000L),
        OcrLanguageDefinition("yid", "Yiddish", "ייִדיש", "Hebrew", 880_000L),
        OcrLanguageDefinition("yor", "Yoruba", "Yorùbá", "Latin", 1_050_000L)
    )

    /**
     * Complete verified writing-system script models from `tesseract-ocr/tessdata_fast` 4.1.0 `script/`.
     */
    val allScripts: List<OcrScriptDefinition> = listOf(
        OcrScriptDefinition("Arabic", "Arabic", setOf("arabic"), listOf("ara", "fas", "urd", "pus", "snd", "uig"), 1_960_000L),
        OcrScriptDefinition("Armenian", "Armenian", setOf("armenian"), listOf("hye"), 2_010_000L),
        OcrScriptDefinition("Bengali", "Bengali", setOf("bengali", "bangla"), listOf("ben", "asm"), 1_450_000L),
        OcrScriptDefinition("Canadian_Aboriginal", "Canadian Aboriginal", setOf("canadian_aboriginal", "canadian aboriginal"), listOf("iku"), 1_510_000L),
        OcrScriptDefinition("Cherokee", "Cherokee", setOf("cherokee"), listOf("chr"), 450_000L),
        OcrScriptDefinition("Cyrillic", "Cyrillic", setOf("cyrillic"), listOf("rus", "ukr", "bul", "srp", "bel", "kaz", "mkd", "mon", "kir", "tgk", "tat"), 4_400_000L),
        OcrScriptDefinition("Devanagari", "Devanagari", setOf("devanagari"), listOf("hin", "mar", "nep", "san"), 1_850_000L),
        OcrScriptDefinition("Ethiopic", "Ethiopic", setOf("ethiopic"), listOf("amh", "tir"), 2_060_000L),
        OcrScriptDefinition("Fraktur", "Fraktur", setOf("fraktur"), listOf("frk"), 4_290_000L),
        OcrScriptDefinition("Georgian", "Georgian", setOf("georgian"), listOf("kat", "kat_old"), 1_970_000L),
        OcrScriptDefinition("Greek", "Greek", setOf("greek"), listOf("ell", "grc"), 1_530_000L),
        OcrScriptDefinition("Gujarati", "Gujarati", setOf("gujarati"), listOf("guj"), 1_190_000L),
        OcrScriptDefinition("Gurmukhi", "Gurmukhi", setOf("gurmukhi", "punjabi"), listOf("pan"), 1_110_000L),
        OcrScriptDefinition("Hangul", "Korean (Hangul)", setOf("hangul", "korean"), listOf("kor"), 2_560_000L),
        OcrScriptDefinition("Hangul_vert", "Korean Vertical", setOf("hangul_vert"), listOf("kor_vert"), 1_360_000L),
        OcrScriptDefinition("HanS", "Chinese Simplified", setOf("hans", "han", "chinese", "chinese simplified", "han_simplified"), listOf("chi_sim"), 2_760_000L),
        OcrScriptDefinition("HanS_vert", "Chinese Simplified Vertical", setOf("hans_vert"), listOf("chi_sim_vert"), 2_210_000L),
        OcrScriptDefinition("HanT", "Chinese Traditional", setOf("hant", "chinese traditional", "han_traditional"), listOf("chi_tra"), 2_760_000L),
        OcrScriptDefinition("HanT_vert", "Chinese Traditional Vertical", setOf("hant_vert"), listOf("chi_tra_vert"), 2_210_000L),
        OcrScriptDefinition("Hebrew", "Hebrew", setOf("hebrew"), listOf("heb", "yid"), 1_010_000L),
        OcrScriptDefinition("Japanese", "Japanese", setOf("japanese", "hiragana", "katakana"), listOf("jpn"), 3_320_000L),
        OcrScriptDefinition("Japanese_vert", "Japanese Vertical", setOf("japanese_vert"), listOf("jpn_vert"), 3_210_000L),
        OcrScriptDefinition("Kannada", "Kannada", setOf("kannada"), listOf("kan"), 1_920_000L),
        OcrScriptDefinition("Khmer", "Khmer", setOf("khmer"), listOf("khm"), 1_530_000L),
        OcrScriptDefinition("Lao", "Lao", setOf("lao"), listOf("lao"), 3_620_000L),
        OcrScriptDefinition("Latin", "Latin", setOf("latin"), listOf("eng", "fra", "deu", "spa", "ita", "por", "nld", "pol", "tur", "ind"), 4_290_000L),
        OcrScriptDefinition("Malayalam", "Malayalam", setOf("malayalam"), listOf("mal"), 1_920_000L),
        OcrScriptDefinition("Myanmar", "Myanmar", setOf("myanmar", "burmese"), listOf("mya"), 2_720_000L),
        OcrScriptDefinition("Oriya", "Odia (Oriya)", setOf("oriya", "odia"), listOf("ori"), 1_470_000L),
        OcrScriptDefinition("Sinhala", "Sinhala", setOf("sinhala"), listOf("sin"), 1_530_000L),
        OcrScriptDefinition("Syriac", "Syriac", setOf("syriac"), listOf("syr"), 1_650_000L),
        OcrScriptDefinition("Tamil", "Tamil", setOf("tamil"), listOf("tam"), 1_650_000L),
        OcrScriptDefinition("Telugu", "Telugu", setOf("telugu"), listOf("tel"), 1_690_000L),
        OcrScriptDefinition("Thaana", "Thaana", setOf("thaana"), listOf("div"), 1_240_000L),
        OcrScriptDefinition("Thai", "Thai", setOf("thai"), listOf("tha"), 1_240_000L),
        OcrScriptDefinition("Tibetan", "Tibetan", setOf("tibetan"), listOf("bod", "dzo"), 1_470_000L),
        OcrScriptDefinition("Vietnamese", "Vietnamese", setOf("vietnamese"), listOf("vie"), 1_360_000L)
    )

    val allLanguageModels: List<OcrModelDefinition> = allLanguages.map { it.toModelDefinition() }
    val allScriptModels: List<OcrModelDefinition> = allScripts.map { it.toModelDefinition() }

    /**
     * All downloadable models including languages, scripts, and internal OSD support.
     */
    val allDownloadableModels: List<OcrModelDefinition> =
        allLanguageModels + allScriptModels + listOf(OSD_MODEL)

    private val languageByCode: Map<String, OcrLanguageDefinition> =
        allLanguages.associateBy { it.tessCode.lowercase() }

    private val scriptByNameLower: Map<String, OcrScriptDefinition> =
        allScripts.associateBy { it.scriptName.lowercase() }

    private val scriptByCodeLower: Map<String, OcrScriptDefinition> =
        allScripts.associateBy { it.code.lowercase() }

    private val modelByCodeLower: Map<String, OcrModelDefinition> =
        allDownloadableModels.associateBy { it.code.lowercase() }

    fun findLanguage(code: String): OcrLanguageDefinition? =
        languageByCode[code.trim().lowercase()]

    fun findScript(nameOrCode: String): OcrScriptDefinition? {
        val norm = nameOrCode.trim().lowercase()
        if (norm.isEmpty()) return null
        scriptByNameLower[norm]?.let { return it }
        scriptByCodeLower[norm]?.let { return it }
        return allScripts.firstOrNull { script ->
            norm in script.osdAliases || script.displayName.equals(norm, ignoreCase = true)
        }
    }

    fun findModel(code: String): OcrModelDefinition? {
        val norm = code.trim().lowercase()
        if (norm.isEmpty()) return null
        modelByCodeLower[norm]?.let { return it }
        // Support looking up a script model by bare script name (e.g. "Devanagari" -> "script/Devanagari")
        scriptByNameLower[norm]?.let { return it.toModelDefinition() }
        return null
    }

    fun languagesForScript(scriptName: String): List<OcrLanguageDefinition> {
        val target = findScript(scriptName)?.scriptName ?: scriptName
        return allLanguages.filter { it.scriptName.equals(target, ignoreCase = true) }
    }

    /**
     * Searches user-selectable OCR languages by English display name, native script name,
     * Tesseract language code, or script name. OSD is never returned.
     */
    fun searchLanguages(query: String): List<OcrLanguageDefinition> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return allLanguages
        val q = trimmed.lowercase()

        return allLanguages
            .mapNotNull { lang ->
                val codeLower = lang.tessCode.lowercase()
                val nameLower = lang.displayName.lowercase()
                val nativeLower = lang.nativeName.lowercase()
                val scriptLower = lang.scriptName.lowercase()
                val score = when {
                    codeLower == q -> 0
                    nameLower == q || nativeLower == q -> 1
                    nameLower.startsWith(q) || nativeLower.startsWith(q) -> 2
                    codeLower.startsWith(q) -> 3
                    scriptLower.startsWith(q) -> 4
                    nameLower.contains(q) || nativeLower.contains(q) -> 5
                    scriptLower.contains(q) || codeLower.contains(q) -> 6
                    else -> return@mapNotNull null
                }
                score to lang
            }
            .sortedWith(compareBy<Pair<Int, OcrLanguageDefinition>> { it.first }.thenBy { it.second.displayName })
            .map { it.second }
    }

    /**
     * Resolves a list of language/model codes into deduplicated [OcrModelDefinition]s.
     * Unknown or OSD codes are ignored for recognition lists.
     */
    fun resolveRecognitionModels(codes: List<String>): List<OcrModelDefinition> =
        codes
            .mapNotNull { findModel(it) }
            .filter { it.modelType != OcrModelType.OSD_SUPPORT }
            .distinctBy { it.code }

    fun formatTesseractSpec(models: List<OcrModelDefinition>): String =
        models
            .filter { it.modelType != OcrModelType.OSD_SUPPORT }
            .distinctBy { it.code }
            .joinToString("+") { it.tesseractInitCode }

    fun formatTesseractSpecFromCodes(codes: List<String>): String =
        formatTesseractSpec(resolveRecognitionModels(codes))

    /**
     * Selects the minimal recognition model for a detected script.
     * If the user already has a matching script model or primary language model installed for that
     * script, reuses it offline without forcing an unnecessary download. Otherwise picks the
     * official `script/<Script>` model so all languages of that writing system are covered.
     */
    fun selectPreferredModelForScript(
        scriptName: String,
        installedModelCodes: Set<String>
    ): OcrModelDefinition? {
        val scriptDef = findScript(scriptName) ?: return null
        val scriptModel = scriptDef.toModelDefinition()
        val installedLower = installedModelCodes.map { it.lowercase() }.toSet()

        // 1. Reuse already-installed script model if present
        if (scriptModel.code.lowercase() in installedLower) {
            return scriptModel
        }
        // 2. Reuse an already-installed primary language model for this script if present
        for (langCode in scriptDef.primaryLanguageCodes) {
            if (langCode.lowercase() in installedLower) {
                findModel(langCode)?.let { return it }
            }
        }
        // 3. Reuse any installed language model sharing this script
        allLanguages.firstOrNull {
            it.scriptName.equals(scriptDef.scriptName, ignoreCase = true) &&
                it.tessCode.lowercase() in installedLower
        }?.let { return it.toModelDefinition() }

        // 4. Otherwise recommend the script-level model (broadest multilingual coverage per download)
        return scriptModel
    }
}
