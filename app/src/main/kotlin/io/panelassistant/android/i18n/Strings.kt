package io.panelassistant.android.i18n

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class LocalizedText(
    val text: String,
    val language: String,
)

/**
 * The app's texts in one language. A key [translated] lacks is shown in English: the build leaves out every
 * missing, stale or unreviewed translation when it writes the files (tools/i18n_catalogue.py compact), so the
 * panel neither checks a catalogue nor carries the translators' notes.
 */
class Strings(
    private val english: Map<String, String>,
    private val translated: Map<String, String> = emptyMap(),
    /** The language asked for, even when individual keys fall back to English. */
    val requestedLocale: String = AppLocale.ENGLISH,
) {
    /** Effective locale of the original Settings proof surface; retained for schema compatibility. */
    val locale: String get() = when {
        requestedLocale == AppLocale.PSEUDO -> AppLocale.PSEUDO
        english.keys.all { !it.startsWith("settings.") || it in translated } -> requestedLocale
        else -> AppLocale.ENGLISH
    }

    val languages: List<String> get() = languages(emptySet())

    /** Languages actually emitted for the selected prefixes; an empty set means the whole catalogue. */
    fun languages(prefixes: Set<String>): List<String> {
        if (prefixes.isNotEmpty()) requireCataloguePrefixes(prefixes)
        return english.keys
            .asSequence()
            .filter { key -> prefixes.isEmpty() || prefixes.any(key::startsWith) }
            .mapTo(linkedSetOf()) { resolve(it).language }
            .sorted()
    }

    fun get(key: String): String = resolve(key).text

    fun has(key: String): Boolean = key in english

    /** Resolve only keys owned by one of the supplied catalogue prefixes, in canonical key order. */
    fun resolved(prefixes: Set<String>): Map<String, LocalizedText> {
        if (prefixes.isEmpty()) return emptyMap()
        requireCataloguePrefixes(prefixes)
        return english.keys
            .asSequence()
            .filter { key -> prefixes.any(key::startsWith) }
            .associateWithTo(linkedMapOf(), ::resolve)
    }

    fun resolve(key: String): LocalizedText {
        val source = english[key] ?: error("unknown i18n key: $key")
        if (requestedLocale == AppLocale.PSEUDO) return LocalizedText(pseudoLocalize(source), AppLocale.PSEUDO)
        return translated[key]?.let { LocalizedText(it, requestedLocale) } ?: LocalizedText(source, AppLocale.ENGLISH)
    }
}

private fun requireCataloguePrefixes(prefixes: Set<String>) {
    require(prefixes.all { it.matches(Regex("[a-z0-9][a-z0-9._-]*\\.")) }) {
        "catalogue prefixes must be non-empty namespace prefixes ending in a dot"
    }
}

/** Asset-backed catalogue cache. A language whose file is missing or unreadable is shown in English. */
class CatalogueLoader(private val readAsset: (String) -> String) {
    private val english: Map<String, String> by lazy { read(AppLocale.ENGLISH) }
    private val targets = java.util.concurrent.ConcurrentHashMap<String, Lazy<Map<String, String>?>>()

    /**
     * Parses the catalogue for the native surfaces' language off the calling thread, so the dashboard's
     * chips find it ready. The first parse is slow on a slow panel; run by a chip on the main thread
     * it once raised "isn't responding" during update restarts (Shelly X2i, TPA10, 2026-10-06).
     */
    suspend fun prepareNative(uiLanguage: String?) {
        withContext(Dispatchers.IO) { strings(nativeLocale(uiLanguage)) }
    }

    /**
     * Resolves [locale]'s catalogue. Each locale initialises on its own, so a cold parse of one language
     * (a settings page asking for German) never holds up a lookup of another that is already loaded, such
     * as a dashboard chip on the main thread.
     */
    fun strings(locale: String): Strings = when (locale) {
        AppLocale.PSEUDO, AppLocale.ENGLISH -> Strings(english, requestedLocale = locale)
        else -> targets.computeIfAbsent(locale) { lazy { runCatching { read(it) }.getOrNull() } }.value
            ?.let { Strings(english, it, locale) } ?: Strings(english)
    }

    /** One language's texts by key, in key order. */
    private fun read(locale: String): Map<String, String> {
        val texts = JSONObject(readAsset("i18n/$locale.json"))
        return texts.keys().asSequence().sorted().associateWithTo(linkedMapOf(), texts::getString)
    }

    companion object {
        @Volatile private var shared: CatalogueLoader? = null

        /**
         * One loader over this app's own assets for the native chips, so the catalogue is parsed
         * once per process rather than on the main thread at every dashboard build (a TPA10 ANR
         * trace, 2026-10-06, caught the main thread in that parse).
         */
        fun assets(context: android.content.Context): CatalogueLoader = shared(create = {
            context.applicationContext.let { app ->
                CatalogueLoader { app.assets.open(it).bufferedReader().use { reader -> reader.readText() } }
            }
        })

        /** The process-wide loader, made by [create] only when none exists yet. */
        internal fun shared(create: () -> CatalogueLoader): CatalogueLoader = shared ?: synchronized(this) {
            shared ?: create().also { shared = it }
        }

        /** Forget the process-wide loader, so a test starts from a process that has parsed nothing. */
        internal fun resetSharedForTest() = synchronized(this) { shared = null }

        /** The locale of the panel's own native surfaces (dashboard chips, notices): one rule for every caller. */
        fun nativeLocale(uiLanguage: String?): String = AppLocale.resolve(
            explicit = null, persisted = uiLanguage, acceptLanguage = null,
            deviceLanguageTag = java.util.Locale.getDefault().toLanguageTag(),
            allowPseudo = io.panelassistant.android.BuildConfig.DEBUG,
        )
    }
}

private val PLACEHOLDER_PATTERN = Regex("%(?:\\d+\\$)?[a-zA-Z]|\\{[a-zA-Z_][a-zA-Z0-9_]*\\}")

private fun pseudoLocalize(text: String): String {
    val accents = mapOf(
        'a' to 'à', 'A' to 'À', 'e' to 'ë', 'E' to 'Ë', 'i' to 'ï', 'I' to 'Ï',
        'o' to 'ô', 'O' to 'Ô', 'u' to 'ü', 'U' to 'Ü', 'y' to 'ÿ', 'Y' to 'Ÿ',
    )
    val protected = PLACEHOLDER_PATTERN.findAll(text).map { it.value }.toSet()
    val output = StringBuilder(text.length + 8)
    var index = 0
    while (index < text.length) {
        val placeholder = protected.firstOrNull { text.startsWith(it, index) }
        if (placeholder != null) {
            output.append(placeholder)
            index += placeholder.length
        } else {
            output.append(accents[text[index]] ?: text[index])
            index++
        }
    }
    return "［$output］"
}
