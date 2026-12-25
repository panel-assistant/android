package io.panelassistant.android.util

import io.panelassistant.android.device.profile.BundledProfileFixtures
import io.panelassistant.android.device.profile.DeviceFacts
import io.panelassistant.android.device.profile.ProfileDocument
import io.panelassistant.android.device.profile.ProfileEffectiveConfiguration
import io.panelassistant.android.device.profile.ProfileIssueSeverity
import io.panelassistant.android.device.profile.ProfileOrigin
import io.panelassistant.android.device.profile.ProfileRef
import io.panelassistant.android.device.profile.ProfileSelection
import io.panelassistant.android.device.profile.ProfileValidator
import io.panelassistant.android.device.profile.ProfileWebViewLaunchOptions
import io.panelassistant.android.device.profile.ProfileYaml
import io.panelassistant.android.device.profile.RuntimeProfileRegistry
import io.panelassistant.android.device.profile.TransientProfilePreferences
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

class WebViewLaunchOptionsTest {
    @get:Rule val temporary = TemporaryFolder()

    @After
    fun resetGlobalState() {
        WebViewLaunchOptions.currentState = WebViewLaunchOptionsState.NONE
    }

    @Test
    fun `tpa10 sets the measured defaults and all other bundled profiles omit launch_options`() {
        val tpa10 = BundledProfileFixtures.profile("tpa10")
        assertEquals(
            ProfileWebViewLaunchOptions(gpuMemoryMb = 128, gpuProgramCacheKb = 16384),
            tpa10.webViewPolicy.launchOptions,
        )
        val othersWithOptions = BundledProfileFixtures.bundled
            .filter { it.document.id != "tpa10" && it.document.provisioning.software.webView?.launchOptions != null }
            .map { it.document.id }
        assertEquals(emptyList<String>(), othersWithOptions)
    }

    @Test
    fun `profile parser and validator enforce strict typed allowlist and reject raw flags or empty blocks`() {
        val base = BundledProfileFixtures.bundledById.getValue("tpa10").document
        fun parseAndValidate(yaml: String) = ProfileYaml.parse(yaml).let { parsed ->
            val validation = parsed.document?.let { ProfileValidator.validate(it, "1.1.0-rc2", bundled = false) }.orEmpty()
            parsed.issues + validation
        }

        // Valid combination with all four typed fields round-trips cleanly and changes effective config.
        val allFour = base.copy(
            provisioning = base.provisioning.copy(
                software = base.provisioning.software.copy(
                    webView = base.provisioning.software.webView!!.copy(
                        launchOptions = ProfileWebViewLaunchOptions(
                            gpuMemoryMb = 128,
                            gpuProgramCacheKb = 16384,
                            rasterMode = "cpu",
                            rasterThreads = 2,
                        ),
                    ),
                ),
            ),
        )
        assertEquals(emptyList<Any>(), parseAndValidate(ProfileYaml.serialize(allFour)))
        assertNotEquals(
            ProfileEffectiveConfiguration.of(base, ProfileOrigin.BUNDLED).sha256,
            ProfileEffectiveConfiguration.of(allFour, ProfileOrigin.BUNDLED).sha256,
        )

        // Empty launch_options: {} is rejected.
        val emptyDoc = base.copy(
            provisioning = base.provisioning.copy(
                software = base.provisioning.software.copy(
                    webView = base.provisioning.software.webView.copy(
                        launchOptions = ProfileWebViewLaunchOptions(),
                    ),
                ),
            ),
        )
        val emptyYaml = ProfileYaml.serialize(emptyDoc)
        assertTrue("expected empty launch_options in serialized YAML:\n$emptyYaml", emptyYaml.contains("launch_options: {}"))
        val emptyIssues = parseAndValidate(emptyYaml)
        assertTrue(
            "expected empty launch_options error, got: $emptyIssues",
            emptyIssues.any {
                it.severity == ProfileIssueSeverity.ERROR && it.path == "provisioning.software.webview.launch_options"
            },
        )

        // Out-of-range integer and unknown enum rejected.
        val outOfRangeYaml = ProfileYaml.serialize(base).replace("gpu_memory_mb: 128", "gpu_memory_mb: 512")
        assertTrue(
            parseAndValidate(outOfRangeYaml).any {
                it.severity == ProfileIssueSeverity.ERROR && it.path == "provisioning.software.webview.launch_options.gpu_memory_mb"
            },
        )

        val badCacheYaml = ProfileYaml.serialize(base).replace("gpu_program_cache_kb: 16384", "gpu_program_cache_kb: 1024")
        assertTrue(
            parseAndValidate(badCacheYaml).any {
                it.severity == ProfileIssueSeverity.ERROR && it.path == "provisioning.software.webview.launch_options.gpu_program_cache_kb"
            },
        )

        val badModeYaml = ProfileYaml.serialize(base).replace(
            "gpu_memory_mb: 128",
            "gpu_memory_mb: 128\n        raster_mode: vulkan",
        )
        assertTrue(
            parseAndValidate(badModeYaml).any {
                it.severity == ProfileIssueSeverity.ERROR && it.path == "provisioning.software.webview.launch_options.raster_mode"
            },
        )

        val badThreadsYaml = ProfileYaml.serialize(base).replace(
            "gpu_memory_mb: 128",
            "gpu_memory_mb: 128\n        raster_threads: 4",
        )
        assertTrue(
            parseAndValidate(badThreadsYaml).any {
                it.severity == ProfileIssueSeverity.ERROR && it.path == "provisioning.software.webview.launch_options.raster_threads"
            },
        )

        // Unknown free-text flags field is rejected by strict schema decoding.
        val rawFlagsYaml = ProfileYaml.serialize(base).replace(
            "gpu_memory_mb: 128",
            "flags: \"--disable-web-security\"",
        )
        assertTrue(
            parseAndValidate(rawFlagsYaml).any {
                it.severity == ProfileIssueSeverity.ERROR && it.path == "provisioning.software.webview.launch_options.flags"
            },
        )
    }

    @Test
    fun `reconcile applies through helper 1_25, skips rewrite when unchanged, and clears when omitted`() {
        val marker = File(temporary.root, "webview-launch-options-managed")
        val cmdFile = File(temporary.root, "webview-command-line")
        val sent = mutableListOf<String>()
        val suCalls = mutableListOf<String>()
        val options = ProfileWebViewLaunchOptions(gpuMemoryMb = 128, gpuProgramCacheKb = 16384)

        val first = WebViewLaunchOptions.reconcile(
            options = options,
            bundledEnginePresent = false,
            buildType = "userdebug",
            markerFile = marker,
            commandLinePath = cmdFile.toPath(),
            helperMinor = { 25 },
            sendHelper = { command ->
                sent += command
                cmdFile.writeText(WebViewLaunchOptions.toCommandLineContent(options)!!)
                WebViewFlagsReply.OK
            },
            suUsable = { true },
            runSu = { suCalls += it; true },
        )
        assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.APPLIED, changed = true), first)
        assertEquals(WebViewLaunchOptionsState.APPLIED, WebViewLaunchOptions.currentState)
        assertEquals(listOf("WEBVIEWFLAGS gpu_memory_mb=128 gpu_program_cache_kb=16384"), sent)
        assertTrue(suCalls.isEmpty())
        assertTrue(WebViewLaunchOptions.isManagedMarker(marker))

        // Second reconcile with matching regular file and marker is an idempotent no-op.
        val second = WebViewLaunchOptions.reconcile(
            options = options,
            bundledEnginePresent = false,
            buildType = "userdebug",
            markerFile = marker,
            commandLinePath = cmdFile.toPath(),
            helperMinor = { 25 },
            sendHelper = { sent += it; WebViewFlagsReply.OK },
            suUsable = { true },
            runSu = { suCalls += it; true },
        )
        assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.APPLIED, changed = false), second)
        assertEquals(1, sent.size)

        // Switching to a profile without launch_options clears the PA-managed file.
        val cleared = WebViewLaunchOptions.reconcile(
            options = null,
            bundledEnginePresent = false,
            buildType = "userdebug",
            markerFile = marker,
            commandLinePath = cmdFile.toPath(),
            helperMinor = { 25 },
            sendHelper = { command ->
                sent += command
                cmdFile.delete()
                WebViewFlagsReply.OK
            },
            suUsable = { true },
            runSu = { suCalls += it; true },
        )
        assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.NONE, changed = true), cleared)
        assertEquals(WebViewLaunchOptionsState.NONE, WebViewLaunchOptions.currentState)
        assertEquals("WEBVIEWFLAGS CLEAR", sent.last())
        assertFalse(marker.exists())
        assertFalse(cmdFile.exists())
    }

    @Test
    fun `reconcile excludes GeckoView, user builds, and rootless panels cleanly`() {
        val marker = File(temporary.root, "managed")
        val cmdFile = File(temporary.root, "webview-command-line")
        val options = ProfileWebViewLaunchOptions(gpuMemoryMb = 128)
        val sent = mutableListOf<String>()

        // Pre-seed PA ownership as if transitioning from WebView to GeckoView.
        assertTrue(WebViewLaunchOptions.writeMarker(marker))
        cmdFile.writeText("_ --force-gpu-mem-available-mb=128\n")
        val gecko = WebViewLaunchOptions.reconcile(
            options = options,
            bundledEnginePresent = true,
            buildType = "userdebug",
            markerFile = marker,
            commandLinePath = cmdFile.toPath(),
            helperMinor = { 25 },
            sendHelper = { sent += it; cmdFile.delete(); WebViewFlagsReply.OK },
            suUsable = { false },
            runSu = { false },
        )
        assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.IGNORED_GECKO, changed = true), gecko)
        assertEquals(listOf("WEBVIEWFLAGS CLEAR"), sent)
        assertFalse(marker.exists())

        // User build never writes.
        val userBuild = WebViewLaunchOptions.reconcile(
            options = options,
            bundledEnginePresent = false,
            buildType = "user",
            markerFile = marker,
            commandLinePath = cmdFile.toPath(),
            helperMinor = { 25 },
            sendHelper = { sent += it; WebViewFlagsReply.OK },
            suUsable = { true },
            runSu = { true },
        )
        assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.UNSUPPORTED_USER_BUILD, changed = false), userBuild)
        assertEquals(1, sent.size)

        // Rootless or pre-1.25 helper without su reports unsupported_no_root.
        val noRoot = WebViewLaunchOptions.reconcile(
            options = options,
            bundledEnginePresent = false,
            buildType = "userdebug",
            markerFile = marker,
            commandLinePath = cmdFile.toPath(),
            helperMinor = { 24 },
            sendHelper = { sent += it; WebViewFlagsReply.OK },
            suUsable = { false },
            runSu = { false },
        )
        assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.UNSUPPORTED_NO_ROOT, changed = false), noRoot)
        assertEquals(1, sent.size)
    }

    @Test
    fun `app-su fallback writes atomic symlink-safe shell command and clearIfManaged respects unmanaged files`() {
        val marker = File(temporary.root, "managed")
        val cmdFile = File(temporary.root, "webview-command-line")
        val suCalls = mutableListOf<String>()

        // Unmanaged hand-created file is never deleted by clearIfManaged.
        cmdFile.writeText("_ --custom-owner-flag\n")
        assertEquals(
            WebViewLaunchOptionsCleanup.NOT_MANAGED,
            WebViewLaunchOptions.clearIfManaged(
                markerFile = marker,
                commandLinePath = cmdFile.toPath(),
                helperMinor = { 25 },
                sendHelper = { error("must not clear unmanaged file") },
                suUsable = { true },
                runSu = { error("must not clear unmanaged file") },
            ),
        )
        assertTrue(cmdFile.isFile)

        // With pre-1.25 helper (or no helper) and usable su, writes through atomic su command.
        val opts = ProfileWebViewLaunchOptions(rasterMode = "cpu", rasterThreads = 2)
        val applied = WebViewLaunchOptions.reconcile(
            options = opts,
            bundledEnginePresent = false,
            buildType = "eng",
            markerFile = marker,
            commandLinePath = cmdFile.toPath(),
            helperMinor = { null },
            sendHelper = { error("no helper") },
            suUsable = { true },
            runSu = { suCalls += it; true },
        )
        assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.APPLIED, changed = true), applied)
        assertEquals(1, suCalls.size)
        assertTrue(suCalls.single().contains("--disable-gpu-rasterization --num-raster-threads=2"))
        assertTrue(suCalls.single().contains("mktemp"))
        assertTrue(suCalls.single().contains("chmod 0644"))
        assertTrue(WebViewLaunchOptions.isManagedMarker(marker))

        // Handback clears the PA-managed file through su and removes the ownership marker.
        assertEquals(
            WebViewLaunchOptionsCleanup.CLEARED,
            WebViewLaunchOptions.clearIfManaged(
                markerFile = marker,
                commandLinePath = cmdFile.toPath(),
                helperMinor = { null },
                sendHelper = { error("no helper") },
                suUsable = { true },
                runSu = { suCalls += it; true },
            ),
        )
        assertEquals(WebViewLaunchOptions.suClearCommand(), suCalls.last())
        assertFalse(marker.exists())
        assertEquals(WebViewLaunchOptionsState.NONE, WebViewLaunchOptions.currentState)
    }

    @Test
    fun `RuntimeProfileRegistry exposes staged launch options while PENDING and clears on rollback`() {
        val registry = RuntimeProfileRegistry(
            filesDir = temporary.newFolder("profiles"),
            preferences = TransientProfilePreferences(),
            bundledLoader = { BundledProfileFixtures.rawByName() },
            facts = DeviceFacts(model = "tpa10", device = "tpa10", productVersion = ""),
            coreVersion = "1.1.0-rc2",
            clock = { 1_000L },
        )
        // Resolve ordinary startup (auto -> tpa10); no activation pending yet.
        val initial = registry.resolveForStartup()
        assertEquals("tpa10", initial.profile.id)
        assertNull(registry.stagedWebViewLaunchOptions())
        assertTrue(registry.markResolvedStartupHealthy())

        // Stage switch to generic (which has no launch_options).
        val genericRef = registry.list().first { it.ref.id == "generic" }.ref
        val select = registry.select(ProfileSelection.Pinned(genericRef), registry.status().catalogRevision)
        assertTrue("$select", select is io.panelassistant.android.device.profile.ProfileMutation.Success)

        val staged = registry.stagedWebViewLaunchOptions()
        assertEquals(null, staged!!.options)

        // Simulate startup entering APPLYING then crashing before health -> next startup rolls back to tpa10.
        val applying = registry.resolveForStartup()
        assertEquals("generic", applying.profile.id)
        assertNull(registry.stagedWebViewLaunchOptions())

        val rolledBack = registry.resolveForStartup()
        assertEquals("tpa10", rolledBack.profile.id)
        assertEquals(
            ProfileWebViewLaunchOptions(gpuMemoryMb = 128, gpuProgramCacheKb = 16384),
            rolledBack.profile.webViewPolicy.launchOptions,
        )
        assertTrue(rolledBack.issues.any { it.presentation?.code == "activation-unhealthy-rollback-complete" })
    }

    @Test
    fun `marker sync failure publishes no partial marker, uncertain writes keep ownership, and failed clear surfaces failure`() {
        val markerDir = temporary.newFolder("marker-tests")
        val syncFailMarker = File(markerDir, "webview-launch-options-managed")
        val cmdFile = File(temporary.root, "webview-command-line")
        val options = ProfileWebViewLaunchOptions(gpuMemoryMb = 128)
        var helperCalls = 0

        // Failed fd.sync() must not publish a partial/empty marker file or invoke helper/su.
        val syncBlocked = WebViewLaunchOptions.reconcile(
            options = options,
            bundledEnginePresent = false,
            buildType = "userdebug",
            markerFile = syncFailMarker,
            commandLinePath = cmdFile.toPath(),
            helperMinor = { 25 },
            sendHelper = { helperCalls++; WebViewFlagsReply.OK },
            suUsable = { true },
            runSu = { helperCalls++; true },
            syncMarker = { throw java.io.IOException("ENOSPC") },
        )
        assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.UNSUPPORTED_NO_ROOT, changed = false, failed = true), syncBlocked)
        assertEquals(0, helperCalls)
        assertFalse("failed sync must never publish a marker file", syncFailMarker.exists())
        assertEquals(emptyList<String>(), markerDir.list().orEmpty().toList())

        // A stray empty file is not a published marker and never claims an unrelated file.
        val emptyMarker = File(markerDir, "empty-marker").apply { createNewFile() }
        assertFalse(WebViewLaunchOptions.isManagedMarker(emptyMarker))
        assertEquals(
            WebViewLaunchOptionsCleanup.NOT_MANAGED,
            WebViewLaunchOptions.clearIfManaged(
                markerFile = emptyMarker,
                commandLinePath = cmdFile.toPath(),
                helperMinor = { 25 },
                sendHelper = { error("must not clear from an incomplete marker") },
                suUsable = { true },
                runSu = { error("must not clear from an incomplete marker") },
            ),
        )

        // Exact late-rename scenario: pre-existing unmanaged file on disk; helper pauses past
        // timeout (UNKNOWN) and renames AFTER reconcile returns. Pending ownership MUST survive so
        // rollback to null clears PA's late override without risking unrelated owner bytes if the
        // helper died before rename.
        val lateRenameMarker = File(markerDir, "late-rename-marker")
        val lateRenameFile = File(temporary.root, "webview-command-line-late")
        lateRenameFile.writeText("_ --num-raster-threads=2\n")
        val timedOutBeforeRename = WebViewLaunchOptions.reconcile(
            options = options,
            bundledEnginePresent = false,
            buildType = "userdebug",
            markerFile = lateRenameMarker,
            commandLinePath = lateRenameFile.toPath(),
            helperMinor = { 25 },
            sendHelper = { WebViewFlagsReply.UNKNOWN }, // helper still paused; file still has owner bytes
            suUsable = { false },
            runSu = { false },
        )
        assertEquals(
            WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.UNSUPPORTED_NO_ROOT, changed = false, failed = true),
            timedOutBeforeRename,
        )
        assertTrue("pending ownership must be kept while SET may still rename late", WebViewLaunchOptions.isManagedMarker(lateRenameMarker))

        // Helper resumes and completes renameat 500ms later.
        lateRenameFile.writeText("_ --force-gpu-mem-available-mb=128\n")
        val lateClears = mutableListOf<String>()
        val rollbackAfterLateRename = WebViewLaunchOptions.reconcile(
            options = null,
            bundledEnginePresent = false,
            buildType = "userdebug",
            markerFile = lateRenameMarker,
            commandLinePath = lateRenameFile.toPath(),
            helperMinor = { 25 },
            sendHelper = { lateClears += it; lateRenameFile.delete(); WebViewFlagsReply.OK },
            suUsable = { false },
            runSu = { false },
        )
        assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.NONE, changed = true, failed = false), rollbackAfterLateRename)
        assertEquals(listOf("WEBVIEWFLAGS CLEAR"), lateClears)
        assertFalse(lateRenameFile.exists())
        assertFalse(lateRenameMarker.exists())

        // Same timeout over pre-existing unmanaged file, but helper dies BEFORE rename: rollback
        // leaves the owner's unrelated bytes intact without calling CLEAR.
        val neverRenamedMarker = File(markerDir, "never-renamed-marker")
        val neverRenamedFile = File(temporary.root, "webview-command-line-owner")
        neverRenamedFile.writeText("_ --num-raster-threads=2\n")
        WebViewLaunchOptions.reconcile(
            options = options,
            bundledEnginePresent = false,
            buildType = "userdebug",
            markerFile = neverRenamedMarker,
            commandLinePath = neverRenamedFile.toPath(),
            helperMinor = { 25 },
            sendHelper = { WebViewFlagsReply.UNKNOWN },
            suUsable = { false },
            runSu = { false },
        )
        val rollbackOwnerIntact = WebViewLaunchOptions.reconcile(
            options = null,
            bundledEnginePresent = false,
            buildType = "userdebug",
            markerFile = neverRenamedMarker,
            commandLinePath = neverRenamedFile.toPath(),
            helperMinor = { 25 },
            sendHelper = { error("must not clear untouched pre-existing owner bytes") },
            suUsable = { false },
            runSu = { false },
        )
        assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.NONE, changed = false, failed = false), rollbackOwnerIntact)
        assertEquals("_ --num-raster-threads=2\n", neverRenamedFile.readText())
        assertFalse(neverRenamedMarker.exists())

        // Pending write that landed late promotes to full ownership before a subsequent update,
        // so rolling back after the second update still clears the newer override.
        val promotedMarker = File(markerDir, "promoted-marker")
        val promotedFile = File(temporary.root, "webview-command-line-promoted")
        promotedFile.writeText("_ --num-raster-threads=2\n")
        WebViewLaunchOptions.reconcile(
            options = options,
            bundledEnginePresent = false,
            buildType = "userdebug",
            markerFile = promotedMarker,
            commandLinePath = promotedFile.toPath(),
            helperMinor = { 25 },
            sendHelper = { WebViewFlagsReply.UNKNOWN },
            suUsable = { false },
            runSu = { false },
        )
        promotedFile.writeText("_ --force-gpu-mem-available-mb=128\n")
        val secondUpdate = ProfileWebViewLaunchOptions(gpuMemoryMb = 192)
        val secondApply = WebViewLaunchOptions.reconcile(
            options = secondUpdate,
            bundledEnginePresent = false,
            buildType = "userdebug",
            markerFile = promotedMarker,
            commandLinePath = promotedFile.toPath(),
            helperMinor = { 25 },
            sendHelper = {
                promotedFile.writeText("_ --force-gpu-mem-available-mb=192\n")
                WebViewFlagsReply.OK
            },
            suUsable = { false },
            runSu = { false },
        )
        assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.APPLIED, changed = true, failed = false), secondApply)
        val promotedClears = mutableListOf<String>()
        val promotedRollback = WebViewLaunchOptions.reconcile(
            options = null,
            bundledEnginePresent = false,
            buildType = "userdebug",
            markerFile = promotedMarker,
            commandLinePath = promotedFile.toPath(),
            helperMinor = { 25 },
            sendHelper = { promotedClears += it; promotedFile.delete(); WebViewFlagsReply.OK },
            suUsable = { false },
            runSu = { false },
        )
        assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.NONE, changed = true, failed = false), promotedRollback)
        assertEquals(listOf("WEBVIEWFLAGS CLEAR"), promotedClears)
        assertFalse(promotedMarker.exists())

        // Lost reply (timeout after helper renameat) MUST keep ownership so rollback still clears.
        val uncertainMarker = File(markerDir, "uncertain-marker")
        val lostReply = WebViewLaunchOptions.reconcile(
            options = options,
            bundledEnginePresent = false,
            buildType = "userdebug",
            markerFile = uncertainMarker,
            commandLinePath = cmdFile.toPath(),
            helperMinor = { 25 },
            sendHelper = {
                cmdFile.writeText("_ --force-gpu-mem-available-mb=128\n")
                WebViewFlagsReply.UNKNOWN
            },
            suUsable = { false },
            runSu = { false },
        )
        assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.UNSUPPORTED_NO_ROOT, changed = false, failed = true), lostReply)
        assertTrue("uncertain write must retain ownership marker", WebViewLaunchOptions.isManagedMarker(uncertainMarker))
        val clearedAfterUncertain = mutableListOf<String>()
        val rollbackClear = WebViewLaunchOptions.reconcile(
            options = null,
            bundledEnginePresent = false,
            buildType = "userdebug",
            markerFile = uncertainMarker,
            commandLinePath = cmdFile.toPath(),
            helperMinor = { 25 },
            sendHelper = { clearedAfterUncertain += it; cmdFile.delete(); WebViewFlagsReply.OK },
            suUsable = { false },
            runSu = { false },
        )
        assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.NONE, changed = true, failed = false), rollbackClear)
        assertEquals(listOf("WEBVIEWFLAGS CLEAR"), clearedAfterUncertain)
        assertFalse(uncertainMarker.exists())

        // Explicit helper ERR (refused before rename) drops the newly created marker cleanly.
        val errMarker = File(markerDir, "err-marker")
        val explicitErr = WebViewLaunchOptions.reconcile(
            options = options,
            bundledEnginePresent = false,
            buildType = "userdebug",
            markerFile = errMarker,
            commandLinePath = cmdFile.toPath(),
            helperMinor = { 25 },
            sendHelper = { WebViewFlagsReply.ERR },
            suUsable = { false },
            runSu = { false },
        )
        assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.UNSUPPORTED_NO_ROOT, changed = false, failed = true), explicitErr)
        assertFalse("definite helper ERR drops newly created marker", errMarker.exists())

        // Failed CLEAR keeps the ownership marker and surfaces failure instead of reporting none.
        val marker = File(temporary.root, "managed")
        assertTrue(WebViewLaunchOptions.writeMarker(marker))
        cmdFile.writeText("_ --disable-gpu-rasterization\n")
        val failedClear = WebViewLaunchOptions.reconcile(
            options = null,
            bundledEnginePresent = false,
            buildType = "userdebug",
            markerFile = marker,
            commandLinePath = cmdFile.toPath(),
            helperMinor = { 25 },
            sendHelper = { WebViewFlagsReply.ERR },
            suUsable = { false },
            runSu = { false },
        )
        assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.UNSUPPORTED_NO_ROOT, changed = false, failed = true), failedClear)
        assertEquals(WebViewLaunchOptionsState.UNSUPPORTED_NO_ROOT, WebViewLaunchOptions.currentState)
        assertTrue("ownership marker must survive failed CLEAR so retry can remove stale flags", WebViewLaunchOptions.isManagedMarker(marker))

        // Failed write while already owning a managed file also preserves ownership and surfaces failure.
        val failedRewrite = WebViewLaunchOptions.reconcile(
            options = options,
            bundledEnginePresent = false,
            buildType = "userdebug",
            markerFile = marker,
            commandLinePath = cmdFile.toPath(),
            helperMinor = { 25 },
            sendHelper = { WebViewFlagsReply.ERR },
            suUsable = { false },
            runSu = { false },
        )
        assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.UNSUPPORTED_NO_ROOT, changed = false, failed = true), failedRewrite)
        assertTrue("ownership marker must survive failed rewrite of previously managed flags", WebViewLaunchOptions.isManagedMarker(marker))
    }

    @Test
    fun `suWriteCommand and suClearCommand execute atomically with exclusive temp creation, symlink refusal, and cleanup`() {
        val dir = temporary.newFolder("su-shell")
        val target = File(dir, "webview-command-line")
        val victim = File(dir, "victim").apply { writeText("keep\n") }

        fun runSh(script: String): Int =
            ProcessBuilder("/bin/sh", "-c", script).redirectErrorStream(true).start().waitFor()

        fun leftoverTemps(): List<String> =
            dir.list().orEmpty().filter { it.startsWith(".webview-command-line.tmp.") }

        val content = WebViewLaunchOptions.toCommandLineContent(
            ProfileWebViewLaunchOptions(gpuMemoryMb = 128, gpuProgramCacheKb = 16384),
        )!!
        assertEquals(0, runSh(WebViewLaunchOptions.suWriteCommand(content, target.absolutePath)))
        assertEquals(content, target.readText())
        assertEquals("rw-r--r--", PosixFilePermissions.toString(Files.getPosixFilePermissions(target.toPath())))
        assertEquals(emptyList<String>(), leftoverTemps())

        // Clear removes regular file.
        assertEquals(0, runSh(WebViewLaunchOptions.suClearCommand(target.absolutePath)))
        assertFalse(target.exists())

        // Symlink target refused on both write and clear; victim and symlink intact; no temp leftovers.
        Files.createSymbolicLink(target.toPath(), victim.toPath())
        assertNotEquals(0, runSh(WebViewLaunchOptions.suWriteCommand(content, target.absolutePath)))
        assertNotEquals(0, runSh(WebViewLaunchOptions.suClearCommand(target.absolutePath)))
        assertTrue(Files.isSymbolicLink(target.toPath()))
        assertEquals("keep\n", victim.readText())
        assertEquals(emptyList<String>(), leftoverTemps())
        Files.delete(target.toPath())

        // Directory target refused with no temp leftovers.
        assertTrue(target.mkdir())
        assertNotEquals(0, runSh(WebViewLaunchOptions.suWriteCommand(content, target.absolutePath)))
        assertNotEquals(0, runSh(WebViewLaunchOptions.suClearCommand(target.absolutePath)))
        assertTrue(target.isDirectory)
        assertEquals(emptyList<String>(), leftoverTemps())
    }

    @Test
    fun `stagedWebViewLaunchOptions prefers retired bundled successor over stale pinned revision`() {
        val dir = temporary.newFolder("retired-successor")
        val prefs = TransientProfilePreferences()
        val currentRaw = BundledProfileFixtures.rawByName()
        val currentTpa10 = BundledProfileFixtures.bundledById.getValue("tpa10").document
        val oldTpa10Doc = currentTpa10.copy(
            version = "2.1.6",
            requires = currentTpa10.requires.copy(minCoreVersion = "1.1.0-rc1"),
            provisioning = currentTpa10.provisioning.copy(
                software = currentTpa10.provisioning.software.copy(
                    webView = currentTpa10.provisioning.software.webView!!.copy(launchOptions = null),
                ),
            ),
        )
        val oldTpa10Yaml = ProfileYaml.serialize(oldTpa10Doc)
        val oldTpa10Ref = ProfileRef("tpa10", ProfileYaml.sha256(oldTpa10Yaml))
        val releaseOne = currentRaw + ("tpa10.yaml" to oldTpa10Yaml)

        // Release 1 starts on generic, then stages a pin to old tpa10 (without launch_options).
        val first = RuntimeProfileRegistry(
            filesDir = dir,
            preferences = prefs,
            bundledLoader = { releaseOne },
            facts = DeviceFacts(model = "unknown", device = "unknown", productVersion = ""),
            coreVersion = "1.1.0-rc2",
            clock = { 1_000L },
        )
        assertEquals("generic", first.resolveForStartup().profile.id)
        assertTrue(first.markResolvedStartupHealthy())
        val stagedOld = first.select(ProfileSelection.Pinned(oldTpa10Ref), first.status().catalogRevision)
        assertTrue("$stagedOld", stagedOld is io.panelassistant.android.device.profile.ProfileMutation.Success)
        assertNull(first.stagedWebViewLaunchOptions()!!.options)

        // Release 2 ships the updated tpa10 (with launch_options); stagedWebViewLaunchOptions must
        // resolve the retired bundled successor just as resolveForStartup() does.
        val second = RuntimeProfileRegistry(
            filesDir = dir,
            preferences = prefs,
            bundledLoader = { currentRaw },
            facts = DeviceFacts(model = "unknown", device = "unknown", productVersion = ""),
            coreVersion = "1.1.0-rc2",
            clock = { 2_000L },
        )
        assertEquals(
            ProfileWebViewLaunchOptions(gpuMemoryMb = 128, gpuProgramCacheKb = 16384),
            second.stagedWebViewLaunchOptions()!!.options,
        )
    }
}
