package tsuki.site.vi.hhpanda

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
 * Loopback HLS server for one resolved HHPanda stream. The playback answer
 * carries playlists and keys inline (the origin rejects direct playlist
 * fetches), while segments are plain CDN URLs. This proxy rewrites the master
 * and media playlists to local URLs and serves the key bytes.
 */
internal class HHPandaLocalProxy(
	masterPath: String,
	playlists: Map<String, String>,
	keys: Map<String, ByteArray>,
) : Closeable {

	private val pathToken: String = randomHex(16)
	private val masterBytes: ByteArray
	private val mediaBytes: List<ByteArray>
	private val keyList: List<ByteArray>

	private val serverSocket = ServerSocket()
	private val executor = Executors.newFixedThreadPool(2) { runnable ->
		Thread(runnable, "hhpanda-hls-proxy").apply { isDaemon = true }
	}
	private val closed = AtomicBoolean(false)

	init {
		val normalizedMaster = normalizePath(masterPath)
		val normalizedPlaylists = LinkedHashMap<String, String>()
		for ((path, content) in playlists) {
			normalizedPlaylists[normalizePath(path)] = content
		}
		val masterContent = normalizedPlaylists[normalizedMaster]
			?: throw IOException("HHPanda master playlist missing")

		val keyIndex = HashMap<String, Int>()
		val keyValues = ArrayList<ByteArray>()
		for ((path, bytes) in keys) {
			keyIndex[normalizePath(path)] = keyValues.size
			keyValues.add(bytes)
		}
		keyList = keyValues

		val mediaIndex = HashMap<String, Int>()
		val mediaPaths = ArrayList<String>()
		for (path in normalizedPlaylists.keys) {
			if (path == normalizedMaster) continue
			mediaIndex[path] = mediaPaths.size
			mediaPaths.add(path)
		}

		val rewritten = ArrayList<ByteArray>(mediaPaths.size)
		for (path in mediaPaths) {
			val content = normalizedPlaylists[path].orEmpty()
			rewritten.add(rewriteMedia(path, content, keyIndex).toByteArray(Charsets.UTF_8))
		}
		mediaBytes = rewritten
		masterBytes = rewriteMaster(normalizedMaster, masterContent, mediaIndex).toByteArray(Charsets.UTF_8)
	}

	fun start(): String {
		serverSocket.reuseAddress = true
		serverSocket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
		val port = serverSocket.localPort
		Thread({ acceptLoop() }, "hhpanda-hls-accept").apply {
			isDaemon = true
			start()
		}
		HHPandaProxyRegistry.register(this)
		return "http://127.0.0.1:$port/$pathToken/playlist.m3u8"
	}

	override fun close() {
		if (!closed.compareAndSet(false, true)) return
		HHPandaProxyRegistry.unregister(this)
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
						HHPandaProxyRegistry.touch(this)
						serveBytes(output, method, masterBytes, "application/vnd.apple.mpegurl", range)
					}

					path.startsWith("/$pathToken/m/") && path.endsWith(".m3u8") -> {
						val index = path.removePrefix("/$pathToken/m/").removeSuffix(".m3u8").toIntOrNull()
						if (index == null || index !in mediaBytes.indices) {
							sendError(output, 404, "Not Found")
							return
						}
						HHPandaProxyRegistry.touch(this)
						serveBytes(output, method, mediaBytes[index], "application/vnd.apple.mpegurl", range)
					}

					path.startsWith("/$pathToken/key/") -> {
						val index = path.removePrefix("/$pathToken/key/").toIntOrNull()
						if (index == null || index !in keyList.indices) {
							sendError(output, 404, "Not Found")
							return
						}
						HHPandaProxyRegistry.touch(this)
						serveBytes(output, method, keyList[index], "application/octet-stream", range)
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

	private fun rewriteMaster(
		masterPath: String,
		content: String,
		mediaIndex: Map<String, Int>,
	): String {
		val out = StringBuilder()
		for (rawLine in content.split('\n')) {
			val line = rawLine.trimEnd('\r')
			if (line.isBlank()) {
				out.append('\n')
				continue
			}
			if (line.startsWith("#")) {
				out.append(rewriteUriAttributes(line) { ref ->
					val path = resolveRef(masterPath, ref)
					val index = path?.let { mediaIndex[it] }
					if (index != null) "/$pathToken/m/$index.m3u8" else null
				})
				out.append('\n')
				continue
			}
			val path = resolveRef(masterPath, line)
			val index = path?.let { mediaIndex[it] }
				?: throw IOException("Unknown HHPanda HLS variant: $line")
			out.append("/$pathToken/m/$index.m3u8").append('\n')
		}
		return out.toString()
	}

	private fun rewriteMedia(
		playlistPath: String,
		content: String,
		keyIndex: Map<String, Int>,
	): String {
		val out = StringBuilder()
		for (rawLine in content.split('\n')) {
			val line = rawLine.trimEnd('\r')
			if (line.isBlank()) {
				out.append('\n')
				continue
			}
			if (line.startsWith("#")) {
				out.append(rewriteUriAttributes(line) { ref ->
					val path = resolveRef(playlistPath, ref)
					val index = path?.let { keyIndex[it] }
					if (index != null) "/$pathToken/key/$index" else null
				})
				out.append('\n')
				continue
			}
			val trimmed = line.trim()
			if (trimmed.startsWith("http://", ignoreCase = true) ||
				trimmed.startsWith("https://", ignoreCase = true)
			) {
				out.append(trimmed).append('\n')
			} else {
				val path = resolveRef(playlistPath, trimmed) ?: trimmed
				out.append("https://streamfree.vip").append(path).append('\n')
			}
		}
		return out.toString()
	}

	private fun rewriteUriAttributes(line: String, replacer: (String) -> String?): String =
		URI_ATTR_REGEX.replace(line) { match ->
			val ref = match.groupValues[1]
			val replacement = replacer(ref)
			if (replacement != null) {
				"URI=\"$replacement\""
			} else {
				match.value
			}
		}

	private fun resolveRef(basePath: String, ref: String): String? {
		val trimmed = ref.trim().substringBefore('?').substringBefore('#')
		if (trimmed.isEmpty()) return null
		if (trimmed.startsWith("http://", ignoreCase = true) ||
			trimmed.startsWith("https://", ignoreCase = true)
		) {
			return runCatching { java.net.URI(trimmed).path }.getOrNull()?.let(::normalizePath)
		}
		if (trimmed.startsWith("/")) return normalizePath(trimmed)
		val baseDir = basePath.substringBeforeLast('/', "")
		return normalizePath("$baseDir/$trimmed")
	}

	private fun normalizePath(raw: String): String {
		val quoteIndex = raw.indexOf('?')
		val hashIndex = raw.indexOf('#')
		val cut = listOf(quoteIndex, hashIndex).filter { it >= 0 }.minOrNull() ?: raw.length
		val path = raw.substring(0, cut).ifEmpty { "/" }
		val segments = ArrayList<String>()
		for (segment in path.split('/')) {
			when (segment) {
				"", "." -> Unit
				".." -> if (segments.isNotEmpty()) segments.removeAt(segments.size - 1)
				else -> segments.add(segment)
			}
		}
		return "/" + segments.joinToString("/")
	}

	private companion object {
		val RANGE_REGEX = Regex("bytes=(\\d*)-(\\d*)")
		val URI_ATTR_REGEX = Regex("URI=\"([^\"]+)\"")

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

internal object HHPandaProxyRegistry {
	private const val MAX_SESSIONS = 4
	private const val IDLE_TIMEOUT_MS = 60 * 60 * 1000L

	private val lock = Any()
	private val sessions = LinkedHashMap<HHPandaLocalProxy, Long>()
	private val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
		Thread(runnable, "hhpanda-proxy-cleaner").apply { isDaemon = true }
	}

	init {
		scheduler.scheduleWithFixedDelay(
			{ evictIdle() },
			60L,
			60L,
			TimeUnit.SECONDS,
		)
	}

	fun register(proxy: HHPandaLocalProxy) {
		val toClose = ArrayList<HHPandaLocalProxy>()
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

	fun isActive(proxy: HHPandaLocalProxy): Boolean {
		synchronized(lock) {
			return sessions.containsKey(proxy)
		}
	}

	fun touch(proxy: HHPandaLocalProxy) {
		synchronized(lock) {
			if (sessions.containsKey(proxy)) {
				sessions[proxy] = System.currentTimeMillis()
			}
		}
	}

	fun unregister(proxy: HHPandaLocalProxy) {
		synchronized(lock) {
			sessions.remove(proxy)
		}
	}

	private fun evictIdle() {
		val now = System.currentTimeMillis()
		val idle = ArrayList<HHPandaLocalProxy>()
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
