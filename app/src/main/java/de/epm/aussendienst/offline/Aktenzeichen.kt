package de.epm.aussendienst.offline

import java.util.Calendar

/**
 * Aktenzeichen fuer den Aussendienst, vergeben auf dem Geraet (auch offline).
 * Parkhub uebernimmt die vom Handy vergebene Nummer und zieht keine eigene.
 *
 * Aktenzeichen (12 Stellen):  Q  JJ  EEEE  NNNNN
 *   Q     = Quelle (1 = Kamera, 2 = Mobil/Aussendienst; Wert kommt mit dem Schichtpaket)
 *   JJ    = Jahr, zweistellig
 *   EEEE  = 4-stellige Einheit (Aussendienst = MA-Kuerzel)
 *   NNNNN = laufende Nummer je Einheit und Jahr, Start 10123
 *           (bewusst ohne fuehrende Nullen, damit Zahlende beim Abtippen weniger Fehler machen)
 *
 * Kassenzeichen (13 Stellen) = Aktenzeichen + Pruefziffer (Pflicht), Modulo 11 wie im
 * bisherigen Fachverfahren und in Parkhub (aktenzeichen.py):
 *   Gewichte von rechts zyklisch 2,3,4,5,6,7; rest = (11 - summe mod 11) mod 11; rest 10 -> 0.
 *   Beispiel: 226159010123 -> Pruefziffer 6 -> Kassenzeichen 2261590101236.
 *
 * Eindeutigkeit: Die Einheit (MA) steckt im Aktenzeichen, die laufende Nummer muss also nur je MA
 * eindeutig sein. Ein MA ist immer nur auf einem Geraet angemeldet. Bei einem Geraetewechsel
 * startet das neue Geraet 500 Nummern ueber dem letzten Stand, den der Server kennt.
 */
object Aktenzeichen {

    const val QUELLE_STANDARD = "2"          // Mobil/Aussendienst
    const val START_LAUFENDE_NUMMER = 10123
    const val SPRUNG_GERAETEWECHSEL = 500
    private const val MAX_LAUFENDE_NUMMER = 99999
    private val GEWICHTE = intArrayOf(2, 3, 4, 5, 6, 7)

    data class Nummer(val aktenzeichen: String, val kassenzeichen: String)

    /** Pruefziffer Modulo 11 ueber eine Ziffernfolge (identisch zu Parkhub). */
    fun pruefziffer(ziffern: String): Int {
        var summe = 0
        ziffern.reversed().forEachIndexed { i, c ->
            require(c in '0'..'9') { "Nur Ziffern erlaubt: $ziffern" }
            summe += (c - '0') * GEWICHTE[i % GEWICHTE.size]
        }
        val rest = (11 - summe % 11) % 11
        return if (rest == 10) 0 else rest
    }

    fun kassenzeichen(aktenzeichen: String): String = aktenzeichen + pruefziffer(aktenzeichen)

    /** true, wenn ein 13-stelliges Kassenzeichen (Aktenzeichen + Pruefziffer) stimmig ist. */
    fun kassenzeichenGueltig(kz: String): Boolean {
        val s = kz.filter { it.isDigit() }
        if (s.length != 13) return false
        return pruefziffer(s.dropLast(1)) == s.last() - '0'
    }

    fun bilde(quelle: String, einheit: String, jahr2: Int, laufend: Int): Nummer {
        require(quelle.length == 1 && quelle[0].isDigit()) { "Quelle muss eine Ziffer sein: $quelle" }
        require(einheit.length == 4 && einheit.all { it.isDigit() }) { "Einheit/MA-Kuerzel muss 4-stellig sein: $einheit" }
        require(laufend in START_LAUFENDE_NUMMER..MAX_LAUFENDE_NUMMER) { "Laufende Nummer ausserhalb: $laufend" }
        val az = quelle + "%02d".format(jahr2 % 100) + einheit + laufend.toString()
        return Nummer(az, kassenzeichen(az))
    }

    private fun schluessel(einheit: String, jahr2: Int) = "lfd_${einheit}_$jahr2"

    fun aktuellesJahr2(): Int = Calendar.getInstance().get(Calendar.YEAR) % 100

    fun quelle(db: OfflineDb): String = db.metaLesen("az_quelle")?.takeIf { it.length == 1 } ?: QUELLE_STANDARD

    /**
     * Vergibt die naechste Nummer fuer den MA und speichert den neuen Zaehlerstand sofort.
     * Neues Jahr -> Zaehler beginnt wieder bei 10123.
     */
    @Synchronized
    fun naechstes(db: OfflineDb, einheit: String, jahr2: Int = aktuellesJahr2()): Nummer {
        val k = schluessel(einheit, jahr2)
        val letzte = db.metaLesen(k)?.toIntOrNull()
        val neu = if (letzte == null) START_LAUFENDE_NUMMER else letzte + 1
        check(neu <= MAX_LAUFENDE_NUMMER) { "Laufende Nummern fuer $einheit/$jahr2 aufgebraucht" }
        db.metaSchreiben(k, neu.toString())
        return bilde(quelle(db), einheit, jahr2, neu)
    }

    /** Zuletzt vergebene laufende Nummer (fuer die Meldung an den Server), oder null. */
    fun letzteNummer(db: OfflineDb, einheit: String, jahr2: Int = aktuellesJahr2()): Int? =
        db.metaLesen(schluessel(einheit, jahr2))?.toIntOrNull()

    /**
     * Uebernimmt den Stand, den der Server fuer diesen MA kennt (kommt mit dem Schichtpaket).
     *  - Kennt dieses Geraet den MA/Jahr schon: der hoehere Stand gilt.
     *  - Ist es fuer diesen MA ein neues Geraet: 500 Nummern ueber dem Serverstand weiterzaehlen,
     *    damit nichts mit Nummern kollidiert, die ein altes Geraet offline noch vergeben hat.
     */
    @Synchronized
    fun serverStandUebernehmen(db: OfflineDb, einheit: String, jahr2: Int, serverLetzte: Int?) {
        if (serverLetzte == null) return
        val k = schluessel(einheit, jahr2)
        val lokal = db.metaLesen(k)?.toIntOrNull()
        val neu = if (lokal == null) serverLetzte + SPRUNG_GERAETEWECHSEL else maxOf(lokal, serverLetzte)
        db.metaSchreiben(k, neu.toString())
    }
}
