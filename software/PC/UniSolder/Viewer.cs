using System;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;
using System.Drawing;
using System.Windows.Forms;
using System.Security.Cryptography;
using Org.BouncyCastle.Tls;
using Org.BouncyCastle.Tls.Crypto.Impl.BC;
namespace UniSolder;
sealed class ViewerTls : PskTlsClient {
    internal ViewerTls(byte[] key):base(new BcTlsCrypto(),new BasicTlsPskIdentity("UniSolder",key)){}
    protected override ProtocolVersion[] GetSupportedVersions()=>new[]{ProtocolVersion.TLSv12};
    protected override int[] GetSupportedCipherSuites()=>new[]{CipherSuite.TLS_PSK_WITH_AES_128_GCM_SHA256};
}
partial class Form1 {
    private bool viewing;
    private CancellationTokenSource viewer;
    private readonly Label targetText=new(){AutoSize=true,Text="Setpoint  —",ForeColor=Color.FromArgb(130,199,255),BackColor=Theme.Card,Margin=new Padding(26,4,0,0)};
    private readonly Label route=Theme.Body("Offline");
    private readonly ThemedButton localBtn=new(),wifiBtn=new(),windowBtn=new();
    private string WindowKey=>viewing?"wifi_seconds":"local_seconds";
    private ThemedButton WindowButton(){
        Theme.Style(windowBtn,"60 s ▾",110);
        windowBtn.Click+=(s,e)=>{
            var menu=new ContextMenuStrip();
            foreach(int x in new[]{10,60,300})menu.Items.Add(x==300?"5 min":x+" s",null,(_,_)=>{
                AppPrefs.PutString(WindowKey,x.ToString()); ReadWindow();
            });
            menu.Closed+=(_,_)=>menu.Dispose();menu.Show(windowBtn,0,windowBtn.Height);
        };
        ReadWindow();return windowBtn;
    }
    private void ReadWindow(){
        int n=AppPrefs.GetString(WindowKey,"60") switch{"10"=>10,"300"=>300,_=>60};
        liveChart.Seconds=n;windowBtn.Text=n==300?"5 min ▾":n+" s ▾";liveChart.Invalidate();
    }
    private Control SourceHeader(){
        Text="UniSolder 1.22";MinimumSize=new Size(880,650);
        var head=new FlowLayoutPanel{Dock=DockStyle.Top,AutoSize=true,Padding=new Padding(12,5,8,5),BackColor=Theme.Bg};
        var brand=Theme.Heading("UniSolder");brand.Margin=new Padding(0,11,18,0);brand.ForeColor=Theme.Yellow;
        head.Controls.Add(new PictureBox{Image=Icon.ToBitmap(),SizeMode=PictureBoxSizeMode.Zoom,Width=40,Height=40,Margin=new Padding(0,5,6,0)});
        head.Controls.Add(brand);
        var config=new ThemedButton();
        Theme.Style(localBtn,"Bluetooth",125,38);Theme.Style(wifiBtn,"Wi-Fi",96,38);Theme.Style(config,"Settings",104,38);
        localBtn.Nav=wifiBtn.Nav=true;
        localBtn.Click+=(_,_)=>{Switch(false);if(!usb.Connected&&!bt.Connected){nav.Select(5);ShowPage(5);}};
        wifiBtn.Click+=(_,_)=>{if(!viewing)Switch(true);};
        config.Click+=(_,_)=>BridgeDialog();
        route.ForeColor=Color.FromArgb(103,216,189);route.Margin=new Padding(5,14,0,0);
        head.Controls.AddRange(new Control[]{localBtn,wifiBtn,config,route});return head;
    }
    private void RefreshRoute(){
        localBtn.Text=usb.Connected?"USB":"Bluetooth";
        localBtn.Selected=!viewing && (usb.Connected||bt.Connected);wifiBtn.Selected=viewing;
        localBtn.Invalidate();wifiBtn.Invalidate();
        if(!viewing)route.Text=localBtn.Selected?"● Live":"Offline";
    }
    private void Blank(string message){
        liveReadout.Text="No data";targetText.Text="Setpoint  —";liveBar.Value=0;liveBarText.Text="—";liveChart.Notice=message;
    }
    private void Switch(bool wifi){
        if(controlTab.BackingUp){MessageBox.Show("Backup in progress. Try again shortly.");return;}
        if(wifi && !AppPrefs.GetBool("viewerReady",false)){BridgeDialog();return;}
        if(wifi==viewing)return;
        if(toolsTab.Recording){MessageBox.Show("Stop recording before switching sources.");return;}
        viewer?.Cancel();viewer=null;viewing=wifi;nav.Enabled=!wifi;
        nav.Select(0);ShowPage(0);ResetLive();ReadWindow();Blank(null);RefreshRoute();
        if(wifi){
            route.Text="Connecting…";viewer=new CancellationTokenSource();
            var token=viewer.Token;
            var ip=AppPrefs.GetString("viewerIp","");
            var secret=AppPrefs.GetString("viewerKey","");
            Task.Run(()=>MonitorBridge(ip,secret,token));
        }
    }
    internal static LiveSample Decode(JsonElement j){
        if(!j.GetProperty("valid").GetBoolean())return null;
        var d=j.GetProperty("diag");if(d.GetArrayLength()!=6)throw new InvalidDataException();
        return new LiveSample{Set=j.GetProperty("setpoint").GetSingle(),Temp=j.GetProperty("temperature").GetSingle(),
            Duty=j.GetProperty("duty").GetSingle()*5.12f, Adc=d[0].GetSingle()/2,Avg=d[1].GetSingle()/2,
            Resistance=unchecked((short)d[2].GetInt32())/10f,PidInput=d[3].GetSingle()/2,HeaterOn=d[4].GetInt32()!=0,Ws0=d[5].GetSingle()-2048,HasReached=false,Reached=false};
    }
    private async Task MonitorBridge(string ip,string secret,CancellationToken stop,int tlsPort=8443){
        void Post(Action action){if(!stop.IsCancellationRequested&&!IsDisposed&&IsHandleCreated)
            BeginInvoke(new Action(()=>{if(!stop.IsCancellationRequested)action();}));}
        int retry=0;
        while(!stop.IsCancellationRequested){
            try{
                using var tcp=new TcpClient{NoDelay=true,ReceiveTimeout=4500,SendTimeout=4000};
                using var cancel=stop.Register(tcp.Dispose);
                using var timeout=new System.Threading.Timer(_=>tcp.Dispose(),null,12000,Timeout.Infinite);
                await tcp.ConnectAsync(IPAddress.Parse(ip),tlsPort,stop);
                var tls=new TlsClientProtocol(tcp.GetStream());
                byte[] key=ProtectedData.Unprotect(Convert.FromBase64String(secret),null,DataProtectionScope.CurrentUser);
                try{tls.Connect(new ViewerTls(key));}finally{CryptographicOperations.ZeroMemory(key);}
                var stream=tls.Stream;
                byte[] buffer=new byte[1024],heartbeat=new byte[2];long beat=Environment.TickCount64-2000,seq=-1,lastFresh=Environment.TickCount64;
                while(!stop.IsCancellationRequested){
                    timeout.Change(5500,Timeout.Infinite);
                    int n=0,c;
                    while((c=stream.ReadByte())!=10){if(c<0||n>=buffer.Length)throw new IOException();buffer[n++]=(byte)c;}
                    if(Environment.TickCount64-beat>=1200){stream.Write(heartbeat,0,2);stream.Flush();beat=Environment.TickCount64;}
                    using var json=JsonDocument.Parse(buffer.AsMemory(0,n));var j=json.RootElement;
                    var sample=Decode(j);long id=j.GetProperty("seq").GetInt64();
                    if(sample!=null&&id==seq){
                        if(Environment.TickCount64-lastFresh>4500)throw new IOException("Stale stream");
                        continue;
                    }
                    lastFresh=Environment.TickCount64;
                    seq=id;retry=0;int db=j.GetProperty("rssi").GetInt32();long stamp=Environment.TickCount64;
                    Post(()=>{if(Environment.TickCount64-stamp>1500)return;route.Text="View only · "+db+" dBm";
                        if(sample==null)Blank("Waiting for station");else Present(sample);});
                }
            }catch(Exception ex){
                if(stop.IsCancellationRequested)return;
                string error=ex.GetType().Name;
                if(tlsPort==8443 && retry%3==1 && bt.Connected && !stop.IsCancellationRequested){
                    try{
                        var status=bt.Bridge("WIFI:STATUS")[0];
                        if(status[3]==3){
                            string found=new IPAddress(status[4..8]).ToString();
                            if(found!=ip){
                                ip=found;
                                Post(()=>AppPrefs.PutString("viewerIp",found));
                            }
                        }
                    }catch(Exception){}
                }
                Post(()=>{route.Text="Reconnecting…";Blank(error+" · retrying");});
                await Task.Delay(Math.Min(8000,750*(1<<Math.Min(retry++,4))),stop);
            }
        }
    }
}
