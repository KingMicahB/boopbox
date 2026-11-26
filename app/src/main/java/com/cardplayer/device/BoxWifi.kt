package com.cardplayer.device

import android.content.Context
import android.net.ConnectivityManager
import android.net.MacAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.net.InetAddress

/**
 * The phone's short visits to the box's Wi-Fi hotspot, to move songs.
 *
 * Android joins the hotspot for this app alone ("connect to device"): everything else on the phone keeps its
 * own internet connection where the phone can do both, and the phone goes back by itself when [leave] is called.
 * The first time, Android asks the grown-up whether BoopBox may connect to the box; after that it remembers.
 */
class BoxWifi(private val context: Context) {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private var callback: ConnectivityManager.NetworkCallback? = null

    /** Joins the hotspot of [box]. Null = it could not (not allowed, out of reach, or Android older than 10). */
    suspend fun join(box: PairedBox, timeoutMs: Long = 45_000): Network? {
        if (Build.VERSION.SDK_INT < 29) return null
        leave()
        val specifier = WifiNetworkSpecifier.Builder()
            .setSsid(box.ownName)
            .setBssid(MacAddress.fromString(box.hotspotAddress))
            .setWpa2Passphrase(box.hotspotPassword)
            .build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()
        val found = CompletableDeferred<Network?>()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                found.complete(network)
            }

            override fun onUnavailable() {
                found.complete(null)
            }

            override fun onLost(network: Network) {
                Log.i(TAG, "the box's hotspot is gone")
            }
        }
        callback = cb
        return try {
            cm.requestNetwork(request, cb, timeoutMs.toInt())
            val network = withTimeoutOrNull(timeoutMs + 2000) { found.await() }
            if (network == null) leave()
            network
        } catch (e: Exception) {
            Log.w(TAG, "could not ask for the box's hotspot", e)
            leave()
            null
        }
    }

    /** This phone's own address on [network] (the box fetches songs from it). */
    fun addressOn(network: Network): InetAddress? =
        cm.getLinkProperties(network)?.linkAddresses?.map { it.address }?.firstOrNull { it is Inet4Address }

    fun leave() {
        callback?.let {
            try {
                cm.unregisterNetworkCallback(it)
            } catch (_: Exception) {
            }
        }
        callback = null
    }

    private companion object {
        const val TAG = "BoxWifi"
    }
}
