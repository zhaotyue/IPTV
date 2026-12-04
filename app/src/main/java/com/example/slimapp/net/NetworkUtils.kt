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

    fun getLocalIpAddress(context: Context): String {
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

    /**
     * 纯 Kotlin 实现 QR Code Version 3-L (29x29, 最多支持 53 字节 URL)，零外部依赖
     */
    fun generateQrBitmap(content: String, sizePx: Int): Bitmap? {
        val bytes = content.toByteArray(Charsets.UTF_8)
        if (bytes.size > 53) return null
        val matrix = SimpleQrEncoder.encodeByteMode(bytes) ?: return null
        val dim = matrix.size
        val quiet = 2
        val total = dim + quiet * 2
        val scale = (sizePx / total).coerceAtLeast(1)
        val outSize = total * scale
        val bmp = Bitmap.createBitmap(outSize, outSize, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.WHITE)
        for (y in 0 until dim) {
            for (x in 0 until dim) {
                if (matrix[y][x]) {
                    val left = (x + quiet) * scale
                    val top = (y + quiet) * scale
                    for (dy in 0 until scale) {
                        for (dx in 0 until scale) {
                            bmp.setPixel(left + dx, top + dy, Color.BLACK)
                        }
                    }
                }
            }
        }
        return bmp
    }

    private object SimpleQrEncoder {
        private const val SIZE = 29
        private const val DATA_CODEWORDS = 55
        private const val EC_CODEWORDS = 15

        fun encodeByteMode(data: ByteArray): Array<BooleanArray>? {
            if (data.size > 53) return null
            val bits = ArrayList<Int>(DATA_CODEWORDS * 8)
            appendBits(bits, 0b0100, 4)
            appendBits(bits, data.size, 8)
            for (b in data) {
                appendBits(bits, b.toInt() and 0xFF, 8)
            }
            val maxBits = DATA_CODEWORDS * 8
            val term = minOf(4, maxBits - bits.size)
            appendBits(bits, 0, term)
            while (bits.size % 8 != 0) bits.add(0)
            val padBytes = intArrayOf(0xEC, 0x11)
            var padIdx = 0
            while (bits.size < maxBits) {
                appendBits(bits, padBytes[padIdx % 2], 8)
                padIdx++
            }

            val dataBytes = IntArray(DATA_CODEWORDS) { i ->
                var v = 0
                for (b in 0 until 8) {
                    v = (v shl 1) or bits[i * 8 + b]
                }
                v
            }
            val ecBytes = computeReedSolomon(dataBytes, EC_CODEWORDS)
            val allCodewords = IntArray(DATA_CODEWORDS + EC_CODEWORDS)
            System.arraycopy(dataBytes, 0, allCodewords, 0, DATA_CODEWORDS)
            System.arraycopy(ecBytes, 0, allCodewords, DATA_CODEWORDS, EC_CODEWORDS)

            val modules = Array(SIZE) { BooleanArray(SIZE) }
            val isFunction = Array(SIZE) { BooleanArray(SIZE) }

            drawFinder(modules, isFunction, 0, 0)
            drawFinder(modules, isFunction, SIZE - 7, 0)
            drawFinder(modules, isFunction, 0, SIZE - 7)
            drawAlignment(modules, isFunction, 22, 22)

            for (i in 8 until SIZE - 8) {
                val dark = i % 2 == 0
                setFunc(modules, isFunction, i, 6, dark)
                setFunc(modules, isFunction, 6, i, dark)
            }
            setFunc(modules, isFunction, 8, SIZE - 8, true)

            for (i in 0 until 9) {
                if (i != 6) {
                    isFunction[8][i] = true
                    isFunction[i][8] = true
                }
            }
            for (i in 0 until 8) {
                isFunction[8][SIZE - 1 - i] = true
                isFunction[SIZE - 1 - i][8] = true
            }

            // 填充数据位
            var bitIndex = 0
            val totalBits = allCodewords.size * 8
            var upward = true
            var right = SIZE - 1
            while (right >= 1) {
                if (right == 6) right--
                for (vert in 0 until SIZE) {
                    val y = if (upward) SIZE - 1 - vert else vert
                    for (j in 0 until 2) {
                        val x = right - j
                        if (!isFunction[y][x]) {
                            val bit = if (bitIndex < totalBits) {
                                (allCodewords[bitIndex ushr 3] ushr (7 - (bitIndex and 7))) and 1
                            } else 0
                            bitIndex++
                            val mask = ((x + y) % 2 == 0)
                            modules[y][x] = (bit == 1) xor mask
                        }
                    }
                }
                upward = !upward
                right -= 2
            }

            // Format info for EC Level L (01) + Mask 0 (000) -> 0x77C4
            val formatBits = 0x77C4
            for (i in 0 until 6) setFunc(modules, isFunction, 8, i, ((formatBits ushr i) and 1) == 1)
            setFunc(modules, isFunction, 8, 7, ((formatBits ushr 6) and 1) == 1)
            setFunc(modules, isFunction, 8, 8, ((formatBits ushr 7) and 1) == 1)
            setFunc(modules, isFunction, 7, 8, ((formatBits ushr 8) and 1) == 1)
            for (i in 9 until 15) setFunc(modules, isFunction, 14 - i, 8, ((formatBits ushr i) and 1) == 1)

            for (i in 0 until 8) setFunc(modules, isFunction, SIZE - 1 - i, 8, ((formatBits ushr i) and 1) == 1)
            for (i in 8 until 15) setFunc(modules, isFunction, 8, SIZE - 15 + i, ((formatBits ushr i) and 1) == 1)

            return modules
        }

        private fun setFunc(m: Array<BooleanArray>, f: Array<BooleanArray>, x: Int, y: Int, v: Boolean) {
            m[y][x] = v
            f[y][x] = true
        }

        private fun drawFinder(m: Array<BooleanArray>, f: Array<BooleanArray>, left: Int, top: Int) {
            for (dy in -1..7) {
                for (dx in -1..7) {
                    val x = left + dx
                    val y = top + dy
                    if (x in 0 until SIZE && y in 0 until SIZE) {
                        val dark = dx in 0..6 && dy in 0..6 &&
                            (dx == 0 || dx == 6 || dy == 0 || dy == 6 || (dx in 2..4 && dy in 2..4))
                        setFunc(m, f, x, y, dark)
                    }
                }
            }
        }

        private fun drawAlignment(m: Array<BooleanArray>, f: Array<BooleanArray>, cx: Int, cy: Int) {
            for (dy in -2..2) {
                for (dx in -2..2) {
                    val dark = maxOf(abs(dx), abs(dy)) != 1
                    setFunc(m, f, cx + dx, cy + dy, dark)
                }
            }
        }

        private fun appendBits(list: MutableList<Int>, value: Int, len: Int) {
            for (i in len - 1 downTo 0) {
                list.add((value ushr i) and 1)
            }
        }

        private fun computeReedSolomon(data: IntArray, ecLen: Int): IntArray {
            val gen = IntArray(ecLen + 1)
            gen[0] = 1
            var root = 1
            for (i in 0 until ecLen) {
                for (j in i + 1 downTo 1) {
                    gen[j] = gen[j] xor gfMul(gen[j - 1], root)
                }
                root = gfMul(root, 2)
            }
            val rem = IntArray(ecLen)
            for (b in data) {
                val factor = b xor rem[0]
                System.arraycopy(rem, 1, rem, 0, ecLen - 1)
                rem[ecLen - 1] = 0
                for (j in 0 until ecLen) {
                    rem[j] = rem[j] xor gfMul(gen[j + 1], factor)
                }
            }
            return rem
        }

        private fun gfMul(x: Int, y: Int): Int {
            var res = 0
            var a = x
            var b = y
            while (b > 0) {
                if ((b and 1) != 0) res = res xor a
                a = a shl 1
                if ((a and 0x100) != 0) a = a xor 0x11D
                b = b ushr 1
            }
            return res
        }
    }
}
