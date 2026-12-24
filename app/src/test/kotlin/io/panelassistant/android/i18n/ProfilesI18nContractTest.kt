package io.panelassistant.android.i18n

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import io.panelassistant.android.device.profile.ProfilePresentation

/**
 * Exact release exceptions approved after semantic review. A fallback is never admitted by state
 * alone: its locale and key must appear here, and the catalogue parser requires its text to equal
 * the authoritative English source.
 */
internal val APPROVED_PROFILES_ENGLISH_FALLBACKS: Set<Pair<String, String>> = setOf(
    "de" to "profiles.action.rollback",
    "fr" to "profiles.error.http",
    "fr" to "profiles.section.validation",
    "it" to "profiles.error.http",
    "it" to "profiles.report.hardware",
)

/** Catalogue boundary for retained profile strings and native presentation codes. */
class ProfilesI18nContractTest {
    private val assets = File("src/main/assets")
    private val sourceFile = File(assets, "i18n/en.json")
    private val releaseTargetLocales = AppLocale.RELEASE_LOCALES.filterNot { it == AppLocale.ENGLISH }

    @Test fun `each presentation code names one record whose placeholders are its parameters`() {
        val source = SourceCatalogue.parse(sourceFile.readText())
        // Backup restore presentation belongs to the integration API, and the passive-draft TODO note is
        // profile-authored YAML guidance; neither is browser prose, so neither has a Profiles record.
        val notBrowserProse = { code: String -> code.startsWith("backup-") ||
            code == "profile-catalog-restore-unavailable" || code == "draft-todos-recorded-as-limitations" }
        ProfilePresentation.SUPPORTED_CODES.forEach { code ->
            val records = listOf("profiles.issue.$code", "profiles.result.$code").mapNotNull { source.strings[it] }
            assertEquals("$code must name ${if (notBrowserProse(code)) "no" else "one"} record", if (notBrowserProse(code)) 0 else 1, records.size)
            records.forEach { record ->
                assertEquals(
                    "$code placeholders drifted from its parameter contract",
                    ProfilePresentation.expectedParams(code),
                    record.placeholders.mapTo(sortedSetOf()) { it.removePrefix("{").removeSuffix("}") },
                )
            }
        }
    }

    @Test fun `every target carries a current promoted Profiles translation or exact approved fallback`() {
        val source = SourceCatalogue.parse(sourceFile.readText())
        val profiles = source.strings.filterKeys { it.startsWith("profiles.") }
        val observedFallbacks = mutableSetOf<Pair<String, String>>()

        APPROVED_PROFILES_ENGLISH_FALLBACKS.forEach { (locale, key) ->
            assertTrue("approved Profiles fallback names an unsupported locale: $locale", locale in releaseTargetLocales)
            assertTrue("approved Profiles fallback names a key outside the Profiles slice: $key", key in profiles)
        }

        releaseTargetLocales.forEach { locale ->
            val target = TargetCatalogue.parse(File(assets, "i18n/$locale.json").readText(), source)
            assertEquals("$locale Profiles key set must be exact", profiles.keys, target.strings.keys.filterTo(sortedSetOf()) { it.startsWith("profiles.") })
            profiles.forEach { (key, english) ->
                val translated = checkNotNull(target.strings[key]) { "$locale is missing $key" }
                val fallback = locale to key
                if (translated.state == TranslationState.ENGLISH_FALLBACK) {
                    if (!EarlyAccessReviewHold.holds(locale, key, translated) &&
                        !approvedClassCSourceHold(locale, key, translated) &&
                        FAILURE_MESSAGES_PENDING_TRANSLATION[key] != translated.sourceHash
                    ) {
                        observedFallbacks += fallback
                    }
                    assertEquals("$locale English fallback must equal the authoritative source for $key", english.text, translated.text)
                }
                assertTrue("$locale $key is not release-ready", releaseReady(locale, key, translated))
            }
        }

        assertEquals(
            "approved Profiles English fallback policy contains a stale or unexercised exception",
            APPROVED_PROFILES_ENGLISH_FALLBACKS,
            observedFallbacks,
        )
    }

}
