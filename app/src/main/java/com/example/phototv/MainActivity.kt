package com.example.phototv

import android.animation.ObjectAnimator
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.media.ExifInterface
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
import org.json.JSONArray
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.Executors
import kotlin.math.max

internal class PcPhoto(val path: String, val mtime: Long)

/**
 * Photo slideshow for Fire TV.
 * The TV keeps its own copies of your photos (screen-size, so they stay small).
 * Whenever the PC is on, the TV quietly updates them. The slideshow plays even when the PC is off.
 *
 * Remote:  Left/Right = previous/next    OK or Play/Pause = pause/resume
 *          Up/Down = faster/slower       Menu = type the PC address
 */
class MainActivity : AppCompatActivity() {

    private val httpPort = 8765
    private val findPort = 8766
    private val maxSide = 1920
    private val handler = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()       // shows photos
    private val syncer = Executors.newSingleThreadExecutor()   // talks to the PC
    private val prefs by lazy { getSharedPreferences("phototv", MODE_PRIVATE) }

    private lateinit var imgA: ImageView
    private lateinit var imgB: ImageView
    private lateinit var msg: TextView
    private lateinit var statusView: TextView

    private var host = ""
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

    // ---------- the TV's own copies ----------

    private fun photoDir(): File = File(filesDir, "photos").apply { mkdirs() }

    private fun cacheName(rel: String): String =
        MessageDigest.getInstance("SHA-1").digest(rel.toByteArray())
            .joinToString("") { "%02x".format(it) } + ".jpg"

    private fun localList(): List<File> =
        photoDir().listFiles { f -> f.name.endsWith(".jpg") }?.toList() ?: emptyList()

    /** Picks up new photos without restarting the slideshow. */
    private fun refreshLocal() = runOnUiThread {
        val all = localList()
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
        photos = localList().shuffled()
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
            var h = prefs.getString("host", "") ?: ""
            var list = if (h.isNotEmpty()) fetchList(h) else null
            if (list == null) {
                val found = discover()
                if (found != null) {
                    h = found
                    list = fetchList(h)
                }
            }
            if (list == null) {
                runOnUiThread {
                    if (photos.isEmpty()) {
                        say("Can't find the PC, and no photos are saved on this TV yet.\nStart Photo Sync on the PC, then press MENU to type its address.")
                        askAddress()
                    } else {
                        status("PC is off - playing saved photos", 5000)
                    }
                }
                return@execute
            }
            host = h
            prefs.edit().putString("host", h).apply()
            if (list.isEmpty()) {
                runOnUiThread { if (photos.isEmpty()) say("No photos in the PC folder yet.") }
                return@execute
            }

            val dir = photoDir()
            val keep = list.map { cacheName(it.path) }.toSet()
            dir.listFiles()?.forEach { if (it.name !in keep) it.delete() }   // deleted on the PC -> gone here too

            val budget = minOf(3L * 1024 * 1024 * 1024, (dir.usableSpace * 0.5).toLong())
            var used = dir.listFiles()?.sumOf { it.length() } ?: 0L
            val todo = list.sortedByDescending { it.mtime }.filter { !File(dir, cacheName(it.path)).exists() }
            var got = 0
            for (p in todo) {
                if (used > budget) break
                val url = "http://$h:$httpPort/photo?p=" + URLEncoder.encode(p.path, "UTF-8")
                val bytes = httpGet(url, 8000) ?: continue
                val bmp = shrink(bytes) ?: continue
                val out = File(dir, cacheName(p.path))
                val tmp = File(dir, out.name + ".tmp")
                try {
                    FileOutputStream(tmp).use { bmp.compress(Bitmap.CompressFormat.JPEG, 88, it) }
                    tmp.renameTo(out)
                    used += out.length()
                    got++
                } catch (e: Exception) {
                    tmp.delete()
                    continue
                }
                if (got == 1 || got % 10 == 0) {
                    status("Saving photos to this TV: $got of ${todo.size}")
                    refreshLocal()
                }
            }
            refreshLocal()
            if (got > 0) status("Saved $got new photos on this TV", 5000) else status("")
        }
    }

    /** Shouts on the home network: "where is Photo Sync?" The PC answers. */
    private fun discover(): String? {
        return try {
            DatagramSocket().use { s ->
                s.broadcast = true
                s.soTimeout = 2000
                val data = "PHOTOSYNC?".toByteArray()
                repeat(3) {
                    s.send(DatagramPacket(data, data.size, InetAddress.getByName("255.255.255.255"), findPort))
                    try {
                        val p = DatagramPacket(ByteArray(64), 64)
                        s.receive(p)
                        if (String(p.data, 0, p.length).startsWith("PHOTOSYNC:")) return p.address.hostAddress
                    } catch (e: SocketTimeoutException) {
                        // try again
                    }
                }
                null
            }
        } catch (e: Exception) {
            null
        }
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
            val bmp = try { BitmapFactory.decodeFile(file.path) } catch (e: Exception) { null }
            runOnUiThread {
                if (i != index) return@runOnUiThread
                if (bmp != null) {
                    display(bmp)
                } else {
                    failures++
                    if (failures > photos.size) say("Could not load any photo.\nPress OK to try again.")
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

    // ---------- talking to the PC ----------

    private fun httpGet(url: String, timeoutMs: Int): ByteArray? = try {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = timeoutMs
        c.readTimeout = 20000
        val bytes = if (c.responseCode == 200) c.inputStream.use { it.readBytes() } else null
        c.disconnect()
        bytes
    } catch (e: Exception) {
        null
    }

    private fun fetchList(h: String): List<PcPhoto>? {
        if (h.isEmpty()) return null
        val bytes = httpGet("http://$h:$httpPort/photos", 3000) ?: return null
        return try {
            val a = JSONArray(String(bytes))
            List(a.length()) {
                val o = a.getJSONObject(it)
                PcPhoto(o.getString("p"), o.optLong("m", 0L))
            }
        } catch (e: Exception) {
            null
        }
    }

    /** Turns a downloaded photo into an upright, screen-size picture (so the TV copy stays small). */
    private fun shrink(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        var bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        val degrees = try {
            when (ExifInterface(ByteArrayInputStream(bytes))
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> 0
            }
        } catch (e: Exception) {
            0
        }
        if (degrees != 0) {
            val m = Matrix().apply { postRotate(degrees.toFloat()) }
            bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        }
        val big = max(bmp.width, bmp.height)
        if (big > maxSide) {
            val r = maxSide.toFloat() / big
            bmp = Bitmap.createScaledBitmap(bmp, (bmp.width * r).toInt(), (bmp.height * r).toInt(), true)
        }
        return bmp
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
        KeyEvent.KEYCODE_MENU -> { askAddress(); true }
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
