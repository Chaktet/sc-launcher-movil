package com.tungsten.fcl.sc

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.graphics.Color
import android.os.PowerManager
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.tungsten.fcl.activity.MainActivity

/**
 * SC: our launcher screens (assets/sc_ui, same PokéNav design as the desktop launcher) shown as a full-screen layer
 * on top of FCL's MainActivity. FCL's own UI stays underneath, intact, and is reached through
 * «Ajustes → Opciones avanzadas»; going back from FCL's home screen brings our layer back.
 * Keeping MainActivity alive underneath matters: much of FCL calls MainActivity.getInstance().
 */
object ScUi {
    private const val START_URL = "file:///android_asset/sc_ui/index.html"

    @Volatile private var webView: WebView? = null
    private var motion: MotionWindow? = null

    // The native launcher stays alive for FCL. While Minecraft owns the screen
    // we don't need the harbor document, its timers, textures or JS bridge.
    private object RestoreLauncher : DefaultLifecycleObserver {
        override fun onResume(owner: LifecycleOwner) {
            owner.lifecycle.removeObserver(this)
            val host = owner as MainActivity
            if (!host.isFinishing && !host.isDestroyed && webView == null) {
                android.util.Log.i("SC", "Game launcher page restored on resume")
                attach(host)
            }
        }
    }

    fun gameOpened() {
        motion?.gameOpened()
    }

    // Pause only the local artwork. WebView timers and the game bridge stay untouched.
    private class MotionWindow(val host: MainActivity, private val view: WebView) :
        BroadcastReceiver(), DefaultLifecycleObserver, ViewTreeObserver.OnWindowFocusChangeListener {
        private val power = host.getSystemService(PowerManager::class.java)
        private var resumed = false
        private var stopped = false
        private var playing = false

        override fun onStart(owner: LifecycleOwner) { stopped = false }

        override fun onStop(owner: LifecycleOwner) {
            stopped = true
            releaseIfCovered()
        }

        fun gameOpened() {
            playing = true
            releaseIfCovered()
        }

        // Both lifecycle orderings occur. Never tear down a visible window,
        // a regular app switch, an external login or the advanced settings.
        private fun releaseIfCovered() {
            if (!playing || !stopped || resumed || view !== webView || !isShowing()) return
            host.lifecycle.removeObserver(this)
            host.scAdvanced.release()
            release(view)
            host.lifecycle.addObserver(RestoreLauncher)
            android.util.Log.i("SC", "Game active, launcher page released")
        }

        override fun onResume(owner: LifecycleOwner) {
            playing = false
            resumed = true
            ContextCompat.registerReceiver(host, this, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED)
            view.viewTreeObserver.addOnWindowFocusChangeListener(this)
            publish()
        }

        override fun onPause(owner: LifecycleOwner) {
            resumed = false
            view.viewTreeObserver.removeOnWindowFocusChangeListener(this)
            host.unregisterReceiver(this)
            publish()
        }

        override fun onReceive(context: Context, intent: Intent) = publish()
        override fun onWindowFocusChanged(hasFocus: Boolean) = publish(hasFocus)

        fun publish(focused: Boolean = view.hasWindowFocus()) {
            if (view !== webView) return
            val active = resumed && focused && view.isShown
            val saving = power?.isPowerSaveMode != false
            view.evaluateJavascript("window.scApp && scApp.motionWindow($active, $saving)", null)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    @JvmStatic
    fun attach(activity: MainActivity) {
        // Debug builds only: lets the CI emulator test drive and inspect the page (DevTools protocol over adb)
        if ((activity.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            WebView.setWebContentsDebuggingEnabled(true)
        }
        val wv = WebView(activity)
        wv.setBackgroundColor(Color.parseColor("#071B34"))
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mediaPlaybackRequiresUserGesture = true
            textZoom = 100
        }
        val window = MotionWindow(activity, wv)
        wv.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) = window.publish()

            // The layer only ever shows our own bundled page; links go through SC.abrir() to the browser.
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                !request.url.toString().startsWith("file:///android_asset/sc_ui/")
        }
        wv.addJavascriptInterface(ScBridge(activity, wv), "SC")
        wv.isVerticalScrollBarEnabled = false
        wv.isHorizontalScrollBarEnabled = false
        (activity.binding.root as ViewGroup).addView(
            wv, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        // FCL's menus and start button have elevation; ours must sit above every one of them
        wv.elevation = 1000f
        wv.translationZ = 1000f
        wv.bringToFront()
        webView = wv
        motion = window
        activity.lifecycle.addObserver(window)
        wv.loadUrl(START_URL)
    }

    @JvmStatic
    fun isShowing(): Boolean = webView?.visibility == View.VISIBLE

    fun isAdvanced(host: MainActivity) = motion?.host === host && webView?.visibility == View.GONE

    fun canOpenAdvanced(host: MainActivity) = motion?.host === host && isShowing() &&
        !host.isFinishing && !host.isDestroyed &&
        host.lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED

    @JvmStatic
    fun show() {
        webView?.apply {
            visibility = View.VISIBLE
            bringToFront()
            evaluateJavascript("window.scApp && scApp.refrescar()", null)
            motion?.publish()
        }
    }

    @JvmStatic
    fun hide() {
        webView?.visibility = View.GONE
        motion?.publish()
    }

    /** Runs JS in our page (main thread). */
    @JvmStatic
    fun js(code: String) {
        webView?.let { jsFor(it, code) }
    }

    fun jsFor(target: WebView, code: String) {
        if (target !== webView) return
        target.post { if (target === webView) target.evaluateJavascript(code, null) }
    }

    /**
     * Back button. Returns true when handled: inside our screens the page decides (closes dialogs, returns to Jugar);
     * from FCL's home screen it brings our layer back instead of leaving the app.
     */
    @JvmStatic
    fun onBack(activity: MainActivity, onPageDidNotHandle: () -> Unit): Boolean {
        val wv = webView ?: return false
        if (isShowing()) {
            wv.evaluateJavascript("window.scApp ? scApp.atras() : false") { handled ->
                if (handled != "true") onPageDidNotHandle()
            }
            return true
        }
        if (activity.scIsOnHome()) {
            show()
            return true
        }
        return false
    }

    @JvmStatic
    fun detach(host: MainActivity) {
        val view = webView ?: return
        if (motion?.host !== host) return
        ScMicrosoft.cancel()
        release(view)
    }

    private fun release(view: WebView) {
        motion = null
        webView = null
        (view.parent as? ViewGroup)?.removeView(view)
        view.removeJavascriptInterface("SC")
        view.destroy()
    }
}
