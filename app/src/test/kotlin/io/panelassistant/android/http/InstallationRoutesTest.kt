package io.panelassistant.android.http

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InstallationRoutesTest {
    @Test fun retiredPanelVersionPickerNeverReadsTheCatalogue() {
        PaneldServerHttpFixture().use { fixture ->
            testApplication {
                application { routing {
                    installationRoutes(fixture.context, fixture.config,
                        io.panelassistant.android.control.fakeProfile(), fixture.pending,
                        versionCatalogue = { _, _ -> error("Retired picker must not read releases") })
                } }
                val response = client.get("/install/versions?name=paneld")
                assertEquals(HttpStatusCode.BadRequest, response.status)
                assertEquals("bad-component", JSONObject(response.bodyAsText()).getString("status"))
            }
        }
    }

    @Test fun versionEndpointExplainsEveryUnavailableChoiceAndPreservesAllowedDownload() {
        PaneldServerHttpFixture().use { fixture ->
            testApplication {
                application {
                    routing {
                        installationRoutes(fixture.context, fixture.config,
                            io.panelassistant.android.control.fakeProfile(), fixture.pending,
                            versionCatalogue = { _, _ -> listOf(
                                io.panelassistant.android.util.ReleaseCatalog.Version("1", "v1", "notes1", false),
                                io.panelassistant.android.util.ReleaseCatalog.Version("3", "v3", "notes3", false,
                                    unavailableReason = "above_panel_limit", maxVersion = "2026.5.4"),
                                io.panelassistant.android.util.ReleaseCatalog.Version("4", "v4", "notes4", true, "download4"),
                            ) })
                    }
                }
                val response = client.get("/install/versions?name=companion&channel=prerelease")
                assertEquals(HttpStatusCode.OK, response.status)
                val versions = JSONObject(response.bodyAsText()).getJSONArray("versions")
                assertEquals(listOf("no_matching_asset", "above_panel_limit"),
                    (0..1).map { versions.getJSONObject(it).optString("unavailableReason") })
                assertEquals("2026.5.4", versions.getJSONObject(1).optString("maxVersion"))
                assertTrue(versions.getJSONObject(2).getBoolean("installable"))
                assertEquals("download4", versions.getJSONObject(2).optString("apk"))
                assertTrue(versions.getJSONObject(2).isNull("unavailableReason"))
            }
        }
    }

    @Test fun `full mount preserves install choices admission toggles and callback ownership`() {
        val requests = mutableListOf<Triple<String, String, String>>()
        PaneldServerHttpFixture(installComponent = { name, action, version ->
            requests += Triple(name, action, version)
            true
        }).use { fixture ->
            val staged = File.createTempFile("http-install-test", ".apk")
            val lease = (fixture.pending.begin() as PendingUploadStore.BeginResult.Granted).lease
            fixture.pending.stage(lease, staged, UploadedApkIdentity("com.example.app", "1", null))
            testApplication {
                application { fixture.mount(this) }
                val versions = client.get("/api/v1/install/versions?name=unknown&channel=")
                assertEquals(HttpStatusCode.BadRequest, versions.status)
                assertEquals("""{"status":"bad-component"}""", versions.bodyAsText())
                val invalidIgnore = client.post("/api/v1/updates/ignore") {
                    header(HttpHeaders.ContentType, "application/x-www-form-urlencoded")
                    setBody("label=app")
                }
                assertEquals(HttpStatusCode.BadRequest, invalidIgnore.status)
                assertEquals("""{"ok":false}""", invalidIgnore.bodyAsText())
                val ignored = client.post("/api/v1/updates/ignore") {
                    header(HttpHeaders.ContentType, "application/x-www-form-urlencoded")
                    setBody("label=app&version=1.2")
                }
                assertEquals(HttpStatusCode.OK, ignored.status)
                assertEquals(mapOf("app" to "1.2"), fixture.config.ignoredUpdates)
                val disabled = client.post("/api/v1/install/apk/allow") {
                    header(HttpHeaders.ContentType, "application/x-www-form-urlencoded")
                    setBody("on=false")
                }
                assertEquals(HttpStatusCode.OK, disabled.status)
                assertEquals("""{"ok":true,"allowed":false}""", disabled.bodyAsText())
                assertFalse(fixture.config.apkUploadAllowed)
                assertNull(fixture.pending.pendingSummary())
                assertFalse(staged.exists())
                val heal = client.post("/api/v1/webview/heal")
                assertEquals(HttpStatusCode.NotFound, heal.status)
                val webview = client.post("/api/v1/install/component") {
                    header(HttpHeaders.ContentType, "application/x-www-form-urlencoded")
                    setBody("name=webview&action=reinstall")
                }
                assertEquals(HttpStatusCode.BadRequest, webview.status)
                assertTrue(requests.isEmpty())
                val forbidden = client.post("/api/v1/uninstall") { header(HttpHeaders.Origin, "http://elsewhere.example") }
                assertEquals(HttpStatusCode.Forbidden, forbidden.status)
                assertTrue(requests.isEmpty())
                val status = client.get("/api/v1/install/status")
                assertEquals(HttpStatusCode.OK, status.status)
                assertTrue(JSONObject(status.bodyAsText()).has("running"))
                val disabledUpload = client.post("/api/v1/install/apk") { setBody("unused") }
                assertEquals(HttpStatusCode.Forbidden, disabledUpload.status)
                val guard = client.post("/api/v1/guard-db/stage")
                assertEquals(HttpStatusCode.Forbidden, guard.status)
                assertEquals("direct-lan-required", JSONObject(guard.bodyAsText()).getString("error"))
            }
        }
    }

    private fun packages(home: String?, apps: List<InstalledApp>, root: Boolean = true, previousHome: String? = "l.l/.Launcher", activeProbes: IntArray = IntArray(1)): JSONObject =
        PaneldServerHttpFixture().use { fixture ->
            previousHome?.let { fixture.values["device_local_previous_home_component"] = it }
            var body = ""
            testApplication {
                application { routing {
                    installationRoutes(fixture.context, fixture.config,
                        io.panelassistant.android.control.fakeProfile(), fixture.pending,
                        packageInventory = { PackageInventory(home, apps) },
                        rootAvailable = { activeProbes[0]++; true },
                        rootObserved = { root })
                } }
                val response = client.get("/packages")
                assertEquals(HttpStatusCode.OK, response.status)
                body = response.bodyAsText()
            }
            JSONObject(body)
        }

    private fun flags(json: JSONObject): Map<String, Boolean> {
        val arr = json.getJSONArray("packages")
        return (0 until arr.length()).associate { arr.getJSONObject(it).getString("pkg") to arr.getJSONObject(it).getBoolean("previous_setup") }
    }

    private val user = 0
    private val system = android.content.pm.ApplicationInfo.FLAG_SYSTEM

    @Test fun `packages flag previous HOME and Companion leftovers but not unrelated apps`() {
        val json = packages("io.github.maxlyth.hapaneld", listOf(
            InstalledApp("l.l", "Old launcher", user),
            InstalledApp("io.homeassistant.companion.android.minimal", "Home Assistant", user),
            InstalledApp("com.example.notes", "Notes", user),
        ))
        assertEquals(mapOf("l.l" to true, "io.homeassistant.companion.android.minimal" to true, "com.example.notes" to false), flags(json))
        assertTrue(json.getBoolean("uninstall_available"))
    }

    @Test fun `a leftover still holding HOME and a stock system Companion are not offered`() {
        val json = packages("l.l", listOf(
            InstalledApp("l.l", "Old launcher", user),
            InstalledApp("io.homeassistant.companion.android", "Home Assistant", system),
            InstalledApp("com.seaky.nspanelpro.tools", "NSPanel Pro Tools", user),
        ))
        assertEquals(mapOf("com.seaky.nspanelpro.tools" to true), flags(json))
    }

    @Test fun `an updated system Companion stays in the picker but is never offered as a leftover`() {
        val json = packages(null, listOf(
            InstalledApp("io.homeassistant.companion.android", "Home Assistant",
                system or android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP),
        ))
        assertEquals(mapOf("io.homeassistant.companion.android" to false), flags(json))
    }

    @Test fun `a cold package list starts no su probe and reports uninstall unavailable`() {
        val probes = IntArray(1)
        val json = packages(null, emptyList(), root = false, activeProbes = probes)
        assertEquals(0, probes[0])
        assertFalse(json.getBoolean("uninstall_available"))
    }

    @Test fun `a package list after root was observed starts no su probe and reports uninstall available`() {
        val probes = IntArray(1)
        assertTrue(packages(null, emptyList(), root = true, activeProbes = probes).getBoolean("uninstall_available"))
        assertEquals(0, probes[0])
    }

    /** The route's own commands in a real shell, against a package manager that answers as Android's does. */
    @Test fun `an app that is gone is reported removed when the uninstall's own answer was lost`() {
        val offered = "com.example.notes"
        val directory = java.nio.file.Files.createTempDirectory("uninstall-shell").toFile()
        try {
            fun packageManager(uninstall: String, path: String) = File(directory, "pm").run {
                writeText("#!/bin/sh\ncase \"$1\" in uninstall) $uninstall;; path) $path;; esac\n")
                setExecutable(true)
            }
            PaneldServerHttpFixture().use { fixture ->
                testApplication {
                    application { routing {
                        installationRoutes(fixture.context, fixture.config,
                            io.panelassistant.android.control.fakeProfile(), fixture.pending,
                            packageInventory = { PackageInventory(null, listOf(InstalledApp(offered, offered, user))) },
                            rootAvailable = { true },
                            // As the root shell answers: standard output, or null after any non-zero exit.
                            runRoot = { command ->
                                val process = ProcessBuilder("sh", "-c", command)
                                    .apply { environment()["PATH"] = "${directory.path}:${System.getenv("PATH")}" }
                                    .redirectError(ProcessBuilder.Redirect.to(File("/dev/null"))).start()
                                val output = process.inputStream.bufferedReader().readText()
                                output.takeIf { process.waitFor() == 0 }
                            })
                    } }
                    suspend fun outcome(uninstall: String, path: String): Pair<Boolean, String> {
                        packageManager(uninstall, path)
                        val response = client.post("/uninstall") {
                            header(HttpHeaders.ContentType, "application/x-www-form-urlencoded")
                            setBody("pkg=$offered")
                        }
                        return JSONObject(response.bodyAsText()).let { it.getBoolean("ok") to it.getString("result") }
                    }
                    val alreadyGone = "echo 'Failure [not installed for 0]'; exit 1"
                    val removed = true to "removed"
                    val failed = false to "uninstall failed"
                    assertEquals("asked twice, gone", removed, outcome(alreadyGone, "exit 1"))
                    assertEquals("no words, gone", removed, outcome("exit 0", "exit 1"))
                    assertEquals("still installed", failed, outcome(alreadyGone, "echo package:/data/app/base.apk"))
                    assertEquals("the check itself failed", failed, outcome(alreadyGone, "echo 'Error: service' >&2; exit 1"))
                    assertEquals("the check was killed", failed, outcome(alreadyGone, "exit 137"))
                }
            }
        } finally { directory.deleteRecursively() }
    }

    @Test fun uninstallChecksCurrentOfferAndUsesThePackageManagerResult() {
        val offered = "com.example.notes"
        val commands = mutableListOf<String>()
        var uninstallOutput: String? = null
        var pathOutput: String? = null
        PaneldServerHttpFixture().use { fixture ->
            val self = fixture.context.packageName
            val webView = io.panelassistant.android.util.AppInstaller.WEBVIEW_PKG
            testApplication {
                application { routing {
                    installationRoutes(fixture.context, fixture.config,
                        io.panelassistant.android.control.fakeProfile(), fixture.pending,
                        // Every protected app is installed as an ordinary app, so only its protection can refuse it.
                        packageInventory = { PackageInventory("l.l", listOf("l.l", self, webView, offered).map { InstalledApp(it, it, user) }) },
                        rootAvailable = { true },
                        runRoot = { command ->
                            commands += command
                            if (command.startsWith("pm uninstall ")) uninstallOutput else pathOutput
                        })
                } }
                suspend fun uninstall(pkg: String) = client.post("/uninstall") {
                    header(HttpHeaders.ContentType, "application/x-www-form-urlencoded")
                    setBody("pkg=$pkg")
                }
                for ((reason, pkg) in listOf(
                    "the current HOME app" to "l.l",
                    "this app itself" to self,
                    "the WebView" to webView,
                    "an app the panel does not list" to "com.example.absent",
                )) {
                    val refused = uninstall(pkg)
                    assertEquals(reason, HttpStatusCode.BadRequest, refused.status)
                    assertEquals(reason, """{"ok":false,"error":"bad-package"}""", refused.bodyAsText())
                    assertEquals(reason, emptyList<String>(), commands)
                }

                suspend fun outcome(output: String?, path: String?): JSONObject {
                    uninstallOutput = output
                    pathOutput = path
                    val response = uninstall(offered)
                    assertEquals(HttpStatusCode.OK, response.status)
                    return JSONObject(response.bodyAsText())
                }
                val installed = "package:/data/app/$offered/base.apk\n"
                val success = outcome("Success\n", installed)
                assertTrue("explicit success", success.getBoolean("ok"))
                assertEquals("Success", success.getString("result"))
                assertFalse("no answer, app still installed", outcome(null, installed).getBoolean("ok"))
                assertFalse("no answer to either question", outcome(null, null).getBoolean("ok"))
                assertTrue("$commands", commands.contains("pm uninstall $offered"))
                assertTrue("$commands", commands.all { offered in it })
            }
        }
    }
}
