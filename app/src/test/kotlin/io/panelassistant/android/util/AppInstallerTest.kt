package io.panelassistant.android.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import io.panelassistant.android.device.WebViewPolicy
import io.panelassistant.android.device.profile.BundledProfileFixtures
import io.panelassistant.android.persistence.StateQuiescence
import io.panelassistant.android.panelassistant.PanelAssistantUpdatePolicy
import java.net.URL
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import io.panelassistant.android.dashboard.DatabaseCompatibilityDecision
import io.panelassistant.android.dashboard.DatabaseCompatibilityRefusal
import io.panelassistant.android.dashboard.RecoveryDatabaseKind
import io.panelassistant.android.dashboard.RecoveryDatabaseObservation

/**
 * [AppInstaller.httpsRedirect] — the download redirect gate: only ever follow a hop to an HTTPS
 * target, and resolve relative `Location` headers against the current URL. `java.net.URL` is a pure
 * JVM class, so this needs no device.
 */
class AppInstallerTest {
    private val boundary = DatabaseCompatibilityApkContract.Boundary(1, "ha-paneld.db", 11, 14)

    private fun selfInfo(
        signer: String? = AppInstaller.HA_PANELD.certSha256,
        contract: DatabaseCompatibilityApkContract.Parsed =
            DatabaseCompatibilityApkContract.Parsed.Valid(boundary),
    ) = AppInstaller.ApkInfo(
        pkg = AppInstaller.HA_PANELD.pkg,
        version = "candidate",
        signerSha256 = signer,
        databaseCompatibility = contract,
    )

    @Test fun panelAppLocalInstallWaitsForLivePanelAssistantPolicy() {
        val refusal = AppInstaller.localInstallCandidateRefusal(
            info = selfInfo(),
            runningPackage = AppInstaller.HA_PANELD.pkg,
        ) { null }
        assertEquals("Panel Assistant must be online with update policy", refusal)
    }

    @Test fun signedPanelCandidatesShareChannelRangeAndVersionAdmission() {
        val stable = PanelAssistantUpdatePolicy(1, 3, false)
        val prerelease = stable.copy(prerelease = true)
        fun refusal(version: String = "1.1.0", range: IntRange? = 3..3,
                    policy: PanelAssistantUpdatePolicy? = stable, code: Long = 110) =
            AppInstaller.localInstallCandidateRefusal(
                selfInfo().copy(version = version, versionCode = code, nativeProtocolRange = range),
                AppInstaller.HA_PANELD.pkg, policy, "1.0.0", 100,
            ) { null }
        assertNull(refusal())
        assertNull(refusal("1.1.0-rc1", policy = prerelease))
        assertNull(refusal("1.1.0-rc3.dev.1", policy = prerelease))
        assertNull(refusal("1.1.0", policy = prerelease))
        assertEquals("Panel Assistant must be online with update policy", refusal(policy = null))
        assertEquals("candidate Panel Assistant protocol metadata is missing or malformed", refusal(range = null))
        assertEquals("candidate cannot speak to the running Panel Assistant", refusal(range = 4..5))
        assertEquals("Panel Assistant update policy permits stable builds only", refusal("1.1.0-rc1"))
        assertEquals("panel-app downgrades are not permitted", refusal(code = 99))
        assertEquals("panel-app downgrades are not permitted", refusal(code = 0))
    }

    @Test fun buildNumberAloneOrdersPanelUpdatesWhateverTheVersionName() {
        val prerelease = PanelAssistantUpdatePolicy(1, 3, true)
        fun refusal(version: String, code: Long, installedVersion: String, installedCode: Long) =
            AppInstaller.localInstallCandidateRefusal(
                selfInfo().copy(version = version, versionCode = code, nativeProtocolRange = 3..3),
                AppInstaller.HA_PANELD.pkg, prerelease, installedVersion, installedCode,
            ) { null }
        // The 2026-10-11 fleet: vc1246 named 1.0.0-rc1 refused vc1391 renamed 1.0.0-preview1.
        assertNull(refusal("1.0.0-preview1", 1391, "1.0.0-rc1", 1246))
        assertNull(refusal("0.9.9", 1391, "1.0.0", 1246))
        assertEquals("panel-app downgrades are not permitted", refusal("1.0.1", 1245, "1.0.0-rc1", 1246))    }

    @Test fun localPanelCandidatePolicyAppliesToThisAppAndLeavesOtherAppsAlone() {
        val panel = selfInfo()
        assertEquals("candidate must have exactly the pinned panel-app signer",
            AppInstaller.localInstallCandidateRefusal(panel.copy(signerSha256s = setOf("untrusted")),
                AppInstaller.HA_PANELD.pkg, null) { null })
        assertEquals("Panel Assistant must be online with update policy",
            AppInstaller.localInstallCandidateRefusal(panel, AppInstaller.HA_PANELD.pkg, null) { null })
        val companion = panel.copy(pkg = AppInstaller.COMPANION_MINIMAL.pkg)
        assertNull(AppInstaller.localInstallCandidateRefusal(companion, AppInstaller.HA_PANELD.pkg, null) { null })
    }

    @Test fun malformedProtocolMetadataNeverManufacturesCompatibility() {
        assertEquals(1..3, AppInstaller.parseNativeProtocolMetadata("hapaneld-native:v1:1:3"))
        assertEquals(3..Int.MAX_VALUE, AppInstaller.parseNativeProtocolMetadata("hapaneld-native:v1:3:2147483647"))
        listOf(null, 3, "hapaneld-native:v1:0:3", "hapaneld-native:v1:4:3",
            "hapaneld-native:v1:3:2147483648", "hapaneld-native:v2:1:3", "hapaneld-native:v1:01:3")
            .forEach { assertNull("$it", AppInstaller.parseNativeProtocolMetadata(it)) }
    }

    @Test fun selfCandidateSignerIsAuthenticatedBeforeDatabaseMetadataIsTrusted() {
        var compatibilityConsulted = false

        val refusal = AppInstaller.selfReplacementRefusal(selfInfo(signer = "untrusted")) {
            compatibilityConsulted = true
            null
        }

        assertEquals("candidate must have exactly the pinned running-package signer", refusal)
        assertFalse("untrusted metadata must not reach the compatibility authority", compatibilityConsulted)
    }

    @Test fun selfCandidateWithPinnedAndExtraSignerRefusesBeforeCompatibilityAuthority() {
        var compatibilityConsulted = false
        val info = AppInstaller.ApkInfo(
            pkg = AppInstaller.HA_PANELD.pkg,
            version = "candidate",
            signerSha256 = AppInstaller.HA_PANELD.certSha256,
            databaseCompatibility = DatabaseCompatibilityApkContract.Parsed.Valid(boundary),
            signerSha256s = setOf(AppInstaller.HA_PANELD.certSha256, "unexpected-extra-signer"),
        )

        val refusal = AppInstaller.selfReplacementRefusal(info) {
            compatibilityConsulted = true
            null
        }

        assertEquals("candidate must have exactly the pinned running-package signer", refusal)
        assertFalse(compatibilityConsulted)
    }

    @Test fun missingOrMalformedCandidateBoundaryRefusesBeforeCompatibilityDecision() {
        listOf(
            DatabaseCompatibilityApkContract.Parsed.Missing,
            DatabaseCompatibilityApkContract.Parsed.Malformed("bad contract"),
        ).forEach { contract ->
            var compatibilityConsulted = false
            val refusal = AppInstaller.selfReplacementRefusal(selfInfo(contract = contract)) {
                compatibilityConsulted = true
                null
            }
            assertTrue(refusal?.isNotBlank() == true)
            assertFalse(compatibilityConsulted)
        }
    }

    @Test fun authenticatedExactBoundaryReachesCompatibilityAuthorityOnce() {
        val seen = mutableListOf<DatabaseCompatibilityApkContract.Boundary>()

        val refusal = AppInstaller.selfReplacementRefusal(selfInfo()) {
            seen += it
            "primary database is unreadable"
        }

        assertEquals(listOf(boundary), seen)
        assertEquals("primary database is unreadable", refusal)
    }

    @Test fun localAdmissionReobservesChangedDatabaseBeforeFirstMutation() {
        val events = mutableListOf<String>()
        val initial = AppInstaller.selfReplacementRefusal(selfInfo()) {
            events += "prepare-allow"
            null
        }
        assertNull(initial)

        val final = AppInstaller.localInstallCandidateRefusal(
            info = selfInfo().copy(version = "1.1.0", versionCode = 110, nativeProtocolRange = 3..3),
            runningPackage = AppInstaller.HA_PANELD.pkg,
            updatePolicy = PanelAssistantUpdatePolicy(1, 3, false),
            currentVersion = "1.0.0", currentCode = 100,
        ) {
            events += "install-reobserve-refuse"
            "database compatibility primary unreadable"
        }
        if (final == null) {
            events += "snapshot"
            events += "quiesce"
            events += "package-install"
        }

        assertEquals("database compatibility primary unreadable", final)
        assertEquals(listOf("prepare-allow", "install-reobserve-refuse"), events)
    }

    @Test fun uploadedOwnPackageMustCarryAndPassItsDatabaseContract() {
        // The Install-tab upload reaches this gate with the running package.
        val seen = mutableListOf<DatabaseCompatibilityApkContract.Boundary>()
        fun upload(contract: DatabaseCompatibilityApkContract.Parsed) =
            AppInstaller.localInstallCandidateRefusal(
                info = selfInfo(contract = contract)
                    .copy(version = "1.1.0", versionCode = 110, nativeProtocolRange = 3..3),
                runningPackage = AppInstaller.HA_PANELD.pkg,
                updatePolicy = PanelAssistantUpdatePolicy(1, 3, false),
                currentVersion = "1.0.0",
                currentCode = 100,
            ) {
                seen += it
                "database compatibility primary unreadable"
            }

        assertEquals(
            "candidate database compatibility metadata is missing",
            upload(DatabaseCompatibilityApkContract.Parsed.Missing),
        )
        assertEquals(emptyList<DatabaseCompatibilityApkContract.Boundary>(), seen)
        assertEquals(
            "database compatibility primary unreadable",
            upload(DatabaseCompatibilityApkContract.Parsed.Valid(boundary)),
        )
        assertEquals(listOf(boundary), seen)
    }

    @Test fun unpreparedLocalInstallRequiresReadableApkButStillAllowsReadableNonSelfPackage() {
        var compatibilityConsulted = false
        val unreadable = AppInstaller.localInstallCandidateRefusal(
            info = null,
            runningPackage = AppInstaller.HA_PANELD.pkg,
        ) {
            compatibilityConsulted = true
            null
        }
        val readableNonSelf = AppInstaller.localInstallCandidateRefusal(
            info = AppInstaller.ApkInfo(
                pkg = "example.curated.package",
                version = "candidate",
                signerSha256 = null,
                databaseCompatibility = DatabaseCompatibilityApkContract.Parsed.Missing,
            ),
            runningPackage = AppInstaller.HA_PANELD.pkg,
        ) {
            compatibilityConsulted = true
            null
        }

        assertEquals("candidate is not the running package", AppInstaller.selfReplacementRefusal(
            selfInfo().copy(pkg = "example.curated.package"),
        ) { compatibilityConsulted = true; null })
        assertEquals("unreadable candidate APK", unreadable)
        assertNull("a readable non-self upload retains its existing confirmation policy", readableNonSelf)
        assertFalse("non-self packages have no ha-paneld database contract to consult", compatibilityConsulted)
    }

    @Test fun onlyDirectOrExactValidatedRecoveryDecisionsAdmitSelfReplacement() {
        assertNull(AppInstaller.compatibilityDecisionRefusal(DatabaseCompatibilityDecision.Direct(14)))
        val recoveryFile = File.createTempFile("database-recovery-", ".premigrate").also { it.deleteOnExit() }
        assertNull(
            AppInstaller.compatibilityDecisionRefusal(
                DatabaseCompatibilityDecision.Recover(
                    RecoveryDatabaseObservation(
                        file = recoveryFile,
                        kind = RecoveryDatabaseKind.PREMIGRATE,
                        namedSchema = 14,
                        actualSchema = 14,
                        integrityValid = true,
                        regularFile = true,
                    ),
                ),
            ),
        )
        assertEquals(
            "installed package database is not proven present",
            AppInstaller.compatibilityDecisionRefusal(DatabaseCompatibilityDecision.Fresh),
        )
        assertEquals(
            "database compatibility primary unreadable",
            AppInstaller.compatibilityDecisionRefusal(
                DatabaseCompatibilityDecision.Refuse(DatabaseCompatibilityRefusal.PRIMARY_UNREADABLE),
            ),
        )
        assertEquals(
            "database compatibility primary missing not proven fresh",
            AppInstaller.compatibilityDecisionRefusal(
                DatabaseCompatibilityDecision.Refuse(
                    DatabaseCompatibilityRefusal.PRIMARY_MISSING_NOT_PROVEN_FRESH,
                ),
            ),
        )
    }

    @Test fun successfulSelfInstallKeepsStateQuiescedWhileFailedInstallReopensIt() {
        val successReopened = AtomicBoolean()
        val successful = StateQuiescence { successReopened.set(true) }
        AppInstaller.finishSelfReplaceQuiescence(successful, installSucceeded = true)
        assertFalse(successReopened.get())

        val failureReopened = AtomicBoolean()
        val failed = StateQuiescence { failureReopened.set(true) }
        AppInstaller.finishSelfReplaceQuiescence(failed, installSucceeded = false)
        assertTrue(failureReopened.get())
    }

    @Test fun anUnwritableConfigRevisionWarnsAndTheUpgradeContinues() {
        // The private revision is defense in depth, not a precondition — losing it must not strand
        // the panel on the old build, so quiescence still runs and its lease is still returned.
        val warnings = mutableListOf<String>()
        val lease = StateQuiescence { }

        val prepared = AppInstaller.prepareSelfReplace(
            snapshot = { false },
            quiesce = { lease },
            warn = warnings::add,
        )

        assertSame("the upgrade must continue into quiescence", lease, prepared)
        assertEquals(listOf(AppInstaller.SNAPSHOT_UNWRITABLE_WARNING), warnings)
    }

    @Test fun aWrittenConfigRevisionIsTakenBeforeStateIsQuiesced() {
        val order = mutableListOf<String>()
        val warnings = mutableListOf<String>()

        AppInstaller.prepareSelfReplace(
            snapshot = { order.add("snapshot"); true },
            quiesce = { order.add("quiesce"); StateQuiescence { } },
            warn = warnings::add,
        )

        assertEquals(listOf("snapshot", "quiesce"), order)
        assertTrue("a written revision must not warn", warnings.isEmpty())
    }

    @Test fun storageTooSmallForTheActualApkIsRefused() {
        assertEquals("a 100 MB APK cannot be staged in 50 MB", 0L, AppInstaller.downloadCeiling(100 * MIB, 50 * MIB))
        assertEquals("an undeclared length on a full filesystem is refused", 0L, AppInstaller.downloadCeiling(-1L, 0L))
    }

    @Test fun noFixedSurplusIsReservedAboveTheApkItself() {
        // 110 MB free for a 100 MB APK is viable, and was refused only by the retired 64 MB reserve.
        val ceiling = AppInstaller.downloadCeiling(100 * MIB, 110 * MIB)

        assertTrue("an otherwise viable update must be admitted", ceiling > 0L)
        assertTrue("the download must not be bounded below the APK itself", ceiling >= 100 * MIB)
    }

    private val github = URL("https://github.com/panel-assistant/android/releases/download/v1/app.apk")

    @Test fun followsAbsoluteHttpsRedirect() {
        val next = AppInstaller.httpsRedirect(github, "https://objects.githubusercontent.com/x/app.apk")
        assertEquals("https", next?.protocol)
        assertEquals("objects.githubusercontent.com", next?.host)
    }

    @Test fun refusesHttpsToHttpDowngrade() =
        assertNull("http redirect target must be refused", AppInstaller.httpsRedirect(github, "http://cdn.example/app.apk"))

    @Test fun resolvesRelativeRedirectAgainstBaseAndKeepsHttps() {
        // A relative Location inherits the (https) base scheme — previously URL("/path") threw and failed the download.
        val next = AppInstaller.httpsRedirect(github, "/redirected/app.apk")
        assertEquals("https", next?.protocol)
        assertEquals("github.com", next?.host)
        assertEquals("/redirected/app.apk", next?.path)
    }

    /** The scheme gate refuses before any socket is opened, so these are deterministic and offline.
     *  They pin that a refusal is reported as [AppInstaller.DownloadResult.Failed] rather than as a
     *  size or deadline outcome — the Install page words those three differently for the operator. */
    @Test fun refusesUnusableDownloadUrlsWithoutTouchingTheNetwork() {
        val destination = File.createTempFile("download-refusal-", ".apk").also { it.deleteOnExit() }

        assertEquals(
            AppInstaller.DownloadResult.Failed,
            AppInstaller.download("http://cdn.example/app.apk", destination, 1024L),
        )
        assertEquals(
            AppInstaller.DownloadResult.Failed,
            AppInstaller.download("ftp://cdn.example/app.apk", destination, 1024L),
        )
        assertEquals(
            AppInstaller.DownloadResult.Failed,
            AppInstaller.download("not a url at all", destination, 1024L),
        )
        assertEquals(0L, destination.length())
    }

    /** A size breach, a stall and everything else must stay distinguishable: the Install page turns
     *  these into three different sentences, and an operator who is not at the panel has nothing else
     *  to go on. Collapsing any two of them would leave the page telling them the wrong thing. */
    @Test fun classifiesDownloadFailuresByWhatTheOperatorMustDoNext() {
        assertEquals(
            AppInstaller.DownloadResult.TooLarge,
            AppInstaller.downloadFailure(ByteLimitExceeded(4L)),
        )
        assertEquals(
            AppInstaller.DownloadResult.TimedOut,
            AppInstaller.downloadFailure(java.net.SocketTimeoutException("read timed out")),
        )
        assertEquals(
            AppInstaller.DownloadResult.Failed,
            AppInstaller.downloadFailure(java.io.IOException("connection reset")),
        )
        assertEquals(AppInstaller.DownloadResult.DiskFull, AppInstaller.downloadFailure(failedWrite(DISK_FULL_ERRNO)))
        assertEquals(AppInstaller.DownloadResult.Failed, AppInstaller.downloadFailure(failedWrite(OTHER_ERRNO)))
    }

    /** A download whose owner cancelled before it began must not reach the network. This runs offline:
     *  opening a URL connection performs no I/O, and the abort is observed before the first request. */
    @Test fun downloadRefusesToStartWhenItsOwnerAlreadyCancelled() {
        val destination = File.createTempFile("download-cancelled-", ".apk").also { it.deleteOnExit() }
        val abort = DownloadAbort().apply { abort() }
        var requested = false
        var disconnected = false
        val connection = object : java.net.HttpURLConnection(java.net.URL("https://cdn.example/app.apk")) {
            override fun connect() = Unit
            override fun usingProxy() = false
            override fun disconnect() { disconnected = true }
            override fun getResponseCode(): Int {
                requested = true
                return 200
            }
        }

        assertEquals(
            AppInstaller.DownloadResult.Aborted,
AppInstaller.download("https://cdn.example/app.apk", destination, 1024L, abort) { connection },
        )
        // The outcome alone cannot prove this: a failed request would also be reported as aborted once
        // the owner has cancelled. What must hold is that no request was ever issued.
        assertFalse("a cancelled download must not issue a request at all", requested)
        assertTrue("the connection opened before the abort was seen must be closed", disconnected)
        assertEquals(0L, destination.length())
    }

    /** A server that sends `200` with the given body and declared length, for driving [AppInstaller.download]. */
    private fun answering(body: ByteArray, declaredLength: Long) =
        object : java.net.HttpURLConnection(java.net.URL("https://cdn.example/app.apk")) {
            override fun connect() = Unit
            override fun usingProxy() = false
            override fun disconnect() = Unit
            override fun getResponseCode() = 200
            override fun getContentLengthLong() = declaredLength
            override fun getInputStream() = ByteArrayInputStream(body)
        }

    @Test fun aBodyLargerThanTheCeilingIsTooLargeEvenWithoutADeclaredLength() {
        val destination = File.createTempFile("download-undeclared-", ".apk").also { it.deleteOnExit() }
        val connection = answering(ByteArray(10), declaredLength = -1L)

        assertEquals(
            AppInstaller.DownloadResult.TooLarge,
            AppInstaller.download("https://cdn.example/app.apk", destination, 4L) { connection },
        )
        assertEquals(0L, destination.length())
    }

    @Test fun anEmptyResponseIsAFailedDownloadNotAnApk() {
        val destination = File.createTempFile("download-empty-", ".apk").also { it.deleteOnExit() }
        val connection = answering(ByteArray(0), declaredLength = 0L)

        assertEquals(
            AppInstaller.DownloadResult.Failed,
            AppInstaller.download("https://cdn.example/app.apk", destination, 1024L) { connection },
        )
    }

    @Test fun refusesNonHttpScheme() {
        assertNull("file:// target must be refused", AppInstaller.httpsRedirect(github, "file:///etc/passwd"))
        assertNull("ftp:// target must be refused", AppInstaller.httpsRedirect(github, "ftp://host/app.apk"))
    }

    @Test fun hashesDownloadedBlobForExactReleasePins() {
        val file = File.createTempFile("installer-hash-", ".bin")
        try {
            file.writeText("ha-paneld")
            assertEquals("9e3e7fce3ad3280fc638bb3c9dd1b8a5ea8b84ecd716129b6ce18afd946e3309", AppInstaller.sha256(file))
        } finally {
            file.delete()
        }
    }

    @Test fun installRouteIsSelectedOnceInEstablishedPrecedenceOrder() {
        assertEquals(AppInstaller.InstallRoute.SU, AppInstaller.selectInstallRoute(hasSu = true, hasDaemon = true))
        assertEquals(AppInstaller.InstallRoute.SU, AppInstaller.selectInstallRoute(hasSu = true, hasDaemon = false))
        assertEquals(AppInstaller.InstallRoute.DAEMON, AppInstaller.selectInstallRoute(hasSu = false, hasDaemon = true))
        assertEquals(AppInstaller.InstallRoute.NONE, AppInstaller.selectInstallRoute(hasSu = false, hasDaemon = false))
        // The tap-confirmed route is the last resort, and only where the caller says it is the app's own update.
        assertEquals(AppInstaller.InstallRoute.SU, AppInstaller.selectInstallRoute(hasSu = true, hasDaemon = false, confirmedSelf = true))
        assertEquals(AppInstaller.InstallRoute.DAEMON, AppInstaller.selectInstallRoute(hasSu = false, hasDaemon = true, confirmedSelf = true))
        assertEquals(AppInstaller.InstallRoute.CONFIRMED, AppInstaller.selectInstallRoute(hasSu = false, hasDaemon = false, confirmedSelf = true))
    }

    @Suppress("DEPRECATION")
    @Test fun reviewedUploadsUseDirectRootOrRequireAPanelTapOutsideTheHelperPins() {
        val companion = AppInstaller.COMPANION_MINIMAL
        val self = "own.panel"
        fun route(pkg: String, signers: Set<String>, su: Boolean, helper: Boolean, tap: Boolean) =
            AppInstaller.reviewedUploadRoute(pkg, signers, self, su, helper) { tap }

        assertEquals(AppInstaller.InstallRoute.SU, route("other.app", emptySet(), true, true, false))
        assertEquals(AppInstaller.InstallRoute.CONFIRMED, route("other.app", emptySet(), false, true, true))
        assertEquals(AppInstaller.InstallRoute.NONE, route("other.app", emptySet(), false, true, false))
        assertEquals(AppInstaller.InstallRoute.NONE, route("other.app", emptySet(), false, false, true))
        assertEquals(AppInstaller.InstallRoute.DAEMON, route(companion.pkg, setOf(companion.certSha256), false, true, false))
        assertEquals(AppInstaller.InstallRoute.CONFIRMED, route(companion.pkg, setOf(companion.certSha256, "other"), false, true, true))
        assertEquals(AppInstaller.InstallRoute.DAEMON, route(self, emptySet(), false, true, false))
        assertEquals(AppInstaller.InstallRoute.CONFIRMED, route(self, emptySet(), false, false, true))
    }

    @Test fun anApkFilesSignerIsReadOnAndroidNineToTwelveThroughTheLegacySignatures() {
        val modern = android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
        val legacy = android.content.pm.PackageManager.GET_SIGNATURES
        assertEquals(legacy, AppInstaller.archiveSignatureFlags(27))
        assertEquals(modern or legacy, AppInstaller.archiveSignatureFlags(29))
        assertEquals(modern or legacy, AppInstaller.archiveSignatureFlags(32))
        assertEquals(modern, AppInstaller.archiveSignatureFlags(33))
        // Android 10 returns no modern signer list for a file; the legacy list must then be used.
        assertEquals(listOf("legacy"), AppInstaller.archiveSigners(null, arrayOf("legacy"))?.toList())
        assertEquals(listOf("legacy"), AppInstaller.archiveSigners(emptyArray(), arrayOf("legacy"))?.toList())
        assertEquals(listOf("modern"), AppInstaller.archiveSigners(arrayOf("modern"), arrayOf("legacy"))?.toList())
    }

    @Test fun packageManagerRejectionIsDurableWhileOtherOutputStaysRetryable() {
        // Only a known permanent rejection classifies the artifact itself as rejected.
        assertEquals(
            InstallOutcome.Rejected("install failed: Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]"),
            AppInstaller.installFailure("Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]"),
        )
        assertEquals(
            InstallOutcome.Retryable("install failed: helper installer unavailable"),
            AppInstaller.installFailure("helper installer unavailable"),
        )
        assertEquals(
            InstallOutcome.Retryable("install failed: "),
            AppInstaller.installFailure(""),
        )
    }

    @Test fun aFullDiskThatStopsStateBeingSavedIsReportedAsNoSpaceRatherThanAsStillSaving() {
        val full = AppInstaller.stateNotSaved("apk", io.panelassistant.android.storage.StorageDatabaseFailureKind.STORAGE_FULL)
        // Panel Assistant matches this wording up to the bracket as a definite failure.
        assertEquals("install failed: insufficient storage (no free space)", full.message)
        assertEquals(mapOf("component" to "apk", "install_reason" to "no_space"), full.presentation?.params)

        for (other in listOf(null, io.panelassistant.android.storage.StorageDatabaseFailureKind.BUSY)) {
            val waiting = AppInstaller.stateNotSaved("apk", other)
            assertEquals("install deferred: application state is still being saved", waiting.message)
            assertEquals("install-deferred-saving-state", waiting.presentation?.code)
        }
    }

    @Test fun mutablePackageManagerFailuresAndSuccessInDiagnosticTextAreRetryable() {
        val failures = listOf(
            "Failure [INSTALL_FAILED_INSUFFICIENT_STORAGE]",
            "Failure [INSTALL_FAILED_VERSION_DOWNGRADE]",
            "Failure [INSTALL_FAILED_INTERNAL_ERROR: Previous release named Success]",
        )
        for (reply in failures) {
            assertEquals(
                InstallOutcome.Retryable("install failed: $reply", noSpace = "STORAGE" in reply),
                AppInstaller.classifyPmInstallReply(reply),
            )
        }
    }

    @Test fun aMissingPackageManagerReplyDoesNotCertifyThatTheInstallFailed() {
        val uncertain = InstallOutcome.Retryable(
            "install outcome unknown: pm reply lost", mayHaveCommitted = true,
        )
        assertEquals(uncertain, AppInstaller.classifyPmInstallReply(null))
        assertEquals(uncertain, AppInstaller.classifyPmInstallReply(""))
        assertEquals(InstallOutcome.Succeeded, AppInstaller.classifyPmInstallReply("Success"))
        assertEquals(
            InstallOutcome.Rejected("install failed: Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]"),
            AppInstaller.classifyPmInstallReply("Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]"),
        )
    }

    @Test fun slowProgressCannotExtendTheWholeDownloadDeadline() {
        val remaining = ArrayDeque(listOf(10L, 0L))
        val output = ByteArrayOutputStream()

        val failure = runCatching {
            AppInstaller.copyBeforeDeadline(
                ByteArrayInputStream(byteArrayOf(1, 2, 3)),
                output,
                maxBytes = 10L,
                remainingMs = { remaining.removeFirstOrNull() ?: 0L },
            )
        }.exceptionOrNull()

        assertTrue(failure is java.net.SocketTimeoutException)
        assertEquals(0, output.size())
    }

    @Test fun genericLocalInstallEnforcesManagedWebViewSafetyBoundsAndPreservesOrdinaryApks() {
        val signer = InstallPins.WEBVIEW_CERT_SHA256_A
        val s9ePolicy = BundledProfileFixtures.profile("s9e").webViewPolicy
        val gen1Policy = BundledProfileFixtures.profile("nspanel-pro").webViewPolicy
        val tpa10Policy = BundledProfileFixtures.profile("tpa10").webViewPolicy
        val installed = WebViewObservation(
            profileId = "s9e",
            sdk = 30,
            abis = setOf("arm64-v8a", "armeabi-v7a", "armeabi"),
            processId = "p1",
            pid = 1,
            processStartedMs = 1L,
            providerPackage = AppInstaller.WEBVIEW_PKG,
            versionName = "138.0.7204.63",
            versionCode = 720406301L,
            signers = setOf(signer),
            installerPackage = null,
            playManaged = false,
            engineVersion = "138.0.7204.63",
            route = "su",
            boundPackage = AppInstaller.WEBVIEW_PKG,
        )
        fun candidate(
            pkg: String = AppInstaller.WEBVIEW_PKG,
            version: String = "150.0.7871.63",
            versionCode: Long = 787106301L,
            signers: Set<String> = setOf(signer),
            minSdk: Int? = 29,
            abis: Set<String> = setOf("arm64-v8a", "armeabi-v7a"),
        ) = AppInstaller.ApkInfo(
            pkg = pkg,
            version = version,
            signerSha256 = signers.firstOrNull(),
            databaseCompatibility = DatabaseCompatibilityApkContract.Parsed.Missing,
            signerSha256s = signers,
            versionCode = versionCode,
            minSdk = minSdk,
            abis = abis,
        )

        // Valid same-signer upgrade with complete ABIs is admitted.
        assertNull(
            AppInstaller.localInstallCandidateRefusal(
                info = candidate(),
                runningPackage = AppInstaller.HA_PANELD.pkg,
                webViewPolicy = s9ePolicy,
                currentWebViewPackage = { installed.providerPackage },
                observeWebView = { installed },
            ) { null },
        )
        // Unsafe WebView candidates are refused directly through localInstallCandidateRefusal.
        assertEquals(
            "WebView candidate ABIs do not cover the panel's required ABIs",
            AppInstaller.localInstallCandidateRefusal(
                info = candidate(abis = setOf("armeabi-v7a")),
                runningPackage = AppInstaller.HA_PANELD.pkg,
                webViewPolicy = s9ePolicy,
                currentWebViewPackage = { installed.providerPackage },
                observeWebView = { installed },
            ) { null },
        )
        assertEquals(
            "WebView candidate must be a strictly newer version than the installed provider",
            AppInstaller.localInstallCandidateRefusal(
                info = candidate(version = "107.0.5304.105", versionCode = 530410501L),
                runningPackage = AppInstaller.HA_PANELD.pkg,
                webViewPolicy = s9ePolicy,
                currentWebViewPackage = { installed.providerPackage },
                observeWebView = { installed },
            ) { null },
        )
        assertEquals(
            "WebView candidate must be a strictly newer version than the installed provider",
            AppInstaller.localInstallCandidateRefusal(
                info = candidate(version = "150.0.7871.63", versionCode = installed.versionCode!!),
                runningPackage = AppInstaller.HA_PANELD.pkg,
                webViewPolicy = s9ePolicy,
                currentWebViewPackage = { installed.providerPackage },
                observeWebView = { installed },
            ) { null },
        )
        assertEquals(
            "WebView candidate must be a strictly newer version than the installed provider",
            AppInstaller.localInstallCandidateRefusal(
                info = candidate(version = installed.engineVersion!!, versionCode = installed.versionCode + 1L),
                runningPackage = AppInstaller.HA_PANELD.pkg,
                webViewPolicy = s9ePolicy,
                currentWebViewPackage = { installed.providerPackage },
                observeWebView = { installed },
            ) { null },
        )

        fun webViewDecision(
            info: AppInstaller.ApkInfo,
            policy: WebViewPolicy,
            providerPackage: () -> String?,
            observe: () -> WebViewObservation?,
        ) = WebViewUpdate.evaluateGenericCandidate(
            GenericWebViewCandidate(info.pkg, info.version, info.versionCode, info.signerSha256s, info.minSdk, info.abis),
            policy, providerPackage, observe,
        )
        fun webViewRefusal(
            info: AppInstaller.ApkInfo,
            policy: WebViewPolicy,
            providerPackage: () -> String?,
            observe: () -> WebViewObservation?,
        ) = (webViewDecision(info, policy, providerPackage, observe) as? GenericWebViewDecision.Refused)?.refusal

        assertEquals(
            GenericWebViewDecision.AdmittedUpgrade,
            webViewDecision(candidate(), s9ePolicy, { installed.providerPackage }, { installed }),
        )

        // Same-signer candidate with incomplete ABIs (32-bit-only, 64-bit-only under dual-ABI policy, empty, or wrong arch) is refused.
        for ((policy, obs, abis) in listOf(
            Triple(s9ePolicy, installed, setOf("armeabi-v7a")),
            Triple(s9ePolicy, installed, setOf("arm64-v8a")),
            Triple(WebViewPolicy.EMPTY, installed, setOf("armeabi-v7a")),
            Triple(WebViewPolicy.EMPTY, installed, emptySet()),
            Triple(tpa10Policy, installed.copy(profileId = "tpa10", abis = setOf("armeabi-v7a", "armeabi")), setOf("arm64-v8a")),
        )) {
            val why = webViewRefusal(
                candidate(abis = abis), policy, { obs.providerPackage }, { obs },
            )
            assertEquals("unsupported_abi", why?.reason)
        }

        // Same-signer candidate with lower OR equal versionCode, engineVersion, or installed versionName is refused independently.
        assertEquals(
            "downgrade",
            webViewRefusal(
                candidate(version = "138.0.7204.63", versionCode = 720406300L),
                s9ePolicy, { installed.providerPackage }, { installed },
            )?.reason,
        )
        assertEquals(
            "downgrade",
            webViewRefusal(
                candidate(version = "131.0.6778.200", versionCode = 720406302L),
                s9ePolicy, { installed.providerPackage }, { installed },
            )?.reason,
        )
        assertEquals(
            "downgrade",
            webViewRefusal(
                candidate(version = "150.0.7871.63", versionCode = 720406301L),
                s9ePolicy, { installed.providerPackage }, { installed },
            )?.reason,
        )
        assertEquals(
            "downgrade",
            webViewRefusal(
                candidate(version = "138.0.7204.63", versionCode = 720406302L),
                s9ePolicy, { installed.providerPackage }, { installed.copy(versionName = null) },
            )?.reason,
        )
        assertEquals(
            "downgrade",
            webViewRefusal(
                candidate(version = "150.0.7871.63", versionCode = 787106302L),
                s9ePolicy, { installed.providerPackage },
                { installed.copy(versionName = "150.0.7871.63", versionCode = 787106301L, engineVersion = "138.0.7204.63") },
            )?.reason,
        )

        // Chromium ceiling, minSdk, Play ownership, unknown installer, signer mismatch, wrong provider, and missing observation refuse.
        assertEquals(
            "unsupported_sdk",
            webViewRefusal(
                candidate(version = "139.0.7258.0", versionCode = 725800001L, minSdk = 26),
                gen1Policy, { installed.providerPackage },
                { installed.copy(profileId = "nspanel-pro", sdk = 27, versionName = "107.0.5304.105", versionCode = 530410501L, engineVersion = "107.0.5304.105") },
            )?.reason,
        )
        assertEquals(
            "unsupported_sdk",
            webViewRefusal(
                candidate(minSdk = 31), s9ePolicy, { installed.providerPackage }, { installed },
            )?.reason,
        )
        assertEquals(
            "play_managed",
            webViewRefusal(
                candidate(), s9ePolicy, { installed.providerPackage }, { installed.copy(playManaged = true) },
            )?.reason,
        )
        assertEquals(
            "installer_unknown",
            webViewRefusal(
                candidate(), s9ePolicy, { installed.providerPackage }, { installed.copy(playManaged = null) },
            )?.reason,
        )
        assertEquals(
            "signer_mismatch",
            webViewRefusal(
                candidate(signers = setOf(InstallPins.WEBVIEW_CERT_SHA256_B)),
                s9ePolicy, { installed.providerPackage }, { installed },
            )?.reason,
        )
        assertEquals(
            "different_provider",
            webViewRefusal(
                candidate(pkg = "com.google.android.webview"),
                s9ePolicy, { "com.google.android.webview" },
                { installed.copy(providerPackage = "com.google.android.webview", boundPackage = "com.google.android.webview") },
            )?.reason,
        )
        assertEquals(
            "provider_unknown",
            webViewRefusal(
                candidate(), s9ePolicy, { null }, { null },
            )?.reason,
        )
        // Positive live-provider classification for a non-AOSP provider under EMPTY policy is retained
        // when full observation is missing or disagrees with the live provider.
        assertEquals(
            "provider_unknown",
            webViewRefusal(
                candidate(pkg = "com.google.android.webview"),
                WebViewPolicy.EMPTY, { "com.google.android.webview" }, { null },
            )?.reason,
        )
        assertEquals(
            "different_provider",
            webViewRefusal(
                candidate(pkg = "com.google.android.webview"),
                WebViewPolicy.EMPTY, { "com.google.android.webview" },
                { installed.copy(providerPackage = AppInstaller.WEBVIEW_PKG, boundPackage = AppInstaller.WEBVIEW_PKG) },
            )?.reason,
        )
        assertEquals(
            "version_unknown",
            webViewRefusal(
                candidate(version = "not-chromium"), s9ePolicy, { installed.providerPackage }, { installed },
            )?.reason,
        )

        // Ordinary non-WebView APKs skip WebView observation and retain downgrade-capable pm install flags.
        var observedCount = 0
        val ordinaryInfo = candidate(pkg = "org.example.ordinary", version = "1.0", versionCode = 1L, signers = emptySet(), minSdk = null, abis = emptySet())
        assertEquals(
            GenericWebViewDecision.NotWebView,
            webViewDecision(ordinaryInfo, s9ePolicy, { installed.providerPackage }, { observedCount++; installed }),
        )
        assertNull(
            AppInstaller.localInstallCandidateRefusal(
                info = ordinaryInfo,
                runningPackage = AppInstaller.HA_PANELD.pkg,
                webViewPolicy = s9ePolicy,
                currentWebViewPackage = { installed.providerPackage },
                observeWebView = { observedCount++; installed },
            ) { null },
        )
        assertEquals(0, observedCount)
        assertEquals("pm install -S 123 -r 2>&1", AppInstaller.pmInstallCommand(123L, upgradeOnly = true))
        assertEquals("pm install -S 123 -r -d 2>&1", AppInstaller.pmInstallCommand(123L, upgradeOnly = false))
    }

    @Test fun pmInstallCommandWrapsStrictUpgradeWitnessAndRejectsUnsafeInputs() {
        val witnessFile = File("/data/user/0/io.panelassistant.android/files/webview-install/witness.json")
        val payload = "{\"schema\":1,\"request_id\":\"req-1\"}"
        val wrapped = AppInstaller.pmInstallCommand(123L, upgradeOnly = true, witness = witnessFile to payload)
        assertTrue(wrapped.contains("trap '' PIPE HUP"))
        assertTrue(wrapped.contains("pm install -S 123 -r 2>&1"))
        assertTrue(wrapped.contains(witnessFile.path))
        assertTrue(wrapped.contains(payload))

        // Invalid path, traversal, non-witness filename, or single-quote payload never wraps into shell.
        assertEquals(
            "pm install -S 123 -r 2>&1",
            AppInstaller.pmInstallCommand(123L, upgradeOnly = true, witness = File("/tmp/not-witness.json") to payload),
        )
        assertEquals(
            "pm install -S 123 -r 2>&1",
            AppInstaller.pmInstallCommand(123L, upgradeOnly = true, witness = File("/tmp/../witness.json") to payload),
        )
        assertEquals(
            "pm install -S 123 -r 2>&1",
            AppInstaller.pmInstallCommand(123L, upgradeOnly = true, witness = witnessFile to "{'bad':1}"),
        )
        assertNull(WebViewOwnership.wrapPmInstallWithWitness("rm -rf /", witnessFile, payload))
    }

    private companion object {
        const val MIB = 1024L * 1024L
    }
}
