package com.example.phototv

import android.animation.ObjectAnimator
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.service.dreams.DreamService
import android.view.Gravity
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import java.io.File
import java.util.concurrent.Executors

/**
 * The Fire TV screensaver. Starts when the TV has been idle, and shows the
 * horizontal photos that the Photo Slideshow app saved on this TV.
 * Any press on the remote ends it.
 */
class PhotoDream : DreamService() {

    private val handler = Handler(Looper.getMainLooper())
    private var io = Executors.newSingleThreadExecutor()       // shows photos
    private var sync = Executors.newSingleThreadExecutor()     // talks to the PC
    @Volatile private var dreaming = false
    private val syncTick = Runnable { startSync() }
    private lateinit var imgA: ImageView
    private lateinit var imgB: ImageView
    private lateinit var msg: TextView
    private var photos: List<File> = emptyList()
    private var index = -1
    private var showingA = false
    private var failures = 0
    private var intervalMs = 10000L

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        isInteractive = false      // any remote press wakes the TV
        isFullscreen = true
        isScreenBright = true

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        imgA = newImage()
        imgB = newImage()
        msg = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 28f
            gravity = Gravity.CENTER
            setPadding(80, 80, 80, 80)
            visibility = View.GONE
        }
        root.addView(imgA)
        root.addView(imgB)
        root.addView(msg)
        setContentView(root)
    }

    private fun newImage() = ImageView(this).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
        alpha = 0f
    }

    override fun onDreamingStarted() {
        super.onDreamingStarted()
        dreaming = true
        io = Executors.newSingleThreadExecutor()
        sync = Executors.newSingleThreadExecutor()
        intervalMs = getSharedPreferences("phototv", MODE_PRIVATE).getLong("interval", 8000L)
        photos = File(filesDir, "photos").listFiles { f -> f.name.endsWith(".jpg") }
            ?.toList()?.shuffled() ?: emptyList()
        index = -1
        failures = 0
        if (photos.isEmpty()) {
            msg.text = "No photos saved on this TV yet.\nOpen Photo Slideshow while your PC is on."
            msg.visibility = View.VISIBLE
        } else {
            next()
        }
        startSync()
    }

    override fun onDreamingStopped() {
        dreaming = false
        handler.removeCallbacksAndMessages(null)
        io.shutdownNow()
        sync.shutdownNow()
        super.onDreamingStopped()
    }

    /** If the PC is on, quietly fetch new photos now and again every 30 minutes. */
    private fun startSync() {
        if (!dreaming) return
        handler.removeCallbacks(syncTick)
        handler.postDelayed(syncTick, 30 * 60 * 1000L)
        sync.execute {
            PhotoSync.run(applicationContext, { _, _ -> }, { handler.post { addNewPhotos() } })
        }
    }

    private fun addNewPhotos() {
        if (!dreaming) return
        val fresh = PhotoSync.localList(this).filter { it !in photos.toSet() }
        if (fresh.isEmpty()) return
        val wasEmpty = photos.isEmpty()
        photos = photos.filter { it.exists() } + fresh.shuffled()
        if (wasEmpty) {
            index = -1
            failures = 0
            msg.visibility = View.GONE
            next()
        }
    }

    private fun next() {
        if (!dreaming || photos.isEmpty()) return
        index = (index + 1) % photos.size
        val file = photos[index]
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
            handler.post {
                if (shown != null) {
                    failures = 0
                    show(shown)
                } else {
                    failures++
                    if (failures > photos.size) {
                        msg.text = "No horizontal photos saved on this TV."
                        msg.visibility = View.VISIBLE
                    } else {
                        next()   // skip a broken or upright photo
                    }
                }
            }
        }
    }

    private fun show(bmp: Bitmap) {
        msg.visibility = View.GONE
        val incoming = if (showingA) imgB else imgA
        val outgoing = if (showingA) imgA else imgB
        showingA = !showingA

        incoming.setImageBitmap(bmp)
        incoming.bringToFront()
        ObjectAnimator.ofFloat(incoming, View.ALPHA, 0f, 1f).setDuration(1500).start()
        ObjectAnimator.ofFloat(outgoing, View.ALPHA, outgoing.alpha, 0f).setDuration(1500).start()
        for (prop in listOf(View.SCALE_X, View.SCALE_Y)) {
            ObjectAnimator.ofFloat(incoming, prop, 1f, 1.08f).apply {
                duration = intervalMs + 2000
                interpolator = LinearInterpolator()
                start()
            }
        }
        msg.bringToFront()
        handler.postDelayed({ next() }, intervalMs)
    }
}
