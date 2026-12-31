package io.panelassistant.android.gecko

import android.net.Uri
import android.os.Looper
import io.panelassistant.android.DashboardRendererRig
import io.panelassistant.android.DashboardSurfaceEvents
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.WebExtension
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
    @Test fun aPageBeingReplacedIsNoLongerHeard() = inFreshGecko(LeavingPageCheck::class.java)
    @Test fun aPageAskingForTheCameraIsRefusedBeforeTheAppIsAsked() = inFreshGecko(CameraRequestCheck::class.java)
    @Test fun aLinkForANewWindowOpensInThisOne() = inFreshGecko(NewWindowCheck::class.java)
}

internal abstract class NavigationCheck : Runnable {
    val heard = mutableListOf<String>()
    val surface = DashboardRendererRig.allocate(GeckoDashboardSurface::class.java)
    val session = DashboardRendererRig.allocate(GeckoSession::class.java)
    val progress by lazy { delegate("progress") as GeckoSession.ProgressDelegate }
    val navigation by lazy { delegate("navigation") as GeckoSession.NavigationDelegate }

    override fun run() {
        Looper.beginMainLooperTest()
        Uri.beginAddressTest()
        try {
            set("events", Proxy.newProxyInstance(javaClass.classLoader, arrayOf(DashboardSurfaceEvents::class.java)) { _, method, args ->
                heard += (listOf(method.name) + args.orEmpty().drop(1)).joinToString(" ")
                if (method.name == "loadAllowed") (args!![1] as String).startsWith(HA) else null
            })
            set("listeners", linkedMapOf<String, Any>())
            val commits = ScriptSetCommits({ "set" }, { _, done -> done(null) }, { error(it) })
            set("commits", commits)
            set("knownSets", mutableSetOf("set"))
            set("questions", TopDocumentQuestions<WebExtension.Port>())
            surface.addMessageListener("externalAppV2", setOf(HA)) { _, message, _, _, _ -> heard += "page says $message" }
            commits.run {}
            check()
        } finally {
            Uri.endAddressTest()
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

    /** A document's own port, as the engine hands it over. */
    fun port(url: String): WebExtension.Port {
        val sender = DashboardRendererRig.allocate(WebExtension.MessageSender::class.java)
        put(sender, "url", url)
        put(sender, "isTopLevel", true)
        return DashboardRendererRig.allocate(WebExtension.Port::class.java).also { put(it, "sender", sender) }
    }

    /** The page behind [port] sends [message], in the words of prelude.js. */
    fun says(port: WebExtension.Port, message: String) = GeckoDashboardSurface::class.java
        .getDeclaredMethod("receive", String::class.java, WebExtension.Port::class.java).apply { isAccessible = true }
        .invoke(surface, "{\"s\":\"set\",$message}", port)

    private fun put(target: Any, name: String, value: Any) =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)

    protected fun delegate(name: String) =
        GeckoDashboardSurface::class.java.getDeclaredMethod(name).apply { isAccessible = true }.invoke(surface)
    protected fun set(name: String, value: Any) =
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

internal class LeavingPageCheck : NavigationCheck() {
    override fun check() {
        val old = port("$HA/lovelace")
        progress.onPageStart(session, "$HA/lovelace")
        says(old, HELLO)
        progress.onPageStop(session, true)
        heard.clear()
        says(old, CONNECTED)
        assertEquals(listOf("page says connected"), heard)

        progress.onPageStart(session, "$HA/config")
        heard.clear()
        says(old, CONNECTED)
        assertEquals("the page being left speaks for itself only", emptyList<String>(), heard)
        val new = port("$HA/config")
        says(new, HELLO)
        says(new, CONNECTED)
        assertEquals("the new page is heard at once", listOf("page says connected"), heard)
        progress.onPageStop(session, true)

        progress.onPageStart(session, "$HA/local/manual.zip")
        progress.onPageStop(session, false)
        heard.clear()
        says(new, CONNECTED)
        assertEquals("a load that replaced nothing leaves the page heard", listOf("page says connected"), heard)
    }

    private companion object {
        const val HELLO = "\"h\":1"
        const val CONNECTED = "\"n\":\"externalAppV2\",\"m\":\"connected\""
    }
}

internal class CameraRequestCheck : NavigationCheck() {
    private val answers = mutableListOf<String>()

    override fun check() {
        asks(video = true)
        assertEquals("nothing is reserved or lit for a picture this engine is never handed", emptyList<String>(), heard)
        assertEquals(listOf("reject"), answers)

        asks(video = false)
        assertEquals("sound alone is the app's to decide", 1, heard.count { it.startsWith("captureRequested") })
        assertEquals("the control is not refused here", listOf("reject"), answers)
    }

    private fun asks(video: Boolean) {
        fun sources(wanted: Boolean) = if (!wanted) null else arrayOf(
            DashboardRendererRig.allocate(GeckoSession.PermissionDelegate.MediaSource::class.java),
        )
        val callback = Proxy.newProxyInstance(
            javaClass.classLoader, arrayOf(GeckoSession.PermissionDelegate.MediaCallback::class.java),
        ) { _, method, _ -> answers += method.name; null } as GeckoSession.PermissionDelegate.MediaCallback
        (delegate("permissions") as GeckoSession.PermissionDelegate)
            .onMediaPermissionRequest(session, "$HA/lovelace", sources(video), sources(true), callback)
    }
}

internal class NewWindowCheck : NavigationCheck() {
    override fun check() {
        val loads = DashboardRendererRig.allocate(RecordingSession::class.java)
        set("session", loads)
        assertEquals("no other window opens", AllowOrDeny.DENY, ask("$HA/local/page.html", where = 3))
        assertEquals("the app is asked once", listOf("loadAllowed $HA/local/page.html true"), heard)
        assertEquals("$HA/local/page.html", loads.opened)

        heard.clear()
        loads.opened = null
        assertEquals(AllowOrDeny.DENY, ask("https://example.com/", where = 3))
        assertEquals("only asked about", listOf("loadAllowed https://example.com/ true"), heard)
        assertNull("the panel has no browser", loads.opened)

        heard.clear()
        assertEquals("a link in this window loads by itself", AllowOrDeny.ALLOW, ask("$HA/config", where = 1))
        assertEquals(listOf("loadAllowed $HA/config true"), heard)
        assertNull(loads.opened)
    }

    class RecordingSession : GeckoSession() {
        var opened: String? = null
        override fun loadUri(uri: String) { opened = uri }
    }
}
