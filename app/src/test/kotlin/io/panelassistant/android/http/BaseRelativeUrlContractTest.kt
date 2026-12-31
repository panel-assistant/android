package io.panelassistant.android.http

import io.panelassistant.android.testsupport.TestSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Every URL the web interface emits resolves against `<base href="/">`, so Panel Assistant's proxy can mount
 * the interface under its own path by rewriting that one element. A root-relative literal would escape the
 * proxy, so a new one fails here unless it is listed below with its reason.
 */
class BaseRelativeUrlContractTest {
    // Source-text reason: lints every shipped page script and all server markup for proxy-escaping URLs; no single name is pinned.
    private val assets = File("src/main/assets")

    /** Quoted literals in page scripts that start with `/` and are not URLs the page loads or links. */
    private val scriptExceptions = mapOf(
        // OpenAPI operation paths, matched against the specification's own keys (the API tab is hidden when embedded).
        "api.js" to setOf("/api/v1/config", "/api/v1/config/export", "/api/v1/config/import", "/api/v1/restore", "/api/v1/action"),
        // Rate units shown as text.
        "info.js" to setOf("/hr", "/s"),
        // Home Assistant dashboard routes and their placeholder, not panel URLs.
        "setup.js" to setOf("/", "/dashboard-name/tab-name"),
        "configure-state.js" to setOf("/"),
        "configure-controls.js" to setOf("/dashboard-name/tab-name"),
        // Inside Home Assistant's dashboard document: a slash comparison validates its image paths, and its own
        // fetchWithAuth puts its address before the camera still's.
        "notifications.js" to setOf("/", "/api/camera_proxy/"),
        // RTSP stream path appended to the page host, not a panel HTTP URL.
        "configure-help.js" to setOf("/live"),
        // Panel Assistant's All panels route in Home Assistant, opened in the top window, not a panel URL.
        "configure-cards.js" to setOf("/panel-assistant/all/settings"),
    )

    private val scriptLiteral = Regex("""(?<![\w\\])(["'`])(/(?:[A-Za-z_?#][^"'`\s]*)?)\1""")

    @Test fun `page scripts emit no root-relative URL literal`() {
        val offenders = pageSources().flatMap { file ->
            val allowed = scriptExceptions[file.name].orEmpty()
            file.readLines().withIndex()
                .filterNot { (_, line) -> line.trimStart().let { it.startsWith("//") || it.startsWith("*") || it.startsWith("/*") } }
                .flatMap { (index, line) ->
                    scriptLiteral.findAll(line.replace("<base href=\"/\">", "")).map { it.groupValues[2] }
                        .filterNot { it in allowed }
                        .map { "${file.name}:${index + 1}: $it" }
                        .toList()
                }
        }
        assertEquals("root-relative literals escape the proxy base", emptyList<String>(), offenders)
    }

    @Test fun `the scanner finds the literal shapes it guards`() {
        listOf("fetch(\"/api/v1/status\")", "el.src = '/assets/x.js'", "location.href = `/configure`", "a.href = \"/\"")
            .forEach { assertTrue(it, scriptLiteral.containsMatchIn(it)) }
        listOf("fetch(\"api/v1/status\")", "x.split(\"/\")[0] + '/hr'.length", "/^\\/foo/.test(v)")
            .forEach { sample -> assertTrue(sample, scriptLiteral.findAll(sample).all { it.groupValues[2] in setOf("/", "/hr") }) }
    }

    // The base element itself is the one root-relative URL, and the proxy rewrites it.
    private val markupLiteral = Regex("""(?:(?<!<base )(?:href|src|action)=\\?["']|url=|(?:localizedHref|setupHref)\(")/(?!/)""")

    @Test fun `server markup emits no root-relative URL`() {
        val (callbackPage, offenders) = markupLines { markupLiteral.containsMatchIn(it) }
            .partition { """<link rel="stylesheet" href="/info.css">""" in it }
        assertEquals("root-relative markup escapes the proxy base", emptyList<String>(), offenders)
        assertEquals("only the OAuth callback page, a LAN redirect target that is never proxied, links its style from the root: $callbackPage", 1, callbackPage.size)
        listOf("""<a href="/configure">""", """"<a href=\"/install\">"""", "content='2;url=/configure'", """localizedHref("/api", strings)""")
            .forEach { assertTrue(it, markupLiteral.containsMatchIn(it)) }
    }

    /** Under the base element a bare `#fragment` resolves against the base, so a fragment link must cancel its own navigation. */
    @Test fun `every fragment link cancels its navigation`() {
        val fragmentScript = Regex("""href\s*[:=]\s*["']#""")
        val handled = Regex("""onclick|addEventListener\(\s*["']click["']|preventDefault""")
        val scriptOffenders = pageSources().filter { it.extension == "js" }.flatMap { file ->
            val lines = file.readLines()
            lines.indices.filter { fragmentScript.containsMatchIn(lines[it]) }
                .filterNot { i -> (i until minOf(lines.size, i + 7)).any { handled.containsMatchIn(lines[it]) } }
                .map { "${file.name}:${it + 1}" }
        }
        val fragmentMarkup = Regex("""href=\\?["']#""")
        val markupOffenders = markupLines { fragmentMarkup.containsMatchIn(it) && !it.contains("onclick=") }
        assertEquals("fragment links leave the page under <base href=\"/\">", emptyList<String>(), scriptOffenders + markupOffenders)
        assertTrue(fragmentScript.containsMatchIn("""el("a", { href: "#" + HASH_OF_DOT[i], text: label })"""))
        assertTrue(!handled.containsMatchIn("""el("a", { href: "#cfg-proximity-learning", class: "pbtn" })"""))
    }

    /** Every production line of server markup that [matches], with where it is for the failure message. */
    private fun markupLines(matches: (String) -> Boolean): List<String> = TestSources.productionCode().flatMap { (path, code) ->
        code.lines().withIndex().filter { matches(it.value) }.map { (index, line) -> "$path:${index + 1}: ${line.trim().take(120)}" }
    }

    private fun pageSources(): List<File> =
        assets.listFiles { f -> f.isFile && (f.extension == "js" || f.extension == "html") }!!.sortedBy { it.name }
}
