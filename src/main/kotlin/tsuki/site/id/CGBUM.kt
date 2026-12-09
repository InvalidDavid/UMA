package tsuki.site.id

import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.config.ConfigKey
import tsuki.core.PagedMangaParser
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

import tsuki.util.attrAsRelativeUrl
import tsuki.util.extractChapterNumber
import tsuki.util.generateUid
import tsuki.util.parseHtml
import tsuki.util.src
import tsuki.util.toAbsoluteUrl

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.EnumSet

@MangaSourceParser("CGBUM", "CGBUM", "id")
class CGBUM(context: MangaLoaderContext) :
    PagedMangaParser(context, MangaParserSource.CGBUM, pageSize = 24) {

    override val configKeyDomain = ConfigKey.Domain("cgbum.com")

    private val sid: String by lazy {
        ByteArray(24).also(SecureRandom()::nextBytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
        .set("Referer", "https://$domain/")
        .build()

    @Volatile
    private var grant: String = ""

    @Volatile
    private var tagsCache: Set<MangaTag>? = null

    override val availableSortOrders: Set<SortOrder> = setOf(
        SortOrder.UPDATED,
        SortOrder.ADDED,
        SortOrder.ADDED_ASC,
        SortOrder.POPULARITY,
    )

    override val filterCapabilities = MangaListFilterCapabilities(
        isSearchSupported = true,
        isMultipleTagsSupported = true,
        isTagsExclusionSupported = false,
        isSearchWithFiltersSupported = true,
    )

    override suspend fun getFilterOptions(): MangaListFilterOptions {
        return MangaListFilterOptions(
            availableTags = fetchGenres(),
            availableStates = EnumSet.of(
                MangaState.ONGOING,
                MangaState.FINISHED,
            ),
            availableContentTypes = EnumSet.of(
                ContentType.MANGA,
                ContentType.MANHWA,
                ContentType.MANHUA,
                ContentType.HENTAI,
            ),
        )
    }

    private suspend fun fetchGenres(): Set<MangaTag> {
        tagsCache?.let { return it }
        val doc = webClient.httpGet("https://$domain/daftar-komik").parseHtml()
        val tags = doc.select("#filterForm input[name=\"genres[]\"]").mapNotNull { input ->
            val value = input.attr("value").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            MangaTag(key = value, title = value, source = source)
        }.toSet()
        tagsCache = tags
        return tags
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val url = if (!filter.query.isNullOrBlank()) {
            "https://$domain/cari".toHttpUrl().newBuilder()
                .addQueryParameter("q", filter.query)
                .addQueryParameter("sort", "relevance")
                .apply { if (page > 1) addQueryParameter("page", page.toString()) }
                .build()
                .toString()
        } else {
            "https://$domain/daftar-komik".toHttpUrl().newBuilder().apply {
                filter.types.firstOrNull()?.let { type ->
                    val t = when (type) {
                        ContentType.MANGA -> "manga"
                        ContentType.MANHWA -> "manhwa"
                        ContentType.MANHUA -> "manhua"
                        ContentType.HENTAI -> "pornhwa"
                        else -> null
                    }
                    if (t != null) addQueryParameter("type", t)
                }
                filter.states.firstOrNull()?.let { state ->
                    val s = when (state) {
                        MangaState.ONGOING -> "ongoing"
                        MangaState.FINISHED -> "tamat"
                        else -> null
                    }
                    if (s != null) addQueryParameter("status", s)
                }
                addQueryParameter(
                    "sort",
                    when (order) {
                        SortOrder.UPDATED -> "latest"
                        SortOrder.ADDED -> "newest"
                        SortOrder.ADDED_ASC -> "oldest"
                        SortOrder.POPULARITY -> "views"
                        else -> "latest"
                    },
                )
                filter.tags.forEach { tag ->
                    addQueryParameter("genres[]", tag.key)
                }
                if (page > 1) addQueryParameter("page", page.toString())
            }.build().toString()
        }

        val doc = webClient.httpGet(url).parseHtml()
        val cards = doc.select("article.comic-card")
        return if (cards.isEmpty()) emptyList() else cards.mapNotNull { parseMangaCard(it) }
    }

    private fun parseMangaCard(card: Element): Manga? {
        val coverLink = card.selectFirst("a.comic-card-cover") ?: return null
        val href = coverLink.attrAsRelativeUrl("href")
        val titleEl = card.selectFirst(".comic-card-title a")
        val title = titleEl?.text() ?: return null
        val coverUrl = card.selectFirst("img")?.src()?.takeIf { it.isNotBlank() }

        val typeBadge = card.selectFirst(".badge-type")?.text() ?: "Unknown"
        val typeTag = when (typeBadge.lowercase()) {
            "manga" -> MangaTag("type:manga", "Manga", source)
            "manhwa" -> MangaTag("type:manhwa", "Manhwa", source)
            "manhua" -> MangaTag("type:manhua", "Manhua", source)
            else -> null
        }

        val isAdult = card.selectFirst(".badge-pornhwa") != null

        val statusText = card.selectFirst(".badge-status")?.text()
        val state = when (statusText?.lowercase()) {
            "ongoing" -> MangaState.ONGOING
            "tamat" -> MangaState.FINISHED
            else -> null
        }

        val tags = mutableSetOf<MangaTag>()
        if (typeTag != null) tags.add(typeTag)
        if (isAdult) tags.add(MangaTag("adult", "Adult", source))

        return Manga(
            id = generateUid(href),
            url = href,
            publicUrl = href.toAbsoluteUrl(domain),
            title = title,
            altTitles = emptySet(),
            coverUrl = coverUrl,
            authors = emptySet(),
            tags = tags,
            rating = RATING_UNKNOWN,
            state = state,
            contentRating = if (isAdult) ContentRating.ADULT else null,
            source = source,
        )
    }

    override suspend fun getDetails(manga: Manga): Manga {
        val fullUrl = manga.url.toAbsoluteUrl(domain)
        val doc = webClient.httpGet(fullUrl).parseHtml()

        val title = doc.selectFirst("button[data-title]")?.attr("data-title")
            ?: doc.selectFirst("h1")?.text()
            ?: manga.title
        val cover = doc.selectFirst(".comic-cover img")?.src() ?: manga.coverUrl

        val synopsis = doc.selectFirst(".synopsis-content")?.text()?.trim()

        val altTitles = doc.selectFirst("p.comic-alt-title")?.text()
            ?.split(",")
            ?.mapNotNull { it.trim().takeIf { s -> s.isNotEmpty() } }
            ?.toSet()
            ?: emptySet()

        val description = buildString {
            synopsis?.takeIf { it.isNotEmpty() }?.let { append(it) }
            if (altTitles.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append("Judul alternatif:\n")
                altTitles.forEach { append("- ").append(it).append('\n') }
            }
        }.trim().ifBlank { null }

        val genres = doc.select(".comic-genres .genre-pill").mapNotNull { a ->
            val name = a.text().trim()
            if (name.isNotEmpty()) MangaTag(key = name, title = name, source = source) else null
        }.toMutableSet()

        doc.select(".meta-row").firstOrNull {
            it.selectFirst(".meta-label")?.text()?.equals("Tipe", ignoreCase = true) == true
        }?.selectFirst(".meta-value")?.text()?.trim()?.takeIf { it.isNotEmpty() }?.let { type ->
            genres.add(MangaTag(key = type.lowercase(), title = type, source = source))
        }

        val statusText = doc.selectFirst(".comic-cover .badge-status")?.text()
            ?: doc.selectFirst(".badge-status")?.text()
        val state = when (statusText?.lowercase()) {
            "ongoing" -> MangaState.ONGOING
            "tamat" -> MangaState.FINISHED
            else -> null
        }

        val isAdult = doc.selectFirst(".badge-pornhwa") != null ||
                genres.any { it.title.equals("adult", ignoreCase = true) }
        val contentRating = if (isAdult) ContentRating.ADULT else null

        val authorRow = doc.select(".meta-row").firstOrNull {
            it.selectFirst(".meta-label")?.text() == "Author"
        }
        val author = authorRow?.selectFirst(".meta-value")?.text()?.trim()
            ?.takeIf { it.isNotBlank() && it != "-" }
        val authors = if (author != null) setOf(author) else emptySet()

        val chapters = doc.select(".chapter-grid a.ch-grid-item").map { a ->
            val href = a.attrAsRelativeUrl("href")
            val label = a.text().trim()
            val number = a.attr("data-chapter-sort").toFloatOrNull()
                ?: label.extractChapterNumber()
            MangaChapter(
                id = generateUid(href),
                url = href,
                title = label,
                number = number,
                volume = 0,
                uploadDate = 0,
                source = source,
                scanlator = null,
                branch = null,
            )
        }.sortedBy { it.number }

        return manga.copy(
            title = title,
            publicUrl = fullUrl,
            coverUrl = cover,
            altTitles = altTitles,
            description = description,
            tags = genres,
            state = state,
            authors = authors,
            contentRating = contentRating,
            chapters = chapters,
        )
    }

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        val chapterUrl = chapter.url.toAbsoluteUrl(domain)
        val doc = webClient.httpGet(chapterUrl).parseHtml()

        val readerAccess = extractReaderAccess(doc)
            ?: throw ParseException("Reader access not found", chapterUrl)

        val endpoint = resolveUrl(readerAccess.endpoint)

        val headers = getRequestHeaders().newBuilder()
            .set("Origin", "https://$domain")
            .set("Referer", chapterUrl)
            .set("X-Requested-With", "XMLHttpRequest")
            .set("Accept", "application/json, text/plain, */*")
            .set("Content-Type", "application/json; charset=utf-8")
            .set("X-Reader-Access", "1")
            .set("Sec-Fetch-Site", "same-origin")
            .set("Sec-Fetch-Mode", "cors")
            .set("Sec-Fetch-Dest", "empty")
            .build()

        suspend fun access(token: String, ticket: String? = null, nonce: String? = null) =
            postReaderAccess(endpoint, headers, sid, readerAccess.page, token, ticket, nonce)

        var response = access(grant)
        response.challenge?.let { challenge ->
            response = access(
                token = "",
                ticket = challenge.ticket,
                nonce = solveChallenge(challenge.seed, challenge.difficulty),
            )
        }
        response.grant?.let { grant = it.token }

        val images = resolveReaderImages(response, readerAccess.page, chapterUrl)

        return images.mapIndexed { index, url ->
            MangaPage(
                id = generateUid("$chapterUrl#$index"),
                url = url,
                preview = null,
                source = source,
            )
        }
    }

    private fun resolveReaderImages(
        response: ReaderAccessResponse,
        ticket: String,
        chapterUrl: String,
    ): List<String> {
        val urls = when {
            response.resources != null -> decodeResourceImages(response.resources, ticket)
            response.images != null && response.layout != null ->
                filterLayoutImages(response.images, response.layout)
            else -> response.images
        }
        if (urls.isNullOrEmpty() || urls.any { !HTTP_URL_REGEX.containsMatchIn(it) }) {
            throw ParseException("Failed to load images, please try again", chapterUrl)
        }
        return urls
    }

    private fun decodeResourceImages(value: String, ticket: String): List<String>? = runCatching {
        if (!value.startsWith("2.") || !TICKET_SIGNATURE_REGEX.containsMatchIn(ticket)) return null
        val signature = ticket.takeLast(64)
        val key = ByteArray(32) { k -> signature.substring(k * 2, k * 2 + 2).toInt(16).toByte() }
        val raw = value.substring(2).replace('-', '+').replace('_', '/')
        val padded = raw + "=".repeat((4 - raw.length % 4) % 4)
        val binary = context.decodeBase64(padded)
        val decoded = ByteArray(binary.size) { i -> (binary[i].toInt() xor key[i % 32].toInt()).toByte() }

        val packed = JSONArray(String(decoded, Charsets.ISO_8859_1))
        if (packed.length() != 3 || packed.opt(2) != signature) return null
        val prefixes = packed.optJSONArray(0) ?: return null
        val entries = packed.optJSONArray(1) ?: return null
        if (entries.length() == 0) return null

        List(entries.length()) { i ->
            val entry = entries.getJSONArray(i)
            require(entry.length() == 2)
            prefixes.getString(entry.getInt(0)) + entry.getString(1)
        }
    }.getOrNull()

    private fun filterLayoutImages(urls: List<String>, layout: String): List<String>? {
        if (!LAYOUT_V1_REGEX.matches(layout)) return null
        val seed = layout.substring(2).toLong(16).toInt()
        fun amount(x: Int) = when {
            x < 1 -> 0
            x <= 5 -> 1
            x <= 20 -> 2
            else -> 3 + (seed and 1)
        }

        val k = (1..4).firstOrNull { d ->
            val size = urls.size - d
            size > 0 && amount(size) == d
        } ?: return null
        val n = urls.size - k

        var state = if (seed != 0) seed else 0x9e3779b9.toInt()
        fun step(): Long {
            state = state xor (state shl 13)
            state = state xor (state ushr 17)
            state = state xor (state shl 5)
            return state.toLong() and 0xFFFFFFFFL
        }

        val span = n - 1
        val gaps = HashSet<Int>(k)
        for (i in 0 until k) {
            val lo = 1 + (i * span) / k
            val hi = ((i + 1) * span) / k
            val pos = if (n == 1) 1 else lo + (step() % (hi - lo + 1)).toInt()
            gaps.add(pos + i)
        }
        return urls.filterIndexed { index, _ -> index !in gaps }
    }

    private fun extractReaderAccess(doc: Document): ReaderAccess? {
        val script = doc.selectFirst("script:containsData(__READER_ACCESS =)")?.data()
            ?: return null
        val match = READER_ACCESS_REGEX.find(script) ?: return null
        return runCatching {
            val json = JSONObject(match.groupValues[1])
            ReaderAccess(
                endpoint = json.getString("endpoint"),
                page = json.getString("page"),
            )
        }.getOrNull()
    }

    private suspend fun postReaderAccess(
        endpoint: String,
        headers: Headers,
        sid: String,
        page: String,
        token: String,
        ticket: String? = null,
        nonce: String? = null,
    ): ReaderAccessResponse {
        val body = JSONObject().apply {
            put("sid", sid)
            put("page", page)
            put("token", token)
            ticket?.let { put("ticket", it) }
            nonce?.let { put("nonce", it) }
        }.toString()

        val request = Request.Builder()
            .url(endpoint)
            .headers(headers)
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        return withContext(Dispatchers.IO) {
            context.httpClient.newCall(request).execute().use { resp ->
                val bodyText = resp.body.string()
                if (!resp.isSuccessful) {
                    throw ParseException(
                        "Reader access HTTP ${resp.code}: ${bodyText.take(200)}",
                        endpoint,
                    )
                }
                if (bodyText.isBlank()) {
                    throw ParseException("Reader access returned empty body", endpoint)
                }
                val json = runCatching { JSONObject(bodyText) }.getOrElse {
                    throw ParseException(
                        "Reader access returned non-JSON: ${bodyText.take(200)}",
                        endpoint,
                    )
                }
                ReaderAccessResponse(
                    images = json.optJSONArray("images")?.let { arr ->
                        (0 until arr.length()).map { arr.getString(it) }
                    },
                    layout = if (json.has("layout") && !json.isNull("layout")) {
                        json.optString("layout")
                    } else {
                        null
                    },
                    resources = if (json.has("resources") && !json.isNull("resources")) {
                        json.optString("resources")
                    } else {
                        null
                    },
                    challenge = json.optJSONObject("challenge")?.let {
                        Challenge(
                            seed = it.getString("seed"),
                            difficulty = it.getInt("difficulty"),
                            ticket = it.getString("ticket"),
                        )
                    },
                    grant = json.optJSONObject("grant")?.let {
                        Grant(it.getString("token"))
                    },
                )
            }
        }
    }

    private suspend fun solveChallenge(seed: String, difficulty: Int): String =
        withContext(Dispatchers.Default) {
            generateSequence(0L) { it + 1 }
                .first { nonce -> "$seed$nonce".sha256().leadingZeroBits() >= difficulty }
                .toString()
        }

    private fun String.sha256(): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(toByteArray(Charsets.UTF_8))

    private fun ByteArray.leadingZeroBits(): Int {
        val index = indexOfFirst { it != 0.toByte() }
        if (index == -1) return size * 8
        return index * 8 + Integer.numberOfLeadingZeros(this[index].toInt() and 0xFF) - 24
    }

    private fun resolveUrl(path: String): String {
        val base = "https://$domain/".toHttpUrl()
        return base.resolve(path)?.toString() ?: "https://$domain$path"
    }

    override suspend fun getRelatedManga(seed: Manga): List<Manga> {
        val fullUrl = seed.url.toAbsoluteUrl(domain)
        val doc = webClient.httpGet(fullUrl).parseHtml()

        val section = doc.selectFirst("section[aria-label=\"Komik terkait\"]")
            ?: doc.selectFirst("section:has(.section-header h2:contains(Baca Juga))")
            ?: return emptyList()

        return section.select("article.comic-card").mapNotNull { parseMangaCard(it) }
    }

    private data class ReaderAccess(
        val endpoint: String,
        val page: String,
    )

    private data class ReaderAccessResponse(
        val images: List<String>? = null,
        val layout: String? = null,
        val resources: String? = null,
        val challenge: Challenge? = null,
        val grant: Grant? = null,
    )

    private data class Challenge(
        val seed: String,
        val difficulty: Int,
        val ticket: String,
    )

    private data class Grant(val token: String)

    companion object {
        private val READER_ACCESS_REGEX = Regex(
            """__READER_ACCESS\s*=\s*(\{.*?\});""",
            RegexOption.DOT_MATCHES_ALL,
        )
        private val TICKET_SIGNATURE_REGEX = Regex("""\.[a-f0-9]{64}$""")
        private val LAYOUT_V1_REGEX = Regex("""^1\.[a-f0-9]{8}$""")
        private val HTTP_URL_REGEX = Regex("""^https?://""", RegexOption.IGNORE_CASE)
        private val JSON_MEDIA_TYPE = "application/json".toMediaType()
    }
}