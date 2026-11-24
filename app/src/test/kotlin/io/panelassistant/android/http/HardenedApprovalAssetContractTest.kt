package io.panelassistant.android.http

import io.panelassistant.android.testsupport.TestSources
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HardenedApprovalAssetContractTest {
    // Source-text reason: the shipped OpenAPI asset is the public contract, parsed as data.
    private val document = JSONObject(TestSources.asset("openapi.json").readText())
    private val paths = document.getJSONObject("paths")

    private fun responses(path: String): JSONObject =
        paths.getJSONObject(path).getJSONObject("post").getJSONObject("responses")

    @Test fun openApiVersionMatchesDeclaredRelease() {
        assertEquals(
            System.getProperty("hapaneld.test.declaredVersionName"),
            document.getJSONObject("info").getString("version"),
        )
    }

    @Test fun openApiRetainsPhysicalApprovalAndDebugOffProofForGuardDb() {
        val challengedPaths = setOf(
            "/api/v1/guard-db/stage",
            "/api/v1/guard-db/discard",
            "/api/v1/guard-db/arm",
            "/api/v1/guard-db/bootstrap/export",
            "/api/v1/guard-db/evidence/retire",
            "/api/v1/guard-db/arm/commit",
            "/api/v1/guard-db/refusal",
            "/api/v1/guard-db/cancel",
            "/api/v1/guard-db/action",
        )
        val documented = paths.keys().asSequence().filter { path ->
            paths.getJSONObject(path).toString().contains("ApprovalRequired")
        }.toSet()
        assertEquals(challengedPaths, documented)

        challengedPaths.forEach { path ->
            val response = responses(path)
            assertTrue(
                "$path omitted physical approval",
                response.getJSONObject("202").toString().contains("ApprovalRequired"),
            )
            assertTrue(
                "$path omitted the debug-off precondition",
                response.getJSONObject("412").getString("description").contains("security epoch"),
            )
        }
    }

    @Test fun openApiKeepsAcceptedResponsesThatRepresentRealWork() {
        val asynchronous = listOf(
            "/api/v1/profiles/select",
            "/api/v1/profiles/activate",
            "/api/v1/profiles/rollback",
            "/api/v1/config",
            "/api/v1/dashboard/clear-storage",
            "/api/v1/action",
            "/api/v1/input",
        )
        asynchronous.forEach { path ->
            assertTrue("$path omitted accepted work", responses(path).has("202"))
        }

        val inputForbidden = responses("/api/v1/input").optJSONObject("403")
        assertFalse(inputForbidden?.getString("description").orEmpty().contains("remote-input-disabled"))
        assertFalse(responses("/api/v1/inspect/start").has("409"))
    }
}
