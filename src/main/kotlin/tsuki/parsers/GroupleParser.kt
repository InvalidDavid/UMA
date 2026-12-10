package tsuki.parsers

import tsuki.MangaLoaderContext
import tsuki.MangaParserAuthProvider
import tsuki.config.ConfigKey
import tsuki.core.AbstractMangaParser
import tsuki.exception.AuthRequiredException
import tsuki.exception.ParseException
import tsuki.network.CommonHeaders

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
import tsuki.model.RATING_UNKNOWN
import tsuki.model.SortOrder
import tsuki.model.YEAR_MAX
import tsuki.model.YEAR_MIN

import tsuki.util.attrAsAbsoluteUrlOrNull
import tsuki.util.attrAsRelativeUrl
import tsuki.util.concatUrl
import tsuki.util.findGroupValue
import tsuki.util.flatMapChapters
import tsuki.util.generateUid
import tsuki.util.getCookies
import tsuki.util.headersContentLength
import tsuki.util.ifZero
import tsuki.util.json.getStringOrNull
import tsuki.util.json.mapJSON
import tsuki.util.mapToSet
import tsuki.util.metaValue
import tsuki.util.nullIfEmpty
import tsuki.util.parseFailed
import tsuki.util.parseHtml
import tsuki.util.parseJson
import tsuki.util.parseSafe
import tsuki.util.removeSuffix
import tsuki.util.requireElementById
import tsuki.util.runCatchingCancellable
import tsuki.util.selectFirstOrThrow
import tsuki.util.selectFirstParent
import tsuki.util.substringBetween
import tsuki.util.suspendlazy.suspendLazy
import tsuki.util.textOrNull
import tsuki.util.toAbsoluteUrl
import tsuki.util.toRelativeUrl
import tsuki.util.toTitleCase
import tsuki.util.upBy
import tsuki.util.urlBuilder
import tsuki.util.urlEncoded

import androidx.collection.MutableScatterMap
import androidx.collection.ScatterMap
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.internal.closeQuietly
import okio.IOException
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Element
import java.net.HttpURLConnection
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.Locale

private const val PAGE_SIZE = 70
private const val NSFW_ALERT = "сексуальные сцены"
private const val NOTHING_FOUND = "Ничего не найдено"
private const val MIN_IMAGE_SIZE = 1024L
private const val HEADER_ACCEPT = "Accept"
private const val RELATED_TITLE = "Связанные произведения"
private const val COPYRIGHT_ALERT = "Запрещена публикация произведения"
private const val NO_CHAPTERS = "В этой манге еще нет ни одной главы"

internal abstract class GroupleParser(
    context: MangaLoaderContext,
    source: MangaParserSource,
    private val siteId: Int,
) : AbstractMangaParser(context, source), MangaParserAuthProvider, Interceptor {

    @Volatile
    private var cachedPagesServer: String? = null

    override val userAgentKey = ConfigKey.UserAgent(
        "Mozilla/5.0 (X11; U; UNICOS lcLinux; en-US) Gecko/20140730 (KHTML, like Gecko, Safari/419.3) Arora/0.8.0",
    )
    private val splitTranslationsKey = ConfigKey.SplitByTranslations(false)
    private val tagsIndex = suspendLazy(initializer = ::fetchTagsMap)

    override fun getRequestHeaders(): Headers = Headers.Builder()
        .add(CommonHeaders.REFERER, "https://$domain/")
        .add(CommonHeaders.USER_AGENT, config[userAgentKey])
        .add(CommonHeaders.ACCEPT_LANGUAGE, "ru,en-US;q=0.7,en;q=0.3")
        .build()

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.UPDATED,
        SortOrder.POPULARITY,
        SortOrder.NEWEST,
        SortOrder.RATING,
        SortOrder.ALPHABETICAL,
        SortOrder.ADDED,
    )

    override val authUrl: String
        get() {
            val targetUri = "https://${domain}/".urlEncoded()
            return "https://3.grouple.co/internal/auth/sso?siteId=$siteId&=targetUri=$targetUri"
        }

    override suspend fun isAuthorized(): Boolean = hasAuthCookie()

    override val filterCapabilities: MangaListFilterCapabilities
        get() = MangaListFilterCapabilities(
            isMultipleTagsSupported = true,
            isTagsExclusionSupported = true,
            isSearchSupported = true,
            isSearchWithFiltersSupported = true,
            isYearRangeSupported = true,
        )

    override suspend fun getFilterOptions() = MangaListFilterOptions(
        availableTags = catalogInfo.get()?.let { info ->
            info.genres.mapTo(LinkedHashSet()) { (id, name) -> MangaTag(title = name.toTitleCase(), key = id, source = source) }
        } ?: fetchAvailableTags(),
        availableStates = EnumSet.of(MangaState.FINISHED, MangaState.ABANDONED, MangaState.UPCOMING),
    )

    /**
     * Since late 2026 most Grouple sites render /list as an empty #catalog-grid that a script fills from
     * /api/catalog/search; the filter ids it needs are inlined as window.__FILTERS.<kind> = {id: name}.
     * Null means the site still serves the old HTML list (e.g. AllHentai), which keeps the old path.
     */
    private class CatalogInfo(
        val genres: Map<String, String>,
        /** Lower-cased element name (genre, category, ...) to its element id. */
        val idsByName: Map<String, String>,
    )

    private val catalogInfo = suspendLazy(initializer = ::fetchCatalogInfo)

    private suspend fun fetchCatalogInfo(): CatalogInfo? {
        val doc = webClient.httpGet("https://$domain/list").parseHtml()
        if (doc.getElementById("catalog-grid") == null) return null
        val script = doc.select("script").joinToString("\n") { it.html() }
        fun section(kind: String): Map<String, String> {
            val raw = Regex("""window\.__FILTERS\.$kind\s*=\s*(\{[^;]*\});""").find(script)?.groupValues?.get(1)
                ?: return emptyMap()
            val jo = JSONObject(raw)
            return jo.keys().asSequence().associateWith { jo.getString(it) }
        }
        // The page also lists each genre with its title count; hide genres the site has no titles for
        // (e.g. "Мужчины" on ReadManga and Usagi), since filtering by one can only return nothing.
        val emptyGenres = doc.select("a.link-secondary[href*='/list/genre/']").mapNotNullTo(HashSet()) { a ->
            val name = a.selectFirst("span")?.text()?.trim() ?: return@mapNotNullTo null
            name.takeIf { a.selectFirst("small")?.text()?.trim()?.toIntOrNull() == 0 }
        }
        val genres = section("genre").filterValues { it.trim() !in emptyGenres }
        val idsByName = HashMap<String, String>()
        for (kind in listOf("genre", "category", "another", "limitation")) {
            section(kind).forEach { (id, name) -> idsByName.putIfAbsent(name.lowercase(Locale.ROOT), id) }
        }
        return CatalogInfo(genres, idsByName)
    }

    private suspend fun getCatalogList(
        offset: Int,
        order: SortOrder,
        filter: MangaListFilter,
        info: CatalogInfo,
    ): List<Manga> {
        fun elementId(tag: MangaTag): String = tag.key.takeIf { k -> k.all { it.isDigit() } }
            ?: requireNotNull(info.idsByName[tag.title.lowercase(Locale.ROOT)]) { "Tag ${tag.title} not found" }

        val url = urlBuilder()
            .addPathSegment("api")
            .addPathSegment("catalog")
            .addPathSegment("search")
            .addQueryParameter("q", filter.query.orEmpty())
            .addQueryParameter("offset", offset.toString())
            .addQueryParameter(
                "sortType",
                when (order) {
                    SortOrder.RATING -> "USER_RATING"
                    SortOrder.ALPHABETICAL -> "NAME"
                    SortOrder.UPDATED -> "DATE_UPDATE"
                    SortOrder.NEWEST, SortOrder.ADDED -> "DATE_CREATE"
                    else -> "RATING" // "по популярности", the old list's sortType=rate
                },
            )
        if (filter.yearFrom > 0 || filter.yearTo > 0) {
            url.addQueryParameter("years", "${filter.yearFrom.ifZero { YEAR_MIN }},${filter.yearTo.ifZero { YEAR_MAX }}")
        }
        filter.tags.forEach { url.addQueryParameter("includeElementIds", elementId(it)) }
        filter.tagsExclude.forEach { url.addQueryParameter("excludeElementIds", elementId(it)) }
        filter.states.forEach { state ->
            when (state) {
                MangaState.FINISHED -> url.addQueryParameter("includeProductionStatuses", "FINISHED")
                MangaState.ABANDONED -> url.addQueryParameter("includeProductionStatuses", "CANCELED")
                MangaState.UPCOMING -> url.addQueryParameter("includeSearchFilter", "WAIT_UPLOAD")
                else -> Unit
            }
        }
        val json = webClient.httpGet(url.build()).parseJson()
        val list = json.optJSONArray("list") ?: return emptyList()
        val result = (0 until list.length()).mapNotNull { i -> parseCatalogManga(list.getJSONObject(i)) }
        val query = filter.query?.trim().orEmpty()
        if (offset != 0 || query.isEmpty() || list.length() == 0) {
            return result
        }
        // The catalog ranks text matches by popularity only (on Usagi, "Кром" is 53rd behind every
        // "Некромант"). The site's header search uses /search/suggestion, which puts close title
        // matches first; show those first, as the site does. Other federation sites are skipped.
        val siteId = list.getJSONObject(0).optJSONObject("elementId")?.optInt("siteId", -1) ?: -1
        val suggested = runCatchingCancellable { fetchSuggestions(query, siteId) }.getOrDefault(emptyList())
        if (suggested.isEmpty()) return result
        val seen = suggested.mapTo(HashSet()) { it.url }
        return suggested + result.filterNot { it.url in seen }
    }

    private suspend fun fetchSuggestions(query: String, siteId: Int): List<Manga> {
        val url = urlBuilder()
            .addPathSegment("search")
            .addPathSegment("suggestion")
            .addQueryParameter("query", query)
            .build()
        val suggestions = webClient.httpGet(url).parseJson().optJSONArray("suggestions") ?: return emptyList()
        return (0 until suggestions.length()).mapNotNull { i ->
            val jo = suggestions.optJSONObject(i) ?: return@mapNotNull null
            val element = jo.optJSONObject("elementId") ?: return@mapNotNull null
            if (element.optString("type") != "MANGA" || element.optInt("siteId", -2) != siteId) return@mapNotNull null
            val relUrl = jo.optString("link").nullIfEmpty()?.takeIf { it.startsWith("/") } ?: return@mapNotNull null
            val rate = jo.optDouble("rate", Double.NaN)
            val names = jo.optJSONArray("names")
            Manga(
                id = generateUid(relUrl),
                url = relUrl,
                publicUrl = "https://$domain$relUrl",
                title = jo.optString("value").nullIfEmpty() ?: return@mapNotNull null,
                altTitles = if (names == null) emptySet() else (0 until names.length()).mapNotNullTo(LinkedHashSet()) {
                    names.optString(it).nullIfEmpty()
                },
                coverUrl = jo.optString("thumbnail").nullIfEmpty()?.replace("_p.", "."),
                rating = if (rate.isNaN()) RATING_UNKNOWN else (rate / 10.0).toFloat().coerceIn(0f, 1f),
                authors = setOfNotNull(jo.optString("additional").nullIfEmpty()),
                contentRating = if (isNsfwSource) ContentRating.ADULT else null,
                tags = emptySet(),
                state = null,
                source = source,
            )
        }
    }

    private fun parseCatalogManga(jo: JSONObject): Manga? {
        val linkName = jo.optJSONObject("elementId")?.optString("linkName")?.nullIfEmpty() ?: return null
        val relUrl = "/$linkName"
        val rate = jo.optJSONObject("rating")?.optDouble("rate", Double.NaN) ?: Double.NaN
        val elements = jo.optJSONArray("elements")
        val tags = LinkedHashSet<MangaTag>()
        if (elements != null) {
            for (i in 0 until elements.length()) {
                val el = elements.optJSONObject(i) ?: continue
                if (el.optString("typeName") != "genre") continue
                val name = el.optString("name").nullIfEmpty() ?: continue
                tags.add(MangaTag(title = name.toTitleCase(), key = el.get("id").toString(), source = source))
            }
        }
        return Manga(
            id = generateUid(relUrl),
            url = relUrl,
            publicUrl = "https://$domain$relUrl",
            title = jo.optString("name").nullIfEmpty() ?: linkName,
            altTitles = emptySet(),
            coverUrl = jo.optString("picUrl").nullIfEmpty(),
            rating = if (rate.isNaN()) RATING_UNKNOWN else (rate / 10.0).toFloat().coerceIn(0f, 1f),
            authors = emptySet(),
            contentRating = if (isNsfwSource || jo.optBoolean("mature")) ContentRating.ADULT else null,
            tags = tags,
            state = when (jo.optString("productionStatus")) {
                "PROGRESS" -> MangaState.ONGOING
                "FINISHED" -> MangaState.FINISHED
                "POSTPONED" -> MangaState.PAUSED
                "CANCELED" -> MangaState.ABANDONED
                "PLANNED" -> MangaState.UPCOMING
                else -> null
            },
            source = source,
        )
    }

    override suspend fun getList(offset: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        catalogInfo.get()?.let { return getCatalogList(offset, order, filter, it) }
        val domain = domain
        val root = if (filter.isEmpty()) {
            webClient.httpGet(
                "https://$domain/list?sortType=${
                    getSortKey(order)
                }&offset=${offset upBy PAGE_SIZE}",
            ).parseHtml().body().let { doc -> (doc.getElementById("mangaBox") ?: doc.getElementById("mangaResults")) }
        } else {
            advancedSearch(offset, order, filter).parseHtml()
        }
        checkNotNull(root) { "Root not found" }
        val tiles = root.selectFirst("div.tiles.row")
        if (tiles == null) {
            if (root.getElementsContainingOwnText(NOTHING_FOUND).isNotEmpty()) {
                return emptyList()
            }
            root.parseFailed("No tiles found")
        }
        return tiles.select("div.tile").mapNotNull(::parseManga)
    }

    override suspend fun getDetails(manga: Manga): Manga {
        val response = webClient.httpGet(manga.url.toAbsoluteUrl(domain))
        val doc = response.parseHtml()
        val root = doc.body().requireElementById("mangaBox")
        val dateFormat = SimpleDateFormat("dd.MM.yy", Locale.US)
        val coverImg = root.selectFirst("img.cr-hero-poster__img")
        val translations = if (config[splitTranslationsKey]) {
            root.selectFirst("div.translator-selection")
                ?.select(".translator-selection-item")
                ?.associate {
                    it.id().removePrefix("tr-").toLong() to it.selectFirst(".translator-selection-name")?.textOrNull()
                }
        } else {
            null
        }
        val newSource = source
        val chaptersList = root.getElementById("chapters-list")
        var isRestricted = false
        if (chaptersList == null && root.getElementsContainingOwnText(NO_CHAPTERS).isEmpty()) {
            if (root.getElementsContainingOwnText(COPYRIGHT_ALERT).isNotEmpty()) {
                isRestricted = true
            } else {
                root.parseFailed("No chapters found")
            }
        }
        val hashRegex = Regex("window.user_hash\\s*=\\s*\'([^\']+)\'")
        val userHash = doc.select("script").firstNotNullOfOrNull { it.html().findGroupValue(hashRegex) }
        val hasNsfwAlert = root.select(".alert-warning").any { it.ownText().contains(NSFW_ALERT) }
        return manga.copy(
            source = newSource,
            title = doc.metaValue("name") ?: manga.title,
            altTitles = root.select(".cr-hero-names__alt > span > span")
                .filterNot { it.hasClass("cr-hero-names__alt-separator") }
                .flatMapTo(linkedSetOf()) { element ->
                    element.text().split('/').mapNotNull { it.trim().nullIfEmpty() }
                } + manga.altTitles,
            publicUrl = response.request.url.toString(),
            description = (
                root.selectFirst("div.cr-description__content")
                    // newer layout: <div itemprop="description" data-expandable-content>
                    ?: doc.selectFirst("div[itemprop=description]")
                )?.html()?.nullIfEmpty(),
            largeCoverUrl = coverImg?.attrAsAbsoluteUrlOrNull("src"),
            coverUrl = manga.coverUrl
                ?: coverImg?.attrAsAbsoluteUrlOrNull("src"),
            tags = root.select("a[href*='/list/genre/']")
                .fold(manga.tags.toMutableSet()) { tags, a ->
                    val title = a.text().toTitleCase()
                    // List entries from the catalog API already carry these genres (keyed by element id).
                    if (tags.none { it.title.equals(title, ignoreCase = true) }) {
                        tags.add(
                            MangaTag(
                                title = title,
                                key = a.attr("href").removeSuffix('/').substringAfterLast('/'),
                                source = source,
                            ),
                        )
                    }
                    tags
                },
            state = if (isRestricted) {
                MangaState.RESTRICTED
            } else {
                manga.state
            },
            authors = manga.authors,
            contentRating = (if (hasNsfwAlert) ContentRating.SUGGESTIVE else ContentRating.SAFE)
                .coerceAtLeast(manga.contentRating ?: ContentRating.SAFE),
            chapters = chaptersList?.select("a.chapter-link")
                ?.flatMapChapters(reversed = true) { a ->
                    val tr = a.selectFirstParent("tr") ?: return@flatMapChapters emptyList()
                    val href = a.attrAsRelativeUrl("href")
                    val number = tr.attr("data-num").toFloatOrNull()?.div(10f) ?: 0f
                    val volume = tr.attr("data-vol").toIntOrNull() ?: 0
                    if (translations.isNullOrEmpty() || a.attr("data-translations").isEmpty()) {
                        var translators = ""
                        val translatorElement = a.attr("title")
                        if (translatorElement.isNotBlank()) {
                            translators = translatorElement.replace("(Переводчик),", "&").removeSuffix(" (Переводчик)")
                        }
                        listOf(
                            MangaChapter(
                                id = generateUid(href),
                                title = a.text().removePrefix(manga.title).trim().nullIfEmpty(),
                                number = number,
                                volume = volume,
                                url = href.withQueryParam("d", userHash),
                                uploadDate = dateFormat.parseSafe(tr.selectFirst("td.date")?.text()),
                                scanlator = translators,
                                source = newSource,
                                branch = null,
                            ),
                        )
                    } else {
                        val translationData = JSONArray(a.attr("data-translations"))
                        translationData.mapJSON { jo ->
                            val personId = jo.getLong("personId")
                            val link = href.withQueryParam("tran", personId.toString())
                            MangaChapter(
                                id = generateUid(link),
                                title = a.text().removePrefix(manga.title).trim(),
                                number = number,
                                volume = volume,
                                url = link.withQueryParam("d", userHash),
                                uploadDate = dateFormat.parseSafe(jo.getStringOrNull("dateCreated")),
                                scanlator = null,
                                source = newSource,
                                branch = translations[personId],
                            )
                        }
                    }
                }.orEmpty(),
        )
    }

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        if (chapter.source != source && chapter.source is MangaParserSource) { // handle redirects between websites
            return context.newParserInstance(chapter.source).getPages(chapter)
        }
        val url = chapter.url.toAbsoluteUrl(domain).toHttpUrl().newBuilder().setQueryParameter("mtr", "1").build()
        val doc = webClient.httpGet(url).parseHtml()
        val scripts = doc.select("script")
        for (script in scripts) {
            val data = script.html()
            var pos = data.indexOf("rm_h.readerDoInit(")
            if (pos != -1) {
                parsePagesV2(data, pos)?.let { return it }
            }
            pos = data.indexOf("rm_h.readerInit( 0,")
            if (pos != -1) {
                parsePagesV1(data, pos)?.let { return it }
            }
            pos = data.indexOf(".readerInit(")
            if (pos != -1) {
                parsePagesV3(data, pos).let { return it }
            }
        }
        doc.parseFailed("Pages list not found at ${chapter.url}")
    }

    override suspend fun getPageUrl(page: MangaPage): String {
        val parts = page.url.split('|')
        if (parts.size < 2) {
            return page.url
        }
        val path = parts.last()
        // fast path
        cachedPagesServer?.let { host ->
            val url = concatUrl("https://$host/", path)
            if (tryHead(url)) {
                return url
            } else {
                cachedPagesServer = null
            }
        }
        // slow path
        val candidates = HashSet<String>((parts.size - 1) * 2)
        for (i in 0 until parts.size - 1) {
            val server = parts[i].trim().ifEmpty { "https://$domain/" }
            candidates.add(concatUrl(server, path))
            candidates.add(concatUrl(server, path.substringBeforeLast('?')))
        }
        val resolvedUrl = channelFlow {
            for (url in candidates) {
                launch {
                    if (tryHead(url)) {
                        send(url)
                    }
                }
            }
        }.firstOrNull() ?: throw ParseException("No reachable page URL", page.url)
        cachedPagesServer = resolvedUrl.toHttpUrlOrNull()?.host
        return resolvedUrl
    }

    private suspend fun fetchAvailableTags(): Set<MangaTag> {
        val doc = webClient.httpGet("https://${domain}/list/genres/sort_name").parseHtml()
        val root = doc.body().getElementById("mangaBox")?.selectFirst("div.leftContent")?.selectFirst("table.table")
            ?: doc.parseFailed("Cannot find root")
        return root.select("a.element-link").mapToSet { a ->
            MangaTag(
                title = a.text().toTitleCase(),
                key = a.attr("href").substringAfterLast('/'),
                source = source,
            )
        }
    }

    override suspend fun getUsername(): String {
        val root = webClient.httpGet("https://grouple.co/").parseHtml().body()
        val element = root.selectFirst("img.user-avatar") ?: throw AuthRequiredException(source)
        val res = element.parent()?.text()
        return if (res.isNullOrEmpty()) {
            root.parseFailed("Cannot find username")
        } else res
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!request.header(HEADER_ACCEPT).isNullOrEmpty()) {
            return chain.proceed(request).checkIfAuthRequired()
        }
        val ext = request.url.pathSegments.lastOrNull()?.substringAfterLast('.', "")?.lowercase(Locale.ROOT)
        return if (ext == "jpg" || ext == "jpeg" || ext == "png" || ext == "webp") {
            chain.proceed(
                request.newBuilder().header(HEADER_ACCEPT, "image/webp,image/png;q=0.9,image/jpeg,*/*;q=0.8").build(),
            )
        } else {
            chain.proceed(request).checkIfAuthRequired()
        }
    }

    override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
        keys.add(splitTranslationsKey)
    }

    override suspend fun getRelatedManga(seed: Manga): List<Manga> {
        val doc = webClient.httpGet(seed.url.toAbsoluteUrl(domain)).parseHtml()
        val root = doc.body().requireElementById("mangaBox").select("h4").first { it.ownText() == RELATED_TITLE }
            .nextElementSibling() ?: doc.parseFailed("Cannot find root")
        return root.select("div.tile").mapNotNull(::parseManga)
    }

    private fun getSortKey(sortOrder: SortOrder) = when (sortOrder) {
        SortOrder.ALPHABETICAL -> "name"
        SortOrder.POPULARITY -> "rate"
        SortOrder.UPDATED -> "updated"
        SortOrder.ADDED,
        SortOrder.NEWEST,
            -> "created"

        SortOrder.RATING -> "votes"
        else -> "rate"
    }

    private suspend fun advancedSearch(offset: Int, order: SortOrder, filter: MangaListFilter): Response {
        val tagsMap = if (filter.tags.isNotEmpty() || filter.tagsExclude.isNotEmpty()) {
            tagsIndex.get()
        } else {
            null
        }
        val url = urlBuilder()
            .addPathSegment("search")
            .addPathSegment("advancedResults")
        url.addQueryParameter("q", filter.query)
        url.addQueryParameter("offset", offset.toString())
        filter.tags.forEach { tag ->
            val tagId = requireNotNull(requireNotNull(tagsMap)[tag.title.lowercase()]) { "Tag ${tag.title} not found" }
            url.addQueryParameter(tagId, "in")
        }
        filter.tagsExclude.forEach { tag ->
            val tagId = requireNotNull(requireNotNull(tagsMap)[tag.title.lowercase()]) { "Tag ${tag.title} not found" }
            url.addQueryParameter(tagId, "ex")
        }
        url.addQueryParameter(
            "years",
            buildString {
                append(filter.yearFrom.ifZero { YEAR_MIN })
                append(',')
                append(filter.yearTo.ifZero { YEAR_MAX })
            },
        )
        url.addQueryParameter(
            "sortType",
            when (order) {
                SortOrder.RATING -> "USER_RATING"
                SortOrder.ALPHABETICAL -> "NAME"
                SortOrder.ADDED -> "YEAR"
                SortOrder.POPULARITY -> "POPULARITY"
                SortOrder.NEWEST -> "DATE_CREATE"
                SortOrder.UPDATED -> "DATE_UPDATE"
                else -> "RATING"
            },
        )
        filter.states.forEach { state ->
            when (state) {
                MangaState.FINISHED -> "s_completed"
                MangaState.ABANDONED -> "s_abandoned_popular"
                MangaState.UPCOMING -> "s_wait_upload"
                else -> null
            }?.let {
                url.addQueryParameter(it, "in")
            }
        }

        return webClient.httpGet(url.build())
    }

    private suspend fun tryHead(url: String): Boolean = runCatchingCancellable {
        webClient.httpHead(url).use { response ->
            response.isSuccessful && !response.isPumpkin() && response.headersContentLength() >= MIN_IMAGE_SIZE
        }
    }.getOrDefault(false)

    private fun Response.isPumpkin(): Boolean = request.url.host == "upload.wikimedia.org"

    private fun parseManga(node: Element): Manga? {
        val imgDiv = node.selectFirst("div.img") ?: return null
        val descDiv = node.selectFirst("div.desc") ?: return null
        if (descDiv.selectFirst("i.fa-user") != null || descDiv.selectFirst("i.fa-external-link") != null) {
            return null // skip author
        }
        val href = imgDiv.selectFirst("a")?.attrAsAbsoluteUrlOrNull("href") ?: return null
        val title = descDiv.selectFirst("h3")?.selectFirst("a")?.text() ?: return null
        val tileInfo = descDiv.selectFirst("div.tile-info")
        val relUrl = href.toRelativeUrl(domain)
        if (relUrl.contains("://")) {
            return null
        }
        val author = tileInfo?.selectFirst("a.person-link")?.text()
        return Manga(
            id = generateUid(relUrl),
            url = relUrl,
            publicUrl = href,
            title = title,
            altTitles = setOfNotNull(descDiv.selectFirst("h5")?.textOrNull()),
            coverUrl = imgDiv.selectFirst("img.lazy")?.attrAsAbsoluteUrlOrNull("data-original")?.replace("_p.", "."),
            rating = node.selectFirst(".compact-rate")?.attr("title")?.toFloatOrNull()?.div(5f)
                ?: RATING_UNKNOWN,
            authors = setOfNotNull(author),
            contentRating = if (isNsfwSource) ContentRating.ADULT else null,
            tags = tileInfo?.select("a.element-link")?.mapToSet {
                MangaTag(
                    title = it.text().toTitleCase(),
                    key = it.attr("href").substringAfterLast('/'),
                    source = source,
                )
            }.orEmpty(),
            state = when {
                node.selectFirst("div.tags")?.selectFirst("span.mangaCompleted") != null -> MangaState.FINISHED

                else -> null
            },
            source = source,
        )
    }

    private fun parsePagesV1(data: String, pos: Int): List<MangaPage>? {
        val json = data.substring(pos).substringAfter('(').substringBefore('\n').substringBeforeLast(')')
        if (json.isEmpty()) {
            return null
        }
        val ja = JSONArray("[$json]")
        val pages = ja.getJSONArray(1)
        val servers = ja.getJSONArray(3).mapJSON { it.getString("path") }
        val serversStr = servers.joinToString("|")
        return (0 until pages.length()).map { i ->
            val page = pages.getJSONArray(i)
            val primaryServer = page.getString(0)
            val url = page.getString(2)
            val fullSrc = if ("$primaryServer|$serversStr|$url".contains("one-way.work")) {
                // domain that does not need a token
                "$primaryServer|$serversStr|${url}".substringBefore("?")
            } else {
                "$primaryServer|$serversStr|$url"
            }
            MangaPage(
                id = generateUid(url),
                url = fullSrc,
                preview = null,
                source = source,
            )
        }
    }

    private fun parsePagesV2(data: String, pos: Int): List<MangaPage>? {
        val json = data.substring(pos).substringAfter('(').substringBefore('\n').substringBeforeLast(')')
        if (json.isEmpty()) {
            return null
        }
        val ja = JSONArray("[$json]")
        val pages = ja.getJSONArray(0)
        val servers = ja.getJSONArray(2).mapJSON { it.getString("path") }
        val serversStr = servers.joinToString("|")
        return (0 until pages.length()).map { i ->
            val page = pages.getJSONArray(i)
            val primaryServer = page.getString(0)
            val url = page.getString(2)
            val fullSrc = if ("$primaryServer|$serversStr|$url".contains("one-way.work")) {
                // domain that does not need a token
                "$primaryServer|$serversStr|${url}".substringBefore("?")
            } else {
                "$primaryServer|$serversStr|$url"
            }
            MangaPage(
                id = generateUid(url),
                url = fullSrc,
                preview = null,
                source = source,
            )
        }
    }

    private fun parsePagesV3(data: String, pos: Int): List<MangaPage> {
        val json = JSONArray(
            data.substring(pos)
                .substringBetween("(", ")")
                .removePrefix("chapterInfo,")
                .substringBeforeLast(','),
        )
        return (0 until json.length()).map { i ->
            val ja = json.getJSONArray(i)
            val server = ja.getString(0).ifEmpty { "https://$domain" }
            val url = ja.getString(2)
            val fullUrl = concatUrl(server, url)
            MangaPage(
                id = generateUid(url),
                url = if (fullUrl.contains("one-way.work")) {
                    // domain that does not need a token
                    fullUrl.substringBefore("?")
                } else {
                    fullUrl
                },
                preview = null,
                source = source,
            )
        }
    }

    private suspend fun fetchTagsMap(): ScatterMap<String, String> {
        val url = "https://$domain/search/advanced"
        val properties =
            webClient.httpGet(url).parseHtml().body().selectFirst("form.search-form")?.select("div.form-group")
                ?.find { it.selectFirst("li.property") != null }
                ?.select("li.property")
                ?: throw ParseException("Genres filter element not found", url)
        val result = MutableScatterMap<String, String>(properties.size)
        properties.forEach { li ->
            val name = li.text().lowercase()
            val id = li.selectFirstOrThrow("input").id()
            result[name] = id
        }
        return result
    }

    private fun String.withQueryParam(name: String, value: String?): String {
        if (value == null) return this
        return toAbsoluteUrl(domain)
            .toHttpUrl()
            .newBuilder()
            .setQueryParameter(name, value)
            .build()
            .toString()
            .toRelativeUrl(domain)
    }

    @Throws(IOException::class)
    private fun Response.checkIfAuthRequired(): Response {
        val lastPathSegment = request.url.pathSegments.lastOrNull()
        if (lastPathSegment == "login") {
            closeQuietly()
            throw AuthRequiredException(source)
        }
        if (code == HttpURLConnection.HTTP_NOT_FOUND) {
            if (!hasAuthCookie()) {
                closeQuietly()
                throw AuthRequiredException(source)
            } else {
                return newBuilder().code(HttpURLConnection.HTTP_OK).build()
            }
        }
        return this
    }

    private fun hasAuthCookie() = context.cookieJar.getCookies(domain).any { it.name == "gwt" }
}
