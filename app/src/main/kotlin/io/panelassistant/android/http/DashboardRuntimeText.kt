package io.panelassistant.android.http

import io.panelassistant.android.RendererAdmissionPresentation
import io.panelassistant.android.i18n.formatNamedTemplate
import io.panelassistant.android.i18n.Strings as AppStrings
import io.panelassistant.android.sensors.ProximityCalibrationRuntime

/** Translate only closed, exact runtime states. Evidence-bearing and backend-origin detail remains verbatim. */
private fun runtimeValue(value: String, strings: AppStrings): String = when (value) {
    "on" -> strings.get("dashboard.value.on")
    "off" -> strings.get("dashboard.value.off")
    "unknown" -> strings.get("dashboard.value.unknown")
    "none" -> strings.get("dashboard.value.none")
    "unavailable" -> strings.get("dashboard.common.unavailable")
    "idle" -> strings.get("dashboard.runtime.audio_idle")
    "queued" -> strings.get("dashboard.runtime.audio_queued")
    "active" -> strings.get("dashboard.runtime.audio_active")
    "closed" -> strings.get("dashboard.runtime.audio_closed")
    "watching" -> strings.get("dashboard.runtime.ha_watching")
    "not measured; this panel holds no authenticated Home Assistant socket" ->
        strings.get("dashboard.runtime.ha_network_not_measured")
    "external renderer · Home Assistant connection not observed by Panel Assistant" ->
        strings.get("dashboard.runtime.external_renderer_unobserved")
    else -> runtimeValueFamily(value, strings)
}

internal fun localizedRuntimeValue(key: String, value: String, strings: AppStrings): String = when (key) {
    "HA lifecycle" -> localizedHaLifecycle(value, strings)
    "HA renderer" -> localizedRendererRuntime(value, strings)
    "App database" -> localizedDatabaseRuntime(value, strings)
    "Camera" -> localizedCameraRuntime(value, strings)
    else -> runtimeValue(value, strings)
}

/** Translate the closed lifecycle presentation without re-reading a different owner's snapshot. */
private fun localizedHaLifecycle(value: String, strings: AppStrings): String {
    if (value == "Home Assistant is back online.") return strings.get("shell.runtime.ha_lifecycle.back_online")
    val parts = value.split(" · ")
    if (parts.size != 3) return runtimeValue(value, strings)
    val headline = when (parts[0]) {
        "Taking longer than usual" -> strings.get("shell.runtime.ha_lifecycle.taking_longer")
        "Home Assistant is starting." -> strings.get("shell.runtime.ha_lifecycle.starting")
        "Home Assistant is shutting down — controls may be temporarily unavailable." -> strings.get("shell.runtime.ha_lifecycle.shutting_down")
        "This panel is not connected to Home Assistant, so controls may not work. It keeps trying by itself. If this lasts, check that Home Assistant is running and the network is up." -> strings.get("shell.runtime.ha_lifecycle.offline")
        else -> return value
    }
    val reason = when (parts[1]) {
        "Home Assistant restart" -> strings.get("shell.runtime.ha_lifecycle.reason_restart")
        "Host reboot" -> strings.get("shell.runtime.ha_lifecycle.reason_host_reboot")
        "Home Assistant Core update" -> strings.get("shell.runtime.ha_lifecycle.reason_core_update")
        "Reason unknown" -> strings.get("shell.runtime.ha_lifecycle.reason_unknown")
        else -> return value
    }
    val forecast = if (parts[2] == "Your dashboard will come back by itself") strings.get("shell.runtime.ha_lifecycle.not_measured")
    else {
        val clock = Regex("(?:Expected back in )?(\\d+:\\d{2})( past the estimate)?").matchEntire(parts[2]) ?: return value
        strings.get(if (clock.groupValues[2].isEmpty()) "shell.runtime.ha_lifecycle.expected_in" else "shell.runtime.ha_lifecycle.overdue")
            .replace("{duration}", clock.groupValues[1])
    }
    return "$headline · $reason · $forecast"
}

private fun localizedRendererRuntime(value: String, strings: AppStrings): String {
    if (!value.startsWith("built-in · ")) return runtimeValue(value, strings)
    val admitted = Regex("^(.*) · admitted ([^·]+) ago$").matchEntire(value)
    var summary = (admitted?.groupValues?.get(1) ?: value).removePrefix("built-in · ")
    val themeSuffix = RendererAdmissionPresentation.OVERRIDDEN_SUMMARY_SUFFIX
    val themeOverridden = summary.endsWith(themeSuffix)
    if (themeOverridden) summary = summary.removeSuffix(themeSuffix)
    val translated = when (summary) {
        "dashboard rendered" -> strings.get("dashboard.runtime.renderer.rendered")
        "dashboard rendered; admitted on a previously verified Home Assistant version" ->
            strings.get("dashboard.runtime.renderer.rendered_cached")
        "admitted on a previously verified Home Assistant version; the dashboard has not connected" ->
            strings.get("dashboard.runtime.renderer.admitted_cached")
        "admitted; the dashboard has not connected yet" ->
            strings.get("dashboard.runtime.renderer.admitted_waiting")
        "checking Home Assistant compatibility" -> strings.get("dashboard.runtime.renderer.checking")
        "no admission observed for the current renderer" -> strings.get("dashboard.runtime.renderer.unobserved")
        else -> return value // Classified blocked detail is uncommon diagnostic evidence.
    }.let {
        if (themeOverridden) it + strings.get("dashboard.runtime.renderer.theme_override_suffix") else it
    }
    val status = formattedString(strings, "dashboard.runtime.renderer.builtin", "summary" to translated)
    return admitted?.let {
        formattedString(strings, "dashboard.runtime.renderer.admitted_age", "status" to status, "age" to it.groupValues[2])
    } ?: status
}

private fun localizedDatabaseRuntime(value: String, strings: AppStrings): String {
    val translated = value.split(" · ").map { segment ->
        Regex("^(.+) used$").matchEntire(segment)?.let {
            formattedString(strings, "dashboard.runtime.database.used", "bytes" to it.groupValues[1])
        } ?: Regex("^(.+) on disk$").matchEntire(segment)?.let {
            formattedString(strings, "dashboard.runtime.database.on_disk", "bytes" to it.groupValues[1])
        } ?: Regex("^schema (\\d+)$").matchEntire(segment)?.let {
            formattedString(strings, "dashboard.runtime.database.schema", "version" to it.groupValues[1])
        } ?: return value
    }
    return translated.joinToString(" · ")
}

private fun localizedCameraRuntime(value: String, strings: AppStrings): String {
    when (value) {
        "camera off" -> return strings.get("dashboard.runtime.camera.off")
        "camera on, but Android has not granted the permission" ->
            return strings.get("dashboard.runtime.camera.permission_needed")
        "camera stopping" -> return strings.get("dashboard.runtime.camera.stopping")
    }
    if (!value.contains("; ")) return value
    val stateRaw = value.substringBeforeLast("; ")
    val stream = localizedCameraStream(value.substringAfterLast("; "), strings) ?: return value
    when {
        stateRaw == "camera opening" ->
            return formattedString(strings, "dashboard.runtime.camera.opening", "stream" to stream)
        stateRaw == "camera closed; nobody is watching" ->
            return formattedString(strings, "dashboard.runtime.camera.idle", "stream" to stream)
        stateRaw == "camera in use by this panel's dashboard" ->
            return formattedString(strings, "dashboard.runtime.camera.page", "stream" to stream)
        stateRaw.startsWith("camera gave up after ") -> {
            val match = Regex("^camera gave up after (\\d+) failures \\(([^)]+)\\)$").matchEntire(stateRaw) ?: return value
            return formattedString(
                strings,
                "dashboard.runtime.camera.degraded",
                "count" to match.groupValues[1],
                "fault" to match.groupValues[2],
                "stream" to stream,
            )
        }
        stateRaw.startsWith("camera open for ") -> {
            val match = Regex("^camera open for (\\d+) clients?(?: \\((\\d+) streaming\\))?$").matchEntire(stateRaw)
                ?: return value
            val clients = match.groupValues[1]
            val streaming = match.groupValues[2]
            val key = when {
                clients == "1" && streaming.isEmpty() -> "dashboard.runtime.camera.live_one"
                clients != "1" && streaming.isEmpty() -> "dashboard.runtime.camera.live_many"
                clients == "1" -> "dashboard.runtime.camera.live_one_streaming"
                else -> "dashboard.runtime.camera.live_many_streaming"
            }
            return formattedString(
                strings,
                key,
                "count" to clients,
                "streaming" to streaming,
                "stream" to stream,
            )
        }
        else -> return value
    }
}

private fun localizedCameraStream(value: String, strings: AppStrings): String? = when (value) {
    "stream not listening" -> strings.get("dashboard.runtime.camera.stream_not_listening")
    else -> Regex("^stream listening on port (\\d+)$").matchEntire(value)?.let {
        formattedString(strings, "dashboard.runtime.camera.stream_port", "port" to it.groupValues[1])
    } ?: Regex("^stream at (rtsp://.+) \\(not for this panel's own dashboard\\)$").matchEntire(value)?.let {
        formattedString(strings, "dashboard.runtime.camera.stream_url", "url" to it.groupValues[1])
    }
}

private fun runtimeValueFamily(value: String, strings: AppStrings): String {
    if (value.startsWith("failed · ")) {
        return formattedString(
            strings,
            "dashboard.runtime.audio_failed_detail",
            "detail" to value.removePrefix("failed · "),
        )
    }
    listOf(
        "healthy; " to "dashboard.runtime.ha_network_healthy",
        "slow; " to "dashboard.runtime.ha_network_slow",
    ).forEach { (prefix, key) ->
        if (value.startsWith(prefix)) {
            return formattedString(strings, key, "evidence" to value.removePrefix(prefix))
        }
    }
    return value
}

internal fun formattedString(strings: AppStrings, key: String, vararg values: Pair<String, String>): String =
    formatNamedTemplate(strings.get(key), values.toMap())

/** The summaries `ProximityCalibrationRuntime.summary` returns, in the words Configure uses for the same states. */
internal fun localizedProximitySummary(summary: String, strings: AppStrings): String = when {
    summary == "Proximity source unavailable" -> strings.get("configure.proximity.setup.unavailable")
    summary == "Follow proximity setup on the panel" -> strings.get("configure.proximity.setup.calibrating")
    summary == ProximityCalibrationRuntime.STORAGE_UNREADABLE_MESSAGE -> strings.get("configure.proximity.setup.unreadable")
    summary.startsWith("Proximity is not set up.") -> strings.get("configure.proximity.setup.required")
    summary.startsWith("Calibrated proximity · ") -> strings.get("configure.proximity.setup.ready")
    else -> summary
}
