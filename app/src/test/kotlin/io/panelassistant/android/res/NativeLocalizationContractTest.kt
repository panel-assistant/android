package io.panelassistant.android.res

import java.io.File
import io.panelassistant.android.i18n.AppLocale
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeLocalizationContractTest {
    // Source-text reason: native string resources, manifest labels and whole-tree R.string/literal scans are the
    // native translation catalogue contract; no test here depends on a production class, function or file name.
    private val productionRoot = File("src/main")
    private val productionKotlin = File(productionRoot, "kotlin").walkTopDown()
        .filter { it.isFile && it.extension == "kt" }
        .associate { it.relativeTo(productionRoot).invariantSeparatorsPath to it.readText() }

    private fun baseStrings(): Map<String, Boolean> {
        return stringsIn(File("src/main/res/values/strings.xml"))
    }

    private fun stringsIn(file: File): Map<String, Boolean> {
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val strings = document.getElementsByTagName("string")
        return (0 until strings.length).associate { index ->
            val attributes = strings.item(index).attributes
            attributes.getNamedItem("name").nodeValue to
                (attributes.getNamedItem("translatable")?.nodeValue != "false")
        }
    }

    @Test fun baseCatalogueHasUniqueKeysAndOnlyBrandStringsAreUntranslated() {
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File("src/main/res/values/strings.xml"))
        val catalogue = baseStrings()
        assertEquals("duplicate native string keys", document.getElementsByTagName("string").length, catalogue.size)
        assertEquals(
            setOf("app_name", "wordmark_description"),
            catalogue.filterValues { !it }.keys,
        )
    }

    @Test fun componentLabelsAndAccessibilityServiceUseResources() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        listOf(
            "@string/config_activity_label",
            "@string/guard_db_activity_label",
            "@string/dashboard_activity_label",
            "@string/admin_launcher_activity_label",
        ).forEach { assertTrue("missing manifest resource $it", manifest.contains(it)) }
        val accessibility = File("src/main/res/xml/accessibility_config.xml").readText()
        assertTrue(accessibility.contains("android:description=\"@string/a11y_description\""))
    }

    private val nativeUiSink = Regex(
        "(?:\\b(?:text|contentDescription|navigationContentDescription|subtitle)\\s*=|" +
            "\\.(?:setText|setTitle|setMessage|setPositiveButton|setNegativeButton|setNeutralButton|" +
            "setContentTitle|setContentText)\\s*\\(|" +
            "\\b(?:menu\\.add|surface\\.(?:heading|detail|caption|action)|" +
            // Native text helpers take styling arguments; text(name) can instead read a data field.
            "text(?!\\s*\\(\\s*\"[^\"\\n]*\"\\s*\\))|button|Tile|" +
            "updateForegroundStatus|startForegroundCompat|announceDeliberateRestart|" +
            "showBlockedAdmissionScreen|foregroundNotification)\\s*\\()\\s*\"([^\"\\n]*)\"",
    )

    @Test fun nativeUiSinkScanDistinguishesStyledTextFromDataReaders() {
        val source = """
            text("instance")
            text("source_hex")
            text("Native heading", 20f, body)
            text("Native \"heading\"", 20f, body)
            text("Native commented heading" /* styling */, 20f, body)
            view.text = "Native label"
            dialog.setMessage("Native message")
            surface.heading("Native notice")
        """.trimIndent()
        assertEquals(
            listOf(
                "Native heading", "Native \\", "Native commented heading",
                "Native label", "Native message", "Native notice",
            ),
            nativeUiSink.findAll(source).map { it.groupValues[1] }.toList(),
        )
    }

    @Test fun nativeUiSinksDoNotEmbedEnglishLiterals() {
        val deliberateNonLanguageLiterals = setOf(
            "Panel Assistant",
            "v\${BuildConfig.VERSION_NAME}",
            "\${(brightness.getCommanded().coerceAtLeast(0) * 100 + 127) / 255}%",
            "\${volume.getPercent()}%",
        )
        productionKotlin.forEach { (name, source) ->
            val violations = nativeUiSink.findAll(source)
                .map { it.groupValues[1] }
                .filter { literal -> literal.any(Char::isLetter) && literal !in deliberateNonLanguageLiterals }
                .toList()
            assertEquals("hardcoded native UI sink in $name", emptyList<String>(), violations)
        }
    }

    @Test fun everyAppStringReferenceResolvesAndEveryFrozenKeyIsAccountedFor() {
        val catalogue = baseStrings()
        val supplemental = stringsIn(File("src/main/res/values/proximity_wizard.xml")) +
            stringsIn(File("src/main/res/values/ha_lifecycle.xml")) +
            stringsIn(File("src/main/res/values/dashboard_loading.xml")) +
            stringsIn(File("src/main/res/values/notice.xml"))
        val kotlinReferences = productionKotlin.values.flatMap { source ->
            Regex("(?<!android\\.)R\\.string\\.([A-Za-z0-9_]+)").findAll(source).map { it.groupValues[1] }.toList()
        }.toSet()
        val xmlReferences = productionRoot.walkTopDown()
            .filter { it.isFile && (it.extension == "xml" || it.name == "AndroidManifest.xml") }
            .flatMap { file ->
                Regex("@string/([A-Za-z0-9_]+)").findAll(file.readText()).map { it.groupValues[1] }
            }
            .toSet()
        val references = kotlinReferences + xmlReferences

        assertEquals("missing base resources", emptySet<String>(), references - catalogue.keys - supplemental.keys)
        assertEquals(
            "unaccounted frozen resources",
            emptySet<String>(),
            catalogue.keys - references,
        )
    }

    @Test fun nativeResourcesAreCompleteInEveryReleaseLocale() {
        val pending = nativeStringsPendingTranslation()
        for (file in listOf("strings.xml", "proximity_wizard.xml", "notice.xml", "ha_lifecycle.xml")) {
            val base = stringsIn(File("src/main/res/values/$file"))
            for (locale in AppLocale.RELEASE_LOCALES.filterNot { it == AppLocale.ENGLISH }) {
                val directory = when (locale) {
                    "zh-Hans" -> "values-zh-rCN"
                    "pt-BR" -> "values-pt-rBR"
                    "pt-PT" -> "values-pt-rPT"
                    "zh-Hant" -> "values-b+zh+Hant"
                    else -> "values-$locale"
                }
                val translated = stringsIn(File("src/main/res/$directory/$file"))
                assertEquals("$directory $file", base.filterValues { it }.keys - pending, translated.keys)
                assertTrue("$directory $file must contain only translated strings", translated.values.all { it })
            }
        }
    }
}

/** New English texts that every other language still shows in English; the translation pass empties the list. */
internal fun nativeStringsPendingTranslation(): Set<String> =
    File("src/test/resources/i18n/native-strings-pending-translation.txt").readLines()
        .filter { it.isNotBlank() && !it.startsWith("#") }.toSet()
