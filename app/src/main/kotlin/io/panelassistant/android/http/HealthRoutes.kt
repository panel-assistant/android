package io.panelassistant.android.http

import io.panelassistant.android.BuildConfig
import io.panelassistant.android.Config
import io.panelassistant.android.HaCredentialManager
import io.panelassistant.android.OwnAdbSerial
import io.panelassistant.android.setupEverCompleted
import io.panelassistant.android.homeTakeoverPending
import io.panelassistant.android.sensors.HaLifecycleRuntime
import io.panelassistant.android.sensors.HaNetworkPathRuntime
import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.Route

/** Register the shared health operation for Panel Assistant's session and the versioned HTTP route. */
internal fun Route.healthRoute(health: (ApplicationCall?) -> String) = ops {
    served("/health", name = "health") {
        call.respondText(health(call.http))
    }
}

/** The one health line, served at `/health` and read by Panel Assistant over its session. */
internal fun healthLine(
    config: Config,
    packageName: String,
    buildToken: () -> String,
    renderConfigConcurrencyHash: () -> String,
    panelAssistantRestartHealth: () -> String,
): String =
    "ha-paneld ${Config.VERSION} panel=${config.panelId} build=${buildToken()} cfg=${renderConfigConcurrencyHash()}${panelAssistantDiscoveryHealthToken(config.deviceUid, config.androidId)}${packageHealthToken(packageName)}${versionCodeHealthToken(BuildConfig.VERSION_CODE)}${protocolHealthToken()} setup_complete=${if (config.setupEverCompleted) 1 else 0} home_pending=${if (config.homeTakeoverPending) 1 else 0}${haLifecycleHealthToken()}${haSignInHealthToken(HaCredentialManager.signInRejected(config))}${haNetworkHealthToken()}${panelAssistantRestartHealth()}${adbSerialHealthToken(OwnAdbSerial.shared.current)}\n"

/**
 * The lifecycle suffix on `/health`. Appended rather than given its own endpoint because every page
 * already reads `/health` through `buildwatch.js`'s `health` subscription (its cadence is the `health`
 * family in ManageFamilies), so this needs no new route and no second loop. Absent entirely when the panel is not watching, which keeps the line unchanged
 * for every existing consumer.
 */
private fun haLifecycleHealthToken(): String =
    haLifecycleHealthToken(HaLifecycleRuntime.watching, HaLifecycleRuntime.snapshot())

/**
 * The network-path tokens ride the same `/health` line and the same `health` subscription as the
 * lifecycle token, so the banner, the diagnostics row and the native chip all render one
 * observation. Empty while no service owns the monitor or no socket is held.
 */
private fun haNetworkHealthToken(): String = HaNetworkPathRuntime.healthToken()
