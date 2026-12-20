package io.panelassistant.android.dashboard

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/** Replays the same language-neutral cases as Panel Assistant through the panel's production analyzer. */
@RunWith(Parameterized::class)
class EntityFilterCorpusTest(private val caseId: String, private val case: JSONObject) {
    @Test fun analyzerMatchesCorpus() {
        assertEquals("$caseId policy", DashboardConfigurationLint.ANALYZER_POLICY_VERSION,
            case.getInt("analyzer_policy_version"))
        val expected = case.getJSONObject("expected_kotlin")
        val config = case.getJSONObject("dashboard").toString()
        val catalog = strings(case.getJSONArray("catalogue_ids"))
        val metadata = case.getJSONObject("entity_metadata").let { obj ->
            obj.keys().asSequence().associateWith { obj.getJSONObject(it).toString() }
        }
        val names = case.getJSONObject("friendly_names").let { obj ->
            obj.keys().asSequence().associateWith { obj.getString(it) }
        }
        val areas = case.getJSONObject("area_registry_entities").let { obj ->
            obj.keys().asSequence().associateWith { strings(obj.getJSONArray(it)) }
        }
        val scan = EntityLearningProtocol.scanDashboard(config, case.optJSONObject("streamline_templates"))
        val lint = DashboardConfigurationLint.analyze(config, catalog, metadata, names, areas,
            case.getBoolean("registry_metadata_complete"))
        val known = (catalog + metadata.keys).map(String::lowercase)
            .filter(EntityFilterProtocol::isEntityId).toSet()

        fun ids(field: String, actual: Collection<String>) =
            assertEquals("$caseId $field", strings(expected.getJSONArray(field)), actual.toSet())
        ids("raw_scan_ids", scan.entityIds)
        ids("literal_ids", scan.entityIds.filter(catalog::contains))
        ids("known_literal_ids", scan.entityIds.filter(known::contains))
        ids("selector_ids", lint.safeEntityIds)
        // Core expands scan.targets in production. The corpus records them separately, so this
        // derivation pins the panel's literal + bounded-selector contribution before that expansion.
        ids("static_ids", deriveStaticEntityIds(scan.entityIds, catalog, emptyList(), lint.safeEntityIds))
        assertEquals("$caseId unresolved", values(expected.getJSONArray("unresolved")), scan.unresolved)
        assertEquals("$caseId targets", targets(expected.getJSONArray("targets")),
            scan.targets.map { jsonValue(JSONObject(it)) })
        assertEquals("$caseId findings", findings(expected.getJSONArray("findings")),
            findings(JSONArray(lint.issues.map { it.toJson() })))
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun cases(): List<Array<Any>> {
            val corpus = EntityFilterCorpusTest::class.java
                .getResourceAsStream("/entity-filter/entity_filter_corpus.json")!!
                .bufferedReader().use { JSONObject(it.readText()) }
            require(corpus.getInt("schema_version") == 1)
            require(corpus.getInt("analyzer_policy_version") == DashboardConfigurationLint.ANALYZER_POLICY_VERSION)
            val rows = corpus.getJSONArray("cases")
            val source = corpus.getJSONObject("source")
            require(rows.length() == source.getInt("captured_calls") + source.getInt("hand_reviewed_cases"))
            require(rows.length() > 0)
            return (0 until rows.length()).map { index ->
                val row = rows.getJSONObject(index)
                arrayOf<Any>(row.getString("id"), row)
            }.also { rows -> require(rows.map { it[0] }.distinct().size == rows.size) }
        }

        private fun values(array: JSONArray): List<String> =
            (0 until array.length()).map(array::getString)

        private fun strings(array: JSONArray): Set<String> = values(array).toSet()

        private fun targets(array: JSONArray): List<Any?> =
            (0 until array.length()).map { jsonValue(array.getJSONObject(it)) }

        private fun jsonValue(value: Any?): Any? = when (value) {
            is JSONObject -> value.keys().asSequence().associateWith { jsonValue(value.get(it)) }
            is JSONArray -> (0 until value.length()).map { jsonValue(value.get(it)) }
            JSONObject.NULL -> null
            else -> value
        }

        private fun findings(array: JSONArray): List<String> = (0 until array.length()).map { index ->
            val finding = array.getJSONObject(index)
            listOf("type", "view_path", "presentation_code", "candidate_count")
                .map { finding.get(it) }.toString()
        }.sorted()
    }
}
