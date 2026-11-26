package io.panelassistant.android.util

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Checks GitHub releases for available updates to the installed HA Companion app. Panel Assistant owns
 * offers for the panel app itself. Catalog state is cached, but every entry remains tied to the channel
 * and device safety policy used to resolve it.
 */
object UpdateChecker {

    data class UpdateInfo(
        val label: String,
        val currentVersion: String,
        val latestVersion: String,
        val releaseUrl: String,
        /** Stable locale-neutral identity; [label] remains the exact compatibility and ignore-map key. */
        val component: String,
        /** Exact release tag from the cached resolver when that resolver retains one. Never a URL. */
        val tag: String? = null,
        /** Authoritative source-release classification; never infer stability from version text alone. */
        val prerelease: Boolean = false,
    ) {
        constructor(
            label: String,
            currentVersion: String,
            latestVersion: String,
            releaseUrl: String,
        ) : this(label, currentVersion, latestVersion, releaseUrl, component = "")
    }

    internal data class CompanionPolicy(val channel: String, val maxVersion: String?)

    internal sealed interface Resolution {
        data class Resolved(val update: UpdateInfo?) : Resolution
        data object Failed : Resolution
    }

    internal data class CacheReconciliation(
        val available: List<UpdateInfo>,
        val companionCachePolicy: CompanionPolicy?,
    )

    /**
     * The newest catalog release for one component, kept whether or not it is newer than what is
     * installed and whether or not the component is installed at all. [available] deliberately omits
     * up-to-date and absent components, so the Home Assistant update entities read this instead. Each target
     * records the policy that resolved it; a reader asking under any other channel or cap gets nothing.
     */
    internal data class ResolvedTarget(
        val version: String,
        val tag: String,
        val releaseUrl: String,
        val channel: String,
        val cap: String?,
        val capped: Boolean = false,
        val newestVersion: String? = null,
    )

    @Volatile var available: List<UpdateInfo> = emptyList()
        private set
    @Volatile private var resolvedCompanion: ResolvedTarget? = null

    /** Called after every completed [check]; the service republishes the update entities from it. */
    @Volatile var onChecked: (() -> Unit)? = null
    @Volatile private var companionCachePolicy: CompanionPolicy? = null
    private val checkMutex = Mutex()

    /** When the last scheduled lookup ran and its result: [SCHEDULED_OK], [SCHEDULED_SKIPPED] or the
     *  failure class. Shown in /diag so an owner whose firewall blocks GitHub can see what the panel tried. */
    data class ScheduledAttempt(val atMs: Long, val result: String)

    @Volatile var lastScheduled: ScheduledAttempt? = null
        internal set

    /** The service's start-up and daily lookup. It asks GitHub only when a Companion app is installed; the
     *  manual refresh and the lookup after a Companion install call [check] directly and always run. */
    suspend fun scheduledCheck(context: Context, companionChannel: String, companionMaxVersion: String?) =
        scheduledCheck(installedCompanion(context), companionChannel, companionMaxVersion) {
            CompanionInstaller.target(companionChannel, companionMaxVersion)
        }

    internal suspend fun scheduledCheck(
        companion: Pair<String, String>?,
        companionChannel: String,
        companionMaxVersion: String?,
        resolve: () -> CompanionInstaller.Target?,
    ) {
        val result = if (companion == null) {
            // No request at all; observers still hear that the scheduled check completed.
            onChecked?.let { runCatching { it() } }
            SCHEDULED_SKIPPED
        } else {
            runCatching { check(companion, companionChannel, companionMaxVersion, resolve) }
                .getOrElse { it.javaClass.simpleName }
        }
        lastScheduled = ScheduledAttempt(System.currentTimeMillis(), result)
    }

    /** Resolve the Companion under one serialized cache transaction. A failed lookup keeps its last-known
     *  result; a successful lookup authoritatively adds or removes the update. Returns [SCHEDULED_OK] when a
     *  release was resolved, otherwise the failure class. */
    suspend fun check(
        context: Context,
        companionChannel: String = "stable",
        companionMaxVersion: String?,
    ): String = check(installedCompanion(context), companionChannel, companionMaxVersion) {
        CompanionInstaller.target(companionChannel, companionMaxVersion)
    }

    internal suspend fun check(
        companion: Pair<String, String>?,
        companionChannel: String,
        companionMaxVersion: String?,
        resolve: () -> CompanionInstaller.Target?,
    ): String = withContext(Dispatchers.IO) {
        val outcome = checkMutex.withLock {
            val previous = available
            // Resolved even when no Companion is installed: absent is an installable state for the
            // update entity. The banner's `available` projection below still ignores an absent app.
            ReleaseCatalog.lastFailure = null
            val companionResolved = resolve()
            val companionResolution = if (companion == null) {
                Resolution.Resolved(null)
            } else {
                ComponentUpdater.resolveUpdate(companion.second, installedNormalize = ::stripVariant) {
                    companionResolved?.let { ComponentUpdater.Target(it.version, it.apkUrl, it.releaseUrl) }
                }.toResolution { target ->
                    UpdateInfo(
                        COMPANION_LABEL,
                        companion.second,
                        target.version,
                        target.releaseUrl,
                        "companion",
                    )
                }
            }

            val requested = CompanionPolicy(companionChannel, companionMaxVersion)
            val reconciled = reconcileCache(
                previous = previous,
                requested = requested,
                companionCachedPolicy = companionCachePolicy,
                companionResolution = companionResolution,
            )
            available = reconciled.available
            companionCachePolicy = reconciled.companionCachePolicy
            // A failed lookup keeps the previous target; readers only accept one resolved under their
            // exact policy, so a target from another channel or cap can never be reused.
            companionResolved?.let {
                resolvedCompanion = ResolvedTarget(
                    version = it.version,
                    tag = it.tag,
                    releaseUrl = it.releaseUrl,
                    channel = companionChannel,
                    cap = companionMaxVersion,
                    capped = it.capped,
                    newestVersion = it.newestVersion,
                )
            }
            if (companionResolved != null) SCHEDULED_OK else ReleaseCatalog.lastFailure ?: "no release found"
        }
        onChecked?.let { runCatching { it() } }
        outcome
    }

    /** The Companion target resolved under exactly [channel] and [cap], or null. Never triggers a lookup. */
    internal fun companionTarget(channel: String, cap: String?): ResolvedTarget? =
        samePolicy(resolvedCompanion, channel, cap)

    /** A target is reusable only under the exact channel and safety cap that resolved it. */
    internal fun samePolicy(target: ResolvedTarget?, channel: String, cap: String?): ResolvedTarget? =
        target?.takeIf { it.channel == channel && it.cap == cap }

    /** Restore the Companion target from an earlier process. */
    internal fun restoreTargets(companion: String) {
        if (resolvedCompanion == null) resolvedCompanion = decodeTarget(companion)
    }

    /** The current targets encoded for [restoreTargets], in the stored pair whose retired panel-app half
     *  stays blank; blank when the Companion has none. */
    internal fun persistableTargets(): Pair<String, String> =
        "" to (resolvedCompanion?.let(::encodeTarget) ?: "")

    internal fun encodeTarget(target: ResolvedTarget): String = JSONObject()
        .put("version", target.version)
        .put("tag", target.tag)
        .put("release_url", target.releaseUrl)
        .put("channel", target.channel)
        .put("cap", target.cap ?: JSONObject.NULL)
        .put("capped", target.capped)
        .put("newest", target.newestVersion ?: JSONObject.NULL)
        .toString()

    /** Persisted input is re-validated as strictly as a fresh resolution; anything odd is absence. */
    internal fun decodeTarget(raw: String): ResolvedTarget? {
        if (raw.isBlank() || raw.length > MAX_PERSISTED_TARGET_CHARS) return null
        return runCatching {
            val json = JSONObject(raw)
            fun stringField(key: String): String? = json.opt(key).takeIf { it is String } as String?
            val version = stringField("version")?.takeIf { compareCompanionVersions(it, it) != null } ?: return null
            val tag = stringField("tag")?.takeIf(ReleaseCatalog::validTag) ?: return null
            val releaseUrl = stringField("release_url")?.takeIf { it.isEmpty() || it.startsWith("https://") } ?: return null
            val channel = stringField("channel")?.takeIf { it == "stable" || it == "prerelease" } ?: return null
            ResolvedTarget(
                version = version,
                tag = tag,
                releaseUrl = releaseUrl,
                channel = channel,
                cap = stringField("cap"),
                capped = json.optBoolean("capped", false),
                newestVersion = stringField("newest"),
            )
        }.getOrNull()
    }

    private const val MAX_PERSISTED_TARGET_CHARS = 4_096

    /** Map a component's resolve -> compare -> decide [ComponentUpdater.Outcome] onto this checker's cache
     *  [Resolution]: an unresolved lookup is a [Resolution.Failed] (preserve last-known), an up-to-date
     *  component authoritatively resolves to no update, and an available update resolves to its [UpdateInfo]. */
    private inline fun ComponentUpdater.Outcome.toResolution(update: (ComponentUpdater.Target) -> UpdateInfo): Resolution =
        when (this) {
            ComponentUpdater.Outcome.Unresolved -> Resolution.Failed
            ComponentUpdater.Outcome.UpToDate -> Resolution.Resolved(null)
            is ComponentUpdater.Outcome.Update -> Resolution.Resolved(update(target))
        }

    /** Pure cache transaction: a failure preserves only an entry resolved for the exact requested policy,
     *  while a successful null result authoritatively clears it. */
    internal fun reconcileCache(
        previous: List<UpdateInfo>,
        requested: CompanionPolicy,
        companionCachedPolicy: CompanionPolicy?,
        companionResolution: Resolution,
    ): CacheReconciliation {
        val companion = when (companionResolution) {
            is Resolution.Resolved -> companionResolution.update
            Resolution.Failed -> previous.firstOrNull { it.label == COMPANION_LABEL }
                .takeIf { companionCachedPolicy == requested }
        }
        return CacheReconciliation(
            available = listOfNotNull(companion),
            companionCachePolicy = if (companionResolution is Resolution.Resolved) requested else companionCachedPolicy,
        )
    }

    /** Available updates minus any the user dismissed at their current latest version. */
    fun visible(ignored: Map<String, String>): List<UpdateInfo> = filterIgnored(available, ignored)

    /** Revalidate the cache against the current install state and version. This drops a stale Companion
     *  entry after uninstall or successful install even when the following network refresh failed. */
    fun current(context: Context, ignored: Map<String, String> = emptyMap()): List<UpdateInfo> {
        val companion = installedCompanion(context)
        return filterCurrent(filterIgnored(available, ignored), companion?.second)
    }

    private fun installedCompanion(context: Context): Pair<String, String>? = COMPANION_PKGS.firstNotNullOfOrNull { pkg ->
        runCatching {
            val version = context.packageManager.getPackageInfo(pkg, 0).versionName ?: ""
            pkg to version
        }.getOrNull()
    }

    /** Pure core of [current]. */
    internal fun filterCurrent(list: List<UpdateInfo>, companionVersion: String?): List<UpdateInfo> = list.mapNotNull { info ->
        if (info.label != COMPANION_LABEL) return@mapNotNull info
        val installed = companionVersion?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        if (ComponentUpdater.isUpdate(info.latestVersion, installed, installedNormalize = ::stripVariant)) {
            info.copy(currentVersion = installed)
        } else null
    }

    internal val COMPANION_PKGS = listOf(
        CompanionInstaller.FULL_PKG,
        CompanionInstaller.MINIMAL_PKG,
    )

    internal fun filterIgnored(list: List<UpdateInfo>, ignored: Map<String, String>): List<UpdateInfo> =
        list.filterNot { ignored[it.label] == it.latestVersion }

    /** HA Companion version names carry a variant suffix that is not a prerelease marker. */
    internal fun stripVariant(v: String): String = Regex("-(?:full|minimal|wear)$").replace(v.trim(), "")

    private data class ParsedVersion(val numeric: List<Int>, val suffix: String)

    private fun parseVersion(value: String): ParsedVersion? {
        val normalized = value.trim().removePrefix("v")
        val base = normalized.substringBefore('-')
        if (base.isEmpty()) return null
        val numeric = base.split('.').map { it.toIntOrNull() ?: return null }
        return ParsedVersion(numeric, normalized.substringAfter('-', ""))
    }

    /** Keep Companion release selection and installer decisions on the vendor's final-counter order. */
    internal fun compareCompanionVersions(candidate: String, current: String): Int? =
        compareDottedVersions(candidate, current) { left, right ->
            comparePrerelease(left.lowercase(), right.lowercase())
        }

    /** Compare prerelease identifiers by SemVer after expanding compact release labels such as rc2. */
    internal fun compareVersions(candidate: String, current: String): Int? {
        return compareDottedVersions(
            withoutBuildMetadata(candidate) ?: return null,
            withoutBuildMetadata(current) ?: return null,
            ::compareSemVerPrerelease,
        )
    }

    private val identifiers = Regex("[0-9A-Za-z-]+(?:\\.[0-9A-Za-z-]+)*")
    private val compactStage = Regex("(alpha|beta|preview|rc)([0-9]+)")

    private fun withoutBuildMetadata(version: String): String? {
        val value = version.trim()
        val release = value.substringBefore('+')
        if ('+' in value && !identifiers.matches(value.substringAfter('+'))) return null
        if ('-' in release && !identifiers.matches(release.substringAfter('-'))) return null
        return release
    }

    private fun compareDottedVersions(
        candidate: String,
        current: String,
        compareSuffix: (String, String) -> Int,
    ): Int? {
        val left = parseVersion(candidate) ?: return null
        val right = parseVersion(current) ?: return null
        for (i in 0 until maxOf(left.numeric.size, right.numeric.size)) {
            val compared = left.numeric.getOrElse(i) { 0 }.compareTo(right.numeric.getOrElse(i) { 0 })
            if (compared != 0) return compared
        }
        if (left.suffix == right.suffix) return 0
        if (left.suffix.isEmpty()) return 1
        if (right.suffix.isEmpty()) return -1
        return compareSuffix(left.suffix, right.suffix)
    }

    private fun compareSemVerPrerelease(left: String, right: String): Int {
        fun identifiers(value: String): List<String> {
            val parts = value.split('.')
            val stage = compactStage.matchEntire(parts.first()) ?: return parts
            return stage.destructured.toList() + parts.drop(1)
        }

        val a = identifiers(left)
        val b = identifiers(right)
        for ((index, identifier) in a.withIndex()) {
            val other = b.getOrNull(index) ?: return 1
            val aNumeric = identifier.all { it in '0'..'9' }
            val bNumeric = other.all { it in '0'..'9' }
            val order = when {
                aNumeric && bNumeric -> {
                    val x = identifier.trimStart('0')
                    val y = other.trimStart('0')
                    x.length.compareTo(y.length).takeIf { it != 0 } ?: x.compareTo(y)
                }
                aNumeric != bNumeric -> bNumeric.compareTo(aNumeric)
                else -> identifier.compareTo(other)
            }
            if (order != 0) return order
        }
        return a.size.compareTo(b.size)
    }

    private fun comparePrerelease(left: String, right: String): Int {
        fun parts(value: String): Pair<String, Int> {
            val label = Regex("[a-z]+").find(value)?.value.orEmpty()
            val number = Regex("\\d+").findAll(value).lastOrNull()?.value?.toIntOrNull() ?: 0
            return label to number
        }
        fun rank(label: String): Int = when (label) {
            "alpha" -> 0
            "beta" -> 1
            "rc" -> 2
            else -> -1
        }
        val (leftLabel, leftNumber) = parts(left)
        val (rightLabel, rightNumber) = parts(right)
        if (leftLabel != rightLabel) {
            val leftRank = rank(leftLabel)
            val rightRank = rank(rightLabel)
            if (leftRank != rightRank) return leftRank.compareTo(rightRank)
            return leftLabel.compareTo(rightLabel)
        }
        return leftNumber.compareTo(rightNumber)
    }

    internal fun isNewer(candidate: String, current: String): Boolean = compareVersions(candidate, current)?.let { it > 0 } == true

    private const val COMPANION_LABEL = "HA Companion"
    const val SCHEDULED_OK = "ok"
    const val SCHEDULED_SKIPPED = "skipped, no Companion installed"
}
