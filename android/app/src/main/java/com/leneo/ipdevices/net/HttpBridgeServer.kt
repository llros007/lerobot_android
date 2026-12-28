package com.leneo.ipdevices.net

import android.util.Log
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

data class HttpRequest(
    val method: String,
    val rawTarget: String,
    val path: String,
    val query: Map<String, String>,
    val headers: Map<String, String>,
    val input: BufferedInputStream,
) {
    val contentLength: Long?
        get() = headers["content-length"]?.toLongOrNull()?.takeIf { it >= 0L }

    fun readBodyBytes(maxBytes: Int = 256 * 1024): ByteArray {
        val len = contentLength
        if (len != null) {
            if (len == 0L) return ByteArray(0)
            val target = minOf(len, maxBytes.toLong()).toInt()
            val out = ByteArray(target)
            var offset = 0
            while (offset < target) {
                val n = input.read(out, offset, target - offset)
                if (n <= 0) break
                offset += n
            }
            return if (offset == target) out else out.copyOf(offset)
        }
        val avail = input.available()
        if (avail <= 0) return ByteArray(0)
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var total = 0
        while (total < maxBytes && input.available() > 0) {
            val n = input.read(buf, 0, minOf(buf.size, maxBytes - total))
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }

    fun readBodyText(maxBytes: Int = 64 * 1024): String =
        String(readBodyBytes(maxBytes), Charsets.UTF_8)
}

object HttpRequestParser {
    data class ParsedHead(
        val method: String,
        val rawTarget: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>,
    )

    fun parseHead(rawHeader: String): ParsedHead {
        val lines = rawHeader.split("\r\n", "\n")
        val requestLine = lines.firstOrNull().orEmpty()
        val parts = requestLine.split(" ")
        val method = parts.getOrNull(0)?.uppercase().orEmpty().ifEmpty { "GET" }
        val rawTarget = parts.getOrNull(1).orEmpty().ifEmpty { "/" }
        val qIdx = rawTarget.indexOf('?')
        val rawPath = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
        val queryString = if (qIdx >= 0) rawTarget.substring(qIdx + 1) else ""
        val path = rawPath.trimEnd('/').ifEmpty { "/" }
        val query = parseQuery(queryString)
        val headers = LinkedHashMap<String, String>()
        for (i in 1 until lines.size) {
            val line = lines[i]
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val name = line.substring(0, colon).trim().lowercase()
            val value = line.substring(colon + 1).trim()
            headers[name] = value
        }
        return ParsedHead(method, rawTarget, path, query, headers)
    }

    fun parseQuery(queryString: String): Map<String, String> {
        if (queryString.isBlank()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (pair in queryString.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val rawKey = if (eq >= 0) pair.substring(0, eq) else pair
            val rawVal = if (eq >= 0) pair.substring(eq + 1) else ""
            val key = decodeComponent(rawKey)
            val value = decodeComponent(rawVal)
            if (key.isNotEmpty()) out[key] = value
        }
        return out
    }

    private fun decodeComponent(raw: String): String =
        runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
}

class HttpResponse(
    private val socket: Socket,
    val output: OutputStream,
    private val isServerRunning: () -> Boolean,
) {
    val serverRunning: Boolean
        get() = isServerRunning()

    fun disableTimeout() {
        runCatching { socket.soTimeout = 0 }
    }

    fun writeText(code: Int, mime: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        writeBytes(code, mime, bytes)
    }

    fun writeJson(code: Int, json: String) {
        writeText(code, "application/json; charset=utf-8", json)
    }

    fun writeBytes(code: Int, mime: String, bytes: ByteArray) {
        val header = (
            "HTTP/1.0 $code ${reasonPhrase(code)}\r\n" +
                "Content-Type: $mime\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Cache-Control: no-cache\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Access-Control-Allow-Methods: GET, POST, PUT, OPTIONS\r\n" +
                "Access-Control-Allow-Headers: Content-Type\r\n" +
                "Connection: close\r\n\r\n"
            ).toByteArray(Charsets.ISO_8859_1)
        output.write(header)
        if (bytes.isNotEmpty()) output.write(bytes)
        output.flush()
    }

    fun beginStream(mime: String): OutputStream {
        disableTimeout()
        val header = (
            "HTTP/1.0 200 OK\r\n" +
                "Content-Type: $mime\r\n" +
                "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
                "Pragma: no-cache\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Connection: close\r\n\r\n"
            ).toByteArray(Charsets.ISO_8859_1)
        output.write(header)
        output.flush()
        return output
    }

    companion object {
        fun reasonPhrase(code: Int): String = when (code) {
            200 -> "OK"
            204 -> "No Content"
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            409 -> "Conflict"
            500 -> "Internal Server Error"
            503 -> "Service Unavailable"
            else -> "OK"
        }
    }
}

class HttpBridgeServer(
    private val port: Int,
    private val hub: FrameHub,
    private val indexHtml: () -> String,
    private val infoJson: () -> String,
    private val resolveStream: (String) -> String?,
    private val extraRoute: ((HttpRequest, HttpResponse) -> Boolean)? = null,
) {
    private val running = AtomicBoolean(false)
    private var server: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()

    fun start() {
        if (!running.compareAndSet(false, true)) return
        pool.execute {
            try {
                server = ServerSocket(port).also { it.reuseAddress = true }
                Log.i(TAG, "HTTP listening on $port")
                while (running.get()) {
                    val socket = try {
                        server?.accept() ?: break
                    } catch (_: Exception) {
                        break
                    }
                    socket.tcpNoDelay = true
                    pool.execute { handle(socket) }
                }
            } catch (e: Exception) {
                Log.e(TAG, "http server", e)
            }
        }
    }

    fun stop() {
        running.set(false)
        runCatching { server?.close() }
        server = null
        pool.shutdownNow()
    }

    private fun handle(socket: Socket) {
        socket.soTimeout = 15_000
        try {
            val input = BufferedInputStream(socket.getInputStream())
            val header = readHeaders(input) ?: return
            val parsed = HttpRequestParser.parseHead(header)
            val req = HttpRequest(
                method = parsed.method,
                rawTarget = parsed.rawTarget,
                path = parsed.path,
                query = parsed.query,
                headers = parsed.headers,
                input = input,
            )
            val out = socket.getOutputStream()
            val resp = HttpResponse(socket, out) { running.get() }
            val path = req.path
            if (path.endsWith("/mjpeg") || path == "/video" || path == "/stream") {
                socket.soTimeout = 0
            }
            if (req.method == "OPTIONS") {
                resp.writeText(204, "text/plain", "")
                return
            }
            when {
                path == "/" || path == "/index.html" -> resp.writeText(200, "text/html; charset=utf-8", indexHtml())
                path == "/info.json" || path == "/info" || path == "/status" ->
                    resp.writeJson(200, infoJson())
                path == "/health" -> resp.writeText(200, "text/plain", "ok")
                path.endsWith("/mjpeg") || path == "/video" || path == "/stream" ->
                    streamMjpeg(out, path)
                path.endsWith("/snapshot") || path.endsWith(".jpg") ->
                    writeSnapshot(out, path)
                extraRoute?.invoke(req, resp) == true -> Unit
                else -> resp.writeText(404, "text/plain; charset=utf-8", "not found: $path")
            }
        } catch (_: Exception) {
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun streamMjpeg(out: OutputStream, path: String) {
        val streamId = resolveStream(path)
        if (streamId == null) {
            writeText(out, 404, "text/plain; charset=utf-8", "unknown camera path $path")
            return
        }
        // The camera sleeps without viewers, and the hub keeps its last frame from before that.
        val before = hub.lastSeq(streamId)
        hub.addViewer(streamId)
        val first = try {
            waitFrame(streamId, before, 12_000)
        } catch (e: Exception) {
            hub.removeViewer(streamId)
            throw e
        }
        if (first == null) {
            hub.removeViewer(streamId)
            writeText(out, 503, "text/plain; charset=utf-8", "camera not producing frames yet: $streamId")
            return
        }
        val header = (
            "HTTP/1.0 200 OK\r\n" +
                "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n" +
                "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
                "Pragma: no-cache\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Connection: close\r\n\r\n"
            ).toByteArray()
        out.write(header)
        var seq = before
        try {
            while (running.get()) {
                val frame = waitFrame(streamId, seq, 3_000) ?: hub.latest(streamId) ?: break
                seq = frame.seq
                val part = (
                    "--frame\r\n" +
                        "Content-Type: image/jpeg\r\n" +
                        "Content-Length: ${frame.jpeg.size}\r\n\r\n"
                    ).toByteArray()
                out.write(part)
                out.write(frame.jpeg)
                out.write("\r\n".toByteArray())
                out.flush()
            }
        } finally {
            hub.removeViewer(streamId)
        }
    }

    private fun writeSnapshot(out: OutputStream, path: String) {
        val streamId = resolveStream(path.replace("/snapshot", "/mjpeg").replace(".jpg", "/mjpeg"))
            ?: resolveStream(path)
        val before = streamId?.let { hub.lastSeq(it) } ?: 0L
        if (streamId != null) hub.addViewer(streamId)
        val frame = try {
            streamId?.let { waitFrame(it, before, 5_000) }
        } finally {
            if (streamId != null) hub.removeViewer(streamId)
        }
        if (frame == null) {
            writeText(out, 503, "text/plain; charset=utf-8", "no frame")
            return
        }
        val header = (
            "HTTP/1.0 200 OK\r\n" +
                "Content-Type: image/jpeg\r\n" +
                "Content-Length: ${frame.jpeg.size}\r\n" +
                "Cache-Control: no-cache\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Connection: close\r\n\r\n"
            ).toByteArray()
        out.write(header)
        out.write(frame.jpeg)
        out.flush()
    }

    private fun waitFrame(streamId: String, afterSeq: Long, timeoutMs: Long): FrameHub.Frame? {
        return hub.awaitNext(streamId, afterSeq, timeoutMs)
    }

    private fun writeText(out: OutputStream, code: Int, mime: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val reason = when (code) {
            200 -> "OK"
            204 -> "No Content"
            404 -> "Not Found"
            503 -> "Service Unavailable"
            else -> "OK"
        }
        val header = (
            "HTTP/1.0 $code $reason\r\n" +
                "Content-Type: $mime\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Access-Control-Allow-Methods: GET, OPTIONS\r\n" +
                "Connection: close\r\n\r\n"
            ).toByteArray()
        out.write(header)
        if (bytes.isNotEmpty()) out.write(bytes)
        out.flush()
    }

    private fun readHeaders(input: BufferedInputStream): String? {
        val buf = ByteArray(4096)
        val out = ArrayList<Byte>(512)
        var last4 = 0
        while (out.size < 8192) {
            val n = input.read(buf, 0, 1)
            if (n <= 0) break
            out.add(buf[0])
            last4 = ((last4 shl 8) or (buf[0].toInt() and 0xFF))
            if (last4 == 0x0D0A0D0A) {
                return String(out.toByteArray(), Charsets.ISO_8859_1)
            }
        }
        return if (out.isEmpty()) null else String(out.toByteArray(), Charsets.ISO_8859_1)
    }

    companion object {
        private const val TAG = "HttpBridge"
        const val DEFAULT_PORT = 8080
    }
}
