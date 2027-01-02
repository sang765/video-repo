package tsuki.site.en.animeonsen

import okhttp3.OkHttpClient
import okhttp3.Request
import tsuki.model.MediaSource
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Loopback proxy for one AnimeOnsen stream. The CDN manifest, its DASH
 * segments and the subtitle endpoint all reject requests without the site
 * Referer (and subtitles also need the API bearer token), which ExoPlayer
 * cannot send. The manifest uses relative SegmentTemplate URLs, so serving it
 * from http://127.0.0.1:<port>/<token>/manifest.mpd makes the player resolve
 * every segment through this proxy as well.
 */
internal class AnimeOnsenLocalProxy(
	client: OkHttpClient,
	private val userAgent: String,
	private val streamBaseUrl: String,
	private val subtitleUrls: Map<String, String>,
	private val source: MediaSource,
	private val authorizationProvider: () -> String?,
) : Closeable {

	private val pathToken: String = randomHex(16)
	private val httpClient: OkHttpClient = client.newBuilder()
		.callTimeout(0, TimeUnit.MILLISECONDS)
		.connectTimeout(20, TimeUnit.SECONDS)
		.readTimeout(60, TimeUnit.SECONDS)
		.writeTimeout(60, TimeUnit.SECONDS)
		.build()
	private val serverSocket = ServerSocket()
	private val executor = Executors.newFixedThreadPool(8) { runnable ->
		Thread(runnable, "animeonsen-proxy").apply { isDaemon = true }
	}
	private val closed = AtomicBoolean(false)

	/** Starts the server and returns the base local URL ending with a slash. */
	fun start(): String {
		serverSocket.reuseAddress = true
		serverSocket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
		val port = serverSocket.localPort
		Thread({ acceptLoop() }, "animeonsen-proxy-accept").apply {
			isDaemon = true
			start()
		}
		AnimeOnsenProxyRegistry.register(this)
		return "http://127.0.0.1:$port/$pathToken/"
	}

	fun subtitleUrl(lang: String): String = "sub/" + lang

	override fun close() {
		if (!closed.compareAndSet(false, true)) return
		AnimeOnsenProxyRegistry.unregister(this)
		runCatching { serverSocket.close() }
		runCatching { executor.shutdownNow() }
	}

	private fun acceptLoop() {
		while (!closed.get()) {
			val socket = try {
				serverSocket.accept()
			} catch (e: IOException) {
				if (closed.get()) break else continue
			}
			if (closed.get()) {
				runCatching { socket.close() }
				break
			}
			try {
				executor.execute { handleConnection(socket) }
			} catch (_: Exception) {
				runCatching { socket.close() }
			}
		}
	}

	private fun handleConnection(socket: Socket) {
		try {
			socket.soTimeout = 15_000
			socket.use { s ->
				val input = BufferedInputStream(s.getInputStream())
				val output = BufferedOutputStream(s.getOutputStream())
				val requestLine = readLine(input) ?: return
				val parts = requestLine.split(' ')
				if (parts.size < 2) {
					sendError(output, 400, "Bad Request")
					return
				}
				val method = parts[0].uppercase()
				val target = parts[1]
				val headers = HashMap<String, String>()
				while (true) {
					val line = readLine(input) ?: break
					if (line.isEmpty()) break
					val colon = line.indexOf(':')
					if (colon > 0) {
						headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
					}
				}
				if (method != "GET" && method != "HEAD") {
					sendError(output, 405, "Method Not Allowed")
					return
				}
				val path = target.substringBefore('?')
				val prefix = "/$pathToken/"
				if (!path.startsWith(prefix)) {
					sendError(output, 404, "Not Found")
					return
				}
				val relative = path.removePrefix(prefix)
				val upstream = resolveUpstream(relative)
				if (upstream == null) {
					sendError(output, 404, "Not Found")
					return
				}
				AnimeOnsenProxyRegistry.touch(this)
				proxyRequest(output, method, upstream.first, headers["range"], upstream.second)
			}
		} catch (_: Exception) {
			runCatching { socket.close() }
		}
	}

	private fun resolveUpstream(relative: String): Pair<String, Boolean>? {
		if (relative.isEmpty() || relative.contains("..") || relative.startsWith("/")) return null
		if (relative.startsWith("sub/")) {
			val lang = relative.removePrefix("sub/")
			val url = subtitleUrls[lang] ?: return null
			return url to true
		}
		return streamBaseUrl + relative to false
	}

	private fun proxyRequest(
		output: OutputStream,
		method: String,
		upstreamUrl: String,
		rangeHeader: String?,
		authorized: Boolean,
	) {
		val builder = Request.Builder()
			.url(upstreamUrl)
			.get()
			.tag(MediaSource::class.java, source)
			.header("User-Agent", userAgent)
			.header("Accept", "*/*")
			.header("Referer", SITE_ORIGIN)
			.header("Origin", SITE_ORIGIN)
		if (!rangeHeader.isNullOrBlank()) {
			builder.header("Range", rangeHeader)
		}
		if (authorized) {
			val auth = authorizationProvider()
			if (!auth.isNullOrBlank()) {
				builder.header("Authorization", auth)
			}
		}
		val response = try {
			httpClient.newCall(builder.build()).execute()
		} catch (_: Exception) {
			sendError(output, 502, "Bad Gateway")
			return
		}
		response.use { resp ->
			val code = resp.code
			if (code !in 200..299) {
				sendError(output, code, resp.message.ifBlank { "Upstream Error" })
				return
			}
			val body = resp.body
			val contentType = resp.header("Content-Type") ?: defaultContentType(upstreamUrl)
			val contentLength = resp.header("Content-Length")
				?: body.contentLength().takeIf { it >= 0 }?.toString()
			val contentRange = resp.header("Content-Range")
			val acceptRanges = resp.header("Accept-Ranges")
			val header = StringBuilder()
				.append("HTTP/1.1 ").append(code).append(' ').append(safeMessage(resp.message, "OK")).append("\r\n")
				.append("Content-Type: ").append(contentType).append("\r\n")
			if (contentLength != null) {
				header.append("Content-Length: ").append(contentLength).append("\r\n")
			}
			if (contentRange != null) {
				header.append("Content-Range: ").append(contentRange).append("\r\n")
			}
			if (acceptRanges != null) {
				header.append("Accept-Ranges: ").append(acceptRanges).append("\r\n")
			}
			header.append("Cache-Control: no-store\r\n")
				.append("Access-Control-Allow-Origin: *\r\n")
				.append("Connection: close\r\n\r\n")
			output.write(header.toString().toByteArray(Charsets.US_ASCII))
			if (method != "HEAD") {
				body.byteStream().use { it.copyTo(output, 16 * 1024) }
			}
			output.flush()
		}
	}

	private fun defaultContentType(url: String): String = when {
		url.endsWith(".mpd", ignoreCase = true) -> "application/dash+xml"
		url.endsWith(".m4s", ignoreCase = true) || url.endsWith(".mp4", ignoreCase = true) -> "video/mp4"
		url.contains("/v4/subtitles/") -> "text/plain; charset=utf-8"
		else -> "application/octet-stream"
	}

	private fun safeMessage(message: String, fallback: String): String {
		val cleaned = message.replace("\r", " ").replace("\n", " ").trim()
		return cleaned.ifEmpty { fallback }
	}

	private fun sendError(output: OutputStream, code: Int, message: String) {
		val header = "HTTP/1.1 $code " + safeMessage(message, "Error") + "\r\n" +
			"Content-Length: 0\r\n" +
			"Connection: close\r\n\r\n"
		output.write(header.toByteArray(Charsets.US_ASCII))
		output.flush()
	}

	private fun readLine(input: InputStream): String? {
		val buffer = ByteArrayOutputStream(128)
		while (true) {
			val byte = input.read()
			if (byte == -1) {
				if (buffer.size() == 0) return null
				return buffer.toString("UTF-8").trimEnd('\r')
			}
			if (byte == '\n'.code) {
				return buffer.toString("UTF-8").trimEnd('\r')
			}
			buffer.write(byte)
			if (buffer.size() > 16 * 1024) return null
		}
	}

	private companion object {
		const val SITE_ORIGIN = "https://www.animeonsen.xyz"

		fun randomHex(bytes: Int): String {
			val buffer = ByteArray(bytes)
			SecureRandom().nextBytes(buffer)
			val hex = "0123456789abcdef"
			val sb = StringBuilder(bytes * 2)
			for (b in buffer) {
				val v = b.toInt() and 0xff
				sb.append(hex[v ushr 4]).append(hex[v and 0x0f])
			}
			return sb.toString()
		}
	}
}

internal object AnimeOnsenProxyRegistry {
	private const val MAX_SESSIONS = 4
	private const val IDLE_TIMEOUT_MS = 60 * 60 * 1000L

	private val lock = Any()
	private val sessions = LinkedHashMap<AnimeOnsenLocalProxy, Long>()
	private val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
		Thread(runnable, "animeonsen-proxy-cleaner").apply { isDaemon = true }
	}

	init {
		scheduler.scheduleWithFixedDelay(
			{ evictIdle() },
			60L,
			60L,
			TimeUnit.SECONDS,
		)
	}

	fun register(proxy: AnimeOnsenLocalProxy) {
		val toClose = ArrayList<AnimeOnsenLocalProxy>()
		synchronized(lock) {
			sessions[proxy] = System.currentTimeMillis()
			while (sessions.size > MAX_SESSIONS) {
				val oldest = sessions.entries.minByOrNull { it.value }?.key ?: break
				sessions.remove(oldest)
				toClose.add(oldest)
			}
		}
		for (old in toClose) {
			runCatching { old.close() }
		}
	}

	fun isActive(proxy: AnimeOnsenLocalProxy): Boolean {
		synchronized(lock) {
			return sessions.containsKey(proxy)
		}
	}

	fun touch(proxy: AnimeOnsenLocalProxy) {
		synchronized(lock) {
			if (sessions.containsKey(proxy)) {
				sessions[proxy] = System.currentTimeMillis()
			}
		}
	}

	fun unregister(proxy: AnimeOnsenLocalProxy) {
		synchronized(lock) {
			sessions.remove(proxy)
		}
	}

	private fun evictIdle() {
		val now = System.currentTimeMillis()
		val idle = ArrayList<AnimeOnsenLocalProxy>()
		synchronized(lock) {
			val iterator = sessions.entries.iterator()
			while (iterator.hasNext()) {
				val entry = iterator.next()
				if (now - entry.value > IDLE_TIMEOUT_MS) {
					idle.add(entry.key)
					iterator.remove()
				}
			}
		}
		for (proxy in idle) {
			runCatching { proxy.close() }
		}
	}
}
