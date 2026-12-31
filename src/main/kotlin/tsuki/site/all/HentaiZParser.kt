package tsuki.site.all

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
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
import tsuki.model.YEAR_UNKNOWN
import tsuki.util.attrOrNull
import tsuki.util.generateUid
import tsuki.util.parseRaw
import tsuki.util.toAbsoluteUrl
import tsuki.util.urlBuilder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Parser for HentaiZ (hentaiz.taxi and mirrors).
 *
 * The site is a SvelteKit application: list pages are server-rendered,
 * while the episode list of a series and the embed fallback are served by
 * SvelteKit remote functions under /_app/remote/1edhnia/.
 */
@MediaSourceParser(name = "HENTAIZ", title = "HentaiZ", locale = "vi", type = ContentType.HENTAI)
public class HentaiZParser(context: MediaLoaderContext) : PagedMediaParser(
	context = context,
	source = MangaParserSource.HENTAIZ,
	pageSize = PAGE_SIZE,
) {

	override val configKeyDomain: ConfigKey.Domain
		get() = ConfigKey.Domain(
			"hentaiz.taxi",
			"hentaiz2.com",
			"hentaivs.cam",
			"hentaiz.mov",
			"hentaiz.to",
		)

	override val userAgentKey: ConfigKey.UserAgent = ConfigKey.UserAgent(MOBILE_USER_AGENT)

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.NEWEST,
		SortOrder.POPULARITY,
		SortOrder.ALPHABETICAL,
		SortOrder.ALPHABETICAL_DESC,
	)

	override val defaultSortOrder: SortOrder = SortOrder.NEWEST

	override val filterCapabilities: MediaListFilterCapabilities
		get() = MediaListFilterCapabilities(
			isMultipleTagsSupported = true,
			isTagsExclusionSupported = true,
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
			isYearSupported = true,
			isAuthorSearchSupported = true,
		)

	private val genresCache = AtomicReference<List<Pair<String, String>>?>(null)
	private val genresMutex = Mutex()

	// region list

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MediaListFilter): List<Media> {
		val url = buildBrowseUrl(page, order, filter)
		val doc = fetchDocument(url)
		return doc.select("a[href*=\"watch/\"]")
			.asSequence()
			.filter { it.selectFirst("h3") != null }
			.mapNotNull { parseListCard(it) }
			.distinctBy { it.url }
			.toList()
	}

	private fun buildBrowseUrl(page: Int, order: SortOrder, filter: MediaListFilter): HttpUrl {
		return urlBuilder()
			.addPathSegment("browse")
			.addQueryParameter("sort", order.toSiteSort())
			.addQueryParameter("page", page.toString())
			.apply {
				val query = filter.query?.trim().orEmpty()
				if (query.isNotEmpty()) {
					addQueryParameter("q", query)
				}
				if (filter.tags.isNotEmpty()) {
					addQueryParameter("genres", filter.tags.joinToString(",") { it.key })
				}
				if (filter.tagsExclude.isNotEmpty()) {
					addQueryParameter("excludeGenres", filter.tagsExclude.joinToString(",") { it.key })
				}
				val author = filter.author?.trim().orEmpty()
				if (author.isNotEmpty()) {
					addQueryParameter("studios", author.lowercase(Locale.ROOT).replace(WHITESPACE_REGEX, "-"))
				}
				if (filter.year != YEAR_UNKNOWN) {
					addQueryParameter("year", filter.year.toString())
				}
			}
			.build()
	}

	private fun parseListCard(card: Element): Media? {
		val href = card.attrOrNull("href") ?: return null
		val slug = extractSlug(href, "watch") ?: return null
		val path = "/watch/$slug"
		val title = card.selectFirst("h3")?.text()?.trim().orEmpty().ifEmpty {
			card.attr("aria-label").removePrefix("Xem").trim()
		}
		if (title.isEmpty()) return null
		val cover = card.selectFirst("img")?.let { it.attrOrNull("src") ?: it.attrOrNull("data-src") }
		val authors = card.selectFirst("p")?.text()
			?.split(',')
			?.map { it.trim() }
			?.filter { it.isNotEmpty() }
			?.toSet()
			.orEmpty()
		return Media(
			id = generateUid(source, path),
			title = title,
			altTitles = emptySet(),
			url = path,
			publicUrl = path.toAbsoluteUrl(domain),
			rating = RATING_UNKNOWN,
			contentRating = ContentRating.ADULT,
			coverUrl = cover?.toAbsoluteUrl(domain),
			tags = emptySet(),
			state = null,
			authors = authors,
			source = source,
		)
	}

	// endregion

	// region details

	override suspend fun getDetails(media: Media): Media {
		val slug = extractSlug(media.url, "watch")
			?: throw IllegalArgumentException("Unsupported media url: ${media.url}")
		val path = "/watch/$slug"
		val watchUrl = path.toAbsoluteUrl(domain)
		val html = fetchText(watchUrl.toHttpUrl())
		val doc = Jsoup.parse(html, watchUrl)
		val video = findVideoJsonLd(doc)
		val h1 = doc.selectFirst("h1")?.text()?.trim().orEmpty()
		val parsedTitle = parseSeriesTitle(h1)
			.ifEmpty { parseSeriesTitle(video?.optString("name").orEmpty()) }
		val title = parsedTitle.ifEmpty { media.title.ifBlank { h1 } }
		val uploadDate = parseIsoDate(video?.optString("uploadDate"))
		val duration = parseIsoDuration(video?.optString("duration"))
		val thumbnail = video?.optString("thumbnailUrl")
			?.takeIf { it.isNotBlank() }
			?.toAbsoluteUrl(domain)
			?: doc.selectFirst("meta[property=og:image]")
				?.attrOrNull("content")
				?.toAbsoluteUrl(domain)
		val description = video?.optString("description")
			?.takeIf { it.isNotBlank() }
			?.let { htmlText -> Jsoup.parse(htmlText).text().trim().takeIf(String::isNotEmpty) }
		val tags = parseTags(doc)
		val authors = parseAuthors(doc)
		val altTitles = parseAlternativeTitles(html)
		val currentNumber = parseEpisodeNumber(h1)
			?: parseEpisodeNumber(video?.optString("name").orEmpty())
			?: 0f
		val episodes = buildEpisodes(
			slug = slug,
			path = path,
			currentNumber = currentNumber,
			uploadDate = uploadDate,
			duration = duration,
			referer = watchUrl,
		)
		return media.copy(
			title = title,
			altTitles = altTitles.ifEmpty { media.altTitles },
			description = description ?: media.description,
			contentRating = ContentRating.ADULT,
			coverUrl = thumbnail ?: media.coverUrl,
			largeCoverUrl = thumbnail ?: media.largeCoverUrl,
			tags = tags.ifEmpty { media.tags },
			authors = authors.ifEmpty { media.authors },
			episodes = episodes,
		)
	}

	private suspend fun buildEpisodes(
		slug: String,
		path: String,
		currentNumber: Float,
		uploadDate: Long,
		duration: Int?,
		referer: String,
	): List<Episode> {
		val remote = runCatching { fetchSeriesEpisodes(slug, referer) }.getOrNull().orEmpty()
		if (remote.isEmpty()) {
			return listOf(createEpisode(path, currentNumber, uploadDate, duration))
		}
		val result = remote
			.sortedBy { it.number }
			.map { ep ->
				val epPath = "/watch/${ep.slug}"
				val isCurrent = ep.slug == slug || epPath == path
				createEpisode(
					path = epPath,
					number = ep.number.toFloat().takeIf { ep.number > 0 }
						?: currentNumber.takeIf { isCurrent }
						?: 0f,
					uploadDate = if (isCurrent) uploadDate else 0L,
					duration = if (isCurrent) duration else ep.duration,
				)
			}
			.toMutableList()
		if (result.none { it.url == path }) {
			result.add(createEpisode(path, currentNumber, uploadDate, duration))
			result.sortBy { it.number }
		}
		return result
	}

	private fun createEpisode(path: String, number: Float, uploadDate: Long, duration: Int?): Episode {
		val n = number.toInt()
		return Episode(
			id = generateUid(source, path),
			title = if (n > 0) "Tập $n" else null,
			number = number,
			url = path,
			uploadDate = uploadDate,
			duration = duration,
			source = source,
		)
	}

	private fun parseTags(doc: Document): Set<MediaTag> {
		val result = LinkedHashMap<String, MediaTag>()
		for (a in doc.select("a[href*=\"/genres/\"]")) {
			val key = extractSlug(a.attr("href"), "genres") ?: continue
			val title = a.text().trim()
			if (title.isEmpty() || key in result) continue
			result[key] = MediaTag(title = title, key = key, source = source)
		}
		return result.values.toSet()
	}

	private fun parseAuthors(doc: Document): Set<String> {
		val result = LinkedHashMap<String, String>()
		for (a in doc.select("a[href*=\"/studios/\"]")) {
			val key = extractSlug(a.attr("href"), "studios") ?: continue
			val name = a.text().trim().trimEnd(',').trim()
			if (name.isNotEmpty() && key !in result) {
				result[key] = name
			}
		}
		return result.values.toSet()
	}

	private fun findVideoJsonLd(doc: Document): JSONObject? {
		for (script in doc.select("script[type=application/ld+json]")) {
			val raw = script.data().ifBlank { script.html() }
			val json = runCatching { JSONObject(raw) }.getOrNull() ?: continue
			val type = json.optString("@type")
			if (type == "VideoObject") return json
			val graph = json.optJSONArray("@graph") ?: continue
			for (i in 0 until graph.length()) {
				val item = graph.optJSONObject(i) ?: continue
				if (item.optString("@type") == "VideoObject") return item
			}
		}
		return null
	}

	private fun parseAlternativeTitles(html: String): Set<String> {
		val markerIndex = html.indexOf("alternativeTitles:")
		if (markerIndex < 0) return emptySet()
		val start = html.indexOf('[', markerIndex)
		if (start < 0) return emptySet()
		val end = html.indexOf(']', start)
		if (end < 0 || end - start > MAX_ALT_TITLES_LENGTH) return emptySet()
		val array = runCatching { JSONArray(html.substring(start, end + 1)) }.getOrNull() ?: return emptySet()
		val result = LinkedHashSet<String>()
		for (i in 0 until array.length()) {
			val value = array.optString(i).trim()
			if (value.isNotEmpty()) result.add(value)
		}
		return result
	}

	// endregion

	// region series remote

	private suspend fun fetchSeriesEpisodes(slug: String, referer: String): List<SeriesEpisode> {
		val payloadJson = "[[\"__skrao\",1],{\"currentSlug\":2},${JSONObject.quote(slug)}]"
		val payload = encodeBase64Url(payloadJson.toByteArray(Charsets.UTF_8))
		val url = urlBuilder()
			.addPathSegments("_app/remote/$REMOTE_SERIES_FUNCTION/getSeriesEpisodes")
			.addQueryParameter("payload", payload)
			.build()
		val raw = fetchText(url, referer = referer)
		val response = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyList()
		if (response.optString("type") != "result") return emptyList()
		val decoded = decodeDevalue(response.optString("data")) as? Map<*, *> ?: return emptyList()
		val episodes = decoded["episodes"] as? List<*> ?: return emptyList()
		return episodes.mapNotNull { item ->
			val map = item as? Map<*, *> ?: return@mapNotNull null
			val epSlug = map["slug"] as? String ?: return@mapNotNull null
			if (epSlug.isBlank()) return@mapNotNull null
			SeriesEpisode(
				slug = epSlug,
				number = (map["episodeNumber"] as? Number)?.toInt() ?: 0,
				duration = (map["duration"] as? Number)?.toInt(),
			)
		}
	}

	/**
	 * Decodes responses of SvelteKit remote functions. They use the devalue
	 * flattened format: the array holds values and nested integers are indices
	 * into that array.
	 */
	private fun decodeDevalue(data: String): Any? {
		val array = runCatching { JSONArray(data) }.getOrNull() ?: return null
		if (array.length() < 2) return null
		val memo = HashMap<Int, Any?>()

		fun resolve(value: Any?): Any? {
			return when (value) {
				null, is String, is Boolean -> value
				is Number -> {
					val index = value.toInt()
					when {
						index == -1 -> null
						index < 0 -> value
						index >= array.length() -> null
						else -> {
							if (memo.containsKey(index)) {
								memo[index]
							} else {
								val raw = array.get(index)
								if (raw is JSONArray) {
									val list = ArrayList<Any?>(raw.length())
									memo[index] = list
									for (i in 0 until raw.length()) {
										list.add(resolve(raw.get(i)))
									}
									list
								} else if (raw is JSONObject) {
									val map = LinkedHashMap<String, Any?>()
									memo[index] = map
									for (key in raw.keys()) {
										map[key] = resolve(raw.opt(key))
									}
									map
								} else {
									raw
								}
							}
						}
					}
				}
				is JSONArray -> {
					val list = ArrayList<Any?>(value.length())
					for (i in 0 until value.length()) list.add(resolve(value.get(i)))
					list
				}
				is JSONObject -> {
					val map = LinkedHashMap<String, Any?>()
					for (key in value.keys()) map[key] = resolve(value.opt(key))
					map
				}
				else -> value
			}
		}
		return resolve(array.get(1))
	}

	// endregion

	// region video

	override suspend fun getVideoSources(episode: Episode): List<VideoSource> {
		val slug = extractSlug(episode.url, "watch") ?: return emptyList()
		val watchUrl = "/watch/$slug".toAbsoluteUrl(domain)
		val html = fetchText(watchUrl.toHttpUrl())
		val doc = Jsoup.parse(html, watchUrl)
		val thumbnail = doc.selectFirst("meta[property=og:image]")
			?.attrOrNull("content")
			?.toAbsoluteUrl(domain)
		val urls = PLAYLIST_URL_REGEX.findAll(html)
			.map { it.groupValues[1].replace("\\/", "/").trim() }
			.filter { it.isNotEmpty() }
			.map { it.toAbsoluteUrl(domain) }
			.distinct()
			.toList()
		if (urls.isNotEmpty()) {
			return buildPlaylistSources(urls, thumbnail)
		}
		return runCatching { fetchEmbedSources(watchUrl, html, thumbnail) }.getOrNull().orEmpty()
	}

	private fun buildPlaylistSources(urls: List<String>, thumbnail: String?): List<VideoSource> {
		return urls
			.map { url ->
				val fileName = url.substringBefore('?').substringAfterLast('/')
				val quality = parseQuality(fileName)
				val codecRank = if (fileName.contains("hevc", ignoreCase = true)) 1 else 0
				Triple(
					sourceOf(url, quality, thumbnail),
					qualityRank(quality),
					codecRank,
				)
			}
			.sortedWith(VIDEO_SOURCE_ORDER)
			.map { it.first }
	}

	private fun sourceOf(url: String, quality: String, thumbnail: String?): VideoSource = VideoSource(
		id = generateUid(source, url),
		url = url,
		quality = quality,
		format = FORMAT_HLS,
		thumbnail = thumbnail,
		source = source,
	)

	// endregion

	// region embed fallback

	/**
	 * Older episodes have no LiveX playlist and only expose an embed player on
	 * x.haiten.org. That player fetches an AES-CTR encrypted JSON document from
	 * x.mimix.cc with the raw HLS master URL on one of its segment domains.
	 */
	private suspend fun fetchEmbedSources(
		watchUrl: String,
		html: String,
		thumbnail: String?,
	): List<VideoSource> {
		val publicId = EPISODE_PUBLIC_ID_REGEX.find(html)
			?.groupValues
			?.get(1)
			?.let(::unescapeJsString)
			?.takeIf { it.isNotBlank() }
			?: return emptyList()
		val embedUrl = fetchEpisodeEmbedUrl(publicId, watchUrl) ?: return emptyList()
		val videoId = runCatching { embedUrl.toHttpUrl().queryParameter("v") }.getOrNull()
			?.takeIf { it.isNotBlank() }
			?: return emptyList()
		val encrypted = fetchText("$EMBED_STREAM_API/watch/$videoId".toHttpUrl(), referer = EMBED_REFERER)
		val streamData = decodeEmbedStreamData(encrypted, videoId) ?: return emptyList()
		val segmentDomain = streamData.optJSONArray("segmentDomains")
			?.optString(0)
			?.trim()
			?.trimEnd('/')
			?.takeIf { it.isNotEmpty() }
			?: return emptyList()
		val masterFile = if (streamData.optString("streamType") == "tiktok") {
			"master_tiktok.m3u8"
		} else {
			"master.m3u8"
		}
		val masterUrl = "$segmentDomain/$videoId/$masterFile"
		val masterBody = runCatching {
			fetchText(masterUrl.toHttpUrl(), referer = EMBED_REFERER)
		}.getOrNull().orEmpty()
		val variants = parseMasterPlaylist(masterUrl, masterBody)
		if (variants.isEmpty()) {
			return listOf(sourceOf(masterUrl, DEFAULT_QUALITY, thumbnail))
		}
		return variants
			.map { (url, quality, codecRank) ->
				Triple(sourceOf(url, quality, thumbnail), qualityRank(quality), codecRank)
			}
			.sortedWith(VIDEO_SOURCE_ORDER)
			.map { it.first }
	}

	private suspend fun fetchEpisodeEmbedUrl(publicId: String, referer: String): String? {
		val payloadJson = "[[\"__skrao\",1],{\"episodeId\":2}," + JSONObject.quote(publicId) + "]"
		val payload = encodeBase64Url(payloadJson.toByteArray(Charsets.UTF_8))
		val url = urlBuilder()
			.addPathSegments("_app/remote/$REMOTE_SERIES_FUNCTION/getEpisodeEmbedUrl")
			.addQueryParameter("payload", payload)
			.build()
		val raw = fetchText(url, referer = referer)
		val response = runCatching { JSONObject(raw) }.getOrNull() ?: return null
		if (response.optString("type") != "result") return null
		val decoded = decodeDevalue(response.optString("data")) as? Map<*, *> ?: return null
		return (decoded["embedUrl"] as? String)?.takeIf { it.isNotBlank() }
	}

	private fun decodeEmbedStreamData(raw: String, keyText: String): JSONObject? {
		val text = raw.trim()
		val separator = text.indexOf(':')
		if (separator <= 0) return null
		val iv = hexToBytes(text.substring(0, separator)) ?: return null
		val cipherText = hexToBytes(text.substring(separator + 1).trim()) ?: return null
		val key = MessageDigest.getInstance("SHA-256").digest(keyText.toByteArray(Charsets.UTF_8))
		val cipher = Cipher.getInstance("AES/CTR/NoPadding")
		cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
		val plain = cipher.doFinal(cipherText)
		return runCatching { JSONObject(String(plain, Charsets.UTF_8)) }.getOrNull()
	}

	private fun hexToBytes(hex: String): ByteArray? {
		if (hex.isEmpty() || hex.length % 2 != 0) return null
		val result = ByteArray(hex.length / 2)
		for (i in result.indices) {
			val hi = Character.digit(hex[i * 2], 16)
			val lo = Character.digit(hex[i * 2 + 1], 16)
			if (hi < 0 || lo < 0) return null
			result[i] = ((hi shl 4) or lo).toByte()
		}
		return result
	}

	private fun parseMasterPlaylist(masterUrl: String, body: String): List<Triple<String, String, Int>> {
		if (body.isBlank()) return emptyList()
		val base = runCatching { masterUrl.toHttpUrl() }.getOrNull() ?: return emptyList()
		val result = ArrayList<Triple<String, String, Int>>()
		var pendingHeight = 0
		var pendingCodecRank = 0
		var hasPending = false
		for (line in body.lineSequence()) {
			val trimmed = line.trim()
			if (trimmed.isEmpty()) continue
			if (trimmed.startsWith("#EXT-X-STREAM-INF:", ignoreCase = true)) {
				val attrs = trimmed.substringAfter(':')
				pendingHeight = RESOLUTION_REGEX.find(attrs)
					?.groupValues
					?.get(2)
					?.toIntOrNull()
					?: 0
				val codecs = CODECS_REGEX.find(attrs)?.groupValues?.get(1).orEmpty()
				pendingCodecRank = if (codecs.contains("hvc1", true) || codecs.contains("hev1", true)) 1 else 0
				hasPending = true
				continue
			}
			if (trimmed.startsWith("#")) continue
			if (!hasPending) continue
			val variantUrl = runCatching { base.resolve(trimmed)?.toString() }.getOrNull() ?: continue
			val quality = if (pendingHeight > 0) pendingHeight.toString() + "p" else DEFAULT_QUALITY
			result.add(Triple(variantUrl, quality, pendingCodecRank))
			hasPending = false
		}
		return result
	}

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

	private fun qualityRank(quality: String): Int =
		quality.removeSuffix("p").removeSuffix("P").toIntOrNull() ?: 0

	private fun parseQuality(fileName: String): String {
		QUALITY_FILENAME_REGEX.find(fileName)?.let { match ->
			return "${match.groupValues[1]}p"
		}
		return DEFAULT_QUALITY
	}

	// endregion

	// region filters

	override suspend fun getFilterOptions(): MediaListFilterOptions {
		val tags = loadGenres()
			.map { (name, slug) -> MediaTag(title = name, key = slug, source = source) }
			.toSet()
		return MediaListFilterOptions(availableTags = tags)
	}

	private suspend fun loadGenres(): List<Pair<String, String>> {
		genresCache.get()?.let { return it }
		return genresMutex.withLock {
			genresCache.get()?.let { return@withLock it }
			val genres = runCatching { fetchGenresFromWatchPage() }.getOrNull().orEmpty()
				.ifEmpty { runCatching { fetchFeaturedGenres() }.getOrNull().orEmpty() }
			if (genres.isNotEmpty()) {
				genresCache.set(genres)
			}
			genres
		}
	}

	private suspend fun fetchGenresFromWatchPage(): List<Pair<String, String>> {
		val browse = fetchDocument(urlBuilder().addPathSegment("browse").build())
		val slug = browse.select("a[href*=\"watch/\"]")
			.asSequence()
			.mapNotNull { extractSlug(it.attr("href"), "watch") }
			.firstOrNull()
			?: return emptyList()
		val html = fetchText("/watch/$slug".toAbsoluteUrl(domain).toHttpUrl())
		return parseAllGenres(html)
	}

	private suspend fun fetchFeaturedGenres(): List<Pair<String, String>> {
		val doc = fetchDocument(urlBuilder().addPathSegment("genres").build())
		val result = LinkedHashMap<String, String>()
		for (script in doc.select("script[type=application/ld+json]")) {
			val raw = script.data().ifBlank { script.html() }
			val json = runCatching { JSONObject(raw) }.getOrNull() ?: continue
			val items = json.optJSONArray("itemListElement") ?: continue
			for (i in 0 until items.length()) {
				val item = items.optJSONObject(i)?.optJSONObject("item") ?: continue
				val name = item.optString("name").trim()
				val slug = extractSlug(item.optString("url"), "genres") ?: continue
				if (name.isNotEmpty() && slug !in result) result[slug] = name
			}
		}
		return result.map { (slug, name) -> name to slug }
	}

	private fun parseAllGenres(html: String): List<Pair<String, String>> {
		val marker = "allGenres:["
		val markerIndex = html.indexOf(marker)
		if (markerIndex < 0) return emptyList()
		val start = markerIndex + "allGenres:".length
		val end = findMatchingBracket(html, start)
		if (end < 0) return emptyList()
		val block = html.substring(start, end + 1)
		val result = LinkedHashMap<String, String>()
		for (match in GENRE_OBJECT_REGEX.findAll(block)) {
			val name = unescapeJsString(match.groupValues[1]).trim()
			val slug = unescapeJsString(match.groupValues[2]).trim()
			if (name.isNotEmpty() && slug.isNotEmpty() && slug !in result) {
				result[slug] = name
			}
		}
		return result.map { (slug, name) -> name to slug }
	}

	private fun findMatchingBracket(text: String, openIndex: Int): Int {
		var depth = 0
		var inString = false
		var quote = '\u0000'
		var escaped = false
		for (i in openIndex until text.length) {
			val c = text[i]
			if (inString) {
				when {
					escaped -> escaped = false
					c == '\\' -> escaped = true
					c == quote -> inString = false
				}
				continue
			}
			when (c) {
				'"', '\'' -> {
					inString = true
					quote = c
				}
				'[', '{' -> depth++
				']', '}' -> {
					depth--
					if (depth == 0) return i
				}
			}
		}
		return -1
	}

	private fun unescapeJsString(value: String): String {
		if ('\\' !in value) return value
		return runCatching { JSONArray("[\"$value\"]").getString(0) }.getOrDefault(value)
	}

	// endregion

	// region network helpers

	private fun requestHeaders(referer: String? = null): Headers {
		val builder = Headers.Builder()
			.add("User-Agent", config[userAgentKey])
			.add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
			.add("Accept-Language", "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7")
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

	private data class SeriesEpisode(
		val slug: String,
		val number: Int,
		val duration: Int?,
	)

	private companion object {
		const val PAGE_SIZE = 24
		const val REMOTE_SERIES_FUNCTION = "1edhnia"
		const val FORMAT_HLS = "hls"
		const val DEFAULT_QUALITY = "720p"
		const val MAX_ALT_TITLES_LENGTH = 4000
		val VIDEO_SOURCE_ORDER: Comparator<Triple<VideoSource, Int, Int>> =
			compareBy<Triple<VideoSource, Int, Int>> { it.third }
				.thenByDescending { it.second }

		const val EMBED_STREAM_API = "https://x.mimix.cc"
		const val EMBED_REFERER = "https://x.haiten.org/"
		const val MOBILE_USER_AGENT =
			"Mozilla/5.0 (Linux; Android 12; Pixel 6) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

		val WHITESPACE_REGEX = Regex("\\s+")
		val PLAYLIST_URL_REGEX = Regex("playlistUrl\\s*[:=]\\s*\"([^\"]+)\"")
		val EPISODE_PUBLIC_ID_REGEX = Regex("episode\\s*:\\s*\\{\\s*id\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
		val RESOLUTION_REGEX = Regex("RESOLUTION=(\\d+)x(\\d+)")
		val CODECS_REGEX = Regex("CODECS=\"([^\"]*)\"")
		val QUALITY_FILENAME_REGEX = Regex("-(\\d{3,4})p\\.m3u8")
		val EPISODE_NUMBER_REGEX = Regex("Tập\\s*(\\d+(?:[.,]\\d+)?)", RegexOption.IGNORE_CASE)
		val EPISODE_SUFFIX_REGEX = Regex("\\s*[-–—]\\s*Tập\\s*\\d+.*$", RegexOption.IGNORE_CASE)
		val DURATION_REGEX = Regex("PT(?:(\\d+)H)?(?:(\\d+)M)?(?:(\\d+)S)?")
		val GENRE_OBJECT_REGEX = Regex(
			"\\{id:\"(?:[^\"\\\\]|\\\\.)*\",name:\"((?:[^\"\\\\]|\\\\.)*)\",slug:\"((?:[^\"\\\\]|\\\\.)*)\"",
		)

		fun extractSlug(href: String, section: String): String? {
			val marker = "$section/"
			val index = href.indexOf(marker)
			if (index < 0) return null
			return href.substring(index + marker.length)
				.substringBefore('?')
				.substringBefore('#')
				.trim('/')
				.takeIf { it.isNotEmpty() }
		}

		fun SortOrder.toSiteSort(): String = when (this) {
			SortOrder.POPULARITY,
			SortOrder.POPULARITY_ASC,
			SortOrder.POPULARITY_HOUR,
			SortOrder.POPULARITY_TODAY,
			SortOrder.POPULARITY_WEEK,
			SortOrder.POPULARITY_MONTH,
			SortOrder.POPULARITY_YEAR,
			SortOrder.RATING,
			SortOrder.RATING_ASC,
			-> "views_desc"

			SortOrder.ALPHABETICAL -> "title_asc"
			SortOrder.ALPHABETICAL_DESC -> "title_desc"
			else -> "publishedAt_desc"
		}

		fun parseIsoDate(value: String?): Long {
			if (value.isNullOrBlank()) return 0L
			for (pattern in listOf("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", "yyyy-MM-dd'T'HH:mm:ss'Z'", "yyyy-MM-dd")) {
				val format = SimpleDateFormat(pattern, Locale.US).apply {
					timeZone = TimeZone.getTimeZone("UTC")
				}
				val parsed = runCatching { format.parse(value) }.getOrNull()
				if (parsed != null) return parsed.time
			}
			return 0L
		}

		fun parseIsoDuration(value: String?): Int? {
			if (value.isNullOrBlank()) return null
			val match = DURATION_REGEX.matchEntire(value.trim()) ?: return null
			val hours = match.groupValues[1].toIntOrNull() ?: 0
			val minutes = match.groupValues[2].toIntOrNull() ?: 0
			val seconds = match.groupValues[3].toIntOrNull() ?: 0
			val total = hours * 3600 + minutes * 60 + seconds
			return total.takeIf { it > 0 }
		}

		fun encodeBase64Url(bytes: ByteArray): String {
			val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
			val sb = StringBuilder((bytes.size * 4 + 2) / 3)
			var i = 0
			while (i < bytes.size) {
				val b0 = bytes[i++].toInt() and 0xFF
				val has1 = i < bytes.size
				val b1 = if (has1) bytes[i++].toInt() and 0xFF else 0
				val has2 = i < bytes.size
				val b2 = if (has2) bytes[i++].toInt() and 0xFF else 0
				sb.append(alphabet[b0 ushr 2])
				sb.append(alphabet[((b0 and 3) shl 4) or (b1 ushr 4)])
				if (has1) sb.append(alphabet[((b1 and 15) shl 2) or (b2 ushr 6)])
				if (has2) sb.append(alphabet[b2 and 63])
			}
			return sb.toString()
		}

		fun parseSeriesTitle(value: String): String {
			val trimmed = value.trim()
			if (trimmed.isEmpty()) return ""
			val match = EPISODE_SUFFIX_REGEX.find(trimmed) ?: return trimmed
			return trimmed.substring(0, match.range.first).trim()
		}

		fun parseEpisodeNumber(text: String): Float? {
			return EPISODE_NUMBER_REGEX.find(text)
				?.groupValues
				?.get(1)
				?.replace(',', '.')
				?.toFloatOrNull()
		}
	}
}
