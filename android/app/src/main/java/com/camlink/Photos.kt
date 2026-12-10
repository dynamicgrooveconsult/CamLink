package com.camlink

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import java.io.OutputStream

/** Saves still photos next to the recordings: the SD card / USB folder chosen in Settings, else the phone's Pictures/GrooveCamLink. */
object PhotoSaver {
    /** Returns a short place name ("Pictures/GrooveCamLink", "SD card / USB folder") or null on failure. */
    fun save(ctx: Context, name: String, mime: String, write: (OutputStream) -> Unit): String? {
        val app = ctx.applicationContext
        val tree = Mp4Recorder.treeUri(app)
        if (tree != null && Mp4Recorder.treeReady(app, tree)) {
            try {
                val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
                val doc = DocumentsContract.createDocument(app.contentResolver, parent, mime, name)
                if (doc != null) {
                    app.contentResolver.openOutputStream(doc)?.use { write(it) }
                    return "your SD card / USB folder"
                }
            } catch (e: Exception) { Diag.log("photo to external folder failed: ${e.message}") }
        }
        return try {
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                val v = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, mime)
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/${Mp4Recorder.FOLDER}")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val uri: Uri = app.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v) ?: return null
                app.contentResolver.openOutputStream(uri)?.use { write(it) }
                app.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
                "Pictures/${Mp4Recorder.FOLDER}"
            } else {
                val dir = java.io.File(app.getExternalFilesDir(android.os.Environment.DIRECTORY_PICTURES) ?: app.filesDir, Mp4Recorder.FOLDER).also { it.mkdirs() }
                java.io.FileOutputStream(java.io.File(dir, name)).use { write(it) }
                "the app's Pictures folder"
            }
        } catch (e: Exception) { Diag.log("photo save failed: ${e.message}"); null }
    }
}
