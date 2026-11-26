package io.panelassistant.android.http

import android.content.ContextWrapper
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.panelassistant.android.i18n.AppLocale
import io.panelassistant.android.i18n.CatalogueLoader
import io.panelassistant.android.testsupport.TestSources
import io.panelassistant.android.i18n.sourceHash
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The HTTP routes and the dashboard's native chips resolve strings from one loader, so a process parses and
 * hashes the source catalogue once, not once per surface (a slow panel spends seconds in that parse).
 */
class SharedCatalogueParseTest {
    private val english = """{
      "schema":1,
      "locale":"en",
      "sourceRevision":"e7c01506e9519d51b57fcf0e2b0b969a1ce44a6e",
      "strings":{
        "shell.microphone_muted":{
          "text":"Microphone muted",
          "sourceHash":"${sourceHash("Microphone muted")}",
          "surface":"shell",
          "context":"Chip shown while the hardware mute is on",
          "risk":"ordinary",
          "siblings":[],
          "placeholders":[],
          "frozen":[],
          "softMaxChars":30,
          "hardMaxChars":40
        }
      }
    }""".trimIndent()

    private val german = """{
      "schema":1,
      "locale":"de",
      "sourceRevision":"e7c01506e9519d51b57fcf0e2b0b969a1ce44a6e",
      "strings":{
        "shell.microphone_muted":{
          "text":"Mikrofon stumm",
          "sourceHash":"${sourceHash("Microphone muted")}",
          "state":"machine-cross-checked"
        }
      }
    }""".trimIndent()

    private val reads: MutableList<String> = Collections.synchronizedList(mutableListOf())

    @Before fun freshProcess() = CatalogueLoader.resetSharedForTest()
    @After fun forget() = CatalogueLoader.resetSharedForTest()

    /**
     * Every production loader is the shared one: a second `CatalogueLoader` parses the catalogue again.
     * Source-text reason: PaneldServer needs an Android Context and 66 collaborators, so no JVM test can build
     * it and observe which loader its routes use; its wiring line is checked as text instead.
     */
    @Test fun `no app source builds a catalogue loader of its own beside the shared one`() {
        val strings = TestSources.appFile("src/main/kotlin/io/panelassistant/android/i18n/Strings.kt")
        val root = strings.parentFile.parentFile.parentFile.parentFile.parentFile
        val construction = Regex("""(?<![\w.])CatalogueLoader\s*[({]""")
        val builders = root.walkTopDown().filter { it.extension == "kt" }.flatMap { file ->
            file.readLines().mapIndexedNotNull { index, line ->
                "${file.relativeTo(root)}:${index + 1}".takeIf { construction.containsMatchIn(line) }
            }
        }.toList()
        // The class declaration and the one shared instance in CatalogueLoader.assets.
        assertEquals(2, builders.size)
        assertTrue(builders.toString(), builders.all { it.startsWith("io/panelassistant/android/i18n/Strings.kt:") })
        val server = TestSources.appFile("src/main/kotlin/io/panelassistant/android/http/PaneldServer.kt").readText()
        assertTrue(Regex("""catalogueLoader by lazy \{ sharedCatalogueLoader\(appContext\) \}""").containsMatchIn(server))
    }

    @Test fun `the HTTP strings route and the dashboard share one catalogue parse`() = testApplication {
        // The process's first loader, over a reader that counts what it parses.
        CatalogueLoader.shared(create = {
            CatalogueLoader { path ->
                reads += path
                if (path == "i18n/en.json") english else error("no asset $path")
            }
        })
        val context = ContextWrapper(null)
        application {
            routing {
                get("/strings") {
                    val strings = resolvedRequestStrings(
                        call, persistedLanguage = "en", deviceLanguageTag = "en",
                        allowPseudo = false, catalogueLoader = PaneldServer.sharedCatalogueLoader(context),
                    )
                    call.respondText(strings.get("shell.microphone_muted"))
                }
            }
        }

        assertEquals("Microphone muted", client.get("/strings") { header(HttpHeaders.AcceptLanguage, "en") }.bodyAsText())
        // The dashboard's start-up preparation and its chips' lookup.
        CatalogueLoader.assets(context).prepareNative(AppLocale.ENGLISH)
        assertEquals(
            "Microphone muted",
            CatalogueLoader.assets(context).strings(AppLocale.ENGLISH).get("shell.microphone_muted"),
        )
        assertEquals("Microphone muted", client.get("/strings").bodyAsText())

        assertSame(CatalogueLoader.assets(context), PaneldServer.sharedCatalogueLoader(context))
        assertEquals(listOf("i18n/en.json"), reads.toList())
    }

    /** A settings page asking for a cold language never holds up a chip whose language is already loaded. */
    @Test fun `a warm lookup completes while another language's first read is blocked`() {
        val germanEntered = CountDownLatch(1)
        val releaseGerman = CountDownLatch(1)
        val loader = CatalogueLoader { path ->
            when (path) {
                "i18n/en.json" -> english
                "i18n/de.json" -> german.also {
                    germanEntered.countDown()
                    releaseGerman.await(10, TimeUnit.SECONDS)
                }
                else -> error("no asset $path")
            }
        }
        loader.strings(AppLocale.ENGLISH) // warmed, as the dashboard prepares it at start-up
        val cold = thread { loader.strings("de") }
        try {
            assertTrue(germanEntered.await(5, TimeUnit.SECONDS))
            val warm = CountDownLatch(1)
            thread { loader.strings(AppLocale.ENGLISH).get("shell.microphone_muted"); warm.countDown() }
            assertTrue("the warm lookup waited on the cold parse", warm.await(2, TimeUnit.SECONDS))
        } finally {
            releaseGerman.countDown()
            cold.join(10_000)
        }
        assertEquals("Mikrofon stumm", loader.strings("de").get("shell.microphone_muted"))
    }
}
