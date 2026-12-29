package com.tungsten.fcl.sc

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.net.ConnectivityManager
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.tungsten.fcl.activity.MainActivity
import com.tungsten.fclcore.util.Logging
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference
import java.util.logging.Level

/**
 * SC: the app updates itself from our website (PLAN-APP-ANDROID.md, phase 5; no Google Play).
 *
 * movil/app/sc-app.json = {"versionCode", "versionName", "notas", "apks": {"<abi>": {"url", "sha256", "size"}}}.
 * Every apk url is versioned (downloads are cached for a year). The APK is checked against the manifest's SHA-256
 * before Android's installer is opened, and Android itself refuses an update not signed with our key.
 * FCL's own updater (FCL-Team's version map) is switched off in UpdateChecker.check().
 */
object ScAppUpdate {
    /** FCL's own updater stays off (UpdateChecker.check). */
    const val REPLACES_FCL_UPDATER = true

    private const val MANIFEST_URL ="https://descargas.servidorcobblemon.es/movil/app/sc-app.json"
    private val ALLOWED_HOSTS = setOf("descargas.servidorcobblemon.es")

    private data class Pending(val versionCode: Long, val versionName: String, val url: String, val sha256: String, val size: Long)

    @Volatile
    private var pending: Pending? = null

    private fun debuggable(c: Context) = (c.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    private fun currentVersionCode(c: Context): Long {
        val info = c.packageManager.getPackageInfo(c.packageName, 0)
        return if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
    }

    /** Background thread. Returns {"version", "notas"} when a newer app exists for this phone, "" otherwise. */
    fun check(c: Context): String {
        val url = (if (debuggable(c)) c.getSharedPreferences("sc", Context.MODE_PRIVATE).getString("debug_app_manifest_url", null) else null)
            ?.takeIf { it.isNotBlank() } ?: MANIFEST_URL
        return try {
            val m = JSONObject(httpText(url))
            val code = m.getLong("versionCode")
            if (code <= currentVersionCode(c)) return ""
            val apks = m.getJSONObject("apks")
            val abi = Build.SUPPORTED_ABIS.firstOrNull { apks.has(it) } ?: return ""
            val a = apks.getJSONObject(abi)
            val apkUrl = a.getString("url")
            val u = URL(apkUrl)
            if (!debuggable(c) && (u.protocol != "https" || u.host !in ALLOWED_HOSTS)) return ""
            val p = Pending(code, m.getString("versionName"), apkUrl, a.getString("sha256").lowercase(), a.getLong("size"))
            pending = p
            JSONObject().put("version", p.versionName).put("notas", m.optString("notas")).toString()
        } catch (e: Exception) {
            Logging.LOG.log(Level.INFO, "SC app update: manifest not reachable", e)
            ""
        }
    }

    /** Wi-Fi (or any unmetered network): only then the ~170 MB update downloads without asking. */
    fun sinCoste(c: Context): Boolean =
        runCatching { !(c.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).isActiveNetworkMetered }.getOrDefault(false)

    /** Automatic installs at most every 10 min: Android's own prompt sends the app to the background and back,
     * which checks again, so a player who declines would otherwise get it again at once. */
    @Volatile private var ultimoAuto = 0L
    fun puedeAuto(): Boolean { val now = System.currentTimeMillis(); if (now - ultimoAuto < 10 * 60_000) return false; ultimoAuto = now; return true }

    /** The version whose download or check failed in this app run: JUGAR lets the player in instead of asking again
     * (the update is compulsory for players who skip it, never a lock when it breaks; Felix 29-10). */
    @Volatile private var fallida = -1L
    fun fallo(): Boolean = pending?.versionCode == fallida

    // A repair has to publish its ScPackWork reservation before an automatic Wi-Fi
    // update can start. Reserve only the handoff here; ScPack owns the work after it.
    private enum class Operation { REPAIR, APK }
    private val operation = AtomicReference<Operation?>(null)

    fun startRepair(activity: MainActivity) {
        if (!operation.compareAndSet(null, Operation.REPAIR)) return
        try {
            ScPack.playWhenReady(activity, forceRepair = true)
        } finally {
            operation.set(null)
        }
    }

    private const val MAX_APK = 300L * 1024 * 1024

    /** Background thread. Downloads the pending APK (with progress in our page) and opens Android's installer. */
    fun downloadAndInstall(activity: MainActivity) {
        val p = pending ?: return
        if (!operation.compareAndSet(null, Operation.APK)) {
            if (operation.get() != Operation.APK) return
            // one download/install at a time; a second «Actualizar» used to do nothing visible (helper report 01-12)
            ScUi.js("scApp.dialogo('Actualización en marcha', 'La nueva versión ya se está preparando. Espera unos segundos: Android te pedirá instalarla.', '', 'Entendido', null)")
            return
        }
        try {
            if (ScPack.changingSettingsLocked()) return
            val titulo = "Descargando SC Launcher ${p.versionName}"
            // checking a cached 100 MB APK and handing it to Android take seconds: say so instead of a still screen
            progress(titulo, -1, "Comprobando la nueva versión…")
            if (p.size <= 0 || p.size > MAX_APK) throw ScError("No se pudo actualizar", "La nueva versión anunciada no es válida.")
            val dir = File(activity.cacheDir, "sc-app").apply { mkdirs() }
            dir.listFiles()?.filter { !it.name.contains(p.versionName) }?.forEach { it.delete() }
            val apk = File(dir, "SC-Launcher-${p.versionName}.apk")
            if (!(apk.length() == p.size && sha256(apk) == p.sha256)) {
                if (dir.usableSpace < p.size * 2) throw ScError("Falta espacio", "Libera unos ${p.size * 2 / 1_048_576} MB y vuelve a intentarlo.")
                val part = File(dir, apk.name + ".part")
                val c = URL(p.url).openConnection() as HttpURLConnection
                c.connectTimeout = 15000
                c.readTimeout = 30000
                try {
                    if (c.responseCode != 200) throw ScError("No se pudo descargar", "El servidor respondió ${c.responseCode}. Vuelve a intentarlo más tarde.")
                    c.inputStream.use { inp ->
                        part.outputStream().use { out ->
                            val buf = ByteArray(64 * 1024)
                            var total = 0L
                            var last = -1
                            while (true) {
                                val n = inp.read(buf)
                                if (n < 0) break
                                if (total + n > p.size) throw ScError("Descarga dañada", "La nueva versión llegó dañada. Vuelve a intentarlo.")
                                out.write(buf, 0, n)
                                total += n
                                val pct = (total * 100 / p.size).toInt()
                                if (pct != last) {
                                    last = pct
                                    progress(titulo, pct, "${total / 1_048_576}/${p.size / 1_048_576} MB")
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    part.delete()
                    throw e
                } finally {
                    c.disconnect()
                }
                if (part.length() != p.size || sha256(part) != p.sha256) {
                    part.delete()
                    throw ScError("Descarga dañada", "La nueva versión llegó dañada. Vuelve a intentarlo.")
                }
                apk.delete()
                if (!part.renameTo(apk)) throw ScError("No se pudo guardar", "No se pudo guardar la nueva versión.")
            }
            progress(titulo, -1, "Comprobando la nueva versión…")
            verifyApk(activity, apk, p)
            progress(titulo, 100, "Abriendo el instalador de Android…")
            // on this background thread: the session copy (~100 MB) used to run on the UI thread and froze the screen
            openInstaller(activity, apk)
            ScUi.js("scApp.listo('apk')")
        } catch (e: ScError) {
            fallida = p.versionCode
            ScUi.js("scApp.error(${JSONObject.quote(e.titulo)}, ${JSONObject.quote(e.texto)}, 'apk')")
        } catch (e: Exception) {
            fallida = p.versionCode
            Logging.LOG.log(Level.WARNING, "SC app update failed", e)
            ScUi.js("scApp.error('No se pudo actualizar la app', 'Revisa tu conexión y vuelve a intentarlo.', 'apk')")
        } finally {
            operation.set(null)
        }
    }

    /**
     * The downloaded APK must be this same app (package), signed with the same certificate as the installed one,
     * and exactly the announced version, newer than ours. Otherwise it is deleted and never shown to the installer.
     */
    private fun verifyApk(c: Context, apk: File, p: Pending) {
        val pm = c.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES
        // 29-10: on some phones getPackageArchiveInfo gave no signer for our v2/v3-only APKs and every update stopped
        // here («no está firmada»). The certificate is now also read from the APK Signing Block itself; package and
        // version come from a plain read, which needs no signature parsing.
        val archive = pm.getPackageArchiveInfo(apk.path, 0)
        val mine = certs(pm.getPackageInfo(c.packageName, flags))
        val delApk = runCatching { pm.getPackageArchiveInfo(apk.path, flags)?.let { certs(it) } }.getOrNull().orEmpty() +
            runCatching { certsDelBloque(apk) }.getOrDefault(emptySet())
        val fallo = when {
            archive == null -> "lectura"
            archive.packageName != c.packageName -> "paquete"
            versionCode(archive) != p.versionCode || p.versionCode <= currentVersionCode(c) -> "version"
            mine.isEmpty() || delApk.none { it in mine } -> "firma"
            else -> null
        } ?: return
        apk.delete()
        ScAvisos.enviar(c, "SC-48", mapOf("x" to fallo, "s" to "${Build.VERSION.SDK_INT}"))
        throw ScError("Actualización no válida", when (fallo) {
            "firma" -> "La nueva versión no está firmada por el servidor. No se ha instalado nada."
            "lectura" -> "Tu móvil no pudo leer la nueva versión. No se ha instalado nada."
            else -> "La nueva versión no coincide con la anunciada. No se ha instalado nada."
        } + " Puedes seguir jugando.")
    }

    /** SHA-256 of the signer certificates in the APK Signing Block (v3, else v2), the same bytes Android compares. */
    private fun certsDelBloque(apk: File): Set<String> = java.io.RandomAccessFile(apk, "r").use { f ->
        val n = f.length()
        val cola = ByteArray(minOf(n, 65_557L).toInt()).also { f.seek(n - it.size); f.readFully(it) }
        val le = { b: ByteArray, o: Int -> java.nio.ByteBuffer.wrap(b, o, b.size - o).order(java.nio.ByteOrder.LITTLE_ENDIAN) }
        var e = cola.size - 22
        while (e >= 0 && le(cola, e).int != 0x06054b50) e--
        if (e < 0) return emptySet()
        val cd = (le(cola, e + 16).int.toLong() and 0xffffffffL)
        val pie = ByteArray(24).also { f.seek(cd - 24); f.readFully(it) }
        if (String(pie, 8, 16, Charsets.ISO_8859_1) != "APK Sig Block 42") return emptySet()
        val tam = le(pie, 0).long
        if (tam < 24 || tam > cd) return emptySet()
        val bloque = ByteArray((tam - 16).toInt()).also { f.seek(cd - tam); f.readFully(it) } // id-value pairs only
        val bb = le(bloque, 0)
        val porId = HashMap<Int, java.nio.ByteBuffer>()
        while (bb.remaining() >= 12) {
            val len = bb.long.toInt(); val id = bb.int
            val v = bb.slice().order(java.nio.ByteOrder.LITTLE_ENDIAN).apply { limit(len - 4) }
            porId[id] = v; bb.position(bb.position() + len - 4)
        }
        val v = porId[0xf05368c0.toInt()] ?: porId[0x7109871a] ?: return emptySet()
        val sub = { b: java.nio.ByteBuffer -> val l = b.int; b.slice().order(java.nio.ByteOrder.LITTLE_ENDIAN).apply { limit(l) }.also { b.position(b.position() + l) } }
        val firmantes = sub(v)
        val out = HashSet<String>()
        while (firmantes.hasRemaining()) {
            val datos = sub(sub(firmantes)) // signer → signed data
            sub(datos) // digests
            val certs = sub(datos)
            while (certs.hasRemaining()) {
                val cert = sub(certs)
                val bytes = ByteArray(cert.remaining()).also { cert.get(it) }
                out += MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            }
        }
        out
    }

    private fun versionCode(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()

    private fun certs(info: PackageInfo): Set<String> {
        val sigs = if (Build.VERSION.SDK_INT >= 28) {
            val s = info.signingInfo ?: return emptySet()
            if (s.hasMultipleSigners()) s.apkContentsSigners else s.signingCertificateHistory
        } else @Suppress("DEPRECATION") info.signatures
        return sigs.orEmpty().map { sig ->
            MessageDigest.getInstance("SHA-256").digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    /** Session id waiting for Android's answer (ScResultadoInstalacion), -1 when none. */
    @Volatile private var esperando = -1
    private const val ESPERA_MS = 20_000L

    /** ScResultadoInstalacion got Android's answer for [id]: the fallback screen is not needed. */
    fun respuesta(id: Int) { if (esperando == id) esperando = -1 }

    /**
     * Android's plain «install this APK» screen. Used when the session cannot be created, when Android's confirmation
     * cannot be opened, or when no answer came for [ESPERA_MS] (some phones drop the session's status: the player
     * pressed «Actualizar» and nothing happened, helper report 01-12).
     */
    fun pantallaInstalar(activity: android.app.Activity, apk: File) {
        activity.runOnUiThread {
            runCatching {
                val uri = FileProvider.getUriForFile(activity, activity.packageName + ".provider", apk)
                activity.startActivity(
                    Intent(Intent.ACTION_VIEW)
                        .setDataAndType(uri, "application/vnd.android.package-archive")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }.onFailure {
                Logging.LOG.log(Level.WARNING, "SC app update: installer screen failed", it)
                ScUi.js("scApp.error('No se pudo abrir el instalador', 'Descarga la app desde servidorcobblemon.es e instálala encima: no pierdes nada.', 'apk')")
            }
        }
    }

    /** Background thread (the session copy is ~100 MB). */
    private fun openInstaller(activity: MainActivity, apk: File) {
        if (Build.VERSION.SDK_INT >= 26 && !activity.packageManager.canRequestPackageInstalls()) {
            // Android asks once to allow installing from this app; the verified APK stays, «Continuar» goes on with it
            activity.runOnUiThread {
                activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + activity.packageName)))
            }
            ScUi.js("scApp.dialogo('Permite instalar la actualización', 'Activa «Permitir de esta fuente» para SC Launcher, vuelve aquí y pulsa Continuar.', 'Más tarde', 'Continuar', 'actualizarApp')")
            return
        }
        // Felix 27-10: «automático como en PC». Android's PackageInstaller session instead of the old «open the APK»
        // intent: from Android 12 an app that installed itself (installer of record, set by the first update done
        // this way) may update itself with USER_ACTION_NOT_REQUIRED, without the prompt. The first time, or on older
        // Android, the status comes back PENDING_USER_ACTION and Android's own confirmation is shown.
        val pi = activity.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(activity.packageName)
            setSize(apk.length())
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            if (Build.VERSION.SDK_INT >= 34) setRequestUpdateOwnership(true)
        }
        try {
            val id = pi.createSession(params)
            pi.openSession(id).use { s ->
                s.openWrite("base.apk", 0, apk.length()).use { out ->
                    apk.inputStream().use { it.copyTo(out, 256 * 1024) }
                    s.fsync(out)
                }
                // The status goes to an activity, not a receiver (Felix 27-10: after 0.1.11 installed itself the app stayed
                // closed): Android's installer delivers it, and it may open a screen, so on success the app opens again
                // by itself in its new version. ScResultadoInstalacion also shows Android's confirmation when it is needed.
                val app = activity.applicationContext
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                val status = PendingIntent.getActivity(app, id,
                    Intent(app, ScResultadoInstalacion::class.java).putExtra(ScResultadoInstalacion.EXTRA_SESION, id)
                        .putExtra(ScResultadoInstalacion.EXTRA_APK, apk.path), flags)
                esperando = id
                s.commit(status.intentSender)
            }
            // no answer from Android in time: abandon the session and open the plain installer screen
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                if (esperando == id) {
                    esperando = -1
                    Logging.LOG.log(Level.WARNING, "SC app update: no answer for session $id in ${ESPERA_MS / 1000} s, installer screen")
                    runCatching { pi.abandonSession(id) }
                    pantallaInstalar(activity, apk)
                }
            }, ESPERA_MS)
        } catch (e: Exception) {
            Logging.LOG.log(Level.WARNING, "SC app update: session failed, falling back to the installer screen", e)
            pantallaInstalar(activity, apk)
        }
    }

    private fun progress(texto: String, pct: Int, detalle: String) =
        ScUi.js("scApp.progreso(${JSONObject.quote(texto)}, $pct, ${JSONObject.quote(detalle)}, 'apk')")

    private fun httpText(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8000
        c.readTimeout = 10000
        c.useCaches = false
        c.setRequestProperty("Cache-Control", "no-cache")
        try {
            if (c.responseCode != 200) throw IllegalStateException("HTTP ${c.responseCode}")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { inp ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = inp.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}

/**
 * Receives the result of the app's own update from Android's installer (ScAppUpdate): shows Android's confirmation
 * when it asks for one, opens the app again in its new version when it worked, and reports a failure in our page.
 */
class ScResultadoInstalacion : android.app.Activity() {
    companion object {
        const val EXTRA_SESION = "sc_sesion"
        const val EXTRA_APK = "sc_apk"
    }

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        val i = intent
        ScAppUpdate.respuesta(i.getIntExtra(EXTRA_SESION, -2))
        when (i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                // Android's confirmation could not be opened: the plain installer screen instead of nothing at all
                val abierto = confirm != null && runCatching { startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
                if (!abierto) {
                    Logging.LOG.log(Level.WARNING, "SC app update: confirmation could not be opened, installer screen")
                    i.getStringExtra(EXTRA_APK)?.let { File(it) }?.takeIf { it.isFile }?.let { ScAppUpdate.pantallaInstalar(this, it) }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> runCatching {
                startActivity(Intent(this, com.tungsten.fcl.activity.SplashActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            }
            else -> {
                val msg = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
                Logging.LOG.log(Level.WARNING, "SC app update: install failed: $msg")
                // cancelled by the player is not an error worth a dialog
                if (i.getIntExtra(PackageInstaller.EXTRA_STATUS, 0) != PackageInstaller.STATUS_FAILURE_ABORTED)
                    ScUi.js("scApp.error('No se pudo actualizar la app', 'Android no pudo instalar la nueva versión. Vuelve a intentarlo.', 'apk')")
            }
        }
        finish()
    }
}
