package org.unisolder.android

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Bluetooth Classic (SPP) link to the ESP32 bridge in the station. The bridge passes bytes through, the station
 * speaks frames: 0x7E, 64 payload bytes (same layout as the USB reports), CRC-8 (polynomial 0x07) over the payload.
 */
class BtLink {
    @Volatile
    private var socket: BluetoothSocket? = null
    private var out: OutputStream? = null
    private val frames = LinkedBlockingQueue<ByteArray>()

    @Volatile
    private var alive = false

    @Volatile
    private var lastRx = 0L

    // The bridge's synchronous HTTP upload temporarily stops UART forwarding.
    @Volatile private var otaUntil = 0L
    private fun otaActive() = android.os.SystemClock.elapsedRealtime() < otaUntil
    private fun silent() = android.os.SystemClock.elapsedRealtime() - lastRx >= SILENCE_MS
    val connected: Boolean get() = alive && (otaActive() || !silent())

    /** Returns null when connected, otherwise the reason. Blocks for a few seconds. */
    @SuppressLint("MissingPermission")
    fun open(address: String, pin: String): String? {
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return "this device has no Bluetooth"
        if (!adapter.isEnabled) return "Bluetooth is off"
        val dev: BluetoothDevice = try {
            adapter.getRemoteDevice(address)
        } catch (e: IllegalArgumentException) {
            return "invalid Bluetooth address"
        } catch (e: SecurityException) {
            return "permission missing"
        }
        close()
        val s = try {
            dev.createRfcommSocketToServiceRecord(SPP)
        } catch (e: Exception) {
            return "cannot create the Bluetooth socket"
        }
        try {
            s.connect()
        } catch (e: Exception) {
            try {
                s.close()
            } catch (x: Exception) {
            }
            return "no connection" + (if (e is SecurityException) " (permission missing)" else "")
        }
        val input = s.inputStream
        val reply = try {
            s.outputStream.write(("PIN:" + pin + "\n").toByteArray())
            s.outputStream.flush()
            readLine(input, 3000)
        } catch (e: Exception) {
            null
        }
        when (reply) {
            "OK" -> {}
            "NO" -> { close(s); return ERR_WRONG_PIN }
            "LOCK" -> { close(s); return "locked after wrong PINs, try again in a minute" }
            else -> { close(s); return "the bridge did not answer (flash the new ESP32 file)" }
        }
        otaUntil = 0L
        socket = s
        out = s.outputStream
        frames.clear()
        lastRx = android.os.SystemClock.elapsedRealtime()
        alive = true
        val t = Thread { readLoop(input, s) }
        t.isDaemon = true
        t.start()
        return null
    }

    private fun close(s: BluetoothSocket) {
        try {
            s.close()
        } catch (e: Exception) {
        }
    }

    /** Reads one text line byte by byte (so no frame bytes are consumed); null on timeout. */
    private fun readLine(input: InputStream, timeoutMs: Int): String? {
        val end = System.currentTimeMillis() + timeoutMs
        val sb = StringBuilder()
        while (System.currentTimeMillis() < end) {
            if (input.available() > 0) {
                val c = input.read()
                if (c < 0) return null
                if (c == '\n'.code) return sb.toString().trim()
                if (sb.length < 16) sb.append(c.toChar())
            } else {
                Thread.sleep(20)
            }
        }
        return null
    }

    private fun readLoop(input: InputStream, owner: BluetoothSocket) {
        val acc = ByteArray(1024)
        var n = 0
        val tmp = ByteArray(256)
        try {
            while (alive && socket === owner) {
                val r = input.read(tmp)
                if (r < 0 || socket !== owner) break
                if (n + r > acc.size) n = 0     // garbage, start over
                System.arraycopy(tmp, 0, acc, n, r)
                n += r
                lastRx = android.os.SystemClock.elapsedRealtime()
                var i = 0
                while (true) {
                    while (i < n && acc[i] != START) i++
                    if (n - i < FRAME) break
                    val p = acc.copyOfRange(i + 1, i + 65)
                    if (crc(p) == acc[i + 65]) {
                        if (p[0].toInt() == -2 && p[1].toInt() == 87 && p[2].toInt() == 70) {
                            wifiReplies.offer(p)
                        } else if (p[0].toInt() == -2 && p[1].toInt() == 87 && p[2].toInt() == 83) {
                            scanResults.offer(p)
                        } else frames.offer(p)
                        i += FRAME
                    } else {
                        i++     // a 0x7E inside data or noise: look for the next start byte
                    }
                }
                if (i > 0) {
                    System.arraycopy(acc, i, acc, 0, n - i)
                    n -= i
                }
            }
        } catch (e: Exception) {
        }
        if (socket === owner) {
            if (otaActive()) AppLog.warn("OTA: Bluetooth socket closed during authorization or bridge restart")
            alive = false
            otaUntil = 0L
        }
    }

    fun close() {
        otaUntil = 0L
        alive = false
        try {
            socket?.close()
        } catch (e: Exception) {
        }
        socket = null
        out = null
        frames.clear()
    }

    @Synchronized
    fun write(data: ByteArray): Boolean {
        val o = out ?: return false
        if (!alive) return false
        // Avoid queuing stale commands while the bridge is occupied with the upload.
        if (otaActive() && silent()) return false
        val f = ByteArray(FRAME)
        f[0] = START
        System.arraycopy(data, 0, f, 1, 64)
        f[65] = crc(data)
        return try {
            o.write(f)
            o.flush()
            true
        } catch (e: Exception) {
            alive = false
            false
        }
    }

    /** Sends text (a control line for the bridge, outside of any frame). */
    @Synchronized
    fun writeText(t: String): Boolean {
        val o = out ?: return false
        return try {
            o.write(t.toByteArray())
            o.flush()
            true
        } catch (e: Exception) {
            alive = false
            false
        }
    }

    /** One 64-byte packet, or -1 on timeout or when the link is gone. */
    fun read(buf: ByteArray, timeoutMs: Int): Int {
        val p = frames.poll(timeoutMs.toLong(), TimeUnit.MILLISECONDS) ?: return -1
        System.arraycopy(p, 0, buf, 0, 64)
        return 64
    }

    private val wifiReplies = LinkedBlockingQueue<ByteArray>(4)

    private val scanResults = LinkedBlockingQueue<ByteArray>(300)

    fun scanWifi(): List<Pair<String,String>> {
        scanResults.clear()
        check(connected && writeText("#WIFI:SCAN\n"))
        val found = mutableMapOf<String, Pair<Int,String>>()
        val until = android.os.SystemClock.elapsedRealtime() + 20000
        while (true) {
            val p = scanResults.poll(until - android.os.SystemClock.elapsedRealtime(), TimeUnit.MILLISECONDS)
                ?: error("Scan timeout")
            if (p[3].toInt() == 2) break
            check(p[3].toInt() == 1)
            val len = p[6].toInt()
            if (len !in 1..32) continue
            val name = String(p, 7, len, Charsets.UTF_8)
            val db = p[4].toInt()
            val auth = when (p[5].toInt()) {
                0 -> "Open • unsupported"
                1 -> "WEP • unsupported"
                2 -> "WPA"
                3 -> "WPA2"
                4 -> "WPA/WPA2"
                5 -> "Enterprise • unsupported"
                6 -> "WPA3"
                7 -> "WPA2/WPA3"
                else -> "Other"
            }
            if (db > (found[name]?.first ?: -999)) found[name] = db to auth
        }
        return found.entries.sortedByDescending { it.value.first }.map {
            it.key to (it.key + "\n" + it.value.first + " dBm · " + it.value.second)
        }
    }

    fun privateGrant(viewPair:Boolean=false): ByteArray {
        check(connected && !otaActive())
        wifiReplies.clear()
        check(writeText(if(viewPair)"#VIEWPAIR\n" else "#PRIVATE\n"))
        val p = wifiReplies.poll(4,TimeUnit.SECONDS) ?: error("No bridge reply")
        check(p[3].toInt()==3 && (p[30].toInt()==0x56)==viewPair && (32..63).any { p[it].toInt()!=0 })
        return p
    }

    fun wifiRequest(command: String): String {
        val session = socket
        val started = android.os.SystemClock.elapsedRealtime()
        wifiReplies.clear()
        if (!connected || !writeText("#WIFI:" + command + "\n")) return "Bluetooth disconnected"
        val p = wifiReplies.poll(4, TimeUnit.SECONDS) ?: return "No reply. Check the ESP32 firmware and refresh."
        val version = String(p, 8, 22, Charsets.US_ASCII).substringBefore('\u0000')
        val prefix = if (version.isEmpty()) "" else "Bridge $version\n"
        if(command=="VIEWOFF")return if(p[30].toInt()==0x52)"Viewer revoked" else "Revocation not confirmed. Check firmware 1.5a."
        if (command.startsWith("OTA:")) {
            if (p[31].toInt() != 1) return "Update not authorized. Check Wi-Fi and firmware."
            if (session == null || socket !== session || !alive) return "Bluetooth disconnected"
            otaUntil = started + 180_000L
            AppLog.info("OTA: Bluetooth inactivity timeout suspended for up to 180 seconds")
            val ip = (4..7).joinToString(".") { (p[it].toInt() and 255).toString() }
            return prefix + "Bluetooth OTA mode active. Keep this app open. On a PC, open http://$ip/update and finish uploading the same file within 3 minutes."
        }
        return prefix + when (p[3].toInt()) {
            0 -> "No network saved"
            1 -> "Wi-Fi off • network saved"
            2 -> "Connecting • refresh in a few seconds. Check credentials if this persists."
            3 -> "Connected • http://" + (4..7).joinToString(".") { (p[it].toInt() and 255).toString() } + "/"
            else -> "Request failed. Check saved network and credentials."
        }
    }

    private fun crc(d: ByteArray): Byte {
        var c = 0
        for (i in 0 until 64) {
            c = c xor (d[i].toInt() and 0xFF)
            for (k in 0 until 8) c = if (c and 0x80 != 0) ((c shl 1) xor 0x07) and 0xFF else (c shl 1) and 0xFF
        }
        return c.toByte()
    }

    companion object {
        const val ERR_WRONG_PIN = "wrong PIN"
        private const val START: Byte = 0x7E
        private const val FRAME = 66
        /** the station sends live data about 10 times a second while the link is kept alive */
        private const val SILENCE_MS = 6000L
        private val SPP: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }
}
