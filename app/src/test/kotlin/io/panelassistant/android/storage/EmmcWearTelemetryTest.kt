package io.panelassistant.android.storage

import io.panelassistant.android.testsupport.TestSources
import io.panelassistant.android.testsupport.scratchDirectory
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EmmcWearTelemetryTest {

    @Test fun preEolInfoAcceptsBoth0xPrefixedAndBareHexAcrossKernels() {
        // Linux 4.4 (Sonoff Android 8.1) emits bare hex; Linux 4.19/6.1 (TPA10, WF1589T) emits 0x-prefixed.
        assertEquals(1, parsePreEolInfo("01"))
        assertEquals(1, parsePreEolInfo("1"))
        assertEquals(1, parsePreEolInfo("0x01\n"))
        assertEquals(1, parsePreEolInfo("0X01"))
        assertEquals(2, parsePreEolInfo("02"))
        assertEquals(2, parsePreEolInfo("0x02"))
        assertEquals(3, parsePreEolInfo("03\n"))
        assertEquals(3, parsePreEolInfo("0x03"))

        assertEquals("normal", preEolStateLabel(parsePreEolInfo("01")))
        assertEquals("warning", preEolStateLabel(parsePreEolInfo("0x02")))
        assertEquals("urgent", preEolStateLabel(parsePreEolInfo("0x03")))

        for (invalid in listOf(null, "", "   ", "0", "00", "0x00", "04", "0x04", "0xff", "normal", "-1", "0x100")) {
            assertNull("expected invalid pre_eol_info to be rejected: $invalid", parsePreEolInfo(invalid))
        }
    }

    @Test fun lifeTimeParsingHandles0xBareHexCommaFormAndWearWarningThresholds() {
        assertEquals(1 to 2, parseLifeTime("0x01 0x02\n"))
        assertEquals(2 to 10, parseLifeTime("02 0a"))
        assertEquals(8 to 0, parseLifeTime("0x08,0x00"))
        assertEquals(0 to 11, parseLifeTime("00 0b"))
        assertEquals(11 to 0, parseLifeTime("0x0b 0x00"))
        assertEquals(11 to 11, parseLifeTime("0x0b,0x0b"))

        assertEquals("0-10%", wearPercentBand(1, 0))
        assertEquals("10-20%", wearPercentBand(1, 2))
        assertEquals("70-80%", wearPercentBand(8, 2))
        assertEquals("90-100%", wearPercentBand(2, 10))
        assertEquals(">100%", wearPercentBand(0, 11))
        assertNull(wearPercentBand(0, 0))

        assertFalse(isWearWarning(preEolInfo = 1, lifeTimeTypeA = 7, lifeTimeTypeB = 6))
        assertTrue(isWearWarning(preEolInfo = 1, lifeTimeTypeA = 8, lifeTimeTypeB = 1))
        assertTrue(isWearWarning(preEolInfo = 2, lifeTimeTypeA = 1, lifeTimeTypeB = 1))
        assertTrue(isWearWarning(preEolInfo = 3, lifeTimeTypeA = null, lifeTimeTypeB = null))

        for (invalid in listOf(null, "", "0x01", "0x01 0x02 0x03", "0x0c 0x01", "0x01 0x0c", "0x01 zz")) {
            assertNull("expected invalid life_time to be rejected: $invalid", parseLifeTime(invalid))
        }
    }

    @Test fun procMountsResolvesDmAndMmcblkDataDevicesSymlinksDirsyncAndRejectsTraversal() {
        // Android 14 metadata-encrypted /data on dm-42 with dirsync.
        val dmMounts = """
            /dev/block/dm-0 / ext4 ro,seclabel,relatime 0 0
            /dev/block/dm-42 /data ext4 rw,seclabel,nosuid,nodev,noatime,dirsync,inlinecrypt 0 0
            tmpfs /data_mirror tmpfs rw,nosuid 0 0
        """.trimIndent()
        val dm = requireNotNull(parseProcMountsDataEntry(dmMounts))
        assertEquals("dm-42", dm.blockDevice)
        assertEquals("ext4", dm.filesystem)
        assertTrue(dm.dirsync)

        // Direct mmcblk*p* mount with nodirsync (must not falsely match dirsync).
        val mmcMounts = "/dev/block/mmcblk1p20 /data ext4 rw,noatime,nodirsync,discard 0 0\n"
        val mmc = requireNotNull(parseProcMountsDataEntry(mmcMounts))
        assertEquals("mmcblk1p20", mmc.blockDevice)
        assertEquals("ext4", mmc.filesystem)
        assertFalse(mmc.dirsync)

        // Symlinked /dev/block/platform/.../by-name/userdata -> /dev/block/mmcblk2p16.
        val symlinkMounts = "/dev/block/platform/ff0f0000.dwmmc/by-name/userdata /data ext4 rw,noatime,dirsync 0 0\n"
        val resolved = requireNotNull(
            parseProcMountsDataEntry(symlinkMounts) { path ->
                if (path == "/dev/block/platform/ff0f0000.dwmmc/by-name/userdata") "/dev/block/mmcblk2p16" else null
            },
        )
        assertEquals("mmcblk2p16", resolved.blockDevice)
        assertEquals("ext4", resolved.filesystem)
        assertTrue(resolved.dirsync)

        // Traversal attempt in /proc/mounts must yield null blockDevice.
        val traversal = parseProcMountsDataEntry("/dev/block/../../etc/passwd /data ext4 rw,noatime 0 0\n")
        assertNull(traversal?.blockDevice)
    }

    @Test fun collectorReadsDirectSysfsSkipsBootPseudoDevicesAndComputesDailyBurnRate() {
        val root = scratchDirectory("emmc-direct")
        try {
            val block = root.resolve("sys/block")
            val ext4 = root.resolve("sys/fs/ext4")
            val mounts = root.resolve("proc/mounts")

            // boot0/boot1/rpmb pseudo-devices sort ahead of mmcblk1 and must still be skipped.
            block.resolve("mmcblk0boot0/device/name").writeText("BOOT0\n")
            block.resolve("mmcblk0boot1/device/name").writeText("BOOT1\n")
            block.resolve("mmcblk0rpmb/device/name").writeText("RPMB\n")
            block.resolve("mmcblk1/device/name").writeText("8GTF4R\n")
            block.resolve("mmcblk1/device/manfid").writeText("0x000015\n")
            block.resolve("mmcblk1/device/life_time").writeText("0x02 0x03\n")
            block.resolve("mmcblk1/device/pre_eol_info").writeText("01\n")
            block.resolve("mmcblk1/stat").writeText("10 2 30 4 50 6 204800 8 0 9 10\n")

            ext4.resolve("dm-42/lifetime_write_kbytes").writeText("4194304\n")
            ext4.resolve("dm-42/session_write_kbytes").writeText("100000\n")
            mounts.writeText("/dev/block/dm-42 /data ext4 rw,noatime,dirsync,inlinecrypt 0 0\n")

            val helperCalls = AtomicInteger()
            val clock = AtomicLong(1_000L)
            val collector = EmmcWearCollector(
                sysBlockRoot = block,
                sysExt4Root = ext4,
                procMounts = mounts,
                helperReader = { helperCalls.incrementAndGet(); null },
                nowMs = clock::get,
            )

            val first = collector.snapshot()
            assertEquals(EmmcWearStatus.SUPPORTED, first.status)
            assertEquals(EmmcWearSource.DIRECT, first.source)
            assertEquals("mmcblk1", first.mmcDevice)
            assertEquals("8GTF4R", first.name)
            assertEquals("Samsung", first.manufacturer)
            assertEquals(2, first.lifeTimeTypeA)
            assertEquals(3, first.lifeTimeTypeB)
            assertEquals("20-30%", first.wearPercentBand)
            assertEquals(1, first.preEolInfo)
            assertEquals("normal", first.preEolState)
            assertEquals("dm-42", first.dataBlockDevice)
            assertEquals("ext4", first.dataFilesystem)
            assertEquals(true, first.dataDirsync)
            assertEquals(4_194_304L, first.ext4LifetimeWriteKbytes)
            assertEquals(100_000L, first.ext4SessionWriteKbytes)
            assertEquals(204_800L, first.mmcWrittenSectors)
            assertNull("first read has no prior baseline for daily burn rate", first.dailyWriteKbytes)
            assertFalse(first.wearWarning)
            assertEquals("direct read must not invoke helper", 0, helperCalls.get())

            // Within the 6-hour interval, cached snapshot is returned without re-reading updated sysfs.
            ext4.resolve("dm-42/session_write_kbytes").writeText("200000\n")
            clock.addAndGet(60_000L)
            assertEquals(100_000L, collector.snapshot().ext4SessionWriteKbytes)

            // After 6 hours (quarter day), +100,000 KiB yields 400,000 KiB/day.
            clock.set(1_000L + EmmcWearCollector.POLL_INTERVAL_MS)
            val second = collector.snapshot()
            assertEquals(200_000L, second.ext4SessionWriteKbytes)
            assertEquals(400_000L, second.dailyWriteKbytes)

            // Negative session delta (e.g. counter reset across reboot) produces null burn rate rather than negative.
            ext4.resolve("dm-42/session_write_kbytes").writeText("5000\n")
            clock.addAndGet(EmmcWearCollector.POLL_INTERVAL_MS)
            val afterReset = collector.snapshot()
            assertEquals(5_000L, afterReset.ext4SessionWriteKbytes)
            assertNull(afterReset.dailyWriteKbytes)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun collectorDelegatesToHelperWhenDirectSysfsIsDeniedAndSkipsExt4OnF2fs() {
        val root = scratchDirectory("emmc-helper")
        try {
            val emptyBlock = root.resolve("empty-block")
            val emptyExt4 = root.resolve("empty-ext4")
            val missingMounts = root.resolve("missing-mounts")
            val helperCalls = AtomicInteger()

            val collector = EmmcWearCollector(
                sysBlockRoot = emptyBlock,
                sysExt4Root = emptyExt4,
                procMounts = missingMounts,
                helperReader = {
                    helperCalls.incrementAndGet()
                    "EMMCSTAT mmc=mmcblk0 name=8GTF4R manfid=0x000015 life_time=0x08,0x02 pre_eol=0x02 " +
                        "data_dev=mmcblk0p65 fstype=ext4 dirsync=1 ext4_life_kb=999000 ext4_sess_kb=12345 mmc_wr_sec=654321"
                },
                nowMs = { 10_000L },
            )

            val snap = collector.snapshot()
            assertEquals(1, helperCalls.get())
            assertEquals(EmmcWearStatus.SUPPORTED, snap.status)
            assertEquals(EmmcWearSource.HELPER, snap.source)
            assertEquals("mmcblk0", snap.mmcDevice)
            assertEquals("8GTF4R", snap.name)
            assertEquals("Samsung", snap.manufacturer)
            assertEquals("70-80%", snap.wearPercentBand)
            assertEquals(2, snap.preEolInfo)
            assertEquals("warning", snap.preEolState)
            assertEquals("mmcblk0p65", snap.dataBlockDevice)
            assertEquals("ext4", snap.dataFilesystem)
            assertEquals(true, snap.dataDirsync)
            assertEquals(999_000L, snap.ext4LifetimeWriteKbytes)
            assertEquals(12_345L, snap.ext4SessionWriteKbytes)
            assertEquals(654_321L, snap.mmcWrittenSectors)
            assertTrue(snap.wearWarning)

            // f2fs skips /sys/fs/ext4 even when files happen to exist there, preserving JEDEC + sector writes.
            val f2fsBlock = root.resolve("f2fs/block")
            val f2fsExt4 = root.resolve("f2fs/ext4")
            val f2fsMounts = root.resolve("f2fs/mounts")
            f2fsBlock.resolve("mmcblk0/device/name").writeText("8GTF4R\n")
            f2fsBlock.resolve("mmcblk0/device/life_time").writeText("0x01 0x01\n")
            f2fsBlock.resolve("mmcblk0/device/pre_eol_info").writeText("0x01\n")
            f2fsBlock.resolve("mmcblk0/stat").writeText("1 2 3 4 5 6 77777 8 0 9 10\n")
            f2fsExt4.resolve("mmcblk0p20/lifetime_write_kbytes").writeText("999999\n")
            f2fsMounts.writeText("/dev/block/mmcblk0p20 /data f2fs rw,noatime,discard 0 0\n")

            val f2fsSnap = EmmcWearCollector(
                sysBlockRoot = f2fsBlock,
                sysExt4Root = f2fsExt4,
                procMounts = f2fsMounts,
                helperReader = { null },
                nowMs = { 20_000L },
            ).snapshot()
            assertEquals(EmmcWearStatus.SUPPORTED, f2fsSnap.status)
            assertEquals("f2fs", f2fsSnap.dataFilesystem)
            assertNull("f2fs must not read /sys/fs/ext4 counters", f2fsSnap.ext4LifetimeWriteKbytes)
            assertEquals(77_777L, f2fsSnap.mmcWrittenSectors)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun rootlessEnforcingPanelDegradesCleanlyToStatFsOnlyAndCachesUnsupportedProbe() {
        val root = scratchDirectory("emmc-unsupported")
        try {
            val helperCalls = AtomicInteger()
            val clock = AtomicLong(1_000L)
            val collector = EmmcWearCollector(
                sysBlockRoot = root.resolve("denied-block"),
                sysExt4Root = root.resolve("denied-ext4"),
                procMounts = root.resolve("denied-mounts"),
                helperReader = { helperCalls.incrementAndGet(); null },
                nowMs = clock::get,
            )

            val first = collector.snapshot()
            assertEquals(EmmcWearStatus.UNSUPPORTED, first.status)
            assertEquals(EmmcWearSource.NONE, first.source)
            assertFalse(first.wearWarning)
            assertEquals(1, helperCalls.get())

            // Within the 6-hour poll interval, denied probe stays cached without retrying helper/sysfs.
            clock.addAndGet(EmmcWearCollector.POLL_INTERVAL_MS - 1L)
            val cached = collector.snapshot()
            assertEquals(EmmcWearStatus.UNSUPPORTED, cached.status)
            assertEquals("must not retry denied helper/sysfs probes inside poll interval", 1, helperCalls.get())

            // PanelStorageUsage preserves StatFs headroom alongside the unsupported eMMC status.
            val paths = StorageUsagePaths(
                apk = emptyList(),
                compiledCode = null,
                database = root.resolve("db/ha-paneld.db"),
                data = root,
                cache = root.resolve("cache"),
                files = root.resolve("files"),
                noBackup = root.resolve("no_backup"),
            )
            val usageJson = measurePanelStorage(
                paths = paths,
                measuredAtMs = 42L,
                availableBytes = 3_900_000_000L,
                totalBytes = 6_700_000_000L,
                nowMs = { 0L },
                emmc = first,
            ).json()
            assertEquals(3_900_000_000L, usageJson.getLong("available_bytes"))
            assertEquals(6_700_000_000L, usageJson.getLong("total_bytes"))
            val emmcJson = usageJson.getJSONObject("emmc")
            assertEquals("unsupported", emmcJson.getString("status"))
            assertEquals("none", emmcJson.getString("source"))
            assertFalse(emmcJson.getBoolean("wear_warning"))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun readableWriteCounterStillFallsBackToHelperForDeniedJedecHealth() {
        val root = scratchDirectory("emmc-partial-direct")
        try {
            val block = root.resolve("sys/block")
            val ext4 = root.resolve("sys/fs/ext4")
            val mounts = root.resolve("proc/mounts")

            // Direct sysfs exposes /data ext4 write counters and block stat sectors,
            // while JEDEC life_time and pre_eol_info are SELinux-denied (missing here).
            block.resolve("mmcblk0/device/name").writeText("8GTF4R\n")
            block.resolve("mmcblk0/stat").writeText("1 2 3 4 5 6 204800 8 0 9 10\n")
            ext4.resolve("dm-42/lifetime_write_kbytes").writeText("4194304\n")
            ext4.resolve("dm-42/session_write_kbytes").writeText("100000\n")
            mounts.writeText("/dev/block/dm-42 /data ext4 rw,noatime,dirsync,inlinecrypt 0 0\n")

            val helperCalls = AtomicInteger()
            val helperReply = AtomicReference<String?>(null)
            val clock = AtomicLong(1_000L)
            val collector = EmmcWearCollector(
                sysBlockRoot = block,
                sysExt4Root = ext4,
                procMounts = mounts,
                helperReader = {
                    helperCalls.incrementAndGet()
                    helperReply.get()
                },
                nowMs = clock::get,
            )

            // Transient helper absence keeps the readable partial direct fields rather than discarding them.
            val partial = collector.snapshot()
            assertEquals("must attempt helper when direct JEDEC files are missing", 1, helperCalls.get())
            assertEquals(EmmcWearStatus.SUPPORTED, partial.status)
            assertEquals(EmmcWearSource.DIRECT, partial.source)
            assertNull(partial.preEolInfo)
            assertNull(partial.lifeTimeTypeA)
            assertEquals(4_194_304L, partial.ext4LifetimeWriteKbytes)
            assertEquals(100_000L, partial.ext4SessionWriteKbytes)
            assertEquals(204_800L, partial.mmcWrittenSectors)

            // Once the helper answers with JEDEC health, the next poll merges helper JEDEC with direct write counters.
            helperReply.set(
                "EMMCSTAT mmc=mmcblk0 name=8GTF4R manfid=0x000015 life_time=0x08,0x02 pre_eol=0x02 " +
                    "data_dev=? fstype=? dirsync=? ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=?",
            )
            clock.addAndGet(EmmcWearCollector.POLL_INTERVAL_MS)
            val merged = collector.snapshot()
            assertEquals(2, helperCalls.get())
            assertEquals(EmmcWearStatus.SUPPORTED, merged.status)
            assertEquals(EmmcWearSource.HELPER, merged.source)
            assertEquals(8, merged.lifeTimeTypeA)
            assertEquals(2, merged.lifeTimeTypeB)
            assertEquals("70-80%", merged.wearPercentBand)
            assertEquals(2, merged.preEolInfo)
            assertEquals("warning", merged.preEolState)
            assertTrue(merged.wearWarning)
            assertEquals("Samsung", merged.manufacturer)
            assertEquals("dm-42", merged.dataBlockDevice)
            assertEquals("ext4", merged.dataFilesystem)
            assertEquals(true, merged.dataDirsync)
            assertEquals(4_194_304L, merged.ext4LifetimeWriteKbytes)
            assertEquals(100_000L, merged.ext4SessionWriteKbytes)
            assertEquals(204_800L, merged.mmcWrittenSectors)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun transientHelperTimeoutDoesNotPermanentlySuppressLifetimeHealth() {
        val root = scratchDirectory("emmc-helper-recovery")
        try {
            val helperCalls = AtomicInteger()
            val helperReply = AtomicReference<String?>(
                "EMMCSTAT mmc=mmcblk0 name=8GTF4R manfid=0x000015 life_time=0x02,0x03 pre_eol=0x01 " +
                    "data_dev=dm-7 fstype=ext4 dirsync=1 ext4_life_kb=2000000 ext4_sess_kb=100000 mmc_wr_sec=50000",
            )
            val clock = AtomicLong(1_000L)
            val collector = EmmcWearCollector(
                sysBlockRoot = root.resolve("denied-block"),
                sysExt4Root = root.resolve("denied-ext4"),
                procMounts = root.resolve("denied-mounts"),
                helperReader = {
                    helperCalls.incrementAndGet()
                    helperReply.get()
                },
                nowMs = clock::get,
            )

            // Sample 1: good helper sample.
            val good = collector.snapshot()
            assertEquals(EmmcWearStatus.SUPPORTED, good.status)
            assertEquals(EmmcWearSource.HELPER, good.source)
            assertEquals(1, good.preEolInfo)
            assertEquals(100_000L, good.ext4SessionWriteKbytes)

            // Sample 2: transient helper timeout after the poll interval.
            helperReply.set(null)
            clock.addAndGet(EmmcWearCollector.POLL_INTERVAL_MS)
            val timedOut = collector.snapshot()
            assertEquals(EmmcWearStatus.UNSUPPORTED, timedOut.status)
            assertEquals(EmmcWearSource.NONE, timedOut.source)
            assertEquals(2, helperCalls.get())

            // Sample 3: helper recovers on the next poll; lifetime health is restored instead of permanently suppressed.
            helperReply.set(
                "EMMCSTAT mmc=mmcblk0 name=8GTF4R manfid=0x000015 life_time=0x03,0x03 pre_eol=0x02 " +
                    "data_dev=dm-7 fstype=ext4 dirsync=1 ext4_life_kb=2200000 ext4_sess_kb=300000 mmc_wr_sec=75000",
            )
            clock.addAndGet(EmmcWearCollector.POLL_INTERVAL_MS)
            val recovered = collector.snapshot()
            assertEquals(3, helperCalls.get())
            assertEquals(EmmcWearStatus.SUPPORTED, recovered.status)
            assertEquals(EmmcWearSource.HELPER, recovered.source)
            assertEquals(3, recovered.lifeTimeTypeA)
            assertEquals(2, recovered.preEolInfo)
            assertEquals("warning", recovered.preEolState)
            assertTrue(recovered.wearWarning)
            // +200,000 KiB over 12 hours (2 poll intervals) -> 400,000 KiB/day.
            assertEquals(400_000L, recovered.dailyWriteKbytes)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun readableLifetimeWithDeniedSessionCounterStillFallsBackToHelperForDailyBurnRate() {
        val root = scratchDirectory("emmc-ext4-partial-session")
        try {
            val block = root.resolve("sys/block")
            val ext4 = root.resolve("sys/fs/ext4")
            val mounts = root.resolve("proc/mounts")

            // Direct sysfs exposes JEDEC health + ext4 lifetime_write_kbytes, while session_write_kbytes is denied.
            block.resolve("mmcblk0/device/name").writeText("8GTF4R\n")
            block.resolve("mmcblk0/device/life_time").writeText("0x02 0x03\n")
            block.resolve("mmcblk0/device/pre_eol_info").writeText("0x01\n")
            ext4.resolve("dm-42/lifetime_write_kbytes").writeText("4194304\n")
            mounts.writeText("/dev/block/dm-42 /data ext4 rw,noatime,dirsync 0 0\n")

            val helperCalls = AtomicInteger()
            val helperSessionKb = AtomicLong(100_000L)
            val clock = AtomicLong(1_000L)
            val collector = EmmcWearCollector(
                sysBlockRoot = block,
                sysExt4Root = ext4,
                procMounts = mounts,
                helperReader = {
                    helperCalls.incrementAndGet()
                    "EMMCSTAT mmc=mmcblk0 name=8GTF4R manfid=0x000015 life_time=0x02,0x03 pre_eol=0x01 " +
                        "data_dev=dm-42 fstype=ext4 dirsync=1 ext4_life_kb=4194304 ext4_sess_kb=${helperSessionKb.get()} mmc_wr_sec=?"
                },
                nowMs = clock::get,
            )

            val first = collector.snapshot()
            assertEquals("must consult helper when ext4 session_write_kbytes is denied directly", 1, helperCalls.get())
            assertEquals(EmmcWearStatus.SUPPORTED, first.status)
            assertEquals(EmmcWearSource.HELPER, first.source)
            assertEquals(4_194_304L, first.ext4LifetimeWriteKbytes)
            assertEquals(100_000L, first.ext4SessionWriteKbytes)

            helperSessionKb.set(200_000L)
            clock.addAndGet(EmmcWearCollector.POLL_INTERVAL_MS)
            val second = collector.snapshot()
            assertEquals(2, helperCalls.get())
            assertEquals(200_000L, second.ext4SessionWriteKbytes)
            assertEquals(400_000L, second.dailyWriteKbytes)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun missingDeviceNameOrDeviceDirStillReadsIndependentStatSectorsForF2fsFallback() {
        val root = scratchDirectory("emmc-no-device-name")
        try {
            val block = root.resolve("sys/block")
            val ext4 = root.resolve("sys/fs/ext4")
            val mounts = root.resolve("proc/mounts")

            // Case 1: device/name is absent while JEDEC and stat are readable on f2fs.
            block.resolve("mmcblk0/device/life_time").writeText("0x01 0x02\n")
            block.resolve("mmcblk0/device/pre_eol_info").writeText("0x01\n")
            block.resolve("mmcblk0/stat").writeText("1 2 3 4 5 6 77777 8 0 9 10\n")
            mounts.writeText("/dev/block/mmcblk0p20 /data f2fs rw,noatime,discard 0 0\n")

            val helperCalls = AtomicInteger()
            val withJedec = EmmcWearCollector(
                sysBlockRoot = block,
                sysExt4Root = ext4,
                procMounts = mounts,
                helperReader = { helperCalls.incrementAndGet(); null },
                nowMs = { 10_000L },
            ).snapshot()
            assertEquals(EmmcWearStatus.SUPPORTED, withJedec.status)
            assertEquals(EmmcWearSource.DIRECT, withJedec.source)
            assertEquals("mmcblk0", withJedec.mmcDevice)
            assertNull(withJedec.name)
            assertEquals(1, withJedec.preEolInfo)
            assertEquals(77_777L, withJedec.mmcWrittenSectors)
            assertEquals("complete f2fs JEDEC+stat read must not require device/name or helper", 0, helperCalls.get())

            // Case 2: device/ directory is completely absent while stat sectors remain readable on f2fs.
            val statOnlyBlock = root.resolve("stat-only/block")
            statOnlyBlock.resolve("mmcblk0/stat").writeText("1 2 3 4 5 6 88888 8 0 9 10\n")
            val statOnly = EmmcWearCollector(
                sysBlockRoot = statOnlyBlock,
                sysExt4Root = ext4,
                procMounts = mounts,
                helperReader = { null },
                nowMs = { 20_000L },
            ).snapshot()
            assertEquals(EmmcWearStatus.SUPPORTED, statOnly.status)
            assertEquals(EmmcWearSource.DIRECT, statOnly.source)
            assertEquals("mmcblk0", statOnly.mmcDevice)
            assertNull(statOnly.name)
            assertNull(statOnly.preEolInfo)
            assertEquals("f2fs", statOnly.dataFilesystem)
            assertEquals(88_888L, statOnly.mmcWrittenSectors)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun sdCardAtLowerMmcIndexDoesNotHideEmmcBackingDataOrExposingLifeTime() {
        val root = scratchDirectory("emmc-sd-vs-emmc")
        try {
            val block = root.resolve("sys/block")
            val ext4 = root.resolve("sys/fs/ext4")
            val mounts = root.resolve("proc/mounts")

            // SD card at mmcblk0 (no life_time), eMMC at mmcblk1 (has life_time).
            block.resolve("mmcblk0/device/name").writeText("SD32G\n")
            block.resolve("mmcblk0/device/manfid").writeText("0x000003\n")
            block.resolve("mmcblk0/stat").writeText("1 2 3 4 5 6 11111 8 0 9 10\n")

            block.resolve("mmcblk1/device/name").writeText("CJNB4R\n")
            block.resolve("mmcblk1/device/manfid").writeText("0x000015\n")
            block.resolve("mmcblk1/device/life_time").writeText("0x01 0x02\n")
            block.resolve("mmcblk1/device/pre_eol_info").writeText("0x01\n")
            block.resolve("mmcblk1/stat").writeText("1 2 3 4 5 6 987654 8 0 9 10\n")

            // Case 1: direct /data partition on mmcblk1p20 selects mmcblk1 over SD card mmcblk0.
            mounts.writeText("/dev/block/mmcblk1p20 /data f2fs rw,noatime 0 0\n")
            val directPartition = EmmcWearCollector(
                sysBlockRoot = block,
                sysExt4Root = ext4,
                procMounts = mounts,
                helperReader = { error("direct complete read must not call helper") },
                nowMs = { 10_000L },
            ).snapshot()
            assertEquals(EmmcWearSource.DIRECT, directPartition.source)
            assertEquals("mmcblk1", directPartition.mmcDevice)
            assertEquals("CJNB4R", directPartition.name)
            assertEquals(1, directPartition.lifeTimeTypeA)
            assertEquals(2, directPartition.lifeTimeTypeB)
            assertEquals(987_654L, directPartition.mmcWrittenSectors)

            // Case 2: stacked dm-42 -> dm-10 -> mmcblk1p20 selects mmcblk1 even when mmcblk0 has life_time
            // and mmcblk1 has no life_time.
            Files.createDirectories(block.resolve("dm-42/slaves"))
            Files.createDirectories(block.resolve("dm-10/slaves"))
            Files.createSymbolicLink(block.resolve("dm-42/slaves/dm-10"), block.resolve("dm-10"))
            Files.createSymbolicLink(block.resolve("dm-10/slaves/mmcblk1p20"), block.resolve("mmcblk1"))
            block.resolve("mmcblk0/device/life_time").writeText("0x04 0x05\n")
            Files.delete(block.resolve("mmcblk1/device/life_time"))
            mounts.writeText("/dev/block/dm-42 /data ext4 rw,noatime,dirsync 0 0\n")
            ext4.resolve("dm-42/lifetime_write_kbytes").writeText("4000\n")
            ext4.resolve("dm-42/session_write_kbytes").writeText("500\n")

            val dmBacked = EmmcWearCollector(
                sysBlockRoot = block,
                sysExt4Root = ext4,
                procMounts = mounts,
                helperReader = { null },
                nowMs = { 20_000L },
            ).snapshot()
            assertEquals("mmcblk1", dmBacked.mmcDevice)
            assertEquals("CJNB4R", dmBacked.name)
            assertNull(dmBacked.lifeTimeTypeA)
            assertEquals(987_654L, dmBacked.mmcWrittenSectors)

            // Case 3: cyclic dm slaves fail soft to life_time preference without looping.
            Files.delete(block.resolve("mmcblk0/device/life_time"))
            block.resolve("mmcblk1/device/life_time").writeText("0x01 0x02\n")
            Files.delete(block.resolve("dm-10/slaves/mmcblk1p20"))
            Files.createSymbolicLink(block.resolve("dm-10/slaves/dm-42"), block.resolve("dm-42"))
            val lifeTimeFallback = EmmcWearCollector(
                sysBlockRoot = block,
                sysExt4Root = ext4,
                procMounts = mounts,
                helperReader = { error("direct complete read must not call helper") },
                nowMs = { 30_000L },
            ).snapshot()
            assertEquals(EmmcWearSource.DIRECT, lifeTimeFallback.source)
            assertEquals("mmcblk1", lifeTimeFallback.mmcDevice)
            assertEquals("CJNB4R", lifeTimeFallback.name)
            assertEquals(1, lifeTimeFallback.lifeTimeTypeA)

            // Case 4: known /data backing device (mmcblk2p1) unreadable directly must not substitute SD card mmcblk0;
            // delegates cleanly to helper.
            mounts.writeText("/dev/block/mmcblk2p1 /data f2fs rw,noatime 0 0\n")
            val helperCalls = AtomicInteger()
            val helperBacked = EmmcWearCollector(
                sysBlockRoot = block,
                sysExt4Root = ext4,
                procMounts = mounts,
                helperReader = {
                    helperCalls.incrementAndGet()
                    "EMMCSTAT mmc=mmcblk2 name=EMMC2 manfid=0x000015 life_time=0x02,0x02 pre_eol=0x01 " +
                        "data_dev=mmcblk2p1 fstype=f2fs dirsync=0 ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=44444"
                },
                nowMs = { 40_000L },
            ).snapshot()
            assertEquals(1, helperCalls.get())
            assertEquals(EmmcWearSource.HELPER, helperBacked.source)
            assertEquals("mmcblk2", helperBacked.mmcDevice)
            assertEquals("EMMC2", helperBacked.name)
            assertEquals(44_444L, helperBacked.mmcWrittenSectors)

            // Case 5: if direct read saw SD card mmcblk0 (no life_time, no dm slaves) and helper returns eMMC mmcblk1
            // with missing name/stat, merge must not copy SD card fields onto mmcblk1.
            Files.delete(block.resolve("mmcblk1/device/life_time"))
            mounts.writeText("/dev/block/dm-42 /data ext4 rw,noatime 0 0\n")
            val mergedNoCrossContam = EmmcWearCollector(
                sysBlockRoot = block,
                sysExt4Root = ext4,
                procMounts = mounts,
                helperReader = {
                    "EMMCSTAT mmc=mmcblk1 name=? manfid=0x000015 life_time=0x03,0x03 pre_eol=0x01 " +
                        "data_dev=? fstype=? dirsync=? ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=?"
                },
                nowMs = { 50_000L },
            ).snapshot()
            assertEquals(EmmcWearSource.HELPER, mergedNoCrossContam.source)
            assertEquals("mmcblk1", mergedNoCrossContam.mmcDevice)
            assertNull("must not leak SD card mmcblk0 name onto mmcblk1", mergedNoCrossContam.name)
            assertNull("must not leak SD card mmcblk0 sectors onto mmcblk1", mergedNoCrossContam.mmcWrittenSectors)
            assertEquals("dm-42", mergedNoCrossContam.dataBlockDevice)
            assertEquals(4_000L, mergedNoCrossContam.ext4LifetimeWriteKbytes)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun helperKnownDataPartitionWithMissingMmcDropsDirectSdCardAndPreservesExt4() {
        val root = scratchDirectory("emmc-asymmetric-partition")
        try {
            val block = root.resolve("sys/block")
            val ext4 = root.resolve("sys/fs/ext4")
            val mounts = root.resolve("proc/mounts")

            // Direct read cannot resolve /dev/block/by-name/userdata (SELinux denied) and sees SD card mmcblk0.
            block.resolve("mmcblk0/device/name").writeText("SD32G\n")
            block.resolve("mmcblk0/device/manfid").writeText("0x000003\n")
            block.resolve("mmcblk0/stat").writeText("1 2 3 4 5 6 11111 8 0 9 10\n")
            mounts.writeText("/dev/block/by-name/userdata /data f2fs rw,noatime 0 0\n")

            // Case 1 (f2fs): helper resolves data_dev=mmcblk2p1 with mmc=? -> SD mmcblk0 must be dropped,
            // leaving UNSUPPORTED/NONE instead of reporting SD card sectors as supported eMMC wear.
            val f2fsSnap = EmmcWearCollector(
                sysBlockRoot = block,
                sysExt4Root = ext4,
                procMounts = mounts,
                resolveSymlink = { null },
                helperReader = {
                    "EMMCSTAT mmc=? name=? manfid=? life_time=? pre_eol=? " +
                        "data_dev=mmcblk2p1 fstype=f2fs dirsync=0 ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=?"
                },
                nowMs = { 10_000L },
            ).snapshot()
            assertEquals(EmmcWearStatus.UNSUPPORTED, f2fsSnap.status)
            assertEquals(EmmcWearSource.NONE, f2fsSnap.source)
            assertNull("must not fall back to SD card mmcblk0", f2fsSnap.mmcDevice)
            assertNull("must not leak SD card name", f2fsSnap.name)
            assertNull("must not leak SD card written sectors", f2fsSnap.mmcWrittenSectors)
            assertEquals("mmcblk2p1", f2fsSnap.dataBlockDevice)
            assertEquals("f2fs", f2fsSnap.dataFilesystem)

            // Case 2 (ext4): helper resolves data_dev=mmcblk2p1 and ext4 counters with mmc=? -> SD mmcblk0 is
            // dropped while ext4 lifetime/session counters and mount flags are preserved.
            mounts.writeText("/dev/block/by-name/userdata /data ext4 rw,noatime,dirsync 0 0\n")
            val ext4Snap = EmmcWearCollector(
                sysBlockRoot = block,
                sysExt4Root = ext4,
                procMounts = mounts,
                resolveSymlink = { null },
                helperReader = {
                    "EMMCSTAT mmc=? name=? manfid=? life_time=? pre_eol=? " +
                        "data_dev=mmcblk2p1 fstype=ext4 dirsync=1 ext4_life_kb=4194304 ext4_sess_kb=100000 mmc_wr_sec=?"
                },
                nowMs = { 20_000L },
            ).snapshot()
            assertEquals(EmmcWearStatus.SUPPORTED, ext4Snap.status)
            assertEquals(EmmcWearSource.HELPER, ext4Snap.source)
            assertNull("must not fall back to SD card mmcblk0", ext4Snap.mmcDevice)
            assertNull("must not leak SD card written sectors", ext4Snap.mmcWrittenSectors)
            assertEquals("mmcblk2p1", ext4Snap.dataBlockDevice)
            assertEquals("ext4", ext4Snap.dataFilesystem)
            assertEquals(true, ext4Snap.dataDirsync)
            assertEquals(4_194_304L, ext4Snap.ext4LifetimeWriteKbytes)
            assertEquals(100_000L, ext4Snap.ext4SessionWriteKbytes)

            // Case 3 (direct ext4 preserved): direct read ext4 via dm-42 + SD mmcblk0, helper resolves
            // data_dev=mmcblk2p1 with mmc=? and ext4=? -> SD mmcblk0 is dropped while direct ext4 survives.
            mounts.writeText("/dev/block/dm-42 /data ext4 rw,noatime,dirsync 0 0\n")
            ext4.resolve("dm-42/lifetime_write_kbytes").writeText("8192\n")
            ext4.resolve("dm-42/session_write_kbytes").writeText("512\n")
            val directExt4Preserved = EmmcWearCollector(
                sysBlockRoot = block,
                sysExt4Root = ext4,
                procMounts = mounts,
                helperReader = {
                    "EMMCSTAT mmc=? name=? manfid=? life_time=? pre_eol=? " +
                        "data_dev=mmcblk2p1 fstype=ext4 dirsync=1 ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=?"
                },
                nowMs = { 30_000L },
            ).snapshot()
            assertEquals(EmmcWearStatus.SUPPORTED, directExt4Preserved.status)
            assertNull("must not leak SD card mmcblk0", directExt4Preserved.mmcDevice)
            assertNull("must not leak SD card sectors", directExt4Preserved.mmcWrittenSectors)
            assertEquals("mmcblk2p1", directExt4Preserved.dataBlockDevice)
            assertEquals(8_192L, directExt4Preserved.ext4LifetimeWriteKbytes)
            assertEquals(512L, directExt4Preserved.ext4SessionWriteKbytes)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun ufsOrSdaDataWithSdCardPresentFollowsDataAndNeverReportsSdCard() {
        val root = scratchDirectory("emmc-ufs-sda")
        try {
            val block = root.resolve("sys/block")
            val ext4 = root.resolve("sys/fs/ext4")
            val mounts = root.resolve("proc/mounts")
            fun probe(
                resolve: (String) -> String? = { null },
                helper: () -> String? = { null },
            ) = EmmcWearCollector(block, ext4, mounts, resolve, helper, nowMs = { 10_000L }).snapshot()

            // SD card at mmcblk0 (even with life_time) must never be reported when /data sits on UFS/sd*.
            block.resolve("mmcblk0/device/name").writeText("SD32G\n")
            block.resolve("mmcblk0/device/manfid").writeText("0x000003\n")
            block.resolve("mmcblk0/device/life_time").writeText("0x01 0x01\n")
            block.resolve("mmcblk0/device/pre_eol_info").writeText("0x01\n")
            block.resolve("mmcblk0/stat").writeText("1 2 3 4 5 6 11111 8 0 9 10\n")

            // Case 1: direct /data on sda20 (ext4) reads ext4 counters from sda20 and skips SD card mmcblk0.
            ext4.resolve("sda20/lifetime_write_kbytes").writeText("777777\n")
            ext4.resolve("sda20/session_write_kbytes").writeText("8888\n")
            mounts.writeText("/dev/block/sda20 /data ext4 rw,noatime,dirsync 0 0\n")
            val directExt4 = probe()
            assertEquals(EmmcWearStatus.SUPPORTED to EmmcWearSource.DIRECT, directExt4.status to directExt4.source)
            assertNull("direct UFS ext4 must not report SD card mmcblk0", directExt4.mmcDevice)
            assertNull("direct UFS ext4 must not report SD card sectors", directExt4.mmcWrittenSectors)
            assertEquals("sda20" to "ext4", directExt4.dataBlockDevice to directExt4.dataFilesystem)
            assertEquals(true, directExt4.dataDirsync)
            assertEquals(777_777L to 8_888L, directExt4.ext4LifetimeWriteKbytes to directExt4.ext4SessionWriteKbytes)

            // Case 2: symlinked by-name/userdata -> sde38 (f2fs) degrades cleanly to UNSUPPORTED without reporting SD card.
            mounts.writeText("/dev/block/platform/soc/1d84000.ufshc/by-name/userdata /data f2fs rw,noatime 0 0\n")
            val symlinkF2fs = probe(resolve = { "/dev/block/sde38" })
            assertEquals(EmmcWearStatus.UNSUPPORTED to EmmcWearSource.NONE, symlinkF2fs.status to symlinkF2fs.source)
            assertNull(symlinkF2fs.mmcDevice)
            assertNull(symlinkF2fs.mmcWrittenSectors)
            assertEquals("sde38" to "f2fs", symlinkF2fs.dataBlockDevice to symlinkF2fs.dataFilesystem)

            // Case 3: stacked dm-30 -> dm-31 -> sda20 (ext4) follows /data without reporting SD card.
            Files.createDirectories(block.resolve("dm-30/slaves"))
            Files.createDirectories(block.resolve("dm-31/slaves"))
            Files.createSymbolicLink(block.resolve("dm-30/slaves/dm-31"), block.resolve("dm-31"))
            Files.createSymbolicLink(block.resolve("dm-31/slaves/sda20"), block.resolve("dm-31"))
            ext4.resolve("dm-30/lifetime_write_kbytes").writeText("444444\n")
            ext4.resolve("dm-30/session_write_kbytes").writeText("5555\n")
            mounts.writeText("/dev/block/dm-30 /data ext4 rw,noatime,dirsync 0 0\n")
            val dmOverUfs = probe()
            assertEquals(EmmcWearStatus.SUPPORTED to EmmcWearSource.DIRECT, dmOverUfs.status to dmOverUfs.source)
            assertNull(dmOverUfs.mmcDevice)
            assertNull(dmOverUfs.mmcWrittenSectors)
            assertEquals("dm-30", dmOverUfs.dataBlockDevice)
            assertEquals(444_444L to 5_555L, dmOverUfs.ext4LifetimeWriteKbytes to dmOverUfs.ext4SessionWriteKbytes)

            // Case 4 (asymmetric SELinux): direct cannot resolve by-name/userdata (sees SD card mmcblk0 without life_time),
            // helper resolves data_dev=sda20 with mmc=? -> merge drops SD card cleanly.
            Files.delete(block.resolve("mmcblk0/device/life_time"))
            Files.delete(block.resolve("mmcblk0/device/pre_eol_info"))
            mounts.writeText("/dev/block/by-name/userdata /data f2fs rw,noatime 0 0\n")
            val asymmetricSda = probe(helper = {
                "EMMCSTAT mmc=? name=? manfid=? life_time=? pre_eol=? " +
                    "data_dev=sda20 fstype=f2fs dirsync=0 ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=?"
            })
            assertEquals(EmmcWearStatus.UNSUPPORTED to EmmcWearSource.NONE, asymmetricSda.status to asymmetricSda.source)
            assertNull("asymmetric helper sda20 must drop direct SD card", asymmetricSda.mmcDevice)
            assertNull(asymmetricSda.mmcWrittenSectors)
            assertEquals("sda20", asymmetricSda.dataBlockDevice)

            // Case 5 (asymmetric dm slaves): app cannot read dm-99/slaves (sees SD card mmcblk0), helper resolves
            // dm-99 -> sda20 and returns mmc=? data_dev=dm-99 -> merge drops direct SD card and preserves ext4.
            mounts.writeText("/dev/block/dm-99 /data ext4 rw,noatime,dirsync 0 0\n")
            ext4.resolve("dm-99/lifetime_write_kbytes").writeText("9000\n")
            ext4.resolve("dm-99/session_write_kbytes").writeText("300\n")
            val asymmetricDm = probe(helper = {
                "EMMCSTAT mmc=? name=? manfid=? life_time=? pre_eol=? " +
                    "data_dev=dm-99 fstype=ext4 dirsync=1 ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=?"
            })
            assertEquals(EmmcWearStatus.SUPPORTED to EmmcWearSource.DIRECT, asymmetricDm.status to asymmetricDm.source)
            assertNull("asymmetric helper dm-99 with mmc=? must drop direct SD card", asymmetricDm.mmcDevice)
            assertNull(asymmetricDm.mmcWrittenSectors)
            assertEquals("dm-99", asymmetricDm.dataBlockDevice)
            assertEquals(9_000L to 300L, asymmetricDm.ext4LifetimeWriteKbytes to asymmetricDm.ext4SessionWriteKbytes)

            // Case 6 (rework): direct proves NonMmc (sda20 f2fs/ext4) or Mmc(mmcblk2) while an unresolved/older helper
            // returns data_dev=? with SD card mmc=mmcblk0 -> helper SD fields must be suppressed without losing ext4.
            val staleSdHelper = "EMMCSTAT mmc=mmcblk0 name=SD32G manfid=0x000003 life_time=? pre_eol=? " +
                "data_dev=? fstype=? dirsync=? ext4_life_kb=? ext4_sess_kb=? mmc_wr_sec=11111"
            mounts.writeText("/dev/block/sda20 /data f2fs rw,noatime 0 0\n")
            val sdaF2fsVsSdHelper = probe(helper = { staleSdHelper })
            assertEquals(EmmcWearStatus.UNSUPPORTED to EmmcWearSource.NONE, sdaF2fsVsSdHelper.status to sdaF2fsVsSdHelper.source)
            assertNull("direct sda20 f2fs must suppress unresolved helper SD card", sdaF2fsVsSdHelper.mmcDevice)
            assertNull(sdaF2fsVsSdHelper.mmcWrittenSectors)
            assertEquals("sda20", sdaF2fsVsSdHelper.dataBlockDevice)

            mounts.writeText("/dev/block/sda20 /data ext4 rw,noatime,dirsync 0 0\n")
            val sdaExt4VsSdHelper = probe(helper = { staleSdHelper })
            assertEquals(EmmcWearStatus.SUPPORTED to EmmcWearSource.DIRECT, sdaExt4VsSdHelper.status to sdaExt4VsSdHelper.source)
            assertNull("direct sda20 ext4 must suppress unresolved helper SD card", sdaExt4VsSdHelper.mmcDevice)
            assertNull(sdaExt4VsSdHelper.mmcWrittenSectors)
            assertEquals(777_777L to 8_888L, sdaExt4VsSdHelper.ext4LifetimeWriteKbytes to sdaExt4VsSdHelper.ext4SessionWriteKbytes)

            Files.delete(ext4.resolve("sda20/lifetime_write_kbytes"))
            Files.delete(ext4.resolve("sda20/session_write_kbytes"))
            val sdaHelperExt4VsSd = probe(helper = {
                "EMMCSTAT mmc=mmcblk0 name=SD32G manfid=0x000003 life_time=? pre_eol=? " +
                    "data_dev=? fstype=ext4 dirsync=1 ext4_life_kb=777777 ext4_sess_kb=8888 mmc_wr_sec=11111"
            })
            assertEquals(EmmcWearStatus.SUPPORTED to EmmcWearSource.HELPER, sdaHelperExt4VsSd.status to sdaHelperExt4VsSd.source)
            assertNull("direct sda20 must suppress helper SD card while preserving helper ext4", sdaHelperExt4VsSd.mmcDevice)
            assertNull(sdaHelperExt4VsSd.mmcWrittenSectors)
            assertEquals(777_777L to 8_888L, sdaHelperExt4VsSd.ext4LifetimeWriteKbytes to sdaHelperExt4VsSd.ext4SessionWriteKbytes)

            mounts.writeText("/dev/block/mmcblk2p1 /data f2fs rw,noatime 0 0\n")
            val otherMmcVsSdHelper = probe(helper = { staleSdHelper })
            assertEquals(EmmcWearStatus.UNSUPPORTED to EmmcWearSource.NONE, otherMmcVsSdHelper.status to otherMmcVsSdHelper.source)
            assertNull("direct mmcblk2p1 must suppress mismatched unresolved helper SD card", otherMmcVsSdHelper.mmcDevice)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun dmSlaveResolutionEnforcesMixedTwoDmCapAndFourHopBoundaries() {
        val root = scratchDirectory("emmc-dm-boundaries")
        try {
            val block = root.resolve("sys/block")
            val ext4 = root.resolve("sys/fs/ext4")
            val mounts = root.resolve("proc/mounts")
            fun probe(helper: () -> String? = { error("direct complete read must not call helper") }) =
                EmmcWearCollector(block, ext4, mounts, helperReader = helper, nowMs = { 10_000L }).snapshot()

            block.resolve("mmcblk0/device/name").writeText("SD32G\n")
            block.resolve("mmcblk0/stat").writeText("1 2 3 4 5 6 11111 8 0 9 10\n")
            block.resolve("mmcblk1/device/name").writeText("CJNB4R\n")
            block.resolve("mmcblk1/device/life_time").writeText("0x01 0x02\n")
            block.resolve("mmcblk1/device/pre_eol_info").writeText("0x01\n")
            block.resolve("mmcblk1/stat").writeText("1 2 3 4 5 6 987654 8 0 9 10\n")

            // 1. Mixed mmc + dm slaves fall back to life_time preference (mmcblk1).
            Files.createDirectories(block.resolve("dm-42/slaves"))
            Files.createDirectories(block.resolve("dm-10/slaves"))
            Files.createSymbolicLink(block.resolve("dm-42/slaves/mmcblk0p1"), block.resolve("mmcblk0"))
            Files.createSymbolicLink(block.resolve("dm-42/slaves/dm-10"), block.resolve("dm-10"))
            mounts.writeText("/dev/block/dm-42 /data f2fs rw,noatime 0 0\n")
            assertEquals("mmcblk1", probe().mmcDevice)

            // 2. Two dm slaves (both pointing to mmcblk0p1) fall back to life_time preference (mmcblk1).
            Files.delete(block.resolve("dm-42/slaves/mmcblk0p1"))
            Files.createDirectories(block.resolve("dm-11/slaves"))
            Files.createSymbolicLink(block.resolve("dm-42/slaves/dm-11"), block.resolve("dm-11"))
            Files.createSymbolicLink(block.resolve("dm-10/slaves/mmcblk0p1"), block.resolve("mmcblk0"))
            Files.createSymbolicLink(block.resolve("dm-11/slaves/mmcblk0p1"), block.resolve("mmcblk0"))
            assertEquals("mmcblk1", probe().mmcDevice)

            // 3. Slave directory entry cap: 256 partitions accepted (mmcblk0); 257th falls back to mmcblk1.
            Files.delete(block.resolve("dm-42/slaves/dm-10"))
            Files.delete(block.resolve("dm-42/slaves/dm-11"))
            for (i in 1..256) Files.createSymbolicLink(block.resolve("dm-42/slaves/mmcblk0p$i"), block.resolve("mmcblk0"))
            assertEquals("mmcblk0", probe(helper = { null }).mmcDevice)
            Files.createSymbolicLink(block.resolve("dm-42/slaves/mmcblk0p257"), block.resolve("mmcblk0"))
            assertEquals("mmcblk1", probe().mmcDevice)

            // 4. Depth boundary: 4-hop chain resolves to mmcblk0; 5-hop chain falls back to mmcblk1.
            val hops = listOf("dm-19", "dm-20", "dm-21", "dm-22", "dm-23")
            for (h in hops) Files.createDirectories(block.resolve("$h/slaves"))
            for (i in 0 until 4) {
                Files.createSymbolicLink(block.resolve("${hops[i]}/slaves/${hops[i + 1]}"), block.resolve(hops[i + 1]))
            }
            Files.createSymbolicLink(block.resolve("dm-23/slaves/mmcblk0p1"), block.resolve("mmcblk0"))
            mounts.writeText("/dev/block/dm-20 /data f2fs rw,noatime 0 0\n")
            assertEquals("4-hop dm chain must resolve to mmcblk0", "mmcblk0", probe(helper = { null }).mmcDevice)
            mounts.writeText("/dev/block/dm-19 /data f2fs rw,noatime 0 0\n")
            assertEquals("5-hop dm chain must exceed depth cap and fall back to mmcblk1", "mmcblk1", probe().mmcDevice)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun storageUsageJsonConformsToClosedOpenApiSchemaForBothSupportedAndUnsupportedEmmc() {
        // Source-text reason: openapi.json is the published API schema contract.
        val openApi = JSONObject(TestSources.asset("openapi.json").readText())
        val schemas = openApi.getJSONObject("components").getJSONObject("schemas")
        val storageUsageSchema = schemas.getJSONObject("StorageUsage")

        assertFalse(
            "StorageUsage must remain a closed schema",
            storageUsageSchema.getBoolean("additionalProperties"),
        )
        val emmcRef = storageUsageSchema.getJSONObject("properties").getJSONObject("emmc").getString("\$ref")
        assertEquals("#/components/schemas/EmmcWear", emmcRef)
        val emmcSchema = schemas.getJSONObject("EmmcWear")
        assertFalse(
            "EmmcWear must be a closed schema",
            emmcSchema.getBoolean("additionalProperties"),
        )

        val supportedSnapshot = EmmcWearSnapshot(
            status = EmmcWearStatus.SUPPORTED,
            source = EmmcWearSource.HELPER,
            mmcDevice = "mmcblk0",
            name = "8GTF4R",
            manfid = "0x000015",
            manufacturer = "Samsung",
            lifeTimeTypeA = 8,
            lifeTimeTypeB = 2,
            wearPercentBand = "70-80%",
            preEolInfo = 2,
            preEolState = "warning",
            dataBlockDevice = "dm-42",
            dataFilesystem = "ext4",
            dataDirsync = true,
            ext4LifetimeWriteKbytes = 4_194_304L,
            ext4SessionWriteKbytes = 123_456L,
            mmcWrittenSectors = 654_321L,
            dailyWriteKbytes = 400_000L,
            wearWarning = true,
        )
        val unsupportedSnapshot = EmmcWearSnapshot(
            status = EmmcWearStatus.UNSUPPORTED,
            source = EmmcWearSource.NONE,
            dataFilesystem = "ext4",
            dataDirsync = false,
        )

        for (emmc in listOf(supportedSnapshot, unsupportedSnapshot, null)) {
            val payload = StorageUsageSample(
                measuredAtMs = 1_700_000_000_000L,
                availableBytes = 3_900_000_000L,
                totalBytes = 6_700_000_000L,
                categories = emptyMap(),
                emmc = emmc,
            ).json()
            assertObjectMatchesSchema(payload, storageUsageSchema, schemas)
        }
    }

    private fun assertObjectMatchesSchema(
        obj: JSONObject,
        schema: JSONObject,
        schemas: JSONObject,
    ) {
        val properties = schema.getJSONObject("properties")
        val declaredKeys = properties.keys().asSequence().toSet()
        val actualKeys = obj.keys().asSequence().toSet()
        if (!schema.optBoolean("additionalProperties", true)) {
            val extra = actualKeys - declaredKeys
            assertTrue("unexpected undeclared properties: $extra", extra.isEmpty())
        }
        val required = schema.optJSONArray("required")
        if (required != null) {
            for (i in 0 until required.length()) {
                val key = required.getString(i)
                assertTrue("missing required property: $key", obj.has(key))
            }
        }
        for (key in actualKeys) {
            val rawProp = properties.getJSONObject(key)
            val prop = if (rawProp.has("\$ref")) {
                val refName = rawProp.getString("\$ref").removePrefix("#/components/schemas/")
                schemas.getJSONObject(refName)
            } else {
                rawProp
            }
            val value = obj.get(key)
            if (value == JSONObject.NULL) {
                assertTrue("property $key is null but schema is not nullable", prop.optBoolean("nullable", false))
                val enumValues = prop.optJSONArray("enum")
                if (enumValues != null) {
                    val allowed = (0 until enumValues.length()).map { enumValues.get(it) }.toSet()
                    assertTrue("property $key=null not in enum $allowed", JSONObject.NULL in allowed)
                }
                continue
            }
            when (val type = prop.getString("type")) {
                "object" -> {
                    assertTrue("property $key must be object", value is JSONObject)
                    assertObjectMatchesSchema(value as JSONObject, prop, schemas)
                }
                "string" -> {
                    assertTrue("property $key must be string", value is String)
                    val enumValues = prop.optJSONArray("enum")
                    if (enumValues != null) {
                        val allowed = (0 until enumValues.length()).map { enumValues.get(it) }.toSet()
                        assertTrue("property $key=$value not in enum $allowed", value in allowed)
                    }
                }
                "integer" -> {
                    assertTrue("property $key must be integer", value is Int || value is Long)
                    val number = (value as Number).toLong()
                    if (prop.has("minimum")) assertTrue("property $key=$number < minimum", number >= prop.getLong("minimum"))
                    if (prop.has("maximum")) assertTrue("property $key=$number > maximum", number <= prop.getLong("maximum"))
                }
                "boolean" -> assertTrue("property $key must be boolean", value is Boolean)
                else -> error("unsupported schema type $type for $key")
            }
        }
    }

    private fun Path.writeText(text: String) {
        Files.createDirectories(parent)
        Files.writeString(this, text)
    }
}
