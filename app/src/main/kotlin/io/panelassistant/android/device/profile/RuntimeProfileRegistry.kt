package io.panelassistant.android.device.profile

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import io.panelassistant.android.BuildConfig
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.device.EvdevButton
import io.panelassistant.android.device.LedMechanism
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.device.SuForm
import io.panelassistant.android.metrics.FeatureCostOperation
import io.panelassistant.android.metrics.FeatureCostOutcome
import io.panelassistant.android.metrics.FeatureCosts
import io.panelassistant.android.persistence.AppState
import io.panelassistant.android.persistence.commitWithDurableVisibility
import io.panelassistant.android.util.DeviceFiles
import io.panelassistant.android.util.DurableFiles
import io.panelassistant.android.util.SystemProps
import java.io.File
import java.security.SecureRandom

private const val EMERGENCY_PROFILE_VERSION = "capability-empty-emergency-v1"
private val EMERGENCY_PROFILE_REF = ProfileRef("generic", ProfileYaml.sha256(EMERGENCY_PROFILE_VERSION))

internal data class StagedWebViewLaunchOptions(val options: ProfileWebViewLaunchOptions?)

internal fun interface EvdevDeviceInspector {
    /** True/false when capabilities are readable; null when the target cannot be classified safely. */
    fun isTouchscreen(node: String): Boolean?
}

internal object SysfsEvdevDeviceInspector : EvdevDeviceInspector {
    override fun isTouchscreen(node: String): Boolean? {
        val event = node.substringAfterLast('/').takeIf { Regex("event[0-9]{1,3}").matches(it) } ?: return null
        val capabilities = File("/sys/class/input/$event/device/capabilities")
        val abs = runCatching { File(capabilities, "abs").readText() }.getOrNull() ?: return null
        val key = runCatching { File(capabilities, "key").readText() }.getOrNull() ?: return null
        return capabilitiesAreTouchscreen(abs, key)
    }

    internal fun capabilitiesAreTouchscreen(absCapabilities: String, keyCapabilities: String): Boolean? {
        // sysfs input bitmaps use the kernel's unsigned-long width. ha-paneld runs on both 32-bit and
        // 64-bit kernels, and an all-low-bit bitmap does not encode that width. Treat either valid
        // interpretation as touchscreen-class; a conservative rejection is safer than grabbing a panel.
        val classifications = listOf(32, 64).mapNotNull { wordBits ->
            val abs = readBitmap(absCapabilities, wordBits) ?: return@mapNotNull null
            val key = readBitmap(keyCapabilities, wordBits) ?: return@mapNotNull null
            val hasAbsoluteCoordinates = (abs.contains(ABS_X) && abs.contains(ABS_Y)) ||
                (abs.contains(ABS_MT_POSITION_X) && abs.contains(ABS_MT_POSITION_Y))
            hasAbsoluteCoordinates && key.contains(BTN_TOUCH)
        }
        return classifications.takeIf { it.isNotEmpty() }?.any { it }
    }

    private fun readBitmap(value: String, wordBits: Int): Set<Int>? = runCatching {
        val words = value.trim().split(Regex("\\s+")).filter(String::isNotEmpty)
        if (words.isEmpty()) return@runCatching emptySet()
        buildSet {
            words.asReversed().forEachIndexed { wordIndex, word ->
                val bits = word.toULong(16)
                if (wordBits == 32 && bits > UInt.MAX_VALUE.toULong()) error("32-bit bitmap word overflow")
                for (bit in 0 until wordBits) {
                    if ((bits and (1uL shl bit)) != 0uL) add(wordIndex * wordBits + bit)
                }
            }
        }
    }.getOrNull()

    private const val ABS_X = 0
    private const val ABS_Y = 1
    private const val ABS_MT_POSITION_X = 0x35
    private const val ABS_MT_POSITION_Y = 0x36
    private const val BTN_TOUCH = 0x14a
}

/** Last-resort runtime contract when the bundled YAML catalog has no valid fallback. This deliberately
 * declares no privileged or optional hardware capability; it exists only to keep the service usable
 * enough to report and repair the catalog failure. */
private object EmergencyDeviceProfile : DeviceProfile {
    override val id = EMERGENCY_PROFILE_REF.id
    override val revision = EMERGENCY_PROFILE_REF.revision
    override val displayName = "Emergency safe profile"
    override val socClass = "unknown"
    override val suForm = SuForm.NONE
    override val appCanSu = false
    override val usesDaemon = false
    override val hasRecents = false
    override val hasNativeNavbar: Boolean? = null
    override val ledMechanism = LedMechanism.NONE
    override val screenOff = ScreenOff.BRIGHTNESS_ZERO
    override val zigbeeGatewayDir: String? = null
    override val relayBase: String? = null
    override val buttonLedGpioBase: Int? = null
    override val manufacturer: String? = null
    override val model: String? = null
    override val evdevButtons = emptyList<EvdevButton>()
    override val cpuGovernors: Map<String, String>? = null
}

/**
 * Local immutable-revision profile registry. Imports are inert until explicitly selected; selection is
 * staged for the next process start and rolls back if that activation never reports healthy.
 */
class RuntimeProfileRegistry internal constructor(
    filesDir: File,
    private val preferences: ProfilePreferences,
    bundledLoader: () -> Map<String, String>,
    private val facts: DeviceFacts,
    coreVersion: String,
    clock: () -> Long,
    revisionPersistence: DurableFiles = DeviceFiles,
    private val evdevInspector: EvdevDeviceInspector = SysfsEvdevDeviceInspector,
    catalogFileReader: ((File) -> String)? = null,
) : ProfileAdmin, ProfileResolver {
    private val store = ProfileRevisionStore(filesDir, revisionPersistence, catalogFileReader)
    private val catalog = ProfileCatalog(store, bundledLoader, coreVersion)
    private val previewTokens = PreviewTokenStore(clock)
    private val entries get() = catalog.entries
    private val catalogIssues get() = catalog.catalogIssues
    private var resolvedStartupRef: ProfileRef? = null

    init {
        catalog.loadStartup(::referencedRevisions)
    }

    constructor(
        context: Context,
        facts: DeviceFacts = buildFacts(context),
        coreVersion: String = BuildConfig.VERSION_NAME,
    ) : this(
        filesDir = context.applicationContext.filesDir,
        preferences = AndroidProfilePreferences(
            AppState.preferences(context, "device-profiles"),
        ),
        bundledLoader = { bundledAssets(context) },
        facts = facts,
        coreVersion = coreVersion,
        clock = System::currentTimeMillis,
    )

    /** Read the durable receipt against the actual native activation and healthy marker. */
    @Synchronized
    fun managedStatus(): ManagedProfileResult {
        ensureHydrated()
        return reconcileManagedStatus(retryCleanup = false)
    }

    private fun reconcileManagedStatus(retryCleanup: Boolean, retainedPin: ProfileRef? = null): ManagedProfileResult {
        var receipt = readManagedReceipt()
        val unsettled = receipt?.takeIf {
            it.supersededImports != null && it.state in setOf("applied", "rejected", "rolled_back")
        }
        // Retry failed housekeeping before a write. Repeated status reads must share the same
        // catalogue revision as the inventory PA reads immediately before them.
        val deferCleanup = unsettled != null && !retryCleanup
        if (unsettled != null && !deferCleanup) {
            val settled = settleManagedImport(unsettled, retainedPin)
            if (settled.error != null) return settled
            receipt = settled.receipt
        }
        val activation = readActivation()
        val updated = receipt?.let {
            when {
                it.state == "preparing" -> it.copy(state = "rejected", error = "interrupted-before-activation")
                it.state == "applied" && (activation.generation != it.generation ||
                    activation.phase != ProfileActivationPhase.ACTIVE || readActiveRef() != it.ref ||
                    readSelection() != ProfileSelection.Pinned(requireNotNull(it.ref))) ->
                    it.copy(state = "rolled_back", error = "activation-superseded")
                it.state !in setOf("pending", "applying") -> it
                activation.generation != it.generation -> it.copy(state = "rolled_back", error = "activation-superseded")
                activation.phase == ProfileActivationPhase.ACTIVE && readActiveRef() == it.ref &&
                    readSelection() == ProfileSelection.Pinned(requireNotNull(it.ref)) -> it.copy(state = "applied", error = null)
                activation.phase == ProfileActivationPhase.PENDING -> it.copy(state = "pending")
                activation.phase == ProfileActivationPhase.APPLYING -> it.copy(state = "applying")
                else -> it.copy(state = "rolled_back", error = "activation-rolled-back")
            }
        }
        if (updated == receipt || updated == null || deferCleanup) {
            return ManagedProfileResult(statusLocked(), updated)
        }
        if (!preferences.put(KEY_MANAGED to updated.stored())) {
            return ManagedProfileResult(statusLocked(), receipt, "receipt-persist-failed")
        }
        return settleManagedImport(updated, retainedPin)
    }

    /** All admission, import and selection effects share the registry's existing single owner. */
    @Synchronized
    fun managedApply(
        assignmentId: String,
        intentId: String,
        sequence: Long,
        rawYaml: String,
        expectedCatalogRevision: Long?,
        admit: () -> Boolean,
        restartAllowed: () -> Boolean,
        requestRestart: () -> Boolean,
    ): ManagedProfileResult {
        ensureHydrated()
        val current = reconcileManagedStatus(retryCleanup = true)
        fun refused(code: String) = ManagedProfileResult(statusLocked(), current.receipt, code)
        val prior = current.receipt
        if (current.error != null) return current
        if (!admit()) return refused("expired")
        if (prior != null && sequence <= prior.sequence) {
            return if (sequence == prior.sequence && assignmentId == prior.assignmentId && intentId == prior.intentId &&
                prior.bodySha256 == ProfileYaml.sha256(rawYaml)) current
            else refused("stale-intent")
        }
        if (readActivation().phase in setOf(ProfileActivationPhase.PENDING, ProfileActivationPhase.APPLYING)) return refused("activation-in-progress")
        if (expectedCatalogRevision != null && expectedCatalogRevision != catalogRevision()) return refused("catalog-stale")
        if (!restartAllowed()) return refused("destructive-operation-in-progress")
        val preview = preview(rawYaml)
        val ref = preview.summary?.ref
        if (ref != null && ref !in entries && store.importedFile(ref).isFile) {
            // A legacy catalogue at capacity may already contain these exact immutable bytes.
            reload(ref)
        }
        val existing = ref?.let(entries::get)?.takeIf { it.compatible }
        val newImport = ref != null && existing == null && preview.compatible && !store.importedFile(ref).exists()
        val superseded = if (newImport) supersededImports(requireNotNull(ref)) else emptyList()
        var receipt = ManagedProfileReceipt(assignmentId, intentId, sequence, ref, "preparing",
            bodySha256 = ProfileYaml.sha256(rawYaml),
            supersededImports = if (newImport) superseded.map { it.nameWithoutExtension } else null)
        if (!admit()) return refused("expired")
        if (!preferences.put(KEY_MANAGED to receipt.stored())) return refused("receipt-persist-failed")
        fun reject(code: String): ManagedProfileResult {
            receipt = receipt.copy(state = "rejected", error = code)
            if (!preferences.put(KEY_MANAGED to receipt.stored())) return ManagedProfileResult(statusLocked(), receipt, "receipt-persist-failed")
            val settled = settleManagedImport(receipt)
            return settled.copy(error = settled.error ?: code)
        }
        // Exact bundled bytes retain their native trust and fallback role. Newly supplied bytes still
        // enter the normal untrusted preview/import path, even when they claim a bundled ID.
        if (existing == null) {
            if (!preview.compatible || preview.previewToken == null || ref == null) return reject("profile-incompatible")
            val imported = importProfile(rawYaml, preview.previewToken, superseded)
            if (imported is ProfileMutation.Rejected) return reject(imported.issues.firstOrNull()?.presentation?.code ?: "profile-import-failed")
        }
        if (!admit()) return reject("expired")
        // The receipt and selection are committed atomically, before a restart can be requested.
        val generation = readActivation().generation + 1
        receipt = receipt.copy(state = "pending", generation = generation)
        val selection = selectManaged(ProfileSelection.Pinned(ref), catalogRevision(), receipt, admit)
        if (selection is ProfileMutation.Rejected) return reject(if (!admit()) "expired" else
            selection.issues.firstOrNull()?.presentation?.code ?: "profile-selection-failed")
        selection as ProfileMutation.Success
        if (!selection.restartRequired) {
            // Selection already refused a pending or applying switch, so only startup health is left to prove.
            val activation = readActivation()
            val healthy = readActiveRef() == ref
            receipt = receipt.copy(state = if (healthy) "applied" else "rejected", generation = activation.generation,
                error = if (healthy) null else "profile-not-healthy")
            // Choosing the proven revision a rollback restored ends that rollback, with its explanation.
            val settled = if (healthy && activation.phase == ProfileActivationPhase.ROLLED_BACK) arrayOf<Pair<String, Any?>>(
                KEY_PHASE to ProfileActivationPhase.ACTIVE.name,
                KEY_MESSAGE to null,
                *presentationState(null),
                KEY_CATALOG_REVISION to catalogRevision() + 1,
            ) else emptyArray()
            if (!preferences.put(KEY_MANAGED to receipt.stored(), *settled)) return ManagedProfileResult(statusLocked(), receipt, "receipt-persist-failed")
            return settleManagedImport(receipt)
        }
        if (!admit() || !restartAllowed() || !runCatching(requestRestart).getOrDefault(false)) {
            if (!abortPendingActivation("This panel could not restart to switch profiles, so it kept the profile it was using. To change it, choose a profile for this panel under Your panels.")) return ManagedProfileResult(statusLocked(), receipt, "activation-abort-persist-failed")
            return managedStatus()
        }
        return managedStatus()
    }

    override fun schema(): ProfileSchemaDescriptor = ProfileMetadata.schema

    override fun drivers(): List<ProfileDriverDescriptor> = ProfileMetadata.drivers

    @Synchronized
    override fun status(): ProfileStatus {
        ensureHydrated()
        return statusLocked()
    }

    @Synchronized
    override fun list(): List<ProfileSummary> {
        ensureHydrated()
        val state = readActivation()
        val requestedSelection = state.desired ?: readSelection()
        val selectedRef = when (requestedSelection) {
            ProfileSelection.Auto -> resolveSelection(requestedSelection).entry?.ref
            is ProfileSelection.Pinned -> requestedSelection.ref
        }
        val activeSelection = if (state.phase == ProfileActivationPhase.PENDING) state.previous ?: ProfileSelection.Auto else readSelection()
        val activeRef = resolveSelection(activeSelection).entry?.ref
        return entries.values
            .map { summary(it, active = it.ref == activeRef, selected = it.ref == selectedRef) }
            .sortedWith(compareBy<ProfileSummary>({ it.origin }, { it.displayName.lowercase() }, { it.contentVersion }, { it.ref.revision }))
    }

    @Synchronized
    override fun preview(rawYaml: String): ProfilePreview {
        ensureHydrated()
        val parsed = catalog.measuredParse(rawYaml)
        val validation = parsed.document?.let { catalog.measuredValidate(it, bundled = false) }.orEmpty()
        val issues = parsed.issues + validation
        val compatible = parsed.document != null && issues.none { it.severity == ProfileIssueSeverity.ERROR }
        val token = if (compatible) previewTokens.issue(parsed.contentSha256) else null
        val document = parsed.document
        val ref = document?.let { ProfileRef(it.id, parsed.contentSha256) }
        val stored = if (document != null && ref != null) StoredProfile(
            ref, ProfileOrigin.IMPORTED, rawYaml, parsed.sourceBytes, document, issues,
        ) else null
        return ProfilePreview(
            previewToken = token?.value,
            contentSha256 = parsed.contentSha256,
            expiresAtEpochMs = token?.expiresAt,
            summary = stored?.let { summary(it, active = false, selected = false) },
            issues = issues,
            diffFromActive = document?.let { diffFromActive(it) }.orEmpty(),
            compatible = compatible,
        )
    }

    @Synchronized
    override fun importProfile(rawYaml: String, previewToken: String): ProfileMutation =
        importProfile(rawYaml, previewToken, null)

    private fun importProfile(rawYaml: String, previewToken: String, superseded: List<File>?): ProfileMutation {
        ensureHydrated()
        val hash = ProfileYaml.sha256(rawYaml)
        if (!previewTokens.consume(previewToken, hash)) {
            return rejected("preview_token", "Preview token is invalid, expired, already used, or belongs to different content.", "preview-token-invalid")
        }
        val parsed = catalog.measuredParse(rawYaml)
        val document = parsed.document
        val issues = parsed.issues + document?.let { catalog.measuredValidate(it, bundled = false) }.orEmpty()
        if (document == null || issues.any { it.severity == ProfileIssueSeverity.ERROR }) return ProfileMutation.Rejected(statusLocked(), issues)
        val ref = ProfileRef(document.id, hash)
        if (superseded == null && !settleBeforeLocalImport(listOf(ref))) {
            return rejected("$", "This panel could not save the profile, so it is still using the same one as before. Try again.", "profile-store-failed")
        }
        if (entries[ref] == null) {
            val rawBytes = rawYaml.toByteArray(Charsets.UTF_8).size.toLong()
            // One managed candidate may overlap the same-ID files it will replace after native health.
            // All ordinary imports and other profile IDs are charged their full on-disk cost.
            val reclaimable = superseded.orEmpty()
            val quotaIssue = when {
                catalog.importedDiskCount - reclaimable.size >= ProfileMetadata.MAX_IMPORTED_REVISIONS ->
                    "This profile was not saved because the panel already holds ${ProfileMetadata.MAX_IMPORTED_REVISIONS} imported profiles, the most it can keep. Choose one that is already on the panel." to ProfilePresentation(
                        "imported-catalog-revision-limit",
                        mapOf("max" to ProfileMetadata.MAX_IMPORTED_REVISIONS.toString()),
                    )
                catalog.importedDiskCountById.getOrDefault(document.id, 0) - reclaimable.size >= ProfileMetadata.MAX_IMPORTED_REVISIONS_PER_ID ->
                    "This version was not saved because the panel already holds ${ProfileMetadata.MAX_IMPORTED_REVISIONS_PER_ID} versions of profile '${document.id}', the most it can keep. Choose one that is already on the panel." to ProfilePresentation(
                        "imported-profile-revision-limit",
                        mapOf(
                            "id" to document.id,
                            "max" to ProfileMetadata.MAX_IMPORTED_REVISIONS_PER_ID.toString(),
                        ),
                    )
                catalog.importedDiskBytes - reclaimable.sumOf { it.length() } > ProfileMetadata.MAX_IMPORTED_BYTES - rawBytes ->
                    "This profile was not saved because the panel has no room for more imported profiles. Choose one that is already on the panel. Limit: ${ProfileMetadata.MAX_IMPORTED_BYTES} bytes" to ProfilePresentation(
                        "imported-catalog-byte-limit",
                        mapOf("max" to ProfileMetadata.MAX_IMPORTED_BYTES.toString()),
                    )
                else -> null
            }
            if (quotaIssue != null) return rejected("catalog.quota", quotaIssue.first, quotaIssue.second)
            // Reserve the optimistic-concurrency revision before touching disk. A crash or write failure
            // may conservatively make clients refresh, but can no longer change the catalog while leaving
            // its revision unchanged.
            if (!bumpCatalogRevision()) return rejected("catalog_revision", "This panel could not save a change to its profiles, so the change was not made. Try again.", "catalog-reservation-failed")
            if (!store.writeImported(ref, rawYaml)) return rejected("$", "This panel could not save the profile, so it is still using the same one as before. Try again.", "profile-store-failed")
            if (superseded.isNullOrEmpty()) reload() else reload(ref)
        }
        return ProfileMutation.Success(
            statusLocked(),
            restartRequired = false,
            message = "Imported ${document.displayName} ${document.version}.",
            presentation = ProfilePresentation(
                "profile-imported",
                mapOf("display_name" to document.displayName, "version" to document.version),
            ),
        )
    }

    @Synchronized
    override fun exportProfile(ref: ProfileRef): String? {
        ensureHydrated()
        return entries[ref]?.rawYaml
    }

    @Synchronized
    override fun exportBackup(): ProfileBackup {
        ensureHydrated()
        val status = statusLocked()
        val revisions = entries.values.asSequence()
            .filter { it.origin == ProfileOrigin.IMPORTED }
            .sortedWith(compareBy<StoredProfile>({ it.ref.id }, { it.ref.revision }))
            .map { ProfileBackupRevision(it.ref, it.rawYaml) }
            .toList()
        return ProfileBackup(
            revisions = revisions,
            selection = status.selection,
            active = status.active?.ref,
            lastKnownGood = status.lastKnownGood,
        )
    }

    /**
     * A hand-picked profile that does not fit this panel gives way to automatic matching. A bundled one is
     * kept when no bundled profile fits: the owner may have picked it for exactly that reason.
     */
    @Synchronized
    override fun backupFromAnotherPanel(payload: ProfileBackup): ProfileBackup {
        ensureHydrated()
        val pinned = payload.selection as? ProfileSelection.Pinned ?: return payload
        val carried = payload.revisions.firstOrNull { it.ref == pinned.ref }
        val entry = entries[pinned.ref] ?: currentBundledAsset(pinned).takeIf { carried == null }
        val document = entry?.document ?: carried?.let { catalog.measuredParse(it.rawYaml).document } ?: return payload
        if (document.matches(facts)) return payload
        val imported = carried != null || entry?.origin == ProfileOrigin.IMPORTED
        if (!imported && autoResolve().entry?.document?.matches(facts) != true) return payload
        return payload.copy(selection = ProfileSelection.Auto)
    }

    @Synchronized
    override fun planBackupRestore(payload: ProfileBackup): ProfileBackupRestorePlan {
        ensureHydrated()
        return planBackupRestoreLocked(payload)
    }

    @Synchronized
    override fun restoreBackup(
        payload: ProfileBackup,
        expectedCatalogRevision: Long,
    ): ProfileBackupRestoreResult {
        ensureHydrated()
        val before = statusLocked()
        val receiptBefore = readManagedReceipt()
        val result = restoreBackupLocked(payload, expectedCatalogRevision, before)
        // Managed housekeeping reserves a catalogue revision before the first unlink. A failed
        // sync or receipt write can therefore leave a partial restore even with no new imports.
        if (result.outcome != ProfileBackupRestoreOutcome.SUCCEEDED && result.imported.isEmpty() &&
            (catalogRevision() != before.catalogRevision || readManagedReceipt() != receiptBefore)) {
            return result.copy(
                outcome = ProfileBackupRestoreOutcome.PARTIAL,
                alreadyPresent = result.alreadyPresent.filter { it in entries },
                message = "The profile catalog changed before restore could finish. Selection was unchanged.",
                presentation = ProfilePresentation("backup-catalog-changed-selection-unchanged"),
            )
        }
        return result
    }

    private fun restoreBackupLocked(
        payload: ProfileBackup,
        expectedCatalogRevision: Long,
        before: ProfileStatus,
    ): ProfileBackupRestoreResult {
        if (expectedCatalogRevision != before.catalogRevision) {
            return rejectedBackupRestore(
                before,
                listOf(profileIssue(ProfileIssueSeverity.ERROR, "profiles.catalog_revision", "Catalog changed; revalidate the backup and retry.", "backup-restore-catalog-stale")),
            )
        }
        var plan = planBackupRestoreLocked(payload)
        if (!plan.valid) return rejectedBackupRestore(plan.status, plan.issues, plan.alreadyPresent)

        val candidates = payload.revisions.associateBy { it.ref }
        val selected = (plan.selection as? ProfileSelection.Pinned)?.ref
        // A pin-only backup relies on the destination's immutable file for this exact selection.
        val retainedPin = selected?.takeIf { plan.selection == payload.selection && entries[it]?.origin == ProfileOrigin.IMPORTED }
        if (!settleBeforeLocalImport(candidates.keys + listOfNotNull(selected), retainedPin)) {
            return rejectedBackupRestore(statusLocked(), listOf(profileIssue(
                ProfileIssueSeverity.ERROR, "profiles.revisions", "Could not store the immutable revision.", "backup-revision-store-failed",
            )))
        }
        // Cleanup can remove an entry that the original plan counted as already present.
        if (catalogRevision() != expectedCatalogRevision) {
            plan = planBackupRestoreLocked(payload)
            if (!plan.valid) return rejectedBackupRestore(plan.status, plan.issues, plan.alreadyPresent)
            if (retainedPin != null && plan.selection != ProfileSelection.Pinned(retainedPin)) {
                return rejectedBackupRestore(plan.status, listOf(profileIssue(
                    ProfileIssueSeverity.ERROR, "profiles.catalog_revision", "Catalog changed; revalidate the backup and retry.", "backup-restore-catalog-stale",
                )), plan.alreadyPresent)
            }
        }
        val imported = mutableListOf<ProfileRef>()
        val writeIssues = mutableListOf<ProfileIssue>()
        if (plan.toImport.isNotEmpty()) {
            // Reserve the CAS token before any file appears. A failed write can leave only inert,
            // immutable revisions behind and forces every concurrent administrator to refresh.
            if (!bumpCatalogRevision()) {
                return rejectedBackupRestore(
                    statusLocked(),
                    listOf(profileIssue(ProfileIssueSeverity.ERROR, "profiles.catalog_revision", "Could not reserve the catalog restore.", "backup-restore-reservation-failed")),
                    plan.alreadyPresent,
                )
            }
            plan.toImport.forEach { ref ->
                val raw = candidates.getValue(ref).rawYaml
                if (store.writeImported(ref, raw)) {
                    imported += ref
                } else {
                    writeIssues += ProfileIssue(
                        ProfileIssueSeverity.ERROR,
                        "profiles.revisions[${ref.id}@${ref.revision}]",
                        "Could not store the immutable revision.",
                        ProfilePresentation("backup-revision-store-failed"),
                    )
                }
            }
            reload()
            imported.toList().forEach { ref ->
                val expectedRaw = candidates.getValue(ref).rawYaml
                val stored = entries[ref]
                if (stored?.compatible != true || stored.rawYaml != expectedRaw) {
                    imported.remove(ref)
                    writeIssues += ProfileIssue(
                        ProfileIssueSeverity.ERROR,
                        "profiles.revisions[${ref.id}@${ref.revision}]",
                        "Stored revision did not pass the post-write coherency check.",
                        ProfilePresentation("backup-post-write-coherency-failed"),
                    )
                }
            }
        }
        if (writeIssues.isNotEmpty()) {
            return ProfileBackupRestoreResult(
                outcome = ProfileBackupRestoreOutcome.PARTIAL,
                status = statusLocked(),
                imported = imported.sortedRefs(),
                alreadyPresent = plan.alreadyPresent,
                issues = plan.issues + writeIssues,
                selectionStaged = false,
                restartRequired = false,
                message = "Some profile revisions were imported inertly; selection was not changed.",
                presentation = ProfilePresentation("backup-import-partial-selection-unchanged"),
            )
        }

        val restored = requireNotNull(plan.selection)
        val current = readSelection()
        if (restored == current) {
            return ProfileBackupRestoreResult(
                outcome = ProfileBackupRestoreOutcome.SUCCEEDED,
                status = statusLocked(),
                imported = imported.sortedRefs(),
                alreadyPresent = plan.alreadyPresent,
                issues = plan.issues,
                selectionStaged = false,
                restartRequired = false,
                message = "Profile catalog restored; selection is unchanged.",
                presentation = ProfilePresentation("backup-restored-selection-unchanged"),
            )
        }

        // Do not copy transient activation state or replace the destination rollback target. select()
        // records the current proven selection as `previous` and health-gates the restored selection.
        return when (val selected = select(restored, catalogRevision())) {
            is ProfileMutation.Success -> ProfileBackupRestoreResult(
                outcome = ProfileBackupRestoreOutcome.SUCCEEDED,
                status = selected.status,
                imported = imported.sortedRefs(),
                alreadyPresent = plan.alreadyPresent,
                issues = plan.issues,
                selectionStaged = true,
                restartRequired = selected.restartRequired,
                message = "Profile catalog restored; selection staged for a health-gated restart.",
                presentation = ProfilePresentation("backup-restored-selection-staged"),
            )
            is ProfileMutation.Rejected -> ProfileBackupRestoreResult(
                outcome = if (imported.isEmpty()) ProfileBackupRestoreOutcome.REJECTED else ProfileBackupRestoreOutcome.PARTIAL,
                status = selected.status,
                imported = imported.sortedRefs(),
                alreadyPresent = plan.alreadyPresent,
                issues = plan.issues + selected.issues,
                selectionStaged = false,
                restartRequired = false,
                message = if (imported.isEmpty()) {
                    "Profile selection could not be restored."
                } else {
                    "Profile revisions were imported inertly, but selection could not be staged."
                },
                presentation = ProfilePresentation(
                    when {
                        // Without an "activation" issue the revision itself was refused, so a retry cannot help.
                        selected.issues.none { it.path == "activation" } -> "backup-selection-profile-unusable"
                        imported.isEmpty() -> "backup-selection-restore-failed"
                        else -> "backup-import-selection-stage-failed"
                    },
                ),
            )
        }
    }

    @Synchronized
    override fun select(selection: ProfileSelection, expectedCatalogRevision: Long): ProfileMutation =
        selectManaged(selection, expectedCatalogRevision, null)

    private fun selectManaged(selection: ProfileSelection, expectedCatalogRevision: Long, managed: ManagedProfileReceipt?, admit: () -> Boolean = { true }): ProfileMutation {
        ensureHydrated()
        if (expectedCatalogRevision != catalogRevision()) return staleCatalog()
        if (selection is ProfileSelection.Pinned) {
            val entry = entries[selection.ref] ?: return rejected("selection", "That profile is not on this panel, so nothing was changed. Choose a profile for this panel under Your panels.", "profile-revision-not-found")
            if (!entry.compatible) return ProfileMutation.Rejected(
                statusLocked(),
                entry.issues.ifEmpty {
                    listOf(
                        ProfileIssue(
                            ProfileIssueSeverity.ERROR,
                            "selection",
                            "Profile revision is incompatible with this core.",
                            ProfilePresentation("profile-incompatible"),
                        ),
                    )
                },
            )
            activationIssues(entry).takeIf { it.isNotEmpty() }?.let {
                return ProfileMutation.Rejected(statusLocked(), it)
            }
        }
        val state = readActivation()
        if (state.phase == ProfileActivationPhase.PENDING || state.phase == ProfileActivationPhase.APPLYING) {
            return rejected("activation", "This panel is already switching profiles, so this request changed nothing. Wait for the switch to finish, then try again.", "activation-in-progress")
        }
        val current = readSelection()
        if (selection == current) return ProfileMutation.Success(
            statusLocked(),
            false,
            "Profile selection is unchanged.",
            ProfilePresentation("profile-selection-unchanged"),
        )
        val generation = maxOf(state.generation, preferences.getLong(KEY_GENERATION, 0L)) + 1
        val next = ProfileActivationState(
            phase = ProfileActivationPhase.PENDING,
            generation = generation,
            previous = current,
            desired = selection,
            message = "Selection staged; restart required.",
            presentation = ProfilePresentation("activation-pending"),
        )
        if (!admit()) return ProfileMutation.Rejected(statusLocked(), listOf(ProfileIssue(ProfileIssueSeverity.ERROR, "managed", "Managed profile session expired before selection.")))
        if (!preferences.put(
                *selectionState(selection),
                KEY_PHASE to next.phase.name,
                KEY_GENERATION to generation,
                KEY_PREVIOUS to encode(current),
                KEY_DESIRED to encode(selection),
                KEY_MESSAGE to next.message,
                KEY_PRESENTATION_CODE to "activation-pending",
                *if (managed != null) arrayOf(KEY_MANAGED to managed.stored()) else emptyArray(),
                KEY_CATALOG_REVISION to catalogRevision() + 1,
            )) return rejected("activation", "This panel could not save the profile change, so it is still using the same profile. Try again.", "selection-persist-failed")
        return ProfileMutation.Success(
            statusLocked(),
            true,
            "Profile selection staged for restart.",
            ProfilePresentation("profile-selection-staged"),
        )
    }

    @Synchronized
    override fun rollbackToLastKnownGood(expectedCatalogRevision: Long): ProfileMutation {
        ensureHydrated()
        if (expectedCatalogRevision != catalogRevision()) return staleCatalog()
        val target = readLastKnownGood() ?: return rejected("last_known_good", "No previous proven selection is available.", "rollback-unavailable")
        return select(target, expectedCatalogRevision)
    }

    @Synchronized
    override fun deleteProfile(ref: ProfileRef, expectedCatalogRevision: Long): ProfileMutation {
        ensureHydrated()
        if (expectedCatalogRevision != catalogRevision()) return staleCatalog()
        val entry = entries[ref] ?: return rejected("profile", "That profile is not on this panel, so nothing was changed. Choose a profile for this panel under Your panels.", "profile-revision-not-found")
        if (entry.origin != ProfileOrigin.IMPORTED) return rejected("profile", "Bundled profile revisions cannot be deleted.", "bundled-profile-delete-forbidden")
        val state = readActivation()
        val referenced = listOfNotNull(readSelection(), state.previous, state.desired, readLastKnownGood())
            .any { selection -> selection is ProfileSelection.Pinned && selection.ref == ref }
        val active = statusLocked().active?.ref == ref
        if (referenced || active) return rejected("profile", "Selected, active, or rollback profile revisions cannot be deleted.", "referenced-profile-delete-forbidden")
        val file = store.importedFile(ref)
        // As with import, advance the CAS token first. A failed delete can cause only a harmless extra
        // refresh; a successful delete can never be published under the old catalog revision.
        if (!bumpCatalogRevision()) return rejected("catalog_revision", "This panel could not save a change to its profiles, so the change was not made. Try again.", "catalog-reservation-failed")
        if (!store.deleteImmutable(file)) {
            reload()
            return rejected("profile", "Could not durably delete the imported revision.", "profile-delete-failed")
        }
        reload()
        return ProfileMutation.Success(
            statusLocked(),
            false,
            "Deleted imported profile revision.",
            ProfilePresentation("profile-revision-deleted"),
        )
    }

    /** Called once, before controllers are constructed for this process lifetime. */
    @Synchronized
    override fun resolveForStartup(): ResolvedProfile {
        val cost = FeatureCosts.registry.span(FeatureCostOperation.PROFILE_STARTUP_RESOLVE)
        return try {
            val state = readActivation()
            when (state.phase) {
            ProfileActivationPhase.PENDING -> {
                val staged = state.desired ?: readSelection()
                val resolution = resolveSelection(staged)
                val successor = (staged as? ProfileSelection.Pinned)?.let(::retiredBundledSuccessor)
                val desired = successor?.let { ProfileSelection.Pinned(it.ref) } ?: staged
                val repinIssues = if (successor != null) listOf(repinIssue(staged as ProfileSelection.Pinned, successor)) else emptyList()
                // A re-pinned successor must not be able to roll back onto itself, so the staged
                // rollback target is re-chosen to exclude it; an ordinary activation keeps its own.
                val previous = if (successor != null) compatibleRollbackTarget(state.previous, excluding = successor.ref) else state.previous
                if (resolution.entry == null && successor == null) {
                    rollbackInvalidPending(state, resolution.issues)
                } else if (!preferences.put(
                        *selectionState(desired),
                        KEY_DESIRED to encode(desired),
                        KEY_PREVIOUS to previous?.let(::encode),
                        KEY_PHASE to ProfileActivationPhase.APPLYING.name,
                        KEY_MESSAGE to "Applying selected profile.",
                        KEY_PRESENTATION_CODE to "activation-applying-selected",
                        KEY_CATALOG_REVISION to catalogRevision() + 1,
                    )) {
                    rollbackInvalidPending(
                        state,
                        repinIssues + profileIssue(ProfileIssueSeverity.ERROR, "activation", "Could not persist the applying state.", "activation-applying-persist-failed"),
                        preferred = previous,
                        excluding = (desired as? ProfileSelection.Pinned)?.ref,
                    )
                } else {
                    resolved(desired, state.generation, repinIssues)
                }
            }
            ProfileActivationPhase.APPLYING -> {
                // The revision that failed to prove healthy must not be the rollback destination, even
                // through automatic matching on hardware that would pick it again. A failed bundled
                // successor is also remembered so a re-pin does not retry it on the next start.
                val failed = (state.desired as? ProfileSelection.Pinned)?.ref
                val rollback = compatibleRollbackTarget(state.previous, excluding = failed)
                val persisted = persistRollback(
                    rollback,
                    when (rollback) {
                        ProfileSelection.Auto ->
                            "This panel restarted before its new profile was confirmed as working, so it went back to choosing one automatically. To use the new profile, choose it for this panel under Your panels."
                        is ProfileSelection.Pinned ->
                            "This panel restarted before its new profile was confirmed as working, so it is using a different one. To use the new profile, choose it for this panel under Your panels. Now using: ${describe(rollback)}"
                    },
                    rollbackPresentation("activation-rolled-back-unhealthy", rollback),
                )
                val issue = if (persisted) {
                    profileIssue(ProfileIssueSeverity.WARNING, "activation", "Previous profile activation was rolled back after an unhealthy restart.", "activation-unhealthy-rollback-complete")
                } else {
                    profileIssue(ProfileIssueSeverity.ERROR, "activation", "Using the previous profile for this run, but the rollback could not be persisted and will be retried after restart.", "activation-unhealthy-rollback-persist-failed")
                }
                resolved(rollback, null, listOf(issue))
            }
            ProfileActivationPhase.ACTIVE, ProfileActivationPhase.ROLLED_BACK -> {
                val selection = readSelection()
                val resolution = resolveSelection(selection)
                val successor = (selection as? ProfileSelection.Pinned)?.let(::retiredBundledSuccessor)
                if (selection is ProfileSelection.Pinned && successor != null) {
                    repinRetiredBundled(selection, successor, state)
                } else if (selection is ProfileSelection.Pinned && resolution.entry == null) {
                    recoverInvalidActive(selection, resolution.issues)
                } else if (selection is ProfileSelection.Pinned) {
                    resolved(selection, null, listOfNotNull(rejectedSuccessorIssue(selection)))
                } else if (selection == ProfileSelection.Auto) {
                    val current = resolution.entry
                    val previous = readActiveRef()
                    if (current != null && previous != null && previous != current.ref && entries[previous]?.compatible == true) {
                        val generation = maxOf(state.generation, preferences.getLong(KEY_GENERATION, 0L)) + 1
                        if (preferences.put(
                                KEY_PHASE to ProfileActivationPhase.APPLYING.name,
                                KEY_GENERATION to generation,
                                KEY_PREVIOUS to encode(ProfileSelection.Pinned(previous)),
                                KEY_DESIRED to encode(ProfileSelection.Auto),
                                KEY_MESSAGE to "Applying updated automatically matched profile.",
                                KEY_PRESENTATION_CODE to "activation-applying-auto-update",
                                KEY_CATALOG_REVISION to catalogRevision() + 1,
                            )) {
                            resolved(selection, generation)
                        } else {
                            resolved(ProfileSelection.Pinned(previous), null, listOf(profileIssue(ProfileIssueSeverity.ERROR, "activation", "Could not stage the automatically updated profile; retained the previous revision.", "activation-auto-update-stage-failed")))
                        }
                    } else {
                        resolved(selection, null)
                    }
                } else {
                    resolved(selection, null)
                }
            }
            }.also { resolved ->
                resolvedStartupRef = resolved.summary.ref.takeIf { it in entries }
                // After the activation decision, so it cannot displace a write that decision makes or
                // consume its failure; every path that does write a selection has already recorded the
                // origin through selectionState, which leaves this to the steady-state legacy case.
                backfillLegacySelectionOrigin()
            }
        } catch (error: Throwable) {
            cost.outcome(FeatureCostOutcome.FAILURE)
            throw error
        } finally {
            cost.work(units = 1L).close()
        }
    }

    @Synchronized
    override fun markActivationHealthy(generation: Long): Boolean {
        val state = readActivation()
        if (state.phase != ProfileActivationPhase.APPLYING || state.generation != generation) return false
        val activeRef = resolveSelection(readSelection()).entry?.ref ?: return false
        if (!writeRollbackSnapshot(activeRef)) return false
        val managed = readManagedReceipt()?.takeIf {
            it.supersededImports != null && it.ref == activeRef && it.generation == generation &&
                it.state in setOf("pending", "applying")
        }?.copy(state = "applied", error = null)
        val persisted = preferences.put(
            *if (managed != null) arrayOf(KEY_MANAGED to managed.stored()) else emptyArray(),
            *selectionState(readSelection()),
            KEY_PHASE to ProfileActivationPhase.ACTIVE.name,
            KEY_ACTIVE_REF to encode(ProfileSelection.Pinned(activeRef)),
            KEY_LAST_KNOWN_GOOD to (state.previous ?: readLastKnownGood())?.let(::encode),
            KEY_PREVIOUS to null,
            KEY_DESIRED to null,
            KEY_MESSAGE to null,
            KEY_PRESENTATION_CODE to null,
            KEY_CATALOG_REVISION to catalogRevision() + 1,
        )
        if (persisted) {
            pruneRollbackSnapshots(activeRef)
            if (managed != null) settleManagedImport(managed)
        }
        return persisted
    }

    /** Records the proven runtime revision after an ordinary (non-activation) startup. */
    @Synchronized
    fun markStartupHealthy(ref: ProfileRef): Boolean {
        val state = readActivation()
        if (state.phase == ProfileActivationPhase.PENDING || state.phase == ProfileActivationPhase.APPLYING) return false
        if (!writeRollbackSnapshot(ref)) return false
        val persisted = preferences.put(KEY_ACTIVE_REF to encode(ProfileSelection.Pinned(ref)))
        if (persisted) {
            pruneRollbackSnapshots(ref)
            // Recover outstanding file work on ordinary startup. Catalogue reads and backup
            // previews stay read-only while a failed cleanup waits for startup or the next write.
            if (readManagedReceipt()?.supersededImports != null) reconcileManagedStatus(retryCleanup = true)
        }
        return persisted
    }

    /** Records the revision returned by [resolveForStartup] without hydrating the admin catalog. */
    @Synchronized
    fun markResolvedStartupHealthy(): Boolean {
        val ref = resolvedStartupRef ?: return false
        return markStartupHealthy(ref)
    }

    /**
     * When a profile activation is staged ([ProfileActivationPhase.PENDING]), returns the desired
     * profile's typed WebView launch options (possibly null) so the process boundary can reconcile
     * `/data/local/tmp/webview-command-line` before exit. Returns null when no switch is pending.
     */
    @Synchronized
    internal fun stagedWebViewLaunchOptions(): StagedWebViewLaunchOptions? {
        ensureHydrated()
        val state = readActivation()
        if (state.phase != ProfileActivationPhase.PENDING) return null
        val staged = state.desired ?: readSelection()
        val successor = (staged as? ProfileSelection.Pinned)?.let(::retiredBundledSuccessor)
        val entry = successor ?: resolveSelection(staged).entry ?: return null
        return StagedWebViewLaunchOptions(entry.document?.provisioning?.software?.webView?.launchOptions)
    }

    /** Cancels a staged restart when teardown could not release every restart-critical owner. */
    @Synchronized
    fun abortPendingActivation(message: String): Boolean {
        val state = readActivation()
        if (state.phase != ProfileActivationPhase.PENDING) return false
        val rollback = state.previous ?: readLastKnownGood() ?: ProfileSelection.Auto
        return persistRollback(
            rollback,
            // Caller-owned teardown evidence is compatibility prose, not a stable semantic code.
            message.trim().take(240).ifBlank { "Profile restart was cancelled during teardown." },
            null,
        )
    }

    private data class SelectionResolution(val entry: StoredProfile?, val issues: List<ProfileIssue>)

    private fun planBackupRestoreLocked(payload: ProfileBackup): ProfileBackupRestorePlan {
        val status = statusLocked()
        val issues = mutableListOf<ProfileIssue>()
        if (payload.schema != ProfileBackup.SCHEMA) {
            issues += profileIssue(
                ProfileIssueSeverity.ERROR,
                "profiles.schema",
                "Unsupported profile backup schema '${payload.schema}'.",
                "backup-schema-version-unsupported",
                mapOf("actual" to payload.schema.toString()),
            )
        }
        if (payload.revisions.size > ProfileMetadata.MAX_IMPORTED_REVISIONS) {
            issues += profileIssue(ProfileIssueSeverity.ERROR, "profiles.revisions", "Profile backup exceeds the revision limit.", "backup-revision-limit")
        }
        val seen = mutableSetOf<ProfileRef>()
        val validated = linkedMapOf<ProfileRef, ProfileBackupRevision>()
        val alreadyPresent = mutableListOf<ProfileRef>()
        var payloadBytes = 0L
        var newBytes = 0L
        val payloadById = mutableMapOf<String, Int>()
        val newById = mutableMapOf<String, Int>()
        payload.revisions.sortedWith(compareBy<ProfileBackupRevision>({ it.ref.id }, { it.ref.revision }))
            .forEachIndexed { index, candidate ->
                val path = "profiles.revisions[$index]"
                if (!seen.add(candidate.ref)) {
                    issues += profileIssue(ProfileIssueSeverity.ERROR, path, "Duplicate immutable revision.", "backup-duplicate-revision")
                    return@forEachIndexed
                }
                val parsed = catalog.measuredParse(candidate.rawYaml)
                val document = parsed.document
                val candidateIssues = parsed.issues + document?.let { catalog.measuredValidate(it, bundled = false) }.orEmpty()
                issues += candidateIssues.map { it.copy(path = "$path.${it.path}") }
                val sourceBytes = parsed.sourceBytes.toLong()
                payloadBytes = if (Long.MAX_VALUE - payloadBytes < sourceBytes) Long.MAX_VALUE else payloadBytes + sourceBytes
                val payloadIdCount = payloadById.getOrDefault(candidate.ref.id, 0) + 1
                payloadById[candidate.ref.id] = payloadIdCount
                if (payloadIdCount > ProfileMetadata.MAX_IMPORTED_REVISIONS_PER_ID) {
                    issues += profileIssue(
                        ProfileIssueSeverity.ERROR,
                        path,
                        "Profile '${candidate.ref.id}' exceeds the backup revision limit.",
                        "backup-profile-revision-limit-plan",
                        mapOf("id" to candidate.ref.id),
                    )
                }
                if (parsed.contentSha256 != candidate.ref.revision) {
                    issues += profileIssue(ProfileIssueSeverity.ERROR, "$path.revision", "Revision does not match the YAML SHA-256.", "backup-revision-hash-mismatch")
                }
                if (document != null && document.id != candidate.ref.id) {
                    issues += profileIssue(ProfileIssueSeverity.ERROR, "$path.id", "Revision id does not match the YAML document id.", "backup-revision-id-mismatch")
                }
                if (parsed.sourceBytes > ProfileMetadata.MAX_BYTES) {
                    issues += profileIssue(ProfileIssueSeverity.ERROR, "$path.yaml", "Revision exceeds the per-file size limit.", "backup-revision-file-size-limit")
                }
                if (document == null || candidateIssues.any { it.severity == ProfileIssueSeverity.ERROR } ||
                    parsed.contentSha256 != candidate.ref.revision || document.id != candidate.ref.id
                ) return@forEachIndexed

                val existing = entries[candidate.ref]
                if (existing != null) {
                    if (!existing.compatible || existing.rawYaml != candidate.rawYaml) {
                        issues += profileIssue(ProfileIssueSeverity.ERROR, path, "Existing immutable revision conflicts with the backup.", "backup-existing-revision-conflict")
                    } else {
                        alreadyPresent += candidate.ref
                        validated[candidate.ref] = candidate
                    }
                    return@forEachIndexed
                }
                val bytes = sourceBytes
                newBytes = if (Long.MAX_VALUE - newBytes < bytes) Long.MAX_VALUE else newBytes + bytes
                newById[candidate.ref.id] = newById.getOrDefault(candidate.ref.id, 0) + 1
                validated[candidate.ref] = candidate
            }

        if (payloadBytes > ProfileMetadata.MAX_IMPORTED_BYTES) {
            issues += profileIssue(ProfileIssueSeverity.ERROR, "profiles.revisions", "Profile backup exceeds the aggregate byte limit.", "backup-aggregate-byte-limit")
        }

        val toImport = validated.keys.filterNot { it in alreadyPresent }.sortedRefs()
        if (catalog.importedDiskCount > ProfileMetadata.MAX_IMPORTED_REVISIONS - toImport.size) {
            issues += profileIssue(ProfileIssueSeverity.ERROR, "profiles.revisions", "Restored catalog would exceed the revision limit.", "backup-restored-catalog-revision-limit")
        }
        newById.toSortedMap().forEach { (id, count) ->
            if (catalog.importedDiskCountById.getOrDefault(id, 0) > ProfileMetadata.MAX_IMPORTED_REVISIONS_PER_ID - count) {
                issues += profileIssue(
                    ProfileIssueSeverity.ERROR,
                    "profiles.revisions",
                    "Restored profile '$id' would exceed its revision limit.",
                    "backup-restored-profile-revision-limit",
                    mapOf("id" to id),
                )
            }
        }
        if (catalog.importedDiskBytes > ProfileMetadata.MAX_IMPORTED_BYTES - newBytes) {
            issues += profileIssue(ProfileIssueSeverity.ERROR, "profiles.revisions", "Restored catalog would exceed the aggregate byte limit.", "backup-restored-catalog-byte-limit")
        }

        val available = entries.filterValues { it.compatible }.keys + validated.keys
        val selection = restorableSelection(payload, available)
        if (selection == null) {
            issues += profileIssue(ProfileIssueSeverity.ERROR, "profiles.selection", "Referenced immutable revision is missing or incompatible.", "backup-referenced-revision-unavailable")
        } else if (selection != payload.selection) {
            issues += repinIssue(payload.selection as ProfileSelection.Pinned, entries.getValue((selection as ProfileSelection.Pinned).ref))
                .copy(path = "profiles.selection")
        }
        (selection as? ProfileSelection.Pinned)?.let { entries[it.ref] }
            ?.let { stockRelayIdentityIssue(it, "profiles.selection") }
            ?.let { issues += it }
        (payload.lastKnownGood as? ProfileSelection.Pinned)?.ref?.takeIf { it !in available }?.let {
            issues += ProfileIssue(
                ProfileIssueSeverity.WARNING,
                "profiles.last_known_good",
                "The source rollback revision is not present in this core; the destination's current selection remains the rollback target.",
                ProfilePresentation("backup-source-rollback-unavailable"),
            )
        }
        payload.active?.takeIf { it !in available }?.let {
            issues += ProfileIssue(
                ProfileIssueSeverity.WARNING,
                "profiles.active",
                "The source active revision is not present in this core; it will not be activated.",
                ProfilePresentation("backup-source-active-unavailable"),
            )
        }
        val activation = readActivation()
        if (activation.phase == ProfileActivationPhase.PENDING || activation.phase == ProfileActivationPhase.APPLYING) {
            issues += profileIssue(ProfileIssueSeverity.ERROR, "profiles.activation", "This panel is already switching profiles, so this request changed nothing. Wait for the switch to finish, then try again.", "activation-in-progress")
        }
        return ProfileBackupRestorePlan(
            status = status,
            expectedCatalogRevision = status.catalogRevision,
            valid = issues.none { it.severity == ProfileIssueSeverity.ERROR },
            toImport = toImport,
            alreadyPresent = alreadyPresent.sortedRefs(),
            issues = issues,
            restartRequired = selection != null && selection != readSelection(),
            selection = selection,
        )
    }

    /**
     * The selection a restore stages, or null when the backup's selection cannot be restored here.
     *
     * A pin this core carries, or that the backup carries, is restored exactly. A pin of a bundled
     * revision this release does not ship follows the id's current bundled revision through the health
     * gate, the same rule [retiredBundledSuccessor] applies at startup: the source pinned the profile,
     * and a backup cannot carry a bundled revision, because only imported revisions are exported. The
     * usual way to hold such a pin is an activation that rolled back onto a retained snapshot.
     *
     * The source's hold on a rejected successor is not in the backup, so it cannot be honoured; the
     * destination's own previous selection stays the rollback target, and a second unhealthy start
     * rolls back away from the successor. A pin whose id the backup carries imported revisions of
     * belongs to an imported lineage and is never swapped for the stock profile.
     */
    private fun restorableSelection(payload: ProfileBackup, available: Set<ProfileRef>): ProfileSelection? {
        val pinned = payload.selection as? ProfileSelection.Pinned ?: return payload.selection
        if (pinned.ref in available) return pinned
        if (payload.revisions.any { it.ref.id == pinned.ref.id }) return null
        // An import may be absent from the bounded inventory while managed cleanup is pending.
        // A stock successor is only appropriate for a retired bundled revision.
        val file = store.importedFile(pinned.ref)
        if (store.expectedRef(file) != pinned.ref || file.exists() || entries[pinned.ref]?.origin == ProfileOrigin.IMPORTED) return null
        val receipt = readManagedReceipt()
        if (receipt?.supersededImports != null && receipt.ref?.id == pinned.ref.id &&
            (receipt.ref == pinned.ref || pinned.ref.revision in receipt.supersededImports)) return null
        return currentBundledAsset(pinned)?.let { ProfileSelection.Pinned(it.ref) }
    }

    private fun rejectedBackupRestore(
        status: ProfileStatus,
        issues: List<ProfileIssue>,
        alreadyPresent: List<ProfileRef> = emptyList(),
    ) = ProfileBackupRestoreResult(
        outcome = ProfileBackupRestoreOutcome.REJECTED,
        status = status,
        imported = emptyList(),
        alreadyPresent = alreadyPresent,
        issues = issues,
        selectionStaged = false,
        restartRequired = false,
        message = "Profile catalog restore was rejected before mutation.",
        presentation = ProfilePresentation("backup-restore-rejected-before-mutation"),
    )

    private fun Iterable<ProfileRef>.sortedRefs(): List<ProfileRef> =
        sortedWith(compareBy<ProfileRef>({ it.id }, { it.revision }))

    private fun resolveSelection(selection: ProfileSelection): SelectionResolution = when (selection) {
        ProfileSelection.Auto -> autoResolve()
        is ProfileSelection.Pinned -> {
            val entry = entries[selection.ref]
            val activation = entry?.let(::activationIssues).orEmpty()
            when {
                entry == null -> SelectionResolution(null, listOf(profileIssue(ProfileIssueSeverity.ERROR, "selection", "Pinned revision is missing.", "pinned-revision-missing")))
                !entry.compatible -> SelectionResolution(
                    null,
                    entry.issues.ifEmpty { listOf(profileIssue(ProfileIssueSeverity.ERROR, "selection", "Pinned revision is incompatible with this core.", "pinned-revision-incompatible")) },
                )
                activation.isNotEmpty() -> SelectionResolution(null, activation)
                else -> SelectionResolution(entry, emptyList())
            }
        }
    }

    private fun autoResolve(): SelectionResolution {
        val bundled = entries.values.filter { it.origin == ProfileOrigin.BUNDLED && !it.rollbackOnly }
        val fallback = bundledFallback()
        val generic = fallback.entry
        val bundledMatches = bundled.filter { it.compatible && it.document?.matches(facts) == true }
        val chosenBundled = highestUnique(bundledMatches)
        if (chosenBundled.entry != null) return chosenBundled
        if (bundledMatches.isNotEmpty()) return SelectionResolution(generic, chosenBundled.issues + fallback.issues)
        // Local/community revisions are never activated from a fingerprint alone. Their match block is
        // preview information; an administrator must pin the immutable revision explicitly.
        return fallback
    }

    /**
     * The one bundled generic fallback. None is an error, and so are two: which of them a panel runs
     * would otherwise depend on catalog order.
     */
    /** An unresolved selection runs the bundled fallback, keeping the reason when there is none to run. */
    private fun SelectionResolution.withFallback(): SelectionResolution {
        if (entry != null) return this
        val fallback = bundledFallback()
        return SelectionResolution(fallback.entry, (issues + fallback.issues).distinct())
    }

    private fun bundledFallback(): SelectionResolution {
        val fallbacks = entries.values.filter { it.isBundledFallback() }
        return when (fallbacks.size) {
            1 -> SelectionResolution(fallbacks.single(), emptyList())
            0 -> SelectionResolution(null, listOf(profileIssue(ProfileIssueSeverity.ERROR, "catalog", "Bundled generic fallback is missing.", "bundled-generic-fallback-missing")))
            else -> SelectionResolution(
                null,
                listOf(
                    profileIssue(
                        ProfileIssueSeverity.ERROR,
                        "catalog",
                        "More than one bundled generic fallback (${fallbacks.joinToString { it.ref.revision.take(12) }}); the capability-empty emergency profile will be used.",
                        "catalog-fallback-invalid-emergency-used",
                    ),
                ),
            )
        }
    }

    private fun highestUnique(candidates: List<StoredProfile>): SelectionResolution {
        if (candidates.isEmpty()) return SelectionResolution(null, emptyList())
        val topGroupPriority = candidates.maxOf { it.document?.matchedGroupPriority(facts) ?: -1 }
        val groupHighest = candidates.filter { (it.document?.matchedGroupPriority(facts) ?: -1) == topGroupPriority }
        val topProfilePriority = groupHighest.maxOf { it.document?.match?.priority ?: -1 }
        val highest = groupHighest.filter { it.document?.match?.priority == topProfilePriority }
        return if (highest.size == 1) SelectionResolution(highest.single(), emptyList())
        else {
            val ids = highest.joinToString { it.ref.id }
            SelectionResolution(
                null,
                listOf(
                    profileIssue(
                        ProfileIssueSeverity.ERROR,
                        "match",
                        "Ambiguous automatic match at branch priority $topGroupPriority: $ids.",
                        "ambiguous-automatic-match",
                        mapOf("priority" to topGroupPriority.toString(), "ids" to ids),
                    ),
                ),
            )
        }
    }

    private fun resolved(selection: ProfileSelection, generation: Long?, extraIssues: List<ProfileIssue> = emptyList()): ResolvedProfile {
        val resolution = resolveSelection(selection).withFallback()
        val entry = resolution.entry
        if (entry == null) {
            return ResolvedProfile(
                profile = EmergencyDeviceProfile,
                summary = emergencySummary(active = true),
                activationGeneration = null,
                issues = catalogIssues + resolution.issues + extraIssues + ProfileIssue(
                    ProfileIssueSeverity.ERROR,
                    "catalog",
                    "Using the capability-empty emergency profile because the bundled fallback is unavailable.",
                    ProfilePresentation("emergency-profile-in-use"),
                ),
            )
        }
        return ResolvedProfile(
            profile = DataDeviceProfile(
                requireNotNull(entry.document),
                facts.productVersion,
                revision = entry.ref.revision,
                trustedBundledContent = entry.origin == ProfileOrigin.BUNDLED,
            ),
            summary = summary(entry, active = true, selected = true),
            activationGeneration = generation,
            issues = catalogIssues + resolution.issues + extraIssues,
        )
    }

    /**
     * [excluding] is the revision this start was about to apply. When the applying state could not be
     * persisted there is no activation generation and therefore no health gate, so the recovery must not
     * land on that revision by another route: on hardware whose automatic match *is* that revision,
     * an unexcluded rollback resolves straight back to it and runs it unproven.
     */
    private fun rollbackInvalidPending(
        state: ProfileActivationState,
        problems: List<ProfileIssue>,
        preferred: ProfileSelection? = state.previous,
        excluding: ProfileRef? = null,
    ): ResolvedProfile {
        val rollback = compatibleRollbackTarget(preferred, excluding = excluding)
        val persisted = persistRollback(
            rollback,
            "This panel could not switch to the chosen profile, so it is using a different one. To change it, choose a profile for this panel under Your panels.",
            ProfilePresentation("activation-rolled-back-unresolved"),
        )
        return resolved(
            rollback,
            generation = null,
            extraIssues = problems + profileIssue(
                ProfileIssueSeverity.ERROR,
                "activation",
                if (persisted) "Selected profile could not be activated; the previous selection was restored."
                else "Selected profile could not be activated; using the previous selection for this run, but the rollback could not be persisted.",
                if (persisted) "activation-unresolved-selection-restored" else "activation-unresolved-rollback-persist-failed",
            ),
        )
    }

    private fun recoverInvalidActive(
        invalid: ProfileSelection.Pinned,
        problems: List<ProfileIssue>,
    ): ResolvedProfile {
        val rollback = compatibleRollbackTarget(readLastKnownGood(), excluding = invalid.ref)
        val lkg = readLastKnownGood()
        val keepLkg = lkg?.takeIf { resolveSelection(it).entry != null }
        val persisted = persistRollback(
            rollback,
            "This panel can no longer use the profile chosen for it, so it is using a different one. To change it, choose a profile for this panel under Your panels.",
            ProfilePresentation("activation-rolled-back-incompatible"),
            LastKnownGoodRollbackMutation.Set(keepLkg),
        )
        return resolved(
            rollback,
            generation = null,
            extraIssues = problems + profileIssue(
                ProfileIssueSeverity.ERROR,
                "activation",
                if (persisted) {
                    "Profile ${invalid.ref.id}@${invalid.ref.revision.take(12)} is incompatible; last known good selection restored."
                } else {
                    "Profile ${invalid.ref.id}@${invalid.ref.revision.take(12)} is incompatible; using the rollback selection for this run, but recovery could not be persisted."
                },
                if (persisted) "activation-incompatible-selection-restored" else "activation-incompatible-recovery-persist-failed",
                mapOf("id" to invalid.ref.id, "revision" to invalid.ref.revision.take(12)),
            ),
        )
    }

    /**
     * The origin of a pinned selection. The preference store records it whenever a selection is staged,
     * proven healthy or rolled back, and that record wins in both directions. State written by an older
     * build has no record: a stored entry then answers for itself (a retained rollback snapshot is
     * bundled, an imported file is imported), and a revision stored nowhere counts as imported when an
     * imported store for its id exists, so a lost imported override of a bundled id is never mistaken
     * for a bundled pin.
     */
    /**
     * Writes the inferred origin of a pin carried over from a build that did not record one, once, at
     * the first startup that can still see the evidence. The imported store or the retained snapshot the
     * inference reads can disappear later, and an inference that changes answer between two starts would
     * let a lost imported override become the stock profile. This is a deliberate one-time migration
     * write on the startup path, not a read-path side effect: [pinnedOrigin] itself stays pure. A failed
     * write is harmless and simply retried next start, because the inference still answers meanwhile.
     *
     * The already-recorded check saves a preference write on every subsequent boot; it is not a
     * correctness barrier, because [pinnedOrigin] returns the record when there is one and rewriting it
     * would store the same value. A mutation battery removing the check leaves every test green, which
     * is the evidence for that claim rather than an untested assumption.
     */
    private fun backfillLegacySelectionOrigin() {
        if (readSelectionOrigin() != null) return
        val pinned = readSelection() as? ProfileSelection.Pinned ?: return
        preferences.put(KEY_SELECTION_ORIGIN to encodeOrigin(pinnedOrigin(pinned)))
    }

    private fun pinnedOrigin(pinned: ProfileSelection.Pinned): ProfileOrigin =
        readSelectionOrigin()
            ?: entries[pinned.ref]?.origin
            ?: if (store.hasImportedId(pinned.ref.id)) ProfileOrigin.IMPORTED else ProfileOrigin.BUNDLED

    /** The current bundled asset for a pinned profile's id when it is not the pinned revision itself. */
    private fun currentBundledAsset(pinned: ProfileSelection.Pinned): StoredProfile? =
        entries.values
            .singleOrNull { it.origin == ProfileOrigin.BUNDLED && !it.rollbackOnly && it.ref.id == pinned.ref.id }
            ?.takeIf { it.ref != pinned.ref }

    /**
     * The current bundled revision of a pinned profile whose pinned revision this release retired.
     *
     * A bundled revision is the SHA-256 of its YAML, so a release that edits a bundled profile mints a
     * new revision and ships without the old one. The administrator pinned the *profile*; the retired
     * revision is not something they could have kept. Only a pin of bundled origin qualifies, and the
     * current asset for its id must differ from the pin: a pin whose revision is still the shipped
     * asset is left alone, while a pin that now resolves only through a retained rollback snapshot, or
     * not at all, follows the asset. Retained snapshots of older revisions are never candidates. The
     * current asset is withheld while it is the recorded rejected successor: the last APPLYING rollback
     * found it unhealthy, or the administrator explicitly selected a retained revision instead of it.
     * A newer asset is offered as soon as it ships and passes the same eligibility checks as a pin.
     * [select] rewrites the hold with every explicit choice, and a re-pin to a newer asset clears it.
     */
    private fun retiredBundledSuccessor(pinned: ProfileSelection.Pinned): StoredProfile? {
        if (pinnedOrigin(pinned) != ProfileOrigin.BUNDLED) return null
        return currentBundledAsset(pinned)?.takeIf {
            it.ref != readRejectedSuccessor() && resolveSelection(ProfileSelection.Pinned(it.ref)).entry != null
        }
    }

    /**
     * The warning that explains why a pinned profile is not following its current asset: either that
     * asset was rolled back as unhealthy, or the administrator explicitly selected the retained revision.
     */
    private fun rejectedSuccessorIssue(pinned: ProfileSelection.Pinned): ProfileIssue? {
        val current = currentBundledAsset(pinned)?.takeIf { it.ref == readRejectedSuccessor() } ?: return null
        return ProfileIssue(
            ProfileIssueSeverity.WARNING,
            "selection",
            "Pinned profile '${pinned.ref.id}' is held at revision ${pinned.ref.revision.take(12)}; " +
                "the current bundled revision ${current.ref.revision.take(12)} is not applied automatically. Select it to adopt it.",
            ProfilePresentation(
                "pinned-successor-held",
                mapOf(
                    "id" to pinned.ref.id,
                    "retired_revision" to pinned.ref.revision.take(12),
                    "current_revision" to current.ref.revision.take(12),
                ),
            ),
        )
    }

    /**
     * The current bundled asset a selection is deliberately held away from.
     *
     * A retained rollback snapshot is only ever the selection because somebody put the panel there: the
     * administrator chose that revision, or an activation of the current asset failed and the panel was
     * rolled back onto it. Either way the re-pin path must not move it forward again until a newer
     * revision ships. Deriving the hold from the selection, rather than recording it at each site that
     * causes one, is what keeps it correct through rollback, abort and staged-activation recovery.
     */
    private fun holdFor(selection: ProfileSelection): StoredProfile? {
        val pinned = selection as? ProfileSelection.Pinned ?: return null
        val entry = entries[pinned.ref] ?: return null
        if (entry.origin != ProfileOrigin.BUNDLED || !entry.rollbackOnly) return null
        return currentBundledAsset(pinned)
    }

    /**
     * One selection's complete persisted identity: the selection, the origin that decides whether it may
     * follow a bundled successor, and the asset it is held away from. Every write of the selection writes
     * all three together, so no path can leave one of them describing a selection that is no longer there.
     */
    private fun selectionState(selection: ProfileSelection): Array<Pair<String, Any?>> = arrayOf(
        KEY_SELECTION to encode(selection),
        KEY_SELECTION_ORIGIN to encodeOrigin(originOf(selection)),
        KEY_REJECTED_SUCCESSOR to holdFor(selection)?.let { encode(ProfileSelection.Pinned(it.ref)) },
    )

    private fun repinIssue(retired: ProfileSelection.Pinned, successor: StoredProfile) = ProfileIssue(
        ProfileIssueSeverity.WARNING,
        "selection",
        "Pinned profile '${retired.ref.id}' revision ${retired.ref.revision.take(12)} is not included in this version of Panel Assistant; " +
            "its replacement is bundled revision ${successor.ref.revision.take(12)}.",
        ProfilePresentation(
            "pinned-revision-retired",
            mapOf(
                "id" to retired.ref.id,
                "retired_revision" to retired.ref.revision.take(12),
                "current_revision" to successor.ref.revision.take(12),
            ),
        ),
    )

    /**
     * Re-pins an active or rolled-back selection to the bundled successor through the same health gate
     * as an automatic bundled revision change. The rollback target is the retired revision itself when
     * its rollback snapshot survived, otherwise the first of last known good, automatic matching and
     * the bundled generic profile that does not resolve to the successor; last known good is left for
     * [markActivationHealthy] to prove.
     */
    private fun repinRetiredBundled(
        retired: ProfileSelection.Pinned,
        successor: StoredProfile,
        state: ProfileActivationState,
    ): ResolvedProfile {
        val target = ProfileSelection.Pinned(successor.ref)
        val issue = repinIssue(retired, successor)
        val rollback = compatibleRollbackTarget(retired, excluding = successor.ref)
        val generation = maxOf(state.generation, preferences.getLong(KEY_GENERATION, 0L)) + 1
        val persisted = preferences.put(
            *selectionState(target),
            KEY_PHASE to ProfileActivationPhase.APPLYING.name,
            KEY_GENERATION to generation,
            KEY_PREVIOUS to encode(rollback),
            KEY_DESIRED to encode(target),
            KEY_MESSAGE to "Applying the current bundled revision of the pinned profile.",
            KEY_PRESENTATION_CODE to "activation-applying-bundled-revision",
            KEY_CATALOG_REVISION to catalogRevision() + 1,
        )
        return if (persisted) {
            resolved(target, generation, listOf(issue))
        } else {
            // Nothing recorded that this successor is being tried, so nothing would roll it back if it
            // failed. Keep running what the panel already had and retry the re-pin after a restart.
            resolved(
                rollback,
                null,
                listOf(
                    issue,
                    ProfileIssue(
                        ProfileIssueSeverity.ERROR,
                        "activation",
                        "Could not persist the re-pinned bundled revision; kept ${describe(rollback)} for this run and will retry after restart.",
                        rollbackPresentation("repin-persist-failed", rollback),
                    ),
                ),
            )
        }
    }

    /**
     * The first rollback candidate that resolves to a revision other than [excluding]: the preferred
     * selection, then last known good, then automatic matching, then an explicit pin of the bundled
     * generic profile. Automatic matching is judged by what it resolves to, so hardware that would match
     * the excluded revision again cannot use it as a way back to that revision.
     */
    private fun compatibleRollbackTarget(
        preferred: ProfileSelection?,
        excluding: ProfileRef? = null,
    ): ProfileSelection {
        val generic = bundledFallback().entry?.let { ProfileSelection.Pinned(it.ref) }
        val candidates = listOfNotNull(preferred, readLastKnownGood(), ProfileSelection.Auto, generic).distinct()
        return candidates.firstOrNull { candidate ->
            val resolvedRef = resolveSelection(candidate).entry?.ref
            resolvedRef != null && resolvedRef != excluding
        } ?: ProfileSelection.Auto
    }

    private fun describe(selection: ProfileSelection): String = when (selection) {
        ProfileSelection.Auto -> "automatic matching"
        is ProfileSelection.Pinned -> "${selection.ref.id}@${selection.ref.revision.take(12)}"
    }

    private fun rollbackPresentation(code: String, selection: ProfileSelection): ProfilePresentation = when (selection) {
        ProfileSelection.Auto -> ProfilePresentation("$code-auto")
        is ProfileSelection.Pinned -> ProfilePresentation(
            "$code-pinned",
            mapOf("id" to selection.ref.id, "revision" to selection.ref.revision.take(12)),
        )
    }

    private fun presentationState(presentation: ProfilePresentation?): Array<Pair<String, Any?>> = arrayOf(
        KEY_PRESENTATION_CODE to presentation?.code,
        KEY_PRESENTATION_PARAM_ID to presentation?.params?.get("id"),
        KEY_PRESENTATION_PARAM_REVISION to presentation?.params?.get("revision"),
    )

    /** The rollback transition is one atomic preference commit; callers retain recovery policy and diagnostics. */
    private fun persistRollback(
        rollback: ProfileSelection,
        message: String,
        presentation: ProfilePresentation?,
        lastKnownGood: LastKnownGoodRollbackMutation = LastKnownGoodRollbackMutation.Preserve,
    ): Boolean {
        val values = mutableListOf<Pair<String, Any?>>(
            *selectionState(rollback),
            KEY_PHASE to ProfileActivationPhase.ROLLED_BACK.name,
            KEY_PREVIOUS to null,
            KEY_DESIRED to null,
            KEY_MESSAGE to message,
            *presentationState(presentation),
        )
        if (lastKnownGood is LastKnownGoodRollbackMutation.Set) {
            values += KEY_LAST_KNOWN_GOOD to lastKnownGood.selection?.let(::encode)
        }
        values += KEY_CATALOG_REVISION to catalogRevision() + 1
        return preferences.put(*values.toTypedArray())
    }

    private sealed class LastKnownGoodRollbackMutation {
        data object Preserve : LastKnownGoodRollbackMutation()
        data class Set(val selection: ProfileSelection?) : LastKnownGoodRollbackMutation()
    }

    private fun summary(entry: StoredProfile, active: Boolean, selected: Boolean): ProfileSummary {
        val matchedRule = entry.document?.matchedRule(facts)
        return ProfileSummary(
            ref = entry.ref,
            displayName = entry.document?.displayName ?: entry.ref.id,
            origin = entry.origin,
            schema = entry.document?.schema ?: 0,
            minCoreVersion = entry.document?.requires?.minCoreVersion,
            matchesThisDevice = matchedRule != null,
            active = active,
            selected = selected,
            risks = entry.document?.let { document ->
                ProfileValidator.risks(document, entry.origin == ProfileOrigin.IMPORTED && entries.values.any { it.origin == ProfileOrigin.BUNDLED && it.ref.id == entry.ref.id })
            }.orEmpty(),
            contentVersion = entry.document?.version.orEmpty(),
            author = entry.document?.metadata?.author,
            maturity = entry.document?.metadata?.maturity ?: ProfileMaturity.DRAFT,
            trustedProvenance = entry.origin == ProfileOrigin.BUNDLED,
            compatible = entry.compatible,
            issues = entry.issues,
            soc = entry.document?.soc,
            links = entry.document?.takeIf { entry.compatible }?.let { document ->
                buildList {
                    document.metadata.source?.let { add(ProfileLink("Panel details", it)) }
                    addAll(document.metadata.links)
                }.distinctBy { it.url }
            }.orEmpty(),
            importedAtEpochMs = entry.importedAtEpochMs.takeIf { entry.origin == ProfileOrigin.IMPORTED },
            effectiveConfiguration = entry.document?.takeIf { entry.compatible }?.let {
                ProfileEffectiveConfiguration.of(it, entry.origin)
            },
            matchedRule = matchedRule,
        )
    }

    private fun statusLocked(): ProfileStatus {
        val activation = readActivation()
        val selection = readSelection()
        val activeSelection = if (activation.phase == ProfileActivationPhase.PENDING) activation.previous ?: ProfileSelection.Auto else selection
        val automatic = autoResolve()
        fun resolveStatusSelection(selection: ProfileSelection) =
            if (selection == ProfileSelection.Auto) automatic else resolveSelection(selection)
        val resolution = resolveStatusSelection(activeSelection).withFallback()
        val activeEntry = resolution.entry
        val requestedRef = resolveStatusSelection(selection).entry?.ref
        val active = activeEntry?.let { summary(it, active = true, selected = it.ref == requestedRef) }
            ?: emergencySummary(active = true)
        return ProfileStatus(
            catalogRevision = catalogRevision(),
            selection = selection,
            active = active,
            activation = activation,
            issues = catalogIssues + resolution.issues,
            lastKnownGood = readLastKnownGood(),
            automaticRef = automatic.entry?.ref,
        )
    }

    private fun diffFromActive(candidate: ProfileDocument): List<ProfileDiff> {
        val activeDocument = statusLocked().active?.ref?.let { entries[it]?.document } ?: return emptyList()
        val before = flatten(activeDocument.toYamlMap())
        val after = flatten(candidate.toYamlMap())
        return (before.keys + after.keys).toSortedSet().mapNotNull { path ->
            if (before[path] == after[path]) null else ProfileDiff(path, before[path], after[path])
        }.take(MAX_DIFFS)
    }

    private fun flatten(value: Any?, path: String = "", output: MutableMap<String, String?> = linkedMapOf()): Map<String, String?> {
        when (value) {
            is Map<*, *> -> value.forEach { (key, child) -> flatten(child, if (path.isEmpty()) key.toString() else "$path.$key", output) }
            is List<*> -> value.forEachIndexed { index, child -> flatten(child, "$path[$index]", output) }
            else -> output[path] = value?.toString()
        }
        return output
    }

    private fun referencedRevisions(includeStartup: Boolean = true): Set<ProfileRef> = buildSet {
        val activation = readActivation()
        listOfNotNull(readSelection(), activation.previous, activation.desired, readLastKnownGood())
            .filterIsInstance<ProfileSelection.Pinned>().mapTo(this) { it.ref }
        readActiveRef()?.let(::add)
        if (includeStartup) resolvedStartupRef?.let(::add)
    }

    private fun reload(incoming: ProfileRef? = null) {
        val receipt = readManagedReceipt()
        val candidate = receipt?.ref
        val reclaimable = when {
            candidate == null || receipt.supersededImports == null -> emptySet()
            receipt.state in setOf("rejected", "rolled_back") -> setOf(candidate)
            receipt.state == "preparing" && incoming != candidate -> setOf(candidate)
            else -> receipt.supersededImports.mapTo(mutableSetOf()) { ProfileRef(candidate.id, it) }
        }
        // While both generations occupy disk, only an eligible same-ID file may yield its
        // place in the bounded catalogue. Other profiles remain visible to inventory and backup.
        catalog.reload(reclaimable, incoming) { referencedRevisions() }
    }

    private fun supersededImports(incoming: ProfileRef): List<File> {
        val keep = referencedRevisions() + incoming
        return store.importedFiles().asSequence().filter { file ->
            store.expectedRef(file)?.let { it.id == incoming.id && it !in keep } == true
        }.take(ProfileMetadata.MAX_IMPORTED_REVISIONS_PER_ID).toList()
    }

    private fun readManagedReceipt() = preferences.getString(KEY_MANAGED, "").takeIf { it.isNotEmpty() }
        ?.let { ManagedProfileReceipt.parse(it) }

    /** Resolve any managed claim before acknowledging local ownership, including identical bytes already on disk. */
    private fun settleBeforeLocalImport(refs: Collection<ProfileRef>, retainedPin: ProfileRef? = null): Boolean {
        val receipt = readManagedReceipt() ?: return true
        val incoming = receipt.ref ?: return true
        val superseded = receipt.supersededImports ?: return true
        val affected = refs.any { ref ->
            ref.id == incoming.id && when (receipt.state) {
                "applied" -> ref.revision in superseded
                "pending", "applying" -> ref == incoming || ref.revision in superseded
                "preparing", "rejected", "rolled_back" -> ref == incoming
                else -> false
            }
        }
        if (!affected) return true
        val settled = reconcileManagedStatus(retryCleanup = true, retainedPin = retainedPin)
        return settled.error == null && settled.receipt?.supersededImports == null
    }

    private fun settleManagedImport(receipt: ManagedProfileReceipt?, retainedPin: ProfileRef? = null): ManagedProfileResult {
        val prior = receipt?.supersededImports
        val incoming = receipt?.ref
        if (prior == null || incoming == null) return ManagedProfileResult(statusLocked(), receipt)
        if (receipt.state !in setOf("applied", "rejected", "rolled_back")) return ManagedProfileResult(statusLocked(), receipt)
        val candidates = if (receipt.state == "applied") prior.map { ProfileRef(incoming.id, it) } else listOf(incoming)
        val adopted = retainedPin?.takeIf { it in candidates }
        if (adopted != null && !store.confirmImported(adopted)) {
            return ManagedProfileResult(statusLocked(), receipt, "managed-import-busy")
        }
        if (receipt.state in setOf("rejected", "rolled_back") && adopted != incoming &&
            incoming == resolvedStartupRef && incoming !in referencedRevisions(includeStartup = false)) {
            // Only the running process still holds this revision. Retry after its next startup.
            return ManagedProfileResult(statusLocked(), receipt, "managed-import-busy")
        }
        val discard = candidates - referencedRevisions() - listOfNotNull(adopted)
        // A receipt survives a process interruption or failed unlink. Reserve the change before
        // deleting and clear ownership only once every eligible directory entry is durable.
        if (discard.isNotEmpty()) {
            if (!bumpCatalogRevision()) return ManagedProfileResult(statusLocked(), receipt, "managed-import-busy")
            val removed = discard.all(store::removeImportedIfPresent)
            if (catalog.fullyHydrated) reload(adopted)
            if (!removed) return ManagedProfileResult(statusLocked(), receipt, "managed-import-busy")
        }
        val settled = receipt.copy(supersededImports = null)
        val saved = if (adopted == null) {
            preferences.put(KEY_MANAGED to settled.stored())
        } else {
            // Managed writes can temporarily exceed the ordinary import limits until housekeeping succeeds.
            val files = store.importedFiles()
            if (files.size > ProfileMetadata.MAX_IMPORTED_REVISIONS ||
                files.count { it.parentFile?.name == adopted.id } > ProfileMetadata.MAX_IMPORTED_REVISIONS_PER_ID ||
                files.sumOf { it.length().coerceAtMost(ProfileMetadata.MAX_IMPORTED_BYTES + 1L) } > ProfileMetadata.MAX_IMPORTED_BYTES) {
                return ManagedProfileResult(statusLocked(), receipt, "managed-import-busy")
            }
            preferences.put(KEY_MANAGED to settled.stored(), KEY_CATALOG_REVISION to catalogRevision() + 1)
        }
        if (!saved) return ManagedProfileResult(statusLocked(), receipt, "receipt-persist-failed")
        if (adopted != null) reload(adopted)
        return ManagedProfileResult(statusLocked(), settled)
    }

    private fun ensureHydrated() {
        if (!catalog.fullyHydrated) reload()
    }

    private fun emergencySummary(active: Boolean) = ProfileSummary(
        ref = EMERGENCY_PROFILE_REF,
        displayName = EmergencyDeviceProfile.displayName,
        origin = ProfileOrigin.BUNDLED,
        schema = 0,
        minCoreVersion = null,
        matchesThisDevice = true,
        active = active,
        selected = true,
        risks = emptySet(),
        contentVersion = EMERGENCY_PROFILE_VERSION,
        maturity = ProfileMaturity.DRAFT,
        trustedProvenance = false,
    )

    /**
     * A stock profile that pins its relay count (such as NSPanel Pro Gen2 or Smatek S9E) switches mains
     * relays that only its own board carries; on other hardware the same relay class holds placeholder
     * nodes or inverted relays. So it is never activated, pinned or restored on a device its match block
     * does not select — including a retained rollback snapshot of an older bundled revision whose current
     * shipped successor now pins its relays. Other stock profiles stay selectable on any device.
     */
    private fun stockRelayIdentityIssue(entry: StoredProfile, path: String): ProfileIssue? {
        if (entry.origin == ProfileOrigin.IMPORTED) return null
        val document = entry.document ?: return null
        val current = if (entry.rollbackOnly) currentBundledAsset(ProfileSelection.Pinned(entry.ref))?.document else null
        val entryPinned = document.hardware.relayCount != null || document.hardware.relayGpioControl.isNotEmpty()
        val currentPinned = current != null && (current.hardware.relayCount != null || current.hardware.relayGpioControl.isNotEmpty())
        if (!entryPinned && !currentPinned) return null
        val matches = (!entryPinned || document.matches(facts)) && (!currentPinned || current.matches(facts))
        return if (matches) null else activationDeviceMismatch(path)
    }

    private fun activationDeviceMismatch(path: String): ProfileIssue = profileIssue(
        ProfileIssueSeverity.ERROR,
        path,
        "This profile's match rules do not fit this panel, so the panel cannot use it. Choose another profile, or correct the rules in a custom one.",
        "activation-device-mismatch",
    )

    private fun activationIssues(entry: StoredProfile): List<ProfileIssue> {
        if (entry.origin != ProfileOrigin.IMPORTED) return listOfNotNull(stockRelayIdentityIssue(entry, "selection.match"))
        val document = entry.document ?: return emptyList()
        if (!document.matches(facts)) {
            return listOf(activationDeviceMismatch("selection.match"))
        }
        return document.input.evdevButtons.mapIndexedNotNull { index, button ->
            if (button.grab && evdevInspector.isTouchscreen(button.node) == true) {
                ProfileIssue(
                    ProfileIssueSeverity.ERROR,
                    "input.evdev_buttons[$index].grab",
                    "This button reads an input device that looks like the touchscreen, and grab: true could stop touch working. Set grab to false, or use the button's own input device.",
                    ProfilePresentation("activation-touchscreen-grab-forbidden"),
                )
            } else {
                null
            }
        }
    }

    private fun writeRollbackSnapshot(ref: ProfileRef): Boolean {
        val entry = entries[ref] ?: return false
        // Imported revisions already have durable immutable storage and must retain their untrusted
        // origin on reload. Only bundled assets need a private snapshot before an app update removes them.
        if (entry.origin == ProfileOrigin.IMPORTED) return true
        return store.writeRollback(ref, entry.rawYaml)
    }

    private fun pruneRollbackSnapshots(activeRef: ProfileRef) {
        val state = readActivation()
        val keep = listOfNotNull(
            activeRef,
            readActiveRef(),
            (readLastKnownGood() as? ProfileSelection.Pinned)?.ref,
            (state.previous as? ProfileSelection.Pinned)?.ref,
            (state.desired as? ProfileSelection.Pinned)?.ref,
        ).toSet()
        store.rollbackFiles().forEach { file ->
            if (store.expectedRef(file) !in keep) store.deleteImmutable(file)
        }
    }

    private fun readSelection(): ProfileSelection = decode(preferences.getString(KEY_SELECTION, AUTO)) ?: ProfileSelection.Auto

    private fun readLastKnownGood(): ProfileSelection? = decode(preferences.getString(KEY_LAST_KNOWN_GOOD, ""))

    private fun readActiveRef(): ProfileRef? =
        (decode(preferences.getString(KEY_ACTIVE_REF, "")) as? ProfileSelection.Pinned)?.ref

    private fun readRejectedSuccessor(): ProfileRef? =
        (decode(preferences.getString(KEY_REJECTED_SUCCESSOR, "")) as? ProfileSelection.Pinned)?.ref

    private fun readSelectionOrigin(): ProfileOrigin? = when (preferences.getString(KEY_SELECTION_ORIGIN, "")) {
        ORIGIN_BUNDLED -> ProfileOrigin.BUNDLED
        ORIGIN_IMPORTED -> ProfileOrigin.IMPORTED
        else -> null
    }

    private fun originOf(selection: ProfileSelection): ProfileOrigin? =
        (selection as? ProfileSelection.Pinned)?.let { entries[it.ref]?.origin }

    private fun encodeOrigin(origin: ProfileOrigin?): String? = when (origin) {
        ProfileOrigin.BUNDLED -> ORIGIN_BUNDLED
        ProfileOrigin.IMPORTED -> ORIGIN_IMPORTED
        null -> null
    }

    private fun readActivation(): ProfileActivationState {
        val phase = runCatching { ProfileActivationPhase.valueOf(preferences.getString(KEY_PHASE, ProfileActivationPhase.ACTIVE.name)) }
            .getOrDefault(ProfileActivationPhase.ACTIVE)
        val message = preferences.getString(KEY_MESSAGE, "").ifBlank { null }
        val presentation = preferences.getString(KEY_PRESENTATION_CODE, "").ifBlank { null }
            ?.let { code ->
                val params = when {
                    code.endsWith("-pinned") -> mapOf(
                        "id" to preferences.getString(KEY_PRESENTATION_PARAM_ID, ""),
                        "revision" to preferences.getString(KEY_PRESENTATION_PARAM_REVISION, ""),
                    )
                    else -> emptyMap()
                }
                runCatching { ProfilePresentation(code, params) }.getOrNull()
            }
        return ProfileActivationState(
            phase = phase,
            generation = preferences.getLong(KEY_GENERATION, 0L),
            previous = decode(preferences.getString(KEY_PREVIOUS, "")),
            desired = decode(preferences.getString(KEY_DESIRED, "")),
            message = message,
            presentation = presentation.takeIf { message != null },
        )
    }

    private fun encode(selection: ProfileSelection): String = when (selection) {
        ProfileSelection.Auto -> AUTO
        is ProfileSelection.Pinned -> "${selection.ref.id}@${selection.ref.revision}"
    }

    private fun decode(encoded: String): ProfileSelection? {
        if (encoded == AUTO) return ProfileSelection.Auto
        val at = encoded.lastIndexOf('@')
        if (at <= 0) return null
        val id = encoded.substring(0, at)
        val revision = encoded.substring(at + 1)
        if (!isProfileId(id) || !isProfileRevision(revision)) return null
        return ProfileSelection.Pinned(ProfileRef(id, revision))
    }

    private fun catalogRevision() = preferences.getLong(KEY_CATALOG_REVISION, 0L)

    private fun bumpCatalogRevision(): Boolean = preferences.put(KEY_CATALOG_REVISION to catalogRevision() + 1)

    private fun staleCatalog() = rejected("catalog_revision", "This panel's profile information changed since it was last read, so this request changed nothing. Select Refresh, then try again.", "catalog-stale")

    private fun rejected(path: String, message: String, presentationCode: String) =
        rejected(path, message, ProfilePresentation(presentationCode))

    private fun rejected(path: String, message: String, presentation: ProfilePresentation) = ProfileMutation.Rejected(
        statusLocked(),
        listOf(ProfileIssue(ProfileIssueSeverity.ERROR, path, message, presentation)),
    )

    companion object {
        /**
         * A registry over this build's bundled catalogue alone: no stored revision, no snapshot and no
         * persisted selection. That is the catalogue of a successor that has not restored yet, so it plans
         * a restore exactly as that successor's first restore will plan it, and it writes nothing: the
         * store it names does not exist and its preferences live only in memory.
         */
        internal fun bundledOnly(context: Context): RuntimeProfileRegistry = RuntimeProfileRegistry(
            filesDir = File(context.applicationContext.cacheDir, "profile-restore-plan-${System.nanoTime()}"),
            preferences = TransientProfilePreferences(),
            bundledLoader = { bundledAssets(context) },
            facts = buildFacts(context),
            coreVersion = BuildConfig.VERSION_NAME,
            clock = System::currentTimeMillis,
        )

        private fun buildFacts(context: Context? = null): DeviceFacts {
            val model = Build.MODEL.orEmpty()
            val device = Build.DEVICE.orEmpty()
            val productVersion = SystemProps.get("ro.product.version")
            return DeviceFacts(
                model = model,
                device = device,
                productVersion = productVersion,
                buildDisplay = Build.DISPLAY.orEmpty(),
                lineageDevice = SystemProps.get("ro.lineage.device"),
                systemDevice = SystemProps.get("ro.product.system.device"),
                smatekShowNavigationBar = SystemProps.get("persist.smatek.show.navigationbar"),
                oemProductBrand = SystemProps.get("ro.oem.product.brand"),
                oemProductName = SystemProps.get("ro.oem.product.name"),
                buildType = Build.TYPE.orEmpty(),
                hardware = Build.HARDWARE.orEmpty(),
                board = Build.BOARD.orEmpty(),
                product = Build.PRODUCT.orEmpty(),
                px30EvbVariant = Px30EvbDisambiguator.fromContext(context, model, device, productVersion),
            )
        }

        private fun bundledNames(context: Context): List<String> =
            context.applicationContext.assets.list(BUNDLED_PROFILE_DIR).orEmpty()
                .filter { it.endsWith(".yaml") || it.endsWith(".yml") }
                .sorted()

        /** The bundled profiles' ids, which their file names carry (BundledProfileParityTest holds them equal). */
        internal fun bundledProfileIds(context: Context): List<String> =
            bundledNames(context).map { it.substringBeforeLast('.') }

        private fun bundledAssets(context: Context): Map<String, String> =
            bundledNames(context)
                .associateWith { name ->
                    context.applicationContext.assets.open("$BUNDLED_PROFILE_DIR/$name").bufferedReader().use { it.readText() }
                }

        private const val AUTO = "auto"
        private const val KEY_MANAGED = "managed_profile_receipt"
        private const val KEY_SELECTION = "selection"
        private const val KEY_PHASE = "activation_phase"
        private const val KEY_GENERATION = "activation_generation"
        private const val KEY_PREVIOUS = "activation_previous"
        private const val KEY_DESIRED = "activation_desired"
        private const val KEY_MESSAGE = "activation_message"
        private const val KEY_PRESENTATION_CODE = "activation_presentation_code"
        private const val KEY_PRESENTATION_PARAM_ID = "activation_presentation_param_id"
        private const val KEY_PRESENTATION_PARAM_REVISION = "activation_presentation_param_revision"
        private const val KEY_CATALOG_REVISION = "catalog_revision"
        private const val KEY_LAST_KNOWN_GOOD = "last_known_good"
        private const val KEY_ACTIVE_REF = "active_ref"
        private const val KEY_SELECTION_ORIGIN = "selection_origin"
        private const val KEY_REJECTED_SUCCESSOR = "rejected_successor"
        private const val ORIGIN_BUNDLED = "bundled"
        private const val ORIGIN_IMPORTED = "imported"
        private const val MAX_DIFFS = 256
    }
}

private data class IssuedPreviewToken(val value: String, val expiresAt: Long)

private class PreviewTokenStore(
    private val clock: () -> Long,
    private val random: SecureRandom = SecureRandom(),
) {
    private data class Entry(val hash: String, val expiresAt: Long)
    private val entries = linkedMapOf<String, Entry>()

    fun issue(hash: String): IssuedPreviewToken {
        purge()
        while (entries.size >= MAX_TOKENS) entries.remove(entries.keys.first())
        val bytes = ByteArray(24).also(random::nextBytes)
        val token = bytes.joinToString("") { "%02x".format(it) }
        val expires = clock() + TTL_MS
        entries[token] = Entry(hash, expires)
        return IssuedPreviewToken(token, expires)
    }

    fun consume(token: String, hash: String): Boolean {
        purge()
        val entry = entries.remove(token) ?: return false
        return entry.hash == hash && entry.expiresAt >= clock()
    }

    private fun purge() {
        val now = clock()
        entries.entries.removeAll { it.value.expiresAt < now }
    }

    private companion object {
        const val TTL_MS = 10 * 60 * 1000L
        const val MAX_TOKENS = 32
    }
}

internal interface ProfilePreferences {
    fun getString(key: String, default: String): String
    fun getLong(key: String, default: Long): Long
    /** Null values remove keys; all changes are committed atomically. */
    fun put(vararg values: Pair<String, Any?>): Boolean
}

/** Preferences that exist only for the life of one registry; see [RuntimeProfileRegistry.bundledOnly]. */
internal class TransientProfilePreferences : ProfilePreferences {
    private val values = HashMap<String, Any>()
    override fun getString(key: String, default: String): String = values[key] as? String ?: default
    override fun getLong(key: String, default: Long): Long = values[key] as? Long ?: default
    override fun put(vararg values: Pair<String, Any?>): Boolean {
        values.forEach { (key, value) -> if (value == null) this.values.remove(key) else this.values[key] = value }
        return true
    }
}

private class AndroidProfilePreferences(private val preferences: SharedPreferences) : ProfilePreferences {
    override fun getString(key: String, default: String): String = preferences.getString(key, default) ?: default
    override fun getLong(key: String, default: Long): Long = preferences.getLong(key, default)
    override fun put(vararg values: Pair<String, Any?>): Boolean {
        return preferences.commitWithDurableVisibility {
            values.forEach { (key, value) ->
                when (value) {
                    null -> remove(key)
                    is String -> putString(key, value)
                    is Long -> putLong(key, value)
                    else -> error("Unsupported preference value")
                }
            }
        }
    }
}
