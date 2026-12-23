package tsuki.util.network

import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer

/**
 * Applies a cyclic XOR transform to successful response bodies when [keyProvider] returns a key.
 *
 * @param contentType optional media type override for the transformed response
 * @param keyProvider returns the key for a request, or `null` when its response should be left unchanged
 */
open class XorInterceptor(
    private val contentType: MediaType? = null,
    private val keyProvider: (Request) -> ByteArray?,
) : Interceptor {
    constructor(keyProvider: (Request) -> ByteArray?) : this(null, keyProvider)

    constructor(
        key: ByteArray,
        contentType: MediaType? = null,
        predicate: (Request) -> Boolean = { true },
    ) : this(contentType, { if (predicate(it)) key else null })

    constructor(
        key: Byte,
        contentType: MediaType? = null,
        predicate: (Request) -> Boolean = { true },
    ) : this(byteArrayOf(key), contentType, predicate)

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val response = chain.proceed(request)
        if (!response.isSuccessful) return response
        val key = keyProvider(request)?.takeIf(ByteArray::isNotEmpty) ?: return response

        val original = response.body
        val decodedSource = XorSource(original.source(), key).buffer()
        val decodedBody = object : ResponseBody() {
            override fun contentType() = contentType ?: original.contentType()
            override fun contentLength() = original.contentLength()
            override fun source(): BufferedSource = decodedSource
        }
        return response.newBuilder().body(decodedBody).build()
    }

    private class XorSource(
        private val upstream: BufferedSource,
        private val key: ByteArray,
    ) : Source {
        private var offset = 0

        override fun read(sink: Buffer, byteCount: Long): Long {
            if (byteCount == 0L) return 0L
            val chunk = Buffer()
            val count = upstream.read(chunk, minOf(byteCount, 8_192L))
            if (count == -1L) return -1L
            repeat(count.toInt()) {
                val byte = chunk.readByte().toInt()
                sink.writeByte(byte xor key[offset].toInt())
                offset = (offset + 1) % key.size
            }
            return count
        }

        override fun timeout(): Timeout = upstream.timeout()

        override fun close() = upstream.close()
    }
}
