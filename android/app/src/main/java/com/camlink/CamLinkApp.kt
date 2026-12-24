package com.camlink

import android.app.Application
import java.io.File

/** Writes any crash to a file so the next launch can show what happened (and the live is never lost silently). */
class CamLinkApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val old = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                val sw = java.io.StringWriter(); e.printStackTrace(java.io.PrintWriter(sw))
                File(filesDir, "crash.txt").writeText("${java.util.Date()}  thread=${t.name}  v=${"0.22.0"}\nstreaming=${StreamEngine.streaming}\n$sw\n--- log ---\n" + try { Diag.text() } catch (_: Throwable) { "" })
            } catch (_: Throwable) { }
            old?.uncaughtException(t, e)
        }
    }
}
