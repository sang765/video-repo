package tsuki.site.en

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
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
import tsuki.model.MediaPage
import tsuki.model.MediaTag
import tsuki.model.RATING_UNKNOWN
import tsuki.model.SortOrder
import tsuki.model.VideoSource
import tsuki.util.attrOrNull
import tsuki.util.generateUid
import tsuki.util.parseRaw
import tsuki.util.toAbsoluteUrl
import tsuki.util.urlBuilder
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicReference

/**
 * Parser for Rule34Videos (rule34video.com).
 *
 * The site is a server-rendered KVS installation. Video pages expose the
 * playable MP4 qualities in a `flashvars` block, with JSON-LD carrying the
 * title, description, thumbnail and upload date. List/search/tag/category/model
 * pages are plain HTML and paginate by appending the page number to the path.
 */
@MediaSourceParser(name = "RULE34VIDEOS", title = "Rule34Videos", locale = "en", type = ContentType.HENTAI)
public class Rule34VideosParser(context: MediaLoaderContext) : PagedMediaParser(
	context = context,
	source = MangaParserSource.RULE34VIDEOS,
	pageSize = PAGE_SIZE,
) {

	override val configKeyDomain: ConfigKey.Domain
		get() = ConfigKey.Domain("rule34video.com")

	override val userAgentKey: ConfigKey.UserAgent = ConfigKey.UserAgent(MOBILE_USER_AGENT)

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.NEWEST,
		SortOrder.POPULARITY,
		SortOrder.RATING,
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

	private val tagsCache = AtomicReference<List<Pair<String, String>>?>(null)
	private val tagsMutex = Mutex()

	// region list

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MediaListFilter): List<Media> {
		val url = buildListUrl(page, order, filter)
		val doc = fetchDocument(url)
		return doc.select("div.item.thumb")
			.asSequence()
			.mapNotNull { parseListCard(it) }
			.distinctBy { it.url }
			.toList()
	}

	private fun buildListUrl(page: Int, order: SortOrder, filter: MediaListFilter): HttpUrl {
		val query = filter.query?.trim().orEmpty()
		val tag = filter.tags.firstOrNull()
		val author = filter.author?.trim().orEmpty()
		val path = when {
			query.isNotEmpty() -> buildSearchPath(query, page)
			tag != null -> buildTagPath(tag, page)
			author.isNotEmpty() -> buildModelPath(author, page)
			else -> if (page > 1) "/latest-updates/$page/" else "/latest-updates/"
		}
		return urlBuilder()
			.encodedPath(path)
			.addQueryParameter("sort_by", order.toSiteSort())
			.build()
	}

	private fun buildSearchPath(query: String, page: Int): String {
		val encoded = URLEncoder.encode(query, "UTF-8").replace("%20", "+")
		return if (page > 1) "/search/$encoded/$page/" else "/search/$encoded/"
	}

	private fun buildTagPath(tag: MediaTag, page: Int): String {
		val key = tag.key
		return if (key.startsWith(CATEGORY_PREFIX)) {
			val slug = key.removePrefix(CATEGORY_PREFIX)
			if (page > 1) "/categories/$slug/$page/" else "/categories/$slug/"
		} else {
			if (page > 1) "/tags/$key/$page/" else "/tags/$key/"
		}
	}

	private fun buildModelPath(author: String, page: Int): String {
		val slug = slugify(author).ifEmpty {
			URLEncoder.encode(author, "UTF-8").replace("%20", "+")
		}
		return if (page > 1) "/models/$slug/$page/" else "/models/$slug/"
	}

	private fun parseListCard(card: Element): Media? {
		val link = card.selectFirst("a.th") ?: card.selectFirst("a[href*=\"/video/\"]") ?: return null
		val href = link.attrOrNull("href") ?: return null
		val path = normalizeVideoPath(href) ?: return null
		val title = card.selectFirst(".thumb_title")?.text()?.trim().orEmpty()
			.ifEmpty { link.attrOrNull("title")?.trim().orEmpty() }
		if (title.isEmpty()) return null
		val cover = card.selectFirst("img")?.let { img ->
			img.attrOrNull("data-rd-src")
				?: img.attrOrNull("data-rd-jpg")
				?: img.attrOrNull("src")
		}
			?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
			?.toAbsoluteUrl(domain)
		val rating = parseRatingPercent(card.selectFirst(".rating")?.text())
		return Media(
			id = generateUid(source, path),
			title = title,
			altTitles = emptySet(),
			url = path,
			publicUrl = path.toAbsoluteUrl(domain),
			rating = rating,
			contentRating = ContentRating.ADULT,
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
		val path = normalizeVideoPath(media.url)
			?: throw IllegalArgumentException("Unsupported media url: ${media.url}")
		val videoUrl = path.toAbsoluteUrl(domain)
		val html = fetchText(videoUrl.toHttpUrl())
		val doc = Jsoup.parse(html, videoUrl)
		val jsonLd = findVideoJsonLd(doc)
		val title = doc.selectFirst("h1.title_video")?.text()?.trim().orEmpty()
			.ifEmpty { jsonLd?.optString("name")?.trim().orEmpty() }
			.ifEmpty { media.title }
		val description = doc.selectFirst(".vp-desc")?.text()?.trim()
			?.takeIf { it.isNotEmpty() }
			?: jsonLd?.optString("description")
				?.takeIf { it.isNotBlank() }
				?.let { Jsoup.parse(it).text().trim().takeIf(String::isNotEmpty) }
		val cover = jsonLd?.optString("thumbnailUrl")
			?.takeIf { it.isNotBlank() }
			?.toAbsoluteUrl(domain)
			?: doc.selectFirst("meta[property=og:image]")
				?.attrOrNull("content")
				?.toAbsoluteUrl(domain)
		val uploadDate = parseIsoDate(jsonLd?.optString("uploadDate"))
		val duration = parseIsoDuration(jsonLd?.optString("duration"))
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
		val aria = doc.selectFirst(".rating-container .rate-like")?.attrOrNull("aria-label")
		val voters = doc.selectFirst(".rating-container .voters")?.text()
		val direct = doc.selectFirst(".rating-container")?.attrOrNull("data-rating")
		return sequenceOf(aria, voters, direct)
			.map { parseRatingPercent(it) }
			.firstOrNull { it != RATING_UNKNOWN }
			?: RATING_UNKNOWN
	}

	private fun parseTags(doc: Document): Set<MediaTag> {
		val result = LinkedHashMap<String, MediaTag>()
		for (a in doc.select("a.tag_item[href*=\"/tags/\"]")) {
			val key = extractSlug(a.attrOrNull("href").orEmpty(), "tags") ?: continue
			val title = a.text().trim()
			if (title.isNotEmpty() && key !in result) {
				result[key] = MediaTag(title = title, key = key, source = source)
			}
		}
		for (a in doc.select(".js-video-suggestion-wrap[data-suggest-type=category] a.btn_link[href*=\"/categories/\"]")) {
			val slug = extractSlug(a.attrOrNull("href").orEmpty(), "categories") ?: continue
			val key = CATEGORY_PREFIX + slug
			val title = a.selectFirst("span")?.text()?.trim().orEmpty().ifEmpty { a.text().trim() }
			if (title.isNotEmpty() && key !in result) {
				result[key] = MediaTag(title = title, key = key, source = source)
			}
		}
		return result.values.toSet()
	}

	private fun parseAuthors(doc: Document): Set<String> {
		val result = LinkedHashSet<String>()
		for (a in doc.select(".js-video-suggestion-wrap[data-suggest-type=model] a.btn_link[href*=\"/models/\"]")) {
			val name = a.selectFirst(".name")?.text()?.trim().orEmpty().ifEmpty { a.text().trim() }
			if (name.isNotEmpty()) result.add(name)
		}
		return result
	}

	private fun findVideoJsonLd(doc: Document): JSONObject? {
		for (script in doc.select("script[type=application/ld+json]")) {
			val raw = script.data().ifBlank { script.html() }
			val json = runCatching { JSONObject(raw) }.getOrNull() ?: continue
			if (json.optString("@type") == "VideoObject") return json
			val graph = json.optJSONArray("@graph") ?: continue
			for (i in 0 until graph.length()) {
				val item = graph.optJSONObject(i) ?: continue
				if (item.optString("@type") == "VideoObject") return item
			}
		}
		return null
	}

	// endregion

	// region video

	override suspend fun getVideoSources(episode: Episode): List<VideoSource> {
		val path = normalizeVideoPath(episode.url) ?: return emptyList()
		val videoUrl = path.toAbsoluteUrl(domain)
		val html = fetchText(videoUrl.toHttpUrl())
		val doc = Jsoup.parse(html, videoUrl)
		val thumbnail = doc.selectFirst("meta[property=og:image]")?.attrOrNull("content")?.toAbsoluteUrl(domain)
			?: findVideoJsonLd(doc)?.optString("thumbnailUrl")?.takeIf { it.isNotBlank() }?.toAbsoluteUrl(domain)
		val vars = parseFlashvars(html)
		val byUrl = LinkedHashMap<String, String>()
		for ((key, value) in vars) {
			if (!VIDEO_URL_KEY_REGEX.matches(key)) continue
			val url = unescapeJsString(value).trim().replace("\\/", "/")
			if (!url.startsWith("http://") && !url.startsWith("https://")) continue
			val quality = vars[key + "_text"]?.trim()?.takeIf { it.isNotEmpty() }
				?: parseQualityFromUrl(url)
			byUrl[url] = quality
		}
		if (byUrl.isEmpty()) {
			findVideoJsonLd(doc)?.optString("contentUrl")
				?.trim()
				?.takeIf { it.startsWith("http") }
				?.let { byUrl[it] = DEFAULT_QUALITY }
		}
		return byUrl.entries
			.map { (url, quality) ->
				VideoSource(
					id = generateUid(source, url),
					url = url,
					quality = quality,
					format = FORMAT_MP4,
					thumbnail = thumbnail,
					source = source,
				)
			}
			.sortedByDescending { qualityRank(it.quality) }
	}

	private fun parseFlashvars(html: String): Map<String, String> {
		val start = html.indexOf("var flashvars")
		if (start < 0) return emptyMap()
		val open = html.indexOf('{', start)
		if (open < 0) return emptyMap()
		val end = html.indexOf("};", open)
		if (end < 0) return emptyMap()
		val block = html.substring(open, end)
		val result = LinkedHashMap<String, String>()
		for (match in FLASHVAR_PAIR_REGEX.findAll(block)) {
			val key = match.groupValues[1]
			val value = match.groupValues[2].ifEmpty { match.groupValues[3] }
			result[key] = value
		}
		return result
	}

	private fun unescapeJsString(value: String): String {
		if ('\\' !in value) return value
		return runCatching { JSONArray("[\"${value.replace("\"", "\\\"")}\"]").getString(0) }.getOrDefault(value)
	}

	private fun parseQualityFromUrl(url: String): String {
		QUALITY_FILENAME_REGEX.find(url.substringBefore('?'))?.let { return "${it.groupValues[1]}p" }
		return DEFAULT_QUALITY
	}

	private fun qualityRank(quality: String): Int =
		quality.removeSuffix("p").removeSuffix("P").toIntOrNull() ?: 0

	override suspend fun getVideoUrl(page: VideoSource): String = page.url.toAbsoluteUrl(domain)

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

	override suspend fun getPageUrl(page: MediaPage): String = page.url.toAbsoluteUrl(domain)

	// endregion

	// region filters

	override suspend fun getFilterOptions(): MediaListFilterOptions {
		val tags = loadTags()
			.map { (title, key) -> MediaTag(title = title, key = key, source = source) }
			.toSet()
		return MediaListFilterOptions(availableTags = tags)
	}

	private suspend fun loadTags(): List<Pair<String, String>> {
		tagsCache.get()?.let { return it }
		return tagsMutex.withLock {
			tagsCache.get()?.let { return@withLock it }
			val tags = runCatching { fetchPopularTags() }.getOrNull().orEmpty()
			if (tags.isNotEmpty()) {
				tagsCache.set(tags)
			}
			tags
		}
	}

	private suspend fun fetchPopularTags(): List<Pair<String, String>> {
		val doc = fetchDocument(urlBuilder().addPathSegment("tags").build())
		val result = LinkedHashMap<String, String>()
		for (row in doc.select("article.twt-row")) {
			val link = row.selectFirst("a.twt-row__n") ?: continue
			val href = link.attrOrNull("href") ?: continue
			val title = link.text().trim()
			if (title.isEmpty()) continue
			val key = when {
				href.contains("/categories/") -> CATEGORY_PREFIX + (extractSlug(href, "categories") ?: continue)
				href.contains("/tags/") -> extractSlug(href, "tags") ?: continue
				else -> continue
			}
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
			.add("Accept-Language", "en-US,en;q=0.9,vi;q=0.8")
		if (referer != null) {
			builder.set("Referer", referer)
			builder.set("Accept", "*/*")
		}
		return builder.build()
	}

	private suspend fun fetchText(url: HttpUrl, referer: String? = null): String {
		return webClient.httpGet(url, requestHeaders(referer)).parseRaw()
	}

	private suspend fun fetchDocument(url: HttpUrl): Document {
		val html = fetchText(url)
		return Jsoup.parse(html, url.toString())
	}

	// endregion

	private companion object {
		const val PAGE_SIZE = 24
		const val FORMAT_MP4 = "mp4"
		const val DEFAULT_QUALITY = "360p"
		const val CATEGORY_PREFIX = "cat:"
		const val MOBILE_USER_AGENT =
			"Mozilla/5.0 (Linux; Android 12; Pixel 6) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

		val VIDEO_URL_KEY_REGEX = Regex("^video(?:_alt)?_url\\d*$")
		val FLASHVAR_PAIR_REGEX = Regex(
			"([A-Za-z_][A-Za-z0-9_]*)\\s*:\\s*(?:'((?:[^'\\\\]|\\\\.)*)'|\"((?:[^\"\\\\]|\\\\.)*)\")",
		)
		val QUALITY_FILENAME_REGEX = Regex("(\\d{3,4})p\\.mp4", RegexOption.IGNORE_CASE)
		val PERCENT_REGEX = Regex("(\\d{1,3})\\s*%")
		val ISO_DURATION_REGEX = Regex("PT(?:(\\d+)H)?(?:(\\d+)M)?(?:(\\d+)S)?")
		val NON_ALNUM_REGEX = Regex("[^a-z0-9]+")

		fun normalizeVideoPath(url: String): String? {
			val rawPath = when {
				url.startsWith("/") -> url.substringBefore('?').substringBefore('#')
				else -> url.toHttpUrlOrNull()?.encodedPath ?: return null
			}
			val index = rawPath.indexOf("/video/")
			if (index < 0) return null
			val path = rawPath.substring(index).let { if (it.endsWith("/")) it else "$it/" }
			if (!VIDEO_PATH_REGEX.matches(path)) return null
			return path
		}

		val VIDEO_PATH_REGEX = Regex("^/video/\\d+/(?:[^/]+/)?$")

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

		fun slugify(value: String): String =
			value.trim().lowercase(Locale.ROOT).replace(NON_ALNUM_REGEX, "-").trim('-')

		fun parseRatingPercent(text: String?): Float {
			if (text.isNullOrBlank()) return RATING_UNKNOWN
			val raw = PERCENT_REGEX.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: return RATING_UNKNOWN
			return (raw / 100f).coerceIn(0f, 1f)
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

		fun SortOrder.toSiteSort(): String = when (this) {
			SortOrder.POPULARITY,
			SortOrder.POPULARITY_ASC,
			SortOrder.POPULARITY_HOUR,
			SortOrder.POPULARITY_TODAY,
			SortOrder.POPULARITY_WEEK,
			SortOrder.POPULARITY_MONTH,
			SortOrder.POPULARITY_YEAR,
			-> "video_viewed"

			SortOrder.RATING,
			SortOrder.RATING_ASC,
			-> "rating"

			else -> "post_date"
		}
	}
}
