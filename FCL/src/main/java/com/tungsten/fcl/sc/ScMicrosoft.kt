package com.tungsten.fcl.sc

import android.annotation.SuppressLint
import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.util.Base64
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.tungsten.fcl.R
import com.tungsten.fcl.activity.MainActivity
import com.tungsten.fcl.setting.Accounts
import com.tungsten.fclcore.auth.AuthenticationException
import com.tungsten.fclcore.auth.NoSelectedCharacterException
import com.tungsten.fclcore.auth.OAuth
import com.tungsten.fclcore.auth.ServerDisconnectException
import com.tungsten.fclcore.auth.ServerResponseMalformedException
import com.tungsten.fclcore.task.Schedulers
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * SC: Microsoft sign-in with the authorization code in an in-app window (PLAN-APP-ANDROID.md, phase 4).
 *
 * The Entra app is our own «SC Launcher» (OAUTH_API_KEY, on Mojang's allow list since 2026-11-17). Builds up to 0.1.25
 * used Helios' client ID, which does not allow FCL's device code flow (AADSTS70002), so we keep the code flow with
 * Microsoft's own "nativeclient" redirect, which both apps accept. This window loads
 * the authorize page and catches that redirect; the attempt is bound to its window with `state` and PKCE (S256), so a
 * code that was not issued for this attempt is refused. FCL's MicrosoftService then does Xbox Live, XSTS and the
 * Minecraft profile, and later refreshes the token with the usual v2.0 endpoint (same client, public).
 */
object ScMicrosoft {
    private const val AUTHORIZE = "https://login.microsoftonline.com/consumers/oauth2/v2.0/authorize"
    private const val TOKEN = "https://login.microsoftonline.com/consumers/oauth2/v2.0/token"
    private const val REDIRECT = "https://login.microsoftonline.com/common/oauth2/nativeclient"
    private val REDIRECT_URI: Uri = Uri.parse(REDIRECT)

    private class Attempt(val state: String, val verifier: String) {
        val code = CompletableFuture<String>()
        @Volatile var dialog: Dialog? = null
    }

    /** Only one sign-in at a time; a second request while one is open is ignored. */
    private val lock = Any()
    private var current: Attempt? = null

    private fun random(bytes: Int): String {
        val b = ByteArray(bytes).also { SecureRandom().nextBytes(it) }
        return Base64.encodeToString(b, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    }

    /**
     * Background thread. Opens the window, waits (at most 15 min) for the code of THIS attempt and exchanges it.
     * Cancelling (back, «Cancelar», the activity going away) throws NoSelectedCharacterException, like FCL's own flow.
     */
    @JvmStatic
    @Throws(AuthenticationException::class)
    fun authenticate(scope: String): OAuth.Result {
        val attempt = Attempt(random(24), random(48))
        synchronized(lock) {
            if (current != null) throw NoSelectedCharacterException()
            current = attempt
        }
        try {
            val challenge = Base64.encodeToString(
                MessageDigest.getInstance("SHA-256").digest(attempt.verifier.toByteArray(Charsets.US_ASCII)),
                Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
            )
            val url = Uri.parse(debugAuthorize() ?: AUTHORIZE).buildUpon()
                .appendQueryParameter("client_id", clientId())
                .appendQueryParameter("response_type", "code")
                .appendQueryParameter("redirect_uri", REDIRECT)
                .appendQueryParameter("scope", scope)
                .appendQueryParameter("prompt", "select_account")
                .appendQueryParameter("state", attempt.state)
                .appendQueryParameter("code_challenge", challenge)
                .appendQueryParameter("code_challenge_method", "S256")
                .build().toString()
            Schedulers.androidUIThread().execute { showWindow(url, attempt) }
            val code = try {
                attempt.code.get(15, TimeUnit.MINUTES)
            } catch (e: TimeoutException) {
                throw NoSelectedCharacterException()
            } catch (e: InterruptedException) {
                throw NoSelectedCharacterException()
            } catch (e: ExecutionException) {
                if (e.cause is InterruptedException) throw NoSelectedCharacterException()
                throw AuthenticationException(e.cause?.message ?: "Microsoft no devolvió el código", e.cause)
            }
            return exchange(code, attempt.verifier, scope)
        } finally {
            synchronized(lock) { if (current === attempt) current = null }
            attempt.dialog?.let { d -> Schedulers.androidUIThread().execute { if (d.isShowing) d.dismiss() } }
        }
    }

    /** The activity is going away: close the window and cancel the attempt. */
    @JvmStatic
    fun cancel() {
        val a = synchronized(lock) { current } ?: return
        a.code.completeExceptionally(InterruptedException("cancelled"))
        a.dialog?.let { if (it.isShowing) it.dismiss() }
    }

    private fun clientId(): String = Accounts.OAUTH_CALLBACK.clientId

    /**
     * Debug builds only (CI emulator, whose software GPU freezes on Microsoft's real page): a light local page that
     * plays Microsoft's part and redirects to nativeclient with the state it was given. Release builds ignore it.
     */
    private fun debugAuthorize(): String? {
        val c = MainActivity.getInstance() ?: return null
        if ((c.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) == 0) return null
        return c.getSharedPreferences("sc", android.content.Context.MODE_PRIVATE).getString("debug_ms_authorize_url", null)
            ?.takeIf { it.isNotBlank() }
    }

    private fun exchange(code: String, verifier: String, scope: String): OAuth.Result {
        val body = mapOf(
            "client_id" to clientId(), "grant_type" to "authorization_code", "code" to code,
            "redirect_uri" to REDIRECT, "scope" to scope, "code_verifier" to verifier
        ).entries.joinToString("&") { (k, v) -> k + "=" + URLEncoder.encode(v, "UTF-8") }
        try {
            val c = URL(TOKEN).openConnection() as HttpURLConnection
            c.connectTimeout = 15000
            c.readTimeout = 20000
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=utf-8")
            c.setRequestProperty("Accept", "application/json")
            try {
                c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val stream = if (c.responseCode in 200..299) c.inputStream else c.errorStream
                val j = JSONObject(stream?.bufferedReader()?.use { it.readText() } ?: "{}")
                if (j.has("error")) throw AuthenticationException("Microsoft: " + j.optString("error_description", j.getString("error")).lineSequence().first())
                return OAuth.Result(j.getString("access_token"), j.optString("refresh_token", null))
            } finally {
                c.disconnect()
            }
        } catch (e: IOException) {
            throw ServerDisconnectException(e)
        } catch (e: JSONException) {
            throw ServerResponseMalformedException(e)
        }
    }

    /** True for exactly https://login.microsoftonline.com/common/oauth2/nativeclient (any query). */
    private fun isRedirect(uri: Uri) =
        uri.scheme == REDIRECT_URI.scheme && uri.host == REDIRECT_URI.host && uri.port == -1 &&
            uri.userInfo == null && uri.path == REDIRECT_URI.path

    @SuppressLint("SetJavaScriptEnabled")
    private fun showWindow(url: String, attempt: Attempt) {
        val activity = MainActivity.getInstance()
        if (activity == null || activity.isFinishing || attempt.code.isDone) {
            attempt.code.completeExceptionally(InterruptedException("no activity"))
            return
        }
        val dialog = Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        attempt.dialog = dialog
        val web = WebView(activity)
        web.setBackgroundColor(Color.WHITE)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
        }

        fun finish(uri: Uri): Boolean {
            if (!isRedirect(uri)) return false
            val codes = uri.getQueryParameters("code")
            val states = uri.getQueryParameters("state")
            when {
                codes.size == 1 && states.size == 1 && states[0] == attempt.state -> attempt.code.complete(codes[0])
                uri.getQueryParameter("error") != null -> attempt.code.completeExceptionally(
                    IllegalStateException(uri.getQueryParameter("error_description") ?: uri.getQueryParameter("error"))
                )
                else -> attempt.code.completeExceptionally(IllegalStateException("La respuesta de Microsoft no corresponde a este inicio de sesión."))
            }
            dialog.dismiss()
            return true
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                request.isForMainFrame && finish(request.url)

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                if (url != null && finish(Uri.parse(url))) view.stopLoading()
            }
        }

        // Reserve the top strip for navigation so the dismiss action never covers
        // Microsoft's page or its controls, including when the keyboard is open.
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
        val unit = activity.resources.displayMetrics.density
        val pad = (16 * unit).toInt()
        val bar = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = (48 * unit).toInt()
            setBackgroundColor(Color.parseColor("#081B33"))
        }
        bar.addView(TextView(activity).apply {
            text = "Cuenta Microsoft"
            setTextColor(Color.parseColor("#FFFAF0"))
            typeface = resources.getFont(R.font.sc_sourcesans_bold)
            textSize = 18f
            setPadding(pad, 0, pad / 2, 0)
        }, LinearLayout.LayoutParams(0, wrap, 1f))
        bar.addView(Button(activity).apply {
            text = "✕  Cancelar"
            isAllCaps = false
            typeface = resources.getFont(R.font.sc_sourcesans_semibold)
            textSize = 16f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#B21134"))
            setPadding(pad, 0, pad, 0)
            minHeight = (48 * unit).toInt()
            setOnClickListener { dialog.dismiss() }
        }, LinearLayout.LayoutParams(wrap, match))
        val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        root.addView(bar, LinearLayout.LayoutParams(match, wrap))
        root.addView(web, LinearLayout.LayoutParams(match, 0, 1f))
        dialog.setContentView(root)
        // Any close without a code (back, «Cancelar», dismissed by the system) cancels the attempt; nothing is saved
        dialog.setOnDismissListener {
            attempt.code.completeExceptionally(InterruptedException("cancelled"))
            web.destroy()
        }
        dialog.show()
        web.loadUrl(url)
    }
}
