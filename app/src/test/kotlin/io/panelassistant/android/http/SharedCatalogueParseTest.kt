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
import io.panelassistant.android.i18n.sourceHash
import java.util.Collections
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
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

    private val reads: MutableList<String> = Collections.synchronizedList(mutableListOf())

    @Before fun freshProcess() = CatalogueLoader.resetSharedForTest()
    @After fun forget() = CatalogueLoader.resetSharedForTest()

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
}
