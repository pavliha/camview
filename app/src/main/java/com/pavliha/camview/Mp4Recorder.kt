package com.pavliha.camview

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import java.io.IOException
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class Mp4Recorder(
    private val context: Context,
    private val codec: VideoCodec,
    params: List<ByteArray>,
    width: Int,
    height: Int,
) {
    val displayName = "CamView_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"

    private val format = MediaFormat.createVideoFormat(codec.mime, width, height).apply {
        if (codec == VideoCodec.H264) {
            setByteBuffer("csd-0", annexB(params.filter { Nal.type(codec, it) == 7 }))
            setByteBuffer("csd-1", annexB(params.filter { Nal.type(codec, it) == 8 }))
        } else {
            setByteBuffer("csd-0", annexB(params))
        }
    }

    private var uri: Uri? = null
    private var pfd: ParcelFileDescriptor? = null
    private var muxer: MediaMuxer? = null
    private var track = -1
    private var mic: Mic? = null
    private var firstPts = -1L
    private var lastPts = -1L
    private var samples = 0
    private var failed = false
    private val info = MediaCodec.BufferInfo()

    fun start() {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/CamView")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val u = resolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
            ?: throw IOException("Cannot create video file")
        uri = u
        val fd = resolver.openFileDescriptor(u, "rw") ?: throw IOException("Cannot open video file")
        pfd = fd
        val m = MediaMuxer(fd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        track = m.addTrack(format)
        val audio = openMic()?.let { Mic(it, m.addTrack(micFormat())) }
        m.start()
        muxer = m
        mic = audio?.also { it.start() }
    }

    private fun openMic(): AudioRecord? {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return null
        val min = AudioRecord.getMinBufferSize(MIC_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val r = runCatching {
            AudioRecord(MediaRecorder.AudioSource.CAMCORDER, MIC_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 8192) * 2)
        }.getOrNull() ?: return null
        return r.takeIf { it.state == AudioRecord.STATE_INITIALIZED } ?: run { r.release(); Log.w(TAG, "microphone unavailable, recording without audio"); null }
    }

    private fun writeAudio(audioTrack: Int, buf: ByteBuffer, audioInfo: MediaCodec.BufferInfo): Unit = synchronized(this) {
        val m = muxer ?: return
        if (failed) return
        try {
            m.writeSampleData(audioTrack, buf, audioInfo)
        } catch (e: Exception) {
            Log.e(TAG, "audio writeSampleData failed", e)
        }
    }

    private inner class Mic(private val record: AudioRecord, private val audioTrack: Int) : Thread("mic") {
        @Volatile private var running = true
        private val startNs = System.nanoTime()

        fun finish() {
            running = false
            join(2000)
        }

        override fun run() {
            val enc = runCatching {
                MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                    configure(micFormat().apply { setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384) }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    start()
                }
            }.onFailure { Log.e(TAG, "AAC encoder failed", it) }.getOrNull()
            if (enc == null) { record.release(); return }
            val out = MediaCodec.BufferInfo()
            var frames = 0L
            var lastPts = -1L
            try {
                record.startRecording()
                val offsetUs = (System.nanoTime() - startNs) / 1000
                while (running) {
                    val inIdx = enc.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = enc.getInputBuffer(inIdx)!!
                        buf.clear()
                        val n = record.read(buf, buf.capacity(), AudioRecord.READ_BLOCKING).coerceAtLeast(0)
                        enc.queueInputBuffer(inIdx, 0, n, offsetUs + frames * 1_000_000 / MIC_RATE, 0)
                        frames += n / 2
                    }
                    while (true) {
                        val outIdx = enc.dequeueOutputBuffer(out, 0)
                        if (outIdx < 0) break
                        if (out.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && out.size > 0 && out.presentationTimeUs > lastPts) {
                            lastPts = out.presentationTimeUs
                            writeAudio(audioTrack, enc.getOutputBuffer(outIdx)!!, out)
                        }
                        enc.releaseOutputBuffer(outIdx, false)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "audio capture failed", e)
            } finally {
                runCatching { record.stop() }
                record.release()
                runCatching { enc.stop() }
                enc.release()
            }
        }
    }

    fun write(nals: List<ByteArray>, ptsUs: Long, key: Boolean): Unit = synchronized(this) {
        val m = muxer ?: return
        if (failed) return
        val parts = nals.filter { it.isNotEmpty() && !Nal.isParamSet(codec, Nal.type(codec, it)) }
        val size = parts.sumOf { 4 + it.size }
        if (size == 0) return
        val buf = ByteBuffer.allocate(size)
        for (p in parts) { buf.put(Nal.START); buf.put(p) }
        buf.flip()
        if (firstPts < 0) firstPts = ptsUs
        var pts = ptsUs - firstPts
        if (pts <= lastPts) pts = lastPts + 1
        lastPts = pts
        info.set(0, size, pts, if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
        try {
            m.writeSampleData(track, buf, info)
            samples++
        } catch (e: Exception) {
            Log.e(TAG, "writeSampleData failed", e)
            failed = true
        }
    }

    fun stop(): Uri? {
        val resolver = context.contentResolver
        mic?.finish()
        mic = null
        var ok = samples > 0 && !failed
        try { muxer?.stop() } catch (e: Exception) { Log.e(TAG, "muxer stop", e); ok = false }
        try { muxer?.release() } catch (_: Exception) {}
        try { pfd?.close() } catch (_: Exception) {}
        muxer = null
        val u = uri ?: return null
        return if (ok) {
            resolver.update(u, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
            u
        } else {
            resolver.delete(u, null, null)
            null
        }
    }

    private fun annexB(nals: List<ByteArray>): ByteBuffer {
        val buf = ByteBuffer.allocate(nals.sumOf { 4 + it.size })
        for (n in nals) { buf.put(Nal.START); buf.put(n) }
        buf.flip()
        return buf
    }

    companion object {
        const val TAG = "CamView"
        private const val MIC_RATE = 44100

        private fun micFormat(): MediaFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, MIC_RATE, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 96_000)
            setByteBuffer("csd-0", ByteBuffer.wrap(byteArrayOf(0x12, 0x08)))
        }
    }
}
