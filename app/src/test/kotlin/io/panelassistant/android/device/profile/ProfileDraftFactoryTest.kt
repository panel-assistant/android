package io.panelassistant.android.device.profile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileDraftFactoryTest {
    @Test fun `passive draft is valid conservative and exactly matched`() {
        val facts = DeviceFacts("Panel X", "board_x", "fw_1.2.3")
        val report = PassiveProfileReport(
            generatedAtEpochMs = 42,
            facts = facts,
            observations = listOf(
                PassiveProfileObservation("sensors.light", "true", "Android SensorManager", PassiveProfileConfidence.OBSERVED),
                PassiveProfileObservation("sensors.proximity", "true", "Android SensorManager", PassiveProfileConfidence.OBSERVED),
            ),
        )

        val draft = ProfileDraftFactory.fromReport(report)
        val parsed = ProfileYaml.parse(draft.rawYaml).document!!

        assertTrue(ProfileValidator.validate(parsed, "1.0.0", bundled = false).isEmpty())
        assertEquals(ProfileMaturity.DRAFT, parsed.metadata.maturity)
        assertFalse(draft.rawYaml.contains("shizuku", ignoreCase = true))
        assertEquals("none", parsed.hardware.led.mechanism)
        assertFalse(parsed.platform.appCanSu)
        assertEquals(setOf("screen.brightness-zero", "sensor.android"), parsed.requires.drivers)
        assertEquals("Ambient light", parsed.sensors.lightTechnology)
        assertEquals("Android proximity sensor", parsed.sensors.proximityTechnology)
        assertEquals(
            "community.panel-x.${ProfileYaml.sha256("panel x|board_x|fw_1.2.3").take(10)}",
            parsed.id,
        )
        val fields = parsed.match.any.single().all.map { it.field }.toSet()
        assertFalse(ProfileFact.LINEAGE_DEVICE in fields)
        assertFalse(ProfileFact.SYSTEM_DEVICE in fields)
        assertTrue(parsed.matches(facts))
        assertFalse(parsed.matches(facts.copy(device = "different")))
        assertTrue(parsed.metadata.limitations.all { "TODO:" in it })
    }

    @Test fun `passive draft includes lineage and system device predicates when present and separates from stock`() {
        val stockFacts = DeviceFacts("Panel X", "board_x", "")
        val lineageFacts = DeviceFacts(
            model = "Panel X",
            device = "board_x",
            productVersion = "",
            lineageDevice = "Starfire",
            systemDevice = "Cronos",
        )
        val stockDraft = ProfileDraftFactory.create(stockFacts)
        val lineageDraft = ProfileDraftFactory.create(lineageFacts)
        val parsed = ProfileYaml.parse(lineageDraft.rawYaml).document!!

        assertTrue(ProfileValidator.validate(parsed, "1.0.0", bundled = false).isEmpty())
        assertTrue(parsed.id != ProfileYaml.parse(stockDraft.rawYaml).document!!.id)
        val predicates = parsed.match.any.single().all
        assertTrue(ProfilePredicate(ProfileFact.LINEAGE_DEVICE, ProfileMatchOp.EQUALS, listOf("starfire")) in predicates)
        assertTrue(ProfilePredicate(ProfileFact.SYSTEM_DEVICE, ProfileMatchOp.EQUALS, listOf("cronos")) in predicates)
        assertTrue(parsed.matches(lineageFacts))
        assertFalse(parsed.matches(stockFacts))
        assertFalse(parsed.matches(lineageFacts.copy(lineageDevice = "")))
        assertFalse(parsed.matches(lineageFacts.copy(systemDevice = "other")))

        val lineageOnlyId = ProfileYaml.parse(
            ProfileDraftFactory.create(stockFacts.copy(lineageDevice = "cronos")).rawYaml,
        ).document!!.id
        val systemOnlyId = ProfileYaml.parse(
            ProfileDraftFactory.create(stockFacts.copy(systemDevice = "cronos")).rawYaml,
        ).document!!.id
        val bothSameValueId = ProfileYaml.parse(
            ProfileDraftFactory.create(stockFacts.copy(lineageDevice = "cronos", systemDevice = "cronos")).rawYaml,
        ).document!!.id
        assertTrue(
            "lineage-only and system-only drafts with the same value must have distinct IDs",
            lineageOnlyId != systemOnlyId,
        )
        assertTrue(lineageOnlyId != bothSameValueId)
        assertTrue(systemOnlyId != bothSameValueId)

        val embeddedDelimiterId = ProfileYaml.parse(
            ProfileDraftFactory.create(stockFacts.copy(lineageDevice = "cronos|system_device=starfire")).rawYaml,
        ).document!!.id
        val separateFieldsId = ProfileYaml.parse(
            ProfileDraftFactory.create(stockFacts.copy(lineageDevice = "cronos", systemDevice = "starfire")).rawYaml,
        ).document!!.id
        assertTrue(
            "delimiter-bearing lineage_device must not collide with separate lineage_device and system_device",
            embeddedDelimiterId != separateFieldsId,
        )

        val legacyEmbeddedId = ProfileYaml.parse(
            ProfileDraftFactory.create(DeviceFacts("Panel X", "board_x", "fw|lineage_device=cronos")).rawYaml,
        ).document!!.id
        val populatedLineageId = ProfileYaml.parse(
            ProfileDraftFactory.create(DeviceFacts("Panel X", "board_x", "fw", lineageDevice = "cronos")).rawYaml,
        ).document!!.id
        assertTrue(
            "legacy product_version containing a delimiter must not collide with a populated lineage_device draft",
            legacyEmbeddedId != populatedLineageId,
        )
    }

    @Test fun `passive draft includes oem product brand when present and separates shared som brands`() {
        val jblFacts = DeviceFacts(
            model = "iot_msm8x53_som",
            device = "msm8x53_som",
            productVersion = "",
            oemProductBrand = "JBL",
        )
        val lenovoFacts = jblFacts.copy(oemProductBrand = "Lenovo")
        val jblParsed = ProfileYaml.parse(ProfileDraftFactory.create(jblFacts).rawYaml).document!!
        val lenovoParsed = ProfileYaml.parse(ProfileDraftFactory.create(lenovoFacts).rawYaml).document!!

        assertTrue(ProfileValidator.validate(jblParsed, "1.1.0-rc1", bundled = false).isEmpty())
        assertTrue(jblParsed.id != lenovoParsed.id)
        val predicates = jblParsed.match.any.single().all
        assertTrue(ProfilePredicate(ProfileFact.OEM_PRODUCT_BRAND, ProfileMatchOp.EQUALS, listOf("jbl")) in predicates)
        assertTrue(jblParsed.matches(jblFacts))
        assertFalse(jblParsed.matches(lenovoFacts))
        assertFalse(jblParsed.matches(jblFacts.copy(oemProductBrand = "")))
    }

    @Test fun `non ascii model still produces valid ascii community id`() {
        val draft = ProfileDraftFactory.create(DeviceFacts("Pánel 控制", "", ""))
        val parsed = ProfileYaml.parse(draft.rawYaml).document!!

        assertTrue(parsed.id.matches(Regex("^[a-z0-9.-]+$")))
        assertTrue(ProfileValidator.validate(parsed, "1.0.0", bundled = false).isEmpty())
    }
}
