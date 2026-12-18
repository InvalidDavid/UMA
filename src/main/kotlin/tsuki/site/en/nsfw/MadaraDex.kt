package tsuki.site.en.nsfw

import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.config.ConfigKey
import tsuki.network.CommonHeaders
import tsuki.network.UserAgents
import tsuki.parsers.MadaraParser
import tsuki.exception.ParseException

import tsuki.model.ContentRating
import tsuki.model.ContentType
import tsuki.model.Manga
import tsuki.model.MangaChapter
import tsuki.model.MangaListFilter
import tsuki.model.MangaListFilterCapabilities
import tsuki.model.MangaListFilterOptions
import tsuki.model.MangaPage
import tsuki.model.MangaParserSource
import tsuki.model.MangaState
import tsuki.model.MangaTag
import tsuki.model.RATING_UNKNOWN
import tsuki.model.SortOrder

import tsuki.util.LinkResolver
import tsuki.util.generateUid
import tsuki.util.getCookies
import tsuki.util.insertCookies
import tsuki.util.nullIfEmpty
import tsuki.util.parseHtml
import tsuki.util.toAbsoluteUrl
import tsuki.util.toRelativeUrl

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.FormBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.MediaType.Companion.toMediaType
import org.json.JSONObject
import tsuki.Broken
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private const val READER_HOST = "madaradex.invalid"
private const val READER_CIPHER_PREFIX = "/mdx-reader-cipher/v1/"
private const val READER_PROOF_LABEL = "reader-cipher-key-v1"
private const val READER_CHALLENGE_LABEL = "reader-document-challenge-v1"
private const val READER_IV_SIZE = 12
private const val READER_ERROR = "Chapter access refused, retry"
private val READER_IMAGE_TYPES = listOf("", "image/avif", "image/gif", "image/jpeg", "image/png", "image/webp")

@Broken("Chapter Images broken")
@MangaSourceParser("MADARADEX", "MadaraDex", "en", ContentType.HENTAI)
internal class MadaraDex(context: MangaLoaderContext) :
    MadaraParser(context, MangaParserSource.MADARADEX, "madaradex.org", pageSize = 24) {

    init {
        context.cookieJar.insertCookies(domain, "wpmanga-adault=1")
    }

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.remove(userAgentKey)
    }

    override fun getRequestHeaders() = super.getRequestHeaders()
        .newBuilder()
        .set(CommonHeaders.USER_AGENT, UserAgents.CHROME_DESKTOP)
        .set(CommonHeaders.REFERER, "https://$domain/")
        .build()

    override val authUrl: String
        get() = "https://$domain"

    override suspend fun isAuthorized(): Boolean {
        return context.cookieJar.getCookies(domain).any {
            it.name.contains("cm_uaid")
        }
    }

    override val listUrl = "title/"
    override val tagPrefix = "genre/"
    override val postReq = true
    override val stylePage = ""

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED,
        SortOrder.NEWEST,
        SortOrder.POPULARITY,
    )

    override val filterCapabilities: MangaListFilterCapabilities
        get() = MangaListFilterCapabilities(
            isMultipleTagsSupported = true,
            isTagsExclusionSupported = true,
            isSearchSupported = true,
            isSearchWithFiltersSupported = true,
        )

    override suspend fun getFilterOptions() = MangaListFilterOptions(
        availableTags = fetchAvailableTags(),
        availableStates = EnumSet.of(
            MangaState.ONGOING,
            MangaState.FINISHED,
            MangaState.PAUSED,
            MangaState.ABANDONED,
        ),
    )

    override suspend fun fetchAvailableTags(): Set<MangaTag> {
        val doc = webClient.httpGet("https://$domain/all/").parseHtml()
        return doc.select("select[name^=genre_state]").mapNotNullTo(LinkedHashSet()) { select ->
            val id = select.attr("name").substringAfter('[').substringBefore(']')
            val title = select.parent()?.ownText()?.trim()
            if (id.isEmpty() || title.isNullOrEmpty()) null else MangaTag(title, id, source)
        }
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val url = "https://$domain/all/".toHttpUrl().newBuilder().apply {
            addQueryParameter("mdxr_index", "1")
            addQueryParameter("mdxr_page", (page + 1).toString())
            addQueryParameter(
                "order",
                when (order) {
                    SortOrder.NEWEST -> "new"
                    SortOrder.POPULARITY -> "popular"
                    else -> "latest"
                },
            )
            filter.query?.takeIf { it.isNotBlank() }?.let { addQueryParameter("q", it) }
            filter.states.firstOrNull()?.let { state ->
                addQueryParameter(
                    "status",
                    when (state) {
                        MangaState.FINISHED -> "end"
                        MangaState.PAUSED -> "on-hold"
                        MangaState.ABANDONED -> "canceled"
                        else -> "on-going"
                    },
                )
            }
            filter.tags.forEach { addQueryParameter("genre_state[${it.key}]", "include") }
            filter.tagsExclude.forEach { addQueryParameter("genre_state[${it.key}]", "exclude") }
            if (filter.tags.size > 1) addQueryParameter("match", "all")
        }.build()
        val doc = webClient.httpGet(url).parseHtml()
        return doc.select("article.mdxr-card").mapNotNull { card ->
            val a = card.selectFirst("h3 a[href]") ?: return@mapNotNull null
            val href = a.attr("abs:href").toRelativeUrl(domain)
            Manga(
                id = generateUid(href),
                title = a.text().trim().ifEmpty { a.attr("title") },
                url = href,
                publicUrl = href.toAbsoluteUrl(domain),
                coverUrl = card.selectFirst("img.mdxr-cover")?.attr("abs:src"),
                altTitles = emptySet(),
                rating = RATING_UNKNOWN,
                contentRating = ContentRating.ADULT,
                tags = emptySet(),
                state = null,
                authors = emptySet(),
                source = source,
            )
        }
    }

    override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
        if (link.host != domain) return null
        val segments = link.pathSegments.filter { it.isNotEmpty() }
        if (segments.size != 2 || segments[0] != "title") return null
        val href = "/title/${segments[1]}/"
        return getDetails(
            Manga(
                id = generateUid(href),
                title = "",
                url = href,
                publicUrl = href.toAbsoluteUrl(domain),
                coverUrl = null,
                altTitles = emptySet(),
                rating = RATING_UNKNOWN,
                contentRating = ContentRating.ADULT,
                tags = emptySet(),
                state = null,
                authors = emptySet(),
                source = source,
            ),
        )
    }

    override suspend fun getDetails(manga: Manga): Manga {
        val doc = webClient.httpGet(manga.url.toAbsoluteUrl(domain)).parseHtml()
        val state = when (doc.selectFirst("[data-series-status]")?.attr("data-series-status")) {
            "on-going" -> MangaState.ONGOING
            "end" -> MangaState.FINISHED
            "on-hold" -> MangaState.PAUSED
            "canceled" -> MangaState.ABANDONED
            else -> null
        }
        return manga.copy(
            title = doc.selectFirst("h1#mdxr-series-title")?.text()?.trim() ?: manga.title,
            coverUrl = doc.selectFirst("img.mdxr-cover")?.attr("abs:src") ?: manga.coverUrl,
            altTitles = doc.select(".mdxr-alternative-copy").mapNotNullTo(HashSet()) { it.text().trim().nullIfEmpty() },
            description = doc.selectFirst("#mdxr-summary-text")?.html(),
            tags = doc.select("a[href*=/genre/]").mapNotNullTo(LinkedHashSet()) { a ->
                val key = a.attr("href").trimEnd('/').substringAfterLast('/')
                val title = a.text().trim()
                if (key.isEmpty() || title.isEmpty()) null else MangaTag(title, key, source)
            },
            authors = doc.select("a[href*=/authors/], a[href*=/artists/]").mapNotNullTo(LinkedHashSet()) {
                it.text().trim().nullIfEmpty()
            },
            state = state,
            contentRating = ContentRating.ADULT,
            chapters = parseChapters(doc),
        )
    }

    private fun parseChapters(doc: Document): List<MangaChapter> {
        val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
        return doc.select("li.wp-manga-chapter > a[href]").map { a -> parseChapter(a, dateFormat) }.reversed()
    }

    private fun parseChapter(a: Element, dateFormat: SimpleDateFormat): MangaChapter {
        val href = a.attr("abs:href").toRelativeUrl(domain)
        val nameEl = a.selectFirst("span.mdxr-chapter-name")
        val title = nameEl?.text()?.trim()?.nullIfEmpty() ?: a.text().trim()
        val date = a.parent()?.selectFirst("time.chapter-release-date")?.attr("datetime")
        return MangaChapter(
            id = generateUid(href),
            title = title,
            number = nameEl?.attr("data-chapter-number")?.toFloatOrNull() ?: 0f,
            volume = 0,
            url = href,
            uploadDate = runCatching { dateFormat.parse(date!!)!!.time }.getOrDefault(0L),
            source = source,
            scanlator = null,
            branch = null,
        )
    }

    private val readerKeys = KeyPairGenerator.getInstance("EC")
        .apply { initialize(ECGenParameterSpec("secp256r1")) }
        .generateKeyPair()

    private val readerGrants = object : LinkedHashMap<String, ReaderGrant>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ReaderGrant>?) = size > 8
    }
    private val readerLock = Mutex()

    @Volatile
    private var readerFailure: ReaderFailure? = null

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        val chapterUrl = chapter.url.toAbsoluteUrl(domain)
        val grant = readerGrant(chapterUrl)
        if (grant.pages.isEmpty()) throw ParseException("No pages found", chapterUrl)

        return List(grant.pages.size) { index ->
            val pageUrl = readerPageUrl(chapterUrl, index)
            MangaPage(
                id = generateUid(pageUrl),
                url = pageUrl,
                preview = null,
                source = source,
            )
        }
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.url.host == READER_HOST) {
            return try {
                runBlocking { readerPage(request) }
            } catch (e: IOException) {
                throw e
            } catch (e: Exception) {
                throw IOException(e.message, e)
            }
        }
        return super.intercept(chain)
    }

    private fun readerPageUrl(chapterUrl: String, index: Int): String =
        "https://$READER_HOST/".toHttpUrl().newBuilder()
            .addQueryParameter("chapter", chapterUrl)
            .addQueryParameter("index", index.toString())
            .build()
            .toString()

    private suspend fun readerPage(request: Request): Response {
        val chapterUrl = request.url.queryParameter("chapter")
            ?: throw IOException("Missing chapter parameter")
        val index = request.url.queryParameter("index")?.toIntOrNull()
            ?: throw IOException("Missing index parameter")

        val grant = readerGrant(chapterUrl)
        return grant.page(index)
            ?: readerGrant(chapterUrl, rejected = grant).page(index)
            ?: throw IOException(READER_ERROR)
    }

    private suspend fun readerGrant(chapterUrl: String, rejected: ReaderGrant? = null): ReaderGrant =
        readerLock.withLock {
            readerGrants[chapterUrl]?.takeIf { it !== rejected && !it.expired }?.let { return it }

            readerFailure
                ?.takeIf { it.chapterUrl == chapterUrl && System.nanoTime() - it.at < 10_000_000_000L }
                ?.let { throw it.error }

            try {
                val doc = webClient.httpGet(chapterUrl).parseHtml()
                authorizeReaderLocked(chapterUrl, doc)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                readerFailure = ReaderFailure(chapterUrl, System.nanoTime(), e)
                throw e
            }
        }

    private fun authorizeReaderLocked(chapterUrl: String, document: Document): ReaderGrant {
        val config = parseProtectionConfig(document)
        val claim = document.selectFirst("img[data-mdx-chapter-claim]")?.attr("data-mdx-chapter-claim")
            ?: throw IOException("Chapter has no protection claim")
        val origin = "https://$domain"

        fun access(step: String, vararg fields: Pair<String, String>): ReaderAccessResponse {
            val body = FormBody.Builder()
                .add("chapter_claim", claim)
                .add("reader_public_key", base64Url(readerKeys.public.encoded))
                .add("reader_step", step)
                .apply { fields.forEach { (k, v) -> add(k, v) } }
                .build()
            val request = Request.Builder()
                .url(config.refreshUrl)
                .header(CommonHeaders.REFERER, chapterUrl)
                .header(CommonHeaders.USER_AGENT, UserAgents.CHROME_DESKTOP)
                .header("Sec-Fetch-Mode", "same-origin")
                .post(body)
                .build()
            val response = context.httpClient.newCall(request).execute()
            response.use { response ->
                val code = response.code
                val subtype = response.body?.contentType()?.subtype
                val bodyStr = response.body?.string() ?: ""
                if (!response.isSuccessful && (code != 403 || subtype != "json")) {
                    throw IOException("HTTP $code")
                }
                return parseAccessResponse(bodyStr)
            }
        }

        repeat(2) { attempt ->
            val begin = access("challenge", "manual_verification" to if (attempt > 0) "1" else "0").data
            val challenge = begin?.challenge ?: throw IOException(READER_ERROR)

            if (begin.turnstileRequired) {
                throw IOException("Chapter requires browser verification. Open in browser first.")
            }

            val signature = readerSign(READER_CHALLENGE_LABEL, origin, claim, challenge)
            val result = access(
                "grant",
                "chapter_challenge" to challenge,
                "reader_signature" to signature,
                "cf-turnstile-response" to "",
            )
            if (result.data?.retryChallenge == true && attempt == 0) return@repeat
            val data = result.data?.takeIf {
                result.success &&
                        it.scheme?.toString() == config.scheme &&
                        it.grant != null &&
                        it.serverTime != null &&
                        it.expiresAt != null &&
                        it.pages != null &&
                        it.cipher != null
            } ?: throw IOException(READER_ERROR)
            return ReaderGrant(chapterUrl, config.imagePrefix, data).also {
                readerGrants[chapterUrl] = it
            }
        }
        throw IOException(READER_ERROR)
    }

    private suspend fun ReaderGrant.page(index: Int): Response? = coroutineScope {
        val (path, ticket) = pages[index]
        val asset = "${cipher.revision}.${cipher.tickets[index]}"
        val imageUrl = "https://$domain".toHttpUrl().resolve(path)!!
        val cipherUrl = imageUrl.newBuilder()
            .encodedPath(READER_CIPHER_PREFIX + path.removePrefix(imagePrefix))
            .addQueryParameter("mdx_asset", asset)
            .build()

        val encryptedRequest = Request.Builder()
            .url(cipherUrl)
            .header(CommonHeaders.REFERER, chapterUrl)
            .header(CommonHeaders.USER_AGENT, UserAgents.CHROME_DESKTOP)
            .header("Sec-Fetch-Mode", "same-origin")
            .build()
        val encryptedDeferred = async(Dispatchers.IO) {
            context.httpClient.newCall(encryptedRequest).execute()
        }

        val keyRequest = Request.Builder()
            .url(imageUrl)
            .header(CommonHeaders.REFERER, chapterUrl)
            .header(CommonHeaders.USER_AGENT, UserAgents.CHROME_DESKTOP)
            .header("Sec-Fetch-Mode", "same-origin")
            .header("X-MDX-Reader-Grant", token)
            .header("X-MDX-Reader-Proof", proof(path, ticket, asset))
            .header("X-MDX-Cipher-Asset", asset)
            .header("X-MDX-Cipher-Revision", cipher.revisionProof)
            .post(ByteArray(0).toRequestBody())
            .build()
        val keyResponse = context.httpClient.newCall(keyRequest).execute()
        val encryptedResponse = encryptedDeferred.await()

        val failed = listOf(keyResponse, encryptedResponse).firstOrNull { !it.isSuccessful }
        if (failed != null) {
            val code = failed.code
            keyResponse.close()
            encryptedResponse.close()
            if (code == 403) return@coroutineScope null
            throw IOException("HTTP $code")
        }

        val key = Base64.getDecoder().decode(keyResponse.body?.string() ?: "")
        keyResponse.close()
        val encryptedBytes = encryptedResponse.body?.use { it.bytes() }
            ?: throw IOException("Empty image response")
        encryptedResponse.close()
        val decrypted = aesGcmDecrypt(key, encryptedBytes)

        if (decrypted.size < 2) throw IOException("Decrypted image too short")
        val typeIndex = decrypted[0].toInt() and 0xFF
        val mediaType = READER_IMAGE_TYPES.getOrNull(typeIndex) ?: "image/jpeg"
        val imageBytes = decrypted.copyOfRange(1, decrypted.size)

        encryptedResponse.newBuilder()
            .body(imageBytes.toResponseBody(mediaType.toMediaType()))
            .build()
    }

    private fun ReaderGrant.proof(path: String, ticket: String, asset: String): String {
        val timestamp = now
        val nonce = ByteArray(12).also(SecureRandom()::nextBytes).toHexString()
        val sig = readerSign(READER_PROOF_LABEL, id, timestamp, nonce, path, asset)
        return "$timestamp.$nonce.$ticket.$sig"
    }

    private fun readerSign(vararg parts: Any): String =
        Signature.getInstance("SHA256withECDSA").run {
            initSign(readerKeys.private)
            update(parts.joinToString("|").encodeToByteArray())
            sign()
        }.let(::base64Url)

    private fun base64Url(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun ByteArray.toHexString(): String =
        joinToString("") { "%02x".format(it) }

    private fun aesGcmDecrypt(key: ByteArray, data: ByteArray): ByteArray {
        val iv = data.copyOfRange(0, READER_IV_SIZE)
        val ciphertext = data.copyOfRange(READER_IV_SIZE, data.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(key, "AES"),
            GCMParameterSpec(128, iv),
        )
        return cipher.doFinal(ciphertext)
    }

    private fun parseProtectionConfig(document: Document): ReaderProtectionConfig {
        val script = document.selectFirst("script:containsData(mdxImageProtection)")?.data()
            ?: throw IOException("Protection config not found")
        val json = script.substring(script.indexOf('{'), script.lastIndexOf('}') + 1)
        val obj = JSONObject(json)
        return ReaderProtectionConfig(
            refreshUrl = obj.getString("refreshUrl"),
            imagePrefix = obj.getString("imagePrefix"),
            scheme = obj.getString("scheme"),
        )
    }

    private fun parseAccessResponse(body: String): ReaderAccessResponse {
        val json = JSONObject(body)
        val dataJson = json.optJSONObject("data")
        return ReaderAccessResponse(
            success = json.optBoolean("success", false),
            data = dataJson?.let(::parseAccessData),
        )
    }

    private fun parseAccessData(json: JSONObject): ReaderAccessData = ReaderAccessData(
        turnstileRequired = json.optBoolean("turnstileRequired", false),
        retryChallenge = json.optBoolean("retryChallenge", false),
        challenge = json.optString("challenge").takeIf { it.isNotEmpty() },
        grant = json.optString("grant").takeIf { it.isNotEmpty() },
        scheme = if (json.has("scheme") && !json.isNull("scheme")) json.optInt("scheme") else null,
        serverTime = if (json.has("serverTime") && !json.isNull("serverTime")) json.optLong("serverTime") else null,
        expiresAt = if (json.has("expiresAt") && !json.isNull("expiresAt")) json.optLong("expiresAt") else null,
        pages = json.optJSONArray("pages")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                val pageArr = arr.optJSONArray(i) ?: return@mapNotNull null
                val path = pageArr.optString(0, "")
                val ticket = pageArr.optString(1, "")
                if (path.isNotEmpty() && ticket.isNotEmpty()) path to ticket else null
            }
        },
        cipher = json.optJSONObject("cipher")?.let { c ->
            ReaderCipherData(
                revision = c.optString("revision", ""),
                revisionProof = c.optString("revisionProof", ""),
                tickets = c.optJSONArray("tickets")?.let { arr ->
                    (0 until arr.length()).map { arr.optString(it, "") }.filter { it.isNotEmpty() }
                } ?: emptyList(),
            )
        },
    )

    private class ReaderProtectionConfig(
        val refreshUrl: String,
        val imagePrefix: String,
        val scheme: String,
    )

    private class ReaderAccessResponse(
        val success: Boolean,
        val data: ReaderAccessData?,
    )

    private class ReaderAccessData(
        val turnstileRequired: Boolean,
        val retryChallenge: Boolean,
        val challenge: String?,
        val grant: String?,
        val scheme: Int?,
        val serverTime: Long?,
        val expiresAt: Long?,
        val pages: List<Pair<String, String>>?,
        val cipher: ReaderCipherData?,
    )

    private class ReaderCipherData(
        val revision: String,
        val revisionProof: String,
        val tickets: List<String>,
    )

    private class ReaderGrant(
        val chapterUrl: String,
        val imagePrefix: String,
        data: ReaderAccessData,
    ) {
        val token = data.grant!!
        val id = token.split('.')[1]
        private val serverTime = data.serverTime!!
        private val expiresAt = data.expiresAt!!
        val pages = data.pages!!
        val cipher = data.cipher!!
        private val receivedNano = System.nanoTime()
        val now get() = serverTime + (System.nanoTime() - receivedNano) / 1_000_000_000L
        val expired get() = now >= expiresAt - 10
    }

    private class ReaderFailure(
        val chapterUrl: String,
        val at: Long,
        val error: Exception,
    )
}