package de.epm.aussendienst.offline

import android.content.Context
import android.util.Base64
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Baut das Thermo-Ticket (384 px) komplett lokal aus dem Fall und dem Schichtpaket.
 * Damit druckt Parkguard auch ohne Netz. Layout = Portal-Vorlage (assets/ticket/thermo.html).
 *
 * Aus dem Schichtpaket kommen:
 *  - katalog[]: code, text, betrag   (Tatbestandstext und Betrag)
 *  - zahlung{}: kontoinhaber, iban, iban_anzeige, bic, bank, absender, registerinfo, kontakt
 * Das Drucklogo wird bei Schichtbeginn vom Portal geholt und auf dem Geraet gespeichert.
 *
 * Auf dem Ticket steht als Zahlnummer das KASSENZEICHEN (13 Stellen, mit Pruefziffer), damit
 * Parkhub Tippfehler im Verwendungszweck erkennt. Zeuge = Einheit/MA-Kuerzel (Stellen 4-7).
 */
object TicketVorlage {

    fun logoDatei(ctx: Context) = File(ctx.filesDir, "drucklogo.png")

    fun html(ctx: Context, fall: JSONObject, nr: Aktenzeichen.Nummer, paketJson: String?): String {
        val d = fall.getJSONObject("daten")
        val paket = paketJson?.let { JSONObject(it) } ?: JSONObject()
        val zahlung = paket.optJSONObject("zahlung") ?: JSONObject()

        val code = d.optString("tatbestand", "")
        var tbText = ""
        var betrag: Double? = null
        paket.optJSONArray("katalog")?.let { k ->
            for (i in 0 until k.length()) {
                val t = k.getJSONObject(i)
                if (t.optString("code") == code) {
                    tbText = t.optString("text", "")
                    if (!t.isNull("betrag")) betrag = t.optDouble("betrag").takeIf { !it.isNaN() }
                }
            }
        }
        // Betrag am Fall (falls die Oberflaeche ihn gesetzt hat) hat Vorrang
        if (d.has("betrag") && !d.isNull("betrag")) betrag = d.optDouble("betrag").takeIf { !it.isNaN() } ?: betrag

        val kennzeichen = buildString {
            append(esc(d.optString("kennzeichen_anzeige", d.optString("kennzeichen", "")).uppercase(Locale.GERMANY)))
            val land = d.optString("land", "D").ifBlank { "D" }
            append(" (").append(esc(land)).append(")")
            when (d.optString("kennzeichen_art", "normal")) {
                "ausfuhr" -> append("<br>Ausfuhr")
                "kurzzeit" -> append("<br>Kurzzeit")
            }
        }

        val zahlnummer = nr.kassenzeichen
        val ibanRoh = zahlung.txt("iban", "").replace(" ", "")
        val ibanAnzeige = zahlung.txt("iban_anzeige", "").ifBlank { ibanRoh.chunked(4).joinToString(" ") }

        val betragBlock = betrag?.let {
            """<div class="feld gross"><div class="k">Vertragsstrafe</div><div class="v">${"%.2f".format(Locale.GERMANY, it)} &euro;</div></div>"""
        } ?: ""

        // Testgelaende: deutlich als Test kennzeichnen, kein GiroCode
        val test = d.optBoolean("testfall", false)
        val testBanner = if (test) """<div style="border:3px solid #000;padding:6px;margin:4px 0;text-align:center;font-weight:900;font-size:22px">TESTFALL<br><span style="font-size:14px">Nicht gültig – bitte nicht zahlen</span></div>""" else ""

        val giroBlock = if (!test && ibanRoh.isNotEmpty() && betrag != null) {
            val svg = qrSvg(epcNutzlast(zahlung.txt("kontoinhaber", ""), ibanRoh, zahlung.txt("bic", ""), betrag!!, zahlnummer))
            """<hr class="hr"><div class="giro"><div class="txt">Zahlung bequem mit GiroCode:<br>Scannen Sie den Code mit Ihrer Banking-App.</div>$svg<div class="cap">&mdash; Zahlen mit GiroCode &mdash;</div></div>"""
        } else ""

        val logo = logoDatei(ctx).takeIf { it.exists() && it.length() > 0 }?.let {
            val b64 = Base64.encodeToString(it.readBytes(), Base64.NO_WRAP)
            """<img class="logo" src="data:image/png;base64,$b64" alt="">"""
        } ?: ""

        val vorlage = ctx.assets.open("ticket/thermo.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
        val werte = mapOf(
            "LOGO" to logo + testBanner,
            "TATZEIT" to esc(tatzeit(d.optString("tatzeit", ""))),
            "TATORT" to esc(d.optString("tatort", "").ifBlank { "–" }),
            "KENNZEICHEN" to kennzeichen,
            "FAHRZEUG" to esc(d.optString("fahrzeug", "PKW").ifBlank { "PKW" }),
            "TATBESTAND_CODE" to esc(code),
            "TATBESTAND_TEXT" to esc(tbText.ifBlank { "–" }),
            "BETRAG_BLOCK" to betragBlock,
            "ZAHLNUMMER" to esc(zahlnummer),
            "ZEUGE" to esc(if (nr.aktenzeichen.length >= 7) nr.aktenzeichen.substring(3, 7) else "–"),
            "KONTOINHABER" to esc(zahlung.txt("kontoinhaber", "")),
            "IBAN" to esc(ibanAnzeige.ifBlank { "IBAN noch nicht hinterlegt" }),
            "BIC_ZEILE" to zahlung.txt("bic", "").takeIf { it.isNotBlank() }?.let { "BIC ${esc(it)}<br>" }.orEmpty(),
            "BANK" to esc(zahlung.txt("bank", "")),
            "GIRO_BLOCK" to giroBlock,
            "ABSENDER" to esc(zahlung.txt("absender", "")),
            "REGISTERINFO_ZEILE" to zahlung.txt("registerinfo", "").takeIf { it.isNotBlank() }?.let { "${esc(it)}<br>" }.orEmpty(),
            "KONTAKT" to esc(zahlung.txt("kontakt", "")),
        )
        var html = vorlage
        for ((k, v) in werte) html = html.replace("{{$k}}", v)
        return html
    }

    /** "2026-12-06T14:32" bzw. "2026-12-06 14:32:00" -> "06.12.2026 14:32 Uhr" */
    private fun tatzeit(s: String): String {
        val t = s.replace("T", " ").trim()
        if (t.length < 16) return if (t.isBlank()) "–" else t
        return "${t.substring(8, 10)}.${t.substring(5, 7)}.${t.substring(0, 4)} ${t.substring(11, 16)} Uhr"
    }

    /** optString liefert bei JSON-null den Text "null" – hier wird daraus ein leerer Wert. */
    private fun JSONObject.txt(k: String, standard: String = ""): String =
        if (!has(k) || isNull(k)) standard else optString(k, standard).let { if (it == "null") standard else it }

    private fun esc(s: String): String = s
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    /** EPC-QR (GiroCode), Version 002, UTF-8. Verwendungszweck = Kassenzeichen. */
    private fun epcNutzlast(name: String, iban: String, bic: String, betrag: Double, zweck: String): String =
        listOf(
            "BCD", "002", "1", "SCT",
            bic.trim(),
            name.trim().take(70),
            iban,
            "EUR" + String.format(Locale.US, "%.2f", betrag),
            "", "",
            zweck.take(140),
        ).joinToString("\n")

    private fun qrSvg(inhalt: String): String {
        val m = QRCodeWriter().encode(
            inhalt, BarcodeFormat.QR_CODE, 0, 0,
            mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.CHARACTER_SET to "UTF-8", EncodeHintType.MARGIN to 2)
        )
        val sb = StringBuilder()
        sb.append("""<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${m.width} ${m.height}" shape-rendering="crispEdges"><rect width="100%" height="100%" fill="#fff"/><path fill="#000" d="""")
        for (y in 0 until m.height) for (x in 0 until m.width) if (m.get(x, y)) sb.append("M$x ${y}h1v1h-1z")
        sb.append("\"/></svg>")
        return sb.toString()
    }
}
