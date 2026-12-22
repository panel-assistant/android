package io.panelassistant.android.device.profile

import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * `docs/profiles/schema.json` is generated from the profile field definitions, and Panel Assistant holds a
 * byte copy of it. Its `sha256` covers the file with that value left empty, so either side can tell a hand
 * edit from a generated change. A field's `required` holds wherever its own block is present, and
 * `required_blocks` names the blocks the decoder refuses a document without. Regenerate with `UPDATE_PROFILE_SCHEMA=1` on this test, then copy the file.
 */
class ProfileSchemaFileTest {
    @Test fun committedSchemaMatchesTheFieldDefinitions() {
        val file = listOf(File("docs/profiles/schema.json"), File("../docs/profiles/schema.json")).first { it.parentFile.isDirectory }
        val generated = generate()
        if (System.getenv("UPDATE_PROFILE_SCHEMA") == "1") file.writeText(generated)
        assertEquals("Regenerate docs/profiles/schema.json and copy it to Panel Assistant.", generated, file.readText())
    }

    private fun generate(): String {
        val schema = ProfileMetadata.schema
        val fields = schema.fields.joinToString(",\n") { field ->
            listOfNotNull(
                "path" to JSONObject.quote(field.path),
                "type" to JSONObject.quote(field.type),
                "required" to "${field.requiredInBlock}",
                field.enumValues.takeIf { it.isNotEmpty() }?.let { "values" to JSONArray(it).toString() },
                field.limits.minimum?.let { "minimum" to "$it" },
                field.limits.maximum?.let { "maximum" to "$it" },
                field.limits.maximumItems?.let { "maximum_items" to "$it" },
                field.limits.pattern?.let { "pattern" to JSONObject.quote(it) },
                "description" to JSONObject.quote(field.description),
            ).joinToString(", ", "    {", "}") { (key, value) -> "\"$key\": $value" }
        }
        val requiredBlocks = ProfileYaml.parse("{}").issues
            .filter { it.presentation?.code in setOf("required-mapping", "required-list") }.map { it.path }
            .filterNot { path -> schema.fields.any { it.path == path } }
        fun document(sha256: String) =
            "{\n  \"schema\": ${schema.schema},\n  \"max_bytes\": ${schema.maxBytes},\n  \"sha256\": \"$sha256\",\n  \"required_blocks\": ${JSONArray(requiredBlocks)},\n  \"fields\": [\n$fields\n  ]\n}\n"
        return document(ProfileYaml.sha256(document("")))
    }
}
