package com.camlink

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Facebook sign-in by device code (no redirect needed) and live-video creation on a Page. */
object FacebookApi {
    private const val G = "https://graph.facebook.com/v21.0"
    class Page(val id: String, val name: String, val token: String)
    class Code(val code: String, val userCode: String, val url: String, val interval: Int, val expires: Int)

    private fun p(c: Context) = c.getSharedPreferences("camlink", Context.MODE_PRIVATE)
    fun appId(c: Context) = p(c).getString("fbAppId", "").orEmpty()
    fun clientToken(c: Context) = p(c).getString("fbClientToken", "").orEmpty()
    fun setApp(c: Context, id: String, tok: String) { p(c).edit().putString("fbAppId", id.trim()).putString("fbClientToken", tok.trim()).apply() }
    fun signedIn(c: Context) = p(c).getString("fbUser", "").orEmpty().isNotEmpty() && System.currentTimeMillis() < p(c).getLong("fbExp", 0)
    fun signOut(c: Context) { p(c).edit().remove("fbUser").remove("fbExp").apply() }
    private fun appTok(c: Context) = appId(c) + "|" + clientToken(c)
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun post(url: String, form: Map<String, String>): JSONObject {
        val cn = URL(url).openConnection() as HttpURLConnection
        cn.requestMethod = "POST"; cn.connectTimeout = 15000; cn.readTimeout = 20000; cn.doOutput = true
        cn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        cn.outputStream.use { it.write(form.entries.joinToString("&") { e -> enc(e.key) + "=" + enc(e.value) }.toByteArray()) }
        val code = cn.responseCode
        val txt = (if (code in 200..299) cn.inputStream else cn.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
        val j = try { JSONObject(txt) } catch (_: Exception) { JSONObject() }
        if (code !in 200..299) {
            val e = j.optJSONObject("error")
            throw FbErr(e?.optInt("error_subcode") ?: 0, friendly(e?.optString("message").orEmpty(), txt))
        }
        return j
    }

    class FbErr(val sub: Int, msg: String) : Exception(msg)

    private fun friendly(m: String, raw: String) = when {
        raw.contains("Invalid API method") || raw.contains("\"code\":3") -> "In your Facebook app, switch on Login from Devices: Facebook Login > Settings > 'Login from Devices'."
        raw.contains("permission", true) && raw.contains("scope", true) -> "Facebook does not allow one of the permissions for this app yet. Message: $m"
        else -> m.ifBlank { "Facebook request failed" }
    }

    fun requestCode(c: Context): Code {
        val j = post("$G/device/login", mapOf("access_token" to appTok(c), "scope" to "pages_show_list,pages_manage_posts,publish_video"))
        return Code(j.getString("code"), j.getString("user_code"), j.optString("verification_uri", "https://www.facebook.com/device"), j.optInt("interval", 5), j.optInt("expires_in", 420))
    }

    /** One poll. Returns true when signed in, false while still waiting. Throws when expired or failed. */
    fun poll(c: Context, code: String): Boolean {
        return try {
            val j = post("$G/device/login_status", mapOf("access_token" to appTok(c), "code" to code))
            p(c).edit().putString("fbUser", j.getString("access_token")).putLong("fbExp", System.currentTimeMillis() + j.optLong("expires_in", 5000000) * 1000 - 60000).apply()
            true
        } catch (e: FbErr) {
            when (e.sub) { 1349174, 1349172 -> false; 1349152 -> throw Exception("The code expired. Start again."); else -> throw e }
        }
    }

    fun pages(c: Context): List<Page> {
        val cn = URL("$G/me/accounts?fields=id,name,access_token&limit=50&access_token=${enc(p(c).getString("fbUser", "").orEmpty())}").openConnection() as HttpURLConnection
        cn.connectTimeout = 15000; cn.readTimeout = 20000
        val code = cn.responseCode
        val txt = (if (code in 200..299) cn.inputStream else cn.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
        if (code !in 200..299) throw Exception(friendly(try { JSONObject(txt).getJSONObject("error").optString("message") } catch (_: Exception) { "" }, txt))
        val a: JSONArray = JSONObject(txt).optJSONArray("data") ?: JSONArray()
        return (0 until a.length()).map { val o = a.getJSONObject(it); Page(o.getString("id"), o.getString("name"), o.getString("access_token")) }
    }

    class Created(val server: String, val key: String, val id: String)

    fun create(page: Page, title: String, desc: String, startAt: Long): Created {
        val f = HashMap<String, String>()
        f["title"] = title; f["description"] = desc; f["access_token"] = page.token
        if (startAt > System.currentTimeMillis() + 60000) { f["status"] = "SCHEDULED_UNPUBLISHED"; f["planned_start_time"] = (startAt / 1000).toString() } else f["status"] = "UNPUBLISHED"
        val j = post("$G/${page.id}/live_videos", f)
        val full = j.optString("secure_stream_url").ifEmpty { j.getString("stream_url") }
        val i = full.trimEnd('/').lastIndexOf('/')
        return Created(full.substring(0, i), full.substring(i + 1), j.getString("id"))
    }

    fun goLive(videoId: String, pageToken: String) { post("$G/$videoId", mapOf("status" to "LIVE_NOW", "access_token" to pageToken)) }
    fun end(videoId: String, pageToken: String) { post("$G/$videoId", mapOf("end_live_video" to "true", "access_token" to pageToken)) }
}
