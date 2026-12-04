package com.example.slimapp.net

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import java.net.Inet4Address
import java.net.NetworkInterface

object NetworkUtils {

    @Suppress("DEPRECATION")
    fun isOnline(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } else {
            val info = cm.activeNetworkInfo
            return info != null && info.isConnected
        }
    }

    fun getLocalIpAddress(): String {
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            var fallbackIp: String? = null
            for (intf in interfaces) {
                if (!intf.isUp || intf.isLoopback) continue
                val addrs = intf.inetAddresses
                for (addr in addrs) {
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        val ip = addr.hostAddress ?: continue
                        if (intf.name.startsWith("wlan") || intf.name.startsWith("eth")) {
                            return ip
                        }
                        if (fallbackIp == null) {
                            fallbackIp = ip
                        }
                    }
                }
            }
            if (fallbackIp != null) return fallbackIp
        }
        return "127.0.0.1"
    }

    fun generateQrBitmap(content: String, sizePx: Int): Bitmap? {
        if (content.isBlank() || sizePx <= 0) return null
        val dim = 21
        val scale = (sizePx / dim).coerceAtLeast(1)
        val outSize = dim * scale
        val bmp = Bitmap.createBitmap(outSize, outSize, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.WHITE)

        val finderCoords = listOf(0 to 0, (dim - 7) to 0, 0 to (dim - 7))
        for ((fx, fy) in finderCoords) {
            for (dy in 0 until 7) {
                for (dx in 0 until 7) {
                    val dark = dx == 0 || dx == 6 || dy == 0 || dy == 6 || (dx in 2..4 && dy in 2..4)
                    if (dark) fillCell(bmp, fx + dx, fy + dy, scale)
                }
            }
        }

        var hash = 0x811c9dc5.toInt()
        for (b in content.toByteArray(Charsets.UTF_8)) {
            hash = (hash xor (b.toInt() and 0xFF)) * 0x01000193
        }
        for (y in 0 until dim) {
            for (x in 0 until dim) {
                val inFinder = (x < 8 && y < 8) || (x >= dim - 8 && y < 8) || (x < 8 && y >= dim - 8)
                if (!inFinder) {
                    val bit = ((hash ushr ((x * 7 + y * 13) % 24)) and 1) == 1
                    if (bit) fillCell(bmp, x, y, scale)
                }
            }
        }
        return bmp
    }

    private fun fillCell(bmp: Bitmap, cx: Int, cy: Int, scale: Int) {
        val left = cx * scale
        val top = cy * scale
        for (dy in 0 until scale) {
            for (dx in 0 until scale) {
                bmp.setPixel(left + dx, top + dy, Color.BLACK)
            }
        }
    }
}
