package de.epm.aussendienst.offline

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID

/**
 * Lebenslauf eines Falls auf dem Geraet (die "Warteschlange"):
 *
 *   in_arbeit  -> gedruckt -> abgeschlossen -> (uebertragen, dann geloescht)
 *                    |
 *                    +-> storniert_vor_ort (nur zusammen mit Neuerfassung, wird trotzdem uebertragen)
 *
 *  - gedruckt:      Aktenzeichen ist vergeben und steht auf dem Ticket.
 *  - abgeschlossen: Ticketfoto am Scheibenwischer liegt vor ODER "Fahrer weggefahren".
 *  - Uebertragen und vom Geraet geloescht wird erst, wenn der Server den Fall UND alle
 *    Original-Fotos bestaetigt hat.
 */
class Warteschlange(private val ctx: Context) {

    private val db = OfflineDb.von(ctx)

    object Status {
        const val IN_ARBEIT = "in_arbeit"
        const val GEDRUCKT = "gedruckt"
        const val ABGESCHLOSSEN = "abgeschlossen"
        const val STORNIERT_VOR_ORT = "storniert_vor_ort"
        const val UEBERTRAGEN = "uebertragen"
    }

    /** Gruende, die fuer eine Korrektur vor Ort erlaubt sind. Alles andere laeuft ueber Parkhub. */
    val korrekturGruende = setOf("kennzeichen", "adresse")

    private fun jetzt() = System.currentTimeMillis()

    // ---------------- Faelle ----------------

    fun fallAnlegen(daten: JSONObject, korrekturVon: String? = null): String {
        val id = UUID.randomUUID().toString()
        val t = jetzt()
        db.writableDatabase.insertOrThrow("faelle", null, ContentValues().apply {
            put("id", id)
            put("status", Status.IN_ARBEIT)
            put("daten", daten.toString())
            put("erstellt", t)
            put("geaendert", t)
            if (korrekturVon != null) put("korrektur_von", korrekturVon)
        })
        return id
    }

    fun fall(id: String): JSONObject? =
        db.readableDatabase.rawQuery("SELECT * FROM faelle WHERE id = ?", arrayOf(id)).use { c ->
            if (!c.moveToFirst()) return null
            JSONObject().apply {
                for (i in 0 until c.columnCount) {
                    val name = c.getColumnName(i)
                    when {
                        c.isNull(i) -> put(name, JSONObject.NULL)
                        name == "daten" -> put(name, JSONObject(c.getString(i)))
                        name in setOf("erstellt", "geaendert", "uebertragen_am") -> put(name, c.getLong(i))
                        name == "versuche" -> put(name, c.getInt(i))
                        else -> put(name, c.getString(i))
                    }
                }
            }
        }

    private fun status(id: String): String =
        fall(id)?.getString("status") ?: throw IllegalArgumentException("Fall unbekannt: $id")

    private fun setze(id: String, werte: ContentValues) {
        werte.put("geaendert", jetzt())
        db.writableDatabase.update("faelle", werte, "id = ?", arrayOf(id))
    }

    /** Aenderungen am Fall sind nur erlaubt, solange noch nichts gedruckt ist. */
    fun fallAktualisieren(id: String, daten: JSONObject) {
        check(status(id) == Status.IN_ARBEIT) { "Fall ist bereits gedruckt und kann nicht mehr geaendert werden" }
        setze(id, ContentValues().apply { put("daten", daten.toString()) })
    }

    /**
     * Wird unmittelbar vor dem Druck aufgerufen: vergibt Aktenzeichen und Kassenzeichen (falls noch
     * keins) und setzt den Fall auf "gedruckt". Ein erneuter Aufruf (Nachdruck) liefert dieselben Nummern.
     */
    fun fallDrucken(id: String, maNr: String): Aktenzeichen.Nummer {
        val f = fall(id) ?: throw IllegalArgumentException("Fall unbekannt: $id")
        val vorhanden = f.optString("aktenzeichen", "")
        if (vorhanden.isNotEmpty() && vorhanden != "null") {
            return Aktenzeichen.Nummer(vorhanden, Aktenzeichen.kassenzeichen(vorhanden))
        }
        check(f.getString("status") == Status.IN_ARBEIT) { "Fall hat keinen druckbaren Status" }
        val nr = Aktenzeichen.naechstes(db, maNr)
        setze(id, ContentValues().apply {
            put("aktenzeichen", nr.aktenzeichen); put("kassenzeichen", nr.kassenzeichen); put("status", Status.GEDRUCKT)
        })
        return nr
    }

    /**
     * Abschluss nach dem Druck (Ticketfoto liegt vor) oder ohne Druck, wenn der Fahrer weggefahren ist.
     * Die Pflichtpruefungen (Fotos, Zeitfenster) macht zusaetzlich die Oberflaeche; hier wird nur
     * verhindert, dass ein Fall ohne Ticketfoto bzw. ohne "weggefahren" abgeschlossen wird.
     */
    fun fallAbschliessen(id: String, maNr: String) {
        val f = fall(id) ?: throw IllegalArgumentException("Fall unbekannt: $id")
        val daten = f.getJSONObject("daten")
        val weggefahren = daten.optBoolean("weggefahren", false)
        val arten = fotoArten(id)
        when (f.getString("status")) {
            Status.GEDRUCKT -> check(weggefahren || "ticket" in arten) { "Foto des Tickets am Fahrzeug fehlt" }
            Status.IN_ARBEIT -> {
                check(weggefahren) { "Fall muss erst gedruckt werden" }
                check("leere_stelle" in arten) { "Foto der leeren Stelle fehlt" }
                // Auch ohne Druck braucht der Fall ein Aktenzeichen (Postbearbeitung).
                fallDrucken(id, maNr)
            }
            else -> throw IllegalStateException("Fall ist bereits abgeschlossen")
        }
        setze(id, ContentValues().apply { put("status", Status.ABGESCHLOSSEN) })
    }

    /**
     * Korrektur vor Ort: nur bei falschem Kennzeichen oder falscher Adresse, nur mit Begruendung,
     * und immer zusammen mit einer Neuerfassung. Der alte Fall wird "storniert_vor_ort", mit dem
     * neuen verknuepft und trotzdem uebertragen (keine Nummer verschwindet).
     * Liefert die ID des neuen Falls (Status in_arbeit, Angaben uebernommen, Fotos NICHT uebernommen).
     */
    fun fallKorrigieren(altId: String, grund: String, begruendung: String): String {
        require(grund in korrekturGruende) { "Korrektur vor Ort nur bei falschem Kennzeichen oder falscher Adresse" }
        require(begruendung.trim().length >= 5) { "Bitte eine Begruendung angeben" }
        val alt = fall(altId) ?: throw IllegalArgumentException("Fall unbekannt: $altId")
        check(alt.getString("status") in setOf(Status.GEDRUCKT, Status.ABGESCHLOSSEN)) {
            "Korrigieren geht nur bei gedruckten Faellen"
        }
        val daten = alt.getJSONObject("daten")
        val neueDaten = JSONObject(daten.toString()).apply {
            remove("weggefahren"); remove("weggefahren_grund")
        }
        val db2 = db.writableDatabase
        db2.beginTransaction()
        try {
            val neuId = fallAnlegen(neueDaten, korrekturVon = altId)
            val stornoDaten = JSONObject(daten.toString()).put("storno_vor_ort", JSONObject().apply {
                put("grund", grund); put("begruendung", begruendung.trim()); put("zeit", jetzt()); put("neuer_fall", neuId)
            })
            setze(altId, ContentValues().apply {
                put("status", Status.STORNIERT_VOR_ORT)
                put("daten", stornoDaten.toString())
                put("ersetzt_durch", neuId)
            })
            db2.setTransactionSuccessful()
            return neuId
        } finally {
            db2.endTransaction()
        }
    }

    /** Faelle, die noch auf dem Geraet sind (fuer "Meine Faelle"), neueste zuerst. */
    fun offeneFaelle(): JSONArray {
        val a = JSONArray()
        db.readableDatabase.rawQuery(
            "SELECT id FROM faelle WHERE status != ? ORDER BY erstellt DESC", arrayOf(Status.UEBERTRAGEN)
        ).use { c -> while (c.moveToNext()) fall(c.getString(0))?.let { a.put(it) } }
        return a
    }

    /** Anzahl Faelle, die noch nicht beim Server sind (abgeschlossen oder storniert vor Ort). */
    fun anzahlWartend(): Int =
        db.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM faelle WHERE status IN (?, ?)",
            arrayOf(Status.ABGESCHLOSSEN, Status.STORNIERT_VOR_ORT)
        ).use { if (it.moveToFirst()) it.getInt(0) else 0 } + anzahlFotosOffen()

    /** Fotos, deren Original noch nicht beim Server ist (bei schon uebertragenen Faellen). */
    private fun anzahlFotosOffen(): Int =
        db.readableDatabase.rawQuery(
            "SELECT COUNT(DISTINCT p.fall_id) FROM fotos p JOIN faelle f ON f.id = p.fall_id " +
                "WHERE f.status = ? AND p.original_ok = 0", arrayOf(Status.UEBERTRAGEN)
        ).use { if (it.moveToFirst()) it.getInt(0) else 0 }

    /** IDs der Faelle, die zum Server muessen. */
    fun zuUebertragen(): List<String> {
        val l = mutableListOf<String>()
        db.readableDatabase.rawQuery(
            "SELECT id FROM faelle WHERE status IN (?, ?) ORDER BY erstellt",
            arrayOf(Status.ABGESCHLOSSEN, Status.STORNIERT_VOR_ORT)
        ).use { c -> while (c.moveToNext()) l.add(c.getString(0)) }
        return l
    }

    fun alsUebertragenMarkieren(id: String) =
        setze(id, ContentValues().apply { put("status", Status.UEBERTRAGEN); put("uebertragen_am", jetzt()); putNull("letzter_fehler") })

    fun fehlerVermerken(id: String, fehler: String) {
        db.writableDatabase.execSQL(
            "UPDATE faelle SET versuche = versuche + 1, letzter_fehler = ?, geaendert = ? WHERE id = ?",
            arrayOf<Any>(fehler.take(500), jetzt(), id)
        )
    }

    /** Fall und Fotodateien loeschen, sobald Fall und alle Originale bestaetigt sind. */
    fun aufraeumen() {
        val fertig = mutableListOf<String>()
        db.readableDatabase.rawQuery(
            "SELECT f.id FROM faelle f WHERE f.status = ? AND NOT EXISTS " +
                "(SELECT 1 FROM fotos p WHERE p.fall_id = f.id AND p.original_ok = 0)",
            arrayOf(Status.UEBERTRAGEN)
        ).use { c -> while (c.moveToNext()) fertig.add(c.getString(0)) }
        for (id in fertig) {
            for (foto in fotos(id)) {
                File(foto.getString("datei")).delete()
                File(foto.getString("datei_klein")).delete()
            }
            db.writableDatabase.delete("fotos", "fall_id = ?", arrayOf(id))
            db.writableDatabase.delete("faelle", "id = ?", arrayOf(id))
        }
    }

    // ---------------- Fotos ----------------

    private fun fotoOrdner(): File = File(ctx.filesDir, "fotos").apply { mkdirs() }

    /**
     * Speichert ein Foto zum Fall: Original unveraendert + verkleinerte Fassung fuer Mobilfunk.
     * Pruefsumme (SHA-256) wird sofort beim Speichern gebildet und mit uebertragen (Beweiswert).
     * Art z. B.: kennzeichen, gesamt, schild, ticket, leere_stelle.
     */
    fun fotoSpeichern(fallId: String, art: String, jpeg: ByteArray, lat: Double?, lon: Double?): JSONObject {
        check(fall(fallId) != null) { "Fall unbekannt: $fallId" }
        val id = UUID.randomUUID().toString()
        val original = File(fotoOrdner(), "$id.jpg")
        FileOutputStream(original).use { it.write(jpeg) }
        val klein = File(fotoOrdner(), "${id}_klein.jpg")
        verkleinern(jpeg, klein)
        val sha = MessageDigest.getInstance("SHA-256").digest(jpeg).joinToString("") { "%02x".format(it) }
        db.writableDatabase.insertOrThrow("fotos", null, ContentValues().apply {
            put("id", id); put("fall_id", fallId); put("art", art)
            put("datei", original.absolutePath); put("datei_klein", klein.absolutePath)
            put("sha256", sha); put("aufgenommen", jetzt())
            if (lat != null) put("lat", lat); if (lon != null) put("lon", lon)
        })
        return JSONObject().put("id", id).put("sha256", sha)
    }

    private fun verkleinern(jpeg: ByteArray, ziel: File) {
        val opt = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opt)
        var faktor = 1
        while (maxOf(opt.outWidth, opt.outHeight) / (faktor * 2) >= 1280) faktor *= 2
        val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inSampleSize = faktor })
        if (bmp == null) { FileOutputStream(ziel).use { it.write(jpeg) }; return }
        FileOutputStream(ziel).use { bmp.compress(Bitmap.CompressFormat.JPEG, 70, it) }
        bmp.recycle()
    }

    fun fotos(fallId: String): List<JSONObject> {
        val l = mutableListOf<JSONObject>()
        db.readableDatabase.rawQuery("SELECT * FROM fotos WHERE fall_id = ? ORDER BY aufgenommen", arrayOf(fallId)).use { c ->
            while (c.moveToNext()) {
                l.add(JSONObject().apply {
                    put("id", c.getString(c.getColumnIndexOrThrow("id")))
                    put("fall_id", fallId)
                    put("art", c.getString(c.getColumnIndexOrThrow("art")))
                    put("datei", c.getString(c.getColumnIndexOrThrow("datei")))
                    put("datei_klein", c.getString(c.getColumnIndexOrThrow("datei_klein")))
                    put("sha256", c.getString(c.getColumnIndexOrThrow("sha256")))
                    put("aufgenommen", c.getLong(c.getColumnIndexOrThrow("aufgenommen")))
                    val la = c.getColumnIndexOrThrow("lat"); val lo = c.getColumnIndexOrThrow("lon")
                    put("lat", if (c.isNull(la)) JSONObject.NULL else c.getDouble(la))
                    put("lon", if (c.isNull(lo)) JSONObject.NULL else c.getDouble(lo))
                    put("klein_ok", c.getInt(c.getColumnIndexOrThrow("klein_ok")) == 1)
                    put("original_ok", c.getInt(c.getColumnIndexOrThrow("original_ok")) == 1)
                })
            }
        }
        return l
    }

    private fun fotoArten(fallId: String): Set<String> = fotos(fallId).map { it.getString("art") }.toSet()

    /** Fotos von bereits uebertragenen Faellen, deren Original noch fehlt (fuer den WLAN-Nachschub). */
    fun fotosOhneOriginal(): List<JSONObject> {
        val ids = mutableListOf<String>()
        db.readableDatabase.rawQuery(
            "SELECT DISTINCT p.fall_id FROM fotos p JOIN faelle f ON f.id = p.fall_id WHERE f.status = ? AND p.original_ok = 0",
            arrayOf(Status.UEBERTRAGEN)
        ).use { c -> while (c.moveToNext()) ids.add(c.getString(0)) }
        return ids.flatMap { fotos(it) }.filter { !it.getBoolean("original_ok") }
    }

    fun fotoMarkieren(fotoId: String, original: Boolean) {
        db.writableDatabase.update("fotos", ContentValues().apply {
            put("klein_ok", 1); if (original) put("original_ok", 1)
        }, "id = ?", arrayOf(fotoId))
    }
}
