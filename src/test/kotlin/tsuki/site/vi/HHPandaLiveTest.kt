package tsuki.site.vi

import kotlinx.coroutines.runBlocking
import okhttp3.CookieJar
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

private var hhpFailures = 0

private fun hhpCheck(name: String, condition: Boolean, details: String = "") {
	if (condition) {
		println("  PASS  $name${if (details.isEmpty()) "" else " — $details"}")
	} else {
		hhpFailures++
		println("  FAIL  $name${if (details.isEmpty()) "" else " — $details"}")
	}
}

private class HhpTestConfig : MediaSourceConfig {
	override fun <T> get(key: ConfigKey<T>): T = key.defaultValue
}

private class HhpTestBitmap : Bitmap {
	override val width: Int = 1
	override val height: Int = 1
	override fun drawBitmap(sourceBitmap: Bitmap, src: Rect, dst: Rect) = Unit
}

private class HhpTestContext : MediaLoaderContext() {

	override val cookieJar: CookieJar = CookieJar.NO_COOKIES

	override val httpClient: OkHttpClient = OkHttpClient.Builder()
		.cookieJar(cookieJar)
		.connectTimeout(20, TimeUnit.SECONDS)
		.readTimeout(40, TimeUnit.SECONDS)
		.callTimeout(60, TimeUnit.SECONDS)
		.build()

	override fun newParserInstance(source: MediaSource): MediaParser = MangaParserSource.HHPANDA.newParser(this)

	override fun getParserSources(): List<MediaSource> = listOf(MangaParserSource.HHPANDA)

	override suspend fun evaluateJs(script: String): String? = null

	override suspend fun evaluateJs(baseUrl: String, script: String): String? = null

	override fun getConfig(source: MediaSource): MediaSourceConfig = HhpTestConfig()

	override fun getDefaultUserAgent(): String = UserAgents.CHROME_WINDOWS

	override fun redrawImageResponse(response: Response, redraw: (Bitmap) -> Bitmap): Response = response

	override fun createBitmap(width: Int, height: Int): Bitmap = HhpTestBitmap()
}

private fun hhpSeedMedia(path: String, title: String = "seed") = Media(
	id = path.hashCode().toLong(),
	title = title,
	altTitles = emptySet(),
	url = path,
	publicUrl = "https://hhpanda.st" + path,
	rating = 0f,
	contentRating = null,
	coverUrl = null,
	tags = emptySet(),
	state = null,
	authors = emptySet(),
	source = MangaParserSource.HHPANDA,
)

private data class HhpFetch(val code: Int, val contentType: String, val bytes: ByteArray)

private suspend fun hhpFetch(client: OkHttpClient, url: String, range: String? = null): HhpFetch {
	val builder = Request.Builder().url(url)
	if (range != null) builder.header("Range", range)
	return client.newCall(builder.build()).await().use { response ->
		HhpFetch(response.code, response.header("Content-Type").orEmpty(), response.body.bytes())
	}
}

private suspend fun hhpCheckStream(client: OkHttpClient, label: String, page: MediaPage): String {
	println("\n-- stream: $label --")
	hhpCheck("$label page url is loopback http", page.url.startsWith("http://127.0.0.1:"), page.url)
	hhpCheck("$label page has no subtitles", page.subtitles.isEmpty())
	val master = hhpFetch(client, page.url)
	hhpCheck("$label master HTTP 200", master.code == 200, "${master.code}")
	val masterText = String(master.bytes, Charsets.UTF_8)
	hhpCheck("$label master contains #EXTM3U", masterText.contains("#EXTM3U"))
	hhpCheck("$label master rewritten to local variants", masterText.contains("/m/"))
	val variantRef = masterText.lines().map { it.trim() }
		.firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
	hhpCheck("$label master has variant", variantRef != null, variantRef.orEmpty())
	if (variantRef == null) return masterText
	val variantUrl = page.url.toHttpUrl().resolve(variantRef)?.toString().orEmpty()
	val variant = hhpFetch(client, variantUrl)
	val variantText = String(variant.bytes, Charsets.UTF_8)
	hhpCheck("$label media HTTP 200", variant.code == 200, "${variant.code}")
	hhpCheck("$label media contains #EXTINF", variantText.contains("#EXTINF"))
	val keyLine = variantText.lineSequence().firstOrNull { it.contains("#EXT-X-KEY") && it.contains("URI=") }
	val keyUri = keyLine?.substringAfter("URI=")?.substringBefore(',')?.trim()?.trim('"').orEmpty()
	hhpCheck("$label media key rewritten local", keyUri.startsWith("/"), keyUri)
	if (keyUri.startsWith("/")) {
		val keyUrl = variantUrl.toHttpUrl().resolve(keyUri)?.toString().orEmpty()
		val key = hhpFetch(client, keyUrl)
		hhpCheck("$label key served 16 bytes", key.code == 200 && key.bytes.size == 16, "${key.code} ${key.bytes.size}")
	}
	val segmentRef = variantText.lines().map { it.trim() }
		.firstOrNull { it.startsWith("http") }
	hhpCheck("$label segment is absolute https", segmentRef != null && segmentRef.startsWith("https://"), segmentRef.orEmpty())
	if (segmentRef != null) {
		val segment = hhpFetch(client, segmentRef, range = "bytes=0-1023")
		hhpCheck("$label segment range request works", segment.code == 206 && segment.bytes.isNotEmpty(), "${segment.code} ${segment.bytes.size}")
	}
	return variantText
}

fun main(): Unit = runBlocking {
	println("== HHPanda live test ==")
	val context = HhpTestContext()
	val parser = MangaParserSource.HHPANDA.newParser(context)

	hhpCheck("factory returns wrapper for HHPanda", parser.source == MangaParserSource.HHPANDA)
	hhpCheck("title is HHPanda", parser.source.title == "HHPanda", parser.source.title)
	hhpCheck("locale is vi", parser.source.locale == "vi", parser.source.locale)
	hhpCheck("content type is DONGHUA", parser.source.contentType == ContentType.DONGHUA)
	hhpCheck("domain resolves to hhpanda.st", parser.domain == "hhpanda.st", parser.domain)
	hhpCheck(
		"sort orders contain NEWEST + POPULARITY + RELEVANCE",
		parser.availableSortOrders.containsAll(listOf(SortOrder.NEWEST, SortOrder.POPULARITY, SortOrder.RELEVANCE)),
	)

	println("\n-- filter options --")
	val options = parser.getFilterOptions()
	val tags = options.availableTags
	hhpCheck("filter options tags loaded", tags.size >= 11, "${tags.size} tags")
	val tuTien = tags.firstOrNull { it.key == "tu-tien" }
	val doThi = tags.firstOrNull { it.key == "do-thi" }
	hhpCheck("tu-tien maps to Tu Tiên", tuTien?.title == "Tu Tiên", tuTien?.title.orEmpty())
	hhpCheck("do-thi maps to Đô Thị", doThi?.title == "Đô Thị", doThi?.title.orEmpty())
	println("    sample: " + tags.take(5).joinToString { "${it.title}=${it.key}" })

	println("\n-- list: newest page 1 --")
	val page1 = parser.getList(offset = 0, order = SortOrder.NEWEST, filter = MediaListFilter.EMPTY)
	hhpCheck("page 1 has 20 items", page1.size == 20, "${page1.size}")
	val first = page1.firstOrNull()
	hhpCheck("first item has title", first != null && first.title.isNotBlank(), first?.title.orEmpty())
	hhpCheck("first item url is a movie path", first?.url?.startsWith("/") == true && first.url.startsWith("/watch-").not(), first?.url.orEmpty())
	hhpCheck("first item has https cover", first?.coverUrl?.startsWith("https://") == true, first?.coverUrl.orEmpty())
	hhpCheck("publicUrl uses domain", first?.publicUrl?.startsWith("https://hhpanda.st/") == true, first?.publicUrl.orEmpty())
	hhpCheck("ids are unique", page1.map { it.id }.toSet().size == page1.size)
	hhpCheck("ratings are known (-1) or within 0..1", page1.all { it.rating == RATING_UNKNOWN || it.rating in 0f..1f })
	hhpCheck("cards have alt titles", page1.any { it.altTitles.isNotEmpty() })
	println("    first 3: " + page1.take(3).joinToString(" | ") { it.title })

	println("\n-- list: newest page 2 --")
	val page2 = parser.getList(offset = 20, order = SortOrder.NEWEST, filter = MediaListFilter.EMPTY)
	hhpCheck("page 2 has items", page2.isNotEmpty(), "${page2.size}")
	hhpCheck("page 2 disjoint from page 1", page2.none { p -> page1.any { it.url == p.url } })
	hhpCheck("page 2 ids unique", page2.map { it.id }.toSet().size == page2.size)
	println("    first: " + page2.firstOrNull()?.title)

	println("\n-- list: popularity --")
	val popular = parser.getList(offset = 0, order = SortOrder.POPULARITY, filter = MediaListFilter.EMPTY)
	hhpCheck("popularity list returns 20 items", popular.size == 20, "${popular.size}")
	hhpCheck("popularity ids unique", popular.map { it.id }.toSet().size == popular.size)
	println("    first 3: " + popular.take(3).joinToString(" | ") { it.title })

	println("\n-- list: genre tag --")
	val tagged = parser.getList(
		offset = 0,
		order = SortOrder.POPULARITY,
		filter = MediaListFilter(tags = setOf(tuTien ?: tags.first())),
	)
	hhpCheck("tag filter (tu-tien) returns results", tagged.isNotEmpty(), "${tagged.size}")
	hhpCheck("tag filter urls are movie paths", tagged.all { it.url.startsWith("/") })
	println("    first 2: " + tagged.take(2).joinToString(" | ") { it.title })

	println("\n-- search --")
	val searched = parser.getList(
		offset = 0,
		order = SortOrder.RELEVANCE,
		filter = MediaListFilter(query = "pham nhan tu tien"),
	)
	hhpCheck("search returns results", searched.isNotEmpty(), "${searched.size}")
	hhpCheck("search contains Phàm Nhân Tu Tiên", searched.any { it.title.contains("Phàm Nhân Tu Tiên", ignoreCase = true) })
	hhpCheck("search urls are movie paths", searched.all { it.url.startsWith("/") })
	val searchPage2 = parser.getList(
		offset = 20,
		order = SortOrder.RELEVANCE,
		filter = MediaListFilter(query = "pham nhan tu tien"),
	)
	hhpCheck("search page 2 disjoint", searchPage2.none { p -> searched.any { it.url == p.url } }, "${searchPage2.size} items")
	println("    first: " + searched.take(3).joinToString(" | ") { it.title })

	println("\n-- details: Phàm Nhân Tu Tiên --")
	val phamNhan = parser.getDetails(hhpSeedMedia("/pham-nhan-tu-tien"))
	hhpCheck("title resolved", phamNhan.title == "Phàm Nhân Tu Tiên", phamNhan.title)
	hhpCheck("altTitles contain Fan Ren Xiu Xian Zhuan", phamNhan.altTitles.any { it.contains("Fan Ren Xiu Xian Zhuan", ignoreCase = true) }, phamNhan.altTitles.joinToString())
	hhpCheck("cover is https", phamNhan.coverUrl?.startsWith("https://") == true, phamNhan.coverUrl.orEmpty())
	hhpCheck("largeCover is https", phamNhan.largeCoverUrl?.startsWith("https://") == true, phamNhan.largeCoverUrl.orEmpty())
	hhpCheck("description not blank", !phamNhan.description.isNullOrBlank(), "${phamNhan.description?.length} chars")
	hhpCheck("rating within 0..1 and > 0.5", phamNhan.rating > 0.5f && phamNhan.rating <= 1f, "${phamNhan.rating}")
	hhpCheck("state is ONGOING", phamNhan.state == MediaState.ONGOING, phamNhan.state?.name.orEmpty())
	val phamTags = phamNhan.tags.map { it.key }
	hhpCheck("tags include tu-tien + huyen-huyen", "tu-tien" in phamTags && "huyen-huyen" in phamTags, phamTags.joinToString())
	val episodes = phamNhan.episodes.orEmpty()
	hhpCheck("episodes loaded (>= 200)", episodes.size >= 200, "${episodes.size} eps")
	hhpCheck("episodes ascending by number", episodes.zipWithNext().all { (a, b) -> a.number <= b.number })
	val firstEpisode = episodes.firstOrNull()
	val lastEpisode = episodes.lastOrNull()
	hhpCheck("first episode is Tập 1", firstEpisode?.number == 1f, "${firstEpisode?.number} ${firstEpisode?.title}")
	hhpCheck("last episode is Tập 207", lastEpisode?.number == 207f, "${lastEpisode?.number} ${lastEpisode?.title}")
	hhpCheck("episode urls are sv1 watch paths", episodes.all { it.url.startsWith("/watch-pham-nhan-tu-tien/") && it.url.endsWith("-sv1.html") })
	hhpCheck("episode ids unique", episodes.map { it.id }.toSet().size == episodes.size)
	hhpCheck("episode titles not blank", episodes.all { !it.title.isNullOrBlank() })
	hhpCheck("episodes include special 124 HTCK", episodes.any { it.title?.contains("HTCK", ignoreCase = true) == true })
	println("    sample: " + episodes.take(3).joinToString(" | ") { "${it.number}:${it.title}" })

	println("\n-- video servers --")
	val servers = parser.getVideoServers(lastEpisode!!)
	val proServer = servers.firstOrNull { it.id == "pro" }
	val v4kServer = servers.firstOrNull { it.id == "vip4kv2" }
	hhpCheck("two servers exposed (pro + vip4kv2)", servers.size == 2 && proServer != null && v4kServer != null, servers.joinToString { "${it.id}=${it.name}" })
	hhpCheck("pro is default 1080P", proServer?.default == true && proServer.name == "1080P", proServer?.name.orEmpty())
	hhpCheck("vip4kv2 is 4K", v4kServer?.default == false && v4kServer.name == "4K", v4kServer?.name.orEmpty())

	println("\n-- video sources --")
	val sources1080 = parser.getVideoSources(lastEpisode, "pro")
	val sources4k = parser.getVideoSources(lastEpisode, "vip4kv2")
	hhpCheck("1080p source resolved", sources1080.size == 1 && sources1080[0].quality == "1080p" && sources1080[0].format == "hls", sources1080.joinToString { "${it.quality}:${it.format}" })
	hhpCheck("4k source resolved", sources4k.size == 1 && sources4k[0].quality == "2160p" && sources4k[0].format == "hls", sources4k.joinToString { "${it.quality}:${it.format}" })
	hhpCheck("sources have no subtitles", sources1080.all { it.subtitles.isEmpty() } && sources4k.all { it.subtitles.isEmpty() })

	println("\n-- pages + local HLS proxy: 1080P --")
	val pages1080 = parser.getPages(lastEpisode, "pro")
	hhpCheck("1080p exposes one page", pages1080.size == 1, "${pages1080.size}")
	val page1080 = pages1080.firstOrNull()
	val master1080 = if (page1080 != null) hhpCheckStream(context.httpClient, "1080P", page1080) else ""
	val pageUrl1080 = page1080?.let { parser.getPageUrl(it) }
	hhpCheck("getPageUrl returns local url unchanged", page1080 != null && pageUrl1080 == page1080.url, pageUrl1080.orEmpty().take(60))
	hhpCheck("getVideoUrl returns local url unchanged", sources1080.firstOrNull()?.let { parser.getVideoUrl(it) == it.url } == true)
	hhpCheck("1080p variant is not a 2160p-only playlist", !master1080.contains("RESOLUTION=3840x2160"))

	println("\n-- pages + local HLS proxy: 4K --")
	val pages4k = parser.getPages(lastEpisode, "vip4kv2")
	hhpCheck("4k exposes one page", pages4k.size == 1, "${pages4k.size}")
	val page4k = pages4k.firstOrNull()
	val variant4k = if (page4k != null) hhpCheckStream(context.httpClient, "4K", page4k) else ""
	hhpCheck("4k media playlist loaded", variant4k.contains("#EXTINF"))

	println("\n== HHPanda live test: ${if (hhpFailures == 0) "ALL PASSED" else "$hhpFailures FAILED"} ==")
	if (hhpFailures > 0) kotlin.system.exitProcess(1)
}
