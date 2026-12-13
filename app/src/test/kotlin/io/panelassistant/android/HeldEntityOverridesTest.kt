package io.panelassistant.android

import io.panelassistant.android.dashboard.EntityFilterProtocol
import io.panelassistant.android.dashboard.EntityLearningProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Invariant: a pin or exclusion edit never discards saved pins and exclusions it could not see. An address change
 * hides an instance's entries until the panel identifies that Home Assistant again; an edit or an evidence reset
 * in between holds them, and identification returns them with the edits made since applied over them. Another
 * instance never sees them, and Panel Assistant's handover (every `+`/`-` line) reads only the current owner's.
 *
 * Every writer of the saved row between an address change and identification, at the transactions the Entities
 * routes, the configuration page, a backup restore and the learner's discovery use. The real routes run on a
 * device in PinsAcrossAddressChangeTest.
 */
class HeldEntityOverridesTest {
    private fun stable(uuid: String) = EntityLearningProtocol.hash("ha-instance:$uuid")
    private fun legacy(url: String) = EntityLearningProtocol.hash(EntityFilterProtocol.origin(url))

    /** Identified at [X_URL] as [X], with its saved entries. */
    private fun panel(prefs: FakePreferences = fakePreferences(mapOf(
        "ha_url" to X_URL,
        "home_dashboard" to "",
        "dashboard_entity_instance" to stable(X),
        "dashboard_entity_instance_origin" to X_URL,
        "dashboard_entity_instance_uuid" to X,
        "dashboard_entity_dashboard_path" to "/",
        "dashboard_entity_learning" to true,
        "dashboard_entity_overrides" to "+light.kept\n-light.gone",
        "dashboard_entity_override_instance" to dashboardEntityTargetKey(stable(X), "/"),
    ))) = Config(prefs.instance)

    /** What the configuration page and the learner do when the address changes. */
    private fun Config.moveTo(url: String) {
        check(setHaConnection(url, null))
        check(prepareDashboardEntityInstance(EntityFilterProtocol.origin(url), "/", legacy(url)) == legacy(url))
    }

    private fun Config.identifyAs(url: String, uuid: String) =
        check(adoptDashboardEntityInstance(url, "/", uuid, legacy(url), stable(uuid)))

    private fun Config.edit(id: String, override: String) =
        checkNotNull(editDashboardEntityOverrides(listOf(id), override, dashboardEntityTargetKey)) { "edit of $id refused" }

    /** What Panel Assistant's handover reads: every `+`/`-` line, when the row's owner is the current instance. */
    private val Config.handoverLines: Set<String>
        get() = if (dashboardEntityInstanceOf(prefs.getString("dashboard_entity_override_instance", "").orEmpty()) !=
            dashboardEntityInstanceKey) emptySet()
        else prefs.getString("dashboard_entity_overrides", "").orEmpty().lines()
            .filter { it.startsWith('+') || it.startsWith('-') }.toSet()

    private class Row(val name: String, val expected: Map<String, String>, val handover: Set<String>, val run: (Config) -> Unit)

    @Test fun everyWriterBetweenAnAddressChangeAndIdentificationKeepsWhatItCouldNotSee() {
        val rows = listOf(
            Row("an edit, then identification", KEPT + ("sensor.new" to "pinned"),
                setOf("+light.kept", "-light.gone", "+sensor.new")) {
                it.moveTo(Y_URL); it.edit("sensor.new", "pinned"); it.identifyAs(Y_URL, X)
            },
            Row("a return to automatic of a saved pin", mapOf("light.gone" to "forced_exclude"), setOf("-light.gone")) {
                it.moveTo(Y_URL); it.edit("light.kept", "auto"); it.identifyAs(Y_URL, X)
            },
            Row("two address changes, each with an edit", KEPT + ("sensor.at_z" to "pinned"),
                setOf("+light.kept", "-light.gone", "+sensor.at_z")) {
                it.moveTo(Y_URL); it.edit("sensor.at_y", "pinned")
                it.moveTo(Z_URL); it.edit("sensor.at_z", "pinned"); it.identifyAs(Z_URL, X)
            },
            Row("another Home Assistant with its own edits, then back", KEPT, setOf("+light.kept", "-light.gone")) {
                it.moveTo(Y_URL); it.identifyAs(Y_URL, OTHER); it.edit("sensor.other", "pinned")
                it.moveTo(X_URL); it.identifyAs(X_URL, X)
            },
            Row("an evidence reset", KEPT, setOf("+light.kept", "-light.gone")) {
                it.moveTo(Y_URL); check(it.commitDashboardEntityEvidenceReset(clearFilter = true)); it.identifyAs(Y_URL, X)
            },
            Row("a failed evidence reset rolled back", KEPT, setOf("+light.kept", "-light.gone")) {
                it.moveTo(Y_URL)
                val before = it.dashboardEntityBackupState()
                check(it.commitDashboardEntityEvidenceReset(clearFilter = true))
                check(it.restoreDashboardEntityEvidencePreferences(before))
                it.identifyAs(Y_URL, X)
            },
            Row("an edit rolled back", KEPT, setOf("+light.kept", "-light.gone")) {
                it.moveTo(Y_URL)
                check(it.revertDashboardEntityOverrideEdit(it.edit("sensor.new", "pinned")))
                it.identifyAs(Y_URL, X)
            },
            Row("a backup taken after an edit, restored elsewhere", KEPT + ("sensor.new" to "pinned"),
                setOf("+light.kept", "-light.gone", "+sensor.new")) {
                it.moveTo(Y_URL); it.edit("sensor.new", "pinned")
                val backup = it.dashboardEntityBackupState()
                val editor = it.editor()
                it.stageDashboardEntityBackupState(editor, backup.copy(overrides = "", overrideOwner = ""))
                check(editor.commit())
                val restore = it.editor()
                it.stageDashboardEntityBackupState(restore, backup)
                check(restore.commit())
                it.identifyAs(Y_URL, X)
            },
            // Controls.
            Row("control: an edit with no address change", KEPT + ("sensor.new" to "pinned"),
                setOf("+light.kept", "-light.gone", "+sensor.new")) { it.edit("sensor.new", "pinned") },
            Row("control: the new address is another Home Assistant", mapOf("sensor.new" to "pinned"), setOf("+sensor.new")) {
                it.moveTo(Y_URL); it.edit("sensor.new", "pinned"); it.identifyAs(Y_URL, OTHER)
            },
            Row("control: the new address is never identified", mapOf("sensor.new" to "pinned"), setOf("+sensor.new")) {
                it.moveTo(Y_URL); it.edit("sensor.new", "pinned")
            },
        )
        val failures = rows.mapNotNull { row ->
            val config = panel()
            runCatching { row.run(config) }.exceptionOrNull()?.let { return@mapNotNull "${row.name}: ${it.message}" }
            val raw = config.prefs.getString("dashboard_entity_overrides", "")?.replace('\n', ' ')
            "${row.name}: effective ${config.dashboardEntityOverrides}, handover ${config.handoverLines}, raw [$raw]".takeUnless {
                config.dashboardEntityOverrides == row.expected && config.handoverLines == row.handover
            }
        }
        assertEquals(emptyList<String>(), failures)
    }

    /** The address save the configuration page commits between the manager's read and its write. */
    @Test fun anAddressSaveBetweenAnEditsReadAndItsWriteRefusesTheEdit() {
        val config = panel()
        val readTarget = config.dashboardEntityTargetKey
        check(config.setHaConnection(Y_URL, null))
        assertNull("before the learner selects the new target", config.editDashboardEntityOverrides(listOf("sensor.new"), "pinned", readTarget))
        check(config.prepareDashboardEntityInstance(EntityFilterProtocol.origin(Y_URL), "/", legacy(Y_URL)) == legacy(Y_URL))
        assertNull("after it", config.editDashboardEntityOverrides(listOf("sensor.new"), "pinned", readTarget))
        config.identifyAs(Y_URL, OTHER)
        assertEquals("another Home Assistant sees none of the first one's entries", emptyMap<String, String>(), config.dashboardEntityOverrides)
        assertEquals(emptySet<String>(), config.handoverLines)
    }

    @Test fun aRollbackLeavesALaterWriteInPlace() {
        val config = panel()
        val first = config.edit("sensor.first", "pinned")
        config.edit("sensor.second", "pinned")
        assertEquals(false, config.revertDashboardEntityOverrideEdit(first))
        assertEquals(KEPT + ("sensor.first" to "pinned") + ("sensor.second" to "pinned"), config.dashboardEntityOverrides)
    }

    /** The setting's own size limit bounds the row; the oldest owner's held entries go first. */
    @Test fun theSettingsLimitDropsTheOldestHeldEntriesFirst() {
        val limit = config().specOf("dashboard_entity_overrides").maxChars
        fun section(owner: String) = (0 until limit / 2 / 60).joinToString("\n") { "@$owner +sensor.${owner.takeLast(4)}_${"x".repeat(20)}_$it" }
        val oldest = dashboardEntityTargetKey(stable("a".repeat(32)), "/")
        val newer = dashboardEntityTargetKey(stable("b".repeat(32)), "/")
        val prefs = fakePreferences(mapOf(
            "ha_url" to X_URL, "home_dashboard" to "",
            "dashboard_entity_instance" to stable(X), "dashboard_entity_instance_origin" to X_URL,
            "dashboard_entity_instance_uuid" to X, "dashboard_entity_dashboard_path" to "/",
            "dashboard_entity_learning" to true,
            "dashboard_entity_overrides" to "+light.kept\n" + section(oldest) + "\n" + section(newer),
            "dashboard_entity_override_instance" to dashboardEntityTargetKey(stable(X), "/"),
        ))
        val config = panel(prefs)
        config.edit("sensor.new", "pinned")
        val raw = prefs.values["dashboard_entity_overrides"] as String
        assertEquals(true, raw.length <= limit)
        assertEquals(false, raw.contains("@$oldest "))
        assertEquals(true, raw.contains("@$newer "))
        assertEquals(mapOf("light.kept" to "pinned", "sensor.new" to "pinned"), config.dashboardEntityOverrides)
    }

    private fun config() = Config(fakePreferences().instance)

    private companion object {
        const val X_URL = "http://192.168.1.10:8123"
        const val Y_URL = "http://homeassistant.local:8123"
        const val Z_URL = "https://ha.example.net"
        const val X = "0f2b7c4a9d6e4b1f8a3c5e7d9b1a2c3d"
        const val OTHER = "9a8b7c6d5e4f40312a1b2c3d4e5f6071"
        val KEPT = mapOf("light.kept" to "pinned", "light.gone" to "forced_exclude")
    }
}
