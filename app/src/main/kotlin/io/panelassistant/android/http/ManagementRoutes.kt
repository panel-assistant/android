package io.panelassistant.android.http

import io.panelassistant.android.storage.StorageHealthSnapshot
import io.ktor.http.ContentType
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Passive diagnostics and status share the existing active-read guard for explicit refreshes. */
internal fun Route.managementRoutes(
    diagnostics: () -> String,
    status: (StorageHealthSnapshot, String?, Boolean, Boolean) -> String,
    admitActiveRead: suspend (OpCall) -> Boolean,
    refreshStorage: suspend () -> StorageHealthSnapshot?,
    cachedStorage: () -> StorageHealthSnapshot,
) = ops {
    // The stub serves `/diag` and `/api/v1/diag` over HTTP (protocol section 20.7); this is the `diag` read.
    served("/diag", name = "diag") {
        call.respondText(
            withContext(Dispatchers.IO) { diagnostics() },
            ContentType.Text.Plain,
        )
    }
    // Health + capabilities as JSON (warnings as ready-to-render HTML) — feeds every
    // variant's Install/health section client-side. ?refresh=1 forces a serialized
    // SQLite observation for this exact response.
    get("/status") {
        val homeProofRequested = call.request.queryParameters["home_proof"] == "1"
        val setupForegroundRequested = call.request.queryParameters["setup_foreground"] == "1"
        val observationNonce = call.request.queryParameters["database_observation_nonce"]
        val refreshRequested = call.request.queryParameters["refresh"] == "1" || observationNonce != null
        if (refreshRequested && !admitActiveRead(call)) return@get
        val statusStorage = withContext(Dispatchers.IO) {
            refreshedStatusStorage(
                refreshRequested = refreshRequested,
                refreshStorage = refreshStorage,
                cachedStorage = cachedStorage,
            )
        }
        call.respondText(
            withContext(Dispatchers.IO) {
                status(
                    statusStorage.snapshot,
                    databaseObservationProof(refreshRequested, observationNonce, statusStorage),
                    homeProofRequested,
                    setupForegroundRequested,
                )
            },
            ContentType.Application.Json,
        )
    }
}
