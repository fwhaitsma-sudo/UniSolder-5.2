package org.unisolder.android

import android.app.Activity
import android.app.AlertDialog
import android.os.SystemClock
import android.widget.*
import android.webkit.WebView
import java.net.Socket
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import org.bouncycastle.tls.*
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto

internal class PrivateMonitor(private val a: Activity, private val link: DeviceLink) {
    private val socket = Socket()
    private val target = AtomicInteger()
    @Volatile private var closed = false
    @Volatile private var requestedAt = 0L
    private val state = TextView(a)
    private val view = WebView(a)
    private val change = Button(a)
    private var last = 0L

    @android.annotation.SuppressLint("SetJavaScriptEnabled")
    fun show() {
        view.settings.apply {
            blockNetworkLoads = true
            allowFileAccess = false
            allowContentAccess = false
            javaScriptEnabled = true
        }
        val html = a.assets.open("dashboard.html").bufferedReader().use { it.readText() }
        view.loadDataWithBaseURL(null,html,"text/html","UTF-8",null)
        state.text = "Connecting over TLS…"
        state.setPadding(24,12,24,12)
        change.text = "Change setpoint"
        change.isEnabled = false
        change.setOnClickListener {
            val t = EditText(a).apply { inputType=android.text.InputType.TYPE_CLASS_NUMBER; hint="100–400 °C" }
            AlertDialog.Builder(a).setTitle("New setpoint").setView(t)
                .setPositiveButton("Review") { _,_ ->
                    val n = t.text.toString().toIntOrNull() ?: return@setPositiveButton
                    if(n !in 100..400 || closed) return@setPositiveButton
                    AlertDialog.Builder(a).setTitle("Set $n °C?")
                        .setMessage("Confirm only at the station with the iron active and no profile running.")
                        .setPositiveButton("Set") { _,_ ->
                            if(!closed && SystemClock.elapsedRealtime()-last < 1200 && link.viaBluetooth) {
                                requestedAt=SystemClock.elapsedRealtime()
                                target.set(n)
                                state.text="Requesting $n °C…"
                            }
                        }.setNegativeButton("Cancel",null).show()
                }.setNegativeButton("Cancel",null).show()
        }
        val box=LinearLayout(a).apply {
            orientation=LinearLayout.VERTICAL
            addView(state)
            addView(view, LinearLayout.LayoutParams(-1,0,1f))
            addView(change)
        }
        val dialog=android.app.Dialog(a)
        dialog.setContentView(box)
        dialog.setOnDismissListener {
            closed=true
            view.destroy()
            Thread { runCatching { socket.close() }; link.endPrivate() }.start()
        }
        dialog.show()
        dialog.window?.setLayout(-1,-1)
        val exit=Button(a).apply { text="Close"; setOnClickListener { dialog.dismiss() } }
        box.addView(exit)
        Thread {
            var phase="Check Wi-Fi, Bluetooth, an 8-digit bridge PIN and firmware 1.3."
            try {
                phase="TLS library initialization"
                val crypto=BcTlsCrypto(java.security.SecureRandom())
                phase="Check Wi-Fi, Bluetooth, an 8-digit bridge PIN and firmware 1.3."
                val grant=link.privateGrant()
                val ip=(4..7).joinToString("."){(grant[it].toInt() and 255).toString()}
                val key=grant.copyOfRange(32,64)
                grant.fill(0)
                phase="Cannot connect to bridge on the local network."
                val client=object: PSKTlsClient(crypto,BasicTlsPSKIdentity("UniSolder",key)){
                    override fun getSupportedVersions()=arrayOf(ProtocolVersion.TLSv12)
                    override fun getSupportedCipherSuites()=intArrayOf(CipherSuite.TLS_PSK_WITH_AES_128_GCM_SHA256)
                }
                Thread.sleep(450)
                if(closed)return@Thread
                socket.connect(InetSocketAddress(ip,8443),4000)
                socket.soTimeout=15000
                socket.tcpNoDelay=true
                phase="TLS handshake failed."
                val tls=TlsClientProtocol(socket.getInputStream(),socket.getOutputStream())
                try { tls.connect(client) } finally { key.fill(0) }
                socket.soTimeout=5000
                phase="Session ended. Reopen to reconnect."
                val reader=tls.inputStream.bufferedReader()
                var beat=0L
                var expected=0
                var note="TLS · Bluetooth authorized"
                while(!closed && link.viaBluetooth) {
                    val line=reader.readLine() ?: break
                    val d=org.json.JSONObject(line)
                    val now=SystemClock.elapsedRealtime()
                    val valid=d.optBoolean("valid")
                    val set=d.optInt("setpoint",0)
                    val t=target.getAndSet(0)
                    if(t!=0 && valid && set>0 && now-requestedAt<1500 && link.confirmPrivate(t)) {
                        Thread.sleep(180)
                        if(closed || !link.viaBluetooth)break
                        tls.outputStream.write(byteArrayOf((t shr 8).toByte(),t.toByte()))
                        tls.outputStream.flush()
                        expected=t
                        note="Sent $t °C · checking target"
                    } else if(now-beat>=1600) {
                        tls.outputStream.write(byteArrayOf(0,0))
                        tls.outputStream.flush()
                        beat=now
                    }
                    if(expected!=0 && t==0 && (set==expected || now-requestedAt>3500)) {
                        note=if(set==expected)"Target $set °C observed" else "Target unconfirmed. Check station."
                        expected=0
                    }
                    val text=note
                    a.runOnUiThread {
                        if(!closed) {
                            if(valid)last=now
                            change.isEnabled=valid && set>0
                            state.text=text
                            view.evaluateJavascript("render("+d.toString()+")",null)
                        }
                    }
                }
            } catch (e:Exception) {
                val detail = when(e) {
                    is TlsFatalAlertReceived -> "Peer alert " + e.alertDescription
                    is TlsFatalAlert -> "Client alert " + e.alertDescription
                    else -> e.javaClass.simpleName
                }
                phase += " · " + detail
                AppLog.warn(phase)
            } finally {
                runCatching { socket.close() }
                if(!closed) a.runOnUiThread {
                    if(!closed){
                        change.isEnabled=false
                        state.text=phase
                        view.evaluateJavascript("render(null)",null)
                    }
                }
            }
        }.start()
    }
}
