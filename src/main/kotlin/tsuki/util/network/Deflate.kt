package tsuki.util.network

import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.ResponseBody
import okio.BufferedSource
import okio.InflaterSource
import okio.Source
import okio.buffer
import java.util.zip.Inflater

/** Decodes zlib-wrapped or raw response bodies whose `Content-Encoding` is `deflate`. */
class DeflateInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        if (response.header("Content-Encoding")?.equals("deflate", ignoreCase = true) != true) {
            return response
        }

        val body = response.body
        val compressed = body.source()
        if (!compressed.request(2)) {
            body.close()
            return response.newBuilder()
                .removeHeader("Content-Encoding")
                .removeHeader("Content-Length")
                .body(emptyBody(body))
                .build()
        }

        val cmf = compressed.buffer[0].toInt() and 0xff
        val flg = compressed.buffer[1].toInt() and 0xff
        val zlibStream = cmf and 0x0f == 8 && (cmf * 256 + flg) % 31 == 0
        val inflaterSource = InflaterSource(compressed, Inflater(!zlibStream)).buffer()
        return response.newBuilder()
            .removeHeader("Content-Encoding")
            .removeHeader("Content-Length")
            .body(decodedBody(body, inflaterSource))
            .build()
    }

    private fun emptyBody(original: ResponseBody): ResponseBody = object : ResponseBody() {
        override fun contentType() = original.contentType()
        override fun contentLength() = 0L
        override fun source() = okio.Buffer()
    }

    private fun decodedBody(original: ResponseBody, source: BufferedSource): ResponseBody = object : ResponseBody() {
        override fun contentType() = original.contentType()
        override fun contentLength() = -1L
        override fun source() = source
    }
}
