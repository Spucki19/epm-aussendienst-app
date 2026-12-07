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
            Status.GEDRUCKT -> {
                check(weggefahren || "ticket" in arten) { "Foto des Tickets am Fahrzeug fehlt" }
                if (weggefahren) check("leere_stelle" in arten) { "Foto der leeren Stelle fehlt" }
            }
            Status.IN_ARBEIT -> {
                check(weggefahren) { "Fall muss erst gedruckt werden" }
                check("kennzeichen" in arten && "gesamt" in arten) { "Kennzeichen- und Gesamtfoto fehlen" }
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

    /** Gruende fuer "Fahrer weggefahren" (wie im Konzept festgelegt). */
    val weggefahrenGruende = setOf("waehrend_erfassung", "waehrend_druck", "ticket_nicht_angenommen")

    /**
     * "Fahrer weggefahren": geht vor dem Druck (in_arbeit) und nach dem Druck (gedruckt).
     * Voraussetzung: Kennzeichen- und Gesamtfoto liegen vor. Das Zeitfenster (5 Minuten seit dem
     * letzten Fahrzeugfoto) sperrt nicht, sondern wird am Fall vermerkt; Parkhub gibt dann einen Hinweis.
     * Das Foto der leeren Stelle wird danach aufgenommen und vor dem Abschluss geprueft.
     */
    fun fallWeggefahren(id: String, grund: String): JSONObject {
        require(grund in weggefahrenGruende) { "Bitte einen Grund waehlen" }
        val f = fall(id) ?: throw IllegalArgumentException("Fall unbekannt: $id")
        check(f.getString("status") in setOf(Status.IN_ARBEIT, Status.GEDRUCKT)) { "Fall ist bereits abgeschlossen" }
        val fotos = fotos(id)
        val fahrzeug = fotos.filter { it.getString("art") == "kennzeichen" || it.getString("art") == "gesamt" }
        check(fahrzeug.any { it.getString("art") == "kennzeichen" } && fahrzeug.any { it.getString("art") == "gesamt" }) {
            "Erst Kennzeichen- und Gesamtfoto aufnehmen"
        }
        val letztesFoto = fahrzeug.maxOf { it.getLong("aufgenommen") }
        val t = jetzt()
        val minuten = (t - letztesFoto) / 60000.0
        val daten = f.getJSONObject("daten")
            .put("weggefahren", true)
            .put("weggefahren_grund", grund)
            .put("weggefahren_zeit", t)
            .put("weggefahren_minuten", Math.round(minuten * 10) / 10.0)
            .put("weggefahren_im_zeitfenster", minuten <= 5.0)
        setze(id, ContentValues().apply { put("daten", daten.toString()) })
        return JSONObject().put("im_zeitfenster", minuten <= 5.0).put("minuten", Math.round(minuten * 10) / 10.0)
    }

    /**
     * Noch nicht gedruckten Fall verwerfen (es gibt noch kein Aktenzeichen, also auch kein Ticket).
     * Nicht erlaubt fuer die Neuerfassung aus einer Korrektur vor Ort, sonst haengt der Storno in der Luft.
     */
    fun fallVerwerfen(id: String) {
        val f = fall(id) ?: throw IllegalArgumentException("Fall unbekannt: $id")
        check(f.getString("status") == Status.IN_ARBEIT && f.isNull("aktenzeichen")) {
            "Gedruckte Faelle koennen nicht verworfen werden – bitte \"Korrigieren\" nutzen"
        }
        check(f.isNull("korrektur_von")) { "Die Neuerfassung zu einer Korrektur muss abgeschlossen werden" }
        for (foto in fotos(id)) {
            File(foto.getString("datei")).delete()
            File(foto.getString("datei_klein")).delete()
        }
        db.writableDatabase.delete("fotos", "fall_id = ?", arrayOf(id))
        db.writableDatabase.delete("faelle", "id = ?", arrayOf(id))
    }

    /** Pfad der kleinen Fassung eines Fotos (fuer die Vorschau in der Oberflaeche). */
    fun fotoKleinDatei(fallId: String, fotoId: String): File? =
        fotos(fallId).firstOrNull { it.getString("id") == fotoId }?.let { File(it.getString("datei_klein")) }?.takeIf { it.exists() }

    /**
     * Verlauf fuer die Ansicht: alle Faelle auf dem Geraet plus die Kurzinfo der bereits
     * uebertragenen und geloeschten (60 Tage). Neueste zuerst.
     */
    fun verlauf(): JSONArray {
        val liste = mutableListOf<JSONObject>()
        db.readableDatabase.rawQuery("SELECT id FROM faelle", null).use { c ->
            while (c.moveToNext()) fall(c.getString(0))?.let { liste.add(it) }
        }
        val bekannt = liste.map { it.getString("id") }.toSet()
        db.readableDatabase.rawQuery("SELECT * FROM verlauf", null).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(c.getColumnIndexOrThrow("id"))
                if (id in bekannt) continue
                liste.add(JSONObject().apply {
                    put("id", id)
                    for (n in listOf("aktenzeichen", "kassenzeichen", "korrektur_von", "ersetzt_durch")) {
                        val i = c.getColumnIndexOrThrow(n); put(n, if (c.isNull(i)) JSONObject.NULL else c.getString(i))
                    }
                    put("status", Status.UEBERTRAGEN)
                    put("ursprung_status", c.getString(c.getColumnIndexOrThrow("status")))
                    put("daten", JSONObject(c.getString(c.getColumnIndexOrThrow("daten"))))
                    put("erstellt", c.getLong(c.getColumnIndexOrThrow("erstellt")))
                    val u = c.getColumnIndexOrThrow("uebertragen_am"); put("uebertragen_am", if (c.isNull(u)) JSONObject.NULL else c.getLong(u))
                    put("geloescht", true)
                })
            }
        }
        liste.sortByDescending { it.getLong("erstellt") }
        return JSONArray(liste)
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
        val grenze = jetzt() - 60L * 24 * 60 * 60 * 1000
        db.writableDatabase.delete("verlauf", "erstellt < ?", arrayOf(grenze.toString()))
        for (id in fertig) {
            fall(id)?.let { f ->
                // Nur was die Ansicht braucht, keine Fotos.
                val d = f.getJSONObject("daten")
                val kurz = JSONObject()
                for (k in listOf("kba", "objekt_name", "kennzeichen", "kennzeichen_anzeige", "land", "tatbestand",
                                 "tatbestand_text", "betrag", "tatzeit", "tatort", "weggefahren", "storno_vor_ort")) {
                    if (d.has(k)) kurz.put(k, d.get(k))
                }
                db.writableDatabase.insertWithOnConflict("verlauf", null, ContentValues().apply {
                    put("id", id); put("aktenzeichen", f.optString("aktenzeichen").takeIf { it.isNotEmpty() && it != "null" })
                    put("kassenzeichen", f.optString("kassenzeichen").takeIf { it.isNotEmpty() && it != "null" })
                    put("status", if (d.has("storno_vor_ort")) Status.STORNIERT_VOR_ORT else Status.ABGESCHLOSSEN)
                    put("daten", kurz.toString()); put("erstellt", f.getLong("erstellt"))
                    if (!f.isNull("uebertragen_am")) put("uebertragen_am", f.getLong("uebertragen_am"))
                    f.optString("korrektur_von").takeIf { it.isNotEmpty() && it != "null" }?.let { put("korrektur_von", it) }
                    f.optString("ersetzt_durch").takeIf { it.isNotEmpty() && it != "null" }?.let { put("ersetzt_durch", it) }
                }, android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE)
            }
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
