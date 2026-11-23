package io.panelassistant.android.panelassistant

import io.panelassistant.android.BuildConfig
import io.panelassistant.android.util.MainRecoveryWireFixture
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LocalAdbAssetTest {
    @Test fun legacyPrepareClearsInheritedSetgidAndReusesAnAssetWhenStagingIsUnavailable() = runTest {
        val cache = Files.createTempDirectory("adb-asset-").toFile()
        try {
            val directory = cache.resolve("adb-recovery").apply { mkdir() }
            Files.setAttribute(directory.toPath(), "unix:mode", 0x5c0) // 02700
            val bytes = "verified helper payload".toByteArray()
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            val asset = LocalAdbAsset({ cache }, { bytes }) { file, mode ->
                Files.setAttribute(file.toPath(), "unix:mode", mode)
            }
            val runtime = backgroundScope.runtime(asset)
            val first = runtime.prepareAsset()
            assertEquals("applied", first.outcome)
            val path = directory.resolve("helper-$hash")
            assertLegacyAsset(first.result as JSONObject, path, bytes, hash)

            val blockedStage = directory.resolve(LOCAL_ADB_PUBLICATION_STAGE)
            assertTrue(blockedStage.mkdir())
            val reused = runtime.prepareAsset()
            assertEquals("applied", reused.outcome)
            assertLegacyAsset(reused.result as JSONObject, path, bytes, hash)
            assertTrue(blockedStage.isDirectory)
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test fun verifiedLeasedHandoverRetiresAnOlderReleasedAssetWhenALegacyExportExists() = runTest {
        val cache = Files.createTempDirectory("adb-asset-").toFile()
        try {
            val old = backgroundScope.recoveryRuntime(cache, "older payload", OLD_BUILD)
            val prior = old.prepareLeased()
            old.release(prior).assertReleased()

            val payload = "newer payload"
            val upgraded = backgroundScope.recoveryRuntime(cache, payload)
            val legacy = upgraded.prepareAsset()
            assertEquals("applied", legacy.outcome)
            val legacyMetadata = legacy.result as JSONObject
            val legacyPath = File(legacyMetadata.getString("path"))
            val digest = legacyMetadata.getString("sha256")

            val restarted = backgroundScope.recoveryRuntime(cache, payload)
            val current = restarted.prepareLeased()
            assertNotEquals(legacyPath, current.path)
            assertEquals(digest, current.sha256)
            assertEquals(payload, current.path.readText())
            assertEquals("older payload", prior.path.readText())

            restarted.release(current).assertReleased()
            assertFalse(prior.path.exists())
            assertEquals(payload, current.path.readText())
            assertLegacyAsset(legacyMetadata, legacyPath, payload.toByteArray(), digest)
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test fun blockedManagedStageAllowsExplicitLegacyFallbackAndManagedRetry() = runTest {
        val cache = Files.createTempDirectory("adb-asset-").toFile()
        try {
            val payload = "helper payload retained by a legacy reader"
            val original = backgroundScope.recoveryRuntime(cache, payload).prepareAsset()
            assertEquals("applied", original.outcome)
            val metadata = original.result as JSONObject
            val path = File(metadata.getString("path"))
            val digest = metadata.getString("sha256")
            Files.setLastModifiedTime(path.toPath(), FileTime.fromMillis(1_000))
            val issuedTimestamp = Files.getLastModifiedTime(path.toPath())
            val directory = path.parentFile!!
            val blockedStage = directory.resolve(LOCAL_ADB_PUBLICATION_STAGE)
            assertTrue(blockedStage.mkdir())

            val restarted = backgroundScope.recoveryRuntime(cache, payload)
            val leased = restarted.request("adb.prepare", JSONObject().put("leased", true), { true })
            assertEquals("refused", leased.outcome)
            assertEquals("invalid_value", leased.code)
            assertNull(leased.result)

            val fallback = restarted.prepareAsset()
            assertEquals("applied", fallback.outcome)
            assertLegacyAsset(fallback.result as JSONObject, path, payload.toByteArray(), digest)
            assertEquals(issuedTimestamp, Files.getLastModifiedTime(path.toPath()))
            assertEquals(setOf(path.name, blockedStage.name), directory.list()!!.toSet())
            assertEquals(setOf(directory.name), cache.list()!!.toSet())

            assertTrue(blockedStage.delete())
            val retried = restarted.prepareLeased()
            assertNotEquals(path, retried.path)
            assertEquals(digest, retried.sha256)
            assertEquals(payload, retried.path.readText())
            restarted.release(retried).assertReleased()
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test fun failedPrepareLeavesNoPublishedHelperAndCanBeRetried() = runTest {
        val cache = Files.createTempDirectory("adb-asset-").toFile()
        try {
            val bytes = "helper payload after retry".toByteArray()
            var rejectHelperMode = true
            val asset = LocalAdbAsset({ cache }, { bytes }) { file, mode ->
                if (mode == 0x180 && rejectHelperMode) throw IOException("helper chmod failed")
                Files.setAttribute(file.toPath(), "unix:mode", mode)
            }
            val runtime = backgroundScope.runtime(asset)

            val failed = runtime.prepareAsset()
            assertEquals("failed", failed.outcome)
            assertEquals("local_adb_unavailable", failed.code)
            assertNull(failed.result)
            assertEquals(emptyList<String>(), cache.resolve("adb-recovery").list()!!.toList())

            rejectHelperMode = false
            val retried = runtime.prepareAsset()
            assertEquals("applied", retried.outcome)
            val metadata = retried.result as JSONObject
            val path = File(metadata.getString("path"))
            assertArrayEquals(bytes, path.readBytes())
            assertEquals(BuildConfig.HELPER_BUILD_ID, metadata.getString("build_id"))
            assertEquals(listOf(path.name), path.parentFile!!.list()!!.toList())
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test fun corruptLegacyAssetIsReplacedAtomically() = runTest {
        val cache = Files.createTempDirectory("adb-asset-").toFile()
        try {
            val bytes = "helper payload being used by bootstrap".toByteArray()
            var pauseHelperMode = false
            val preparing = CountDownLatch(1)
            val finish = CountDownLatch(1)
            val asset = LocalAdbAsset({ cache }, { bytes }) { file, mode ->
                if (mode == 0x180 && pauseHelperMode) {
                    preparing.countDown()
                    check(finish.await(10, TimeUnit.SECONDS))
                }
                Files.setAttribute(file.toPath(), "unix:mode", mode)
            }
            val runtime = backgroundScope.runtime(asset)
            val first = runtime.prepareAsset()
            assertEquals("applied", first.outcome)
            val path = File((first.result as JSONObject).getString("path"))
            // Keep the length unchanged so repair must detect a bad digest.
            val corrupt = bytes.copyOf().apply { this[0] = 0 }
            path.writeBytes(corrupt)
            Files.setLastModifiedTime(path.toPath(), FileTime.fromMillis(1_000))
            val issuedTimestamp = Files.getLastModifiedTime(path.toPath())

            pauseHelperMode = true
            coroutineScope {
                val replacement = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { runtime.prepareAsset() }
                try {
                    assertTrue("replacement reached helper chmod", preparing.await(10, TimeUnit.SECONDS))
                    assertArrayEquals(corrupt, path.readBytes())
                    assertEquals(issuedTimestamp, Files.getLastModifiedTime(path.toPath()))
                } finally {
                    finish.countDown()
                }
                val replaced = replacement.await()
                assertEquals("applied", replaced.outcome)
                assertEquals(path.absolutePath, (replaced.result as JSONObject).getString("path"))
                assertArrayEquals(bytes, path.readBytes())
            }
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test fun legacyPrepareRepairsIncorrectModeAndMultipleLinks() = runTest {
        val cache = Files.createTempDirectory("adb-asset-").toFile()
        try {
            val payload = "helper payload with unsafe metadata"
            val bytes = payload.toByteArray()
            val runtime = backgroundScope.recoveryRuntime(cache, payload)
            val first = runtime.prepareAsset()
            assertEquals("applied", first.outcome)
            val metadata = first.result as JSONObject
            val path = File(metadata.getString("path"))
            val digest = metadata.getString("sha256")

            Files.setAttribute(path.toPath(), "unix:mode", 0x1a0) // 0640
            val repairedMode = runtime.prepareAsset()
            assertEquals("applied", repairedMode.outcome)
            assertLegacyAsset(repairedMode.result as JSONObject, path, bytes, digest)

            val other = cache.resolve("other-reader")
            Files.createLink(other.toPath(), path.toPath())
            val repairedLinks = runtime.prepareAsset()
            assertEquals("applied", repairedLinks.outcome)
            assertLegacyAsset(repairedLinks.result as JSONObject, path, bytes, digest)
            assertArrayEquals(bytes, other.readBytes())
        } finally {
            cache.deleteRecursively()
        }
    }

    private fun assertLegacyAsset(metadata: JSONObject, path: File, bytes: ByteArray, digest: String) {
        assertEquals(setOf("path", "sha256", "build_id"), metadata.keys().asSequence().toSet())
        assertEquals(path.absolutePath, metadata.getString("path"))
        assertEquals(digest, metadata.getString("sha256"))
        assertEquals(BuildConfig.HELPER_BUILD_ID, metadata.getString("build_id"))
        val directory = path.parentFile!!
        assertEquals(0x1c0, (Files.getAttribute(directory.toPath(), "unix:mode") as Int) and 0xfff)
        assertEquals(0x180, (Files.getAttribute(path.toPath(), "unix:mode") as Int) and 0xfff)
        assertEquals(1, Files.getAttribute(path.toPath(), "unix:nlink"))
        assertEquals(Files.getOwner(directory.toPath()), Files.getOwner(path.toPath()))
        assertArrayEquals(bytes, path.readBytes())
    }

    @Test fun lastReleaseFromAnOlderBundleRetiresOnlyKnownInactiveArtifacts() = runTest {
        val cache = Files.createTempDirectory("adb-asset-").toFile()
        try {
            val old = backgroundScope.recoveryRuntime(cache, "older payload", OLD_BUILD)
            val oldOther = backgroundScope.recoveryRuntime(cache, "older payload", OLD_BUILD)
            val (first, overlapping) = coroutineScope {
                val a = async { old.prepareLeased() }
                val b = async { oldOther.prepareLeased() }
                a.await() to b.await()
            }
            assertEquals(first.path, overlapping.path)
            assertTrue(first.lease.matches(Regex("[0-9a-f]{32}")))
            assertTrue(overlapping.lease.matches(Regex("[0-9a-f]{32}")))
            assertNotEquals(first.lease, overlapping.lease)
            assertEquals("managed-${first.sha256}", first.path.name)

            val legacy = File((old.prepareAsset().result as JSONObject).getString("path"))
            val unknown = "untracked bytes".toByteArray()
            val unknownDigest = MessageDigest.getInstance("SHA-256").digest(unknown).joinToString("") { "%02x".format(it) }
            val unowned = first.path.parentFile!!.resolve("managed-$unknownDigest").apply { writeBytes(unknown) }
            val upgraded = backgroundScope.recoveryRuntime(cache, "newer payload")
            val current = upgraded.prepareLeased()
            upgraded.release(current).assertReleased()
            assertTrue(first.path.isFile)
            assertEquals("older payload", first.path.readText())

            val restarted = backgroundScope.recoveryRuntime(cache, "newer payload")
            restarted.release(first).assertReleased()
            restarted.release(first).assertReleased()
            assertTrue(first.path.isFile)
            assertEquals("older payload", first.path.readText())
            restarted.release(overlapping).assertReleased()
            restarted.release(overlapping).assertReleased()

            assertFalse(first.path.exists())
            assertTrue(current.path.isFile)
            assertEquals("newer payload", current.path.readText())
            assertTrue(legacy.isFile)
            assertEquals("older payload", legacy.readText())
            assertTrue(unowned.isFile)
            assertArrayEquals(unknown, unowned.readBytes())
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test fun unverifiedHandoverAndUnknownReceiptsCannotRetireAnArtifact() = runTest {
        val cache = Files.createTempDirectory("adb-asset-").toFile()
        try {
            val wire = MainRecoveryWireFixture()
            val old = backgroundScope.recoveryRuntime(cache, "older payload", OLD_BUILD)
            val prior = old.prepareLeased()
            old.release(prior).assertReleased()
            val upgraded = backgroundScope.recoveryRuntime(cache, "newer payload", wire = wire)
            val current = upgraded.prepareLeased()

            upgraded.release(current.copy(lease = "0".repeat(32))).assertReleased()
            upgraded.release(current.copy(sha256 = prior.sha256)).assertReleased()
            assertTrue(prior.path.exists())

            wire.reply = { "READY 1 $OLD_BUILD 0 0 0\n".toByteArray() }
            val refused = upgraded.release(current)
            assertEquals("failed", refused.outcome)
            assertEquals("failed", refused.code)
            assertTrue(prior.path.exists())

            wire.reply = null
            upgraded.release(current).assertReleased()
            assertFalse(prior.path.exists())
            assertTrue(current.path.exists())
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test fun aRollbackPreservesItsBundleAndAnUncertainFileAtAnOwnedPath() = runTest {
        val cache = Files.createTempDirectory("adb-asset-").toFile()
        try {
            val old = backgroundScope.recoveryRuntime(cache, "older payload", OLD_BUILD)
            val prior = old.prepareLeased()
            val upgraded = backgroundScope.recoveryRuntime(cache, "newer payload")
            val current = upgraded.prepareLeased()
            upgraded.release(current).assertReleased()
            assertTrue(prior.path.exists())

            current.path.writeText("uncertain file")
            val rolledBack = backgroundScope.recoveryRuntime(cache, "older payload", OLD_BUILD)
            rolledBack.release(prior).assertReleased()
            assertEquals("older payload", prior.path.readText())
            assertTrue(current.path.isFile)
            assertEquals("uncertain file", current.path.readText())
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test fun failedManagedPublicationCanBeRetriedWithoutLeavingAReference() = runTest {
        val cache = Files.createTempDirectory("adb-asset-").toFile()
        try {
            var failPublication = true
            val asset = LocalAdbAsset(
                { cache }, { "older payload".toByteArray() }, buildId = OLD_BUILD,
            ) { file, mode ->
                if (mode == 0x180 && failPublication) throw IOException("interrupted publication")
                Files.setAttribute(file.toPath(), "unix:mode", mode)
            }
            val old = backgroundScope.recoveryRuntime(cache, "older payload", OLD_BUILD, asset = asset)
            val failed = old.request("adb.prepare", JSONObject().put("leased", true), { true })
            assertEquals("failed", failed.outcome)
            assertEquals("failed", failed.code)
            assertEquals(emptyList<String>(), cache.resolve("adb-recovery").list()!!.toList())

            failPublication = false
            val issued = old.prepareLeased()
            val upgraded = backgroundScope.recoveryRuntime(cache, "newer payload")
            upgraded.release(issued).assertReleased()
            assertFalse(issued.path.exists())
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test fun corruptOwnershipRetainsAPotentialReaderWithoutBlockingIndependentRetirement() = runTest {
        val cache = Files.createTempDirectory("adb-asset-").toFile()
        try {
            val ancestor = backgroundScope.recoveryRuntime(cache, "oldest payload", "b".repeat(64))
            val retired = ancestor.prepareLeased()
            ancestor.release(retired).assertReleased()

            val old = backgroundScope.recoveryRuntime(cache, "older payload", OLD_BUILD)
            val uncertain = old.prepareLeased()
            val ownership = cache.walkTopDown().single { it.isFile && it.name == uncertain.path.name && it != uncertain.path }
            // Simulate an ownership file that lost its last full receipt, retaining the recorded count.
            ownership.writeText(ownership.readLines().dropLast(1).joinToString("\n", postfix = "\n"))

            val upgraded = backgroundScope.recoveryRuntime(cache, "newer payload")
            val current = upgraded.prepareLeased()
            upgraded.release(current).assertReleased()
            assertFalse(retired.path.exists())
            assertTrue(uncertain.path.isFile)
            assertEquals("failed", upgraded.release(uncertain).outcome)
            assertTrue(uncertain.path.isFile)
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test fun malformedManagedArgumentsDoNotEnterLegacyPrepare() = runTest {
        val cache = Files.createTempDirectory("adb-asset-").toFile()
        val runtime = backgroundScope.recoveryRuntime(cache, "payload")
        val management = PanelAssistantManagement.of(
            read = { error("unexpected snapshot") }, write = { _, _ -> error("unexpected settings") }, localAdb = runtime,
        )
        val requests = PanelAssistantManagementRequests(backgroundScope, management,
            PanelAssistantSession(5, "granted", listOf("management", "local_adb"), "1"), { 0L })
        try {
            for ((index, args) in listOf(JSONArray(), "true", JSONObject.NULL, JSONObject().put("leased", false),
                JSONObject().put("leased", true).put("extra", true)).withIndex()) {
                val body = JSONObject().put("kind", "manage").put("command_id", "prepare-$index")
                    .put("session", "granted").put("op", "adb.prepare").put("deadline_ms", 10_000).put("args", args)
                val event = PanelAssistantTransportProtocol.sessionEvent(
                    JSONObject().put("type", "event").put("id", 1).put("event", body), 1L,
                ) as PanelAssistantSessionEvent.Manage
                requests.onRequest(event)
                runCurrent()

                val answer = JSONObject(requireNotNull(requests.next(1)))
                assertEquals("refused", answer.getString("outcome"))
                assertEquals("invalid_value", answer.getString("code"))
            }
            assertFalse(cache.resolve("adb-recovery").exists())
        } finally {
            requests.close()
            cache.deleteRecursively()
        }
    }

    private data class ManagedHelper(val path: File, val sha256: String, val lease: String)

    private fun CoroutineScope.recoveryRuntime(
        cache: File, payload: String, buildId: String = BuildConfig.HELPER_BUILD_ID,
        wire: MainRecoveryWireFixture = MainRecoveryWireFixture(),
        asset: LocalAdbAsset = LocalAdbAsset(
            { cache }, { payload.toByteArray() }, buildId = buildId,
        ) { file, mode ->
            Files.setAttribute(file.toPath(), "unix:mode", mode)
        },
    ): LocalAdbRuntime {
        if (buildId != BuildConfig.HELPER_BUILD_ID) {
            wire.reply = { "READY 1 $buildId 0 0 0\n".toByteArray() }
        }
        return LocalAdbRuntime(this, RootLocalAdbEndpoint(wire.client), { false }, asset::prepare, { false },
            migrationDue = { false }, recoveryAsset = asset).apply { session("granted", true) }
    }

    private suspend fun LocalAdbRuntime.prepareLeased(): ManagedHelper {
        val answer = request("adb.prepare", JSONObject().put("leased", true), { true })
        assertEquals("applied", answer.outcome)
        val result = answer.result as JSONObject
        return ManagedHelper(File(result.getString("path")), result.getString("sha256"), result.getString("lease"))
    }

    private suspend fun LocalAdbRuntime.release(receipt: ManagedHelper): PanelAssistantManageReply =
        request("adb.release", JSONObject().put("sha256", receipt.sha256).put("lease", receipt.lease), { true })

    private fun PanelAssistantManageReply.assertReleased() {
        assertEquals("applied", outcome)
        assertTrue((result as JSONObject).getBoolean("released"))
    }

    private companion object {
        val OLD_BUILD = "a".repeat(64)
    }

    private fun CoroutineScope.runtime(asset: LocalAdbAsset) = LocalAdbRuntime(
        scope = this,
        endpoint = RootLocalAdbEndpoint(MainRecoveryWireFixture().client),
        hardened = { false },
        prepare = asset::prepare,
        bootstrap = { error("preparing the asset must not bootstrap the helper") },
        migrationDue = { false },
    ).apply { session("granted", true) }

    private suspend fun LocalAdbRuntime.prepareAsset() = request("adb.prepare", JSONObject(), { true })
}
