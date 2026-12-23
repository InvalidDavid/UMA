package tsuki.util.network

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import java.util.Locale

/**
 * Adds browser-style fetch and language headers to requests tagged with [Fetch].
 *
 * Untagged requests are passed through unchanged. Explicit headers are preserved except that a tagged referrer may
 * replace or remove `Referer` to follow browser referrer rules.
 */
class BrowserHeadersInterceptor(
    private val siteUrl: () -> String,
    private val locales: () -> List<Locale> = { listOf(Locale.getDefault()) },
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val fetch = request.tag(Fetch::class.java) ?: return chain.proceed(request)
        val builder = request.newBuilder()
        val site = siteUrl().toHttpUrlOrNull()
        val page = fetch.from?.let { site?.resolve(it) ?: it.toHttpUrlOrNull() }

        if (page != null) {
            page.refererFor(request.url)?.let { builder.header("Referer", it) }
                ?: builder.removeHeader("Referer")
        }

        if (fetch.kind != Fetch.Kind.NONE) {
            fill(builder, request, "Accept", fetch.kind.accept)
            languageHeader(locales())?.let { fill(builder, request, "Accept-Language", it) }
            fill(builder, request, "Sec-Fetch-Mode", fetch.kind.mode)
            fill(builder, request, "Sec-Fetch-Dest", fetch.kind.destination)
            fill(builder, request, "Sec-Fetch-Site", page?.relationTo(request.url) ?: "none")

            if (fetch.kind == Fetch.Kind.DOCUMENT) {
                fill(builder, request, "Sec-Fetch-User", "?1")
                fill(builder, request, "Upgrade-Insecure-Requests", "1")
            }
        }

        return chain.proceed(builder.build())
    }

    private fun fill(builder: Request.Builder, request: Request, name: String, value: String) {
        if (request.header(name) == null) builder.header(name, value)
    }

    private fun HttpUrl.refererFor(target: HttpUrl): String? {
        if (isHttps && !target.isHttps) return null
        val safePage = newBuilder().username("").password("").fragment(null)
        return if (sameOrigin(target)) {
            safePage.build().toString()
        } else {
            safePage.encodedPath("/").query(null).build().toString()
        }
    }

    private fun HttpUrl.sameOrigin(other: HttpUrl): Boolean =
        scheme == other.scheme && host == other.host && port == other.port

    private fun HttpUrl.relationTo(other: HttpUrl): String = when {
        sameOrigin(other) -> "same-origin"
        registrableDomain() == other.registrableDomain() -> "same-site"
        else -> "cross-site"
    }

    private fun HttpUrl.registrableDomain(): String =
        runCatching { topPrivateDomain() }.getOrNull()
            ?: host.split('.').takeLast(2).joinToString(".")

    private val Fetch.Kind.accept: String
        get() = when (this) {
            Fetch.Kind.DOCUMENT -> "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
            Fetch.Kind.IMAGE -> "image/avif,image/webp,image/apng,image/svg+xml,image/*,*/*;q=0.8"
            else -> "*/*"
        }

    private val Fetch.Kind.mode: String
        get() = when (this) {
            Fetch.Kind.DOCUMENT -> "navigate"
            Fetch.Kind.XHR -> "cors"
            else -> "no-cors"
        }

    private val Fetch.Kind.destination: String
        get() = when (this) {
            Fetch.Kind.DOCUMENT -> "document"
            Fetch.Kind.XHR -> "empty"
            Fetch.Kind.SCRIPT -> "script"
            Fetch.Kind.IMAGE -> "image"
            Fetch.Kind.MEDIA -> "audio"
            Fetch.Kind.NONE -> ""
        }

    private fun languageHeader(locales: List<Locale>): String? {
        val languages = locales.asSequence()
            .filter { it.language.isNotBlank() }
            .flatMap { locale ->
                sequenceOf(
                    locale.toLanguageTag(),
                    locale.language.takeIf { locale.country.isNotBlank() },
                )
            }
            .filterNotNull()
            .distinct()
            .take(10)
            .toList()

        return languages.takeIf { it.isNotEmpty() }?.mapIndexed { index, language ->
            if (index == 0) language else "$language;q=0.${(10 - index).coerceAtLeast(1)}"
        }?.joinToString(",")
    }
}

/** Installs [BrowserHeadersInterceptor] as a network interceptor. */
fun okhttp3.OkHttpClient.Builder.addBrowserHeaders(
    siteUrl: () -> String,
    locales: () -> List<Locale> = { listOf(Locale.getDefault()) },
): okhttp3.OkHttpClient.Builder = addNetworkInterceptor(BrowserHeadersInterceptor(siteUrl, locales))
