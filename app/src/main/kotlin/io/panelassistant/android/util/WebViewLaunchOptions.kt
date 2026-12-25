package io.panelassistant.android.util

import android.content.Context
import android.os.Build
import android.util.Log
import io.panelassistant.android.DashboardEngine
import io.panelassistant.android.control.Su
import io.panelassistant.android.device.profile.ProfileWebViewLaunchOptions
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption

internal enum class WebViewLaunchOptionsState(val wire: String) {
    NONE("none"),
    APPLIED("applied"),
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
    data object Managed : OwnershipMarker
    /** Uncertain SET over pre-existing unmanaged bytes; tracks the exact override lines PA sent. */
    data class Pending(val lines: Set<String>) : OwnershipMarker
}

/**
 * Reconciles typed profile WebView launch options onto `/data/local/tmp/webview-command-line`.
 *
 * Chromium only reads this file on `userdebug`/`eng` builds at WebView process startup. GeckoView
 * never reads it. Every Chromium switch is assembled from compile-time constants and validated
 * bounds, never free text, and an atomically published ownership marker in `noBackupFilesDir`
 * ensures Panel Assistant never deletes an unrelated hand-created file.
 */
internal object WebViewLaunchOptions {
    private const val TAG = "ha-paneld/wv-flags"
    internal const val HELPER_PROTOCOL_MINOR = 25
    internal const val COMMAND_LINE_PATH = "/data/local/tmp/webview-command-line"
    private const val MANAGED_MARKER_NAME = "webview-launch-options-managed"
    private const val MANAGED_MARKER_CONTENT = "managed=1\n"
    private const val PENDING_PREFIX = "pending="
    private val SAFE_LINE = Regex("""^_( --[a-z0-9-]+(?:=[0-9]+)?)+$""")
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

        val existing = readRegularFile(commandLinePath)
        val targetExists = existing != null || Files.exists(commandLinePath, LinkOption.NOFOLLOW_LINKS)
        val priorMarker = readMarker(markerFile)
        val desiredTrimmed = desiredLine.removeSuffix("\n")
        val pendingLanded = priorMarker is OwnershipMarker.Pending &&
            existing != null && existing.removeSuffix("\n") in priorMarker.lines
        val alreadyOwned = priorMarker == OwnershipMarker.Managed || pendingLanded
        if (alreadyOwned && existing == desiredLine) {
            if (pendingLanded) writeMarkerContent(markerFile, MANAGED_MARKER_CONTENT, syncMarker)
            return record(WebViewLaunchOptionsState.APPLIED, changed = false)
        }

        val minor = helperMinor()
        val canUseHelper = minor != null && minor >= HELPER_PROTOCOL_MINOR
        val canUseSu = !canUseHelper && suUsable()
        if (!canUseHelper && !canUseSu) {
            return record(WebViewLaunchOptionsState.UNSUPPORTED_NO_ROOT, changed = false, failed = priorMarker != OwnershipMarker.None)
        }

        // Atomically publish ownership BEFORE mutating the target file. When writing over a
        // pre-existing unmanaged file, record `pending=<line>` first so a timeout followed by a
        // late rename still identifies and clears our override without deleting unrelated bytes.
        val preWriteContent = when {
            priorMarker == OwnershipMarker.Managed -> null
            pendingLanded || (!targetExists && priorMarker == OwnershipMarker.None) -> MANAGED_MARKER_CONTENT
            else -> {
                val pendingLines = ((priorMarker as? OwnershipMarker.Pending)?.lines.orEmpty() + desiredTrimmed)
                pendingLines.joinToString("") { "$PENDING_PREFIX$it\n" }
            }
        }
        if (preWriteContent != null && !writeMarkerContent(markerFile, preWriteContent, syncMarker)) {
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
            if (reply == WebViewFlagsReply.ERR && preWriteContent != null && !pendingLanded) {
                when (priorMarker) {
                    OwnershipMarker.None -> markerFile.delete()
                    is OwnershipMarker.Pending -> writeMarkerContent(
                        markerFile,
                        priorMarker.lines.joinToString("") { "$PENDING_PREFIX$it\n" },
                        syncMarker,
                    )
                    OwnershipMarker.Managed -> Unit
                }
            }
            return record(WebViewLaunchOptionsState.UNSUPPORTED_NO_ROOT, changed = false, failed = true)
        }
        // Promote pending ownership to full managed ownership once SET is confirmed; if promotion fails
        // (e.g. ENOSPC), the pending=<desiredLine> marker already matches disk and still clears cleanly.
        if (preWriteContent != null && preWriteContent != MANAGED_MARKER_CONTENT) {
            writeMarkerContent(markerFile, MANAGED_MARKER_CONTENT, syncMarker)
        }
        return record(WebViewLaunchOptionsState.APPLIED, changed = existing != desiredLine)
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
        when (val marker = readMarker(markerFile)) {
            OwnershipMarker.None -> return WebViewLaunchOptionsCleanup.NOT_MANAGED
            is OwnershipMarker.Pending -> {
                val current = readRegularFile(commandLinePath)
                if (current == null) {
                    if (!Files.exists(commandLinePath, LinkOption.NOFOLLOW_LINKS)) {
                        val removed = !markerFile.exists() || markerFile.delete()
                        if (updateState && removed) currentState = WebViewLaunchOptionsState.NONE
                        return if (removed) WebViewLaunchOptionsCleanup.NOT_MANAGED else WebViewLaunchOptionsCleanup.FAILED
                    }
                    if (updateState) currentState = WebViewLaunchOptionsState.UNSUPPORTED_NO_ROOT
                    return WebViewLaunchOptionsCleanup.FAILED
                }
                if (current.removeSuffix("\n") !in marker.lines) {
                    // The uncertain SET never replaced the owner's unrelated bytes; leave them untouched.
                    val removed = !markerFile.exists() || markerFile.delete()
                    if (updateState && removed) currentState = WebViewLaunchOptionsState.NONE
                    return if (removed) WebViewLaunchOptionsCleanup.NOT_MANAGED else WebViewLaunchOptionsCleanup.FAILED
                }
            }
            OwnershipMarker.Managed -> Unit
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

    private fun readMarker(markerFile: File): OwnershipMarker {
        val text = runCatching {
            if (!markerFile.isFile) return OwnershipMarker.None
            markerFile.readText(StandardCharsets.UTF_8)
        }.getOrNull() ?: return OwnershipMarker.None
        if (text == MANAGED_MARKER_CONTENT) return OwnershipMarker.Managed
        if (!text.endsWith("\n")) return OwnershipMarker.None
        val lines = text.removeSuffix("\n").split('\n')
        if (lines.isEmpty() || lines.any { !it.startsWith(PENDING_PREFIX) }) return OwnershipMarker.None
        val parsed = lines.map { it.removePrefix(PENDING_PREFIX) }
        if (parsed.any { !SAFE_LINE.matches(it) }) return OwnershipMarker.None
        return OwnershipMarker.Pending(parsed.toSet())
    }

    private fun readRegularFile(path: Path): String? = runCatching {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || !Files.isReadable(path)) return null
        String(Files.readAllBytes(path), StandardCharsets.UTF_8)
    }.getOrNull()

    internal fun writeMarker(
        markerFile: File,
        sync: (FileOutputStream) -> Unit = { it.fd.sync() },
    ): Boolean = writeMarkerContent(markerFile, MANAGED_MARKER_CONTENT, sync)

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
