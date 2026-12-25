package io.panelassistant.android.util

import io.panelassistant.android.platform.PublicVendorMetadata
import io.panelassistant.android.platform.VendorApp
import io.panelassistant.android.platform.VendorIdentity
import io.panelassistant.android.platform.VendorSoftwareLedger
import io.panelassistant.android.platform.VendorSoftwareState
import org.json.JSONObject

/**
 * Bounded projection of this panel's own device identity, for the Panel Assistant integration's
 * Home Assistant device card.
 *
 * Reading it changes nothing: no release lookup, no network traffic, no settings write. Every field is
 * presentation text, so anything blank, over-long or carrying control characters is represented as
 * absence rather than guessed or truncated.
 *
 * The Android id is deliberately omitted. The mDNS `did` token identifies the app installation, and the integration registers its own
 * Home Assistant device rather than adopting identifiers the panel published itself, so it has no need of
 * a `serial_number` to match on.
 */
object PanelAssistantDevice {
    /** `DeviceProfile` publishes the model with this suffix to mark the app, not the hardware. */
    const val APP_MODEL_SUFFIX = " (ha-paneld)"

    private const val MAX_FIELD_LENGTH = 128

    private fun isNonPresentationCodePoint(codePoint: Int): Boolean =
        when (Character.getType(codePoint)) {
            Character.UNASSIGNED.toInt(),
            Character.CONTROL.toInt(),
            Character.FORMAT.toInt(),
            Character.PRIVATE_USE.toInt(),
            Character.SURROGATE.toInt(),
            Character.LINE_SEPARATOR.toInt(),
            Character.PARAGRAPH_SEPARATOR.toInt(),
            -> true
            else -> false
        }

    /** Bounded, printable, single-line presentation text, or absence. */
    internal fun field(value: String?): String? {
        val trimmed = value?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.length > MAX_FIELD_LENGTH) return null
        if (trimmed.codePoints().anyMatch(::isNonPresentationCodePoint)) return null
        return trimmed
    }

    /** The hardware model alone; the advertised value carries the app marker. */
    internal fun hardwareModel(advertised: String?): String? =
        field(advertised?.trimEnd()?.removeSuffix(APP_MODEL_SUFFIX))

    /**
     * The additive `panel_assistant_device` status object. Always a JSON object, possibly empty;
     * a field the panel cannot state safely is left out instead of being sent blank.
     *
     * No `hw_version` or serial: those travel in [hardwareJson], because the integration refuses an
     * unknown key here and fails the whole status.
     */
    fun json(
        friendlyName: String?,
        manufacturer: String?,
        model: String?,
        area: String?,
    ): String {
        val entries = buildList {
            field(friendlyName)?.let { add("\"name\":${JSONObject.quote(it)}") }
            field(manufacturer)?.let { add("\"manufacturer\":${JSONObject.quote(it)}") }
            hardwareModel(model)?.let { add("\"model\":${JSONObject.quote(it)}") }
            field(area)?.let { add("\"area\":${JSONObject.quote(it)}") }
        }
        return "{${entries.joinToString(",")}}"
    }

    /**
     * The additive `panel_assistant_hardware` status object: facts for the card's Hardware and Serial
     * number lines. A sibling of the device object, because every integration discards an unknown
     * top-level object, so no release has to learn it first.
     *
     * The firmware is the vendor's own number (`PanelInfo.firmware`), so it can be matched against the vendor's
     * release history. The serial is the hardware serial where this panel can read
     * it, else the Android id, which panels cloned from one factory image can share. The network MACs
     * are the hardware addresses another integration's device for this panel also carries, so Home
     * Assistant can list it as a linked device; none is sent when the panel cannot read one.
     */
    internal fun hardwareJson(
        firmware: String?,
        androidRelease: String?,
        hardwareSerial: String?,
        androidId: String?,
        networkMacs: List<String> = emptyList(),
        buildFingerprint: String? = null,
        vendorSoftware: VendorSoftwareState? = null,
        modelVariant: String? = null,
        metadata: PublicVendorMetadata? = PublicVendorMetadata.from(vendorSoftware),
    ): String {
        fun hardwareField(value: String?): String? = field(if (metadata == null) value else metadata.vendorText(value))
        val entries = buildList {
            hardwareField(firmware)?.let { add("\"firmware\":${JSONObject.quote(it)}") }
            hardwareField(buildFingerprint)?.let { add("\"build_fingerprint\":${JSONObject.quote(it)}") }
            // The last recorded vendor software and its last change, so a regression after a vendor update
            // can be traced to it. Released integrations keep only the fields they list here.
            vendorSoftware?.let { state ->
                val latest = state.transitions.lastOrNull()
                fun appJson(app: VendorApp?): Any = app?.let {
                    VendorSoftwareLedger.appJson(it).apply {
                        if (metadata != null) {
                            remove("package")
                            put("role", metadata.role(it))
                            put("version_name", metadata.vendorText(it.versionName) ?: JSONObject.NULL)
                        }
                    }
                } ?: JSONObject.NULL
                fun identityJson(identity: VendorIdentity): JSONObject = JSONObject()
                    .put("fingerprint", if (metadata == null) identity.fingerprint else metadata.vendorText(identity.fingerprint) ?: "?")
                    .put("vendor", appJson(identity.app))
                add("\"vendor_software\":${appJson(state.baseline.app)}")
                latest?.let { t ->
                    val change = JSONObject()
                        .put("at", t.atMs)
                        .put("from", identityJson(t.from))
                        .put("to", identityJson(t.to))
                        .put("checks", t.checks?.let { JSONObject((metadata?.checks(it) ?: it) as Map<*, *>) } ?: JSONObject.NULL)
                    add("\"vendor_change\":$change")
                }
            }
            hardwareField(androidRelease)?.let { add("\"android_release\":${JSONObject.quote(it)}") }
            // The exact model where one profile covers several (NSPanel Pro 86P or 120P), without the
            // firmware the label may add, so Panel Assistant can show that model's own picture.
            field(modelVariant?.substringBefore(" · "))?.let { add("\"model_variant\":${JSONObject.quote(it)}") }
            (field(hardwareSerial) ?: field(androidId))?.let { add("\"serial_number\":${JSONObject.quote(it)}") }
            if (networkMacs.isNotEmpty()) {
                add("\"network_macs\":[${networkMacs.joinToString(",") { JSONObject.quote(it) }}]")
            }
        }
        return "{${entries.joinToString(",")}}"
    }
}
