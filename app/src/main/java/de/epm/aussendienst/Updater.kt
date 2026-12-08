package de.epm.aussendienst

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.URL
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext

/**
 * App-Update aus dem Portal.
 *
 * Die Installationsseite /mobil/app nennt die hinterlegte Version ("... Build N ...");
 * N ist die Build-Nummer, die eigene versionCode ist 100 + N.
 * Die APK selbst liegt unter /mobil/app?apk=1 (öffentlich, wie der Download-Link).
 * Android verlangt beim Installieren immer eine Bestätigung durch den Nutzer.
 */
class Updater(
    private val act: Activity,
    private val basis: String,
    private val host: String,
    private val ssl: () -> SSLContext,
) {

    fun eigenerBuild(): Int = try {
        val pi = act.packageManager.getPackageInfo(act.packageName, 0)
        val code = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode.toInt() else @Suppress("DEPRECATION") pi.versionCode
        if (code > 100) code - 100 else 0
    } catch (_: Exception) { 0 }

    private fun oeffne(pfad: String, timeout: Int): java.net.URLConnection {
        val con = URL(basis + pfad).openConnection()
        if (con is HttpsURLConnection) {
            con.hostnameVerifier = HostnameVerifier { h, _ -> h == host }
            con.sslSocketFactory = ssl().socketFactory
        }
        con.connectTimeout = 8000
        con.readTimeout = timeout
        con.setRequestProperty("Cache-Control", "no-cache")
        return con
    }

    /** Fragt das Portal nach der hinterlegten Version. */
    fun pruefen(): JSONObject {
        val html = oeffne("/mobil/app", 10000).getInputStream().use { it.readBytes().toString(Charsets.UTF_8) }
        val m = Regex("Version\\s+([^<]*?Build\\s+(\\d+)[^<]*)").find(html)
            ?: throw IllegalStateException("Im Portal ist keine App-Version hinterlegt")
        val build = m.groupValues[2].toInt()
        val eigener = eigenerBuild()
        return JSONObject()
            .put("eigener", eigener)
            .put("verfuegbar", build)
            .put("version", m.groupValues[1].trim())
            .put("neu", build > eigener)
    }

    /** Darf die App Installationen anstoßen? (Einmalige Freigabe in den Android-Einstellungen.) */
    fun installierenErlaubt(): Boolean =
        Build.VERSION.SDK_INT < 26 || act.packageManager.canRequestPackageInstalls()

    fun freigabeOeffnen() {
        if (Build.VERSION.SDK_INT >= 26) {
            act.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + act.packageName)))
        }
    }

    /** APK laden und den Android-Installationsdialog öffnen. Läuft im Hintergrund-Thread. */
    fun ladenUndInstallieren(fortschritt: (Int) -> Unit) {
        val ordner = File(act.cacheDir, "update").apply { mkdirs() }
        ordner.listFiles()?.forEach { it.delete() }
        val ziel = File(ordner, "Parkguard.apk")
        val con = oeffne("/mobil/app?apk=1", 60000)
        val gesamt = con.contentLength.toLong()
        con.getInputStream().use { ein ->
            ziel.outputStream().use { aus ->
                val puffer = ByteArray(64 * 1024)
                var gelesen = 0L
                var letzte = -1
                while (true) {
                    val n = ein.read(puffer)
                    if (n < 0) break
                    aus.write(puffer, 0, n)
                    gelesen += n
                    if (gesamt > 0) {
                        val p = (gelesen * 100 / gesamt).toInt()
                        if (p != letzte) { letzte = p; fortschritt(p) }
                    }
                }
            }
        }
        // Grobe Prüfung: eine APK ist ein ZIP-Archiv ("PK")
        val kopf = ziel.inputStream().use { val b = ByteArray(2); it.read(b); b }
        check(kopf[0] == 'P'.code.toByte() && kopf[1] == 'K'.code.toByte()) { "Download ist keine App-Datei" }

        val uri = FileProvider.getUriForFile(act, act.packageName + ".update", ziel)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        act.runOnUiThread { act.startActivity(intent) }
    }
}
