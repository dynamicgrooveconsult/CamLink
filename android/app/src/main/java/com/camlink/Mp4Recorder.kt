package com.camlink

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Local recording: writes the SAME encoded video and audio that go to the network into a normal MP4
 * (Movies/GrooveCamLink, visible in the phone's gallery). Video and audio share one clock, so they stay in sync,
 * and recording can start and stop independently of streaming.
 */
class Mp4Recorder private constructor(
    private val ctx: Context,
    val uri: Uri,
    val displayName: String,
    private val pfd: ParcelFileDescriptor,
    private val hasAudio: Boolean,
    private val videoFormat: () -> MediaFormat?,
    private val audioFormat: () -> MediaFormat?,
) {
    private class Pending(val data: ByteArray, val ptsUs: Long)

    private val muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private var vTrack = -1
    private var aTrack = -1
    private var started = false
    private var closed = false
    private var baseUs = 0L
    private val pendingAudio = ArrayList<Pending>()
    private val info = MediaCodec.BufferInfo()
    val openedAtMs = System.currentTimeMillis()
    @Volatile var bytes = 0L
        private set

    @Synchronized fun writeVideo(data: ByteArray, ptsUs: Long, key: Boolean) {
        if (closed) return
        if (!started) {
            if (!key) return                       // a recording must begin on a key frame
            if (!tryStart(ptsUs)) return
        }
        writeSample(vTrack, data, ptsUs - baseUs, if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
    }

    @Synchronized fun writeAudio(data: ByteArray, ptsUs: Long) {
        if (closed || !hasAudio) return
        if (!started) {
            pendingAudio.add(Pending(data, ptsUs))
            if (pendingAudio.size > 600) pendingAudio.removeAt(0)     // ~12 s safety cap
            return
        }
        val t = ptsUs - baseUs
        if (t >= 0) writeSample(aTrack, data, t, 0)
    }

    private fun tryStart(firstKeyPtsUs: Long): Boolean {
        val vf = videoFormat() ?: return false
        val af = if (hasAudio) (audioFormat() ?: return false) else null
        return try {
            vTrack = muxer.addTrack(vf)
            if (af != null) aTrack = muxer.addTrack(af)
            muxer.start()
            started = true
            baseUs = firstKeyPtsUs
            for (p in pendingAudio) { val t = p.ptsUs - baseUs; if (t >= 0) writeSample(aTrack, p.data, t, 0) }
            pendingAudio.clear()
            true
        } catch (_: Exception) { false }
    }

    private fun writeSample(track: Int, data: ByteArray, ptsUs: Long, flags: Int) {
        try {
            info.set(0, data.size, maxOf(0L, ptsUs), flags)
            muxer.writeSampleData(track, ByteBuffer.wrap(data), info)
            bytes += data.size
        } catch (_: Exception) { }
    }

    /** Finish the file so it plays everywhere. Returns true if a playable file was kept. */
    @Synchronized fun close(): Boolean {
        if (closed) return started
        closed = true
        var ok = false
        try { if (started) { muxer.stop(); ok = true } } catch (_: Exception) { }
        try { muxer.release() } catch (_: Exception) { }
        try { pfd.close() } catch (_: Exception) { }
        try {
            if (ok) {
                val v = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                ctx.contentResolver.update(uri, v, null, null)
            } else {
                ctx.contentResolver.delete(uri, null, null)       // nothing was recorded
            }
        } catch (_: Exception) { }
        return ok
    }

    companion object {
        const val FOLDER = "GrooveCamLink"

        fun open(
            ctx: Context, name: String, hasAudio: Boolean,
            videoFormat: () -> MediaFormat?, audioFormat: () -> MediaFormat?,
        ): Mp4Recorder? = try {
            val safe = name.ifBlank { "cam" }.replace(Regex("[^A-Za-z0-9_-]"), "_")
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val display = "${safe}_$stamp.mp4"
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, display)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/$FOLDER")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = ctx.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            val pfd = if (uri != null) ctx.contentResolver.openFileDescriptor(uri, "rw") else null
            if (uri == null || pfd == null) null
            else Mp4Recorder(ctx.applicationContext, uri, display, pfd, hasAudio, videoFormat, audioFormat)
        } catch (_: Exception) { null }
    }
}

/** One saved video in the library. */
data class RecItem(val uri: Uri, val name: String, val sizeBytes: Long, val addedSec: Long, val durationMs: Long)

object RecordingLibrary {
    fun list(ctx: Context): List<RecItem> {
        val out = ArrayList<RecItem>()
        try {
            val proj = arrayOf(
                MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.SIZE,
                MediaStore.Video.Media.DATE_ADDED, MediaStore.Video.Media.DURATION,
            )
            ctx.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI, proj,
                "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?", arrayOf("Movies/${Mp4Recorder.FOLDER}%"),
                "${MediaStore.Video.Media.DATE_ADDED} DESC",
            )?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
                    var dur = c.getLong(4)
                    if (dur <= 0) dur = durationOf(ctx, uri)
                    out += RecItem(uri, c.getString(1) ?: "video.mp4", c.getLong(2), c.getLong(3), dur)
                }
            }
        } catch (_: Exception) { }
        return out
    }

    private fun durationOf(ctx: Context, uri: Uri): Long = try {
        val r = MediaMetadataRetriever()
        r.setDataSource(ctx, uri)
        val d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        r.release(); d
    } catch (_: Exception) { 0L }

    fun delete(ctx: Context, item: RecItem): Boolean = try {
        ctx.contentResolver.delete(item.uri, null, null) > 0
    } catch (_: Exception) { false }
}
