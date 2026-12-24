package io.panelassistant.android.gecko

import android.os.Looper
import io.panelassistant.android.Config
import io.panelassistant.android.DashboardRendererRig
import io.panelassistant.android.DashboardSurfaceEvents
import io.panelassistant.android.HaConnectionRoutes
import io.panelassistant.android.fakePreferences
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mozilla.gecko.util.DebugConfig
import org.mozilla.gecko.util.GeckoBundle
import org.mozilla.geckoview.GeckoSession
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import java.net.URLClassLoader

/**
 * Bundled GeckoView kiosk prefs and leave-page prompt handling, exercised through GeckoView's own
 * [DebugConfig] parser and [GeckoDashboardSurface]'s real [GeckoSession.PromptDelegate].
 */
class GeckoKioskPrefsTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun generatedConfigParsesThroughGeckoViewsDebugConfigWithAllKioskPrefs() {
        val prefs = fakePreferences(mapOf("ha_url" to "http://homeassistant.local:8123"))
        val config = Config(prefs.instance)
        val allowlist = BundledGeckoRuntime.secureContextAllowlist(config)
        assertEquals("homeassistant.local", allowlist)

        // When HaConnectionRoutes selects an alternate plain-HTTP route, both effective and configured hosts are allowlisted.
        prefs.values[HaConnectionRoutes.RECORD_KEY] = JSONObject()
            .put("owner", HaConnectionRoutes.ownerKey(config))
            .put("selected", "http://192.168.1.50:8123")
            .put(
                "connection",
                JSONObject()
                    .put("instance_id", "0123456789abcdef0123456789abcdef")
                    .put("user_id", "fedcba9876543210fedcba9876543210")
                    .put("urls", JSONArray(listOf("http://192.168.1.50:8123"))),
            ).toString()
        assertEquals("192.168.1.50,homeassistant.local", BundledGeckoRuntime.secureContextAllowlist(config))

        val file = File(temp.root, BundledGeckoRuntime.CONFIG_FILE)
        file.writeText(BundledGeckoRuntime.configYaml(allowlist))
        val parsed = parseConfig(file)

        assertEquals("homeassistant.local", parsed["dom.securecontext.allowlist"])
        assertEquals(true, parsed["dom.disable_beforeunload"])
        assertEquals(0, parsed["media.autoplay.default"])
        assertEquals(0, parsed["media.autoplay.blocking_policy"])
        assertEquals(false, parsed["media.autoplay.block-webaudio"])
        assertEquals(true, parsed["media.devices.insecure.enabled"])
        assertEquals(true, parsed["media.getusermedia.insecure.enabled"])
        assertEquals(false, parsed["network.lna.blocking"])
    }

    @Test fun secureContextAllowlistHandlesPlainHttpHostsIpv4Ipv6MultiHostAndExcludesHttps() {
        assertEquals(
            "192.168.1.50",
            BundledGeckoRuntime.secureContextAllowlist(listOf("http://192.168.1.50:8123")),
        )
        assertEquals(
            "fd00::1",
            BundledGeckoRuntime.secureContextAllowlist(listOf("http://[fd00::1]:8123/lovelace")),
        )
        assertEquals(
            "192.168.1.50,ha.local",
            BundledGeckoRuntime.secureContextAllowlist(
                listOf("HTTP://192.168.1.50:8123", "http://HA.local:8123", "http://192.168.1.50:9000"),
            ),
        )
        assertEquals(
            "",
            BundledGeckoRuntime.secureContextAllowlist(listOf("https://hass.example.net", "", "not-a-url")),
        )

        // Confirm GeckoView's SnakeYAML parser keeps IPv6 and empty strings as String, never List or null.
        for (value in listOf("", "fd00::1", "192.168.1.50,ha.local")) {
            val file = File(temp.root, "gecko-${value.hashCode()}.yaml")
            file.writeText(BundledGeckoRuntime.configYaml(value))
            val parsed = parseConfig(file)
            assertEquals("allowlist stays exact String for '$value'", value, parsed["dom.securecontext.allowlist"])
        }
    }

    @Test fun runtimePrefsSyncRewritesFileAndPushesLivePrefWhenAddressChangesAndGatesLoads() {
        val pushed = mutableListOf<String>()
        val callbacks = mutableListOf<(Throwable?) -> Unit>()
        val sync = GeckoRuntimePrefsSync { allowlist, done ->
            pushed += allowlist
            callbacks += done
        }
        val file = File(temp.root, BundledGeckoRuntime.CONFIG_FILE)

        // Cold start writes the file and needs no live pref IPC.
        sync.prepareForStart(file, "ha-one.local")
        assertEquals("ha-one.local", parseConfig(file)["dom.securecontext.allowlist"])
        assertEquals(emptyList<String>(), pushed)

        // Unchanged address does not push again.
        assertEquals(null, sync.syncLive(file, "ha-one.local"))
        assertEquals(emptyList<String>(), pushed)

        // Address changes while running: rewrites YAML, pushes live pref, holds loads until settled.
        val push = sync.syncLive(file, "192.168.1.50")
        assertNotNull("changed address must push live pref", push)
        assertEquals("192.168.1.50", parseConfig(file)["dom.securecontext.allowlist"])

        val loads = mutableListOf<String>()
        sync.whenSettled { loads += "dashboard" }
        assertEquals("load waits while live allowlist update is in flight", emptyList<String>(), loads)

        push!!.invoke()
        assertEquals(listOf("192.168.1.50"), pushed)
        callbacks.single().invoke(null)
        assertEquals("load runs as soon as live allowlist update finishes", listOf("dashboard"), loads)

        // Failed live update still releases waiting loads and retries on the next call.
        val pushFail = sync.syncLive(file, "")
        assertNotNull(pushFail)
        assertEquals("", parseConfig(file)["dom.securecontext.allowlist"])
        sync.whenSettled { loads += "after-error" }
        assertEquals(1, loads.size)
        pushFail!!.invoke()
        callbacks.last().invoke(IllegalStateException("gecko busy"))
        assertEquals(listOf("dashboard", "after-error"), loads)

        val retry = sync.syncLive(file, "")
        assertNotNull("failed live update resets applied state so next call retries", retry)
        retry!!.invoke()
        callbacks.last().invoke(null)
        assertEquals(listOf("192.168.1.50", "", ""), pushed)
    }

    @Test fun aConfigThatCannotBeWrittenAtStartKeepsTheOldFileAndPushesTheAddressLive() {
        val pushed = mutableListOf<String>()
        val file = File(temp.root, BundledGeckoRuntime.CONFIG_FILE)
        GeckoRuntimePrefsSync { _, _ -> }.prepareForStart(file, "ha-one.local")
        // A directory where the replacement is written stands for a disk with no room.
        val blocked = File("${file.path}.tmp").apply { mkdir() }

        val sync = GeckoRuntimePrefsSync { allowlist, _ -> pushed += allowlist }
        sync.prepareForStart(file, "192.168.1.50")
        assertEquals("ha-one.local", parseConfig(file)["dom.securecontext.allowlist"])
        sync.syncLive(file, "192.168.1.50")!!.invoke()
        assertEquals(listOf("192.168.1.50"), pushed)

        blocked.delete()
        assertEquals("the address is live already", null, sync.syncLive(file, "192.168.1.50"))
        assertEquals("192.168.1.50", parseConfig(file)["dom.securecontext.allowlist"])
    }

    @Test fun warmYamlIoFailureStillPushesLiveAllowlistWithoutAbortingSurfaceCreation() {
        val pushed = mutableListOf<String>()
        val callbacks = mutableListOf<(Throwable?) -> Unit>()
        val sync = GeckoRuntimePrefsSync { allowlist, done ->
            pushed += allowlist
            callbacks += done
        }
        val writableFile = File(temp.root, "cold-${BundledGeckoRuntime.CONFIG_FILE}")
        sync.prepareForStart(writableFile, "ha-one.local")

        // A directory at the config file path forces IOException on readText/writeText.
        val unwritableDir = temp.newFolder("unwritable-gecko-config")

        // Unchanged address tolerates warm YAML I/O failure without throwing or pushing.
        assertEquals(null, sync.syncLive(unwritableDir, "ha-one.local"))
        assertEquals(emptyList<String>(), pushed)

        // Changed address tolerates warm YAML I/O failure and still pushes the live pref and settles loads.
        val push = sync.syncLive(unwritableDir, "192.168.1.99")
        assertNotNull("warm YAML I/O failure must still push live allowlist", push)
        val loads = mutableListOf<String>()
        sync.whenSettled { loads += "dashboard" }
        assertEquals(emptyList<String>(), loads)
        push!!.invoke()
        assertEquals(listOf("192.168.1.99"), pushed)
        callbacks.single().invoke(null)
        assertEquals(listOf("dashboard"), loads)
    }

    @Test fun geckoBeforeUnloadPromptAnswersLeaveWithoutDialog() {
        // Gecko caches the UI thread on first use. An earlier test without a main looper can
        // leave ThreadUtils permanently failed in this worker. Give the real delegate a fresh Gecko.
        val classpath = System.getProperty("java.class.path").split(File.pathSeparator)
            .map { File(it).toURI().toURL() }
        URLClassLoader(classpath.toTypedArray(), ClassLoader.getSystemClassLoader().parent).use { loader ->
            val check = loader.loadClass(BeforeUnloadCheck::class.java.name).getConstructor().newInstance()
            (check as Runnable).run()
        }
    }

    /** Parse [file] through GeckoView's own [DebugConfig.fromFile] in Android field-access mode. */
    private fun parseConfig(file: File): Map<String, Any?> {
        // SnakeYAML disables java.beans introspection when java.runtime.name starts with "Android Runtime"
        // so DebugConfig's protected `prefs` field binds exactly as it does on an Android panel.
        val previous = System.getProperty("java.runtime.name")
        System.setProperty("java.runtime.name", "Android Runtime")
        return try {
            requireNotNull(DebugConfig.fromFile(file).mergeIntoPrefs(emptyMap()))
        } finally {
            if (previous == null) System.clearProperty("java.runtime.name")
            else System.setProperty("java.runtime.name", previous)
        }
    }
}

internal class BeforeUnloadCheck : Runnable {
    override fun run() {
        Looper.beginMainLooperTest()
        try {
            val surface = DashboardRendererRig.allocate(GeckoDashboardSurface::class.java)
            var dialogCalls = 0
            val events = Proxy.newProxyInstance(
                DashboardSurfaceEvents::class.java.classLoader,
                arrayOf(DashboardSurfaceEvents::class.java),
            ) { _, method, _ ->
                if (method.name == "alert" || method.name == "confirm") dialogCalls++
                null
            } as DashboardSurfaceEvents
            GeckoDashboardSurface::class.java.getDeclaredField("events").apply { isAccessible = true }.set(surface, events)

            val delegate = GeckoDashboardSurface::class.java.getDeclaredMethod("prompts")
                .apply { isAccessible = true }
                .invoke(surface) as GeckoSession.PromptDelegate

            val prompt = GeckoSession.PromptDelegate.BeforeUnloadPrompt::class.java
                .declaredConstructors.single().apply { isAccessible = true }
                .newInstance("beforeunload-1", null) as GeckoSession.PromptDelegate.BeforeUnloadPrompt
            val session = DashboardRendererRig.allocate(GeckoSession::class.java)

            val result = delegate.onBeforeUnloadPrompt(session, prompt)

            assertNotNull("onBeforeUnloadPrompt must return a GeckoResult", result)
            assertNotNull("result must carry a completed PromptResponse", result!!.poll(0))
            assertTrue("prompt must be completed", prompt.isComplete)
            val base = GeckoSession.PromptDelegate.BasePrompt::class.java
            val confirmed = base.getDeclaredField("mIsConfirmed").apply { isAccessible = true }.getBoolean(prompt)
            val bundle = base.getDeclaredField("mResult").apply { isAccessible = true }.get(prompt) as GeckoBundle
            assertTrue("prompt must be confirmed, not dismissed", confirmed)
            assertEquals("must answer leave (allow=true)", java.lang.Boolean.TRUE, bundle.getBooleanObject("allow"))
            assertEquals("must not trigger alert/confirm UI dialog", 0, dialogCalls)
        } finally {
            Looper.endMainLooperTest()
        }
    }
}
