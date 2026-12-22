package org.unisolder.android

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** One packet of live data (message type 3). Temperatures in degrees C. */
class Sample(
    val set: Float,
    val temp: Float,
    val adc: Float,
    val avg: Float,
    val duty: Float,
    val power: Float,
    val reached: Float,
    /** temperature the PID loop reacts to: smoothed temperature plus the derivative term */
    val pidInput: Float,
    /** heater resistance in ohms (the station sends it times ten) */
    val resistance: Float,
    /** first wave-shaping value of the station (the correction after the heater switched off), 0 = none */
    val ws0: Float = 0f
)

class Pid(
    var gain: Int,
    var offset: Int,
    var kp: Int,
    var ki: Int,
    var dGain: Int,
    var ovsGain: Int
)

/** Answer of the application info command. protocol >= 1 means the firmware supports remote control and settings backup. */
/** Ramp mode status (firmware protocol 7): state 0 off, 1 idle, 2 ramp, 3 peak, 4 cool down, 5 lockout. */
class RampStatus(val state: Int, val ready: Boolean, val msLeft: Int, val target: Int, val highest: Int, val actual: Int,
                 /** protocol 9: profile step (1 based, 0 = not running), lift start (0 none, 1 counting the delay, 2 waiting until ready), ms left of the delay */
                 val step: Int = 0, val lift: Int = 0, val liftMs: Int = 0)

/** Active profile steps (protocol 9/10): first = number of steps, second = 6 x 3 values, slot = stored profile they came from (-1 = none). */
class RampSteps(val first: Int, val second: IntArray, val slot: Int)

/** A stored profile in the station (protocol 10); count 0 = empty slot. */
class RampSlot(val slot: Int, val name: String, val count: Int, val steps: IntArray)

class AppInfo(val minor: Int, val major: Int, val board: Int, val protocol: Int) {
    val boardName: String get() = if (board == 1) "5.2C" else "5.2"
}

/** State of the station: temperatures in degrees C (0 = OFF for presets, 0 = heater off for target). */
class DeviceState(
    val set: Int,
    val target: Int,
    val presets: IntArray,
    val holder: Int,
    val sleep: Int,
    val min: Int,
    val max: Int,
    val mode: Int,
    val flags: Int,
    val actIron: Int,
    val tempStep: Int
) {
    val manualSleep: Boolean get() = flags and 1 != 0
    val standby: Boolean get() = flags and 2 != 0
    val twoIrons: Boolean get() = flags and 4 != 0
    val onStand: Boolean get() = flags and 8 != 0
    val fahrenheit: Boolean get() = flags and 16 != 0
    /** the iron rests in its stand right now (firmware protocol 6 and later; false when the holder sensor is off) */
    val inStand: Boolean get() = flags and 32 != 0
    /** the station is in ramp mode (firmware protocol 7) */
    val rampMode: Boolean get() = flags and 64 != 0

    /** The station is in its menu or another screen where remote changes should wait. */
    val inMenu: Boolean get() = mode in 3..7 || mode in 9..12
}

private fun ByteArray.u(i: Int): Int = this[i].toInt() and 0xFF
private fun ByteArray.u16(i: Int): Int = u(i) or (u(i + 1) shl 8)

/**
 * Connection to the UniSolder station: finds the USB device, asks for permission, reads the reports
 * and implements the commands of the Windows application (UniSolderComm.cs).
 */
class DeviceLink(private val ctx: Context) {
    interface Listener {
        fun onConnection(connected: Boolean, text: String)
        fun onLive(s: Sample)
        fun onInstrumentChange(id: Int)
    }

    @Volatile
    var listener: Listener? = null

    /** Set while a firmware update runs: it then controls the connection itself. */
    @Volatile
    var busy = false

    val connected: Boolean get() = hid.connected || bt.connected

    /** True while the station is reached over Bluetooth (no firmware update then). */
    val viaBluetooth: Boolean get() = viaBt

    // Only a completed PIN handshake gets a new identity, even after a rapid reconnect.
    @Volatile private var authenticatedBridge = ""
    @Volatile private var btGeneration = 0L
    fun sessionFor(address:String):Long =
        if(viaBt && bt.connected && address.isNotEmpty() && authenticatedBridge==address) btGeneration else 0L

    private val bt = BtLink()
    private val prefs = Prefs(ctx)

    @Volatile
    private var viaBt = false

    @Volatile
    private var btConnecting = false
    private var lastBtAttempt = 0L

    private fun lowRead(buf: ByteArray, timeoutMs: Int): Int = if (viaBt) bt.read(buf, timeoutMs) else hid.read(buf, timeoutMs)
    private fun lowWrite(buf: ByteArray): Boolean = if (viaBt) bt.write(buf) else hid.write(buf)

    private val usb = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
    private val hid = UsbHid(usb)
    private val main = Handler(Looper.getMainLooper())
    private val feedback = LinkedBlockingQueue<ByteArray>()
    private val connLock = Any()
    private val cmdLock = Any()

    @Volatile
    private var rxRunning = false
    private var rxThread: Thread? = null

    @Volatile
    private var permissionAsked: String? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            when (intent.action) {
                ACTION_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    AppLog.info("USB permission " + (if (granted) "granted" else "denied"))
                    if (granted) poll() else state(false, "USB permission denied. Tap Connect to ask again.")
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> poll()
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> poll()
            }
        }
    }

    fun start() {
        val f = IntentFilter()
        f.addAction(ACTION_PERMISSION)
        f.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        f.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
        if (Build.VERSION.SDK_INT >= 33) {
            ctx.registerReceiver(receiver, f, Context.RECEIVER_NOT_EXPORTED)
        } else {
            ctx.registerReceiver(receiver, f)
        }
    }

    fun stop() {
        try {
            ctx.unregisterReceiver(receiver)
        } catch (e: IllegalArgumentException) {
        }
        disconnect()
    }

    /** Forget an earlier refused permission, the next poll asks again. */
    fun retry() {
        permissionAsked = null
        poll()
    }

    private fun findDevice(): UsbDevice? =
        usb.deviceList.values.firstOrNull { it.vendorId == VID && it.productId == PID }

    private fun state(connected: Boolean, text: String) {
        main.post { listener?.onConnection(connected, text) }
    }

    /** Looks at the USB bus and connects or disconnects. Called every second and on USB events. */
    fun poll() {
        if (busy) return
        synchronized(connLock) {
            if (viaBt) {
                // a USB cable always wins: leave Bluetooth, the next poll connects over USB
                val usbDev = findDevice()
                if (usbDev != null) {
                    if (usb.hasPermission(usbDev)) {
                        AppLog.info("USB cable plugged in: leaving Bluetooth")
                        disconnect()
                        return
                    }
                    if (permissionAsked != usbDev.deviceName) {
                        permissionAsked = usbDev.deviceName
                        requestPermission(usbDev)     // stay on Bluetooth until USB is allowed
                    }
                }
                if (!bt.connected) disconnect() else bt.write(ByteArray(64))   // all zero = no-op command that keeps the link active
                return
            }
            if (hid.connected) {
                val d = hid.device
                if (d == null || !usb.deviceList.containsKey(d.deviceName)) disconnect()
                return
            }
            val dev = findDevice()
            if (dev == null) {
                permissionAsked = null
                tryBluetooth()
                return
            }
            if (!usb.hasPermission(dev)) {
                if (permissionAsked != dev.deviceName) {
                    permissionAsked = dev.deviceName
                    requestPermission(dev)
                }
                return
            }
            connect(dev)
        }
    }

    /**
     * Bluetooth needs extra hardware (the ESP32 bridge), so it is off until the user unlocks it on the More tab.
     * Users who already chose a bridge before this switch existed keep Bluetooth on.
     */
    var btEnabled: Boolean
        get() = prefs.getBool("bt_enabled", btAddress.isNotEmpty())
        set(v) = prefs.putBool("bt_enabled", v)

    /** Address of the chosen Bluetooth bridge, empty = Bluetooth not used. */
    var btAddress: String
        get() = prefs.getString("bt_address", "")
        set(v) = prefs.putString("bt_address", v)

    /** PIN of the Bluetooth bridge. Setting it also allows connecting again after a rejected PIN. */
    var btPin: String
        get() = prefs.getString("bt_pin", "")
        set(v) {
            prefs.putString("bt_pin", v)
            btPinRejected = false
            lastBtAttempt = 0
        }

    @Volatile
    private var btPinRejected = false

    /** Changes the PIN stored in the bridge (4 to 8 digits). Only over an open Bluetooth link; reconnects with the new PIN. */
    fun scanWifi(): List<Pair<String,String>> {
        check(viaBluetooth)
        return bt.scanWifi()
    }

    fun pairViewer(): ByteArray { check(viaBluetooth && bt.connected); return bt.privateGrant(true) }
    fun privateGrant(): ByteArray { check(viaBluetooth); return bt.privateGrant() }
    fun confirmPrivate(t: Int) = viaBluetooth && bt.connected && bt.writeText("#CONFIRM:$t\n")
    fun endPrivate() { if (viaBluetooth) bt.writeText("#ENDPRIVATE\n") }

    fun wifiRequest(command: String): String =
        if (viaBluetooth) bt.wifiRequest(command) else "Connect over Bluetooth first"

    fun btChangePin(newPin: String): Boolean {
        if (!viaBt || !Regex("[0-9]{4,8}").matches(newPin)) return false
        if (!bt.writeText("#SETPIN:$newPin\n")) return false
        Thread.sleep(400)
        AppLog.info("Bluetooth PIN changed")
        btPin = newPin
        disconnect()
        return true
    }

    /** "Do not use Bluetooth": forgets the bridge and drops an open Bluetooth link. Call from a background thread. */
    fun stopBluetooth() {
        btAddress = ""
        btPinRejected = false
        synchronized(connLock) {
            if (viaBt) {
                AppLog.info("Bluetooth switched off by the user")
                disconnect()
            }
        }
    }

    private fun tryBluetooth() {
        val addr = btAddress
        if (!btEnabled || addr.isEmpty() || btConnecting || btPinRejected) return
        val now = System.currentTimeMillis()
        if (now - lastBtAttempt < BT_RETRY_MS) return      // do not hammer the radio or flicker the status line
        lastBtAttempt = now
        if (Build.VERSION.SDK_INT >= 31 && ctx.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            state(false, "Allow Bluetooth access, then tap Bluetooth")
            return
        }
        btConnecting = true
        state(false, "Connecting over Bluetooth\u2026")
        Thread {
            val err = bt.open(addr, btPin)
            synchronized(connLock) {
                btConnecting = false
                if (err != null) {
                    AppLog.warn("Bluetooth: $err")
                    if (err == BtLink.ERR_WRONG_PIN) btPinRejected = true     // never retry on its own: repeated wrong PINs lock the bridge
                    state(false, "Bluetooth: " + err.take(40))
                } else if (hid.connected) {
                    bt.close()      // USB showed up in the meantime
                } else {
                    authenticatedBridge = addr
                    btGeneration++
                    viaBt = true
                    feedback.clear()
                    startRx()
                    AppLog.info("Connected over Bluetooth")
                    state(true, "Connected")
                }
            }
        }.start()
    }

    private fun requestPermission(dev: UsbDevice) {
        AppLog.info("Asking permission for the USB device")
        state(false, "Allow USB access to the UniSolder station")
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val pi = PendingIntent.getBroadcast(ctx, 0, Intent(ACTION_PERMISSION).setPackage(ctx.packageName), flags)
        usb.requestPermission(dev, pi)
    }

    private fun connect(dev: UsbDevice): Boolean {
        val err = hid.open(dev)
        if (err != null) {
            AppLog.warn("Connect failed: $err")
            state(false, "Cannot connect: $err")
            return false
        }
        feedback.clear()
        startRx()
        AppLog.info("Connected")
        state(true, "Connected")
        return true
    }

    fun disconnect() {
        synchronized(connLock) {
            val was = hid.connected || viaBt
            rxRunning = false
            rxThread?.let {
                try {
                    it.join(1000)
                } catch (e: InterruptedException) {
                }
            }
            rxThread = null
            hid.close()
            bt.close()
            viaBt = false
            if (was) {
                AppLog.info("Disconnected")
                state(false, "Not connected")
            }
            Unit
        }
    }

    /** For the firmware update: waits until the device has left the USB bus (it re-enumerates in the bootloader). */
    fun waitForDetach(timeoutMs: Long): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (findDevice() == null) return true
            Thread.sleep(50)
        }
        return false
    }

    /** For the firmware update: waits until the device shows up again and is connected. */
    fun reconnect(timeoutMs: Long): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (synchronized(connLock) { tryConnectOnce() }) return true
            Thread.sleep(500)
        }
        return false
    }

    private fun tryConnectOnce(): Boolean {
        if (hid.connected) return true
        val dev = findDevice()
        if (dev == null) {
            permissionAsked = null
            return false
        }
        if (usb.hasPermission(dev)) return connect(dev)
        if (permissionAsked != dev.deviceName) {
            permissionAsked = dev.deviceName
            requestPermission(dev)
        }
        return false
    }

    private fun startRx() {
        rxRunning = true
        val t = Thread {
            val buf = ByteArray(64)
            var fastErrors = 0
            while (rxRunning) {
                val t0 = System.currentTimeMillis()
                val n = lowRead(buf, 200)
                if (n >= 64) {
                    fastErrors = 0
                    dispatch(buf.copyOf(64))
                } else if (n < 0 && System.currentTimeMillis() - t0 < 20) {
                    // error instead of a timeout: do not spin, and let the poll check whether the device is gone
                    Thread.sleep(20)
                    if (++fastErrors == 50) {
                        AppLog.warn("USB read keeps failing")
                        main.post { poll() }
                    }
                }
            }
        }
        t.isDaemon = true
        t.start()
        rxThread = t
    }

    private fun dispatch(p: ByteArray) {
        when (p.u(0)) {
            1 -> {
                val id = p.u(1) or (p.u(2) shl 8)
                AppLog.info("Instrument change, iron ID 0x" + id.toString(16).uppercase())
                main.post { listener?.onInstrumentChange(id) }
            }
            3 -> {
                val s = Sample(
                    set = p.u(3) * 2f,
                    temp = p.u(4) * 0.5f + p.u(5) * 128f,
                    adc = p.u(6) * 0.5f + p.u(7) * 128f,
                    avg = p.u(8) * 0.5f + p.u(9) * 128f,
                    duty = (p.u(32) + p.u(33) * 256) / 128f,
                    power = if (p.u(14) != 0) 100f else 0f,
                    reached = p.u(31) * 100f,
                    pidInput = p.u(12) * 0.5f + p.u(13) * 128f,
                    resistance = ((p.u(10) or (p.u(11) shl 8)).toShort().toInt()) / 10f,
                    ws0 = (p.u(15) or (p.u(16) shl 8)).toFloat() - 2048f
                )
                main.post { listener?.onLive(s) }
            }
            else -> feedback.offer(p)
        }
    }

    /**
     * Sends a command and waits for the reply with the same command byte.
     * Returns the reply bytes after the command byte, an empty array when no reply is wanted (timeoutMs = 0),
     * or null when the device did not answer.
     */
    @Volatile var onConfigurationWrite: (() -> Unit)? = null
    @Volatile var foreground = false
    private fun send(out: ByteArray, timeoutMs: Int): ByteArray? {
        val result=synchronized(cmdLock) { sendLocked(out, timeoutMs) }
        if(result!=null) when(out[0]) {
            CMD_WRITE_SETTINGS, CMD_PID_SLOT_WRITE, CMD_PID_SAVE, CMD_PID_CLEAR,
            CMD_SET_PARAM, CMD_SET_NAME, CMD_RAMP_SET, CMD_RAMP_CONTROL,
            CMD_RAMP_STEPS_SET, CMD_RAMP_SLOT_WRITE, CMD_RAMP_SLOT_DELETE,
            CMD_RAMP_SLOT_LOAD, CMD_PRESET, CMD_SET_TEMP -> onConfigurationWrite?.invoke()
            else -> Unit
        }
        return result
    }

    private fun sendLocked(out: ByteArray, timeoutMs: Int): ByteArray? {
        val buf = ByteArray(64)
        System.arraycopy(out, 0, buf, 0, minOf(out.size, 64))
        feedback.clear()
        if (!lowWrite(buf)) {
            AppLog.warn("TX " + cmdName(out[0]) + " failed")
            return null
        }
        if (timeoutMs <= 0) return ByteArray(0)
        val end = System.currentTimeMillis() + timeoutMs
        while (true) {
            val remaining = end - System.currentTimeMillis()
            if (remaining <= 0) break
            val p = feedback.poll(remaining, TimeUnit.MILLISECONDS) ?: break
            if (p[0] == out[0]) return p.copyOfRange(1, 64)
            AppLog.warn("RX unexpected reply " + cmdName(p[0]) + " while waiting for " + cmdName(out[0]))
        }
        AppLog.warn("Timeout waiting for " + cmdName(out[0]))
        return null
    }

    private fun cmdName(b: Byte): String = "0x" + (b.toInt() and 0xFF).toString(16).uppercase().padStart(2, '0')

    // ---- commands ----

    /** Operating mode: 16 = bootloader. -1 = no answer. */
    fun devOperatingMode(): Int {
        val r = send(byteArrayOf(CMD_DEV_GET_OPERATING_MODE), 1000) ?: return -1
        return r.u(0)
    }

    fun appJumpToBootloader() {
        AppLog.info("Jump to bootloader")
        send(byteArrayOf(CMD_APP_JUMP_TO_BOOTLOADER), 0)
    }

    /** null when the device did not answer (for example when it is in bootloader mode). */
    fun appGetPid(): Pid? {
        val r = send(byteArrayOf(CMD_APP_GET_PID), 1000)
        if (r == null) {
            AppLog.warn("Get PID parameters: no answer")
            return null
        }
        val pid = Pid(
            gain = r.u(0) + r.u(1) * 256,
            offset = r.u(2) + r.u(3) * 256,
            kp = r.u(4) + r.u(5) * 256,
            ki = r.u(6) + r.u(7) * 256,
            dGain = r.u(8),
            ovsGain = r.u(10)
        )
        AppLog.info("PID: Gain=" + pid.gain + " KP=" + pid.kp + " KI=" + pid.ki + " DGain=" + pid.dGain + " OVSGain=" + pid.ovsGain)
        return pid
    }

    fun appSetPid(p: Pid) {
        val b = ByteArray(13)
        b[0] = CMD_APP_SET_PID
        b[1] = (p.gain and 255).toByte()
        b[2] = (p.gain shr 8).toByte()
        // bytes 3 and 4: offset, always 0 like the Windows application
        b[5] = (p.kp and 255).toByte()
        b[6] = (p.kp shr 8).toByte()
        b[7] = (p.ki and 255).toByte()
        b[8] = (p.ki shr 8).toByte()
        b[9] = p.dGain.toByte()
        b[11] = p.ovsGain.toByte()
        send(b, 0)
    }

    /** Erases the application. Returns the bootloader status (0 = OK), or -1 when it did not answer. */
    fun blErase(): Int {
        val r = send(byteArrayOf(CMD_BL_ERASE_FLASH, 0x34, 0x12, 0x21, 0x43), 6000) ?: return -1
        return r.u(0)
    }

    /** Programs one record. Returns the bootloader status, or -1 when it did not answer. */
    fun blProgram(address: Long, data: ByteArray, len: Int): Int {
        require(len in 1..HexFile.MAX_RECORD_DATA)
        val b = ByteArray(13 + len)
        b[0] = CMD_BL_PROGRAM_FLASH
        b[1] = 0x34
        b[2] = 0x12
        b[3] = 0x21
        b[4] = 0x43
        for (i in 0 until 4) b[5 + i] = ((address shr (8 * i)) and 0xFF).toByte()
        b[9] = len.toByte()
        System.arraycopy(data, 0, b, 13, len)
        val r = send(b, 1000) ?: return -1
        return r.u(0)
    }

    /** true when the bootloader answered. */
    fun blProgramComplete(): Boolean =
        send(byteArrayOf(CMD_BL_PROGRAM_COMPLETE, 0x34, 0x12, 0x21, 0x43), 1000) != null

    fun blJumpToApplication() {
        send(byteArrayOf(CMD_BL_JUMP_TO_APP), 0)
    }

    // ---- remote control and settings (firmware protocol 1) ----

    /** null when the firmware does not answer: it has no remote control. */
    fun appInfo(): AppInfo? {
        val r = send(byteArrayOf(CMD_APP_GET_INFO), 1000) ?: return null
        return AppInfo(minor = r.u(0), major = r.u(1), board = r.u(2), protocol = r.u(3))
    }

    fun getState(): DeviceState? {
        val r = send(byteArrayOf(CMD_GET_STATE), 1000) ?: return null
        return DeviceState(
            set = r.u16(0),
            target = r.u16(2),
            presets = intArrayOf(r.u16(4), r.u16(6), r.u16(8), r.u16(10)),
            holder = r.u16(12),
            sleep = r.u16(14),
            min = r.u16(16),
            max = r.u16(18),
            mode = r.u(20),
            flags = r.u(21),
            actIron = r.u(22),
            tempStep = r.u(23).coerceAtLeast(1)
        )
    }

    /** Sets the temperature in degrees C; the station limits it like the knob. Returns the temperature that was set. */
    fun setTemp(degC: Int): Int? {
        val r = send(byteArrayOf(CMD_SET_TEMP, (degC and 255).toByte(), ((degC shr 8) and 255).toByte()), 1000) ?: return null
        AppLog.info("Set temperature " + degC + " -> " + r.u16(0))
        return r.u16(0)
    }

    fun selectPreset(index: Int): Int? {
        val r = send(byteArrayOf(CMD_PRESET, index.toByte()), 1000) ?: return null
        return r.u16(0)
    }

    /** Returns true while the station sleeps, null when it did not answer. */
    fun sleep(on: Boolean): Boolean? {
        val r = send(byteArrayOf(CMD_SLEEP, if (on) 1 else 0), 1000) ?: return null
        return r.u(0) != 0
    }

    /** Two-iron adapter: returns the active iron. */
    fun switchIron(): Int? {
        val r = send(byteArrayOf(CMD_SWITCH_IRON), 1000) ?: return null
        return r.u(0)
    }

    /** Saves the PID values in use for the connected iron in the station. 0 = done, 1 no iron, 2 out of range, 3 memory full, null = no answer. */
    fun pidSave(): Int? = send(byteArrayOf(CMD_PID_SAVE), 2000)?.u(0)

    /** Forgets the saved PID values of the connected iron. 0 = done, 1 no iron, 2 none saved, null = no answer. */
    fun pidClear(): Int? = send(byteArrayOf(CMD_PID_CLEAR), 2000)?.u(0)

    /** True when the station holds saved PID values for the connected iron, null = no answer. */
    fun pidSaved(): Boolean? = send(byteArrayOf(CMD_PID_SAVED), 1000)?.let { it.u(0) != 0 }

    /** All station settings (0..28) in menu units: degrees for T1-T4, HOLDER T and SLEEP T, raw otherwise. Needs protocol 3. */
    fun getParams(): IntArray? {
        val r = send(byteArrayOf(CMD_GET_PARAMS), 1000) ?: return null
        return IntArray(29) { r.u16(it * 2) }
    }

    /** Sets one setting. Returns Pair(status, value now in the station): status 0 done, 1 not settable, 2 out of range, 3 station is in its menu. */
    fun setParam(id: Int, value: Int): Pair<Int, Int>? {
        val r = send(byteArrayOf(CMD_SET_PARAM, id.toByte(), (value and 255).toByte(), ((value shr 8) and 255).toByte()), 1500) ?: return null
        AppLog.info("Setting " + id + " = " + value + " -> status " + r.u(1) + ", now " + r.u16(2))
        return Pair(r.u(1), r.u16(2))
    }

    /** The power-up name (up to 10 characters, trailing spaces removed), null when the firmware has no name command (protocol 4). */
    fun getName(): String? {
        val r = send(byteArrayOf(CMD_GET_NAME), 1000) ?: return null
        return String(CharArray(10) { r.u(it).toChar() }).trimEnd()
    }

    /** 0 done, 2 character not allowed, 3 station is in its menu, null no answer. */
    fun setName(name: String): Int? {
        val b = ByteArray(11)
        b[0] = CMD_SET_NAME
        val padded = name.padEnd(10, ' ').substring(0, 10)
        for (i in 0 until 10) b[i + 1] = padded[i].code.toByte()
        return send(b, 1500)?.u(0)
    }

    /** The 64 settings bytes of the station (the pincode is left out by the firmware), or null. */
    fun readSettings(): ByteArray? {
        val out = ByteArray(SETTINGS_SIZE)
        var addr = 0
        while (addr < SETTINGS_SIZE) {
            val n = minOf(SETTINGS_CHUNK, SETTINGS_SIZE - addr)
            val r = send(byteArrayOf(CMD_READ_SETTINGS, addr.toByte(), n.toByte()), 1000) ?: return null
            if (r.u(2) != 0 || r.u(1) != n) return null
            System.arraycopy(r, 3, out, addr, n)
            addr += n
        }
        return out
    }

    /** Writes the 64 settings bytes. The station must be restarted afterwards ([restartDevice]) to use them. */
    fun writeSettings(data: ByteArray): Boolean {
        require(data.size == SETTINGS_SIZE)
        var addr = 0
        while (addr < SETTINGS_SIZE) {
            val n = minOf(SETTINGS_CHUNK, SETTINGS_SIZE - addr)
            val b = ByteArray(5 + n)
            b[0] = CMD_WRITE_SETTINGS
            b[1] = 0x5A
            b[2] = 0xA5.toByte()
            b[3] = addr.toByte()
            b[4] = n.toByte()
            System.arraycopy(data, addr, b, 5, n)
            val r = send(b, 3000) ?: return false
            if (r.u(0) != 0) return false
            addr += n
        }
        return true
    }

    /** The 8 saved PID slots of the station (12 bytes each, zeros = empty). Needs protocol 5. */
    fun readPidSlots(): List<ByteArray>? {
        val out = ArrayList<ByteArray>()
        for (slot in 0 until PID_SLOTS) {
            val r = send(byteArrayOf(CMD_PID_SLOT_READ, slot.toByte()), 1500) ?: return null
            if (r.u(1) != 0) return null
            out.add(ByteArray(PID_SLOT_LEN) { r[2 + it] })
        }
        return out
    }

    fun writePidSlots(slots: List<ByteArray>): Boolean {
        for ((slot, data) in slots.withIndex()) {
            val b = ByteArray(3 + 1 + PID_SLOT_LEN)
            b[0] = CMD_PID_SLOT_WRITE
            b[1] = 0x5A
            b[2] = 0xA5.toByte()
            b[3] = slot.toByte()
            System.arraycopy(data, 0, b, 4, PID_SLOT_LEN)
            val r = send(b, 3000) ?: return false
            if (r.u(0) != 0) return false
        }
        return true
    }

    // ---- ramp mode (firmware protocol 7) ----

    /**
     * The ramp parameters: idle C, peak C, rate C/s, dwell 0.1 s, lockout s, idle time-out min, contact duty jump %, contact dip 0.5 C, ready limit C,
     * protocol 8 adds 4 values (contact start, no longer used), protocol 9 the start (0 knob/app, 1 lift), start delay 0.1 s, maximum rate 0.1 C/s
     * and the number of steps.
     * n = 9 (protocol 7) or 13 (protocol 8).
     */
    fun getRampPars(n: Int = RAMP_PARS): IntArray? {
        val r = send(byteArrayOf(CMD_RAMP_GET), 1000) ?: return null
        if (r.u(0) != 0) return null
        return IntArray(n) { r.u16(1 + it * 2) }
    }

    /** 0 done, 1 bad key, 2 out of range, 3 a ramp is running, null no answer. */
    fun setRampPars(v: IntArray): Int? {
        val b = ByteArray(3 + v.size * 2)
        b[0] = CMD_RAMP_SET
        b[1] = 0x5A
        b[2] = 0xA5.toByte()
        for (i in v.indices) {
            b[3 + i * 2] = (v[i] and 255).toByte()
            b[4 + i * 2] = ((v[i] shr 8) and 255).toByte()
        }
        return send(b, 3000)?.u(0)
    }

    /** cmd 0 leave, 1 enter, 2 trigger, 3 abort. Returns Pair(status 0 done / 1 not possible / 3 station in menu, state). */
    fun rampControl(cmd: Int): Pair<Int, Int>? {
        val r = send(byteArrayOf(CMD_RAMP_CONTROL, cmd.toByte()), 1500) ?: return null
        AppLog.info("Ramp control " + cmd + " -> status " + r.u(0) + ", state " + r.u(1))
        return Pair(r.u(0), r.u(1))
    }

    fun rampStatus(): RampStatus? {
        val r = send(byteArrayOf(CMD_RAMP_STATUS), 1000) ?: return null
        return RampStatus(r.u(0), r.u(1) != 0, r.u16(2), r.u16(4), r.u16(6), r.u16(8),
            r.u(22), r.u(23), r.u16(24))
    }

    /** Profile steps (protocol 9): number of steps, 6 x (temperature C, rate 0.1 C/s, hold 0.1 s), stored profile they came from (protocol 10, -1 = none). */
    fun getRampSteps(withSlot: Boolean = false): RampSteps? {
        val r = send(byteArrayOf(CMD_RAMP_STEPS_GET), 1000) ?: return null
        if (r.u(0) != 0) return null
        val a = if (withSlot) r.u(38) else 0xFF
        return RampSteps(r.u(1), IntArray(RAMP_STEPS * 3) { r.u16(2 + it * 2) }, if (a < RAMP_SLOTS) a else -1)
    }

    /** Stored profile in the station (protocol 10); null = no answer, RampSlot.count 0 = empty slot. */
    fun rampSlotRead(slot: Int): RampSlot? {
        val r = send(byteArrayOf(CMD_RAMP_SLOT_READ, slot.toByte()), 1000) ?: return null
        if (r.u(0) != slot) return null
        if (r.u(1) == 1) return RampSlot(slot, "", 0, IntArray(RAMP_STEPS * 3))
        if (r.u(1) != 0 || r.u(12) !in 1..RAMP_STEPS) return null
        val nb = StringBuilder()
        for (i in 0 until RAMP_NAME_LEN) { val c = r.u(2 + i); if (c == 0) break; nb.append(c.toChar()) }
        return RampSlot(slot, nb.toString(), r.u(12), IntArray(RAMP_STEPS * 3) { r.u16(13 + it * 2) })
    }

    /** 0 ok, 1 bad key, 2 bad slot or values, null no answer. name: up to 10 printable ASCII characters. */
    fun rampSlotWrite(slot: Int, name: String, count: Int, s: IntArray): Int? {
        val b = ByteArray(15 + RAMP_STEPS * 6)
        b[0] = CMD_RAMP_SLOT_WRITE
        b[1] = 0x5A
        b[2] = 0xA5.toByte()
        b[3] = slot.toByte()
        for (i in 0 until RAMP_NAME_LEN) b[4 + i] = if (i < name.length) name[i].code.toByte() else 0
        b[14] = count.toByte()
        for (i in 0 until RAMP_STEPS * 3) {
            b[15 + i * 2] = (s[i] and 255).toByte()
            b[16 + i * 2] = ((s[i] shr 8) and 255).toByte()
        }
        return send(b, 3000)?.u(0)
    }

    /** 0 ok, 1 bad key, 2 bad slot, null no answer. */
    fun rampSlotDelete(slot: Int): Int? = send(byteArrayOf(CMD_RAMP_SLOT_DELETE, 0x5A, 0xA5.toByte(), slot.toByte()), 2000)?.u(0)

    /** Makes a stored profile the active steps: 0 ok, 1 empty, 2 not valid with the station's values, 3 a profile is running, null no answer. */
    fun rampSlotLoad(slot: Int): Int? = send(byteArrayOf(CMD_RAMP_SLOT_LOAD, slot.toByte()), 3000)?.u(0)

    /** 0 done, 1 bad key, 2 out of range, 3 a profile is running, null no answer. s = 6 x 3 values. */
    fun setRampSteps(count: Int, s: IntArray): Int? {
        val b = ByteArray(4 + RAMP_STEPS * 6)
        b[0] = CMD_RAMP_STEPS_SET
        b[1] = 0x5A
        b[2] = 0xA5.toByte()
        b[3] = count.toByte()
        for (i in 0 until RAMP_STEPS * 3) {
            b[4 + i * 2] = (s[i] and 255).toByte()
            b[5 + i * 2] = ((s[i] shr 8) and 255).toByte()
        }
        return send(b, 3000)?.u(0)
    }

    fun restartDevice() {
        AppLog.info("Restart station")
        send(byteArrayOf(CMD_RESTART, 0x5A, 0xA5.toByte()), 0)
    }

    companion object {
        const val BT_RETRY_MS = 8000L
        const val SETTINGS_SIZE = 64
        const val SETTINGS_CHUNK = 48
        const val CMD_APP_GET_INFO: Byte = 0x80.toByte()
        const val CMD_GET_STATE: Byte = 0x10
        const val CMD_SET_TEMP: Byte = 0x11
        const val CMD_PID_SAVE: Byte = 0x15
        const val CMD_PID_CLEAR: Byte = 0x16
        const val CMD_PID_SAVED: Byte = 0x17
        const val CMD_GET_PARAMS: Byte = 0x40
        const val CMD_SET_PARAM: Byte = 0x41
        const val CMD_GET_NAME: Byte = 0x42
        const val CMD_SET_NAME: Byte = 0x43
        const val CMD_PID_SLOT_READ: Byte = 0x44
        const val CMD_PID_SLOT_WRITE: Byte = 0x45
        const val RAMP_PARS = 9
        const val RAMP_PARS8 = 13
        const val RAMP_PARS9 = 16
        const val RAMP_STEPS = 6
        const val CMD_RAMP_STEPS_GET: Byte = 0x56
        const val CMD_RAMP_STEPS_SET: Byte = 0x57
        const val CMD_RAMP_SLOT_READ: Byte = 0x58
        const val CMD_RAMP_SLOT_WRITE: Byte = 0x59
        const val CMD_RAMP_SLOT_DELETE: Byte = 0x5A
        const val CMD_RAMP_SLOT_LOAD: Byte = 0x5B
        const val RAMP_SLOTS = 10
        const val RAMP_NAME_LEN = 10
        const val CMD_RAMP_GET: Byte = 0x50
        const val CMD_RAMP_SET: Byte = 0x51
        const val CMD_RAMP_CONTROL: Byte = 0x52
        const val CMD_RAMP_STATUS: Byte = 0x53
        const val PID_SLOTS = 8
        const val PID_SLOT_LEN = 12
        const val CMD_PRESET: Byte = 0x12
        const val CMD_SLEEP: Byte = 0x13
        const val CMD_SWITCH_IRON: Byte = 0x14
        const val CMD_READ_SETTINGS: Byte = 0x20
        const val CMD_WRITE_SETTINGS: Byte = 0x21
        const val CMD_RESTART: Byte = 0x22
        const val VID = 0x04D8
        const val PID = 0x003C
        const val ACTION_PERMISSION = "org.unisolder.android.USB_PERMISSION"

        const val CMD_APP_SET_PID: Byte = 3
        const val CMD_APP_GET_PID: Byte = 4
        const val CMD_DEV_GET_OPERATING_MODE: Byte = 0x61
        const val CMD_APP_JUMP_TO_BOOTLOADER: Byte = 0x81.toByte()
        const val CMD_BL_ERASE_FLASH: Byte = 0xE1.toByte()
        const val CMD_BL_PROGRAM_FLASH: Byte = 0xE2.toByte()
        const val CMD_BL_JUMP_TO_APP: Byte = 0xE4.toByte()
        const val CMD_BL_PROGRAM_COMPLETE: Byte = 0xE5.toByte()
    }
}
