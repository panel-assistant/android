package io.panelassistant.android.panelassistant

import java.security.KeyFactory
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.X509EncodedKeySpec

/** The REST fallback accepts a canonical P-256 SubjectPublicKeyInfo with an uncompressed point. */
internal object PanelAssistantRestApiFallbackKey {
    private const val SPKI_PREFIX = "3059301306072a8648ce3d020106082a8648ce3d03010703420004"
    private val WIRE_HEX = Regex("[0-9a-f]{182}")

    fun hasWireShape(value: String): Boolean = value.startsWith(SPKI_PREFIX) && WIRE_HEX.matches(value)

    fun decode(value: String): ECPublicKey? {
        if (!hasWireShape(value)) return null
        val encoded = ByteArray(value.length / 2) { i -> value.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        val key = runCatching {
            KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(encoded)) as ECPublicKey
        }.getOrNull() ?: return null
        // Some providers parse the coordinates without checking that they belong to the curve.
        val curve = key.params.curve
        val modulus = (curve.field as ECFieldFp).p
        val (x, y) = key.w.run { affineX to affineY }
        if (x.signum() < 0 || y.signum() < 0 || x >= modulus || y >= modulus) return null
        val right = (x * x * x + curve.a * x + curve.b).mod(modulus)
        return key.takeIf { (y * y).mod(modulus) == right }
    }
}
