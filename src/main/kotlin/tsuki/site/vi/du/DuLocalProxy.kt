package tsuki.site.vi.du

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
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

private data class DuLocalSegment(
	val localIndex: Int,
	val keyUri: String?,
	val cipherParam: String,
	val sequenceIndex: Int,
	val videoId: String,
	val byteRangeLength: Long,
	val byteRangeOffset: Long,
)

private data class DuLocalPlaylist(
	val segments: List<DuLocalSegment>,
	val localPlaylist: String,
)

/**
 * Loopback HLS server for one resolved DU stream. It decrypts playlist URLs,
 * segment keys and AES-128 segments locally and serves plaintext MPEG-TS on
 * request, so ExoPlayer only ever talks to 127.0.0.1. Each session uses a
 * random path token and is evicted when idle.
 */
internal class DuLocalProxy(
	private val client: OkHttpClient,
	private val origin: String,
	private val embedUrl: String,
	private val userAgent: String,
	private val source: MediaSource,
	private val page: DuPv.Result,
	private val key64: String,
	finalPlaylist: String,
	prefetchedKeys: Map<String, ByteArray>,
) : Closeable {

	private val pathToken: String = randomHex(16)
	private val segments: List<DuLocalSegment>
	private val localPlaylist: ByteArray

	private val serverSocket = ServerSocket()
	private val executor = Executors.newFixedThreadPool(4) { runnable ->
		Thread(runnable, "du-hls-proxy").apply { isDaemon = true }
	}
	private val random = SecureRandom()
	private val closed = AtomicBoolean(false)

	private val keyLock = Any()
	private val keyCache = HashMap<String, ByteArray>()

	private val segmentLock = Any()
	private val segmentCache = object : LinkedHashMap<Int, ByteArray>(8, 0.75f, true) {
		override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, ByteArray>?): Boolean =
			size > MAX_CACHED_SEGMENTS
	}

	init {
		keyCache.putAll(prefetchedKeys)
		val parsed = parsePlaylist(finalPlaylist)
		segments = parsed.segments
		localPlaylist = parsed.localPlaylist.toByteArray(Charsets.UTF_8)
	}

	fun start(): String {
		serverSocket.reuseAddress = true
		serverSocket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
		val port = serverSocket.localPort
		Thread({ acceptLoop() }, "du-hls-accept").apply {
			isDaemon = true
			start()
		}
		DuProxyRegistry.register(this)
		return "http://127.0.0.1:$port/$pathToken/playlist.m3u8"
	}

	override fun close() {
		if (!closed.compareAndSet(false, true)) return
		DuProxyRegistry.unregister(this)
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
				val range = headers["range"]
				when {
					path == "/$pathToken/playlist.m3u8" -> {
						DuProxyRegistry.touch(this)
						serveBytes(output, method, localPlaylist, "application/vnd.apple.mpegurl", range)
					}

					path.startsWith("/$pathToken/seg/") && path.endsWith(".ts") -> {
						val index = path.removePrefix("/$pathToken/seg/").removeSuffix(".ts").toIntOrNull()
						if (index == null || index !in segments.indices) {
							sendError(output, 404, "Not Found")
							return
						}
						DuProxyRegistry.touch(this)
						val data = try {
							getSegmentDecrypted(index)
						} catch (e: Exception) {
							sendError(output, 502, "Bad Gateway")
							return
						}
						serveBytes(output, method, data, "video/mp2t", range)
					}

					else -> sendError(output, 404, "Not Found")
				}
			}
		} catch (_: Exception) {
			runCatching { socket.close() }
		}
	}

	private fun serveBytes(
		output: OutputStream,
		method: String,
		data: ByteArray,
		contentType: String,
		rangeHeader: String?,
	) {
		var start = 0
		var end = data.size - 1
		var partial = false
		if (!rangeHeader.isNullOrBlank()) {
			val match = RANGE_REGEX.find(rangeHeader)
			if (match != null) {
				val fromText = match.groupValues[1]
				val toText = match.groupValues[2]
				if (fromText.isEmpty()) {
					val suffix = toText.toIntOrNull()
					if (suffix == null || suffix <= 0) {
						sendRangeNotSatisfiable(output, data.size)
						return
					}
					start = maxOf(0, data.size - suffix)
					end = data.size - 1
					partial = true
				} else {
					val from = fromText.toIntOrNull()
					if (from == null || from < 0 || from >= data.size) {
						sendRangeNotSatisfiable(output, data.size)
						return
					}
					val to = toText.toIntOrNull()
					start = from
					end = if (to != null && to in from..end) to else end
					partial = true
				}
			}
		}
		val length = if (end >= start) end - start + 1 else 0
		val status = if (partial) "206 Partial Content" else "200 OK"
		val header = StringBuilder()
			.append("HTTP/1.1 ").append(status).append("\r\n")
			.append("Content-Type: ").append(contentType).append("\r\n")
			.append("Content-Length: ").append(length).append("\r\n")
			.append("Accept-Ranges: bytes\r\n")
			.append("Cache-Control: no-store\r\n")
			.append("Access-Control-Allow-Origin: *\r\n")
		if (partial) {
			header.append("Content-Range: bytes ")
				.append(start).append('-').append(end).append('/').append(data.size).append("\r\n")
		}
		header.append("Connection: close\r\n\r\n")
		output.write(header.toString().toByteArray(Charsets.US_ASCII))
		if (method != "HEAD" && length > 0) {
			output.write(data, start, length)
		}
		output.flush()
	}

	private fun sendRangeNotSatisfiable(output: OutputStream, size: Int) {
		val header = "HTTP/1.1 416 Range Not Satisfiable\r\n" +
			"Content-Range: bytes */$size\r\n" +
			"Content-Length: 0\r\n" +
			"Connection: close\r\n\r\n"
		output.write(header.toByteArray(Charsets.US_ASCII))
		output.flush()
	}

	private fun sendError(output: OutputStream, code: Int, message: String) {
		val header = "HTTP/1.1 $code $message\r\n" +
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

	private fun getKey(keyUri: String): ByteArray {
		synchronized(keyLock) {
			keyCache[keyUri]?.let { return it }
		}
		val key = try {
			DuNet.fetchSegmentKeyBlocking(
				client = client,
				keyUri = keyUri,
				embedUrl = embedUrl,
				userAgent = userAgent,
				source = source,
				kw = page.kw,
				kwTime = page.kwTime,
			)
		} catch (e: Exception) {
			throw IOException("DU seg-key failed: ${e.message}", e)
		}
		synchronized(keyLock) {
			keyCache[keyUri] = key
		}
		return key
	}

	private fun getSegmentDecrypted(localIndex: Int): ByteArray {
		synchronized(segmentLock) {
			segmentCache[localIndex]?.let { return it }
		}
		val segment = segments.getOrNull(localIndex)
			?: throw IOException("Invalid DU segment index $localIndex")
		val key = segment.keyUri?.let { getKey(it) }
		val lh3Url = DuCrypto.decryptSegmentUrl(
			segment.cipherParam,
			segment.sequenceIndex,
			segment.videoId,
			key64,
		)
		val range = if (segment.byteRangeLength > 0) {
			"bytes=${segment.byteRangeOffset}-${segment.byteRangeOffset + segment.byteRangeLength - 1}"
		} else {
			null
		}
		val request = DuNet.crossOriginRequest(lh3Url, origin, userAgent, range)
			.tag(MediaSource::class.java, source)
			.build()
		val encrypted = client.newCall(request).execute().use { response ->
			if (!response.isSuccessful) {
				throw IOException("DU segment HTTP ${response.code}")
			}
			val bytes = response.body.bytes()
			if (segment.byteRangeLength > 0 && bytes.size.toLong() != segment.byteRangeLength) {
				val start = segment.byteRangeOffset
				val endExclusive = start + segment.byteRangeLength
				if (start >= 0 && endExclusive <= bytes.size.toLong()) {
					bytes.copyOfRange(start.toInt(), endExclusive.toInt())
				} else {
					throw IOException("DU segment range size ${bytes.size} != ${segment.byteRangeLength}")
				}
			} else {
				bytes
			}
		}
		val decrypted = if (key != null) {
			DuCrypto.decryptSegment(key, segment.sequenceIndex, encrypted)
		} else {
			encrypted
		}
		synchronized(segmentLock) {
			segmentCache[localIndex] = decrypted
		}
		return decrypted
	}

	private fun parsePlaylist(playlist: String): DuLocalPlaylist {
		val lines = playlist.split('\n').map { it.trimEnd('\r') }
		val segments = ArrayList<DuLocalSegment>()
		val localLines = ArrayList<String>()
		var currentKeyUri: String? = null
		var pendingRange: Pair<Long, Long>? = null
		var lastRangeEnd = 0L
		for (line in lines) {
			if (line.isBlank()) continue
			if (line.startsWith("#")) {
				when {
					line.startsWith("#EXT-X-KEY") -> {
						val method = KEY_METHOD_REGEX.find(line)?.groupValues?.getOrNull(1)?.trim()?.uppercase()
						if (method == "NONE") {
							currentKeyUri = null
						} else {
							val uri = KEY_URI_REGEX.find(line)?.groupValues?.getOrNull(1)?.trim()
							if (!uri.isNullOrBlank()) {
								currentKeyUri = resolveUrl(uri)
							}
						}
					}

					line.startsWith("#EXT-X-BYTERANGE") -> {
						val rangeText = line.substringAfter("#EXT-X-BYTERANGE:").trim()
						val parts = rangeText.split('@')
						val length = parts.getOrNull(0)?.toLongOrNull()
						if (length != null && length > 0) {
							val offset = parts.getOrNull(1)?.toLongOrNull() ?: lastRangeEnd
							pendingRange = length to offset
							lastRangeEnd = offset + length
						}
					}

					else -> localLines.add(line)
				}
				continue
			}
			val url = resolveUrl(line).toHttpUrlOrNull()
				?: throw IOException("Invalid DU segment URL")
			val (videoId, cipherParam) = DuNet.segmentPathParts(url)
			val localIndex = segments.size
			val sequenceIndex = url.queryParameter("i")?.toIntOrNull() ?: localIndex
			val range = pendingRange
			pendingRange = null
			val length = range?.first ?: 0L
			val offset = range?.second ?: 0L
			segments.add(
				DuLocalSegment(
					localIndex = localIndex,
					keyUri = currentKeyUri,
					cipherParam = cipherParam,
					sequenceIndex = sequenceIndex,
					videoId = videoId,
					byteRangeLength = length,
					byteRangeOffset = offset,
				),
			)
			localLines.add("/$pathToken/seg/$localIndex.ts")
		}
		if (segments.isEmpty()) throw IOException("DU playlist has no segments")
		return DuLocalPlaylist(segments, localLines.joinToString("\n") + "\n")
	}

	private fun resolveUrl(raw: String): String {
		val trimmed = raw.trim()
		if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) return trimmed
		return origin.toHttpUrlOrNull()?.resolve(trimmed)?.toString() ?: trimmed
	}

	private companion object {
		const val MAX_CACHED_SEGMENTS = 4
		val RANGE_REGEX = Regex("bytes=(\\d*)-(\\d*)")
		val KEY_URI_REGEX = Regex("URI=\"([^\"]+)\"")
		val KEY_METHOD_REGEX = Regex("METHOD=([^,\"]+)")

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

internal object DuProxyRegistry {
	private const val MAX_SESSIONS = 4
	private const val IDLE_TIMEOUT_MS = 60 * 60 * 1000L

	private val lock = Any()
	private val sessions = LinkedHashMap<DuLocalProxy, Long>()
	private val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
		Thread(runnable, "du-proxy-cleaner").apply { isDaemon = true }
	}

	init {
		scheduler.scheduleWithFixedDelay(
			{ evictIdle() },
			60L,
			60L,
			TimeUnit.SECONDS,
		)
	}

	fun register(proxy: DuLocalProxy) {
		val toClose = ArrayList<DuLocalProxy>()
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

	fun isActive(proxy: DuLocalProxy): Boolean {
		synchronized(lock) {
			return sessions.containsKey(proxy)
		}
	}

	fun touch(proxy: DuLocalProxy) {
		synchronized(lock) {
			if (sessions.containsKey(proxy)) {
				sessions[proxy] = System.currentTimeMillis()
			}
		}
	}

	fun unregister(proxy: DuLocalProxy) {
		synchronized(lock) {
			sessions.remove(proxy)
		}
	}

	private fun evictIdle() {
		val now = System.currentTimeMillis()
		val idle = ArrayList<DuLocalProxy>()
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
