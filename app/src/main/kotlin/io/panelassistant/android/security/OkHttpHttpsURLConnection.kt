package io.panelassistant.android.security

import okhttp3.Call
import okhttp3.Callback
import okhttp3.Headers
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import okio.BufferedSink
import okio.Pipe
import okio.Sink
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.ProtocolException
import java.net.Proxy
import java.net.URL
import java.security.KeyStore
import java.security.cert.Certificate
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Minimal [HttpsURLConnection] backed by the app's OkHttp 5 client so Android 8–9 callers using
 * `URL("https://...").openConnection()` negotiate TLS 1.3 through bundled Conscrypt rather than
 * failing in Android 8.1's TLS-1.2-only `com.android.okhttp`.
 *
 * Non-streaming requests execute synchronously on the calling thread (preserving [HaServerTrust.withSnapshot]
 * thread-local overrides). Streaming requests (`setFixedLengthStreamingMode` / `setChunkedStreamingMode`)
 * stream through an [okio.Pipe] so large blob uploads never buffer in memory, and [disconnect] cancels
 * both the pipe and the OkHttp call so mid-transfer aborts stop cleanly without sending a closing chunk.
 */
internal class OkHttpHttpsURLConnection(
    url: URL,
    private val baseClient: OkHttpClient,
    private val proxy: Proxy? = null,
) : HttpsURLConnection(url) {

    private val requestHeaders = Headers.Builder()
    private val customSslFactory = AtomicReference<SSLSocketFactory?>()
    private val customHostnameVerifier = AtomicReference<HostnameVerifier?>()
    private val callRef = AtomicReference<Call?>()
    private val responseRef = AtomicReference<Response?>()
    private val pipeRef = AtomicReference<Pipe?>()
    private val streamingReadyRef = AtomicReference<CompletableFuture<Unit>?>()
    private val streamingResponseRef = AtomicReference<CompletableFuture<Result<Response>>?>()
    private var bufferedBody: ByteArrayOutputStream? = null
    private var streamingSink: OutputStream? = null
    private var executed: Result<Response>? = null
    @Volatile private var disconnected = false

    override fun setSSLSocketFactory(sf: SSLSocketFactory?) {
        super.setSSLSocketFactory(sf)
        customSslFactory.set(sf)
    }

    override fun setHostnameVerifier(v: HostnameVerifier?) {
        super.setHostnameVerifier(v)
        customHostnameVerifier.set(v)
    }

    override fun setRequestProperty(key: String?, value: String?) {
        check(!connected) { "Already connected" }
        if (key == null) return
        if (value == null) requestHeaders.removeAll(key) else requestHeaders.set(key, value)
    }

    override fun addRequestProperty(key: String?, value: String?) {
        check(!connected) { "Already connected" }
        if (key == null || value == null) return
        requestHeaders.add(key, value)
    }

    override fun getRequestProperty(key: String?): String? = key?.let { requestHeaders[it] }

    override fun getRequestProperties(): Map<String, List<String>> {
        check(!connected) { "Already connected" }
        return Collections.unmodifiableMap(requestHeaders.build().toMultimap())
    }

    override fun getOutputStream(): OutputStream {
        if (!doOutput) throw ProtocolException("cannot write to a URLConnection if doOutput=false")
        if (requestMethod == "GET") requestMethod = "POST"
        if (disconnected) throw IOException("Connection disconnected")
        if (isStreaming()) {
            streamingSink?.let { return it }
            return startStreamingUpload()
        }
        if (connected) throw ProtocolException("cannot write output after reading input")
        return bufferedBody ?: ByteArrayOutputStream().also { bufferedBody = it }
    }

    private fun fixedLength(): Long =
        if (fixedContentLengthLong >= 0L) fixedContentLengthLong else fixedContentLength.toLong()

    private fun isStreaming(): Boolean = fixedLength() >= 0L || chunkLength > 0

    private fun startStreamingUpload(): OutputStream {
        val pipe = Pipe(PIPE_BUFFER_BYTES)
        pipeRef.set(pipe)
        if (disconnected) {
            pipe.cancel()
            throw IOException("Connection disconnected")
        }
        val expectedLength = fixedLength()
        val mediaType = requestHeaders["Content-Type"]?.toMediaTypeOrNull()
        val streamReady = CompletableFuture<Unit>()
        streamingReadyRef.set(streamReady)
        val body = object : RequestBody() {
            override fun contentType(): MediaType? = mediaType
            override fun contentLength(): Long = expectedLength
            override fun isOneShot(): Boolean = true
            override fun writeTo(sink: BufferedSink) {
                streamReady.complete(Unit)
                try {
                    pipe.source.use { source -> sink.writeAll(source) }
                } catch (error: IOException) {
                    pipe.cancel()
                    throw error
                }
            }
        }
        val future = CompletableFuture<Result<Response>>()
        streamingResponseRef.set(future)
        val call = buildCall(buildRequest(body))
        callRef.set(call)
        if (disconnected) {
            val cancelError = IOException("Connection disconnected")
            call.cancel()
            pipe.cancel()
            streamReady.completeExceptionally(cancelError)
            future.complete(Result.failure(cancelError))
            throw cancelError
        }
        connected = true
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                pipe.cancel()
                streamReady.completeExceptionally(e)
                future.complete(Result.failure(e))
            }

            override fun onResponse(call: Call, response: Response) {
                if (disconnected) {
                    val cancelError = IOException("Connection disconnected")
                    response.close()
                    streamReady.completeExceptionally(cancelError)
                    future.complete(Result.failure(cancelError))
                } else {
                    responseRef.set(response)
                    streamReady.complete(Unit)
                    future.complete(Result.success(response))
                }
            }
        })
        // Wait until TCP/TLS setup and request headers are ready (writeTo started) before
        // returning the OutputStream, matching HttpURLConnection.getOutputStream() semantics
        // so callers such as BackupReclaimSession can recheck session admission before writing.
        try {
            streamReady.get()
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            disconnect()
            throw InterruptedIOException("Interrupted while connecting streaming request").apply { initCause(interrupted) }
        } catch (execution: ExecutionException) {
            val cause = execution.cause
            if (cause is IOException) throw cause
            throw IOException("HTTP request failed", cause)
        }
        if (disconnected) throw IOException("Connection disconnected")
        val out = slicedOutputStream(pipe.sink)
        streamingSink = out
        return out
    }

    @Synchronized
    private fun execute(): Response {
        executed?.let { prior ->
            return prior.getOrElse { throw it as IOException }
        }
        val future = streamingResponseRef.get()
        if (future != null) {
            runCatching { streamingSink?.close() }
            val result = try {
                future.get()
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                Result.failure(InterruptedIOException("Interrupted while awaiting HTTP response").apply { initCause(interrupted) })
            } catch (execution: ExecutionException) {
                val cause = execution.cause
                Result.failure(if (cause is IOException) cause else IOException("HTTP request failed", cause))
            }
            executed = result
            return result.getOrElse { throw it as IOException }
        }
        val mediaType = requestHeaders["Content-Type"]?.toMediaTypeOrNull()
        val body = when {
            bufferedBody != null -> bufferedBody!!.toByteArray().toRequestBody(mediaType)
            doOutput || requestMethod in METHODS_REQUIRING_BODY -> ByteArray(0).toRequestBody(mediaType)
            else -> null
        }
        val call = buildCall(buildRequest(body))
        callRef.set(call)
        if (disconnected) {
            call.cancel()
            val error = IOException("Connection disconnected")
            executed = Result.failure(error)
            throw error
        }
        connected = true
        return try {
            val response = call.execute()
            if (disconnected) {
                response.close()
                val error = IOException("Connection disconnected")
                executed = Result.failure(error)
                throw error
            }
            responseRef.set(response)
            executed = Result.success(response)
            response
        } catch (error: IOException) {
            executed = Result.failure(error)
            throw error
        }
    }

    private fun buildRequest(body: RequestBody?): Request {
        val builder = Request.Builder().url(url)
        val builtHeaders = requestHeaders.build()
        for (i in 0 until builtHeaders.size) {
            val name = builtHeaders.name(i)
            if (body != null && name.equals("Content-Type", ignoreCase = true)) continue
            builder.addHeader(name, builtHeaders.value(i))
        }
        return builder.method(requestMethod, body).build()
    }

    private fun buildCall(request: Request): Call {
        val builder = baseClient.newBuilder()
            .connectTimeout(connectTimeout.toLong().coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            .readTimeout(readTimeout.toLong().coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            .writeTimeout(readTimeout.toLong().coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            .followRedirects(instanceFollowRedirects)
            .followSslRedirects(instanceFollowRedirects)
        if (proxy != null) builder.proxy(proxy)
        customHostnameVerifier.get()?.let { builder.hostnameVerifier(it) }
        val customFactory = customSslFactory.get()
        val trustManager = defaultTrustManager()
        if (customFactory != null) {
            builder.sslSocketFactory(customFactory, trustManager)
        } else {
            // Fresh SSLContext per connection so TLS 1.3 session tickets cached during a
            // HaServerTrust.withSnapshot probe or before a certificate rotation cannot bypass
            // TrustManager verification on a later call.
            val sslContext = SSLContext.getInstance("TLS").apply {
                init(null, arrayOf(trustManager), null)
            }
            builder.sslSocketFactory(sslContext.socketFactory, trustManager)
        }
        // Streaming requests enqueue onto OkHttp's dispatcher thread, which does not inherit
        // HaServerTrust.withSnapshot's ThreadLocal. Re-bind any active override around the call.
        HaServerTrust.currentOverride()?.let { inherited ->
            builder.addInterceptor { chain ->
                HaServerTrust.withSnapshot(inherited) { chain.proceed(chain.request()) }
            }
        }
        return builder.build().newCall(request)
    }

    override fun connect() {
        execute()
    }

    override fun getResponseCode(): Int = execute().code

    override fun getResponseMessage(): String = execute().message

    override fun getInputStream(): InputStream {
        val response = execute()
        if (response.code >= HTTP_BAD_REQUEST) {
            if (response.code == HTTP_NOT_FOUND || response.code == HTTP_GONE) {
                throw FileNotFoundException(url.toString())
            }
            throw IOException("Server returned HTTP response code: ${response.code} for URL: $url")
        }
        return response.body.byteStream()
    }

    override fun getErrorStream(): InputStream? {
        val response = responseRef.get() ?: return null
        return if (response.code >= HTTP_BAD_REQUEST) response.body.byteStream() else null
    }

    override fun getContentLengthLong(): Long {
        val response = execute()
        return response.header("Content-Length")?.toLongOrNull() ?: response.body.contentLength()
    }

    override fun getContentLength(): Int {
        val len = contentLengthLong
        return if (len in 0..Int.MAX_VALUE) len.toInt() else -1
    }

    override fun getHeaderField(name: String?): String? {
        val response = responseOrNull() ?: return null
        return if (name == null) statusLine(response) else response.header(name)
    }

    override fun getHeaderField(n: Int): String? {
        val response = responseOrNull() ?: return null
        if (n == 0) return statusLine(response)
        val index = n - 1
        return if (index in 0 until response.headers.size) response.headers.value(index) else null
    }

    override fun getHeaderFieldKey(n: Int): String? {
        val response = responseOrNull() ?: return null
        if (n == 0) return null
        val index = n - 1
        return if (index in 0 until response.headers.size) response.headers.name(index) else null
    }

    override fun getHeaderFields(): Map<String?, List<String>> {
        val response = responseOrNull() ?: return emptyMap()
        val map = LinkedHashMap<String?, List<String>>()
        map[null] = listOf(statusLine(response))
        map.putAll(response.headers.toMultimap())
        return Collections.unmodifiableMap(map)
    }

    override fun disconnect() {
        disconnected = true
        val cancelError = IOException("Connection disconnected")
        streamingReadyRef.getAndSet(null)?.completeExceptionally(cancelError)
        pipeRef.getAndSet(null)?.cancel()
        callRef.getAndSet(null)?.cancel()
        streamingResponseRef.getAndSet(null)?.complete(Result.failure(cancelError))
        runCatching { responseRef.getAndSet(null)?.close() }
    }

    override fun usingProxy(): Boolean = proxy != null && proxy.type() != Proxy.Type.DIRECT

    override fun getCipherSuite(): String =
        responseRef.get()?.handshake?.cipherSuite?.javaName
            ?: throw IllegalStateException("Connection has not yet been established")

    override fun getLocalCertificates(): Array<Certificate>? =
        responseRef.get()?.handshake?.localCertificates?.takeIf { it.isNotEmpty() }?.toTypedArray()

    override fun getServerCertificates(): Array<Certificate> =
        responseRef.get()?.handshake?.peerCertificates?.takeIf { it.isNotEmpty() }?.toTypedArray()
            ?: throw SSLPeerUnverifiedException("Peer not verified")

    private fun responseOrNull(): Response? = runCatching { execute() }.getOrNull()

    private fun statusLine(response: Response): String =
        "${response.protocol.toString().uppercase()} ${response.code} ${response.message}".trimEnd()

    internal companion object {
        const val PIPE_BUFFER_BYTES = 64L * 1024L
        const val WRITE_SLICE_BYTES = 8 * 1024
        val METHODS_REQUIRING_BODY = setOf("POST", "PUT", "PATCH")

        /**
         * Slice large `write(byte[])` calls directly into [sink] so callers handing a multi-megabyte
         * array hit [Pipe] backpressure without duplicating the whole array in an intermediate buffer.
         */
        internal fun slicedOutputStream(sink: Sink, sliceBytes: Int = WRITE_SLICE_BYTES): OutputStream {
            val scratch = Buffer()
            val closed = AtomicBoolean(false)
            return object : OutputStream() {
                @Synchronized
                override fun write(b: Int) {
                    scratch.writeByte(b)
                    sink.write(scratch, 1L)
                }

                @Synchronized
                override fun write(b: ByteArray, off: Int, len: Int) {
                    if (off < 0 || len < 0 || off > b.size - len) {
                        throw IndexOutOfBoundsException("off=$off len=$len size=${b.size}")
                    }
                    var offset = off
                    var remaining = len
                    while (remaining > 0) {
                        val step = minOf(remaining, sliceBytes)
                        scratch.write(b, offset, step)
                        sink.write(scratch, step.toLong())
                        offset += step
                        remaining -= step
                    }
                }

                @Synchronized
                override fun flush() {
                    sink.flush()
                }

                @Synchronized
                override fun close() {
                    if (closed.compareAndSet(false, true)) {
                        try {
                            sink.flush()
                        } finally {
                            sink.close()
                        }
                    }
                }
            }
        }

        fun defaultTrustManager(): X509TrustManager {
            val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            factory.init(null as KeyStore?)
            return factory.trustManagers.filterIsInstance<X509TrustManager>().first()
        }
    }
}
