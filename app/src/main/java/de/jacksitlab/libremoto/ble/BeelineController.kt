/* LibreMoto companion app.
 * Copyright (C) 2026 jacksitlab. GPLv3.
 *
 * BeelineController — GATT client for the Beeline Moto II display.
 *
 * Protocol knowledge comes from the HCI capture of the official app 4.2.8704
 * (2026-12-05) plus live tests of this very client against firmware 4.3.996
 * (see /opt/data/beeline-analysis/ANALYSIS.md):
 *  - Service C5D70001…, TX C5D70002 (write-without-response), RX C5D70003
 *    (notify) + the standard battery characteristic (notified on change).
 *  - BONDING IS REQUIRED: the device initiates SMP pairing right after
 *    connect; without a bond the CCCD write fails (ATT 0x0E) and the device
 *    drops the link during service discovery. Just Works, no PIN.
 *  - After pairing the device STOPS ADVERTISING until disconnected.
 *  - DEFAULT MTU 23 — the official app never negotiates; keep it (chunk 18 B
 *    inside BeelineProto's framing).
 *  - One write in flight, pacing like BleController (same tablet-verified
 *    pacing-first design, no firmware gap logic needed here).
 */
package de.jacksitlab.libremoto.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import de.jacksitlab.libremoto.protocol.beeline.BeelineEncoder
import java.util.UUID

object BeelineUuid {
    const val NAME_PREFIX = "Moto II"
    val SVC: UUID = UUID.fromString("c5d70001-c45d-4f12-8693-7ef838e96446")
    val TX: UUID = UUID.fromString("c5d70002-c45d-4f12-8693-7ef838e96446")
    val RX: UUID = UUID.fromString("c5d70003-c45d-4f12-8693-7ef838e96446")
    val CCC: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
}

/** RX notification first bytes (community types.py, verified live). */
private object Rx {
    const val FIRMWARE_VERSION = 1
    const val HARDWARE_VERSION = 2
    const val DEVICE_UNIQUE_ID = 3
    const val USER_EVENT = 4
    const val POWER_STATUS = 5
    const val GYRO_CALIBRATION = 9
    const val MAC_ADDRESS = 10
    const val ORIENTATION = 11
}

class BeelineController(private val context: Context, log: (String) -> Unit) {

    private val log: (String) -> Unit = log
    // PROCESS-WIDE slot: every BeelineController instance shares it, so a
    // new controller (activity recreation, retry) closes the previous
    // client instead of stacking 2nd/3rd/4th GATT connections — four
    // simultaneous clients caused "prior command is not finished" rejects
    // and wedge-rebuild cascades (log 2026-12-07 18:20:51, clientIf 7-10).
    private val gatt = Companion.gattRef
    @Volatile var connected = false; private set
    @Volatile var onConnectionChanged: ((Boolean) -> Unit)? = null

    private var chTx: BluetoothGattCharacteristic? = null
    private var chRx: BluetoothGattCharacteristic? = null
    @Volatile private var cccdWritten = false

    val isReady: Boolean get() = connected && cccdWritten && chTx != null

    private val bt: BluetoothManager?
        get() = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val adapter: BluetoothAdapter?
        get() = bt?.adapter
    private val scanner get() = adapter?.bluetoothLeScanner

    // ---- TX queue: one write in flight, pacing-first (BleController design) --
    private object Tx {
        val queue = java.util.concurrent.ConcurrentLinkedQueue<ByteArray>()
        @Volatile var busy = false
        @Volatile var busySinceMs = 0L
        @Volatile var active = false
        @Volatile var rejects = 0
    }
    private val txThread = android.os.HandlerThread("LibreMoto-btx").apply { start() }
    private val txHandler = android.os.Handler(txThread.looper)
    private val TX_PACE_MS = 25L
    // how long a write may sit un-acked before we assume its callback is
    // lost: the tablet stack rejects "prior command is not finished" when
    // the pump writes again before onCharacteristicWrite arrives, which
    // cascaded into false wedge rebuilds at connect time (25 ms was too
    // eager while discovery/GATT ops are still settling)
    private val TX_ACK_GUARD_MS = 500L

    private fun enqueue(data: ByteArray) {
        if (!Tx.active) { log("beeline tx dropped (inactive)"); return }
        Tx.queue.add(data)
        pumpTx()
    }

    /** Sends a whole frame/block atomically: either all payloads are queued
     *  (previous block drained) or the block is skipped — blocks must never
     *  interleave (each starts with its own Map message; interleaving would
     *  corrupt the r9 chunk stream). */
    fun sendBlock(payloads: List<ByteArray>) {
        for (p in Tx.queue) {
            if (p.size > 1 && p[0] == 0x1F.toByte() && ((p[1].toInt() and 0xF0) shr 4) == 0) {
                // a Map message queued = a block in flight → skip this one
                log("beeline block skipped (previous still draining)")
                return
            }
        }
        payloads.forEach { enqueue(it) }
    }

    fun sendSingle(payload: ByteArray) = enqueue(payload)

    @Synchronized
    private fun pumpTx() {
        if (!Tx.active) { Tx.queue.clear(); return }
        while (true) {
            if (Tx.busy) {
                val since = System.currentTimeMillis() - Tx.busySinceMs
                if (since >= TX_ACK_GUARD_MS) {
                    // callback never arrived — recover and try the next
                    Tx.busy = false
                    log("beeline tx ack timeout (${since} ms) — continuing")
                } else {
                    txHandler.postDelayed({ pumpTx() }, TX_PACE_MS - since)
                    return
                }
            }
            val data = Tx.queue.peek() ?: return
            val g = gatt.get() ?: run { Tx.queue.clear(); return }
            val c = chTx ?: run { Tx.queue.clear(); return }
            Tx.queue.poll()
            Tx.busy = true
            Tx.busySinceMs = System.currentTimeMillis()
            try {
                c.value = data
                @Suppress("DEPRECATION")
                val ok = g.writeCharacteristic(c)
                if (!ok) {
                    Tx.busy = false
                    Tx.rejects++
                    if (Tx.rejects >= 5) {
                        log("beeline tx wedged (${Tx.rejects} rejects) — rebuilding connection")
                        Tx.active = false
                        Tx.queue.clear()
                        try { g.disconnect() } catch (_: Exception) {}
                    } else {
                        log("beeline tx rejected")
                    }
                    return
                }
                Tx.rejects = 0
            } catch (e: Exception) {
                Tx.busy = false
                log("beeline tx error: ${e.javaClass.simpleName} ${e.message ?: ""}")
            }
            return
        }
    }

    private fun onWriteDone() {
        if (Tx.busy) Tx.busy = false
        pumpTx()
    }

    // ---- bond receiver ------------------------------------------------
    private val bondReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (intent.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return
            val dev = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
            if (dev.address != pendingAddress) return
            when (intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)) {
                BluetoothDevice.BOND_BONDED -> {
                    log("beeline bonded — connecting")
                    connectGatt(dev)
                }
                BluetoothDevice.BOND_NONE -> {
                    log("beeline bonding failed/removed")
                    failPending("bonding failed")
                }
            }
        }
    }
    private var bondReceiverRegistered = false
    @Volatile private var pendingAddress: String? = null
    private var connectRunnable: Runnable? = null

    fun adapterState(): String = when {
        bt == null -> "BLE unavailable"
        adapter == null -> "no adapter"
        !adapter!!.isEnabled -> "bluetooth off"
        else -> "ready"
    }

    @Volatile private var activeScan: android.bluetooth.le.ScanCallback? = null

    @SuppressLint("MissingPermission")
    fun stopScan() {
        val a = adapter ?: return
        activeScan?.let { cb ->
            try { a.bluetoothLeScanner.stopScan(cb) } catch (_: Exception) {}
            activeScan = null
        }
    }

    @SuppressLint("MissingPermission")
    fun startScan(onFound: (name: String, address: String) -> Unit) {
        val a = adapter
        if (a == null || !a.isEnabled) { log("beeline scan: adapter off"); return }
        stopScan()   // never two scans at once (Android caps concurrent scans)
        try {
            val cb = object : android.bluetooth.le.ScanCallback() {
                override fun onScanResult(type: Int, res: android.bluetooth.le.ScanResult) {
                    val name = res.scanRecord?.deviceName ?: res.device.name
                    if (name != null && name.startsWith(BeelineUuid.NAME_PREFIX)) {
                        stopScan()
                        log("beeline found: $name (${res.device.address}) rssi=${res.rssi}")
                        onFound(name, res.device.address)
                    }
                }
            }
            activeScan = cb
            a.bluetoothLeScanner.startScan(cb)
            log("beeline scanning for '${BeelineUuid.NAME_PREFIX}'")
        } catch (e: Exception) {
            log("beeline scan failed: ${e.message}")
        }
    }

    /** Bond if needed, then connect. The Moto II pairs Just Works — no PIN
     *  dialog appears for NoInputNoOutput ↔ keyboard-less phones. */
    @SuppressLint("MissingPermission")
    fun connect(address: String) {
        val a = adapter
        if (a == null || !a.isEnabled) { log("beeline connect: adapter off"); return }
        val dev = a.getRemoteDevice(address)
        pendingAddress = address
        if (!bondReceiverRegistered) {
            context.registerReceiver(bondReceiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED))
            bondReceiverRegistered = true
        }
        if (dev.bondState == BluetoothDevice.BOND_BONDED) {
            connectGatt(dev)
        } else {
            log("beeline bonding (required by the device)…")
            try {
                dev.createBond()
            } catch (e: Exception) {
                log("beeline createBond failed: ${e.message}")
                failPending("createBond")
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectGatt(dev: BluetoothDevice) {
        // close any previous client FIRST (own rebuilds AND other controller
        // instances from activity recreations)
        gatt.getAndSet(null)?.let { old ->
            try { old.disconnect() } catch (_: Exception) {}
            try { old.close() } catch (_: Exception) {}
            log("beeline previous gatt closed")
        }
        connected = false
        chTx = null
        chRx = null
        cccdWritten = false
        val g = dev.connectGatt(context, false, gattCb, BluetoothDevice.TRANSPORT_LE)
        gatt.set(g)
    }

    private fun failPending(reason: String) {
        pendingAddress = null
        log("beeline connect aborted: $reason")
    }

    private val gattCb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    log("beeline connected (status=$status)")
                    // NO MTU request: the official app stays at 23 and our
                    // framing is tuned to it.
                    try { g.discoverServices() } catch (e: SecurityException) { log("beeline discover perm") }
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    connected = false
                    cccdWritten = false
                    onConnectionChanged?.invoke(false)
                    Tx.active = false
                    Tx.queue.clear()
                    log("beeline disconnected (status=$status)")
                    g.close()
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val svc = g.getService(BeelineUuid.SVC)
            if (svc == null) {
                log("beeline transmission service not found (bonded? advertised?)")
                return
            }
            chTx = svc.getCharacteristic(BeelineUuid.TX)
            chRx = svc.getCharacteristic(BeelineUuid.RX)
            if (chTx == null || chRx == null) {
                log("beeline TX/RX characteristics missing")
                return
            }
            connected = true
            log("beeline service ready (bond state handles encryption)")
            subscribeRx(g)
        }

        private fun subscribeRx(g: BluetoothGatt) {
            val c = chRx ?: return
            try {
                g.setCharacteristicNotification(c, true)
                c.getDescriptor(BeelineUuid.CCC)?.let { d ->
                    @Suppress("DEPRECATION")
                    d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    @Suppress("DEPRECATION")
                    g.writeDescriptor(d)
                }
            } catch (e: Exception) {
                log("beeline subscribe failed: $e")
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            if (d.uuid == BeelineUuid.CCC && status == 0) {
                cccdWritten = true
                Tx.active = true
                log("beeline RX subscribed — link ready")
                // handshake + app state (replies arrive as notifications)
                BeelineEncoder.handshake(null).forEach { enqueue(it) }
                onConnectionChanged?.invoke(true)
            } else if (d.uuid == BeelineUuid.CCC) {
                log("beeline CCCD write failed status=$status (bond missing?)")
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (status != 0) log("beeline write status=$status ${c.uuid}")
            onWriteDone()
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (c.uuid == BeelineUuid.RX) c.value?.let { decodeRx(it) }
        }
    }

    /** Minimal RX decode for the log — device events are gold while riding
     *  (button presses, screen changes, battery). */
    private fun decodeRx(v: ByteArray) {
        if (v.isEmpty()) return
        val hexTail = v.drop(1).joinToString("") { "%02X".format(it) }
        when (v[0].toInt()) {
            Rx.FIRMWARE_VERSION -> log("beeline fw: ${v.getOrNull(1)}.${v.getOrNull(2)}.${(v[3].toInt() and 0xFF) shl 8 or (v[4].toInt() and 0xFF)}")
            Rx.HARDWARE_VERSION -> log("beeline hw: product=${v.getOrNull(2)} rev=${v.getOrNull(3)}")
            Rx.DEVICE_UNIQUE_ID -> log("beeline uid: $hexTail")
            Rx.POWER_STATUS -> log("beeline power: ${v.getOrNull(1)}% (${v.getOrNull(2)}) ${v.getOrNull(3)}${v.getOrNull(4)} mV")
            Rx.ORIENTATION -> log("beeline orientation: ${v.getOrNull(1)}")
            Rx.USER_EVENT -> {
                val ev = v.getOrNull(1)?.toInt() ?: -1
                when (ev) {
                    3 -> log("beeline event: screen change loop=${v.getOrNull(2)} screen=${v.getOrNull(3)}")
                    5 -> log("beeline event: button short screen=${v.getOrNull(3)} btn=${v.getOrNull(4)}")
                    6 -> log("beeline event: button long screen=${v.getOrNull(3)} btn=${v.getOrNull(4)}")
                    10 -> log("beeline event: waypoint skip")
                    11 -> log("beeline event: REQUEST_START_RIDE")
                    else -> log("beeline event: type=$ev ${v.drop(2).joinToString("") { "%02X".format(it) }}")
                }
            }
            else -> log("beeline rx 0x${"%02X".format(v[0])}: $hexTail")
        }
    }

    fun disconnect() {
        Tx.active = false
        Tx.queue.clear()
        if (bondReceiverRegistered) {
            try { context.unregisterReceiver(bondReceiver) } catch (_: Exception) {}
            bondReceiverRegistered = false
        }
        gatt.get()?.let { g ->
            try { g.disconnect() } catch (_: Exception) {}
            g.close()
        }
        gatt.set(null)
        connected = false
        cccdWritten = false
        log("beeline closed")
    }

    companion object {
        /** Process-wide GATT slot (see the field comment above). */
        private val gattRef =
            java.util.concurrent.atomic.AtomicReference<BluetoothGatt?>()
    }
}
