package com.camlink

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Sign in to YouTube and create a live event + stream key from inside the app. Own code, no extra libraries. */
object YouTubeApi {
    const val REDIRECT = "com.dynamicgroove.camlink:/oauth2redirect"
    private const val SCOPE = "https://www.googleapis.com/auth/youtube"
    private const val API = "https://www.googleapis.com/youtube/v3"

    class Created(val title: String, val server: String, val key: String, val watchId: String)

    private fun p(c: Context) = c.getSharedPreferences("camlink", Context.MODE_PRIVATE)
    private fun builtIn(c: Context, name: String): String { val id = c.resources.getIdentifier(name, "string", c.packageName); return if (id != 0) c.getString(id).trim() else "" }
    /** A Client ID built into the app (public/Play build) always wins; otherwise the one the owner pasted. */
    fun clientId(c: Context) = builtIn(c, "yt_client_id").ifBlank { p(c).getString("ytClientId", "").orEmpty() }
    fun hasBuiltIn(c: Context) = builtIn(c, "yt_client_id").isNotBlank()
    fun setClientId(c: Context, id: String) { p(c).edit().putString("ytClientId", id.trim()).apply() }
    fun signedIn(c: Context) = p(c).getString("ytRefresh", "").orEmpty().isNotEmpty()
    fun signOut(c: Context) {
        val cur = p(c).getString("ytRefresh", "").orEmpty()
        val keep = org.json.JSONArray()
        val a = accts(c)
        for (i in 0 until a.length()) if (a.getJSONObject(i).optString("refresh") != cur) keep.put(a.getJSONObject(i))
        p(c).edit().putString("ytAccts", keep.toString()).remove("ytRefresh").remove("ytAccess").remove("ytExp").remove("ytName").apply()
    }

    // ---- several saved channels (all use the same Client ID; each has its own sign-in)
    private fun accts(c: Context) = try { org.json.JSONArray(p(c).getString("ytAccts", "[]")) } catch (_: Exception) { org.json.JSONArray() }
    fun savedNames(c: Context): List<String> { val a = accts(c); return (0 until a.length()).map { a.getJSONObject(it).optString("name") } }
    fun activeName(c: Context): String = p(c).getString("ytName", "").orEmpty()
    fun activate(c: Context, i: Int) {
        val a = accts(c); if (i !in 0 until a.length()) return
        val o = a.getJSONObject(i)
        p(c).edit().putString("ytRefresh", o.optString("refresh")).putString("ytName", o.optString("name")).remove("ytAccess").remove("ytExp").apply()
    }
    private fun remember(c: Context, name: String) {
        val a = accts(c); val out = org.json.JSONArray()
        for (i in 0 until a.length()) if (a.getJSONObject(i).optString("name") != name) out.put(a.getJSONObject(i))
        out.put(JSONObject().put("name", name).put("refresh", p(c).getString("ytRefresh", "")))
        p(c).edit().putString("ytAccts", out.toString()).putString("ytName", name).apply()
    }
    private fun channelName(c: Context): String = try {
        val cn = URL("$API/channels?part=snippet&mine=true").openConnection() as HttpURLConnection
        cn.setRequestProperty("Authorization", "Bearer ${token(c)}"); cn.connectTimeout = 15000; cn.readTimeout = 20000
        JSONObject(cn.inputStream.bufferedReader().use { it.readText() }).getJSONArray("items").getJSONObject(0).getJSONObject("snippet").getString("title")
    } catch (_: Exception) { "YouTube channel ${savedNames(c).size + 1}" }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    private fun rnd(n: Int): String { val b = ByteArray(n); SecureRandom().nextBytes(b); return Base64.encodeToString(b, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP) }

    /** Opens Google's sign-in page in the browser. */
    fun startSignIn(a: Activity) {
        val verifier = rnd(48)
        val challenge = Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        val state = rnd(12)
        p(a).edit().putString("ytVerifier", verifier).putString("ytState", state).apply()
        val url = "https://accounts.google.com/o/oauth2/v2/auth?client_id=${enc(clientId(a))}&redirect_uri=${enc(REDIRECT)}&response_type=code" +
            "&scope=${enc(SCOPE)}&code_challenge=$challenge&code_challenge_method=S256&state=$state&access_type=offline&prompt=consent"
        val i = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        i.selector = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_BROWSER)
        try { a.startActivity(i) } catch (_: Exception) { a.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    }

    /** Called from the redirect screen. Returns null when OK, otherwise a plain-language error. */
    fun finishSignIn(c: Context, data: Uri): String? {
        val err = data.getQueryParameter("error")
        if (err != null) return if (err == "access_denied") "Sign-in was cancelled, or this Google account is not on the test-user list." else "Google said: $err"
        val code = data.getQueryParameter("code") ?: return "No sign-in code came back."
        if (data.getQueryParameter("state") != p(c).getString("ytState", "")) return "Sign-in check failed. Please try again."
        val body = "client_id=${enc(clientId(c))}&code=${enc(code)}&code_verifier=${enc(p(c).getString("ytVerifier", "").orEmpty())}&redirect_uri=${enc(REDIRECT)}&grant_type=authorization_code"
        return try {
            val j = JSONObject(post("https://oauth2.googleapis.com/token", body, "application/x-www-form-urlencoded", null))
            saveTokens(c, j)
            if (!signedIn(c)) "Google did not return a long-lived sign-in. Try again." else { remember(c, channelName(c)); null }
        } catch (e: Exception) { e.message ?: "Sign-in failed" }
    }

    private fun saveTokens(c: Context, j: JSONObject) {
        val e = p(c).edit()
        if (j.has("refresh_token")) e.putString("ytRefresh", j.getString("refresh_token"))
        e.putString("ytAccess", j.getString("access_token")).putLong("ytExp", System.currentTimeMillis() + j.optLong("expires_in", 3000) * 1000 - 60000).apply()
    }

    fun accessToken(c: Context): String = token(c)

    private fun token(c: Context): String {
        if (System.currentTimeMillis() < p(c).getLong("ytExp", 0)) p(c).getString("ytAccess", null)?.let { return it }
        val body = "client_id=${enc(clientId(c))}&refresh_token=${enc(p(c).getString("ytRefresh", "").orEmpty())}&grant_type=refresh_token"
        try {
            saveTokens(c, JSONObject(post("https://oauth2.googleapis.com/token", body, "application/x-www-form-urlencoded", null)))
        } catch (e: Exception) {
            if (e.message?.contains("invalid_grant") == true) signOut(c)
            throw Exception("Your YouTube sign-in expired. Tap the YouTube button and sign in again.")
        }
        return p(c).getString("ytAccess", "").orEmpty()
    }

    private fun post(url: String, body: String, type: String, bearer: String?): String {
        val cn = URL(url).openConnection() as HttpURLConnection
        cn.requestMethod = "POST"; cn.connectTimeout = 15000; cn.readTimeout = 20000; cn.doOutput = true
        cn.setRequestProperty("Content-Type", type)
        if (bearer != null) cn.setRequestProperty("Authorization", "Bearer $bearer")
        cn.outputStream.use { it.write(body.toByteArray()) }
        val code = cn.responseCode
        val txt = (if (code in 200..299) cn.inputStream else cn.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
        if (code !in 200..299) {
            val m = try { JSONObject(txt).let { o -> o.optJSONObject("error")?.optString("message") ?: o.optString("error_description").ifEmpty { o.optString("error") } } } catch (_: Exception) { txt.take(200) }
            throw Exception(friendly(m.orEmpty(), txt))
        }
        return txt
    }

    private fun friendly(m: String, raw: String): String = when {
        raw.contains("liveStreamingNotEnabled") -> "This YouTube channel is not enabled for live streaming yet. Enable it in YouTube Studio (it can take up to 24 hours)."
        raw.contains("accessNotConfigured") || raw.contains("SERVICE_DISABLED") -> "The YouTube Data API is not switched on in your Google project. Enable 'YouTube Data API v3' there."
        raw.contains("quotaExceeded") -> "Google's daily limit for this project was reached. Try again tomorrow."
        else -> m.ifBlank { "Request failed" }
    }

    class Permanent(m: String) : Exception(m)

    /** YouTube's own state of the event: created, ready, testing, live, complete... ("" = not found). Background thread. */
    fun lifeCycle(c: Context, broadcastId: String): String {
        val cn = URL("$API/liveBroadcasts?part=status&id=${enc(broadcastId)}").openConnection() as HttpURLConnection
        cn.connectTimeout = 15000; cn.readTimeout = 20000
        cn.setRequestProperty("Authorization", "Bearer ${token(c)}")
        val txt = (if (cn.responseCode in 200..299) cn.inputStream else cn.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
        return try { JSONObject(txt).optJSONArray("items")?.optJSONObject(0)?.optJSONObject("status")?.optString("lifeCycleStatus").orEmpty() } catch (_: Exception) { "" }
    }

    /** status: "live" or "complete". Run on a background thread. Already-live (auto-start) counts as done. */
    fun transition(c: Context, broadcastId: String, status: String) {
        val cur = try { lifeCycle(c, broadcastId) } catch (_: Exception) { "" }
        if (status == "live" && (cur == "live" || cur == "liveStarting")) return
        if (status == "complete" && (cur == "complete" || cur == "revoked")) return
        if (status == "live" && (cur == "complete" || cur == "revoked"))
            throw Permanent("This YouTube event has already ended, and YouTube events cannot be reused. Make a new one: + ADD DESTINATION > YouTube > Connect, then START STREAMING again.")
        post("$API/liveBroadcasts/transition?broadcastStatus=$status&id=${enc(broadcastId)}&part=status", "", "application/json", token(c))
    }

    private fun iso(t: Long): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(t))

    /** Creates the event on YouTube and returns its server + stream key. Run on a background thread. */
    fun create(c: Context, title: String, desc: String, privacy: String, startAt: Long, auto: Boolean = false): Created {
        val tk = token(c)
        val sBody = JSONObject()
            .put("snippet", JSONObject().put("title", "$title (stream)"))
            .put("cdn", JSONObject().put("frameRate", "variable").put("ingestionType", "rtmp").put("resolution", "variable"))
            .put("contentDetails", JSONObject().put("isReusable", false)).toString()
        val s = JSONObject(post("$API/liveStreams?part=snippet,cdn,contentDetails", sBody, "application/json", tk))
        val info = s.getJSONObject("cdn").getJSONObject("ingestionInfo")
        val key = info.getString("streamName")
        val server = info.optString("rtmpsIngestionAddress").ifEmpty { Destinations.preset("YouTube") }
        val start = maxOf(startAt, System.currentTimeMillis() + 30000)
        val bBody = JSONObject()
            .put("snippet", JSONObject().put("title", title).put("description", desc).put("scheduledStartTime", iso(start)))
            .put("status", JSONObject().put("privacyStatus", privacy).put("selfDeclaredMadeForKids", false))
            .put("contentDetails", JSONObject().put("enableAutoStart", auto).put("enableAutoStop", auto).put("enableDvr", true)
                .put("monitorStream", JSONObject().put("enableMonitorStream", false))).toString()
        val b = JSONObject(post("$API/liveBroadcasts?part=snippet,status,contentDetails", bBody, "application/json", tk))
        val bid = b.getString("id")
        post("$API/liveBroadcasts/bind?part=id,contentDetails&id=${enc(bid)}&streamId=${enc(s.getString("id"))}", "", "application/json", tk)
        return Created(title, server, key, bid)
    }
}
