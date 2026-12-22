package org.unisolder.android

import android.app.Activity
import android.os.SystemClock
import android.widget.*
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.Gravity
import java.util.Locale
import java.net.Socket
import java.net.InetSocketAddress
import org.bouncycastle.tls.*
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto

internal class PrivateMonitor(private val a: MainActivity, private val link: DeviceLink,
    private val tools: ToolsPage? = null,
    @Volatile private var currentIp:String?=null,
    private val sample: () -> Triple<Long, Sample, Boolean>? = { null }) {
    private val station=link.btAddress
    @Volatile private var activeSocket:Socket?=null
    @Volatile private var epoch=0L
    @Volatile private var closed = false
    private val state = TextView(a)
    private val chart = ChartView(a, true)
    private val wifiRoute=Button(a)
    private var last = 0L

    private val amber = Color.rgb(255,180,84)
    private val mint = Color.rgb(103,216,189)
    private val muted = Color.rgb(171,181,194)
    private val bg = Color.rgb(9,11,14)
    private fun dp(n:Int) = (n*a.resources.displayMetrics.density).toInt()
    private fun dashboardPanel() = GradientDrawable().apply {
        setColor(Color.parseColor("#13171C"))
        cornerRadius=dp(17).toFloat()
        setStroke(dp(1),Color.parseColor("#252A32"))
    }
    private fun label(t:String, size:Int, colour:Int) = TextView(a).apply {
        text=t
        textSize=size.toFloat()
        setTextColor(colour)
        gravity=Gravity.CENTER_VERTICAL
    }
    private val actual=label("—",48,amber)
    private val setText=label("—",24,Color.parseColor("#82C7FF"))
    private val power=label("—",18,mint)
    private val status=label("Connecting…",14,mint)
    private val info=label("",13,muted)
    private val bar=ProgressBar(a,null,android.R.attr.progressBarStyleHorizontal)
    private var paused=false
    private var refAdc=Float.NaN
    private var refWs=Float.NaN
    private var previous=0L
    private var gaps=0
    private var worst=0L
    private var seq=-1L
    private val arrivals=java.util.ArrayDeque<Long>()
    private fun message(t:String) {
        state.text=t
        state.visibility=if(t.isBlank()) View.GONE else View.VISIBLE
    }
    private fun offline(reason:String) {
        last=0L
        a.markRoute(wifiRoute,false)
        status.background=a.statusPanel(false)
        status.text=if(reason.startsWith("Reconnecting"))"Reconnecting…" else "Offline"
        status.setTextColor(amber)
        actual.text="—"
        setText.text="—"
        power.text="—"
        bar.progress=0
        chart.notice="No data"
        message(if(reason.startsWith("Reconnecting"))"" else reason)
    }
    @Volatile private var expiresAt=0L
    private val watchdog=object:Runnable {
        override fun run() {
            if(closed)return
            val stalled=activeSocket
            val deadline=expiresAt
            if(stalled!=null && deadline!=0L && SystemClock.elapsedRealtime()>=deadline && !stalled.isClosed) {
                Thread { runCatching { stalled.close() } }.start()
            }
            if(last!=0L && SystemClock.elapsedRealtime()-last>=1200) offline("Waiting for fresh data…")
            status.postDelayed(this,250)
        }
    }
    private fun render(d:org.json.JSONObject, now:Long, note:String) {
        if(!d.optBoolean("valid")) { offline("Waiting for station data…"); return }
        val id=d.optLong("seq",-1)
        if(id>=0 && id==seq)return
        seq=id
        val interval=if(previous==0L)0L else now-previous
        previous=now
        if(interval>500)gaps++
        worst=maxOf(worst,interval)
        arrivals.addLast(now)
        while(arrivals.isNotEmpty() && now-arrivals.first>5000)arrivals.removeFirst()
        val hz=if(arrivals.size<2)0.0 else (arrivals.size-1)*1000.0/maxOf(1L,now-arrivals.first)
        val aux=sample()?.takeIf { SystemClock.elapsedRealtime()-it.first in 0L..500L }
        val temp=d.getDouble("temperature").toFloat()
        val set=d.getDouble("setpoint").toFloat()
        val duty=d.getDouble("duty").toFloat().coerceIn(0f,100f)
        val absent=aux?.third==true || temp !in 1f..480f
        val diag=d.optJSONArray("diag")?.takeIf{it.length()==6}
        val extra=if(absent)null else if(diag!=null) Sample(
            set,temp,diag.optInt(0)*0.5f,diag.optInt(1)*0.5f,duty*5.12f,
            if(diag.optInt(4)!=0)100f else 0f,0f,diag.optInt(3)*0.5f,
            diag.optInt(2).toShort().toInt()/10f,diag.optInt(5)-2048f
        ) else aux?.second
        if(SystemClock.elapsedRealtime()-now>=1200){ offline("Waiting for fresh data…"); return }
        a.markRoute(wifiRoute,true)
        last=now
        if(tools?.wifiOwner===this && diag!=null && extra!=null) tools.recorder.add(extra,duty)
        if(d.has("rssi"))a.rememberSignal(station,d.optInt("rssi"))

        val mode=if(paused)"Paused" else "View only"
        if(status.text.toString()!=mode){status.background=a.statusPanel(true);status.text=mode}
        status.setTextColor(if(paused)amber else mint)
        info.text=String.format(Locale.US,"TLS  ·  %d dBm  ·  %.1f Hz (5 s)\nInterval %d ms  ·  Max %d ms  ·  Gaps >500 ms: %d\n%s",
            d.optInt("rssi"),hz,interval,worst,gaps,if(diag!=null)"Wi-Fi: all nine traces" else "Wi-Fi: Set, Temp, Power · other traces via BT")
        if(detailText.isNotEmpty()) info.append("\n"+detailText)
        message(note)
        if(paused)return
        actual.text=if(absent)"No tip" else String.format(Locale.US,"%.1f °C",temp)
        setText.text=String.format(Locale.US,"%.0f °C",set)
        power.text=String.format(Locale.US,"%.1f%%",duty)
        bar.progress=(duty*10).toInt()
        chart.notice=if(absent)"No tip" else null
        val missing=Float.NaN
        if(extra!=null){
            if(refAdc.isNaN()){refAdc=extra.adc;refWs=extra.ws0}
            refAdc+=(extra.adc-refAdc)*0.01f
            refWs+=(extra.ws0-refWs)*0.01f
        } else refAdc=missing
        chart.add(floatArrayOf(set,if(absent)missing else temp,duty*5f,
            extra?.pidInput?:missing,extra?.avg?:missing,extra?.let{250f+(it.adc-refAdc)*8f}?:missing,
            extra?.resistance?:missing,extra?.let{250f+(it.ws0-refWs)}?:missing,extra?.power?:missing),now)
    }

    fun show() {
        val dialog=android.app.Dialog(a,android.R.style.Theme_Material_NoActionBar)
        val box=LinearLayout(a).apply {
            orientation=LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(dp(8),0,dp(8),dp(4))
        }
        fun column()=LinearLayout(a).apply { orientation=LinearLayout.VERTICAL }
        fun row()=LinearLayout(a).apply { isBaselineAligned=false; gravity=Gravity.CENTER_VERTICAL }
        fun LinearLayout.part(v:View,w:Float=1f) { addView(v,LinearLayout.LayoutParams(0,-2,w).apply { if(childCount>0) marginStart=dp(8) }) }
        fun styleAction(button:Button) = button.apply {
            isAllCaps=false
            gravity=Gravity.CENTER
            minWidth=0
            minimumWidth=0
            minHeight=dp(44)
            minimumHeight=dp(44)
            maxLines=1
            setPadding(dp(5),dp(4),dp(5),dp(4))
            setAutoSizeTextTypeUniformWithConfiguration(10,14,1,android.util.TypedValue.COMPLEX_UNIT_SP)
        }
        fun action(t:String,run:()->Unit)=styleAction(Button(a)).apply {
            text=t
            setOnClickListener { run() }
        }
        box.addView(a.liveHeader(status,dp(8)))
        status.background=a.statusPanel(false)
        status.setOnClickListener {
            info.visibility=if(info.visibility==View.VISIBLE)View.GONE else View.VISIBLE
        }
        box.addView(a.connectionBar(wifiRoute) { dialog.dismiss() })
        state.setTextColor(amber)
        state.textSize=14f
        state.setPadding(0,dp(6),0,dp(6))
        state.visibility=View.GONE
        box.addView(state)
        info.visibility=View.GONE
        info.setPadding(0,dp(6),0,dp(6))
        box.addView(info)
        val metrics=column().apply {
            background=dashboardPanel()
            setPadding(dp(14),dp(12),dp(14),dp(10))
            gravity=Gravity.CENTER_VERTICAL
        }
        val readouts=row()
        fun metric(title:String,value:TextView,size:Int) = column().apply {
            addView(label(title,13,muted))
            value.setTypeface(android.graphics.Typeface.DEFAULT,1)
            value.maxLines=1
            value.gravity=Gravity.START or Gravity.CENTER_VERTICAL
            value.setAutoSizeTextTypeUniformWithConfiguration(14,size,1,android.util.TypedValue.COMPLEX_UNIT_SP)
            addView(value,-1,dp(46))
        }
        val tipCol=metric("Tip temperature",actual,33)
        val setCol=metric("Setpoint",setText,24)
        readouts.part(tipCol)
        readouts.part(setCol)
        metrics.addView(readouts)
        bar.max=1000
        bar.progressTintList=android.content.res.ColorStateList.valueOf(mint)
        metrics.addView(row().apply {
            addView(label("Heater duty",13,muted))
            part(bar)
            power.gravity=Gravity.END
            power.minWidth=dp(72)
            addView(power)
        })
        val content=column()
        content.addView(metrics)
        val plot=column()
        chart.background=dashboardPanel()
        chart.setPadding(0,0,0,0)
        plot.addView(chart,LinearLayout.LayoutParams(-1,dp(160),1f).apply {topMargin=dp(8)})
        for(group in chart.series.chunked(3)){
            val line=row()
            for(s in group) {
                val chip=label("● "+s.name,13,s.color)
                fun sync(){ chip.alpha=if(s.visible)1f else 0.66f; chip.isSelected=s.visible }
                sync()
                chip.minHeight=dp(34)
                chip.gravity=Gravity.CENTER
                chip.setOnClickListener{ s.visible=!s.visible; sync(); chart.invalidate() }
                line.part(chip)
            }
            plot.addView(line)
        }
        content.addView(plot,LinearLayout.LayoutParams(-1,-2,1f))
        val buttons=row().apply { setPadding(0,dp(4),0,dp(4)) }
        lateinit var pause:TextView
        pause=action("Pause"){
            paused=!paused
            pause.text=if(paused)"Resume" else "Pause"
            if(last!=0L)status.text=if(paused)"Paused" else "Waiting…"
        }
        buttons.part(pause)
        tools?.let { page ->
            val rec=action(if(page.recorder.recording)"Stop rec" else "Record"){}
            rec.setOnClickListener {
                page.toggleRecording()
                rec.text=if(page.recorder.recording)"Stop rec" else "Record"
            }
            buttons.part(rec)
        }
        val picker=styleAction(chart.windowPicker())
        buttons.part(picker)
        content.addView(buttons)
        val scroll=ScrollView(a).apply{isFillViewport=true; addView(content)}
        box.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
        wifiRoute.setOnClickListener { scroll.smoothScrollTo(0,0) }
        dialog.setContentView(box)
        dialog.window?.apply {
            statusBarColor=bg
            navigationBarColor=bg
            addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        activeDialog=dialog
        tools?.wifiOwner=this
        dialog.setOnDismissListener {
            closed=true
            wake.release()
            status.removeCallbacks(watchdog)
            activeDialog=null
            if(tools?.wifiOwner===this)tools.wifiOwner=null
            val old=activeSocket
            Thread { runCatching { old?.close() } }.start()
        }
        dialog.show()
        dialog.window?.setLayout(-1,-1)
        status.post(watchdog)
        Thread { monitor() }.start()
    }

    private var activeDialog:android.app.Dialog?=null
    fun dismiss() { activeDialog?.dismiss() }
    @Volatile private var backgrounded=false
    fun foreground(value:Boolean) {
        if(closed)return
        backgrounded=!value
        if(!value) {
            val old=activeSocket
            offline("Waiting for fresh data…")
            Thread { runCatching { old?.close() } }.start()
        }
        wake.release()
    }
    @Volatile private var wifi:android.net.Network?=null
    @Volatile private var detailText=""
    private val wake=java.util.concurrent.Semaphore(0)
    private fun retryWait(ms:Long) {
        wake.tryAcquire(ms,java.util.concurrent.TimeUnit.MILLISECONDS)
        wake.drainPermits()
    }
    private fun monitor() {
        val cm=a.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val request=android.net.NetworkRequest.Builder()
            .addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI).build()
        val networks=linkedSetOf<android.net.Network>()
        val callback=object:android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network:android.net.Network) {
                networks.add(network)
                if(wifi==null) { wifi=network; wake.release() }
            }
            override fun onLost(network:android.net.Network) {
                networks.remove(network)
                if(wifi!=network)return
                val old=activeSocket
                wifi=networks.firstOrNull()
                runCatching { old?.close() }
                wake.release()
            }
        }
        try {
            try { cm.registerNetworkCallback(request,callback) }
            catch(e:RuntimeException) {
                a.runOnUiThread { if(!closed) offline("Cannot monitor Wi-Fi. Reopen dashboard.") }
                return
            }
            stream()
        } finally {
            runCatching { cm.unregisterNetworkCallback(callback) }
        }
    }
    private fun stream() {
        var nextLookup=0L
        var failures=0
        var waiting=false
        var firstFailure=""
        var backoff=1000L
        while(!closed) {
            if(backgrounded){retryWait(1000);continue}
            val route=wifi
            val paired=ViewerStore.has(a,station)
            if(route==null || !paired) {
                if(!waiting) a.runOnUiThread {
                    if(!closed) {
                        offline(if(route==null)"Waiting for Wi-Fi…" else "Connect Bluetooth to pair the Wi-Fi viewer.")
                    }
                }
                waiting=true
                retryWait(750)
                continue
            }
            waiting=false
            wake.drainPermits()
            val round=++epoch
            val socket=Socket()
            activeSocket=socket
            var secret:ByteArray?=null
            var phase="Connecting…"
            var received=false
            var lastSeq=-1L
            a.runOnUiThread {
                if(!closed && !backgrounded && epoch==round) {
                    message("")
                    seq=-1L
                    last=0L
                    a.markRoute(wifiRoute,false)
                    status.background=a.statusPanel(false)
                    status.text=if(failures>0)"Reconnecting…" else "Connecting…"
                }
            }
            try {
                phase="TLS library initialization"
                val crypto=BcTlsCrypto(java.security.SecureRandom())
                phase="Pair again via Settings near the station."
                if(closed)return
                val grant=ViewerStore.read(a,station)
                val ip=currentIp ?: (4..7).joinToString("."){(grant[it].toInt() and 255).toString()}
                val key=grant.copyOfRange(32,64)
                secret=key
                grant.fill(0)
                phase="Bridge unavailable. Check Wi-Fi or pair again if the IP changed."
                val client=object: PSKTlsClient(crypto,BasicTlsPSKIdentity("UniSolder",key)){
                    override fun getSupportedVersions()=arrayOf(ProtocolVersion.TLSv12)
                    override fun getSupportedCipherSuites()=intArrayOf(CipherSuite.TLS_PSK_WITH_AES_128_GCM_SHA256)
                }
                Thread.sleep(150)
                if(closed)return
                check(!backgrounded && wifi==route && !socket.isClosed)
                route.bindSocket(socket)
                socket.connect(InetSocketAddress(ip,8443),4000)
                expiresAt=SystemClock.elapsedRealtime()+12000L
                socket.soTimeout=8000
                socket.tcpNoDelay=true
                phase="TLS handshake failed."
                val tls=TlsClientProtocol(socket.getInputStream(),socket.getOutputStream())
                try { tls.connect(client) } finally { key.fill(0) }
                expiresAt=SystemClock.elapsedRealtime()+5000L
                socket.soTimeout=4000
                phase="Session ended. Reconnecting…"
                val reader=tls.inputStream.bufferedReader()
                var beat=0L
                while(!closed) {
                    val line=reader.readLine() ?: break
                    val d=org.json.JSONObject(line)
                    val now=SystemClock.elapsedRealtime()
                    val id=d.optLong("seq",-1)
                    if(now-beat>=1200L) {
                        tls.outputStream.write(byteArrayOf(0,0))
                        tls.outputStream.flush()
                        beat=now
                    }
                    if(id>=0 && id==lastSeq)continue
                    lastSeq=id
                    expiresAt=now+5000L
                    if(!received) {
                        if(failures>0) detailText="Recovered after $failures retries · $firstFailure"
                        failures=0
                        firstFailure=""
                        received=true
                    }
                    a.runOnUiThread {
                        if(!closed && epoch==round) {
                            render(d,now,"")
                        }
                    }
                }
            } catch(e:Exception) {
                if(!closed && !backgrounded) {
                    val detail=when(e) {
                        is TlsFatalAlertReceived -> "Peer alert "+e.alertDescription
                        is TlsFatalAlert -> "Client alert "+e.alertDescription
                        else -> e.javaClass.simpleName
                    }
                    phase+=" · "+detail
                    AppLog.warn(phase)
                }
            } finally {
                secret?.fill(0)
                epoch++
                runCatching { socket.close() }
                expiresAt=0L
                activeSocket=null
            }
            if(closed)return
            if(backgrounded)continue
            run {
                failures++
                val time=SystemClock.elapsedRealtime()
                if(time>=nextLookup){
                    nextLookup=time+12000L
                    a.runOnUiThread {
                        if(!closed && !backgrounded)a.resolveBridge(this,station){ ip->
                            if(!closed && currentIp!=ip){
                                currentIp=ip
                                wake.release()
                            }
                        }
                    }
                }
                if(firstFailure.isEmpty()) firstFailure=phase
                detailText="First: $firstFailure\nLast: $phase"
            }
            val ended=epoch
            a.runOnUiThread {
                if(!closed && epoch==ended) {
                    run {
                        offline(if(failures>=3)"Check station Wi-Fi and viewer pairing in Settings. Retrying…" else "Reconnecting…  ·  $failures")
                        info.text=detailText
                    }
                }
            }
            if(received)backoff=1000L
            retryWait(backoff)
            backoff=minOf(5000L,backoff*2)
        }
    }
}

/** One station per install. Only the authenticated read-only grant is persisted. */
internal object ViewerStore {
    private const val alias="unisolder.viewer.1"
    private fun prefs(a:Activity)=a.getSharedPreferences("privateViewer",0)
    private fun store()=java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    fun has(a:Activity,address:String)=address.isNotEmpty() &&
        prefs(a).getString("station",null)==address && prefs(a).contains("sealed")
    fun forget(a:Activity) {
        check(prefs(a).edit().clear().commit())
        store().deleteEntry(alias)
    }
    fun save(a:Activity,address:String,frame:ByteArray) {
        try {
            require(address.isNotEmpty() && frame.size==64 && frame[30].toInt()==0x56)
            val gen=javax.crypto.KeyGenerator.getInstance("AES","AndroidKeyStore")
            gen.init(android.security.keystore.KeyGenParameterSpec.Builder(alias,
                android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes("GCM").setEncryptionPaddings("NoPadding").setKeySize(256).build())
            val c=javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            c.init(javax.crypto.Cipher.ENCRYPT_MODE,gen.generateKey())
            c.updateAAD(address.toByteArray())
            check(c.iv.size==12)
            val sealed=android.util.Base64.encodeToString(c.iv+c.doFinal(frame),android.util.Base64.NO_WRAP)
            check(prefs(a).edit().putString("station",address).putString("sealed",sealed).commit())
        } finally { frame.fill(0) }
    }
    fun read(a:Activity,address:String):ByteArray {
        check(has(a,address))
        val data=android.util.Base64.decode(prefs(a).getString("sealed",""),android.util.Base64.NO_WRAP)
        val c=javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        c.init(javax.crypto.Cipher.DECRYPT_MODE,store().getKey(alias,null),javax.crypto.spec.GCMParameterSpec(128,data,0,12))
        c.updateAAD(address.toByteArray())
        return c.doFinal(data,12,data.size-12)
    }
}
