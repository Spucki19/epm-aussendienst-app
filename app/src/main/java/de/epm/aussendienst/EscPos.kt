package de.epm.aussendienst

import java.io.ByteArrayOutputStream

/**
 * ESC/POS-Bausteine fuer Thermodrucker (Bixolon SPP-R200III, Star SM-S230i, Fujitsu FTP-62).
 * Reine Byte-Erzeugung, ohne Android-Abhaengigkeit. Grafik (Logo) kommt als Pixel-Array herein.
 */
object EscPos {
    private const val ESC = 0x1B
    private const val GS = 0x1D
    const val LF = 0x0A

    /** Drucker-Marken mit kleinen Unterschieden (Schnitt). */
    enum class Marke { BIXOLON, STAR, FUJITSU, GENERISCH }

    fun markeAus(name: String?): Marke {
        val n = (name ?: "").uppercase()
        return when {
            n.contains("SPP-R200") || n.contains("BIXOLON") -> Marke.BIXOLON
            n.contains("SM-S230") || n.contains("STAR")     -> Marke.STAR
            n.contains("FTP") || n.contains("FUJITSU")       -> Marke.FUJITSU
            else -> Marke.GENERISCH
        }
    }

    fun init(b: ByteArrayOutputStream) {
        b.write(byteArrayOf(ESC.toByte(), '@'.code.toByte()))
    }

    fun zentriert(b: ByteArrayOutputStream, an: Boolean) {
        b.write(byteArrayOf(ESC.toByte(), 'a'.code.toByte(), if (an) 1 else 0))
    }

    fun grossFett(b: ByteArrayOutputStream, an: Boolean) {
        b.write(byteArrayOf(ESC.toByte(), '!'.code.toByte(), if (an) 0x30.toByte() else 0x00))
    }

    /** Doppelte Höhe, normale Breite – für hervorgehobene Zeilen, die in 32 Zeichen passen müssen. */
    fun grossHoch(b: ByteArrayOutputStream, an: Boolean) {
        b.write(byteArrayOf(ESC.toByte(), '!'.code.toByte(), if (an) 0x10.toByte() else 0x00))
    }

    fun fett(b: ByteArrayOutputStream, an: Boolean) {
        b.write(byteArrayOf(ESC.toByte(), 'E'.code.toByte(), if (an) 1 else 0))
    }

    fun text(b: ByteArrayOutputStream, s: String) {
        b.write(vereinfachen(s).toByteArray(Charsets.ISO_8859_1))
    }

    fun zeile(b: ByteArrayOutputStream, s: String = "") {
        text(b, s); b.write(LF)
    }

    fun trenner(b: ByteArrayOutputStream, breite: Int = 32) {
        zeile(b, "-".repeat(breite))
    }

    fun vorschub(b: ByteArrayOutputStream, zeilen: Int) {
        repeat(zeilen) { b.write(LF) }
    }

    /** Abschluss fuer Mobildrucker OHNE Messer: nur etwas Vorschub, KEIN Schneidebefehl.
        (GS V loest am SPP-R200 einen unkontrollierten Extra-Vorschub aus -> unberechenbar.) */
    fun abschluss(b: ByteArrayOutputStream, marke: Marke) {
        vorschub(b, 3)
    }

    /** Praeziser Papiervorschub in Punkten (ESC J n, max 255 je Befehl; 8 Punkte = 1 mm @203 dpi). */
    fun feedDots(b: ByteArrayOutputStream, punkte: Int) {
        var rest = punkte.coerceIn(0, 4000)
        while (rest > 0) {
            val n = minOf(255, rest)
            b.write(byteArrayOf(ESC.toByte(), 'J'.code.toByte(), n.toByte()))
            rest -= n
        }
    }

    /**
     * Logo als ESC/POS-Rastergrafik (GS v 0). pixel = ARGB-Array (Android Color.*),
     * breite/hoehe in Pixeln. Dunkle Pixel werden schwarz gedruckt.
     */
    fun raster(b: ByteArrayOutputStream, pixel: IntArray, breite: Int, hoehe: Int, zeilenvorschub: Boolean = true) {
        val bytesProZeile = (breite + 7) / 8
        val daten = ByteArray(bytesProZeile * hoehe)
        for (y in 0 until hoehe) {
            for (x in 0 until breite) {
                val p = pixel[y * breite + x]
                val a = (p ushr 24) and 0xFF
                val r = (p ushr 16) and 0xFF
                val g = (p ushr 8) and 0xFF
                val bl = p and 0xFF
                val hell = (r * 299 + g * 587 + bl * 114) / 1000
                val schwarz = a > 128 && hell < 128
                if (schwarz) {
                    daten[y * bytesProZeile + (x / 8)] =
                        (daten[y * bytesProZeile + (x / 8)].toInt() or (0x80 shr (x % 8))).toByte()
                }
            }
        }
        b.write(byteArrayOf(GS.toByte(), 'v'.code.toByte(), '0'.code.toByte(), 0,
            (bytesProZeile and 0xFF).toByte(), ((bytesProZeile shr 8) and 0xFF).toByte(),
            (hoehe and 0xFF).toByte(), ((hoehe shr 8) and 0xFF).toByte()))
        b.write(daten)
        if (zeilenvorschub) b.write(LF)   // zwischen Bild-Baendern KEIN LF -> sonst weisse Streifen
    }

    private fun vereinfachen(s: String): String = s
        .replace("€", "EUR")
        .replace("ä", "ae").replace("ö", "oe").replace("ü", "ue")
        .replace("Ä", "Ae").replace("Ö", "Oe").replace("Ü", "Ue").replace("ß", "ss")
}
