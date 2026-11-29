package com.photoframe.tv

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.text.format.DateUtils
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var hostBox: EditText
    private val io = Executors.newSingleThreadExecutor()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun label(msg: String, size: Float) = TextView(this).apply {
        text = msg
        textSize = size
        setTextColor(Color.WHITE)
        setPadding(0, dp(8), 0, dp(8))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(48), dp(32), dp(48), dp(32))
            setBackgroundColor(Color.parseColor("#111111"))
        }
        root.addView(label("Photo Frame", 30f))

        status = label("", 18f)
        root.addView(status)

        hostBox = EditText(this).apply {
            hint = "PC address (optional - leave empty for automatic)"
            setHintTextColor(Color.GRAY)
            setTextColor(Color.WHITE)
            setSingleLine()
            setText(Syncer.prefs(this@MainActivity).getString("manual_host", ""))
        }
        root.addView(hostBox, LinearLayout.LayoutParams(dp(600), ViewGroup.LayoutParams.WRAP_CONTENT))

        val syncBtn = Button(this).apply {
            text = "Save and sync now"
            setOnClickListener { saveHostAndSync() }
        }
        root.addView(syncBtn, LinearLayout.LayoutParams(dp(400), ViewGroup.LayoutParams.WRAP_CONTENT))

        val previewBtn = Button(this).apply {
            text = "Preview slideshow"
            setOnClickListener { startActivity(Intent(this@MainActivity, PreviewActivity::class.java)) }
        }
        root.addView(previewBtn, LinearLayout.LayoutParams(dp(400), ViewGroup.LayoutParams.WRAP_CONTENT))

        root.addView(label(
            "To use as screensaver (one time, from a PC with adb):\n" +
            "  adb connect <TV-IP>:5555\n" +
            "  adb shell settings put secure screensaver_components com.photoframe.tv/com.photoframe.tv.PhotoDream\n" +
            "  adb shell settings put secure screensaver_enabled 1\n" +
            "Then set the start time under Settings > Display & Sounds > Screen Saver.", 14f))

        setContentView(ScrollView(this).apply { addView(root) })
        syncBtn.requestFocus()

        runSync()   // sync whenever the app is opened
    }

    override fun onResume() {
        super.onResume()
        refreshStatus("")
    }

    private fun saveHostAndSync() {
        Syncer.prefs(this).edit().putString("manual_host", hostBox.text.toString().trim()).apply()
        runSync()
    }

    private fun runSync() {
        status.text = "Syncing..."
        io.execute {
            val result = Syncer.sync(this)
            runOnUiThread { refreshStatus(result) }
        }
    }

    private fun refreshStatus(result: String) {
        val count = Syncer.photosDir(this).listFiles()?.count { it.name.endsWith(".jpg") } ?: 0
        val last = Syncer.prefs(this).getLong("last_sync", 0L)
        val lastText = if (last == 0L) "never" else
            DateUtils.getRelativeTimeSpanString(last, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString()
        status.text = (if (result.isNotEmpty()) "$result\n" else "") +
            "Photos on TV: $count   |   Last successful sync: $lastText"
    }
}
