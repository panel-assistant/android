package io.panelassistant.android.http

import io.panelassistant.android.device.profile.ProfileMetadata
import io.panelassistant.android.ManageTable
import io.panelassistant.android.device.probe.PassiveProbeSnapshot
import io.panelassistant.android.device.probe.PassiveProfileReportFactory
import io.panelassistant.android.device.probe.readPassiveDeviceFacts
import io.panelassistant.android.device.profile.DeviceFacts
import io.panelassistant.android.device.profile.PassiveProfileConfidence
import io.panelassistant.android.device.profile.PassiveProfileDraft
import io.panelassistant.android.device.profile.PassiveProfileObservation
import io.panelassistant.android.device.profile.PassiveProfileReport
import io.panelassistant.android.device.profile.ProfileDraftFactory
import io.panelassistant.android.device.profile.ProfileValidator
import io.panelassistant.android.device.profile.matches
import io.panelassistant.android.device.profile.ProfileActivationPhase
import io.panelassistant.android.device.profile.ProfileActivationState
import io.panelassistant.android.device.profile.ProfileAdmin
import io.panelassistant.android.device.profile.ProfileDiff
import io.panelassistant.android.device.profile.ProfileDriverDescriptor
import io.panelassistant.android.device.profile.ProfileDriverKind
import io.panelassistant.android.device.profile.ProfileHelperAuthorityDemand
import io.panelassistant.android.device.profile.ProfileFieldDescriptor
import io.panelassistant.android.device.profile.ProfileFact
import io.panelassistant.android.device.profile.ProfileIssue
import io.panelassistant.android.device.profile.ProfileIssueSeverity
import io.panelassistant.android.device.profile.ProfileLink
import io.panelassistant.android.device.profile.ProfileMatch
import io.panelassistant.android.device.profile.ProfileMatchGroup
import io.panelassistant.android.device.profile.ProfileMatchOp
import io.panelassistant.android.device.profile.ProfileMutation
import io.panelassistant.android.device.profile.ProfileOrigin
import io.panelassistant.android.device.profile.ProfilePredicate
import io.panelassistant.android.device.profile.ProfilePresentation
import io.panelassistant.android.device.profile.ProfilePreview
import io.panelassistant.android.device.profile.ProfileRef
import io.panelassistant.android.device.profile.ProfileRisk
import io.panelassistant.android.device.profile.ProfileSchemaDescriptor
import io.panelassistant.android.device.profile.ProfileSelection
import io.panelassistant.android.device.profile.ProfileStatus
import io.panelassistant.android.device.profile.ProfileSummary
import io.panelassistant.android.device.profile.ProfileSoc
import io.panelassistant.android.device.profile.ProfileCpuCoreCluster
import io.panelassistant.android.device.profile.ProfileYaml
import io.panelassistant.android.device.profile.RuntimeProfileRegistry
import io.panelassistant.android.device.profile.TransientProfilePreferences
import io.panelassistant.android.device.profile.testProfileDocument
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import kotlin.io.path.createTempDirectory

class ProfileRoutesTest {
    @Test
    fun presentationMetadataIsAdditiveBoundedAndUnknownIssuesRemainRaw() = testApplication {
        val admin = FakeProfileAdmin()
        application { routing { route("/api/v1") { profileRoutes(ProfileRouteDependencies(admin)) } } }

        val contentTypeError = JSONObject(
            client.post("/api/v1/profiles/preview") {
                contentType(ContentType.Application.Json)
                setBody("{}")
            }.bodyAsText(),
        )
        assertEquals("yaml-content-type-required", contentTypeError.getString("error"))
        assertEquals("yaml-content-type-required", contentTypeError.getString("presentation_code"))
        assertEquals(0, contentTypeError.getJSONObject("presentation_params").length())

        val preview = JSONObject(
            client.post("/api/v1/profiles/preview") {
                contentType(ContentType.parse("application/yaml"))
                setBody("presentation-test")
            }.bodyAsText(),
        )
        val known = preview.getJSONArray("issues").getJSONObject(0)
        assertEquals("Original compatibility prose.", known.getString("message"))
        assertEquals("unknown-value", known.getString("presentation_code"))
        assertEquals("opaque", known.getJSONObject("presentation_params").getString("value"))
        val raw = preview.getJSONArray("issues").getJSONObject(1)
        assertEquals("Arbitrary failure remains raw.", raw.getString("message"))
        assertFalse(raw.has("presentation_code"))
        assertFalse(raw.has("presentation_params"))
    }

    @Test
    fun presentationContractRejectsUnknownCodesMissingOrExtraParametersAndOversizedValues() {
        assertTrue(runCatching { ProfilePresentation("Not Stable") }.isFailure)
        assertTrue(runCatching { ProfilePresentation("unknown-value") }.isFailure)
        assertTrue(runCatching { ProfilePresentation("invalid-json", mapOf("value" to "extra")) }.isFailure)
        assertTrue(runCatching { ProfilePresentation("unknown-value", mapOf("value" to "x".repeat(513))) }.isFailure)
    }

    @Test
    fun plainTextCompatibilityErrorsExposeAdditivePresentationHeaders() = testApplication {
        application {
            routing {
                route("/api/v1") { profileRoutes(ProfileRouteDependencies(FakeProfileAdmin())) }
            }
        }

        val response = client.get("/api/v1/profiles/template")
        assertEquals(HttpStatusCode.NotImplemented, response.status)
        assertEquals("profile template unavailable\n", response.bodyAsText())
        assertEquals("profile-template-unavailable", response.headers["X-Profile-Presentation-Code"])
        assertEquals("{}", response.headers["X-Profile-Presentation-Params"])
    }

    @Test
    fun catalogSchemaAndDriversExposeOnlyStableAuthoringMetadata() = testApplication {
        val admin = FakeProfileAdmin()
        application { routing { route("/api/v1") { profileRoutes(ProfileRouteDependencies(admin)) } } }

        val response = client.get("/api/v1/profiles")
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
        val body = JSONObject(response.bodyAsText())
        assertEquals(3L, body.getLong("catalog_revision"))
        assertEquals(2, body.getJSONArray("profiles").length())
        val local = body.getJSONArray("profiles").getJSONObject(1)
        assertTrue(local.getBoolean("compatible"))
        assertEquals(0, local.getJSONArray("issues").length())
        val bundled = body.getJSONArray("profiles").getJSONObject(0)
        assertTrue(bundled.getBoolean("last_known_good"))
        assertEquals("0.1.0", bundled.getString("content_version"))
        assertEquals("draft", bundled.getString("maturity"))
        assertEquals("Test SoC", local.getJSONObject("soc").getString("model"))
        assertEquals("Arm Cortex-A55", local.getJSONObject("soc").getJSONArray("cpu_cores").getJSONObject(0).getString("architecture"))
        assertEquals("Product page", local.getJSONArray("links").getJSONObject(0).getString("label"))
        assertFalse(response.bodyAsText().contains("consent", ignoreCase = true))
        assertFalse(response.bodyAsText().contains("readiness", ignoreCase = true))

        val schema = JSONObject(client.get("/api/v1/profiles/schema").bodyAsText())
        assertEquals(1, schema.getInt("schema"))
        assertEquals(64, schema.getInt("max_bytes"))
        assertEquals("identity.id", schema.getJSONArray("fields").getJSONObject(0).getString("path"))

        val drivers = JSONObject(client.get("/api/v1/profiles/drivers").bodyAsText()).getJSONArray("drivers")
        assertEquals("relay", drivers.getJSONObject(0).getString("kind"))
        assertTrue(drivers.getJSONObject(0).getBoolean("privileged"))
    }

    @Test
    fun catalogReportsTheHighestPriorityMatchingRuleOnlyWhenRequested() = testApplication {
        fun devicePredicate() = ProfilePredicate(ProfileFact.DEVICE, ProfileMatchOp.EQUALS, listOf("test-device"))
        val unmatched = ProfilePredicate(ProfileFact.MODEL, ProfileMatchOp.EQUALS, listOf("other-panel"))
        val model = ProfilePredicate(ProfileFact.MODEL, ProfileMatchOp.STARTS_WITH, listOf("other", "test-", "test-panel"))
        val firmware = ProfilePredicate(ProfileFact.PRODUCT_VERSION, ProfileMatchOp.CONTAINS, listOf("fw-1"))
        val matched = testProfileDocument(id = "matched").copy(
            match = ProfileMatch(
                any = listOf(
                    ProfileMatchGroup(1000, listOf(devicePredicate(), unmatched)),
                    ProfileMatchGroup(100, listOf(devicePredicate())),
                    ProfileMatchGroup(900, listOf(model, devicePredicate(), firmware)),
                    ProfileMatchGroup(900, listOf(devicePredicate())),
                ),
            ),
        )
        val other = testProfileDocument(id = "other", facts = DeviceFacts("other-panel", "test-device", "fw-1"))
        val generic = testProfileDocument(id = "generic", fallback = true)
        val bundled = listOf(matched, other, generic).associate { "${it.id}.yaml" to ProfileYaml.serialize(it) }
        val directory = createTempDirectory("profile-route-match").toFile()
        try {
            val registry = RuntimeProfileRegistry(
                filesDir = directory,
                preferences = TransientProfilePreferences(),
                bundledLoader = { bundled },
                facts = DeviceFacts("Test-Panel", "Test-Device", "OEM-FW-1"),
                coreVersion = "1.0.0",
                clock = { 0L },
            )
            val table = ManageTable()
            application {
                paneldRoot({ emptySet() }, { false }, { "/setup" }) {
                    serveOperations(table)
                    route("/api/v1") { profileRoutes(ProfileRouteDependencies(registry)) }
                    socketDoorOnto(table)
                }
            }

            fun rows(body: JSONObject): Map<String, JSONObject> {
                val profiles = body.getJSONArray("profiles")
                return (0 until profiles.length()).map(profiles::getJSONObject)
                    .associateBy { it.getJSONObject("ref").getString("id") }
            }

            suspend fun restCatalog(query: String = ""): JSONObject {
                val response = client.get("/api/v1/profiles$query")
                assertEquals(HttpStatusCode.OK, response.status)
                return JSONObject(response.bodyAsText())
            }

            suspend fun managedCatalog(args: JSONObject = JSONObject()): JSONObject {
                val reply = socketRequest("profiles", args)
                assertEquals(reply.toString(), "applied", reply.getString("outcome"))
                return reply.getJSONObject("result")
            }

            for (default in listOf(restCatalog(), managedCatalog(), managedCatalog(JSONObject().put("include_matched_rule", "0")))) {
                val defaultRows = rows(default)
                assertTrue(defaultRows.getValue("matched").getBoolean("matches_this_device"))
                assertFalse(default.toString(), defaultRows.values.any { it.has("matched_rule") })
            }

            val body = managedCatalog(JSONObject().put("include_matched_rule", "1"))
            val byId = rows(body)
            assertEquals(body.toString(), setOf("matched", "other", "generic"), byId.keys)
            val row = byId.getValue("matched")
            assertTrue(row.getBoolean("matches_this_device"))
            assertTrue(row.toString(), row.has("matched_rule"))
            val rule = row.getJSONObject("matched_rule")
            val restRule = rows(restCatalog("?include_matched_rule=1")).getValue("matched").getJSONObject("matched_rule")
            assertEquals(rule.toString(), restRule.toString())
            assertEquals(900, rule.getInt("priority"))
            val predicates = rule.getJSONArray("predicates")
            val actual = (0 until predicates.length()).map { index ->
                val predicate = predicates.getJSONObject(index)
                listOf("field", "op", "value", "actual").map(predicate::getString)
            }
            assertEquals(
                listOf(
                    listOf("model", "starts_with", "test-", "test-panel"),
                    listOf("device", "equals", "test-device", "test-device"),
                    listOf("product_version", "contains", "fw-1", "oem-fw-1"),
                ),
                actual,
            )
            for (id in listOf("other", "generic")) {
                val nonmatch = byId.getValue(id)
                assertFalse(nonmatch.getBoolean("matches_this_device"))
                assertFalse(nonmatch.has("matched_rule"))
            }
            assertEquals("matched", body.getJSONObject("active").getJSONObject("ref").getString("id"))
            assertFalse(body.getJSONObject("active").has("matched_rule"))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun yamlRoutesEnforceContentTypeBoundsPreviewTokenAndExactRevisionExport() = testApplication {
        val admin = FakeProfileAdmin()
        application { routing { route("/api/v1") { profileRoutes(ProfileRouteDependencies(admin)) } } }

        assertEquals(
            HttpStatusCode.UnsupportedMediaType,
            client.post("/api/v1/profiles/preview") { contentType(ContentType.Application.Json); setBody("{}") }.status,
        )
        assertEquals(
            HttpStatusCode.PayloadTooLarge,
            client.post("/api/v1/profiles/preview") {
                contentType(ContentType.parse("application/yaml"))
                setBody("x".repeat(65))
            }.status,
        )
        assertEquals(
            HttpStatusCode.BadRequest,
            client.post("/api/v1/profiles/preview") {
                contentType(ContentType.parse("application/yaml"))
                setBody(byteArrayOf(0xc3.toByte(), 0x28))
            }.status,
        )

        val yaml = "schema: 2\nid: imported.test\n"
        val previewResponse = client.post("/api/v1/profiles/preview") {
            contentType(ContentType.parse("application/yaml"))
            setBody(yaml)
        }
        assertEquals(HttpStatusCode.OK, previewResponse.status)
        val preview = JSONObject(previewResponse.bodyAsText())
        assertEquals("preview-token", preview.getString("preview_token"))
        assertTrue(preview.getBoolean("compatible"))
        assertEquals("identity.id", preview.getJSONArray("diff_from_active").getJSONObject(0).getString("path"))

        assertEquals(
            HttpStatusCode.BadRequest,
            client.post("/api/v1/profiles/import") {
                contentType(ContentType.parse("application/yaml")); setBody(yaml)
            }.status,
        )
        val imported = client.post("/api/v1/profiles/import") {
            contentType(ContentType.parse("application/yaml"))
            header("X-Profile-Preview-Token", "preview-token")
            setBody(yaml)
        }
        assertEquals(HttpStatusCode.OK, imported.status)
        val importedBody = JSONObject(imported.bodyAsText())
        val importedRef = importedBody.getJSONObject("imported_ref")
        assertEquals(sha256(yaml), importedRef.getString("revision"))
        assertEquals("profile-imported", importedBody.getString("presentation_code"))
        assertEquals("imported.test", importedBody.getJSONObject("presentation_params").getString("display_name"))
        assertEquals(yaml, admin.importedYaml)

        val exported = client.get("/api/v1/profiles/${admin.bundled.ref.id}/revisions/${admin.bundled.ref.revision}")
        assertEquals(HttpStatusCode.OK, exported.status)
        assertEquals("application/yaml", exported.headers[HttpHeaders.ContentType])
        assertTrue(exported.headers[HttpHeaders.ContentDisposition].orEmpty().endsWith(".yaml\""))
        assertEquals(admin.bundledYaml, exported.bodyAsText())
        assertEquals(
            HttpStatusCode.BadRequest,
            client.get("/api/v1/profiles/bad%2Fid/revisions/not-a-hash").status,
        )
    }

    @Test
    fun incompatiblePreviewProjectionSuppressesNavigationLinks() = testApplication {
        val admin = FakeProfileAdmin().apply { previewCompatible = false }
        application { routing { route("/api/v1") { profileRoutes(ProfileRouteDependencies(admin)) } } }

        val response = client.post("/api/v1/profiles/preview") {
            contentType(ContentType.parse("application/yaml"))
            setBody("schema: 2\nid: invalid.test\n")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val preview = JSONObject(response.bodyAsText())
        assertFalse(preview.getBoolean("compatible"))
        assertFalse(preview.getJSONObject("summary").getBoolean("compatible"))
        assertEquals(0, preview.getJSONObject("summary").getJSONArray("links").length())
    }

    @Test
    fun previewAndImportRoutesRefuseHomeAssistantSignInSettingDefaults() = testApplication {
        val directory = createTempDirectory("profile-routes-signin").toFile()
        try {
            val generic = ProfileYaml.serialize(testProfileDocument(id = "generic", fallback = true))
            val facts = DeviceFacts("test-panel", "test-device", "fw-1")
            val registry = RuntimeProfileRegistry(
                filesDir = directory,
                preferences = TransientProfilePreferences(),
                bundledLoader = { mapOf("generic.yaml" to generic) },
                facts = facts,
                coreVersion = "1.1.0",
                clock = { 1_000_000L },
            )
            application { routing { route("/api/v1") { profileRoutes(ProfileRouteDependencies(registry)) } } }

            val cleanYaml = ProfileYaml.serialize(
                testProfileDocument(facts = facts).copy(settingDefaults = mapOf("dashboard_zoom" to 85)),
            )
            val cleanPreview = JSONObject(
                client.post("/api/v1/profiles/preview") {
                    contentType(ContentType.parse("application/yaml"))
                    setBody(cleanYaml)
                }.bodyAsText(),
            )
            assertTrue(cleanPreview.getBoolean("compatible"))
            val cleanToken = cleanPreview.getString("preview_token")

            val signinYaml = ProfileYaml.serialize(
                testProfileDocument(facts = facts).copy(
                    settingDefaults = mapOf(
                        "ha_url" to "https://ha.example:8123",
                        "ha_token" to "secret-token",
                    ),
                ),
            )
            val previewResponse = client.post("/api/v1/profiles/preview") {
                contentType(ContentType.parse("application/yaml"))
                setBody(signinYaml)
            }
            assertEquals(HttpStatusCode.OK, previewResponse.status)
            val preview = JSONObject(previewResponse.bodyAsText())
            assertFalse(preview.getBoolean("compatible"))
            assertFalse(preview.has("preview_token") && !preview.isNull("preview_token"))
            val issues = preview.getJSONArray("issues")
            val paths = (0 until issues.length()).map { issues.getJSONObject(it).getString("path") }.toSet()
            assertEquals(setOf("setting_defaults.ha_url", "setting_defaults.ha_token"), paths)
            assertTrue((0 until issues.length()).all {
                issues.getJSONObject(it).getString("message").contains("sign-in or credential")
            })

            val importResponse = client.post("/api/v1/profiles/import") {
                contentType(ContentType.parse("application/yaml"))
                header("X-Profile-Preview-Token", cleanToken)
                setBody(signinYaml)
            }
            assertEquals(HttpStatusCode.Conflict, importResponse.status)
            assertFalse(JSONObject(importResponse.bodyAsText()).getBoolean("ok"))
            assertEquals(1, registry.list().size)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun activationRollbackAndDeleteRequireConfirmationAndCatalogCompareAndSet() = testApplication {
        val admin = FakeProfileAdmin()
        var restarts = 0
        application {
            routing {
                route("/api/v1") {
                    profileRoutes(ProfileRouteDependencies(admin, requestRestart = { restarts++; true }))
                }
            }
        }

        val selection = """{"id":"${admin.local.ref.id}","revision":"${admin.local.ref.revision}","expected_catalog_revision":3}"""
        assertEquals(HttpStatusCode.Conflict, postJson("/api/v1/profiles/activate", selection).status)
        assertEquals(0, admin.selections.size)

        val stale = """{"id":"${admin.local.ref.id}","revision":"${admin.local.ref.revision}","expected_catalog_revision":2,"confirm":true}"""
        assertEquals(HttpStatusCode.Conflict, postJson("/api/v1/profiles/activate", stale).status)
        assertEquals(0, restarts)

        val activate = selection.dropLast(1) + ",\"confirm\":true}"
        val accepted = postJson("/api/v1/profiles/activate", activate)
        assertEquals(HttpStatusCode.Accepted, accepted.status)
        assertEquals(1, restarts)
        assertEquals(ProfileSelection.Pinned(admin.local.ref), admin.selections.last())

        val automatic = """{"auto":true,"expected_catalog_revision":3,"confirm":true}"""
        assertEquals(HttpStatusCode.Accepted, postJson("/api/v1/profiles/select", automatic).status)
        assertEquals(ProfileSelection.Auto, admin.selections.last())
        assertEquals(2, restarts)

        val wrongRollback = """{"expected_catalog_revision":2,"confirm":true}"""
        assertEquals(HttpStatusCode.Conflict, postJson("/api/v1/profiles/rollback", wrongRollback).status)
        val rollback = """{"expected_catalog_revision":3,"confirm":true}"""
        assertEquals(HttpStatusCode.Accepted, postJson("/api/v1/profiles/rollback", rollback).status)
        assertEquals(ProfileSelection.Pinned(admin.bundled.ref), admin.selections.last())

        val deleteWithoutConfirmation = """{"id":"${admin.local.ref.id}","revision":"${admin.local.ref.revision}","expected_catalog_revision":3}"""
        assertEquals(HttpStatusCode.Conflict, postJson("/api/v1/profiles/delete", deleteWithoutConfirmation).status)
        val delete = deleteWithoutConfirmation.dropLast(1) + ",\"confirm\":true}"
        assertEquals(HttpStatusCode.OK, postJson("/api/v1/profiles/delete", delete).status)
        assertEquals(admin.local.ref, admin.deleted)
    }

    @Test
    fun selectActivateAndDeleteAcceptFlatOrNestedRefRejectBothOrNeitherAndRollbackIgnoresAnySuppliedRef() = testApplication {
        val admin = FakeProfileAdmin()
        application { routing { route("/api/v1") { profileRoutes(ProfileRouteDependencies(admin)) } } }
        val id = admin.local.ref.id
        val revision = admin.local.ref.revision

        // flat form: works on /select
        val flat = """{"id":"$id","revision":"$revision","expected_catalog_revision":3,"confirm":true}"""
        assertEquals(HttpStatusCode.Accepted, postJson("/api/v1/profiles/select", flat).status)
        assertEquals(ProfileSelection.Pinned(admin.local.ref), admin.selections.last())

        // nested form: works identically on /activate (the alias)
        val nested = """{"ref":{"id":"$id","revision":"$revision"},"expected_catalog_revision":3,"confirm":true}"""
        assertEquals(HttpStatusCode.Accepted, postJson("/api/v1/profiles/activate", nested).status)
        assertEquals(ProfileSelection.Pinned(admin.local.ref), admin.selections.last())

        // both forms at once: rejected distinctly from a malformed ref
        val both = """{"id":"$id","revision":"$revision","ref":{"id":"$id","revision":"$revision"},"expected_catalog_revision":3,"confirm":true}"""
        val bothResponse = postJson("/api/v1/profiles/select", both)
        assertEquals(HttpStatusCode.BadRequest, bothResponse.status)
        assertEquals("profile-ref-both-forms-supplied", JSONObject(bothResponse.bodyAsText()).getString("error"))

        // neither form: unchanged pre-existing rejection
        val neither = """{"expected_catalog_revision":3,"confirm":true}"""
        val neitherResponse = postJson("/api/v1/profiles/select", neither)
        assertEquals(HttpStatusCode.BadRequest, neitherResponse.status)
        assertEquals("invalid-profile-ref", JSONObject(neitherResponse.bodyAsText()).getString("error"))

        // nested with a wrong revision: rejected as a malformed ref, not silently accepted
        val nestedWrongRevision = """{"ref":{"id":"$id","revision":"not-a-hash"},"expected_catalog_revision":3,"confirm":true}"""
        val wrongRevisionResponse = postJson("/api/v1/profiles/select", nestedWrongRevision)
        assertEquals(HttpStatusCode.BadRequest, wrongRevisionResponse.status)
        assertEquals("invalid-profile-ref", JSONObject(wrongRevisionResponse.bodyAsText()).getString("error"))

        val selectionsBeforeDelete = admin.selections.size

        // /delete: same five cases
        val deleteFlat = """{"id":"$id","revision":"$revision","expected_catalog_revision":3,"confirm":true}"""
        assertEquals(HttpStatusCode.OK, postJson("/api/v1/profiles/delete", deleteFlat).status)
        assertEquals(admin.local.ref, admin.deleted)

        admin.deleted = null
        val deleteNested = """{"ref":{"id":"$id","revision":"$revision"},"expected_catalog_revision":3,"confirm":true}"""
        assertEquals(HttpStatusCode.OK, postJson("/api/v1/profiles/delete", deleteNested).status)
        assertEquals(admin.local.ref, admin.deleted)

        val deleteBoth = """{"id":"$id","revision":"$revision","ref":{"id":"$id","revision":"$revision"},"expected_catalog_revision":3,"confirm":true}"""
        val deleteBothResponse = postJson("/api/v1/profiles/delete", deleteBoth)
        assertEquals(HttpStatusCode.BadRequest, deleteBothResponse.status)
        assertEquals("profile-ref-both-forms-supplied", JSONObject(deleteBothResponse.bodyAsText()).getString("error"))

        val deleteNeither = """{"expected_catalog_revision":3,"confirm":true}"""
        val deleteNeitherResponse = postJson("/api/v1/profiles/delete", deleteNeither)
        assertEquals(HttpStatusCode.BadRequest, deleteNeitherResponse.status)
        assertEquals("invalid-delete-request", JSONObject(deleteNeitherResponse.bodyAsText()).getString("error"))

        val deleteWrongRevision = """{"ref":{"id":"$id","revision":"not-a-hash"},"expected_catalog_revision":3,"confirm":true}"""
        val deleteWrongRevisionResponse = postJson("/api/v1/profiles/delete", deleteWrongRevision)
        assertEquals(HttpStatusCode.BadRequest, deleteWrongRevisionResponse.status)
        assertEquals("invalid-delete-request", JSONObject(deleteWrongRevisionResponse.bodyAsText()).getString("error"))

        assertEquals(selectionsBeforeDelete, admin.selections.size)

        // /rollback is audited for the same asymmetry and found not applicable: it never reads a
        // client-supplied ref (any id/revision/ref fields are ignored) and always targets the
        // server-recorded last-known-good.
        val rollbackWithIgnoredRef = """{"id":"$id","revision":"$revision","ref":{"id":"$id","revision":"$revision"},"expected_catalog_revision":3,"confirm":true}"""
        assertEquals(HttpStatusCode.Accepted, postJson("/api/v1/profiles/rollback", rollbackWithIgnoredRef).status)
        assertEquals(ProfileSelection.Pinned(admin.bundled.ref), admin.selections.last())
    }

    @Test
    fun activationIsAbortedWhenDestructiveLaneIsBusyOrRestartSchedulingFails() = testApplication {
        val admin = FakeProfileAdmin()
        var aborts = 0
        var restartAllowed = false
        var scheduleAccepted = true
        var abortPersisted = true
        application {
            routing {
                route("/api/v1") {
                    profileRoutes(
                        ProfileRouteDependencies(
                            admin = admin,
                            requestRestart = { scheduleAccepted },
                            restartAllowed = { restartAllowed },
                            abortPendingRestart = { aborts++; abortPersisted },
                        ),
                    )
                }
            }
        }
        val request = """{"id":"${admin.local.ref.id}","revision":"${admin.local.ref.revision}","expected_catalog_revision":3,"confirm":true}"""

        val busy = postJson("/api/v1/profiles/activate", request)
        assertEquals(HttpStatusCode.ServiceUnavailable, busy.status)
        assertEquals("destructive-operation-in-progress", JSONObject(busy.bodyAsText()).getString("error"))
        assertEquals(1, aborts)

        restartAllowed = true
        scheduleAccepted = false
        val unavailable = postJson("/api/v1/profiles/activate", request)
        assertEquals(HttpStatusCode.ServiceUnavailable, unavailable.status)
        assertEquals("profile-restart-unavailable", JSONObject(unavailable.bodyAsText()).getString("error"))
        assertEquals(2, aborts)

        abortPersisted = false
        val latent = postJson("/api/v1/profiles/activate", request)
        assertEquals(HttpStatusCode.ServiceUnavailable, latent.status)
        val latentBody = JSONObject(latent.bodyAsText())
        assertEquals("profile-activation-abort-persist-failed", latentBody.getString("error"))
        assertTrue(latentBody.getBoolean("activation_pending"))
        assertTrue(latentBody.getString("message").contains("could not cancel the switch"))
        assertEquals(3, aborts)
    }

    @Test fun restartRejectionDistinguishesDurableAbortFailureForRestoreCallers() {
        val recovered = rejectFailedProfileRestart(
            restartAllowed = true,
            requestRestart = { false },
            abortPendingRestart = { true },
        )
        assertEquals("profile-restart-unavailable", recovered?.error)
        assertTrue(recovered!!.abortPersisted)

        val latent = rejectFailedProfileRestart(
            restartAllowed = true,
            requestRestart = { false },
            abortPendingRestart = { false },
        )
        assertEquals("profile-activation-abort-persist-failed", latent?.error)
        assertFalse(latent!!.abortPersisted)
        assertTrue(latent.message.contains("could not cancel the switch"))
    }

    @Test
    fun passiveDraftAndProbeUseOnlyInjectedReadOnlyProviderAndSanitizedProjection() = testApplication {
        val admin = FakeProfileAdmin()
        val report = PassiveProfileReport(
            generatedAtEpochMs = 123,
            facts = DeviceFacts("model", "device", "version"),
            observations = listOf(
                PassiveProfileObservation("display.width", "1280", "android-display", PassiveProfileConfidence.OBSERVED),
            ),
        )
        var probes = 0
        application {
            routing {
                route("/api/v1") {
                    profileRoutes(
                        ProfileRouteDependencies(
                            admin,
                            readOnly = ProfileRouteReadOnlyProviders(
                                template = { "schema: 2\n" },
                                deviceDraft = { PassiveProfileDraft("schema: 2\n# TODO\n", report, emptyList()) },
                                latestReport = { report },
                                probe = { probes++; report },
                            ),
                        ),
                    )
                }
            }
        }

        assertEquals("schema: 2\n", client.get("/api/v1/profiles/template").bodyAsText())
        assertEquals("schema: 2\n# TODO\n", client.get("/api/v1/profiles/device-draft").bodyAsText())
        val latest = JSONObject(client.get("/api/v1/profiles/report").bodyAsText())
        assertEquals("", latest.getJSONObject("facts").getString("lineage_device"))
        assertEquals("", latest.getJSONObject("facts").getString("system_device"))
        assertEquals("observed", latest.getJSONArray("items").getJSONObject(0).getString("status"))
        val probe = client.post("/api/v1/profiles/probe") {
            contentType(ContentType.parse("application/yaml")); setBody("schema: 2\n")
        }
        assertEquals(HttpStatusCode.OK, probe.status)
        assertNotNull(JSONObject(probe.bodyAsText()).getJSONObject("report"))
        assertEquals(1, probes)
    }

    @Test
    fun passiveReportProbeAndDraftRoutesExposeControlledLineageAndSystemDeviceFacts() = testApplication {
        val admin = FakeProfileAdmin()
        val lineageFacts = readPassiveDeviceFacts(
            model = "Lenovo StarView",
            device = "starfire",
            buildDisplay = "lineage_starfire-userdebug 8.1.0",
            systemProp = { key ->
                when (key) {
                    "ro.lineage.device" -> "starfire"
                    "ro.product.system.device" -> "cronos"
                    else -> ""
                }
            },
        )
        val realReport = PassiveProfileReportFactory.create(
            PassiveProbeSnapshot(
                generatedAtEpochMs = 789L,
                facts = lineageFacts,
                androidSdk = 27,
                abis = listOf("armeabi-v7a"),
                board = "msm8953",
                hardware = "qcom",
                widthPx = 1280,
                heightPx = 800,
                densityDpi = 260,
                sensors = emptySet(),
                ledJniReadable = false,
                ws2812PwmReadable = false,
                sysfsRgbReadable = false,
                cpuGovernors = emptyList(),
            ),
        )
        application {
            routing {
                route("/api/v1") {
                    profileRoutes(
                        ProfileRouteDependencies(
                            admin,
                            readOnly = ProfileRouteReadOnlyProviders(
                                template = { ProfileDraftFactory.create(realReport.facts, realReport).rawYaml },
                                deviceDraft = { ProfileDraftFactory.fromReport(realReport) },
                                latestReport = { realReport },
                                probe = { realReport },
                            ),
                        ),
                    )
                }
            }
        }

        val reportBody = JSONObject(client.get("/api/v1/profiles/report").bodyAsText())
        val reportFacts = reportBody.getJSONObject("facts")
        assertEquals("starfire", reportFacts.getString("lineage_device"))
        assertEquals("cronos", reportFacts.getString("system_device"))
        val items = (0 until reportBody.getJSONArray("items").length()).map { reportBody.getJSONArray("items").getJSONObject(it) }
        assertEquals("starfire", items.single { it.getString("path") == "match.any[].all[].field = lineage_device" }.getString("value"))
        assertEquals("cronos", items.single { it.getString("path") == "match.any[].all[].field = system_device" }.getString("value"))

        val probeBody = JSONObject(
            client.post("/api/v1/profiles/probe") {
                contentType(ContentType.parse("application/yaml")); setBody("schema: 2\n")
            }.bodyAsText(),
        )
        val probeFacts = probeBody.getJSONObject("report").getJSONObject("facts")
        assertEquals("starfire", probeFacts.getString("lineage_device"))
        assertEquals("cronos", probeFacts.getString("system_device"))

        for (path in listOf("/api/v1/profiles/device-draft", "/api/v1/profiles/template")) {
            val yaml = client.get(path).bodyAsText()
            val parsed = ProfileYaml.parse(yaml).document!!
            assertTrue("$path draft must be valid", ProfileValidator.validate(parsed, "1.0.0", bundled = false).isEmpty())
            val predicates = parsed.match.any.single().all
            assertTrue(ProfilePredicate(ProfileFact.LINEAGE_DEVICE, ProfileMatchOp.EQUALS, listOf("starfire")) in predicates)
            assertTrue(ProfilePredicate(ProfileFact.SYSTEM_DEVICE, ProfileMatchOp.EQUALS, listOf("cronos")) in predicates)
            assertTrue(parsed.matches(lineageFacts))
            assertFalse(parsed.matches(lineageFacts.copy(lineageDevice = "")))
            assertFalse(parsed.matches(lineageFacts.copy(systemDevice = "")))
        }
    }

    @Test
    fun draftAndTemplateRoutesDistinguishLineageOnlyFromSystemOnlyIds() = testApplication {
        val admin = FakeProfileAdmin()
        var currentFacts = readPassiveDeviceFacts(
            model = "Panel X",
            device = "board_x",
            systemProp = { key -> if (key == "ro.lineage.device") "cronos" else "" },
        )
        fun currentReport() = PassiveProfileReportFactory.create(
            PassiveProbeSnapshot(
                generatedAtEpochMs = 800L,
                facts = currentFacts,
                androidSdk = 30,
                abis = listOf("armeabi-v7a"),
                board = "mt8163",
                hardware = "mt8163",
                widthPx = 960,
                heightPx = 480,
                densityDpi = 160,
                sensors = emptySet(),
                ledJniReadable = false,
                ws2812PwmReadable = false,
                sysfsRgbReadable = false,
                cpuGovernors = emptyList(),
            ),
        )
        application {
            routing {
                route("/api/v1") {
                    profileRoutes(
                        ProfileRouteDependencies(
                            admin,
                            readOnly = ProfileRouteReadOnlyProviders(
                                template = {
                                    val report = currentReport()
                                    ProfileDraftFactory.create(report.facts, report).rawYaml
                                },
                                deviceDraft = { ProfileDraftFactory.fromReport(currentReport()) },
                            ),
                        ),
                    )
                }
            }
        }

        val lineageOnlyDraftId = ProfileYaml.parse(client.get("/api/v1/profiles/device-draft").bodyAsText()).document!!.id
        val lineageOnlyTemplateId = ProfileYaml.parse(client.get("/api/v1/profiles/template").bodyAsText()).document!!.id
        assertEquals(lineageOnlyDraftId, lineageOnlyTemplateId)

        currentFacts = readPassiveDeviceFacts(
            model = "Panel X",
            device = "board_x",
            systemProp = { key -> if (key == "ro.product.system.device") "cronos" else "" },
        )
        val systemOnlyDraftId = ProfileYaml.parse(client.get("/api/v1/profiles/device-draft").bodyAsText()).document!!.id
        val systemOnlyTemplateId = ProfileYaml.parse(client.get("/api/v1/profiles/template").bodyAsText()).document!!.id
        assertEquals(systemOnlyDraftId, systemOnlyTemplateId)
        assertTrue(
            "HTTP device-draft must not emit the same ID for lineage-only and system-only facts",
            lineageOnlyDraftId != systemOnlyDraftId,
        )

        currentFacts = readPassiveDeviceFacts(
            model = "Panel X",
            device = "board_x",
            systemProp = { key -> if (key == "ro.lineage.device") "cronos|system_device=starfire" else "" },
        )
        val embeddedDelimiterDraftId = ProfileYaml.parse(client.get("/api/v1/profiles/device-draft").bodyAsText()).document!!.id
        currentFacts = readPassiveDeviceFacts(
            model = "Panel X",
            device = "board_x",
            systemProp = { key ->
                when (key) {
                    "ro.lineage.device" -> "cronos"
                    "ro.product.system.device" -> "starfire"
                    else -> ""
                }
            },
        )
        val separateFieldsDraftId = ProfileYaml.parse(client.get("/api/v1/profiles/device-draft").bodyAsText()).document!!.id
        assertTrue(
            "HTTP device-draft must not collide on delimiter-bearing lineage_device values",
            embeddedDelimiterDraftId != separateFieldsDraftId,
        )
    }

    @Test
    fun theSocketCarriesTheYamlBodyAndPreviewTokenThePageSendsAsArguments() = testApplication {
        val admin = FakeProfileAdmin()
        val table = io.panelassistant.android.ManageTable()
        application {
            paneldRoot({ emptySet() }, { false }, { "/setup" }) {
                serveOperations(table)
                route("/api/v1") { profileRoutes(ProfileRouteDependencies(admin)) }
                socketDoorOnto(table)
            }
        }
        val yaml = "schema: 2\nid: imported.test\n"

        val refused = socketRequest("profiles.import", JSONObject().put("body", yaml))
        val imported = socketRequest("profiles.import", JSONObject().put("body", yaml).put("preview_token", "preview-token"))

        assertEquals("refused", refused.getString("outcome"))
        assertEquals(imported.toString(), "applied", imported.getString("outcome"))
        assertEquals("profile-imported", imported.getJSONObject("result").getString("presentation_code"))
        assertEquals(yaml, admin.importedYaml)
    }

    private suspend fun io.ktor.server.testing.ApplicationTestBuilder.postJson(path: String, body: String) =
        client.post(path) { contentType(ContentType.Application.Json); setBody(body) }

    @Test
    fun schemaAndDriversExposeWs2812StripAuthoring() = testApplication {
        val admin = object : ProfileAdmin by FakeProfileAdmin() {
            override fun schema() = ProfileMetadata.schema
            override fun drivers() = ProfileMetadata.drivers
        }
        application { routing { route("/api/v1") { profileRoutes(ProfileRouteDependencies(admin)) } } }

        val fields = JSONObject(client.get("/api/v1/profiles/schema").bodyAsText()).getJSONArray("fields")
        val countField = (0 until fields.length()).map(fields::getJSONObject)
            .single { it.getString("path") == "hardware.led.count" }
        assertEquals("integer", countField.getString("type"))
        assertFalse(countField.getBoolean("required"))
        // The served flag is the decoder's: required inside an optional block, optional where a default is taken.
        val served = (0 until fields.length()).map(fields::getJSONObject).associate { it.getString("path") to it.getBoolean("required") }
        assertEquals(true, served["soc.model"])
        assertEquals(false, served["metadata.maturity"])

        val drivers = JSONObject(client.get("/api/v1/profiles/drivers").bodyAsText()).getJSONArray("drivers")
        val strip = (0 until drivers.length()).map(drivers::getJSONObject)
            .single { it.getString("id") == "led.ws2812-pwm" }
        assertEquals("led", strip.getString("kind"))
        assertTrue(strip.getString("description").contains("/dev/ws2812_pwm"))
        assertFalse(strip.getBoolean("privileged"))
    }

    private class FakeProfileAdmin : ProfileAdmin {
        val bundled = summary("generic", "b".repeat(64), ProfileOrigin.BUNDLED, active = true)
        var local = summary("local.test", "a".repeat(64), ProfileOrigin.IMPORTED, selected = true)
        val bundledYaml = "schema: 2\nid: generic\n"
        var importedYaml: String? = null
        val selections = mutableListOf<ProfileSelection>()
        var deleted: ProfileRef? = null
        var previewCompatible = true
        private var profiles = mutableListOf(bundled, local)

        override fun schema() = ProfileSchemaDescriptor(
            schema = 1,
            maxBytes = 64,
            fields = listOf(ProfileFieldDescriptor("identity.id", "string", required = true, description = "Stable id")),
        )

        override fun drivers() = listOf(
            ProfileDriverDescriptor(
                "relay.sysfs",
                ProfileDriverKind.RELAY,
                "Compiled relay driver",
                privileged = true,
                helperDemand = ProfileHelperAuthorityDemand.NONE,
            ),
        )

        override fun status() = ProfileStatus(
            catalogRevision = 3,
            selection = ProfileSelection.Pinned(local.ref),
            active = bundled,
            activation = ProfileActivationState(
                phase = ProfileActivationPhase.ACTIVE,
                generation = 8,
                previous = ProfileSelection.Pinned(bundled.ref),
                desired = ProfileSelection.Pinned(local.ref),
            ),
            lastKnownGood = ProfileSelection.Pinned(bundled.ref),
        )

        override fun list(): List<ProfileSummary> = profiles

        override fun preview(rawYaml: String) = ProfilePreview(
            previewToken = "preview-token",
            contentSha256 = sha256(rawYaml),
            expiresAtEpochMs = 999,
            summary = local.copy(
                ref = ProfileRef("imported.test", sha256(rawYaml)),
                compatible = previewCompatible,
            ),
            issues = if (rawYaml == "presentation-test") {
                listOf(
                    ProfileIssue(
                        ProfileIssueSeverity.ERROR,
                        "field",
                        "Original compatibility prose.",
                        ProfilePresentation("unknown-value", mapOf("value" to "opaque")),
                    ),
                    ProfileIssue(ProfileIssueSeverity.ERROR, "field", "Arbitrary failure remains raw."),
                )
            } else emptyList(),
            diffFromActive = listOf(ProfileDiff("identity.id", "generic", "imported.test")),
            compatible = previewCompatible,
        )

        override fun importProfile(rawYaml: String, previewToken: String): ProfileMutation {
            if (previewToken != "preview-token") return rejected(ProfileIssue("preview_token", "stale preview token"))
            importedYaml = rawYaml
            local = local.copy(ref = ProfileRef("imported.test", sha256(rawYaml)))
            profiles = mutableListOf(bundled, local)
            return ProfileMutation.Success(
                status(),
                restartRequired = false,
                message = "saved",
                presentation = ProfilePresentation(
                    "profile-imported",
                    mapOf("display_name" to "imported.test", "version" to "1.0.0"),
                ),
            )
        }

        override fun exportProfile(ref: ProfileRef): String? = if (ref == bundled.ref) bundledYaml else null

        override fun select(selection: ProfileSelection, expectedCatalogRevision: Long): ProfileMutation {
            if (expectedCatalogRevision != 3L) return rejected(ProfileIssue("catalog_revision", "stale catalog revision"))
            selections += selection
            return ProfileMutation.Success(status(), restartRequired = true, message = "restart scheduled")
        }

        override fun rollbackToLastKnownGood(expectedCatalogRevision: Long): ProfileMutation {
            val currentStatus = status()
            val target = currentStatus.lastKnownGood
                ?: return ProfileMutation.Rejected(
                    currentStatus,
                    listOf(ProfileIssue(ProfileIssueSeverity.ERROR, "rollback", "No last-known-good profile.")),
                )
            return select(target, expectedCatalogRevision)
        }

        override fun deleteProfile(ref: ProfileRef, expectedCatalogRevision: Long): ProfileMutation {
            if (expectedCatalogRevision != 3L) return rejected(ProfileIssue("catalog_revision", "stale catalog revision"))
            deleted = ref
            return ProfileMutation.Success(status(), restartRequired = false, message = "deleted")
        }

        private fun rejected(issue: ProfileIssue) = ProfileMutation.Rejected(status(), listOf(issue))

        private fun ProfileIssue(path: String, message: String) =
            ProfileIssue(ProfileIssueSeverity.ERROR, path, message)

        private fun summary(
            id: String,
            revision: String,
            origin: ProfileOrigin,
            active: Boolean = false,
            selected: Boolean = false,
        ) = ProfileSummary(
            ref = ProfileRef(id, revision),
            displayName = id,
            origin = origin,
            schema = 1,
            minCoreVersion = null,
            matchesThisDevice = true,
            active = active,
            selected = selected,
            risks = if (origin == ProfileOrigin.IMPORTED) setOf(ProfileRisk.ROOT_PATHS) else emptySet(),
            contentVersion = "0.1.0",
            soc = ProfileSoc("Test SoC", 2020, listOf(ProfileCpuCoreCluster("Arm Cortex-A55", 4)))
                .takeIf { origin == ProfileOrigin.IMPORTED },
            links = if (origin == ProfileOrigin.IMPORTED) {
                listOf(ProfileLink("Product page", "https://vendor.example/panel"))
            } else {
                emptyList()
            },
        )
    }

    companion object {
        private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }
}
