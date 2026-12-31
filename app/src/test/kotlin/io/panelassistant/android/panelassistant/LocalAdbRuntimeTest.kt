package io.panelassistant.android.panelassistant

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Delay
import kotlinx.coroutines.CancellableContinuation
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.After

@OptIn(ExperimentalCoroutinesApi::class, kotlinx.coroutines.InternalCoroutinesApi::class)
class LocalAdbRuntimeTest {
    @After fun clearEffectiveOwnership() {
        io.panelassistant.android.control.ManagedNetworkAdb.managed = false
        io.panelassistant.android.control.ManagedNetworkAdb.recoveryHold = false
    }
    private open class Endpoint : LocalAdbEndpoint {
        var status: LocalAdbState? = LocalAdbState(false, false)
        val effects: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList()
        override fun state() = status
        override fun arm(nonce: String): Boolean { effects += "arm"; status = LocalAdbState(true, false); return true }
        override fun beat(nonce: String): Boolean { effects += "beat"; return true }
        override fun recover(nonce: String, submit: (() -> Unit) -> Boolean): Boolean? {
            if (!submit { effects += "recover"; status = LocalAdbState(false, true) }) return null
            return true
        }
        override fun shell(command: ByteArray, timeoutMs: Int, submit: (() -> Unit) -> Boolean): JSONObject? {
            if (!submit { effects += "shell ${String(command)} $timeoutMs" }) return null
            return JSONObject().put("stdout_b64", "b2s=").put("exit_code", 7).put("timed_out", false).put("truncated", false)
        }
        var commandReply: LocalAdbCommandReply = LocalAdbCommandReply.Fields(mapOf("model" to "NSPanel", "accessibility" to "1"))
        override fun command(verb: String, args: List<String>, submit: (() -> Unit) -> Boolean): LocalAdbCommandReply? {
            if (!submit { effects += (listOf("cmd", verb) + args).joinToString(" ") }) return null
            return commandReply
        }
    }

    @Test fun automaticMainOperationsAdmitOutsideTheTransitionAndRecheckAuthorityAtSubmission() = runTest {
        val wire = io.panelassistant.android.util.MainRecoveryWireFixture()
        var inTransition = false
        var armWrites = 0
        val runtime = LocalAdbRuntime(backgroundScope, RootLocalAdbEndpoint(wire.client), { JSONObject() }, { false }, StandardTestDispatcher(testScheduler), { action ->
            inTransition = true
            try { action() } finally { inTransition = false }
        }, keepOff = { true })
        wire.phase = { assertFalse("identity admission must leave session transitions available", inTransition) }
        wire.beforeOperation = { assertFalse("transport preparation must leave session transitions available", inTransition) }
        wire.afterWrite = {
            if (String(wire.requests.last()).startsWith("ARM ")) { assertTrue(inTransition); armWrites++ }
        }
        runtime.session("first", true); runCurrent()
        assertEquals(1, armWrites)
        wire.beforeOperation = { header ->
            if (header.startsWith("RECOVER ")) runtime.session("replacement", true)
        }
        runtime.session("closed", false); runCurrent()
        assertTrue(wire.commands.none { it.second.startsWith("RECOVER ") })
    }

    @Test fun theMainTransportRechecksSessionAuthorityAfterItsIdentityAndBeforePayloadSubmission() = runTest {
        val wire = io.panelassistant.android.util.MainRecoveryWireFixture()
        val endpoint = RootLocalAdbEndpoint(wire.client)
        val runtime = LocalAdbRuntime(backgroundScope, endpoint, { JSONObject() }, { false }, StandardTestDispatcher(testScheduler), { it() }, keepOff = { true })
        runtime.session("initial", true); runCurrent()
        wire.requests.clear()
        wire.beforeOperation = { header -> if (header.startsWith("SHELL ")) runtime.session("replacement", false) }
        val result = runtime.request("adb.shell", JSONObject().put("command", "id").put("timeout_ms", 100), { true })
        assertEquals("refused", result.outcome)
        assertEquals("expired", result.code)
        assertTrue(wire.requests.none { String(it).startsWith("SHELL ") })
        assertTrue(wire.commands.none { it.second.startsWith("SHELL ") })
    }

    @Test fun aGrantedSessionReplacesAStaleBuildBeforeArmingItsSuccessor() = runTest {
        val endpoint = Endpoint().apply { status = LocalAdbState(true, false, buildId = "0".repeat(64)) }
        var bootstraps = 0
        val runtime = LocalAdbRuntime(backgroundScope, endpoint, { JSONObject() }, {
            bootstraps++
            assertTrue("replacement must still observe the stale owner", endpoint.status!!.managed)
            endpoint.status = LocalAdbState(false, false)
            true
        }, StandardTestDispatcher(testScheduler), { it() }, keepOff = { true })
        runtime.session("granted", true); runCurrent()
        assertEquals(1, bootstraps)
        assertEquals(listOf("arm"), endpoint.effects)
        val ready = runtime.request("adb.ready", JSONObject().put("include_build_id", true), { true }).result as JSONObject
        assertEquals(io.panelassistant.android.BuildConfig.HELPER_BUILD_ID, ready.getString("build_id"))
        assertTrue(ready.getBoolean("managed"))
    }

    @Test fun aMatchingBuildIsArmedWithoutReplacingItsDaemon() = runTest {
        val endpoint = Endpoint()
        var bootstraps = 0
        val runtime = LocalAdbRuntime(backgroundScope, endpoint, { JSONObject() }, {
            bootstraps++; false
        }, StandardTestDispatcher(testScheduler), { it() }, keepOff = { true })
        runtime.session("granted", true); runCurrent()
        assertEquals(0, bootstraps)
        assertEquals(listOf("arm"), endpoint.effects)
        val ready = runtime.request("adb.ready", JSONObject().put("include_build_id", true), { true }).result as JSONObject
        assertEquals(io.panelassistant.android.BuildConfig.HELPER_BUILD_ID, ready.getString("build_id"))
    }

    @Test fun aFailedReplacementNeverArmsOrRenewsTheStaleDaemonAndRetriesOnTheHeartbeat() = runTest {
        val endpoint = Endpoint().apply { status = LocalAdbState(true, false, buildId = "0".repeat(64)) }
        var bootstraps = 0
        val runtime = LocalAdbRuntime(backgroundScope, endpoint, { JSONObject() }, {
            bootstraps++
            if (bootstraps > 2) endpoint.status = LocalAdbState(false, false)
            bootstraps > 2
        }, StandardTestDispatcher(testScheduler), { it() }, keepOff = { true })
        runtime.session("granted", true); runCurrent()
        assertEquals(1, bootstraps)
        assertTrue(endpoint.effects.isEmpty())
        val ready = runtime.request("adb.ready", JSONObject().put("include_build_id", true), { true }).result as JSONObject
        assertEquals("0".repeat(64), ready.getString("build_id"))
        advanceTimeBy(30_001); runCurrent()
        assertEquals(2, bootstraps)
        assertTrue("a failed heartbeat replacement must not renew the old lease", endpoint.effects.isEmpty())
        advanceTimeBy(30_000); runCurrent()
        assertEquals(3, bootstraps)
        assertEquals(listOf("arm"), endpoint.effects)
    }

    @Test fun aLostEnsureReplyStillArmsOnlyTheFreshExpectedEndpoint() = runTest {
        val endpoint = Endpoint().apply { status = null }
        var bootstraps = 0
        val runtime = LocalAdbRuntime(backgroundScope, endpoint, { JSONObject() }, {
            bootstraps++; endpoint.status = LocalAdbState(false, false); false
        }, StandardTestDispatcher(testScheduler), { it() }, keepOff = { true })
        runtime.session("granted", true); runCurrent()
        assertEquals(1, bootstraps)
        assertEquals(listOf("arm"), endpoint.effects)
        advanceTimeBy(30_001); runCurrent()
        assertEquals(listOf("arm", "beat"), endpoint.effects)
    }

    @Test fun anEnsureReadyReplyNeverAuthorizesAMissingOrStaleEndpoint() = runTest {
        for (stale in listOf(null, LocalAdbState(true, false, buildId = "0".repeat(64)))) {
            val endpoint = Endpoint().apply { status = stale }
            var bootstraps = 0
            val runtime = LocalAdbRuntime(backgroundScope, endpoint, { JSONObject() }, {
                bootstraps++; true
            }, StandardTestDispatcher(testScheduler), { it() }, keepOff = { true })
            runtime.session("granted", true); runCurrent()
            advanceTimeBy(30_001); runCurrent()
            assertEquals(2, bootstraps)
            assertTrue("READY cannot grant or renew another build", endpoint.effects.isEmpty())
        }
    }

    @Test fun preparingTheSeparateAssetApiNeverBootstrapsRecovery() = runTest {
        val endpoint = Endpoint()
        var preparations = 0
        var bootstraps = 0
        val runtime = LocalAdbRuntime(backgroundScope, endpoint, {
            preparations++; JSONObject().put("path", "prepared-asset")
        }, { bootstraps++; false }, StandardTestDispatcher(testScheduler), { it() }, keepOff = { true })
        runtime.session("granted", true); runCurrent()
        val answer = runtime.request("adb.prepare", JSONObject(), { true })
        assertEquals("applied", answer.outcome)
        assertEquals("prepared-asset", (answer.result as JSONObject).optString("path"))
        assertEquals(1, preparations)
        assertEquals(0, bootstraps)
    }

    @Test fun adbPrepareRefreshesDirectRootHelperOnlyWhenCurrentBuildIsNotServing() = runTest {
        val cache = java.nio.file.Files.createTempDirectory("adb-prepare-refresh-").toFile()
        try {
            val events = mutableListOf<String>()
            var serving = false
            var failEnsure = false
            val asset = LocalAdbAsset({ cache }, { events += "stage-leased"; "helper-bytes".toByteArray() }) { file, mode ->
                java.nio.file.Files.setAttribute(file.toPath(), "unix:mode", mode)
            }
            val runtime = LocalAdbRuntime(
                backgroundScope, Endpoint(),
                prepare = { events += "stage-plain"; JSONObject().put("path", "staged-$serving-$failEnsure") },
                bootstrap = { false },
                dispatcher = StandardTestDispatcher(testScheduler),
                securityTransition = { it() },
                keepOff = { true },
                recoveryAsset = asset,
                beforePrepare = {
                    refreshDirectRootHelperBeforePrepare(
                        currentHelperServing = { events += "check"; serving },
                        ensureBundledHelper = {
                            events += "ensure"
                            if (failEnsure) throw IllegalStateException("root unavailable")
                        },
                    )
                },
            )
            runtime.session("granted", true); runCurrent()

            val stalePlain = runtime.request("adb.prepare", JSONObject(), { true })
            assertEquals("applied", stalePlain.outcome)
            assertEquals("staged-false-false", (stalePlain.result as JSONObject).getString("path"))
            assertEquals(listOf("check", "ensure", "stage-plain"), events)

            events.clear()
            val staleLeased = runtime.request("adb.prepare", JSONObject().put("leased", true), { true })
            assertEquals("applied", staleLeased.outcome)
            assertTrue((staleLeased.result as JSONObject).optString("path").contains("/adb-recovery/"))
            assertEquals(listOf("check", "ensure", "stage-leased"), events)

            events.clear(); serving = true
            val currentPlain = runtime.request("adb.prepare", JSONObject(), { true })
            assertEquals("applied", currentPlain.outcome)
            assertEquals(listOf("check", "stage-plain"), events)

            events.clear(); serving = false; failEnsure = true
            val fallbackPlain = runtime.request("adb.prepare", JSONObject(), { true })
            assertEquals("applied", fallbackPlain.outcome)
            assertEquals("staged-false-true", (fallbackPlain.result as JSONObject).getString("path"))
            assertEquals(listOf("check", "ensure", "stage-plain"), events)

            events.clear(); failEnsure = false
            val noAssetRuntime = LocalAdbRuntime(
                backgroundScope, Endpoint(), { JSONObject() }, { false },
                StandardTestDispatcher(testScheduler), { it() }, keepOff = { true },
                beforePrepare = { events += "unexpected" },
            )
            noAssetRuntime.session("granted", true); runCurrent()
            val refusedLeased = noAssetRuntime.request("adb.prepare", JSONObject().put("leased", true), { true })
            assertEquals("refused", refusedLeased.outcome)
            assertEquals("unknown_command", refusedLeased.code)
            assertTrue(events.isEmpty())
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test fun readyPreservesTheLegacyShapeUnlessBuildIdentityIsExplicitlyRequested() = runTest {
        val endpoint = Endpoint().apply { status = LocalAdbState(true, true, buildId = "0".repeat(64)) }
        val runtime = LocalAdbRuntime(backgroundScope, endpoint, { JSONObject() }, { false }, StandardTestDispatcher(testScheduler), { it() }, keepOff = { true })
        runtime.session("granted", true); runCurrent()
        val legacyKeys = setOf("ready", "managed", "recovery_hold", "security_unverified")
        for (args in listOf(JSONObject(), JSONObject().put("include_build_id", false))) {
            val reply = runtime.request("adb.ready", args, { true })
            assertEquals("applied", reply.outcome)
            val ready = reply.result as JSONObject
            assertEquals(legacyKeys, ready.keys().asSequence().toSet())
            assertTrue(ready.getBoolean("ready"))
            assertTrue(ready.getBoolean("managed"))
            assertTrue(ready.getBoolean("recovery_hold"))
        }
        for (args in listOf(JSONObject().put("include_build_id", "true"), JSONObject().put("include_build_id", 1), JSONObject().put("include_build_id", JSONObject.NULL), JSONObject().put("other", true), JSONObject().put("include_build_id", true).put("other", true))) {
            val reply = runtime.request("adb.ready", args, { true })
            assertEquals("refused", reply.outcome)
            assertEquals("invalid_value", reply.code)
            assertNull(reply.result)
        }
        val ready = runtime.request("adb.ready", JSONObject().put("include_build_id", true), { true }).result as JSONObject
        assertEquals(legacyKeys + "build_id", ready.keys().asSequence().toSet())
        assertEquals("0".repeat(64), ready.getString("build_id"))
        assertTrue(endpoint.effects.isEmpty())
    }

    @Test fun optedInReadyReportsNoBuildWhenNoDaemonIsAvailable() = runTest {
        val endpoint = Endpoint().apply { status = null }
        val runtime = LocalAdbRuntime(backgroundScope, endpoint, { JSONObject() }, { false }, StandardTestDispatcher(testScheduler), { it() }, keepOff = { true })
        runtime.session("granted", true); runCurrent()
        val legacy = runtime.request("adb.ready", JSONObject(), { true }).result as JSONObject
        assertFalse(legacy.has("build_id"))
        assertFalse(legacy.getBoolean("ready"))
        val ready = runtime.request("adb.ready", JSONObject().put("include_build_id", true), { true }).result as JSONObject
        assertFalse(ready.getBoolean("ready"))
        assertTrue(ready.has("build_id"))
        assertTrue(ready.isNull("build_id"))
        assertTrue(endpoint.effects.isEmpty())
    }

    @Test fun optedInReadyReportsBundledBuildAndUpgradeNeedForHelperOnlyPanels() = runTest {
        val bundled = io.panelassistant.android.BuildConfig.HELPER_BUILD_ID
        val oldBuild = "0".repeat(64)
        var daemonAvailable = true
        var daemonBuild: String? = "BUILDID $oldBuild"
        val daemon = object : io.panelassistant.android.platform.Daemon {
            override fun available() = daemonAvailable
            override fun send(cmd: String) = if (cmd == "BUILDID") daemonBuild else null
            override fun sendLong(cmd: String, timeoutMs: Long) = io.panelassistant.android.platform.DaemonLongResult.NotSubmitted
            override fun sendBytes(cmd: String) = null
        }
        val endpoint = Endpoint().apply { status = null }
        val runtime = LocalAdbRuntime(
            backgroundScope, endpoint, { JSONObject() }, { false },
            StandardTestDispatcher(testScheduler), { it() }, daemon = daemon, keepOff = { false },
        )
        runtime.session("granted", true); runCurrent()

        val probeArgs = JSONObject().put("include_build_id", true).put("include_bundled_build_id", true)
        // Pre-1.1 helper-only panel: no adb-recovery endpoint yet, live main helper has older build.
        val pre11 = runtime.request("adb.ready", probeArgs, { true }).result as JSONObject
        assertFalse(pre11.getBoolean("ready"))
        assertTrue(pre11.isNull("build_id"))
        assertEquals(bundled, pre11.getString("bundled_build_id"))
        assertTrue(pre11.getBoolean("helper_needs_upgrade"))

        // Without include_bundled_build_id, the reply omits the new fields.
        val compat = runtime.request("adb.ready", JSONObject().put("include_build_id", true), { true }).result as JSONObject
        assertFalse(compat.has("bundled_build_id"))
        assertFalse(compat.has("helper_needs_upgrade"))

        // Outdated 1.1+ helper-only panel: endpoint ready with old build, app bundles newer build.
        endpoint.status = LocalAdbState(managed = false, recoveryHold = false, buildId = oldBuild)
        val outdated11 = runtime.request("adb.ready", probeArgs, { true }).result as JSONObject
        assertTrue(outdated11.getBoolean("ready"))
        assertEquals(oldBuild, outdated11.getString("build_id"))
        assertEquals(bundled, outdated11.getString("bundled_build_id"))
        assertTrue(outdated11.getBoolean("helper_needs_upgrade"))

        // Current 1.1+ helper: endpoint ready with bundled build -> no upgrade needed.
        endpoint.status = LocalAdbState(managed = false, recoveryHold = false, buildId = bundled)
        val current = runtime.request("adb.ready", probeArgs, { true }).result as JSONObject
        assertTrue(current.getBoolean("ready"))
        assertEquals(bundled, current.getString("build_id"))
        assertEquals(bundled, current.getString("bundled_build_id"))
        assertFalse(current.getBoolean("helper_needs_upgrade"))

        // Rootless / absent helper: no endpoint, daemon unavailable -> no upgrade needed.
        endpoint.status = null
        daemonAvailable = false
        daemonBuild = null
        val absent = runtime.request("adb.ready", probeArgs, { true }).result as JSONObject
        assertFalse(absent.getBoolean("ready"))
        assertEquals(bundled, absent.getString("bundled_build_id"))
        assertFalse(absent.getBoolean("helper_needs_upgrade"))
    }

    @Test fun realBuildMismatchPreservesKeepOffIntentWithoutWeakeningAdmission() = runTest {
        val bundled = io.panelassistant.android.BuildConfig.HELPER_BUILD_ID
        val wire = io.panelassistant.android.util.MainRecoveryWireFixture().apply {
            build = "BUILDID ${"0".repeat(64)}"
        }
        val daemon = object : io.panelassistant.android.platform.Daemon by wire.client {
            override fun available(): Boolean = !wire.missing
            override fun send(cmd: String): String? = if (!wire.missing && cmd == "BUILDID") wire.build else null
        }
        var keep = true
        val runtime = LocalAdbRuntime(
            backgroundScope, RootLocalAdbEndpoint(wire.client), { JSONObject() }, { false },
            StandardTestDispatcher(testScheduler), { it() }, daemon = daemon, keepOff = { keep },
        )
        runtime.session("granted", true); runCurrent()
        wire.commands.clear()

        val probeArgs = JSONObject().put("include_build_id", true).put("include_bundled_build_id", true)
        val keptOff = runtime.request("adb.ready", probeArgs, { true }).result as JSONObject
        assertFalse("HelperClient still rejects mismatched build before STATUS", keptOff.getBoolean("ready"))
        assertTrue(wire.commands.none { it.second == "STATUS" })
        assertTrue("opt-in upgrade probe preserves Keep ADB off intent", keptOff.getBoolean("managed"))
        assertTrue(keptOff.getBoolean("helper_needs_upgrade"))
        assertEquals(bundled, keptOff.getString("bundled_build_id"))

        // Legacy probe without include_bundled_build_id retains pure owner-state semantics.
        val legacy = runtime.request("adb.ready", JSONObject().put("include_build_id", true), { true }).result as JSONObject
        assertFalse(legacy.getBoolean("ready"))
        assertFalse(legacy.getBoolean("managed"))

        // Unprotected mismatched helper stays unmanaged so PA converges it.
        keep = false
        val unmanaged = runtime.request("adb.ready", probeArgs, { true }).result as JSONObject
        assertFalse(unmanaged.getBoolean("ready"))
        assertFalse(unmanaged.getBoolean("managed"))
        assertTrue(unmanaged.getBoolean("helper_needs_upgrade"))

        // Missing owner after reboot is not masked by Keep ADB off.
        keep = true
        wire.missing = true
        val missing = runtime.request("adb.ready", probeArgs, { true }).result as JSONObject
        assertFalse(missing.getBoolean("ready"))
        assertFalse(missing.getBoolean("managed"))
        assertFalse(missing.getBoolean("helper_needs_upgrade"))
    }

    @Test fun theCompletedMigrationDoesNotGiveBackAnotherLease() = runTest {
        val endpoint = Endpoint().apply { status = LocalAdbState(true, false) }
        var due = true
        var keep = false
        val runtime = LocalAdbRuntime(backgroundScope, endpoint, { JSONObject() }, { false }, StandardTestDispatcher(testScheduler), { it() },
            keepOff = { keep }, migrationDue = { due }, migrationComplete = { due = false })
        runtime.session("first-after-update", true); runCurrent()
        assertEquals("the lease an earlier version armed is given back once", listOf("recover"), endpoint.effects)
        keep = true
        runtime.session("keep-adb-off", true); runCurrent()
        assertEquals(listOf("recover", "arm"), endpoint.effects)
        keep = false
        runtime.session("later", true); runCurrent()
        advanceTimeBy(95_000); runCurrent()
        assertEquals("no later session or renewal ends it", 1, endpoint.effects.count { it == "recover" })
        assertEquals(LocalAdbState(true, false), endpoint.status)
    }

    @Test fun capabilityRollbackKeepsTheOwnersKeepAdbOffLeaseAndRenewsIt() = runTest {
        val endpoint = Endpoint()
        val runtime = LocalAdbRuntime(backgroundScope, endpoint, { JSONObject() }, { false }, StandardTestDispatcher(testScheduler), { it() }, keepOff = { true })
        runtime.session("new-pa", true); runCurrent()
        assertEquals(listOf("arm"), endpoint.effects)
        runtime.session("old-pa", false); runCurrent()
        assertEquals("the owner chose Keep ADB off, not Panel Assistant", listOf("arm"), endpoint.effects)
        advanceTimeBy(30_001); runCurrent()
        assertEquals(listOf("arm", "beat"), endpoint.effects)
        assertEquals(LocalAdbState(true, false), endpoint.status)
    }

    @Test fun capabilityRollbackWithoutKeepAdbOffReopensInsteadOfRenewing() = runTest {
        val endpoint = Endpoint()
        var keepOff = true
        val runtime = LocalAdbRuntime(backgroundScope, endpoint, { JSONObject() }, { false }, StandardTestDispatcher(testScheduler), { it() }, keepOff = { keepOff })
        runtime.session("new-pa", true); runCurrent()
        assertEquals(listOf("arm"), endpoint.effects)
        keepOff = false
        runtime.session("old-pa", false); runCurrent()
        assertEquals(listOf("arm", "recover"), endpoint.effects)
        assertEquals(LocalAdbState(false, true), endpoint.status)
    }

    @Test fun capabilityRollbackKeepsMonitoringWithoutGrantingMaintenance() = runTest {
        val endpoint = Endpoint()
        var bootstrap = 0
        val runtime = LocalAdbRuntime(backgroundScope, endpoint, { JSONObject() }, { bootstrap++; false }, StandardTestDispatcher(testScheduler), { it() }, keepOff = { true })
        runtime.session("initial-old-pa", false); runCurrent()
        assertTrue(endpoint.effects.isEmpty())
        assertEquals(0, bootstrap)
        runtime.session("compatible", true); runCurrent()
        runtime.session("old-pa", false); runCurrent()
        assertEquals(listOf("arm"), endpoint.effects)
        advanceTimeBy(30_001); runCurrent()
        assertEquals(listOf("arm", "beat"), endpoint.effects)
        assertEquals(0, bootstrap)
        val reply = runtime.request("adb.shell", JSONObject().put("command", "id").put("timeout_ms", 1000), { true })
        assertEquals("expired", reply.code)
        assertTrue(endpoint.effects.none { it.startsWith("shell") || it == "recover" })
    }

    @Test fun anUnresponsiveUiStopsRenewalEvenWhileTheProcessAndSessionRemainAlive() = runTest {
        val endpoint = Endpoint()
        var uiHealthy = true
        val runtime = LocalAdbRuntime(backgroundScope, endpoint, { JSONObject() }, { false }, StandardTestDispatcher(testScheduler), { it() }, healthy = { uiHealthy }, keepOff = { true })
        runtime.session("pa", true); runCurrent()
        assertEquals(listOf("arm"), endpoint.effects)
        uiHealthy = false
        advanceTimeBy(30_001); runCurrent()
        assertEquals(listOf("arm"), endpoint.effects)
        assertNotNull(endpoint.state())
        uiHealthy = true
        advanceTimeBy(30_000); runCurrent()
        assertEquals(listOf("arm", "beat"), endpoint.effects)
    }

    @Test fun aLostDaemonIsBootstrappedAndRearmedWithoutLosingTheHeartbeatTaskOnATransientFailure() = runTest {
        val endpoint = Endpoint()
        var bootstraps = 0
        val runtime = LocalAdbRuntime(backgroundScope, endpoint, { JSONObject() }, {
            bootstraps++
            if (bootstraps == 1) error("temporary bootstrap failure")
            endpoint.status = LocalAdbState(false, false)
            true
        }, StandardTestDispatcher(testScheduler), { it() }, keepOff = { true })
        runtime.session("pa", true); runCurrent()
        endpoint.status = null
        advanceTimeBy(30_001); runCurrent()
        assertEquals(1, bootstraps)
        assertEquals(listOf("arm"), endpoint.effects)
        advanceTimeBy(30_000); runCurrent()
        assertEquals(2, bootstraps)
        assertEquals(listOf("arm", "arm"), endpoint.effects)
    }

    @Test fun expiredFinalAdmissionNeverExecutesOrRetriesTheScript() = runTest {
        val endpoint = Endpoint()
        val runtime = LocalAdbRuntime(backgroundScope, endpoint, { JSONObject() }, { false }, StandardTestDispatcher(testScheduler), { it() }, keepOff = { true })
        runtime.session("pa", true); runCurrent(); endpoint.effects.clear()
        var checks = 0
        val result = runtime.request("adb.shell", JSONObject().put("command", "printf hello").put("timeout_ms", 1000), admit = { ++checks == 1 })
        assertEquals("refused", result.outcome)
        assertEquals("expired", result.code)
        assertEquals(2, checks)
        assertTrue(endpoint.effects.isEmpty())
    }

    @Test fun shellPreservesNonzeroStatusAndExecutesExactlyOnce() = runTest {
        val endpoint = Endpoint()
        val runtime = LocalAdbRuntime(backgroundScope, endpoint, { JSONObject() }, { false }, StandardTestDispatcher(testScheduler), { it() }, keepOff = { true })
        runtime.session("pa", true); runCurrent(); endpoint.effects.clear()
        val result = runtime.request("adb.shell", JSONObject().put("command", "printf ok; exit 7").put("timeout_ms", 800), admit = { true })
        assertEquals("applied", result.outcome)
        assertEquals(7, (result.result as JSONObject).getInt("exit_code"))
        assertEquals(listOf("shell printf ok; exit 7 800"), endpoint.effects)
    }

    @Test fun aQueuedShellExpiresIfTheSessionChangesBeforeSubmission() = replaceSessionWhileQueued("adb.shell")
    @Test fun queuedRecoveryExpiresIfTheSessionChangesBeforeSubmission() = replaceSessionWhileQueued("adb.recover")

    private fun replaceSessionWhileQueued(op: String) = runTest {
        val endpoint = Endpoint()
        val runtime = LocalAdbRuntime(backgroundScope, endpoint, { JSONObject() }, { false },
            StandardTestDispatcher(testScheduler), { it() })
        runtime.session("pa", true); runCurrent(); endpoint.effects.clear()
        val answer = async(UnconfinedTestDispatcher(testScheduler)) { runtime.request(op, maintenanceArgs(op), { true }) }
        assertFalse(answer.isCompleted)
        runtime.session("replacement", true)
        runCurrent()
        assertEquals("expired", answer.await().code)
        assertTrue(endpoint.effects.isEmpty())
    }

    @Test fun aShellWaitingForTheShellQueueRechecksAdmission() = revokeAdmissionWhileWaiting("adb.shell")
    @Test fun recoveryWaitingForTheEffectsQueueRechecksAdmission() = revokeAdmissionWhileWaiting("adb.recover")

    private fun revokeAdmissionWhileWaiting(op: String) = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val queued = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        val dispatcher = object : CoroutineDispatcher() {
            @Volatile var afterDispatch: (() -> Unit)? = null
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                executor.execute { block.run(); afterDispatch?.invoke() }
            }
        }
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        var blockReady = false
        val endpoint = object : Endpoint() {
            override fun state(): LocalAdbState? {
                if (blockReady) { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
                return super.state()
            }
            override fun shell(command: ByteArray, timeoutMs: Int, submit: (() -> Unit) -> Boolean): JSONObject? {
                val result = super.shell(command, timeoutMs, submit)
                if (result != null && String(command) == "first") { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
                return result
            }
        }
        val runtime = LocalAdbRuntime(scope, endpoint, { JSONObject() }, { false }, dispatcher, { it() }, keepOff = { true })
        try {
            runtime.session("pa", true)
            val initial = async { runtime.request("adb.ready", JSONObject(), { true }) }
            initial.await(); endpoint.effects.clear()
            blockReady = op == "adb.recover"
            val first = async(start = CoroutineStart.UNDISPATCHED) {
                runtime.request(if (blockReady) "adb.ready" else "adb.shell",
                    if (blockReady) JSONObject() else maintenanceArgs("adb.shell", "first"), { true })
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            dispatcher.afterDispatch = { queued.countDown() }
            val admitted = java.util.concurrent.atomic.AtomicBoolean(true)
            val second = async(start = CoroutineStart.UNDISPATCHED) { runtime.request(op, maintenanceArgs(op), admitted::get) }
            assertTrue(queued.await(5, TimeUnit.SECONDS))
            admitted.set(false)
            release.countDown(); first.await()
            assertEquals("expired", second.await().code)
            assertTrue(endpoint.effects.none { it == "recover" || it.startsWith("shell id ") })
        } finally {
            release.countDown(); scope.cancel(); executor.shutdownNow()
        }
    }

    private fun maintenanceArgs(op: String, command: String = "id") =
        if (op == "adb.shell") JSONObject().put("command", command).put("timeout_ms", 1000) else JSONObject()

    @Test fun aClosedManagementCarrierCannotSubmitItsPreparedShell() = runTest {
        lateinit var requests: PanelAssistantManagementRequests
        val endpoint = object : Endpoint() {
            override fun shell(command: ByteArray, timeoutMs: Int, submit: (() -> Unit) -> Boolean): JSONObject? {
                requests.close()
                return super.shell(command, timeoutMs, submit)
            }
        }
        val runtime = LocalAdbRuntime(backgroundScope, endpoint, { JSONObject() }, { false },
            StandardTestDispatcher(testScheduler), { it() }, keepOff = { true })
        runtime.session("pa", true); runCurrent(); endpoint.effects.clear()
        requests = PanelAssistantManagementRequests(backgroundScope,
            PanelAssistantManagement.of({ error("snapshot") }, { _, _ -> null }, localAdb = runtime),
            PanelAssistantSession(5, "pa", listOf("management", "local_adb"), "1"), { testScheduler.currentTime })
        requests.onRequest(PanelAssistantSessionEvent.Manage("id", "pa", "adb.shell", null, 1000, maintenanceArgs("adb.shell")))
        runCurrent()
        assertTrue(endpoint.effects.isEmpty())
    }

    @Test fun submissionSerializesDebugMutationSessionAndCloseWithoutBlockingRecoveryOrHeartbeat() = runTest {
        val writing = CountDownLatch(1)
        val allowWrite = CountDownLatch(1)
        val reading = CountDownLatch(1)
        val allowReply = CountDownLatch(1)
        val initialReady = CountDownLatch(1)
        val replacementReady = CountDownLatch(1)
        val beat = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        val armed = java.util.concurrent.atomic.AtomicInteger()
        val timer = StandardTestDispatcher(testScheduler)
        val dispatcher = object : CoroutineDispatcher(), Delay {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                executor.execute {
                    block.run()
                    if (armed.get() >= 1) initialReady.countDown()
                    if (armed.get() >= 2) replacementReady.countDown()
                }
            }
            override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) =
                (timer as Delay).scheduleResumeAfterDelay(timeMillis, continuation)
        }
        val endpoint = object : Endpoint() {
            override fun arm(nonce: String): Boolean = super.arm(nonce).also { armed.incrementAndGet() }
            override fun beat(nonce: String): Boolean = super.beat(nonce).also { beat.countDown() }
            override fun shell(command: ByteArray, timeoutMs: Int, submit: (() -> Unit) -> Boolean): JSONObject? {
                val result = super.shell(command, timeoutMs) { write ->
                    submit { writing.countDown(); check(allowWrite.await(10, TimeUnit.SECONDS)); write() }
                }
                if (result != null) { reading.countDown(); check(allowReply.await(10, TimeUnit.SECONDS)) }
                return result
            }
        }
        val runtimeScope = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext[kotlinx.coroutines.Job]) + dispatcher)
        val runtime = LocalAdbRuntime(runtimeScope, endpoint, { JSONObject() }, { false }, dispatcher, { it() }, keepOff = { true })
        val requests = PanelAssistantManagementRequests(backgroundScope,
            PanelAssistantManagement.of({ error("snapshot") }, { _, _ -> null }, localAdb = runtime),
            PanelAssistantSession(5, "pa", listOf("management", "local_adb"), "1"), { testScheduler.currentTime })
        val attempts = CountDownLatch(3)
        val published = CountDownLatch(3)
        val threads = mutableListOf<Thread>()
        try {
            runtime.session("pa", true); assertTrue(initialReady.await(5, TimeUnit.SECONDS))
            requests.onRequest(PanelAssistantSessionEvent.Manage("long", "pa", "adb.shell", null, 1000, maintenanceArgs("adb.shell")))
            runCurrent(); assertTrue(writing.await(5, TimeUnit.SECONDS))
            for (action in listOf<() -> Unit>(
                { io.panelassistant.android.control.RemoteDebugSecurityTransitionGate.mutate { Unit } },
                { runtime.session("replacement", true) },
                requests::close,
            )) threads += Thread { attempts.countDown(); action(); published.countDown() }.also { it.start() }
            assertTrue(attempts.await(5, TimeUnit.SECONDS))
            assertFalse(published.await(100, TimeUnit.MILLISECONDS))
            assertEquals("no authority change can cross an admitted write", 3L, published.count)
            allowWrite.countDown(); assertTrue(reading.await(5, TimeUnit.SECONDS))
            assertTrue("all authority changes finish while the reply is blocked", published.await(5, TimeUnit.SECONDS))
            assertTrue(replacementReady.await(5, TimeUnit.SECONDS))
            advanceTimeBy(30_001); runCurrent()
            assertTrue("healthy replacement session renews during the long reply", beat.await(5, TimeUnit.SECONDS))
            val recovery = async(UnconfinedTestDispatcher(testScheduler)) { runtime.request("adb.recover", JSONObject(), { true }) }
            assertEquals("applied", recovery.await().outcome)
            assertTrue(endpoint.effects.contains("recover"))
            assertEquals(1, endpoint.effects.count { it.startsWith("shell") })
        } finally {
            allowWrite.countDown(); allowReply.countDown(); requests.close()
            threads.forEach { it.join(1000) }
            runtimeScope.cancel()
            executor.shutdown()
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) executor.shutdownNow()
        }
    }

    @Test fun nativeManagementRejectsReplaysAndBrowserOriginsBeforeThePrivilegedDoor() = runTest {
        val calls = mutableListOf<String>()
        val local = object : PanelAssistantLocalAdb {
            override fun session(token: String, granted: Boolean) = Unit
            override suspend fun request(op: String, args: JSONObject, admit: () -> Boolean): PanelAssistantManageReply {
                check(admit()); calls += op
                return PanelAssistantManageReply("applied", null, JSONObject().put("exit_code", 0))
            }
        }
        val management = PanelAssistantManagement.of({ error("snapshot") }, { _, _ -> null }, localAdb = local)
        val requests = PanelAssistantManagementRequests(backgroundScope, management, PanelAssistantSession(5, "current", listOf("management", "local_adb"), "1"), { testScheduler.currentTime })
        fun event(id: String, token: String = "current", origin: PanelAssistantRelayOrigin? = null) = PanelAssistantSessionEvent.Manage(id, token, "adb.shell", null, 1000, JSONObject().put("command", "id").put("timeout_ms", 100), origin)
        requests.onRequest(event("stale", "previous"))
        requests.onRequest(event("browser", origin = PanelAssistantRelayOrigin("admin", "browser")))
        requests.onRequest(event("one")); runCurrent()
        requests.onRequest(event("one")); runCurrent()
        assertEquals(listOf("adb.shell"), calls)
        val refused = JSONObject(requireNotNull(requests.next(1)))
        assertEquals("browser", refused.getString("command_id"))
        assertEquals("refused", refused.getString("outcome"))
        assertEquals("applied", JSONObject(requireNotNull(requests.next(2))).getString("outcome"))
        assertEquals("applied", JSONObject(requireNotNull(requests.next(3))).getString("outcome"))
        requests.close()
        val ungranted = PanelAssistantManagementRequests(backgroundScope, management,
            PanelAssistantSession(5, "current", listOf("management"), "1"), { testScheduler.currentTime })
        ungranted.onRequest(event("ungranted")); runCurrent()
        assertEquals("refused", JSONObject(requireNotNull(ungranted.next(4))).getString("outcome"))
        assertEquals(listOf("adb.shell"), calls)
        ungranted.close()
    }

    private fun commandArgs(verb: String, vararg args: String) =
        JSONObject().put("verb", verb).put("args", org.json.JSONArray(args.toList()))

    @Test fun aTypedCommandRefusesAnythingOutsideItsGrammarWithoutReachingTheHelper() = runTest {
        val endpoint = Endpoint()
        val runtime = LocalAdbRuntime(backgroundScope, endpoint, { JSONObject() }, { false }, StandardTestDispatcher(testScheduler), { it() }, keepOff = { true })
        runtime.session("pa", true); runCurrent(); endpoint.effects.clear()
        val invalid = listOf(
            JSONObject(),
            JSONObject().put("verb", "PA_REPAIR"),
            JSONObject().put("args", org.json.JSONArray()),
            commandArgs("SHELL"),
            commandArgs("PA_REMOVE"),
            commandArgs("pa_identity"),
            JSONObject().put("verb", 7).put("args", org.json.JSONArray()),
            commandArgs("PA_REPAIR", "1", "0").put("timeout_ms", 1000),
            JSONObject().put("verb", "PA_REPAIR").put("args", "1 0"),
            JSONObject().put("verb", "PA_REPAIR").put("args", org.json.JSONArray().put(1).put("0")),
            commandArgs("PA_REPAIR", "1", "0", "x", "y"),
            commandArgs("PA_HANDBACK", "component", "a b/c"),
            commandArgs("PA_HANDBACK", "component", ""),
            commandArgs("PA_HANDBACK", "component", "a\nb"),
            commandArgs("PA_HANDBACK", "component", "café/x"),
            commandArgs("PA_HANDBACK", "component", "a".repeat(160)),
            commandArgs("PA_HANDBACK", "a".repeat(80), "b".repeat(80)),
        )
        invalid.forEach { args ->
            val reply = runtime.request("adb.cmd", args, { true })
            assertEquals(args.toString(), "refused", reply.outcome)
            assertEquals(args.toString(), "invalid_value", reply.code)
        }
        assertTrue(endpoint.effects.isEmpty())
        val longest = runtime.request("adb.cmd", commandArgs("PA_HANDBACK", "component", "a".repeat(159 - "PA_HANDBACK component ".length)), { true })
        assertEquals("applied", longest.outcome)
    }

    @Test fun anAdmittedSessionRunsATypedCommandAndReturnsItsFields() = runTest {
        val endpoint = Endpoint()
        val runtime = LocalAdbRuntime(backgroundScope, endpoint, { JSONObject() }, { false }, StandardTestDispatcher(testScheduler), { it() }, keepOff = { true })
        runtime.session("pa", true); runCurrent(); endpoint.effects.clear()
        val reply = runtime.request("adb.cmd", commandArgs("PA_REPAIR", "1", "0"), { true })
        assertEquals("applied", reply.outcome)
        val result = reply.result as JSONObject
        assertTrue(result.getBoolean("ok"))
        assertEquals("NSPanel", result.getJSONObject("fields").getString("model"))
        assertEquals("1", result.getJSONObject("fields").getString("accessibility"))
        assertEquals(listOf("cmd PA_REPAIR 1 0"), endpoint.effects)
    }

    @Test fun handbackAndRestoreTriggerLaunchOptionsCleanupOnlyWhenConfirmed() = runTest {
        val endpoint = Endpoint()
        var cleanups = 0
        var cleanupSucceeds = true
        val runtime = LocalAdbRuntime(
            backgroundScope, endpoint, { JSONObject() }, { false }, StandardTestDispatcher(testScheduler),
            { it() }, keepOff = { true }, onHandbackOrRestore = { cleanups++; cleanupSucceeds },
        )
        runtime.session("pa", true); runCurrent()
        assertEquals("applied", runtime.request("adb.cmd", commandArgs("PA_REPAIR", "1", "0"), { true }).outcome)
        assertEquals(0, cleanups)

        endpoint.commandReply = LocalAdbCommandReply.Refused("home-unsafe")
        assertEquals("refused", runtime.request("adb.cmd", commandArgs("PA_HANDBACK", "vendor"), { true }).outcome)
        assertEquals(0, cleanups)

        // Failed handback (handed=0) and failed/no-op restore (unrestored/none) must not clear flags.
        endpoint.commandReply = LocalAdbCommandReply.Fields(mapOf("handed" to "0"))
        assertEquals("applied", runtime.request("adb.cmd", commandArgs("PA_HANDBACK", "vendor"), { true }).outcome)
        assertEquals(0, cleanups)

        endpoint.commandReply = LocalAdbCommandReply.Fields(mapOf("result" to "unrestored"))
        assertEquals("applied", runtime.request("adb.cmd", commandArgs("PA_RESTORE", "vendor"), { true }).outcome)
        assertEquals(0, cleanups)

        endpoint.commandReply = LocalAdbCommandReply.Fields(mapOf("result" to "none"))
        assertEquals("applied", runtime.request("adb.cmd", commandArgs("PA_RESTORE", "display"), { true }).outcome)
        assertEquals(0, cleanups)

        // Confirmed handback (handed=1) and confirmed restore (result=restored) clear managed flags.
        endpoint.commandReply = LocalAdbCommandReply.Fields(mapOf("handed" to "1"))
        assertEquals("applied", runtime.request("adb.cmd", commandArgs("PA_HANDBACK", "vendor"), { true }).outcome)
        assertEquals(1, cleanups)

        endpoint.commandReply = LocalAdbCommandReply.Fields(mapOf("result" to "restored"))
        assertEquals("applied", runtime.request("adb.cmd", commandArgs("PA_RESTORE", "vendor"), { true }).outcome)
        assertEquals(2, cleanups)

        // Failed cleanup after confirmed handback/restore must surface failure before uninstall.
        cleanupSucceeds = false
        endpoint.commandReply = LocalAdbCommandReply.Fields(mapOf("handed" to "1"))
        val failedHandback = runtime.request("adb.cmd", commandArgs("PA_HANDBACK", "vendor"), { true })
        assertEquals("failed", failedHandback.outcome)
        assertEquals("failed", failedHandback.code)
        assertEquals("webview_launch_options_unrestored", (failedHandback.result as JSONObject).getString("code"))
        assertEquals(3, cleanups)
    }

    @Test fun aHelperRefusalCarriesItsCodeAndBusyIsARetryableFailure() = runTest {
        val endpoint = Endpoint()
        val runtime = LocalAdbRuntime(backgroundScope, endpoint, { JSONObject() }, { false }, StandardTestDispatcher(testScheduler), { it() }, keepOff = { true })
        runtime.session("pa", true); runCurrent()
        endpoint.commandReply = LocalAdbCommandReply.Refused("home-unsafe")
        val refused = runtime.request("adb.cmd", commandArgs("PA_HANDBACK", "vendor"), { true })
        assertEquals("refused", refused.outcome)
        assertEquals("failed", refused.code)
        assertEquals("home-unsafe", (refused.result as JSONObject).getString("code"))
        listOf(LocalAdbCommandReply.Busy, LocalAdbCommandReply.Refused("busy")).forEach {
            endpoint.commandReply = it
            val busy = runtime.request("adb.cmd", commandArgs("PA_HOME", "1", "repair"), { true })
            assertEquals("failed", busy.outcome)
            assertEquals("failed", busy.code)
            assertEquals("busy", (busy.result as JSONObject).getString("code"))
        }
    }

    @Test fun shellValidationIsUnchangedByTypedCommands() = runTest {
        val endpoint = Endpoint()
        val runtime = LocalAdbRuntime(backgroundScope, endpoint, { JSONObject() }, { false }, StandardTestDispatcher(testScheduler), { it() }, keepOff = { true })
        runtime.session("pa", true); runCurrent(); endpoint.effects.clear()
        listOf(
            JSONObject().put("timeout_ms", 100),
            JSONObject().put("command", "").put("timeout_ms", 100),
            JSONObject().put("command", "id"),
            JSONObject().put("command", "id").put("timeout_ms", 0),
            JSONObject().put("command", "id").put("timeout_ms", 180_001),
            JSONObject().put("command", "a".repeat(65_537)).put("timeout_ms", 100),
            JSONObject().put("command", "a\u0000b").put("timeout_ms", 100),
            commandArgs("PA_IDENTITY"),
        ).forEach { assertEquals(it.toString().take(80), "invalid_value", runtime.request("adb.shell", it, { true }).code) }
        assertTrue(endpoint.effects.isEmpty())
        assertEquals("applied", runtime.request("adb.shell", JSONObject().put("command", "id").put("timeout_ms", 180_000).put("verb", "PA_IDENTITY"), { true }).outcome)
        assertEquals(listOf("shell id 180000"), endpoint.effects)
    }

    @Test fun theRootEndpointSendsTheTypedHeaderWithNoPayloadAndParsesTheBody() {
        val sent = mutableListOf<Triple<String, Int, Int>>()
        var reply = "OK 19\nmodel=X\nsu=present\n".toByteArray()
        val daemon = object : io.panelassistant.android.platform.Daemon {
            override fun available() = true
            override fun send(cmd: String): String? = null
            override fun sendLong(cmd: String, timeoutMs: Long) = io.panelassistant.android.platform.DaemonLongResult.NotSubmitted
            override fun sendBytes(cmd: String): ByteArray? = null
            override fun adbRecoveryExchange(header: String, payload: ByteArray, timeoutMs: Int, submit: (() -> Unit) -> Boolean): ByteArray? {
                if (!submit { sent += Triple(header, payload.size, timeoutMs) }) return null
                return reply
            }
        }
        val endpoint = RootLocalAdbEndpoint(daemon)
        assertEquals(LocalAdbCommandReply.Fields(mapOf("model" to "X", "su" to "present")), endpoint.command("PA_HOME", listOf("1", "repair")) { it(); true })
        assertEquals("PA_HOME 1 repair", sent.single().first)
        assertEquals(0, sent.single().second)
        assertEquals(65_000, sent.single().third)
        reply = "ERR home-unsafe\n".toByteArray()
        assertEquals(LocalAdbCommandReply.Refused("home-unsafe"), endpoint.command("PA_IDENTITY", emptyList()) { it(); true })
        assertEquals("PA_IDENTITY", sent.last().first)
        reply = "BUSY\n".toByteArray()
        assertEquals(LocalAdbCommandReply.Busy, endpoint.command("PA_ADMIN", emptyList()) { it(); true })
        assertNull(endpoint.command("PA_ADMIN", emptyList()) { false })
        listOf("OK 6\nmodel\n", "OK 16\nmodel=X\nmodel=Y\n", "OK 3\na=b", "OK 6\na=b=c\n", "OK 5\n=b\nc\n", "RESULT 0 0 0 0\n", "ERR Bad\n").forEach { bad ->
            reply = bad.toByteArray()
            assertThrows(bad, IllegalStateException::class.java) { endpoint.command("PA_ADMIN", emptyList()) { it(); true } }
        }
    }

    /** The helper answers every typed PA verb within the budget the app waits on, leaving the 5 s read slack intact. */
    @Test fun theHelperAnswersEveryPaVerbWithinTheAppsBudget() {
        val source = listOf(java.io.File("../helper/src/pa_commands.c"), java.io.File("helper/src/pa_commands.c"))
            .first { it.isFile }.readText()
        val macros = Regex("""#define (PA_[A-Z_]+_TIMEOUT_MS) (\d+)U""").findAll(source)
            .associate { it.groupValues[1] to it.groupValues[2].toInt() }
        val verbs = mapOf(
            "PA_IDENTITY" to "cmd_pa_identity",
            "PA_REPAIR" to "cmd_pa_repair",
            "PA_HOME" to "cmd_pa_home",
            "PA_ADMIN" to "cmd_pa_admin",
            "PA_VENDOR" to "cmd_pa_vendor",
            "PA_RESTORE" to "cmd_pa_restore",
            "PA_OBSERVE" to "cmd_pa_observe",
            "PA_HANDBACK" to "cmd_pa_handback",
        )
        assertEquals(LocalAdbRuntime.TYPED_COMMAND_TIMEOUT_MS.keys, verbs.keys)
        for ((verb, handler) in verbs) {
            val body = source.substringAfter("void $handler(").substringBefore("\n}")
            val macro = Regex("""pa_begin\(ctx, (PA_[A-Z_]+_TIMEOUT_MS)\)""").find(body)?.groupValues?.get(1)
            assertNotNull("$verb handler $handler must pass a PA_*_TIMEOUT_MS macro to pa_begin", macro)
            val helperBudget = macros[macro]
            assertNotNull("macro $macro must be defined in pa_commands.c", helperBudget)
            val appBudget = LocalAdbRuntime.TYPED_COMMAND_TIMEOUT_MS.getValue(verb)
            assertTrue(
                "$verb helper budget ($macro=$helperBudget ms) must not exceed app budget ($appBudget ms)",
                helperBudget!! <= appBudget,
            )
        }
    }
}
