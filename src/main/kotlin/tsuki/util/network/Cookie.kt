package tsuki.util.network

import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response

/**
 * Adds cookies for [domain] and its subdomains, replacing matching names while preserving other request cookies.
 */
fun OkHttpClient.Builder.addCookies(
    domain: () -> String,
    cookies: () -> List<Pair<String, String>>,
): OkHttpClient.Builder = addNetworkInterceptor(CookieInterceptor(domain, cookies))

/** List-valued variant of [addCookies]. */
fun OkHttpClient.Builder.addCookies(
    domain: () -> String,
    cookies: List<Pair<String, String>>,
): OkHttpClient.Builder = addCookies(domain) { cookies }

/** Adds or replaces one cookie for [domain] and its subdomains. */
fun OkHttpClient.Builder.addCookie(
    domain: () -> String,
    cookie: Pair<String, String>,
): OkHttpClient.Builder = addCookies(domain, listOf(cookie))

private class CookieInterceptor(
    private val domain: () -> String,
    private val cookies: () -> List<Pair<String, String>>,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val cookieDomain = domain().removePrefix(".").lowercase()
        val host = request.url.host.lowercase()
        if (host != cookieDomain && !host.endsWith(".$cookieDomain")) {
            return chain.proceed(request)
        }

        val additions = cookies()
        if (additions.isEmpty()) return chain.proceed(request)
        val existing = request.header("Cookie")
            ?.split(';')
            ?.map(String::trim)
            .orEmpty()
        val replacedNames = additions.mapTo(mutableSetOf()) { it.first }
        val merged = buildList {
            existing.filterTo(this) { cookie -> cookie.substringBefore('=') !in replacedNames }
            additions.forEach { (name, value) -> add("$name=$value") }
        }.joinToString("; ")
        return chain.proceed(request.newBuilder().header("Cookie", merged).build())
    }
}
