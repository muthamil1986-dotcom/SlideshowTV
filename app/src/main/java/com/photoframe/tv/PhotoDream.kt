package com.photoframe.tv

import android.service.dreams.DreamService

/** The actual screensaver (Android "Daydream"). */
class PhotoDream : DreamService() {
    private var slideshow: SlideshowView? = null

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        isInteractive = false
        isFullscreen = true
        slideshow = SlideshowView(this)
        setContentView(slideshow)
    }

    override fun onDreamingStarted() {
        super.onDreamingStarted()
        slideshow?.start()   // shows saved photos immediately and syncs in the background
    }

    override fun onDreamingStopped() {
        slideshow?.stop()
        super.onDreamingStopped()
    }

    override fun onDetachedFromWindow() {
        slideshow?.stop()
        super.onDetachedFromWindow()
    }
}
