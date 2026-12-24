package tsuki.util.network

import okhttp3.Interceptor
import okhttp3.Response

/**
 * Applies a request's positive `max-age` when a successful response has cache directives but no explicit lifetime.
 *
 * Responses marked `no-store`, `no-cache`, `private`, or with an explicit `max-age` are left unchanged.
 */
class CacheControlInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val response = chain.proceed(request)
        val maxAge = request.cacheControl.maxAgeSeconds
        val cacheControl = response.header("Cache-Control")
        if (maxAge <= 0 || !response.isSuccessful || cacheControl == null || !shouldOverride(cacheControl)) {
            return response
        }
        return response.newBuilder()
            .header("Cache-Control", "public, max-age=$maxAge")
            .build()
    }

    private fun shouldOverride(value: String): Boolean {
        val directives = value.split(',').map { it.trim().lowercase() }
        return directives.none {
            it == "no-store" || it == "no-cache" || it == "private" || it.startsWith("max-age=")
        }
    }
}
