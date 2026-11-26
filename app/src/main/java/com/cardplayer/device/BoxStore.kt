package com.cardplayer.device

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The BoopBox speaker box this phone is paired with: what the box handed over when the phone was tapped on it
 * ([BoxPairService]). Kept in the app's own files; it is this phone's key to the box, so it is left out of backups
 * and .boop files.
 */
@Serializable
data class PairedBox(
    /** The four letters at the end of the box's name ("C7D8"). */
    val id: String,
    /** The box's secret, as hex: proves this phone to the box over Bluetooth, and the box's hotspot password is made from it. */
    val secretHex: String,
    /** The box's Bluetooth address ("B4:BF:E9:DD:C7:DA"). */
    val bluetoothAddress: String,
    /** The name the grown-up gave the box ("" = none). The box keeps it and says it at every sign-in. */
    val label: String = ""
) {
    /** What the box calls itself over Bluetooth and as a Wi-Fi hotspot: never changes. */
    val ownName: String get() = "BoopBox-$id"

    /** What to call the box on screen. */
    val name: String get() = label.ifBlank { ownName }

    private val secret: ByteArray get() = hex(secretHex)

    /** HMAC-SHA256 with the box's secret as the key. */
    fun mac(data: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(secret, "HmacSHA256"))
        doFinal(data)
    }

    /** The password of the box's hotspot (the box makes it the same way: hotspot.h). */
    val hotspotPassword: String get() = toHex(mac("boopbox-hotspot".toByteArray()).copyOf(8))

    /** The address its hotspot sends from: one below its Bluetooth address, as on every ESP32. */
    val hotspotAddress: String
        get() {
            val bytes = bluetoothAddress.split(':').map { it.toInt(16) }.toMutableList()
            bytes[5] = (bytes[5] - 1) and 0xFF
            return bytes.joinToString(":") { "%02x".format(it) }
        }

    companion object {
        fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
        fun toHex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
    }
}

class BoxStore(context: Context) {
    private val file = File(context.filesDir, "box.json")
    private val json = Json { ignoreUnknownKeys = true }
    private val _box = MutableStateFlow(load())
    val box: StateFlow<PairedBox?> = _box.asStateFlow()

    private fun load(): PairedBox? = try {
        if (file.isFile) json.decodeFromString(PairedBox.serializer(), file.readText()) else null
    } catch (_: Exception) {
        null
    }

    fun save(box: PairedBox) {
        file.writeText(json.encodeToString(PairedBox.serializer(), box))
        _box.value = box
    }

    fun forget() {
        file.delete()
        _box.value = null
    }
}
