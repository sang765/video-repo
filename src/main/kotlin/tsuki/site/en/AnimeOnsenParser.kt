package tsuki.site.en

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.CookieJar
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.jsoup.Jsoup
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
import tsuki.model.SubtitleTrack
import tsuki.model.VideoSource
import tsuki.network.UserAgents
import tsuki.site.en.animeonsen.AnimeOnsenLocalProxy
import tsuki.util.await
import tsuki.util.generateUid
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import java.util.EnumSet
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Parser for AnimeOnsen (animeonsen.xyz), a multilingual anime streaming site.
 *
 * The site is a SPA backed by api.animeonsen.xyz. Every API request needs a
 * bearer token derived from the per-visitor ao.session cookie that the home
 * page sets; the token is refreshed on 401. Search uses a separate Meilisearch
 * index whose origin and API key come from meta tags on the home page (with
 * baked-in fallbacks).
 *
 * Video is a DASH manifest on cdn.animeonsen.xyz whose segments and subtitles
 * reject requests without the site Referer (subtitles also need the bearer
 * token). Since ExoPlayer cannot send those headers, streams and subtitles are
 * served through [AnimeOnsenLocalProxy].
 */
@MediaSourceParser(name = "ANIMEONSEN", title = "AnimeOnsen", locale = "all", type = ContentType.ANIME)
public class AnimeOnsenParser(context: MediaLoaderContext) : PagedMediaParser(
	context = context,
	source = MangaParserSource.ANIMEONSEN,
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
		SortOrder.RELEVANCE,
	)

	override val defaultSortOrder: SortOrder = SortOrder.NEWEST

	override val filterCapabilities: MediaListFilterCapabilities
		get() = MediaListFilterCapabilities(
			isSearchSupported = true,
		)

	private val sessionMutex = Mutex()
	@Volatile
	private var cachedSession: Session? = null

	/**
	 * Session bootstrap must bypass the app cookie jar: if the jar already holds
	 * an ao.session cookie (often stale from WebView or a previous run), the
	 * site skips Set-Cookie on the home page and we would never see a fresh token.
	 */
	private val sessionClient: OkHttpClient by lazy {
		context.httpClient.newBuilder()
			.cookieJar(CookieJar.NO_COOKIES)
			.cache(null)
			.build()
	}

	private val genresCache = AtomicReference<List<Pair<String, String>>?>(null)
	private val genresMutex = Mutex()
	private val genreItemsCache = ConcurrentHashMap<String, List<Media>>()

	// region session

	private data class Session(
		val token: String,
		val createdAt: Long,
		val searchToken: String,
		val searchOrigin: String,
		val apiOrigin: String,
	)

	private suspend fun ensureSession(forceRefresh: Boolean = false): Session {
		val current = cachedSession
		if (!forceRefresh && current != null && System.currentTimeMillis() - current.createdAt < SESSION_TTL_MS) {
			return current
		}
		return sessionMutex.withLock {
			val locked = cachedSession
			if (!forceRefresh && locked != null && System.currentTimeMillis() - locked.createdAt < SESSION_TTL_MS) {
				return@withLock locked
			}
			val fresh = fetchSession()
			cachedSession = fresh
			fresh
		}
	}

	private suspend fun fetchSession(): Session {
		val request = Request.Builder()
			.url("$SITE_URL/")
			.headers(
				baseHeaders(ACCEPT_HTML)
					.add("Upgrade-Insecure-Requests", "1")
					.build(),
			)
			.tag(MediaSource::class.java, source)
			.build()
		val token: String
		val html: String
		sessionClient.newCall(request).await().use { response ->
			if (!response.isSuccessful) {
				throw IOException("AnimeOnsen session HTTP ${response.code}")
			}
			val rawCookie = response.headers.values("Set-Cookie")
				.asSequence()
				.map { it.substringBefore(';').trim() }
				.filter { it.startsWith("$SESSION_COOKIE=") }
				.map { it.substringAfter('=') }
				.firstOrNull()
				?: throw IOException("AnimeOnsen session cookie missing")
			token = decodeSessionCookie(rawCookie) ?: throw IOException("AnimeOnsen session token invalid")
			html = response.body.string()
		}
		val doc = Jsoup.parse(html, SITE_URL)
		fun meta(name: String): String = doc.selectFirst("meta[name=$name]")
			?.attr("content")
			?.trim()
			.orEmpty()
		return Session(
			token = token,
			createdAt = System.currentTimeMillis(),
			searchToken = meta("ao-search-token").ifEmpty { DEFAULT_SEARCH_TOKEN },
			searchOrigin = meta("ao-search-origin").ifEmpty { SEARCH_ORIGIN }.trimEnd('/'),
			apiOrigin = meta("ao-api-origin").ifEmpty { API_ORIGIN }.trimEnd('/'),
		)
	}

	/**
	 * The ao.session cookie is URL-encoded base64 of the JWT with every
	 * character shifted back by one (the site adds 1 to each char code in JS).
	 */
	private fun decodeSessionCookie(raw: String): String? {
		val encoded = percentDecode(raw).trim()
		if (encoded.isEmpty()) return null
		val bytes = try {
			Base64.getDecoder().decode(encoded)
		} catch (_: IllegalArgumentException) {
			try {
				Base64.getUrlDecoder().decode(encoded)
			} catch (_: IllegalArgumentException) {
				return null
			}
		}
		val decoded = String(bytes, Charsets.UTF_8)
		if (decoded.isEmpty()) return null
		val shifted = buildString(decoded.length) {
			for (ch in decoded) {
				append((ch.code + 1).toChar())
			}
		}
		return shifted.takeIf { it.startsWith("eyJ") }
	}

	private fun percentDecode(input: String): String {
		val out = ByteArrayOutputStream(input.length)
		var i = 0
		while (i < input.length) {
			val ch = input[i]
			if (ch == '%' && i + 2 < input.length) {
				val value = input.substring(i + 1, i + 3).toIntOrNull(16)
				if (value != null) {
					out.write(value)
					i += 3
					continue
				}
			}
			out.write(ch.code and 0xFF)
			i++
		}
		return out.toString("UTF-8")
	}

	// endregion

	// region list

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MediaListFilter): List<Media> {
		val currentPage = page.coerceAtLeast(1)
		val offset = (currentPage - 1) * PAGE_SIZE
		val query = filter.query?.trim().orEmpty()
		if (query.isNotEmpty()) {
			return searchList(query, offset)
		}
		val tag = filter.tags.firstOrNull()?.key?.trim().orEmpty()
		if (tag.isNotEmpty()) {
			val items = loadGenreItems(tag)
			return if (offset >= items.size) emptyList() else items.drop(offset).take(PAGE_SIZE)
		}
		return listNewest(offset)
	}

	private suspend fun listNewest(offset: Int): List<Media> {
		val json = apiGetJson(
			"/v4/content/index",
			listOf("start" to offset.toString(), "limit" to PAGE_SIZE.toString()),
		)
		val content = json.optJSONArray("content") ?: return emptyList()
		return parseContentArray(content)
	}

	private suspend fun loadGenreItems(slug: String): List<Media> {
		genreItemsCache[slug]?.let { return it }
		val json = attempt { apiGetJson("/v4/content/index/genre/$slug") } ?: return emptyList()
		val array = json.optJSONArray("result") ?: json.optJSONArray("content") ?: return emptyList()
		val items = parseContentArray(array)
		if (items.isNotEmpty()) {
			genreItemsCache[slug] = items
		}
		return items
	}

	private fun parseContentArray(array: org.json.JSONArray): List<Media> {
		val result = ArrayList<Media>(array.length())
		for (i in 0 until array.length()) {
			val obj = array.optJSONObject(i) ?: continue
			parseContentItem(obj)?.let(result::add)
		}
		return result.distinctBy { it.url }
	}

	private fun parseContentItem(obj: JSONObject): Media? {
		val contentId = obj.optString("content_id").trim()
		val original = obj.optString("content_title").trim()
		val english = obj.optString("content_title_en").trim()
		val title = english.ifEmpty { original }
		if (contentId.isEmpty() || title.isEmpty()) return null
		val altTitles = buildSet {
			if (original.isNotEmpty() && !original.equals(title, ignoreCase = true)) add(original)
		}
		return mediaFromCard(contentId, title, altTitles)
	}

	private fun mediaFromCard(contentId: String, title: String, altTitles: Set<String>): Media = Media(
		id = generateUid(source, contentId),
		title = title,
		altTitles = altTitles,
		url = contentId,
		publicUrl = "$SITE_URL/details/$contentId",
		rating = RATING_UNKNOWN,
		contentRating = null,
		coverUrl = coverUrl(contentId),
		tags = emptySet(),
		state = null,
		authors = emptySet(),
		source = source,
	)

	private suspend fun searchList(query: String, offset: Int): List<Media> {
		var session = ensureSession()
		var refreshed = false
		while (true) {
			val url = "${session.searchOrigin}/indexes/content/search"
			val payload = JSONObject()
				.put("q", query)
				.put("limit", PAGE_SIZE)
				.put("offset", offset)
				.toString()
				.toRequestBody(JSON_MEDIA_TYPE)
			val request = Request.Builder()
				.url(url)
				.headers(
					baseHeaders(ACCEPT_JSON)
						.add("Authorization", "Bearer ${session.searchToken}")
						.add("Content-Type", "application/json")
						.build(),
				)
				.post(payload)
				.tag(MediaSource::class.java, source)
				.build()
			val (code, text) = context.httpClient.newCall(request).await().use { response ->
				response.code to response.body.string()
			}
			if ((code == 401 || code == 403) && !refreshed) {
				refreshed = true
				session = ensureSession(forceRefresh = true)
				continue
			}
			if (code !in 200..299) {
				throw IOException("AnimeOnsen search HTTP $code")
			}
			val hits = JSONObject(text).optJSONArray("hits") ?: return emptyList()
			val result = ArrayList<Media>(hits.length())
			for (i in 0 until hits.length()) {
				val hit = hits.optJSONObject(i) ?: continue
				parseSearchHit(hit)?.let(result::add)
			}
			return result.distinctBy { it.url }
		}
	}

	private fun parseSearchHit(hit: JSONObject): Media? {
		val contentId = hit.optString("content_id").trim()
		if (contentId.isEmpty()) return null
		val original = hit.optString("content_title").trim()
		val english = hit.optString("content_title_en").trim()
		val japanese = hit.optString("content_title_jp").trim()
		val title = english.ifEmpty { original }.ifEmpty { japanese }.ifEmpty { contentId }
		val altTitles = buildSet {
			if (original.isNotEmpty() && !original.equals(title, ignoreCase = true)) add(original)
			if (japanese.isNotEmpty() && !japanese.equals(title, ignoreCase = true)) add(japanese)
		}
		return mediaFromCard(contentId, title, altTitles)
	}

	private suspend fun apiGetJson(
		path: String,
		params: List<Pair<String, String>> = emptyList(),
	): JSONObject {
		var session = ensureSession()
		var refreshed = false
		while (true) {
			val base = session.apiOrigin.trimEnd('/').ifEmpty { API_ORIGIN }
			val url = (base + path).toHttpUrlOrNull()
				?.newBuilder()
				?.apply { for ((key, value) in params) addQueryParameter(key, value) }
				?.build()
				?: throw IOException("Invalid AnimeOnsen url: $path")
			val request = Request.Builder()
				.url(url)
				.headers(
					baseHeaders(ACCEPT_JSON)
						.add("Authorization", "Bearer ${session.token}")
						.add("Referer", "$SITE_URL/")
						.add("Origin", SITE_URL)
						.build(),
				)
				.tag(MediaSource::class.java, source)
				.build()
			val (code, text) = context.httpClient.newCall(request).await().use { response ->
				response.code to response.body.string()
			}
			if (code == 401 && !refreshed) {
				refreshed = true
				session = ensureSession(forceRefresh = true)
				continue
			}
			if (code !in 200..299) {
				throw IOException("AnimeOnsen API HTTP $code for $path")
			}
			return JSONObject(text)
		}
	}

	// endregion

	// region details

	override suspend fun getDetails(media: Media): Media {
		val contentId = extractContentId(media.url)
			?: throw IllegalArgumentException("Unsupported media url: ${media.url}")
		val json = apiGetJson("/v4/content/$contentId/extensive")
		val mal = json.optJSONObject("mal_data")
		val original = json.optString("content_title").trim()
		val english = json.optString("content_title_en").trim()
		val title = english.ifEmpty { original }.ifEmpty { media.title }

		val altTitles = LinkedHashSet<String>()
		if (original.isNotEmpty() && !original.equals(title, ignoreCase = true)) altTitles.add(original)
		altTitles.addAll(media.altTitles)

		val description = mal?.optString("synopsis")?.trim()?.takeIf { it.isNotEmpty() } ?: media.description
		val meanScore = mal?.optDouble("mean_score", 0.0) ?: 0.0
		val rating = if (meanScore > 0.0) (meanScore / 10.0).toFloat().coerceIn(0f, 1f) else RATING_UNKNOWN

		val tags = LinkedHashSet<MediaTag>()
		mal?.optJSONArray("genres")?.let { genres ->
			for (i in 0 until genres.length()) {
				val genre = genres.optJSONObject(i) ?: continue
				val name = genre.optString("name").trim()
				if (name.isNotEmpty()) {
					tags.add(MediaTag(title = name, key = genreSlug(name), source = source))
				}
			}
		}

		val status = mal?.optString("status").orEmpty().trim().lowercase(Locale.ROOT)
		val state = when {
			status.contains("airing") || status.contains("ongoing") -> MediaState.ONGOING
			status.contains("finished") || status.contains("complete") -> MediaState.FINISHED
			status.contains("upcoming") || status.contains("not_yet") -> MediaState.UPCOMING
			status.contains("hiatus") || status.contains("paused") -> MediaState.PAUSED
			status.contains("cancel") || status.contains("abandon") -> MediaState.ABANDONED
			else -> media.state
		}

		val isMovie = json.optBoolean("is_movie", false)
		val totalEpisodes = json.optInt("total_episodes", 0)
		val episodes = loadEpisodes(contentId, isMovie, totalEpisodes, media.episodes)

		return media.copy(
			title = title,
			altTitles = altTitles,
			coverUrl = coverUrl(contentId),
			largeCoverUrl = largeCoverUrl(contentId),
			description = description,
			rating = rating,
			tags = tags,
			state = state,
			episodes = episodes,
		)
	}

	private suspend fun loadEpisodes(
		contentId: String,
		isMovie: Boolean,
		totalEpisodes: Int,
		fallback: List<Episode>?,
	): List<Episode> {
		val json = attempt { apiGetJson("/v4/content/$contentId/episodes") }
		val episodes = ArrayList<Episode>()
		if (json != null && !json.has("status")) {
			for (key in json.keys()) {
				val number = key.toFloatOrNull() ?: continue
				if (number <= 0f) continue
				val info = json.optJSONObject(key)
				val english = info?.optString("contentTitle_episode_en")?.trim().orEmpty()
				val japanese = info?.optString("contentTitle_episode_jp")?.trim().orEmpty()
				episodes.add(createEpisode(contentId, key, number, english.ifEmpty { japanese }, isMovie))
			}
		}
		if (episodes.isEmpty() && totalEpisodes > 0) {
			for (n in 1..totalEpisodes) {
				episodes.add(createEpisode(contentId, n.toString(), n.toFloat(), "", isMovie))
			}
		}
		if (episodes.isEmpty()) return fallback.orEmpty()
		return episodes.sortedWith(compareBy<Episode> { it.number }.thenBy { it.url })
	}

	private fun createEpisode(
		contentId: String,
		episodeKey: String,
		number: Float,
		rawTitle: String,
		isMovie: Boolean,
	): Episode {
		val url = "$contentId/$episodeKey"
		val fallbackTitle = if (isMovie) "Full" else "Episode $episodeKey"
		return Episode(
			id = generateUid(source, url),
			title = rawTitle.ifEmpty { fallbackTitle },
			number = number,
			url = url,
			uploadDate = 0L,
			duration = null,
			source = source,
		)
	}

	// endregion

	// region video

	override suspend fun getVideoSources(episode: Episode): List<VideoSource> =
		getVideoSources(episode, null)

	override suspend fun getVideoSources(episode: Episode, serverId: String?): List<VideoSource> = attempt {
		val (contentId, episodeKey) = splitEpisodeUrl(episode.url)
			?: return@attempt emptyList<VideoSource>()
		val json = apiGetJson("/v4/content/$contentId/video/$episodeKey")
		val uri = json.optJSONObject("uri") ?: return@attempt emptyList<VideoSource>()
		val streamUrl = uri.optString("stream").trim()
		if (streamUrl.isEmpty()) return@attempt emptyList<VideoSource>()

		val metadata = json.optJSONObject("metadata")
		val labels = metadata?.optJSONObject("subtitles")
		val upstreamSubtitles = LinkedHashMap<String, String>()
		uri.optJSONObject("subtitles")?.let { subtitles ->
			for (lang in subtitles.keys()) {
				val url = subtitles.optString(lang).trim()
				if (lang.isNotBlank() && url.startsWith("http")) upstreamSubtitles[lang] = url
			}
		}
		if (labels != null) {
			for (lang in labels.keys()) {
				if (lang.isNotBlank() && lang !in upstreamSubtitles) {
					upstreamSubtitles[lang] = "$API_ORIGIN/v4/subtitles/$contentId/$lang/$episodeKey"
				}
			}
		}

		val streamBase = streamUrl.substringBeforeLast('/').trimEnd('/') + "/"
		val manifestName = streamUrl.substringAfterLast('/').ifBlank { "manifest.mpd" }
		val proxy = AnimeOnsenLocalProxy(
			client = context.httpClient,
			userAgent = config[userAgentKey],
			streamBaseUrl = streamBase,
			subtitleUrls = upstreamSubtitles,
			source = source,
			authorizationProvider = { cachedSession?.let { "Bearer ${it.token}" } },
		)
		val baseUrl = proxy.start()
		val quality = detectQuality(streamUrl)
		val subtitles = buildSubtitleTracks(proxy, baseUrl, upstreamSubtitles, labels)
		listOf(
			VideoSource(
				id = generateUid(source, "${episode.url}|${serverId.orEmpty()}"),
				url = baseUrl + manifestName,
				quality = quality,
				format = "dash",
				thumbnail = null,
				source = source,
				subtitles = subtitles,
			),
		)
	}.orEmpty()

	private suspend fun detectQuality(manifestUrl: String): String = attempt {
		val request = Request.Builder()
			.url(manifestUrl)
			.headers(
				baseHeaders("*/*")
					.add("Referer", "$SITE_URL/")
					.add("Origin", SITE_URL)
					.build(),
			)
			.tag(MediaSource::class.java, source)
			.build()
		val text = context.httpClient.newCall(request).await().use { response ->
			if (!response.isSuccessful) return@use ""
			response.body.string()
		}
		val height = HEIGHT_REGEX.findAll(text)
			.mapNotNull { it.groupValues[1].toIntOrNull() }
			.maxOrNull()
		if (height != null && height > 0) "${height}p" else "auto"
	} ?: "auto"

	private fun buildSubtitleTracks(
		proxy: AnimeOnsenLocalProxy,
		baseUrl: String,
		upstreamSubtitles: Map<String, String>,
		labels: JSONObject?,
	): List<SubtitleTrack> {
		if (upstreamSubtitles.isEmpty()) return emptyList()
		val preferred = context.getPreferredLocales()
			.map { it.language.lowercase(Locale.ROOT) }
			.filter { it.isNotEmpty() }
		val langs = upstreamSubtitles.keys.toList()
		val defaultLang = langs.firstOrNull { lang ->
			preferred.any { code -> lang.equals(code, ignoreCase = true) || lang.startsWith("$code-", ignoreCase = true) }
		} ?: langs.firstOrNull { it.equals("en-US", ignoreCase = true) } ?: langs.firstOrNull()
		return langs.map { lang ->
			val label = labels?.optString(lang)?.trim().orEmpty().ifEmpty { lang }
			SubtitleTrack(
				url = baseUrl + proxy.subtitleUrl(lang),
				lang = lang,
				label = label,
				default = lang == defaultLang,
			)
		}
	}

	private fun extractContentId(raw: String): String? {
		val trimmed = raw.trim()
		if (trimmed.isEmpty()) return null
		if (trimmed.startsWith("http://", ignoreCase = true) ||
			trimmed.startsWith("https://", ignoreCase = true)
		) {
			val path = trimmed.toHttpUrlOrNull()?.encodedPath ?: return null
			return path.substringAfter("/details/", "").substringBefore('/').takeIf { it.isNotEmpty() }
		}
		return trimmed.substringAfterLast('/').takeIf { it.isNotEmpty() }
	}

	private fun splitEpisodeUrl(raw: String): Pair<String, String>? {
		val trimmed = raw.trim()
		val slash = trimmed.lastIndexOf('/')
		if (slash <= 0 || slash == trimmed.length - 1) return null
		val contentId = trimmed.substring(0, slash)
		val episodeKey = trimmed.substring(slash + 1)
		if (contentId.isEmpty() || episodeKey.isEmpty()) return null
		return contentId to episodeKey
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
				val request = Request.Builder()
					.url("$SITE_URL/genres")
					.headers(baseHeaders(ACCEPT_HTML).add("Upgrade-Insecure-Requests", "1").build())
					.tag(MediaSource::class.java, source)
					.build()
				val html = context.httpClient.newCall(request).await().use { response ->
					if (!response.isSuccessful) throw IOException("AnimeOnsen genres HTTP ${response.code}")
					response.body.string()
				}
				parseGenres(html)
			}.orEmpty().ifEmpty { DEFAULT_GENRES }
			if (genres.isNotEmpty()) {
				genresCache.set(genres)
			}
			genres
		}
	}

	private fun parseGenres(html: String): List<Pair<String, String>> {
		val doc = Jsoup.parse(html, "$SITE_URL/genres")
		val result = LinkedHashMap<String, String>()
		for (anchor in doc.select("div.content-genres div.genre a[href*='/genre/']")) {
			val href = anchor.attr("href").trim()
			val slug = href.substringAfter("/genre/", "")
				.substringBefore('/')
				.substringBefore('?')
				.substringBefore('#')
				.trim()
			if (slug.isEmpty() || slug in result) continue
			val title = anchor.attr("title").trim()
				.ifEmpty { anchor.selectFirst("span")?.text()?.trim().orEmpty() }
				.ifEmpty { slug }
			result[slug] = title
		}
		return result.map { (slug, title) -> title to slug }
	}

	// endregion

	// region helpers

	private fun coverUrl(contentId: String): String = "$API_ORIGIN/v4/image/210x300/$contentId"

	private fun largeCoverUrl(contentId: String): String = "$API_ORIGIN/v4/image/1200x360/$contentId?blur=5"

	private fun genreSlug(name: String): String = name.trim().lowercase(Locale.ROOT)
		.replace(Regex("[^a-z0-9]+"), "-")
		.trim('-')

	private fun baseHeaders(accept: String? = null): Headers.Builder {
		val builder = Headers.Builder()
			.add("User-Agent", config[userAgentKey])
			.add("Accept-Language", ACCEPT_LANGUAGE)
		if (accept != null) builder.add("Accept", accept)
		return builder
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

	private companion object {
		const val PAGE_SIZE = 30
		const val DEFAULT_DOMAIN = "www.animeonsen.xyz"
		const val SITE_URL = "https://www.animeonsen.xyz"
		const val API_ORIGIN = "https://api.animeonsen.xyz"
		const val SEARCH_ORIGIN = "https://search.animeonsen.xyz"
		const val DEFAULT_SEARCH_TOKEN = "0e36d0275d16b40d7cf153634df78bc229320d073f565db2aaf6d027e0c30b13"
		const val SESSION_COOKIE = "ao.session"
		const val SESSION_TTL_MS = 30 * 60 * 1000L
		const val ACCEPT_LANGUAGE = "en-US,en;q=0.9"
		const val ACCEPT_JSON = "application/json, text/plain, */*"
		const val ACCEPT_HTML = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"

		val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
		val HEIGHT_REGEX = Regex("(?:maxHeight|height)=\"(\\d+)\"")

		val DEFAULT_GENRES: List<Pair<String, String>> = listOf(
			"Action" to "action",
			"Adult Cast" to "adult-cast",
			"Adventure" to "adventure",
			"Anthropomorphic" to "anthropomorphic",
			"Avant Garde" to "avant-garde",
			"Award Winning" to "award-winning",
			"Childcare" to "childcare",
			"Combat Sports" to "combat-sports",
			"Comedy" to "comedy",
			"Crossdressing" to "crossdressing",
			"Cute Girls Doing Cute Things" to "cgdct",
			"Delinquents" to "delinquents",
			"Detective" to "detective",
			"Drama" to "drama",
			"Ecchi" to "ecchi",
			"Educational" to "educational",
			"Fantasy" to "fantasy",
			"Gag Humor" to "gag-humor",
			"Gore" to "gore",
			"Gourmet" to "gourmet",
			"Harem" to "harem",
			"High Stakes Game" to "high-stakes-game",
			"Historical" to "historical",
			"Horror" to "horror",
			"Idols (Female)" to "idols-female",
			"Idols (Male)" to "idols-male",
			"Isekai" to "isekai",
			"Iyashikei" to "iyashikei",
			"Love Polygon" to "love-polygon",
			"Josei" to "josei",
			"Kids" to "kids",
			"Magical Sex Shift" to "magical-sex-shift",
			"Mahou Shoujo" to "mahou-shoujo",
			"Martial Arts" to "martial-arts",
			"Mecha" to "mecha",
			"Medical" to "medical",
			"Military" to "military",
			"Music" to "music",
			"Mystery" to "mystery",
			"Mythology" to "mythology",
			"Organized Crime" to "organized-crime",
			"Otaku Culture" to "otaku-culture",
			"Parody" to "parody",
			"Performing Arts" to "performing-arts",
			"Pets" to "pets",
			"Psychological" to "psychological",
			"Racing" to "racing",
			"Reincarnation" to "reincarnation",
			"Reverse Harem" to "reverse-harem",
			"Romance" to "romance",
			"Romantic Subtext" to "romantic-subtext",
			"Samurai" to "samurai",
			"School" to "school",
			"Sci-Fi" to "sci-fi",
			"Seinen" to "seinen",
			"Shoujo" to "shoujo",
			"Shoujo Ai" to "shoujo-ai",
			"Shounen" to "shounen",
			"Shounen Ai" to "shounen-ai",
			"Showbiz" to "showbiz",
			"Slice of Life" to "slice-of-life",
			"Space" to "space",
			"Sports" to "sports",
			"Strategy Game" to "strategy-game",
			"Super Power" to "super-power",
			"Supernatural" to "supernatural",
			"Survival" to "survival",
			"Team Sports" to "team-sports",
			"Suspense" to "suspense",
			"Time Travel" to "time-travel",
			"Vampire" to "vampire",
			"Video Game" to "video-game",
			"Visual Arts" to "visual-arts",
			"Workplace" to "workplace",
		)
	}
}
