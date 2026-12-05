package com.prototype.tuneupfortv

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import com.prototype.tuneupfortv.speedtest.LinkInfo
import com.prototype.tuneupfortv.speedtest.LinkKind
import java.io.File
import java.io.IOException

private const val TAG = "ActiveLink"

/** The speed of the link the TV is using, or null when Android does not tell. Only the speed screen's hint uses it. */
fun activeLink(context: Context): LinkInfo? = try {
    val connectivity: ConnectivityManager? = context.getSystemService(ConnectivityManager::class.java)
    val network = connectivity?.activeNetwork
    val capabilities: NetworkCapabilities? = network?.let(connectivity::getNetworkCapabilities)
    when {
        capabilities == null -> null
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ->
            wifiMbps(context)?.let { LinkInfo(LinkKind.WIFI, it) }
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ->
            connectivity.getLinkProperties(network)?.interfaceName?.let(::ethernetMbps)?.let { LinkInfo(LinkKind.ETHERNET, it) }
        else -> null
    }
} catch (failure: SecurityException) {
    Log.w(TAG, "The network link cannot be read", failure)
    null
}

// Deprecated in favour of a network callback, which one reading after a test does not need.
@Suppress("DEPRECATION")
private fun wifiMbps(context: Context): Int? {
    val info: WifiInfo = context.applicationContext.getSystemService(WifiManager::class.java)?.connectionInfo ?: return null
    // A download goes at the receive rate, which Android tells apart from 10 on.
    val mbps: Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) info.rxLinkSpeedMbps else info.linkSpeed
    return mbps.takeIf { it > 0 }
}

/** Android has no API for it; many TVs forbid apps this file, and then nothing is shown. */
private fun ethernetMbps(interfaceName: String): Int? = try {
    File("/sys/class/net/$interfaceName/speed").readText().trim().toIntOrNull()?.takeIf { it > 0 }
} catch (failure: IOException) {
    Log.i(TAG, "The Ethernet speed cannot be read: ${failure.message}")
    null
}
