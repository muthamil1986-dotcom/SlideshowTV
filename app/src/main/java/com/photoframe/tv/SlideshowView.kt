package com.photoframe.tv

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import java.io.File
import java.util.concurrent.Executors

/** Full-screen crossfading slideshow of the photos saved on the TV. Also keeps syncing while shown. */
class SlideshowView(ctx: Context) : FrameLayout(ctx) {

    companion object {
        const val SECONDS_PER_PHOTO = 15L
        const val SYNC_EVERY_MINUTES = 10L
        const val FILL_SCREEN = true   // true = crop edges to fill the screen, false = show whole photo with black bars
    }

    private val handler = Handler(Looper.getMainLooper())
    private val decodePool = Executors.newSingleThreadExecutor()
    private val syncPool = Executors.newSingleThreadExecutor()

    private val a = ImageView(ctx)
    private val b = ImageView(ctx)
    private val message = TextView(ctx)

    private var files: List<File> = emptyList()
    private var index = 0
    private var showingA = true
    private var running = false

    init {
        setBackgroundColor(Color.BLACK)
        for (v in listOf(a, b)) {
            v.scaleType = if (FILL_SCREEN) ImageView.ScaleType.CENTER_CROP else ImageView.ScaleType.FIT_CENTER
            v.alpha = 0f
            addView(v, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
        message.setTextColor(Color.WHITE)
        message.textSize = 24f
        message.gravity = Gravity.CENTER
        message.visibility = View.GONE
        addView(message, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
    }

    fun start() {
        if (running) return
        running = true
        reload()
        handler.post(showNext)
        handler.post(syncLoop)
    }

    fun stop() {
        running = false
        handler.removeCallbacksAndMessages(null)
    }

    override fun onDetachedFromWindow() {
        stop()
        super.onDetachedFromWindow()
    }

    private fun reload() {
        val list = Syncer.photosDir(context).listFiles()
            ?.filter { it.name.endsWith(".jpg") }
            ?.sortedBy { it.name } ?: emptyList()
        if (list.map { it.name } != files.map { it.name }.sorted()) {
            files = list.shuffled()
            index = 0
        }
    }

    private val showNext = object : Runnable {
        override fun run() {
            if (!running) return
            if (files.isEmpty()) {
                message.text = "No photos yet.\nOpen the Photo Frame app while your PC is on to sync."
                message.visibility = View.VISIBLE
                reload()
                handler.postDelayed(this, 5000)
                return
            }
            message.visibility = View.GONE
            val f = files[index % files.size]
            index++
            decodePool.execute {
                val bmp = decode(f)
                handler.post { if (running && bmp != null) crossfade(bmp) }
            }
            handler.postDelayed(this, SECONDS_PER_PHOTO * 1000)
        }
    }

    private val syncLoop = object : Runnable {
        override fun run() {
            if (!running) return
            syncPool.execute {
                Syncer.sync(context)
                handler.post { if (running) reload() }
            }
            handler.postDelayed(this, SYNC_EVERY_MINUTES * 60_000)
        }
    }

    private fun decode(f: File): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(f.path, bounds)
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= 1920) sample *= 2
            BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = sample })
        } catch (_: Throwable) {
            null
        }
    }

    private fun crossfade(bmp: Bitmap) {
        val incoming = if (showingA) b else a
        val outgoing = if (showingA) a else b
        incoming.setImageBitmap(bmp)
        incoming.animate().alpha(1f).setDuration(1500).start()
        outgoing.animate().alpha(0f).setDuration(1500).start()
        showingA = !showingA
    }
}
