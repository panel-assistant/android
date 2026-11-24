package io.panelassistant.android.http

import io.panelassistant.android.assist.wakeword.WakeWordCatalog
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.persistence.ProximityCalibrationBackup
import io.panelassistant.android.persistence.StateBackupPolicy
import java.security.MessageDigest

/**
 * The one definition of a backup's fingerprint: a SHA-256 over what a restore of it would put back, so Panel
 * Assistant can tell an unchanged panel from a changed one without moving an archive.
 *
 * It is computed from a [PanelBackupBuilder.Capture], the same reads the archive is written from, and leaves out
 * what changes without changing what a restore brings back: the manifest's `created` time, row timestamps
 * (`updated_ms`, `ignored_at`, a calibration's `updated_at`), self-updating and `TRANSIENT` rows, and raw config
 * outside the restore's owner-choice selection. The fingerprint uses the selected values after restore
 * validation, normalization and capability checks. It reads persisted settings instead of live controller values
 * and omits secret settings, so a rotated access token or its expiry alone never makes a new backup.
 * The managed refresh fingerprint records a change to the recovered grant's transport policy.
 *
 * Canonical form: records `(name, value)` in the order [records] lists them, each written as
 * `<UTF-8 byte length of name>:<name><UTF-8 byte length of value>:<value>`; a value made of several fields
 * writes each field the same way, `<length>:<field>`.
 */
internal object BackupFingerprint {
    private val secretKeys: Set<String> by lazy {
        SettingsRegistry.settable().filter { it.secret }.mapTo(HashSet()) { it.key }
    }

    fun of(capture: PanelBackupBuilder.Capture, wakeWords: List<WakeWordCatalog.ImportedFiles>): String =
        digest(records(capture) + wakeWordRecords(wakeWords))

    /**
     * Every record but the wake words'. Throws when a read the archive would mark incomplete or leave out
     * failed: an archive missing a part has no fingerprint that could be compared with a whole one.
     */
    private fun records(capture: PanelBackupBuilder.Capture): List<Pair<String, String>> {
        check(capture.stateFailure == null) { "app_state or the ignored findings could not be read" }
        check(capture.calibrationFailure == null) { "the proximity calibration could not be read" }
        val records = ArrayList<Pair<String, String>>(capture.settings.size + 64)
        records += "fingerprint" to "1"
        capture.persistedSettings.filterKeys { it !in secretKeys }.toSortedMap().forEach { (key, value) -> records += "setting/$key" to value }
        capture.managedSignIn?.let { signIn ->
            records += "ha_sign_in/managed_refresh_hash" to signIn.refreshHash
            signIn.instanceId?.let { records += "ha_sign_in/instance_id" to it }
            signIn.userId?.let { records += "ha_sign_in/user_id" to it }
        }
        capture.exposures.toSortedMap().forEach { (key, value) -> records += "exposure/$key" to value }
        capture.ownerProfile?.let { (id, revision) -> records += "owner_profile" to fields(id, revision) }
        with(capture.entity) {
            records += "entity/instance_key" to instanceKey
            records += "entity/instance_origin" to instanceOrigin
            records += "entity/instance_uuid" to instanceUuid
            records += "entity/dashboard_path" to dashboardPath
            records += "entity/filter_enabled" to filterEnabled.toString()
            records += "entity/filter_owner" to filterOwner
            records += "entity/learning_applied" to learningApplied.toString()
            records += "entity/applied_owner" to appliedOwner
            records += "entity/override_owner" to overrideOwner
            records += "entity/filter_ids" to filterIds
            records += "entity/overrides" to overrides
            if (servedAuthority.isNotEmpty()) {
                records += "entity/served_authority" to servedAuthority
                records += "entity/served_instance" to servedInstance
                records += "entity/served_origin" to servedOrigin
                records += "entity/served_wanted_ids" to servedWantedIds
            }
        }
        capture.profileJson?.let { records += "profiles" to it }
        capture.ignoredRows.map { fields(it.instance, it.path, it.fingerprint) }.sorted().forEach { records += "ignored" to it }
        ProximityCalibrationBackup.carried(capture.calibrations)
            .map { fields(it.fingerprint, it.algorithmVersion.toString(), it.behaviorSignature, it.snapshotJson) }
            .sorted().forEach { records += "calibration" to it }
        capture.stateRows
            .filter { StateBackupPolicy.disposition(it.namespace) == StateBackupPolicy.Disposition.DEVICE_LOCAL }
            .filterNot { it.namespace in StateBackupPolicy.SELF_UPDATING }
            .sortedWith(compareBy({ it.namespace }, { it.key }))
            .forEach { row ->
                records += "state" to fields(row.namespace, row.key, row.type) + (row.valueText?.let { fields(it) } ?: "-")
            }
        capture.ownerChoices.getOrThrow().toSortedMap().forEach { (key, value) ->
            records += "owner_choice/$key" to value.toString()
        }
        return records
    }

    private fun wakeWordRecords(words: List<WakeWordCatalog.ImportedFiles>) = words.sortedBy { it.id }.map {
        "wake_word" to fields(it.id, sha256(it.manifest), sha256(it.model))
    }

    private fun fields(vararg values: String) = buildString {
        values.forEach { append(it.toByteArray(Charsets.UTF_8).size).append(':').append(it) }
    }

    private fun digest(records: List<Pair<String, String>>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        records.forEach { (name, value) -> digest.update(fields(name, value).toByteArray(Charsets.UTF_8)) }
        return hex(digest.digest())
    }

    private fun sha256(bytes: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    /**
     * The last fingerprint, kept while its inputs are unchanged, so a status read does not read the imported
     * wake-word models (up to 12 MiB) or hash the entity texts (up to 13 MB each) again.
     *
     * A read still captures everything else: the in-memory settings projection, entity state and profile
     * catalog, and three small database reads (`app_state`, ignored findings, calibrations), then compares
     * them with the last key. Its key is that content rather than a write counter because a counter would
     * have to be advanced by every writer, including the database's own foreign-key cascades that delete
     * ignored findings without passing their setter, and one writer missed would report a stale value. The
     * models are files that change only through [WakeWordCatalog.import], which advances
     * [WakeWordCatalog.importGeneration], so they alone are keyed by a marker.
     */
    class Memo(private val wakeWordGeneration: () -> Long = WakeWordCatalog::importGeneration) {
        private var key: Pair<List<Pair<String, String>>, Long>? = null
        private var value: String? = null

        @Synchronized
        fun fingerprint(capture: PanelBackupBuilder.Capture, wakeWords: () -> List<WakeWordCatalog.ImportedFiles>): String {
            val records = records(capture)
            // Read before the files: an import that lands after this read is seen next time.
            val key = records to wakeWordGeneration()
            value?.takeIf { this.key == key }?.let { return it }
            return digest(records + wakeWordRecords(wakeWords())).also {
                this.key = key
                value = it
            }
        }
    }
}
