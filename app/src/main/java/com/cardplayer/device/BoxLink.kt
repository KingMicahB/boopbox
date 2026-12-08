package com.cardplayer.device

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * The Bluetooth LE link to the box (device/firmware/boopbox/link.h): a serial line (the "Nordic UART" service)
 * carrying one JSON object per line in each direction.
 *
 * [open] asks Android to connect whenever the box is in reach and to keep doing so: the connection comes and
 * goes by itself (the box turns Bluetooth off while it naps, and while its Wi-Fi hotspot is open). Each time it
 * comes up, the phone signs in with the box's secret; [signedIn] says when commands can be sent.
 */
@SuppressLint("MissingPermission") // every entry point checks [hasPermission] first
class BoxLink(private val context: Context, private val scope: CoroutineScope, private val onEvent: (JsonObject) -> Unit) {
    companion object {
        private const val TAG = "BoxLink"
        val SERVICE: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        /** Phone to box. */
        val RX: UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
        /** Box to phone. */
        val TX: UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
        private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        fun permissions(): Array<String> =
            // The box's address comes with the pairing, so no scanning (and no location) is needed.
            if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_CONNECT) else emptyArray()

        fun hasPermission(context: Context): Boolean = permissions().all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private val json = Json { ignoreUnknownKeys = true }
    private var box: PairedBox? = null
    private var gatt: BluetoothGatt? = null
    private var mtu = 23
    /** This connection has been set up (the box is being listened to and has been greeted). */
    @Volatile
    private var talking = false
    /** The connection being made is a quick, direct one: if it fails or is lost, go back to waiting patiently. */
    private var directTry = false
    private val opLock = Mutex()
    private val sendLock = Mutex()
    private var pendingOp: CompletableDeferred<Boolean>? = null
    private val nextId = AtomicInteger(1)
    private val waiting = ConcurrentHashMap<Int, CompletableDeferred<JsonObject>>()
    private val incoming = ByteArrayOutputStream()
    private var myNonce = ByteArray(16)
    private var boxNonce = ByteArray(16)
    /** GATT callbacks hand their work to one coroutine, in order, so nothing slow runs on Android's Bluetooth thread. */
    private val steps = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    private val _connected = MutableStateFlow(false)
    /** A Bluetooth connection to the box is up (not yet necessarily signed in). */
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private val _rssi = MutableStateFlow<Int?>(null)
    /** How strongly the phone hears the box over Bluetooth, in dBm (asked every few seconds); null = not connected. */
    val rssi: StateFlow<Int?> = _rssi.asStateFlow()

    private val _signedIn = MutableStateFlow(false)
    /** The box has accepted this phone: commands can be sent. */
    val signedIn: StateFlow<Boolean> = _signedIn.asStateFlow()

    init {
        scope.launch {
            while (true) {
                delay(3000)
                if (_connected.value) {
                    try {
                        gatt?.readRemoteRssi()
                    } catch (_: SecurityException) {
                    }
                }
            }
        }
        scope.launch {
            for (step in steps) {
                try {
                    step()
                } catch (e: Exception) {
                    BoxLog.trouble(TAG, "step failed", e)
                }
            }
        }
    }

    /**
     * Starts (or keeps) trying to reach [paired]. False = Bluetooth is off or the app may not use it.
     * With [now], a connection that is not up yet is tried again straight away (the grown-up has just opened the
     * app, or tapped the phone on the box): Android's own waiting in the background can take a minute to notice
     * a box that has come into reach.
     */
    fun open(paired: PairedBox, now: Boolean = false): Boolean {
        if (!hasPermission(context)) return false
        // (A box that has only been given another name is still the same box: keep its connection.)
        val same = box?.let { it.bluetoothAddress == paired.bluetoothAddress && it.secretHex == paired.secretHex } == true
        if (same && gatt != null && (_connected.value || !now)) {
            box = paired
            return true
        }
        close()
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return false
        if (!adapter.isEnabled) return false
        val device = try {
            adapter.getRemoteDevice(paired.bluetoothAddress)
        } catch (_: IllegalArgumentException) {
            return false
        }
        box = paired
        connect(device, direct = now)
        return gatt != null
    }

    /**
     * [direct]: one quick try, which gives up after half a minute (then the patient way takes over). Otherwise
     * Android connects whenever the box is heard, now and after every loss of the connection.
     */
    private fun connect(device: BluetoothDevice, direct: Boolean) {
        directTry = direct
        gatt = device.connectGatt(context, !direct, callback, BluetoothDevice.TRANSPORT_LE)
        BoxLog.note(TAG, if (direct) "connecting to ${box?.name}" else "waiting for ${box?.name}")
    }

    fun close() {
        _connected.value = false
        _signedIn.value = false
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (_: Exception) {
        }
        gatt = null
        box = null
        failWaiting()
    }

    private fun failWaiting() {
        pendingOp?.complete(false)
        waiting.values.forEach { it.completeExceptionally(IllegalStateException("the box went out of reach")) }
        waiting.clear()
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                BoxLog.note(TAG, "connected")
                _connected.value = true
                talking = false
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                BoxLog.note(TAG, "disconnected (status $status)")
                _connected.value = false
                _signedIn.value = false
                _rssi.value = null
                failWaiting()
                // A patient connection keeps waiting for the box by itself. A direct one is over: wait patiently now.
                if (directTry && g == gatt) {
                    val device = g.device
                    g.close()
                    connect(device, direct = false)
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS || g.getService(SERVICE) == null) {
                Log.w(TAG, "the box's service is not there (status $status)")
                return
            }
            if (!g.requestMtu(247)) steps.trySend { start(g) }
            // Some phones never say how the question about bigger packets went: start anyway after a moment.
            scope.launch {
                delay(2500)
                steps.trySend { start(g) }
            }
        }

        override fun onReadRemoteRssi(g: BluetoothGatt, rssi: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS && _connected.value) _rssi.value = rssi
        }

        override fun onMtuChanged(g: BluetoothGatt, newMtu: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) mtu = newMtu
            steps.trySend { start(g) }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            pendingOp?.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            pendingOp?.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            if (c.uuid == TX) onBytes(value)
        }

        @Deprecated("Android 12 and older")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT < 33 && c.uuid == TX) onBytes(c.value ?: return)
        }
    }

    /** A fresh connection: listen to the box, then say hi (its answer starts the sign-in). */
    private suspend fun start(g: BluetoothGatt) {
        if (talking || g != gatt || !_connected.value) return
        talking = true
        val tx = g.getService(SERVICE)?.getCharacteristic(TX) ?: return
        g.setCharacteristicNotification(tx, true)
        val cccd = tx.getDescriptor(CCCD) ?: return
        if (!writeDescriptor(g, cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)) {
            Log.w(TAG, "could not listen to the box")
            return
        }
        synchronized(incoming) { incoming.reset() }
        sendLine("""{"c":"hi"}""")
    }

    private fun onBytes(value: ByteArray) {
        val lines = mutableListOf<String>()
        synchronized(incoming) {
            for (b in value) {
                if (b == '\n'.code.toByte()) {
                    lines += incoming.toString(Charsets.UTF_8.name())
                    incoming.reset()
                } else if (incoming.size() < 16_384) {
                    incoming.write(b.toInt())
                }
            }
        }
        for (line in lines) steps.trySend { onLine(line) }
    }

    private suspend fun onLine(line: String) {
        BoxLog.fromBox("BT", line)
        val obj = try {
            json.parseToJsonElement(line).jsonObject
        } catch (_: Exception) {
            return
        }
        when (obj.str("e")) {
            "hello" -> {
                val paired = box ?: return
                boxNonce = PairedBox.hex(obj.str("nonce") ?: return)
                myNonce = ByteArray(16).also { SecureRandom().nextBytes(it) }
                val mac = paired.mac(boxNonce + myNonce)
                sendLine(buildJsonObject {
                    put("c", "auth")
                    put("nonce", PairedBox.toHex(myNonce))
                    put("mac", PairedBox.toHex(mac))
                }.toString())
            }
            "auth" -> {
                val paired = box ?: return
                // The box proves it knows the secret too, so a stranger's box can't pass for ours.
                val genuine = obj["ok"]?.jsonPrimitive?.intOrNull == 1 &&
                    obj.str("mac").equals(PairedBox.toHex(paired.mac(myNonce + boxNonce)), ignoreCase = true)
                BoxLog.note(TAG, if (genuine) "signed in" else "the box did not accept this phone")
                _signedIn.value = genuine
                if (genuine) onEvent(obj)
            }
            else -> {
                obj["id"]?.jsonPrimitive?.intOrNull?.let { waiting.remove(it)?.complete(obj) }
                onEvent(obj)
            }
        }
    }

    /** Sends one command and waits for the answer that carries its id. Throws when the box is not there. */
    suspend fun request(command: JsonObject, timeoutMs: Long = 6000): JsonObject {
        if (!_signedIn.value) throw IllegalStateException("the box is not connected")
        val id = nextId.getAndIncrement()
        val answer = CompletableDeferred<JsonObject>()
        waiting[id] = answer
        try {
            if (!sendLine(JsonObject(command + ("id" to JsonPrimitive(id))).toString())) throw IllegalStateException("could not send to the box")
            return withTimeoutOrNull(timeoutMs) { answer.await() } ?: throw IllegalStateException("the box did not answer")
        } finally {
            waiting.remove(id)
        }
    }

    /** Sends one command without waiting for anything back. */
    suspend fun send(command: JsonObject): Boolean = _signedIn.value && sendLine(command.toString())

    private suspend fun sendLine(line: String): Boolean = sendLock.withLock {
        BoxLog.toBox("BT", line)
        val g = gatt ?: return false
        val rx = g.getService(SERVICE)?.getCharacteristic(RX) ?: return false
        val bytes = (line + "\n").toByteArray(Charsets.UTF_8)
        val chunk = (mtu - 3).coerceIn(20, 244)
        var off = 0
        while (off < bytes.size) {
            val n = minOf(chunk, bytes.size - off)
            if (!writeCharacteristic(g, rx, bytes.copyOfRange(off, off + n))) return false
            off += n
        }
        true
    }

    private suspend fun writeCharacteristic(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray): Boolean = gattOp {
        if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(c, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION")
            c.value = value
            @Suppress("DEPRECATION")
            g.writeCharacteristic(c)
        }
    }

    private suspend fun writeDescriptor(g: BluetoothGatt, d: BluetoothGattDescriptor, value: ByteArray): Boolean = gattOp {
        if (Build.VERSION.SDK_INT >= 33) {
            g.writeDescriptor(d, value) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            d.value = value
            @Suppress("DEPRECATION")
            g.writeDescriptor(d)
        }
    }

    /** Android allows one GATT operation at a time: start it, then wait for its callback. */
    private suspend fun gattOp(start: () -> Boolean): Boolean = opLock.withLock {
        val done = CompletableDeferred<Boolean>()
        pendingOp = done
        if (!start()) return@withLock false
        withTimeoutOrNull(5000) { done.await() } == true
    }
}

internal fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.takeIf { it.isString }?.content
internal fun JsonObject.int(key: String): Int? = this[key]?.jsonPrimitive?.intOrNull
