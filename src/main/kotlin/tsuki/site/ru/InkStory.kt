package tsuki.site.ru

import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.config.ConfigKey
import tsuki.core.PagedMangaParser

import tsuki.model.ContentRating
import tsuki.model.Manga
import tsuki.model.MangaChapter
import tsuki.model.MangaListFilter
import tsuki.model.MangaListFilterCapabilities
import tsuki.model.MangaListFilterOptions
import tsuki.model.MangaPage
import tsuki.model.MangaParserSource
import tsuki.model.MangaState
import tsuki.model.MangaTag
import tsuki.model.SortOrder

import tsuki.util.LinkResolver
import tsuki.util.generateUid
import tsuki.util.json.getStringOrNull
import tsuki.util.json.mapJSONToSet
import tsuki.util.nl2br
import tsuki.util.parseHtml
import tsuki.util.parseJsonArray
import tsuki.util.toTitleCase

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.EnumSet
import java.util.Locale

@MangaSourceParser("MANGAWTF", "InkStory", "ru")
internal class InkStory(context: MangaLoaderContext) :
    PagedMangaParser(context, MangaParserSource.MANGAWTF, 40), Interceptor {

    override val availableSortOrders: Set<SortOrder> =
        EnumSet.of(
            SortOrder.POPULARITY,
            SortOrder.RATING,
            SortOrder.UPDATED,
            SortOrder.NEWEST,
        )

    override val defaultSortOrder: SortOrder
        get() = SortOrder.POPULARITY

    override val configKeyDomain = ConfigKey.Domain("inkstory.net")

    override val filterCapabilities: MangaListFilterCapabilities
        get() = MangaListFilterCapabilities(
            isMultipleTagsSupported = true,
            isTagsExclusionSupported = true,
            isSearchSupported = true,
        )

    override suspend fun getFilterOptions() = MangaListFilterOptions(
        availableTags = fetchAvailableTags(),
        availableStates = EnumSet.of(
            MangaState.UPCOMING,
            MangaState.PAUSED,
            MangaState.ONGOING,
            MangaState.FINISHED,
        ),
        availableContentRating = EnumSet.allOf(ContentRating::class.java),
    )

    init {
        paginator.firstPage = 0
        searchPaginator.firstPage = 0
    }

    override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val url = "https://$domain/content".toHttpUrl().newBuilder()
            .addQueryParameter("page", page.toString())
        if (!filter.query.isNullOrEmpty()) {
            url.addQueryParameter("search", filter.query)
        } else {
            url.addQueryParameter(
                "sort",
                when (order) {
                    SortOrder.UPDATED -> "latestChapterAt"
                    SortOrder.POPULARITY -> "viewsCount"
                    SortOrder.RATING -> "averageRating"
                    SortOrder.NEWEST -> "createdAt"
                    else -> throw IllegalArgumentException("Unsupported $order")
                },
            )
            if (filter.tags.isNotEmpty()) {
                url.addQueryParameter("labelsInclude", filter.tags.toJsonArray { it.key })
                if (filter.tags.size > 1) url.addQueryParameter("strictLabelEqual", "true")
            }
            if (filter.tagsExclude.isNotEmpty()) {
                url.addQueryParameter("labelsExclude", filter.tagsExclude.toJsonArray { it.key })
            }
            if (filter.states.isNotEmpty()) {
                url.addQueryParameter(
                    "status",
                    filter.states.toJsonArray {
                        when (it) {
                            MangaState.ONGOING -> "ONGOING"
                            MangaState.FINISHED -> "DONE"
                            MangaState.PAUSED -> "FROZEN"
                            MangaState.UPCOMING -> "ANNOUNCE"
                            else -> throw IllegalArgumentException("$it not supported")
                        }
                    },
                )
            }
            if (filter.contentRating.isNotEmpty()) {
                val statuses = filter.contentRating.flatMap {
                    when (it) {
                        ContentRating.SAFE -> listOf("SAFE")
                        ContentRating.SUGGESTIVE -> listOf("UNSAFE", "EROTIC")
                        ContentRating.ADULT -> listOf("PORNOGRAPHIC")
                    }
                }
                url.addQueryParameter("contentStatus", statuses.toJsonArray { it })
            }
        }
        val data = loadRouterData(url.build().toString())
        val books = data.findFirst { it is JSONObject && it.has("total") && it.optJSONArray("books") != null }
            as? JSONObject ?: return emptyList()
        val array = books.getJSONArray("books")
        return (0 until array.length()).mapNotNull { array.optJSONObject(it)?.toManga() }
    }

    override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
        if (link.host != domain) return null
        val segments = link.pathSegments.filter { it.isNotEmpty() }
        if (segments.size < 2 || segments[0] != "content") return null
        return getDetails(
            Manga(
                id = 0L,
                title = "",
                altTitles = emptySet(),
                url = "/content/${segments[1]}",
                publicUrl = "https://$domain/content/${segments[1]}",
                rating = -1f,
                contentRating = null,
                coverUrl = null,
                tags = emptySet(),
                state = null,
                authors = emptySet(),
                source = source,
            ),
        )
    }

    override suspend fun getDetails(manga: Manga): Manga {
        val key = manga.url.removePrefix("/content/").trim('/')
        val data = loadRouterData("https://$domain/content/$key")
        val book = data.findFirst {
            it is JSONObject && it.optJSONArray("labels") != null && it.optJSONObject("name") != null &&
                (it.optString("slug") == key || it.optString("id") == key)
        } as? JSONObject ?: return manga
        val slug = book.getString("slug")
        val base = book.toManga()
        return base.copy(
            tags = book.getJSONArray("labels").mapJSONToSet { it.toMangaTag() },
            authors = book.optJSONArray("relations")?.let { relations ->
                (0 until relations.length()).mapNotNullTo(LinkedHashSet()) { i ->
                    val relation = relations.optJSONObject(i)
                    if (relation?.getStringOrNull("type") == "AUTHOR") {
                        relation.optJSONObject("publisher")?.getStringOrNull("name")
                    } else {
                        null
                    }
                }
            }.orEmpty(),
            description = book.getStringOrNull("description")?.nl2br(),
            chapters = getChapters(slug),
        )
    }

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        val chapterId = chapter.url.trimEnd('/').substringAfterLast('/')
        val data = loadRouterData(chapter.url.toAbsoluteChapterUrl())
        val pagesHolder = data.findFirst {
            it is JSONObject && it.optString("id") == chapterId && it.optJSONArray("pages")?.isPageArray() == true
        } ?: data.findFirst { it is JSONObject && it.optJSONArray("pages")?.isPageArray() == true }
        val pagesArray = (pagesHolder as? JSONObject)?.getJSONArray("pages") ?: return emptyList()
        val list = mutableListOf<Pair<Int, MangaPage>>()
        for (i in 0 until pagesArray.length()) {
            val jo = pagesArray.getJSONObject(i)
            val index = jo.optInt("index", Int.MAX_VALUE)
            val imageUrl = jo.getString("image")
            list.add(
                index to MangaPage(
                    id = generateUid(jo.getString("id")),
                    url = normalizeImageUrl(imageUrl),
                    preview = null,
                    source = source,
                )
            )
        }
        return list.sortedBy { it.first }.map { it.second }
    }

    private suspend fun fetchAvailableTags(): Set<MangaTag> {
        val json = webClient.httpGet("https://$API_HOST/v2/labels").parseJsonArray()
        return json.mapJSONToSet { it.toMangaTag() }
    }

    override suspend fun getRelatedManga(seed: Manga): List<Manga> = emptyList()

    override suspend fun getPageUrl(page: MangaPage): String = page.url

    private suspend fun getChapters(slug: String): List<MangaChapter> {
        val data = loadRouterData("https://$domain/content/$slug/chapters")
        val chapters = data.findAll { it is JSONArray && it.length() > 0 && it.isChapterArray() }
            .maxByOrNull { (it as JSONArray).length() } as? JSONArray ?: return emptyList()
        val items = (0 until chapters.length()).map { chapters.getJSONObject(it) }.distinctBy { it.getString("id") }
        val multipleBranches = items.mapTo(HashSet()) { it.optString("branchId") }.size > 1
        return items.map { jo ->
            val id = jo.getString("id")
            val publisher = jo.getStringOrNull("publisherNames")
            MangaChapter(
                id = generateUid(id),
                title = jo.getStringOrNull("name"),
                number = jo.optDouble("number", 0.0).toFloat(),
                volume = jo.optInt("volume", 0),
                url = "/content/$slug/$id",
                scanlator = publisher,
                uploadDate = runCatching { Instant.parse(jo.getString("createdAt")).toEpochMilli() }.getOrDefault(0L),
                branch = if (multipleBranches) publisher ?: jo.optString("branchId") else null,
                source = source,
            )
        }.sortedWith(compareBy({ it.volume }, { it.number }))
    }

    private suspend fun loadRouterData(url: String): Any? {
        val doc = webClient.httpGet(url).parseHtml()
        val script = doc.select("script").map { it.data() }.firstOrNull { it.contains("matches:") } ?: return null
        val start = script.indexOf("={manifest:").takeIf { it >= 0 }?.plus(1)
            ?: return null
        return SerovalReader(script, start).read()
    }

    private fun String.toAbsoluteChapterUrl(): String =
        if (startsWith("/")) "https://$domain$this" else this

    private fun JSONArray.isPageArray(): Boolean =
        length() > 0 && optJSONObject(0)?.let { it.has("image") && it.has("index") } == true

    private fun JSONArray.isChapterArray(): Boolean {
        for (i in 0 until length()) {
            val jo = optJSONObject(i) ?: return false
            if (!jo.has("bookId") || !jo.has("number") || !jo.has("branchId")) return false
        }
        return true
    }

    private fun Any?.findFirst(predicate: (Any) -> Boolean): Any? {
        when (this) {
            is JSONObject -> {
                if (predicate(this)) return this
                for (key in keys()) opt(key).findFirst(predicate)?.let { return it }
            }

            is JSONArray -> {
                if (predicate(this)) return this
                for (i in 0 until length()) opt(i).findFirst(predicate)?.let { return it }
            }
        }
        return null
    }

    private fun Any?.findAll(predicate: (Any) -> Boolean): List<Any> {
        val out = ArrayList<Any>()
        fun walk(node: Any?) {
            when (node) {
                is JSONObject -> {
                    if (predicate(node)) out.add(node)
                    for (key in node.keys()) walk(node.opt(key))
                }

                is JSONArray -> {
                    if (predicate(node)) out.add(node)
                    for (i in 0 until node.length()) walk(node.opt(i))
                }
            }
        }
        walk(this)
        return out
    }

    private fun <T> Collection<T>.toJsonArray(transform: (T) -> String): String =
        JSONArray(map(transform)).toString()

    private fun String?.toMangaState() =
        when (this?.uppercase(Locale.ROOT)) {
            "DONE" -> MangaState.FINISHED
            "ONGOING" -> MangaState.ONGOING
            "FROZEN" -> MangaState.PAUSED
            "ANNOUNCE" -> MangaState.UPCOMING
            else -> null
        }

    private fun String?.isNsfw() =
        this.equals("EROTIC", ignoreCase = true) ||
                this.equals("PORNOGRAPHIC", ignoreCase = true)

    private fun JSONObject.toMangaTag() =
        MangaTag(
            title = getString("name").toTitleCase(sourceLocale),
            key = getString("id"),
            source = source,
        )

    private fun JSONObject.toManga(): Manga {
        val slug = getString("slug")
        val name = getJSONObject("name")
        val title = name.getStringOrNull("ru") ?: name.getStringOrNull("en") ?: name.getStringOrNull("original") ?: slug
        return Manga(
            id = generateUid(getString("id")),
            title = title,
            altTitles = setOfNotNull(name.getStringOrNull("en"), name.getStringOrNull("original"))
                .filterTo(LinkedHashSet()) { it != title },
            url = "/content/$slug",
            publicUrl = "https://$domain/content/$slug",
            rating = optDouble("averageRating", -10.0).toFloat() / 10f,
            contentRating = if (getStringOrNull("contentStatus").isNsfw()) ContentRating.ADULT else null,
            coverUrl = getStringOrNull("poster"),
            tags = emptySet(),
            state = getStringOrNull("status").toMangaState(),
            authors = emptySet(),
            source = source,
        )
    }

    /**
     * Reads the seroval payload TanStack Start embeds in each page. Values it can't express
     * (functions, streams) become null.
     */
    private class SerovalReader(private val s: String, private var i: Int) {

        private val refs = HashMap<Int, Any?>()

        fun read(): Any? = value()

        private fun value(): Any? {
            skipSpace()
            if (i >= s.length) return JSONObject.NULL
            val c = s[i]
            return when {
                c == '{' -> obj()
                c == '[' -> array()
                c == '"' -> string()
                c == '!' && i + 1 < s.length && (s[i + 1] == '0' || s[i + 1] == '1') -> {
                    val result = s[i + 1] == '0'
                    i += 2
                    result
                }

                c == '-' || c.isDigit() -> number()
                s.startsWith("\$R[", i) -> ref()
                s.startsWith("null", i) -> {
                    i += 4
                    JSONObject.NULL
                }

                s.startsWith("void 0", i) -> {
                    i += 6
                    JSONObject.NULL
                }

                else -> {
                    skipExpression()
                    JSONObject.NULL
                }
            }
        }

        private fun ref(): Any? {
            i += 3
            val start = i
            while (i < s.length && s[i].isDigit()) i++
            val index = s.substring(start, i).toIntOrNull()
            if (i < s.length && s[i] == ']') i++
            skipSpace()
            if (i < s.length && s[i] == '=' && s.getOrNull(i + 1) != '=' && s.getOrNull(i + 1) != '>') {
                i++
                val result = value()
                if (index != null) refs[index] = result
                return result
            }
            if (i < s.length && (s[i] == '.' || s[i] == '(')) {
                skipExpression()
                return JSONObject.NULL
            }
            return index?.let { refs[it] } ?: JSONObject.NULL
        }

        private fun obj(): JSONObject {
            val result = JSONObject()
            i++
            while (i < s.length) {
                skipSpace()
                if (i >= s.length) break
                if (s[i] == '}') {
                    i++
                    break
                }
                if (s[i] == ',') {
                    i++
                    continue
                }
                val key = if (s[i] == '"') string() else identifier()
                skipSpace()
                if (key.isEmpty() || i >= s.length || s[i] != ':') {
                    skipExpression()
                    continue
                }
                i++
                result.put(key, value())
            }
            return result
        }

        private fun array(): JSONArray {
            val result = JSONArray()
            i++
            var expectValue = true
            while (i < s.length) {
                skipSpace()
                if (i >= s.length) break
                when (s[i]) {
                    ']' -> {
                        i++
                        return result
                    }

                    ',' -> {
                        if (expectValue) result.put(JSONObject.NULL)
                        i++
                        expectValue = true
                    }

                    else -> {
                        result.put(value())
                        expectValue = false
                    }
                }
            }
            return result
        }

        private fun string(): String {
            val quote = s[i++]
            val sb = StringBuilder()
            while (i < s.length) {
                val c = s[i++]
                when {
                    c == quote -> break
                    c == '\\' && i < s.length -> {
                        when (val e = s[i++]) {
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'u' -> {
                                sb.append(s.substring(i, minOf(i + 4, s.length)).toIntOrNull(16)?.toChar() ?: '?')
                                i += 4
                            }

                            'x' -> {
                                sb.append(s.substring(i, minOf(i + 2, s.length)).toIntOrNull(16)?.toChar() ?: '?')
                                i += 2
                            }

                            else -> sb.append(e)
                        }
                    }

                    else -> sb.append(c)
                }
            }
            return sb.toString()
        }

        private fun number(): Any {
            val start = i
            i++
            while (i < s.length && (s[i].isLetterOrDigit() || s[i] == '.' || s[i] == '+' || s[i] == '-')) i++
            val text = s.substring(start, i)
            return text.toLongOrNull() ?: text.toDoubleOrNull() ?: JSONObject.NULL
        }

        private fun identifier(): String {
            val start = i
            while (i < s.length && (s[i].isLetterOrDigit() || s[i] == '_' || s[i] == '$')) i++
            return s.substring(start, i)
        }

        private fun skipSpace() {
            while (i < s.length && s[i].isWhitespace()) i++
        }

        private fun skipExpression() {
            var depth = 0
            while (i < s.length) {
                when (val c = s[i]) {
                    '"', '\'', '`' -> {
                        i++
                        while (i < s.length && s[i] != c) {
                            if (s[i] == '\\') i++
                            i++
                        }
                    }

                    '(', '[', '{' -> depth++
                    ')', ']', '}' -> {
                        if (depth == 0) return
                        depth--
                    }

                    ',' -> if (depth == 0) return
                }
                i++
            }
        }
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        if (!response.isSuccessful) return response

        val contentType = response.body?.contentType()
        if (contentType?.subtype == "json") return response

        if (detectImageCodec(response.request.url.toString()) != ImageCodec.XOR) {
            return response
        }

        val source = response.body?.source() ?: return response
        val buffer = Buffer()
        source.readAll(buffer)

        if (buffer.size < MIN_IMAGE_SIGNATURE_SIZE) {
            return response.newBuilder()
                .body(buffer.asResponseBody(contentType, buffer.size))
                .build()
        }

        val peek = buffer.peek().readByteArray(MIN_IMAGE_SIGNATURE_SIZE.toLong())
        if (looksLikeImage(peek) != null) {
            return response.newBuilder()
                .body(buffer.asResponseBody(contentType, buffer.size))
                .build()
        }

        val decryptedHeader = ByteArray(MIN_IMAGE_SIGNATURE_SIZE) { index ->
            (peek[index].toInt() xor SECRET_KEY_BYTES[index % SECRET_KEY_BYTES.size].toInt()).toByte()
        }

        val detectedType = looksLikeImage(decryptedHeader)
            ?: return response.newBuilder()
                .body(buffer.asResponseBody(contentType, buffer.size))
                .build()

        val payload = buffer.readByteArray()
        for (i in payload.indices) {
            payload[i] = (payload[i].toInt() xor SECRET_KEY_BYTES[i % SECRET_KEY_BYTES.size].toInt()).toByte()
        }

        val mediaType = detectedType.toMediaType()
        return response.newBuilder()
            .header("Content-Type", detectedType)
            .body(payload.toResponseBody(mediaType))
            .build()
    }

    private fun detectImageCodec(imageUrl: String): ImageCodec? {
        val fileName = imageUrl.substringAfterLast('/').substringBefore('?')
        val baseName = fileName.substringBeforeLast('.', missingDelimiterValue = fileName)
        if (baseName.length != IMAGE_NAME_LENGTH) return null
        return when (baseName.getOrNull(IMAGE_MODE_INDEX)) {
            's' -> ImageCodec.SEC
            'x' -> ImageCodec.XOR
            else -> null
        }
    }

    private fun normalizeImageUrl(imageUrl: String): String =
        if (detectImageCodec(imageUrl) == ImageCodec.SEC) {
            replaceFileNameMode(imageUrl)
        } else {
            imageUrl
        }

    private fun replaceFileNameMode(imageUrl: String, replacementMode: Char = 'x'): String {
        val lastSlash = imageUrl.lastIndexOf('/')
        if (lastSlash == -1) return imageUrl
        val modeIndex = lastSlash + 1 + IMAGE_MODE_INDEX
        if (modeIndex >= imageUrl.length) return imageUrl
        val chars = imageUrl.toCharArray()
        chars[modeIndex] = replacementMode
        return String(chars)
    }

    private fun looksLikeImage(payload: ByteArray): String? {
        if (payload.size < MIN_IMAGE_SIGNATURE_SIZE) return null

        val isJpeg = payload[0] == 0xFF.toByte() && payload[1] == 0xD8.toByte() && payload[2] == 0xFF.toByte()
        if (isJpeg) return "image/jpeg"

        val isPng = payload[0] == 0x89.toByte() && payload[1] == 0x50.toByte() &&
                payload[2] == 0x4E.toByte() && payload[3] == 0x47.toByte()
        if (isPng) return "image/png"

        val isGif = payload[0] == 0x47.toByte() && payload[1] == 0x49.toByte() &&
                payload[2] == 0x46.toByte() && payload[3] == 0x38.toByte()
        if (isGif) return "image/gif"

        val isWebp = payload[0] == 0x52.toByte() && payload[1] == 0x49.toByte() &&
                payload[2] == 0x46.toByte() && payload[3] == 0x46.toByte() &&
                payload[8] == 0x57.toByte() && payload[9] == 0x45.toByte() &&
                payload[10] == 0x42.toByte() && payload[11] == 0x50.toByte()
        if (isWebp) return "image/webp"

        val isAvif = payload[4] == 0x66.toByte() && payload[5] == 0x74.toByte() &&
                payload[6] == 0x79.toByte() && payload[7] == 0x70.toByte() &&
                payload[8] == 0x61.toByte() && payload[9] == 0x76.toByte() &&
                payload[10] == 0x69.toByte()
        if (isAvif) return "image/avif"

        return null
    }

    private enum class ImageCodec { SEC, XOR }

    private companion object {
        const val MIN_IMAGE_SIGNATURE_SIZE = 12
        const val IMAGE_NAME_LENGTH = 36
        const val IMAGE_MODE_INDEX = 14
        const val API_HOST = "api.inuko.me"
        const val SECRET_KEY = "UySkp0BzPhwlvP2V"
        val SECRET_KEY_BYTES = SECRET_KEY.toByteArray()
    }
}
