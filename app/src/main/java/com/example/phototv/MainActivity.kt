package com.example.phototv

import android.animation.ObjectAnimator
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import java.util.concurrent.Executors

/**
 * Photo slideshow for Fire TV.
 * The TV keeps its own copies of your photos (screen-size, horizontal only).
 * Whenever the PC is on, the TV quietly updates them. The slideshow plays even when the PC is off.
 *
 * Remote:  Left/Right = previous/next    OK or Play/Pause = pause/resume
 *          Up/Down = faster/slower       Menu = PC address and screensaver help
 */
class MainActivity : AppCompatActivity() {

    private val handler = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()       // shows photos
    private val syncer = Executors.newSingleThreadExecutor()   // talks to the PC
    private val prefs by lazy { getSharedPreferences("phototv", MODE_PRIVATE) }

    private lateinit var imgA: ImageView
    private lateinit var imgB: ImageView
    private lateinit var msg: TextView
    private lateinit var statusView: TextView

    private var photos: List<File> = emptyList()
    private var index = -1
    private var showingA = false
    private var paused = false
    private var intervalMs = 8000L
    private var failures = 0

    private val tick = Runnable { go(1) }
    private val syncTick = Runnable { syncFromPc() }
    private val hideStatus = Runnable { statusView.visibility = View.GONE }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        intervalMs = prefs.getLong("interval", 8000L)

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        imgA = newImage()
        imgB = newImage()
        msg = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 28f
            gravity = Gravity.CENTER
            setPadding(80, 80, 80, 80)
        }
        statusView = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#99000000"))
            textSize = 18f
            setPadding(24, 12, 24, 12)
            visibility = View.GONE
        }
        root.addView(imgA)
        root.addView(imgB)
        root.addView(msg)
        root.addView(statusView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.END
        ).apply { setMargins(0, 0, 48, 48) })
        setContentView(root)
        start()
    }

    private fun newImage() = ImageView(this).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
        alpha = 0f
    }

    private fun say(text: String) = runOnUiThread {
        msg.text = text
        msg.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun status(text: String, hideAfterMs: Long = 0L) = runOnUiThread {
        handler.removeCallbacks(hideStatus)
        statusView.text = text
        statusView.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        if (text.isNotEmpty() && hideAfterMs > 0) handler.postDelayed(hideStatus, hideAfterMs)
    }

    /** Picks up new photos without restarting the slideshow. */
    private fun refreshLocal() = runOnUiThread {
        val all = PhotoSync.localList(this)
        if (all.isEmpty()) return@runOnUiThread
        val wasEmpty = photos.isEmpty()
        val known = photos.toSet()
        photos = photos.filter { it.exists() } + all.filter { it !in known }.shuffled()
        if (wasEmpty) {
            index = -1
            say("")
            go(1)
        }
    }

    // ---------- start and sync ----------

    private fun start() {
        photos = PhotoSync.localList(this).shuffled()
        index = -1
        if (photos.isNotEmpty()) {
            say("")
            go(1)
        } else {
            say("Getting photos from your PC...")
        }
        syncFromPc()
    }

    /** If the PC is on: copy new photos to the TV, remove ones deleted on the PC. If not: do nothing. */
    private fun syncFromPc() {
        handler.removeCallbacks(syncTick)
        handler.postDelayed(syncTick, 30 * 60 * 1000L)   // try again in 30 minutes
        syncer.execute {
            val result = PhotoSync.run(applicationContext, { text, hide -> status(text, hide) }, { refreshLocal() })
            runOnUiThread {
                when (result) {
                    SyncOutcome.PC_NOT_FOUND ->
                        if (photos.isEmpty()) {
                            say("Can't find the PC, and no photos are saved on this TV yet.\nStart Photo Sync on the PC, then press MENU to type its address.")
                            askAddress()
                        } else {
                            status("PC is off - playing saved photos", 5000)
                        }
                    SyncOutcome.EMPTY_PC_FOLDER ->
                        if (photos.isEmpty()) say("No photos in the PC folder yet.")
                    SyncOutcome.BUSY -> {}
                    else -> {
                        refreshLocal()
                        if (PhotoSync.localList(this).isEmpty()) {
                            say("No horizontal photos could be saved from the PC folder yet.\nSee the note in the corner, or press OK to try again.")
                        }
                    }
                }
                Unit
            }
        }
    }

    private fun showMenu() {
        AlertDialog.Builder(this)
            .setTitle("Menu")
            .setItems(arrayOf("Type the PC address", "How to use this as the screensaver")) { _, which ->
                if (which == 0) askAddress() else showScreensaverHelp()
            }
            .show()
    }

    private fun showScreensaverHelp() {
        AlertDialog.Builder(this)
            .setTitle("Use as screensaver")
            .setMessage(
                "Do this once from a computer (see the steps file), with ADB debugging on:\n\n" +
                "adb shell settings put secure screensaver_components com.example.phototv/com.example.phototv.PhotoDream\n\n" +
                "To go back to the normal screensaver:\n" +
                "adb shell settings delete secure screensaver_components"
            )
            .setPositiveButton("OK", null)
            .show()
    }

    private fun askAddress() {
        val box = EditText(this).apply {
            hint = "e.g. 192.168.1.20"
            setText(prefs.getString("host", "") ?: "")
        }
        AlertDialog.Builder(this)
            .setTitle("PC address (shown in the Photo Sync window)")
            .setView(box)
            .setPositiveButton("Connect") { _, _ ->
                prefs.edit().putString("host", box.text.toString().trim()).apply()
                syncFromPc()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------- the slideshow ----------

    private fun go(delta: Int) {
        handler.removeCallbacks(tick)
        if (photos.isEmpty()) return
        index = ((index + delta) % photos.size + photos.size) % photos.size
        val i = index
        val file = photos[i]
        io.execute {
            var bmp = try { BitmapFactory.decodeFile(file.path) } catch (e: Exception) { null }
            if (bmp != null && bmp.height >= bmp.width) {   // only horizontal photos
                runCatching {
                    file.delete()
                    File(file.parent, file.name.removeSuffix(".jpg") + ".skip").createNewFile()
                }
                bmp = null
            }
            val shown = bmp
            runOnUiThread {
                if (i != index) return@runOnUiThread
                if (shown != null) {
                    display(shown)
                } else {
                    failures++
                    if (failures > photos.size) say("No horizontal photos to show.\nPress OK to try again.")
                    else go(if (delta == 0) 1 else delta)   // skip a broken photo
                }
            }
        }
    }

    private fun display(bmp: Bitmap) {
        failures = 0
        say("")
        val incoming = if (showingA) imgB else imgA
        val outgoing = if (showingA) imgA else imgB
        showingA = !showingA

        incoming.setImageBitmap(bmp)
        incoming.bringToFront()
        ObjectAnimator.ofFloat(incoming, View.ALPHA, 0f, 1f).setDuration(1000).start()
        ObjectAnimator.ofFloat(outgoing, View.ALPHA, outgoing.alpha, 0f).setDuration(1000).start()
        // slow gentle zoom while the photo is on screen
        for (prop in listOf(View.SCALE_X, View.SCALE_Y)) {
            ObjectAnimator.ofFloat(incoming, prop, 1f, 1.08f).apply {
                duration = intervalMs + 1500
                interpolator = LinearInterpolator()
                start()
            }
        }
        msg.bringToFront()
        statusView.bringToFront()
        if (!paused) handler.postDelayed(tick, intervalMs)
    }

    // ---------- remote control ----------

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_RIGHT -> { go(1); true }
        KeyEvent.KEYCODE_DPAD_LEFT -> { go(-1); true }
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> {
            playPause()
            true
        }
        KeyEvent.KEYCODE_DPAD_UP -> { changeSpeed(-2000); true }
        KeyEvent.KEYCODE_DPAD_DOWN -> { changeSpeed(2000); true }
        KeyEvent.KEYCODE_MENU -> { showMenu(); true }
        else -> super.onKeyDown(keyCode, event)
    }

    private fun playPause() {
        if (photos.isEmpty() || failures > photos.size) {
            start()
            return
        }
        paused = !paused
        Toast.makeText(this, if (paused) "Paused" else "Playing", Toast.LENGTH_SHORT).show()
        handler.removeCallbacks(tick)
        if (!paused) handler.postDelayed(tick, 1000)
    }

    private fun changeSpeed(deltaMs: Long) {
        intervalMs = (intervalMs + deltaMs).coerceIn(3000L, 30000L)
        prefs.edit().putLong("interval", intervalMs).apply()
        Toast.makeText(this, "${intervalMs / 1000} seconds per photo", Toast.LENGTH_SHORT).show()
    }

    override fun onResume() {
        super.onResume()
        if (photos.isNotEmpty() && !paused && index >= 0) handler.postDelayed(tick, intervalMs)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(tick)
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        io.shutdownNow()
        syncer.shutdownNow()
    }
}
