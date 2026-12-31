package io.panelassistant.android.http

import io.ktor.http.HttpMethod
import io.panelassistant.android.CommandOrigin
import io.panelassistant.android.Config
import io.panelassistant.android.DashboardEntityBackupState
import io.panelassistant.android.LiveSettingRequestOutcome
import io.panelassistant.android.ManageReply
import io.panelassistant.android.ManageRequest
import io.panelassistant.android.audio.MicrophonePresence
import io.panelassistant.android.commitHttpLiveSetting
import io.panelassistant.android.commitDashboardEntityLearningMode
import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.config.ConfigBundle
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.control.SystemController
import io.panelassistant.android.dashboardEntityLearningEnabled
import io.panelassistant.android.setAutoSleep
import io.panelassistant.android.haUrl
import io.panelassistant.android.platform.ActivityRef
import io.panelassistant.android.platform.SystemEnv
import io.panelassistant.android.util.ConfigUpgradeBackup
import io.panelassistant.android.util.RendererPreparationCoordinator
import io.panelassistant.android.util.RendererPreparationState
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.testsupport.scratchDirectory
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/**
 * One panel's settings store, taken through the real upgrade, import, revision restore and full restore.
 * A store is written as rows of `[key, type, value]`, as the panel database holds them. A panel always has
 * its id and name, which would otherwise come from Android.
 */
internal class StoredSettingsPanel(rows: List<String> = emptyList()) : AutoCloseable {
    private val preferences = fakePreferences(IDENTITY + rows.associate(::parseRow))
    private val directory = scratchDirectory("stored-settings").toFile()
    private val revisions = RevisionStore(directory)
    val config = Config(preferences.instance)

    private val values = ConfigValueProjection(
        config = config,
        configLiveValues = { emptyMap() },
        renderedLiveValues = { error("No page render") },
        pendingLiveSettings = { emptyMap() },
        stalledLiveSettings = { emptySet() },
        proximityJson = { error("No page render") },
        powerSafetyJson = { error("No page render") },
        haAreaCatalogJson = { error("No page render") },
    )
    private val transaction = AcceptedConfigTransaction(
        config = config,
        revisions = revisions,
        rendererPreparation = RendererPreparationCoordinator(
            builtinPackage = "builtin",
            state = { RendererPreparationState(config.dashboardPackage, config.haUrl, config.rendererLaunchPending) },
            borrow = { null },
            persist = { error("No Companion login to borrow") },
            completeLaunch = config::completeRendererLaunch,
        ),
        system = SystemController(object : SystemEnv {
            override val ownPackage = "io.panelassistant.android"
            override fun isInstalled(pkg: String) = false
            override fun launchComponent(pkg: String): String? = null
            override fun homeActivities(): List<ActivityRef> = emptyList()
            override fun defaultHome(): ActivityRef? = null
            override fun directStart(component: String) = false
        }),
        values = values,
        applySetting = ::applyLive,
        onEntityTargetChanged = {},
        setEntityLearningEnabled = { on ->
            config.commitDashboardEntityLearningMode(on, clearApplied = !on || !config.dashboardEntityLearningEnabled)
        },
        effectiveDashboardIsBuiltin = { false },
        requestTameReconcileAfterCommit = { true },
        snapInvalidate = {},
        onReconfigure = {},
    )
    private val routes = ConfigBundleRoutes(
        config = config,
        revisions = revisions,
        values = values,
        transaction = transaction,
        planEntityBackup = ::planEntityBackup,
        capabilities = { EVERY_CAPABILITY },
    )

    /** Live settings reach the store through the writers their handler uses; no hardware is touched. */
    private fun applyLive(key: String, value: String): LiveSettingRequestOutcome {
        val stored = when (key) {
            "network_adb" -> config.setNetworkAdbEnabled(value.toBoolean())
            "voice_enabled" -> config.commitVoiceEnabled(value.toBoolean())
            "kiosk_lock" -> config.commitKioskLock(value.toBoolean())
            "usb_adb_persist" -> config.setUsbAdbPersist(value.toBoolean())
            else -> commitHttpLiveSetting(config, requireNotNull(SettingsRegistry.spec(key)), value) {}
        }
        if (!stored) return LiveSettingRequestOutcome.REJECTED
        // These handlers store the value once more through a setter of their own.
        when (key) {
            "auto_brightness" -> config.setAutoBrightness(value.toBoolean())
            "auto_brightness_response_percent" -> config.setAutoBrightnessResponsePercent(value.toInt())
            "auto_brightness_minimum_percent" -> config.setAutoBrightnessMinimumPercent(value.toInt())
            "auto_brightness_ha_entity" -> config.setAutoBrightnessHaEntity(value)
            "auto_sleep" -> config.setAutoSleep(value.toBoolean())
            "home_dashboard" -> config.setHomeDashboard(value)
            "wake_on_wave" -> config.setWakeOnWave(value.toBoolean())
            "zigbee_router" -> config.setZigbeeRouterEnabled(value.toBoolean())
        }
        return LiveSettingRequestOutcome.APPLIED
    }

    fun upgrade() = check(config.migrateLiveStore()) { "the store did not migrate" }

    fun import(bundle: String, mode: String = "restore"): String = runBlocking {
        val call = ManageOpCall(
            ManageRequest(
                "config.import", JSONObject().put("body", bundle).put("mode", mode), CommandOrigin.panelAssistant(), null,
            ),
            HttpMethod.Post, "/api/v1/config/import",
        )
        routes.handleConfigImport(call)
        call.reply().outcome()
    }

    /** The revision the app keeps of itself just before it is updated. */
    fun recordBeforeUpdate() = check(ConfigUpgradeBackup.snapshot(config, directory)) { "no revision was kept" }

    /** A revision an earlier version of the app kept on this panel. */
    fun recordRevision(bundle: ConfigBundle) = revisions.snapshot(bundle.copy(kind = ConfigBundle.KIND_REVISION))

    /** Restores the revision this panel recorded just before its last change. */
    fun rollBack(): String = runBlocking {
        val id = revisions.list().first().first
        val call = ManageOpCall(
            ManageRequest("config.restore", JSONObject(), CommandOrigin.panelAssistant(), null),
            HttpMethod.Post, "/api/v1/config/revisions/$id/restore",
        )
        routes.handleRevisionRestore(call, id)
        call.reply().outcome()
    }

    /** The settings of a full backup, planned and committed as the restore does, with the entity filter it carries. */
    fun restoreBackup(bundle: ConfigBundle): String = runBlocking {
        val planned = planRestoreConfig(
            JSONObject(bundle.values), bundle.schema, { config.zigbeeRouterConfigured },
        )
        if (planned.errors.isNotEmpty()) return@runBlocking "refused ${planned.errors}"
        val admitted = planned.withAvailableLiveSettings(EVERY_CAPABILITY, config.adbKeepOff).admitSignIn(config, 0)
        val applied = transaction.applyAccepted(admitted.values, entityState = entityState(bundle.values), admit = { true })
        if (applied !is ApplyAcceptedResult.Applied) return@runBlocking applied.toString()
        "applied errors=${applied.pendingKeys} warnings=${admitted.skipped}"
    }

    /** The answer's status and what it refused, without the lists of every setting it took. */
    private fun ManageReply.outcome(): String = (result as? JSONObject)
        ?.let { "${it.optString("status")} errors=${it.optJSONArray("errors")} warnings=${it.optJSONArray("warnings")}" } ?: "$status $result"

    /** Every stored row, in key order. */
    fun rows(): List<String> = preferences.values.toSortedMap().map { (key, value) -> row(key, value) }

    /** What a config export or a backup of this panel would say. */
    fun exported(): Map<String, String> = values.currentValues()

    override fun close() {
        directory.deleteRecursively()
    }

    companion object {
        private val IDENTITY = mapOf("panel_id" to "test_panel", "friendly_name" to "Test panel")

        val EVERY_CAPABILITY = Capabilities(
            hasProximity = true, hasLearnedProximity = true, hasRangedProximity = true, hasLight = true,
            hasCamera = true, microphone = MicrophonePresence.PROVEN, wakeClips = true, appCanSu = true,
            hasRecents = true, hasNativeNavbar = true, hasAndroidStatusBar = true, androidShowsNavbar = true,
            hardwareDeclarationsKnown = true, zigbeePresent = true, zigbeeSupervision = true, cpuGovernors = true, networkAdb = true,
            canPersistUsbAdb = true, hasBluetoothLe = true, hasSpeaker = true, canControlBootChime = true,
        )

        private const val FILTER_OWNER = "16:0123456789abcdef/example-dashboard"

        private fun entityState(values: Map<String, String>) = DashboardEntityBackupState(
            instanceKey = "0123456789abcdef", instanceOrigin = "https://ha.example.test",
            instanceUuid = "00000000000040008000000000000001", dashboardPath = "/example-dashboard",
            filterIds = "light.example_lamp", filterEnabled = true, filterOwner = FILTER_OWNER,
            learningApplied = values["dashboard_entity_learning_applied"] == "true", appliedOwner = FILTER_OWNER,
            overrides = values["dashboard_entity_overrides"].orEmpty(), overrideOwner = FILTER_OWNER,
            initialActivationPending = false,
        )

        fun parseRow(line: String): Pair<String, Any?> {
            val (key, type, text) = JSONArray(line).let { Triple(it.getString(0), it.getString(1), it.getString(2)) }
            return key to when (type) {
                "boolean" -> text == "1"
                "int" -> text.toInt()
                "long" -> text.toLong()
                "float" -> text.toFloat()
                "string" -> text
                else -> error("unknown stored type $type")
            }
        }

        private fun row(key: String, value: Any?): String = when (value) {
            is Boolean -> JSONArray(listOf(key, "boolean", if (value) "1" else "0"))
            is Int -> JSONArray(listOf(key, "int", value.toString()))
            is Long -> JSONArray(listOf(key, "long", value.toString()))
            is Float -> JSONArray(listOf(key, "float", value.toString()))
            is String -> JSONArray(listOf(key, "string", value))
            else -> error("unexpected stored type of $key")
        }.toString()
    }
}
