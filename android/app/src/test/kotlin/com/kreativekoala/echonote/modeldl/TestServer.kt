package com.kreativekoala.echonote.modeldl

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import java.security.MessageDigest
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList

fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

fun sampleBytes(size: Int, seed: Int = 1): ByteArray = ByteArray(size).also { java.util.Random(seed.toLong()).nextBytes(it) }

/**
 * A model host that behaves like a real one: serves [data] whole (200) or from a Range (206, with If-Range against the
 * ETag, 416 past the end). [script] entries override the next responses one by one so a test can inject faults;
 * an entry returning null falls through to the normal behaviour.
 */
class ObjectServer(var data: ByteArray, var etag: String? = "\"v1\"") : AutoCloseable {
    private val server = MockWebServer()
    val seen = CopyOnWriteArrayList<RecordedRequest>()
    val script = ConcurrentLinkedQueue<(RecordedRequest) -> MockResponse?>()
    var honorRange = true

    /** Like Hugging Face and GitHub: a Range is answered with 206 even when If-Range names another version. */
    var ignoreIfRange = false

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seen += request
                script.poll()?.invoke(request)?.let { return it }
                return normal(request)
            }
        }
        server.start()
    }

    fun url(path: String = "/model.bin"): String = server.url(path).toString()

    fun queue(response: (RecordedRequest) -> MockResponse?) { script.add(response) }

    fun body(from: Int = 0): Buffer = Buffer().write(data, from, data.size - from)

    /** Every response from here sends only part of its body, then drops the connection. */
    fun truncated(status: Int = 200, from: Int = 0, headers: Map<String, String> = emptyMap()): MockResponse =
        MockResponse().setResponseCode(status).setBody(body(from)).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
            .also { r -> headers.forEach { (k, v) -> r.setHeader(k, v) } }

    private fun normal(r: RecordedRequest): MockResponse {
        val from = r.getHeader("Range")?.let { Regex("bytes=(\\d+)-").matchEntire(it)?.groupValues?.get(1)?.toInt() }
        val ifRange = r.getHeader("If-Range")
        if (from != null && honorRange && (ifRange == null || ifRange == etag || ignoreIfRange)) {
            if (from >= data.size) return MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */${data.size}")
            return MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes $from-${data.size - 1}/${data.size}")
                .also { m -> etag?.let { m.setHeader("ETag", it) } }.setBody(body(from))
        }
        return MockResponse().setResponseCode(200).also { m -> etag?.let { m.setHeader("ETag", it) } }.setBody(body())
    }

    override fun close() { server.shutdown() }
}
