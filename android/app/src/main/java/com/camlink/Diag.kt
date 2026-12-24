package com.camlink

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Small in-memory log so a failure always has a readable reason (About page -> Diagnostics -> COPY LOG). */
object Diag {
    private val lines = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Synchronized fun log(s: String) {
        android.util.Log.i("CamLink", s)
        lines.addLast("${fmt.format(Date())}  $s")
        while (lines.size > 120) lines.removeFirst()
    }

    @Synchronized fun text(): String = if (lines.isEmpty()) "(nothing logged yet)" else lines.joinToString("\n")

    /** Never returns blank text. */
    fun why(e: Throwable): String {
        val m = e.message?.trim().orEmpty()
        return if (m.isNotEmpty()) m else e.javaClass.simpleName
    }
}
