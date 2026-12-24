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
import android.provider.DocumentsContract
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
    private val finish: (Boolean) -> Unit,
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
        try { finish(ok) } catch (_: Exception) { }
        return ok
    }

    companion object {
        const val FOLDER = "GrooveCamLink"

        fun prefs(ctx: Context) = ctx.getSharedPreferences("camlink", Context.MODE_PRIVATE)

        /** The chosen external folder (SD card / USB), or null when recording to the phone. */
        fun treeUri(ctx: Context): Uri? {
            val p = prefs(ctx)
            if (p.getString("recStore", "phone") != "external") return null
            return p.getString("recTree", null)?.let { Uri.parse(it) }
        }

        fun treeReady(ctx: Context, tree: Uri): Boolean = try {
            ctx.contentResolver.persistedUriPermissions.any { it.uri == tree && it.isWritePermission } &&
                ctx.contentResolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree)),
                    arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)?.use { true } == true
        } catch (_: Exception) { false }

        fun open(
            ctx: Context, name: String, hasAudio: Boolean,
            videoFormat: () -> MediaFormat?, audioFormat: () -> MediaFormat?,
        ): Mp4Recorder? {
            val app = ctx.applicationContext
            val safe = name.ifBlank { "cam" }.replace(Regex("[^A-Za-z0-9_-]"), "_")
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val display = "${safe}_$stamp.mp4"
            val tree = treeUri(app)
            if (tree != null) {
                val r = openTree(app, tree, display, hasAudio, videoFormat, audioFormat)
                if (r != null) return r
                Diag.log("External storage not available, recording to the phone instead")
            }
            return openPhone(app, display, hasAudio, videoFormat, audioFormat)
        }

        private fun openTree(app: Context, tree: Uri, display: String, hasAudio: Boolean,
                             vf: () -> MediaFormat?, af: () -> MediaFormat?): Mp4Recorder? {
            var doc: Uri? = null
            return try {
                if (!treeReady(app, tree)) return null
                val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
                doc = DocumentsContract.createDocument(app.contentResolver, parent, "video/mp4", display) ?: return null
                val pfd = app.contentResolver.openFileDescriptor(doc, "rw")
                if (pfd == null) { DocumentsContract.deleteDocument(app.contentResolver, doc); return null }
                val d = doc
                Mp4Recorder(app, d, display, pfd, hasAudio, vf, af) { ok ->
                    if (!ok) try { DocumentsContract.deleteDocument(app.contentResolver, d) } catch (_: Exception) {}
                }
            } catch (_: Exception) {
                try { if (doc != null) DocumentsContract.deleteDocument(app.contentResolver, doc) } catch (_: Exception) {}
                null
            }
        }

        private fun phoneDir(app: Context): java.io.File? {
            val base = app.getExternalFilesDir(android.os.Environment.DIRECTORY_MOVIES) ?: app.filesDir
            return java.io.File(base, FOLDER).also { it.mkdirs() }
        }

        private fun openPhone(app: Context, display: String, hasAudio: Boolean,
                              vf: () -> MediaFormat?, af: () -> MediaFormat?): Mp4Recorder? = try {
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, display)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/$FOLDER")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val uri = app.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                val pfd = if (uri != null) app.contentResolver.openFileDescriptor(uri, "rw") else null
                if (uri == null || pfd == null) null
                else Mp4Recorder(app, uri, display, pfd, hasAudio, vf, af) { ok ->
                    if (ok) app.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
                    else app.contentResolver.delete(uri, null, null)
                }
            } else {
                // Android 8 and 9: a private movies folder (no storage permission needed); the Recordings tab lists it.
                val f = java.io.File(phoneDir(app), display)
                val pfd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE)
                val uri = androidx.core.content.FileProvider.getUriForFile(app, "${app.packageName}.files", f)
                Mp4Recorder(app, uri, display, pfd, hasAudio, vf, af) { ok -> if (!ok) f.delete() }
            }
        } catch (_: Exception) { null }
    }
}

/** One saved video in the library. */
data class RecItem(val uri: Uri, val name: String, val sizeBytes: Long, val addedSec: Long, val durationMs: Long, val path: String? = null)

object RecordingLibrary {
    fun list(ctx: Context): List<RecItem> {
        val out = ArrayList<RecItem>()
        out += listPhone(ctx)
        Mp4Recorder.treeUri(ctx)?.let { out += listTree(ctx, it) }
        return out.sortedByDescending { it.addedSec }
    }

    private fun listPhone(ctx: Context): List<RecItem> {
        val out = ArrayList<RecItem>()
        try {
            if (android.os.Build.VERSION.SDK_INT >= 29) {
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
            } else {
                val base = ctx.getExternalFilesDir(android.os.Environment.DIRECTORY_MOVIES) ?: ctx.filesDir
                java.io.File(base, Mp4Recorder.FOLDER).listFiles { f -> f.name.endsWith(".mp4") }?.forEach { f ->
                    val uri = androidx.core.content.FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f)
                    out += RecItem(uri, f.name, f.length(), f.lastModified() / 1000, durationOf(ctx, uri), f.absolutePath)
                }
            }
        } catch (_: Exception) { }
        return out
    }

    private fun listTree(ctx: Context, tree: Uri): List<RecItem> {
        val out = ArrayList<RecItem>()
        try {
            val kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            val proj = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
            )
            ctx.contentResolver.query(kids, proj, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(1) ?: continue
                    if (!name.endsWith(".mp4", true) || c.getString(4) == DocumentsContract.Document.MIME_TYPE_DIR) continue
                    val uri = DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0))
                    out += RecItem(uri, name, c.getLong(2), c.getLong(3) / 1000, durationOf(ctx, uri))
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

    /** Small preview picture that works for phone files, MediaStore and SD-card documents. */
    fun thumbnail(ctx: Context, item: RecItem): android.graphics.Bitmap? {
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            try { return ctx.contentResolver.loadThumbnail(item.uri, android.util.Size(320, 180), null) } catch (_: Exception) { }
        }
        return try {
            val r = MediaMetadataRetriever()
            r.setDataSource(ctx, item.uri)
            val f = r.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            r.release()
            f?.let { android.graphics.Bitmap.createScaledBitmap(it, 320, maxOf(1, 320 * it.height / it.width), true) }
        } catch (_: Exception) { null }
    }

    fun delete(ctx: Context, item: RecItem): Boolean = try {
        when {
            item.path != null -> java.io.File(item.path).delete()
            DocumentsContract.isDocumentUri(ctx, item.uri) -> DocumentsContract.deleteDocument(ctx.contentResolver, item.uri)
            else -> ctx.contentResolver.delete(item.uri, null, null) > 0
        }
    } catch (_: Exception) { false }
}
