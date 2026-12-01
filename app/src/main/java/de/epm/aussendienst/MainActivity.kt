package de.epm.aussendienst

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.util.UUID
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    private val REQ_BT = 1

    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
            setBackgroundColor(Color.WHITE)
        }
        val titel = TextView(this).apply {
            text = "EPM Druckertest"
            textSize = 24f
            gravity = Gravity.CENTER
        }
        status = TextView(this).apply {
            text = "Drucker koppeln, dann Testdruck."
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(0, 40, 0, 40)
        }
        val knopf = Button(this).apply {
            text = "Testdruck"
            textSize = 20f
            setOnClickListener { druckenMitRechten() }
        }
        root.addView(titel)
        root.addView(status)
        root.addView(knopf)
        setContentView(root)
    }

    private fun druckenMitRechten() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(
                    this, arrayOf(Manifest.permission.BLUETOOTH_CONNECT), REQ_BT)
                return
            }
        }
        drucken()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_BT) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                drucken()
            } else {
                setzeStatus("Bluetooth-Berechtigung nicht erteilt.")
            }
        }
    }

    private fun drucken() {
        setzeStatus("Verbinde mit Drucker ...")
        thread {
            try {
                val adapter = BluetoothAdapter.getDefaultAdapter()
                if (adapter == null) { setzeStatus("Kein Bluetooth auf diesem Geraet."); return@thread }
                if (!adapter.isEnabled) { setzeStatus("Bitte Bluetooth einschalten."); return@thread }

                val drucker = findeDrucker(adapter)
                if (drucker == null) {
                    setzeStatus("Kein gekoppelter Drucker gefunden.")
                    return@thread
                }

                var socket: BluetoothSocket? = null
                try {
                    socket = verbinde(drucker)
                    socket.outputStream.write(EscPos.testbeleg())
                    socket.outputStream.flush()
                    Thread.sleep(800)
                    setzeStatus("Testdruck gesendet an: ${drucker.name}")
                } finally {
                    try { socket?.close() } catch (_: Exception) {}
                }
            } catch (e: SecurityException) {
                setzeStatus("Fehlende Berechtigung: ${e.message}")
            } catch (e: Exception) {
                setzeStatus("Fehler: ${e.message}")
            }
        }
    }

    private fun verbinde(drucker: BluetoothDevice): BluetoothSocket {
        try {
            val s = drucker.createRfcommSocketToServiceRecord(SPP_UUID)
            s.connect()
            return s
        } catch (e1: Exception) {
            try {
                val s = drucker.createInsecureRfcommSocketToServiceRecord(SPP_UUID)
                s.connect()
                return s
            } catch (e2: Exception) {
                val m = drucker.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                val s = m.invoke(drucker, 1) as BluetoothSocket
                s.connect()
                return s
            }
        }
    }

    private fun findeDrucker(adapter: BluetoothAdapter): BluetoothDevice? {
        val gekoppelt = try { adapter.bondedDevices } catch (e: SecurityException) { null } ?: return null
        return gekoppelt.firstOrNull {
            val n = (it.name ?: "").uppercase()
            n.contains("SPP-R200") || n.contains("BIXOLON")
        } ?: gekoppelt.firstOrNull()
    }

    private fun setzeStatus(text: String) {
        runOnUiThread { status.text = text }
    }
}
