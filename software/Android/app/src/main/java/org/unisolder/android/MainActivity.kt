package org.unisolder.android

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
private const val REQ_HEX = 1
private const val REQ_BT = 2
private const val BT_INSTRUCTIONS_URL = "https://github.com/fwhaitsma-sudo/UniSolder-5.2/blob/stable/software/esp32/README.md"

class MainActivity : Activity(), DeviceLink.Listener {
    private lateinit var link: DeviceLink
    private val ui = Handler(Looper.getMainLooper())
    private val io: ExecutorService = Executors.newSingleThreadExecutor()

    private lateinit var statusText: TextView
    private lateinit var connectButton: Button
    private lateinit var controlPage: ControlPage
    private lateinit var toolsPage: ToolsPage
    private lateinit var dashboard: DashboardView
    private lateinit var recordButton: Button
    private lateinit var prefs: Prefs
    private lateinit var pidTools: PidTools
    private val pages = ArrayList<View>()
    private val tabs = ArrayList<Button>()

    // live page
    private lateinit var readout: TextView
    private lateinit var setValue: TextView
    private lateinit var powerText: TextView
    private lateinit var powerBar: ProgressBar
    private lateinit var chart: ChartView
    private lateinit var pauseButton: Button
    private var paused = false
    private var sampleCount = 0
    private var tipOut = false
    private var lastTemp = Float.NaN
    private var calm = 0
    private var refAdc = Float.NaN
    private var refWs = 0f

    // PID page
    private class PidField(val max: Int, val format: (Int) -> String) {
        lateinit var bar: SeekBar
        lateinit var label: TextView
    }

    private val pidFields = listOf(
        PidField(32767) { "Kp = " + String.format(Locale.US, "%.2f", it / 32767.0) },
        PidField(3277) { "Ki = " + String.format(Locale.US, "%.3f", it / 32767.0) },
        PidField(32) { "DGain = $it" },
        PidField(100) { "OVFGain = $it" },
        PidField(256) { "Gain = $it" }
    )
    private var pid: Pid? = null
    private var loadingPid = false
    private var pidSendPending = false
    private val pidSendRunnable = Runnable { sendPidNow() }
    private lateinit var pidReload: Button

    // firmware page
    private lateinit var fwInfo: TextView
    private lateinit var fwPick: Button
    private lateinit var fwStart: Button
    private lateinit var fwProgress: ProgressBar
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView
    private var hex: HexFile? = null
    private var hexName = ""
    private var updating = false

    private val pollTick = object : Runnable {
        override fun run() {
            link.poll()
            ui.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        link = DeviceLink(this)
        link.listener = this
        buildUi()
        logView.text = AppLog.text()
        AppLog.listener = { line -> runOnUiThread { appendLog(line) } }
        link.start()
    }

    override fun onResume() {
        super.onResume()
        link.foreground=true
        ui.removeCallbacks(pollTick)
        ui.post(pollTick)
    }

    override fun onPause() {
        link.foreground=false
        ui.removeCallbacks(pollTick)
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        link.poll()
    }

    override fun onDestroy() {
        pendingWifi?.dismiss()
        pendingWifi=null
        controlPage.destroy()
        toolsPage.recorder.stop()
        AppLog.listener = null
        link.listener = null
        link.stop()
        io.shutdownNow()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (dashboard.visibility == View.VISIBLE) {
            closeDashboard()
        } else if (controlPage.closeSettings()) {
            // the settings page was open: closed it
        } else if (updating) {
            Toast.makeText(this, "Firmware update in progress", Toast.LENGTH_SHORT).show()
        } else {
            super.onBackPressed()
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    // ------------------------------------------------------------------ UI

    private fun panel(fill: String = "#13171C", radius: Int = 17) =
        android.graphics.drawable.GradientDrawable().apply {
            setColor(Color.parseColor(fill))
            cornerRadius = dp(radius).toFloat()
            setStroke(dp(1),Color.parseColor("#252A32"))
        }

    private fun buildUi() {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL

        val statusRow = LinearLayout(this)
        statusRow.orientation = LinearLayout.HORIZONTAL
        statusRow.gravity = Gravity.CENTER_VERTICAL
        statusRow.setPadding(dp(12), dp(8), dp(12), dp(4))
        val brand = TextView(this).apply {
            text = android.text.SpannableString("UniSolder").apply {
                setSpan(android.text.style.ForegroundColorSpan(Color.parseColor("#FFB454")),3,9,33)
            }
            textSize = 19f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(0,0,dp(8),0)
        }
        statusRow.addView(brand)
        statusText = TextView(this)
        statusText.text = "Not connected"
        statusText.textSize = 12f
        statusText.gravity = Gravity.CENTER
        statusText.maxLines = 2
        statusRow.addView(statusText, LinearLayout.LayoutParams(0, WRAP, 1f))
        connectButton = Button(this)
        connectButton.text = "Retry"
        connectButton.setOnClickListener { link.retry() }
        fun strip(row:LinearLayout) = android.widget.HorizontalScrollView(this).apply {
            isFillViewport=true
            addView(row, FrameLayout.LayoutParams(WRAP,WRAP))
        }
        root.addView(connectionBar())
        updateBtButton()

        val content = FrameLayout(this)
        root.addView(content, LinearLayout.LayoutParams(MATCH, 0, 1f))
        toolsPage = ToolsPage(this, io, prefs)
        dashboard = DashboardView(this) { closeDashboard() }
        pages.add(buildLivePage())
        controlPage = ControlPage(this, link, io)
        pages.add(controlPage.view)
        pages.add(buildPidPage())
        pages.add(toolsPage.view)
        pages.add(buildFirmwarePage())
        pages.add(buildMorePage())
        for (p in pages) content.addView(p, FrameLayout.LayoutParams(MATCH, MATCH))

        val tabBar = LinearLayout(this)
        tabBar.orientation = LinearLayout.HORIZONTAL
        val names = listOf("Live", "Control", "PID", "Tools", "Firmware", "More")
        for (i in names.indices) {
            val b = Button(this)
            b.text = names[i]
            b.minWidth = 0
            b.minimumWidth = 0
            b.textSize = 13f
            b.isAllCaps = false
            b.setPadding(dp(2), 0, dp(2), 0)
            b.tag = "tab"       // spaceButtons() keeps the narrow padding so six tabs fit
            b.setOnClickListener { showPage(i) }
            tabs.add(b)
            b.ellipsize = null
            b.maxLines = 1
            // content-sized with the spare width shared out: a label is never cut short
            val tlp = LinearLayout.LayoutParams(WRAP, WRAP, 1f)
            tlp.setMargins(dp(2), dp(2), dp(2), dp(2))
            tabBar.addView(b, tlp)
        }
        root.addView(strip(tabBar))

        val frame = FrameLayout(this)
        frame.addView(root, FrameLayout.LayoutParams(MATCH, MATCH))
        frame.addView(dashboard, FrameLayout.LayoutParams(MATCH, MATCH))
        setContentView(frame)
        spaceButtons(frame)
        toolsPage.onRecordingChanged = { on -> recordButton.text = if (on) "Stop rec" else "Record" }
        showPage(0)
        applyPid(null)
    }

    private fun showPage(index: Int) {
        for (i in pages.indices) {
            pages[i].visibility = if (i == index) View.VISIBLE else View.GONE
            tabs[i].setTextColor(Color.parseColor(if(i==index) "#FFB454" else "#AAB4C0"))
            tabs[i].background = panel(if(i==index) "#30251B" else "#13171C",10)
        }
        if (::controlPage.isInitialized) controlPage.setActive(index == 1)
        if (::toolsPage.isInitialized) toolsPage.setActive(index == 3)
    }

    private fun buildLivePage(): View {
        val page = LinearLayout(this)
        page.orientation = LinearLayout.VERTICAL
        page.setPadding(dp(8), 0, dp(8), dp(4))

        val compact = resources.configuration.screenHeightDp < 540
        val metrics = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = panel()
            setPadding(dp(14),dp(if(compact) 3 else 12),dp(14),dp(if(compact) 2 else 10))
        }
        val stats = LinearLayout(this)
        fun metric(title:String): TextView {
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            col.addView(TextView(this).apply {
                text = title
                textSize = 13f
                setTextColor(Color.parseColor("#AAB4C0"))
            })
            stats.addView(col,LinearLayout.LayoutParams(0,WRAP,1f))
            return TextView(this).also { col.addView(it) }
        }
        readout = metric("Tip temperature")
        setValue = metric("Setpoint")
        setValue.text = "—"
        setValue.setTextColor(Color.parseColor("#82C7FF"))
        setValue.textSize = if(compact) 19f else 24f
        setValue.setTypeface(Typeface.DEFAULT,Typeface.BOLD)
        readout.setTextColor(Color.parseColor("#FFB454"))
        readout.setTypeface(Typeface.DEFAULT,Typeface.BOLD)
        readout.maxLines = 1
        readout.setAutoSizeTextTypeUniformWithConfiguration(15,if(compact) 21 else 33,1,android.util.TypedValue.COMPLEX_UNIT_SP)
        metrics.addView(stats)
        page.addView(metrics)

        readout.text = "No data"
        for (value in listOf(readout,setValue)) {
            value.layoutParams=LinearLayout.LayoutParams(MATCH,dp(if(compact) 32 else 46))
            value.gravity=Gravity.START or Gravity.CENTER_VERTICAL
            value.maxLines=1
        }


        // heater power: 100% is the heater on all the time
        val powerRow = LinearLayout(this)
        powerRow.orientation = LinearLayout.HORIZONTAL
        powerRow.gravity = Gravity.CENTER_VERTICAL
        powerRow.setPadding(0, 0, 0, dp(4))
        val powerLabel = TextView(this)
        powerLabel.text = "Heater duty"
        powerLabel.setTextColor(Color.parseColor("#AAB4C0"))
        powerLabel.textSize = 13f
        powerRow.addView(powerLabel)
        powerBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        powerBar.max = 100
        powerBar.progressTintList = ColorStateList.valueOf(Color.rgb(103, 216, 189))
        val barParams = LinearLayout.LayoutParams(0, dp(14), 1f)
        barParams.setMargins(dp(10), 0, dp(10), 0)
        powerRow.addView(powerBar, barParams)
        powerText = TextView(this)
        powerText.textSize = 18f
        powerText.typeface = Typeface.MONOSPACE
        powerText.minWidth = dp(64)
        powerText.gravity = Gravity.END
        powerText.text = "—"
        powerRow.addView(powerText)
        powerText.setTextColor(Color.parseColor("#67D8BD"))
        metrics.addView(powerRow)

        chart = ChartView(this)
        chart.background = panel()
        page.addView(chart, LinearLayout.LayoutParams(MATCH, 0, 1f).apply { topMargin=dp(8) })

        val grid = GridLayout(this)
        grid.columnCount = if(compact) 5 else 3
        for (s in chart.series) {
            val chip = TextView(this)
            chip.text = "● " + s.name
            chip.setTextColor(s.color)
            chip.textSize = 13f
            chip.setPadding(dp(5), dp(8), dp(5), dp(8))
            chip.maxLines = 1
            chip.alpha = if (s.visible) 1f else 0.66f
            chip.setOnClickListener {
                s.visible = !s.visible
                chip.alpha = if (s.visible) 1f else 0.66f
                chart.invalidate()
            }
            grid.addView(chip, GridLayout.LayoutParams().apply { columnSpec=GridLayout.spec(GridLayout.UNDEFINED,1f) })
        }
        page.addView(android.widget.HorizontalScrollView(this).apply { isFillViewport=true; addView(grid) })

        val buttons = LinearLayout(this).apply { tag="actions" }
        buttons.orientation = LinearLayout.HORIZONTAL
        pauseButton = Button(this)
        pauseButton.text = "Pause"
        pauseButton.setOnClickListener {
            paused = !paused
            pauseButton.text = if (paused) "Resume" else "Pause"
        }
        buttons.addView(pauseButton, LinearLayout.LayoutParams(0, WRAP, 1f))
        recordButton = Button(this)
        recordButton.text = "Record"
        recordButton.setOnClickListener { toolsPage.toggleRecording() }
        buttons.addView(recordButton, LinearLayout.LayoutParams(0, WRAP, 1f))
        val dashButton = Button(this)
        dashButton.text = "Dashboard"
        dashButton.setOnClickListener { openDashboard() }
        buttons.addView(dashButton, LinearLayout.LayoutParams(0, WRAP, 1.3f))
        buttons.addView(chart.windowPicker(), LinearLayout.LayoutParams(0, WRAP, 0.94f))
        page.addView(buttons)
        return page
    }

    private fun buildPidPage(): View {
        val scroll = ScrollView(this)
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(16), dp(8), dp(16), dp(16))

        val note = TextView(this)
        note.text = "Moving a slider sends the value to the connected iron immediately, as in the Windows application."
        col.addView(note)

        for (f in pidFields) {
            val label = TextView(this)
            label.textSize = 18f
            label.setPadding(0, dp(16), 0, 0)
            label.text = f.format(0)
            f.label = label
            val bar = SeekBar(this)
            bar.thumbTintList = android.content.res.ColorStateList.valueOf(0xFFFFC107.toInt())
            bar.progressTintList = android.content.res.ColorStateList.valueOf(0xFFFFC107.toInt())
            bar.max = f.max
            bar.isEnabled = false
            bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    f.label.text = f.format(progress)
                    if (fromUser && !loadingPid) schedulePidSend()
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {}

                override fun onStopTrackingTouch(sb: SeekBar?) {
                    if (!loadingPid) {
                        ui.removeCallbacks(pidSendRunnable)
                        sendPidNow()
                    }
                }
            })
            f.bar = bar
            col.addView(label)
            col.addView(bar, LinearLayout.LayoutParams(MATCH, WRAP))
        }

        pidReload = Button(this)
        pidReload.text = "Read from iron"
        pidReload.setOnClickListener { loadPid() }
        col.addView(pidReload)

        pidTools = PidTools(this, io, link, prefs, { pid }, { setPidValues(it) }, { loadPid() })
        col.addView(pidTools.view, LinearLayout.LayoutParams(MATCH, WRAP))

        scroll.addView(col, FrameLayout.LayoutParams(MATCH, WRAP))
        return scroll
    }

    private lateinit var btButton: Button

    internal fun markRoute(button:Button, live:Boolean) {
        if(button.isSelected==live)return
        button.isSelected=live
        if(live) button.background=panel("#10312C",14)
        else button.setBackgroundResource(R.drawable.monitor_button)
        button.setTextColor(if(live) Color.parseColor("#67D8BD") else Color.WHITE)
    }

    internal fun connectionBar(wifi:Button?=null, close:(()->Unit)?=null):View {
        val row=LinearLayout(this).apply {
            tag="routes"
            val inset=if(wifi==null)dp(8) else 0
            setPadding(inset,0,inset,0)
        }
        fun add(b:Button) { row.addView(b,LinearLayout.LayoutParams(WRAP,dp(48),1f)) }
        if(wifi==null)add(connectButton)
        val local=Button(this).apply {
            text="Bluetooth"
            setOnClickListener {
                if(close!=null) {
                    close()
                    window.decorView.post { showPage(0) }
                    if(!link.connected) {
                        if(link.btEnabled && link.btAddress.isNotEmpty())link.retry() else chooseBluetooth()
                    }
                } else if(!link.connected || link.viaBluetooth) chooseBluetooth()
            }
        }
        if(wifi==null)btButton=local
        add(local)
        add((wifi ?: Button(this)).apply {
            text="Wi-Fi"
            if(wifi==null)setOnClickListener { quickWifi() }
            else isClickable=false
        })
        add(Button(this).apply {
            text="Setup"
            setOnClickListener { close?.invoke(); quickWifi(true) }
        })
        if(wifi!=null)spaceButtons(row)
        return android.widget.HorizontalScrollView(this).apply {
            isFillViewport=true
            addView(row,FrameLayout.LayoutParams(WRAP,WRAP))
        }
    }
    private lateinit var moreStatus: TextView
    private lateinit var moreToggle: Button

    /** Last tab: optional extras. Bluetooth needs hardware most users do not have, so it is unlocked here. */
    private fun buildMorePage(): View {
        val scroll = ScrollView(this)
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(16), dp(12), dp(16), dp(12))

        val title = TextView(this)
        title.text = "Bluetooth (optional)"
        title.textSize = 20f
        col.addView(title)

        val info = TextView(this)
        info.text = "The app can connect to the station over Bluetooth instead of the USB cable. " +
                "This needs extra hardware: an ESP32 module built into the station, wired to the front board and " +
                "flashed with the UniSolder bridge file. Without that hardware Bluetooth does nothing, so only unlock it " +
                "if you have installed it.\n\nThe instructions on GitHub explain the parts, the wiring, flashing and pairing."
        info.setPadding(0, dp(8), 0, dp(8))
        col.addView(info)

        val docs = Button(this)
        docs.text = "Open the instructions on GitHub"
        docs.setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(BT_INSTRUCTIONS_URL)))
            } catch (e: Exception) {
                showMessage("Instructions", "No browser found. The instructions are at:\n" + BT_INSTRUCTIONS_URL)
            }
        }
        col.addView(docs)

        moreToggle = Button(this)
        moreToggle.setOnClickListener { toggleBluetooth() }
        col.addView(moreToggle)

        moreStatus = TextView(this)
        moreStatus.setPadding(0, dp(8), 0, 0)
        col.addView(moreStatus)

        scroll.addView(col, ViewGroup.LayoutParams(MATCH, WRAP))
        updateMore()
        return scroll
    }

    private fun updateMore() {
        val on = link.btEnabled
        moreToggle.text = if (on) "Turn Bluetooth off" else "I have the hardware: unlock Bluetooth"
        moreStatus.text = if (on) "Bluetooth is unlocked. Use the Bluetooth button at the top to choose the bridge."
        else "Bluetooth is locked: the Bluetooth button is hidden and the app never tries it."
        updateBtButton()
    }

    /** Hidden while Bluetooth is locked. Otherwise it names the connection in use: "USB" (does nothing) or "Bluetooth" (opens the bridge settings). */
    private fun updateBtButton() {
        markRoute(btButton,link.connected)
        if (!link.btEnabled) {
            btButton.visibility = View.GONE
            return
        }
        btButton.visibility = View.VISIBLE
        btButton.text = if (link.connected && !link.viaBluetooth) "USB" else "Bluetooth"
    }

    private fun toggleBluetooth() {
        if (link.btEnabled) {
            AlertDialog.Builder(this).setTitle("Turn Bluetooth off")
                .setMessage("The app forgets the chosen bridge and disconnects. You can unlock Bluetooth again here.")
                .setPositiveButton("Turn off") { _, _ ->
                    io.execute {
                        link.stopBluetooth()
                        link.btEnabled = false
                        link.retry()
                        runOnUiThread { updateMore() }
                    }
                }
                .setNegativeButton("Cancel", null).show()
        } else {
            AlertDialog.Builder(this).setTitle("Unlock Bluetooth")
                .setMessage("This only works with the extra hardware: an ESP32 module installed in the station and flashed with the UniSolder bridge file. Do you have it?")
                .setPositiveButton("Yes, unlock") { _, _ ->
                    link.btEnabled = true
                    updateMore()
                    showMessage("Bluetooth", "Unlocked. Pair the \"UniSolder\" device in the Android Bluetooth settings, then press Bluetooth at the top to choose it.")
                }
                .setNegativeButton("Cancel", null).show()
        }
    }

    private fun buildFirmwarePage(): View {
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(16), dp(8), dp(16), dp(8))

        val note = TextView(this)
        note.text = "Choose the .hex file built for the bootloader (PIC32_with_bootloader). " +
                "During the update the station restarts in bootloader mode and Android may ask for USB access again: allow it. " +
                "Keep the cable connected and this app open until it says the update is finished."
        col.addView(note)

        fwPick = Button(this)
        fwPick.text = "Choose HEX file"
        fwPick.setOnClickListener { pickHex() }
        col.addView(fwPick)

        fwInfo = TextView(this)
        fwInfo.text = "No file selected"
        fwInfo.setPadding(0, dp(4), 0, dp(4))
        col.addView(fwInfo)

        fwStart = Button(this)
        fwStart.text = "Update firmware"
        fwStart.isEnabled = false
        fwStart.setOnClickListener { confirmUpdate() }
        col.addView(fwStart)

        fwProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        fwProgress.max = 1
        fwProgress.progressTintList = ColorStateList.valueOf(Color.rgb(255, 193, 7))   // yellow, like the sliders
        col.addView(fwProgress, LinearLayout.LayoutParams(MATCH, WRAP))

        logView = TextView(this)
        logView.typeface = Typeface.MONOSPACE
        logView.textSize = 11f
        logScroll = ScrollView(this)
        logScroll.addView(logView)
        col.addView(logScroll, LinearLayout.LayoutParams(MATCH, 0, 1f))
        return col
    }

    private fun appendLog(line: String) {
        if (logView.length() > 30000) logView.text = AppLog.text() else logView.append("\n" + line)
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    /** Makes the buttons a little smaller and gives each a gap, so neighbouring buttons do not run into each other. */
    private fun spaceButtons(v: View) {
        if (v is LinearLayout && v.orientation == LinearLayout.HORIZONTAL) v.isBaselineAligned=false
        if (v is Button) {
            val group=(v.parent as? View)?.tag
            val route=group=="routes"
            val compact=route || group=="actions" || v.tag=="tab"
            v.gravity=Gravity.CENTER
            val lp = v.layoutParams
            if (lp is ViewGroup.MarginLayoutParams) {
                val m = dp(if(v.tag=="tab") 2 else 4)
                lp.setMargins(maxOf(lp.leftMargin, m), maxOf(lp.topMargin, m), maxOf(lp.rightMargin, m), maxOf(lp.bottomMargin, m))
                v.layoutParams = lp
            }
            v.textSize = minOf(v.textSize / resources.displayMetrics.scaledDensity, 14f)
            if (v.tag != "multiline") {
                v.minHeight = dp(44)
                v.minimumHeight = dp(44)
            }
            v.minWidth = 0
            v.minimumWidth = 0
            val inset=dp(if(compact) 5 else 8)
            v.setPadding(inset,dp(4),inset,dp(4))
            if(compact) {
                v.maxLines=1
                if(group=="actions") v.setAutoSizeTextTypeUniformWithConfiguration(10,14,1,android.util.TypedValue.COMPLEX_UNIT_SP)
            }
        }
        if (v is ViewGroup) for (i in 0 until v.childCount) spaceButtons(v.getChildAt(i))
    }

    // ------------------------------------------------------------------ Bluetooth

    @android.annotation.SuppressLint("MissingPermission")
    private fun chooseBluetooth() {
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.BLUETOOTH_CONNECT), REQ_BT)
            return
        }
        val adapter = android.bluetooth.BluetoothAdapter.getDefaultAdapter()
        if (adapter == null || !adapter.isEnabled) {
            showMessage("Bluetooth", "Bluetooth is off or not available on this phone.")
            return
        }
        val devs = adapter.bondedDevices.toList().sortedBy { it.name ?: "" }
        val items = ArrayList<String>()
        for (d in devs) items.add((d.name ?: "?") + "\n" + d.address)
        items.add("Do not use Bluetooth")
        if (link.viaBluetooth) items.add("Change the bridge PIN\u2026")
        if (link.viaBluetooth) items.add("Wi-Fi setup")
        AlertDialog.Builder(this)
            .setTitle("Bluetooth bridge")
            .setMessage(if (devs.isEmpty()) "Pair the \"UniSolder\" device in the Android Bluetooth settings first." else null)
            .setItems(items.toTypedArray()) { _, which ->
                if (which < devs.size) {
                    link.btAddress = devs[which].address
                    askPin()
                } else if (which == devs.size + 1) {
                    askNewPin()
                } else if (which == devs.size + 2) {
                    wifiSetupDialog()
                } else {
                    io.execute {
                        link.stopBluetooth()
                        link.retry()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private val wifiPermission = 6174
    private var setupAfterPermission = false
    private var pendingWifi: AlertDialog? = null

    @android.annotation.SuppressLint("MissingPermission")
    private fun quickWifi(setupOnly: Boolean = false) {
        if(pendingWifi!=null || isFinishing || isDestroyed)return
        if(!setupOnly && !link.connected && ViewerStore.has(this,link.btAddress)){
            PrivateMonitor(this,link,toolsPage,controlPage,viewer=true){monitorSample}.show()
            return
        }
        if(link.connected && !link.viaBluetooth) {
            showMessage("Wi-Fi","Unplug USB first. Bluetooth authorizes the secure Wi-Fi session.")
            return
        }
        if(Build.VERSION.SDK_INT>=31 && checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT)!=PackageManager.PERMISSION_GRANTED) {
            setupAfterPermission=setupOnly
            requestPermissions(arrayOf(android.Manifest.permission.BLUETOOTH_CONNECT),wifiPermission)
            return
        }
        val adapter=android.bluetooth.BluetoothAdapter.getDefaultAdapter()
        if(adapter==null || !adapter.isEnabled) {
            showMessage("Wi-Fi","Turn on Bluetooth to authorize this session, then tap Wi-Fi.")
            return
        }
        if(!link.viaBluetooth) {
            val devices=adapter.bondedDevices.toList().sortedBy { it.name?:"" }
            if(devices.isEmpty()){
                showMessage("Wi-Fi","Pair the UniSolder bridge in Android Bluetooth settings first.")
                return
            }
            if(!link.btEnabled || devices.none { it.address==link.btAddress }){
                AlertDialog.Builder(this).setTitle("Choose the paired UniSolder bridge")
                    .setItems(devices.map{(it.name?:"Bridge")+"\n"+it.address}.toTypedArray()){_,index->
                        wifiPin(devices[index].address,setupOnly)
                    }.setNegativeButton("Cancel",null).show()
                return
            }
            if(!setupOnly && link.btPin.length!=8){ wifiPin(link.btAddress,false); return }
        }
        val wait=AlertDialog.Builder(this).setTitle(if(setupOnly)"Wi-Fi setup" else "Private Wi-Fi")
            .setMessage("Connecting to the Bluetooth bridge…")
            .setNegativeButton("Cancel",null).show()
        pendingWifi=wait
        wait.setOnDismissListener { if(pendingWifi===wait)pendingWifi=null }
        val deadline=android.os.SystemClock.elapsedRealtime()+20000L
        fun active()=pendingWifi===wait && wait.isShowing && !isDestroyed && !isFinishing
        fun finish() { pendingWifi=null; wait.dismiss() }
        fun checkBridge(wake:Boolean) {
            if(!active())return
            wait.setMessage("Checking the station network…")
            io.execute {
                val result=runCatching { link.wifiRequest(if(wake)"ON" else "STATUS") }.getOrDefault("Connection interrupted")
                runOnUiThread {
                    if(!active())return@runOnUiThread
                    val status=result.substringAfterLast('\n')
                    val current=result.startsWith("Bridge 1.5") || result.startsWith("Bridge 1.3") || result.startsWith("Bridge US52C-OTA-1.3")
                    when {
                        !link.viaBluetooth || !link.connected -> { finish();showMessage("Wi-Fi","Bluetooth disconnected. Tap Wi-Fi to retry.") }
                        status.startsWith("Connected ") && current -> {
                            finish()
                            PrivateMonitor(this,link,toolsPage,controlPage){monitorSample}.show()
                        }
                        android.os.SystemClock.elapsedRealtime()>=deadline -> {finish();wifiSetupDialog()}
                        current && !wake && status.startsWith("Wi-Fi off") -> checkBridge(true)
                        current && (wake || status.startsWith("Connecting")) ->
                            ui.postDelayed({checkBridge(false)},1000)
                        else -> {finish();wifiSetupDialog()}
                    }
                }
            }
        }
        fun awaitBluetooth() {
            if(!active())return
            when {
                link.connected && link.viaBluetooth -> {
                    if(setupOnly){finish();wifiSetupDialog()}
                    else if(link.btPin.length!=8){finish();askNewPin()}
                    else checkBridge(false)
                }
                statusText.text.toString().contains("wrong PIN",true) -> {finish();wifiPin(link.btAddress,setupOnly)}
                android.os.SystemClock.elapsedRealtime()>=deadline || link.connected -> {
                    finish()
                    showMessage("Wi-Fi","Bridge unavailable. Check Bluetooth and the station, then retry.")
                }
                else -> ui.postDelayed({awaitBluetooth()},250)
            }
        }
        if(!link.connected)link.retry()
        awaitBluetooth()
    }

    private fun wifiPin(address:String,setupOnly:Boolean) {
        val pin=android.widget.EditText(this).apply {
            hint="Bridge PIN"
            inputType=android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
            isSaveEnabled=false
        }
        AlertDialog.Builder(this).setTitle("Authorize Wi-Fi via Bluetooth")
            .setMessage("Enter the existing bridge PIN. The app remembers this bridge and PIN for reconnecting.")
            .setView(pin).setPositiveButton("Connect"){_,_->
                val entered=pin.text.toString()
                if(!entered.matches(Regex("[0-9]{4,8}"))){
                    showMessage("Bridge PIN","Enter 4–8 digits. The private dashboard needs 8.")
                }else {
                    link.btPin=entered
                    link.btAddress=address
                    link.btEnabled=true
                    updateBtButton()
                    statusText.text="Connecting…"
                    quickWifi(setupOnly)
                }
            }.setNegativeButton("Cancel",null).show()
    }

    private fun wifiSetupDialog() {
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(18), dp(6), dp(18), dp(6))
        }
        val state = android.widget.TextView(this)
        val ssid = android.widget.EditText(this).apply { hint = "2.4 GHz SSID"; setSingleLine() }
        val key = android.widget.EditText(this).apply {
            hint = "Password"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSaveEnabled = false
        }
        box.addView(state)
        box.addView(ssid)
        box.addView(key)
        fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
        fun request(cmd: String) {
            state.text = "Waiting for bridge…"
            for (i in 0 until box.childCount) box.getChildAt(i).isEnabled = false
            io.execute {
                val result = runCatching { link.wifiRequest(cmd) }.getOrDefault("Connection interrupted")
                runOnUiThread {
                    state.text = result
                    for (i in 0 until box.childCount) box.getChildAt(i).isEnabled = true
                }
            }
        }
        fun action(label: String, runAction: () -> Unit) {
            box.addView(android.widget.Button(this).apply {
                text = label
                setOnClickListener { runAction() }
            })
        }
        fun manageViewer(pair:Boolean) {
            for(i in 0 until box.childCount)box.getChildAt(i).isEnabled=false
            state.text=if(pair)"Pairing viewer…" else "Revoking viewer…"
            val address=link.btAddress
            io.execute {
                val result=runCatching {
                    check(address.isNotEmpty() && link.connected && link.viaBluetooth)
                    if(pair) {
                        check(link.btPin.length==8)
                        val frame=link.pairViewer()
                        ViewerStore.save(this,address,frame)
                        "Viewer paired. Use Wi-Fi on the home screen, even without Bluetooth."
                    } else {
                        val response=link.wifiRequest("VIEWOFF")
                        if(response=="Viewer revoked")ViewerStore.forget(this)
                        response
                    }
                }.getOrElse { "Not confirmed. Check bridge 1.5a, Wi-Fi and the 8-digit PIN. Retry or revoke." }
                runOnUiThread {
                    if(box.isAttachedToWindow) {
                        state.text=result
                        for(i in 0 until box.childCount)box.getChildAt(i).isEnabled=true
                    }
                }
            }
        }
        action("Pair Wi-Fi viewer") {
            AlertDialog.Builder(this).setTitle("Allow viewing without Bluetooth?")
                .setMessage("This phone can read live data over your local Wi-Fi. Replaces any previous viewer. Control still requires Bluetooth.")
                .setPositiveButton("Pair"){_,_->manageViewer(true)}.setNegativeButton("Cancel",null).show()
        }
        action("Revoke Wi-Fi viewer") {
            AlertDialog.Builder(this).setMessage("Disconnect the viewer and delete its key from the bridge?")
                .setPositiveButton("Revoke"){_,_->manageViewer(false)}.setNegativeButton("Cancel",null).show()
        }
        action("Private Wi-Fi dashboard") {
            PrivateMonitor(this, link, toolsPage, controlPage) { monitorSample }.show()
        }
        action("Scan networks") {
            state.text = "Scanning on ESP32…"
            for (i in 0 until box.childCount) box.getChildAt(i).isEnabled = false
            io.execute {
                val rows = runCatching { link.scanWifi() }.getOrNull()
                runOnUiThread {
                    for (i in 0 until box.childCount) box.getChildAt(i).isEnabled = true
                    if (!box.isAttachedToWindow) return@runOnUiThread
                    state.text = if (rows == null) "Scan failed. Check bridge firmware or retry."
                        else "Visible networks: " + rows.size
                    if (!rows.isNullOrEmpty()) {
                        AlertDialog.Builder(this).setTitle("2.4 GHz networks")
                            .setItems(rows.map { it.second }.toTypedArray()) { _, pos ->
                                ssid.setText(rows[pos].first)
                                key.text.clear()
                                key.requestFocus()
                            }.setNegativeButton("Cancel", null).show()
                    }
                }
            }
        }
        action("Save and connect") {
            val s = ssid.text.toString().toByteArray()
            val k = key.text.toString().toByteArray()
            if (s.size !in 1..32 || k.size !in 8..63 || k.any { it.toInt() !in 32..126 }) {
                state.text = "SSID 1–32 bytes, password 8–63 printable ASCII characters."
            } else {
                key.text.clear()
                request("SET:" + hex(s) + ":" + hex(k))
            }
        }
        action("Refresh status") { request("STATUS") }
        action("Enable saved network") { request("ON") }
        action("Turn Wi-Fi off") { request("OFF") }
        action("Authorize ESP32 update") {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }, 5281)
        }
        action("Forget network") {
            AlertDialog.Builder(this).setMessage("Remove saved Wi-Fi credentials from the bridge?")
                .setPositiveButton("Forget") { _, _ -> request("FORGET") }.setNegativeButton("Cancel", null).show()
        }
        AlertDialog.Builder(this).setTitle("Wi-Fi setup")
            .setMessage("Bridge 1.5a and an 8-digit PIN are required to pair a viewer. Bluetooth is required for pairing and control.")
            .setView(android.widget.ScrollView(this).apply { addView(box) })
            .setNegativeButton("Close", null).show()
        request("STATUS")
    }

    private fun askNewPin() {
        val input = android.widget.EditText(this)
        input.inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
        AlertDialog.Builder(this)
            .setTitle("New Bluetooth PIN")
            .setMessage("4 to 8 digits. The app reconnects with the new PIN.")
            .setView(input)
            .setPositiveButton("Change") { _, _ ->
                val pin = input.text.toString().trim()
                io.execute {
                    val ok = link.btChangePin(pin)
                    runOnUiThread {
                        if (!ok) Toast.makeText(this, "PIN not changed (4 to 8 digits, Bluetooth must be connected)", Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun askPin() {
        val input = android.widget.EditText(this)
        input.inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
        input.setText(link.btPin)
        AlertDialog.Builder(this)
            .setTitle("Bluetooth PIN")
            .setMessage("PIN of the UniSolder Bluetooth bridge")
            .setView(input)
            .setPositiveButton("Connect") { _, _ ->
                link.btPin = input.text.toString().trim()
                link.retry()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if(requestCode==wifiPermission && grantResults.firstOrNull()==PackageManager.PERMISSION_GRANTED)quickWifi(setupAfterPermission)
        if (requestCode == REQ_BT && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) chooseBluetooth()
    }

    // ------------------------------------------------------------------ device events

    override fun onConnection(connected: Boolean, text: String) {
        statusText.text = if (connected) "● Live" else text
        statusText.setTextColor(Color.parseColor(if (connected) "#67D8BD" else "#AAB4C0"))
        statusText.background = panel(if (connected) "#10312C" else "#191E24",18)
        statusText.setPadding(dp(3),dp(5),dp(3),dp(5))
        connectButton.visibility = if (connected) View.GONE else View.VISIBLE
        updateBtButton()
        if (connected) {
            chart.clear()
            refAdc = Float.NaN
            resetTip()
            if (!link.busy) {
                loadPid()
                controlPage.onConnected()
            }
        } else {
            controlPage.onDisconnected()
            toolsPage.onDisconnected()
            pidTools.onDisconnected()
            dashboard.showNoData()
            setValue.text = "—"
            readout.text = "No data"
            powerBar.progress = 0
            powerText.text = "\u2014"
            applyPid(null)
        }
    }

    /**
     * Tells whether the tip is out of the iron. The station sends no flag for it, but with the sensor open the temperature
     * reading jumps wildly (up to over 500 and down to 0). A jump of more than 40 C between two samples (a real tip cannot change
     * that fast), or a reading outside 1..480 C, marks the tip as removed; it counts as back when 8 samples in a row are calm.
     */
    private fun tipAbsent(t: Float): Boolean {
        val bad = t < 1f || t > 480f || (!lastTemp.isNaN() && Math.abs(t - lastTemp) > 40f)
        lastTemp = t
        if (!tipOut) {
            if (bad) { tipOut = true; calm = 0 }
        } else if (bad) {
            calm = 0
        } else if (++calm >= 8) {
            tipOut = false
        }
        return tipOut
    }

    private fun resetTip() {
        monitorSample = null
        tipOut = false
        lastTemp = Float.NaN
        calm = 0
        chart.notice = null
    }

    private var monitorSample: Triple<Long, Sample, Boolean>? = null

    override fun onLive(s: Sample) {
        // duty 512 = heater on all the time
        val power = (s.duty * 100f / 512f).coerceIn(0f, 100f)
        val noTip = tipAbsent(s.temp)
        monitorSample = Triple(android.os.SystemClock.elapsedRealtime(), s, noTip)
        chart.notice = if (noTip) "No tip" else null
        if (!noTip) {
            toolsPage.onSample(s, power)
            pidTools.onSample(s)
        }
        if (dashboard.visibility == View.VISIBLE) { if (noTip) dashboard.showNoTip(s) else dashboard.update(s, power) }
        if (paused) return
        if (refAdc.isNaN()) {
            refAdc = s.adc
            refWs = s.ws0
        }
        refAdc += (s.adc - refAdc) * 0.01f      // slow reference: the traces show changes around it
        refWs += (s.ws0 - refWs) * 0.01f
        chart.add(
            floatArrayOf(
                s.set, if (noTip) Float.NaN else s.temp, power * 5f, if (noTip) Float.NaN else s.pidInput, if (noTip) Float.NaN else s.avg,
                if (noTip) Float.NaN else 250f + (s.adc - refAdc) * 8f,   // 8 units = 1 ADC count (the trace is the ADC value divided by 2)
                if (noTip) Float.NaN else s.resistance,                   // heater resistance in ohm, drawn on the right axis
                if (noTip) Float.NaN else 250f + (s.ws0 - refWs),
                s.power                                // heater drive flag seen in this sample: 0 or 100
            )
        )
        if (++sampleCount % 5 == 0) {
            setValue.text = String.format(Locale.US,"%.0f °C",s.set)
            readout.text = if(noTip) "No tip" else String.format(Locale.US,"%.1f °C",s.temp)
            powerBar.progress = Math.round(power)
            powerText.text = String.format(Locale.US, "%.1f%%", power)
        }
    }

    private fun openDashboard() {
        dashboard.visibility = View.VISIBLE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun closeDashboard() {
        dashboard.visibility = View.GONE
        if (!updating) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onInstrumentChange(id: Int) {
        lastTemp = Float.NaN        // a new tip or iron: the first reading is not a jump
        toolsPage.ironId = id
        pidTools.ironId = id
        pidTools.forgetOriginal()
        toolsPage.showTip()
        if (!link.busy) loadPid()
    }

    // ------------------------------------------------------------------ PID

    private fun loadPid() {
        io.execute {
            var p: Pid? = null
            for (attempt in 0 until 3) {
                p = link.appGetPid()
                if (p != null || !link.connected) break
                Thread.sleep(700)
            }
            val result = p
            ui.post { applyPid(result) }
        }
    }

    private fun applyPid(p: Pid?) {
        loadingPid = true
        pid = p
        val values = if (p != null) listOf(p.kp, p.ki, p.dGain, p.ovsGain, p.gain) else listOf(0, 0, 0, 0, 0)
        for (i in pidFields.indices) {
            val f = pidFields[i]
            f.bar.isEnabled = p != null
            f.bar.progress = values[i].coerceIn(0, f.max)
            f.label.text = f.format(f.bar.progress)
        }
        loadingPid = false
        if (p != null) pidTools.onPidLoaded(p)
    }

    /** Puts the values on the sliders and sends them to the iron. */
    private fun setPidValues(p: Pid) {
        val old = pid ?: return
        loadingPid = true
        val values = listOf(p.kp, p.ki, p.dGain, p.ovsGain, p.gain)
        for (i in pidFields.indices) {
            val f = pidFields[i]
            f.bar.progress = values[i].coerceIn(0, f.max)
            f.label.text = f.format(f.bar.progress)
        }
        loadingPid = false
        val n = Pid(p.gain, old.offset, p.kp, p.ki, p.dGain, p.ovsGain)
        pid = n
        io.execute { link.appSetPid(n) }
    }

    private fun schedulePidSend() {
        if (pidSendPending) return
        pidSendPending = true
        ui.postDelayed(pidSendRunnable, 80)
    }

    private fun sendPidNow() {
        pidSendPending = false
        val old = pid ?: return
        val p = Pid(
            gain = pidFields[4].bar.progress,
            offset = old.offset,
            kp = pidFields[0].bar.progress,
            ki = pidFields[1].bar.progress,
            dGain = pidFields[2].bar.progress,
            ovsGain = pidFields[3].bar.progress
        )
        pid = p
        io.execute { link.appSetPid(p) }
    }

    // ------------------------------------------------------------------ firmware update

    private fun pickHex() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
        i.addCategory(Intent.CATEGORY_OPENABLE)
        i.type = "*/*"
        startActivityForResult(i, REQ_HEX)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 5281) {
            if (resultCode != RESULT_OK) return
            val uri = data?.data ?: return
            io.execute {
                val hash = runCatching {
                    val bytes = ByteArray(1966081)
                    var n = 0
                    requireNotNull(contentResolver.openInputStream(uri)).use { input ->
                        while (n < bytes.size) {
                            val count = input.read(bytes, n, bytes.size - n)
                            if (count <= 0) break
                            n += count
                        }
                    }
                    require(n in 65536..1966080 && bytes[0].toInt() == -23)
                    require(String(bytes, 0, n, Charsets.ISO_8859_1).contains("US52C-OTA-"))
                    val md = java.security.MessageDigest.getInstance("SHA-256")
                    md.update(bytes, 0, n)
                    md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                }.getOrNull()
                runOnUiThread {
                    if (hash == null) showMessage("ESP32 update", "Select the extracted UniSolder-OTA.bin, not a merged USB image.")
                    else AlertDialog.Builder(this).setTitle("Authorize ESP32 firmware?")
                        .setMessage("Check against the trusted build SHA-256. Keep the station idle and powered.\n\n" + hash)
                        .setPositiveButton("Authorize") { _, _ ->
                            io.execute {
                                val reply = runCatching { link.wifiRequest("OTA:" + hash) }.getOrDefault("Connection interrupted")
                                runOnUiThread { showMessage("ESP32 update", reply) }
                            }
                        }.setNegativeButton("Cancel", null).show()
                }
            }
            return
        }
        if (controlPage.onActivityResult(requestCode, resultCode, data)) return
        if (toolsPage.onActivityResult(requestCode, resultCode, data)) return
        if (requestCode == REQ_HEX && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            var name = "firmware.hex"
            try {
                contentResolver.query(uri, null, null, null, null)?.use { c ->
                    val col = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (col >= 0 && c.moveToFirst()) name = c.getString(col)
                }
            } catch (e: Exception) {
            }
            val fileName = name
            fwInfo.text = "Reading $fileName ..."
            fwStart.isEnabled = false
            hex = null
            io.execute {
                var problem: String? = null
                val h = HexFile()
                try {
                    val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    if (bytes == null) {
                        problem = "Cannot open the file."
                    } else if (bytes.size > 4_000_000) {
                        problem = "The file is too large for a firmware."
                    } else {
                        val err = h.load(String(bytes, Charsets.UTF_8).removePrefix("﻿"))
                        if (err != null) {
                            problem = "Invalid HEX file: $err"
                        } else {
                            val v = h.validate()
                            if (v != null) problem = "This HEX file cannot be used: $v"
                        }
                    }
                } catch (e: Exception) {
                    problem = "Cannot read the file: " + e.message
                }
                val msg = problem
                ui.post {
                    if (msg != null) {
                        AppLog.error("Firmware file rejected: $msg")
                        fwInfo.text = msg
                    } else {
                        hex = h
                        hexName = fileName
                        val info = fileName + "\n" + h.totalBytes + " bytes, " + h.records.size + " records, application up to 0x" +
                                h.applicationEnd.toString(16).uppercase() + "\nChecksums OK, built for the bootloader."
                        AppLog.info("Firmware file ready: $info".replace("\n", " "))
                        fwInfo.text = info
                        fwStart.isEnabled = !updating
                    }
                }
            }
        }
    }

    private fun confirmUpdate() {
        val h = hex ?: return
        if (!link.connected) {
            Toast.makeText(this, "The station is not connected", Toast.LENGTH_SHORT).show()
            return
        }
        if (link.viaBluetooth) {
            showMessage("Firmware update", "Firmware can only be updated over the USB cable. Disconnect Bluetooth (or unplug the ESP32 link) and connect the phone with the cable.")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Firmware update")
            .setMessage(
                "Update the station firmware with:\n\n" + hexName + "\n" + h.totalBytes + " bytes" +
                        "\n\nDo not unplug the cable or close this app until the update has finished.\n\nContinue?"
            )
            .setPositiveButton("Update") { _, _ -> Thread { doUpdate(h) }.start() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun updateFailed(reason: String, mayBeErased: Boolean) {
        AppLog.error("Firmware update failed: $reason" + if (mayBeErased) " (station left in bootloader mode)" else " (firmware not modified)")
        val msg = if (mayBeErased) {
            reason + "\n\nThe firmware may have been erased or partly written, so it has NOT been marked as valid: " +
                    "the station stays in bootloader mode, which is safe.\n\nRetry the update. If the station does not reconnect, power-cycle it; it restarts in bootloader mode."
        } else {
            reason + "\n\nThe station firmware has not been modified."
        }
        showMessage("Firmware update failed", msg)
    }

    private fun showMessage(title: String, msg: String) {
        runOnUiThread {
            if (!isFinishing) {
                AlertDialog.Builder(this).setTitle(title).setMessage(msg).setPositiveButton("OK", null).show()
            }
        }
    }

    private fun showProgress(done: Int) {
        runOnUiThread { fwProgress.progress = done }
    }

    /** Runs on its own thread. Same sequence as the Windows application. */
    private fun doUpdate(h: HexFile) {
        var erased = false
        link.busy = true
        runOnUiThread {
            updating = true
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            fwStart.isEnabled = false
            fwPick.isEnabled = false
            fwProgress.max = h.records.size
            fwProgress.progress = 0
        }
        try {
            AppLog.info("Firmware update: " + h.records.size + " records, " + h.totalBytes + " bytes")
            var mode = link.devOperatingMode()
            if (mode != 16) {
                AppLog.info("Firmware update: device in application mode ($mode), jumping to bootloader")
                link.appJumpToBootloader()
                Thread.sleep(500)
                link.waitForDetach(3000)
                link.disconnect()
                if (!link.reconnect(40000)) {
                    updateFailed("The station did not reconnect after the jump to bootloader mode. Power-cycle it and retry.", erased)
                    return
                }
                AppLog.info("Firmware update: reconnected, waiting for bootloader mode")
                mode = -1
                for (i in 0 until 20) {
                    mode = link.devOperatingMode()
                    if (mode == 16) break
                }
                if (mode != 16) {
                    updateFailed("The station did not enter bootloader mode (operating mode $mode). Power-cycle it and retry.", erased)
                    return
                }
            }

            // from here on the application is erased: any interruption leaves the station in bootloader mode
            erased = true
            AppLog.info("Firmware update: erasing flash...")
            val eStatus = link.blErase()
            if (eStatus < 0) {
                updateFailed("No answer from the bootloader to the erase command.", erased)
                return
            }
            AppLog.info("Firmware update: erase done, bootloader status 0x" + eStatus.toString(16))

            AppLog.info("Firmware update: programming...")
            var done = 0
            var nonZero = 0
            for (r in h.records) {
                val st = link.blProgram(r.address, r.data, r.len)
                if (st < 0) {
                    updateFailed(
                        "No answer from the bootloader while programming address 0x" + r.address.toString(16).uppercase() +
                                " (record " + (done + 1) + " of " + h.records.size + ").", erased
                    )
                    return
                }
                done++
                if (st != 0) {
                    nonZero++
                    if (nonZero <= 10) AppLog.warn("Bootloader status 0x" + st.toString(16) + " programming 0x" + r.address.toString(16).uppercase() + " (log only)")
                }
                if (done % 10 == 0 || done == h.records.size) showProgress(done)
            }
            AppLog.info("Firmware update: $done records programmed, $nonZero with non-zero bootloader status (log only)")

            // only reached when the erase and every record were acknowledged
            val completed = link.blProgramComplete()
            if (!completed) AppLog.warn("Firmware update: no answer to PROGRAM_COMPLETE, the bootloader checks the firmware CRC at restart")
            AppLog.info("Firmware update: jumping to application")
            link.blJumpToApplication()
            showMessage(
                "Firmware update",
                if (completed) "Firmware update completed. The station restarts with the new firmware."
                else "Firmware written, but the station did not confirm the final step. If it stays in bootloader mode after restarting, retry the update."
            )
        } catch (e: Exception) {
            AppLog.error("Firmware update: unexpected error: $e")
            updateFailed("Unexpected error: " + e.message, erased)
        } finally {
            link.busy = false
            runOnUiThread {
                updating = false
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                fwPick.isEnabled = true
                fwStart.isEnabled = hex != null
            }
        }
    }
}
