package io.panelassistant.android.gecko

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.panelassistant.android.Config
import io.panelassistant.android.DashboardActivity
import io.panelassistant.android.haEffectiveUrl
import io.panelassistant.android.haUrl
import org.json.JSONObject
import org.mozilla.geckoview.GeckoPreferenceController
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import java.io.File
import java.io.IOException
import java.net.IDN
import java.net.URI
import java.util.Locale

/**
 * The single GeckoView runtime of the bundled-renderer build. GeckoView allows one runtime per process,
 * so every Gecko surface (dashboard, sign-in) shares this instance.
 */
internal object BundledGeckoRuntime {
    private const val TAG = DashboardActivity.TAG
    internal const val CONFIG_FILE = "geckoview-config.yaml"
    internal const val SECURE_CONTEXT_ALLOWLIST_PREF = "dom.securecontext.allowlist"

    @Volatile private var runtime: GeckoRuntime? = null
    @Volatile private var debugging = false
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val prefsSync = GeckoRuntimePrefsSync(::applyLiveAllowlist)

    /** GeckoView's DevTools socket, on the same terms as the system WebView's. */
    fun setDebugging(enabled: Boolean) {
        debugging = enabled
        runtime?.settings?.remoteDebuggingEnabled = enabled
    }

    /** Plain-HTTP Home Assistant host(s) for Gecko's `dom.securecontext.allowlist` (hosts only, comma-separated). */
    internal fun secureContextAllowlist(config: Config): String =
        secureContextAllowlist(listOf(config.haEffectiveUrl, config.haUrl))

    internal fun secureContextAllowlist(urls: Collection<String>): String =
        urls.mapNotNull(::plainHttpHost).distinct().joinToString(",")

    /**
     * Preferences a touchless wall panel needs: camera and intercom streams start, with sound, without a
     * tap; a Home Assistant reached over plain HTTP on the owner's network is a full secure context
     * (microphone, crypto.subtle, clipboard, service workers); leave-page dialogs never trap navigation;
     * and a dashboard can reach camera relays on the owner's network from whichever route it was opened
     * on, as a system WebView dashboard can. Read from a path the app sets, which GeckoView honours in
     * any build.
     *
     * The connection limit is in seconds (GeckoView's own is 90). When a connection opens slowly, GeckoView
     * starts a second one; whichever is left unfinished is handed to the next WebSocket, which then waits
     * for that limit. Home Assistant's page gives up on its WebSocket after 10 seconds and does not try
     * again. The second connection can itself need over 5 seconds, so the limit is not shorter.
     */
    internal fun configYaml(secureContextAllowlist: String): String =
        """prefs:
  dom.securecontext.allowlist: ${JSONObject.quote(secureContextAllowlist)}
  dom.disable_beforeunload: true
  media.autoplay.default: 0
  media.autoplay.blocking_policy: 0
  media.autoplay.block-webaudio: false
  media.devices.insecure.enabled: true
  media.getusermedia.insecure.enabled: true
  network.lna.blocking: false
  network.http.connection-timeout: 8
"""

    fun get(context: Context): GeckoRuntime {
        val appContext = context.applicationContext
        val allowlist = secureContextAllowlist(Config(appContext))
        val configFile = File(appContext.filesDir, CONFIG_FILE)
        var pendingLive: (() -> Unit)? = null
        val instance = synchronized(this) {
            val existing = runtime
            if (existing != null) {
                pendingLive = prefsSync.syncLive(configFile, allowlist)
                existing
            } else {
                prefsSync.prepareForStart(configFile, allowlist)
                try {
                    GeckoUdpReceiveBuffers.start()
                    GeckoRuntime.create(
                        appContext,
                        GeckoRuntimeSettings.Builder().configFilePath(configFile.absolutePath)
                            .remoteDebuggingEnabled(debugging).build(),
                    ).also {
                        runtime = it
                        pendingLive = prefsSync.syncLive(configFile, allowlist)
                    }
                } catch (error: Throwable) {
                    prefsSync.startFailed()
                    throw error
                }
            }
        }
        pendingLive?.invoke()
        return instance
    }

    /** Run [action] once any in-flight live allowlist update has settled (inline when idle). */
    fun whenAllowlistApplied(action: () -> Unit) = prefsSync.whenSettled(action)

    private fun applyLiveAllowlist(allowlist: String, done: (Throwable?) -> Unit) {
        val push = {
            GeckoPreferenceController.setGeckoPref(
                SECURE_CONTEXT_ALLOWLIST_PREF,
                allowlist,
                GeckoPreferenceController.PREF_BRANCH_DEFAULT,
            ).accept(
                { done(null) },
                { error ->
                    Log.w(TAG, "GeckoView $SECURE_CONTEXT_ALLOWLIST_PREF not updated", error)
                    done(error)
                },
            )
            Unit
        }
        if (Looper.myLooper() == Looper.getMainLooper()) push() else main.post(push)
    }

    private fun plainHttpHost(raw: String): String? {
        val uri = runCatching { URI(raw.trim()) }.getOrNull() ?: return null
        if (!uri.scheme.equals("http", ignoreCase = true)) return null
        val bare = uri.host?.trim()?.removePrefix("[")?.removeSuffix("]") ?: return null
        if (bare.isEmpty()) return null
        val ascii = runCatching { IDN.toASCII(bare) }.getOrDefault(bare).lowercase(Locale.ROOT)
        if (ascii.any { it.isWhitespace() || it == ',' || it == '"' || it == '\\' || it.code < 0x20 }) return null
        return ascii
    }
}

/**
 * Keeps `geckoview-config.yaml` and the running runtime's `dom.securecontext.allowlist` in sync with
 * the configured Home Assistant address. Rewrites the file only when its bytes differ, pushes a live
 * default-branch pref update when the address changes after startup, and holds loads until that update
 * settles (still proceeding on failure so a pref error never hangs the dashboard).
 */
internal class GeckoRuntimePrefsSync(
    private val applyLive: (allowlist: String, done: (Throwable?) -> Unit) -> Unit,
) {
    private var appliedAllowlist: String? = null
    private var pendingSeq = 0L
    private var applying = false
    private val waiters = mutableListOf<() -> Unit>()

    /** A file that cannot be written (a full disk) must not keep the dashboard from starting: [syncLive] then pushes the
     * allowlist. Without an earlier file the other prefs keep GeckoView's defaults until the next start. */
    fun prepareForStart(configFile: File, allowlist: String) {
        val written = writeIfChanged(configFile, BundledGeckoRuntime.configYaml(allowlist))
        synchronized(this) {
            appliedAllowlist = allowlist.takeIf { written }
        }
    }

    fun startFailed() {
        synchronized(this) {
            appliedAllowlist = null
        }
    }

    /**
     * Rewrite [configFile] when needed and return a runnable that pushes the live pref when [allowlist]
     * differs from what is currently applied (invoked outside the runtime lock).
     */
    fun syncLive(configFile: File, allowlist: String): (() -> Unit)? {
        writeIfChanged(configFile, BundledGeckoRuntime.configYaml(allowlist))
        val seq = synchronized(this) {
            if (allowlist == appliedAllowlist) return null
            appliedAllowlist = allowlist
            applying = true
            ++pendingSeq
        }
        return {
            applyLive(allowlist) { error ->
                val ready = synchronized(this) {
                    if (error != null && appliedAllowlist == allowlist) appliedAllowlist = null
                    if (seq != pendingSeq) return@synchronized emptyList<() -> Unit>()
                    applying = false
                    waiters.toList().also { waiters.clear() }
                }
                ready.forEach { it() }
            }
        }
    }

    fun whenSettled(action: () -> Unit) {
        val runNow = synchronized(this) {
            if (applying) {
                waiters += action
                false
            } else {
                true
            }
        }
        if (runNow) action()
    }

    /** False when the file could not be written, for example on a full disk. The file it had is then still whole. */
    private fun writeIfChanged(configFile: File, yaml: String): Boolean = try {
        if (!configFile.exists() || configFile.readText() != yaml) {
            val next = File("${configFile.path}.tmp")
            next.writeText(yaml)
            if (!next.renameTo(configFile)) throw IOException("could not replace ${configFile.name}")
        }
        true
    } catch (error: IOException) {
        Log.w(DashboardActivity.TAG, "GeckoView ${BundledGeckoRuntime.CONFIG_FILE} not rewritten", error)
        false
    }
}
