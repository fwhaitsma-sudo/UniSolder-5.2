using System;
using System.IO;
using System.Drawing;
using System.Linq;
using System.Text.Json;
using System.Windows.Forms;
namespace UniSolder;
partial class Form1{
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
        Present(x);Application.DoEvents();
        using var bitmap=new Bitmap(Width,Height);using(var graphics=Graphics.FromImage(bitmap))graphics.CopyFromScreen(Left,Top,0,0,Size);
        bitmap.Save("smoke.png",System.Drawing.Imaging.ImageFormat.Png);
        Close();
    }
}