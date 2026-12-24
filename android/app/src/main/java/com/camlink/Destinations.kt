package com.camlink

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

data class Dest(val id: String, val platform: String, val name: String, val server: String, val key: String, val enabled: Boolean, val ref: String = "")

/** Saved broadcast destinations (YouTube, Facebook, Instagram, TikTok, ... or any custom RTMP server). */
object Destinations {
    val PLATFORMS = listOf("YouTube", "Facebook", "Instagram", "TikTok", "Twitch", "Kick", "Custom RTMP")

    fun preset(p: String) = when (p) {
        "YouTube" -> "rtmps://a.rtmps.youtube.com:443/live2"
        "Facebook" -> "rtmps://live-api-s.facebook.com:443/rtmp/"
        "Twitch" -> "rtmp://live.twitch.tv/app"
        "Kick" -> "rtmps://fa723fc1b171.global-contribute.live-video.net/app"
        else -> ""
    }

    fun hint(p: String) = when (p) {
        "YouTube" -> "YouTube Studio → Create → Go live (or schedule an event) → copy the Stream key. The server address is already filled in."
        "Facebook" -> "Facebook Live Producer → Streaming software → copy the Stream key. Server address is already filled in."
        "Instagram" -> "On a computer open Instagram → Create → Live video → copy BOTH the server URL and the stream key, then paste them here."
        "TikTok" -> "TikTok LIVE Studio / Live Center gives a server URL and a stream key (needs LIVE access on your account). Paste both here."
        "Twitch" -> "Twitch Dashboard → Settings → Stream → copy the Primary Stream Key."
        "Kick" -> "Kick Dashboard → Stream → copy the Stream URL and Stream Key."
        else -> "Paste your RTMP server address and stream key (or the full rtmp://… address in the server box)."
    }

    fun fullUrl(d: Dest): String {
        val s = d.server.trim().trimEnd('/')
        val k = d.key.trim()
        return if (k.isEmpty()) s else "$s/$k"
    }

    fun targets(list: List<Dest>) = list.filter { it.enabled }.map { RtmpTarget(it.id, it.name.ifBlank { it.platform }, fullUrl(it)) }

    fun load(p: SharedPreferences): List<Dest> = try {
        val a = JSONArray(p.getString("dests", "[]"))
        (0 until a.length()).map {
            val o = a.getJSONObject(it)
            Dest(o.getString("id"), o.optString("platform"), o.optString("name"), o.optString("server"), o.optString("key"), o.optBoolean("on", true), o.optString("ref"))
        }
    } catch (_: Exception) { emptyList() }

    fun save(p: SharedPreferences, list: List<Dest>) {
        val a = JSONArray()
        list.forEach { a.put(JSONObject().put("id", it.id).put("platform", it.platform).put("name", it.name).put("server", it.server).put("key", it.key).put("on", it.enabled).put("ref", it.ref)) }
        p.edit().putString("dests", a.toString()).apply()
    }
}

fun Destinations.keyLinks(p: String): List<Pair<String, String>> = when (p) {
    "YouTube" -> listOf("GO LIVE NOW" to "https://studio.youtube.com/channel/UC/livestreaming", "SCHEDULE AN EVENT" to "https://studio.youtube.com/channel/UC/livestreaming/manage")
    "Facebook" -> listOf("OPEN LIVE PRODUCER" to "https://www.facebook.com/live/producer")
    "Instagram" -> listOf("OPEN INSTAGRAM" to "https://www.instagram.com/")
    "TikTok" -> listOf("OPEN TIKTOK LIVE" to "https://www.tiktok.com/live")
    "Twitch" -> listOf("OPEN STREAM SETTINGS" to "https://dashboard.twitch.tv/settings/stream")
    "Kick" -> listOf("OPEN STREAM SETTINGS" to "https://kick.com/dashboard/settings/stream")
    else -> emptyList()
}

fun Destinations.steps(p: String): String {
    val common = "\n\nThen come back to Groove CamLink - the key is pasted for you."
    return when (p) {
        "YouTube" -> "1. Log in when the page opens. If it asks you to open the YouTube app, choose the browser, or tap the menu (three dots) and tick Desktop site.\n2. Create your live stream (or open your scheduled event).\n3. Find 'Stream key' and tap COPY. You do not need the server address - it is already set." + common
        "Facebook" -> "Works for your PROFILE, a GROUP or a PAGE.\n\n1. Log in when the page opens. If it asks you to open the Facebook app, choose the browser, or tick Desktop site in the browser menu.\n2. Profile or Page: choose 'Streaming software', set your title (or schedule it).\n   Group: open the group in the browser > Live video > 'Streaming software' (you may need to post as yourself, and the group must allow live video).\n3. Tap COPY next to 'Stream key'. Tip: switch on 'Use persistent stream key' so the same key works every time.\n4. Back in Groove CamLink press START STREAMING, then press GO LIVE on the Facebook page in the browser." + common
        "Instagram" -> "Instagram only gives live stream keys on a computer's web browser, for accounts that have it.\n\n1. On a computer open instagram.com, log in, tap Create > Live video.\n2. Copy the Server URL and the Stream key.\n3. Send them to yourself (for example on WhatsApp), then on this phone press and hold the message and Copy." + common
        "TikTok" -> "TikTok gives stream keys only to accounts with LIVE access, and only on a computer.\n\n1. On a computer open TikTok LIVE Studio / Live Center and log in.\n2. Choose 'Go LIVE' > 'Stream with a streaming key' and copy the Server URL and the Stream key.\n3. Send them to yourself (for example on WhatsApp), then on this phone press and hold the message and Copy." + common
        "Twitch" -> "1. Log in when the page opens.\n2. Copy your Primary Stream Key." + common
        "Kick" -> "1. Log in when the page opens.\n2. Copy the Stream URL and the Stream Key." + common
        else -> "Copy your RTMP server address and stream key, then come back." + common
    }
}
