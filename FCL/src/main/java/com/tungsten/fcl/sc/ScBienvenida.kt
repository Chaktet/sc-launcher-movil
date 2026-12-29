package com.tungsten.fcl.sc

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import com.tungsten.fcl.activity.SplashActivity
import org.json.JSONObject

/**
 * SC: the first start in our design (Codex, approved by Felix 27-10) instead of FCL's welcome, legal agreement,
 * storage notice and «installing components» list. A page (assets/sc_ui/bienvenida.html) sits over SplashActivity:
 * «Empezar» accepts the rules and the licence, asks Android for storage when needed, and the unpacking of Java and the
 * libraries (RuntimeFragment, kept but hidden) is shown with a real bar: components done out of the total, the file
 * being unpacked and the time left measured on this phone. When everything is ready the app goes on by itself.
 */
class ScBienvenida(private val activity: SplashActivity) {
    companion object {
        const val ACTIVO = true
        private const val URL = "file:///android_asset/sc_ui/bienvenida.html"
    }

    // The launcher icon and the import alias can each have a live SplashActivity.
    private var webView: WebView? = null
    private var hechos = 0
    private var total = 0
    private var alEmpezar: (() -> Unit)? = null
    private var pageReady = false
    private var pending: String? = null

    @SuppressLint("SetJavaScriptEnabled")
    fun mostrar(empezar: () -> Unit) {
        alEmpezar = empezar
        if (webView != null) return
        val wv = WebView(activity)
        wv.setBackgroundColor(Color.parseColor("#B22839"))
        wv.settings.apply {
            javaScriptEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            textZoom = 100
        }
        wv.webViewClient = object : WebViewClient() {
            // A fast extraction (or an early failure) can finish before the WebView loads.
            override fun onPageFinished(view: WebView, url: String?) {
                if (view !== webView || url != URL) return
                pageReady = true
                pending?.let { js(it) }
                pending = null
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                !request.url.toString().startsWith("file:///android_asset/sc_ui/")
        }
        wv.addJavascriptInterface(Puente(), "SCB")
        (activity.binding.root as ViewGroup).addView(
            wv, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        wv.elevation = 1000f
        wv.bringToFront()
        webView = wv
        wv.loadUrl(URL)
    }

    fun visible(): Boolean = webView != null

    /** The page is waiting for Android's storage permission screen. */
    fun permiso() = js("scBienvenida.permiso()")

    /** RuntimeFragment: how many components it is going to unpack. */
    fun empiezaInstalacion(componentes: Int) {
        alEmpezar = null
        total = componentes
        hechos = 0
        js("scBienvenida.esperando(); scBienvenida.progreso(0, $componentes, '')")
    }

    fun detalle(texto: String) = js("scBienvenida.progreso($hechos, $total, ${JSONObject.quote(texto.take(60))})")

    fun componenteListo() {
        val n = ++hechos
        js("scBienvenida.progreso($n, $total, '')")
        if (n >= total) js("scBienvenida.listo()")
    }

    fun error(cause: Throwable, retry: () -> Unit) {
        alEmpezar = retry
        val space = generateSequence(cause) { it.cause }.take(8).any {
            val message = it.message.orEmpty()
            "ENOSPC" in message || message.contains("no space left", ignoreCase = true)
        }
        val text = if (space) "Libera espacio en el móvil y pulsa Reintentar."
            else "Comprueba el espacio libre y pulsa Reintentar. Se conservarán los componentes ya preparados."
        js("scBienvenida.error(${JSONObject.quote(text)})")
    }

    /** Leaving SplashActivity for the launcher. */
    fun cerrar() {
        webView?.let { (it.parent as? ViewGroup)?.removeView(it); it.destroy() }
        webView = null
        alEmpezar = null
        pageReady = false
        pending = null
    }

    // All updates, including throttled per-file notifications, arrive on the UI thread.
    private fun js(code: String) {
        val view = webView ?: return
        if (!pageReady) {
            pending = code
            return
        }
        view.evaluateJavascript("if (window.scBienvenida) { $code }", null)
    }

    private inner class Puente {
        @JavascriptInterface
        fun empezar() {
            activity.runOnUiThread {
                if (webView != null) alEmpezar?.invoke()
            }
        }

        @JavascriptInterface
        fun version(): String = runCatching { activity.packageManager.getPackageInfo(activity.packageName, 0).versionName }.getOrNull().orEmpty()

        @JavascriptInterface
        fun abrir(url: String) {
            val u = runCatching { Uri.parse(url) }.getOrNull() ?: return
            if (u.scheme != "https" || u.host !in setOf("servidorcobblemon.es", "github.com")) return
            activity.runOnUiThread { runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, u)) } }
        }
    }
}
