package tsuki.util.network

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response

/**
 * Refreshes a source's base URL on the first request and moves requests from its previous host to the new one.
 *
 * The [fetch] callback runs lazily once per interceptor instance, when the first request arrives.
 */
class BaseUrlFetchInterceptor(
    private val baseUrl: () -> String,
    private val fetch: () -> Unit,
) : Interceptor {
    private val previousUrl: HttpUrl? by lazy {
        val previous = baseUrl()
        fetch()
        previous.takeIf { it != baseUrl() }?.toHttpUrl()
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val old = previousUrl?.takeIf { it.host == request.url.host } ?: return chain.proceed(request)
        return chain.proceed(request.moveTo(old, baseUrl().toHttpUrl()))
    }

    private fun Request.moveTo(old: HttpUrl, new: HttpUrl): Request {
        val oldOrigin = old.toString().removeSuffix("/")
        val newOrigin = new.toString().removeSuffix("/")
        fun String.moved() = if (startsWith(oldOrigin)) newOrigin + removePrefix(oldOrigin) else this

        val fetch = tag(Fetch::class.java)
        return newBuilder().apply {
            url(url.newBuilder().scheme(new.scheme).host(new.host).port(new.port).build())
            this@moveTo.header("Referer")?.moved()?.let { header("Referer", it) }
            this@moveTo.header("Origin")?.moved()?.let { header("Origin", it) }
            tag(Fetch::class.java, fetch?.let { requestFetch ->
                requestFetch.from?.let { requestFetch.from(it.moved()) } ?: requestFetch
            })
        }.build()
    }
}
