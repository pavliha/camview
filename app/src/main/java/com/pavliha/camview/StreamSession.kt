package com.pavliha.camview

import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class StreamSession(
    private val context: Context,
    surface: Surface,
    url: String,
    user: String,
    pass: String,
    private val callback: Callback,
) : RtspClient.Listener {

    interface Callback {
        fun onVideoSize(width: Int, height: Int)
        fun onFailed(e: Exception)
        fun onRecordingFailed(e: Exception)
    }

    private val rtsp = RtspClient(url, user, pass, this)
    @Volatile var codec: VideoCodec? = null; private set
    @Volatile var width = 0; private set
    @Volatile var height = 0; private set
    @Volatile var lowLatency = false; private set
    val bytes = AtomicLong()
    val framesRendered = AtomicLong()
    val framesDropped = AtomicLong()

    @Volatile var decodeLatencyMs = 0.0; private set
    private val arrivals = java.util.concurrent.ConcurrentHashMap<Long, Long>()

    private var depacketizer: Depacketizer? = null
    private var vps: ByteArray? = null
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private var lastTs32 = -1L
    private var extTs = 0L

    private val decoderLock = Any()
    private var output: Surface? = surface
    private var decoder: MediaCodec? = null
    private val freeInputs = LinkedBlockingQueue<Int>()
    private val decoderThread = HandlerThread("decoder").apply { start() }
    @Volatile private var closed = false

    private val recLock = Any()
    private var recorder: Mp4Recorder? = null
    @Volatile private var recordPending = false
    @Volatile private var recordStartedAt = 0L

    val isRecording: Boolean get() = recordPending || recorder != null
    val recordingSeconds: Long
        get() = if (recorder != null) (SystemClock.elapsedRealtime() - recordStartedAt) / 1000 else 0

    fun start() = rtsp.start()

    fun stop() {
        closed = true
        rtsp.stop()
        stopRecording()
        synchronized(decoderLock) { releaseDecoder() }
        decoderThread.quitSafely()
    }

    fun setSurface(surface: Surface?) = synchronized(decoderLock) {
        output = surface
        releaseDecoder()
    }

    fun startRecording() {
        recordPending = true
    }

    fun stopRecording(): Uri? = synchronized(recLock) {
        recordPending = false
        val r = recorder ?: return null
        recorder = null
        r.stop()
    }

    override fun onConnected(codec: VideoCodec, sdpParams: List<ByteArray>) {
        this.codec = codec
        sdpParams.forEach { storeParam(codec, it) }
        depacketizer = Depacketizer(codec) { nals, ts -> onAccessUnit(codec, nals, ts) }
    }

    override fun onRtp(payload: ByteArray, offset: Int, length: Int, timestamp: Long, marker: Boolean, seq: Int) {
        depacketizer?.push(payload, offset, length, timestamp, marker, seq)
    }

    override fun onBytes(count: Int) {
        bytes.addAndGet(count.toLong())
    }

    override fun onError(e: Exception) {
        if (!closed) callback.onFailed(e)
    }

    private fun storeParam(c: VideoCodec, nal: ByteArray) {
        if (nal.isEmpty()) return
        when (Nal.type(c, nal)) {
            7 -> if (c == VideoCodec.H264) sps = nal
            8 -> if (c == VideoCodec.H264) pps = nal
            32 -> if (c == VideoCodec.H265) vps = nal
            33 -> if (c == VideoCodec.H265) sps = nal
            34 -> if (c == VideoCodec.H265) pps = nal
        }
    }

    private fun haveParams(c: VideoCodec) = sps != null && pps != null && (c == VideoCodec.H264 || vps != null)

    private fun paramSets(): List<ByteArray> = listOfNotNull(vps, sps, pps)

    private fun onAccessUnit(c: VideoCodec, nals: List<ByteArray>, ts32: Long) {
        var key = false
        for (n in nals) {
            if (n.isEmpty()) continue
            val t = Nal.type(c, n)
            if (Nal.isParamSet(c, t)) storeParam(c, n)
            if (Nal.isKey(c, t)) key = true
        }
        if (lastTs32 >= 0) {
            var d = ts32 - lastTs32
            if (d > 0x7fffffffL) d -= 0x100000000L else if (d < -0x7fffffffL) d += 0x100000000L
            extTs += d
        }
        lastTs32 = ts32
        val ptsUs = extTs * 100 / 9

        feedDecoder(c, nals, ptsUs, key)
        feedRecorder(c, nals, ptsUs, key)
    }

    private fun feedDecoder(c: VideoCodec, nals: List<ByteArray>, ptsUs: Long, key: Boolean) {
        val arrivedAt = System.nanoTime()
        synchronized(decoderLock) {
            if (closed) return
            if (decoder == null) {
                val out = output
                if (out == null || !key || !haveParams(c)) { framesDropped.incrementAndGet(); return }
                decoder = createDecoder(c, out) ?: return
            }
            val dec = decoder ?: return
            try {
                val idx = freeInputs.poll(200, TimeUnit.MILLISECONDS)
                if (idx == null) { framesDropped.incrementAndGet(); return }
                val buf = dec.getInputBuffer(idx) ?: return
                buf.clear()
                val size = nals.sumOf { 4 + it.size }
                if (size > buf.capacity()) {
                    freeInputs.offer(idx)
                    framesDropped.incrementAndGet()
                    Log.w(TAG, "frame of $size bytes exceeds input buffer ${buf.capacity()}")
                    return
                }
                for (n in nals) { buf.put(Nal.START); buf.put(n) }
                if (arrivals.size > 256) arrivals.clear()
                arrivals[ptsUs] = arrivedAt
                dec.queueInputBuffer(idx, 0, size, ptsUs, 0)
            } catch (e: IllegalStateException) {
                Log.w(TAG, "decoder input failed, restarting at next key frame", e)
                releaseDecoder()
            }
        }
    }

    private fun createDecoder(c: VideoCodec, out: Surface): MediaCodec? {
        freeInputs.clear()
        val base = MediaFormat.createVideoFormat(c.mime, 1920, 1080).apply {
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4 * 1024 * 1024)
            val params = paramSets()
            if (c == VideoCodec.H264) {
                setByteBuffer("csd-0", annexB(params.filter { Nal.type(c, it) == 7 }))
                setByteBuffer("csd-1", annexB(params.filter { Nal.type(c, it) == 8 }))
            } else {
                setByteBuffer("csd-0", annexB(params))
            }
        }
        for (attempt in 0..1) {
            val f = MediaFormat(base)
            if (attempt == 0) {
                if (Build.VERSION.SDK_INT >= 30) f.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                f.setInteger("vendor.qti-ext-dec-low-latency.enable", 1)
                f.setInteger("vendor.qti-ext-dec-picture-order.enable", 1)
            }
            var mc: MediaCodec? = null
            try {
                mc = MediaCodec.createDecoderByType(c.mime)
                mc.setCallback(decoderCallback, Handler(decoderThread.looper))
                mc.configure(f, out, null, 0)
                mc.start()
                lowLatency = attempt == 0
                Log.i(TAG, "decoder ${mc.name} started, lowLatency=$lowLatency")
                return mc
            } catch (e: Exception) {
                Log.w(TAG, "decoder configure attempt $attempt failed", e)
                runCatching { mc?.release() }
                freeInputs.clear()
            }
        }
        callback.onFailed(IOException("This phone cannot decode ${c.label}"))
        return null
    }

    private fun releaseDecoder() {
        val d = decoder ?: return
        decoder = null
        runCatching { d.stop() }
        runCatching { d.release() }
        freeInputs.clear()
    }

    private val decoderCallback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
            freeInputs.offer(index)
        }

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            try {
                codec.releaseOutputBuffer(index, true)
                framesRendered.incrementAndGet()
                arrivals.remove(info.presentationTimeUs)?.let { t0 ->
                    val ms = (System.nanoTime() - t0) / 1e6
                    decodeLatencyMs = if (decodeLatencyMs == 0.0) ms else decodeLatencyMs * 0.9 + ms * 0.1
                }
            } catch (_: IllegalStateException) {
            }
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            Log.e(TAG, "decoder error", e)
            if (!closed) callback.onFailed(e)
        }

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            var w = format.getInteger(MediaFormat.KEY_WIDTH)
            var h = format.getInteger(MediaFormat.KEY_HEIGHT)
            if (format.containsKey("crop-left") && format.containsKey("crop-right")) {
                w = format.getInteger("crop-right") - format.getInteger("crop-left") + 1
            }
            if (format.containsKey("crop-top") && format.containsKey("crop-bottom")) {
                h = format.getInteger("crop-bottom") - format.getInteger("crop-top") + 1
            }
            width = w
            height = h
            callback.onVideoSize(w, h)
        }
    }

    private fun feedRecorder(c: VideoCodec, nals: List<ByteArray>, ptsUs: Long, key: Boolean) {
        synchronized(recLock) {
            if (recordPending && recorder == null) {
                if (!key || !haveParams(c)) return
                recordPending = false
                try {
                    val w = if (width > 0) width else 1920
                    val h = if (height > 0) height else 1080
                    recorder = Mp4Recorder(context, c, paramSets(), w, h).also { it.start() }
                    recordStartedAt = SystemClock.elapsedRealtime()
                } catch (e: Exception) {
                    Log.e(TAG, "recorder start failed", e)
                    recorder = null
                    callback.onRecordingFailed(e)
                    return
                }
            }
            recorder?.write(nals, ptsUs, key)
        }
    }

    private fun annexB(nals: List<ByteArray>): java.nio.ByteBuffer {
        val buf = java.nio.ByteBuffer.allocate(nals.sumOf { 4 + it.size })
        for (n in nals) { buf.put(Nal.START); buf.put(n) }
        buf.flip()
        return buf
    }

    companion object {
        const val TAG = "CamView"
    }
}
