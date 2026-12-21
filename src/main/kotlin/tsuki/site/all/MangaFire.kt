package tsuki.site.all

import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.config.ConfigKey
import tsuki.core.PagedMangaParser
import tsuki.network.OkHttpWebClient
import tsuki.MangaParserAuthProvider
import tsuki.exception.ParseException

import tsuki.model.ContentRating
import tsuki.model.ContentType
import tsuki.model.Demographic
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

import tsuki.util.decrypt.Bytes
import tsuki.util.decrypt.Bytes.decodeHex
import tsuki.util.generateUid
import tsuki.util.parseJson
import tsuki.util.nullIfEmpty
import tsuki.util.PersistentWebView

import okhttp3.Interceptor
import org.jsoup.Jsoup
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.util.EnumSet
import java.util.zip.Inflater
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Builder
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import kotlin.time.Duration.Companion.milliseconds

internal class VrfSigner(
    private val context: MangaLoaderContext,
    private val domainProvider: () -> String,
) {
    internal class Keys(
        val prefix: String,
        val sign: ByteArray,
        val data: ByteArray,
    )

    fun interceptor() = Interceptor { chain ->
        val request = chain.request()
        val url = request.url
        if (!url.encodedPath.startsWith("/api/")) {
            return@Interceptor chain.proceed(request)
        }

        val cleanUrl = if (url.queryParameter("vrf") != null) {
            url.newBuilder().removeAllQueryParameters("vrf").build()
        } else {
            url
        }
        var keys = currentKeys()
        var response = chain.proceed(signRequest(request, cleanUrl, keys))

        if (response.code == 403 || response.code == 401) {
            val body = runCatching { response.peekBody(1024).string() }.getOrNull().orEmpty()
            val isKeyError = body.contains("key_retired", ignoreCase = true) ||
                    body.contains("invalid_token", ignoreCase = true)
            if (isKeyError) {
                response.close()
                val refreshed = refreshKeys(keys)
                if (refreshed != null && refreshed !== keys) {
                    keys = refreshed
                    response = chain.proceed(signRequest(request, cleanUrl, keys))
                }
            }
        }

        if (response.header("x-enc") != "1") {
            return@Interceptor response
        }

        val body = response.body.bytes()
        val compressed = Bytes.aesGcmDecrypt(
            keys.data,
            body.copyOfRange(0, IV_LENGTH),
            body.copyOfRange(IV_LENGTH, body.size),
        )
        val jsonBytes = inflateRaw(compressed)
        response.newBuilder()
            .removeHeader("x-enc")
            .header("Content-Type", "application/json")
            .body(jsonBytes.toResponseBody(JSON_MEDIA_TYPE))
            .build()
    }

    private fun refreshKeys(used: Keys): Keys? {
        synchronized(this) {
            siteKeys.takeIf { it !== used }?.let { return it }
        }
        val extracted = runCatching {
            runBlocking { readSiteKeys() }
        }.getOrNull()
        if (extracted != null) {
            synchronized(this) { siteKeys = extracted }
            return extracted
        }
        return null
    }

    private fun signRequest(request: okhttp3.Request, cleanUrl: okhttp3.HttpUrl, keys: Keys): okhttp3.Request {
        val pathAndQuery = cleanUrl.encodedPath + (cleanUrl.encodedQuery?.let { "?$it" } ?: "")
        val nowSeconds = System.currentTimeMillis() / 1000L
        val bucket = (nowSeconds / TIME_STEP_SECONDS).toString(36)
        val payload = "$bucket\n$pathAndQuery"
        val mac = Bytes.hmac(keys.sign, payload.toByteArray(Charsets.UTF_8))
        val macToken = Bytes.toBase64Url(mac.copyOf(MAC_BYTE_LENGTH))
        val vrf = "${keys.prefix}.$bucket.$macToken"
        return request.newBuilder()
            .url(cleanUrl.newBuilder().addQueryParameter("vrf", vrf).build())
            .build()
    }

    private suspend fun readSiteKeys(): Keys {
        val origin = "https://${domainProvider()}"
        val script = buildKeyExtractorScript()

        val persistentWebView = try {
            PersistentWebView(context)
        } catch (_: UnsupportedOperationException) {
            null
        }
        val raw = if (persistentWebView != null) {
            withTimeoutOrNull(KEY_EXTRACT_TIMEOUT_MS.milliseconds) {
                persistentWebView.evaluateJsUntil(
                    baseUrl = "$origin/",
                    startScript = script,
                    resultScript = "window.__mfKeysResult || (window.__mfKeysError ? '$ERROR_SENTINEL:' + window.__mfKeysError : '')",
                )
            } ?: throw ParseException("Timed out while reading MangaFire API keys", origin)
        } else {
            val initialResult = try {
                context.evaluateJs("$origin/", script)
            } catch (_: Exception) {
                null
            }
            initialResult ?: pollForResult(origin)
        }

        val unwrapped = try {
            val parsed = JSONTokener(raw).nextValue()
            parsed as? String ?: raw
        } catch (_: Exception) {
            raw
        }.trim()

        if (unwrapped.startsWith(ERROR_SENTINEL)) {
            throw ParseException(
                "Key extraction error: ${unwrapped.removePrefix(ERROR_SENTINEL)}",
                origin,
            )
        }

        val json = JSONObject(unwrapped)
        val prefix = json.optString("prefix").takeIf { it.isNotBlank() }
            ?: throw ParseException("Missing prefix in key extraction", origin)
        val signHex = json.optString("sign").takeIf { it.length == 64 }
            ?: throw ParseException("Missing/invalid sign key", origin)
        val dataHex = json.optString("data").takeIf { it.length == 64 }
            ?: throw ParseException("Missing/invalid data key", origin)

        return Keys(
            prefix = prefix,
            sign = signHex.decodeHex(),
            data = dataHex.decodeHex(),
        )
    }

    private suspend fun pollForResult(origin: String): String {
        return withTimeoutOrNull(KEY_EXTRACT_TIMEOUT_MS.milliseconds) {
            var value: String? = null
            while (value.isNullOrBlank()) {
                value = context.evaluateJs(
                    "$origin/",
                    "window.__mfKeysResult || window.__mfKeysError || ''",
                )?.takeIf { it.isNotBlank() }
                if (value.isNullOrBlank()) delay(100L.milliseconds)
            }
            value
        } ?: throw ParseException("Timed out while reading MangaFire API keys", origin)
    }

    private fun buildKeyExtractorScript(): String = """
        (function() {
            if (window.__mfKeysResult) return window.__mfKeysResult;
            if (window.__mfKeysError) return '$ERROR_SENTINEL:' + window.__mfKeysError;
            if (!window.__mfKeysStarted) {
                window.__mfKeysStarted = true;
                (async function() {
                    var origImportKey = SubtleCrypto.prototype.importKey;
                    try {
                        var keys = {};
                        SubtleCrypto.prototype.importKey = function(format, key, algorithm) {
                            var algName = (algorithm && algorithm.name) ? algorithm.name : String(algorithm);
                            var buf = key instanceof ArrayBuffer ? new Uint8Array(key) : new Uint8Array(key.buffer || key);
                            keys[algName] = Array.from(buf, function(b) { return b.toString(16).padStart(2, '0'); }).join('');
                            return origImportKey.apply(this, arguments);
                        };
                        var home = await fetch('/').then(function(r) { return r.text(); });
                        var match = home.match(/https:[^"'\s]+\/polyfill-[^"'\s]+\.js/);
                        if (!match) throw new Error('Polyfill script not found');
                        var site = await import(match[0] + '?t=' + Date.now());
                        var signFn = Object.values(site).find(function(v) { return typeof v === 'function' && v.length === 2; });
                        if (!signFn) throw new Error('Signing function not found');
                        var res = await signFn({ url: location.origin + '/api/v2/me' }, function(c) { return c.url; });
                        var vrf = new URL(res.url, location.origin).searchParams.get('vrf');
                        var prefix = vrf ? vrf.split('.')[0] : '';
                        if (prefix && keys['HMAC'] && keys['AES-GCM']) {
                            window.__mfKeysResult = JSON.stringify({ prefix: prefix, sign: keys['HMAC'], data: keys['AES-GCM'] });
                        } else {
                            window.__mfKeysError = 'incomplete:' + prefix + ':' + Object.keys(keys).join(',');
                        }
                    } catch (e) {
                        window.__mfKeysError = String(e);
                    } finally {
                        SubtleCrypto.prototype.importKey = origImportKey;
                    }
                })();
            }
            return null;
        })()
    """.trimIndent()

    private fun inflateRaw(input: ByteArray): ByteArray {
        val inflater = Inflater(true)
        return try {
            inflater.setInput(input)
            val out = ByteArrayOutputStream(input.size * 2)
            val buffer = ByteArray(4096)
            while (!inflater.finished()) {
                val count = inflater.inflate(buffer)
                if (count == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                } else {
                    out.write(buffer, 0, count)
                }
            }
            out.toByteArray()
        } finally {
            inflater.end()
        }
    }

    companion object {
        private const val TIME_STEP_SECONDS = 600L
        private const val MAC_BYTE_LENGTH = 12
        private const val IV_LENGTH = 12
        private const val KEY_EXTRACT_TIMEOUT_MS = 20_000L
        private const val ERROR_SENTINEL = "__MF_KEY_ERR__"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        @Volatile
        private var siteKeys: Keys = Keys(
            prefix = "2z2",
            sign = "c5d8326194861d57d9ac8c84685f71541bd11aaa554a9ce905c8a624df0f8af6".decodeHex(),
            data = "6f79c12352ae8a045b0d675c56f84e7e76a087d56fea1e4f8ac1179fc8e1c635".decodeHex(),
        )

        fun currentKeys(): Keys = siteKeys
    }
}

internal abstract class MangaFireParser(
    context: MangaLoaderContext,
    source: MangaParserSource,
    private val siteLang: String,
) : PagedMangaParser(context, source, 50), Interceptor, MangaParserAuthProvider {

    override val configKeyDomain = ConfigKey.Domain("mangafire.to")

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED,
        SortOrder.POPULARITY,
        SortOrder.RATING,
        SortOrder.NEWEST,
        SortOrder.ALPHABETICAL,
        SortOrder.RELEVANCE,
        SortOrder.POPULARITY_WEEK,
        SortOrder.POPULARITY_MONTH,
    )

    private val vrfSigner = VrfSigner(context) { domain }

    private val apiClient by lazy {
        val newHttpClient = context.httpClient.newBuilder()
            .addInterceptor(vrfSigner.interceptor())
            .addInterceptor { chain ->
                chain.proceed(
                    chain.request().newBuilder()
                        .header("Referer", "https://$domain/")
                        .header("Accept", "application/json")
                        .build()
                )
            }
            .build()
        OkHttpWebClient(newHttpClient, source)
    }

    override fun intercept(chain: Interceptor.Chain) = chain.proceed(
        chain.request().newBuilder()
            .header("Referer", "https://$domain/")
            .build()
    )

    private suspend fun apiGetJsonWithRetry(url: String, maxRetries: Int = 5): JSONObject {
        var lastResponse: JSONObject? = null
        repeat(maxRetries) {
            val json = apiClient.httpGet(url).parseJson()
            val code = json.optString("code")
            val message = json.optString("message")
            if (
                message.equals("Missing token.", ignoreCase = true) ||
                code.equals("missing_token", ignoreCase = true) ||
                code.equals("token_expired", ignoreCase = true)
            ) {
                lastResponse = json
                return@repeat
            }
            return json
        }
        throw ParseException(
            "Missing or expired token after $maxRetries retries. Last response: $lastResponse",
            url,
        )
    }

    override val filterCapabilities = MangaListFilterCapabilities(
        isMultipleTagsSupported = true,
        isTagsExclusionSupported = true,
        isSearchSupported = true,
        isSearchWithFiltersSupported = true,
        isYearRangeSupported = true,
    )

    companion object {
        val GENRE_MAP = mapOf(
            "Action" to "1",
            "Adult" to "268929",
            "Adventure" to "78",
            "Avant Garde" to "3",
            "Boys Love" to "4",
            "Comedy" to "5",
            "Crime" to "268921",
            "Demons" to "77",
            "Drama" to "6",
            "Ecchi" to "7",
            "Fantasy" to "79",
            "Girls Love" to "9",
            "Gourmet" to "10",
            "Harem" to "11",
            "Hentai" to "268930",
            "Historical" to "268922",
            "Horror" to "530",
            "Isekai" to "13",
            "Iyashikei" to "531",
            "Josei" to "15",
            "Kids" to "532",
            "Magic" to "539",
            "Magical Girls" to "268923",
            "Mahou Shoujo" to "533",
            "Martial Arts" to "534",
            "Mature" to "268931",
            "Mecha" to "19",
            "Medical" to "268924",
            "Military" to "535",
            "Music" to "21",
            "Mystery" to "22",
            "Parody" to "23",
            "Philosophical" to "268925",
            "Psychological" to "536",
            "Reverse Harem" to "25",
            "Romance" to "26",
            "School" to "73",
            "Sci-Fi" to "28",
            "Seinen" to "537",
            "Shoujo" to "30",
            "Shounen" to "31",
            "Slice of Life" to "538",
            "Smut" to "268932",
            "Space" to "33",
            "Sports" to "34",
            "Super Power" to "75",
            "Superhero" to "268926",
            "Supernatural" to "76",
            "Suspense" to "37",
            "Thriller" to "38",
            "Tragedy" to "268927",
            "Vampire" to "39",
            "Wuxia" to "268928"
        )
    }

    private val tags by lazy {
        GENRE_MAP.entries.map { (title, id) -> MangaTag(title, id, source) }.toSet()
    }

    override suspend fun getFilterOptions() = MangaListFilterOptions(
        availableTags = tags,
        availableStates = EnumSet.of(
            MangaState.ONGOING, MangaState.FINISHED, MangaState.ABANDONED, MangaState.PAUSED, MangaState.UPCOMING,
        ),
        availableContentTypes = EnumSet.of(
            ContentType.MANGA, ContentType.MANHWA, ContentType.MANHUA, ContentType.OTHER,
        ),
        availableDemographics = EnumSet.of(
            Demographic.SHOUNEN, Demographic.SHOUJO, Demographic.SEINEN, Demographic.JOSEI,
        ),
        availableContentRating = EnumSet.of(ContentRating.SAFE, ContentRating.SUGGESTIVE, ContentRating.ADULT),
    )

    override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val urlBuilder = Builder()
            .scheme("https")
            .host(domain)
            .addPathSegments("api/v2/titles")
            .addQueryParameter("page", page.toString())
            .addQueryParameter("limit", pageSize.toString())
            .addQueryParameter("languages[]", siteLang)

        if (!filter.query.isNullOrBlank()) urlBuilder.addQueryParameter("keyword", filter.query)
        if (filter.yearFrom > 0) urlBuilder.addQueryParameter("year_from", filter.yearFrom.toString())
        if (filter.yearTo > 0) urlBuilder.addQueryParameter("year_to", filter.yearTo.toString())

        filter.contentRating.forEach { rating ->
            urlBuilder.addQueryParameter("content_rating[]", when (rating) {
                ContentRating.SAFE -> "safe"
                ContentRating.SUGGESTIVE -> "suggestive"
                ContentRating.ADULT -> "pornographic"
            })
        }
        filter.types.forEach { type ->
            when (type) {
                ContentType.MANGA -> urlBuilder.addQueryParameter("types[]", "manga")
                ContentType.MANHWA -> urlBuilder.addQueryParameter("types[]", "manhwa")
                ContentType.MANHUA -> urlBuilder.addQueryParameter("types[]", "manhua")
                ContentType.OTHER -> urlBuilder.addQueryParameter("types[]", "other")
                else -> {}
            }
        }
        filter.demographics.forEach { demo ->
            when (demo) {
                Demographic.JOSEI -> urlBuilder.addQueryParameter("demographics[]", "268919")
                Demographic.SEINEN -> urlBuilder.addQueryParameter("demographics[]", "268920")
                Demographic.SHOUJO -> urlBuilder.addQueryParameter("demographics[]", "268917")
                Demographic.SHOUNEN -> urlBuilder.addQueryParameter("demographics[]", "268918")
                else -> {}
            }
        }
        filter.tags.forEach { urlBuilder.addQueryParameter("genres_in[]", it.key) }
        filter.tagsExclude.forEach { urlBuilder.addQueryParameter("genres_ex[]", it.key) }
        filter.states.forEach { state ->
            when (state) {
                MangaState.ONGOING -> urlBuilder.addQueryParameter("statuses[]", "releasing")
                MangaState.FINISHED -> urlBuilder.addQueryParameter("statuses[]", "finished")
                MangaState.ABANDONED -> urlBuilder.addQueryParameter("statuses[]", "discontinued")
                MangaState.PAUSED -> urlBuilder.addQueryParameter("statuses[]", "on_hiatus")
                MangaState.UPCOMING -> urlBuilder.addQueryParameter("statuses[]", "not_yet_released")
                else -> {}
            }
        }

        val sortParam = if (!filter.query.isNullOrBlank()) {
            "relevance" to "desc"
        } else when (order) {
            SortOrder.UPDATED -> "chapter_updated_at" to "desc"
            SortOrder.POPULARITY -> "views_total" to "desc"
            SortOrder.RATING -> "score" to "desc"
            SortOrder.NEWEST -> "created_at" to "desc"
            SortOrder.ALPHABETICAL -> "title" to "asc"
            SortOrder.RELEVANCE -> "relevance" to "desc"
            SortOrder.POPULARITY_WEEK -> "views_7d" to "desc"
            SortOrder.POPULARITY_MONTH -> "views_30d" to "desc"
            else -> null
        }
        sortParam?.let { (field, dir) -> urlBuilder.addQueryParameter("order[$field]", dir) }

        val url = urlBuilder.build().toString()

        try {
            val response = apiGetJsonWithRetry(url)
            val items = response.optJSONArray("data")
                ?: throw ParseException("Missing 'data' array in API response", url)

            val mangas = mutableListOf<Manga>()
            for (i in 0 until items.length()) {
                try {
                    val obj = items.getJSONObject(i)
                    val hid = obj.getString("id")
                    val title = obj.getString("title")
                    val slug = obj.optString("slug").nullIfEmpty()
                    val cover = posterUrl(obj.optJSONObject("poster"))
                    val urlPath = obj.optString("url").nullIfEmpty()
                        ?: "/title/$hid${slug?.let { "-$it" } ?: ""}"

                    mangas.add(
                        Manga(
                            id = generateUid(urlPath),
                            url = urlPath,
                            publicUrl = "https://$domain$urlPath",
                            title = title,
                            coverUrl = cover,
                            source = source,
                            altTitles = emptySet(),
                            largeCoverUrl = null,
                            authors = emptySet(),
                            contentRating = null,
                            rating = RATING_UNKNOWN,
                            state = null,
                            tags = emptySet(),
                        )
                    )
                } catch (e: Exception) {
                    throw ParseException("Failed to parse manga item at index $i: ${e.message}", url, e)
                }
            }
            return mangas
        } catch (e: CancellationException) {
            throw e
        } catch (e: ParseException) {
            throw e
        } catch (e: Exception) {
            throw ParseException("Failed to load list page: ${e.message}", url, e)
        }
    }

    private val detailsCacheLock = Any()
    private val detailsCache = object : LinkedHashMap<String, Manga>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Manga>?): Boolean = size > 10
    }

    override suspend fun getDetails(manga: Manga): Manga {
        synchronized(detailsCacheLock) { detailsCache[manga.url]?.let { return it } }

        val hid = extractHid(manga.url)
        val detailsUrl = "https://$domain/api/v2/titles/$hid"

        val result = try {
            coroutineScope {
                val detailsJson = apiGetJsonWithRetry(detailsUrl)
                val data = detailsJson.getJSONObject("data")
                val hasVolumes = data.optBoolean("has_volumes", false)
                val chaptersDeferred = async { fetchChapters(hid, hasVolumes) }

                val title = data.getString("title")
                val cover = posterUrl(data.optJSONObject("poster"))
                val synopsisHtml = data.optString("synopsis_html").nullIfEmpty()
                val status = data.optString("status").nullIfEmpty()
                val type = data.optString("type").nullIfEmpty()
                val authorsList = data.optNameList("authors")
                val artistsList = data.optNameList("artists")
                val genres = data.optNameList("genres")
                val themes = data.optNameList("themes")
                val altTitlesArray = data.optJSONArray("alt_titles")?.let { arr ->
                    (0 until arr.length()).map { arr.getString(it) }
                } ?: emptyList()
                val rawRating = data.optDouble("rated_avg", Double.NaN).takeIf { !it.isNaN() }
                    ?: data.optJSONObject("rating")?.optDouble("average", Double.NaN)?.takeIf { !it.isNaN() }
                    ?: -1.0
                val rating = if (rawRating >= 0.0) (rawRating / 10.0).toFloat() else RATING_UNKNOWN
                val synopsisText = synopsisHtml?.let { Jsoup.parseBodyFragment(it).text() } ?: ""
                val genreList = buildList {
                    type?.let { add(it.replaceFirstChar { c -> c.uppercase() }) }
                    addAll(genres)
                    addAll(themes)
                }
                val genreTags = genreList.mapNotNull { name -> tags.find { it.title == name } }.toSet()
                val chapters = chaptersDeferred.await()

                manga.copy(
                    title = title,
                    coverUrl = cover ?: manga.coverUrl,
                    authors = (authorsList + artistsList).toSet(),
                    description = synopsisText.trim(),
                    rating = rating,
                    state = when (status?.lowercase()) {
                        "releasing" -> MangaState.ONGOING
                        "finished" -> MangaState.FINISHED
                        "discontinued" -> MangaState.ABANDONED
                        "on_hiatus" -> MangaState.PAUSED
                        "not_yet_released" -> MangaState.UPCOMING
                        else -> null
                    },
                    tags = genreTags,
                    altTitles = altTitlesArray.toSet(),
                    chapters = chapters,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ParseException) {
            throw e
        } catch (e: Exception) {
            throw ParseException("Failed to load details: ${e.message}", detailsUrl, e)
        }

        synchronized(detailsCacheLock) { detailsCache[manga.url] = result }
        return result
    }

    private fun JSONObject.optNameList(key: String): List<String> =
        optJSONArray(key)?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.getJSONObject(it).optString("name").nullIfEmpty() }
        }.orEmpty()

    private suspend fun fetchChapters(hid: String, hasVolumes: Boolean): List<MangaChapter> {
        val base = "https://$domain/api/v2/titles/$hid"
        val chapters = mutableListOf<MangaChapter>()
        val pageSemaphore = Semaphore(4)

        try {
            val firstUrl = "$base/chapters?language=$siteLang&sort=number&order=desc&page=1&limit=200&with_total=1"
            val firstJson = apiGetJsonWithRetry(firstUrl)
            val firstItems = firstJson.optJSONArray("data") ?: org.json.JSONArray()
            val lastPage = firstJson.optJSONObject("meta")?.optInt("last_page", 1) ?: 1
            addChapters(firstItems, hid, chapters)

            if (lastPage > 1) {
                supervisorScope {
                    val deferred = (2..lastPage).map { page ->
                        async {
                            pageSemaphore.withPermit {
                                try {
                                    val json = apiGetJsonWithRetry(
                                        "$base/chapters?language=$siteLang&sort=number&order=desc&page=$page&limit=200"
                                    )
                                    json.optJSONArray("data") ?: org.json.JSONArray()
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    org.json.JSONArray()
                                }
                            }
                        }
                    }
                    deferred.awaitAll().forEach { items -> addChapters(items, hid, chapters) }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {}

        if (hasVolumes) {
            try {
                val firstVolJson = apiGetJsonWithRetry("$base/volumes?language=$siteLang&page=1&limit=200&with_total=1")
                val firstVolItems = firstVolJson.optJSONArray("data") ?: org.json.JSONArray()
                val volLastPage = firstVolJson.optJSONObject("meta")?.optInt("last_page", 1) ?: 1
                addVolumes(firstVolItems, hid, chapters)

                if (volLastPage > 1) {
                    supervisorScope {
                        val deferred = (2..volLastPage).map { page ->
                            async {
                                pageSemaphore.withPermit {
                                    try {
                                        val json = apiGetJsonWithRetry(
                                            "$base/volumes?language=$siteLang&page=$page&limit=200"
                                        )
                                        json.optJSONArray("data") ?: org.json.JSONArray()
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (_: Exception) {
                                        org.json.JSONArray()
                                    }
                                }
                            }
                        }
                        deferred.awaitAll().forEach { items -> addVolumes(items, hid, chapters) }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {}
        }

        val distinctBranches = chapters.map { it.branch }.distinct()
        val useGroups = distinctBranches.size > 1
        return chapters
            .map { chapter ->
                chapter.copy(
                    branch = if (useGroups) (chapter.branch ?: "").replaceFirstChar { it.uppercase() } else null
                )
            }
            .sortedBy { it.number }
    }

    private fun addVolumes(volItems: org.json.JSONArray, hid: String, chapters: MutableList<MangaChapter>) {
        for (i in 0 until volItems.length()) {
            try {
                val vol = volItems.getJSONObject(i)
                if (vol.optString("language", "") != siteLang) continue
                val volId = vol.getString("id")
                val volNumber = vol.getDouble("number").toFloat()
                val volName = vol.optString("name", "").takeIf { it.isNotBlank() && it != "null" }
                val chapterCount = vol.optInt("chapter_count", 0)
                val title = buildString {
                    append("Vol. ")
                    append(volNumber.toString().removeSuffix(".0"))
                    if (volName != null) append(" - $volName")
                }
                chapters.add(
                    MangaChapter(
                        id = generateUid("/title/$hid/vol/$volId"),
                        title = title,
                        number = volNumber,
                        volume = 0,
                        url = "/title/$hid/vol/$volId",
                        scanlator = if (chapterCount > 0) "$chapterCount chapters" else "",
                        uploadDate = 0L,
                        branch = "Volume",
                        source = source,
                    )
                )
            } catch (_: Exception) {}
        }
    }

    private fun addChapters(items: org.json.JSONArray, hid: String, list: MutableList<MangaChapter>) {
        for (i in 0 until items.length()) {
            try {
                val ch = items.getJSONObject(i)
                if (ch.optString("language", "") != siteLang) continue
                val id = ch.getString("id")
                val number = ch.getDouble("number").toFloat()
                val name = ch.optString("name", "").takeIf { it.isNotBlank() && it != "null" }
                val createdAt = ch.optLong("created_at", 0L) * 1000L
                val type = ch.optString("type", "Unknown")
                val volume = ch.optInt("volume", 0)
                val chapterUrl = "/title/$hid/$id"
                val displayName = buildString {
                    append("Ch. ")
                    append(number.toString().removeSuffix(".0"))
                    if (!name.isNullOrBlank()) append(" - $name")
                }
                list.add(
                    MangaChapter(
                        id = generateUid(chapterUrl),
                        title = displayName,
                        number = number,
                        volume = volume,
                        url = chapterUrl,
                        scanlator = null,
                        uploadDate = createdAt,
                        branch = type,
                        source = source,
                    )
                )
            } catch (_: Exception) {}
        }
    }

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        val chapterId = chapter.url.substringAfterLast("/")
        val isVolume = chapter.url.contains("/vol/")
        val endpoint = if (isVolume) "volumes" else "chapters"
        val pagesUrl = "https://$domain/api/v2/$endpoint/$chapterId"

        return try {
            val response = apiGetJsonWithRetry(pagesUrl)
            val data = response.optJSONObject("data") ?: return emptyList()
            val pagesArray = data.optJSONObject("pages")?.optJSONArray("items") ?: return emptyList()
            val pages = ArrayList<MangaPage>(pagesArray.length())
            for (i in 0 until pagesArray.length()) {
                val pageObj = pagesArray.getJSONObject(i)
                val url = pageObj.getString("url")
                pages.add(MangaPage(id = generateUid(url), url = url, preview = null, source = source))
            }
            pages
        } catch (e: CancellationException) {
            throw e
        } catch (e: ParseException) {
            throw e
        } catch (e: Exception) {
            throw ParseException("Failed to load pages: ${e.message}", pagesUrl, e)
        }
    }

    override suspend fun getRelatedManga(seed: Manga): List<Manga> {
        val hid = extractHid(seed.url)
        val url = "https://$domain/api/v2/titles/$hid/recommendations?languages[]=$siteLang&page=1&limit=30"

        return try {
            val response = apiGetJsonWithRetry(url)
            val items = response.optJSONArray("data") ?: return emptyList()

            val mangas = mutableListOf<Manga>()
            for (i in 0 until items.length()) {
                try {
                    val obj = items.getJSONObject(i)
                    val title = obj.getString("title")
                    val slug = obj.optString("slug").nullIfEmpty()
                    val cover = posterUrl(obj.optJSONObject("poster"))
                    val urlPath = obj.optString("url").nullIfEmpty()
                        ?: "/title/${obj.getString("id")}${slug?.let { "-$it" } ?: ""}"

                    mangas.add(
                        Manga(
                            id = generateUid(urlPath),
                            url = urlPath,
                            publicUrl = "https://$domain$urlPath",
                            title = title,
                            coverUrl = cover,
                            source = source,
                            altTitles = emptySet(),
                            largeCoverUrl = null,
                            authors = emptySet(),
                            contentRating = null,
                            rating = RATING_UNKNOWN,
                            state = null,
                            tags = emptySet(),
                        )
                    )
                } catch (_: Exception) {}
            }
            mangas
        } catch (e: CancellationException) {
            throw e
        } catch (e: ParseException) {
            throw e
        } catch (e: Exception) {
            throw ParseException("Failed to load related manga: ${e.message}", url, e)
        }
    }

    override val authUrl: String get() = "https://$domain"
    override suspend fun isAuthorized(): Boolean = true
    override suspend fun getUsername(): String = ""

    private fun posterUrl(poster: JSONObject?): String? = poster?.let {
        listOf("large", "medium", "small").firstNotNullOfOrNull { size ->
            it.optString(size).takeIf { url -> url.startsWith("http") }
        }
    }

    private fun extractHid(url: String): String {
        val lastPart = url.removeSuffix("/").substringAfterLast("/")
        return when {
            lastPart.contains(".") -> lastPart.substringAfterLast(".")
            lastPart.contains("-") -> lastPart.substringBefore("-")
            else -> lastPart
        }
    }

    @MangaSourceParser("MANGAFIRE_EN", "MangaFire (English)", "en")
    class English(context: MangaLoaderContext) : MangaFireParser(context, MangaParserSource.MANGAFIRE_EN, "en")

    @MangaSourceParser("MANGAFIRE_ESLA", "MangaFire (Spanish)", "es")
    class SpanishLatim(context: MangaLoaderContext) : MangaFireParser(context, MangaParserSource.MANGAFIRE_ESLA, "es-la")

    @MangaSourceParser("MANGAFIRE_ES", "MangaFire (Spanish 2)", "es")
    class Spanish(context: MangaLoaderContext) : MangaFireParser(context, MangaParserSource.MANGAFIRE_ES, "es")

    @MangaSourceParser("MANGAFIRE_FR", "MangaFire (French)", "fr")
    class French(context: MangaLoaderContext) : MangaFireParser(context, MangaParserSource.MANGAFIRE_FR, "fr")

    @MangaSourceParser("MANGAFIRE_JA", "MangaFire (Japanese)", "ja")
    class Japanese(context: MangaLoaderContext) : MangaFireParser(context, MangaParserSource.MANGAFIRE_JA, "ja")

    @MangaSourceParser("MANGAFIRE_PTBR", "MangaFire (Portuguese)", "pt")
    class PortugueseBR(context: MangaLoaderContext) : MangaFireParser(context, MangaParserSource.MANGAFIRE_PTBR, "pt-br")

    @MangaSourceParser("MANGAFIRE_PT", "MangaFire (Portuguese 2)", "pt")
    class Portuguese(context: MangaLoaderContext) : MangaFireParser(context, MangaParserSource.MANGAFIRE_PT, "pt")
}