package com.tungsten.fcl.sc

import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.bumptech.glide.Glide
import com.bumptech.glide.request.target.CustomTarget
import com.bumptech.glide.request.transition.Transition
import com.tungsten.fcl.BuildConfig
import com.tungsten.fcl.activity.MainActivity
import com.tungsten.fcllibrary.component.theme.ThemeEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Native FCL artwork. Keep the last complete frame visible until its replacement is ready. */
class ScAdvanced(private val host: MainActivity) {
    private val view get() = host.binding.background
    private var decoding: Job? = null
    private var pending: Frame? = null
    private var shown: Frame? = null

    fun open() {
        if (ScUi.canOpenAdvanced(host) && pending?.opening != true) request(true)
    }

    fun refresh() {
        if (pending?.opening == true) request(true)
        else if (ScUi.isAdvanced(host)) request(false)
    }

    fun cancelOpening() {
        if (pending?.opening == true) pause()
    }

    fun pause() {
        decoding?.cancel()
        decoding = null
        pending?.let { Glide.with(host).clear(it) }
        pending = null
    }

    fun release() {
        pause()
        shown?.let { Glide.with(host).clear(it) }
        shown = null
    }

    private fun request(opening: Boolean) {
        if (host.isFinishing || host.isDestroyed ||
            host.lifecycle.currentState != Lifecycle.State.RESUMED || !view.isAttachedToWindow ||
            view.width <= 0 || view.height <= 0) return
        // Theme copies during slider gestures share the same artwork.
        val inFlight = pending
        if (inFlight != null && inFlight.opening == opening && inFlight.matches()) return
        if (!opening && pending == null && shown?.matches() == true && view.background != null) return
        pause()
        val frame = Frame(opening, view.width, view.height)
        if (shown?.matches() == true && view.background != null) {
            frame.complete(true)
            return
        }
        pending = frame
        if (BuildConfig.DEBUG) Log.i("SC", "Advanced requesting artwork")
        decoding = host.lifecycleScope.launch {
            val art = withContext(Dispatchers.IO) {
                if (frame.dark) frame.theme.backgroundDk else frame.theme.backgroundLt
            }
            if (frame.current()) {
                // A distinct target per request avoids Glide reusing a cancelled
                // view callback when rapidly opening the same wallpaper twice.
                Glide.with(host).load(art).centerCrop().skipMemoryCache(true).into(frame)
            }
        }
    }

    private inner class Frame(val opening: Boolean, val w: Int, val h: Int) : CustomTarget<Drawable>(w, h) {
        private val start = SystemClock.elapsedRealtime()
        val theme = ThemeEngine.getTheme()
        val dark = ThemeEngine.isNightMode(host)

        fun matches() = theme.sameArtwork(ThemeEngine.getTheme(), dark) && dark == ThemeEngine.isNightMode(host) &&
            view.width == w && view.height == h

        fun current(): Boolean {
            if (pending !== this || host.isFinishing || host.isDestroyed || !view.isAttachedToWindow ||
                host.lifecycle.currentState != Lifecycle.State.RESUMED) return false
            if (opening && !ScUi.canOpenAdvanced(host) || !opening && !ScUi.isAdvanced(host)) return false
            if (matches()) return true
            view.post { if (pending === this) this@ScAdvanced.request(opening) }
            return false
        }

        override fun onResourceReady(resource: Drawable, transition: Transition<in Drawable>?) {
            if (!current()) return
            val previous = shown
            shown = this
            view.background = resource
            complete(true)
            if (previous != null) view.post { Glide.with(host.applicationContext).clear(previous) }
        }

        override fun onLoadFailed(errorDrawable: Drawable?) {
            if (current()) complete(false)
        }

        override fun onLoadCleared(placeholder: Drawable?) {
            if (shown === this) {
                view.background = null
                shown = null
            }
        }

        fun complete(success: Boolean) {
            pending = null
            if (opening) ScUi.hide()
            if (BuildConfig.DEBUG) {
                val ms = SystemClock.elapsedRealtime() - start
                Log.i("SC", "Advanced shown success=$success ms=$ms dark=$dark opening=$opening")
            }
        }
    }
}
