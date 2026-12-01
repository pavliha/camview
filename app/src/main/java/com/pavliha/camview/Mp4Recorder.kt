package com.pavliha.camview

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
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
        m.start()
        muxer = m
    }

    fun write(nals: List<ByteArray>, ptsUs: Long, key: Boolean) {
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
    }
}
