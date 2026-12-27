package com.pendantcompanion.ble

import android.bluetooth.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Owns one GATT connection to the pendant. Ported from the verified reference
 * (MAkcanca/pendant-cli ble.py):
 *
 * - The pendant requires an encrypted/authenticated link before it accepts
 *   writes to 632de002 (otherwise GATT error 5, Insufficient Authentication).
 *   Bonding happens WHILE the connection is open, then we reconnect so the
 *   stack brings the link up encrypted. Standalone createBond() without a
 *   connection is refused by the pendant.
 * - Write mode follows the characteristic's actual properties (some builds
 *   expose only write-without-response).
 * - Writes are serialized; with write-without-response a short fallback timer
 *   keeps the queue moving when no callback arrives.
 */
class PendantGattClient(
    private val context: Context,
    private val listener: Listener,
) {
    interface Listener {
        fun onReady(mtu: Int)
        fun onNotify(data: ByteArray)
        fun onClosed(reason: String)
    }

    private var gatt: BluetoothGatt? = null
    private var device: BluetoothDevice? = null
    private val writeQueue = ArrayDeque<ByteArray>()
    private val writing = AtomicBoolean(false)
    private var closed = false
    private var bondRequested = false
    private var bondReconnecting = false
    private var bondEarly = false
    private var bondRetryUsed = false
    private var bondReceiver: BroadcastReceiver? = null
    private var linkUp = false
    private var ready = false
    private var pendingBond = false
    private var reconnectQueued = false
    private var reconnectAttempts = 0
    private var reconnectRunnable: Runnable? = null
    private var watchdog: Runnable? = null
    private val MAX_RECONNECTS = 4
    private val handler = Handler(Looper.getMainLooper())
    @Volatile var negotiatedMtu: Int = 23
        private set
    private val writesSent = java.util.concurrent.atomic.AtomicLong(0)
    private val notifyCount = java.util.concurrent.atomic.AtomicLong(0)

    fun writesSentCount(): Long = writesSent.get()
    fun notifyCountTotal(): Long = notifyCount.get()

    @Volatile private var lastNotifyHex: String = ""
    @Volatile private var lastWriteStatus: Int = Int.MIN_VALUE
    @Volatile private var cccdStatus: Int = Int.MIN_VALUE

    fun diagnostics(): String {
        val last = if (lastWriteStatus == Int.MIN_VALUE) "n/a" else lastWriteStatus.toString()
        val cccd = if (cccdStatus == Int.MIN_VALUE) "n/a" else cccdStatus.toString()
        val reply = if (lastNotifyHex.isEmpty()) "" else ", last reply " + lastNotifyHex
        return "sent " + writesSent.get() + " writes (last status " + last + "), got " + notifyCount.get() + " replies" + reply + " [notify-sub status " + cccd + "]"
    }

    fun connect(device: BluetoothDevice) {
        this.device = device
        closed = false
        linkUp = false
        ready = false
        pendingBond = false
        reconnectQueued = false
        reconnectAttempts = 0
        disarmWatchdog()
        gatt = if (Build.VERSION.SDK_INT >= 23) {
            device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        } else {
            device.connectGatt(context, false, callback)
        }
    }

    private fun reconnect() {
        reconnectQueued = false
        val d = device ?: return
        closed = false
        linkUp = false
        gatt = d.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        armWatchdog()
    }

    /**
     * Drop the current link and re-connect after [delayMs] ms, replacing any
     * reconnect already queued (last one wins). Used for the expected link
     * drops around bonding and for bond retries.
     */
    private fun queueReconnect(delayMs: Long) {
        reconnectRunnable?.let { handler.removeCallbacks(it) }
        val r = Runnable {
            reconnectRunnable = null
            reconnectQueued = false
            reconnect()
        }
        reconnectRunnable = r
        reconnectQueued = true
        if (!closed) {
            bondReconnecting = true
            closeGatt()
        }
        handler.postDelayed(r, delayMs)
    }

    /**
     * Watchdog for pairing setup. Stage 1 (8 s): if the bond is still stuck in
     * BONDING, the pendant is not answering the pairing handshake; cancel it so
     * the bond receiver sees BOND_NONE and either retries cleanly or reports
     * the rejection reason. Stage 2 (12 s later): report honestly.
     */
    private fun armWatchdog() {
        disarmWatchdog()
        val r = Runnable {
            watchdog = null
            if (ready || closed) return@Runnable
            val bs = device?.bondState ?: BluetoothDevice.BOND_NONE
            if (bs == BluetoothDevice.BOND_BONDING) {
                cancelBondQuietly(device)
                val r2 = Runnable {
                    watchdog = null
                    if (ready || closed) return@Runnable
                    val bs2 = device?.bondState ?: BluetoothDevice.BOND_NONE
                    closeGatt()
                    listener.onClosed("Pairing stalled with the pendant (bond state " + bondStateName(bs2) + "). If a pairing prompt appeared, accept it, then run setup again")
                }
                watchdog = r2
                handler.postDelayed(r2, 12000)
            } else {
                closeGatt()
                listener.onClosed("Pendant connection stalled during pairing (bond state " + bondStateName(bs) + ")")
            }
        }
        watchdog = r
        handler.postDelayed(r, 8000)
    }

    private fun disarmWatchdog() {
        watchdog?.let { handler.removeCallbacks(it) }
        watchdog = null
    }

    private fun bondStateName(s: Int): String = when (s) {
        BluetoothDevice.BOND_BONDED -> "bonded"
        BluetoothDevice.BOND_BONDING -> "pairing"
        else -> "not bonded"
    }

    fun send(data: ByteArray): Boolean {
        if (closed) return false
        synchronized(writeQueue) { writeQueue.addLast(data) }
        drain()
        return true
    }

    fun disconnect(reason: String) {
        closeGatt()
        listener.onClosed(reason)
    }

    private fun drain() {
        if (!writing.compareAndSet(false, true)) return
        val next = synchronized(writeQueue) { writeQueue.removeFirstOrNull() }
        if (next == null) {
            writing.set(false)
            return
        }
        val g = gatt
        val ch = g?.getService(PendantUuids.SERVICE)?.getCharacteristic(PendantUuids.WRITE)
        if (g == null || ch == null) {
            writing.set(false)
            closeGatt()
            listener.onClosed("Write characteristic missing; connection unusable")
            return
        }
        val noResponse =
            (ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) == 0 &&
            (ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
        ch.writeType = if (noResponse) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }
        ch.value = next
        writesSent.incrementAndGet()
        if (!g.writeCharacteristic(ch)) {
            writing.set(false)
            closeGatt()
            listener.onClosed("GATT write rejected by the stack")
            return
        }
        if (noResponse) {
            handler.postDelayed({
                if (writing.compareAndSet(true, false)) drain()
            }, 120)
        }
    }

    private fun closeGatt() {
        closed = true
        try { gatt?.disconnect() } catch (_: Exception) {}
        try { gatt?.close() } catch (_: Exception) {}
        gatt = null
    }

    private fun startBond(d: BluetoothDevice) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (i.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return
                val dd = i.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
                if (dd.address != d.address) return
                when (dd.bondState) {
                    BluetoothDevice.BOND_BONDED -> {
                        context.unregisterReceiver(this); bondReceiver = null
                        pendingBond = false
                        // Reconnect so the stack brings the link up encrypted.
                        queueReconnect(300)
                    }
                    BluetoothDevice.BOND_NONE -> {
                        context.unregisterReceiver(this); bondReceiver = null
                        pendingBond = false
                        val why = i.getIntExtra("android.bluetooth.device.extra.REASON", -999)
                        val r = bondReasonText(why)
                        if (!bondRetryUsed) {
                            // One clean retry: drop any stale bond the phone still
                            // holds (a migrated or half-cleared pairing makes the
                            // pendant refuse a new one), then reconnect and pair
                            // early, before any GATT work.
                            bondRetryUsed = true
                            bondRequested = false
                            removeBondQuietly(d)
                            handler.postDelayed({ bondEarly = true; queueReconnect(600) }, 200)
                        } else {
                            closeGatt()
                            listener.onClosed("Pendant refused pairing (bond rejected" + r + ")")
                        }
                    }
                }
            }
        }
        pendingBond = true
        armWatchdog()
        bondReceiver = receiver
        context.registerReceiver(receiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED))
        if (!d.createBond()) {
            context.unregisterReceiver(receiver); bondReceiver = null
            closeGatt()
            listener.onClosed("Phone refused to start pairing")
        }
    }

    private fun bondReasonText(reason: Int): String {
        // Stack reason codes from ACTION_BOND_STATE_CHANGED's hidden extra;
        // best-effort labels, the raw number is always included.
        return when (reason) {
            1 -> ", reason 1 (auth failed)"
            2 -> ", reason 2 (pendant refused the pairing request)"
            3 -> ", reason 3 (pendant dropped the link during pairing)"
            4 -> ", reason 4 (discovery)"
            5 -> ", reason 5 (pairing timed out)"
            6 -> ", reason 6 (pairing aborted)"
            -999 -> ""
            else -> ", reason " + reason
        }
    }

    private fun removeBondQuietly(d: BluetoothDevice) {
        try {
            if (d.bondState != BluetoothDevice.BOND_NONE) {
                val m = BluetoothDevice::class.java.getMethod("removeBond")
                m.isAccessible = true
                m.invoke(d)
            }
        } catch (_: Exception) {}
    }

    private fun cancelBondQuietly(d: BluetoothDevice?) {
        if (d == null) return
        try {
            val m = BluetoothDevice::class.java.getMethod("cancelBondProcess")
            m.isAccessible = true
            m.invoke(d)
        } catch (_: Exception) {
            try {
                val m = BluetoothDevice::class.java.getMethod("removeBond")
                m.isAccessible = true
                m.invoke(d)
            } catch (_: Exception) {}
        }
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    linkUp = true
                    disarmWatchdog()
                    val d0 = device
                    if (bondEarly && d0 != null && d0.bondState != BluetoothDevice.BOND_BONDED && !bondRequested) {
                        // Retry path: pair before any GATT work (MTU, discovery,
                        // subscribe). Some stacks refuse a bond requested after a
                        // descriptor write is already pending.
                        bondRequested = true
                        startBond(d0)
                    } else {
                        g.requestMtu(498)
                    }
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    if (closed) return
                    if (bondReconnecting) {
                        bondReconnecting = false
                        return
                    }
                    val bs = device?.bondState ?: BluetoothDevice.BOND_NONE
                    // The stack tears the LE link down around bonding (HCI 0x16,
                    // "terminated by local host": status 22). While a pairing is
                    // in flight or freshly bonded that drop is expected: wait for
                    // the bond outcome or reconnect with a backoff instead of
                    // reporting a failure.
                    if (!ready && reconnectAttempts < MAX_RECONNECTS &&
                        (pendingBond || bs == BluetoothDevice.BOND_BONDING || bs == BluetoothDevice.BOND_BONDED)
                    ) {
                        reconnectAttempts++
                        queueReconnect(400L * reconnectAttempts)
                        return
                    }
                    val extra = if (reconnectAttempts > 0) " after " + reconnectAttempts + " reconnect tries" else ""
                    val reason = "Disconnected (status $status, bond state " + bondStateName(bs) + ")" + extra
                    closeGatt()
                    listener.onClosed(reason)
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            negotiatedMtu = mtu
            // Throughput requests: high connection priority (short interval,
            // what bulk page transfers want) plus 2M PHY when the pendant
            // supports it. Both are silent no-ops if refused.
            try {
                g.requestConnectionPriority(
                    android.bluetooth.BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                g.setPreferredPhy(
                    android.bluetooth.BluetoothDevice.PHY_LE_2M_MASK,
                    android.bluetooth.BluetoothDevice.PHY_LE_2M_MASK,
                    android.bluetooth.BluetoothDevice.PHY_OPTION_NO_PREFERRED)
            } catch (_: Exception) {}
            if (!g.discoverServices()) {
                closeGatt()
                listener.onClosed("Service discovery could not start")
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                closeGatt()
                listener.onClosed("Service discovery failed (status $status)")
                return
            }
            val service = g.getService(PendantUuids.SERVICE)
            val notify = service?.getCharacteristic(PendantUuids.NOTIFY)
            if (service == null || notify == null) {
                closeGatt()
                listener.onClosed("Pendant service or notify characteristic not found; this may not be an LS-PT-01")
                return
            }
            if (!g.setCharacteristicNotification(notify, true)) {
                closeGatt()
                listener.onClosed("Could not enable notifications")
                return
            }
            val cccd = notify.getDescriptor(PendantUuids.CCCD)
            if (cccd == null) {
                closeGatt()
                listener.onClosed("Notify descriptor missing")
                return
            }
            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            cccdStatus = -99
            if (!g.writeDescriptor(cccd)) {
                closeGatt()
                listener.onClosed("Could not subscribe to pendant notifications")
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            cccdStatus = status
            if (status != BluetoothGatt.GATT_SUCCESS) {
                closeGatt()
                listener.onClosed("Subscription failed (status $status)")
                return
            }
            val d = device
            if (d != null && d.bondState != BluetoothDevice.BOND_BONDED && !bondRequested) {
                // Mirror the verified reference order: MTU + discovery +
                // subscription first, THEN bond over the live connection.
                bondRequested = true
                startBond(d)
            } else {
                ready = true
                reconnectAttempts = 0
                disarmWatchdog()
                listener.onReady(negotiatedMtu)
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            lastWriteStatus = status
            if (status != BluetoothGatt.GATT_SUCCESS) {
                writing.set(false)
                closeGatt()
                listener.onClosed("Write failed (status $status). " + diagnostics())
                return
            }
            writing.set(false)
            drain()
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (c.uuid == PendantUuids.NOTIFY) {
                notifyCount.incrementAndGet()
                val v = c.value ?: ByteArray(0)
                if (v.isNotEmpty()) lastNotifyHex = v.take(12).joinToString("") { "%02x".format(it) }
                listener.onNotify(v)
            }
        }
    }

    fun release() {
        closed = true
        disarmWatchdog()
        reconnectRunnable?.let { handler.removeCallbacks(it) }
        reconnectRunnable = null
        bondReceiver?.let { try { context.unregisterReceiver(it) } catch (_: Exception) {} }
        bondReceiver = null
        closeGatt()
    }
}
