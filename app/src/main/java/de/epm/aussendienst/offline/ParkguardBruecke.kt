package de.epm.aussendienst.offline

import android.content.Context
import android.util.Base64
import android.webkit.JavascriptInterface
import org.json.JSONObject
import kotlin.concurrent.thread

/**
 * Schnittstelle fuer die Erfassungsseiten: window.Parkguard.*
 *
 * Alle Methoden liefern JSON-Text: {"ok":true, ...} oder {"ok":false,"fehler":"..."}.
 * Die Seiten arbeiten damit komplett gegen den lokalen Speicher; ob Netz da ist, spielt
 * fuer die Erfassung keine Rolle.
 */
class ParkguardBruecke(
    private val ctx: Context,
    private val nachJs: (String) -> Unit,
    private val druckeHtml: (String) -> Unit,
) {

    private val db = OfflineDb.von(ctx)
    private val ws = Warteschlange(ctx)
    private val paket = SchichtpaketSpeicher(ctx)

    /** Neue Erfassungen sind nur erlaubt, wenn der letzte Abgleich hoechstens 24 Stunden her ist. */
    private val OFFLINE_GRENZE_MS = 24L * 60 * 60 * 1000

    private inline fun sicher(block: () -> JSONObject): String = try {
        block().put("ok", true).toString()
    } catch (e: Exception) {
        JSONObject().put("ok", false).put("fehler", e.message ?: e.javaClass.simpleName).toString()
    }

    private fun maNr(): String = db.metaLesen("ma_nr") ?: throw IllegalStateException("Kein Schichtpaket geladen (MA-Nummer fehlt)")

    private fun erfassungErlaubt(): Boolean {
        val letzter = db.metaLesen("letzter_abgleich")?.toLongOrNull() ?: return false
        return System.currentTimeMillis() - letzter <= OFFLINE_GRENZE_MS
    }

    // ---------------- Einrichtung & Schicht ----------------

    /**
     * Einmalig im Buero: Geraete-Schluessel und Parkhub-Adresse hinterlegen
     * (z. B. Testserver "http://<server>:8090"). Beides steht NIE im Quellcode.
     */
    @JavascriptInterface
    fun geraetEinrichten(token: String, parkhubUrl: String): String = sicher {
        require(token.length >= 16) { "Geraete-Schluessel ungueltig" }
        require(parkhubUrl.startsWith("http://") || parkhubUrl.startsWith("https://")) { "Parkhub-Adresse ungueltig" }
        db.metaSchreiben("geraete_token", token)
        db.metaSchreiben("parkhub_url", parkhubUrl.trim().trimEnd('/'))
        JSONObject()
    }

    /**
     * Einrichtung per Einmal-Code (aus dem QR-Code in Parkhub oder 6 Ziffern abgetippt).
     * Die App tauscht den Code bei Parkhub gegen den Geraete-Token und speichert ihn – der Token
     * gelangt nie in die Seite. Ergebnis asynchron an window.parkguardGekoppelt(json):
     * {"ok":true,"ma_nr":"1529","bezeichnung":"..."} oder {"ok":false,"fehler":"..."}.
     */
    @JavascriptInterface
    fun geraetKoppeln(server: String, code: String) {
        thread {
            val antwort = sicher {
                val s = server.trim().trimEnd('/')
                require(s.startsWith("http://") || s.startsWith("https://")) { "Parkhub-Adresse ungueltig" }
                val c = code.filter { it.isLetterOrDigit() }
                require(c.length >= 6) { "Code zu kurz" }
                check(Netz.online(ctx)) { "Kein Netz – zum Koppeln wird Verbindung zu Parkhub gebraucht" }
                val r = Uebertragung(ctx).koppeln(s, c)
                val token = r.optString("token")
                require(token.length >= 16) { "Parkhub hat keinen gueltigen Schluessel geliefert" }
                db.metaSchreiben("geraete_token", token)
                db.metaSchreiben("parkhub_url", s)
                r.optString("ma_nr").takeIf { it.isNotBlank() }?.let { db.metaSchreiben("ma_nr", it) }
                // Gleich die Daten holen, damit das Geraet sofort erfassen kann – ausdruecklich
                // OHNE Schichtbeginn (kein Schicht-/Zeitstempel). Scheitert das, bleibt die Kopplung gueltig.
                val paketGeladen = try { Uebertragung(ctx).schichtpaketHolen("einrichtung"); true } catch (_: Exception) { false }
                JSONObject().put("ma_nr", r.optString("ma_nr")).put("bezeichnung", r.optString("bezeichnung"))
                    .put("paket_geladen", paketGeladen)
            }
            nachJs("if(window.parkguardGekoppelt){window.parkguardGekoppelt(${JSONObject.quote(antwort)});}")
        }
    }

    @JavascriptInterface
    fun eingerichtet(): Boolean =
        !db.metaLesen("geraete_token").isNullOrBlank() && !db.metaLesen("parkhub_url").isNullOrBlank()

    /** Schichtbeginn (im WLAN): Paket holen. Ergebnis kommt asynchron an window.parkguardSchichtpaket(json). */
    @JavascriptInterface
    fun schichtBeginnen() {
        thread {
            val antwort = sicher {
                // Mit Netz: Offenes uebertragen und frisches Paket holen.
                // Ohne Netz (MA hat zu Hause Daten geladen, beginnt am Platz): Schicht startet mit dem
                // gespeicherten Paket, solange es noch offline-bereit ist (24 h).
                var offline = false
                try {
                    Uebertragung(ctx).lauf()
                    JSONObject(Uebertragung(ctx).schichtpaketHolen("schichtbeginn"))
                } catch (e: Exception) {
                    if (paket.lesen() == null || !erfassungErlaubt())
                        throw IllegalStateException("Kein Netz und keine aktuellen Daten auf dem Gerät – bitte einmal mit Netz „Daten laden“")
                    offline = true
                }
                if (db.metaLesen("schicht_aktiv") != "1") {
                    db.metaSchreiben("schicht_start", System.currentTimeMillis().toString())
                    db.metaSchreiben("schicht_start_offline", if (offline) "1" else "0")
                }
                db.metaSchreiben("schicht_aktiv", "1")
                JSONObject().put("ma_nr", maNr()).put("offline", offline)
            }
            nachJs("if(window.parkguardSchichtpaket){window.parkguardSchichtpaket(${JSONObject.quote(antwort)});}")
        }
    }

    /**
     * Nur das Schichtpaket neu holen (z. B. frische Whitelist), ohne die Schicht neu zu starten.
     * Ergebnis wie bei schichtBeginnen an window.parkguardSchichtpaket(json).
     */
    @JavascriptInterface
    fun paketAktualisieren() {
        thread {
            val antwort = sicher {
                JSONObject(Uebertragung(ctx).schichtpaketHolen("aktualisieren"))
                JSONObject().put("ma_nr", maNr()).put("nur_paket", true)
            }
            nachJs("if(window.parkguardSchichtpaket){window.parkguardSchichtpaket(${JSONObject.quote(antwort)});}")
        }
    }

    /** Schichtende geht IMMER, auch auf dem Platz und mit offenen Faellen. */
    @JavascriptInterface
    fun schichtBeenden(): String = sicher {
        db.metaSchreiben("schicht_aktiv", "0")
        db.metaSchreiben("schicht_ende", System.currentTimeMillis().toString())
        Hintergrund.jetztUebertragen(ctx)
        JSONObject().put("wartend", ws.anzahlWartend())
    }

    @JavascriptInterface
    fun schichtpaket(): String = sicher {
        JSONObject().put("paket", paket.lesen()?.let { JSONObject(it) } ?: JSONObject.NULL)
    }

    // ---------------- Faelle ----------------

    @JavascriptInterface
    fun fallAnlegen(datenJson: String): String = sicher {
        check(erfassungErlaubt()) { "Seit über 24 Stunden kein Abgleich – bitte einmal ins WLAN" }
        JSONObject().put("id", ws.fallAnlegen(JSONObject(datenJson)))
    }

    @JavascriptInterface
    fun fallAktualisieren(id: String, datenJson: String): String = sicher {
        ws.fallAktualisieren(id, JSONObject(datenJson)); JSONObject()
    }

    @JavascriptInterface
    fun fall(id: String): String = sicher {
        JSONObject().put("fall", ws.fall(id) ?: JSONObject.NULL).put("fotos", org.json.JSONArray(ws.fotos(id).map {
            JSONObject(it.toString()).apply { remove("datei"); remove("datei_klein") }
        }))
    }

    /** Vor dem Druck: vergibt Aktenzeichen + Kassenzeichen (mit Pruefziffer). Nachdruck liefert dieselben. */
    @JavascriptInterface
    fun fallDrucken(id: String): String = sicher {
        val nr = ws.fallDrucken(id, maNr())
        JSONObject().put("aktenzeichen", nr.aktenzeichen).put("kassenzeichen", nr.kassenzeichen)
    }

    /**
     * Ticket drucken, komplett offline: vergibt (falls noch nicht geschehen) Aktenzeichen und
     * Kassenzeichen, fuellt die lokale Thermo-Vorlage und druckt sie per Bluetooth.
     * Rueckmeldung wie bisher ueber window.parkflowDruckFertig(ok, text). Nachdruck = gleiche Nummern.
     */
    @JavascriptInterface
    fun ticketDrucken(id: String): String = sicher {
        val nr = ws.fallDrucken(id, maNr())
        val fall = ws.fall(id) ?: throw IllegalArgumentException("Fall unbekannt: $id")
        druckeHtml(TicketVorlage.html(ctx, fall, nr, paket.lesen()))
        JSONObject().put("aktenzeichen", nr.aktenzeichen).put("kassenzeichen", nr.kassenzeichen)
    }

    @JavascriptInterface
    fun fallAbschliessen(id: String): String = sicher {
        ws.fallAbschliessen(id, maNr())
        Hintergrund.jetztUebertragen(ctx)
        JSONObject().put("wartend", ws.anzahlWartend())
    }

    /** Korrektur vor Ort: grund = "kennzeichen" | "adresse", Begruendung Pflicht. Liefert die ID des neuen Falls. */
    @JavascriptInterface
    fun fallKorrigieren(id: String, grund: String, begruendung: String): String = sicher {
        JSONObject().put("neuer_fall", ws.fallKorrigieren(id, grund, begruendung))
    }

    @JavascriptInterface
    fun meineFaelle(): String = sicher { JSONObject().put("faelle", ws.offeneFaelle()) }

    /** Komplette Historie auf dem Geraet (inkl. bereits uebertragener Faelle, 60 Tage). */
    @JavascriptInterface
    fun verlauf(): String = sicher { JSONObject().put("faelle", ws.verlauf()) }

    /** Noch nicht gedruckten Fall verwerfen (kein Aktenzeichen vergeben). */
    @JavascriptInterface
    fun fallVerwerfen(id: String): String = sicher { ws.fallVerwerfen(id); JSONObject() }

    /**
     * "Fahrer weggefahren" markieren. grund = waehrend_erfassung | waehrend_druck | ticket_nicht_angenommen.
     * Danach Foto "leere_stelle" aufnehmen und fallAbschliessen(id) aufrufen.
     */
    @JavascriptInterface
    fun fallWeggefahren(id: String, grund: String): String = sicher { ws.fallWeggefahren(id, grund) }

    // ---------------- Fotos ----------------

    /** Foto als Base64-JPEG. art: kennzeichen | gesamt | schild | ticket | leere_stelle */
    @JavascriptInterface
    fun fotoSpeichern(fallId: String, art: String, base64Jpeg: String, lat: Double, lon: Double): String = sicher {
        val roh = Base64.decode(base64Jpeg.substringAfter(","), Base64.DEFAULT)
        ws.fotoSpeichern(fallId, art, roh, lat.takeIf { !it.isNaN() }, lon.takeIf { !it.isNaN() })
    }

    /**
     * Live-Buchungspruefung ueber Parkhub (nur mit Netz). Ergebnis asynchron an
     * window.parkguardBuchung(json): {"ok":true,"gueltig":..,"anbieter":..,"bis":..,"kennzeichen":..}
     * oder {"ok":false,"fehler":..}. Offline prueft die Seite gegen paket.buchungen.
     */
    @JavascriptInterface
    fun buchungPruefen(kennzeichen: String, kba: String, zeit: String) {
        thread {
            val antwort = sicher {
                check(Netz.online(ctx)) { "offline" }
                JSONObject(Uebertragung(ctx).buchungAbfragen(kennzeichen, kba, zeit)).put("kennzeichen", kennzeichen)
            }
            nachJs("if(window.parkguardBuchung){window.parkguardBuchung(${JSONObject.quote(antwort)});}")
        }
    }

    /** Vorschau (kleine Fassung) eines gespeicherten Fotos als data-URL. */
    @JavascriptInterface
    fun fotoVorschau(fallId: String, fotoId: String): String = sicher {
        val datei = ws.fotoKleinDatei(fallId, fotoId) ?: throw IllegalArgumentException("Foto nicht gefunden")
        JSONObject().put("url", "data:image/jpeg;base64," + Base64.encodeToString(datei.readBytes(), Base64.NO_WRAP))
    }

    // ---------------- Status ----------------

    @JavascriptInterface
    fun status(): String = sicher {
        JSONObject()
            .put("online", Netz.online(ctx))
            .put("wlan", Netz.wlan(ctx))
            .put("wartend", ws.anzahlWartend())
            .put("letzter_abgleich", db.metaLesen("letzter_abgleich")?.toLongOrNull() ?: JSONObject.NULL)
            .put("letzte_uebertragung", db.metaLesen("letzte_uebertragung")?.toLongOrNull() ?: JSONObject.NULL)
            .put("erfassung_erlaubt", erfassungErlaubt())
            .put("schicht_aktiv", db.metaLesen("schicht_aktiv") == "1")
            .put("schicht_start", db.metaLesen("schicht_start")?.toLongOrNull() ?: JSONObject.NULL)
            .put("ma_nr", db.metaLesen("ma_nr") ?: JSONObject.NULL)
            .put("eingerichtet", eingerichtet())
            .put("paket_da", paket.lesen() != null)
    }

    @JavascriptInterface
    fun jetztUebertragen(): String = sicher { Hintergrund.jetztUebertragen(ctx); JSONObject() }

    /** Pruefziffer-Kontrolle fuer Eingaben auf dem Geraet (13-stelliges Kassenzeichen). */
    @JavascriptInterface
    fun kassenzeichenGueltig(kz: String): Boolean = Aktenzeichen.kassenzeichenGueltig(kz)
}
