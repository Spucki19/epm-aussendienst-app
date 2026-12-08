package de.epm.aussendienst

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.pm.PackageManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.view.View
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewAssetLoader
import de.epm.aussendienst.offline.Hintergrund
import de.epm.aussendienst.offline.ParkguardBruecke
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URL
import java.util.UUID
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

/**
 * Parkguard-App. Die Erfassungsseiten liegen IN der App (assets/parkguard, ausgeliefert ueber
 * https://appassets.androidplatform.net/seiten/...) und arbeiten komplett gegen window.Parkguard.*.
 * Damit oeffnet sich die Erfassung immer, auch ohne Netz.
 *
 * Bisheriger Weg (bleibt fuer aeltere Portalseiten erhalten): Direktdruck ueber window.Parkflow.*.
 * Die Zettel-Seite des Portals ruft window.Parkflow.drucke(json) auf. Enthaelt das JSON ein
 * "vorlage_url", laedt die App diese 384-px-Druckseite unsichtbar, rendert sie als Bild und
 * druckt sie 1:1 als Rastergrafik (exakt die im Portal gestaltete Vorlage). Ohne vorlage_url
 * baut sie als Fallback einen ESC/POS-Textbeleg aus den Einzelfeldern.
 */
class MainActivity : AppCompatActivity() {

    // Oeffentliche Mobil-Adresse des Portals (Erfassung laeuft komplett hierueber).
    private val PORTAL_BASIS = "https://parkflow.parkarea-solutions.de:18443"
    // Lokale Erfassungsseiten (in der App). Spaeter nachgeladene Seiten-Updates liegen in
    // filesDir/seiten und haben Vorrang vor den mitgelieferten assets/parkguard.
    private val SEITEN_HOST = "appassets.androidplatform.net"
    private val START_URL = "https://$SEITEN_HOST/seiten/index.html"
    private val PORTAL_HOST = "parkflow.parkarea-solutions.de"
    private val LOGO_URL = "$PORTAL_BASIS/mobil/drucklogo.png"

    private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    private val REQ = 1

    private lateinit var web: WebView
    private lateinit var seitenLader: WebViewAssetLoader
    private var logoCache: Bitmap? = null

    // Native Kamera/Datei-Auswahl fuer Foto-Aufnahme (echte Kamera-App mit Einstellungen).
    private var dateiWahl: ValueCallback<Array<Uri>>? = null
    private val dateiWaehler = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val uris = WebChromeClient.FileChooserParams.parseResult(res.resultCode, res.data)
        dateiWahl?.onReceiveValue(uris)
        dateiWahl = null
    }

    @SuppressLint("SetJavaScriptEnabled")
    /**
     * Einrichtungs-Link aus dem QR-Code: parkguard://einrichten?code=123456&server=https://...
     * Oeffnet die Einrichtungsseite mit vorbelegtem Code; die Seite loest ihn dann ein.
     */
    private fun startAdresse(i: Intent?): String {
        val d = i?.data
        if (d != null && d.scheme == "parkguard" && d.host == "einrichten") {
            val code = d.getQueryParameter("code").orEmpty()
            val server = d.getQueryParameter("server").orEmpty()
            return START_URL + "#einrichtung?code=" + Uri.encode(code) + "&server=" + Uri.encode(server)
        }
        return START_URL
    }

    override fun onNewIntent(neu: Intent) {
        super.onNewIntent(neu)
        setIntent(neu)
        if (neu.data?.scheme == "parkguard" && ::web.isInitialized) web.loadUrl(startAdresse(neu))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        web = WebView(this)
        setContentView(web)
        seitenLader = WebViewAssetLoader.Builder()
            .setDomain(SEITEN_HOST)
            .addPathHandler("/seiten/", SeitenHandler(this))
            .build()

        with(web.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            cacheMode = WebSettings.LOAD_DEFAULT
            mediaPlaybackRequiresUserGesture = false
            userAgentString = userAgentString + " Parkguard/1.2"
            setGeolocationEnabled(true)
            allowFileAccess = false
            allowContentAccess = false
        }
        // Kamera-/Standort-Anfragen der Webseite durchreichen (Fotos der Erfassung)
        web.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: android.webkit.PermissionRequest) {
                // Kamera nur fuer die eigenen Seiten freigeben.
                runOnUiThread {
                    if (request.origin.host == SEITEN_HOST || request.origin.host == PORTAL_HOST) request.grant(request.resources)
                    else request.deny()
                }
            }
            // GPS fuer Objektwahl und Fotos (funktioniert ohne Netz).
            override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
                val host = Uri.parse(origin).host
                callback.invoke(origin, host == SEITEN_HOST || host == PORTAL_HOST, false)
            }
            // Oeffnet bei <input type="file" accept="image/*" capture> die native Kamera-App
            // mit allen Einstellungen (Zoom/Blitz/Fokus) statt der eingebauten Portal-Kamera.
            override fun onShowFileChooser(
                view: WebView, filePathCallback: ValueCallback<Array<Uri>>,
                params: FileChooserParams): Boolean {
                dateiWahl?.onReceiveValue(null)
                dateiWahl = filePathCallback
                return try {
                    dateiWaehler.launch(params.createIntent())
                    true
                } catch (e: Exception) {
                    dateiWahl = null
                    false
                }
            }
        }
        web.webViewClient = object : WebViewClient() {
            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                // Internes Portal mit eigenem Zertifikat: nur fuer den bekannten Host zulassen.
                if (error.url.contains(PORTAL_HOST)) handler.proceed() else handler.cancel()
            }
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                seitenLader.shouldInterceptRequest(request.url)

            // Fremde Adressen (z. B. App-Download-Seite) im normalen Browser oeffnen, nicht in der Erfassung.
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val host = request.url.host ?: return false
                if (host == SEITEN_HOST) return false
                return try { startActivity(Intent(Intent.ACTION_VIEW, request.url)); true } catch (_: Exception) { false }
            }
        }
        web.addJavascriptInterface(Bruecke(), "Parkflow")
        // Offline-Betrieb: lokaler Speicher, Warteschlange, Aktenzeichen (window.Parkguard.*)
        web.addJavascriptInterface(
            ParkguardBruecke(this,
                nachJs = { js -> runOnUiThread { web.evaluateJavascript(js, null) } },
                druckeHtml = { html -> drucktVorlage("", 30, html) }),   // 30 mm Vorschub wie Portal-Standard
            "Parkguard")
        Hintergrund.einrichten(this)
        netzBeobachten()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (web.canGoBack()) web.goBack() else finish()
            }
        })

        rechteAnfordern()
        web.loadUrl(startAdresse(intent))
    }

    private fun rechteAnfordern() {
        val noetig = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
            != PackageManager.PERMISSION_GRANTED) {
            noetig.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED) {
            noetig.add(Manifest.permission.CAMERA)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED) {
            noetig.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        // Android 13+: Erinnerung "Faelle nicht uebertragen" braucht die Benachrichtigungs-Erlaubnis
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED) {
            noetig.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (noetig.isNotEmpty()) ActivityCompat.requestPermissions(this, noetig.toTypedArray(), REQ)
    }

    /** Sobald das Geraet Netz bekommt (z. B. zu Hause im WLAN), sofort die Warteschlange uebertragen. */
    private fun netzBeobachten() {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        try {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    Hintergrund.jetztUebertragen(this@MainActivity)
                }
            })
        } catch (_: Exception) { /* Hintergrund-Aufgaben uebertragen trotzdem regelmaessig */ }
    }

    /** Vom Portal aufrufbare Schnittstelle (window.Parkflow.*). */
    inner class Bruecke {
        @JavascriptInterface
        fun verfuegbar(): Boolean = true

        @JavascriptInterface
        fun version(): String = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
        } catch (_: Exception) { "?" }

        @JavascriptInterface
        fun drucke(json: String) {
            thread { druckeBeleg(json) }
        }

        /** Name des aktuell gekoppelten Druckers (fuer die Einstell-Anzeige). */
        @JavascriptInterface
        fun druckerName(): String {
            return try {
                val a = BluetoothAdapter.getDefaultAdapter() ?: return ""
                findeDrucker(a)?.name ?: ""
            } catch (e: Exception) { "" }
        }

        /** Testdruck fuer die MA (Einstell-/Pruefmoeglichkeit). */
        @JavascriptInterface
        fun testdruck() {
            thread { druckeTest() }
        }

        /** Update-Pruefung; Antwort asynchron an window.parkguardUpdate({art:"pruefen", ...}). */
        @JavascriptInterface
        fun updatePruefen() {
            thread {
                val r = try { updater.pruefen().put("ok", true) }
                        catch (e: Exception) { JSONObject().put("ok", false).put("fehler", e.message ?: "Portal nicht erreichbar") }
                updateMelden(r.put("art", "pruefen"))
            }
        }

        /** Update laden und Installationsdialog oeffnen. Fortschritt/Fehler an window.parkguardUpdate. */
        @JavascriptInterface
        fun updateInstallieren() {
            if (!updater.installierenErlaubt()) {
                updateMelden(JSONObject().put("ok", false).put("art", "freigabe")
                    .put("fehler", "Bitte einmalig erlauben: „Apps aus dieser Quelle installieren“ – danach zurück und erneut tippen."))
                runOnUiThread { try { updater.freigabeOeffnen() } catch (_: Exception) {} }
                return
            }
            thread {
                try {
                    updater.ladenUndInstallieren { p -> updateMelden(JSONObject().put("ok", true).put("art", "laden").put("prozent", p)) }
                    updateMelden(JSONObject().put("ok", true).put("art", "bereit"))
                } catch (e: Exception) {
                    updateMelden(JSONObject().put("ok", false).put("art", "laden").put("fehler", e.message ?: "Download fehlgeschlagen"))
                }
            }
        }
    }

    private val updater by lazy { Updater(this, PORTAL_BASIS, PORTAL_HOST) { vertrauensvollerContext() } }

    private fun updateMelden(r: JSONObject) = runOnUiThread {
        web.evaluateJavascript("if(window.parkguardUpdate){window.parkguardUpdate(${JSONObject.quote(r.toString())});}", null)
    }

    private fun druckeTest() {
        try {
            val drucker = druckerOderMelde() ?: return
            val marke = EscPos.markeAus(drucker.name)
            val b = ByteArrayOutputStream()
            EscPos.init(b)
            logoLaden()?.let { EscPos.zentriert(b, true); val (px, w, h) = skaliere(it, 384); EscPos.raster(b, px, w, h) }
            EscPos.zentriert(b, true); EscPos.grossFett(b, true); EscPos.zeile(b, "Parkflow")
            EscPos.grossFett(b, false); EscPos.zeile(b, "Testdruck"); EscPos.trenner(b)
            EscPos.zentriert(b, false)
            EscPos.zeile(b, "Drucker: ${drucker.name}")
            EscPos.zeile(b, "Marke erkannt: $marke")
            EscPos.zeile(b, "Verbindung OK")
            EscPos.abschluss(b, marke)
            sendeBytes(drucker, b.toByteArray())
            melde("Testdruck gesendet an ${drucker.name}")
        } catch (e: Exception) { melde("Testdruck-Fehler: ${e.message}") }
    }

    private fun druckeBeleg(json: String) {
        try {
            val daten = JSONObject(json)
            val vorlage = daten.optString("vorlage_url", "").trim()
            // Papiervorschub nach dem Zettel in Millimetern, vom Portal steuerbar. Tunebar ohne App-Neubau.
            val feed = daten.optInt("feed", 30).coerceIn(0, 120)
            if (vorlage.isNotEmpty()) {
                // Bevorzugter Weg: die im Portal gestaltete 384-px-Vorlage 1:1 als Bild drucken.
                val url = if (vorlage.startsWith("http")) vorlage else PORTAL_BASIS + vorlage
                drucktVorlage(url, feed)
                return
            }

            // Fallback: Textbeleg aus Einzelfeldern (aeltere Portalstaende / falls kein vorlage_url).
            val logo = logoLaden()
            val drucker = druckerOderMelde() ?: run { ergebnis(false, "Kein Drucker"); return }
            val marke = EscPos.markeAus(drucker.name)
            val b = ByteArrayOutputStream()
            EscPos.init(b)
            if (logo != null) {
                EscPos.zentriert(b, true)
                val (px, w, h) = skaliere(logo, 384)   // 58mm ~ 384 Punkte
                EscPos.raster(b, px, w, h)
            }
            belegInhalt(b, daten)
            EscPos.abschluss(b, marke)
            sendeBytes(drucker, b.toByteArray())
            ergebnis(true, "gedruckt")
        } catch (e: Exception) {
            melde("Druckfehler: ${e.message}")
            ergebnis(false, e.message ?: "Fehler")
        }
    }

    /**
     * Laedt die Portal-Druckseite (384 px breit) in einem unsichtbaren WebView, rendert sie als
     * Bild und druckt sie als Rastergrafik. Laeuft auf dem UI-Thread (WebView-Pflicht); der
     * eigentliche Druck wird danach in einen Hintergrund-Thread ausgelagert.
     */
    @SuppressLint("SetJavaScriptEnabled")
    private fun drucktVorlage(url: String, feed: Int, html: String? = null) {
        runOnUiThread {
            try {
                // Sehr breit auffangen, damit die Seite bei JEDER Display-Dichte komplett ins Bild
                // passt (384-px-Seite * Dichte < 1280). Danach wird der Rand weggeschnitten und der
                // Inhalt mittig auf 384 gezogen -> nichts kann mehr rechts/unten abgeschnitten werden.
                val breite = 1100
                val wv = WebView(this)
                with(wv.settings) {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    loadWithOverviewMode = false
                    useWideViewPort = false
                    blockNetworkImage = false
                }
                // WICHTIG: Software-Layer erzwingen. Sonst begrenzt die GPU-Texturhoehe das Bild und
                // der untere Teil (GiroCode/Fuss) wird abgeschnitten. Software-Rendering kennt dieses Limit nicht.
                wv.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                // WICHTIG: Der WebView MUSS im Fenster haengen, sonst zeichnet draw() nur Weiss.
                val root = findViewById<View>(android.R.id.content) as android.view.ViewGroup
                wv.alpha = 0f
                root.addView(wv, android.view.ViewGroup.LayoutParams(breite, 8000))

                wv.webViewClient = object : WebViewClient() {
                    var erledigt = false
                    override fun onReceivedSslError(v: WebView, h: SslErrorHandler, e: SslError) {
                        if (e.url.contains(PORTAL_HOST)) h.proceed() else h.cancel()
                    }
                    override fun onPageFinished(v: WebView, u: String) {
                        if (erledigt) return
                        erledigt = true
                        // Warten, bis Logo-Bild und Layout fertig sind, dann abzeichnen.
                        v.postDelayed({
                            try {
                                // Feste, grosszuegige Hoehe: der ganze Zettel passt sicher rein. Den echten
                                // Unterrand (inkl. QR) findet danach inhaltAusschnitt -> QR wird nie abgeschnitten.
                                val hoehe = 5000
                                val lp = v.layoutParams; lp.width = breite; lp.height = hoehe; v.layoutParams = lp
                                v.measure(
                                    View.MeasureSpec.makeMeasureSpec(breite, View.MeasureSpec.EXACTLY),
                                    View.MeasureSpec.makeMeasureSpec(hoehe, View.MeasureSpec.EXACTLY))
                                v.layout(0, 0, breite, hoehe)
                                val bmp = Bitmap.createBitmap(breite, hoehe, Bitmap.Config.RGB_565)
                                val c = Canvas(bmp); c.drawColor(Color.WHITE); v.draw(c)
                                val fertig = inhaltAusschnitt(bmp)
                                try { root.removeView(v); v.destroy() } catch (_: Exception) {}
                                thread { druckeBitmap(fertig, feed) }
                            } catch (e: Exception) {
                                try { root.removeView(v); v.destroy() } catch (_: Exception) {}
                                melde("Vorlage-Fehler: ${e.message}")
                                ergebnis(false, e.message ?: "Vorlage")
                            }
                        }, 900)
                    }
                }
                if (html != null) {
                    // Offline-Ticket: lokal gefuellte Vorlage, kein Netz noetig
                    wv.loadDataWithBaseURL("file:///android_asset/ticket/", html, "text/html", "utf-8", null)
                } else {
                    wv.loadUrl(url)
                }
            } catch (e: Exception) {
                melde("Vorlage-Start-Fehler: ${e.message}")
                ergebnis(false, e.message ?: "Start")
            }
        }
    }

    /** Druckt ein fertiges Bild (z. B. die gerenderte Vorlage) als Raster, in Baendern. */
    private fun druckeBitmap(bmp: Bitmap, feed: Int) {
        try {
            val drucker = druckerOderMelde() ?: run { ergebnis(false, "Kein Drucker"); return }
            val b = ByteArrayOutputStream()
            EscPos.init(b)
            EscPos.zentriert(b, true)
            val (px, w, h) = auf384(bmp)   // Inhalt fuellt die volle Papierbreite
            // In Baendern rastern, damit kleine Druckerpuffer nicht ueberlaufen.
            val band = 128
            var y = 0
            while (y < h) {
                val zeilen = minOf(band, h - y)
                val teil = IntArray(w * zeilen)
                System.arraycopy(px, y * w, teil, 0, w * zeilen)
                EscPos.raster(b, teil, w, zeilen, false)   // nahtlos: kein LF zwischen Baendern
                y += zeilen
            }
            // Praeziser Papiervorschub nach dem Zettel in Millimetern (vom Portal steuerbar):
            // schiebt die Fusszeile ueber die Abrisskante und trennt aufeinanderfolgende Tickets.
            // KEIN Schnittbefehl mehr -> Vorschub ist exakt und vorhersehbar.
            EscPos.feedDots(b, feed * 8)   // 8 Punkte = 1 mm @203 dpi
            sendeBytes(drucker, b.toByteArray())
            melde("Zettel gedruckt (${w}x${h})")   // Groesse zur Kontrolle; h sehr klein = leeres Rendern
            ergebnis(true, "gedruckt")
        } catch (e: Exception) {
            melde("Druckfehler: ${e.message}")
            ergebnis(false, e.message ?: "Fehler")
        }
    }

    /**
     * Schneidet den weissen Rand RUNDUM weg (oben/unten/links/rechts) und liefert nur den
     * bedruckten Inhalt. Dadurch fuellt der Zettel nach dem Hochskalieren die volle Papierbreite,
     * egal wie breit die Seite tatsaechlich gerendert wurde (geraeteunabhaengig).
     */
    private fun inhaltAusschnitt(bmp: Bitmap): Bitmap {
        val w = bmp.width; val h = bmp.height
        val zeile = IntArray(w)
        var oben = -1; var unten = -1; var links = w; var rechts = -1
        for (y in 0 until h) {
            bmp.getPixels(zeile, 0, w, 0, y, w, 1)
            var zeileDunkel = false
            for (x in 0 until w) {
                val p = zeile[x]
                if ((Color.red(p) + Color.green(p) + Color.blue(p)) < 600) {
                    zeileDunkel = true
                    if (x < links) links = x
                    if (x > rechts) rechts = x
                }
            }
            if (zeileDunkel) { if (oben < 0) oben = y; unten = y }
        }
        if (oben < 0 || rechts < links) return bmp
        val rand = 8
        val x0 = (links - rand).coerceAtLeast(0)
        val x1 = (rechts + rand).coerceAtMost(w - 1)
        val y0 = (oben - rand).coerceAtLeast(0)
        val y1 = (unten + rand).coerceAtMost(h - 1)
        return Bitmap.createBitmap(bmp, x0, y0, x1 - x0 + 1, y1 - y0 + 1)
    }

    /** Skaliert ein Bild auf exakt die Zielbreite (auch hoch), Hoehe proportional. */
    private fun auf384(bmp: Bitmap): Pix {
        val w = 384
        val h = (bmp.height.toLong() * w / bmp.width).toInt().coerceAtLeast(1)
        val skal = Bitmap.createScaledBitmap(bmp, w, h, true)
        val px = IntArray(w * h)
        skal.getPixels(px, 0, w, 0, 0, w, h)
        return Pix(px, w, h)
    }

    /** Beleg-Text aus den Portal-Daten (Fallback). Felder optional, Layout stabil. */
    private fun belegInhalt(b: ByteArrayOutputStream, d: JSONObject) {
        fun f(key: String) = d.optString(key, "").trim()
        EscPos.zentriert(b, true)
        EscPos.grossFett(b, true)
        EscPos.zeile(b, if (f("firma").isNotEmpty()) f("firma") else "EPM Deutschland")
        EscPos.grossFett(b, false)
        if (f("untertitel").isNotEmpty()) EscPos.zeile(b, f("untertitel"))
        EscPos.trenner(b)
        EscPos.zentriert(b, false)

        fun zeileKV(label: String, wert: String) { if (wert.isNotEmpty()) { EscPos.fett(b, true); EscPos.text(b, "$label "); EscPos.fett(b, false); EscPos.zeile(b, wert) } }
        zeileKV("Aktenzeichen:", f("aktenzeichen"))
        zeileKV("Kassenzeichen:", f("kassenzeichen"))
        zeileKV("Kennzeichen:", (f("kennzeichen") + " " + f("land")).trim() + if (f("art").isNotEmpty() && f("art") != "normal") " (" + f("art") + ")" else "")
        zeileKV("Tatzeit:", f("tatzeit"))
        zeileKV("Tatort:", f("tatort"))
        zeileKV("Objekt:", f("objekt"))
        EscPos.trenner(b)
        if (f("tatbestand").isNotEmpty()) { EscPos.zeile(b, f("tatbestand")) }
        if (f("betrag").isNotEmpty()) { EscPos.grossHoch(b, true); EscPos.zeile(b, "Betrag: " + f("betrag")); EscPos.grossHoch(b, false) }
        EscPos.trenner(b)
        if (f("hinweis").isNotEmpty()) { EscPos.zeile(b, f("hinweis")) }
        if (f("sachbearbeiter").isNotEmpty()) { EscPos.zeile(b, "Erfasst von: " + f("sachbearbeiter")) }
    }

    /** Gekoppelten Drucker finden oder dem MA eine Meldung geben. */
    private fun druckerOderMelde(): BluetoothDevice? {
        val adapter = BluetoothAdapter.getDefaultAdapter()
        if (adapter == null || !adapter.isEnabled) { melde("Bitte Bluetooth einschalten."); return null }
        return findeDrucker(adapter) ?: run { melde("Kein gekoppelter Drucker."); null }
    }

    /** Bytes an den Drucker senden (3-stufiger Verbindungsaufbau). */
    private fun sendeBytes(d: BluetoothDevice, bytes: ByteArray) {
        var socket: BluetoothSocket? = null
        try {
            socket = verbinde(d)
            socket.outputStream.write(bytes)
            socket.outputStream.flush()
            Thread.sleep(900)
        } finally {
            try { socket?.close() } catch (_: Exception) {}
        }
    }

    /** Logo einmalig vom Portal holen (PNG). Faellt still aus, wenn nicht erreichbar. */
    private fun logoLaden(): Bitmap? {
        logoCache?.let { return it }
        return try {
            val url = URL(LOGO_URL)
            val con = url.openConnection()
            if (con is HttpsURLConnection) {
                con.hostnameVerifier = HostnameVerifier { h, _ -> h == PORTAL_HOST }
                con.sslSocketFactory = vertrauensvollerContext().socketFactory
            }
            con.connectTimeout = 6000
            con.readTimeout = 6000
            con.getInputStream().use { logoCache = BitmapFactory.decodeStream(it) }
            logoCache
        } catch (_: Exception) { null }
    }

    private data class Pix(val px: IntArray, val w: Int, val h: Int)

    private fun skaliere(bmp: Bitmap, maxBreite: Int): Pix {
        val w = if (bmp.width > maxBreite) maxBreite else bmp.width
        val h = (bmp.height.toLong() * w / bmp.width).toInt().coerceAtLeast(1)
        val skal = Bitmap.createScaledBitmap(bmp, w, h, true)
        val px = IntArray(w * h)
        skal.getPixels(px, 0, w, 0, 0, w, h)
        return Pix(px, w, h)
    }

    private fun findeDrucker(adapter: BluetoothAdapter): BluetoothDevice? {
        val g = try { adapter.bondedDevices } catch (e: SecurityException) { null } ?: return null
        return g.firstOrNull {
            val n = (it.name ?: "").uppercase()
            n.contains("SPP-R200") || n.contains("BIXOLON") || n.contains("SM-S230") || n.contains("STAR") || n.contains("FTP") || n.contains("FUJITSU")
        } ?: g.firstOrNull()
    }

    private fun verbinde(d: BluetoothDevice): BluetoothSocket {
        try { val s = d.createRfcommSocketToServiceRecord(SPP_UUID); s.connect(); return s }
        catch (e1: Exception) {
            try { val s = d.createInsecureRfcommSocketToServiceRecord(SPP_UUID); s.connect(); return s }
            catch (e2: Exception) {
                val m = d.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                val s = m.invoke(d, 1) as BluetoothSocket; s.connect(); return s
            }
        }
    }

    private fun melde(t: String) = runOnUiThread { Toast.makeText(this, t, Toast.LENGTH_LONG).show() }

    /** Dem Portal Rueckmeldung geben: window.parkflowDruckFertig(ok, text). */
    private fun ergebnis(ok: Boolean, text: String) = runOnUiThread {
        web.evaluateJavascript(
            "if(window.parkflowDruckFertig){window.parkflowDruckFertig(${ok}, ${JSONObject.quote(text)});}", null)
    }

    /** Vertraut dem internen Portal-Zertifikat (nur fuer den eigenen Host genutzt). */
    private fun vertrauensvollerContext(): SSLContext {
        val tm = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(c: Array<out java.security.cert.X509Certificate>?, a: String?) {}
            override fun checkServerTrusted(c: Array<out java.security.cert.X509Certificate>?, a: String?) {}
            override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = arrayOf()
        })
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, tm, java.security.SecureRandom())
        return ctx
    }
}
