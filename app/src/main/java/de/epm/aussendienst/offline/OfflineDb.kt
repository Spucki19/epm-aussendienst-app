package de.epm.aussendienst.offline

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Lokaler Speicher von Parkguard fuer den Offline-Betrieb.
 *
 * Tabellen:
 *  - meta   : einfache Schluessel/Wert-Paare (Geraete-Token, MA-Nummer, letzter Abgleich, Zaehlerstaende)
 *  - paket  : das Schichtpaket vom Server (Objekte, Katalog, Whitelist, Historie) als JSON
 *  - faelle : jeder erfasste Fall mit Status (Warteschlange)
 *  - fotos  : Fotos je Fall, mit Pruefsumme und Uebertragungsstand (klein / Original)
 *  - verlauf: schlanke Kurzinfo bereits uebertragener Faelle (fuer die Ansicht "Verlauf", 60 Tage)
 *
 * Jeder Arbeitsschritt wird sofort gespeichert. Stuerzt die App ab oder ist der Akku leer,
 * geht nichts verloren.
 */
class OfflineDb private constructor(ctx: Context) :
    SQLiteOpenHelper(ctx.applicationContext, "parkguard_offline.db", null, 2) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE meta (schluessel TEXT PRIMARY KEY, wert TEXT)")
        db.execSQL("CREATE TABLE paket (schluessel TEXT PRIMARY KEY, json TEXT NOT NULL, stand INTEGER NOT NULL)")
        db.execSQL(
            """
            CREATE TABLE faelle (
                id TEXT PRIMARY KEY,
                aktenzeichen TEXT UNIQUE,
                kassenzeichen TEXT,
                status TEXT NOT NULL,
                daten TEXT NOT NULL,
                erstellt INTEGER NOT NULL,
                geaendert INTEGER NOT NULL,
                uebertragen_am INTEGER,
                versuche INTEGER NOT NULL DEFAULT 0,
                letzter_fehler TEXT,
                korrektur_von TEXT,
                ersetzt_durch TEXT
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX faelle_status ON faelle(status)")
        db.execSQL(
            """
            CREATE TABLE fotos (
                id TEXT PRIMARY KEY,
                fall_id TEXT NOT NULL,
                art TEXT NOT NULL,
                datei TEXT NOT NULL,
                datei_klein TEXT NOT NULL,
                sha256 TEXT NOT NULL,
                aufgenommen INTEGER NOT NULL,
                lat REAL,
                lon REAL,
                klein_ok INTEGER NOT NULL DEFAULT 0,
                original_ok INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX fotos_fall ON fotos(fall_id)")
        verlaufAnlegen(db)
    }

    private fun verlaufAnlegen(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS verlauf (
                id TEXT PRIMARY KEY,
                aktenzeichen TEXT,
                kassenzeichen TEXT,
                status TEXT NOT NULL,
                daten TEXT NOT NULL,
                erstellt INTEGER NOT NULL,
                uebertragen_am INTEGER,
                korrektur_von TEXT,
                ersetzt_durch TEXT
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, alt: Int, neu: Int) {
        // Spaetere Schema-Aenderungen hier schrittweise nachziehen (nie Daten verwerfen).
        if (alt < 2) verlaufAnlegen(db)
    }

    // ---------- meta ----------

    fun metaLesen(schluessel: String): String? =
        readableDatabase.rawQuery("SELECT wert FROM meta WHERE schluessel = ?", arrayOf(schluessel)).use {
            if (it.moveToFirst()) it.getString(0) else null
        }

    fun metaSchreiben(schluessel: String, wert: String?) {
        val db = writableDatabase
        if (wert == null) {
            db.delete("meta", "schluessel = ?", arrayOf(schluessel))
        } else {
            db.insertWithOnConflict("meta", null, ContentValues().apply {
                put("schluessel", schluessel); put("wert", wert)
            }, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    // ---------- paket ----------

    fun paketSchreiben(schluessel: String, json: String, stand: Long) {
        writableDatabase.insertWithOnConflict("paket", null, ContentValues().apply {
            put("schluessel", schluessel); put("json", json); put("stand", stand)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun paketLesen(schluessel: String): String? =
        readableDatabase.rawQuery("SELECT json FROM paket WHERE schluessel = ?", arrayOf(schluessel)).use {
            if (it.moveToFirst()) it.getString(0) else null
        }

    companion object {
        @Volatile private var instanz: OfflineDb? = null
        fun von(ctx: Context): OfflineDb =
            instanz ?: synchronized(this) { instanz ?: OfflineDb(ctx).also { instanz = it } }
    }
}
