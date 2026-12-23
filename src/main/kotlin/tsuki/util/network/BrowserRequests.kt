package tsuki.util.network

import okhttp3.HttpUrl
import okhttp3.Protocol
import okhttp3.Request

/**
 * Describes the browser-style request type and its optional initiating page.
 *
 * Use [Request.Builder.fetch] to attach one to a request. [Fetch.NONE] only supplies its referrer;
 * requests without a tag are left alone by [BrowserHeadersInterceptor].
 */
class Fetch private constructor(
    val kind: Kind,
    val from: String?,
) {
    /** The corresponding filter in a browser's Network panel. */
    enum class Kind {
        DOCUMENT,
        XHR,
        SCRIPT,
        IMAGE,
        MEDIA,
        NONE,
    }

    /** Marks [page] as the initiating page for the request. */
    fun from(page: String) = Fetch(kind, page)

    /** Marks [page] as the initiating page for the request. */
    fun from(page: HttpUrl) = from(page.toString())

    companion object {
        /** A page navigation. */
        val DOCUMENT = Fetch(Kind.DOCUMENT, null)

        /** A page's fetch/XHR request. */
        val XHR = Fetch(Kind.XHR, null)

        /** A script request. */
        val SCRIPT = Fetch(Kind.SCRIPT, null)

        /** An image request. */
        val IMAGE = Fetch(Kind.IMAGE, null)

        /** An audio/video request. */
        val MEDIA = Fetch(Kind.MEDIA, null)

        /** Do not add browser headers. */
        val NONE = Fetch(Kind.NONE, null)
    }
}

/** Tags this request for browser-style headers. */
fun Request.Builder.fetch(fetch: Fetch): Request.Builder =
    tag(Fetch::class.java, fetch).tag(Fetch.Kind::class.java, fetch.kind)

/** Transport metadata for clients that replace OkHttp's network transport. */
class TransportProtocol(val protocol: Protocol)

internal val Request.kind: Fetch.Kind?
    get() = tag(Fetch.Kind::class.java) ?: tag(Fetch::class.java)?.kind
