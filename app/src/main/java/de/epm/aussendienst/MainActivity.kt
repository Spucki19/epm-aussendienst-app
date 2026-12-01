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
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.webkit.JavascriptInterface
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

class MainActivity : AppCompatActivity() {

    private val PORTAL_URL = "https://parkflow.parkarea-solutions.de:18443/mobil/erfassen"
    private val PORTAL_HOST = "parkflow.parkarea-solutions.de"
    private val LOGO_URL = "https://parkflow.parkarea-solutions.de:18443/mobil/drucklogo.png"

    private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    private val REQ = 1

    private lateinit var web: WebView
    private var logoCache: Bitmap? = null

    private var dateiWahl: ValueCallback<Array<Uri>>? = null
    private val dateiWaehler = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val uris = WebChromeClient.FileChooserParams.parseResult(res.resultCode, res.data)
        dateiWahl?.onReceiveValue(uris)
        dateiWahl = null
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        web = WebView(this)
        setContentView(web)

        with(web.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            cacheMode = WebSettings.LOAD_DEFAULT
            mediaPlaybackRequiresUserGesture = false
            userAgentString = userAgentString + " Parkflow/1.0"
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: android.webkit.PermissionRequest) {
                runOnUiThread { request.grant(request.resources) }
            }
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
                if (error.url.contains(PORTAL_HOST)) handler.proceed() else handler.cancel()
            }
        }
        web.addJavascriptInterface(Bruecke(), "Parkflow")

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (web.canGoBack()) web.goBack() else finish()
            }
        })

        rechteAnfordern()
        web.loadUrl(PORTAL_URL)
    }

    private fun rechteAnfordern() {
        val noetig = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
            != PackageManager.PERMISSION_GRANTED) {
            noetig.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED) {
            noetig.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (noetig.isNotEmpty()) ActivityCompat.requestPermissions(this, noetig.toTypedArray(), REQ)
    }

    inner class Bruecke {
        @JavascriptInterface
        fun verfuegbar(): Boolean = true

        @JavascriptInterface
        fun version(): String = "1.0"

        @JavascriptInterface
        fun drucke(json: String) {
            thread { druckeBeleg(json) }
        }

        @JavascriptInterface
        fun druckerName(): String {
            return try {
                val a = BluetoothAdapter.getDefaultAdapter() ?: return ""
                findeDrucker(a)?.name ?: ""
            } catch (e: Exception) { "" }
        }

        @JavascriptInterface
        fun testdruck() {
            thread { druckeTest() }
        }
    }

    private fun druckeTest() {
        try {
            val adapter = BluetoothAdapter.getDefaultAdapter()
            if (adapter == null || !adapter.isEnabled) { melde("Bitte Bluetooth einschalten."); return }
            val drucker = findeDrucker(adapter) ?: run { melde("Kein gekoppelter Drucker."); return }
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
            var socket: BluetoothSocket? = null
            try {
                socket = verbinde(drucker)
                socket.outputStream.write(b.toByteArray()); socket.outputStream.flush(); Thread.sleep(900)
                melde("Testdruck gesendet an ${drucker.name}")
            } finally { try { socket?.close() } catch (_: Exception) {} }
        } catch (e: Exception) { melde("Testdruck-Fehler: ${e.message}") }
    }

    private fun druckeBeleg(json: String) {
        try {
            val daten = JSONObject(json)
            val logo = logoLaden()
            val adapter = BluetoothAdapter.getDefaultAdapter()
            if (adapter == null || !adapter.isEnabled) { melde("Bitte Bluetooth einschalten."); ergebnis(false, "Bluetooth aus"); return }
            val drucker = findeDrucker(adapter) ?: run { melde("Kein gekoppelter Drucker."); ergebnis(false, "Kein Drucker"); return }
            val marke = EscPos.markeAus(drucker.name)

            val b = ByteArrayOutputStream()
            EscPos.init(b)
            if (logo != null) {
                EscPos.zentriert(b, true)
                val (px, w, h) = skaliere(logo, 384)
                EscPos.raster(b, px, w, h)
            }
            belegInhalt(b, daten)
            EscPos.abschluss(b, marke)

            var socket: BluetoothSocket? = null
            try {
                socket = verbinde(drucker)
                socket.outputStream.write(b.toByteArray())
                socket.outputStream.flush()
                Thread.sleep(900)
                ergebnis(true, "gedruckt")
            } finally {
                try { socket?.close() } catch (_: Exception) {}
            }
        } catch (e: Exception) {
            melde("Druckfehler: ${e.message}")
            ergebnis(false, e.message ?: "Fehler")
        }
    }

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
        if (f("betrag").isNotEmpty()) { EscPos.grossFett(b, true); EscPos.zeile(b, "Betrag: " + f("betrag")); EscPos.grossFett(b, false) }
        EscPos.trenner(b)
        if (f("hinweis").isNotEmpty()) { EscPos.zeile(b, f("hinweis")) }
        if (f("sachbearbeiter").isNotEmpty()) { EscPos.zeile(b, "Erfasst von: " + f("sachbearbeiter")) }
    }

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

    private fun ergebnis(ok: Boolean, text: String) = runOnUiThread {
        web.evaluateJavascript(
            "if(window.parkflowDruckFertig){window.parkflowDruckFertig(${ok}, ${JSONObject.quote(text)});}", null)
    }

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
