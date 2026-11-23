package io.panelassistant.android.platform

import org.json.JSONArray
import org.json.JSONObject

/**
 * The vendor software a panel runs, as far as an ordinary app can read it: the Android build fingerprint
 * and the vendor's own app (the device owner, else the profile's vendor launcher), with its version.
 *
 * Both are needed. A Shelly Wall Display update replaces only its Stargate app and leaves the fingerprint
 * untouched; a Tuya TPA10 update is a full system image and has no vendor app to compare. The compared key
 * is the fingerprint, the package and its versionCode; the version name and update time are display only.
 */
data class VendorApp(
    val packageName: String,
    /** [ROLE_DEVICE_OWNER] or [ROLE_VENDOR_HOME]. */
    val role: String,
    val versionName: String?,
    val versionCode: Long,
    val updatedAtMs: Long?,
) {
    companion object {
        const val ROLE_DEVICE_OWNER = "device_owner"
        const val ROLE_VENDOR_HOME = "vendor_home"
    }
}

data class VendorIdentity(val fingerprint: String, val app: VendorApp?) {
    fun sameAs(other: VendorIdentity): Boolean =
        fingerprint == other.fingerprint &&
            app?.packageName == other.app?.packageName &&
            app?.versionCode == other.app?.versionCode

    fun describe(): String = describe(PublicVendorMetadata(listOfNotNull(app?.packageName)))

    internal fun describe(metadata: PublicVendorMetadata): String =
        "fingerprint=${metadata.vendorText(fingerprint) ?: "?"} vendor=${metadata.appText(app)}"
}

/** The public projection can use all retained identities without changing what is stored or authenticated. */
internal class PublicVendorMetadata(packageNames: Collection<String>) {
    private val packages = packageNames.filter(String::isNotEmpty).toSet()

    fun text(value: String?): String? = value?.takeIf { text ->
        text.isNotBlank() && text.none { it.isISOControl() || it == '\u2028' || it == '\u2029' } &&
            packages.none { text.contains(it, ignoreCase = true) }
    }

    // Live metadata can precede a successful Android query, and a recorded field may mention a
    // package it never observed. Filter package-shaped text in both cases.
    fun vendorText(value: String?): String? = text(value)?.takeUnless { it.containsPackageName() }

    fun role(app: VendorApp): String =
        text(app.role)?.takeIf { it == VendorApp.ROLE_DEVICE_OWNER || it == VendorApp.ROLE_VENDOR_HOME } ?: "?"

    fun appText(app: VendorApp?): String =
        app?.let { "${role(it)} ${vendorText(it.versionName) ?: "?"} (${it.versionCode})" } ?: "none"

    fun checks(results: Map<String, String>): Map<String, String> =
        results.filterKeys { vendorText(it) != null }.mapValues { vendorText(it.value) ?: "?" }

    // A letter-starting segment after a dot can continue an Android package name. Numeric
    // continuations in build and version strings (RD2A.211001.002, 2.6.8-beta.33) stay visible.
    private fun String.containsPackageName(): Boolean {
        var letterBeforeDot = false
        for (index in indices) {
            val ch = this[index]
            when {
                ch.isPackageLetter() -> letterBeforeDot = true
                ch == '.' -> {
                    val next = getOrNull(index + 1)
                    if (letterBeforeDot && next?.isPackageLetter() == true) return true
                    if (next != '.') letterBeforeDot = false
                }
                ch !in '0'..'9' && ch != '_' -> letterBeforeDot = false
            }
        }
        return false
    }

    private fun Char.isPackageLetter(): Boolean = this in 'a'..'z' || this in 'A'..'Z'

    companion object {
        fun from(state: VendorSoftwareState?, additionalPackages: Collection<String> = emptyList()): PublicVendorMetadata =
            PublicVendorMetadata(buildList {
                addAll(additionalPackages)
                state?.let {
                    it.baseline.app?.packageName?.let(::add)
                    it.transitions.forEach { transition ->
                        transition.from.app?.packageName?.let(::add)
                        transition.to.app?.packageName?.let(::add)
                    }
                }
            })
    }
}

/** One observed change. [checks] is null until the self-checks that follow it have run. */
data class VendorTransition(
    val atMs: Long,
    val from: VendorIdentity,
    val to: VendorIdentity,
    val checks: Map<String, String>?,
) {
    fun describe(): String = describe(PublicVendorMetadata(listOfNotNull(from.app?.packageName, to.app?.packageName)))

    internal fun describe(metadata: PublicVendorMetadata): String {
        val parts = buildList {
            if (from.fingerprint != to.fingerprint) {
                add("fingerprint ${metadata.vendorText(from.fingerprint) ?: "?"} -> ${metadata.vendorText(to.fingerprint) ?: "?"}")
            }
            val samePackage = from.app?.packageName == to.app?.packageName
            if (!samePackage || from.app?.versionCode != to.app?.versionCode) {
                val other = if (samePackage || from.app == null || to.app == null) "" else " (another package)"
                add("vendor ${metadata.appText(from.app)} -> ${metadata.appText(to.app)}$other")
            }
        }
        return parts.joinToString("; ")
    }
}

/** What is stored: the current baseline, when it was first seen, and the latest transitions, newest last. */
data class VendorSoftwareState(
    val baseline: VendorIdentity,
    val sinceMs: Long,
    val transitions: List<VendorTransition>,
) {
    /** The newest transition whose self-checks have not run yet, if any. */
    val pendingChecks: VendorTransition? get() = transitions.lastOrNull()?.takeIf { it.checks == null }
}

/**
 * The pure rule. Invariant: the stored baseline changes only to the identity just read, and every change
 * of a stored baseline is written together with exactly one transition naming the old and new identity;
 * the first read records a baseline and no transition.
 */
object VendorSoftwareLedger {
    const val MAX_TRANSITIONS = 5

    /** Check results recorded for a transition another change overtook before its checks ran. */
    val SUPERSEDED: Map<String, String> = mapOf("checks" to "superseded")

    sealed interface Outcome {
        /** No baseline was stored: this read becomes it, with no transition. */
        data class Recorded(val state: VendorSoftwareState) : Outcome

        /** Same identity; nothing to write. */
        data class Unchanged(val state: VendorSoftwareState) : Outcome

        /** A new baseline and the transition that led to it, to be written in one commit. */
        data class Changed(val state: VendorSoftwareState, val transition: VendorTransition) : Outcome
    }

    fun observe(stored: VendorSoftwareState?, current: VendorIdentity, nowMs: Long): Outcome {
        if (stored == null) return Outcome.Recorded(VendorSoftwareState(current, nowMs, emptyList()))
        if (stored.baseline.sameAs(current)) {
            // The version name or update time may still differ (display only): keep the stored record.
            return Outcome.Unchanged(stored)
        }
        val transition = VendorTransition(nowMs, stored.baseline, current, checks = null)
        // A transition whose checks never ran (the process stopped first) is settled as superseded, never
        // given results the current build produced, so only the new one is pending.
        val settled = stored.transitions.map { if (it.checks == null) it.copy(checks = SUPERSEDED) else it }
        val transitions = (settled + transition).takeLast(MAX_TRANSITIONS)
        return Outcome.Changed(VendorSoftwareState(current, nowMs, transitions), transition)
    }

    /** The stored state with the newest transition's check results filled in. */
    fun withChecks(state: VendorSoftwareState, checks: Map<String, String>): VendorSoftwareState {
        val last = state.transitions.lastOrNull() ?: return state
        return state.copy(transitions = state.transitions.dropLast(1) + last.copy(checks = checks))
    }

    fun encode(state: VendorSoftwareState): String = JSONObject()
        .put("v", 1)
        .put("baseline", identityJson(state.baseline))
        .put("since", state.sinceMs)
        .put("transitions", JSONArray().apply {
            state.transitions.forEach { t ->
                put(JSONObject()
                    .put("at", t.atMs)
                    .put("from", identityJson(t.from))
                    .put("to", identityJson(t.to))
                    .put("checks", t.checks?.let { JSONObject(it as Map<*, *>) } ?: JSONObject.NULL))
            }
        })
        .toString()

    /** Null for an absent or unreadable record, which then records a fresh baseline. */
    fun decode(raw: String?): VendorSoftwareState? = raw?.let {
        runCatching {
            val o = JSONObject(it)
            if (o.optInt("v") != 1) return null
            val transitions = o.getJSONArray("transitions").let { a ->
                (0 until a.length()).map { i ->
                    val t = a.getJSONObject(i)
                    VendorTransition(
                        t.getLong("at"),
                        parseIdentity(t.getJSONObject("from")),
                        parseIdentity(t.getJSONObject("to")),
                        t.optJSONObject("checks")?.let { c -> c.keys().asSequence().associateWith { k -> c.getString(k) } },
                    )
                }
            }
            VendorSoftwareState(parseIdentity(o.getJSONObject("baseline")), o.getLong("since"), transitions)
        }.getOrNull()
    }

    fun identityJson(identity: VendorIdentity): JSONObject = JSONObject()
        .put("fingerprint", identity.fingerprint)
        .put("vendor", identity.app?.let(::appJson) ?: JSONObject.NULL)

    fun appJson(app: VendorApp): JSONObject = JSONObject()
        .put("package", app.packageName)
        .put("role", app.role)
        .put("version_name", app.versionName ?: JSONObject.NULL)
        .put("version_code", app.versionCode)
        .put("updated_at", app.updatedAtMs ?: JSONObject.NULL)

    private fun parseIdentity(o: JSONObject): VendorIdentity = VendorIdentity(
        o.getString("fingerprint"),
        (if (o.isNull("vendor")) null else o.getJSONObject("vendor"))?.let { v ->
            VendorApp(
                v.getString("package"),
                v.getString("role"),
                v.optString("version_name").takeIf { !v.isNull("version_name") },
                v.getLong("version_code"),
                v.optLong("updated_at").takeIf { !v.isNull("updated_at") },
            )
        },
    )
}
