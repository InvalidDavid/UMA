package tsuki.util.network

import okhttp3.HttpUrl
import okhttp3.Protocol
import okhttp3.Request

class Fetch private constructor(
    val kind: Kind,
    val from: String?,
) {
    enum class Kind {
        DOCUMENT,
        XHR,
        SCRIPT,
        IMAGE,
        MEDIA,
        NONE,
    }

    fun from(page: String) = Fetch(kind, page)

    fun from(page: HttpUrl) = from(page.toString())

    companion object {
        val DOCUMENT = Fetch(Kind.DOCUMENT, null)
        val XHR = Fetch(Kind.XHR, null)
        val SCRIPT = Fetch(Kind.SCRIPT, null)
        val IMAGE = Fetch(Kind.IMAGE, null)
        val MEDIA = Fetch(Kind.MEDIA, null)
        val NONE = Fetch(Kind.NONE, null)
    }
}

fun Request.Builder.fetch(fetch: Fetch): Request.Builder = tag(Fetch::class.java, fetch)

class TransportProtocol(val protocol: Protocol)
