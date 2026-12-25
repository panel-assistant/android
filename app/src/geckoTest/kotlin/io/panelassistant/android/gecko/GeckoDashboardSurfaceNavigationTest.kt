package io.panelassistant.android.gecko

import android.os.Looper
import io.panelassistant.android.DashboardRendererRig
import io.panelassistant.android.DashboardSurfaceEvents
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.WebResponse
import java.io.File
import java.lang.reflect.Proxy
import java.net.URLClassLoader

/**
 * Runs [check] in a Gecko of its own. Gecko caches the UI thread on first use, so an earlier test without a main
 * looper can leave ThreadUtils permanently failed in this worker.
 */
internal fun inFreshGecko(check: Class<out Runnable>) {
    val classpath = System.getProperty("java.class.path").split(File.pathSeparator).map { File(it).toURI().toURL() }
    URLClassLoader(classpath.toTypedArray(), ClassLoader.getSystemClassLoader().parent).use { loader ->
        (loader.loadClass(check.name).getConstructor().newInstance() as Runnable).run()
    }
}

/** What the bundled engine reports of a load reaches the app only when the page is really being replaced. */
class GeckoDashboardSurfaceNavigationTest {
    @Test fun aNewSessionsBlankPageIsNotALoad() = inFreshGecko(BlankPageCheck::class.java)
    @Test fun aRefusedLinkLeavesThePageAsItWas() = inFreshGecko(RefusedLinkCheck::class.java)
    @Test fun aFileIsReportedAndItsBytesLetGo() = inFreshGecko(FileCheck::class.java)
    @Test fun aLinkForANewWindowStartsNoLoad() = inFreshGecko(NewWindowCheck::class.java)
}

internal abstract class NavigationCheck : Runnable {
    val heard = mutableListOf<String>()
    val surface = DashboardRendererRig.allocate(GeckoDashboardSurface::class.java)
    val session = DashboardRendererRig.allocate(GeckoSession::class.java)
    val progress by lazy { delegate("progress") as GeckoSession.ProgressDelegate }
    val navigation by lazy { delegate("navigation") as GeckoSession.NavigationDelegate }

    override fun run() {
        Looper.beginMainLooperTest()
        try {
            set("events", Proxy.newProxyInstance(javaClass.classLoader, arrayOf(DashboardSurfaceEvents::class.java)) { _, method, args ->
                heard += (listOf(method.name) + args.orEmpty().drop(1)).joinToString(" ")
                if (method.name == "loadAllowed") (args!![1] as String).startsWith(HA) else null
            })
            set("listeners", linkedMapOf<String, Any>())
            val commits = ScriptSetCommits({ "set" }, { _, done -> done(null) }, { error(it) })
            set("commits", commits)
            surface.addMessageListener("externalAppV2", setOf(HA)) { _, _, _, _, _ -> }
            commits.run {}
            check()
        } finally {
            Looper.endMainLooperTest()
        }
    }

    abstract fun check()

    /** [where] is the engine's own number: 1 the current window, 3 a new tab. */
    fun ask(url: String, where: Int): AllowOrDeny? {
        val request = GeckoSession.NavigationDelegate.LoadRequest::class.java.declaredConstructors
            .single { it.parameterCount == 6 }.apply { isAccessible = true }
            .newInstance(url, null, where, 0, true, false) as GeckoSession.NavigationDelegate.LoadRequest
        return navigation.onLoadRequest(session, request)!!.poll(0)
    }

    protected fun delegate(name: String) =
        GeckoDashboardSurface::class.java.getDeclaredMethod(name).apply { isAccessible = true }.invoke(surface)
    private fun set(name: String, value: Any) =
        GeckoDashboardSurface::class.java.getDeclaredField(name).apply { isAccessible = true }.set(surface, value)

    companion object { const val HA = "http://ha.local:8123" }
}

internal class BlankPageCheck : NavigationCheck() {
    override fun check() {
        progress.onPageStart(session, "about:blank")
        navigation.onLocationChange(session, "about:blank", mutableListOf(), false)
        progress.onPageStop(session, true)
        assertEquals(listOf("historyChanged about:blank"), heard)
        progress.onPageStart(session, "$HA/lovelace")
        progress.onPageStop(session, true)
        assertEquals("the first real page is reported", listOf("pageStarted $HA/lovelace", "pageFinished"), heard.drop(1))

        heard.clear()
        navigation.onLocationChange(session, "https://example.com/", mutableListOf(), false)
        progress.onPageStop(session, true)
        assertEquals("a page outside the dashboard still finishes", listOf("historyChanged https://example.com/", "pageFinished"), heard)
    }
}

internal class RefusedLinkCheck : NavigationCheck() {
    override fun check() {
        progress.onPageStart(session, "$HA/lovelace")
        heard.clear()
        progress.onPageStart(session, "https://example.com/")
        assertEquals(AllowOrDeny.DENY, ask("https://example.com/", where = 1))
        assertEquals("only asked about", listOf("loadAllowed https://example.com/ true"), heard)
        assertEquals("messages are still matched to the page on screen", "$HA/lovelace", surface.getUrl())
    }
}

internal class FileCheck : NavigationCheck() {
    override fun check() {
        var closed = false
        val body = object : java.io.ByteArrayInputStream(ByteArray(1)) {
            override fun close() { closed = true }
        }
        val content = delegate("content") as GeckoSession.ContentDelegate
        content.onExternalResponse(session, WebResponse.Builder("$HA/local/manual.zip").body(body).build())
        assertEquals(listOf("fileArrived"), heard)
        assertTrue("the download is not left running", closed)
    }
}

internal class NewWindowCheck : NavigationCheck() {
    override fun check() {
        assertEquals(AllowOrDeny.DENY, ask("$HA/local/manual.pdf", where = 3))
        assertEquals("the app is not told of a load that will not happen", emptyList<String>(), heard)
        assertEquals("a link in this window still loads", AllowOrDeny.ALLOW, ask("$HA/config", where = 1))
        assertEquals(listOf("loadAllowed $HA/config true"), heard)
    }
}
