package io.panelassistant.android.security

import io.panelassistant.android.http.exactHttpApprovalPayload
import io.panelassistant.android.http.sha256Hex
import java.security.SecureRandom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalApprovalBrokerTest {
    @Test
    fun approvalIsBoundToExactPeerPayloadAndConsumedOnce() {
        var now = 1_000L
        val broker = ApprovalBroker({ now }, SecureRandom(), ttlMs = 1_000L)

        val first = broker.request(SensitiveOperation.GUARD_DB_MAINTENANCE, "192.0.2.1", "sha256:a", "candidate a")
        assertEquals(ApprovalBroker.Decision.PENDING, first.first)
        assertTrue(broker.approve(first.second))
        assertEquals(
            ApprovalBroker.Decision.PENDING,
            broker.request(SensitiveOperation.CAMERA_ENABLE, "192.0.2.1", "sha256:a", "candidate a").first,
        )

        assertEquals(
            ApprovalBroker.Decision.PENDING,
            broker.request(SensitiveOperation.GUARD_DB_MAINTENANCE, "192.0.2.2", "sha256:a", "candidate a").first,
        )
        assertEquals(
            ApprovalBroker.Decision.PENDING,
            broker.request(SensitiveOperation.GUARD_DB_MAINTENANCE, "192.0.2.1", "sha256:b", "candidate b").first,
        )
        assertEquals(
            ApprovalBroker.Decision.APPROVED,
            broker.request(SensitiveOperation.GUARD_DB_MAINTENANCE, "192.0.2.1", "sha256:a", "candidate a").first,
        )
        assertEquals(
            ApprovalBroker.Decision.PENDING,
            broker.request(SensitiveOperation.GUARD_DB_MAINTENANCE, "192.0.2.1", "sha256:a", "candidate a").first,
        )
    }

    @Test
    fun stateReportsARecordWithoutConsumingItAndAnApprovalBelongsToOneTransport() {
        var now = 1_000L
        val broker = ApprovalBroker({ now }, SecureRandom(), ttlMs = 1_000L)
        val (_, id) = broker.request(SensitiveOperation.CAMERA_ENABLE, "panel_assistant", "camera_enabled\u0000enable", "camera")
        assertEquals(ApprovalBroker.State.PENDING, broker.state(id))
        assertTrue(broker.approve(id))
        assertEquals(ApprovalBroker.State.APPROVED, broker.state(id))
        assertEquals(ApprovalBroker.State.APPROVED, broker.state(id))

        // The same operation and payload from another source is a different request and cannot use this approval.
        assertEquals(
            ApprovalBroker.Decision.PENDING,
            broker.request(SensitiveOperation.CAMERA_ENABLE, "external", "camera_enabled\u0000enable", "camera").first,
        )
        assertEquals(
            ApprovalBroker.Decision.APPROVED to id,
            broker.request(SensitiveOperation.CAMERA_ENABLE, "panel_assistant", "camera_enabled\u0000enable", "camera"),
        )
        assertEquals(ApprovalBroker.State.ABSENT, broker.state(id))

        val (_, denied) = broker.request(SensitiveOperation.GUARD_DB_MAINTENANCE, "192.0.2.10", "stage", "Stage candidate")
        assertTrue(broker.deny(denied))
        assertEquals(ApprovalBroker.State.ABSENT, broker.state(denied))
        val (_, expiring) = broker.request(SensitiveOperation.GUARD_DB_MAINTENANCE, "192.0.2.10", "discard", "Discard candidate")
        now += 1_000L
        assertEquals(ApprovalBroker.State.ABSENT, broker.state(expiring))
    }

    @Test
    fun pendingAndApprovedRequestsExpire() {
        var now = 1_000L
        val broker = ApprovalBroker({ now }, SecureRandom(), ttlMs = 100L)
        val request = broker.request(SensitiveOperation.GUARD_DB_MAINTENANCE, "local", "stage", "stage")
        assertTrue(broker.approve(request.second))
        now += 100L
        assertFalse(broker.approve(request.second))
        assertEquals(
            ApprovalBroker.Decision.PENDING,
            broker.request(SensitiveOperation.GUARD_DB_MAINTENANCE, "local", "stage", "stage").first,
        )
    }

    @Test
    fun backwardClockExpiresApprovalInsteadOfExtendingIt() {
        var now = 1_000L
        val broker = ApprovalBroker({ now }, SecureRandom(), ttlMs = 100L)
        val request = broker.request(SensitiveOperation.GUARD_DB_MAINTENANCE, "local", "arm", "arm")
        assertTrue(broker.approve(request.second))

        now = 999L

        assertFalse(broker.approve(request.second))
        assertEquals(
            ApprovalBroker.Decision.PENDING,
            broker.request(SensitiveOperation.GUARD_DB_MAINTENANCE, "local", "arm", "arm").first,
        )
    }

    @Test
    fun httpApprovalCannotBeConsumedByChangedMethodParametersOrBody() {
        val broker = ApprovalBroker(random = SecureRandom())
        fun payload(
            method: String = "POST",
            query: List<Pair<String, String>> = listOf("generation" to "1", "session" to "guard-a"),
            body: String = "arm-a",
        ) = exactHttpApprovalPayload(method, "/api/v1/guard-db/arm", query, sha256Hex(body.toByteArray()))

        val approved = broker.request(SensitiveOperation.GUARD_DB_MAINTENANCE, "192.0.2.10", payload(), "Arm candidate")
        assertTrue(broker.approve(approved.second))

        assertEquals(
            ApprovalBroker.Decision.PENDING,
            broker.request(SensitiveOperation.GUARD_DB_MAINTENANCE, "192.0.2.10", payload(method = "PUT"), "Arm candidate").first,
        )
        assertEquals(
            ApprovalBroker.Decision.PENDING,
            broker.request(
                SensitiveOperation.GUARD_DB_MAINTENANCE,
                "192.0.2.10",
                payload(query = listOf("generation" to "2", "session" to "guard-a")),
                "Arm candidate",
            ).first,
        )
        assertEquals(
            ApprovalBroker.Decision.PENDING,
            broker.request(SensitiveOperation.GUARD_DB_MAINTENANCE, "192.0.2.10", payload(body = "arm-b"), "Arm candidate").first,
        )
        assertEquals(
            ApprovalBroker.Decision.APPROVED,
            broker.request(SensitiveOperation.GUARD_DB_MAINTENANCE, "192.0.2.10", payload(), "Arm candidate").first,
        )
    }

    @Test
    fun canonicalHttpApprovalIgnoresParameterOrderButRetainsDuplicateValues() {
        val first = exactHttpApprovalPayload(
            "POST",
            "/api/v1/guard-db/arm",
            listOf("session" to "guard-a", "generation" to "1", "session" to "guard-b"),
            "body",
        )
        val reordered = exactHttpApprovalPayload(
            "post",
            "/api/v1/guard-db/arm",
            listOf("session" to "guard-a", "session" to "guard-b", "generation" to "1"),
            "body",
        )
        val oneName = exactHttpApprovalPayload(
            "POST",
            "/api/v1/guard-db/arm",
            listOf("session" to "guard-a", "generation" to "1"),
            "body",
        )

        val reorderedDuplicates = exactHttpApprovalPayload(
            "POST",
            "/api/v1/guard-db/arm",
            listOf("session" to "guard-b", "session" to "guard-a", "generation" to "1"),
            "body",
        )

        assertEquals(first, reordered)
        assertFalse(first == oneName)
        assertFalse(first == reorderedDuplicates)
    }
}
