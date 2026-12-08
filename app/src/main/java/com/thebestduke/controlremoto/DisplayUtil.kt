package com.thebestduke.controlremoto

import android.content.Context
import android.hardware.display.DisplayManager
import android.util.DisplayMetrics
import android.view.Display
import java.net.Inet4Address
import java.net.NetworkInterface

object DisplayUtil {

    /** Tamaño físico actual de la pantalla, en píxeles, según la orientación vigente. */
    @Suppress("DEPRECATION")
    fun realSize(context: Context): Pair<Int, Int> {
        val dm = context.getSystemService(DisplayManager::class.java)
        val display = dm.getDisplay(Display.DEFAULT_DISPLAY)
        val metrics = DisplayMetrics()
        display.getRealMetrics(metrics)
        return metrics.widthPixels to metrics.heightPixels
    }

    fun densityDpi(context: Context): Int = context.resources.displayMetrics.densityDpi

    /** Direcciones IPv4 locales (Wi-Fi o punto de acceso) por las que se puede llegar al servidor. */
    fun localIpv4Addresses(): List<String> = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { nif -> nif.inetAddresses.toList().map { nif.name to it } }
            .filter { (_, addr) -> addr is Inet4Address && addr.isSiteLocalAddress }
            .sortedBy { (name, _) -> if (name.startsWith("wlan")) 0 else 1 }
            .map { (_, addr) -> addr.hostAddress ?: "" }
            .filter { it.isNotEmpty() }
            .distinct()
    } catch (e: Exception) {
        emptyList()
    }
}
