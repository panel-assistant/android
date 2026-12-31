package io.panelassistant.android.http

import android.os.Build
import io.panelassistant.android.platform.PublicVendorMetadata
import io.panelassistant.android.util.WebViewLaunchOptions
import io.panelassistant.android.util.WebViewUpdate
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.Route
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.BasicFileAttributes

internal fun PublicVendorMetadata.filterWebViewObservation(observation: JSONObject) {
    if (!observation.isNull("profile_id")) {
        observation.put("profile_id", vendorText(observation.getString("profile_id")) ?: "?")
    }
    for (key in listOf("provider", "process_provider")) {
        val provider = observation.optJSONObject(key) ?: continue
        val version = provider.opt("version_name") as? String ?: continue
        provider.put("version_name", vendorText(version) ?: JSONObject.NULL)
    }
    observation.optJSONObject("ownership")?.let { ownership ->
        for (nested in listOf("original_baseline", "system_fallback", "prepared", "committed")) {
            val section = ownership.optJSONObject(nested) ?: continue
            val version = section.opt("version_name") as? String
            if (version != null) section.put("version_name", vendorText(version) ?: JSONObject.NULL)
            val installer = section.opt("installer_package") as? String
            if (installer != null) section.put("installer_package", vendorText(installer) ?: JSONObject.NULL)
        }
    }
}

/** Owner-started provider operation; the native session calls the same owner with its own admission, and only it may offer Home Assistant's copy of the pin (`args.blob`). */
internal fun Route.webViewRoutes(
    owner: WebViewUpdate,
    publicMetadata: () -> PublicVendorMetadata = { PublicVendorMetadata.from(null, emptyList()) },
) = ops {
    fun publicBody(observation: JSONObject): String {
        publicMetadata().filterWebViewObservation(observation)
        return observation.toString()
    }

    get("/webview", name = "webview.observe") {
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        call.respondText(withContext(Dispatchers.IO) {
            publicBody(owner.observe().put("command_line", webViewCommandLine()))
        }, ContentType.Application.Json)
    }
    post("/webview", name = "webview.install") {
        val parameters = receiveBoundedConfigParameters(call, 1024L) ?: return@post
        val (status, body) = withContext(Dispatchers.IO) {
            val answer = owner.install(parameters["request_id"], parameters["artifact_sha256"], admit = call.origin.admitsExecution)
            HttpStatusCode.fromValue(answer.status) to publicBody(answer.body)
        }
        call.respondText(body, ContentType.Application.Json, status)
    }
    post("/webview/ownership-ack", name = "webview.ownership_ack") {
        val parameters = receiveBoundedConfigParameters(call, 512L) ?: return@post
        val revision = parameters["revision"]?.toIntOrNull()
        val (status, body) = withContext(Dispatchers.IO) {
            val answer = owner.acknowledgeMirror(revision, parameters["panel_id"])
            HttpStatusCode.fromValue(answer.status) to publicBody(answer.body)
        }
        call.respondText(body, ContentType.Application.Json, status)
    }
}

// Chromium checks Build.TYPE and reads this file once at WebView startup. This snapshot
// cannot tell whether an already running provider consumed any particular switches.
internal fun webViewCommandLine(
    buildType: String? = Build.TYPE,
    path: Path = Paths.get("/data/local/tmp/webview-command-line"),
    launchOptionsState: String = WebViewLaunchOptions.currentState.wire,
): JSONObject {
    val debugBuild = buildType == "userdebug" || buildType == "eng"
    val status = JSONObject()
        .put("debug_build", debugBuild)
        .put("launch_options_state", launchOptionsState)
    fun report(exists: Boolean?, active: Boolean?) = status
        .put("exists", exists ?: JSONObject.NULL)
        .put("active_on_startup", if (debugBuild) active ?: JSONObject.NULL else false)
    return try {
        val file = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        report(true, when {
            file.isSymbolicLink -> null
            else -> file.isRegularFile && file.size() > 0 && Files.isReadable(path)
        })
    } catch (_: NoSuchFileException) {
        report(false, false)
    } catch (_: IOException) {
        report(null, null)
    } catch (_: SecurityException) {
        report(null, null)
    }
}
