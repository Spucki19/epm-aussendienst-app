package de.epm.aussendienst

import android.content.Context
import android.webkit.WebResourceResponse
import androidx.webkit.WebViewAssetLoader
import java.io.File
import java.io.FileInputStream
import java.io.InputStream

/**
 * Liefert die lokalen Erfassungsseiten aus.
 *
 * Reihenfolge: zuerst filesDir/seiten/<pfad> (spaeter von der App selbst nachgeladene
 * Programm-Updates der Seiten), sonst die mit der APK gelieferten assets/parkguard/<pfad>.
 * Pfade mit ".." werden abgelehnt.
 */
class SeitenHandler(private val ctx: Context) : WebViewAssetLoader.PathHandler {

    override fun handle(path: String): WebResourceResponse? {
        val pfad = path.trimStart('/').ifEmpty { "index.html" }
        if (pfad.split('/').any { it == ".." }) return null
        val strom: InputStream = try {
            val update = File(File(ctx.filesDir, "seiten"), pfad)
            if (update.isFile) FileInputStream(update) else ctx.assets.open("parkguard/$pfad")
        } catch (_: Exception) {
            return null
        }
        val antwort = WebResourceResponse(mime(pfad), if (mime(pfad).startsWith("text/") || pfad.endsWith(".js")) "utf-8" else null, strom)
        // Seiten nie aus dem Cache: nach einem Update soll sofort der neue Stand laufen.
        antwort.responseHeaders = mapOf("Cache-Control" to "no-store")
        return antwort
    }

    private fun mime(p: String): String = when (p.substringAfterLast('.', "").lowercase()) {
        "html", "htm" -> "text/html"
        "js" -> "application/javascript"
        "css" -> "text/css"
        "json" -> "application/json"
        "svg" -> "image/svg+xml"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "woff2" -> "font/woff2"
        else -> "application/octet-stream"
    }
}
