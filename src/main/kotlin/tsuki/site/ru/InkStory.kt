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
import tsuki.util.parseRaw
import tsuki.util.toTitleCase

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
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

    override val defaultSortOrder = SortOrder.POPULARITY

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
        val input = catalogueInput(
            size = 40,
            page = page,
            sort = when (order) {
                SortOrder.UPDATED -> "latestChapterAt"
                SortOrder.POPULARITY -> "viewsCount"
                SortOrder.RATING -> "averageRating"
                SortOrder.NEWEST -> "createdAt"
                else -> "viewsCount"
            },
            orderBy = "desc",
            search = filter.query?.takeIf { it.isNotBlank() },
            labelsInclude = filter.tags.map { it.key }.takeIf { it.isNotEmpty() },
            labelsExclude = filter.tagsExclude.map { it.key }.takeIf { it.isNotEmpty() },
            strictLabelEqual = if (filter.tags.size > 1) true else null,
            status = filter.states.mapNotNull {
                when (it) {
                    MangaState.ONGOING -> "ONGOING"
                    MangaState.FINISHED -> "DONE"
                    MangaState.PAUSED -> "FROZEN"
                    MangaState.UPCOMING -> "ANNOUNCE"
                    else -> null
                }
            }.takeIf { it.isNotEmpty() },
            contentStatus = filter.contentRating.flatMap {
                when (it) {
                    ContentRating.SAFE -> listOf("SAFE")
                    ContentRating.SUGGESTIVE -> listOf("UNSAFE", "EROTIC")
                    ContentRating.ADULT -> listOf("PORNOGRAPHIC")
                }
            }.takeIf { it.isNotEmpty() },
        )
        val result = serverFnJson(FN_CATALOGUE, input) ?: return emptyList()
        val books = result.optJSONArray("books") ?: return emptyList()
        return (0 until books.length()).mapNotNull { books.optJSONObject(it)?.toManga() }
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
        val slug = manga.url.removePrefix("/content/").trim('/')
        val book = serverFnJson(FN_BOOK, JSONObject().put("slug", slug).put("createView", false))
            ?: return manga
        val actualSlug = book.optString("slug").ifEmpty { slug }
        val bookId = book.optString("id").ifEmpty { slug }
        val base = book.toManga()

        val chaptersResult = serverFnJson(FN_CHAPTERS, bookId)
        val chapters = chaptersResult?.let { parseChapters(it, actualSlug) } ?: emptyList()

        return base.copy(
            tags = book.optJSONArray("labels")?.let { arr ->
                (0 until arr.length()).mapNotNullTo(HashSet()) { i ->
                    val label = arr.optJSONObject(i) ?: return@mapNotNullTo null
                    MangaTag(
                        title = label.getString("name").toTitleCase(sourceLocale),
                        key = label.getString("id"),
                        source = source,
                    )
                }
            }.orEmpty(),
            authors = book.optJSONArray("relations")?.let { arr ->
                (0 until arr.length()).mapNotNullTo(LinkedHashSet()) { i ->
                    val rel = arr.optJSONObject(i) ?: return@mapNotNullTo null
                    if (rel.optString("type") == "AUTHOR") {
                        rel.optJSONObject("publisher")?.getStringOrNull("name")
                    } else null
                }
            }.orEmpty(),
            description = book.getStringOrNull("description")?.nl2br(),
            chapters = chapters,
        )
    }

    private fun parseChapters(result: JSONObject, slug: String): List<MangaChapter> {
        val chaptersArr = result.optJSONArray("chapters") ?: return emptyList()
        val items = (0 until chaptersArr.length())
            .mapNotNull { chaptersArr.optJSONObject(it) }
            .distinctBy { it.optString("id") }
        val multipleBranches = items.mapTo(HashSet()) { it.optString("branchId") }.size > 1
        return items.map { jo ->
            val id = jo.getString("id")
            val publisher = jo.getStringOrNull("publisherNames")
            MangaChapter(
                id = generateUid(id),
                title = jo.getStringOrNull("title"),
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

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        val chapterId = chapter.url.trimEnd('/').substringAfterLast('/')
        val result = serverFnJson(FN_CHAPTER, JSONObject().put("id", chapterId).put("createView", false))
            ?: return emptyList()
        val pages = result.optJSONArray("pages") ?: return emptyList()
        val list = mutableListOf<Pair<Int, MangaPage>>()
        for (i in 0 until pages.length()) {
            val jo = pages.optJSONObject(i) ?: continue
            val index = jo.optInt("index", Int.MAX_VALUE)
            val imageUrl = jo.getString("image")
            list.add(
                index to MangaPage(
                    id = generateUid(jo.optString("id").ifEmpty { imageUrl }),
                    url = normalizeImageUrl(imageUrl),
                    preview = null,
                    source = source,
                )
            )
        }
        return list.sortedBy { it.first }.map { it.second }
    }

    override suspend fun getRelatedManga(seed: Manga): List<Manga> {
        val slug = seed.url.removePrefix("/content/").trim('/')
        val book = serverFnJson(FN_BOOK, JSONObject().put("slug", slug).put("createView", false))
            ?: return emptyList()
        val bookId = book.optString("id").ifEmpty { slug }
        val input = catalogueInput(size = 20, page = 0, relatedBookId = bookId)
        val result = serverFnJson(FN_CATALOGUE, input) ?: return emptyList()
        val books = result.optJSONArray("books") ?: return emptyList()
        return (0 until books.length()).mapNotNull { books.optJSONObject(it)?.toManga() }
    }

    override suspend fun getPageUrl(page: MangaPage): String = page.url

    private suspend fun fetchAvailableTags(): Set<MangaTag> {
        val json = webClient.httpGet("https://$API_HOST/v2/labels").parseJsonArray()
        return json.mapJSONToSet { it.toMangaTag() }
    }

    private fun catalogueInput(
        size: Int,
        page: Int,
        sort: String? = null,
        orderBy: String? = null,
        search: String? = null,
        relatedBookId: String? = null,
        labelsInclude: List<String>? = null,
        labelsExclude: List<String>? = null,
        strictLabelEqual: Boolean? = null,
        status: List<String>? = null,
        contentStatus: List<String>? = null,
    ): JSONObject = JSONObject().apply {
        put("size", size)
        put("page", page)
        sort?.let { put("sort", it) }
        orderBy?.let { put("orderBy", it) }
        put("readingRestriction", JSONArray(listOf("NONE", "AUTHORIZED_ONLY", "LIBRARY_ONLY")))
        search?.let { put("search", it) }
        relatedBookId?.let { put("relatedBookId", it) }
        labelsInclude?.takeIf { it.isNotEmpty() }?.let { put("labelsInclude", JSONArray(it)) }
        labelsExclude?.takeIf { it.isNotEmpty() }?.let { put("labelsExclude", JSONArray(it)) }
        strictLabelEqual?.let { put("strictLabelEqual", it) }
        status?.takeIf { it.isNotEmpty() }?.let { put("status", JSONArray(it)) }
        contentStatus?.takeIf { it.isNotEmpty() }?.let { put("contentStatus", JSONArray(it)) }
    }

    private suspend fun serverFnJson(id: String, data: Any?): JSONObject? {
        val url = "https://$domain/_serverFn/$id".toHttpUrl().newBuilder()
            .addQueryParameter("payload", serovalPayload(data))
            .build()
        val headers = getRequestHeaders().newBuilder()
            .set("Accept", "application/json")
            .set("x-tsr-serverFn", "true")
            .build()
        val response = webClient.httpGet(url.toString(), headers)
        val body = response.parseRaw()
        val root = JSONObject(body)
        return root.serverFnResult() as? JSONObject
    }

    private fun JSONObject.toManga(): Manga {
        val slug = optString("slug").ifEmpty { optString("id") }
        val name = optJSONObject("name") ?: JSONObject()
        val title = name.getStringOrNull("ru")
            ?: name.getStringOrNull("en")
            ?: name.getStringOrNull("original")
            ?: slug
        return Manga(
            id = generateUid(optString("id").ifEmpty { slug }),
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

    private fun JSONObject.toMangaTag() = MangaTag(
        title = getString("name").toTitleCase(sourceLocale),
        key = getString("id"),
        source = source,
    )

    private fun String?.toMangaState() = when (this?.uppercase(Locale.ROOT)) {
        "DONE" -> MangaState.FINISHED
        "ONGOING" -> MangaState.ONGOING
        "FROZEN" -> MangaState.PAUSED
        "ANNOUNCE" -> MangaState.UPCOMING
        else -> null
    }

    private fun String?.isNsfw() =
        this.equals("EROTIC", ignoreCase = true) || this.equals("PORNOGRAPHIC", ignoreCase = true)

    // ---------- Interceptor: Anubis + image XOR ----------

    @Volatile
    private var anubisPassedAt: Long = 0L

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()

        val response: Response = if (request.url.host == domain) {
            val r = chain.proceed(request)
            if (r.isAnubis()) {
                r.close()
                synchronized(this) {
                    val now = System.currentTimeMillis()
                    if (anubisPassedAt < now - 1000) {
                        passAnubis(chain)
                        anubisPassedAt = now
                    }
                }
                val retry = chain.proceed(request)
                if (retry.isAnubis()) {
                    retry.close()
                    throw IOException("Пройдите проверку в WebView")
                }
                retry
            } else {
                r
            }
        } else {
            chain.proceed(request)
        }

        return handleImageXor(response)
    }

    private fun Response.isAnubis(): Boolean {
        if (header("Content-Type")?.startsWith("text/html") != true) return false
        return peekBody(64 * 1024L).string().contains("anubis_version")
    }

    private fun passAnubis(chain: Interceptor.Chain) {
        val challengeUrl = "https://$domain/".toHttpUrl()
        val challengeRequest = Request.Builder()
            .url(challengeUrl)
            .headers(getRequestHeaders())
            .build()
        val challengeResponse = chain.proceed(challengeRequest)
        val challengeDoc = challengeResponse.parseHtml()
        challengeResponse.close()

        val script = challengeDoc.selectFirst("script#anubis_challenge")?.data()
            ?: throw IOException("Пройдите проверку в WebView")
        val json = JSONObject(script)
        val challenge = json.getJSONObject("challenge")
        val id = challenge.getString("id")
        val method = challenge.getString("method")
        val randomData = challenge.getString("randomData")
        val difficulty = challenge.getInt("difficulty")
        if (method !in setOf("fast", "slow")) throw IOException("Пройдите проверку в WebView")

        val prefix = "0".repeat(difficulty)
        var nonce = 0L
        var hash: String
        val startTime = System.currentTimeMillis()
        while (true) {
            hash = sha256Hex("$randomData$nonce")
            if (hash.startsWith(prefix)) break
            nonce++
        }
        val elapsed = System.currentTimeMillis() - startTime

        val passUrl = "https://$domain/.within.website/x/cmd/anubis/api/pass-challenge".toHttpUrl().newBuilder()
            .addQueryParameter("id", id)
            .addQueryParameter("response", hash)
            .addQueryParameter("nonce", nonce.toString())
            .addQueryParameter("redir", "https://$domain/")
            .addQueryParameter("elapsedTime", elapsed.toString())
            .build()
        val passRequest = Request.Builder()
            .url(passUrl)
            .headers(getRequestHeaders())
            .build()
        chain.proceed(passRequest).close()
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun handleImageXor(response: Response): Response {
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

    // ---------- Seroval payload / response ----------

    private fun serovalPayload(data: Any?): String {
        var nextId = 0

        fun node(value: Any?): JSONObject = when (value) {
            is JSONObject -> JSONObject().apply {
                put("t", 10)
                put("i", nextId++)
                put("p", JSONObject().apply {
                    val keys = JSONArray()
                    val values = JSONArray()
                    for (key in value.keys()) {
                        keys.put(key)
                        values.put(node(value.opt(key)))
                    }
                    put("k", keys)
                    put("v", values)
                })
                put("o", 0)
            }
            is JSONArray -> JSONObject().apply {
                put("t", 9)
                put("i", nextId++)
                put("a", JSONArray().apply {
                    for (i in 0 until value.length()) {
                        put(node(value.opt(i)))
                    }
                })
                put("o", 0)
            }
            is String -> JSONObject().apply {
                put("t", 1)
                put("s", serializeString(value))
            }
            is Boolean -> JSONObject().apply {
                put("t", 2)
                put("s", if (value) 2 else 3)
            }
            is Number -> JSONObject().apply {
                put("t", 0)
                put("s", value)
            }
            else -> JSONObject().apply {
                put("t", 2)
                put("s", 0)
            }
        }

        val wrapper = JSONObject().apply { put("data", data) }
        return JSONObject().apply {
            put("t", node(wrapper))
            put("f", 127)
            put("m", JSONArray())
        }.toString()
    }

    private fun JSONObject.serverFnResult(): Any? {
        val refs = HashMap<Int, Any?>()

        fun decode(node: JSONObject): Any? {
            val type = node.optInt("t", -1)
            val value: Any? = when (type) {
                0 -> node.opt("s")
                1 -> deserializeString(node.optString("s"))
                2 -> when (node.optInt("s", 0)) {
                    2 -> true
                    3 -> false
                    else -> JSONObject.NULL
                }
                4 -> refs[node.optInt("i", -1)]
                9 -> {
                    val arr = JSONArray()
                    val a = node.optJSONArray("a") ?: return arr
                    for (i in 0 until a.length()) {
                        arr.put(decode(a.optJSONObject(i) ?: JSONObject()) ?: JSONObject.NULL)
                    }
                    arr
                }
                10, 11 -> {
                    val props = node.optJSONObject("p") ?: return JSONObject()
                    val keys = props.optJSONArray("k") ?: return JSONObject()
                    val values = props.optJSONArray("v") ?: return JSONObject()
                    val obj = JSONObject()
                    for (i in 0 until keys.length()) {
                        val key = keys.optString(i)
                        val valueNode = values.optJSONObject(i) ?: continue
                        obj.put(key, decode(valueNode) ?: JSONObject.NULL)
                    }
                    obj
                }
                else -> JSONObject.NULL
            }
            val id = node.opt("i")
            if (id is Number) refs[id.toInt()] = value
            return value
        }

        // Response may be a seroval object node directly (with "p"), or wrapped in {t: <node>, f, m}.
        val node = when {
            has("p") -> this
            opt("t") is JSONObject -> getJSONObject("t")
            else -> return null
        }

        val props = node.optJSONObject("p") ?: return null
        val keys = props.optJSONArray("k") ?: return null
        val values = props.optJSONArray("v") ?: return null

        var resultIdx = -1
        var errorIdx = -1
        for (i in 0 until keys.length()) {
            when (keys.optString(i)) {
                "result" -> resultIdx = i
                "error" -> errorIdx = i
            }
        }

        if (resultIdx >= 0) {
            val resultNode = values.optJSONObject(resultIdx) ?: return null
            val result = decode(resultNode)
            if (result != null && result != JSONObject.NULL) return result
        }

        if (errorIdx >= 0) {
            val errorNode = values.optJSONObject(errorIdx) ?: return null
            val isNotFound = errorNode.optJSONObject("p")?.optJSONArray("k")?.let { k ->
                (0 until k.length()).any { k.optString(it) == "isNotFound" }
            } == true
            if (isNotFound) return null
            throw Exception("Server error")
        }

        return null
    }

    private fun serializeString(value: String): String {
        val sb = StringBuilder(value.length)
        for (c in value) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\b' -> sb.append("\\b")
                '\t' -> sb.append("\\t")
                '\u000C' -> sb.append("\\f")
                '<' -> sb.append("\\x3C")
                '\u2028' -> sb.append("\\u2028")
                '\u2029' -> sb.append("\\u2029")
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }

    private fun deserializeString(value: String): String {
        if (!value.contains('\\')) return value
        val sb = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '\\' && i + 1 < value.length) {
                when (val e = value[i + 1]) {
                    'n' -> { sb.append('\n'); i += 2 }
                    'r' -> { sb.append('\r'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    'b' -> { sb.append('\b'); i += 2 }
                    'f' -> { sb.append('\u000C'); i += 2 }
                    '"' -> { sb.append('"'); i += 2 }
                    '\\' -> { sb.append('\\'); i += 2 }
                    'x' -> {
                        if (i + 3 < value.length) {
                            val code = value.substring(i + 2, i + 4).toIntOrNull(16)
                            if (code != null) { sb.append(code.toChar()); i += 4 }
                            else { sb.append(c); i++ }
                        } else { sb.append(c); i++ }
                    }
                    'u' -> {
                        if (i + 5 < value.length) {
                            val code = value.substring(i + 2, i + 6).toIntOrNull(16)
                            if (code != null) { sb.append(code.toChar()); i += 6 }
                            else { sb.append(c); i++ }
                        } else { sb.append(c); i++ }
                    }
                    else -> { sb.append(e); i += 2 }
                }
            } else {
                sb.append(c); i++
            }
        }
        return sb.toString()
    }

    private companion object {
        const val MIN_IMAGE_SIGNATURE_SIZE = 12
        const val IMAGE_NAME_LENGTH = 36
        const val IMAGE_MODE_INDEX = 14
        const val API_HOST = "api.inuko.me"
        const val SECRET_KEY = "UySkp0BzPhwlvP2V"
        val SECRET_KEY_BYTES = SECRET_KEY.toByteArray()

        const val FN_CATALOGUE = "5e920c6f2538a89f74b8cc297001d862340f690c4684e8ab6c14522960998b2e"
        const val FN_BOOK = "f1eb190aebb53f98ebd70df7ef5ec57105819b52503dba8d8943811d2bced2f2"
        const val FN_CHAPTERS = "1c9d8e028fe5eab8c867ee5fc39b0a75acc20270c6cecf479cfd582404e947bc"
        const val FN_CHAPTER = "c342d30c43b5931eec428542eb9d2bf68431a41a046ae931929f8f018d7f5505"
    }
}