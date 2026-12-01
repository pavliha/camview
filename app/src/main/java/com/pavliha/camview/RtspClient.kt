package com.pavliha.camview

import android.util.Base64
import android.util.Log
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.security.MessageDigest

enum class VideoCodec(val mime: String, val label: String) {
    H264("video/avc", "H.264"),
    H265("video/hevc", "H.265"),
}

/**
 * Minimal RTSP client: RTP interleaved over the RTSP TCP connection, video track only.
 * Basic and Digest auth. No jitter buffer: every RTP packet goes straight to the listener.
 */
class RtspClient(
    private val url: String,
    private val user: String,
    private val pass: String,
    private val listener: Listener,
) {
    interface Listener {
        fun onConnected(codec: VideoCodec, sdpParams: List<ByteArray>)
        fun onRtp(payload: ByteArray, offset: Int, length: Int, timestamp: Long, marker: Boolean, seq: Int)
        fun onBytes(count: Int)
        fun onError(e: Exception)
    }

    private class Response(val code: Int, val headers: Map<String, List<String>>, val body: String) {
        fun header(name: String): String? = headers[name.lowercase()]?.firstOrNull()
    }

    @Volatile private var running = false
    @Volatile private var socket: Socket? = null
    private lateinit var input: InputStream
    private lateinit var output: OutputStream
    private val writeLock = Any()
    private var cseq = 0
    private var nonceCount = 0
    @Volatile private var session: String? = null
    private var sessionTimeoutSec = 60
    private var authChallenge: String? = null
    private var videoChannel = 0
    @Volatile private var aggregateUrl: String? = null
    private var rtpBuf = ByteArray(128 * 1024)

    fun start() {
        running = true
        Thread({ runLoop() }, "rtsp").start()
    }

    fun stop() {
        running = false
        val s = socket ?: return
        Thread {
            try {
                val base = aggregateUrl
                if (base != null && session != null) send("TEARDOWN", base, emptyMap())
            } catch (_: Exception) {
            }
            try { s.close() } catch (_: Exception) {}
        }.start()
    }

    private fun runLoop() {
        try {
            val uri = URI(url)
            val host = uri.host ?: throw IOException("No host in $url")
            val port = if (uri.port > 0) uri.port else 554
            val path = (uri.rawPath?.ifEmpty { "/" } ?: "/") + (uri.rawQuery?.let { "?$it" } ?: "")
            val requestUrl = "rtsp://$host:$port$path"

            val s = Socket()
            socket = s
            s.tcpNoDelay = true
            s.receiveBufferSize = 512 * 1024
            s.connect(InetSocketAddress(host, port), 5000)
            if (!running) return
            s.soTimeout = 10_000
            input = BufferedInputStream(s.getInputStream(), 256 * 1024)
            output = s.getOutputStream()

            request("OPTIONS", requestUrl)
            val describe = request("DESCRIBE", requestUrl, mapOf("Accept" to "application/sdp"))
            if (describe.code == 401) throw AuthException()
            if (describe.code != 200) throw IOException("DESCRIBE failed (${describe.code})")
            val base = describe.header("content-base") ?: describe.header("content-location") ?: requestUrl
            val sdp = Sdp.parse(describe.body, base)
            Log.i(TAG, "SDP: ${sdp.codec.label}, control ${sdp.controlUrl}, ${sdp.params.size} param sets")

            val setup = request("SETUP", sdp.controlUrl, mapOf("Transport" to "RTP/AVP/TCP;unicast;interleaved=0-1"))
            if (setup.code != 200) throw IOException("SETUP failed (${setup.code})")
            val sessionHeader = setup.header("session") ?: throw IOException("Camera sent no session")
            session = sessionHeader.substringBefore(';').trim()
            Regex("timeout=(\\d+)").find(sessionHeader)?.groupValues?.get(1)?.toIntOrNull()?.let { sessionTimeoutSec = it }
            setup.header("transport")?.let { t ->
                Regex("interleaved=(\\d+)").find(t)?.groupValues?.get(1)?.toIntOrNull()?.let { videoChannel = it }
            }

            aggregateUrl = base
            val play = request("PLAY", base, mapOf("Range" to "npt=0.000-"))
            if (play.code != 200) throw IOException("PLAY failed (${play.code})")

            listener.onConnected(sdp.codec, sdp.params)
            readLoop(base)
        } catch (e: Exception) {
            if (running) listener.onError(e)
        } finally {
            try { socket?.close() } catch (_: Exception) {}
        }
    }

    private fun readLoop(baseUrl: String) {
        val keepAliveMs = (sessionTimeoutSec * 1000L / 2).coerceIn(5_000, 30_000)
        var lastKeepAlive = System.currentTimeMillis()
        while (running) {
            when (val b = input.read()) {
                -1 -> throw EOFException("Camera closed the connection")
                '$'.code -> readInterleaved()
                'R'.code -> readResponse(b) // keep-alive reply, ignored
                else -> {} // stray byte, skip
            }
            val now = System.currentTimeMillis()
            if (now - lastKeepAlive > keepAliveMs) {
                send("GET_PARAMETER", baseUrl, emptyMap())
                lastKeepAlive = now
            }
        }
    }

    private fun readInterleaved() {
        val channel = readByte()
        val len = (readByte() shl 8) or readByte()
        if (len > rtpBuf.size) rtpBuf = ByteArray(len)
        readFully(rtpBuf, 0, len)
        listener.onBytes(len + 4)
        if (channel == videoChannel && len >= 12) parseRtp(rtpBuf, len)
    }

    private fun parseRtp(p: ByteArray, len: Int) {
        val b0 = p[0].toInt() and 0xff
        if ((b0 shr 6) != 2) return
        val padding = (b0 and 0x20) != 0
        val extension = (b0 and 0x10) != 0
        val csrcCount = b0 and 0x0f
        val marker = (p[1].toInt() and 0x80) != 0
        val seq = ((p[2].toInt() and 0xff) shl 8) or (p[3].toInt() and 0xff)
        val ts = ((p[4].toLong() and 0xff) shl 24) or ((p[5].toLong() and 0xff) shl 16) or
            ((p[6].toLong() and 0xff) shl 8) or (p[7].toLong() and 0xff)
        var off = 12 + csrcCount * 4
        if (extension) {
            if (off + 4 > len) return
            val extWords = ((p[off + 2].toInt() and 0xff) shl 8) or (p[off + 3].toInt() and 0xff)
            off += 4 + extWords * 4
        }
        var end = len
        if (padding) end -= p[len - 1].toInt() and 0xff
        if (off >= end) return
        listener.onRtp(p, off, end - off, ts, marker, seq)
    }

    // ---- RTSP request / response ----

    private fun request(method: String, uri: String, extra: Map<String, String> = emptyMap()): Response {
        send(method, uri, extra)
        var r = readResponse()
        if (r.code == 401 && user.isNotEmpty() && authChallenge == null) {
            val challenges = r.headers["www-authenticate"].orEmpty()
            authChallenge = challenges.firstOrNull { it.startsWith("Digest", ignoreCase = true) }
                ?: challenges.firstOrNull { it.startsWith("Basic", ignoreCase = true) }
            if (authChallenge != null) {
                send(method, uri, extra)
                r = readResponse()
            }
        }
        return r
    }

    private fun send(method: String, uri: String, extra: Map<String, String>) {
        val sb = StringBuilder()
            .append(method).append(' ').append(uri).append(" RTSP/1.0\r\n")
            .append("CSeq: ").append(++cseq).append("\r\n")
            .append("User-Agent: CamView\r\n")
        authorization(method, uri)?.let { sb.append("Authorization: ").append(it).append("\r\n") }
        session?.let { sb.append("Session: ").append(it).append("\r\n") }
        for ((k, v) in extra) sb.append(k).append(": ").append(v).append("\r\n")
        sb.append("\r\n")
        synchronized(writeLock) {
            output.write(sb.toString().toByteArray(Charsets.US_ASCII))
            output.flush()
        }
    }

    private fun readResponse(firstByte: Int = -1): Response {
        var status: String
        var b = firstByte
        while (true) {
            if (b == -1) b = input.read()
            if (b < 0) throw EOFException("Camera closed the connection")
            if (b == '$'.code) { readInterleaved(); b = -1; continue }
            if (b == '\r'.code || b == '\n'.code) { b = -1; continue }
            status = b.toChar() + readLine()
            break
        }
        if (!status.startsWith("RTSP/")) throw IOException("Unexpected reply: $status")
        val code = status.split(' ').getOrNull(1)?.toIntOrNull() ?: throw IOException("Bad status: $status")
        val headers = HashMap<String, MutableList<String>>()
        while (true) {
            val line = readLine()
            if (line.isEmpty()) break
            val i = line.indexOf(':')
            if (i <= 0) continue
            headers.getOrPut(line.substring(0, i).trim().lowercase()) { mutableListOf() }
                .add(line.substring(i + 1).trim())
        }
        val len = headers["content-length"]?.firstOrNull()?.toIntOrNull() ?: 0
        val body = ByteArray(len)
        readFully(body, 0, len)
        return Response(code, headers, String(body, Charsets.UTF_8))
    }

    private fun authorization(method: String, uri: String): String? {
        val challenge = authChallenge ?: return null
        if (challenge.startsWith("Basic", ignoreCase = true)) {
            return "Basic " + Base64.encodeToString("$user:$pass".toByteArray(), Base64.NO_WRAP)
        }
        val p = Regex("(\\w+)=(?:\"([^\"]*)\"|([^,\\s]+))").findAll(challenge.substring(6))
            .associate { it.groupValues[1].lowercase() to it.groupValues[2].ifEmpty { it.groupValues[3] } }
        val realm = p["realm"].orEmpty()
        val nonce = p["nonce"].orEmpty()
        val ha1 = md5("$user:$realm:$pass")
        val ha2 = md5("$method:$uri")
        val qop = p["qop"]?.split(',')?.map { it.trim() }?.firstOrNull { it == "auth" }
        val sb = StringBuilder("Digest username=\"$user\", realm=\"$realm\", nonce=\"$nonce\", uri=\"$uri\"")
        if (qop != null) {
            val nc = "%08x".format(++nonceCount)
            val cnonce = md5(System.nanoTime().toString()).take(16)
            sb.append(", qop=$qop, nc=$nc, cnonce=\"$cnonce\", response=\"${md5("$ha1:$nonce:$nc:$cnonce:$qop:$ha2")}\"")
        } else {
            sb.append(", response=\"${md5("$ha1:$nonce:$ha2")}\"")
        }
        p["opaque"]?.let { sb.append(", opaque=\"$it\"") }
        return sb.toString()
    }

    private fun md5(s: String): String =
        MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    // ---- stream helpers ----

    private fun readByte(): Int {
        val b = input.read()
        if (b < 0) throw EOFException("Camera closed the connection")
        return b
    }

    private fun readLine(): String {
        val sb = StringBuilder()
        while (true) {
            val c = readByte()
            if (c == '\n'.code) break
            if (c != '\r'.code) sb.append(c.toChar())
        }
        return sb.toString()
    }

    private fun readFully(buf: ByteArray, off: Int, len: Int) {
        var done = 0
        while (done < len) {
            val n = input.read(buf, off + done, len - done)
            if (n < 0) throw EOFException("Camera closed the connection")
            done += n
        }
    }

    class AuthException : IOException("Wrong user name or password")

    companion object {
        const val TAG = "CamView"
    }
}

class Sdp(val codec: VideoCodec, val controlUrl: String, val params: List<ByteArray>) {
    companion object {
        fun parse(sdp: String, base: String): Sdp {
            var inVideo = false
            var payloadType = -1
            var codec: VideoCodec? = null
            var control: String? = null
            var fmtp = ""
            for (raw in sdp.lines()) {
                val line = raw.trim()
                if (line.startsWith("m=")) {
                    if (inVideo && codec != null) break
                    inVideo = line.startsWith("m=video")
                    if (inVideo) payloadType = line.split(' ').getOrNull(3)?.toIntOrNull() ?: -1
                    continue
                }
                if (!inVideo) continue
                when {
                    line.startsWith("a=rtpmap:") -> {
                        val rest = line.removePrefix("a=rtpmap:")
                        if (rest.substringBefore(' ').toIntOrNull() == payloadType) {
                            codec = when (rest.substringAfter(' ').substringBefore('/').uppercase()) {
                                "H264" -> VideoCodec.H264
                                "H265", "HEVC" -> VideoCodec.H265
                                else -> null
                            }
                        }
                    }
                    line.startsWith("a=fmtp:") -> {
                        val rest = line.removePrefix("a=fmtp:")
                        if (rest.substringBefore(' ').toIntOrNull() == payloadType) fmtp = rest.substringAfter(' ')
                    }
                    line.startsWith("a=control:") -> control = line.removePrefix("a=control:").trim()
                }
            }
            val c = codec ?: throw IOException("Camera video is not H.264 or H.265")

            val fields = fmtp.split(';').map { it.trim() }.filter { it.contains('=') }
                .associate { it.substringBefore('=').lowercase() to it.substringAfter('=') }
            val keys = if (c == VideoCodec.H264) listOf("sprop-parameter-sets") else listOf("sprop-vps", "sprop-sps", "sprop-pps")
            val params = keys.flatMap { k -> fields[k]?.split(',').orEmpty() }
                .mapNotNull { runCatching { Base64.decode(it.trim(), Base64.DEFAULT) }.getOrNull() }
                .filter { it.isNotEmpty() }

            val ctl = control.orEmpty()
            val url = when {
                ctl.isEmpty() || ctl == "*" -> base
                ctl.startsWith("rtsp://", ignoreCase = true) -> ctl
                else -> base.trimEnd('/') + "/" + ctl
            }
            return Sdp(c, url, params)
        }
    }
}
