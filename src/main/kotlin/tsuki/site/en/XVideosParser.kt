package tsuki.site.en

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okio.IOException
import org.jsoup.HttpStatusException
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import tsuki.MediaLoaderContext
import tsuki.MediaSourceParser
import tsuki.config.ConfigKey
import tsuki.core.PagedMediaParser
import tsuki.model.ContentRating
import tsuki.model.ContentType
import tsuki.model.Episode
import tsuki.model.MangaParserSource
import tsuki.model.Media
import tsuki.model.MediaListFilter
import tsuki.model.MediaListFilterCapabilities
import tsuki.model.MediaListFilterOptions
import tsuki.exception.NotFoundException
import tsuki.model.MediaPage
import tsuki.model.MediaTag
import tsuki.model.RATING_UNKNOWN
import tsuki.model.SortOrder
import tsuki.model.VideoSource
import tsuki.network.OkHttpWebClient
import tsuki.network.WebClient
import tsuki.util.attrOrNull
import tsuki.util.generateUid
import tsuki.util.parseRaw
import tsuki.util.toAbsoluteUrl
import tsuki.util.urlBuilder
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Parser for XVideos (xvideos.com).
 *
 * The site is server-rendered. Listing pages (new, best, categories, tags and
 * search) expose videos as `.thumb-block` cards. Video pages carry the
 * playable MP4/HLS URLs in `html5player.setVideoUrl*()` calls and metadata in
 * JSON-LD, OpenGraph tags and the page header.
 */
@MediaSourceParser(name = "XVIDEOS", title = "XVideos", locale = "en", type = ContentType.ADULT_MOVIE)
public class XVideosParser(context: MediaLoaderContext) : PagedMediaParser(
	context = context,
	source = MangaParserSource.XVIDEOS,
	pageSize = PAGE_SIZE,
) {

	private val domainPresets = ConfigKey.Domain(*DOMAIN_CANDIDATES)

	override val configKeyDomain: ConfigKey.Domain
		get() = domainPresets

	override val userAgentKey: ConfigKey.UserAgent = ConfigKey.UserAgent(DESKTOP_USER_AGENT)

	/**
	 * Own HTTP client for this source.
	 *
	 * The app-level interceptors can fail while fetching from xvideos.com and
	 * surface as "Error in interceptor: null". Reuse the app's DNS (Google DoH),
	 * proxy, TLS, cache and cookie settings without those interceptors.
	 */
	override val webClient: WebClient = OkHttpWebClient(createHttpClient(), source)

	private fun createHttpClient(): OkHttpClient = context.httpClient.let { app ->
		OkHttpClient.Builder().apply {
			dns(app.dns)
			proxy(app.proxy)
			proxySelector(app.proxySelector)
			proxyAuthenticator(app.proxyAuthenticator)
			socketFactory(app.socketFactory)
			app.x509TrustManager?.let { sslSocketFactory(app.sslSocketFactory, it) }
			hostnameVerifier(app.hostnameVerifier)
			certificatePinner(app.certificatePinner)
			connectionPool(app.connectionPool)
			cache(app.cache)
			cookieJar(app.cookieJar)
			connectTimeout(app.connectTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
			readTimeout(app.readTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
			writeTimeout(app.writeTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
			callTimeout(app.callTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
			followRedirects(app.followRedirects)
			followSslRedirects(app.followSslRedirects)
			retryOnConnectionFailure(app.retryOnConnectionFailure)
			protocols(listOf(Protocol.HTTP_1_1))
		}.build()
	}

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
			isMultipleTagsSupported = false,
			isTagsExclusionSupported = false,
			isSearchSupported = true,
			isSearchWithFiltersSupported = false,
			isAuthorSearchSupported = true,
		)

	private val categoriesCache = AtomicReference<List<Pair<String, String>>?>(null)
	private val categoriesMutex = Mutex()
	private val activeDomain = AtomicReference<String?>(null)
	private val failedDomains = ConcurrentHashMap.newKeySet<String>()

	private fun currentDomain(): String = activeDomain.get() ?: domain

	private fun domainCandidates(): List<String> {
		val preferred = currentDomain()
		val result = LinkedHashSet<String>()
		result.add(preferred)
		result.addAll(DOMAIN_CANDIDATES)
		return result.toList()
	}

	// region list

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MediaListFilter): List<Media> {
		val url = buildListUrl(page, order, filter)
		val doc = fetchDocument(url)
		return doc.select(".thumb-block")
			.asSequence()
			.mapNotNull { parseListCard(it) }
			.distinctBy { it.url }
			.toList()
	}

	private fun buildListUrl(page: Int, order: SortOrder, filter: MediaListFilter): HttpUrl {
		val query = filter.query?.trim().orEmpty()
		val tag = filter.tags.firstOrNull()
		val author = filter.author?.trim().orEmpty()
		return when {
			query.isNotEmpty() -> buildSearchUrl(query, page, order)
			tag != null -> buildTaxonomyUrl(tag, page, order)
			author.isNotEmpty() -> buildSearchUrl(author, page, order)
			else -> buildBrowseUrl(page, order)
		}
	}

	private fun buildBrowseUrl(page: Int, order: SortOrder): HttpUrl {
		val path = when (order) {
			SortOrder.POPULARITY,
			SortOrder.POPULARITY_ASC,
			SortOrder.POPULARITY_HOUR,
			SortOrder.POPULARITY_TODAY,
			SortOrder.POPULARITY_WEEK,
			SortOrder.POPULARITY_MONTH,
			SortOrder.POPULARITY_YEAR,
			-> buildBestPath(page)

			else -> if (page > 1) "/new/$page" else "/new/1"
		}
		return urlBuilder().encodedPath(path).build()
	}

	private fun buildBestPath(page: Int): String {
		val period = SimpleDateFormat("yyyy-MM", Locale.US).format(System.currentTimeMillis())
		return if (page > 1) "/best/$period/${page - 1}" else "/best/$period"
	}

	private fun buildSearchUrl(query: String, page: Int, order: SortOrder): HttpUrl {
		val builder = urlBuilder()
		if (page > 1) {
			builder.addQueryParameter("p", (page - 1).toString())
		}
		return builder
			.addQueryParameter("k", query)
			.addQueryParameter("sort", order.toSearchSort())
			.addQueryParameter("durf", "allduration")
			.addQueryParameter("datef", "all")
			.addQueryParameter("quality", "all")
			.build()
	}

	private fun buildTaxonomyUrl(tag: MediaTag, page: Int, order: SortOrder): HttpUrl {
		val key = tag.key
		val path = if (key.startsWith(CATEGORY_PREFIX)) {
			val slug = key.removePrefix(CATEGORY_PREFIX)
			val sortSegment = order.toCategorySort()?.let { "/s:$it" }.orEmpty()
			val suffix = if (page > 1) "/${page - 1}" else ""
			"/c$sortSegment/$slug$suffix"
		} else {
			val suffix = if (page > 1) "/${page - 1}" else ""
			"/tags/$key$suffix"
		}
		return urlBuilder().encodedPath(path).build()
	}

	private fun parseListCard(card: Element): Media? {
		val link = card.selectFirst(".thumb a[href*='/video']")
			?: card.selectFirst("a[href*='/video']")
			?: return null
		val href = link.attrOrNull("href") ?: return null
		val path = normalizeVideoPath(href) ?: return null
		val titleLink = card.selectFirst(".thumb-under .title a")
			?: card.selectFirst("p.title a")
			?: link
		val title = titleLink.attrOrNull("title")?.trim().orEmpty()
			.ifEmpty { titleLink.text().replace(DURATION_SPAN_REGEX, "").trim() }
			.ifEmpty { link.attrOrNull("title")?.trim().orEmpty() }
		if (title.isEmpty()) return null
		val img = link.selectFirst("img")
		val cover = img?.let { it.attrOrNull("data-src") ?: it.attrOrNull("src") ?: it.attrOrNull("data-mzl") }
			?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
			?.toAbsoluteUrl(currentDomain())
		val authorLink = card.selectFirst(".metadata a[href]")
		val authorName = authorLink?.selectFirst(".name")?.text()?.trim().orEmpty()
			.ifEmpty { authorLink?.text()?.trim().orEmpty() }
		return Media(
			id = generateUid(source, path),
			title = title,
			altTitles = emptySet(),
			url = path,
			publicUrl = path.toAbsoluteUrl(currentDomain()),
			rating = RATING_UNKNOWN,
			contentRating = ContentRating.ADULT,
			coverUrl = cover,
			tags = emptySet(),
			state = null,
			authors = if (authorName.isEmpty()) emptySet() else setOf(authorName),
			source = source,
		)
	}

	// endregion

	// region details

	override suspend fun getDetails(media: Media): Media {
		val path = normalizeVideoPath(media.url)
			?: throw IllegalArgumentException("Unsupported media url: ${media.url}")
		val videoUrl = path.toAbsoluteUrl(currentDomain())
		val html = fetchText(videoUrl.toHttpUrl())
		val doc = Jsoup.parse(html, videoUrl)
		val jsonLd = findVideoJsonLd(doc)
		val title = doc.selectFirst("h2.page-title")?.clone()?.also { heading ->
			heading.select(".duration, .video-hd-mark").remove()
		}?.text()?.trim().orEmpty()
			.ifEmpty { metaContent(doc, "og:title")?.trim().orEmpty() }
			.ifEmpty { jsonLd?.optString("name")?.trim().orEmpty() }
			.ifEmpty { media.title }
		val description = jsonLd?.optString("description")?.trim()
			?.takeIf { it.isNotEmpty() && it != title }
			?: metaContent(doc, "description")?.trim()
				?.takeIf { it.isNotEmpty() }
		val cover = metaContent(doc, "og:image")?.toAbsoluteUrl(currentDomain())
			?: firstJsonLdThumbnail(jsonLd)?.toAbsoluteUrl(currentDomain())
			?: doc.selectFirst("html5player")?.attrOrNull("poster")?.toAbsoluteUrl(currentDomain())
		val uploadDate = parseIsoDate(jsonLd?.optString("uploadDate"))
		val duration = parseIsoDuration(jsonLd?.optString("duration"))
			?: metaContent(doc, "og:duration")?.trim()?.toIntOrNull()
		val rating = parseDetailsRating(doc)
		val tags = parseTags(doc)
		val authors = parseAuthors(doc)
		val episode = Episode(
			id = generateUid(source, path),
			title = null,
			number = 1f,
			url = path,
			uploadDate = uploadDate,
			duration = duration,
			source = source,
		)
		return media.copy(
			title = title,
			description = description ?: media.description,
			contentRating = ContentRating.ADULT,
			rating = if (rating != RATING_UNKNOWN) rating else media.rating,
			coverUrl = cover ?: media.coverUrl,
			largeCoverUrl = cover ?: media.largeCoverUrl,
			tags = tags.ifEmpty { media.tags },
			authors = authors.ifEmpty { media.authors },
			episodes = listOf(episode),
		)
	}

	private fun parseDetailsRating(doc: Document): Float {
		val text = doc.selectFirst(".vote-action-good .rating-good-perc")?.text()
			?: doc.selectFirst(".rating-good-perc")?.text()
			?: doc.selectFirst("[class*=rating-good-perc]")?.text()
			?: return RATING_UNKNOWN
		val match = PERCENT_REGEX.find(text) ?: return RATING_UNKNOWN
		val value = match.groupValues[1].replace(',', '.').toFloatOrNull() ?: return RATING_UNKNOWN
		return (value / 100f).coerceIn(0f, 1f)
	}

	private fun parseTags(doc: Document): Set<MediaTag> {
		val result = LinkedHashMap<String, MediaTag>()
		val links = doc.select(".video-tags-list a.is-keyword[href*='/tags/']")
			.ifEmpty { doc.select("a.is-keyword[href*='/tags/']") }
		for (a in links) {
			val key = extractSlug(a.attrOrNull("href").orEmpty(), "tags") ?: continue
			val title = a.text().trim()
			if (title.isNotEmpty() && key !in result) {
				result[key] = MediaTag(title = title, key = key, source = source)
			}
		}
		return result.values.toSet()
	}

	private fun parseAuthors(doc: Document): Set<String> {
		val result = LinkedHashSet<String>()
		for (a in doc.select("li.model a[href*='/models/']")) {
			val name = a.selectFirst(".name")?.text()?.trim().orEmpty().ifEmpty { a.text().trim() }
			if (name.isNotEmpty()) result.add(name)
		}
		if (result.isEmpty()) {
			for (a in doc.select("li.main-uploader a")) {
				val name = a.selectFirst(".name")?.text()?.trim().orEmpty().ifEmpty { a.text().trim() }
				if (name.isNotEmpty()) result.add(name)
			}
		}
		return result
	}

	private fun findVideoJsonLd(doc: Document): JSONObject? {
		for (script in doc.select("script[type=application/ld+json]")) {
			val raw = script.data().ifBlank { script.html() }
			val json = runCatching { JSONObject(raw) }.getOrNull() ?: continue
			findVideoObject(json)?.let { return it }
		}
		return null
	}

	private fun findVideoObject(json: JSONObject): JSONObject? {
		val type = json.opt("@type")
		if (type == "VideoObject" || (type is JSONArray && (0 until type.length()).any { type.optString(it) == "VideoObject" })) {
			return json
		}
		for (key in listOf("@graph", "itemListElement", "mainEntity")) {
			val nested = json.opt(key) ?: continue
			when (nested) {
				is JSONObject -> findVideoObject(nested)?.let { return it }
				is JSONArray -> for (i in 0 until nested.length()) {
					val item = nested.optJSONObject(i) ?: continue
					findVideoObject(item)?.let { return it }
				}
			}
		}
		return null
	}

	private fun firstJsonLdThumbnail(jsonLd: JSONObject?): String? {
		val value = jsonLd?.opt("thumbnailUrl") ?: return null
		return when (value) {
			is String -> value.takeIf { it.isNotBlank() }
			is JSONArray -> (0 until value.length()).mapNotNull { value.optString(it).takeIf(String::isNotBlank) }.firstOrNull()
			else -> null
		}
	}

	private fun metaContent(doc: Document, property: String): String? =
		doc.selectFirst("meta[property='$property']")?.attrOrNull("content")
			?: doc.selectFirst("meta[name='$property']")?.attrOrNull("content")

	// endregion

	// region video

	override suspend fun getVideoSources(episode: Episode): List<VideoSource> {
		val path = normalizeVideoPath(episode.url) ?: return emptyList()
		val videoUrl = path.toAbsoluteUrl(currentDomain())
		val html = fetchText(videoUrl.toHttpUrl())
		val doc = Jsoup.parse(html, videoUrl)
		val thumbnail = extractFirst(html, THUMB_URL_PATTERNS)
			?: metaContent(doc, "og:image")
		val hdMark = doc.selectFirst(".video-hd-mark")?.text()?.trim()?.takeIf { it.isNotEmpty() }
		val highUrl = extractFirst(html, HIGH_URL_PATTERNS)
			?: findVideoJsonLd(doc)?.optString("contentUrl")?.takeIf { it.startsWith("http") }
		val lowUrl = extractFirst(html, LOW_URL_PATTERNS)
		val hlsUrl = extractFirst(html, HLS_URL_PATTERNS)?.let { if (it.startsWith("//")) "https:$it" else it }

		val sources = LinkedHashMap<String, VideoSource>()
		if (!highUrl.isNullOrBlank()) {
			val quality = hdMark ?: DEFAULT_HIGH_QUALITY
			sources[highUrl] = VideoSource(
				id = generateUid(source, highUrl),
				url = highUrl,
				quality = quality,
				format = FORMAT_MP4,
				thumbnail = thumbnail,
				source = source,
			)
		}
		if (!lowUrl.isNullOrBlank() && lowUrl != highUrl) {
			sources[lowUrl] = VideoSource(
				id = generateUid(source, lowUrl),
				url = lowUrl,
				quality = DEFAULT_LOW_QUALITY,
				format = FORMAT_MP4,
				thumbnail = thumbnail,
				source = source,
			)
		}
		if (!hlsUrl.isNullOrBlank() && hlsUrl !in sources) {
			sources[hlsUrl] = VideoSource(
				id = generateUid(source, hlsUrl),
				url = hlsUrl,
				quality = HLS_QUALITY,
				format = FORMAT_HLS,
				thumbnail = thumbnail,
				source = source,
			)
		}
		return sources.values.sortedByDescending { qualityRank(it) }
	}

	override suspend fun getVideoUrl(page: VideoSource): String = page.url.toAbsoluteUrl(currentDomain())

	/**
	 * The Usanami player resolves playable streams through [getPages] /
	 * [getPageUrl] rather than [getVideoSources] directly, so expose every
	 * [VideoSource] as a page.
	 */
	override suspend fun getPages(episode: Episode): List<MediaPage> {
		return getVideoSources(episode).map { video ->
			MediaPage(
				id = video.id,
				url = video.url,
				preview = video.thumbnail,
				source = source,
				subtitles = video.subtitles,
			)
		}
	}

	override suspend fun getPageUrl(page: MediaPage): String = page.url.toAbsoluteUrl(currentDomain())

	private fun extractFirst(html: String, patterns: List<Regex>): String? {
		for (pattern in patterns) {
			val match = pattern.find(html) ?: continue
			val value = match.groupValues.getOrNull(1)?.trim().orEmpty()
			if (value.isNotEmpty()) return value
		}
		return null
	}

	private fun qualityRank(source: VideoSource): Int {
		val number = source.quality.removeSuffix("p").removeSuffix("P").toIntOrNull()
		if (number != null) return number + 1000
		return when (source.format) {
			FORMAT_HLS -> 500
			else -> 0
		}
	}

	// endregion

	// region filters

	override suspend fun getFilterOptions(): MediaListFilterOptions {
		val tags = loadCategories()
			.map { (title, key) -> MediaTag(title = title, key = key, source = source) }
			.toSet()
		return MediaListFilterOptions(availableTags = tags)
	}

	private suspend fun loadCategories(): List<Pair<String, String>> {
		categoriesCache.get()?.let { return it }
		return categoriesMutex.withLock {
			categoriesCache.get()?.let { return@withLock it }
			val categories = runCatching { fetchCategories() }.getOrNull().orEmpty()
			if (categories.isNotEmpty()) {
				categoriesCache.set(categories)
			}
			categories
		}
	}

	private suspend fun fetchCategories(): List<Pair<String, String>> {
		val doc = fetchDocument(urlBuilder().addPathSegment("").build())
		val result = LinkedHashMap<String, String>()
		for (a in doc.select("a[href*='/c/']")) {
			val slug = extractSlug(a.attrOrNull("href").orEmpty(), "c") ?: continue
			val title = a.text().trim()
			if (title.isEmpty()) continue
			val key = CATEGORY_PREFIX + slug
			if (key !in result) result[key] = title
		}
		return result.map { (key, title) -> title to key }
	}

	// endregion

	// region network helpers

	private fun requestHeaders(referer: String? = null): Headers {
		val builder = Headers.Builder()
			.add("User-Agent", config[userAgentKey])
			.add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
			.add("Accept-Language", "en-US,en;q=0.9")
			.add("Upgrade-Insecure-Requests", "1")
			.add("Sec-Fetch-Dest", "document")
			.add("Sec-Fetch-Mode", "navigate")
			.add("Sec-Fetch-Site", if (referer == null) "none" else "same-origin")
		if (referer != null) {
			builder.set("Referer", referer)
			builder.set("Accept", "*/*")
		}
		return builder.build()
	}

	/**
	 * Try official WGCZ mirrors when the configured domain is blocked at the
	 * connection level (typical for Vietnamese ISPs, where Google DoH alone
	 * cannot prevent a TLS/SNI reset). Server errors are retried once per host
	 * and all failures are reported with host and status.
	 */
	private suspend fun fetchText(url: HttpUrl, referer: String? = null): String {
		val failures = LinkedHashMap<String, String>()
		for (candidate in domainCandidates()) {
			if (candidate in failedDomains) continue
			val target = url.newBuilder().host(candidate).build()
			val headers = requestHeaders(referer)
			var attempt = 0
			while (attempt < 2) {
				try {
					val result = webClient.httpGet(target, headers).parseRaw()
					activeDomain.set(candidate)
					failedDomains.clear()
					return result
				} catch (e: Exception) {
					if (e is NotFoundException || (e is HttpStatusException && e.statusCode < 500)) throw e
					if (e is CancellationException) throw e
					failures[candidate] = when (e) {
						is HttpStatusException -> "HTTP ${e.statusCode}"
						else -> e.message?.substringBefore('\n') ?: e.javaClass.simpleName
					}
					failedDomains.add(candidate)
					val serverError = e is HttpStatusException && e.statusCode >= 500
					if (!serverError || attempt == 1) break
					attempt++
					delay(300L)
				}
			}
		}
		failedDomains.clear()
		throw IOException("XVideos unreachable: " + failures.entries.joinToString(", ") { (host, reason) -> "$host=$reason" })
	}

	private suspend fun fetchDocument(url: HttpUrl): Document {
		val html = fetchText(url)
		return Jsoup.parse(html, url.toString())
	}

	// endregion

	private companion object {
		val DOMAIN_CANDIDATES = arrayOf(
			"www.xvideos.com",
			"www.xvideos2.com",
			"www.xvideos3.com",
			"www.xvideos.es",
		)
		const val PAGE_SIZE = 27
		const val FORMAT_MP4 = "mp4"
		const val FORMAT_HLS = "hls"
		const val DEFAULT_HIGH_QUALITY = "HD"
		const val DEFAULT_LOW_QUALITY = "SD"
		const val HLS_QUALITY = "HLS"
		const val CATEGORY_PREFIX = "cat:"
		const val DESKTOP_USER_AGENT =
			"Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

		val DURATION_SPAN_REGEX = Regex("\\d+\\s*(?:min|h|s)\\b.*", RegexOption.IGNORE_CASE)
		val PERCENT_REGEX = Regex("([0-9]+(?:[.,][0-9]+)?)\\s*%")
		val ISO_DURATION_REGEX = Regex("PT(?:(\\d+)H)?(?:(\\d+)M)?(?:(\\d+)S)?")
		val NON_ALNUM_REGEX = Regex("[^a-z0-9]+")
		val VIDEO_PATH_REGEX = Regex("^/video(?:\\.[^/?#]+|\\d+)(?:/[^?#]*)?/?$")

		val HIGH_URL_PATTERNS = listOf(
			Regex("html5player\\.setVideoUrlHigh\\(['\"]([^'\"]+)['\"]\\)", RegexOption.IGNORE_CASE),
			Regex("\"videoUrlHigh\"\\s*:\\s*\"([^\"]+)\"", RegexOption.IGNORE_CASE),
		)
		val LOW_URL_PATTERNS = listOf(
			Regex("html5player\\.setVideoUrlLow\\(['\"]([^'\"]+)['\"]\\)", RegexOption.IGNORE_CASE),
			Regex("\"videoUrlLow\"\\s*:\\s*\"([^\"]+)\"", RegexOption.IGNORE_CASE),
		)
		val HLS_URL_PATTERNS = listOf(
			Regex("html5player\\.setVideoHLS\\(['\"]([^'\"]+)['\"]\\)", RegexOption.IGNORE_CASE),
			Regex("\"videoHLS\"\\s*:\\s*\"([^\"]+)\"", RegexOption.IGNORE_CASE),
		)
		val THUMB_URL_PATTERNS = listOf(
			Regex("html5player\\.setThumbUrl\\(['\"]([^'\"]+)['\"]\\)", RegexOption.IGNORE_CASE),
			Regex("\"thumbUrl\"\\s*:\\s*\"([^\"]+)\"", RegexOption.IGNORE_CASE),
		)

		fun normalizeVideoPath(url: String): String? {
			val rawPath = when {
				url.startsWith("/") -> url.substringBefore('?').substringBefore('#')
				else -> url.toHttpUrlOrNull()?.encodedPath ?: return null
			}
			val index = rawPath.indexOf("/video")
			if (index < 0) return null
			val path = rawPath.substring(index)
			if (!VIDEO_PATH_REGEX.matches(path)) return null
			return path
		}

		fun extractSlug(href: String, section: String): String? {
			val marker = "/$section/"
			val index = href.indexOf(marker)
			if (index < 0) return null
			return href.substring(index + marker.length)
				.substringBefore('?')
				.substringBefore('#')
				.trim('/')
				.takeIf { it.isNotEmpty() }
		}

		fun parseIsoDate(value: String?): Long {
			if (value.isNullOrBlank()) return 0L
			for (pattern in listOf(
				"yyyy-MM-dd'T'HH:mm:ssXXX",
				"yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
				"yyyy-MM-dd'T'HH:mm:ss'Z'",
				"yyyy-MM-dd",
			)) {
				val format = SimpleDateFormat(pattern, Locale.US)
				if (!pattern.contains('X')) {
					format.timeZone = TimeZone.getTimeZone("UTC")
				}
				val parsed = runCatching { format.parse(value) }.getOrNull()
				if (parsed != null) return parsed.time
			}
			return 0L
		}

		fun parseIsoDuration(value: String?): Int? {
			if (value.isNullOrBlank()) return null
			val match = ISO_DURATION_REGEX.matchEntire(value.trim()) ?: return null
			val hours = match.groupValues[1].toIntOrNull() ?: 0
			val minutes = match.groupValues[2].toIntOrNull() ?: 0
			val seconds = match.groupValues[3].toIntOrNull() ?: 0
			val total = hours * 3600 + minutes * 60 + seconds
			return total.takeIf { it > 0 }
		}

		fun SortOrder.toSearchSort(): String = when (this) {
			SortOrder.NEWEST,
			SortOrder.NEWEST_ASC,
			SortOrder.UPDATED,
			SortOrder.UPDATED_ASC,
			-> "uploaddate"

			SortOrder.POPULARITY,
			SortOrder.POPULARITY_ASC,
			SortOrder.POPULARITY_HOUR,
			SortOrder.POPULARITY_TODAY,
			SortOrder.POPULARITY_WEEK,
			SortOrder.POPULARITY_MONTH,
			SortOrder.POPULARITY_YEAR,
			-> "views"

			SortOrder.RATING,
			SortOrder.RATING_ASC,
			-> "rating"

			SortOrder.ALPHABETICAL,
			SortOrder.ALPHABETICAL_DESC,
			-> "relevance"

			else -> "relevance"
		}

		fun SortOrder.toCategorySort(): String? = when (this) {
			SortOrder.NEWEST,
			SortOrder.NEWEST_ASC,
			SortOrder.UPDATED,
			SortOrder.UPDATED_ASC,
			-> "uploaddate"

			SortOrder.POPULARITY,
			SortOrder.POPULARITY_ASC,
			SortOrder.POPULARITY_HOUR,
			SortOrder.POPULARITY_TODAY,
			SortOrder.POPULARITY_WEEK,
			SortOrder.POPULARITY_MONTH,
			SortOrder.POPULARITY_YEAR,
			-> "views"

			SortOrder.RATING,
			SortOrder.RATING_ASC,
			-> "rating"

			else -> null
		}
	}
}
