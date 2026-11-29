package com.photoframe.tv

import android.app.Activity
import android.os.Bundle
import android.view.WindowManager

/** Lets you test the slideshow without waiting for the screensaver. Press Back to exit. */
class PreviewActivity : Activity() {
    private lateinit var slideshow: SlideshowView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        slideshow = SlideshowView(this)
        setContentView(slideshow)
    }

    override fun onStart() {
        super.onStart()
        slideshow.start()
    }

    override fun onStop() {
        slideshow.stop()
        super.onStop()
    }
}
