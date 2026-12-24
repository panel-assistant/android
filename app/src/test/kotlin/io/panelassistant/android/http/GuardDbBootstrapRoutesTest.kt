package io.panelassistant.android.http

import io.panelassistant.android.platform.DaemonLongResult
import io.panelassistant.android.platform.DaemonStreamResult
import io.panelassistant.android.control.RemoteDebugAuthorityResult
import io.panelassistant.android.control.RemoteDebugSecurityTransitionGate
import io.panelassistant.android.security.ApprovalBroker
import io.panelassistant.android.security.LocalApprovalBroker
import io.panelassistant.android.storage.ProcessStartBoundary
import io.panelassistant.android.storage.appOwnedDisposableFileRules
import io.panelassistant.android.storage.DisposableSweepResult
import io.panelassistant.android.storage.DisposableFileRule
import io.panelassistant.android.storage.DisposableFileSweeper
import io.panelassistant.android.storage.DISPOSABLE_ORPHAN_MINIMUM_AGE_MS
import io.panelassistant.android.util.GuardDbAppStaging
import io.panelassistant.android.util.AppInstaller
import io.panelassistant.android.util.GuardDbCandidateInspection
import io.panelassistant.android.util.GuardDbMaintenanceClient
import io.panelassistant.android.util.GuardDbMaintenanceTransport
import io.panelassistant.android.util.GuardDbMaintenanceProtocol
import io.panelassistant.android.util.GuardDbSentinelStore
import io.panelassistant.android.util.GuardDbSettingsAuthority
import io.panelassistant.android.util.InstallProgress
import io.ktor.client.request.header
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.plugins.mutableOriginConnectionPoint
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GuardDbBootstrapRoutesTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun `approved first ARM persists intent and hands off once with mutation fence held`() = testApplication {
        val fixture = armFixture()
        val session = "1".repeat(64)
        val events = mutableListOf<String>()
        val handedOff = kotlinx.coroutines.CompletableDeferred<Unit>()
        val previousAdmission = io.panelassistant.android.util.GuardDbProcessAdmission.current()
        assertTrue(io.panelassistant.android.util.GuardDbProcessAdmission.ordinaryMutationsAllowed())
        val dependencies = fixture.dependencies().copy(
            commitSentinel = { _, intent ->
                assertTrue(fixture.sentinel.write(intent))
                events += "intent"
                GuardDbSentinelCommit.Committed(
                    fixture.sentinel.load() as io.panelassistant.android.util.GuardDbSentinelLoad.Valid,
                )
            },
            prepare = { manifest, registerShutdown ->
                assertEquals(session, manifest.session)
                assertTrue(!io.panelassistant.android.util.GuardDbProcessAdmission.ordinaryMutationsAllowed())
                assertTrue(InstallProgress.running)
                events += "prepare"
                registerShutdown {
                    events += "shutdown"
                    assertTrue(InstallProgress.running)
                    assertTrue(!io.panelassistant.android.util.GuardDbProcessAdmission.ordinaryMutationsAllowed())
                    assertTrue(InstallProgress.start("crossing mutation") == null)
                    handedOff.complete(Unit)
                }
                true
            },
        )
        installRoutes(dependencies)
        try {
            assertEquals(HttpStatusCode.Accepted, postArm(session, MIN_OVERALL_BUDGET_MS, DIRECT_PEER).status)
            assertTrue(events.isEmpty())
            assertTrue(fixture.broker.approve(fixture.broker.pending().single().id))
            val response = postArm(session, MIN_OVERALL_BUDGET_MS, DIRECT_PEER)
            assertEquals(HttpStatusCode.Accepted, response.status)
            val receipt = JSONObject(response.bodyAsText())
            assertEquals("preparing-clean-proof", receipt.getString("state"))
            assertEquals("approve-arm-commit-after-shutdown", receipt.getString("settlement"))
            assertEquals(session, receipt.getString("session"))
            assertTrue(receipt.getBoolean("same_boot_only"))
            kotlinx.coroutines.withTimeout(1_000L) { handedOff.await() }
            assertEquals(listOf("intent", "prepare", "shutdown"), events)
            val durable = fixture.sentinel.load() as io.panelassistant.android.util.GuardDbSentinelLoad.Valid
            assertEquals(session, durable.sentinel.session)
            assertEquals(io.panelassistant.android.util.GuardDbSentinelState.INTENT, durable.sentinel.state)
            assertTrue(InstallProgress.running)
        } finally {
            // Production exits this process. Release its retained singleton ticket only for fixture isolation.
            val active = InstallProgress::class.java.getDeclaredField("active").apply { isAccessible = true }
                .get(null) as? InstallProgress.Ticket
            active?.let { InstallProgress.finish(it, "fixture process exited") }
            io.panelassistant.android.util.GuardDbProcessAdmission.update(
                previousAdmission,
            )
        }
    }

    @Test fun `discard keeps a candidate across stale approval and deletes only after fresh approval`() = testApplication {
        val fixture = stageFixture()
        installRoutes(fixture)
        suspend fun discard(peer: String = DIRECT_PEER) = client.post("/api/v1/guard-db/discard") {
            header(TEST_PEER_HEADER, peer)
            contentType(ContentType.Application.Json)
            setBody("{\"role\":\"A\"}")
        }
        assertEquals(HttpStatusCode.Accepted, postStage(fixture.token, "A", DIRECT_PEER).status)
        assertTrue(fixture.broker.approve(fixture.broker.pending().single().id))
        assertEquals(HttpStatusCode.OK, postStage(fixture.token, "A", DIRECT_PEER).status)
        val role = GuardDbMaintenanceProtocol.Role.A
        val candidate = requireNotNull(fixture.staging.load(role))
        assertEquals(HttpStatusCode.Forbidden, discard("127.0.0.1").status)
        fixture.debugOff = false
        assertEquals(HttpStatusCode.PreconditionFailed, discard().status)
        fixture.debugOff = true
        assertTrue(fixture.broker.pending().isEmpty())
        assertTrue(candidate.file.exists())
        assertEquals(HttpStatusCode.Accepted, discard().status)
        assertTrue(candidate.file.exists())
        assertTrue(fixture.broker.approve(fixture.broker.pending().single().id))
        fixture.afterApproved = { RemoteDebugSecurityTransitionGate.mutate {} }
        val stale = discard()
        assertEquals(HttpStatusCode.Conflict, stale.status)
        assertTrue(stale.bodyAsText().contains("discard-authority-changed"))
        assertTrue(candidate.file.exists())
        assertTrue(!InstallProgress.running)
        fixture.afterApproved = {}
        assertEquals(HttpStatusCode.Accepted, discard().status)
        assertTrue(fixture.broker.approve(fixture.broker.pending().single().id))
        val discarded = discard()
        assertEquals(HttpStatusCode.OK, discarded.status)
        assertEquals("A", JSONObject(discarded.bodyAsText()).getString("role"))
        assertTrue(!candidate.file.exists())
        assertTrue(fixture.staging.load(role) == null)
        assertTrue(!InstallProgress.running)
        assertEquals(HttpStatusCode.Conflict, discard().status)
        assertTrue(fixture.broker.pending().isEmpty())
    }

    @Test fun `a storage sweep never removes a pair member a discard and claim changed after it judged the pair`() {
        // The panel's installed APK is the upload the owner stages; the staged A from before this process
        // differs from it, so the sweep first judges the aged pair unarmable.
        val installedBytes = byteArrayOf(1, 2, 3, 4)
        data class Row(
            val name: String,
            val replace: String?,
            val sessionRecordAppears: Boolean,
            val aKept: Boolean,
            val bKept: Boolean,
            val clockStepBackMs: Long = 0L,
            /** Step the clock back this far while the sweep's delete re-reads the session record. */
            val stepBackDuringVerdictMs: Long = 0L,
        )
        listOf(
            Row("A replaced by the installed APK mid-sweep", replace = "A", sessionRecordAppears = false, aKept = true, bKept = true),
            Row("B replaced mid-sweep while A still differs", replace = "B", sessionRecordAppears = false, aKept = false, bKept = true),
            // A 10:20 sweep of a 10:00 process: the clock steps back 100 minutes and B is restaged at 08:40,
            // which the sweep's starting view would call 100 minutes old and older than the process.
            Row(
                "B restaged under a clock stepped back while A still differs", replace = "B",
                sessionRecordAppears = false, aKept = false, bKept = true, clockStepBackMs = 100L * 60_000L,
            ),
            // The aged B is 180 minutes old; 200 minutes back puts it after the live process boundary.
            Row(
                "the clock steps back while the delete re-proves the pair", replace = null,
                sessionRecordAppears = false, aKept = true, bKept = true, stepBackDuringVerdictMs = 200L * 60_000L,
            ),
            Row("a session record appears mid-sweep", replace = null, sessionRecordAppears = true, aKept = true, bKept = true),
            Row("nothing changes mid-sweep", replace = null, sessionRecordAppears = false, aKept = false, bKept = false),
        ).forEach { row ->
            val directory = temporary.newFolder("${System.nanoTime()}-pair")
            val installed = temporary.newFile("${System.nanoTime()}-base.apk").apply { writeBytes(installedBytes) }
            val aged = System.currentTimeMillis() - 3 * DISPOSABLE_ORPHAN_MINIMUM_AGE_MS
            val a = File(directory, "guard-db-candidate-a.apk").apply { writeBytes(byteArrayOf(9, 9, 9, 9)); setLastModified(aged) }
            val b = File(directory, "guard-db-candidate-b.apk").apply { writeBytes(byteArrayOf(5, 6, 7, 8)); setLastModified(aged) }
            var sessionRecord = false
            var verdictStepBack = 0L
            var stepBack = 0L
            // The sweep's own staging instance, as ServiceStorageHealth builds one apart from the routes'.
            val sweepStaging = GuardDbAppStaging(
                directory,
                inspect = { null },
                validateFile = { it.isFile },
                sessionRecordPresent = {
                    if (verdictStepBack > 0L) stepBack = verdictStepBack
                    sessionRecord
                },
            )
            val production = appOwnedDisposableFileRules(
                temporary.newFolder("${System.nanoTime()}-cache"), directory, sweepStaging, installed,
                guardDbFileOwned = { it.isFile },
            ).single { it.ownedName.matches(b.name) }
            val judged = CountDownLatch(1)
            val resume = CountDownLatch(1)
            // The production pair rule, its sweep paused at its first delete: after the sweep listed the pair,
            // judged it unarmable and found that member old enough, before the staging lock is taken.
            val pairRule = DisposableFileRule(
                production.dataClass, production.directory, production.ownedName,
                ownedFile = production.ownedFile,
                delete = { file, stillEligible ->
                    if (judged.count > 0L) {
                        judged.countDown()
                        check(resume.await(30, TimeUnit.SECONDS)) { "the sweep was never resumed" }
                    }
                    production.delete(file, stillEligible)
                },
                deleteLast = production.deleteLast,
            )
            // The production boundary over a wall clock the row can step back; elapsed time keeps running.
            val processStart = System.currentTimeMillis()
            val wall = { System.currentTimeMillis() - stepBack }
            val boundary = ProcessStartBoundary(processStart, 0L)
            val sweeper = DisposableFileSweeper(
                processStart,
                nowMillis = wall,
                liveProcessStart = { boundary.observe(wall(), System.currentTimeMillis() - processStart) },
            )
            var swept: DisposableSweepResult? = null
            val sweep = thread(name = "pair-sweep") { swept = sweeper.sweep(pairRule) }
            try {
                assertTrue(row.name, judged.await(30, TimeUnit.SECONDS))
                testApplication {
                    val fixture = stageFixture(directory)
                    installRoutes(fixture)
                    row.replace?.let { role ->
                        suspend fun discard() = client.post("/api/v1/guard-db/discard") {
                            header(TEST_PEER_HEADER, DIRECT_PEER)
                            contentType(ContentType.Application.Json)
                            setBody("{\"role\":\"$role\"}")
                        }
                        assertEquals(row.name, HttpStatusCode.Accepted, discard().status)
                        assertTrue(row.name, fixture.broker.approve(fixture.broker.pending().single().id))
                        assertEquals(row.name, HttpStatusCode.OK, discard().status)
                        assertEquals(row.name, HttpStatusCode.Accepted, postStage(fixture.token, role, DIRECT_PEER).status)
                        assertTrue(row.name, fixture.broker.approve(fixture.broker.pending().single().id))
                        assertEquals(row.name, HttpStatusCode.OK, postStage(fixture.token, role, DIRECT_PEER).status)
                        if (row.clockStepBackMs > 0L) {
                            stepBack = row.clockStepBackMs
                            File(directory, "guard-db-candidate-${role.lowercase()}.apk").setLastModified(wall())
                        }
                    }
                    if (row.sessionRecordAppears) sessionRecord = true
                    verdictStepBack = row.stepBackDuringVerdictMs
                    resume.countDown()
                    sweep.join(30_000)
                }
                val result = requireNotNull(swept) { row.name }
                assertEquals(row.name, row.aKept, a.exists())
                assertEquals(row.name, row.bKept, b.exists())
                if (row.replace == "A") assertEquals(row.name, AppInstaller.sha256(installed), AppInstaller.sha256(a))
                if (row.replace == "B") assertEquals(row.name, AppInstaller.sha256(installed), AppInstaller.sha256(b))
                assertEquals(row.name, listOf(row.aKept, row.bKept).count { !it }, result.filesDeleted)
                assertEquals(row.name, 0, result.deleteFailures)

                // The mounted ARM preview over the same staging, each file and the installed APK inspected by
                // its own size and digest: only a whole pair whose A is the installed APK reaches the
                // physical approval challenge.
                testApplication {
                    val arm = armFixture(directory, installed)
                    installRoutes(arm.dependencies())
                    val preview = postArm("1".repeat(64), MIN_OVERALL_BUDGET_MS, DIRECT_PEER)
                    val challenged = preview.status == HttpStatusCode.Accepted &&
                        preview.bodyAsText().contains("approval-required")
                    assertEquals(row.name, row.aKept && row.bKept && row.replace == "A", challenged)
                    assertEquals(row.name, if (challenged) 1 else 0, arm.broker.pending().size)
                }
            } finally {
                resume.countDown()
                sweep.join(30_000)
            }
        }
    }

    @Test fun `Hardened stage consumes only the exact direct LAN replay once`() = testApplication {
        val fixture = stageFixture()
        installRoutes(fixture)

        val challenged = postStage(fixture.token, "A", DIRECT_PEER)
        assertEquals(HttpStatusCode.Accepted, challenged.status)
        assertTrue(challenged.bodyAsText().contains("approval-required"))
        val approval = fixture.broker.pending().single()
        assertTrue(fixture.broker.approve(approval.id))

        val accepted = postStage(fixture.token, "A", DIRECT_PEER)
        assertEquals(HttpStatusCode.OK, accepted.status)
        assertTrue(accepted.bodyAsText().contains("\"role\":\"A\""))
        assertTrue(fixture.staging.load(GuardDbMaintenanceProtocol.Role.A) != null)
        assertTrue(fixture.broker.pending().isEmpty())
        assertEquals(
            "guard-db-candidate-staging-finished",
            JSONObject(InstallProgress.json()).getJSONObject("presentation").getString("code"),
        )

        val consumed = postStage(fixture.token, "A", DIRECT_PEER)
        assertEquals(HttpStatusCode.Conflict, consumed.status)
        assertTrue(consumed.bodyAsText().contains("stale-or-missing-upload"))
    }

    @Test fun `candidate body and peer changes cannot spend an approved stage request`() = testApplication {
        val fixture = stageFixture()
        installRoutes(fixture)

        assertEquals(HttpStatusCode.Accepted, postStage(fixture.token, "A", DIRECT_PEER).status)
        val exact = fixture.broker.pending().single()
        assertTrue(fixture.broker.approve(exact.id))

        fixture.inspection = fixture.inspection.copy(versionCode = fixture.inspection.versionCode + 1)
        assertEquals(HttpStatusCode.Accepted, postStage(fixture.token, "A", DIRECT_PEER).status)
        val changedCandidate = fixture.broker.pending().single()
        assertNotEquals(exact.id, changedCandidate.id)
        assertTrue(fixture.broker.deny(changedCandidate.id))
        fixture.inspection = fixture.inspection.copy(versionCode = fixture.inspection.versionCode - 1)

        fixture.inspection = fixture.inspection.copy(settingsAuthoritySha256 = "f".repeat(64))
        assertEquals(HttpStatusCode.Accepted, postStage(fixture.token, "A", DIRECT_PEER).status)
        val changedSettingsAuthority = fixture.broker.pending().single()
        assertNotEquals(exact.id, changedSettingsAuthority.id)
        assertTrue(fixture.broker.deny(changedSettingsAuthority.id))
        fixture.inspection = fixture.inspection.copy(settingsAuthoritySha256 = "e".repeat(64))

        assertEquals(HttpStatusCode.Accepted, postStage(fixture.token, "B", DIRECT_PEER).status)
        val changedBody = fixture.broker.pending().single()
        assertNotEquals(exact.id, changedBody.id)
        assertTrue(fixture.broker.deny(changedBody.id))

        assertEquals(HttpStatusCode.Accepted, postStage(fixture.token, "A", OTHER_DIRECT_PEER).status)
        val changedPeer = fixture.broker.pending().single()
        assertNotEquals(exact.id, changedPeer.id)
        assertTrue(fixture.broker.deny(changedPeer.id))

        assertEquals(HttpStatusCode.OK, postStage(fixture.token, "A", DIRECT_PEER).status)
    }

    @Test fun `the panel itself is asked to approve one exact stage request for the device that sent it and no other`() {
        val broker = LocalApprovalBroker.instance
        val approvalIds = mutableListOf<String>()
        PaneldServerHttpFixture().use { server ->
            val fixture = stageFixture()
            // The production approval over the fixture's candidate; the panel shows what this shared broker holds.
            val production = guardDbBootstrapDependencies(
                server.context, server.config, CoroutineScope(SupervisorJob()), fixture.pending, fixture.staging,
                remoteDebugOff = { error("Unexpected debug read") },
            )
            try {
                testApplication {
                    installRoutes(fixture.dependencies().copy(authorize = production.authorize))
                    suspend fun challenge(peer: String): String {
                        val response = postStage(fixture.token, "A", peer)
                        assertEquals(peer, HttpStatusCode.Accepted, response.status)
                        val id = JSONObject(response.bodyAsText()).getString("approval_id").also(approvalIds::add)
                        val shown = broker.pending().singleOrNull { it.id == id }
                        assertNotNull("the panel is not asked to approve the request from $peer", shown)
                        assertEquals(peer, shown!!.peer)
                        assertTrue(shown.summary, shown.summary.contains("vc${fixture.inspection.versionCode}"))
                        return id
                    }

                    val asked = challenge(DIRECT_PEER)
                    assertTrue(broker.approve(asked))
                    assertTrue(broker.deny(challenge(OTHER_DIRECT_PEER)))
                    // The owner is shown the same words for this candidate, but approved another one.
                    fixture.inspection = fixture.inspection.copy(settingsAuthoritySha256 = "f".repeat(64))
                    assertTrue(broker.deny(challenge(DIRECT_PEER)))
                    fixture.inspection = fixture.inspection.copy(settingsAuthoritySha256 = "e".repeat(64))
                    assertNotNull(fixture.pending.peek(fixture.token))
                    assertNull(fixture.staging.load(GuardDbMaintenanceProtocol.Role.A))

                    assertEquals(HttpStatusCode.OK, postStage(fixture.token, "A", DIRECT_PEER).status)
                    assertNotNull(fixture.staging.load(GuardDbMaintenanceProtocol.Role.A))
                }
            } finally {
                approvalIds.forEach { broker.deny(it) }
            }
        }
    }

    @Test fun `route refuses loopback public and malformed peers before approval`() = testApplication {
        val fixture = stageFixture()
        installRoutes(fixture)

        listOf("127.0.0.1", "::1", "198.51.100.2", "not-an-address").forEach { peer ->
            val response = postStage(fixture.token, "A", peer)
            assertEquals(peer, HttpStatusCode.Forbidden, response.status)
            assertTrue(response.bodyAsText().contains("direct-lan-required"))
        }
        assertTrue(fixture.broker.pending().isEmpty())
        assertEquals(0, fixture.authorizationCalls)
    }

    @Test fun `unproven debug absence cannot create or seed a stage approval`() = testApplication {
        val fixture = stageFixture().apply { debugOff = false }
        installRoutes(fixture)

        val refused = postStage(fixture.token, "A", DIRECT_PEER)
        assertEquals(HttpStatusCode.PreconditionFailed, refused.status)
        assertTrue(refused.bodyAsText().contains("hardened-debug-off-proof-required"))
        assertTrue(fixture.broker.pending().isEmpty())
        assertEquals(0, fixture.authorizationCalls)

        fixture.debugOff = true
        assertEquals(HttpStatusCode.Accepted, postStage(fixture.token, "A", DIRECT_PEER).status)
        assertEquals(1, fixture.authorizationCalls)
        assertEquals(1, fixture.broker.pending().size)

        assertTrue(fixture.broker.approve(fixture.broker.pending().single().id))
        fixture.afterApproved = { fixture.debugOff = false }
        assertEquals(HttpStatusCode.Conflict, postStage(fixture.token, "A", DIRECT_PEER).status)
        assertNotNull(fixture.pending.peek(fixture.token))
        assertNull(fixture.staging.load(GuardDbMaintenanceProtocol.Role.A))
        fixture.debugOff = true
        fixture.afterApproved = {}
        assertEquals(HttpStatusCode.Accepted, postStage(fixture.token, "A", DIRECT_PEER).status)
    }

    @Test fun `ARM approval cannot be spent by changed session boot candidate or peer`() = testApplication {
        val fixture = armFixture()
        installRoutes(fixture.dependencies())
        val exactSession = "1".repeat(64)
        val budget = MIN_OVERALL_BUDGET_MS

        assertEquals(HttpStatusCode.Accepted, postArm(exactSession, budget, DIRECT_PEER).status)
        val exact = fixture.broker.pending().single()
        assertTrue(fixture.broker.approve(exact.id))

        assertEquals(HttpStatusCode.Accepted, postArm("9".repeat(64), budget, DIRECT_PEER).status)
        val changedSession = fixture.broker.pending().single()
        assertNotEquals(exact.id, changedSession.id)
        assertTrue(fixture.broker.deny(changedSession.id))

        assertEquals(HttpStatusCode.Accepted, postArm(exactSession, budget + 1L, DIRECT_PEER).status)
        val changedBudget = fixture.broker.pending().single()
        assertNotEquals(exact.id, changedBudget.id)
        assertTrue(fixture.broker.deny(changedBudget.id))

        val originalSettingsAuthority = fixture.settingsAuthority
        fixture.settingsAuthority = originalSettingsAuthority.copy(sha256 = "d".repeat(64))
        fixture.a = fixture.a.copy(settingsAuthoritySha256 = fixture.settingsAuthority.sha256)
        fixture.b = fixture.b.copy(settingsAuthoritySha256 = fixture.settingsAuthority.sha256)
        assertEquals(HttpStatusCode.Accepted, postArm(exactSession, budget, DIRECT_PEER).status)
        val changedSettingsAuthority = fixture.broker.pending().single()
        assertNotEquals(exact.id, changedSettingsAuthority.id)
        assertTrue(fixture.broker.deny(changedSettingsAuthority.id))
        fixture.settingsAuthority = originalSettingsAuthority
        fixture.a = fixture.a.copy(settingsAuthoritySha256 = originalSettingsAuthority.sha256)
        fixture.b = fixture.b.copy(settingsAuthoritySha256 = originalSettingsAuthority.sha256)

        fixture.boot = "3".repeat(64)
        assertEquals(HttpStatusCode.Accepted, postArm(exactSession, budget, DIRECT_PEER).status)
        val changedBoot = fixture.broker.pending().single()
        assertNotEquals(exact.id, changedBoot.id)
        assertTrue(fixture.broker.deny(changedBoot.id))
        fixture.boot = "2".repeat(64)

        fixture.b = fixture.b.copy(versionCode = fixture.b.versionCode + 1)
        assertEquals(HttpStatusCode.Accepted, postArm(exactSession, budget, DIRECT_PEER).status)
        val changedCandidate = fixture.broker.pending().single()
        assertNotEquals(exact.id, changedCandidate.id)
        assertTrue(fixture.broker.deny(changedCandidate.id))
        fixture.b = fixture.b.copy(versionCode = fixture.b.versionCode - 1)

        assertEquals(HttpStatusCode.Accepted, postArm(exactSession, budget, OTHER_DIRECT_PEER).status)
        val changedPeer = fixture.broker.pending().single()
        assertNotEquals(exact.id, changedPeer.id)
        assertTrue(fixture.broker.deny(changedPeer.id))

        val consumed = postArm(exactSession, budget, DIRECT_PEER)
        assertEquals(HttpStatusCode.PreconditionFailed, consumed.status)
        assertTrue(consumed.bodyAsText().contains("hardened-debug-off-proof-required"))
        assertTrue(fixture.broker.pending().isEmpty())
        assertTrue(!InstallProgress.running)
    }

    @Test fun `clock and ARM advertise and enforce one exact bounded duration budget`() = testApplication {
        val fixture = armFixture()
        installRoutes(fixture.dependencies())
        val peer = DIRECT_PEER
        val session = "1".repeat(64)

        val clock = getClock(peer)
        assertEquals(HttpStatusCode.OK, clock.status)
        assertTrue(clock.bodyAsText().contains("\"elapsed_realtime_ms\":${fixture.now}"))
        assertTrue(clock.bodyAsText().contains("\"minimum_overall_budget_ms\":$MIN_OVERALL_BUDGET_MS"))
        assertTrue(clock.bodyAsText().contains("\"maximum_overall_budget_ms\":$MAX_OVERALL_BUDGET_MS"))
        assertTrue(clock.bodyAsText().contains("\"recovery_reserve_ms\":$RECOVERY_RESERVE_MS"))
        assertEquals(HttpStatusCode.Forbidden, getClock("127.0.0.1").status)
        assertEquals(HttpStatusCode.Forbidden, getClock("198.51.100.2").status)

        listOf(
            MIN_OVERALL_BUDGET_MS - 1L,
            MAX_OVERALL_BUDGET_MS + 1L,
        ).forEach { budget ->
            val refused = postArm(session, budget, peer)
            assertEquals(budget.toString(), HttpStatusCode.BadRequest, refused.status)
            assertTrue(refused.bodyAsText().contains("invalid-overall-budget"))
        }
        assertTrue(postArm(session, 0L, peer).bodyAsText().contains("invalid-arm-request"))
        assertTrue(fixture.broker.pending().isEmpty())

        val exactMinimum = MIN_OVERALL_BUDGET_MS
        assertEquals(HttpStatusCode.Accepted, postArm(session, exactMinimum, peer).status)
        assertTrue(fixture.broker.deny(fixture.broker.pending().single().id))

        val exactMaximum = MAX_OVERALL_BUDGET_MS
        assertEquals(HttpStatusCode.Accepted, postArm(session, exactMaximum, peer).status)
        assertTrue(fixture.broker.approve(fixture.broker.pending().single().id))
        fixture.afterApproved = { fixture.now += MAX_OVERALL_BUDGET_MS * 10L }

        val replayAfterClockAdvance = postArm(session, exactMaximum, peer)
        assertEquals(HttpStatusCode.PreconditionFailed, replayAfterClockAdvance.status)
        assertTrue(replayAfterClockAdvance.bodyAsText().contains("hardened-debug-off-proof-required"))
        assertEquals("a duration budget is not reinterpreted as an absolute timestamp", 1, fixture.sentinelCommitCalls)
        assertTrue(!InstallProgress.running)
    }

    @Test fun `bootstrap status and evidence remain direct LAN typed reconciliation reads`() = testApplication {
        val fixture = armFixture()
        installRoutes(fixture.dependencies())
        val peer = DIRECT_PEER

        val status = getStatus(peer)
        assertEquals(HttpStatusCode.OK, status.status)
        assertTrue(status.bodyAsText().contains("\"phase\":\"EMPTY\""))
        assertTrue(status.bodyAsText().contains("\"error\":\"\""))
        assertTrue(status.bodyAsText().contains("\"overall_deadline_elapsed_ms\":0"))
        assertEquals(HttpStatusCode.Forbidden, getStatus("127.0.0.1").status)

        assertEquals(HttpStatusCode.BadRequest, getEvidence("bad", peer).status)
        assertEquals(HttpStatusCode.Forbidden, getEvidence("1".repeat(64), "127.0.0.1").status)
        assertEquals(HttpStatusCode.ServiceUnavailable, getEvidence("1".repeat(64), peer).status)
    }

    @Test fun `a debug transition invalidates approval even after debug is off again`() = testApplication {
        val fixture = stageFixture()
        installRoutes(fixture)

        assertEquals(HttpStatusCode.Accepted, postStage(fixture.token, "A", DIRECT_PEER).status)
        val stale = fixture.broker.pending().single()
        assertTrue(fixture.broker.approve(stale.id))

        RemoteDebugSecurityTransitionGate.mutate { fixture.debugOff = false }
        RemoteDebugSecurityTransitionGate.mutate { fixture.debugOff = true }

        val replay = postStage(fixture.token, "A", DIRECT_PEER)
        assertEquals(HttpStatusCode.Accepted, replay.status)
        assertTrue(replay.bodyAsText().contains("approval-required"))
        val fresh = fixture.broker.pending().single()
        assertNotEquals(stale.id, fresh.id)
        assertTrue(fixture.pending.peek(fixture.token) != null)
    }

    @Test fun `remote debug authority change after approval cannot cross the stage commit`() = testApplication {
        val fixture = stageFixture()
        installRoutes(fixture)

        assertEquals(HttpStatusCode.Accepted, postStage(fixture.token, "A", DIRECT_PEER).status)
        assertTrue(fixture.broker.approve(fixture.broker.pending().single().id))
        fixture.afterApproved = { RemoteDebugSecurityTransitionGate.mutate {} }

        val crossed = postStage(fixture.token, "A", DIRECT_PEER)
        assertEquals(HttpStatusCode.Conflict, crossed.status)
        assertTrue(crossed.bodyAsText().contains("stage-authority-changed"))
        assertTrue(fixture.pending.peek(fixture.token) != null)
        assertTrue(fixture.staging.load(GuardDbMaintenanceProtocol.Role.A) == null)
        assertTrue(!InstallProgress.running)
    }

    @Test fun `remote debug authority change after ARM approval cannot cross sentinel commit`() = testApplication {
        val fixture = armFixture()
        installRoutes(fixture.dependencies())
        val session = "1".repeat(64)
        val budget = MIN_OVERALL_BUDGET_MS

        assertEquals(HttpStatusCode.Accepted, postArm(session, budget, DIRECT_PEER).status)
        assertTrue(fixture.broker.approve(fixture.broker.pending().single().id))
        fixture.afterApproved = { RemoteDebugSecurityTransitionGate.mutate {} }

        val crossed = postArm(session, budget, DIRECT_PEER)
        assertEquals(HttpStatusCode.PreconditionFailed, crossed.status)
        assertTrue(crossed.bodyAsText().contains("hardened-debug-off-proof-required"))
        assertEquals(0, fixture.sentinelCommitCalls)
        assertTrue(fixture.sentinel.load() is io.panelassistant.android.util.GuardDbSentinelLoad.Absent)
        assertTrue(!InstallProgress.running)
    }

    @Test fun `an opt-out after approval refuses the stage and keeps the upload`() = testApplication {
        val fixture = stageFixture()
        val restOff = java.util.concurrent.atomic.AtomicBoolean(false)
        installRoutesUnderRest(fixture.dependencies(), restOff)
        assertEquals(HttpStatusCode.Accepted, postStage(fixture.token, "A", DIRECT_PEER).status)
        assertTrue(fixture.broker.approve(fixture.broker.pending().single().id))
        fixture.afterApproved = { restOff.set(true) }

        val refused = postStage(fixture.token, "A", DIRECT_PEER)
        assertEquals(HttpStatusCode.Forbidden, refused.status)
        assertEquals(RestApiGate.OFF_BODY, refused.bodyAsText())
        assertTrue(fixture.pending.peek(fixture.token) != null)
        assertTrue(fixture.staging.load(GuardDbMaintenanceProtocol.Role.A) == null)
        assertTrue(!InstallProgress.running)
    }

    @Test fun `an opt-out after approval refuses the discard and keeps the candidate`() = testApplication {
        val fixture = stageFixture()
        val restOff = java.util.concurrent.atomic.AtomicBoolean(false)
        installRoutesUnderRest(fixture.dependencies(), restOff)
        suspend fun discard() = client.post("/api/v1/guard-db/discard") {
            contentType(ContentType.Application.Json)
            setBody("{\"role\":\"A\"}")
        }
        assertEquals(HttpStatusCode.Accepted, postStage(fixture.token, "A", DIRECT_PEER).status)
        assertTrue(fixture.broker.approve(fixture.broker.pending().single().id))
        assertEquals(HttpStatusCode.OK, postStage(fixture.token, "A", DIRECT_PEER).status)
        val candidate = requireNotNull(fixture.staging.load(GuardDbMaintenanceProtocol.Role.A))
        assertEquals(HttpStatusCode.Accepted, discard().status)
        assertTrue(fixture.broker.approve(fixture.broker.pending().single().id))
        fixture.afterApproved = { restOff.set(true) }

        val refused = discard()
        assertEquals(HttpStatusCode.Forbidden, refused.status)
        assertEquals(RestApiGate.OFF_BODY, refused.bodyAsText())
        assertTrue(candidate.file.exists())
        assertEquals(candidate, fixture.staging.load(GuardDbMaintenanceProtocol.Role.A))
    }

    @Test fun `an opt-out after ARM approval refuses before the sentinel is written`() = testApplication {
        val fixture = armFixture()
        val restOff = java.util.concurrent.atomic.AtomicBoolean(false)
        installRoutesUnderRest(fixture.dependencies(), restOff)
        val session = "1".repeat(64)
        assertEquals(HttpStatusCode.Accepted, postArm(session, MIN_OVERALL_BUDGET_MS, DIRECT_PEER).status)
        assertTrue(fixture.broker.approve(fixture.broker.pending().single().id))
        fixture.afterApproved = { restOff.set(true) }

        val refused = postArm(session, MIN_OVERALL_BUDGET_MS, DIRECT_PEER)
        assertEquals(HttpStatusCode.Forbidden, refused.status)
        assertEquals(RestApiGate.OFF_BODY, refused.bodyAsText())
        assertEquals(0, fixture.sentinelCommitCalls)
        assertTrue(fixture.sentinel.load() is io.panelassistant.android.util.GuardDbSentinelLoad.Absent)
        assertTrue(!InstallProgress.running)
    }

    /** Mounted under the production root, so a direct LAN request carries the REST opt-in as it stands. */
    private fun ApplicationTestBuilder.installRoutesUnderRest(
        dependencies: GuardDbBootstrapRouteDependencies,
        restOff: java.util.concurrent.atomic.AtomicBoolean,
    ) {
        application {
            intercept(ApplicationCallPipeline.Setup) {
                context.mutableOriginConnectionPoint.remoteAddress = DIRECT_PEER
            }
            paneldRoot(
                allowedHosts = { emptySet() }, setupNeedsUser = { false }, setupRedirectLocation = { "/setup" },
                restApiAuthorization = {
                    io.panelassistant.android.RestApiAuthorization(restOff.get(), null, 0, null, emptyList())
                },
                directPeer = { DIRECT_PEER },
            ) { guardDbBootstrapRoutes(dependencies) }
        }
    }

    private fun ApplicationTestBuilder.installRoutes(fixture: StageFixture) {
        installRoutes(fixture.dependencies())
    }

    private fun ApplicationTestBuilder.installRoutes(dependencies: GuardDbBootstrapRouteDependencies) {
        application {
            intercept(ApplicationCallPipeline.Setup) {
                context.mutableOriginConnectionPoint.remoteAddress =
                    context.request.headers[TEST_PEER_HEADER] ?: "127.0.0.1"
            }
            routing { guardDbBootstrapRoutes(dependencies) }
        }
    }

    private suspend fun ApplicationTestBuilder.postStage(token: String, role: String, peer: String) =
        client.post("/api/v1/guard-db/stage") {
            header(TEST_PEER_HEADER, peer)
            contentType(ContentType.Application.Json)
            setBody("{\"token\":\"$token\",\"role\":\"$role\"}")
        }

    private suspend fun ApplicationTestBuilder.getClock(peer: String) =
        client.get("/api/v1/guard-db/clock") { header(TEST_PEER_HEADER, peer) }

    private suspend fun ApplicationTestBuilder.getStatus(peer: String) =
        client.get("/api/v1/guard-db/status") { header(TEST_PEER_HEADER, peer) }

    private suspend fun ApplicationTestBuilder.getEvidence(session: String, peer: String) =
        client.get("/api/v1/guard-db/evidence?session=$session") { header(TEST_PEER_HEADER, peer) }

    private suspend fun ApplicationTestBuilder.postArm(session: String, budget: Long, peer: String) =
        client.post("/api/v1/guard-db/arm") {
            header(TEST_PEER_HEADER, peer)
            contentType(ContentType.Application.Json)
            setBody("{\"session\":\"$session\",\"overall_budget_ms\":$budget}")
        }

    private fun stageFixture(stagingDirectory: File = temporary.newFolder("${System.nanoTime()}-staging")): StageFixture {
        val token = "guard-upload-token"
        val pending = PendingUploadStore(newToken = { token }, newDiscardId = { "discard" })
        pending.open()
        val lease = (pending.begin() as PendingUploadStore.BeginResult.Granted).lease
        val source = temporary.newFile("${System.nanoTime()}-candidate.apk").apply {
            writeBytes(byteArrayOf(1, 2, 3, 4))
        }
        check(pending.stage(lease, source)?.token == token)
        lateinit var fixture: StageFixture
        val staging = GuardDbAppStaging(
            directory = stagingDirectory,
            inspect = { file -> fixture.inspection.takeIf { file.isFile && file.length() == it.bytes } },
            syncDirectory = { true },
            copyAndSync = { input, output -> input.copyTo(output, overwrite = true).let { true } },
            atomicMove = { input, output -> input.renameTo(output) },
            validateFile = { it.isFile },
        )
        fixture = StageFixture(
            token = token,
            pending = pending,
            staging = staging,
            sentinel = GuardDbSentinelStore(
                temporary.newFolder("${System.nanoTime()}-sentinel"),
                syncDirectory = { true },
                validateMarker = { it.isFile },
            ),
        )
        return fixture
    }

    /**
     * Over a fresh staged pair, or over [staged] exactly as it is (each staged role inspects as A or B). Given
     * [installed], every file inspects by its own size and digest, so A matches only the installed bytes.
     */
    private fun armFixture(staged: File? = null, installed: File? = null): ArmFixture {
        val directory = staged ?: temporary.newFolder("${System.nanoTime()}-arm-staging").also { directory ->
            File(directory, "guard-db-candidate-a.apk").writeBytes(byteArrayOf(1, 2, 3, 4))
            File(directory, "guard-db-candidate-b.apk").writeBytes(byteArrayOf(5, 6, 7, 8))
        }
        lateinit var fixture: ArmFixture
        val staging = GuardDbAppStaging(
            directory = directory,
            inspect = { file ->
                when (file.name) {
                    "guard-db-candidate-a.apk" -> fixture.a
                    "guard-db-candidate-b.apk" -> fixture.b
                    else -> null
                }?.let { canned -> if (installed == null) canned else canned.ownedBy(file) }
            },
            syncDirectory = { true },
            copyAndSync = { _, _ -> false },
            atomicMove = { _, _ -> false },
            validateFile = { it.isFile },
        )
        fixture = ArmFixture(
            staging,
            GuardDbSentinelStore(
                temporary.newFolder("${System.nanoTime()}-arm-sentinel"),
                syncDirectory = { true },
                validateMarker = { it.isFile },
            ),
            File(directory, "guard-db-settings-authority-v2").apply { writeText("S2\n") }.let { file ->
                GuardDbSettingsAuthority(
                    GuardDbSettingsAuthority.VERSION,
                    file,
                    file.length(),
                    AppInstaller.sha256(file),
                )
            },
        )
        installed?.let { fixture.installed = fixture.a.ownedBy(it) }
        return fixture
    }

    private fun GuardDbCandidateInspection.ownedBy(file: File) =
        copy(bytes = file.length(), sha256 = AppInstaller.sha256(file))

    private class StageFixture(
        val token: String,
        val pending: PendingUploadStore,
        val staging: GuardDbAppStaging,
        val sentinel: GuardDbSentinelStore,
    ) {
        val broker = ApprovalBroker(monotonicMs = { 1_000L }, random = SecureRandom())
        var authorizationCalls = 0
        var debugOff = true
        var afterApproved: () -> Unit = {}
        var inspection = GuardDbCandidateInspection(
            bytes = 4,
            sha256 = MessageDigest.getInstance("SHA-256")
                .digest(byteArrayOf(1, 2, 3, 4))
                .joinToString("") { "%02x".format(it) },
            versionCode = 568,
            signerSha256 = "c".repeat(64),
            contractMinimum = 11,
            contractMaximum = 14,
            expectedSchema = 14,
            settingsAuthorityVersion = GuardDbSettingsAuthority.VERSION,
            settingsAuthorityBytes = 3L,
            settingsAuthoritySha256 = "e".repeat(64),
        )

        fun dependencies() = GuardDbBootstrapRouteDependencies(
            pendingUploads = pending,
            staging = staging,
            inspectPending = { inspection },
            inspectInstalled = { null },
            settingsAuthority = { null },
            client = GuardDbMaintenanceClient(NoHelperTransport),
            sentinelStore = sentinel,
            bootNonce = { null },
            monotonicMs = { 1_000L },
            httpPort = { 8888 },
            establishSecurityEpoch = { RemoteDebugSecurityTransitionGate.authorityEpoch().takeIf { debugOff } },
            securityReady = { expected -> debugOff && RemoteDebugSecurityTransitionGate.authorityEpoch() == expected },
            commitSentinel = { _, _ -> GuardDbSentinelCommit.SecurityRefused },
            authorize = { call, payload, summary ->
                authorizationCalls++
                val authorized = call.approvedOnPanel(broker, payload, summary)
                if (authorized) afterApproved()
                authorized
            },
            prepare = { _, _ -> false },
            contain = {},
        )
    }

    private class ArmFixture(
        val staging: GuardDbAppStaging,
        val sentinel: GuardDbSentinelStore,
        var settingsAuthority: GuardDbSettingsAuthority,
    ) {
        val broker = ApprovalBroker(monotonicMs = { 1_000L }, random = SecureRandom())
        val securityEpoch = RemoteDebugSecurityTransitionGate.authorityEpoch().takeIf { it > 0L } ?: run {
            RemoteDebugSecurityTransitionGate.mutate {}
            RemoteDebugSecurityTransitionGate.authorityEpoch()
        }
        var boot = "2".repeat(64)
        var now = 1_000L
        var afterApproved: () -> Unit = {}
        var sentinelCommitCalls = 0
        var installed: GuardDbCandidateInspection? = null
        var a = GuardDbCandidateInspection(
            bytes = 4,
            sha256 = "a".repeat(64),
            versionCode = 568,
            signerSha256 = "c".repeat(64),
            contractMinimum = 11,
            contractMaximum = 14,
            expectedSchema = 14,
            settingsAuthorityVersion = settingsAuthority.version,
            settingsAuthorityBytes = settingsAuthority.bytes,
            settingsAuthoritySha256 = settingsAuthority.sha256,
        )
        var b = GuardDbCandidateInspection(
            bytes = 4,
            sha256 = "b".repeat(64),
            versionCode = 569,
            signerSha256 = "c".repeat(64),
            contractMinimum = 11,
            contractMaximum = 15,
            expectedSchema = 15,
            settingsAuthorityVersion = settingsAuthority.version,
            settingsAuthorityBytes = settingsAuthority.bytes,
            settingsAuthoritySha256 = settingsAuthority.sha256,
        )

        fun dependencies() = GuardDbBootstrapRouteDependencies(
            pendingUploads = PendingUploadStore().apply { open() },
            staging = staging,
            inspectPending = { null },
            inspectInstalled = { installed ?: a },
            settingsAuthority = { settingsAuthority },
            client = GuardDbMaintenanceClient(ReadyHelperTransport),
            sentinelStore = sentinel,
            bootNonce = { boot },
            monotonicMs = { now },
            httpPort = { 8888 },
            establishSecurityEpoch = { securityEpoch },
            securityReady = { it == securityEpoch },
            commitSentinel = { expectedEpoch, _ ->
                when (val commit = RemoteDebugSecurityTransitionGate.withEpoch(expectedEpoch) {
                    sentinelCommitCalls++
                    GuardDbSentinelCommit.SecurityRefused
                }) {
                    RemoteDebugAuthorityResult.Changed -> GuardDbSentinelCommit.SecurityRefused
                    is RemoteDebugAuthorityResult.Value -> commit.value
                }
            },
            authorize = { call, payload, summary ->
                val authorized = call.approvedOnPanel(broker, payload, summary)
                if (authorized) afterApproved()
                authorized
            },
            prepare = { _, _ -> false },
            contain = {},
        )
    }

    private object NoHelperTransport : GuardDbMaintenanceTransport {
        override fun send(command: String): String? = null
        override fun sendLong(command: String, timeoutMs: Long) = DaemonLongResult.NotSubmitted
        override fun sendFile(command: String, file: File, timeoutMs: Long) = DaemonStreamResult.NotSubmitted
        override fun sendBytesBounded(command: String, maxBytes: Long): ByteArray? = null
    }

    private object ReadyHelperTransport : GuardDbMaintenanceTransport {
        override fun send(command: String): String? = when (command) {
            "GUARDCAPS" ->
                "${GuardDbMaintenanceProtocol.CAPS_REPLY} AUTONOMOUS SUPERVISED TERMINAL_RETIRE"
            "GUARDSTATUS" -> "OK GUARDSTATUS 0 EMPTY NONE NONE NONE NONE 0 0 0 NONE NONE 0 0"
            else -> null
        }
        override fun sendLong(command: String, timeoutMs: Long) = DaemonLongResult.NotSubmitted
        override fun sendFile(command: String, file: File, timeoutMs: Long) = DaemonStreamResult.NotSubmitted
        override fun sendBytesBounded(command: String, maxBytes: Long): ByteArray? = null
    }

    private companion object {
        const val TEST_PEER_HEADER = "X-Test-Peer"
        val DIRECT_PEER = listOf(192, 168, 20, 30).joinToString(".")
        val OTHER_DIRECT_PEER = listOf(192, 168, 20, 31).joinToString(".")
    }
}
