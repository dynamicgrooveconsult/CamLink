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
    private fun builtIn(c: Context, name: String): String { val id = c.resources.getIdentifier(name, "string", c.packageName); return if (id != 0) c.getString(id).trim() else "" }
    fun appId(c: Context) = builtIn(c, "fb_app_id").ifBlank { p(c).getString("fbAppId", "").orEmpty() }
    fun clientToken(c: Context) = builtIn(c, "fb_client_token").ifBlank { p(c).getString("fbClientToken", "").orEmpty() }
    fun hasBuiltIn(c: Context) = builtIn(c, "fb_app_id").isNotBlank() && builtIn(c, "fb_client_token").isNotBlank()
    fun userToken(c: Context) = p(c).getString("fbUser", "").orEmpty()
    /** Your own profile, treated like a Page: live videos are created on "me" with your own sign-in. */
    fun profile(c: Context) = Page("me", "My profile", userToken(c))
    fun setApp(c: Context, id: String, tok: String) { p(c).edit().putString("fbAppId", id.trim()).putString("fbClientToken", tok.trim()).apply() }
    fun signedIn(c: Context) = p(c).getString("fbUser", "").orEmpty().isNotEmpty() && System.currentTimeMillis() < p(c).getLong("fbExp", 0)
    fun signOut(c: Context) {
        val cur = p(c).getString("fbName", "").orEmpty()
        val keep = JSONArray(); val a = accts(c)
        for (i in 0 until a.length()) if (a.getJSONObject(i).optString("name") != cur) keep.put(a.getJSONObject(i))
        p(c).edit().putString("fbAccts", keep.toString()).remove("fbUser").remove("fbExp").remove("fbName").apply()
    }

    // ---- several saved Facebook accounts (same app, each with its own sign-in)
    private fun accts(c: Context) = try { JSONArray(p(c).getString("fbAccts", "[]")) } catch (_: Exception) { JSONArray() }
    fun savedNames(c: Context): List<String> { val a = accts(c); return (0 until a.length()).map { a.getJSONObject(it).optString("name") } }
    fun activeName(c: Context): String = p(c).getString("fbName", "").orEmpty()
    fun activate(c: Context, i: Int) {
        val a = accts(c); if (i !in 0 until a.length()) return
        val o = a.getJSONObject(i)
        p(c).edit().putString("fbUser", o.optString("token")).putLong("fbExp", o.optLong("exp")).putString("fbName", o.optString("name")).apply()
    }
    fun remember(c: Context) {
        val name = try {
            val cn = URL("$G/me?fields=name&access_token=${enc(p(c).getString("fbUser", "").orEmpty())}").openConnection() as HttpURLConnection
            cn.connectTimeout = 15000; cn.readTimeout = 20000
            JSONObject(cn.inputStream.bufferedReader().use { it.readText() }).getString("name")
        } catch (_: Exception) { "Facebook account ${savedNames(c).size + 1}" }
        val a = accts(c); val out = JSONArray()
        for (i in 0 until a.length()) if (a.getJSONObject(i).optString("name") != name) out.put(a.getJSONObject(i))
        out.put(JSONObject().put("name", name).put("token", p(c).getString("fbUser", "")).put("exp", p(c).getLong("fbExp", 0)))
        p(c).edit().putString("fbAccts", out.toString()).putString("fbName", name).apply()
    }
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
            Diag.log("Facebook sign-in check: " + j.toString().take(160).replace(Regex("\"access_token\":\"[^\"]*\""), "\"access_token\":\"...\""))
            if (!j.has("access_token")) {
                val er = j.optJSONObject("error")
                if (er != null && (er.optInt("error_subcode") == 1349174 || er.optInt("error_subcode") == 1349172)) return false
                throw Exception("Facebook did not give a sign-in token. It answered: " + j.toString().take(300))
            }
            p(c).edit().putString("fbUser", j.getString("access_token")).putLong("fbExp", System.currentTimeMillis() + j.optLong("expires_in", 5000000) * 1000 - 60000).apply()
            remember(c)
            true
        } catch (e: FbErr) {
            Diag.log("Facebook sign-in check: error ${e.sub} ${e.message}")
            when (e.sub) { 1349174, 1349172 -> false; 1349152 -> throw Exception("The code expired. Start again."); else -> throw e }
        }
    }

    /** Facebook's own state of a live video: LIVE, UNPUBLISHED, LIVE_STOPPED... ("" = unknown). Background thread. */
    fun status(id: String, token: String): String = try {
        val cn = URL("$G/$id?fields=status&access_token=${enc(token)}").openConnection() as HttpURLConnection
        cn.connectTimeout = 15000; cn.readTimeout = 20000
        val txt = (if (cn.responseCode in 200..299) cn.inputStream else cn.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
        JSONObject(txt).optString("status")
    } catch (_: Exception) { "" }

    fun pages(c: Context): List<Page> {
        val cn = URL("$G/me/accounts?fields=id,name,access_token&limit=50&access_token=${enc(p(c).getString("fbUser", "").orEmpty())}").openConnection() as HttpURLConnection
        cn.connectTimeout = 15000; cn.readTimeout = 20000
        val code = cn.responseCode
        val txt = (if (code in 200..299) cn.inputStream else cn.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
        if (code !in 200..299) throw Exception(friendly(try { JSONObject(txt).getJSONObject("error").optString("message") } catch (_: Exception) { "" }, txt))
        val a: JSONArray = JSONObject(txt).optJSONArray("data") ?: JSONArray()
        return (0 until a.length()).map { val o = a.getJSONObject(it); Page(o.getString("id"), o.getString("name"), o.getString("access_token")) }
    }

    /** What Facebook really granted this sign-in, e.g. "pages_show_list: granted". Background thread. */
    fun permissions(c: Context): String = try {
        val cn = URL("$G/me/permissions?access_token=${enc(p(c).getString("fbUser", "").orEmpty())}").openConnection() as HttpURLConnection
        cn.connectTimeout = 15000; cn.readTimeout = 20000
        val txt = (if (cn.responseCode in 200..299) cn.inputStream else cn.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
        val a = JSONObject(txt).optJSONArray("data") ?: JSONArray()
        (0 until a.length()).joinToString("\n") { val o = a.getJSONObject(it); "• " + o.optString("permission") + ": " + o.optString("status") }
    } catch (e: Exception) { "(could not read: ${e.message})" }

    /** Fallback when "my Pages" comes back empty: ask for one Page by its number. */
    fun pageById(c: Context, id: String): Page {
        val cn = URL("$G/${enc(id.trim())}?fields=id,name,access_token&access_token=${enc(p(c).getString("fbUser", "").orEmpty())}").openConnection() as HttpURLConnection
        cn.connectTimeout = 15000; cn.readTimeout = 20000
        val code = cn.responseCode
        val txt = (if (code in 200..299) cn.inputStream else cn.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
        val j = try { JSONObject(txt) } catch (_: Exception) { JSONObject() }
        if (code !in 200..299 || !j.has("access_token")) throw Exception("Facebook did not give access to that Page. " + (j.optJSONObject("error")?.optString("message") ?: "You need full control of the Page, and the Page number must be right."))
        return Page(j.getString("id"), j.optString("name", id), j.getString("access_token"))
    }

    class Created(val server: String, val key: String, val id: String, val link: String = "")

    fun create(page: Page, title: String, desc: String, startAt: Long, auto: Boolean = false): Created {
        val f = HashMap<String, String>()
        f["title"] = title; f["description"] = desc; f["access_token"] = page.token
        if (startAt > System.currentTimeMillis() + 60000) { f["status"] = "SCHEDULED_UNPUBLISHED"; f["planned_start_time"] = (startAt / 1000).toString() } else f["status"] = if (auto) "LIVE_NOW" else "UNPUBLISHED"
        val j = post("$G/${page.id}/live_videos", f)
        val full = j.optString("secure_stream_url").ifEmpty { j.getString("stream_url") }
        val i = full.trimEnd('/').lastIndexOf('/')
        val vid = j.getString("id")
        return Created(full.substring(0, i), full.substring(i + 1), vid, permalink(vid, page.token))
    }

    /** Public link people can open (works before the video is live, for scheduled and waiting events too). */
    fun permalink(videoId: String, token: String): String = try {
        val cn = URL("$G/$videoId?fields=permalink_url&access_token=${enc(token)}").openConnection() as HttpURLConnection
        cn.connectTimeout = 15000; cn.readTimeout = 20000
        val txt = (if (cn.responseCode in 200..299) cn.inputStream else cn.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
        val pl = JSONObject(txt).optString("permalink_url")
        if (pl.startsWith("http")) pl else if (pl.startsWith("/")) "https://www.facebook.com$pl" else "https://www.facebook.com/$videoId"
    } catch (_: Exception) { "https://www.facebook.com/$videoId" }

    fun goLive(videoId: String, pageToken: String) { post("$G/$videoId", mapOf("status" to "LIVE_NOW", "access_token" to pageToken)) }
    fun end(videoId: String, pageToken: String) { post("$G/$videoId", mapOf("end_live_video" to "true", "access_token" to pageToken)) }
}
