package com.camlink

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/** Receives the answer from Google's sign-in page, finishes sign-in, then returns to the app. */
class AuthRedirectActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val data = intent?.data
        Thread {
            val err = if (data != null) YouTubeApi.finishSignIn(this, data) else "No answer from sign-in."
            runOnUiThread {
                startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra("ytResult", err ?: "ok"))
                finish()
            }
        }.start()
    }
}
