package tsuki.site.vi

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import tsuki.MediaLoaderContext
import tsuki.MediaSourceParser
import tsuki.config.ConfigKey
import tsuki.core.PagedMediaParser
import tsuki.model.ContentType
import tsuki.model.Episode
import tsuki.model.MangaParserSource
import tsuki.model.Media
import tsuki.model.MediaListFilter
import tsuki.model.MediaListFilterCapabilities
import tsuki.model.MediaListFilterOptions
import tsuki.model.MediaPage
import tsuki.model.MediaSource
import tsuki.model.MediaState
import tsuki.model.MediaTag
import tsuki.model.RATING_UNKNOWN
import tsuki.model.SortOrder
import tsuki.model.VideoServer
import tsuki.model.VideoSource
import tsuki.network.UserAgents
import tsuki.site.vi.hhpanda.HHPandaResolver
import tsuki.util.attrOrNull
import tsuki.util.await
import tsuki.util.generateUid
import tsuki.util.src
import tsuki.util.toAbsoluteUrl
import tsuki.util.urlBuilder
import java.io.IOException
import java.util.EnumSet
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

/**
 * Parser for HHPanda (hhpanda.st), a Vietnamese donghua site.
 *
 * Listings and film pages are server-rendered WordPress/Halim pages. Watch
 * pages embed a streamfree.vip player; the playable HLS stream is resolved by
 * [HHPandaResolver] and served through a loopback proxy, so the page URL is
 * already an absolute local URL.
 */
@MediaSourceParser(name = "HHPANDA", title = "HHPanda", locale = "vi", type = ContentType.DONGHUA)
public class HHPandaParser(context: MediaLoaderContext) : PagedMediaParser(
	context = context,
	source = MangaParserSource.HHPANDA,
	pageSize = PAGE_SIZE,
) {

	override val configKeyDomain: ConfigKey.Domain
		get() = ConfigKey.Domain(DEFAULT_DOMAIN)

	override val userAgentKey: ConfigKey.UserAgent = ConfigKey.UserAgent(UserAgents.CHROME_WINDOWS)

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.NEWEST,
		SortOrder.POPULARITY,
		SortOrder.RELEVANCE,
	)

	override val defaultSortOrder: SortOrder = SortOrder.NEWEST

	override val filterCapabilities: MediaListFilterCapabilities
		get() = MediaListFilterCapabilities(
			isSearchSupported = true,
		)

	private val genresCache = AtomicReference<List<Pair<String, String>>?>(null)
	private val genresMutex = Mutex()

	// region list

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MediaListFilter): List<Media> {
		val url = buildListUrl(page, order, filter)
		val html = fetchPage(url) ?: return emptyList()
		val doc = Jsoup.parse(html, url.toString())
		return doc.select(".halim_box a.halim-thumb")
			.asSequence()
			.mapNotNull { parseCard(it, url) }
			.distinctBy { it.url }
			.toList()
	}

	private fun buildListUrl(page: Int, order: SortOrder, filter: MediaListFilter): HttpUrl {
		val query = filter.query?.trim().orEmpty()
		val tag = filter.tags.firstOrNull()?.key?.trim().orEmpty()
		val builder = urlBuilder()
		when {
			query.isNotEmpty() -> {
				if (page > 1) {
					builder.addPathSegment("page")
					builder.addPathSegment(page.toString())
				}
				builder.addQueryParameter("s", query)
			}

			tag.isNotEmpty() -> {
				builder.addPathSegment("the-loai")
				builder.addPathSegment(tag)
				if (page > 1) {
					builder.addPathSegment("page")
					builder.addPathSegment(page.toString())
				}
			}

			order.isPopularity() -> {
				builder.addPathSegment("most-viewed")
				if (page > 1) {
					builder.addPathSegment("page")
					builder.addPathSegment(page.toString())
				}
			}

			else -> {
				builder.addPathSegment("moi-cap-nhat")
				if (page > 1) {
					builder.addPathSegment("page")
					builder.addPathSegment(page.toString())
				}
			}
		}
		return builder.build()
	}

	private fun parseCard(link: Element, base: HttpUrl): Media? {
		val card = link.parent() ?: link
		val path = resolvePath(link.attrOrNull("href").orEmpty(), base) ?: return null
		val title = card.selectFirst("h2.entry-title")?.text()?.trim().orEmpty()
			.ifEmpty { link.attrOrNull("title").orEmpty() }
		if (title.isEmpty()) return null
		val altTitle = card.selectFirst("p.original_title")?.text()?.trim().orEmpty()
		val cover = (card.selectFirst("img.film-poster-img") ?: card.selectFirst("img"))
			?.let { image -> image.src() ?: image.attrOrNull("src") }
			?.let { normalizeUrl(it, base) }
		return Media(
			id = generateUid(source, path),
			title = title,
			altTitles = altTitle.takeIf { it.isNotEmpty() }?.let { setOf(it) } ?: emptySet(),
			url = path,
			publicUrl = path.toAbsoluteUrl(domain),
			rating = RATING_UNKNOWN,
			contentRating = null,
			coverUrl = cover,
			tags = emptySet(),
			state = null,
			authors = emptySet(),
			source = source,
		)
	}

	// endregion

	// region details

	override suspend fun getDetails(media: Media): Media {
		val path = resolvePath(media.url) ?: throw IllegalArgumentException("Unsupported media url: ${media.url}")
		val pageUrl = urlBuilder().build().resolve(path)
			?: throw IllegalArgumentException("Unsupported media url: ${media.url}")
		val html = fetchPage(pageUrl) ?: throw IOException("HHPanda page not found: ${media.url}")
		val doc = Jsoup.parse(html, pageUrl.toString())

		val title = doc.selectFirst("h1.movie_name")?.text()?.trim().orEmpty()
			.ifEmpty { media.title }
		val altTitle = doc.selectFirst("h2.org_title")?.text()?.trim().orEmpty()
		val altTitles = LinkedHashSet<String>()
		if (altTitle.isNotEmpty() && !altTitle.equals(title, ignoreCase = true)) altTitles.add(altTitle)
		altTitles.addAll(media.altTitles)

		val poster = (doc.selectFirst("div.head .first img") ?: doc.selectFirst(".head .first img"))
			?.let { image -> image.src() ?: image.attrOrNull("src") }
			?.let { normalizeUrl(it, pageUrl) }
			?: doc.selectFirst("meta[property=og:image]")?.attrOrNull("content")?.let { normalizeUrl(it, pageUrl) }
			?: media.coverUrl
		val ogImage = doc.selectFirst("meta[property=og:image]")
			?.attrOrNull("content")
			?.let { normalizeUrl(it, pageUrl) }
		val largeCover = ogImage?.takeIf { it != poster } ?: media.largeCoverUrl

		val description = doc.selectFirst("meta[name=description]")?.attrOrNull("content")?.trim().orEmpty()
			.ifEmpty { doc.selectFirst(".entry-content article")?.text()?.trim().orEmpty() }
			.ifEmpty { doc.selectFirst(".entry-content")?.text()?.trim().orEmpty() }
			.ifEmpty { media.description.orEmpty() }
			.takeIf { it.isNotEmpty() }

		val tags = doc.select(".list_cate a[href*='/the-loai/']")
			.mapNotNull { a ->
				val slug = extractGenreSlug(a.attrOrNull("href").orEmpty()) ?: return@mapNotNull null
				val name = a.text().trim().ifEmpty { slug }
				MediaTag(title = name, key = slug, source = source)
			}
			.toSet()

		val stateText = doc.selectFirst(".hh3d-info")?.text()?.lowercase(Locale.ROOT).orEmpty()
		val state = when {
			stateText.contains("sắp") -> MediaState.UPCOMING
			stateText.contains("hoàn thành") -> MediaState.FINISHED
			stateText.contains("tạm ngừng") || stateText.contains("paused") -> MediaState.PAUSED
			stateText.contains("đang chiếu") || stateText.contains("ongoing") -> MediaState.ONGOING
			stateText.contains("dừng") || stateText.contains("abandoned") -> MediaState.ABANDONED
			else -> null
		}

		val episodes = parseEpisodes(doc, pageUrl)

		return media.copy(
			title = title,
			altTitles = altTitles,
			coverUrl = poster,
			largeCoverUrl = largeCover,
			description = description,
			rating = parseRating(doc),
			tags = tags,
			state = state,
			episodes = episodes,
		)
	}

	private fun parseRating(doc: Document): Float {
		val payload = doc.selectFirst(".kk-star-ratings[data-payload]")
			?.attrOrNull("data-payload")
			?: return RATING_UNKNOWN
		val json = runCatching { JSONObject(payload) }.getOrNull() ?: return RATING_UNKNOWN
		val score = json.optString("score").trim().replace(',', '.').toFloatOrNull() ?: return RATING_UNKNOWN
		val best = json.optString("best").trim().replace(',', '.').toFloatOrNull() ?: 5f
		if (score <= 0f || best <= 0f) return RATING_UNKNOWN
		return (score / best).coerceIn(0f, 1f)
	}

	private fun parseEpisodes(doc: Document, base: HttpUrl): List<Episode> {
		val anchors = doc.select("a[data-sv][href*='/watch-']")
		val vietsub = anchors.filter { it.attrOrNull("data-sv") == "1" }
		val chosen = if (vietsub.isNotEmpty()) vietsub else anchors
		val byPath = LinkedHashMap<String, Episode>()
		for (anchor in chosen) {
			val path = resolvePath(anchor.attrOrNull("href").orEmpty(), base) ?: continue
			if (path in byPath) continue
			val dataEp = anchor.attrOrNull("data-ep").orEmpty()
			val titleAttr = anchor.attrOrNull("title").orEmpty()
			val text = anchor.text().trim()
			val number = parseEpisodeNumber(dataEp, titleAttr, text, path)
			val episodeTitle = titleAttr.ifEmpty { text }
				.ifEmpty { if (number > 0f) "Tập ${formatNumber(number)}" else path }
			byPath[path] = Episode(
				id = generateUid(source, path),
				title = episodeTitle,
				number = number,
				url = path,
				uploadDate = 0L,
				duration = null,
				source = source,
			)
		}
		return byPath.values.sortedWith(
			compareBy<Episode> { if (it.number > 0f) it.number else Float.MAX_VALUE }
				.thenBy { it.url },
		)
	}

	private fun parseEpisodeNumber(dataEp: String, titleAttr: String, text: String, path: String): Float {
		EP_DATA_REGEX.find(dataEp.trim())?.groupValues?.get(1)?.replace(',', '.')?.toFloatOrNull()?.let { return it }
		for (candidate in listOf(titleAttr, text)) {
			val trimmed = candidate.trim()
			if (trimmed.isEmpty()) continue
			EP_LABEL_REGEX.find(trimmed)?.groupValues?.get(1)?.replace(',', '.')?.toFloatOrNull()?.let { return it }
			trimmed.replace(',', '.').toFloatOrNull()?.let { return it }
		}
		EP_DATA_REGEX.find(path)?.groupValues?.get(1)?.replace(',', '.')?.toFloatOrNull()?.let { return it }
		return 0f
	}

	private fun formatNumber(number: Float): String =
		if (number == number.toLong().toFloat()) number.toLong().toString() else number.toString()

	// endregion

	// region video

	override suspend fun getVideoServers(episode: Episode): List<VideoServer> = listOf(
		VideoServer(id = SERVER_PRO, name = "1080P", default = true),
		VideoServer(id = SERVER_VIP4KV2, name = "4K", default = false),
	)

	override suspend fun getVideoSources(episode: Episode): List<VideoSource> =
		getVideoSources(episode, null)

	override suspend fun getVideoSources(episode: Episode, serverId: String?): List<VideoSource> = attempt {
		val server = normalizeServerId(serverId)
		val localUrl = resolveStream(episode, server) ?: return@attempt emptyList<VideoSource>()
		listOf(
			VideoSource(
				id = generateUid(source, "${episode.url}|$server"),
				url = localUrl,
				quality = if (server == SERVER_VIP4KV2) "2160p" else "1080p",
				format = "hls",
				thumbnail = null,
				source = source,
			),
		)
	}.orEmpty()

	private fun normalizeServerId(serverId: String?): String {
		val id = serverId?.trim().orEmpty()
		return if (id.equals(SERVER_VIP4KV2, ignoreCase = true)) SERVER_VIP4KV2 else SERVER_PRO
	}

	private suspend fun resolveStream(episode: Episode, server: String): String? {
		val watchUrl = resolveUrl(episode.url) ?: return null
		val page = fetchPage(watchUrl, referer = urlBuilder().build().toString()) ?: return null
		val doc = Jsoup.parse(page, watchUrl.toString())
		val anchor = findEpisodeAnchor(doc, watchUrl) ?: return null
		val postId = anchor.attrOrNull("data-post-id") ?: return null
		val chapter = anchor.attrOrNull("data-ep") ?: return null
		val sv = anchor.attrOrNull("data-sv") ?: "1"
		val iframeHtml = fetchPlayerIframe(postId, chapter, sv, server, watchUrl) ?: return null
		val embedUrl = extractEmbedUrl(iframeHtml) ?: return null
		return HHPandaResolver.resolve(
			embedUrl = embedUrl,
			client = context.httpClient,
			userAgent = config[userAgentKey],
			source = source,
		)
	}

	private fun findEpisodeAnchor(doc: Document, watchUrl: HttpUrl): Element? {
		doc.selectFirst(".halim-episode.active a[data-post-id]")?.let { return it }
		val path = watchUrl.encodedPath
		return doc.select("a[data-post-id][data-ep][data-sv]").firstOrNull { anchor ->
			val href = anchor.attrOrNull("href") ?: return@firstOrNull false
			val resolved = watchUrl.resolve(href.trim())?.encodedPath ?: return@firstOrNull false
			resolved == path
		}
	}

	private suspend fun fetchPlayerIframe(
		postId: String,
		chapter: String,
		sv: String,
		server: String,
		referer: HttpUrl,
	): String? {
		val url = urlBuilder()
			.addPathSegment("player")
			.addPathSegment("player.php")
			.addQueryParameter("action", "dox_ajax_player")
			.addQueryParameter("post_id", postId)
			.addQueryParameter("chapter_st", chapter)
			.addQueryParameter("sv", sv)
			.addQueryParameter("type", server)
			.build()
		val headers = Headers.Builder()
			.add("User-Agent", config[userAgentKey])
			.add("Accept", "*/*")
			.add("Accept-Language", ACCEPT_LANGUAGE)
			.add("X-Requested-With", "XMLHttpRequest")
			.add("Referer", referer.toString())
			.add("Origin", urlBuilder().build().toString().trimEnd('/'))
			.add("Sec-Fetch-Dest", "empty")
			.add("Sec-Fetch-Mode", "cors")
			.add("Sec-Fetch-Site", "same-origin")
		val request = Request.Builder()
			.url(url)
			.headers(headers.build())
			.tag(MediaSource::class.java, source)
			.build()
		return context.httpClient.newCall(request).await().use { response ->
			if (!response.isSuccessful) {
				throw IOException("HTTP ${response.code} when resolving HHPanda player")
			}
			response.body.string()
		}
	}

	private fun extractEmbedUrl(html: String): String? {
		val doc = Jsoup.parse(html)
		val raw = doc.selectFirst("iframe[src]")?.attrOrNull("src")
			?: IFRAME_SRC_REGEX.find(html)?.groupValues?.get(1)?.trim()
			?: return null
		val absolute = if (raw.startsWith("//")) "https:$raw" else raw
		return absolute.takeIf { it.startsWith("https://streamfree.vip/", ignoreCase = true) }
	}

	override suspend fun getVideoUrl(page: VideoSource): String = page.url

	override suspend fun getPages(episode: Episode): List<MediaPage> = getPages(episode, null)

	override suspend fun getPages(episode: Episode, serverId: String?): List<MediaPage> =
		getVideoSources(episode, serverId).map { video ->
			MediaPage(
				id = video.id,
				url = video.url,
				preview = video.thumbnail,
				source = source,
				subtitles = video.subtitles,
			)
		}

	override suspend fun getPageUrl(page: MediaPage): String = page.url

	// endregion

	// region filters

	override suspend fun getFilterOptions(): MediaListFilterOptions {
		val tags = loadGenres()
			.map { (title, slug) -> MediaTag(title = title, key = slug, source = source) }
			.toSet()
		return MediaListFilterOptions(availableTags = tags)
	}

	private suspend fun loadGenres(): List<Pair<String, String>> {
		genresCache.get()?.let { return it }
		return genresMutex.withLock {
			genresCache.get()?.let { return@withLock it }
			val genres = attempt {
				val homeUrl = urlBuilder().build()
				val html = fetchPage(homeUrl) ?: return@attempt emptyList<Pair<String, String>>()
				parseGenres(Jsoup.parse(html, homeUrl.toString()))
			}.orEmpty().ifEmpty { DEFAULT_GENRES }
			if (genres.isNotEmpty()) {
				genresCache.set(genres)
			}
			genres
		}
	}

	private fun parseGenres(doc: Document): List<Pair<String, String>> {
		val result = LinkedHashMap<String, String>()
		for (a in doc.select("a[href*='/the-loai/']")) {
			val slug = extractGenreSlug(a.attrOrNull("href").orEmpty()) ?: continue
			val title = a.text().trim()
			if (title.isNotEmpty() && slug !in result) {
				result[slug] = title
			}
		}
		return result.map { (slug, title) -> title to slug }
	}

	private fun extractGenreSlug(href: String): String? =
		GENRE_SLUG_REGEX.find(href)?.groupValues?.get(1)?.takeIf { it.isNotEmpty() }

	// endregion

	// region network helpers

	private suspend fun fetchPage(
		url: HttpUrl,
		referer: String? = null,
	): String? {
		val headers = Headers.Builder()
			.add("User-Agent", config[userAgentKey])
			.add("Accept", ACCEPT_HTML)
			.add("Accept-Language", ACCEPT_LANGUAGE)
			.add("Upgrade-Insecure-Requests", "1")
			.add("Sec-Fetch-Dest", "document")
			.add("Sec-Fetch-Mode", "navigate")
			.add("Sec-Fetch-Site", if (referer == null) "none" else "same-origin")
			.add("Sec-Fetch-User", "?1")
		if (referer != null) {
			headers.add("Referer", referer)
		}
		val request = Request.Builder()
			.url(url)
			.headers(headers.build())
			.tag(MediaSource::class.java, source)
			.build()
		return context.httpClient.newCall(request).await().use { response ->
			if (response.code == 404 || response.code == 410) return@use null
			if (!response.isSuccessful) {
				throw IOException("HTTP ${response.code} when fetching $url")
			}
			response.body.string()
		}
	}

	private fun resolveUrl(input: String): HttpUrl? {
		val trimmed = input.trim()
		if (trimmed.isEmpty()) return null
		return urlBuilder().build().resolve(trimmed) ?: trimmed.toHttpUrlOrNull()
	}

	private fun resolvePath(href: String, base: HttpUrl = urlBuilder().build()): String? {
		val trimmed = href.trim()
		if (trimmed.isEmpty()) return null
		val resolved = base.resolve(trimmed) ?: return null
		val host = resolved.host.lowercase(Locale.ROOT)
		val site = domain.lowercase(Locale.ROOT)
		if (host != site && !host.endsWith(".$site")) return null
		return resolved.encodedPath.takeIf { it.length > 1 }
	}

	private fun normalizeUrl(raw: String, base: HttpUrl = urlBuilder().build()): String? {
		val trimmed = raw.trim()
		if (trimmed.isEmpty() || trimmed.startsWith("data:", ignoreCase = true)) return null
		return base.resolve(trimmed)?.toString()
	}

	private suspend fun <T> attempt(block: suspend () -> T): T? = try {
		block()
	} catch (e: CancellationException) {
		throw e
	} catch (e: Exception) {
		if (isCaptchaRequired(e)) throw e
		null
	}

	/**
	 * The host app's network interceptor throws CloudFlareProtectedException for a
	 * Cloudflare challenge. Propagate it so the app can open its WebView and let the
	 * user solve the captcha instead of silently returning an empty source list.
	 */
	private fun isCaptchaRequired(error: Throwable): Boolean {
		var current: Throwable? = error
		var depth = 0
		while (current != null && depth < 8) {
			val name = current.javaClass.name
			if (name.endsWith(".CloudFlareProtectedException") ||
				(current is IOException && current.message == "Protected by CloudFlare")
			) {
				return true
			}
			current = current.cause
			depth++
		}
		return false
	}

	// endregion

	private fun SortOrder.isPopularity(): Boolean = when (this) {
		SortOrder.POPULARITY,
		SortOrder.POPULARITY_ASC,
		SortOrder.POPULARITY_HOUR,
		SortOrder.POPULARITY_TODAY,
		SortOrder.POPULARITY_WEEK,
		SortOrder.POPULARITY_MONTH,
		SortOrder.POPULARITY_YEAR,
		-> true

		else -> false
	}

	private companion object {
		const val PAGE_SIZE = 20
		const val DEFAULT_DOMAIN = "hhpanda.st"
		const val SERVER_PRO = "pro"
		const val SERVER_VIP4KV2 = "vip4kv2"
		const val ACCEPT_LANGUAGE = "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7"
		const val ACCEPT_HTML = "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8"

		val EP_DATA_REGEX = Regex("tap-(\\d+(?:[.,]\\d+)?)", RegexOption.IGNORE_CASE)
		val EP_LABEL_REGEX = Regex("(?:tập|tap|ep|episode)\\s*(\\d+(?:[.,]\\d+)?)", RegexOption.IGNORE_CASE)
		val GENRE_SLUG_REGEX = Regex("/the-loai/([^/?#]+)")
		val IFRAME_SRC_REGEX = Regex("src=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)

		val DEFAULT_GENRES: List<Pair<String, String>> = listOf(
			"Tu Tiên" to "tu-tien",
			"Kiếm Hiệp" to "kiem-hiep",
			"Cổ Trang" to "co-trang",
			"Huyền Huyễn" to "huyen-huyen",
			"Khoa Huyễn" to "khoa-huyen",
			"Kỳ Ảo" to "ky-ao",
			"Huyền Nghi" to "huyen-nghi",
			"Cạnh Kỹ" to "canh-ky",
			"Dã Sử" to "da-su",
			"Đô Thị" to "do-thi",
			"Đồng Nhân" to "dong-nhan",
		)
	}
}
