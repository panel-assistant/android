package io.panelassistant.android.security

import io.panelassistant.android.util.closeBody
import okio.buffer
import org.junit.AfterClass
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.net.InetAddress
import java.net.URL
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Provider
import java.security.Security
import java.security.cert.X509Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory

/**
 * Verifies [AndroidTls13] provider placement relative to [HaServerTrust] and proves
 * [OkHttpHttpsURLConnection] handles GET, HEAD, buffered POST, fixed-length/chunked streaming PUT,
 * redirects, error streams, mid-transfer aborts and thread-local [HaServerTrust.withSnapshot]
 * without session leakage against a real TLS-1.3-only server.
 */
class AndroidTls13Test {

    companion object {
        private lateinit var keyStoreFile: File
        private const val STORE_PASS = "throwaway-tls13-test"
        private var keytoolAvailable = false

        @JvmStatic
        @BeforeClass
        fun setUp() {
            val keytool = File(System.getProperty("java.home"), "bin/keytool")
            if (!keytool.canExecute()) return
            keyStoreFile = File.createTempFile("ha-tls13-test", ".p12").apply { deleteOnExit() }
            keyStoreFile.delete()
            val process = ProcessBuilder(
                keytool.absolutePath, "-genkeypair", "-alias", "test",
                "-keyalg", "RSA", "-keysize", "2048",
                "-dname", "CN=localhost",
                "-ext", "SAN=dns:localhost,ip:127.0.0.1",
                "-validity", "2",
                "-keystore", keyStoreFile.absolutePath,
                "-storetype", "PKCS12", "-storepass", STORE_PASS,
            ).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            check(process.waitFor() == 0 && keyStoreFile.length() > 0) { output }
            keytoolAvailable = true
            HaServerTrust.install()
        }

        @JvmStatic
        @AfterClass
        fun tearDown() {
            HaServerTrust.setSource(null)
            Security.removeProvider(AndroidTls13.PROVIDER_NAME)
            Security.removeProvider(HaServerTrust.PROVIDER_NAME)
        }
    }

    private fun fakeConscryptProvider(): Provider =
        object : Provider(AndroidTls13.PROVIDER_NAME, 2.10, "Fake Conscrypt without TrustManagerFactory") {}

    private fun withCleanSecurityProviders(block: () -> Unit) {
        val hadHaTrust = Security.getProvider(HaServerTrust.PROVIDER_NAME) != null
        Security.removeProvider(AndroidTls13.PROVIDER_NAME)
        Security.removeProvider(HaServerTrust.PROVIDER_NAME)
        try {
            block()
        } finally {
            Security.removeProvider(AndroidTls13.PROVIDER_NAME)
            Security.removeProvider(HaServerTrust.PROVIDER_NAME)
            if (hadHaTrust) HaServerTrust.install()
        }
    }

    @Test fun `install is a no-op on Android 10 and above and on host JVM`() {
        for (sdk in listOf(-1, 0, 29, 35)) {
            assertFalse(
                "expected no-op for sdkInt=$sdk",
                AndroidTls13.install(
                    sdkInt = sdk,
                    installProvider = { error("must not install provider on sdkInt=$sdk") },
                    installHttpsHandler = { error("must not install https handler on sdkInt=$sdk") },
                ),
            )
        }
        for (sdk in listOf(26, 27, 28)) {
            var providerCalls = 0
            var handlerCalls = 0
            assertTrue(
                AndroidTls13.install(
                    sdkInt = sdk,
                    installProvider = { providerCalls++; true },
                    installHttpsHandler = { handlerCalls++; true },
                ),
            )
            assertEquals(1, providerCalls)
            assertEquals(1, handlerCalls)
        }
        var handlerCallsWhenUnavailable = 0
        assertFalse(
            AndroidTls13.install(
                sdkInt = 27,
                installProvider = { false },
                installHttpsHandler = { handlerCallsWhenUnavailable++; true },
            ),
        )
        assertEquals(0, handlerCallsWhenUnavailable)
        assertNull(Security.getProvider(AndroidTls13.PROVIDER_NAME))
    }

    @Test fun `handler factory conflict rolls back newly installed Conscrypt provider`() {
        withCleanSecurityProviders {
            assertFalse(
                AndroidTls13.install(
                    sdkInt = 27,
                    installProvider = {
                        AndroidTls13.installProvider(
                            isAvailable = { true },
                            buildProvider = ::fakeConscryptProvider,
                            nowMs = { 100L },
                        )
                    },
                    installHttpsHandler = { false },
                ),
            )
            assertNull(
                "newly installed Conscrypt must be rolled back when https handler fails",
                Security.getProvider(AndroidTls13.PROVIDER_NAME),
            )
        }
    }

    @Test fun `provider installs behind HaServerTrust and leaves platform TrustManagerFactory intact`() {
        withCleanSecurityProviders {
            assertTrue(AndroidTls13.installProvider(isAvailable = { true }, buildProvider = ::fakeConscryptProvider, nowMs = { 100L }))
            HaServerTrust.install()
            val names = Security.getProviders().map { it.name }
            assertEquals(HaServerTrust.PROVIDER_NAME, names[0])
            assertEquals(AndroidTls13.PROVIDER_NAME, names[1])
            // TrustManagerFactory still resolves through HaServerTrust (which wrapped the real JVM provider).
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            assertEquals(HaServerTrust.PROVIDER_NAME, tmf.provider.name)
            // Idempotent re-install leaves provider order untouched.
            assertTrue(AndroidTls13.installProvider(isAvailable = { true }, buildProvider = { error("must not rebuild") }, nowMs = { 200L }))
            assertEquals(listOf(HaServerTrust.PROVIDER_NAME, AndroidTls13.PROVIDER_NAME), Security.getProviders().take(2).map { it.name })
        }
    }

    @Test fun `provider installed after HaServerTrust still sits at position 2 behind it`() {
        withCleanSecurityProviders {
            HaServerTrust.install()
            assertTrue(AndroidTls13.installProvider(isAvailable = { true }, buildProvider = ::fakeConscryptProvider, nowMs = { 100L }))
            val names = Security.getProviders().map { it.name }
            assertEquals(HaServerTrust.PROVIDER_NAME, names[0])
            assertEquals(AndroidTls13.PROVIDER_NAME, names[1])
        }
    }

    @Test fun `unavailable or failing Conscrypt fails closed without breaking startup`() {
        withCleanSecurityProviders {
            assertFalse(AndroidTls13.installProvider(isAvailable = { false }, buildProvider = { error("must not build") }, nowMs = { 100L }))
            assertNull(Security.getProvider(AndroidTls13.PROVIDER_NAME))
            assertFalse(AndroidTls13.installProvider(isAvailable = { true }, buildProvider = { throw UnsatisfiedLinkError("missing so") }, nowMs = { 100L }))
            assertNull(Security.getProvider(AndroidTls13.PROVIDER_NAME))
        }
    }

    @Test fun `https stream handler advertises default port 443`() {
        assertEquals(443, URL("https", "example.com", -1, "/path", AndroidTls13.httpsStreamHandler).defaultPort)
    }

    private class Tls13OnlyServer(
        private val handle: (SSLSocket) -> Unit,
    ) : AutoCloseable {
        val keyStore: KeyStore = KeyStore.getInstance("PKCS12").apply {
            keyStoreFile.inputStream().use { load(it, STORE_PASS.toCharArray()) }
        }
        val certificate: X509Certificate = keyStore.getCertificate("test") as X509Certificate
        val server: SSLServerSocket
        val negotiatedProtocol = AtomicReference<String?>()

        init {
            val ctx = SSLContext.getInstance("TLS").apply {
                val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
                kmf.init(keyStore, STORE_PASS.toCharArray())
                init(kmf.keyManagers, null, null)
            }
            server = (ctx.serverSocketFactory.createServerSocket(0, 8, InetAddress.getByName("127.0.0.1")) as SSLServerSocket).apply {
                enabledProtocols = arrayOf("TLSv1.3")
            }
            Thread {
                runCatching {
                    while (!server.isClosed) {
                        val socket = server.accept() as SSLSocket
                        Thread {
                            runCatching {
                                socket.startHandshake()
                                negotiatedProtocol.set(socket.session.protocol)
                                handle(socket)
                            }
                            runCatching { socket.close() }
                        }.apply { isDaemon = true }.start()
                    }
                }
            }.apply { isDaemon = true; start() }
        }

        val port: Int get() = server.localPort
        fun trustSnapshot(host: String = "localhost") = HaServerTrust.Snapshot(host, listOf(certificate))
        override fun close() { runCatching { server.close() } }
    }

    private fun readHttpRequest(socket: SSLSocket): Triple<String, Map<String, String>, ByteArray> {
        val input = socket.inputStream
        val headBuf = StringBuilder()
        while (!headBuf.endsWith("\r\n\r\n")) {
            val b = input.read()
            if (b < 0) throw IOException("EOF before headers")
            headBuf.append(b.toChar())
        }
        val lines = headBuf.toString().split("\r\n")
        val requestLine = lines.first()
        val headers = LinkedHashMap<String, String>()
        for (line in lines.drop(1)) {
            val idx = line.indexOf(':')
            if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
        }
        val body = when {
            headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true -> readChunked(input)
            headers["content-length"] != null -> {
                val len = headers["content-length"]!!.toInt()
                val buf = ByteArray(len)
                var read = 0
                while (read < len) {
                    val n = input.read(buf, read, len - read)
                    if (n < 0) throw IOException("truncated fixed-length body at $read/$len")
                    read += n
                }
                buf
            }
            else -> ByteArray(0)
        }
        return Triple(requestLine, headers, body)
    }

    private fun readChunked(input: java.io.InputStream): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        while (true) {
            val line = StringBuilder()
            while (true) {
                val b = input.read()
                if (b < 0) throw IOException("EOF in chunk size")
                line.append(b.toChar())
                if (line.endsWith("\r\n")) break
            }
            val size = line.toString().trim().substringBefore(';').toInt(16)
            if (size == 0) {
                // Consume trailing CRLF
                val cr = input.read()
                val lf = input.read()
                if (cr != '\r'.code || lf != '\n'.code) throw IOException("missing chunk terminator")
                return out.toByteArray()
            }
            val chunk = ByteArray(size)
            var read = 0
            while (read < size) {
                val n = input.read(chunk, read, size - read)
                if (n < 0) throw IOException("truncated chunk at $read/$size")
                read += n
            }
            out.write(chunk)
            val cr = input.read()
            val lf = input.read()
            if (cr != '\r'.code || lf != '\n'.code) throw IOException("missing chunk CRLF")
        }
    }

    @Test fun `OkHttpHttpsURLConnection speaks TLS 1_3 with HaServerTrust snapshot and does not leak trust across calls`() {
        assumeTrue("keytool unavailable", keytoolAvailable)
        Tls13OnlyServer { socket ->
            val (line, _, _) = readHttpRequest(socket)
            val body = """{"instance_id":"abc"}""".toByteArray()
            val resp = if (line.startsWith("HEAD ")) {
                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray()
            } else {
                ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray() + body
            }
            socket.outputStream.write(resp)
            socket.outputStream.flush()
        }.use { srv ->
            // Control: a TLS-1.2-only client is rejected by this server.
            val tls12 = SSLContext.getInstance("TLS").apply {
                val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(srv.keyStore) }
                init(null, tmf.trustManagers, null)
            }
            assertThrows(SSLHandshakeException::class.java) {
                (tls12.socketFactory.createSocket("127.0.0.1", srv.port) as SSLSocket).use { s ->
                    s.enabledProtocols = arrayOf("TLSv1.2")
                    s.startHandshake()
                }
            }

            // GET succeeds over TLS 1.3 while the thread-local HaServerTrust snapshot is active.
            HaServerTrust.withSnapshot(srv.trustSnapshot()) {
                val conn = AndroidTls13.openHttpsConnection(URL("https://localhost:${srv.port}/auth/providers"))
                try {
                    conn.connectTimeout = 5_000
                    conn.readTimeout = 5_000
                    assertEquals(200, conn.responseCode)
                    assertEquals("application/json", conn.contentType)
                    assertEquals(21L, conn.contentLengthLong)
                    assertEquals("""{"instance_id":"abc"}""", conn.inputStream.bufferedReader().readText())
                    assertNotNull(conn.cipherSuite)
                    assertTrue("expected TLS 1.3 cipher suite, got ${conn.cipherSuite}", conn.cipherSuite.startsWith("TLS_AES_") || conn.cipherSuite.startsWith("TLS_CHACHA20_"))
                    assertEquals("TLSv1.3", srv.negotiatedProtocol.get())
                } finally {
                    conn.disconnect()
                }

                // HEAD reports contentLengthLong without body.
                val head = AndroidTls13.openHttpsConnection(URL("https://localhost:${srv.port}/auth/providers"))
                try {
                    head.requestMethod = "HEAD"
                    assertEquals(200, head.responseCode)
                    assertEquals(21L, head.contentLengthLong)
                } finally {
                    head.disconnect()
                }
            }

            // Outside withSnapshot, a fresh connection must NOT reuse the previous pooled TLS session.
            val untrusted = AndroidTls13.openHttpsConnection(URL("https://localhost:${srv.port}/auth/providers"))
            try {
                assertThrows(SSLHandshakeException::class.java) { untrusted.responseCode }
            } finally {
                untrusted.disconnect()
            }
        }
    }

    @Test fun `buffered POST, 404 errorStream, and no-redirect work as HttpURLConnection callers expect`() {
        assumeTrue("keytool unavailable", keytoolAvailable)
        val seenPost = AtomicReference<String?>()
        Tls13OnlyServer { socket ->
            val (line, headers, body) = readHttpRequest(socket)
            val reply = when {
                line.startsWith("POST /auth/token") -> {
                    seenPost.set("${headers["content-type"]}|${String(body)}")
                    "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 11\r\nConnection: close\r\n\r\n{\"ok\":true}"
                }
                line.startsWith("GET /redirect") ->
                    "HTTP/1.1 302 Found\r\nLocation: https://localhost/next\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                else ->
                    "HTTP/1.1 404 Not Found\r\nContent-Type: text/plain\r\nContent-Length: 7\r\nConnection: close\r\n\r\nmissing"
            }
            socket.outputStream.write(reply.toByteArray())
            socket.outputStream.flush()
        }.use { srv ->
            HaServerTrust.withSnapshot(srv.trustSnapshot()) {
                val post = AndroidTls13.openHttpsConnection(URL("https://localhost:${srv.port}/auth/token"))
                try {
                    post.requestMethod = "POST"
                    post.doOutput = true
                    post.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                    post.outputStream.use { it.write("grant_type=refresh_token".toByteArray()) }
                    assertEquals(200, post.responseCode)
                    assertEquals("{\"ok\":true}", post.inputStream.bufferedReader().readText())
                    assertEquals("application/x-www-form-urlencoded|grant_type=refresh_token", seenPost.get())
                } finally {
                    post.disconnect()
                }

                val redir = AndroidTls13.openHttpsConnection(URL("https://localhost:${srv.port}/redirect"))
                try {
                    redir.instanceFollowRedirects = false
                    assertEquals(302, redir.responseCode)
                    assertEquals("https://localhost/next", redir.getHeaderField("Location"))
                    redir.closeBody()
                } finally {
                    redir.disconnect()
                }

                val missing = AndroidTls13.openHttpsConnection(URL("https://localhost:${srv.port}/gone"))
                try {
                    assertEquals(404, missing.responseCode)
                    assertThrows(FileNotFoundException::class.java) { missing.inputStream }
                    assertEquals("missing", missing.errorStream!!.bufferedReader().readText())
                } finally {
                    missing.disconnect()
                }
            }
        }
    }

    @Test fun `fixed-length and chunked streaming PUT stream payloads above pipe buffer and abort cleanly on disconnect`() {
        assumeTrue("keytool unavailable", keytoolAvailable)
        val payload = ByteArray(192 * 1024) { i -> (i * 31 and 0xff).toByte() }
        val expectedSha = MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it) }
        val received = AtomicReference<ByteArray?>()
        val abortHeadersArrived = CountDownLatch(1)
        val abortedOnServer = CountDownLatch(1)

        Tls13OnlyServer { socket ->
            try {
                val input = socket.inputStream
                val headBuf = StringBuilder()
                while (!headBuf.endsWith("\r\n\r\n")) {
                    val b = input.read()
                    if (b < 0) throw IOException("EOF before headers")
                    headBuf.append(b.toChar())
                }
                val lines = headBuf.toString().split("\r\n")
                val line = lines.first()
                if (line.startsWith("PUT /blob/abort")) {
                    abortHeadersArrived.countDown()
                }
                val headers = LinkedHashMap<String, String>()
                for (h in lines.drop(1)) {
                    val idx = h.indexOf(':')
                    if (idx > 0) headers[h.substring(0, idx).trim().lowercase()] = h.substring(idx + 1).trim()
                }
                val body = when {
                    headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true -> readChunked(input)
                    headers["content-length"] != null -> {
                        val len = headers["content-length"]!!.toInt()
                        val buf = ByteArray(len)
                        var read = 0
                        while (read < len) {
                            val n = input.read(buf, read, len - read)
                            if (n < 0) throw IOException("truncated fixed-length body at $read/$len")
                            read += n
                        }
                        buf
                    }
                    else -> ByteArray(0)
                }
                received.set(body)
                val sha = MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) }
                val json = """{"size":${body.size},"sha256":"$sha"}"""
                val reply = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${json.length}\r\nConnection: close\r\n\r\n$json"
                if (line.startsWith("PUT ")) {
                    socket.outputStream.write(reply.toByteArray())
                    socket.outputStream.flush()
                }
            } catch (_: IOException) {
                abortedOnServer.countDown()
            }
        }.use { srv ->
            HaServerTrust.setSource { HaServerTrust.Binding("https://localhost:${srv.port}", HaServerTrust.toPem(listOf(srv.certificate))) }
            try {
                // Fixed-length streaming PUT
                val fixed = AndroidTls13.openHttpsConnection(URL("https://localhost:${srv.port}/blob/fixed"))
                try {
                    fixed.requestMethod = "PUT"
                    fixed.doOutput = true
                    fixed.setFixedLengthStreamingMode(payload.size.toLong())
                    fixed.setRequestProperty("Content-Type", "application/octet-stream")
                    fixed.outputStream.use { it.write(payload) }
                    assertEquals(200, fixed.responseCode)
                    val body = fixed.inputStream.bufferedReader().readText()
                    assertTrue("expected sha in $body", body.contains(expectedSha))
                    assertArrayEquals(payload, received.get())
                } finally {
                    fixed.disconnect()
                }

                // Fixed-length streaming PUT (Int overload, as SupportReport uses)
                received.set(null)
                val fixedInt = AndroidTls13.openHttpsConnection(URL("https://localhost:${srv.port}/blob/fixed-int"))
                try {
                    fixedInt.requestMethod = "PUT"
                    fixedInt.doOutput = true
                    fixedInt.setFixedLengthStreamingMode(payload.size)
                    fixedInt.setRequestProperty("Content-Type", "application/octet-stream")
                    fixedInt.outputStream.use { it.write(payload) }
                    assertEquals(200, fixedInt.responseCode)
                    val body = fixedInt.inputStream.bufferedReader().readText()
                    assertTrue("expected sha in $body", body.contains(expectedSha))
                    assertArrayEquals(payload, received.get())
                } finally {
                    fixedInt.disconnect()
                }

                // Chunked streaming PUT
                received.set(null)
                val chunked = AndroidTls13.openHttpsConnection(URL("https://localhost:${srv.port}/blob/chunked"))
                try {
                    chunked.requestMethod = "PUT"
                    chunked.doOutput = true
                    chunked.setChunkedStreamingMode(16 * 1024)
                    chunked.setRequestProperty("Content-Type", "application/octet-stream")
                    chunked.outputStream.use { it.write(payload) }
                    assertEquals(200, chunked.responseCode)
                    val body = chunked.inputStream.bufferedReader().readText()
                    assertTrue("expected sha in $body", body.contains(expectedSha))
                    assertArrayEquals(payload, received.get())
                } finally {
                    chunked.disconnect()
                }

                // Aborted chunked PUT: disconnect() before close() aborts without sending terminating 0-chunk.
                val aborted = AndroidTls13.openHttpsConnection(URL("https://localhost:${srv.port}/blob/abort"))
                try {
                    aborted.requestMethod = "PUT"
                    aborted.doOutput = true
                    aborted.setChunkedStreamingMode(16 * 1024)
                    aborted.setRequestProperty("Content-Type", "application/octet-stream")
                    val out = aborted.outputStream
                    out.write(ByteArray(32 * 1024) { 1 })
                    out.flush()
                    assertTrue("server did not receive abort upload headers", abortHeadersArrived.await(5, TimeUnit.SECONDS))
                    aborted.disconnect()
                    assertTrue("server did not observe aborted chunked upload", abortedOnServer.await(5, TimeUnit.SECONDS))
                } finally {
                    aborted.disconnect()
                }
            } finally {
                HaServerTrust.setSource(null)
            }
        }
    }

    @Test fun `disconnect from another thread aborts an in-flight slow response`() {
        assumeTrue("keytool unavailable", keytoolAvailable)
        val headersSent = CountDownLatch(1)
        val releaseServer = CountDownLatch(1)
        Tls13OnlyServer { socket ->
            val (reqLine, _, _) = readHttpRequest(socket)
            check(reqLine.startsWith("GET /slow"))
            socket.outputStream.write(
                "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: 10000\r\nConnection: close\r\n\r\nhello".toByteArray(),
            )
            socket.outputStream.flush()
            headersSent.countDown()
            releaseServer.await(10, TimeUnit.SECONDS)
        }.use { srv ->
            HaServerTrust.withSnapshot(srv.trustSnapshot()) {
                val conn = AndroidTls13.openHttpsConnection(URL("https://localhost:${srv.port}/slow"))
                try {
                    conn.readTimeout = 10_000
                    assertEquals(200, conn.responseCode)
                    val input = conn.inputStream
                    val first = ByteArray(5)
                    assertEquals(5, input.read(first))
                    assertTrue(headersSent.await(5, TimeUnit.SECONDS))
                    Thread {
                        Thread.sleep(100)
                        conn.disconnect()
                    }.start()
                    assertThrows(IOException::class.java) {
                        val buf = ByteArray(1024)
                        while (input.read(buf) >= 0) {
                            // Drain until disconnect aborts the stream.
                        }
                    }
                } finally {
                    releaseServer.countDown()
                    conn.disconnect()
                }
            }
        }
    }

    @Test fun `streaming upload inherits HaServerTrust withSnapshot across dispatcher thread`() {
        assumeTrue("keytool unavailable", keytoolAvailable)
        val payload = ByteArray(96 * 1024) { idx -> (idx * 17 + 5).toByte() }
        val received = AtomicReference<ByteArray?>()
        Tls13OnlyServer { socket ->
            val (reqLine, _, body) = readHttpRequest(socket)
            check(reqLine.startsWith("PUT /snap-stream"))
            received.set(body)
            val replyBody = "bytes=${body.size}"
            socket.outputStream.write(
                "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: ${replyBody.length}\r\nConnection: close\r\n\r\n$replyBody".toByteArray(),
            )
            socket.outputStream.flush()
        }.use { srv ->
            HaServerTrust.withSnapshot(srv.trustSnapshot()) {
                val conn = AndroidTls13.openHttpsConnection(URL("https://localhost:${srv.port}/snap-stream"))
                try {
                    conn.requestMethod = "PUT"
                    conn.doOutput = true
                    conn.setChunkedStreamingMode(8 * 1024)
                    conn.outputStream.use { it.write(payload) }
                    assertEquals(200, conn.responseCode)
                    assertEquals("bytes=${payload.size}", conn.inputStream.bufferedReader().readText())
                    assertEquals("TLSv1.3", srv.negotiatedProtocol.get())
                    assertArrayEquals(payload, received.get())
                } finally {
                    conn.disconnect()
                }
            }
            // Must not leak onto OkHttp's dispatcher thread after withSnapshot exits;
            // getOutputStream() itself blocks until handshake and fails closed.
            val after = AndroidTls13.openHttpsConnection(URL("https://localhost:${srv.port}/snap-stream"))
            try {
                after.requestMethod = "PUT"
                after.doOutput = true
                after.setChunkedStreamingMode(8 * 1024)
                assertThrows(SSLHandshakeException::class.java) {
                    after.outputStream
                }
            } finally {
                after.disconnect()
            }
        }
    }

    @Test fun `streaming getOutputStream blocks until TLS handshake completes before caller sends bytes`() {
        assumeTrue("keytool unavailable", keytoolAvailable)
        val allowHandshake = CountDownLatch(1)
        val handshakeCompleted = CountDownLatch(1)
        val receivedBodyBytes = java.util.concurrent.atomic.AtomicInteger(0)
        val serverDone = CountDownLatch(1)
        val server = javax.net.ssl.SSLContext.getInstance("TLSv1.3").apply {
            val ks = java.security.KeyStore.getInstance("PKCS12").apply {
                keyStoreFile.inputStream().use { load(it, STORE_PASS.toCharArray()) }
            }
            val kmf = javax.net.ssl.KeyManagerFactory.getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(ks, STORE_PASS.toCharArray())
            }
            init(kmf.keyManagers, null, null)
        }.serverSocketFactory.createServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1")) as javax.net.ssl.SSLServerSocket
        server.enabledProtocols = arrayOf("TLSv1.3")
        val cert = java.security.KeyStore.getInstance("PKCS12").apply {
            keyStoreFile.inputStream().use { load(it, STORE_PASS.toCharArray()) }
        }.getCertificate("test") as java.security.cert.X509Certificate
        Thread {
            runCatching {
                val sock = server.accept() as SSLSocket
                sock.use { s ->
                    // Delay TLS handshake to simulate a slow connection while session expires.
                    allowHandshake.await(5, TimeUnit.SECONDS)
                    s.startHandshake()
                    handshakeCompleted.countDown()
                    runCatching {
                        val (_, _, body) = readHttpRequest(s)
                        receivedBodyBytes.set(body.size)
                    }
                    serverDone.countDown()
                }
            }
        }.apply { isDaemon = true; start() }
        try {
            val outputReady = CountDownLatch(1)
            val err = AtomicReference<Throwable?>()
            val conn = AndroidTls13.openHttpsConnection(URL("https://localhost:${server.localPort}/reclaim"))
            val worker = Thread {
                try {
                    HaServerTrust.withSnapshot(HaServerTrust.Snapshot("localhost", listOf(cert))) {
                        conn.requestMethod = "PUT"
                        conn.doOutput = true
                        conn.setChunkedStreamingMode(8 * 1024)
                        conn.outputStream
                        outputReady.countDown()
                        // Caller rechecks session admission after handshake and aborts before sending bytes.
                        conn.disconnect()
                    }
                } catch (t: Throwable) {
                    err.set(t)
                }
            }
            worker.start()
            // While TLS handshake is held, getOutputStream() MUST still be blocked.
            assertFalse("getOutputStream returned before TLS handshake completed", outputReady.await(250, TimeUnit.MILLISECONDS))
            allowHandshake.countDown()
            assertTrue("TLS handshake did not complete", handshakeCompleted.await(5, TimeUnit.SECONDS))
            assertTrue("getOutputStream did not return after handshake", outputReady.await(5, TimeUnit.SECONDS))
            worker.join(5_000)
            assertNull("unexpected error: ${err.get()}", err.get())
            assertTrue("server did not observe aborted connection", serverDone.await(5, TimeUnit.SECONDS))
            assertEquals("no body bytes may be sent after pre-write abort", 0, receivedBodyBytes.get())
        } finally {
            allowHandshake.countDown()
            runCatching { server.close() }
        }
    }

    @Test fun `large single-call streaming write slices into pipe and hits backpressure without buffering whole array`() {
        assumeTrue("keytool unavailable", keytoolAvailable)
        val payload = ByteArray(256 * 1024) { idx -> (idx * 31 + 11).toByte() }

        // 1. Prove slicedOutputStream never stages more than WRITE_SLICE_BYTES per sink.write call.
        var maxWriteBytes = 0L
        var maxSourceSize = 0L
        val sinkBytes = java.io.ByteArrayOutputStream()
        val recordingSink = object : okio.Sink {
            override fun write(source: okio.Buffer, byteCount: Long) {
                maxWriteBytes = maxOf(maxWriteBytes, byteCount)
                maxSourceSize = maxOf(maxSourceSize, source.size)
                sinkBytes.write(source.readByteArray(byteCount))
            }
            override fun flush() = Unit
            override fun timeout(): okio.Timeout = okio.Timeout.NONE
            override fun close() = Unit
        }
        OkHttpHttpsURLConnection.slicedOutputStream(recordingSink).use { it.write(payload) }
        assertTrue(
            "expected slice <= ${OkHttpHttpsURLConnection.WRITE_SLICE_BYTES}, got write=$maxWriteBytes source=$maxSourceSize",
            maxWriteBytes <= OkHttpHttpsURLConnection.WRITE_SLICE_BYTES &&
                maxSourceSize <= OkHttpHttpsURLConnection.WRITE_SLICE_BYTES,
        )
        assertArrayEquals(payload, sinkBytes.toByteArray())

        // 2. Prove end-to-end TLS 1.3 streaming hits Pipe backpressure deterministically (independent
        // of kernel loopback TCP buffers) by pausing OkHttp's RequestBody sink after the first write.
        val allowDrain = CountDownLatch(1)
        val firstSlicePaused = CountDownLatch(1)
        val received = AtomicReference<ByteArray?>()
        Tls13OnlyServer { socket ->
            val (_, _, body) = readHttpRequest(socket)
            received.set(body)
            val reply = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK"
            socket.outputStream.write(reply.toByteArray())
            socket.outputStream.flush()
        }.use { srv ->
            val gatedClient = okhttp3.OkHttpClient.Builder()
                .connectionPool(okhttp3.ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
                .fastFallback(false)
                .retryOnConnectionFailure(false)
                .addNetworkInterceptor { chain ->
                    val orig = chain.request()
                    val origBody = orig.body!!
                    val wrapped = object : okhttp3.RequestBody() {
                        override fun contentType() = origBody.contentType()
                        override fun contentLength() = origBody.contentLength()
                        override fun isOneShot() = true
                        override fun writeTo(sink: okio.BufferedSink) {
                            val gated = object : okio.ForwardingSink(sink) {
                                override fun write(source: okio.Buffer, byteCount: Long) {
                                    firstSlicePaused.countDown()
                                    allowDrain.await(10, TimeUnit.SECONDS)
                                    super.write(source, byteCount)
                                }
                            }
                            val forwarding = gated.buffer()
                            origBody.writeTo(forwarding)
                            forwarding.flush()
                        }
                    }
                    chain.proceed(orig.newBuilder().method(orig.method, wrapped).build())
                }
                .build()
            val writeReturned = CountDownLatch(1)
            val err = AtomicReference<Throwable?>()
            val worker = Thread {
                try {
                    HaServerTrust.withSnapshot(srv.trustSnapshot()) {
                        val conn = AndroidTls13.openHttpsConnection(
                            URL("https://localhost:${srv.port}/big-write"),
                            client = gatedClient,
                        )
                        try {
                            conn.requestMethod = "PUT"
                            conn.doOutput = true
                            conn.setChunkedStreamingMode(8 * 1024)
                            conn.outputStream.use { out ->
                                out.write(payload)
                                writeReturned.countDown()
                            }
                            assertEquals(200, conn.responseCode)
                        } finally {
                            conn.disconnect()
                        }
                    }
                } catch (t: Throwable) {
                    err.set(t)
                }
            }
            worker.start()
            assertTrue("first slice did not reach gated sink", firstSlicePaused.await(5, TimeUnit.SECONDS))
            assertFalse("256 KiB write returned without hitting pipe backpressure", writeReturned.await(250, TimeUnit.MILLISECONDS))
            allowDrain.countDown()
            assertTrue("write did not finish after drain resumed", writeReturned.await(5, TimeUnit.SECONDS))
            worker.join(5_000)
            assertNull("unexpected error: ${err.get()}", err.get())
            assertArrayEquals(payload, received.get())
        }
    }

    @Test fun `disconnect from another thread unblocks streaming caller waiting on responseCode`() {
        assumeTrue("keytool unavailable", keytoolAvailable)
        val bodyReceived = CountDownLatch(1)
        val releaseServer = CountDownLatch(1)
        Tls13OnlyServer { socket ->
            readHttpRequest(socket)
            bodyReceived.countDown()
            // Hold response headers indefinitely until client disconnects.
            releaseServer.await(10, TimeUnit.SECONDS)
        }.use { srv ->
            HaServerTrust.withSnapshot(srv.trustSnapshot()) {
                val conn = AndroidTls13.openHttpsConnection(URL("https://localhost:${srv.port}/slow-put"))
                try {
                    conn.requestMethod = "PUT"
                    conn.doOutput = true
                    conn.setChunkedStreamingMode(8 * 1024)
                    conn.readTimeout = 15_000
                    conn.outputStream.use { it.write("hello".toByteArray()) }
                    assertTrue("server did not receive streaming PUT body", bodyReceived.await(5, TimeUnit.SECONDS))
                    Thread {
                        Thread.sleep(100)
                        conn.disconnect()
                    }.start()
                    val started = System.nanoTime()
                    assertThrows(IOException::class.java) {
                        conn.responseCode
                    }
                    val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                    assertTrue("responseCode took too long after disconnect (${elapsedMs}ms)", elapsedMs < 3_000)
                } finally {
                    releaseServer.countDown()
                    conn.disconnect()
                }
            }
        }
    }
}
