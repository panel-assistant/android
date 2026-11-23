package io.panelassistant.android.panelassistant

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PanelAssistantTransportProtocolTest {

    @Test fun `hello offers no more capabilities than a released integration accepts`() {
        // Panel Assistant 1.0.x refuses a hello whose capability list is longer than 16, which would
        // leave the panel with no session at all; extend an existing capability instead.
        assertTrue(PanelAssistantTransportProtocol.CAPABILITIES.size <= 16)
    }

    @Test fun `the trusted-certificate feature rides the hello beside management, outside the capability list`() {
        fun features(hello: String) = JSONObject(hello).optJSONArray("features")?.let { (0 until it.length()).map(it::getString) }
        val managed = PanelAssistantTransportProtocol.hello(1L, IDENTITY, PanelAssistantTransportProtocol.CAPABILITIES)
        assertEquals(listOf("ha_trusted_certificates_v1"), features(managed))
        assertFalse(JSONObject(managed).getJSONArray("capabilities").toString().contains("ha_trusted_certificates"))
        // Delivery uses the session's `settings` command, so a session without management is offered nothing.
        val unmanaged = PanelAssistantTransportProtocol.CAPABILITIES - PanelAssistantTransportProtocol.CAPABILITY_MANAGEMENT
        assertNull(features(PanelAssistantTransportProtocol.hello(1L, IDENTITY, unmanaged)))
        // The list keeps the bound and the code shape a capability list has.
        val crowded = PanelAssistantTransportProtocol.hello(
            1L, IDENTITY, PanelAssistantTransportProtocol.CAPABILITIES,
            features = (1..40).map { "feature_$it" } + listOf("Not A Code", "feature_1"),
        )
        assertEquals((1..16).map { "feature_$it" }, features(crowded))
        assertTrue(PanelAssistantTransportProtocol.FEATURES.size <= PanelAssistantTransportProtocol.MAX_FEATURES)
    }

    @Test fun `entity count estimate is optional and malformed advisory data never rejects hello`() {
        fun session(value: Any?) = (PanelAssistantTransportProtocol.helloOutcome(
            accepted().apply { if (value != null) getJSONObject("result").put("expected_entity_count", value) }, 1L,
        ) as PanelAssistantHelloOutcome.Accepted).session
        assertNull(session(null).expectedEntityCount)
        assertEquals(2_500, session(2_500).expectedEntityCount)
        for (value in listOf(JSONObject.NULL, 0, -1, 2.5, "2500", true, Long.MAX_VALUE)) {
            assertNull("malformed advisory count $value", session(value).expectedEntityCount)
        }
    }

    @Test fun `optional hello and subscription lifecycle notices share strict additive validation`() {
        fun notice(phase: String = "starting", reason: String = "core_update") = JSONObject()
            .put("phase", phase).put("reason", reason).put("elapsed_ms", 1200L).put("expected_ms", 45000L)
        fun event(body: JSONObject) = JSONObject().put("type", "event").put("id", 1)
            .put("event", body.put("kind", "lifecycle"))
        fun session(body: JSONObject?) = (PanelAssistantTransportProtocol.helloOutcome(
            accepted().apply { if (body != null) getJSONObject("result").put("lifecycle", body) }, 1L,
        ) as PanelAssistantHelloOutcome.Accepted).session
        assertNull(session(null).lifecycle)
        for (phase in listOf("shutting_down", "starting", "ready")) {
            for (reason in listOf("restart", "host_reboot", "core_update", "unknown")) {
                val expected = session(notice(phase, reason)).lifecycle
                assertTrue(expected != null)
                assertEquals(1200L, expected?.elapsedMs)
                assertEquals(45000L, expected?.expectedMs)
                val parsed = PanelAssistantTransportProtocol.sessionEvent(event(notice(phase, reason)), 1L)
                    as PanelAssistantSessionEvent.Lifecycle
                assertEquals(expected, parsed.notice)
            }
        }
        val nulls = notice().put("elapsed_ms", JSONObject.NULL).put("expected_ms", JSONObject.NULL)
        assertNull(session(nulls).lifecycle?.elapsedMs)
        assertTrue(session(nulls).lifecycle != null)
        val invalid = listOf(
            notice("future"), notice(reason = "future"), notice().put("elapsed_ms", -1),
            notice().put("expected_ms", 0), notice().put("elapsed_ms", 1.5),
            notice().put("expected_ms", "45000"), notice().put("elapsed_ms", true),
            notice().apply { remove("expected_ms") },
        )
        for (body in invalid) {
            assertNull(session(body).lifecycle)
            assertTrue(PanelAssistantTransportProtocol.sessionEvent(event(body), 1L) is PanelAssistantSessionEvent.Ignored)
        }
        assertNull(PanelAssistantTransportProtocol.sessionEvent(event(notice()).put("id", 2), 1L))
    }

    @Test fun `hello requires schema 3 so old integrations cannot bind an installation identity`() {
        val bare = JSONObject(PanelAssistantTransportProtocol.hello(1L, IDENTITY))
        assertFalse(bare.has("managed_profiles"))
        assertFalse(bare.has("rest_api_fallback"))
        assertEquals(0, bare.getJSONArray("capabilities").length())
        assertEquals(0, bare.getJSONArray("channels").length())
        val hello = JSONObject(
            PanelAssistantTransportProtocol.hello(
                1L, IDENTITY, PanelAssistantTransportProtocol.CAPABILITIES,
                listOfNotNull(PanelAssistantChannelCatalog.describe("relay3")),
            ),
        )
        assertEquals(1, hello.getJSONObject("managed_profiles").getInt("version"))
        assertEquals(1, hello.getInt("rest_api_fallback"))
        assertEquals(5, hello.getJSONObject("protocol").getInt("min"))
        assertEquals(5, hello.getJSONObject("protocol").getInt("max"))
        assertTrue(Regex("^[0-9a-f]{64}$").matches(hello.getString("contract_digest")))
        assertEquals(listOf("state", "commands", "approval", "voice", "media", "voice_stream_session", "management", "local_adb", "local_adb_commands_v1", "ui_subscribe", "ui_bundle", "rest_api_optional", "unknown_state", "logs", "notifications_v2", "notification_rich_v1"), hello.getJSONArray("capabilities").let { (0 until it.length()).map(it::getString) })
        val relay = hello.getJSONArray("channels").getJSONObject(0)
        assertEquals(listOf("relay3", "switch", "relay", "relay3", "relay", "3"), listOf("channel", "platform", "translation_key", "unique_suffix", "family", "index").map { relay.get(it).toString() })
    }

    @Test fun `hello states unsupported channels explicitly and says nothing when there are none`() {
        assertFalse(JSONObject(PanelAssistantTransportProtocol.hello(1L, IDENTITY)).has("unsupported"))
        val hello = JSONObject(
            PanelAssistantTransportProtocol.hello(1L, IDENTITY, unsupported = listOf("humidity", "temperature")),
        )
        assertEquals(listOf("humidity", "temperature"), hello.optJSONArray("unsupported")?.let { (0 until it.length()).map(it::getString) })
    }

    @Test fun `the contract digest is pinned to the canonical handshake text`() {
        // Pinned as a literal: a digest derived from JSON serialisation could differ between the
        // device's org.json and the JVM's, and the integration records whatever the panel sends.
        assertEquals(
            "eb810633796151f43a5893c556b94b9ce1c8efefb1e31d3823ad540202bd4eed",
            PanelAssistantTransportProtocol.CONTRACT_DIGEST,
        )
    }

    @Test fun `a webview install manage event takes the top-level request fields Panel Assistant 1_0_0 sent as its arguments`() {
        fun manage(body: JSONObject) = PanelAssistantTransportProtocol.sessionEvent(
            JSONObject().put("id", 1).put("type", "event").put("event", body.put("kind", "manage").put("command_id", "c")), 1L,
        ) as PanelAssistantSessionEvent.Manage
        val sha = "a".repeat(64)
        val legacy = manage(JSONObject().put("op", "webview.install").put("request_id", "r-1").put("artifact_sha256", sha))
        assertEquals("r-1", legacy.args?.opt("request_id"))
        assertEquals(sha, legacy.args?.opt("artifact_sha256"))

        val fromArgs = manage(JSONObject().put("op", "webview.install").put("request_id", "top").put("artifact_sha256", "b".repeat(64))
            .put("args", JSONObject().put("request_id", "inner").put("artifact_sha256", sha)))
        assertEquals("inner", fromArgs.args?.opt("request_id"))
        assertEquals(sha, fromArgs.args?.opt("artifact_sha256"))

        // Home Assistant's blob stays in the arguments when the request fields are lifted from the top level.
        val blob = JSONObject().put("url", "/api/panel_assistant/blob/token").put("size", 4).put("sha256", sha)
        val lifted = manage(JSONObject().put("op", "webview.install").put("request_id", "r-2").put("artifact_sha256", sha)
            .put("args", JSONObject().put("blob", blob)))
        assertEquals("r-2", lifted.args?.opt("request_id"))
        assertEquals(blob.toString(), lifted.args?.optJSONObject("blob")?.toString())

        val otherOp = manage(JSONObject().put("op", "status").put("request_id", "r-1").put("artifact_sha256", sha))
        assertNull(otherOp.args)
    }

    @Test fun `a command event carries its id, session, channel, typed value and deadline`() {
        fun event(body: JSONObject) = JSONObject().put("id", 1).put("type", "event").put("event", body.put("kind", "command"))
        val full = JSONObject().put("command_id", "Ab_-9").put("session", "s").put("channel", "screen")
            .put("value", JSONObject().put("on", true)).put("deadline_ms", 2_500)
        val parsed = PanelAssistantTransportProtocol.sessionEvent(event(full), 1L) as PanelAssistantSessionEvent.Command
        assertEquals(listOf("Ab_-9", "s", "screen", 2_500L), listOf(parsed.commandId, parsed.session, parsed.channel, parsed.deadlineMs))
        assertEquals(true, (parsed.value as JSONObject).getBoolean("on"))

        val bare = PanelAssistantTransportProtocol.sessionEvent(
            event(JSONObject().put("command_id", "c").put("value", JSONObject.NULL)), 1L,
        ) as PanelAssistantSessionEvent.Command
        assertEquals(10_000L, bare.deadlineMs)
        assertEquals(JSONObject.NULL, bare.value)
        assertNull(bare.session)
        assertNull(bare.channel)

        for (deadline in listOf<Any>(0, 60_001, "10", 1.5)) {
            val odd = PanelAssistantTransportProtocol.sessionEvent(
                event(JSONObject().put("command_id", "c").put("deadline_ms", deadline)), 1L,
            ) as PanelAssistantSessionEvent.Command
            assertNull("$deadline", odd.deadlineMs)
        }
        assertEquals(60_000L, (PanelAssistantTransportProtocol.sessionEvent(event(JSONObject().put("command_id", "c").put("deadline_ms", 60_000)), 1L) as PanelAssistantSessionEvent.Command).deadlineMs)
        for (id in listOf<Any>("", "a b", "x".repeat(65), 7)) {
            assertEquals(
                "$id",
                PanelAssistantSessionEvent.MalformedCommand,
                PanelAssistantTransportProtocol.sessionEvent(event(JSONObject().put("command_id", id)), 1L),
            )
        }
    }

    @Test fun `a command result names its session, command and outcome, with a code only when given`() {
        val refused = JSONObject(PanelAssistantTransportProtocol.commandResult(21L, "s", "c", "refused", "expired"))
        assertEquals(
            listOf(21, "panel_assistant/command_result", "s", "c", "refused", "expired"),
            listOf("id", "type", "session", "command_id", "outcome", "code").map(refused::get),
        )
        assertTrue(!JSONObject(PanelAssistantTransportProtocol.commandResult(22L, "s", "c", "applied", null)).has("code"))
    }

    @Test fun `a panel without identity sends a null did rather than omitting it`() {
        val hello = JSONObject(PanelAssistantTransportProtocol.hello(1L, IDENTITY.copy(did = null)))
        assertTrue(hello.has("did"))
        assertTrue(hello.isNull("did"))
    }

    @Test fun `a disconnected transport cannot admit updates with a remembered session`() {
        val policy = PanelAssistantUpdatePolicy(5, 5, true)
        val connected = PanelAssistantTransportStatus(phase = PanelAssistantTransportPhase.CONNECTED,
            session = session(accepted()).copy(updatePolicy = policy))
        assertEquals(policy, connected.liveUpdatePolicy())
        for (phase in PanelAssistantTransportPhase.entries.filter { it != PanelAssistantTransportPhase.CONNECTED }) {
            assertNull(connected.copy(phase = phase).liveUpdatePolicy())
        }
        assertNull(connected.copy(session = session(accepted())).liveUpdatePolicy())
    }

    @Test fun `hello carries optional live update authority and keeps old PA connections working`() {
        assertNull(session(accepted()).updatePolicy)
        val frame = accepted().apply {
            getJSONObject("result").put("update_policy", JSONObject()
                .put("protocolMin", 5).put("protocolMax", 5).put("prerelease", true))
        }
        assertEquals(PanelAssistantUpdatePolicy(5, 5, true), session(frame).updatePolicy)
        for (bad in listOf<Any>(JSONObject.NULL, "cached", JSONObject().put("protocolMin", 1)
            .put("protocolMax", 3).put("prerelease", "true"), JSONObject().put("protocolMin", 4)
            .put("protocolMax", 3).put("prerelease", false), JSONObject().put("protocolMin", 1)
            .put("protocolMax", 3).put("prerelease", false))) {
            frame.getJSONObject("result").put("update_policy", bad)
            try {
                session(frame)
                fail("malformed policy admitted: $bad")
            } catch (_: PanelAssistantProtocolException) { }
        }
    }

    @Test fun `hello names the Panel Assistant entry when the integration sends it`() {
        // Panel Assistant 0.8.0 and older send no entry id; the panel then proves its entry by probing.
        assertNull(session(accepted()).entryId)
        val frame = accepted().apply { getJSONObject("result").put("entry_id", "01J00000000000000000000CCC") }
        assertEquals("01J00000000000000000000CCC", session(frame).entryId)
        // The field is informational: a malformed value is ignored, never a reason to refuse the session.
        for (bad in listOf<Any>(JSONObject.NULL, 7, "", "has space", "x".repeat(65))) {
            frame.getJSONObject("result").put("entry_id", bad)
            assertNull("malformed entry id admitted: $bad", session(frame).entryId)
        }
    }

    @Test fun `hello carries Panel Assistant's Home Assistant facts as an optional section`() {
        assertNull("an older Panel Assistant states none", session(accepted()).haFacts)
        val ha = JSONObject().put("device_id", "dev1")
        assertEquals("dev1", session(accepted().apply { getJSONObject("result").put("ha", ha) }).haFacts?.getString("device_id"))
        // Malformed is absent, never a reason to refuse the session.
        assertNull(session(accepted().apply { getJSONObject("result").put("ha", "not an object") }).haFacts)
    }

    @Test fun `a Panel Assistant that speaks only protocol 4 or older gets no session`() {
        // Panel Assistant 0.9.0 and older still serve the broker-era protocol; protocol 5 keeps them away.
        for (old in 1..4) {
            val frame = accepted().apply { getJSONObject("result").put("protocol", old) }
            try {
                PanelAssistantTransportProtocol.helloOutcome(frame, 1L)
                fail("protocol $old admitted")
            } catch (_: PanelAssistantProtocolException) { }
        }
    }

    @Test fun `an accepted result yields the session and integration version`() {
        val outcome = PanelAssistantTransportProtocol.helloOutcome(accepted(), 1L)
        assertEquals(
            PanelAssistantHelloOutcome.Accepted(
                PanelAssistantSession(5, "opaque", emptyList(), "0.3.0"),
            ),
            outcome,
        )
    }

    @Test fun `hello carries the voice stream client id only when it offers voice_stream_session`() {
        val id = "A".repeat(43)
        val offering = JSONObject(PanelAssistantTransportProtocol.hello(1L, IDENTITY, listOf("voice_stream_session"), voiceStreamClientId = id))
        assertEquals(id, offering.getJSONObject("voice_stream_session").getString("client_id"))
        assertEquals(true, offering.getJSONObject("voice_stream_session").get("speaker_ready"))
        assertFalse(offering.has("voice_stream"))
        assertFalse(JSONObject(PanelAssistantTransportProtocol.hello(1L, IDENTITY, listOf("voice"), voiceStreamClientId = id)).has("voice_stream_session"))
        assertFalse(JSONObject(PanelAssistantTransportProtocol.hello(1L, IDENTITY, listOf("voice_stream_session"))).has("voice_stream_session"))
    }

    @Test fun `hello advertises saved log destination and package only when logs is offered`() {
        val saved = JSONObject().put("saved_sink", JSONObject().put("enabled", true).put("system_enabled", false)
            .put("host", "logs.example").put("port", 514).put("protocol", "udp"))
        val offered = JSONObject(PanelAssistantTransportProtocol.hello(1L, IDENTITY, listOf("logs"), logs = saved))
        assertEquals(saved.toString(), offered.getJSONObject("logs").toString())
        assertEquals(io.panelassistant.android.BuildConfig.APPLICATION_ID, offered.getJSONObject("app").getString("package"))
        val absent = JSONObject(PanelAssistantTransportProtocol.hello(1L, IDENTITY, logs = saved))
        assertFalse(absent.has("logs"))
        assertFalse(absent.getJSONObject("app").has("package"))
    }

    @Test fun `log source grants are optional and an empty grant leaves all sources off`() {
        assertNull(session(accepted()).logs)
        assertNull(session(accepted().apply { getJSONObject("result").put("logs", "ignored without capability") }).logs)
        val empty = accepted().granting("logs").apply {
            getJSONObject("result").put("logs", JSONObject().put("sources", JSONObject()))
        }
        assertEquals(emptyMap<String, Int>(), session(empty).logs)
        for (priority in 2..7) {
            val frame = accepted().granting("logs").apply {
                getJSONObject("result").put("logs", JSONObject().put("sources", JSONObject().put("app", priority)))
            }
            assertEquals(mapOf("app" to priority), session(frame).logs)
        }
        val both = accepted().granting("logs").apply {
            getJSONObject("result").put("logs", JSONObject().put("sources", JSONObject().put("app", 5).put("system", 7)))
        }
        assertEquals(mapOf("app" to 5, "system" to 7), session(both).logs)
    }

    @Test fun `granting logs rejects missing malformed or unauthorised source priorities`() {
        val malformed = listOf<Any?>(
            null, JSONObject.NULL, "logs", JSONObject(), JSONObject().put("sources", JSONArray()),
            JSONObject().put("sources", JSONObject.NULL),
        ) + listOf<Any>(1, 8, 5.0, "5", true, JSONObject.NULL).map { priority ->
            JSONObject().put("sources", JSONObject().put("app", priority))
        } + JSONObject().put("sources", JSONObject().put("webview", 5))
        malformed.forEachIndexed { index, grant ->
            val frame = accepted().granting("logs").apply {
                if (grant != null) getJSONObject("result").put("logs", grant)
            }
            assertTrue("invalid log grant $index must reject hello", runCatching { session(frame) }.exceptionOrNull() is PanelAssistantProtocolException)
        }
        val unoffered = accepted().granting("logs").apply {
            getJSONObject("result").put("logs", JSONObject().put("sources", JSONObject()))
        }
        assertTrue(runCatching {
            PanelAssistantTransportProtocol.helloOutcome(unoffered, 1L, offered = emptyList())
        }.exceptionOrNull() is PanelAssistantProtocolException)
    }

    @Test fun `granting voice_stream_session makes a usable pairing grant required`() {
        val key = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { it.toByte() })
        val server = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { (it + 1).toByte() })
        fun grant(serverId: Any?, psk: Any?) = JSONObject().put("server_id", serverId).put("psk", psk)
        val granted = session(
            accepted().granting("voice_stream_session").apply {
                getJSONObject("result").put("voice_stream_session", grant(server, key))
            },
        ).voiceStream!!
        assertEquals(server, granted.serverId)
        assertTrue(granted.psk().contentEquals(ByteArray(32) { it.toByte() }))
        assertFalse(granted.toString().contains(key))

        val short = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(31))
        listOf<JSONObject?>(
            null,
            grant(short, key),
            grant(server, short),
            grant(server, "$key="),
            grant(server, key.replace('A', '+')),
            grant(null, key),
            grant(server, null),
        ).forEachIndexed { index, value ->
            val frame = accepted().granting("voice_stream_session").apply { if (value != null) getJSONObject("result").put("voice_stream_session", value) }
            try {
                PanelAssistantTransportProtocol.helloOutcome(frame, 1L)
                fail("granted case $index was accepted without a usable voice stream grant")
            } catch (expected: PanelAssistantProtocolException) {
            }
        }
        val ungranted = accepted().apply { getJSONObject("result").put("voice_stream_session", grant(server, key)) }
        assertNull(session(ungranted).voiceStream)
        val oldName = accepted().granting("voice_stream").apply { getJSONObject("result").put("voice_stream", grant(server, key)) }
        assertTrue(
            "the separate-endpoint capability is no longer offered, so a grant of it is refused",
            runCatching { session(oldName) }.exceptionOrNull() is PanelAssistantProtocolException,
        )
    }

    @Test fun `entry_removed is a refusal code`() {
        assertEquals(
            PanelAssistantHelloOutcome.Refused("entry_removed"),
            PanelAssistantTransportProtocol.helloOutcome(refused(PanelAssistantTransportProtocol.CODE_ENTRY_REMOVED), 1L),
        )
        assertEquals("entry_removed", PanelAssistantTransportProtocol.CODE_ENTRY_REMOVED)
    }

    @Test fun `a refusal yields its code and an unusable code reads as invalid_format`() {
        assertEquals(
            PanelAssistantHelloOutcome.Refused("unknown_panel"),
            PanelAssistantTransportProtocol.helloOutcome(refused("unknown_panel"), 1L),
        )
        assertEquals(
            PanelAssistantHelloOutcome.Refused("invalid_format"),
            PanelAssistantTransportProtocol.helloOutcome(refused("Not A Code"), 1L),
        )
    }

    @Test fun `replies are correlated by parsed id, so id 10 never answers hello 1`() {
        assertNull(PanelAssistantTransportProtocol.helloOutcome(accepted(id = 10), 1L))
        assertNull(PanelAssistantTransportProtocol.sessionEvent(closed(id = 10), 1L))
        assertEquals(
            PanelAssistantSessionEvent.Closed("superseded"),
            PanelAssistantTransportProtocol.sessionEvent(closed(id = 1), 1L),
        )
    }

    @Test fun `a report_state result acknowledges by parsed id and lists rejections by channel`() {
        val acknowledged = JSONObject().put("id", 12).put("type", "result").put("success", true)
            .put("result", JSONObject().put("rejected", JSONArray()
                .put(JSONObject().put("channel", "diag_ip").put("code", "invalid_value"))
                .put(JSONObject().put("channel", "Not A Channel").put("code", "unknown_channel"))))
        assertEquals(
            PanelAssistantReportResult.Acknowledged(12L, mapOf("diag_ip" to "invalid_value")),
            PanelAssistantTransportProtocol.reportResult(acknowledged),
        )
        assertEquals(
            PanelAssistantReportResult.Failed(13L, "session_unknown"),
            PanelAssistantTransportProtocol.reportResult(refused("session_unknown").put("id", 13)),
        )
        assertNull(PanelAssistantTransportProtocol.reportResult(acknowledged.put("id", "12")))
        assertNull(PanelAssistantTransportProtocol.reportResult(JSONObject().put("id", 12).put("type", "pong")))
    }

    @Test fun `a granted capability the panel did not offer is a protocol failure`() {
        val frame = accepted()
        frame.getJSONObject("result").put("capabilities", JSONArray().put("state"))
        try {
            PanelAssistantTransportProtocol.helloOutcome(frame, 1L, offered = emptyList())
            fail("state was granted without being offered")
        } catch (expected: PanelAssistantProtocolException) {
        }
        val offered = runCatching { PanelAssistantTransportProtocol.helloOutcome(frame, 1L) }
        assertEquals(listOf("state"), (offered.getOrNull() as? PanelAssistantHelloOutcome.Accepted)?.session?.capabilities)
    }

    @Test fun `a success result that breaks the contract is a protocol failure`() {
        listOf<(JSONObject) -> Unit>(
            { it.put("protocol", 2) },
            { it.put("session", "") },
            { it.put("capabilities", JSONArray().put("commands")) },
            { it.remove("integration") },
            { it.put("integration", JSONObject().put("version", "not a version")) },
        ).forEachIndexed { index, breakResult ->
            val frame = accepted()
            breakResult(frame.getJSONObject("result"))
            try {
                PanelAssistantTransportProtocol.helloOutcome(frame, 1L, offered = listOf("state"))
                fail("case $index was accepted")
            } catch (expected: PanelAssistantProtocolException) {
            }
        }
    }

    private fun accepted(id: Int = 1): JSONObject = JSONObject()
        .put("id", id)
        .put("type", "result")
        .put("success", true)
        .put(
            "result",
            JSONObject()
                .put("protocol", 5)
                .put("session", "opaque")
                .put("capabilities", JSONArray())
                .put("integration", JSONObject().put("version", "0.3.0")),
        )

    private fun JSONObject.granting(vararg capabilities: String): JSONObject =
        apply { getJSONObject("result").put("capabilities", JSONArray(capabilities.toList())) }

    private fun session(frame: JSONObject): PanelAssistantSession =
        (PanelAssistantTransportProtocol.helloOutcome(frame, 1L) as PanelAssistantHelloOutcome.Accepted).session

    private fun refused(code: String): JSONObject = JSONObject()
        .put("id", 1)
        .put("type", "result")
        .put("success", false)
        .put("error", JSONObject().put("code", code).put("message", "x"))

    private fun closed(id: Int): JSONObject = JSONObject()
        .put("id", id)
        .put("type", "event")
        .put("event", JSONObject().put("kind", "session_closed").put("reason", "superseded"))

    private companion object {
        val IDENTITY = PanelAssistantHelloIdentity("a".repeat(64), "0.9.7-rc5", 774)
    }
}
