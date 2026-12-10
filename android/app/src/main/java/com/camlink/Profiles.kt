package com.camlink

import android.content.SharedPreferences
import org.json.JSONObject

/** Named event setups ("Church Sunday", "Corporate conference"): a snapshot of every saved setting. */
object Profiles {
    private const val KEY = "profiles"
    private val SKIP = setOf(KEY, "schedAt", "welcomed")

    private fun all(p: SharedPreferences) = try { JSONObject(p.getString(KEY, "{}")) } catch (_: Exception) { JSONObject() }
    fun names(p: SharedPreferences): List<String> = all(p).keys().asSequence().toList().sorted()

    fun save(p: SharedPreferences, name: String) {
        val snap = JSONObject()
        for ((k, v) in p.all) {
            if (k in SKIP || v == null) continue
            val t = when (v) { is Boolean -> "b"; is Int -> "i"; is Long -> "l"; is Float -> "f"; is String -> "s"; else -> continue }
            snap.put(k, JSONObject().put("t", t).put("v", v))
        }
        val a = all(p); a.put(name, snap)
        p.edit().putString(KEY, a.toString()).apply()
    }

    fun delete(p: SharedPreferences, name: String) {
        val a = all(p); a.remove(name); p.edit().putString(KEY, a.toString()).apply()
    }

    /** Writes the saved values back. The caller restarts the screen so everything is re-read. */
    fun load(p: SharedPreferences, name: String): Boolean {
        val snap = all(p).optJSONObject(name) ?: return false
        val e = p.edit()
        for (k in snap.keys()) {
            val o = snap.getJSONObject(k)
            when (o.getString("t")) {
                "b" -> e.putBoolean(k, o.getBoolean("v"))
                "i" -> e.putInt(k, o.getInt("v"))
                "l" -> e.putLong(k, o.getLong("v"))
                "f" -> e.putFloat(k, o.getDouble("v").toFloat())
                "s" -> e.putString(k, o.getString("v"))
            }
        }
        e.putString("activeProfile", name)
        return e.commit()
    }
}
