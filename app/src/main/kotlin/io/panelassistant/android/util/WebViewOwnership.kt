package io.panelassistant.android.util

import io.panelassistant.android.device.WebViewSpec
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** Device-local binding for WebView rollback ownership; never exported in portable settings backups. */
internal data class WebViewOwnershipBinding(
    val panelId: String,
    val buildFingerprintSha256: String,
    val androidSdk: Int,
    val userId: Int,
    /** True when only [userId] exists, false when another Android user exists, null when unread. */
    val singleUser: Boolean?,
)

internal data class WebViewPackageBaseline(
    val pkg: String,
    val versionName: String,
    val versionCode: Long,
    val signers: Set<String>,
    val apkSha256: String,
    val splitSha256: List<String>,
    val systemApp: Boolean,
    val updatedSystemApp: Boolean,
    val installerPackage: String?,
    val installerReadable: Boolean,
)

internal data class WebViewSystemFallback(
    val pkg: String,
    val codePath: String,
    val versionName: String,
    val versionCode: Long,
    val signers: Set<String>,
    val apkSha256: String,
    val splitSha256: List<String>,
    val enabled: Boolean,
    val installed: Boolean,
    val frameworkValid: Boolean,
)

internal data class WebViewPreSubmitCapture(
    val binding: WebViewOwnershipBinding,
    val activeBaseline: WebViewPackageBaseline,
    val systemFallback: WebViewSystemFallback?,
)

internal data class WebViewInstalledSnapshot(
    val pkg: String,
    val versionName: String,
    val versionCode: Long,
    val signers: Set<String>,
    val apkSha256: String,
    val splitSha256: List<String>,
    val sourcePath: String,
    val lastUpdateMs: Long?,
    val systemApp: Boolean,
    val updatedSystemApp: Boolean,
    val installerPackage: String?,
    val installerReadable: Boolean,
    val playManaged: Boolean?,
)

internal data class HiddenSystemPackage(
    val pkg: String,
    val codePath: String,
    val versionName: String,
    val versionCode: Long,
    val targetSdk: Int?,
    val splits: List<String>,
    val systemApp: Boolean,
    val updatedSystemApp: Boolean,
    val userInstalled: Boolean,
    val userHidden: Boolean,
    val userEnabled: Boolean,
)

internal data class WebViewUpdateServiceState(
    val packageConfigured: Boolean,
    val packageValid: Boolean,
    val minVersionCode: Long?,
    val minTargetSdk: Int?,
)

internal data class ResolvedSystemApks(
    val baseApk: File,
    val splitApks: List<Pair<String, File>>,
)

internal data class VerifiedOwnership(
    val pkg: String,
    val versionCode: Long,
    val versionName: String,
    val signers: Set<String>,
    val updated: Long,
    val source: String,
    val digest: String,
)

internal data class OwnershipReconcileResult(
    val updatedRecord: JSONObject?,
    val verifiedCache: VerifiedOwnership?,
    val readbackUnavailable: Boolean,
    val clearWitness: Boolean = false,
)

internal object WebViewOwnership {
    internal const val MAX_OWNERSHIP_BYTES = 4096
    internal const val STATE_PREPARED = "prepared"
    internal const val STATE_COMMITTED = "committed"
    internal const val STATE_UNKNOWN = "unknown"
    internal const val STATE_FOREIGN = "foreign"
    internal const val STATE_RESTORED = "restored"
    internal const val REASON_USER_COUNT_UNKNOWN = "user_count_unknown"

    private val STATES = setOf(STATE_PREPARED, STATE_COMMITTED, STATE_UNKNOWN, STATE_FOREIGN, STATE_RESTORED)
    private val SHA256 = Regex("^[0-9a-f]{64}$")
    private val SPLIT_DIGEST = Regex("^[A-Za-z0-9_.-]{1,64}:[0-9a-f]{64}$")
    private val REQUEST_ID = Regex("^[A-Za-z0-9_-]{1,80}$")
    private val PACKAGE_NAME = Regex("^[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)+$")
    private val SAFE_PATH = Regex("^/[A-Za-z0-9._/@+=~-]{1,256}$")
    private val SAFE_VERSION = Regex("^[A-Za-z0-9._+-]{1,64}$")
    private val SAFE_PM_BASE = Regex("^pm install -S [1-9][0-9]{0,12} -r (?:-d )?2>&1$")
    private val SYSTEM_PATH_PREFIXES = listOf("/system/", "/product/", "/system_ext/", "/vendor/", "/apex/")
    private val USER_INFO_RE = Regex("""UserInfo\{(\d+):""")
    private val VERSION_CODE_RE = Regex("""\bversionCode=(\d+)\b""")
    private val TARGET_SDK_RE = Regex("""\btargetSdk=(\d+)\b""")
    private val USER_INSTALLED_RE = Regex("""\binstalled=(true|false)\b""")
    private val USER_HIDDEN_RE = Regex("""\bhidden=(true|false)\b""")
    private val USER_ENABLED_RE = Regex("""\benabled=(\d+)\b""")

    internal fun sha256Text(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    internal fun isSystemPath(path: String, prefixes: List<String> = SYSTEM_PATH_PREFIXES): Boolean =
        SAFE_PATH.matches(path) && !path.contains("..") && prefixes.any { path.startsWith(it) }

    internal fun validRecord(value: JSONObject): Boolean {
        if (value.toString().toByteArray(Charsets.UTF_8).size > MAX_OWNERSHIP_BYTES) return false
        if (value.optInt("schema", -1) != 1) return false
        val state = value.optString("state", "")
        if (state !in STATES) return false
        val revision = value.optInt("revision", -1)
        val acked = value.optInt("mirror_acked_revision", -1)
        if (revision < 1 || acked < 0 || acked > revision) return false
        val panelId = value.optString("panel_id", "")
        val pkg = value.optString("provider_package", "")
        val fingerprint = value.optString("build_fingerprint_sha256", "")
        if (!SHA256.matches(panelId) || !PACKAGE_NAME.matches(pkg) || !SHA256.matches(fingerprint)) return false
        if (value.optInt("android_sdk", 0) <= 0 || value.optInt("user_id", -1) < 0) return false
        val singleUser = value.opt("single_user")
        if (singleUser != null && singleUser !== JSONObject.NULL && singleUser !is Boolean) return false

        val baseline = value.optJSONObject("original_baseline")
        val fallback = value.optJSONObject("system_fallback")
        val prepared = value.optJSONObject("prepared")
        val committed = value.optJSONObject("committed")
        if (baseline != null && !validBaseline(baseline, pkg)) return false
        if (fallback != null && !validFallback(fallback, pkg)) return false
        if (prepared != null && !validPrepared(prepared, pkg)) return false
        if (committed != null && !validCommitted(committed, pkg)) return false

        return when (state) {
            STATE_PREPARED -> baseline != null && fallback != null && fallbackEligible(fallback) && prepared != null && committed == null
            STATE_COMMITTED -> baseline != null && fallback != null && fallbackEligible(fallback) && prepared == null && committed != null
            else -> prepared == null && committed == null
        }
    }

    private fun validSigners(array: JSONArray?): Boolean {
        if (array == null || array.length() == 0 || array.length() > 8) return false
        for (i in 0 until array.length()) {
            if (!SHA256.matches(array.optString(i, ""))) return false
        }
        return true
    }

    private fun validSplits(array: JSONArray?): Boolean {
        if (array == null || array.length() > 16) return false
        for (i in 0 until array.length()) {
            if (!SPLIT_DIGEST.matches(array.optString(i, ""))) return false
        }
        return true
    }

    private fun validBaseline(obj: JSONObject, expectedPkg: String): Boolean =
        obj.optString("package", "") == expectedPkg &&
            obj.optString("version_name", "").isNotBlank() &&
            obj.optLong("version_code", 0L) > 0L &&
            validSigners(obj.optJSONArray("signer_sha256")) &&
            SHA256.matches(obj.optString("apk_sha256", "")) &&
            validSplits(obj.optJSONArray("split_sha256")) &&
            obj.opt("system_app") is Boolean &&
            obj.opt("updated_system_app") is Boolean &&
            obj.opt("installer_readable") is Boolean

    private fun validFallback(obj: JSONObject, expectedPkg: String): Boolean =
        obj.optString("package", "") == expectedPkg &&
            SAFE_PATH.matches(obj.optString("code_path", "")) &&
            !obj.optString("code_path", "").contains("..") &&
            !obj.optString("code_path", "").startsWith("/data/") &&
            obj.optString("version_name", "").isNotBlank() &&
            obj.optLong("version_code", 0L) > 0L &&
            validSigners(obj.optJSONArray("signer_sha256")) &&
            SHA256.matches(obj.optString("apk_sha256", "")) &&
            validSplits(obj.optJSONArray("split_sha256")) &&
            obj.opt("enabled") is Boolean &&
            obj.opt("installed") is Boolean &&
            obj.opt("framework_valid") is Boolean

    private fun fallbackEligible(obj: JSONObject): Boolean =
        obj.optBoolean("enabled") && obj.optBoolean("installed") && obj.optBoolean("framework_valid")

    private fun validPredecessor(obj: JSONObject): Boolean {
        val predHash = obj.opt("predecessor_apk_sha256")
        val predCode = obj.opt("predecessor_version_code")
        return (predHash == null || predHash === JSONObject.NULL || (predHash is String && SHA256.matches(predHash))) &&
            (predCode == null || predCode === JSONObject.NULL || (predCode is Number && predCode.toLong() > 0L))
    }

    private fun validPrepared(obj: JSONObject, expectedPkg: String): Boolean =
        REQUEST_ID.matches(obj.optString("request_id", "")) &&
            obj.optString("package", "") == expectedPkg &&
            obj.optString("version_name", "").isNotBlank() &&
            obj.optLong("version_code", 0L) > 0L &&
            validSigners(obj.optJSONArray("signer_sha256")) &&
            SHA256.matches(obj.optString("apk_sha256", "")) &&
            validPredecessor(obj)

    private fun validCommitted(obj: JSONObject, expectedPkg: String): Boolean =
        REQUEST_ID.matches(obj.optString("request_id", "")) &&
            obj.optString("package", "") == expectedPkg &&
            obj.optString("version_name", "").isNotBlank() &&
            obj.optLong("version_code", 0L) > 0L &&
            validSigners(obj.optJSONArray("signer_sha256")) &&
            SHA256.matches(obj.optString("apk_sha256", "")) &&
            SAFE_PATH.matches(obj.optString("source_path", "")) &&
            validPredecessor(obj)

    internal data class PreparedPlan(
        val record: JSONObject,
        val priorCommittedRecord: JSONObject?,
        val predecessorApkSha256: String,
        val predecessorVersionCode: Long,
    )

    /**
     * Build the durable pre-submission ownership record written before asking PackageManager to install [spec].
     * When single-user scope is proved, writes `prepared` and preserves the original baseline and system fallback
     * across continuous PA-owned upgrades. When the user count is unknown, allows the update to proceed and
     * records it as non-removable (`unknown` / `user_count_unknown`).
     */
    internal fun prepare(
        existing: JSONObject?,
        capture: WebViewPreSubmitCapture,
        requestId: String,
        spec: WebViewSpec,
    ): PreparedPlan {
        val baselineJson = baselineToJson(capture.activeBaseline)
        val committedExisting = existing?.takeIf {
            validRecord(it) &&
                it.optString("state") == STATE_COMMITTED &&
                it.optString("panel_id") == capture.binding.panelId &&
                it.optString("provider_package") == spec.packageName &&
                it.optString("build_fingerprint_sha256") == capture.binding.buildFingerprintSha256 &&
                it.optInt("user_id") == capture.binding.userId &&
                committedMatchesBaseline(it.optJSONObject("committed"), capture.activeBaseline)
        }
        val nextRevision = maxOf(1, (existing?.optInt("revision", 0) ?: 0) + 1)
        val acked = existing?.optInt("mirror_acked_revision", 0)?.coerceIn(0, nextRevision - 1) ?: 0
        if (capture.binding.singleUser == null) {
            val priorRecord = committedExisting?.let { JSONObject(it.toString()) }
            val record = baseRecord(
                capture.binding, spec.packageName, STATE_UNKNOWN, nextRevision, acked, REASON_USER_COUNT_UNKNOWN,
            )
                .put("original_baseline", baselineJson)
                .put("system_fallback", JSONObject.NULL)
                .put("prepared", JSONObject.NULL)
                .put("committed", JSONObject.NULL)
            require(validRecord(record)) { "non-removable WebView ownership record exceeds schema bounds" }
            return PreparedPlan(
                record = record,
                priorCommittedRecord = priorRecord,
                predecessorApkSha256 = capture.activeBaseline.apkSha256,
                predecessorVersionCode = capture.activeBaseline.versionCode,
            )
        }
        require(capture.binding.singleUser == true)
        val fallback = requireNotNull(capture.systemFallback)
        require(fallback.enabled && fallback.installed && fallback.frameworkValid)
        val fallbackJson = fallbackToJson(fallback)
        val sameChainRecord = committedExisting?.takeIf { sameFallback(it.optJSONObject("system_fallback"), fallback) }
        val keptBaseline = sameChainRecord?.let { JSONObject(it.getJSONObject("original_baseline").toString()) } ?: baselineJson
        val keptFallback = sameChainRecord?.let { JSONObject(it.getJSONObject("system_fallback").toString()) } ?: fallbackJson
        val priorRecord = sameChainRecord?.let { JSONObject(it.toString()) }
        val record = baseRecord(capture.binding, spec.packageName, STATE_PREPARED, nextRevision, acked, null)
            .put("original_baseline", keptBaseline)
            .put("system_fallback", keptFallback)
            .put("prepared", JSONObject()
                .put("request_id", requestId)
                .put("package", spec.packageName)
                .put("version_name", spec.version)
                .put("version_code", spec.versionCode)
                .put("signer_sha256", JSONArray(listOf(spec.certSha256)))
                .put("apk_sha256", spec.apkSha256)
                .put("predecessor_apk_sha256", capture.activeBaseline.apkSha256)
                .put("predecessor_version_code", capture.activeBaseline.versionCode))
            .put("committed", JSONObject.NULL)
        require(validRecord(record)) { "prepared WebView ownership record exceeds schema bounds" }
        return PreparedPlan(
            record = record,
            priorCommittedRecord = priorRecord,
            predecessorApkSha256 = capture.activeBaseline.apkSha256,
            predecessorVersionCode = capture.activeBaseline.versionCode,
        )
    }

    private fun buildCommittedRecord(
        preparedRecord: JSONObject,
        requestId: String,
        installed: WebViewInstalledSnapshot,
        predecessorApkSha256: String?,
        predecessorVersionCode: Long?,
    ): JSONObject? {
        val committed = JSONObject(preparedRecord.toString())
            .put("state", STATE_COMMITTED)
            .put("revision", preparedRecord.getInt("revision") + 1)
            .put("prepared", JSONObject.NULL)
            .put("committed", JSONObject()
                .put("request_id", requestId)
                .put("package", installed.pkg)
                .put("version_name", installed.versionName)
                .put("version_code", installed.versionCode)
                .put("signer_sha256", JSONArray(installed.signers.sorted()))
                .put("apk_sha256", installed.apkSha256)
                .put("source_path", installed.sourcePath)
                .put("predecessor_apk_sha256", predecessorApkSha256 ?: JSONObject.NULL)
                .put("predecessor_version_code", predecessorVersionCode ?: JSONObject.NULL))
            .put("reason", JSONObject.NULL)
        return committed.takeIf(::validRecord)
    }

    /** Commit ownership ONLY after positive PackageManager completion AND exact installed APK agreement. */
    internal fun commit(
        preparedRecord: JSONObject,
        plan: PreparedPlan,
        requestId: String,
        spec: WebViewSpec,
        installed: WebViewInstalledSnapshot?,
    ): JSONObject {
        if (preparedRecord.optString("state") != STATE_PREPARED) return preparedRecord
        if (installed != null && installedMatchesSpec(installed, spec)) {
            buildCommittedRecord(
                preparedRecord, requestId, installed, plan.predecessorApkSha256, plan.predecessorVersionCode,
            )?.let { return it }
        }
        val why = if (installed == null) "readback_unavailable" else "post_install_mismatch"
        return markTerminal(preparedRecord, STATE_UNKNOWN, why)
    }

    /**
     * Restore prior committed ownership only when PackageManager positively refused the new install without
     * mutating the package and live readback still confirms the prior committed APK bytes and signer.
     * Returns null when [preparedRecord] is already a terminal non-removable record that needs no rewrite.
     */
    internal fun abortPrepared(
        preparedRecord: JSONObject,
        plan: PreparedPlan,
        mayHaveCommitted: Boolean,
        liveInstalled: WebViewInstalledSnapshot?,
    ): JSONObject? {
        val isPrepared = preparedRecord.optString("state") == STATE_PREPARED
        if (mayHaveCommitted) {
            return if (isPrepared) markTerminal(preparedRecord, STATE_UNKNOWN, "completion_unwitnessed") else null
        }
        val priorRecord = plan.priorCommittedRecord
        val prior = priorRecord?.optJSONObject("committed")
        if (prior != null && liveInstalled != null && installedMatchesCommitted(liveInstalled, prior)) {
            val restored = JSONObject(priorRecord.toString())
                .put("revision", preparedRecord.getInt("revision") + 1)
                .put("mirror_acked_revision", preparedRecord.optInt("mirror_acked_revision", 0))
                .put("reason", JSONObject.NULL)
            if (validRecord(restored)) return restored
        }
        return markTerminal(preparedRecord, STATE_UNKNOWN, "install_not_committed")
    }

    internal fun markTerminal(existing: JSONObject, state: String, reason: String): JSONObject {
        val next = JSONObject(existing.toString())
            .put("state", state)
            .put("revision", maxOf(1, existing.optInt("revision", 0) + 1))
            .put("prepared", JSONObject.NULL)
            .put("committed", JSONObject.NULL)
            .put("reason", reason)
        require(validRecord(next)) { "terminal WebView ownership record exceeds schema bounds" }
        return next
    }

    internal fun syntheticUnknown(
        reason: String,
        binding: WebViewOwnershipBinding?,
        providerPackage: String?,
    ): JSONObject = JSONObject()
        .put("schema", 1)
        .put("state", STATE_UNKNOWN)
        .put("revision", 0)
        .put("mirror_acked_revision", 0)
        .put("mirror_pending", false)
        .put("panel_id", binding?.panelId ?: JSONObject.NULL)
        .put("provider_package", providerPackage ?: JSONObject.NULL)
        .put("android_sdk", binding?.androidSdk ?: JSONObject.NULL)
        .put("build_fingerprint_sha256", binding?.buildFingerprintSha256 ?: JSONObject.NULL)
        .put("user_id", binding?.userId ?: JSONObject.NULL)
        .put("single_user", binding?.singleUser ?: JSONObject.NULL)
        .put("original_baseline", JSONObject.NULL)
        .put("system_fallback", JSONObject.NULL)
        .put("prepared", JSONObject.NULL)
        .put("committed", JSONObject.NULL)
        .put("reason", reason)

    internal fun withProjectionFields(record: JSONObject): JSONObject {
        val revision = record.optInt("revision", 0)
        val acked = record.optInt("mirror_acked_revision", 0)
        return JSONObject(record.toString()).put("mirror_pending", revision > 0 && acked < revision)
    }

    internal fun preSubmitRefusal(capture: WebViewPreSubmitCapture?): String? = when {
        capture == null || !capture.activeBaseline.systemApp -> "baseline_unavailable"
        capture.binding.singleUser == false -> "multi_user_ambiguous"
        capture.binding.singleUser == null -> null
        capture.systemFallback == null || !capture.systemFallback.enabled ||
            !capture.systemFallback.installed || !capture.systemFallback.frameworkValid -> "fallback_unverified"
        else -> null
    }

    /**
     * Build the exact single-line JSON witness written by the out-of-process `pm install` wrapper only after
     * PackageManager exits 0 with terminal `Success`. Survives Android killing this process mid-provider-swap.
     */
    internal fun completionWitnessPayload(preparedRecord: JSONObject): String? {
        if (!validRecord(preparedRecord) || preparedRecord.optString("state") != STATE_PREPARED) return null
        val prepared = preparedRecord.optJSONObject("prepared") ?: return null
        val versionName = prepared.optString("version_name", "")
        if (!SAFE_VERSION.matches(versionName)) return null
        val payload = JSONObject()
            .put("schema", 1)
            .put("panel_id", preparedRecord.getString("panel_id"))
            .put("revision", preparedRecord.getInt("revision"))
            .put("request_id", prepared.getString("request_id"))
            .put("package", prepared.getString("package"))
            .put("version_name", versionName)
            .put("version_code", prepared.getLong("version_code"))
            .put("apk_sha256", prepared.getString("apk_sha256"))
            .toString()
        if (payload.toByteArray(Charsets.UTF_8).size > MAX_OWNERSHIP_BYTES) return null
        if ('\'' in payload || '\n' in payload || '\r' in payload) return null
        return payload
    }

    /**
     * Wrap a strict `pm install -S` command so a root shell running outside this app's process group ignores
     * SIGHUP/SIGPIPE when Android kills the app during provider replacement and atomically writes [witnessFile]
     * ONLY when `pm install` exits 0 with terminal `Success`.
     */
    internal fun wrapPmInstallWithWitness(baseCommand: String, witnessFile: File, payload: String): String? {
        if (!SAFE_PM_BASE.matches(baseCommand)) return null
        val witnessPath = witnessFile.path
        if (!SAFE_PATH.matches(witnessPath) || witnessPath.contains("..") || !witnessPath.endsWith("/witness.json")) {
            return null
        }
        if (payload.isEmpty() || payload.toByteArray(Charsets.UTF_8).size > MAX_OWNERSHIP_BYTES ||
            '\'' in payload || '\n' in payload || '\r' in payload ||
            runCatching { JSONObject(payload) }.isFailure
        ) {
            return null
        }
        val tmpPath = "$witnessPath.tmp"
        return "trap '' PIPE HUP; _out=\$($baseCommand); _rc=\$?; " +
            "_nl=\$(printf '\\nx'); _nl=\${_nl%x}; _cr=\$(printf '\\r'); " +
            "_last=\${_out##*\"\$_nl\"}; _last=\${_last%\"\$_cr\"}; " +
            "if [ \"\$_rc\" -eq 0 ] && [ \"\$_last\" = \"Success\" ]; then " +
            "{ printf '%s\\n' '$payload' > '$tmpPath' && chmod 0644 '$tmpPath' && mv -f '$tmpPath' '$witnessPath'; } || rm -f '$tmpPath'; " +
            "fi; printf '%s\\n' \"\$_out\"; exit \"\$_rc\""
    }

    internal fun witnessMatchesPrepared(witness: JSONObject?, preparedRecord: JSONObject): Boolean {
        if (witness == null || preparedRecord.optString("state") != STATE_PREPARED) return false
        val prepared = preparedRecord.optJSONObject("prepared") ?: return false
        return witness.optInt("schema", -1) == 1 &&
            witness.optString("panel_id", "") == preparedRecord.optString("panel_id", "") &&
            witness.optInt("revision", -1) == preparedRecord.optInt("revision", -2) &&
            witness.optString("request_id", "") == prepared.optString("request_id", "") &&
            witness.optString("package", "") == prepared.optString("package", "") &&
            witness.optString("version_name", "") == prepared.optString("version_name", "") &&
            witness.optLong("version_code", -1L) == prepared.optLong("version_code", -2L) &&
            witness.optString("apk_sha256", "") == prepared.optString("apk_sha256", "")
    }

    internal fun reconcile(
        current: JSONObject?,
        unreadable: Boolean,
        binding: WebViewOwnershipBinding?,
        observation: WebViewObservation,
        previousVerified: VerifiedOwnership?,
        readInstalled: (String) -> WebViewInstalledSnapshot?,
        readWitness: () -> JSONObject? = { null },
    ): OwnershipReconcileResult {
        if (unreadable || current == null || binding == null) {
            return OwnershipReconcileResult(null, previousVerified, false)
        }
        if (current.optString("panel_id") != binding.panelId ||
            current.optString("build_fingerprint_sha256") != binding.buildFingerprintSha256 ||
            current.optInt("user_id") != binding.userId
        ) {
            return OwnershipReconcileResult(null, null, false)
        }
        return when (current.optString("state")) {
            STATE_PREPARED -> {
                val prepared = current.optJSONObject("prepared")
                val witness = runCatching { readWitness() }.getOrNull()
                if (prepared == null || !witnessMatchesPrepared(witness, current)) {
                    return OwnershipReconcileResult(
                        markTerminal(current, STATE_UNKNOWN, "completion_unwitnessed"), null, false, clearWitness = true,
                    )
                }
                val pkg = prepared.optString("package")
                if (observation.providerPackage == null) {
                    return OwnershipReconcileResult(null, null, true, clearWitness = false)
                }
                if (observation.providerPackage != pkg) {
                    return OwnershipReconcileResult(
                        markTerminal(current, STATE_UNKNOWN, "post_install_mismatch"),
                        null,
                        false,
                        clearWitness = true,
                    )
                }
                val snap = runCatching { readInstalled(pkg) }.getOrNull()
                if (snap == null || snap.playManaged == null) {
                    return OwnershipReconcileResult(null, null, true, clearWitness = false)
                }
                val baseline = current.optJSONObject("original_baseline")
                val predSha = prepared.optString("predecessor_apk_sha256")
                    .takeIf { SHA256.matches(it) }
                    ?: baseline?.optString("apk_sha256")?.takeIf { SHA256.matches(it) }
                val predCode = prepared.optLong("predecessor_version_code", 0L).takeIf { it > 0L }
                    ?: baseline?.optLong("version_code", 0L)?.takeIf { it > 0L }
                if (installedMatchesPrepared(snap, prepared)) {
                    buildCommittedRecord(current, prepared.getString("request_id"), snap, predSha, predCode)?.let { committed ->
                        return OwnershipReconcileResult(
                            committed,
                            snap.lastUpdateMs?.let {
                                VerifiedOwnership(
                                    snap.pkg, snap.versionCode, snap.versionName, snap.signers,
                                    it, snap.sourcePath, snap.apkSha256,
                                )
                            },
                            false,
                            clearWitness = true,
                        )
                    }
                }
                OwnershipReconcileResult(
                    markTerminal(current, STATE_UNKNOWN, "post_install_mismatch"),
                    null,
                    false,
                    clearWitness = true,
                )
            }
            STATE_COMMITTED -> {
                val committed = current.optJSONObject("committed")
                    ?: return OwnershipReconcileResult(null, null, false)
                val pkg = committed.optString("package")
                if (observation.providerPackage == null) {
                    return OwnershipReconcileResult(null, null, true)
                }
                if (observation.providerPackage != pkg) {
                    return OwnershipReconcileResult(markTerminal(current, STATE_FOREIGN, "provider_changed"), null, false)
                }
                if (observation.playManaged == true) {
                    return OwnershipReconcileResult(markTerminal(current, STATE_FOREIGN, "play_managed"), null, false)
                }
                val committedSigners = jsonStringSet(committed.optJSONArray("signer_sha256"))
                val cachedIdentity = if (observation.playManaged == false &&
                    observation.versionCode == committed.optLong("version_code", -1L) &&
                    observation.versionName == committed.optString("version_name") &&
                    observation.signers == committedSigners &&
                    observation.providerLastUpdateMs != null &&
                    observation.providerSourcePath != null
                ) {
                    VerifiedOwnership(
                        pkg, observation.versionCode, observation.versionName, observation.signers,
                        observation.providerLastUpdateMs, observation.providerSourcePath, committed.optString("apk_sha256"),
                    )
                } else null
                if (cachedIdentity != null && cachedIdentity == previousVerified) {
                    return OwnershipReconcileResult(null, previousVerified, false)
                }
                val snap = runCatching { readInstalled(pkg) }.getOrNull()
                if (snap == null || snap.playManaged == null) {
                    return OwnershipReconcileResult(null, null, true)
                }
                if (snap.playManaged) {
                    return OwnershipReconcileResult(markTerminal(current, STATE_FOREIGN, "play_managed"), null, false)
                }
                when {
                    installedMatchesCommitted(snap, committed) -> OwnershipReconcileResult(
                        null,
                        snap.lastUpdateMs?.let {
                            VerifiedOwnership(snap.pkg, snap.versionCode, snap.versionName, snap.signers, it, snap.sourcePath, snap.apkSha256)
                        },
                        false,
                    )
                    installedMatchesFallback(snap, current.optJSONObject("system_fallback")) -> OwnershipReconcileResult(
                        markTerminal(current, STATE_RESTORED, "system_fallback_active"), null, false,
                    )
                    else -> OwnershipReconcileResult(
                        markTerminal(current, STATE_FOREIGN, "foreign_replacement"), null, false,
                    )
                }
            }
            else -> OwnershipReconcileResult(null, null, false)
        }
    }

    internal fun project(
        current: JSONObject?,
        unreadable: Boolean,
        readbackUnavailable: Boolean,
        binding: WebViewOwnershipBinding?,
        observed: WebViewObservation,
        persistFailed: Boolean = false,
    ): JSONObject {
        if (unreadable) return syntheticUnknown("ownership_unreadable", binding, observed.providerPackage)
        if (persistFailed) return syntheticUnknown("ownership_unavailable", binding, observed.providerPackage)
        if (current == null) return syntheticUnknown("no_record", binding, observed.providerPackage)
        if (binding == null) return syntheticUnknown("binding_unavailable", null, observed.providerPackage)
        if (current.optString("panel_id") != binding.panelId) {
            return syntheticUnknown("panel_mismatch", binding, observed.providerPackage)
        }
        if (current.optString("build_fingerprint_sha256") != binding.buildFingerprintSha256) {
            return syntheticUnknown("firmware_changed", binding, observed.providerPackage)
        }
        if (current.optInt("user_id") != binding.userId) {
            return syntheticUnknown("user_mismatch", binding, observed.providerPackage)
        }
        if ((current.optString("state") == STATE_COMMITTED || current.optString("state") == STATE_PREPARED) &&
            readbackUnavailable
        ) {
            return syntheticUnknown("readback_unavailable", binding, observed.providerPackage)
        }
        return withProjectionFields(current)
    }

    internal fun installedMatchesSpec(installed: WebViewInstalledSnapshot, spec: WebViewSpec): Boolean =
        installed.pkg == spec.packageName &&
            installed.versionCode == spec.versionCode &&
            installed.versionName == spec.version &&
            installed.signers == setOf(spec.certSha256) &&
            installed.apkSha256 == spec.apkSha256 &&
            installed.splitSha256.isEmpty() &&
            installed.systemApp &&
            installed.updatedSystemApp &&
            installed.playManaged == false

    internal fun installedMatchesCommitted(installed: WebViewInstalledSnapshot, committed: JSONObject): Boolean =
        installed.pkg == committed.optString("package") &&
            installed.versionCode == committed.optLong("version_code", -1L) &&
            installed.versionName == committed.optString("version_name") &&
            installed.signers == jsonStringSet(committed.optJSONArray("signer_sha256")) &&
            installed.apkSha256 == committed.optString("apk_sha256") &&
            installed.splitSha256.isEmpty() &&
            installed.systemApp &&
            installed.updatedSystemApp &&
            installed.playManaged == false

    internal fun installedMatchesPrepared(installed: WebViewInstalledSnapshot, prepared: JSONObject): Boolean =
        installedMatchesCommitted(installed, prepared)

    internal fun installedMatchesFallback(installed: WebViewInstalledSnapshot, fallback: JSONObject?): Boolean {
        if (fallback == null) return false
        return installed.pkg == fallback.optString("package") &&
            installed.systemApp &&
            !installed.updatedSystemApp &&
            installed.versionCode == fallback.optLong("version_code", -1L) &&
            installed.versionName == fallback.optString("version_name") &&
            installed.signers == jsonStringSet(fallback.optJSONArray("signer_sha256")) &&
            installed.apkSha256 == fallback.optString("apk_sha256") &&
            installed.splitSha256 == jsonStringList(fallback.optJSONArray("split_sha256"))
    }

    private fun committedMatchesBaseline(committed: JSONObject?, baseline: WebViewPackageBaseline): Boolean {
        if (committed == null) return false
        return baseline.pkg == committed.optString("package") &&
            baseline.versionCode == committed.optLong("version_code", -1L) &&
            baseline.versionName == committed.optString("version_name") &&
            baseline.signers == jsonStringSet(committed.optJSONArray("signer_sha256")) &&
            baseline.apkSha256 == committed.optString("apk_sha256") &&
            baseline.splitSha256.isEmpty() &&
            baseline.systemApp &&
            baseline.updatedSystemApp
    }

    private fun sameFallback(recorded: JSONObject?, live: WebViewSystemFallback): Boolean {
        if (recorded == null) return false
        return recorded.optString("package") == live.pkg &&
            recorded.optString("code_path") == live.codePath &&
            recorded.optLong("version_code", -1L) == live.versionCode &&
            recorded.optString("version_name") == live.versionName &&
            jsonStringSet(recorded.optJSONArray("signer_sha256")) == live.signers &&
            recorded.optString("apk_sha256") == live.apkSha256 &&
            jsonStringList(recorded.optJSONArray("split_sha256")) == live.splitSha256 &&
            recorded.optBoolean("enabled") == live.enabled &&
            recorded.optBoolean("installed") == live.installed &&
            recorded.optBoolean("framework_valid") == live.frameworkValid
    }

    private fun baseRecord(
        binding: WebViewOwnershipBinding,
        providerPackage: String,
        state: String,
        revision: Int,
        ackedRevision: Int,
        reason: String?,
    ): JSONObject = JSONObject()
        .put("schema", 1)
        .put("state", state)
        .put("revision", revision)
        .put("mirror_acked_revision", ackedRevision)
        .put("panel_id", binding.panelId)
        .put("provider_package", providerPackage)
        .put("android_sdk", binding.androidSdk)
        .put("build_fingerprint_sha256", binding.buildFingerprintSha256)
        .put("user_id", binding.userId)
        .put("single_user", binding.singleUser ?: JSONObject.NULL)
        .put("reason", reason ?: JSONObject.NULL)

    private fun baselineToJson(baseline: WebViewPackageBaseline): JSONObject = JSONObject()
        .put("package", baseline.pkg)
        .put("version_name", baseline.versionName)
        .put("version_code", baseline.versionCode)
        .put("signer_sha256", JSONArray(baseline.signers.sorted()))
        .put("apk_sha256", baseline.apkSha256)
        .put("split_sha256", JSONArray(baseline.splitSha256.sorted()))
        .put("system_app", baseline.systemApp)
        .put("updated_system_app", baseline.updatedSystemApp)
        .put("installer_package", baseline.installerPackage ?: JSONObject.NULL)
        .put("installer_readable", baseline.installerReadable)

    private fun fallbackToJson(fallback: WebViewSystemFallback): JSONObject = JSONObject()
        .put("package", fallback.pkg)
        .put("code_path", fallback.codePath)
        .put("version_name", fallback.versionName)
        .put("version_code", fallback.versionCode)
        .put("signer_sha256", JSONArray(fallback.signers.sorted()))
        .put("apk_sha256", fallback.apkSha256)
        .put("split_sha256", JSONArray(fallback.splitSha256.sorted()))
        .put("enabled", fallback.enabled)
        .put("installed", fallback.installed)
        .put("framework_valid", fallback.frameworkValid)

    private fun jsonStringSet(array: JSONArray?): Set<String> =
        if (array == null) emptySet() else (0 until array.length()).mapTo(linkedSetOf()) { array.optString(it) }

    private fun jsonStringList(array: JSONArray?): List<String> =
        if (array == null) emptyList() else List(array.length()) { array.optString(it) }

    /** Parse `pm list users` output; returns true iff non-empty and only [expectedUserId] exists. */
    internal fun parseSingleUser(output: String, expectedUserId: Int): Boolean? {
        val ids = USER_INFO_RE.findAll(output).mapNotNull { it.groupValues[1].toIntOrNull() }.toSet()
        if (ids.isEmpty()) return null
        return ids == setOf(expectedUserId)
    }

    /**
     * Parse the `Hidden system packages:` section of `dumpsys package <pkg>` (Android 8.1 through 14).
     * Never falls back to active `/data/app` package lines.
     */
    internal fun parseHiddenSystemPackage(dumpsys: String, pkg: String, userId: Int): HiddenSystemPackage? {
        val lines = dumpsys.lineSequence().toList()
        val hiddenStart = lines.indexOfFirst { it.trim() == "Hidden system packages:" }
        if (hiddenStart < 0) return null
        val pkgPrefix = "Package [$pkg]"
        var blockStart = -1
        for (i in (hiddenStart + 1) until lines.size) {
            val line = lines[i]
            if (line.isNotEmpty() && !line[0].isWhitespace()) break
            if (line.trimStart().startsWith(pkgPrefix)) {
                blockStart = i
                break
            }
        }
        if (blockStart < 0) return null
        var codePath: String? = null
        var versionName: String? = null
        var versionCode: Long? = null
        var targetSdk: Int? = null
        var splits: List<String> = emptyList()
        val flags = linkedSetOf<String>()
        val pkgFlags = linkedSetOf<String>()
        var hasPkgFlags = false
        var userInstalled: Boolean? = null
        var userHidden: Boolean? = null
        var userEnabled: Boolean? = null
        val userPrefix = "User $userId:"
        for (i in (blockStart + 1) until lines.size) {
            val raw = lines[i]
            if (raw.isNotEmpty() && !raw[0].isWhitespace()) break
            val trimmed = raw.trim()
            if (trimmed.startsWith("Package [")) break
            when {
                trimmed.startsWith("codePath=") -> codePath = trimmed.removePrefix("codePath=").trim()
                trimmed.startsWith("versionCode=") -> {
                    versionCode = VERSION_CODE_RE.find(trimmed)?.groupValues?.get(1)?.toLongOrNull()
                    targetSdk = TARGET_SDK_RE.find(trimmed)?.groupValues?.get(1)?.toIntOrNull()
                }
                trimmed.startsWith("versionName=") -> versionName = trimmed.removePrefix("versionName=").trim()
                trimmed.startsWith("splits=[") && trimmed.endsWith("]") -> {
                    splits = trimmed.removePrefix("splits=[").removeSuffix("]")
                        .split(',').map { it.trim() }.filter { it.isNotEmpty() }
                }
                trimmed.startsWith("flags=[") && trimmed.endsWith("]") -> {
                    val inner = trimmed.substringAfter('[').substringBeforeLast(']')
                    inner.split(' ').map { it.trim() }.filter { it.isNotEmpty() }.forEach(flags::add)
                }
                trimmed.startsWith("pkgFlags=[") && trimmed.endsWith("]") -> {
                    hasPkgFlags = true
                    val inner = trimmed.substringAfter('[').substringBeforeLast(']')
                    inner.split(' ').map { it.trim() }.filter { it.isNotEmpty() }.forEach(pkgFlags::add)
                }
                trimmed.startsWith(userPrefix) -> {
                    userInstalled = USER_INSTALLED_RE.find(trimmed)?.groupValues?.get(1)?.toBooleanStrictOrNull()
                    userHidden = USER_HIDDEN_RE.find(trimmed)?.groupValues?.get(1)?.toBooleanStrictOrNull()
                    val enabledCode = USER_ENABLED_RE.find(trimmed)?.groupValues?.get(1)?.toIntOrNull()
                    userEnabled = enabledCode?.let { it == 0 || it == 1 }
                }
            }
        }
        val resolvedPath = codePath?.takeIf { it.isNotBlank() } ?: return null
        val resolvedVersionName = versionName?.takeIf { it.isNotBlank() } ?: return null
        val resolvedVersionCode = versionCode?.takeIf { it > 0L } ?: return null
        val effectiveFlags = if (hasPkgFlags) pkgFlags else flags
        return HiddenSystemPackage(
            pkg = pkg,
            codePath = resolvedPath,
            versionName = resolvedVersionName,
            versionCode = resolvedVersionCode,
            targetSdk = targetSdk,
            splits = splits,
            systemApp = "SYSTEM" in effectiveFlags,
            updatedSystemApp = "UPDATED_SYSTEM_APP" in effectiveFlags,
            userInstalled = userInstalled == true,
            userHidden = userHidden ?: true,
            userEnabled = userEnabled == true,
        )
    }

    /** Parse `dumpsys webviewupdate` to check whether [pkg] is framework-configured and what floor applies. */
    internal fun parseWebViewUpdateService(dumpsys: String, pkg: String): WebViewUpdateServiceState? {
        if (!dumpsys.contains("WebView Update Service") && !dumpsys.contains("WebView packages:")) return null
        var minVersionCode: Long? = null
        var minTargetSdk: Int? = null
        var inPackages = false
        var configured = false
        var valid = false
        for (raw in dumpsys.lineSequence()) {
            val trimmed = raw.trim()
            when {
                trimmed.startsWith("Minimum WebView version code:") ->
                    minVersionCode = trimmed.removePrefix("Minimum WebView version code:").trim().toLongOrNull()
                trimmed.startsWith("Minimum targetSdkVersion:") ->
                    minTargetSdk = trimmed.removePrefix("Minimum targetSdkVersion:").trim().toIntOrNull()
                trimmed == "WebView packages:" -> inPackages = true
                inPackages && trimmed.startsWith("Valid package $pkg ") -> {
                    configured = true
                    valid = true
                }
                inPackages && (trimmed.startsWith("Invalid package $pkg ") || trimmed.startsWith("WebView package $pkg ")) -> {
                    configured = true
                }
            }
        }
        return WebViewUpdateServiceState(configured, valid, minVersionCode, minTargetSdk)
    }

    /** Resolve the real system APK file(s) under [codePath], strictly refusing non-system or escaping paths. */
    internal fun resolveSystemApkFiles(
        codePath: File,
        splits: List<String>,
        allowedPrefixes: List<String> = SYSTEM_PATH_PREFIXES,
    ): ResolvedSystemApks? {
        val canonical = runCatching { codePath.canonicalFile }.getOrNull() ?: return null
        if (!isSystemPath(canonical.path, allowedPrefixes)) return null
        if (canonical.isFile) {
            if (!canonical.name.endsWith(".apk")) return null
            if (splits.isNotEmpty() && splits != listOf("base")) return null
            return ResolvedSystemApks(canonical, emptyList())
        }
        if (!canonical.isDirectory) return null
        val apks = canonical.listFiles()
            ?.filter { file ->
                val resolved = runCatching { file.canonicalFile }.getOrNull()
                resolved != null && resolved.isFile && resolved.name.endsWith(".apk") &&
                    isSystemPath(resolved.path, allowedPrefixes) &&
                    resolved.parentFile == canonical
            }
            ?.sortedBy { it.name }
            ?: return null
        if (splits.isEmpty() || splits == listOf("base")) {
            if (apks.size != 1) return null
            return ResolvedSystemApks(apks.single(), emptyList())
        }
        val extraSplits = splits.filter { it != "base" }.sorted()
        val splitFiles = mutableListOf<Pair<String, File>>()
        val matchedFiles = hashSetOf<File>()
        for (splitName in extraSplits) {
            val found = apks.firstOrNull { it.name == "split_$splitName.apk" || it.name == "$splitName.apk" }
                ?: return null
            splitFiles += splitName to found
            matchedFiles += found
        }
        val remaining = apks.filterNot { it in matchedFiles }
        val baseApk = remaining.firstOrNull { it.name == "base.apk" } ?: remaining.singleOrNull() ?: return null
        return ResolvedSystemApks(baseApk, splitFiles)
    }
}
