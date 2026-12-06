package de.epm.aussendienst.offline

import java.util.Calendar

/**
 * Aktenzeichen fuer den Aussendienst, vergeben auf dem Geraet (auch offline).
 *
 * Aufbau:  Q  JJ  MMMM  LLLLL  P
 *   Q     = Quelle (1 = Aussendienst)
 *   JJ    = Jahr, zweistellig
 *   MMMM  = 4-stellige MA-Nummer
 *   LLLLL = laufende Nummer des MA, 5-stellig, beginnt jedes Jahr bei 10123
 *           (bewusst ohne fuehrende Nullen, damit Zahlende beim Abtippen weniger Fehler machen)
 *   P     = Pruefziffer (Pflicht), Damm-Verfahren ueber alle vorherigen Ziffern
 *
 * Eindeutigkeit: Die MA-Nummer steckt im Aktenzeichen, die laufende Nummer muss also nur je MA
 * eindeutig sein. Ein MA ist immer nur auf einem Geraet angemeldet. Bei einem Geraetewechsel
 * startet das neue Geraet 500 Nummern ueber dem letzten Stand, den der Server kennt.
 */
object Aktenzeichen {

    const val QUELLE_AUSSENDIENST = "1"
    const val START_LAUFENDE_NUMMER = 10123
    const val SPRUNG_GERAETEWECHSEL = 500
    private const val MAX_LAUFENDE_NUMMER = 99999

    /**
     * Damm-Tabelle (schwach total antisymmetrische Quasigruppe der Ordnung 10).
     * Erkennt alle Einzelziffer-Fehler und alle Vertauschungen benachbarter Ziffern
     * (z. B. 10123 -> 10213), liefert immer genau eine Ziffer 0-9.
     */
    private val DAMM = arrayOf(
        intArrayOf(0, 3, 1, 7, 5, 9, 8, 6, 4, 2),
        intArrayOf(7, 0, 9, 2, 1, 5, 4, 8, 6, 3),
        intArrayOf(4, 2, 0, 6, 8, 7, 1, 3, 5, 9),
        intArrayOf(1, 7, 5, 0, 9, 8, 3, 4, 2, 6),
        intArrayOf(6, 1, 2, 3, 0, 4, 5, 9, 7, 8),
        intArrayOf(3, 6, 7, 4, 2, 0, 9, 5, 8, 1),
        intArrayOf(5, 8, 6, 9, 7, 2, 0, 1, 3, 4),
        intArrayOf(8, 9, 4, 5, 3, 6, 2, 0, 1, 7),
        intArrayOf(9, 4, 3, 8, 6, 1, 7, 2, 0, 5),
        intArrayOf(2, 5, 8, 1, 4, 3, 6, 7, 9, 0),
    )

    /** Pruefziffer zu einer Ziffernfolge. */
    fun pruefziffer(ziffern: String): Int {
        var z = 0
        for (c in ziffern) {
            require(c in '0'..'9') { "Nur Ziffern erlaubt: $ziffern" }
            z = DAMM[z][c - '0']
        }
        return z
    }

    /** true, wenn ein komplettes Aktenzeichen (inkl. Pruefziffer am Ende) gueltig ist. */
    fun istGueltig(az: String): Boolean {
        val s = az.filter { it.isDigit() }
        if (s.length != 13) return false
        return pruefziffer(s) == 0   // Damm: ueber alle Ziffern inkl. Pruefziffer ergibt 0
    }

    fun bilde(maNr: String, jahr2: Int, laufend: Int): String {
        require(maNr.length == 4 && maNr.all { it.isDigit() }) { "MA-Nummer muss 4-stellig sein: $maNr" }
        require(laufend in START_LAUFENDE_NUMMER..MAX_LAUFENDE_NUMMER) { "Laufende Nummer ausserhalb: $laufend" }
        val basis = QUELLE_AUSSENDIENST + "%02d".format(jahr2 % 100) + maNr + laufend.toString()
        return basis + pruefziffer(basis)
    }

    private fun schluessel(maNr: String, jahr2: Int) = "lfd_${maNr}_$jahr2"

    fun aktuellesJahr2(): Int = Calendar.getInstance().get(Calendar.YEAR) % 100

    /**
     * Vergibt das naechste Aktenzeichen fuer den MA und speichert den neuen Zaehlerstand sofort.
     * Neues Jahr -> Zaehler beginnt wieder bei 10123.
     */
    @Synchronized
    fun naechstes(db: OfflineDb, maNr: String, jahr2: Int = aktuellesJahr2()): String {
        val k = schluessel(maNr, jahr2)
        val letzte = db.metaLesen(k)?.toIntOrNull()
        val neu = if (letzte == null) START_LAUFENDE_NUMMER else letzte + 1
        check(neu <= MAX_LAUFENDE_NUMMER) { "Laufende Nummern fuer $maNr/$jahr2 aufgebraucht" }
        db.metaSchreiben(k, neu.toString())
        return bilde(maNr, jahr2, neu)
    }

    /** Zuletzt vergebene laufende Nummer (fuer die Meldung an den Server), oder null. */
    fun letzteNummer(db: OfflineDb, maNr: String, jahr2: Int = aktuellesJahr2()): Int? =
        db.metaLesen(schluessel(maNr, jahr2))?.toIntOrNull()

    /**
     * Uebernimmt den Stand, den der Server fuer diesen MA kennt (kommt mit dem Schichtpaket).
     *  - Kennt dieses Geraet den MA/Jahr schon: der hoehere Stand gilt.
     *  - Ist es fuer diesen MA ein neues Geraet: 500 Nummern ueber dem Serverstand weiterzaehlen,
     *    damit nichts mit Nummern kollidiert, die ein altes Geraet offline noch vergeben hat.
     */
    @Synchronized
    fun serverStandUebernehmen(db: OfflineDb, maNr: String, jahr2: Int, serverLetzte: Int?) {
        if (serverLetzte == null) return
        val k = schluessel(maNr, jahr2)
        val lokal = db.metaLesen(k)?.toIntOrNull()
        val neu = if (lokal == null) serverLetzte + SPRUNG_GERAETEWECHSEL else maxOf(lokal, serverLetzte)
        db.metaSchreiben(k, neu.toString())
    }
}
