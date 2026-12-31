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

    private fun reconcile(
        options: ProfileWebViewLaunchOptions?,
        markerFile: File,
        commandLineFile: File,
        bundledEnginePresent: Boolean = false,
        buildType: String? = "userdebug",
        helperMinor: () -> Int? = { 25 },
        sendHelper: (String) -> WebViewFlagsReply = { error("unexpected helper call: $it") },
        suUsable: () -> Boolean = { false },
        runSu: (String) -> Boolean = { false },
        syncMarker: (java.io.FileOutputStream) -> Unit = { it.fd.sync() },
    ): WebViewLaunchOptionsReconcile = WebViewLaunchOptions.reconcile(
        options = options,
        bundledEnginePresent = bundledEnginePresent,
        buildType = buildType,
        markerFile = markerFile,
        commandLinePath = commandLineFile.toPath(),
        helperMinor = helperMinor,
        sendHelper = sendHelper,
        suUsable = suUsable,
        runSu = runSu,
        syncMarker = syncMarker,
    )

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
        assertTrue(WebViewLaunchOptions.writeMarker(marker, "_ --force-gpu-mem-available-mb=128\n"))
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

        // Unmanaged hand-created file is never overwritten by reconcile or deleted by clearIfManaged.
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
        val opts = ProfileWebViewLaunchOptions(rasterMode = "cpu", rasterThreads = 2)
        val preserved = WebViewLaunchOptions.reconcile(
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
        assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.PRESERVED_UNMANAGED, changed = false), preserved)
        assertEquals("_ --custom-owner-flag\n", cmdFile.readText())
        assertTrue(suCalls.isEmpty())
        assertFalse(marker.exists())

        // Once no unmanaged file exists, pre-1.25 helper (or no helper) with usable su writes through atomic su command.
        assertTrue(cmdFile.delete())
        val applied = WebViewLaunchOptions.reconcile(
            options = opts,
            bundledEnginePresent = false,
            buildType = "eng",
            markerFile = marker,
            commandLinePath = cmdFile.toPath(),
            helperMinor = { null },
            sendHelper = { error("no helper") },
            suUsable = { true },
            runSu = {
                suCalls += it
                cmdFile.writeText(WebViewLaunchOptions.toCommandLineContent(opts)!!)
                true
            },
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
                runSu = { suCalls += it; cmdFile.delete(); true },
            ),
        )
        assertEquals(WebViewLaunchOptions.suClearCommand(), suCalls.last())
        assertFalse(cmdFile.exists())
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

        // Interrupted initial write (no pre-existing file): helper pauses past timeout (UNKNOWN)
        // and renames AFTER reconcile returns. Ownership marker MUST survive so rollback clears
        // PA's late write.
        val lateRenameMarker = File(markerDir, "late-rename-marker")
        val lateRenameFile = File(temporary.root, "webview-command-line-late")
        val timedOutBeforeRename = reconcile(options, lateRenameMarker, lateRenameFile, sendHelper = { WebViewFlagsReply.UNKNOWN })
        assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.UNSUPPORTED_NO_ROOT, changed = false, failed = true), timedOutBeforeRename)
        assertTrue("ownership marker must be kept while SET may still rename late", WebViewLaunchOptions.isManagedMarker(lateRenameMarker))

        // Helper resumes and completes renameat 500ms later.
        lateRenameFile.writeText("_ --force-gpu-mem-available-mb=128\n")
        val lateClears = mutableListOf<String>()
        val rollbackAfterLateRename = reconcile(null, lateRenameMarker, lateRenameFile, sendHelper = { lateClears += it; lateRenameFile.delete(); WebViewFlagsReply.OK })
        assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.NONE, changed = true, failed = false), rollbackAfterLateRename)
        assertEquals(listOf("WEBVIEWFLAGS CLEAR"), lateClears)
        assertFalse(lateRenameFile.exists())
        assertFalse(lateRenameMarker.exists())

        // Same interrupted initial write, but helper dies BEFORE rename (file stays absent):
        // rollback cleans up the marker without invoking CLEAR.
        val neverRenamedMarker = File(markerDir, "never-renamed-marker")
        val neverRenamedFile = File(temporary.root, "webview-command-line-absent")
        reconcile(options, neverRenamedMarker, neverRenamedFile, sendHelper = { WebViewFlagsReply.UNKNOWN })
        val rollbackAbsent = reconcile(null, neverRenamedMarker, neverRenamedFile, sendHelper = { error("must not call CLEAR when file was never created") })
        assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.NONE, changed = false, failed = false), rollbackAbsent)
        assertFalse(neverRenamedFile.exists())
        assertFalse(neverRenamedMarker.exists())

        // Interrupted initial write dies before rename, and owner writes their own file before
        // rollback: rollback leaves the owner's bytes intact without calling CLEAR.
        val ownerAfterTimeoutMarker = File(markerDir, "owner-after-timeout-marker")
        val ownerAfterTimeoutFile = File(temporary.root, "webview-command-line-owner")
        reconcile(options, ownerAfterTimeoutMarker, ownerAfterTimeoutFile, sendHelper = { WebViewFlagsReply.UNKNOWN })
        ownerAfterTimeoutFile.writeText("_ --num-raster-threads=2\n")
        val rollbackOwnerIntact = reconcile(null, ownerAfterTimeoutMarker, ownerAfterTimeoutFile, sendHelper = { error("must not clear owner's bytes after dead interrupted write") })
        assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.NONE, changed = false, failed = false), rollbackOwnerIntact)
        assertEquals("_ --num-raster-threads=2\n", ownerAfterTimeoutFile.readText())
        assertFalse(ownerAfterTimeoutMarker.exists())

        // Interrupted initial write that landed late is recognized on a subsequent update, and
        // rolling back after the second update clears the newer override.
        val promotedMarker = File(markerDir, "promoted-marker")
        val promotedFile = File(temporary.root, "webview-command-line-promoted")
        reconcile(options, promotedMarker, promotedFile, sendHelper = { WebViewFlagsReply.UNKNOWN })
        promotedFile.writeText("_ --force-gpu-mem-available-mb=128\n")
        val secondUpdate = ProfileWebViewLaunchOptions(gpuMemoryMb = 192)
        val secondApply = reconcile(secondUpdate, promotedMarker, promotedFile, sendHelper = {
            promotedFile.writeText("_ --force-gpu-mem-available-mb=192\n")
            WebViewFlagsReply.OK
        })
        assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.APPLIED, changed = true, failed = false), secondApply)
        val promotedClears = mutableListOf<String>()
        val promotedRollback = reconcile(null, promotedMarker, promotedFile, sendHelper = { promotedClears += it; promotedFile.delete(); WebViewFlagsReply.OK })
        assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.NONE, changed = true, failed = false), promotedRollback)
        assertEquals(listOf("WEBVIEWFLAGS CLEAR"), promotedClears)
        assertFalse(promotedMarker.exists())

        // Interrupted update of an already-managed file (128 -> 192): whether the helper dies
        // before rename (leaving 128) or renames late (landing 192), rollback recognizes the file
        // as PA's own and clears it.
        for (lateLanded in listOf(false, true)) {
            val updateMarker = File(markerDir, "interrupted-update-$lateLanded")
            val updateFile = File(temporary.root, "webview-command-line-update-$lateLanded")
            reconcile(options, updateMarker, updateFile, sendHelper = { updateFile.writeText("_ --force-gpu-mem-available-mb=128\n"); WebViewFlagsReply.OK })
            val interruptedUpdate = reconcile(secondUpdate, updateMarker, updateFile, sendHelper = { WebViewFlagsReply.UNKNOWN })
            assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.UNSUPPORTED_NO_ROOT, changed = false, failed = true), interruptedUpdate)
            if (lateLanded) updateFile.writeText("_ --force-gpu-mem-available-mb=192\n")
            val updateClears = mutableListOf<String>()
            val updateRollback = reconcile(null, updateMarker, updateFile, sendHelper = { updateClears += it; updateFile.delete(); WebViewFlagsReply.OK })
            assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.NONE, changed = true, failed = false), updateRollback)
            assertEquals(listOf("WEBVIEWFLAGS CLEAR"), updateClears)
            assertFalse(updateFile.exists())
            assertFalse(updateMarker.exists())
        }

        // Lost reply (timeout after helper renameat) MUST keep ownership so rollback still clears.
        val uncertainMarker = File(markerDir, "uncertain-marker")
        val lostReply = reconcile(options, uncertainMarker, cmdFile, sendHelper = {
            cmdFile.writeText("_ --force-gpu-mem-available-mb=128\n")
            WebViewFlagsReply.UNKNOWN
        })
        assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.UNSUPPORTED_NO_ROOT, changed = false, failed = true), lostReply)
        assertTrue("uncertain write must retain ownership marker", WebViewLaunchOptions.isManagedMarker(uncertainMarker))
        val clearedAfterUncertain = mutableListOf<String>()
        val rollbackClear = reconcile(null, uncertainMarker, cmdFile, sendHelper = { clearedAfterUncertain += it; cmdFile.delete(); WebViewFlagsReply.OK })
        assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.NONE, changed = true, failed = false), rollbackClear)
        assertEquals(listOf("WEBVIEWFLAGS CLEAR"), clearedAfterUncertain)
        assertFalse(uncertainMarker.exists())

        // Explicit helper ERR (refused before rename) drops the newly created marker cleanly.
        val errMarker = File(markerDir, "err-marker")
        val explicitErr = reconcile(options, errMarker, cmdFile, sendHelper = { WebViewFlagsReply.ERR })
        assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.UNSUPPORTED_NO_ROOT, changed = false, failed = true), explicitErr)
        assertFalse("definite helper ERR drops newly created marker", errMarker.exists())

        // Explicit helper ERR on an update of an already-managed file restores the previous line
        // marker (without deleting it or claiming the failed new line).
        val errUpdateMarker = File(markerDir, "err-update-marker")
        val errUpdateFile = File(temporary.root, "webview-command-line-err-update")
        reconcile(options, errUpdateMarker, errUpdateFile, sendHelper = { errUpdateFile.writeText("_ --force-gpu-mem-available-mb=128\n"); WebViewFlagsReply.OK })
        val errUpdate = reconcile(secondUpdate, errUpdateMarker, errUpdateFile, sendHelper = { WebViewFlagsReply.ERR })
        assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.UNSUPPORTED_NO_ROOT, changed = false, failed = true), errUpdate)
        val errUpdateClears = mutableListOf<String>()
        val errUpdateRollback = reconcile(null, errUpdateMarker, errUpdateFile, sendHelper = { errUpdateClears += it; errUpdateFile.delete(); WebViewFlagsReply.OK })
        assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.NONE, changed = true, failed = false), errUpdateRollback)
        assertEquals(listOf("WEBVIEWFLAGS CLEAR"), errUpdateClears)

        // Failed CLEAR keeps the ownership marker and surfaces failure instead of reporting none.
        val marker = File(temporary.root, "managed")
        assertTrue(WebViewLaunchOptions.writeMarker(marker, "_ --disable-gpu-rasterization\n"))
        cmdFile.writeText("_ --disable-gpu-rasterization\n")
        val failedClear = reconcile(null, marker, cmdFile, sendHelper = { WebViewFlagsReply.ERR })
        assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.UNSUPPORTED_NO_ROOT, changed = false, failed = true), failedClear)
        assertEquals(WebViewLaunchOptionsState.UNSUPPORTED_NO_ROOT, WebViewLaunchOptions.currentState)
        assertTrue("ownership marker must survive failed CLEAR so retry can remove stale flags", WebViewLaunchOptions.isManagedMarker(marker))

        // Failed write while already owning a managed file also preserves ownership and surfaces failure.
        val failedRewrite = reconcile(options, marker, cmdFile, sendHelper = { WebViewFlagsReply.ERR })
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

    @Test
    fun `reconcile and clearIfManaged leave an unmanaged file and an owner-edited file untouched`() {
        val tpa10Options = ProfileWebViewLaunchOptions(gpuMemoryMb = 128, gpuProgramCacheKb = 16384)
        val tpa10Content = WebViewLaunchOptions.toCommandLineContent(tpa10Options)!!
        val ownerFlags = "_ --unsafely-treat-insecure-origin-as-secure=http://ha.local:8123 --custom-flag\n"

        // 1. Pre-existing unmanaged file (no marker): reconcile must not overwrite or claim it.
        val unmanagedMarker = File(temporary.root, "unmanaged-marker")
        val unmanagedFile = File(temporary.root, "webview-command-line-unmanaged").apply { writeText(ownerFlags) }
        val helperCalls = mutableListOf<String>()
        val suCalls = mutableListOf<String>()
        val unmanagedResult = reconcile(
            tpa10Options, unmanagedMarker, unmanagedFile,
            sendHelper = { helperCalls += it; unmanagedFile.writeText(tpa10Content); WebViewFlagsReply.OK },
            suUsable = { true },
            runSu = { suCalls += it; true },
        )
        assertEquals("owner's unmanaged flags must survive reconcile", ownerFlags, unmanagedFile.readText())
        assertEquals(emptyList<String>(), helperCalls)
        assertEquals(emptyList<String>(), suCalls)
        assertFalse("must not create a marker for an unmanaged file", unmanagedMarker.exists())
        assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.PRESERVED_UNMANAGED, changed = false), unmanagedResult)
        assertEquals(WebViewLaunchOptionsState.PRESERVED_UNMANAGED, WebViewLaunchOptions.currentState)

        // Diagnostics snapshot reflects the preserved unmanaged file without exposing switches.
        val diagSnapshot = io.panelassistant.android.http.webViewCommandLine("userdebug", unmanagedFile.toPath())
        assertEquals("preserved_unmanaged", diagSnapshot.getString("launch_options_state"))
        assertTrue(diagSnapshot.getBoolean("exists"))
        assertTrue(diagSnapshot.getBoolean("active_on_startup"))
        assertFalse(diagSnapshot.toString().contains("custom-flag"))

        // Even an unmanaged file whose bytes happen to match the profile defaults stays unmanaged.
        val sameBytesMarker = File(temporary.root, "same-bytes-marker")
        val sameBytesFile = File(temporary.root, "webview-command-line-same-bytes").apply { writeText(tpa10Content) }
        val sameBytesResult = reconcile(tpa10Options, sameBytesMarker, sameBytesFile, suUsable = { true })
        assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.PRESERVED_UNMANAGED, changed = false), sameBytesResult)
        assertFalse(sameBytesMarker.exists())

        // An unmanaged symlink is also left untouched.
        val symlinkMarker = File(temporary.root, "symlink-marker")
        val symlinkFile = File(temporary.root, "webview-command-line-symlink")
        Files.createSymbolicLink(symlinkFile.toPath(), unmanagedFile.toPath())
        val symlinkResult = reconcile(tpa10Options, symlinkMarker, symlinkFile, suUsable = { true })
        assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.PRESERVED_UNMANAGED, changed = false), symlinkResult)
        assertTrue(Files.isSymbolicLink(symlinkFile.toPath()))
        assertFalse(symlinkMarker.exists())

        // Subsequent reconcile with options = null also leaves the unmanaged file alone.
        val unmanagedNullResult = reconcile(null, unmanagedMarker, unmanagedFile, sendHelper = { helperCalls += it; unmanagedFile.delete(); WebViewFlagsReply.OK }, suUsable = { true }, runSu = { suCalls += it; true })
        assertEquals(ownerFlags, unmanagedFile.readText())
        assertEquals(emptyList<String>(), helperCalls)
        assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.NONE, changed = false), unmanagedNullResult)

        // 2. Managed file updates cleanly when unmodified by the owner.
        val managedMarker = File(temporary.root, "managed-update-marker")
        val managedFile = File(temporary.root, "webview-command-line-managed-update")
        val updatedOptions = ProfileWebViewLaunchOptions(gpuMemoryMb = 192)
        assertEquals(
            WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.APPLIED, changed = true),
            reconcile(tpa10Options, managedMarker, managedFile, sendHelper = { managedFile.writeText(tpa10Content); WebViewFlagsReply.OK }),
        )
        assertEquals(
            WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.APPLIED, changed = true),
            reconcile(updatedOptions, managedMarker, managedFile, sendHelper = {
                managedFile.writeText(WebViewLaunchOptions.toCommandLineContent(updatedOptions)!!)
                WebViewFlagsReply.OK
            }),
        )
        assertEquals("_ --force-gpu-mem-available-mb=192\n", managedFile.readText())

        // 3. Owner edits the file AFTER the app has managed it: neither reconcile nor clear may touch it.
        val editedMarker = File(temporary.root, "edited-marker")
        val editedFile = File(temporary.root, "webview-command-line-edited")
        assertEquals(
            WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.APPLIED, changed = true),
            reconcile(tpa10Options, editedMarker, editedFile, sendHelper = { editedFile.writeText(tpa10Content); WebViewFlagsReply.OK }),
        )

        // Owner edits the file to their own flags (including a valid-looking different value).
        val ownerOverride = "_ --force-gpu-mem-available-mb=256\n"
        editedFile.writeText(ownerOverride)
        val afterEditCalls = mutableListOf<String>()
        val reconcileAfterEdit = reconcile(
            tpa10Options, editedMarker, editedFile,
            sendHelper = { afterEditCalls += it; editedFile.writeText(tpa10Content); WebViewFlagsReply.OK },
            suUsable = { true },
            runSu = { afterEditCalls += it; true },
        )
        assertEquals("owner's edit after app management must survive reconcile", ownerOverride, editedFile.readText())
        assertEquals(emptyList<String>(), afterEditCalls)
        assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.PRESERVED_UNMANAGED, changed = false), reconcileAfterEdit)
        assertEquals("preserved_unmanaged", io.panelassistant.android.http.webViewCommandLine("userdebug", editedFile.toPath()).getString("launch_options_state"))
        assertFalse("stale marker must be removed once owner takes over file", editedMarker.exists())

        // If the owner later deletes their file, the app resumes managing it cleanly.
        assertTrue(editedFile.delete())
        assertEquals(
            WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.APPLIED, changed = true),
            reconcile(tpa10Options, editedMarker, editedFile, sendHelper = { editedFile.writeText(tpa10Content); WebViewFlagsReply.OK }),
        )

        // And clearIfManaged / reconcile(null) right after an owner edit must also preserve the owner's file.
        val clearAfterEditMarker = File(temporary.root, "clear-after-edit-marker")
        val clearAfterEditFile = File(temporary.root, "webview-command-line-clear-edit")
        reconcile(tpa10Options, clearAfterEditMarker, clearAfterEditFile, sendHelper = { clearAfterEditFile.writeText(tpa10Content); WebViewFlagsReply.OK })
        clearAfterEditFile.writeText(ownerFlags)
        val clearCalls = mutableListOf<String>()
        val cleanup = WebViewLaunchOptions.clearIfManaged(
            markerFile = clearAfterEditMarker,
            commandLinePath = clearAfterEditFile.toPath(),
            helperMinor = { 25 },
            sendHelper = { clearCalls += it; clearAfterEditFile.delete(); WebViewFlagsReply.OK },
            suUsable = { true },
            runSu = { clearCalls += it; true },
        )
        assertEquals(WebViewLaunchOptionsCleanup.NOT_MANAGED, cleanup)
        assertEquals("owner's edited file must survive clearIfManaged", ownerFlags, clearAfterEditFile.readText())
        assertEquals(emptyList<String>(), clearCalls)
        assertFalse(clearAfterEditMarker.exists())

        // 4. Legacy `managed=1` marker from earlier rc2 builds upgrades seamlessly when file matches
        // profile defaults, and preserves owner edits without overwriting or deleting.
        val legacyMarker = File(temporary.root, "legacy-marker").apply { writeText("managed=1\n") }
        val legacyFile = File(temporary.root, "webview-command-line-legacy").apply { writeText(tpa10Content) }
        assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.APPLIED, changed = false), reconcile(tpa10Options, legacyMarker, legacyFile))
        // Marker was upgraded to exact-line format, so an owner edit to another valid flag is caught.
        legacyFile.writeText(ownerOverride)
        assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.PRESERVED_UNMANAGED, changed = false), reconcile(tpa10Options, legacyMarker, legacyFile))
        assertEquals(ownerOverride, legacyFile.readText())

        val legacyOwnerMarker = File(temporary.root, "legacy-owner-marker").apply { writeText("managed=1\n") }
        val legacyOwnerFile = File(temporary.root, "webview-command-line-legacy-owner").apply { writeText(ownerFlags) }
        val legacyOwnerClear = WebViewLaunchOptions.clearIfManaged(
            markerFile = legacyOwnerMarker,
            commandLinePath = legacyOwnerFile.toPath(),
            helperMinor = { 25 },
            sendHelper = { error("must not clear custom owner flags under legacy marker") },
            suUsable = { false },
            runSu = { false },
        )
        assertEquals(WebViewLaunchOptionsCleanup.NOT_MANAGED, legacyOwnerClear)
        assertEquals(ownerFlags, legacyOwnerFile.readText())
        assertFalse(legacyOwnerMarker.exists())

        // Canonical unpadded app lines under a legacy `managed=1` marker still clear cleanly.
        val legacyCanonicalMarker = File(temporary.root, "legacy-canonical-clear").apply { writeText("managed=1\n") }
        val legacyCanonicalFile = File(temporary.root, "webview-command-line-legacy-canonical").apply { writeText(tpa10Content) }
        val legacyCanonicalClears = mutableListOf<String>()
        val legacyCanonicalClear = WebViewLaunchOptions.clearIfManaged(
            markerFile = legacyCanonicalMarker,
            commandLinePath = legacyCanonicalFile.toPath(),
            helperMinor = { 25 },
            sendHelper = { legacyCanonicalClears += it; legacyCanonicalFile.delete(); WebViewFlagsReply.OK },
            suUsable = { false },
            runSu = { false },
        )
        assertEquals(WebViewLaunchOptionsCleanup.CLEARED, legacyCanonicalClear)
        assertEquals(listOf("WEBVIEWFLAGS CLEAR"), legacyCanonicalClears)
        assertFalse(legacyCanonicalFile.exists())
        assertFalse(legacyCanonicalMarker.exists())

        // Zero-padded numeric switches are distinguishable owner edits and must never be treated as
        // canonical app lines under a legacy `managed=1` marker (neither overwritten nor cleared).
        for (padded in listOf("_ --force-gpu-mem-available-mb=0128\n", "_ --gpu-program-cache-size-kb=016384\n")) {
            val paddedMarker = File(temporary.root, "legacy-padded-clear-${padded.hashCode()}").apply { writeText("managed=1\n") }
            val paddedFile = File(temporary.root, "webview-command-line-padded-clear-${padded.hashCode()}").apply { writeText(padded) }
            val paddedClear = WebViewLaunchOptions.clearIfManaged(
                markerFile = paddedMarker,
                commandLinePath = paddedFile.toPath(),
                helperMinor = { 25 },
                sendHelper = { error("must not clear zero-padded owner edit under legacy marker: $padded") },
                suUsable = { false },
                runSu = { false },
            )
            assertEquals(WebViewLaunchOptionsCleanup.NOT_MANAGED, paddedClear)
            assertEquals(padded, paddedFile.readText())
            assertFalse(paddedMarker.exists())

            val paddedReconcileMarker = File(temporary.root, "legacy-padded-reconcile-${padded.hashCode()}").apply { writeText("managed=1\n") }
            val paddedReconcileFile = File(temporary.root, "webview-command-line-padded-reconcile-${padded.hashCode()}").apply { writeText(padded) }
            val paddedReconcile = reconcile(tpa10Options, paddedReconcileMarker, paddedReconcileFile)
            assertEquals(WebViewLaunchOptionsReconcile(WebViewLaunchOptionsState.PRESERVED_UNMANAGED, changed = false), paddedReconcile)
            assertEquals(padded, paddedReconcileFile.readText())
            assertFalse(paddedReconcileMarker.exists())
        }
    }
}
