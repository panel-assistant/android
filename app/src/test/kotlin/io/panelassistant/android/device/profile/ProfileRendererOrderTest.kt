package io.panelassistant.android.device.profile

import io.panelassistant.android.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileRendererOrderTest {
    private val base = BundledProfileFixtures.bundledById.getValue("tpa10").document

    private fun withRenderers(renderers: List<String>): ProfileDocument =
        base.copy(
            provisioning = base.provisioning.copy(
                software = base.provisioning.software.copy(renderers = renderers),
            ),
        )

    private fun issues(renderers: List<String>): List<ProfileIssue> =
        ProfileValidator.validate(withRenderers(renderers), BuildConfig.VERSION_NAME, bundled = false)
            .filter { it.path.startsWith("provisioning.software.renderers") }

    @Test fun `supplied profiles declare the measured renderer order and the rest leave it out`() {
        val declared = BundledProfileFixtures.bundled
            .filter { it.document.provisioning.software.renderers.isNotEmpty() }
            .associate { it.document.id to it.document.provisioning.software.renderers }
        assertEquals(
            mapOf(
                "amazon-fire-hd-10-trona" to listOf("gecko", "webview"),
                "meta-portal-10-gen1" to listOf("webview", "gecko"),
                "meta-portal-10-gen2" to listOf("webview", "gecko"),
                "nspanel-pro" to listOf("webview", "gecko"),
                "shelly-wall-display-x2i" to listOf("webview", "gecko"),
                "tpa10" to listOf("webview", "gecko"),
            ),
            declared.toSortedMap(),
        )
        // A profile that names no order still loads, and means the system WebView alone.
        assertEquals(emptyList<String>(), BundledProfileFixtures.fallback().document.provisioning.software.renderers)
    }

    @Test fun `a profile that declares an order needs a core that reads it`() {
        BundledProfileFixtures.bundled
            .filter { it.document.provisioning.software.renderers.isNotEmpty() }
            .forEach { loaded ->
                val expectedMinCore = if (
                    loaded.document.provisioning.software.webView?.launchOptions != null ||
                    loaded.document.input.relayInputs.isNotEmpty() ||
                    loaded.document.hardware.cameraOwnLight
                ) {
                    "1.1.0-rc2"
                } else {
                    "1.1.0-rc1"
                }
                assertEquals(loaded.document.id, expectedMinCore, loaded.document.requires.minCoreVersion)
                assertTrue(
                    "${loaded.document.id} must be refused by 1.0.9",
                    ProfileValidator.validate(loaded.document, "1.0.9", bundled = true)
                        .any { it.path == "requires.min_core_version" },
                )
            }
    }

    @Test fun `the order survives a round trip and changes the effective configuration`() {
        for (order in listOf(listOf("gecko", "webview"), listOf("webview", "gecko"), listOf("gecko"), emptyList())) {
            val parsed = ProfileYaml.parse(ProfileYaml.serialize(withRenderers(order)))
            assertEquals(order, parsed.document?.provisioning?.software?.renderers)
        }
        fun hash(order: List<String>) =
            ProfileEffectiveConfiguration.of(withRenderers(order), ProfileOrigin.BUNDLED).sha256
        assertNotEquals(hash(listOf("webview", "gecko")), hash(listOf("gecko", "webview")))
        assertNotEquals(hash(emptyList()), hash(listOf("webview")))
    }

    @Test fun `the validator refuses an unknown, repeated or overlong order`() {
        assertEquals(emptyList<ProfileIssue>(), issues(listOf("webview", "gecko")))
        assertEquals(emptyList<ProfileIssue>(), issues(emptyList()))
        assertEquals(listOf("provisioning.software.renderers[1]"), issues(listOf("webview", "cefrium")).map { it.path })
        assertEquals(listOf("provisioning.software.renderers[1]"), issues(listOf("gecko", "gecko")).map { it.path })
        assertTrue(issues(listOf("webview", "gecko", "webview")).any { it.path == "provisioning.software.renderers" })
    }

    @Test fun `the schema names the field and its values`() {
        val field = ProfileMetadata.schema.fields.single { it.path == "provisioning.software.renderers" }
        assertEquals(listOf("webview", "gecko"), ProfileProvisioningSoftware.KNOWN_RENDERERS)
        assertTrue(field.toString().contains("gecko"))
    }

    @Test fun `a document that is not a list of names is refused at the parser`() {
        val yaml = ProfileYaml.serialize(withRenderers(listOf("webview")))
        assertTrue(yaml.contains("renderers:"))
        val broken = yaml.replace(Regex("renderers:\\n\\s*- webview"), "renderers: gecko")
        assertNotEquals(yaml, broken)
        assertTrue(ProfileYaml.parse(broken).issues.any { it.path.startsWith("provisioning.software.renderers") })
    }
}
