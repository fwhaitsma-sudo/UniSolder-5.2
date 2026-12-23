using Org.BouncyCastle.Tls;
using Org.BouncyCastle.Tls.Crypto.Impl.BC;
using System.Net;
using System.Net.Sockets;
using System.Threading;
using System.Threading.Tasks;
using System.Security.Cryptography;
using System.Text;
using System;
using System.IO;
using System.Drawing;
using System.Linq;
using System.Text.Json;
using System.Windows.Forms;
namespace UniSolder;
partial class Form1{
    private sealed class TestKeys(byte[] secret):TlsPskIdentityManager{
        public byte[] GetHint()=>null;
        public byte[] GetPsk(byte[] identity)=>Encoding.ASCII.GetString(identity)=="UniSolder"?(byte[])secret.Clone():null;
    }
    private sealed class TestStation(byte[] secret):PskTlsServer(new BcTlsCrypto(),new TestKeys(secret)){
        protected override ProtocolVersion[] GetSupportedVersions()=>new[]{ProtocolVersion.TLSv12};
        protected override int[] GetSupportedCipherSuites()=>new[]{CipherSuite.TLS_PSK_WITH_AES_128_GCM_SHA256};
    }
    private void TestReconnect(){
        var secret=RandomNumberGenerator.GetBytes(32);
        using var listener=new TcpListener(IPAddress.Loopback,0);
        listener.Start();
        using var stop=new CancellationTokenSource(20000);
        var server=Task.Run(async ()=>{
            for(int attempt=0;attempt<2;attempt++){
                using var peer=await listener.AcceptTcpClientAsync(stop.Token);
                peer.ReceiveTimeout=6000;
                var tls=new TlsServerProtocol(peer.GetStream());
                tls.Accept(new TestStation(secret));
                var bytes=Encoding.UTF8.GetBytes("""{"seq":2,"valid":true,"rssi":-71,"temperature":275.5,"setpoint":280,"duty":21.875,"diag":[580,548,31,546,1,2050]}"""+"\n");
                tls.Stream.Write(bytes,0,bytes.Length);tls.Stream.Flush();
                if(tls.Stream.ReadByte()!=0 || tls.Stream.ReadByte()!=0)throw new IOException("unexpected command");
                await Task.Delay(250);
            }
        });
        string token=Convert.ToBase64String(ProtectedData.Protect(secret,null,DataProtectionScope.CurrentUser));
        viewing=true;
        var client=Task.Run(()=>MonitorBridge("127.0.0.1",token,stop.Token,((IPEndPoint)listener.LocalEndpoint).Port));
        bool received=false;
        while(!server.IsCompleted && !stop.IsCancellationRequested){
            Application.DoEvents();if(route.Text.Contains("-71"))received=true;Thread.Sleep(10);
        }
        stop.Cancel();viewing=false;
        if(!server.IsCompleted)throw new Exception("TLS test timed out");
        server.GetAwaiter().GetResult();
        if(!received)throw new Exception("missing viewer data");
    }
    internal void Smoke(){
        ConnectionTimer.Stop();
        using var sample=JsonDocument.Parse("""{"valid":true,"temperature":275.5,"setpoint":280,"duty":21.875,"diag":[580,548,31,546,1,2050]}""");
        var x=Decode(sample.RootElement);
        if(x.Temp!=275.5f||x.Set!=280||x.Adc!=290||x.Avg!=274||x.PidInput!=273||x.Resistance!=3.1f||x.Ws0!=2||!x.HeaterOn||x.PowerPct!=21.875f)throw new Exception("decode");
        var a=Cloud.Archive("latest",Enumerable.Range(0,12).Select(i=>i.ToString()).ToArray());
        if(Cloud.Read(a).Length!=10||Cloud.Read(a)[0]!="latest")throw new Exception("archive");
        try{Cloud.Read(a+"x");throw new Exception("archive integrity");}catch(InvalidDataException){}
        StartPosition=FormStartPosition.Manual;Location=new Point(0,0);Size=new Size(1100,780);Show();Application.DoEvents();
        if(liveChart.Items.Count!=9||liveChart.Height<120||liveChart.Width<400)throw new Exception("chart layout "+liveChart.Bounds);
        TestReconnect();ResetLive();liveCount=0;Present(x);Application.DoEvents();
        using var bitmap=new Bitmap(Width,Height);DrawToBitmap(bitmap,new Rectangle(0,0,Width,Height));
        bitmap.Save("smoke.png",System.Drawing.Imaging.ImageFormat.Png);
        Close();
    }
}