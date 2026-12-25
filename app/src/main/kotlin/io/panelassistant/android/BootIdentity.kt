package io.panelassistant.android

import android.content.Context
import android.provider.Settings
import io.panelassistant.android.control.Su
import io.panelassistant.android.panelassistant.LocalAdbCommandReply
import io.panelassistant.android.panelassistant.RootLocalAdbEndpoint
import io.panelassistant.android.util.HelperClient
import java.io.File

private const val KERNEL_BOOT_ID_PATH = "/proc/sys/kernel/random/boot_id"
private val KERNEL_BOOT_UUID =
    Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
private val BOOT_COUNT_IDENTITY = Regex("boot-count-[1-9][0-9]*")

@Volatile
private var cachedKernelBootUuid: String? = null

/**
 * An opaque identity for the panel's current boot, for app-owned state scoped to one boot
 * (stall counts, root-loss history, ADB lease custody, helper-replacement state).
 *
 * Direct reads of `/proc/sys/kernel/random/boot_id` work on permissive Android 8.1 and on
 * enforcing Android 9+ (where SELinux labels `/proc/sys/kernel/random` as `proc_random` and
 * grants `domain` read access). On enforcing Android 8.1 the file carries the generic `proc`
 * label and SELinux denies untrusted apps; fall back to Android's own [Settings.Global.BOOT_COUNT]
 * (`boot-count-<n>`, n >= 1), which needs no permission or root. Returns null when neither source
 * can identify this boot so callers treat unknown as a refusal.
 */
internal fun panelBootIdentity(context: Context): String? = panelBootIdentity(
    readDirect = ::readDirectKernelBootUuid,
    readBootCount = { readAndroidBootCount(context) },
)

internal fun panelBootIdentity(
    readDirect: () -> String?,
    readBootCount: () -> Int?,
): String? = readDirect()?.trim()?.takeIf(KERNEL_BOOT_UUID::matches)
    ?: readBootCount()?.takeIf { it >= 1 }?.let { "boot-count-$it" }

internal fun isValidPanelBootIdentity(value: String): Boolean =
    KERNEL_BOOT_UUID.matches(value) || BOOT_COUNT_IDENTITY.matches(value)

internal fun readAndroidBootCount(context: Context): Int? = runCatching {
    Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT)
}.getOrNull()?.takeIf { it >= 1 }

/**
 * This boot's kernel UUID from `/proc/sys/kernel/random/boot_id`, required when an external peer
 * (the root helper's Guard DB journal or Panel Assistant's recovery verification over ADB) compares
 * directly against that `/proc` file.
 *
 * Reads the file directly where SELinux permits it (permissive 8.1 and Android 9+), and falls back
 * to root (`su`) and then the bundled helper (`PA_OBSERVE recovery`) on enforcing Android 8.1.
 * A validated UUID is immutable for this boot and cached for the process lifetime; failures are
 * never cached so unknown stays a refusal until a source answers.
 */
internal fun kernelBootIdentity(): String? = kernelBootIdentity(::readKernelBootIdentity)

internal fun kernelBootIdentity(readBootId: () -> String?): String? =
    readBootId()?.trim()?.takeIf(KERNEL_BOOT_UUID::matches)

internal fun readKernelBootIdentity(): String? {
    cachedKernelBootUuid?.let { return it }
    return readKernelBootIdentity(
        readDirect = ::readDirectKernelBootUuid,
        readRoot = ::readRootKernelBootUuid,
        readHelper = ::readHelperKernelBootUuid,
    )?.also { cachedKernelBootUuid = it }
}

internal fun readKernelBootIdentity(
    readDirect: () -> String?,
    readRoot: () -> String?,
    readHelper: () -> String?,
): String? =
    readDirect()?.trim()?.takeIf(KERNEL_BOOT_UUID::matches)
        ?: readRoot()?.trim()?.takeIf(KERNEL_BOOT_UUID::matches)
        ?: readHelper()?.trim()?.takeIf(KERNEL_BOOT_UUID::matches)

internal fun readDirectKernelBootUuid(): String? =
    runCatching { File(KERNEL_BOOT_ID_PATH).readText().trim() }.getOrNull()

private fun readRootKernelBootUuid(): String? =
    runCatching { Su.runOutputIsolatedBounded("cat $KERNEL_BOOT_ID_PATH", 64L, 1_000L)?.trim() }.getOrNull()

private fun readHelperKernelBootUuid(): String? = runCatching {
    val reply = RootLocalAdbEndpoint(HelperClient).command("PA_OBSERVE", listOf("recovery")) { it(); true }
    (reply as? LocalAdbCommandReply.Fields)?.fields?.get("boot_id")
}.getOrNull()
