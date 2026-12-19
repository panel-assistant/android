package io.panelassistant.android.storage

import io.panelassistant.android.util.Cached
import io.panelassistant.android.util.HelperClient
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import org.json.JSONObject

internal enum class EmmcWearStatus(val wire: String) {
    SUPPORTED("supported"),
    UNSUPPORTED("unsupported"),
}

internal enum class EmmcWearSource(val wire: String) {
    DIRECT("direct"),
    HELPER("helper"),
    NONE("none"),
}

internal data class DataMountInfo(
    val blockDevice: String?,
    val filesystem: String,
    val dirsync: Boolean,
)

internal data class EmmcRawReading(
    val mmcDevice: String? = null,
    val name: String? = null,
    val manfid: String? = null,
    val lifeTimeTypeA: Int? = null,
    val lifeTimeTypeB: Int? = null,
    val preEolInfo: Int? = null,
    val dataBlockDevice: String? = null,
    val dataFilesystem: String? = null,
    val dataDirsync: Boolean? = null,
    val ext4LifetimeWriteKbytes: Long? = null,
    val ext4SessionWriteKbytes: Long? = null,
    val mmcWrittenSectors: Long? = null,
) {
    fun hasJedecHealth(): Boolean =
        (lifeTimeTypeA != null || lifeTimeTypeB != null) && preEolInfo != null

    fun hasWriteVolume(): Boolean = when (dataFilesystem) {
        "ext4" -> ext4LifetimeWriteKbytes != null && ext4SessionWriteKbytes != null
        null -> false
        else -> mmcWrittenSectors != null || ext4LifetimeWriteKbytes != null || ext4SessionWriteKbytes != null
    }

    fun hasCompleteWearTelemetry(): Boolean = hasJedecHealth() && hasWriteVolume()

    fun hasWearTelemetry(): Boolean =
        lifeTimeTypeA != null ||
            lifeTimeTypeB != null ||
            preEolInfo != null ||
            ext4LifetimeWriteKbytes != null ||
            ext4SessionWriteKbytes != null ||
            mmcWrittenSectors != null

    fun hasTelemetryBeyond(baseline: EmmcRawReading): Boolean =
        (lifeTimeTypeA != null && baseline.lifeTimeTypeA == null) ||
            (lifeTimeTypeB != null && baseline.lifeTimeTypeB == null) ||
            (preEolInfo != null && baseline.preEolInfo == null) ||
            (ext4LifetimeWriteKbytes != null && baseline.ext4LifetimeWriteKbytes == null) ||
            (ext4SessionWriteKbytes != null && baseline.ext4SessionWriteKbytes == null) ||
            (mmcWrittenSectors != null && baseline.mmcWrittenSectors == null)
}

/**
 * Read-only eMMC JEDEC health and `/data` write-volume telemetry snapshot.
 *
 * On rootless SELinux-enforcing devices (such as Meta Portal) where both direct sysfs and helper
 * probes are unavailable, [status] is [EmmcWearStatus.UNSUPPORTED] and [source] is
 * [EmmcWearSource.NONE], leaving `StatFs("/data")` free/total headroom as the sole storage signal.
 */
internal data class EmmcWearSnapshot(
    val status: EmmcWearStatus,
    val source: EmmcWearSource,
    val mmcDevice: String? = null,
    val name: String? = null,
    val manfid: String? = null,
    val manufacturer: String? = null,
    val lifeTimeTypeA: Int? = null,
    val lifeTimeTypeB: Int? = null,
    val wearPercentBand: String? = null,
    val preEolInfo: Int? = null,
    val preEolState: String? = null,
    val dataBlockDevice: String? = null,
    val dataFilesystem: String? = null,
    val dataDirsync: Boolean? = null,
    val ext4LifetimeWriteKbytes: Long? = null,
    val ext4SessionWriteKbytes: Long? = null,
    val mmcWrittenSectors: Long? = null,
    val dailyWriteKbytes: Long? = null,
    val wearWarning: Boolean = false,
) {
    fun json(): JSONObject = JSONObject()
        .put("status", status.wire)
        .put("source", source.wire)
        .put("mmc_device", mmcDevice ?: JSONObject.NULL)
        .put("name", name ?: JSONObject.NULL)
        .put("manfid", manfid ?: JSONObject.NULL)
        .put("manufacturer", manufacturer ?: JSONObject.NULL)
        .put("life_time_a", lifeTimeTypeA ?: JSONObject.NULL)
        .put("life_time_b", lifeTimeTypeB ?: JSONObject.NULL)
        .put("wear_percent_band", wearPercentBand ?: JSONObject.NULL)
        .put("pre_eol_info", preEolInfo ?: JSONObject.NULL)
        .put("pre_eol_state", preEolState ?: JSONObject.NULL)
        .put("data_block_device", dataBlockDevice ?: JSONObject.NULL)
        .put("data_filesystem", dataFilesystem ?: JSONObject.NULL)
        .put("data_dirsync", dataDirsync ?: JSONObject.NULL)
        .put("ext4_lifetime_write_kbytes", ext4LifetimeWriteKbytes ?: JSONObject.NULL)
        .put("ext4_session_write_kbytes", ext4SessionWriteKbytes ?: JSONObject.NULL)
        .put("mmc_written_sectors", mmcWrittenSectors ?: JSONObject.NULL)
        .put("daily_write_kbytes", dailyWriteKbytes ?: JSONObject.NULL)
        .put("wear_warning", wearWarning)

    fun diagnosticSummary(): String = when (status) {
        EmmcWearStatus.UNSUPPORTED -> buildString {
            append("unsupported (StatFs-only")
            if (dataFilesystem != null) {
                append(", /data=").append(dataFilesystem)
                if (dataDirsync == true) append(" dirsync")
            }
            append(')')
        }
        EmmcWearStatus.SUPPORTED -> buildString {
            append("source=").append(source.wire)
            if (mmcDevice != null) append(" mmc=").append(mmcDevice)
            if (name != null) append(" name=").append(name)
            if (wearPercentBand != null) append(" wear=").append(wearPercentBand)
            if (preEolState != null) append(" pre_eol=").append(preEolState)
            if (dataBlockDevice != null) append(" data=").append(dataBlockDevice)
            if (dataFilesystem != null) append(" fs=").append(dataFilesystem)
            if (dataDirsync == true) append(" dirsync=true")
            if (ext4LifetimeWriteKbytes != null) append(" life_kb=").append(ext4LifetimeWriteKbytes)
            if (ext4SessionWriteKbytes != null) append(" sess_kb=").append(ext4SessionWriteKbytes)
            if (dailyWriteKbytes != null) append(" burn_kb_day=").append(dailyWriteKbytes)
            if (wearWarning) append(" warning=true")
        }
    }
}

private val MMC_USER_DEVICE = Regex("""^mmcblk[0-9]{1,4}$""")
private val DM_DEVICE = Regex("""^dm-[0-9]{1,6}$""")
private val SD_BLOCK_DEVICE = Regex("""^sd[a-z]{1,2}[0-9]{0,4}$""")
private val MMC_BASE_FROM_DEV = Regex("""^(mmcblk[0-9]{1,4})(?:p[0-9]{1,4})?$""")
private val DATA_BLOCK_DEVICE = Regex("""^(dm-[0-9]{1,6}|mmcblk[0-9]{1,4}p[0-9]{1,4}|sd[a-z]{1,2}[0-9]{0,4})$""")
private val HEX_TOKEN = Regex("""^(?:0[xX])?([0-9a-fA-F]{1,8})$""")
private val SAFE_TOKEN = Regex("""^[A-Za-z0-9._-]{1,32}$""")
private val WHITESPACE = Regex("""\s+""")

private const val MAX_SCALAR_BYTES = 64
private const val MAX_STAT_BYTES = 256
private const val MAX_MOUNTS_BYTES = 65_536
private const val MAX_DM_SLAVE_DEPTH = 4
private const val MAX_DIRECTORY_ENTRIES = 256

/** Parse an ASCII hex byte with optional `0x`/`0X` prefix (Linux 4.4 bare hex vs 4.19/6.1 `0x`). */
internal fun parseHexByte(raw: String?): Int? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val hex = HEX_TOKEN.matchEntire(trimmed)?.groupValues?.get(1) ?: return null
    if (hex.length > 2) return null
    return hex.toIntOrNull(16)?.takeIf { it in 0..0xff }
}

/** Parse JEDEC `pre_eol_info` (`0x01`/`01`=Normal, `0x02`/`02`=Warning, `0x03`/`03`=Urgent). */
internal fun parsePreEolInfo(raw: String?): Int? = parseHexByte(raw)?.takeIf { it in 1..3 }

internal fun preEolStateLabel(code: Int?): String? = when (code) {
    1 -> "normal"
    2 -> "warning"
    3 -> "urgent"
    else -> null
}

/** Parse JEDEC `life_time` two-byte pair (`0x00`..`0x0b` each), accepting space or comma separator. */
internal fun parseLifeTime(raw: String?): Pair<Int, Int>? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val parts = if (',' in trimmed) trimmed.split(',') else trimmed.split(WHITESPACE)
    if (parts.size != 2) return null
    val a = parseHexByte(parts[0])?.takeIf { it in 0..0x0b } ?: return null
    val b = parseHexByte(parts[1])?.takeIf { it in 0..0x0b } ?: return null
    return a to b
}

/** Map the maximum non-zero JEDEC `life_time` bucket (`1..11`) to its percentage band. */
internal fun wearPercentBand(typeA: Int?, typeB: Int?): String? {
    val maxBucket = listOfNotNull(typeA, typeB).filter { it in 1..0x0b }.maxOrNull() ?: return null
    return when {
        maxBucket == 0x0b -> ">100%"
        else -> "${(maxBucket - 1) * 10}-${maxBucket * 10}%"
    }
}

internal fun isWearWarning(preEolInfo: Int?, lifeTimeTypeA: Int?, lifeTimeTypeB: Int?): Boolean {
    if (preEolInfo != null && preEolInfo >= 2) return true
    val maxLife = listOfNotNull(lifeTimeTypeA, lifeTimeTypeB).filter { it in 1..0x0b }.maxOrNull() ?: 0
    return maxLife >= 0x08
}

internal fun jedecManufacturerName(manfid: String?): String? {
    val trimmed = manfid?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val hex = HEX_TOKEN.matchEntire(trimmed)?.groupValues?.get(1) ?: return null
    return when (hex.toLongOrNull(16)?.and(0xffL)?.toInt()) {
        0x11 -> "Toshiba/Kioxia"
        0x13 -> "Micron"
        0x15 -> "Samsung"
        0x45 -> "SanDisk/WD"
        0x70 -> "Kingston"
        0x90 -> "SK Hynix"
        0xd6 -> "Foresee/Longsys"
        else -> null
    }
}

/**
 * Resolve `/data`'s backing block device basename (`dm-*`, `mmcblk*p*`, or `sd*`), filesystem type,
 * and `dirsync` mount flag from `/proc/mounts` contents.
 */
internal fun parseProcMountsDataEntry(
    mountsText: String,
    resolveSymlink: (String) -> String? = ::defaultResolveSymlink,
): DataMountInfo? {
    var chosen: DataMountInfo? = null
    var haveBlockBacked = false
    for (rawLine in mountsText.lineSequence()) {
        val line = rawLine.trim()
        if (line.isEmpty()) continue
        val fields = line.split(WHITESPACE)
        if (fields.size < 4 || fields[1] != "/data") continue
        val source = fields[0]
        val fsType = fields[2].takeIf { SAFE_TOKEN.matches(it) } ?: continue
        val dirsync = fields[3].split(',').any { it == "dirsync" }
        val isDevBlock = source.startsWith("/dev/block/")
        if (!isDevBlock && haveBlockBacked) continue

        val blockDev = if (isDevBlock) {
            val rel = source.removePrefix("/dev/block/")
            if ('/' in rel) {
                val segments = rel.split('/')
                if (segments.any { it.isEmpty() || it == "." || it == ".." }) {
                    null
                } else {
                    resolveSymlink(source)
                        ?.substringAfterLast('/')
                        ?.takeIf { DATA_BLOCK_DEVICE.matches(it) }
                }
            } else {
                rel.takeIf { DATA_BLOCK_DEVICE.matches(it) }
            }
        } else {
            null
        }
        if (isDevBlock) haveBlockBacked = true
        chosen = DataMountInfo(blockDevice = blockDev, filesystem = fsType, dirsync = dirsync)
    }
    return chosen
}

internal fun parseMmcStatWrittenSectors(raw: String?): Long? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val fields = trimmed.split(WHITESPACE)
    if (fields.size < 7) return null
    return fields[6].toLongOrNull()?.takeIf { it >= 0L }
}

internal fun computeDailyWriteKbytes(
    prevSessionKb: Long,
    prevElapsedMs: Long,
    currSessionKb: Long,
    currElapsedMs: Long,
): Long? {
    val deltaMs = currElapsedMs - prevElapsedMs
    val deltaKb = currSessionKb - prevSessionKb
    if (deltaMs <= 0L || deltaKb < 0L) return null
    val rate = (deltaKb.toDouble() / (deltaMs.toDouble() / 1_000.0)) * 86_400.0
    if (!rate.isFinite() || rate < 0.0) return null
    return rate.toLong()
}

internal fun parseEmmcHelperReply(line: String?): EmmcRawReading? {
    val trimmed = line?.trim()?.takeIf { it.startsWith("EMMCSTAT ") } ?: return null
    val fields = LinkedHashMap<String, String>()
    for (token in trimmed.removePrefix("EMMCSTAT ").split(' ')) {
        if (token.isEmpty()) continue
        val eq = token.indexOf('=')
        if (eq <= 0 || eq == token.lastIndex) return null
        val key = token.substring(0, eq)
        val value = token.substring(eq + 1)
        if (fields.put(key, value) != null) return null
    }
    fun opt(key: String): String? = fields[key]?.takeUnless { it == "?" || it.isEmpty() }
    val lifeTime = parseLifeTime(opt("life_time"))
    val dirsync = when (opt("dirsync")) {
        "1" -> true
        "0" -> false
        else -> null
    }
    return EmmcRawReading(
        mmcDevice = opt("mmc")?.takeIf { MMC_USER_DEVICE.matches(it) },
        name = opt("name")?.takeIf { SAFE_TOKEN.matches(it) },
        manfid = opt("manfid")?.takeIf { HEX_TOKEN.matches(it) },
        lifeTimeTypeA = lifeTime?.first,
        lifeTimeTypeB = lifeTime?.second,
        preEolInfo = parsePreEolInfo(opt("pre_eol")),
        dataBlockDevice = opt("data_dev")?.takeIf { DATA_BLOCK_DEVICE.matches(it) },
        dataFilesystem = opt("fstype")?.takeIf { SAFE_TOKEN.matches(it) },
        dataDirsync = dirsync,
        ext4LifetimeWriteKbytes = opt("ext4_life_kb")?.toLongOrNull()?.takeIf { it >= 0L },
        ext4SessionWriteKbytes = opt("ext4_sess_kb")?.toLongOrNull()?.takeIf { it >= 0L },
        mmcWrittenSectors = opt("mmc_wr_sec")?.toLongOrNull()?.takeIf { it >= 0L },
    )
}

private fun defaultResolveSymlink(path: String): String? = try {
    Paths.get(path).toRealPath().toString()
} catch (_: IOException) {
    null
} catch (_: SecurityException) {
    null
}

internal class EmmcWearCollector(
    private val sysBlockRoot: Path = Paths.get("/sys/block"),
    private val sysExt4Root: Path = Paths.get("/sys/fs/ext4"),
    private val procMounts: Path = Paths.get("/proc/mounts"),
    private val resolveSymlink: (String) -> String? = ::defaultResolveSymlink,
    private val helperReader: () -> String? = { HelperClient.emmcStat() },
    private val nowMs: () -> Long = Cached.MONOTONIC_MS,
    private val pollIntervalMs: Long = POLL_INTERVAL_MS,
) {
    private val lock = Any()
    private var cached: EmmcWearSnapshot? = null
    private var cachedAtMs: Long = 0L
    private var prevSessionKb: Long? = null
    private var prevSessionElapsedMs: Long? = null

    fun snapshot(force: Boolean = false): EmmcWearSnapshot = synchronized(lock) {
        val now = nowMs()
        val existing = cached
        if (!force && existing != null && now >= cachedAtMs && (now - cachedAtMs) < pollIntervalMs) {
            return@synchronized existing
        }

        val direct = readDirect()
        val (reading, source) = if (direct.hasCompleteWearTelemetry()) {
            direct to EmmcWearSource.DIRECT
        } else {
            val helper = parseEmmcHelperReply(runCatching(helperReader).getOrNull())
            if (helper != null) {
                val merged = mergeReadings(primary = helper, fallback = direct)
                when {
                    !merged.hasWearTelemetry() -> merged to EmmcWearSource.NONE
                    merged.hasTelemetryBeyond(direct) ||
                        !direct.hasWearTelemetry() ||
                        (merged.mmcDevice != null && direct.mmcDevice != null && merged.mmcDevice != direct.mmcDevice) ->
                        merged to EmmcWearSource.HELPER
                    else -> merged to EmmcWearSource.DIRECT
                }
            } else if (direct.hasWearTelemetry()) {
                direct to EmmcWearSource.DIRECT
            } else {
                direct to EmmcWearSource.NONE
            }
        }

        val supported = source != EmmcWearSource.NONE
        val currSessionKb = reading.ext4SessionWriteKbytes
        val dailyBurnKb = if (supported && currSessionKb != null) {
            val prevKb = prevSessionKb
            val prevAt = prevSessionElapsedMs
            val computed = if (prevKb != null && prevAt != null) {
                computeDailyWriteKbytes(prevKb, prevAt, currSessionKb, now)
            } else {
                null
            }
            prevSessionKb = currSessionKb
            prevSessionElapsedMs = now
            computed
        } else {
            null
        }

        val snapshot = EmmcWearSnapshot(
            status = if (supported) EmmcWearStatus.SUPPORTED else EmmcWearStatus.UNSUPPORTED,
            source = source,
            mmcDevice = reading.mmcDevice,
            name = reading.name,
            manfid = reading.manfid,
            manufacturer = jedecManufacturerName(reading.manfid),
            lifeTimeTypeA = reading.lifeTimeTypeA,
            lifeTimeTypeB = reading.lifeTimeTypeB,
            wearPercentBand = wearPercentBand(reading.lifeTimeTypeA, reading.lifeTimeTypeB),
            preEolInfo = reading.preEolInfo,
            preEolState = preEolStateLabel(reading.preEolInfo),
            dataBlockDevice = reading.dataBlockDevice,
            dataFilesystem = reading.dataFilesystem,
            dataDirsync = reading.dataDirsync,
            ext4LifetimeWriteKbytes = reading.ext4LifetimeWriteKbytes,
            ext4SessionWriteKbytes = reading.ext4SessionWriteKbytes,
            mmcWrittenSectors = reading.mmcWrittenSectors,
            dailyWriteKbytes = dailyBurnKb,
            wearWarning = isWearWarning(reading.preEolInfo, reading.lifeTimeTypeA, reading.lifeTimeTypeB),
        )
        cached = snapshot
        cachedAtMs = now
        snapshot
    }

    private sealed interface DataBacking {
        data class Mmc(val device: String) : DataBacking
        data object NonMmc : DataBacking
        data object Unknown : DataBacking
    }

    private fun mergeReadings(primary: EmmcRawReading, fallback: EmmcRawReading): EmmcRawReading {
        val dataBacking = resolveDataBacking(primary.dataBlockDevice)
            .takeUnless { it == DataBacking.Unknown }
            ?: if (primary.dataBlockDevice == null) resolveDataBacking(fallback.dataBlockDevice) else DataBacking.Unknown
        val (mmcPrimary, mmcFallback) = when (dataBacking) {
            is DataBacking.Mmc -> primary.takeIf { it.mmcDevice == dataBacking.device } to
                fallback.takeIf { it.mmcDevice == dataBacking.device }
            DataBacking.NonMmc -> null to null
            DataBacking.Unknown -> primary to when {
                primary.mmcDevice != null -> fallback.takeIf { it.mmcDevice == primary.mmcDevice }
                primary.dataBlockDevice != null -> null
                else -> fallback
            }
        }
        return EmmcRawReading(
            mmcDevice = mmcPrimary?.mmcDevice ?: mmcFallback?.mmcDevice,
            name = mmcPrimary?.name ?: mmcFallback?.name,
            manfid = mmcPrimary?.manfid ?: mmcFallback?.manfid,
            lifeTimeTypeA = mmcPrimary?.lifeTimeTypeA ?: mmcFallback?.lifeTimeTypeA,
            lifeTimeTypeB = mmcPrimary?.lifeTimeTypeB ?: mmcFallback?.lifeTimeTypeB,
            preEolInfo = mmcPrimary?.preEolInfo ?: mmcFallback?.preEolInfo,
            dataBlockDevice = primary.dataBlockDevice ?: fallback.dataBlockDevice,
            dataFilesystem = primary.dataFilesystem ?: fallback.dataFilesystem,
            dataDirsync = primary.dataDirsync ?: fallback.dataDirsync,
            ext4LifetimeWriteKbytes = primary.ext4LifetimeWriteKbytes ?: fallback.ext4LifetimeWriteKbytes,
            ext4SessionWriteKbytes = primary.ext4SessionWriteKbytes ?: fallback.ext4SessionWriteKbytes,
            mmcWrittenSectors = mmcPrimary?.mmcWrittenSectors ?: mmcFallback?.mmcWrittenSectors,
        )
    }

    private fun readDirect(): EmmcRawReading {
        val mount = readBoundedText(procMounts, MAX_MOUNTS_BYTES)?.let {
            parseProcMountsDataEntry(it, resolveSymlink)
        }
        val mmc = readDirectMmc(resolveDataBacking(mount?.blockDevice))
        var ext4LifeKb: Long? = null
        var ext4SessKb: Long? = null
        if (mount != null && mount.filesystem == "ext4" && mount.blockDevice != null) {
            val ext4Dir = sysExt4Root.resolve(mount.blockDevice)
            ext4LifeKb = readBoundedText(ext4Dir.resolve("lifetime_write_kbytes"), MAX_SCALAR_BYTES)
                ?.trim()?.toLongOrNull()?.takeIf { it >= 0L }
            ext4SessKb = readBoundedText(ext4Dir.resolve("session_write_kbytes"), MAX_SCALAR_BYTES)
                ?.trim()?.toLongOrNull()?.takeIf { it >= 0L }
        }
        return EmmcRawReading(
            mmcDevice = mmc?.mmcDevice,
            name = mmc?.name,
            manfid = mmc?.manfid,
            lifeTimeTypeA = mmc?.lifeTimeTypeA,
            lifeTimeTypeB = mmc?.lifeTimeTypeB,
            preEolInfo = mmc?.preEolInfo,
            dataBlockDevice = mount?.blockDevice,
            dataFilesystem = mount?.filesystem,
            dataDirsync = mount?.dirsync,
            ext4LifetimeWriteKbytes = ext4LifeKb,
            ext4SessionWriteKbytes = ext4SessKb,
            mmcWrittenSectors = mmc?.mmcWrittenSectors,
        )
    }

    private fun resolveDataBacking(dataBlockDevice: String?): DataBacking {
        if (dataBlockDevice.isNullOrEmpty()) return DataBacking.Unknown
        MMC_BASE_FROM_DEV.matchEntire(dataBlockDevice)?.let { return DataBacking.Mmc(it.groupValues[1]) }
        if (SD_BLOCK_DEVICE.matches(dataBlockDevice)) return DataBacking.NonMmc
        if (!DM_DEVICE.matches(dataBlockDevice)) return DataBacking.Unknown

        val visited = HashSet<String>(MAX_DM_SLAVE_DEPTH)
        var current: String = dataBlockDevice
        repeat(MAX_DM_SLAVE_DEPTH) {
            if (!visited.add(current)) return DataBacking.Unknown
            val slavesDir = sysBlockRoot.resolve(current).resolve("slaves")
            val entries = try {
                if (!Files.isDirectory(slavesDir)) return DataBacking.Unknown
                Files.newDirectoryStream(slavesDir).use { stream ->
                    val names = ArrayList<String>()
                    for (entry in stream) {
                        if (names.size >= MAX_DIRECTORY_ENTRIES) return DataBacking.Unknown
                        names.add(entry.fileName.toString())
                    }
                    names
                }
            } catch (_: IOException) {
                return DataBacking.Unknown
            } catch (_: DirectoryIteratorException) {
                return DataBacking.Unknown
            } catch (_: SecurityException) {
                return DataBacking.Unknown
            }

            var foundMmc: String? = null
            var foundNonMmc = false
            var nextDm: String? = null
            var dmAmbiguous = false
            for (name in entries) {
                val mmc = MMC_BASE_FROM_DEV.matchEntire(name)?.groupValues?.get(1)
                if (mmc != null) {
                    if (foundMmc == null) foundMmc = mmc
                    else if (foundMmc != mmc) return DataBacking.Unknown
                } else if (SD_BLOCK_DEVICE.matches(name)) {
                    foundNonMmc = true
                } else if (DM_DEVICE.matches(name)) {
                    if (nextDm == null) nextDm = name
                    else if (nextDm != name) dmAmbiguous = true
                }
            }
            if (foundMmc != null) {
                return if (nextDm != null || foundNonMmc) DataBacking.Unknown else DataBacking.Mmc(foundMmc)
            }
            if (foundNonMmc) {
                return if (nextDm != null) DataBacking.Unknown else DataBacking.NonMmc
            }
            if (nextDm == null || dmAmbiguous) return DataBacking.Unknown
            current = nextDm
        }
        return DataBacking.Unknown
    }

    private fun probeDirectMmc(dev: String): EmmcRawReading? {
        val devDir = sysBlockRoot.resolve(dev).resolve("device")
        val name = readBoundedText(devDir.resolve("name"), MAX_SCALAR_BYTES)
            ?.trim()?.takeIf { SAFE_TOKEN.matches(it) }
        val manfid = readBoundedText(devDir.resolve("manfid"), MAX_SCALAR_BYTES)
            ?.trim()?.takeIf { HEX_TOKEN.matches(it) }
        val lifeTime = parseLifeTime(readBoundedText(devDir.resolve("life_time"), MAX_SCALAR_BYTES))
        val preEol = parsePreEolInfo(readBoundedText(devDir.resolve("pre_eol_info"), MAX_SCALAR_BYTES))
        val wrSec = parseMmcStatWrittenSectors(
            readBoundedText(sysBlockRoot.resolve(dev).resolve("stat"), MAX_STAT_BYTES),
        )
        if (name == null && manfid == null && lifeTime == null && preEol == null && wrSec == null) return null
        return EmmcRawReading(
            mmcDevice = dev,
            name = name,
            manfid = manfid,
            lifeTimeTypeA = lifeTime?.first,
            lifeTimeTypeB = lifeTime?.second,
            preEolInfo = preEol,
            mmcWrittenSectors = wrSec,
        )
    }

    private fun readDirectMmc(backing: DataBacking): EmmcRawReading? {
        when (backing) {
            is DataBacking.Mmc -> return probeDirectMmc(backing.device)
            DataBacking.NonMmc -> return null
            DataBacking.Unknown -> Unit
        }
        val candidates = try {
            if (!Files.isDirectory(sysBlockRoot)) return null
            Files.newDirectoryStream(sysBlockRoot).use { stream ->
                val found = ArrayList<String>()
                var count = 0
                for (entry in stream) {
                    if (++count > MAX_DIRECTORY_ENTRIES) break
                    val name = entry.fileName.toString()
                    if (MMC_USER_DEVICE.matches(name)) found.add(name)
                }
                found.sort()
                found
            }
        } catch (_: IOException) {
            return null
        } catch (_: DirectoryIteratorException) {
            return null
        } catch (_: SecurityException) {
            return null
        }
        var best: EmmcRawReading? = null
        var bestRank = 0
        for (dev in candidates) {
            val cand = probeDirectMmc(dev) ?: continue
            val rank = if (cand.lifeTimeTypeA != null || cand.lifeTimeTypeB != null) 2 else 1
            if (rank > bestRank) {
                best = cand
                bestRank = rank
            }
        }
        return best
    }

    private fun readBoundedText(path: Path, maxBytes: Int): String? = try {
        Files.newInputStream(path).use { input ->
            val buf = ByteArray(maxBytes + 1)
            var total = 0
            while (total <= maxBytes) {
                val n = input.read(buf, total, buf.size - total)
                if (n <= 0) break
                total += n
            }
            if (total == 0 || total > maxBytes) return null
            for (i in 0 until total) if (buf[i] == 0.toByte()) return null
            String(buf, 0, total, StandardCharsets.US_ASCII)
        }
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    internal companion object {
        const val POLL_INTERVAL_MS = 6L * 60L * 60L * 1000L
    }
}
