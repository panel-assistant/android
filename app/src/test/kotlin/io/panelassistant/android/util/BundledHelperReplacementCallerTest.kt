package io.panelassistant.android.util

import io.panelassistant.android.util.BundledHelperShellFixtures.incumbentBuild
import io.panelassistant.android.util.BundledHelperShellFixtures.stagedBuild
import org.junit.Assert.assertEquals
import org.junit.Test

/** Exercises the mutation boundary ensureCurrent calls, without Android asset or su launch adapters. */
class BundledHelperReplacementCallerTest {
    private val identity = GuardDbMaintenanceProtocol.SelfIdentity(30, "e".repeat(64), incumbentBuild)
    private val record = requireNotNull(parseBundledLegacyTakeoverRecord(
        "OK LEGACYTAKEOVER 1 system ${"c".repeat(64)} 10 ${"d".repeat(64)} 20 644 " +
            "${"f".repeat(64)} $incumbentBuild ${identity.sha256} ${identity.bytes}",
    ))

    @Test fun `a running app helper stages and retires once then cleans stale custody`() {
        val calls = Calls()
        assertEquals(BundledHelperInstaller.Result.INSTALLED, calls.install())
        assertEquals(listOf("capability", "stage", "guarded", "cleanup"), calls.actions)
    }

    @Test fun `released and absent helpers use their own single install authority`() {
        for ((mode, authority) in listOf(
            BundledHelperReplacementMode.RELEASED_LEGACY_TAKEOVER to "legacy",
            BundledHelperReplacementMode.FRESH_INSTALL to "fresh",
        )) {
            val calls = Calls()
            assertEquals(BundledHelperInstaller.Result.INSTALLED, calls.install(mode = mode, self = null))
            assertEquals(listOf("stage", authority), calls.actions)
        }
    }

    @Test fun `a boot helper or changed serving build refuses before staging or retirement`() {
        for (self in listOf(null, identity.copy(buildId = "f".repeat(64)))) {
            val calls = Calls()
            assertEquals(BundledHelperInstaller.Result.REPROVISION_REQUIRED, calls.install(self = self))
            assertEquals(emptyList<String>(), calls.actions)
        }
    }

    @Test fun `the exact live takeover candidate may update across bundled builds`() {
        val calls = Calls()
        assertEquals(BundledHelperInstaller.Result.INSTALLED, calls.install(prior = record))
        assertEquals(listOf("capability", "stage", "guarded", "cleanup"), calls.actions)
        for (self in listOf(identity.copy(bytes = 31), identity.copy(sha256 = "0".repeat(64)))) {
            val refused = Calls()
            assertEquals(
                BundledHelperInstaller.Result.REPROVISION_REQUIRED,
                refused.install(self = self, prior = record),
            )
            assertEquals(emptyList<String>(), refused.actions)
        }
        val boot = Calls()
        assertEquals(
            BundledHelperInstaller.Result.REPROVISION_REQUIRED,
            boot.install(mode = BundledHelperReplacementMode.RELEASED_LEGACY_TAKEOVER, self = null, prior = record),
        )
        assertEquals(emptyList<String>(), boot.actions)
    }

    @Test fun `failed staging or unsettled retirement preserves takeover recovery custody`() {
        val unstaged = Calls(stageOk = false)
        assertEquals(BundledHelperInstaller.Result.FAILED, unstaged.install(prior = record))
        assertEquals(listOf("capability", "stage"), unstaged.actions)
        for (settlement in BundledHelperReplacementSettlement.entries.filter {
            it != BundledHelperReplacementSettlement.INSTALLED
        }) {
            val calls = Calls(settlement = settlement)
            assertEquals(
                when (settlement) {
                    BundledHelperReplacementSettlement.BLOCKED_ACTIVE -> BundledHelperInstaller.Result.BLOCKED_ACTIVE
                    BundledHelperReplacementSettlement.DEFERRED_LEGACY -> BundledHelperInstaller.Result.DEFERRED_LEGACY
                    BundledHelperReplacementSettlement.REPLACEMENT_CAPABILITY_UNKNOWN ->
                        BundledHelperInstaller.Result.REPLACEMENT_CAPABILITY_UNKNOWN
                    else -> BundledHelperInstaller.Result.FAILED
                },
                calls.install(prior = record),
            )
            assertEquals(listOf("capability", "stage", "guarded"), calls.actions)
        }
    }

    @Test fun `failed stale custody cleanup cannot report a completed update`() {
        val calls = Calls(cleanupOk = false)
        assertEquals(BundledHelperInstaller.Result.FAILED, calls.install(prior = record))
        assertEquals(listOf("capability", "stage", "guarded", "cleanup"), calls.actions)
    }

    @Test fun `legacy refusal and unconfirmed capability keep the helper serving without staging`() {
        for (reply in listOf("ERR ARGS retire", "OK GUARDRETIRE 1 APP_SAFE", "OK GUARDRETIRE 2 APP_PRESERVE")) {
            val legacy = Calls(capability = reply)
            assertEquals(BundledHelperInstaller.Result.DEFERRED_LEGACY, legacy.install())
            assertEquals(listOf("capability"), legacy.actions)
        }

        for (reply in listOf(null, "ERR HOLD replacement", "OK GUARDRETIRE 2 APP_SAFE")) {
            val unknown = Calls(capability = reply)
            assertEquals(BundledHelperInstaller.Result.REPLACEMENT_CAPABILITY_UNKNOWN, unknown.install())
            assertEquals(listOf("capability"), unknown.actions)
        }
    }

    private inner class Calls(
        val stageOk: Boolean = true,
        val settlement: BundledHelperReplacementSettlement = BundledHelperReplacementSettlement.INSTALLED,
        val cleanupOk: Boolean = true,
        val capability: String? = "OK GUARDRETIRE 3 APP_PRESERVE",
    ) {
        val actions = mutableListOf<String>()
        fun install(
            mode: BundledHelperReplacementMode = BundledHelperReplacementMode.GUARDED_RETIRE,
            self: GuardDbMaintenanceProtocol.SelfIdentity? = identity,
            prior: BundledLegacyTakeoverRecord? = null,
        ) = installBundledHelperReplacement(
            mode, stagedBuild, incumbentBuild, self, prior,
            stage = { actions += "stage"; stageOk },
            guarded = { prepare -> prepare() ?: run { actions += "guarded"; settlement } },
            legacy = { actions += "legacy"; true },
            fresh = { actions += "fresh"; true },
            cleanup = { actions += "cleanup"; cleanupOk },
            guardedCapability = {
                actions += "capability"
                GuardDbMaintenanceProtocol.parseAppRetireCapability(capability)
            },
        )
    }
}
