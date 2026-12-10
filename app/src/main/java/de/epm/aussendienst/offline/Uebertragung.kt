package de.epm.aussendienst.offline

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Server-Adressen.
 *  - Parkhub (EPM-Verwaltung): Schichtpaket, Fall- und Foto-Upload. Adresse wird bei der Einrichtung
 *    im Buero gesetzt (Testserver z. B. Port 8090), damit Test/Live ohne App-Neubau wechselbar sind.
 *  - Portal (Parkflow): Drucklogo.
 */
object Portal {
    const val BASIS = "https://parkflow.parkarea-solutions.de:18443"
    const val HOST = "parkflow.parkarea-solutions.de"

    /** Parkhub-Adresse aus der Einrichtung (ohne / am Ende). */
    fun parkhubBasis(db: OfflineDb): String =
        db.metaLesen("parkhub_url")?.trimEnd('/')?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Parkhub-Adresse nicht eingerichtet")

    // Endpunkte fuer den Offline-Betrieb (liegen in PARKHUB, siehe docs/offline-schnittstelle.md)
    const val PFAD_SCHICHTPAKET = "/api/v1/parkguard/schichtpaket"
    const val PFAD_FALL = "/api/v1/parkguard/fall"
    const val PFAD_FOTO = "/api/v1/parkguard/foto"
    const val PFAD_DRUCKLOGO = "/mobil/drucklogo.png"
    // Live-Buchungspruefung (EasyPark, ParkArea, ...): Parkhub fragt die Anbieter ab, die App nur Parkhub
    const val PFAD_BUCHUNG = "/api/v1/parkguard/buchung"
    // Einrichtung per Einmal-Code (QR oder 6 Ziffern): Code gegen Geraete-Token tauschen
    const val PFAD_KOPPELN = "/api/v1/parkguard/koppeln"

    /** Wie im Rest der App: dem eigenen Portal-Zertifikat vertrauen, aber NUR fuer den eigenen Host. */
    private val eigenerKontext: SSLContext by lazy {
        val tm = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?) {}
            override fun checkServerTrusted(c: Array<out X509Certificate>?, a: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        })
        SSLContext.getInstance("TLS").apply { init(null, tm, SecureRandom()) }
    }

    /** Eigene Server (Portal-Host und eingerichteter Parkhub-Host) mit eigenem Zertifikat zulassen. */
    fun oeffne(basis: String, pfad: String, token: String?): HttpURLConnection {
        val url = URL(basis + pfad)
        val con = url.openConnection() as HttpURLConnection
        val eigenerHost = url.host
        if (con is HttpsURLConnection && (eigenerHost == HOST || basis != BASIS)) {
            con.sslSocketFactory = eigenerKontext.socketFactory
            con.hostnameVerifier = javax.net.ssl.HostnameVerifier { h, _ -> h == eigenerHost }
        }
        con.connectTimeout = 15_000
        con.readTimeout = 60_000
        if (!token.isNullOrBlank()) con.setRequestProperty("Authorization", "Bearer $token")
        con.setRequestProperty("X-Parkguard-Version", "offline-1")
        return con
    }
}

/** Netzzustand des Geraets. */
object Netz {
    fun online(ctx: Context): Boolean = caps(ctx)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true

    /** WLAN (bzw. nicht getaktetes Netz): Originalfotos in voller Groesse erlaubt. */
    fun wlan(ctx: Context): Boolean {
        val c = caps(ctx) ?: return false
        return c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
            c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    private fun caps(ctx: Context): NetworkCapabilities? {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val n = cm.activeNetwork ?: return null
        return cm.getNetworkCapabilities(n)
    }
}

/**
 * Uebertraegt die Warteschlange zum Portal.
 *
 * Reihenfolge:
 *  1. Falldaten (klein, gehen immer zuerst). Jeder Fall hat eine feste ID -> der Server legt ihn
 *     auch bei doppeltem Eingang nur einmal an.
 *  2. Fotos: ueber Mobilfunk verkleinert, im WLAN das Original. Kleine Fotos werden spaeter im WLAN
 *     durch die Originale ersetzt.
 *  3. Aufraeumen: Fall und Dateien werden erst geloescht, wenn Fall und alle Originale bestaetigt sind.
 */
class Uebertragung(private val ctx: Context) {

    private val db = OfflineDb.von(ctx)
    private val ws = Warteschlange(ctx)

    data class Ergebnis(val faelle: Int, val fotos: Int, val fehler: Int)

    @Synchronized
    fun lauf(): Ergebnis {
        if (!Netz.online(ctx)) return Ergebnis(0, 0, 0)
        val token = db.metaLesen("geraete_token")
        val maNr = db.metaLesen("ma_nr")
        val wlan = Netz.wlan(ctx)
        var faelle = 0; var fotos = 0; var fehler = 0

        // 1 + 2: offene Faelle mit ihren Fotos
        for (id in ws.zuUebertragen()) {
            val f = ws.fall(id) ?: continue
            try {
                val antwort = postJson(Portal.PFAD_FALL, token, fallNachricht(f, maNr))
                if (!antwort.optBoolean("ok", false)) throw IllegalStateException(antwort.optString("fehler", "Server lehnt ab"))
                ws.alsUebertragenMarkieren(id)
                faelle++
            } catch (e: Exception) {
                ws.fehlerVermerken(id, e.message ?: e.javaClass.simpleName)
                fehler++
                continue
            }
            for (foto in ws.fotos(id)) {
                if (fotoSenden(foto, token, wlan)) fotos++ else fehler++
            }
        }

        // 2b: im WLAN die Originale nachreichen (Faelle, die ueber Mobilfunk schon raus sind)
        if (wlan) {
            for (foto in ws.fotosOhneOriginal()) {
                if (fotoSenden(foto, token, true)) fotos++ else fehler++
            }
        }

        // 3
        ws.aufraeumen()
        if (fehler == 0) db.metaSchreiben("letzte_uebertragung", System.currentTimeMillis().toString())
        // Stand der laufenden Nummer mitteilen (fuer Geraetewechsel)
        if (maNr != null) Aktenzeichen.letzteNummer(db, maNr)?.let { db.metaSchreiben("gemeldete_nummer", it.toString()) }
        return Ergebnis(faelle, fotos, fehler)
    }

    private fun fallNachricht(f: JSONObject, maNr: String?): JSONObject = JSONObject().apply {
        put("id", f.getString("id"))
        put("aktenzeichen", f.opt("aktenzeichen"))        // 12 Stellen, vom Handy vergeben -> Parkhub uebernimmt
        put("kassenzeichen", f.opt("kassenzeichen"))      // 13 Stellen = Aktenzeichen + Pruefziffer (Modulo 11)
        put("status", f.getString("status"))
        put("ma_nr", maNr ?: JSONObject.NULL)
        put("erstellt", f.getLong("erstellt"))
        put("korrektur_von", f.opt("korrektur_von"))
        put("ersetzt_durch", f.opt("ersetzt_durch"))
        put("offline_erfasst", true)
        val d = f.getJSONObject("daten")
        put("daten", d)
        // Felder in der Form, die Parkhub beim Eingang direkt auswertet (parkguard._payload_zu_daten)
        val tatzeit = d.optString("tatzeit", "")                 // "2026-12-09T09:28"
        put("kennzeichen", d.optString("kennzeichen", "").ifBlank { null } ?: JSONObject.NULL)
        put("land", d.optString("land", "D").ifBlank { "D" })
        put("tattag", tatzeit.take(10).ifBlank { null } ?: JSONObject.NULL)
        put("tatzeit", (if (tatzeit.length >= 16) tatzeit.substring(11, 16) else "").ifBlank { null } ?: JSONObject.NULL)
        put("objektnummer", d.optString("kba", "").ifBlank { null } ?: JSONObject.NULL)
        put("tatbestaende", org.json.JSONArray().apply { d.optString("tatbestand", "").takeIf { it.isNotBlank() }?.let { put(it) } })
        put("kennzeichenart", when (val a = d.optString("kennzeichen_art", "normal")) { "", "normal" -> "standard"; else -> a })
        put("notiz", d.optString("notiz", ""))
        put("tatort", d.optString("tatort", ""))
        put("fahrzeug", d.optString("fahrzeug", ""))
        put("beweismittel", "Foto")
        put("zeugen", maNr ?: JSONObject.NULL)
        d.optJSONObject("standort")?.let { put("standort", it) }
        if (d.has("objekt_wahl")) put("objekt_wahl", d.opt("objekt_wahl"))
        if (d.has("entfernung_m")) put("entfernung_m", d.opt("entfernung_m"))
        if (d.optBoolean("testfall", false)) put("testfall", true)
        put("fotos", org.json.JSONArray().apply {
            for (p in ws.fotos(f.getString("id"))) put(JSONObject().apply {
                put("id", p.getString("id")); put("art", p.getString("art")); put("sha256", p.getString("sha256"))
                put("aufgenommen", p.getLong("aufgenommen")); put("lat", p.opt("lat")); put("lon", p.opt("lon"))
            })
        })
        if (maNr != null) put("letzte_nummer", Aktenzeichen.letzteNummer(db, maNr) ?: JSONObject.NULL)
    }

    /** Ein Foto senden. Im WLAN das Original, sonst (falls noch nicht geschehen) die kleine Fassung. */
    private fun fotoSenden(foto: JSONObject, token: String?, wlan: Boolean): Boolean {
        if (foto.getBoolean("original_ok")) return true
        if (!wlan && foto.getBoolean("klein_ok")) return true   // klein ist schon da, Original folgt im WLAN
        val original = wlan
        val datei = File(foto.getString(if (original) "datei" else "datei_klein"))
        if (!datei.exists()) return false
        return try {
            val con = Portal.oeffne(Portal.parkhubBasis(db), Portal.PFAD_FOTO, token)
            con.requestMethod = "POST"
            con.doOutput = true
            con.setRequestProperty("Content-Type", "image/jpeg")
            con.setRequestProperty("X-Foto-Id", foto.getString("id"))
            con.setRequestProperty("X-Fall-Id", foto.getString("fall_id"))
            con.setRequestProperty("X-Foto-Art", foto.getString("art"))
            con.setRequestProperty("X-Foto-Sha256", foto.getString("sha256"))   // immer die Pruefsumme des ORIGINALS
            con.setRequestProperty("X-Foto-Stufe", if (original) "original" else "klein")
            con.setFixedLengthStreamingMode(datei.length())
            con.outputStream.use { out -> datei.inputStream().use { it.copyTo(out) } }
            val ok = con.responseCode in 200..299 && JSONObject(con.inputStream.bufferedReader().readText()).optBoolean("ok", false)
            con.disconnect()
            if (ok) ws.fotoMarkieren(foto.getString("id"), original)
            ok
        } catch (e: Exception) {
            false
        }
    }

    private fun postJson(pfad: String, token: String?, body: JSONObject): JSONObject {
        val con = Portal.oeffne(Portal.parkhubBasis(db), pfad, token)
        con.requestMethod = "POST"
        con.doOutput = true
        con.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        con.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        val code = con.responseCode
        val text = (if (code in 200..299) con.inputStream else con.errorStream)?.bufferedReader()?.readText() ?: ""
        con.disconnect()
        if (code !in 200..299) throw IllegalStateException("HTTP $code ${text.take(200)}")
        return if (text.isBlank()) JSONObject() else JSONObject(text)
    }

    /**
     * Schichtpaket vom Server holen (bei Schichtbeginn im WLAN). Uebernimmt MA-Nummer und den
     * Aktenzeichen-Stand des Servers. Liefert das Paket als JSON-Text.
     */
    /**
     * Schichtpaket holen. [zweck] sagt Parkhub, warum: "schichtbeginn" (nur dann zaehlt es als
     * Schichtbeginn mit Zeitstempel), "einrichtung" (direkt nach dem Koppeln) oder "aktualisieren"
     * (frische Daten waehrend der Schicht). Nur "schichtbeginn" darf eine Schicht erzeugen.
     */
    fun schichtpaketHolen(zweck: String): String {
        val token = db.metaLesen("geraete_token")
        // modus (fest/springer) legt das Buero je MA in Parkhub fest; die App schickt nur den
        // zuletzt bekannten Wert mit, falls Parkhub ihn erwartet.
        val modus = db.metaLesen("modus")?.let { "&modus=$it" } ?: ""
        val con = Portal.oeffne(Portal.parkhubBasis(db), Portal.PFAD_SCHICHTPAKET + "?zweck=" + zweck + modus, token)
        con.requestMethod = "GET"
        val code = con.responseCode
        val text = (if (code in 200..299) con.inputStream else con.errorStream)?.bufferedReader()?.readText() ?: ""
        con.disconnect()
        if (code !in 200..299) throw IllegalStateException("HTTP $code ${text.take(200)}")
        SchichtpaketSpeicher(ctx).speichern(text)
        drucklogoHolen(token)
        return text
    }

    /**
     * Live-Abfrage bei Parkhub: hat dieses Kennzeichen zur Tatzeit eine gueltige Buchung
     * (EasyPark, ParkArea, ...)? Nur mit Netz, kurze Wartezeit, damit die Erfassung nicht haengt.
     * Antwort von Parkhub z. B. {"gueltig":true,"anbieter":"parkarea","bis":"2026-12-08T06:00"}.
     */
    fun buchungAbfragen(kennzeichen: String, kba: String, zeit: String): String {
        val token = db.metaLesen("geraete_token")
        fun q(v: String) = java.net.URLEncoder.encode(v, "UTF-8")
        val con = Portal.oeffne(Portal.parkhubBasis(db),
            Portal.PFAD_BUCHUNG + "?kennzeichen=" + q(kennzeichen) + "&kba=" + q(kba) + "&zeit=" + q(zeit), token)
        con.connectTimeout = 4_000
        con.readTimeout = 6_000
        con.requestMethod = "GET"
        val code = con.responseCode
        val text = (if (code in 200..299) con.inputStream else con.errorStream)?.bufferedReader()?.readText() ?: ""
        con.disconnect()
        if (code !in 200..299) throw IllegalStateException("HTTP $code")
        return if (text.isBlank()) "{}" else text
    }

    /**
     * Einrichtung per Einmal-Code: tauscht den Code (aus QR-Code oder 6 Ziffern) bei Parkhub gegen den
     * Geraete-Token. Ohne Token-Header. Antwort z. B. {"token":"...","ma_nr":"1529","bezeichnung":"..."}.
     */
    fun koppeln(server: String, code: String): JSONObject {
        val body = JSONObject()
            .put("code", code)
            .put("modell", android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL)
            .put("android", android.os.Build.VERSION.RELEASE)
            .toString().toByteArray(Charsets.UTF_8)
        val con = Portal.oeffne(server.trimEnd('/'), Portal.PFAD_KOPPELN, null)
        con.connectTimeout = 10_000
        con.readTimeout = 15_000
        con.requestMethod = "POST"
        con.doOutput = true
        con.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        con.outputStream.use { it.write(body) }
        val code2 = con.responseCode
        val text = (if (code2 in 200..299) con.inputStream else con.errorStream)?.bufferedReader()?.readText() ?: ""
        con.disconnect()
        val antwort = try { JSONObject(text) } catch (_: Exception) { JSONObject() }
        if (code2 !in 200..299) {
            throw IllegalStateException(antwort.optString("fehler").ifBlank {
                when (code2) { 404 -> "Code unbekannt"; 410 -> "Code abgelaufen oder schon benutzt"; 429 -> "Zu viele Versuche – bitte kurz warten"; else -> "HTTP $code2" }
            })
        }
        return antwort
    }

    /** Drucklogo einmal pro Schicht holen und fuer den Offline-Druck speichern (Fehler sind egal). */
    private fun drucklogoHolen(token: String?) {
        try {
            val con = Portal.oeffne(Portal.BASIS, Portal.PFAD_DRUCKLOGO, token)
            if (con.responseCode in 200..299) {
                val bytes = con.inputStream.use { it.readBytes() }
                if (bytes.size > 100) TicketVorlage.logoDatei(ctx).writeBytes(bytes)
            }
            con.disconnect()
        } catch (_: Exception) { /* altes Logo bleibt, Ticket geht notfalls ohne Logo */ }
    }
}

/** Ablage und Auswertung des Schichtpakets. */
class SchichtpaketSpeicher(ctx: Context) {
    private val db = OfflineDb.von(ctx)

    fun speichern(json: String) {
        val p = JSONObject(json)
        val jetzt = System.currentTimeMillis()
        db.paketSchreiben("schichtpaket", json, jetzt)
        val maNr = p.optString("ma_nr", "")
        if (maNr.isNotEmpty()) db.metaSchreiben("ma_nr", maNr)
        p.optString("modus", "").takeIf { it == "fest" || it == "springer" }?.let { db.metaSchreiben("modus", it) }
        p.optJSONObject("aktenzeichen")?.let { az ->
            val jahr2 = az.optInt("jahr", Aktenzeichen.aktuellesJahr2()) % 100
            az.optString("quelle", "").takeIf { it.length == 1 }?.let { db.metaSchreiben("az_quelle", it) }
            val letzte = if (az.isNull("letzte_nummer")) null else az.optInt("letzte_nummer")
            if (maNr.isNotEmpty()) Aktenzeichen.serverStandUebernehmen(db, maNr, jahr2, letzte)
        }
        db.metaSchreiben("letzter_abgleich", jetzt.toString())
    }

    fun lesen(): String? = db.paketLesen("schichtpaket")
}
