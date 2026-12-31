package io.panelassistant.android

import android.content.SharedPreferences
import com.sun.net.httpserver.HttpServer
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.security.HaServerTrust
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/** What the panel remembers of each Home Assistant address, seen through the route it chooses and the requests it sends. */
class HaAddressBookTest {
    private val instance = "a".repeat(32)
    private val user = "b".repeat(32)
    private val servers = mutableListOf<HomeAssistant>()
    private val checks = ArrayDeque<Runnable>()
    private val inBackground = HaConnectionRoutes.inBackground
    private var nowMs = System.nanoTime() / 1_000_000L

    @Before fun holdBackgroundChecks() { HaConnectionRoutes.inBackground = { checks += it } }

    @After fun close() {
        servers.forEach { it.close() }
        runChecks()
        HaConnectionRoutes.inBackground = inBackground
        HaCredentialManager.forgetRefusal()
    }

    @Test fun `an address known only from the local list takes over, and survives a restart and the next hello`() {
        val configured = server()
        val lan = server()
        val (config, prefs) = config(configured)
        // Four stated kinds leave no room in the record for a fifth address.
        val kinds = (1..4).map { "http://kind$it.invalid:8123" }
        assertTrue(hello(config, urls = kinds, local = listOf(lan.url)))
        configured.up = false

        assertNull("a never-proven address is not worth making the dashboard wait for", route(config))
        assertTrue(lan.asked.isEmpty())
        runChecks()
        assertEquals(lan.url, route(config))
        assertEquals("the dashboard signs in there", "fresh", HaCredentialManager.resolve(config).session?.accessToken)

        assertEquals(lan.url, HaConnectionRoutes.current(Config(prefs)).url)
        val moved = HaConnectionRoutes.current(config)
        assertTrue(hello(config, urls = kinds, local = listOf(lan.url)))
        assertEquals("a hello over it does not move the dashboard again", moved, HaConnectionRoutes.current(config))
        assertEquals(lan.url, route(config))
    }

    @Test fun `sixteen dead addresses never delay the answer and are asked five times in all`() {
        val home = server()
        val dead = List(16) { server().apply { up = false } }
        val (config, _) = config(home)
        assertTrue(hello(config, local = dead.map { it.url }))
        repeat(8) {
            assertEquals(home.url, route(config))
            assertEquals("asked again within the minute", home.url, route(config))
            runChecks()
            nowMs += 60_000
        }
        assertEquals(List(16) { 5 }, dead.map { it.asked.size })
        home.up = false
        assertNull(route(config))
        assertEquals("the error does not wait for them", List(16) { 5 }, dead.map { it.asked.size })
    }

    @Test fun `an outage of Home Assistant changes no record`() {
        val home = server()
        val peer = server()
        val (config, prefs) = config(home)
        proven(config, peer)
        val before = prefs.getString(HaAddressBook.KEY, "")
        home.up = false
        peer.up = false
        repeat(7) {
            assertNull(route(config))
            runChecks()
        }
        assertEquals(before, prefs.getString(HaAddressBook.KEY, ""))
        peer.up = true
        assertEquals("the proven address is still tried while the dashboard waits", peer.url, route(config))
    }

    @Test fun `a dead second choice gives way to the address that answers`() {
        val home = server()
        val lan = server()
        val cloud = server()
        val (config, _) = config(home)
        proven(config, lan, remote = listOf(cloud))
        home.up = false
        lan.up = false
        assertNull(route(config))
        runChecks()
        assertEquals("an address that just missed yields, though it is local", cloud.url, route(config))
    }

    @Test fun `a local address is preferred to a remote one with a longer record`() {
        val home = server()
        val lan = server()
        val cloud = server()
        val (config, _) = config(home)
        proven(config, lan, remote = listOf(cloud))
        edit(config, cloud) { it.copy(ok = 50) }
        home.up = false
        assertEquals(lan.url, route(config))
        assertEquals("the remote one is not even asked", 1, cloud.asked.size)
    }

    @Test fun `the address that answered more often is tried, and the other is not asked`() {
        val home = server()
        val shaky = server()
        val steady = server()
        val (config, _) = config(home)
        proven(config, shaky, steady)
        edit(config, shaky) { it.copy(ok = 20, failed = 20) }
        edit(config, steady) { it.copy(ok = 19, failed = 1) }
        home.up = false
        assertEquals(steady.url, route(config))
        assertEquals(1, shaky.asked.size)
        assertEquals("the address left behind carries the failure", 1, entry(config, home).failed)
    }

    @Test fun `addresses that prove themselves but refuse the sign-in do not take turns while another works`() {
        val home = server().apply { signsIn = false }
        val refusing = server().apply { signsIn = false }
        val working = server()
        val (config, _) = config(home)
        proven(config, refusing)
        assertTrue(hello(config, local = listOf(refusing.url, working.url)))
        // Each refusal puts that address behind its peers for a minute; the check behind it finds the third.
        repeat(3) {
            HaConnectionRoutes.resolve(config).route?.let { HaConnectionRoutes.failed(config, it) }
            runChecks()
        }
        assertEquals("fresh", HaCredentialManager.resolve(config).session?.accessToken)
        assertEquals(working.url, HaConnectionRoutes.current(config).url)
    }

    @Test fun `an address that became another Home Assistant gets no sign-in and is not trusted again`() {
        val home = server()
        val reassigned = server()
        val (config, _) = config(home)
        proven(config, reassigned)
        reassigned.identity = "c".repeat(32)
        home.up = false
        assertNull(route(config))
        assertNull(HaCredentialManager.resolve(config).session)
        runChecks()
        assertNull(route(config))
        assertTrue(reassigned.asked.isNotEmpty())
        assertEquals("only the question who it is ever reaches it",
            setOf("/api/panel_assistant/instance"), reassigned.asked.toSet())
        assertFalse(reassigned.sawCredentials)
    }

    @Test fun `a long-dead address is used again after an outage check finds it`() {
        val home = server()
        val lan = server()
        val (config, _) = config(home)
        proven(config, lan)
        edit(config, lan) { it.copy(misses = 5) }
        assertEquals(home.url, route(config))
        runChecks()
        assertEquals("left alone while the panel is connected", 1, lan.asked.size)
        home.up = false
        assertNull(route(config))
        runChecks()
        assertEquals(lan.url, route(config))
    }

    @Test fun `one missed answer is checked again and forgiven while the panel stays connected`() {
        val home = server()
        val lan = server()
        val (config, _) = config(home)
        proven(config, lan)
        edit(config, lan) { it.copy(ok = 30, misses = 1) }
        nowMs += 60_000
        assertEquals(home.url, route(config))
        runChecks()
        assertEquals(HaAddress(lan.url, local = true, ok = 30), entry(config, lan))
    }

    @Test fun `a session counts once and only when it has lasted`() {
        val home = server()
        val (config, _) = config(home)
        repeat(20) {
            assertTrue(hello(config))
            HaConnectionRoutes.preferredCandidate(config, nowMs)
            HaConnectionRoutes.preferredCandidate(config, nowMs + 299_999)
        }
        assertEquals("dropping sessions earn nothing", 1, entry(config, home).ok)
        HaConnectionRoutes.preferredCandidate(config, nowMs + 300_000)
        HaConnectionRoutes.preferredCandidate(config, nowMs + 900_000)
        assertEquals(2, entry(config, home).ok)
    }

    @Test fun `a check that ends after the account changed is dropped`() {
        val home = server()
        val lan = server()
        val (config, prefs) = config(home)
        assertTrue(hello(config, local = listOf(lan.url)))
        assertEquals(home.url, route(config))
        assertTrue(config.commitRaw(requireNotNull(SettingsRegistry.spec("ha_refresh_token")), "another account"))
        assertEquals("", prefs.getString(HaAddressBook.KEY, ""))
        runChecks()
        assertEquals("", prefs.getString(HaAddressBook.KEY, ""))
    }

    @Test fun `a panel holding Home Assistant's certificate never asks a plain address`() {
        val lan = server()
        val (config, prefs) = config("https://unavailable.invalid:8124")
        prefs.edit().putString(
            HaServerTrust.SETTING_KEY, requireNotNull(javaClass.getResource("/ha-server-trust/ca.pem")).readText(),
        ).apply()
        assertTrue(hello(config, local = listOf(lan.url)))
        assertNull(route(config))
        runChecks()
        assertNull(route(config))
        assertTrue(lan.asked.isEmpty())
    }

    @Test fun `an address Home Assistant no longer states is forgotten and the others keep their record`() {
        val home = server()
        val (config, _) = config(home)
        val kept = "http://192.0.2.1:8123"
        assertTrue(hello(config, local = listOf(kept, "http://192.0.2.2:8123")))
        edit(config, kept) { it.copy(ok = 9, failed = 2) }
        assertTrue(hello(config, local = listOf(kept)))
        assertEquals(listOf(home.url, kept), book(config).map { it.url })
        assertEquals(HaAddress(kept, local = true, ok = 9, failed = 2), book(config).last())
    }

    @Test fun `a check that ends after its address was left and no longer stated does not bring it back`() {
        val home = server()
        val lan = server()
        val (config, _) = config(home)
        proven(config, lan)
        home.up = false
        assertEquals(lan.url, route(config))
        runChecks()
        nowMs += 60_000
        assertEquals("the check of the first address is still running", lan.url, route(config))
        assertEquals(1, checks.size)
        home.up = true
        lan.up = false
        assertEquals(home.url, route(config))
        assertTrue(hello(config))
        runChecks()
        assertEquals(listOf(home.url), book(config).map { it.url })
    }

    @Test fun `a malformed or overlong local list costs neither the connection nor the other addresses`() {
        fun parse(local: Any?) = HaConnectionAdvertisement.parse(
            JSONObject().put("instance_id", instance).put("user_id", user)
                .put("urls", JSONArray(listOf("https://ha.example"))).put("local_urls", local),
        )
        assertEquals(emptyList<String>(), requireNotNull(parse("http://192.0.2.1:8123")).localUrls)
        assertEquals(
            listOf("http://192.0.2.1:8123"),
            requireNotNull(parse(JSONArray(listOf("http://user:pw@192.0.2.9", 7, "HTTP://192.0.2.1:8123/")))).localUrls,
        )
        val long = requireNotNull(parse(JSONArray(List(40) { "http://192.0.2.$it:8123" })))
        assertEquals(16, long.localUrls.size)
        assertEquals(listOf("https://ha.example"), long.urls)
    }

    private fun server() = HomeAssistant(instance).also { servers += it }
    private fun config(home: HomeAssistant) = config(home.url)
    private fun config(url: String): Pair<Config, SharedPreferences> = fakePreferences(
        mutableMapOf("ha_url" to url, "ha_token" to "expired", "ha_refresh_token" to "refresh", "ha_client_id" to ""),
    ).instance.let { Config(it) to it }

    private fun hello(config: Config, urls: List<String> = emptyList(), local: List<String> = emptyList()) =
        HaConnectionRoutes.learn(config, HaConnectionRoutes.current(config), HaConnectionAdvertisement(instance, user, urls, local))

    private fun route(config: Config): String? = HaConnectionRoutes.resolve(config, nowMs = nowMs).route?.url

    /** One accepted hello, then one background check that reaches every address: each has been asked once. */
    private fun proven(config: Config, vararg local: HomeAssistant, remote: List<HomeAssistant> = emptyList()) {
        assertTrue(hello(config, urls = remote.map { it.url }, local = local.map { it.url }))
        assertNotNull(route(config))
        runChecks()
        assertTrue(book(config).all { it.proven })
    }

    private fun runChecks() { while (checks.isNotEmpty()) checks.removeFirst().run() }

    private fun book(config: Config) = HaAddressBook.read(config, HaConnectionRoutes.ownerKey(config), instance)
    private fun entry(config: Config, server: HomeAssistant) = book(config).single { it.url == server.url }
    private fun edit(config: Config, server: HomeAssistant, change: (HaAddress) -> HaAddress) = edit(config, server.url, change)
    private fun edit(config: Config, url: String, change: (HaAddress) -> HaAddress) = HaAddressBook.write(
        config, HaConnectionRoutes.ownerKey(config), instance, book(config).map { if (it.url == url) change(it) else it },
    )

    /** One address of a Home Assistant: says who it is and mints tokens, or answers 503 while it is down. */
    private class HomeAssistant(@Volatile var identity: String) : AutoCloseable {
        @Volatile var up = true
        @Volatile var signsIn = true
        @Volatile var sawCredentials = false
        val asked = CopyOnWriteArrayList<String>()
        private val threads = Executors.newCachedThreadPool()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 16).apply {
            executor = threads
            createContext("/") { exchange ->
                val path = exchange.requestURI.path
                asked += path
                val sent = exchange.requestBody.bufferedReader().readText()
                if (sent.isNotEmpty() || exchange.requestHeaders.containsKey("Authorization")) sawCredentials = true
                val token = path == "/auth/token"
                val body = (if (token) """{"access_token":"fresh","expires_in":1800}""" else """{"instance_id":"$identity"}""").toByteArray()
                exchange.sendResponseHeaders(if (up && (signsIn || !token)) 200 else 503, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            start()
        }
        val url = "http://127.0.0.1:${server.address.port}"
        override fun close() { server.stop(0); threads.shutdownNow() }
    }
}
