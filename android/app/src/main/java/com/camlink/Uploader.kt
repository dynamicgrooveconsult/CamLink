package com.camlink

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.IBinder
import android.os.PowerManager
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Uploads a recorded video to YouTube and / or a Facebook Page, optionally scheduled by the platform. */
object Uploader {
    class Job(val uri: Uri, val title: String, val desc: String, val yt: Boolean, val ytPrivacy: String, val fb: FacebookApi.Page?, val publishAt: Long)

    @Volatile var status = ""
    @Volatile var busy = false
    @Volatile var pending: Job? = null
    private const val CHUNK = 16 * 262144                 // 4 MB, a multiple of 256 KB as YouTube requires

    fun start(ctx: Context, job: Job) {
        if (busy) return
        pending = job; busy = true; status = "Starting upload..."
        val i = Intent(ctx, UploadService::class.java)
        if (android.os.Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
    }

    private fun size(ctx: Context, u: Uri): Long = try { ctx.contentResolver.openAssetFileDescriptor(u, "r")?.use { it.length } ?: -1L } catch (_: Exception) { -1L }

    private fun skipFully(i: InputStream, n: Long) { var left = n; while (left > 0) { val k = i.skip(left); if (k <= 0) { if (i.read() < 0) break else left-- } else left -= k } }
    private fun readFully(i: InputStream, buf: ByteArray, len: Int): Int { var o = 0; while (o < len) { val k = i.read(buf, o, len - o); if (k < 0) break; o += k }; return o }

    fun run(ctx: Context, j: Job) {
        val total = size(ctx, j.uri)
        val results = ArrayList<String>()
        if (total <= 0) { status = "Could not read that video file."; busy = false; return }
        val mime = ctx.contentResolver.getType(j.uri) ?: "video/mp4"
        if (j.yt) {
            try { youtube(ctx, j, total, mime); results.add("YouTube: uploaded" + if (j.publishAt > 0) " (scheduled)" else "") }
            catch (e: Exception) { results.add("YouTube failed: ${e.message}") }
        }
        if (j.fb != null) {
            try { facebook(ctx, j, j.fb, total); results.add("Facebook: uploaded" + if (j.publishAt > 0) " (scheduled)" else "") }
            catch (e: Exception) { results.add("Facebook failed: ${e.message}") }
        }
        status = results.joinToString("  |  ")
        busy = false
    }

    private fun iso(t: Long) = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(t))

    // ------------------------------------------------------------------ YouTube (resumable upload)
    private fun youtube(ctx: Context, j: Job, total: Long, mime: String) {
        fun tok() = YouTubeApi.accessToken(ctx)
        val st = JSONObject().put("selfDeclaredMadeForKids", false)
        if (j.publishAt > 0) st.put("privacyStatus", "private").put("publishAt", iso(j.publishAt)) else st.put("privacyStatus", j.ytPrivacy)
        val meta = JSONObject().put("snippet", JSONObject().put("title", j.title).put("description", j.desc)).put("status", st).toString()
        var cn = URL("https://www.googleapis.com/upload/youtube/v3/videos?uploadType=resumable&part=snippet,status").openConnection() as HttpURLConnection
        cn.requestMethod = "POST"; cn.doOutput = true; cn.connectTimeout = 20000; cn.readTimeout = 30000
        cn.setRequestProperty("Authorization", "Bearer ${tok()}")
        cn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        cn.setRequestProperty("X-Upload-Content-Length", total.toString())
        cn.setRequestProperty("X-Upload-Content-Type", mime)
        cn.outputStream.use { it.write(meta.toByteArray()) }
        if (cn.responseCode !in 200..299) throw Exception(errText(cn))
        val loc = cn.getHeaderField("Location") ?: throw Exception("YouTube gave no upload address")
        var offset = 0L
        var fails = 0
        val buf = ByteArray(CHUNK)
        while (offset < total) {
            val len = minOf(CHUNK.toLong(), total - offset).toInt()
            try {
                val n = ctx.contentResolver.openInputStream(j.uri)!!.use { skipFully(it, offset); readFully(it, buf, len) }
                if (n < len) throw Exception("video file ended early")
                cn = URL(loc).openConnection() as HttpURLConnection
                cn.requestMethod = "PUT"; cn.doOutput = true; cn.connectTimeout = 20000; cn.readTimeout = 60000
                cn.setRequestProperty("Content-Range", "bytes $offset-${offset + len - 1}/$total")
                cn.setFixedLengthStreamingMode(len)
                cn.outputStream.use { it.write(buf, 0, len) }
                val code = cn.responseCode
                if (code == 200 || code == 201) { offset = total; status = "YouTube 100%"; break }
                if (code == 308) {
                    val r = cn.getHeaderField("Range")
                    offset = if (r != null) r.substringAfter("-").toLong() + 1 else offset
                } else if (code in 500..599) throw Exception("server $code") else throw Exception(errText(cn))
                fails = 0
                status = "YouTube ${offset * 100 / total}%"
            } catch (e: Exception) {
                if (++fails > 6) throw e
                Thread.sleep(3000L * fails)
                offset = resumeOffset(loc, total, offset)           // ask YouTube how much it really has
            }
        }
    }

    private fun resumeOffset(loc: String, total: Long, fallback: Long): Long = try {
        val c = URL(loc).openConnection() as HttpURLConnection
        c.requestMethod = "PUT"; c.doOutput = true; c.connectTimeout = 15000; c.readTimeout = 20000
        c.setRequestProperty("Content-Range", "bytes */$total"); c.setFixedLengthStreamingMode(0)
        c.outputStream.close()
        if (c.responseCode == 308) c.getHeaderField("Range")?.substringAfter("-")?.toLong()?.plus(1) ?: 0L else fallback
    } catch (_: Exception) { fallback }

    private fun errText(c: HttpURLConnection): String {
        val t = try { c.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty() } catch (_: Exception) { "" }
        val m = try { JSONObject(t).getJSONObject("error").optString("message") } catch (_: Exception) { t.take(160) }
        return when {
            t.contains("quotaExceeded") -> "Google's daily limit was reached (uploads are costly). Try again tomorrow."
            t.contains("uploadLimitExceeded") -> "This channel reached its daily upload limit."
            else -> m.ifBlank { "HTTP ${c.responseCode}" }
        }
    }

    // ------------------------------------------------------------------ Facebook Page (resumable upload)
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun form(url: String, f: Map<String, String>): JSONObject {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 20000; c.readTimeout = 60000
        c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        c.outputStream.use { it.write(f.entries.joinToString("&") { e -> enc(e.key) + "=" + enc(e.value) }.toByteArray()) }
        return readJson(c)
    }

    private fun readJson(c: HttpURLConnection): JSONObject {
        val ok = c.responseCode in 200..299
        val t = (if (ok) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
        if (!ok) throw Exception(try { JSONObject(t).getJSONObject("error").optString("message") } catch (_: Exception) { t.take(160) })
        return JSONObject(t)
    }

    private fun facebook(ctx: Context, j: Job, pg: FacebookApi.Page, total: Long) {
        val base = "https://graph-video.facebook.com/v21.0/${pg.id}/videos"
        val s = form(base, mapOf("upload_phase" to "start", "file_size" to total.toString(), "access_token" to pg.token))
        val session = s.getString("upload_session_id")
        var start = s.getString("start_offset").toLong()
        var end = s.getString("end_offset").toLong()
        var fails = 0
        while (start < end) {
            try {
                val len = (end - start).toInt()
                val data = ByteArray(len)
                val n = ctx.contentResolver.openInputStream(j.uri)!!.use { skipFully(it, start); readFully(it, data, len) }
                if (n < len) throw Exception("video file ended early")
                val b = "----gc" + System.currentTimeMillis()
                val c = URL(base).openConnection() as HttpURLConnection
                c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 20000; c.readTimeout = 120000
                c.setRequestProperty("Content-Type", "multipart/form-data; boundary=$b")
                val head = ByteArrayOutputStream()
                fun field(k: String, v: String) { head.write("--$b\r\nContent-Disposition: form-data; name=\"$k\"\r\n\r\n$v\r\n".toByteArray()) }
                field("upload_phase", "transfer"); field("upload_session_id", session); field("start_offset", start.toString()); field("access_token", pg.token)
                head.write("--$b\r\nContent-Disposition: form-data; name=\"video_file_chunk\"; filename=\"chunk.bin\"\r\nContent-Type: application/octet-stream\r\n\r\n".toByteArray())
                val tail = "\r\n--$b--\r\n".toByteArray()
                c.setFixedLengthStreamingMode(head.size() + len + tail.size)
                c.outputStream.use { it.write(head.toByteArray()); it.write(data); it.write(tail) }
                val r = readJson(c)
                start = r.getString("start_offset").toLong(); end = r.getString("end_offset").toLong()
                fails = 0
                status = "Facebook ${start * 100 / total}%"
            } catch (e: Exception) {
                if (++fails > 6) throw e
                Thread.sleep(3000L * fails)
            }
        }
        val f = HashMap<String, String>()
        f["upload_phase"] = "finish"; f["upload_session_id"] = session; f["access_token"] = pg.token
        f["title"] = j.title; f["description"] = j.desc
        if (j.publishAt > 0) { f["published"] = "false"; f["scheduled_publish_time"] = (j.publishAt / 1000).toString() }
        form(base, f)
        status = "Facebook 100%"
    }
}

class UploadService : Service() {
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val job = Uploader.pending
        if (job == null) { stopSelf(); return START_NOT_STICKY }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("camlink_upload", "Video uploads", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, "camlink_upload").setSmallIcon(android.R.drawable.stat_sys_upload).setContentTitle("Groove CamLink").setContentText("Uploading your video...").setOngoing(true).build()
        if (android.os.Build.VERSION.SDK_INT >= 29) startForeground(2, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else startForeground(2, n)
        wake = (getSystemService(Context.POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "camlink:upload").apply { acquire(6 * 3600_000L) }
        Thread {
            try { Uploader.run(applicationContext, job) } catch (e: Exception) { Uploader.status = "Upload failed: ${e.message}"; Uploader.busy = false }
            Uploader.pending = null
            val done = Notification.Builder(this, "camlink_upload").setSmallIcon(android.R.drawable.stat_sys_upload_done).setContentTitle("Groove CamLink upload").setContentText(Uploader.status).build()
            nm.notify(3, done)
            try { wake?.release() } catch (_: Exception) {}
            stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
        }.start()
        return START_NOT_STICKY
    }
}
