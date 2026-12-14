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
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LocalAdbAssetTest {
    @Test fun preparedAssetClearsInheritedSetgidAndMeetsTheExistingBootstrapContract() {
        val cache = Files.createTempDirectory("adb-asset-").toFile()
        try {
            val directory = cache.resolve("adb-recovery").apply { mkdir() }
            Files.setAttribute(directory.toPath(), "unix:mode", 0x5c0) // 02700
            val bytes = "verified helper payload".toByteArray()
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            val asset = LocalAdbAsset({ cache }, { bytes }) { file, mode ->
                Files.setAttribute(file.toPath(), "unix:mode", mode)
            }
            repeat(2) {
                val prepared = asset.prepare()
                val path = java.io.File(prepared.getString("path"))
                assertEquals(0x1c0, (Files.getAttribute(directory.toPath(), "unix:mode") as Int) and 0xfff)
                assertEquals(0x180, (Files.getAttribute(path.toPath(), "unix:mode") as Int) and 0xfff)
                assertArrayEquals(bytes, path.readBytes())
                assertEquals(hash, prepared.getString("sha256"))
                assertEquals(directory.resolve("helper-$hash"), path)
            }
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

    @Test fun earlierIssuedPathRemainsReadableAndUnchangedDuringPrepare() = runTest {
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
            // Give the issued file a known timestamp so an in-place rewrite is observable.
            Files.setLastModifiedTime(path.toPath(), FileTime.fromMillis(1_000))
            val issuedTimestamp = Files.getLastModifiedTime(path.toPath())

            pauseHelperMode = true
            coroutineScope {
                val replacement = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { runtime.prepareAsset() }
                try {
                    assertTrue("replacement reached helper chmod", preparing.await(10, TimeUnit.SECONDS))
                    assertArrayEquals(bytes, path.readBytes())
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
