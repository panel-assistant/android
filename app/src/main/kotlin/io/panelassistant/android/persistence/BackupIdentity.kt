package io.panelassistant.android.persistence

import io.panelassistant.android.util.Json
import org.json.JSONObject

/**
 * Which device and which installed identity wrote a backup.
 *
 * `panel_id` names a panel to its owner and is restorable configuration, so it cannot also prove which
 * physical device an archive came from: a freshly installed app has not adopted it yet. The discovery
 * id identifies the installation. It is a domain-separated digest of the stored random identity.
 * A settings restore never transfers it, so restoring onto another installation cannot clone discovery.
 */
object BackupIdentity {
    const val DISCOVERY_ID_KEY = "discovery_id"
    const val PACKAGE_KEY = "package"
    private val DISCOVERY_ID_RE = Regex("[0-9a-f]{64}")

    /** The manifest members, each prefixed with a comma; an unavailable discovery id is omitted. */
    fun manifestFragment(discoveryId: String?, packageName: String): String = buildString {
        if (discoveryId != null && DISCOVERY_ID_RE.matches(discoveryId)) {
            append(",\"$DISCOVERY_ID_KEY\":").append(Json.str(discoveryId))
        }
        append(",\"$PACKAGE_KEY\":").append(Json.str(packageName))
    }

    /** A restore can recognize the original installation even after a rename. */
    fun sameRestoreDevice(manifest: JSONObject, ownDiscoveryId: String?): Boolean =
        ownDiscoveryId != null && DISCOVERY_ID_RE.matches(ownDiscoveryId) &&
            ownDiscoveryId == manifest.opt(DISCOVERY_ID_KEY)
}
