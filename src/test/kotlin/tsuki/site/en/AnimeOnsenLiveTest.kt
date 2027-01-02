package tsuki.site.en

import kotlinx.coroutines.runBlocking
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import tsuki.MediaLoaderContext
import tsuki.MediaParser
import tsuki.bitmap.Bitmap
import tsuki.bitmap.Rect
import tsuki.config.ConfigKey
import tsuki.config.MediaSourceConfig
import tsuki.model.ContentType
import tsuki.model.MangaParserSource
import tsuki.model.Media
import tsuki.model.MediaListFilter
import tsuki.model.MediaPage
import tsuki.model.MediaSource
import tsuki.model.MediaState
import tsuki.model.RATING_UNKNOWN
import tsuki.model.SortOrder
import tsuki.network.UserAgents
import tsuki.newParser
import tsuki.util.await
import java.util.concurrent.TimeUnit

private var aosFailures = 0

private fun aosCheck(name: String, condition: Boolean, details: String = "") {
	if (condition) {
		println("  PASS  $name${if (details.isEmpty()) "" else " — $details"}")
	} else {
		aosFailures++
		println("  FAIL  $name${if (details.isEmpty()) "" else " — $details"}")
	}
}

private class AosTestConfig : MediaSourceConfig {
	override fun <T> get(key: ConfigKey<T>): T = key.defaultValue
}

private class AosTestBitmap : Bitmap {
	override val width: Int = 1
	override val height: Int = 1
	override fun drawBitmap(sourceBitmap: Bitmap, src: Rect, dst: Rect) = Unit
}

/** Mirrors the app jar: returns an existing (stale) ao.session so the site omits Set-Cookie. */
private class AosStaleCookieJar : CookieJar {
	private val stale = Cookie.parse(
		"https://www.animeonsen.xyz/".toHttpUrl(),
		"ao.session=stale-cookie-value; Path=/",
	)!!

	override fun loadForRequest(url: HttpUrl): List<Cookie> =
		if (url.host.endsWith("animeonsen.xyz")) listOf(stale) else emptyList()

	override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = Unit
}

private class AosTestContext : MediaLoaderContext() {

	override val cookieJar: CookieJar = AosStaleCookieJar()

	override val httpClient: OkHttpClient = OkHttpClient.Builder()
		.cookieJar(cookieJar)
		.connectTimeout(20, TimeUnit.SECONDS)
		.readTimeout(40, TimeUnit.SECONDS)
		.callTimeout(60, TimeUnit.SECONDS)
		.build()

	override fun newParserInstance(source: MediaSource): MediaParser = MangaParserSource.ANIMEONSEN.newParser(this)

	override fun getParserSources(): List<MediaSource> = listOf(MangaParserSource.ANIMEONSEN)

	override suspend fun evaluateJs(script: String): String? = null

	override suspend fun evaluateJs(baseUrl: String, script: String): String? = null

	override fun getConfig(source: MediaSource): MediaSourceConfig = AosTestConfig()

	override fun getDefaultUserAgent(): String = UserAgents.CHROME_WINDOWS

	override fun redrawImageResponse(response: Response, redraw: (Bitmap) -> Bitmap): Response = response

	override fun createBitmap(width: Int, height: Int): Bitmap = AosTestBitmap()
}

private fun aosSeedMedia(contentId: String, title: String = "seed") = Media(
	id = contentId.hashCode().toLong(),
	title = title,
	altTitles = emptySet(),
	url = contentId,
	publicUrl = "https://www.animeonsen.xyz/details/$contentId",
	rating = 0f,
	contentRating = null,
	coverUrl = null,
	tags = emptySet(),
	state = null,
	authors = emptySet(),
	source = MangaParserSource.ANIMEONSEN,
)

private data class AosFetch(val code: Int, val contentType: String, val bytes: ByteArray)

private suspend fun aosFetch(client: OkHttpClient, url: String, range: String? = null): AosFetch {
	val builder = Request.Builder().url(url)
	if (range != null) builder.header("Range", range)
	return client.newCall(builder.build()).await().use { response ->
		AosFetch(response.code, response.header("Content-Type").orEmpty(), response.body.bytes())
	}
}

private suspend fun aosCheckStream(client: OkHttpClient, page: MediaPage): String {
	println("\n-- stream: AnimeOnsen --")
	val manifest = aosFetch(client, page.url)
	aosCheck("manifest HTTP 200", manifest.code == 200, "${manifest.code}")
	aosCheck("manifest content type is dash/xml", manifest.contentType.contains("dash+xml", ignoreCase = true) || manifest.contentType.contains("xml", ignoreCase = true), manifest.contentType)
	val manifestText = String(manifest.bytes, Charsets.UTF_8)
	aosCheck("manifest contains MPD + SegmentTemplate", manifestText.contains("<MPD") && manifestText.contains("SegmentTemplate"))
	aosCheck("manifest keeps relative template URLs", manifestText.contains("stream_init") && !manifestText.contains("https://cdn.animeonsen.xyz"))
	aosCheck("page url is loopback http", page.url.startsWith("http://127.0.0.1:"), page.url)
	aosCheck("page has subtitles", page.subtitles.isNotEmpty(), "${page.subtitles.size} tracks")

	val baseUrl = page.url.substringBeforeLast('/') + "/"
	val init = aosFetch(client, baseUrl + "stream_init0.m4s", range = "bytes=0-1023")
	aosCheck("init segment served via proxy", init.code in 200..206 && init.bytes.isNotEmpty(), "${init.code} ${init.bytes.size}b")
	val segment = aosFetch(client, baseUrl + "0-seg_00000001.m4s", range = "bytes=0-1023")
	aosCheck("media segment served via proxy", segment.code in 200..206 && segment.bytes.isNotEmpty(), "${segment.code} ${segment.bytes.size}b")

	val defaults = page.subtitles.filter { it.default }
	aosCheck("exactly one default subtitle", defaults.size == 1, defaults.joinToString { it.lang })
	val english = page.subtitles.firstOrNull { it.lang == "en-US" }
	aosCheck("English subtitle track exists and is labelled", english != null && english.label == "English", english?.label.orEmpty())
	if (english != null) {
		val sub = aosFetch(client, english.url)
		val text = String(sub.bytes, Charsets.UTF_8).removePrefix("\uFEFF")
		aosCheck("subtitle HTTP 200 via proxy", sub.code == 200, "${sub.code}")
		aosCheck("subtitle is ASS content", text.trimStart().startsWith("[Script Info]") && text.contains("[Events]"), "${sub.bytes.size}b")
		val ranged = aosFetch(client, english.url, range = "bytes=0-2047")
		aosCheck("subtitle range request works", ranged.code in 200..206 && ranged.bytes.isNotEmpty(), "${ranged.code} ${ranged.bytes.size}b")
	}
	return manifestText
}

fun main(): Unit = runBlocking {
	println("== AnimeOnsen live test ==")
	val context = AosTestContext()
	val parser = MangaParserSource.ANIMEONSEN.newParser(context)

	aosCheck("factory returns wrapper for AnimeOnsen", parser.source == MangaParserSource.ANIMEONSEN)
	aosCheck("title is AnimeOnsen", parser.source.title == "AnimeOnsen", parser.source.title)
	aosCheck("locale is all", parser.source.locale == "all", parser.source.locale)
	aosCheck("content type is ANIME", parser.source.contentType == ContentType.ANIME)
	aosCheck("domain resolves to www.animeonsen.xyz", parser.domain == "www.animeonsen.xyz", parser.domain)
	aosCheck(
		"sort orders contain NEWEST + RELEVANCE",
		parser.availableSortOrders.containsAll(listOf(SortOrder.NEWEST, SortOrder.RELEVANCE)),
	)
	aosCheck("search is supported", parser.filterCapabilities.isSearchSupported)

	println("\n-- filter options --")
	val options = parser.getFilterOptions()
	val tags = options.availableTags
	aosCheck("filter options tags loaded", tags.size >= 50, "${tags.size} tags")
	val action = tags.firstOrNull { it.key == "action" }
	val isekai = tags.firstOrNull { it.key == "isekai" }
	aosCheck("action maps to Action", action?.title == "Action", action?.title.orEmpty())
	aosCheck("isekai maps to Isekai", isekai?.title == "Isekai", isekai?.title.orEmpty())
	aosCheck("slice-of-life maps to Slice of Life", tags.firstOrNull { it.key == "slice-of-life" }?.title == "Slice of Life")
	println("    sample: " + tags.take(5).joinToString { "${it.title}=${it.key}" })

	println("\n-- list: newest page 1 --")
	val page1 = parser.getList(offset = 0, order = SortOrder.NEWEST, filter = MediaListFilter.EMPTY)
	aosCheck("page 1 has 30 items", page1.size == 30, "${page1.size}")
	val first = page1.firstOrNull()
	aosCheck("first item has title", first != null && first.title.isNotBlank(), first?.title.orEmpty())
	aosCheck("first item url is a content id", first != null && first.url.isNotBlank() && !first.url.contains('/'), first?.url.orEmpty())
	aosCheck("first item has details publicUrl", first?.publicUrl?.startsWith("https://www.animeonsen.xyz/details/") == true, first?.publicUrl.orEmpty())
	aosCheck("first item has https cover", first?.coverUrl?.startsWith("https://api.animeonsen.xyz/v4/image/210x300/") == true, first?.coverUrl.orEmpty())
	aosCheck("ids are unique", page1.map { it.id }.toSet().size == page1.size)
	aosCheck("ratings are unknown on cards", page1.all { it.rating == RATING_UNKNOWN })
	aosCheck("cards have alt titles", page1.any { it.altTitles.isNotEmpty() })
	println("    first 3: " + page1.take(3).joinToString(" | ") { it.title })

	println("\n-- list: newest page 2 --")
	val page2 = parser.getList(offset = 30, order = SortOrder.NEWEST, filter = MediaListFilter.EMPTY)
	aosCheck("page 2 has 30 items", page2.size == 30, "${page2.size}")
	aosCheck("page 2 disjoint from page 1", page2.none { p -> page1.any { it.url == p.url } })
	aosCheck("page 2 ids unique", page2.map { it.id }.toSet().size == page2.size)
	println("    first: " + page2.firstOrNull()?.title)

	println("\n-- list: genre tag --")
	val actionTag = action ?: tags.first()
	val actionPage1 = parser.getList(
		offset = 0,
		order = SortOrder.NEWEST,
		filter = MediaListFilter(tags = setOf(actionTag)),
	)
	aosCheck("action genre returns 30 items", actionPage1.size == 30, "${actionPage1.size}")
	aosCheck("action genre ids unique", actionPage1.map { it.id }.toSet().size == actionPage1.size)
	val actionPage2 = parser.getList(
		offset = 30,
		order = SortOrder.NEWEST,
		filter = MediaListFilter(tags = setOf(actionTag)),
	)
	aosCheck("action genre page 2 disjoint", actionPage2.isNotEmpty() && actionPage2.none { p -> actionPage1.any { it.url == p.url } }, "${actionPage2.size} items")
	println("    first 2: " + actionPage1.take(2).joinToString(" | ") { it.title })

	println("\n-- search --")
	val searched = parser.getList(
		offset = 0,
		order = SortOrder.RELEVANCE,
		filter = MediaListFilter(query = "one punch man"),
	)
	aosCheck("search returns results", searched.isNotEmpty(), "${searched.size}")
	aosCheck("search contains One Punch Man", searched.any { it.title.contains("One Punch Man", ignoreCase = true) || it.altTitles.any { t -> t.contains("One Punch Man", ignoreCase = true) } })
	aosCheck("search items have https cover", searched.all { it.coverUrl?.startsWith("https://api.animeonsen.xyz/v4/image/210x300/") == true })
	aosCheck("search ids unique", searched.map { it.id }.toSet().size == searched.size)
	val broadPage1 = parser.getList(offset = 0, order = SortOrder.RELEVANCE, filter = MediaListFilter(query = "the"))
	val broadPage2 = parser.getList(offset = 30, order = SortOrder.RELEVANCE, filter = MediaListFilter(query = "the"))
	aosCheck("broad search page 1 has 30 items", broadPage1.size == 30, "${broadPage1.size}")
	aosCheck("broad search page 2 disjoint", broadPage2.isNotEmpty() && broadPage2.none { p -> broadPage1.any { it.url == p.url } }, "${broadPage2.size} items")
	println("    first: " + searched.take(3).joinToString(" | ") { it.title })

	println("\n-- details: Sudachi no Maoujou --")
	val sudachi = parser.getDetails(aosSeedMedia("Y7lNTw7CG5Doh00H"))
	aosCheck("title resolved", sudachi.title == "The Fledgling Demon Lord's Starter Shop", sudachi.title)
	aosCheck("altTitles contain original title", sudachi.altTitles.any { it.contains("Sudachi no Maoujou", ignoreCase = true) }, sudachi.altTitles.joinToString())
	aosCheck("cover is api image", sudachi.coverUrl == "https://api.animeonsen.xyz/v4/image/210x300/Y7lNTw7CG5Doh00H", sudachi.coverUrl.orEmpty())
	aosCheck("largeCover is api backdrop", sudachi.largeCoverUrl?.startsWith("https://api.animeonsen.xyz/v4/image/1200x360/") == true, sudachi.largeCoverUrl.orEmpty())
	aosCheck("description not blank", !sudachi.description.isNullOrBlank(), "${sudachi.description?.length} chars")
	aosCheck("rating within 0..1 and > 0.5", sudachi.rating > 0.5f && sudachi.rating <= 1f, "${sudachi.rating}")
	aosCheck("state is ONGOING", sudachi.state == MediaState.ONGOING, sudachi.state?.name.orEmpty())
	val sudachiTags = sudachi.tags.map { it.key }
	aosCheck("tags include action + fantasy + shounen", sudachiTags.containsAll(listOf("action", "fantasy", "shounen")), sudachiTags.joinToString())
	val episodes = sudachi.episodes.orEmpty()
	aosCheck("one episode loaded", episodes.size == 1, "${episodes.size} eps")
	val firstEpisode = episodes.firstOrNull()
	aosCheck("episode number is 1", firstEpisode?.number == 1f, "${firstEpisode?.number}")
	aosCheck("episode title is No Returns?", firstEpisode?.title == "No Returns?", firstEpisode?.title.orEmpty())
	aosCheck("episode url is contentId/episodeKey", firstEpisode?.url == "Y7lNTw7CG5Doh00H/1", firstEpisode?.url.orEmpty())

	println("\n-- details: multi-episode (Demons' Crest) --")
	val demons = parser.getDetails(aosSeedMedia("xLTw6KP0kJC5eFRm"))
	val demonEpisodes = demons.episodes.orEmpty()
	aosCheck("multi-episode list loaded", demonEpisodes.size >= 2, "${demonEpisodes.size} eps")
	aosCheck("episodes ascending by number", demonEpisodes.zipWithNext().all { (a, b) -> a.number <= b.number })
	aosCheck("episodes numbered from 1", demonEpisodes.firstOrNull()?.number == 1f && demonEpisodes.lastOrNull()?.number == demonEpisodes.size.toFloat())
	aosCheck("episode ids unique", demonEpisodes.map { it.id }.toSet().size == demonEpisodes.size)
	aosCheck("episode titles not blank", demonEpisodes.all { !it.title.isNullOrBlank() })
	println("    sample: " + demonEpisodes.take(3).joinToString(" | ") { "${it.number}:${it.title}" })

	println("\n-- video sources --")
	val sources = parser.getVideoSources(firstEpisode ?: error("no episode"))
	aosCheck("one DASH source resolved", sources.size == 1 && sources[0].format == "dash", sources.joinToString { "${it.quality}:${it.format}" })
	val source = sources.firstOrNull()
	aosCheck("quality detected from manifest", source != null && Regex("\\d+p").matches(source.quality), source?.quality.orEmpty())
	aosCheck("source url is loopback manifest", source?.url?.startsWith("http://127.0.0.1:") == true && source.url.endsWith("manifest.mpd"), source?.url.orEmpty())
	aosCheck("source carries subtitle tracks", source != null && source.subtitles.isNotEmpty(), "${source?.subtitles?.size} tracks")

	println("\n-- pages + local proxy --")
	val pages = parser.getPages(firstEpisode ?: error("no episode"))
	aosCheck("one page exposed", pages.size == 1, "${pages.size}")
	val page = pages.firstOrNull()
	if (page != null) {
		aosCheck("getPageUrl returns local url unchanged", parser.getPageUrl(page) == page.url)
		aosCheck("getVideoUrl returns local url unchanged", source != null && parser.getVideoUrl(source) == source.url)
		aosCheck("page keeps subtitles", page.subtitles.size == source?.subtitles?.size)
		aosCheckStream(context.httpClient, page)
	}

	println("\n== AnimeOnsen live test: ${if (aosFailures == 0) "ALL PASSED" else "$aosFailures FAILED"} ==")
	if (aosFailures > 0) kotlin.system.exitProcess(1)
}
