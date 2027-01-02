package tsuki.site.vi

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import tsuki.MediaLoaderContext
import tsuki.MediaParserSearchSuggestionProvider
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
import tsuki.model.MediaSearchSuggestion
import tsuki.model.MediaSource
import tsuki.model.MediaState
import tsuki.model.MediaTag
import tsuki.model.RATING_UNKNOWN
import tsuki.model.SortOrder
import tsuki.model.VideoServer
import tsuki.model.VideoSource
import tsuki.site.vi.du.DuResolver
import tsuki.util.attrOrNull
import tsuki.util.await
import tsuki.util.generateUid
import tsuki.util.parseRaw
import tsuki.util.src
import tsuki.util.toAbsoluteUrl
import tsuki.util.urlBuilder
import java.io.IOException
import java.util.EnumSet
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Parser for AnimeVietSub (animevietsub.zone).
 *
 * Catalog pages, film pages and the full episode list (xem-phim.html) are
 * server-rendered. The site bootstraps a session by answering the first
 * request with a 403 rocket-loader page carrying Set-Cookie headers, so the
 * parser keeps its own cookie map and retries the request with those cookies.
 *
 * Episode streams are resolved through /ajax/player. The site itself embeds
 * third-party players ("storage.googleapiscdn.com" / "abyssplayer.com") for
 * almost every episode; direct stream links are used when the player API
 * returns them and otherwise the parser makes a best-effort attempt to read a
 * playlist URL from the embedded page.
 */
@MediaSourceParser(name = "ANIMEVIETSUB", title = "AnimeVietSub", locale = "vi", type = ContentType.ANIME)
public class AnimeVietSubParser(context: MediaLoaderContext) : PagedMediaParser(
	context = context,
	source = MangaParserSource.ANIMEVIETSUB,
	pageSize = PAGE_SIZE,
), MediaParserSearchSuggestionProvider {

	override val configKeyDomain: ConfigKey.Domain
		get() = ConfigKey.Domain("animevietsub.zone")

	override val userAgentKey: ConfigKey.UserAgent = ConfigKey.UserAgent(MOBILE_USER_AGENT)

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.NEWEST,
		SortOrder.POPULARITY,
		SortOrder.RATING,
		SortOrder.ALPHABETICAL,
		SortOrder.ALPHABETICAL_DESC,
	)

	override val defaultSortOrder: SortOrder = SortOrder.NEWEST

	override val filterCapabilities: MediaListFilterCapabilities
		get() = MediaListFilterCapabilities(
			isSearchSupported = true,
		)

	private val cookieLock = Any()
	private val cookies = LinkedHashMap<String, String>()

	private val genresCache = AtomicReference<List<Pair<String, String>>?>(null)
	private val genresMutex = Mutex()

	private val serverListCache = HashMap<String, CachedServerList>()
	private val serverListCacheLock = Any()

	// region list

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MediaListFilter): List<Media> {
		val url = buildListUrl(page, order, filter)
		val html = fetchPage(url) ?: return emptyList()
		val doc = Jsoup.parse(html, url.toString())
		return doc.select("li.TPostMv")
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
				builder.addPathSegment("tim-kiem")
				builder.addPathSegment(query)
				builder.addPathSegment("")
			}
			tag.isNotEmpty() -> {
				builder.addPathSegment("the-loai")
				builder.addPathSegment(tag)
				builder.addPathSegment("")
			}
			else -> {
				builder.addPathSegment("anime-moi")
				builder.addPathSegment("")
			}
		}
		if (page > 1) {
			builder.addPathSegment("trang-$page.html")
		}
		builder.addQueryParameter("sort", order.toSiteSort())
		return builder.build()
	}

	private fun parseCard(card: Element, base: HttpUrl): Media? {
		val link = card.selectFirst("a[href*=\"/phim/\"]") ?: return null
		val path = resolvePath(link.attrOrNull("href").orEmpty()) ?: return null
		val title = card.selectFirst("h2.Title")?.text()?.trim().orEmpty()
			.ifEmpty { card.selectFirst(".TPMvCn .Title")?.text()?.trim().orEmpty() }
		if (title.isEmpty()) return null
		val cover = card.selectFirst(".Image img")?.src()?.let { normalizeUrl(it, base) }
		val rating = card.selectFirst(".Vote")?.text()?.trim().orEmpty()
			.replace(',', '.')
			.toFloatOrNull()
			?.let { (it / 10f).coerceIn(0f, 1f) }
			?.takeIf { it > 0f }
			?: RATING_UNKNOWN
		return Media(
			id = generateUid(source, path),
			title = title,
			altTitles = emptySet(),
			url = path,
			publicUrl = path.toAbsoluteUrl(domain),
			rating = rating,
			contentRating = null,
			coverUrl = cover,
			tags = emptySet(),
			state = null,
			authors = emptySet(),
			source = source,
		)
	}

	override suspend fun getSearchSuggestions(query: String): List<MediaSearchSuggestion> {
		val trimmed = query.trim()
		if (trimmed.isEmpty()) return emptyList()
		val url = buildListUrl(1, defaultSortOrder, MediaListFilter(query = trimmed))
		val html = fetchPage(url) ?: return emptyList()
		val doc = Jsoup.parse(html, url.toString())
		return doc.select("li.TPostMv")
			.asSequence()
			.mapNotNull { card ->
				val media = parseCard(card, url) ?: return@mapNotNull null
				MediaSearchSuggestion(media = media, subtitle = parseCardSubtitle(card))
			}
			.distinctBy { it.media.url }
			.toList()
	}

	private fun parseCardSubtitle(card: Element): String? {
		val episode = parseCardEpisodeLabel(card.selectFirst(".mli-eps")?.text())
		val quality = card.selectFirst(".Qlty")?.text()?.trim()?.takeIf { it.isNotEmpty() }
		return listOfNotNull(episode, quality)
			.takeIf { it.isNotEmpty() }
			?.joinToString(" • ")
	}

	private fun parseCardEpisodeLabel(raw: String?): String? {
		val text = raw?.trim().orEmpty()
		if (text.isEmpty()) return null
		val compact = text.replace(Regex("\\s+"), " ").uppercase(Locale.ROOT)
		if (compact == "HOÀN TẤT" || compact == "HOÀNTẤT") return "Hoàn tất"
		val digits = Regex("^TẬP\\s*(\\d+)$").find(compact)?.groupValues?.getOrNull(1)
		if (digits != null) return "Tập $digits"
		return text.lowercase(Locale.ROOT).replaceFirstChar { it.titlecase(Locale.ROOT) }
	}

	// endregion

	// region details

	override suspend fun getDetails(media: Media): Media {
		val resolvedPath = resolvePath(media.url)
			?: throw IllegalArgumentException("Unsupported media url: ${media.url}")
		val filmPath = resolvedPath.trimEnd('/') + "/"
		val filmUrl = resolveUrl(filmPath)
			?: throw IllegalArgumentException("Unsupported media url: ${media.url}")
		val html = fetchPage(filmUrl) ?: throw IOException("Film page not found: ${media.url}")
		val doc = Jsoup.parse(html, filmUrl.toString())
		val article = doc.selectFirst("article.TPost.Single") ?: doc
		val infoRoot = doc.selectFirst("div.MovieInfo.TPost.Single") ?: doc.selectFirst(".MovieInfo") ?: article

		val title = article.selectFirst("h1.Title")?.text()?.trim().orEmpty()
			.ifEmpty { media.title }
		val altTitles = parseAltTitles(article, title)
		val ogImages = parseOgImages(doc)
		val poster = (article.selectFirst(".Image figure img") ?: article.selectFirst(".Image img"))
			?.src()?.let { normalizeUrl(it, filmUrl) }
			?: ogImages.firstOrNull { it.contains("/poster/") }
		val banner = article.selectFirst("img.TPostBg")?.src()?.let { normalizeUrl(it, filmUrl) }
			?: ogImages.firstOrNull { it.contains("/banner/") }
		val description = article.selectFirst(".Description")?.text()?.trim()?.takeIf { it.isNotEmpty() }
		val rating = parseRating(doc)?.let { (it / 10f).coerceIn(0f, 1f) }?.takeIf { it > 0f }
			?: media.rating
		val tags = parseInfoTags(infoRoot).ifEmpty { media.tags }
		val authors = parseDirectors(infoRoot)
		val state = parseState(parseStatus(infoRoot)) ?: media.state
		val episodes = loadEpisodes(filmUrl, filmPath, article)

		return media.copy(
			title = title,
			altTitles = altTitles.ifEmpty { media.altTitles },
			description = description ?: media.description,
			rating = rating,
			coverUrl = poster ?: banner ?: media.coverUrl,
			largeCoverUrl = banner ?: poster ?: media.largeCoverUrl,
			tags = tags,
			state = state,
			authors = authors.ifEmpty { media.authors },
			episodes = episodes,
		)
	}

	private fun parseAltTitles(article: Element, title: String): Set<String> {
		val subTitle = article.selectFirst("h2.SubTitle")?.text()?.trim().orEmpty()
		if (subTitle.isEmpty()) return emptySet()
		return subTitle.split(',')
			.map { it.trim() }
			.filter { it.isNotEmpty() && !it.equals(title, ignoreCase = true) }
			.toCollection(LinkedHashSet())
	}

	private fun parseOgImages(doc: Document): List<String> =
		doc.select("meta[property=og:image], meta[name=og:image]")
			.mapNotNull { meta -> meta.attrOrNull("content")?.let { normalizeUrl(it) } }

	private fun parseRating(doc: Document): Float? {
		for (selector in listOf("#average_score", "#score_current")) {
			val element = doc.selectFirst(selector) ?: continue
			val text = (element.attrOrNull("value") ?: element.text()).trim().replace(',', '.')
			NUMBER_REGEX.find(text)?.value?.toFloatOrNull()?.let { return it }
		}
		for (script in doc.select("script[type=application/ld+json]")) {
			val raw = script.data().ifBlank { script.html() }
			val json = runCatching { JSONObject(raw) }.getOrNull() ?: continue
			findRatingValue(json)?.let { return it }
		}
		return null
	}

	private fun findRatingValue(json: JSONObject): Float? {
		json.optJSONObject("aggregateRating")?.stringOrNull("ratingValue")?.toFloatOrNull()?.let { return it }
		for (key in listOf("@graph", "mainEntity", "itemReviewed")) {
			val nested = json.optJSONObject(key) ?: continue
			findRatingValue(nested)?.let { return it }
		}
		return null
	}

	private fun parseInfoTags(article: Element): Set<MediaTag> {
		val result = LinkedHashMap<String, MediaTag>()
		for (a in article.select("ul.InfoList a[href*=\"/the-loai/\"]")) {
			val slug = extractGenreSlug(a.attr("href")) ?: continue
			if (slug == "anime-bo") continue
			val title = a.text().trim()
			if (title.isNotEmpty() && slug !in result) {
				result[slug] = MediaTag(title = title, key = slug, source = source)
			}
		}
		return result.values.toSet()
	}

	private fun parseInfoValue(article: Element, label: String): String? {
		for (li in article.select("ul.InfoList li")) {
			val strong = li.selectFirst("strong") ?: continue
			val strongText = strong.text().trim()
			if (!strongText.removeSuffix(":").trim().equals(label, ignoreCase = true)) continue
			val value = li.text().trim().removePrefix(strongText).trim().removePrefix(":").trim()
			if (value.isNotEmpty()) return value
		}
		return null
	}

	private fun parseStatus(article: Element): String? = parseInfoValue(article, "Trạng thái")

	private fun parseDirectors(article: Element): Set<String> {
		val value = parseInfoValue(article, "Đạo diễn") ?: return emptySet()
		return value.split(',')
			.map { it.trim() }
			.filter { it.isNotEmpty() }
			.toCollection(LinkedHashSet())
	}

	// endregion

	// region episodes

	private suspend fun loadEpisodes(filmUrl: HttpUrl, filmPath: String, article: Element): List<Episode> {
		val watchUrl = resolveUrl(filmPath.trimEnd('/') + "/xem-phim.html")
		val fromWatchPage = if (watchUrl != null) {
			attempt {
				fetchPage(watchUrl, referer = filmUrl.toString())?.let { html ->
					parseEpisodeAnchors(Jsoup.parse(html, watchUrl.toString()), WATCH_PAGE_EPISODE_SELECTORS)
				}.orEmpty()
			}.orEmpty()
		} else {
			emptyList()
		}
		val raw = fromWatchPage.ifEmpty {
			parseEpisodeAnchors(article, FILM_PAGE_EPISODE_SELECTORS)
		}
		return buildEpisodeList(raw)
	}

	private fun parseEpisodeAnchors(root: Element, selectors: List<String>): List<RawEpisode> {
		val anchors = selectors.asSequence()
			.map { selector -> root.select(selector) }
			.firstOrNull { it.isNotEmpty() }
			?: return emptyList()
		val result = ArrayList<RawEpisode>(anchors.size)
		for (anchor in anchors) {
			val href = anchor.attrOrNull("href") ?: continue
			val path = resolvePath(href) ?: continue
			if (!path.startsWith("/phim/")) continue
			val titleAttr = anchor.attrOrNull("title").orEmpty()
			val text = anchor.text().trim()
			result.add(
				RawEpisode(
					path = path,
					number = parseEpisodeNumber(titleAttr, text, path),
					titleAttr = titleAttr,
					text = text,
				),
			)
		}
		return result
	}

	private fun buildEpisodeList(raw: List<RawEpisode>): List<Episode> {
		if (raw.isEmpty()) return emptyList()
		val uniqueByUrl = LinkedHashMap<String, RawEpisode>()
		for (episode in raw) {
			uniqueByUrl.putIfAbsent(episode.path, episode)
		}
		val sorted = uniqueByUrl.values.sortedWith(
			compareBy<RawEpisode> { it.number == 0f }.thenBy { it.number },
		)
		val seenNumbers = HashSet<Int>()
		val result = ArrayList<Episode>(sorted.size)
		for (episode in sorted) {
			if (episode.number > 0f) {
				val numberKey = Math.round(episode.number * 1000f)
				if (!seenNumbers.add(numberKey)) continue
			}
			result.add(
				Episode(
					id = generateUid(source, episode.path),
					title = buildEpisodeTitle(episode.number, episode.titleAttr, episode.text),
					number = episode.number,
					url = episode.path,
					uploadDate = 0L,
					duration = null,
					source = source,
				),
			)
		}
		return result
	}

	// endregion

	// region video

	override suspend fun getVideoServers(episode: Episode): List<VideoServer> {
		val episodeUrl = resolveUrl(episode.url) ?: return emptyList()
		return attempt {
			val episodeId = resolveEpisodeId(episodeUrl) ?: return@attempt emptyList()
			val servers = loadBackupServers(episodeId, episodeUrl)
			val defaultId = servers.firstOrNull { it.id == DEFAULT_SERVER_ID }?.id
				?: servers.firstOrNull()?.id
			servers.map { server ->
				VideoServer(
					id = server.id,
					name = server.name,
					default = server.id == defaultId,
				)
			}
		}.orEmpty()
	}

	override suspend fun getVideoSources(episode: Episode): List<VideoSource> =
		getVideoSources(episode, null)

	override suspend fun getVideoSources(episode: Episode, serverId: String?): List<VideoSource> {
		val episodeUrl = resolveUrl(episode.url) ?: return emptyList()
		return attempt {
			if (serverId == null) {
				resolveVideoSources(episodeUrl)
			} else {
				resolveVideoSourcesForServer(episodeUrl, serverId)
			}
		}.orEmpty()
	}

	private suspend fun resolveVideoSources(episodeUrl: HttpUrl): List<VideoSource> {
		val html = fetchPage(episodeUrl, referer = urlBuilder().build().toString()) ?: return emptyList()
		val doc = Jsoup.parse(html, episodeUrl.toString())
		val thumbnail = doc.selectFirst("meta[property=og:image]")
			?.attrOrNull("content")
			?.let { normalizeUrl(it, episodeUrl) }

		val direct = LinkedHashMap<String, String>()
		val candidates = LinkedHashSet<String>()

		extractJsonObject(html, PLAYER_DATA_MARKER)?.let { json ->
			consumePlayerResponse(json, episodeUrl, direct, candidates)
		}

		val hash = EP_HASH_REGEX.find(html)?.groupValues?.get(1).orEmpty()
		val episodeId = EP_ID_REGEX.find(html)?.groupValues?.get(1)
			?: FILM_EPISODE_ID_REGEX.find(html)?.groupValues?.get(1)

		if (direct.isEmpty() && hash.isNotEmpty() && episodeId != null) {
			postAjaxPlayer(linkedMapOf("link" to hash, "id" to episodeId), episodeUrl)?.let { json ->
				consumePlayerResponse(json, episodeUrl, direct, candidates)
			}
		}
		if (direct.isNotEmpty()) {
			return buildSources(direct, thumbnail)
		}

		val triedCandidates = HashSet<String>()
		val probed = LinkedHashMap<String, String>()
		probeCandidates(candidates, triedCandidates, episodeUrl, probed)
		if (probed.isNotEmpty()) {
			return buildSources(probed, thumbnail)
		}

		if (episodeId != null) {
			val backupDirect = LinkedHashMap<String, String>()
			val backupCandidates = LinkedHashSet<String>()
			collectBackupServers(episodeId, episodeUrl, backupDirect, backupCandidates)
			if (backupDirect.isNotEmpty()) {
				return buildSources(backupDirect, thumbnail)
			}
			probeCandidates(backupCandidates, triedCandidates, episodeUrl, probed)
			if (probed.isNotEmpty()) {
				return buildSources(probed, thumbnail)
			}
		}
		return emptyList()
	}

	private suspend fun resolveVideoSourcesForServer(
		episodeUrl: HttpUrl,
		serverId: String,
	): List<VideoSource> {
		val html = fetchPage(episodeUrl, referer = urlBuilder().build().toString()) ?: return emptyList()
		val doc = Jsoup.parse(html, episodeUrl.toString())
		val thumbnail = doc.selectFirst("meta[property=og:image]")
			?.attrOrNull("content")
			?.let { normalizeUrl(it, episodeUrl) }
		val episodeId = episodeIdFromUrl(episodeUrl) ?: episodeIdFromHtml(html) ?: return emptyList()
		val server = loadBackupServers(episodeId, episodeUrl)
			.firstOrNull { it.id == serverId }
			?: return emptyList()
		val direct = LinkedHashMap<String, String>()
		val candidates = LinkedHashSet<String>()
		postAjaxPlayer(server.toForm(), episodeUrl)?.let { json ->
			consumePlayerResponse(json, episodeUrl, direct, candidates)
		}
		if (direct.isNotEmpty()) {
			return buildSources(direct, thumbnail)
		}
		val tried = HashSet<String>()
		val probed = LinkedHashMap<String, String>()
		probeCandidates(candidates, tried, episodeUrl, probed)
		if (probed.isNotEmpty()) {
			return buildSources(probed, thumbnail)
		}
		return emptyList()
	}

	private fun consumePlayerResponse(
		json: JSONObject,
		base: HttpUrl,
		direct: MutableMap<String, String>,
		candidates: MutableSet<String>,
	) {
		val playTech = json.stringOrNull("playTech")?.lowercase(Locale.ROOT).orEmpty()
		when (val link = json.opt("link")) {
			is JSONArray -> {
				for (i in 0 until link.length()) {
					when (val item = link.opt(i)) {
						is JSONObject -> {
							val file = item.stringOrNull("file") ?: continue
							addDirectLink(file, item.stringOrNull("label"), base, direct)
						}
						is String -> addDirectLink(item, null, base, direct)
					}
				}
			}
			is String -> {
				val value = link.trim()
				if (value.isEmpty()) return
				val normalized = normalizeUrl(value, base)?.takeIf(::isHttpUrl) ?: return
				if (isDuEmbedUrl(normalized)) {
					direct.putIfAbsent(normalized, "")
					return
				}
				when (playTech) {
					"iframe", "embed", "trailer" -> {
						candidates.add(normalized)
					}
					else -> if (isDirectMediaUrl(value)) {
						addDirectLink(value, null, base, direct)
					}
				}
			}
			else -> Unit
		}
	}

	private fun addDirectLink(
		raw: String,
		label: String?,
		base: HttpUrl,
		direct: MutableMap<String, String>,
	) {
		val cleaned = raw.trim().replace("&http", "http")
		if (cleaned.isEmpty()) return
		val url = normalizeUrl(cleaned, base) ?: return
		if (!isHttpUrl(url)) return
		direct.putIfAbsent(url, label?.trim().orEmpty())
	}

	private suspend fun postAjaxPlayer(form: Map<String, String>, referer: HttpUrl): JSONObject? {
		val url = urlBuilder().addPathSegment("ajax").addPathSegment("player").build()
		val result = attempt {
			execute(url, referer = referer.toString(), form = form, ajax = true, timeoutMs = AJAX_TIMEOUT_MS)
		} ?: return null
		if (result.code !in 200..299) return null
		return runCatching { JSONObject(result.body) }.getOrNull()
	}

	private suspend fun collectBackupServers(
		episodeId: String,
		referer: HttpUrl,
		direct: MutableMap<String, String>,
		candidates: MutableSet<String>,
	) {
		for (server in loadBackupServers(episodeId, referer)) {
			val response = postAjaxPlayer(server.toForm(), referer) ?: continue
			consumePlayerResponse(response, referer, direct, candidates)
			if (direct.isNotEmpty()) return
		}
	}

	private suspend fun loadBackupServers(episodeId: String, referer: HttpUrl): List<BackupServer> {
		val now = System.currentTimeMillis()
		synchronized(serverListCacheLock) {
			serverListCache[episodeId]?.let { cached ->
				if (now - cached.at < SERVER_CACHE_TTL_MS) return cached.servers
				serverListCache.remove(episodeId)
			}
		}
		val listJson = postAjaxPlayer(linkedMapOf("episodeId" to episodeId, "backup" to "1"), referer)
			?: return emptyList()
		val html = listJson.stringOrNull("html") ?: return emptyList()
		val anchors = Jsoup.parse(html, referer.toString()).select("a[data-href]")
		val result = LinkedHashMap<String, BackupServer>()
		for (anchor in anchors) {
			val link = anchor.attrOrNull("data-href")?.trim().orEmpty()
			if (link.isEmpty()) continue
			val play = anchor.attrOrNull("data-play")?.trim().orEmpty()
			val dataId = anchor.attrOrNull("data-id")?.trim().orEmpty()
			val sv = anchor.attrOrNull("data-sv")?.trim()?.takeIf { it.isNotEmpty() } ?: "0"
			val id = "$dataId:$sv:$play"
			val name = anchor.text().trim().ifEmpty { "Server" }
			result.putIfAbsent(
				id,
				BackupServer(
					id = id,
					name = name,
					link = link,
					play = play,
					dataId = dataId,
					sv = sv,
				),
			)
		}
		val servers = result.values.toList()
		if (servers.isNotEmpty()) {
			synchronized(serverListCacheLock) {
				if (serverListCache.size >= MAX_CACHED_SERVERS && episodeId !in serverListCache) {
					serverListCache.entries.minByOrNull { it.value.at }?.key?.let { serverListCache.remove(it) }
				}
				serverListCache[episodeId] = CachedServerList(now, servers)
			}
		}
		return servers
	}

	private suspend fun resolveEpisodeId(episodeUrl: HttpUrl): String? {
		episodeIdFromUrl(episodeUrl)?.let { return it }
		val html = attempt { fetchPage(episodeUrl, referer = urlBuilder().build().toString()) } ?: return null
		return episodeIdFromHtml(html)
	}

	private fun episodeIdFromUrl(url: HttpUrl): String? =
		EPISODE_URL_ID_REGEX.find(url.encodedPath)?.groupValues?.get(1)

	private fun episodeIdFromHtml(html: String): String? =
		EP_ID_REGEX.find(html)?.groupValues?.get(1)
			?: FILM_EPISODE_ID_REGEX.find(html)?.groupValues?.get(1)

	private suspend fun probeCandidates(
		candidates: Collection<String>,
		tried: MutableSet<String>,
		referer: HttpUrl,
		found: MutableMap<String, String>,
	) {
		var attempts = 0
		for (candidate in candidates) {
			if (attempts >= MAX_EMBED_CANDIDATES) break
			if (!tried.add(candidate)) continue
			attempts++
			val urls = resolveEmbedCandidate(candidate, referer)
			if (urls.isNotEmpty()) {
				for (url in urls) {
					found.putIfAbsent(url, "")
				}
				break
			}
		}
	}

	private suspend fun resolveEmbedCandidate(candidate: String, referer: HttpUrl): List<String> {
		val normalized = normalizeUrl(candidate, referer) ?: return emptyList()
		if (!isHttpUrl(normalized)) return emptyList()
		if (isDuEmbedUrl(normalized)) return listOf(normalized)
		if (isDirectMediaUrl(normalized)) return listOf(normalized)
		val target = normalized.toHttpUrlOrNull() ?: return emptyList()
		val html = attempt {
			fetchPage(target, referer = referer.toString(), timeoutMs = EMBED_TIMEOUT_MS)
		} ?: return emptyList()
		val text = html.replace("\\/", "/").replace("\\u0026", "&")
		val result = LinkedHashSet<String>()
		for (match in HTTP_URL_REGEX.findAll(text)) {
			val url = match.value
				.trimEnd('.', ',', ';', ')', ']', '}', '"', '\'', '>')
				.replace("&amp;", "&")
			if (isDirectMediaUrl(url) || isDuEmbedUrl(url)) {
				result.add(url)
			}
		}
		return result.toList()
	}

	private suspend fun buildSources(urls: Map<String, String>, thumbnail: String?): List<VideoSource> {
		val result = ArrayList<VideoSource>(urls.size)
		for ((rawUrl, rawLabel) in urls) {
			val url = normalizeUrl(rawUrl) ?: continue
			if (!isHttpUrl(url)) continue
			val playableUrl = if (isDuEmbedUrl(url)) {
				resolveDuUrl(url)
			} else {
				url
			}
			val quality = rawLabel.trim().ifEmpty { inferQuality(playableUrl) }
			result.add(
				VideoSource(
					id = generateUid(source, url),
					url = playableUrl,
					quality = quality,
					format = formatOf(playableUrl),
					thumbnail = thumbnail,
					source = source,
				),
			)
		}
		return result
	}

	/**
	 * Resolves a DU player URL to a local decrypted playlist. Captcha errors are
	 * rethrown by [attempt] so the host app opens its WebView; any other failure
	 * keeps the original embed URL for the app's legacy fallback flow.
	 */
	private suspend fun resolveDuUrl(embedUrl: String): String {
		return attempt {
			DuResolver.resolve(
				embedUrl = embedUrl,
				client = context.httpClient,
				userAgent = config[userAgentKey],
				source = source,
			)
		} ?: embedUrl
	}

	override suspend fun getVideoUrl(page: VideoSource): String = page.url.toAbsoluteUrl(domain)

	/**
	 * The Usanami player resolves playable streams through [getPages] /
	 * [getPageUrl] rather than [getVideoSources] directly, so expose every
	 * [VideoSource] as a page.
	 */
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

	override suspend fun getPageUrl(page: MediaPage): String = page.url.toAbsoluteUrl(domain)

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
			}.orEmpty()
			if (genres.isNotEmpty()) {
				genresCache.set(genres)
			}
			genres
		}
	}

	private fun parseGenres(doc: Document): List<Pair<String, String>> {
		val result = LinkedHashMap<String, String>()
		for (a in doc.select("a[href*=\"/the-loai/\"]")) {
			val slug = extractGenreSlug(a.attr("href")) ?: continue
			val title = a.text().trim()
			if (title.isNotEmpty() && slug !in result) {
				result[slug] = title
			}
		}
		return result.map { (slug, title) -> title to slug }
	}

	// endregion

	// region network helpers

	private suspend fun execute(
		url: HttpUrl,
		referer: String? = null,
		form: Map<String, String>? = null,
		ajax: Boolean = false,
		timeoutMs: Long? = null,
	): FetchResult {
		var last: FetchResult? = null
		for (attemptIndex in 0 until MAX_FETCH_ATTEMPTS) {
			val headers = Headers.Builder()
				.add("User-Agent", config[userAgentKey])
				.add("Accept-Language", ACCEPT_LANGUAGE)
				.add("Accept", if (form == null) ACCEPT_HTML else ACCEPT_JSON)
			if (referer != null) {
				headers.set("Referer", referer)
			}
			if (ajax) {
				headers.set("X-Requested-With", "XMLHttpRequest")
				headers.set("Origin", "https://$domain")
			}
			cookieHeaderFor(url)?.let { headers.set("Cookie", it) }

			val builder = Request.Builder()
				.url(url)
				.headers(headers.build())
				.tag(MediaSource::class.java, source)
			if (form == null) {
				builder.get()
			} else {
				val body = FormBody.Builder()
				form.forEach { (name, value) -> body.add(name, value) }
				builder.post(body.build())
			}

			val call = context.httpClient.newCall(builder.build())
			if (timeoutMs != null) {
				call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
			}
			val response = call.await()
			captureCookies(response)
			val code = response.code
			val body = response.parseRaw()
			val result = FetchResult(code = code, body = body, url = url.toString())
			if (code == 403 && isRocketLoaderPage(body)) {
				last = result
				continue
			}
			return result
		}
		return last ?: throw IOException("Failed to fetch $url")
	}

	private fun captureCookies(response: Response) {
		var current: Response? = response
		var depth = 0
		while (current != null && depth < MAX_REDIRECT_CHAIN) {
			storeCookies(current.headers("Set-Cookie"))
			current = current.priorResponse
			depth++
		}
	}

	private fun storeCookies(headers: List<String>) {
		if (headers.isEmpty()) return
		synchronized(cookieLock) {
			for (header in headers) {
				val pair = header.substringBefore(';').trim()
				val separator = pair.indexOf('=')
				if (separator <= 0) continue
				val name = pair.substring(0, separator).trim()
				val value = pair.substring(separator + 1).trim()
				if (name.isEmpty()) continue
				if (value.isEmpty() || value.equals("deleted", ignoreCase = true) || header.contains("Max-Age=0", ignoreCase = true)) {
					cookies.remove(name)
				} else {
					cookies[name] = value
				}
			}
		}
	}

	private fun cookieHeaderFor(url: HttpUrl): String? {
		val host = url.host.lowercase(Locale.ROOT)
		val site = domain.lowercase(Locale.ROOT)
		if (host != site && !host.endsWith(".$site")) return null
		return synchronized(cookieLock) {
			val merged = LinkedHashMap(cookies)
			// The host app shares its CookieJar with its WebView. Cookies obtained there
			// (notably cf_clearance after solving a captcha) must be sent even though this
			// parser sets an explicit Cookie header for the site domain.
			runCatching { context.cookieJar.loadForRequest(url) }.getOrNull()?.forEach { cookie ->
				merged[cookie.name] = cookie.value
			}
			if (merged.isEmpty()) {
				null
			} else {
				merged.entries.joinToString("; ") { (name, value) -> "$name=$value" }
			}
		}
	}

	private suspend fun fetchPage(
		url: HttpUrl,
		referer: String? = null,
		timeoutMs: Long? = null,
	): String? {
		val result = execute(url, referer = referer, timeoutMs = timeoutMs)
		if (result.code == 404 || result.code == 410) return null
		if (result.code !in 200..299) throw IOException("HTTP ${result.code} when fetching ${result.url}")
		return result.body
	}

	private fun resolveUrl(input: String): HttpUrl? {
		val trimmed = input.trim()
		if (trimmed.isEmpty()) return null
		return urlBuilder().build().resolve(trimmed) ?: trimmed.toHttpUrlOrNull()
	}

	private fun resolvePath(href: String): String? {
		val resolved = resolveUrl(href) ?: return null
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
			val parent = current
			val cause = parent.cause
			current = if (cause !== parent) cause else null
			depth++
		}
		return false
	}

	// endregion

	private data class FetchResult(val code: Int, val body: String, val url: String)

	private data class RawEpisode(val path: String, val number: Float, val titleAttr: String, val text: String)

	private data class BackupServer(
		val id: String,
		val name: String,
		val link: String,
		val play: String,
		val dataId: String,
		val sv: String,
	) {
		fun toForm(): Map<String, String> = linkedMapOf(
			"link" to link,
			"play" to play,
			"id" to dataId,
			"sv" to sv,
			"backuplinks" to "1",
		)
	}

	private data class CachedServerList(val at: Long, val servers: List<BackupServer>)

	private companion object {
		const val DU_EMBED_HOST = "stream.googleapiscdn.com"
		val DU_EMBED_PATH_REGEX = Regex("^/player/[0-9a-fA-F]{64}/?$")

		const val PAGE_SIZE = 30
		const val MAX_FETCH_ATTEMPTS = 4
		const val MAX_REDIRECT_CHAIN = 10
		const val MAX_EMBED_CANDIDATES = 3
		const val AJAX_TIMEOUT_MS = 15_000L
		const val EMBED_TIMEOUT_MS = 8_000L
		const val SERVER_CACHE_TTL_MS = 5 * 60_000L
		const val MAX_CACHED_SERVERS = 16
		const val DEFAULT_SERVER_ID = "0:0:api"

		const val FORMAT_HLS = "hls"
		const val FORMAT_MP4 = "mp4"
		const val FORMAT_DASH = "dash"
		const val DEFAULT_QUALITY = "auto"
		const val PLAYER_DATA_MARKER = "window.PLAYER_DATA"
		const val ACCEPT_LANGUAGE = "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7"
		const val ACCEPT_HTML = "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8"
		const val ACCEPT_JSON = "application/json, text/javascript, */*; q=0.01"
		const val MOBILE_USER_AGENT =
			"Mozilla/5.0 (Linux; Android 12; Pixel 6) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

		val WATCH_PAGE_EPISODE_SELECTORS = listOf(
			"ul.list-episode a[href]",
			"a.episode-link[href]",
			"a[href*=\"/tap-\"]",
		)

		val FILM_PAGE_EPISODE_SELECTORS = listOf(
			"a.episode-link[href]",
			"a[href*=\"/tap-\"]",
			"a[href*=\"/xem-phim-\"]",
		)

		val GENRE_SLUG_REGEX = Regex("[a-z0-9-]+")
		val EP_HASH_REGEX = Regex("""window\._epHash\s*=\s*['"]([^'"]*)['"]""")
		val EPISODE_URL_ID_REGEX = Regex("""-(\d+)\.html$""")
		val EP_ID_REGEX = Regex("""window\._epID\s*=\s*(\d+)""")
		val FILM_EPISODE_ID_REGEX = Regex("""filmInfo\.episodeID\s*=\s*parseInt\(\s*['"](\d+)['"]\s*\)""")
		val EPISODE_NUMBER_REGEX = Regex("""(?:Tập|Tap|Episode)\s*(\d+(?:[.,]\d+)?)""", RegexOption.IGNORE_CASE)
		val EPISODE_TITLE_REGEX = Regex("""^(?:Tập|Tap|Episode)\s+\S""", RegexOption.IGNORE_CASE)
		val URL_EPISODE_NUMBER_REGEX = Regex("""/tap-(\d+(?:[.,]\d+)?)-""")
		val NUMBER_REGEX = Regex("""\d+(?:[.,]\d+)?""")
		val HTTP_URL_REGEX = Regex("""https?://[^\s"'<>()\\]+""")
		val QUALITY_REGEX = Regex("""(\d{3,4})p""", RegexOption.IGNORE_CASE)

		fun SortOrder.toSiteSort(): String = when (this) {
			SortOrder.POPULARITY,
			SortOrder.POPULARITY_ASC,
			SortOrder.POPULARITY_HOUR,
			SortOrder.POPULARITY_TODAY,
			SortOrder.POPULARITY_WEEK,
			SortOrder.POPULARITY_MONTH,
			SortOrder.POPULARITY_YEAR,
			-> "view"

			SortOrder.RATING,
			SortOrder.RATING_ASC,
			-> "rating"

			SortOrder.ALPHABETICAL -> "nameaz"
			SortOrder.ALPHABETICAL_DESC -> "nameza"
			else -> "latest"
		}

		fun extractGenreSlug(href: String): String? {
			val marker = "/the-loai/"
			val index = href.indexOf(marker)
			if (index < 0) return null
			val slug = href.substring(index + marker.length)
				.substringBefore('/')
				.substringBefore('?')
				.substringBefore('#')
				.trim()
			return slug.takeIf { it.isNotEmpty() && GENRE_SLUG_REGEX.matches(it) }
		}

		fun parseState(status: String?): MediaState? {
			val text = status?.lowercase(Locale.ROOT) ?: return null
			return when {
				text.contains("sắp chiếu") || text.contains("sap chieu") || text.contains("upcoming") -> MediaState.UPCOMING
				text.contains("hoàn thành") || text.contains("hoan thanh") || text.contains("trọn bộ") ||
					text.contains("tron bo") || text.contains("completed") || text.contains("full") -> MediaState.FINISHED
				text.contains("tạm dừng") || text.contains("tam dung") || text.contains("on hold") || text.contains("paused") -> MediaState.PAUSED
				text.contains("đang chiếu") || text.contains("dang chieu") || text.contains("cập nhật") ||
					text.contains("cap nhat") || text.contains("ongoing") -> MediaState.ONGOING
				else -> null
			}
		}

		fun parseEpisodeNumber(titleAttr: String, text: String, path: String): Float {
			for (candidate in listOf(titleAttr, text)) {
				if (candidate.isBlank()) continue
				EPISODE_NUMBER_REGEX.find(candidate)?.groupValues?.get(1)?.replace(',', '.')?.toFloatOrNull()?.let { return it }
				candidate.trim().replace(',', '.').toFloatOrNull()?.let { return it }
			}
			URL_EPISODE_NUMBER_REGEX.find(path)?.groupValues?.get(1)?.replace(',', '.')?.toFloatOrNull()?.let { return it }
			return 0f
		}

		fun buildEpisodeTitle(number: Float, titleAttr: String, text: String): String? {
			val attr = titleAttr.trim()
			val label = text.trim()
			val attrIsLabel = attr.isNotEmpty() && !attr.startsWith("Xem phim", ignoreCase = true) && attr.length <= 48
			if (attrIsLabel && EPISODE_TITLE_REGEX.containsMatchIn(attr)) return attr
			if (number > 0f) {
				if (label.isNotEmpty() && label.length <= 32) {
					return if (label.all { it.isDigit() || it == '.' || it == ',' || it == '-' }) "Tập $label" else label
				}
				if (attrIsLabel) return attr
				return "Tập ${formatNumber(number)}"
			}
			if (attrIsLabel) return attr
			if (label.isNotEmpty() && label.length <= 24) return label
			return null
		}

		fun formatNumber(value: Float): String =
			if (value % 1f == 0f) value.toInt().toString() else value.toString()

		fun isRocketLoaderPage(body: String): Boolean {
			if (body.contains("Just a moment", ignoreCase = true) || body.contains("challenge-platform", ignoreCase = true)) {
				return false
			}
			return body.contains("rocket-loader", ignoreCase = true) ||
				(body.length < 2000 && body.contains("window.location.href", ignoreCase = true))
		}

		fun isHttpUrl(url: String): Boolean =
			url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true)

		fun isDirectMediaUrl(url: String): Boolean {
			val path = url.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
			return path.contains(".m3u8") || path.endsWith(".mp4") || path.endsWith(".mpd")
		}

		fun isDuEmbedUrl(rawUrl: String): Boolean {
			val url = rawUrl.toHttpUrlOrNull() ?: return false
			return url.host.equals(DU_EMBED_HOST, ignoreCase = true) &&
				DU_EMBED_PATH_REGEX.matches(url.encodedPath)
		}

		fun formatOf(url: String): String {
			val path = url.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
			return when {
				path.contains(".m3u8") || isDuEmbedUrl(url) -> FORMAT_HLS
				path.endsWith(".mp4") -> FORMAT_MP4
				path.endsWith(".mpd") -> FORMAT_DASH
				else -> DEFAULT_QUALITY
			}
		}

		fun inferQuality(url: String): String {
			val path = url.substringBefore('?').substringBefore('#')
			return QUALITY_REGEX.find(path)?.let { "${it.groupValues[1]}p" } ?: DEFAULT_QUALITY
		}

		fun extractJsonObject(text: String, marker: String): JSONObject? {
			val markerIndex = text.indexOf(marker)
			if (markerIndex < 0) return null
			val start = text.indexOf('{', markerIndex + marker.length)
			if (start < 0) return null
			var depth = 0
			var inString = false
			var escaped = false
			for (i in start until text.length) {
				val c = text[i]
				if (inString) {
					when {
						escaped -> escaped = false
						c == '\\' -> escaped = true
						c == '"' -> inString = false
					}
					continue
				}
				when (c) {
					'"' -> inString = true
					'{' -> depth++
					'}' -> {
						depth--
						if (depth == 0) {
							return runCatching { JSONObject(text.substring(start, i + 1)) }.getOrNull()
						}
					}
				}
			}
			return null
		}
	}
}

private fun JSONObject.stringOrNull(key: String): String? {
	if (!has(key) || isNull(key)) return null
	return optString(key).trim().takeIf { it.isNotEmpty() }
}