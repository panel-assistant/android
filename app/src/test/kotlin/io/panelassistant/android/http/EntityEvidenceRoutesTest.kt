package io.panelassistant.android.http

import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.panelassistant.android.dashboard.EntityLearningManager
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

class EntityEvidenceRoutesTest {
    @Test fun mountedReadReturnsUnavailableWithoutInitializingSynchronizingOrChangingSettings() {
        PaneldServerHttpFixture().use { fixture ->
            // A deliberately cold manager has no store or sync machinery. A read must tolerate the
            // absent committed database; attempting initialization/sync reaches absent collaborators.
            val manager = PaneldServer::class.java.getDeclaredField("entityLearning").run {
                isAccessible = true; get(fixture.server) as EntityLearningManager
            }
            EntityLearningManager::class.java.getDeclaredField("config").apply { isAccessible = true }.set(manager, fixture.config)
            EntityLearningManager::class.java.getDeclaredField("effectGeneration").apply { isAccessible = true }.set(manager, AtomicLong())
            val before = fixture.values.toMap()
            testApplication {
                application { fixture.mount(this) }
                val response = client.get("/api/v1/dashboard/entities/evidence")
                assertEquals(HttpStatusCode.OK, response.status)
                val body = JSONObject(response.bodyAsText())
                assertFalse(body.getBoolean("available"))
                assertEquals("read_failed", body.getString("reason"))
                assertEquals(before, fixture.values.toMap())
            }
        }
    }

    @Test fun mountedReadRefusesSelectorsPaginationAndContinuationAndHasNoPostMutation() {
        PaneldServerHttpFixture().use { fixture ->
            testApplication {
                application { fixture.mount(this) }
                for (argument in listOf("instance=other", "path=other", "dashboard=other", "offset=0", "limit=1", "token=old",
                    "custody=1", "custody=", "custody=True", "custody=true&custody=false", "custody=true&path=other")) {
                    val response = client.get("/api/v1/dashboard/entities/evidence?$argument")
                    assertEquals(argument, HttpStatusCode.BadRequest, response.status)
                    assertEquals("query arguments are not accepted\n", response.bodyAsText())
                }
                val mutation = client.post("/api/v1/dashboard/entities/evidence")
                assertTrue(mutation.status == HttpStatusCode.NotFound || mutation.status == HttpStatusCode.MethodNotAllowed)
            }
        }
    }
}
