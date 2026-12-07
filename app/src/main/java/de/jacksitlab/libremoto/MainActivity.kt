package de.jacksitlab.libremoto

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View


import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import de.jacksitlab.libremoto.ble.BleController
import de.jacksitlab.libremoto.bridge.NavSourceFactory
import de.jacksitlab.libremoto.bridge.SourceKind

/** Minimalist start screen: logo, connection status, auto-connect.
 *  Everything else lives in the menu (maps view, log) — no manual
 *  send/stream buttons: the stream starts automatically once BLE is
 *  connected and OsmAnd navigation is active. */
class MainActivity : AppCompatActivity() {

    private lateinit var ble: BleController
    private lateinit var beeline: de.jacksitlab.libremoto.ble.BeelineController
    private lateinit var bleStatus: TextView
    private lateinit var bleDetail: TextView
    private lateinit var retryBtn: Button
    private lateinit var mapStatus: TextView
    private lateinit var logView: TextView
    private lateinit var logToggle: TextView
    private lateinit var displayBtn: Button
    private var logVisible = false

    private val main = Handler(Looper.getMainLooper())
    private var connectAttempts = 0
    private var retryRunnable: Runnable? = null

    // ---- display type (ESP32 board vs Beeline Moto II) ------------------
    // The Beeline path swaps the BLE client AND the encoder (1 Hz protobuf
    // blocks instead of 5 Hz JSON+frames). Persisted; toggling tears the
    // stream down and reconnects with the other controller.
    private val prefs by lazy { getSharedPreferences("libremoto", MODE_PRIVATE) }
    private var useBeeline = false

    companion object {
        const val REQ_PERMS = 42
        const val CONNECT_TIMEOUT_MS = 15_000L
        private val PERMS = if (android.os.Build.VERSION.SDK_INT >= 31)
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
            )
        else
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

        /** Notification permission (Android 13+): without it the
         *  StreamService foreground notification is invisible, so the
         *  user cannot see or stop the stream from the shade. */
        private fun notifPerm(): Array<String> =
            if (android.os.Build.VERSION.SDK_INT >= 33)
                arrayOf(Manifest.permission.POST_NOTIFICATIONS)
            else emptyArray()
    }

    private val logListener: (String) -> Unit = { line -> renderLog(line) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        ble = BleController(this, resources) { line -> AppLog.append(line) }
        beeline = de.jacksitlab.libremoto.ble.BeelineController(this) { line -> AppLog.append(line) }
        useBeeline = prefs.getString("display", "esp32") == "beeline"

        bleStatus = findViewById(R.id.ble_status)
        bleDetail = findViewById(R.id.ble_detail)
        retryBtn = findViewById(R.id.btn_retry)
        mapStatus = findViewById(R.id.map_status)
        logView = findViewById(R.id.log)
        logToggle = findViewById(R.id.log_toggle)
        displayBtn = findViewById(R.id.btn_display)

        retryBtn.setOnClickListener { autoConnect() }
        logToggle.setOnClickListener { toggleLog() }
        displayBtn.setOnClickListener { toggleDisplay() }

        // Menu (⋮) top right: classic PopupMenu — deterministic
        // visible regardless of theme (the toolbar variant only ever
        // showed the title, never the three dots).
        findViewById<TextView>(R.id.menu_btn).setOnClickListener { anchor ->
            val pm = android.widget.PopupMenu(this, anchor)
            pm.menuInflater.inflate(R.menu.menu_main, pm.menu)
            pm.setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    R.id.menu_maps -> { startActivity(Intent(this, MapsActivity::class.java)); true }
                    R.id.menu_log -> { toggleLog(); true }
                    else -> false
                }
            }
            pm.show()
        }

        // Build stamp: which code is installed? (git describe at build time)
        findViewById<TextView>(R.id.build_id).text = BuildStamp.id(this)

        // connection state → UI (both controllers report into the same renderer;
        // only the active one ever connects)
        ble.onConnectionChanged = { connected ->
            main.post {
                if (!useBeeline) renderConnection(connected)
                if (!connected && StreamService.running && !useBeeline) {
                    StreamService.stop(this)
                }
            }
        }
        beeline.onConnectionChanged = { connected ->
            main.post {
                if (useBeeline) renderConnection(connected)
                if (!connected && StreamService.running && useBeeline) {
                    StreamService.stop(this)
                    // the wedge rebuild in the controller only DISCONNECTS;
                    // nothing reconnects on its own — rescan + connect here
                    // (the device re-advertises once it is disconnected)
                    autoConnect()
                }
            }
        }

        ensurePerms()
        AppLog.subscribe(logListener)
        renderDisplayBtn()
        autoConnect()
    }

    // ---- connection -------------------------------------------------

    /** The display-typed controller that is allowed to connect. */
    private val activeIsReady: Boolean
        get() = if (useBeeline) beeline.isReady else ble.isReady

    private fun toggleDisplay() {
        useBeeline = !useBeeline
        prefs.edit().putString("display", if (useBeeline) "beeline" else "esp32").apply()
        renderDisplayBtn()
        // full teardown + reconnect with the other controller
        retryRunnable?.let { main.removeCallbacks(it) }
        retryRunnable = null
        if (StreamService.running) StreamService.stop(this)
        ble.disconnect()
        beeline.disconnect()
        connectAttempts = 0
        renderConnection(false)
        autoConnect()
    }

    private fun renderDisplayBtn() {
        displayBtn.text = getString(
            R.string.display_toggle,
            getString(if (useBeeline) R.string.display_beeline else R.string.display_esp32))
    }

    private fun autoConnect() {
        // cancel any pending retry — one connect cycle at a time
        retryRunnable?.let { main.removeCallbacks(it) }
        retryRunnable = null
        connectAttempts++
        retryBtn.visibility = View.GONE
        bleStatus.text = getString(R.string.ble_searching)
        bleDetail.text = getString(R.string.ble_attempt, connectAttempts)
        if (useBeeline) {
            beeline.startScan { _, address ->
                main.post {
                    bleStatus.text = getString(R.string.ble_status_connecting)
                    beeline.connect(address)
                }
            }
        } else {
            ble.startScan { _, address ->
                main.post {
                    bleStatus.text = getString(R.string.ble_status_connecting)
                    ble.connect(address)
                }
            }
        }
        // timeout: no connection after N s → retry (with backoff: the ESP32
        // may still hold a PHANTOM connection after Android dropped it —
        // it cannot advertise until its own supervision timeout fires
        // (seconds). Blind rescanning during that window finds nothing.
        val r = Runnable {
            if (!activeIsReady) {
                renderConnection(false)
                // auto-retry with growing delay: 3 s, 6 s, 12 s … capped 30 s
                val delay = (3000L * (1 shl (connectAttempts - 1).coerceAtMost(4)))
                    .coerceAtMost(30_000L)
                retryBtn.visibility = View.VISIBLE
                retryBtn.text = getString(R.string.btn_retry_auto, (delay / 1000).toInt())
                val rr = Runnable {
                    if (!activeIsReady && retryBtn.visibility == View.VISIBLE) autoConnect()
                }
                retryRunnable = rr
                main.postDelayed(rr, delay)
            }
        }
        main.postDelayed(r, CONNECT_TIMEOUT_MS)
    }

    private fun renderConnection(connected: Boolean) {
        if (connected) {
            bleStatus.text = getString(R.string.ble_connected)
            bleDetail.text = ""
            retryBtn.visibility = View.GONE
            startStreamIfReady()
        } else {
            bleStatus.text = getString(R.string.ble_not_connected)
            val state = if (useBeeline) beeline.adapterState() else ble.adapterState()
            bleDetail.text = if (state.contains(getString(R.string.ble_adapter_off))) getString(R.string.ble_off) else getString(R.string.ble_not_found)
            retryBtn.visibility = View.VISIBLE
        }
    }

    private fun startStreamIfReady() {
        if (StreamService.running) return
        if (useBeeline) {
            if (!beeline.isReady) return
            StreamService.startBeeline(this, beeline, navSource)
        } else {
            if (!ble.isReady) return
            StreamService.start(this, ble, navSource, mapOn = true)
        }
    }

    // The nav source: OsmAnd only (Mock removed from the UI; the factory
    // still supports it for tests).
    private val navSource by lazy {
        val s = NavSourceFactory.create(SourceKind.OsmAnd, this, resources) { line -> AppLog.append(line) }
        (s as? de.jacksitlab.libremoto.bridge.OsmAndNavSource)?.attachMapManager(
            (application as LibreMotoApp).mapManager)
        s.start()
        s
    }

    // ---- log --------------------------------------------------------

    private fun toggleLog() {
        logVisible = !logVisible
        logView.visibility = if (logVisible) View.VISIBLE else View.GONE
        logToggle.text = if (logVisible) getString(R.string.log_close) else getString(R.string.log_open)
        if (logVisible) logView.text = AppLog.history().joinToString("\n")
    }

    private fun renderLog(line: String) {
        if (!logVisible) return
        logView.text = AppLog.history().takeLast(60).joinToString("\n")
    }

    // ---- permissions ------------------------------------------------

    private fun ensurePerms() {
        val wanted = PERMS + notifPerm()
        val missing = wanted.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), REQ_PERMS)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (requestCode == REQ_PERMS) {
            val granted = grantResults.all { it == PackageManager.PERMISSION_GRANTED }
            if (granted) autoConnect()
        }
    }

    // ---- lifecycle ---------------------------------------------------

    override fun onResume() {
        super.onResume()
        renderConnection(activeIsReady)
        // keep the map status line fresh
        val mm = (application as LibreMotoApp).mapManager
        mapStatus.text = if (mm.loadedRegions().isEmpty()) getString(R.string.maps_none)
        else getString(R.string.maps_installed, mm.loadedRegions().keys.joinToString())
    }

    override fun onDestroy() {
        AppLog.unsubscribe(logListener)
        super.onDestroy()
    }
}
