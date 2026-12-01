package de.epm.aussendienst

import java.io.ByteArrayOutputStream

/**
 * Minimale ESC/POS-Befehle fuer Thermodrucker (Bixolon SPP-R200III).
 * Text wird in CP437/Latin ausgegeben; Umlaute werden fuer den Test vereinfacht.
 */
object EscPos {
    private const val ESC = 0x1B
    private const val GS = 0x1D
    private const val LF = 0x0A

    fun testbeleg(): ByteArray {
        val b = ByteArrayOutputStream()
        b.write(byteArrayOf(ESC.toByte(), '@'.code.toByte()))          // Drucker initialisieren
        b.write(byteArrayOf(ESC.toByte(), 'a'.code.toByte(), 1))       // zentriert
        b.write(byteArrayOf(ESC.toByte(), '!'.code.toByte(), 0x38))    // gross + fett
        zeile(b, "EPM Deutschland")
        b.write(byteArrayOf(ESC.toByte(), '!'.code.toByte(), 0x00))    // normal
        zeile(b, "Druckertest")
        trenner(b)
        b.write(byteArrayOf(ESC.toByte(), 'a'.code.toByte(), 0))       // linksbuendig
        zeile(b, "Wenn Sie das lesen, druckt")
        zeile(b, "der Bixolon SPP-R200III direkt")
        zeile(b, "aus der EPM-App.")
        trenner(b)
        b.write(byteArrayOf(ESC.toByte(), 'a'.code.toByte(), 1))
        zeile(b, "Verbindung OK")
        vorschub(b, 4)
        return b.toByteArray()
    }

    private fun zeile(b: ByteArrayOutputStream, text: String) {
        b.write(vereinfachen(text).toByteArray(Charsets.ISO_8859_1))
        b.write(LF)
    }

    private fun trenner(b: ByteArrayOutputStream) {
        zeile(b, "--------------------------------")
    }

    private fun vorschub(b: ByteArrayOutputStream, zeilen: Int) {
        repeat(zeilen) { b.write(LF) }
    }

    /** Umlaute/ss fuer den reinen ASCII-Testdruck ersetzen (volle Grafikausgabe kommt in Stufe 2). */
    private fun vereinfachen(s: String): String = s
        .replace("ä", "ae").replace("ö", "oe").replace("ü", "ue")
        .replace("Ä", "Ae").replace("Ö", "Oe").replace("Ü", "Ue")
        .replace("ß", "ss")
}
