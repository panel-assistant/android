package io.panelassistant.android.util

import android.content.Context
import android.os.Build
import android.util.Log
import io.panelassistant.android.DashboardEngine
import io.panelassistant.android.control.Su
import io.panelassistant.android.device.profile.ProfileWebViewLaunchOptions
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes

internal enum class WebViewLaunchOptionsState(val wire: String) {
    NONE("none"),
    APPLIED("applied"),
    PRESERVED_UNMANAGED("preserved_unmanaged"),
    IGNORED_GECKO("ignored_gecko"),
    UNSUPPORTED_USER_BUILD("unsupported_user_build"),
    UNSUPPORTED_NO_ROOT("unsupported_no_root"),
}

internal enum class WebViewFlagsReply {
    OK,
    ERR,
    UNKNOWN,
}

internal enum class WebViewLaunchOptionsCleanup {
    NOT_MANAGED,
    CLEARED,
    FAILED,
}

internal data class WebViewLaunchOptionsReconcile(
    val state: WebViewLaunchOptionsState,
    val changed: Boolean,
    val failed: Boolean = false,
)

private sealed interface OwnershipMarker {
    data object None : OwnershipMarker
    /** Exact canonical lines (without trailing newline) written or in-flight by PA. */
    data class Owned(val lines: Set<String>) : OwnershipMarker
    /** Legacy marker (`managed=1\n`) written by earlier 1.1.0-rc2 builds before per-line tracking. */
    data object LegacyManaged : OwnershipMarker
}

private sealed interface CommandLineFile {
    data object Absent : CommandLineFile
    data class Regular(val content: String) : CommandLineFile
    /** Exists on disk, but is not a small readable regular file (symlink, dir, unreadable, or oversized). */
    data object PresentOther : CommandLineFile
    /** Path could not be inspected due to I/O or security error; existence is unknown. */
    data object InspectionFailed : CommandLineFile
}

/**
 * Reconciles typed profile WebView launch options onto `/data/local/tmp/webview-command-line`.
 *
 * Chromium only reads this file on `userdebug`/`eng` builds at WebView process startup. GeckoView
 * never reads it. Every Chromium switch is assembled from compile-time constants and validated
 * bounds, never free text. An atomically published ownership marker in `noBackupFilesDir` records
 * the exact line(s) Panel Assistant wrote or started writing, so any hand-created or owner-edited
 * file is left untouched while an interrupted PA write is still recognized and cleared on rollback.
 */
internal object WebViewLaunchOptions {
    private const val TAG = "ha-paneld/wv-flags"
    internal const val HELPER_PROTOCOL_MINOR = 25
    internal const val COMMAND_LINE_PATH = "/data/local/tmp/webview-command-line"
    private const val MANAGED_MARKER_NAME = "webview-launch-options-managed"
    private const val LEGACY_MANAGED_MARKER_CONTENT = "managed=1\n"
    private const val MANAGED_PREFIX = "managed="
    private const val PENDING_PREFIX = "pending="
    private const val MAX_OWNED_FILE_BYTES = 1024L
    private val SAFE_LINE = Regex("""^_( --[a-z0-9-]+(?:=[1-9][0-9]*)?)+$""")
    private val CANONICAL_APP_LINE = Regex(
        """^_(?: --force-gpu-mem-available-mb=([1-9][0-9]*))?(?: --gpu-program-cache-size-kb=([1-9][0-9]*))?( --disable-gpu-rasterization)?( --num-raster-threads=2)?$""",
    )
    private val SAFE_PATH = Regex("""^/[A-Za-z0-9_./-]+$""")

    @Volatile
    var currentState: WebViewLaunchOptionsState = WebViewLaunchOptionsState.NONE
        internal set

    /** Build strict helper key=value arguments for `WEBVIEWFLAGS`, or null if no active flags apply. */
    internal fun toHelperArguments(options: ProfileWebViewLaunchOptions?): String? {
        if (options == null) return null
        val tokens = mutableListOf<String>()
        options.gpuMemoryMb?.let { value ->
            require(value in 64..256) { "gpu_memory_mb out of bounds: $value" }
            tokens += "gpu_memory_mb=$value"
        }
        options.gpuProgramCacheKb?.let { value ->
            require(value in 4096..32768) { "gpu_program_cache_kb out of bounds: $value" }
            tokens += "gpu_program_cache_kb=$value"
        }
        options.rasterMode?.let { mode ->
            require(mode in ProfileWebViewLaunchOptions.KNOWN_RASTER_MODES) { "invalid raster_mode: $mode" }
            if (mode == "cpu") tokens += "raster_mode=cpu"
        }
        options.rasterThreads?.let { threads ->
            require(threads in 1..2) { "raster_threads out of bounds: $threads" }
            if (threads == 2) tokens += "raster_threads=2"
        }
        return tokens.takeIf { it.isNotEmpty() }?.joinToString(" ")
    }

    /** Build exact Chromium command-line file contents, or null if no active flags apply. */
    internal fun toCommandLineContent(options: ProfileWebViewLaunchOptions?): String? {
        if (options == null) return null
        val switches = mutableListOf<String>()
        options.gpuMemoryMb?.let { value ->
            require(value in 64..256) { "gpu_memory_mb out of bounds: $value" }
            switches += "--force-gpu-mem-available-mb=$value"
        }
        options.gpuProgramCacheKb?.let { value ->
            require(value in 4096..32768) { "gpu_program_cache_kb out of bounds: $value" }
            switches += "--gpu-program-cache-size-kb=$value"
        }
        options.rasterMode?.let { mode ->
            require(mode in ProfileWebViewLaunchOptions.KNOWN_RASTER_MODES) { "invalid raster_mode: $mode" }
            if (mode == "cpu") switches += "--disable-gpu-rasterization"
        }
        options.rasterThreads?.let { threads ->
            require(threads in 1..2) { "raster_threads out of bounds: $threads" }
            if (threads == 2) switches += "--num-raster-threads=2"
        }
        if (switches.isEmpty()) return null
        return "_ ${switches.joinToString(" ")}\n"
    }

    /** Symlink-safe root shell clear for `su`-only panels without a 1.25+ helper. */
    internal fun suClearCommand(targetPath: String = COMMAND_LINE_PATH): String {
        require(SAFE_PATH.matches(targetPath)) { "Refusing unsafe WebView command-line path" }
        return "if [ -L '$targetPath' ] || { [ -e '$targetPath' ] && [ ! -f '$targetPath' ]; }; then exit 1; fi; rm -f -- '$targetPath'"
    }

    /** Atomic symlink-safe root shell write for `su`-only panels without a 1.25+ helper. */
    internal fun suWriteCommand(content: String, targetPath: String = COMMAND_LINE_PATH): String {
        val line = content.removeSuffix("\n")
        require(SAFE_LINE.matches(line)) { "Refusing non-canonical WebView command line" }
        require(SAFE_PATH.matches(targetPath)) { "Refusing unsafe WebView command-line path" }
        val dir = targetPath.substringBeforeLast('/')
        val name = targetPath.substringAfterLast('/')
        val unsafe = "[ -L '$targetPath' ] || { [ -e '$targetPath' ] && [ ! -f '$targetPath' ]; }"
        return "if $unsafe; then exit 1; fi; " +
            "tmp=\$(mktemp '$dir/.$name.tmp.XXXXXX') || exit 1; " +
            "if [ -L \"\$tmp\" ] || [ ! -f \"\$tmp\" ]; then rm -f -- \"\$tmp\"; exit 1; fi; " +
            "if ! { printf '%s\\n' '$line' > \"\$tmp\" && chmod 0644 \"\$tmp\"; }; then rm -f -- \"\$tmp\"; exit 1; fi; " +
            "if $unsafe; then rm -f -- \"\$tmp\"; exit 1; fi; " +
            "if ! mv -f -- \"\$tmp\" '$targetPath'; then rm -f -- \"\$tmp\"; exit 1; fi"
    }

    private fun sendViaHelper(command: String): WebViewFlagsReply = when (HelperClient.send(command)) {
        "OK" -> WebViewFlagsReply.OK
        "ERR" -> WebViewFlagsReply.ERR
        else -> WebViewFlagsReply.UNKNOWN
    }

    fun reconcile(context: Context, options: ProfileWebViewLaunchOptions?): WebViewLaunchOptionsReconcile =
        reconcile(
            options = options,
            bundledEnginePresent = DashboardEngine.bundled != null,
            buildType = Build.TYPE,
            markerFile = File(context.noBackupFilesDir, MANAGED_MARKER_NAME),
            commandLinePath = Paths.get(COMMAND_LINE_PATH),
            helperMinor = { (HelperClient.identityStatus() as? HelperIdentityStatus.Compatible)?.identity?.protocolMinor },
            sendHelper = ::sendViaHelper,
            suUsable = Su::observedUsable,
            runSu = Su::run,
        ).also { result ->
            Log.i(TAG, "webview launch options: state=${result.state.wire} changed=${result.changed} failed=${result.failed}")
        }

    fun clearIfManaged(context: Context): WebViewLaunchOptionsCleanup = clearIfManaged(
        markerFile = File(context.noBackupFilesDir, MANAGED_MARKER_NAME),
        commandLinePath = Paths.get(COMMAND_LINE_PATH),
        helperMinor = { (HelperClient.identityStatus() as? HelperIdentityStatus.Compatible)?.identity?.protocolMinor },
        sendHelper = ::sendViaHelper,
        suUsable = Su::observedUsable,
        runSu = Su::run,
    )

    internal fun reconcile(
        options: ProfileWebViewLaunchOptions?,
        bundledEnginePresent: Boolean,
        buildType: String?,
        markerFile: File,
        commandLinePath: Path,
        helperMinor: () -> Int?,
        sendHelper: (String) -> WebViewFlagsReply,
        suUsable: () -> Boolean,
        runSu: (String) -> Boolean,
        syncMarker: (FileOutputStream) -> Unit = { it.fd.sync() },
    ): WebViewLaunchOptionsReconcile {
        fun record(
            state: WebViewLaunchOptionsState,
            changed: Boolean,
            failed: Boolean = false,
        ): WebViewLaunchOptionsReconcile {
            currentState = state
            return WebViewLaunchOptionsReconcile(state, changed, failed)
        }

        val desiredLine = runCatching { toCommandLineContent(options) }.getOrNull()
        val helperArgs = runCatching { toHelperArguments(options) }.getOrNull()

        if (bundledEnginePresent) {
            val cleanup = clearIfManaged(markerFile, commandLinePath, helperMinor, sendHelper, suUsable, runSu, updateState = false)
            val clearFailed = cleanup == WebViewLaunchOptionsCleanup.FAILED
            val state = when {
                options != null -> WebViewLaunchOptionsState.IGNORED_GECKO
                clearFailed -> WebViewLaunchOptionsState.UNSUPPORTED_NO_ROOT
                else -> WebViewLaunchOptionsState.NONE
            }
            return record(state, changed = cleanup == WebViewLaunchOptionsCleanup.CLEARED, failed = clearFailed)
        }

        if (desiredLine == null || helperArgs == null) {
            val cleanup = clearIfManaged(markerFile, commandLinePath, helperMinor, sendHelper, suUsable, runSu, updateState = false)
            val clearFailed = cleanup == WebViewLaunchOptionsCleanup.FAILED
            val state = if (clearFailed) WebViewLaunchOptionsState.UNSUPPORTED_NO_ROOT else WebViewLaunchOptionsState.NONE
            return record(state, changed = cleanup == WebViewLaunchOptionsCleanup.CLEARED, failed = clearFailed)
        }

        if (buildType !in setOf("userdebug", "eng")) {
            val cleanup = clearIfManaged(markerFile, commandLinePath, helperMinor, sendHelper, suUsable, runSu, updateState = false)
            return record(
                WebViewLaunchOptionsState.UNSUPPORTED_USER_BUILD,
                changed = cleanup == WebViewLaunchOptionsCleanup.CLEARED,
                failed = cleanup == WebViewLaunchOptionsCleanup.FAILED,
            )
        }

        val file = inspectCommandLineFile(commandLinePath)
        val priorMarker = readMarker(markerFile)
        val desiredTrimmed = desiredLine.removeSuffix("\n")

        when (file) {
            CommandLineFile.InspectionFailed -> {
                return record(WebViewLaunchOptionsState.UNSUPPORTED_NO_ROOT, changed = false, failed = true)
            }
            CommandLineFile.PresentOther -> {
                if (priorMarker != OwnershipMarker.None) markerFile.delete()
                return record(WebViewLaunchOptionsState.PRESERVED_UNMANAGED, changed = false)
            }
            is CommandLineFile.Regular -> {
                if (!isOwnedFile(priorMarker, file.content)) {
                    if (priorMarker != OwnershipMarker.None) markerFile.delete()
                    return record(WebViewLaunchOptionsState.PRESERVED_UNMANAGED, changed = false)
                }
                if (file.content == desiredLine) {
                    if (priorMarker == OwnershipMarker.LegacyManaged ||
                        (priorMarker is OwnershipMarker.Owned && priorMarker.lines != setOf(desiredTrimmed))
                    ) {
                        writeMarkerLines(markerFile, setOf(desiredTrimmed), syncMarker)
                    }
                    return record(WebViewLaunchOptionsState.APPLIED, changed = false)
                }
            }
            CommandLineFile.Absent -> Unit
        }

        val minor = helperMinor()
        val canUseHelper = minor != null && minor >= HELPER_PROTOCOL_MINOR
        val canUseSu = !canUseHelper && suUsable()
        if (!canUseHelper && !canUseSu) {
            return record(WebViewLaunchOptionsState.UNSUPPORTED_NO_ROOT, changed = false, failed = priorMarker != OwnershipMarker.None)
        }

        // Atomically publish ownership BEFORE mutating the target file. Keep any previously owned
        // lines alongside the new desired line until the write confirms, so an interrupted or
        // timed-out write is still recognized as ours whether the rename lands late or never lands.
        val priorLines = when (priorMarker) {
            is OwnershipMarker.Owned -> priorMarker.lines
            OwnershipMarker.LegacyManaged ->
                (file as? CommandLineFile.Regular)?.content?.removeSuffix("\n")?.let(::setOf).orEmpty()
            OwnershipMarker.None -> emptySet()
        }
        val preWriteLines = priorLines + desiredTrimmed
        val needsPreWrite = priorMarker !is OwnershipMarker.Owned || priorMarker.lines != preWriteLines
        if (needsPreWrite && !writeMarkerLines(markerFile, preWriteLines, syncMarker)) {
            return record(WebViewLaunchOptionsState.UNSUPPORTED_NO_ROOT, changed = false, failed = true)
        }

        val reply = if (canUseHelper) {
            sendHelper("WEBVIEWFLAGS $helperArgs")
        } else {
            if (runSu(suWriteCommand(desiredLine))) WebViewFlagsReply.OK else WebViewFlagsReply.UNKNOWN
        }
        if (reply != WebViewFlagsReply.OK) {
            // Only undo the marker update on definite helper refusal (`ERR`, before renameat). On an
            // uncertain reply (`UNKNOWN`, e.g. timeout where renameat may still complete late), keep
            // the published marker untouched so rollback/handback clears our override once settled.
            if (reply == WebViewFlagsReply.ERR && needsPreWrite) {
                when (priorMarker) {
                    OwnershipMarker.None -> markerFile.delete()
                    OwnershipMarker.LegacyManaged -> writeMarkerContent(markerFile, LEGACY_MANAGED_MARKER_CONTENT, syncMarker)
                    is OwnershipMarker.Owned -> writeMarkerLines(markerFile, priorMarker.lines, syncMarker)
                }
            }
            return record(WebViewLaunchOptionsState.UNSUPPORTED_NO_ROOT, changed = false, failed = true)
        }
        // Narrow ownership to the confirmed line so an older line is not treated as ours if the
        // owner later edits the file back to it; if narrowing fails (e.g. ENOSPC), the broader set
        // already on disk still recognizes the newly written line.
        if (preWriteLines != setOf(desiredTrimmed)) {
            writeMarkerLines(markerFile, setOf(desiredTrimmed), syncMarker)
        }
        return record(WebViewLaunchOptionsState.APPLIED, changed = true)
    }

    internal fun clearIfManaged(
        markerFile: File,
        commandLinePath: Path = Paths.get(COMMAND_LINE_PATH),
        helperMinor: () -> Int?,
        sendHelper: (String) -> WebViewFlagsReply,
        suUsable: () -> Boolean,
        runSu: (String) -> Boolean,
        updateState: Boolean = true,
    ): WebViewLaunchOptionsCleanup {
        val marker = readMarker(markerFile)
        if (marker == OwnershipMarker.None) return WebViewLaunchOptionsCleanup.NOT_MANAGED

        when (val file = inspectCommandLineFile(commandLinePath)) {
            CommandLineFile.InspectionFailed -> {
                if (updateState) currentState = WebViewLaunchOptionsState.UNSUPPORTED_NO_ROOT
                return WebViewLaunchOptionsCleanup.FAILED
            }
            CommandLineFile.Absent,
            CommandLineFile.PresentOther -> {
                val removed = !markerFile.exists() || markerFile.delete()
                if (updateState && removed) currentState = WebViewLaunchOptionsState.NONE
                return if (removed) WebViewLaunchOptionsCleanup.NOT_MANAGED else WebViewLaunchOptionsCleanup.FAILED
            }
            is CommandLineFile.Regular -> {
                if (!isOwnedFile(marker, file.content)) {
                    // Owner replaced or edited the file after PA managed it; leave it untouched.
                    val removed = !markerFile.exists() || markerFile.delete()
                    if (updateState && removed) currentState = WebViewLaunchOptionsState.NONE
                    return if (removed) WebViewLaunchOptionsCleanup.NOT_MANAGED else WebViewLaunchOptionsCleanup.FAILED
                }
            }
        }
        val minor = helperMinor()
        val cleared = when {
            minor != null && minor >= HELPER_PROTOCOL_MINOR -> sendHelper("WEBVIEWFLAGS CLEAR") == WebViewFlagsReply.OK
            suUsable() -> runSu(suClearCommand())
            else -> false
        }
        if (!cleared) {
            if (updateState) currentState = WebViewLaunchOptionsState.UNSUPPORTED_NO_ROOT
            return WebViewLaunchOptionsCleanup.FAILED
        }
        val markerRemoved = !markerFile.exists() || markerFile.delete()
        if (updateState) {
            currentState = if (markerRemoved) WebViewLaunchOptionsState.NONE else WebViewLaunchOptionsState.UNSUPPORTED_NO_ROOT
        }
        return if (markerRemoved) WebViewLaunchOptionsCleanup.CLEARED else WebViewLaunchOptionsCleanup.FAILED
    }

    internal fun isManagedMarker(markerFile: File): Boolean = readMarker(markerFile) != OwnershipMarker.None

    private fun isOwnedFile(marker: OwnershipMarker, content: String): Boolean = when (marker) {
        OwnershipMarker.None -> false
        OwnershipMarker.LegacyManaged -> isCanonicalAppLine(content)
        is OwnershipMarker.Owned -> content.endsWith("\n") && content.dropLast(1) in marker.lines
    }

    private fun isCanonicalAppLine(content: String): Boolean {
        if (!content.endsWith("\n")) return false
        val match = CANONICAL_APP_LINE.matchEntire(content.dropLast(1)) ?: return false
        val gpuMem = match.groupValues[1].takeIf { it.isNotEmpty() }
            ?.let { it.toIntOrNull()?.takeIf { v -> v in 64..256 } ?: return false }
        val cacheKb = match.groupValues[2].takeIf { it.isNotEmpty() }
            ?.let { it.toIntOrNull()?.takeIf { v -> v in 4096..32768 } ?: return false }
        val options = ProfileWebViewLaunchOptions(
            gpuMemoryMb = gpuMem,
            gpuProgramCacheKb = cacheKb,
            rasterMode = if (match.groupValues[3].isNotEmpty()) "cpu" else null,
            rasterThreads = if (match.groupValues[4].isNotEmpty()) 2 else null,
        )
        return toCommandLineContent(options) == content
    }

    private fun readMarker(markerFile: File): OwnershipMarker {
        val text = runCatching {
            if (!markerFile.isFile) return OwnershipMarker.None
            markerFile.readText(StandardCharsets.UTF_8)
        }.getOrNull() ?: return OwnershipMarker.None
        if (text == LEGACY_MANAGED_MARKER_CONTENT) return OwnershipMarker.LegacyManaged
        if (!text.endsWith("\n")) return OwnershipMarker.None
        val rawLines = text.removeSuffix("\n").split('\n')
        if (rawLines.isEmpty()) return OwnershipMarker.None
        val parsed = rawLines.map { line ->
            when {
                line.startsWith(MANAGED_PREFIX) -> line.removePrefix(MANAGED_PREFIX)
                line.startsWith(PENDING_PREFIX) -> line.removePrefix(PENDING_PREFIX)
                else -> return OwnershipMarker.None
            }
        }
        if (parsed.any { !SAFE_LINE.matches(it) }) return OwnershipMarker.None
        return OwnershipMarker.Owned(parsed.toSet())
    }

    private fun inspectCommandLineFile(path: Path): CommandLineFile = try {
        val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        when {
            attrs.isSymbolicLink || !attrs.isRegularFile || !Files.isReadable(path) || attrs.size() > MAX_OWNED_FILE_BYTES ->
                CommandLineFile.PresentOther
            else -> CommandLineFile.Regular(String(Files.readAllBytes(path), StandardCharsets.UTF_8))
        }
    } catch (_: NoSuchFileException) {
        CommandLineFile.Absent
    } catch (_: IOException) {
        CommandLineFile.InspectionFailed
    } catch (_: SecurityException) {
        CommandLineFile.InspectionFailed
    }

    internal fun writeMarker(
        markerFile: File,
        content: String,
        sync: (FileOutputStream) -> Unit = { it.fd.sync() },
    ): Boolean {
        val line = content.removeSuffix("\n")
        require(SAFE_LINE.matches(line)) { "Refusing non-canonical WebView command line marker" }
        return writeMarkerLines(markerFile, setOf(line), sync)
    }

    private fun writeMarkerLines(
        markerFile: File,
        lines: Set<String>,
        sync: (FileOutputStream) -> Unit,
    ): Boolean {
        if (lines.isEmpty() || lines.any { !SAFE_LINE.matches(it) }) return false
        val encoded = lines.sorted().joinToString("") { "$MANAGED_PREFIX$it\n" }
        return writeMarkerContent(markerFile, encoded, sync)
    }

    private fun writeMarkerContent(
        markerFile: File,
        content: String,
        sync: (FileOutputStream) -> Unit,
    ): Boolean {
        val parent = markerFile.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) return false
        val tmp = File(parent, ".${markerFile.name}.tmp.${System.nanoTime()}")
        return try {
            FileOutputStream(tmp).use { out ->
                out.write(content.toByteArray(StandardCharsets.UTF_8))
                sync(out)
            }
            try {
                Files.move(
                    tmp.toPath(),
                    markerFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    tmp.toPath(),
                    markerFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
            readMarker(markerFile) != OwnershipMarker.None
        } catch (_: Throwable) {
            tmp.delete()
            false
        }
    }
}
