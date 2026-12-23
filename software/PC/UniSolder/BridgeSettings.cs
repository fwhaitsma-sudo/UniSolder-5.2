using System;
using System.IO;
using System.Net;
using System.Text;
using System.Drawing;
using System.Windows.Forms;
using System.Threading.Tasks;
using System.Security.Cryptography;
using System.Linq;
namespace UniSolder;
partial class Form1 {
    private void BridgeDialog(){
        using var dlg=new Form{Text="UniSolder · Settings",StartPosition=FormStartPosition.CenterParent,ClientSize=new Size(565,630),BackColor=Theme.Bg,ForeColor=Theme.Text,Font=Theme.MakeFont(10f)};
        Theme.ApplyIcon(dlg);
        var col=new FlowLayoutPanel{Dock=DockStyle.Fill,AutoScroll=true,Padding=new Padding(16),FlowDirection=FlowDirection.TopDown,WrapContents=false};
        dlg.Controls.Add(col);
        var status=Theme.Body(bt.Connected?"Bluetooth connected":"Connect Bluetooth via More for station settings.");
        status.MaximumSize=new Size(510,0);col.Controls.Add(status);
        var ip=new TextBox{Text=AppPrefs.GetString("viewerIp",""),Width=235,BackColor=Theme.Field,ForeColor=Theme.Text,PlaceholderText="Station IPv4"};
        var ssid=new ComboBox{Width=240,BackColor=Theme.Field,ForeColor=Theme.Text};
        var pw=new TextBox{Width=230,UseSystemPasswordChar=true,PlaceholderText="Password",BackColor=Theme.Field,ForeColor=Theme.Text};
        var actions=new FlowLayoutPanel{Width=515,AutoSize=true};
        bool busy=false;
        dlg.FormClosing+=(_,e)=>{if(busy && e.CloseReason==CloseReason.UserClosing)e.Cancel=true;};
        void Button(string caption,string cmd,int width=154){
            var b=new ThemedButton();Theme.Style(b,caption,width,38);actions.Controls.Add(b);
            b.Click+=async (_,_)=>{
                if(busy)return;
                busy=true;actions.Enabled=false;
                try{
                    if(cmd=="IP"){
                        if(!IPAddress.TryParse(ip.Text,out var addr)||addr.AddressFamily!=System.Net.Sockets.AddressFamily.InterNetwork)throw new Exception("Enter a valid IPv4 address.");
                        AppPrefs.PutString("viewerIp",addr.ToString());status.Text="Address saved. Reopen Wi-Fi.";return;
                    }
                    if(!bt.Connected || lUniSolder.Transport!=bt)throw new Exception("Select the paired COM port in More. Disconnect USB first.");
                    string command="WIFI:"+cmd;
                    if(cmd=="PIN"){
                        using var prompt=new Form{Text="Change bridge PIN · revokes viewer",ClientSize=new Size(395,155),StartPosition=FormStartPosition.CenterParent,BackColor=Theme.Bg};
                        var first=new TextBox{UseSystemPasswordChar=true,MaxLength=8,Width=340,Left=18,Top=15,PlaceholderText="New 8-digit PIN"};
                        var again=new TextBox{UseSystemPasswordChar=true,MaxLength=8,Width=340,Left=18,Top=50,PlaceholderText="Confirm PIN"};
                        var apply=new ThemedButton{Left=18,Top=85,DialogResult=DialogResult.OK};
                        Theme.Style(apply,"Change PIN and revoke viewer",340);
                        prompt.Controls.AddRange(new Control[]{first,again,apply});
                        if(prompt.ShowDialog(dlg)!=DialogResult.OK)return;
                        if(first.Text!=again.Text||first.Text.Length!=8||!first.Text.All(char.IsAsciiDigit))throw new Exception("Enter the same eight digits twice.");
                        command="SETPIN:"+first.Text;
                    }
                    if(cmd=="PAIR"){
                        if(bt.Pin.Length!=8)throw new Exception("Pairing requires an eight-digit bridge PIN.");
                        if(MessageBox.Show(dlg,"Replace the existing viewer? Your phone will lose Wi-Fi access until paired again.","Pair this PC",MessageBoxButtons.OKCancel)!=DialogResult.OK)return;
                        command="VIEWPAIR";
                    }
                    if((cmd=="FORGET"||cmd=="VIEWOFF"||cmd=="SET")&&MessageBox.Show(dlg,caption+"? This changes the current station connection.","Station",MessageBoxButtons.OKCancel)!=DialogResult.OK)return;
                    if(cmd=="SET"){
                        var name=Encoding.UTF8.GetBytes(ssid.Text);var pass=Encoding.UTF8.GetBytes(pw.Text);
                        if(name.Length is <1 or >32 || pass.Length is <8 or >63)throw new Exception("Check SSID and password length.");
                        command+=":"+Convert.ToHexString(name)+":"+Convert.ToHexString(pass);pw.Clear();
                    }
                    if(cmd=="OTA"){
                        using var select=new OpenFileDialog{Filter="ESP32 OTA application (*.bin)|*.bin"};
                        if(select.ShowDialog(dlg)!=DialogResult.OK)return;
                        using var file=File.OpenRead(select.FileName);
                        if(file.Length>1966080 || file.ReadByte()!=233)throw new Exception("Select an ESP32 OTA image.");
                        file.Position=0;command+=":"+Convert.ToHexString(SHA256.HashData(file)).ToLowerInvariant();
                    }
                    status.Text="Waiting for bridge…";
                    var packets=await Task.Run(()=>bt.Bridge(command));
                    if(dlg.IsDisposed)return;
                    if(cmd=="SCAN"){
                        ssid.Items.Clear();
                        foreach(var item in packets)if(item[3]==1 && item[6] is >0 and <=32){
                            string name=Encoding.UTF8.GetString(item,7,item[6]);if(!ssid.Items.Contains(name))ssid.Items.Add(name);
                        }
                        status.Text=ssid.Items.Count+" networks";ssid.DroppedDown=true;return;
                    }
                    var p=packets[0];
                    if(p[3]==4)throw new Exception("Bridge rejected the request.");
                    if(cmd=="PIN"){
                        AppPrefs.PutBool("viewerReady",false);AppPrefs.PutString("viewerKey","");
                        moreTab.NewPin(command.Substring(7));status.Text="PIN changed. Reconnect and pair again.";return;
                    }
                    string address=new IPAddress(p[4..8]).ToString();
                    if(p[3]==3){
                        ip.Text=address;
                        if(AppPrefs.GetString("viewerPort","")==bt.PortName)AppPrefs.PutString("viewerIp",address);
                    }
                    status.Text=Encoding.ASCII.GetString(p,8,22).TrimEnd((char)0)+" · "+(p[3] switch{3=>address,2=>"Connecting",1=>"Wi-Fi off",_=>"No network"});
                    if(cmd=="PAIR"){
                        if(p[3]!=3||p[30]!=86||!p[32..].Any(x=>x!=0))throw new Exception("No viewer key received.");
                        var secured=ProtectedData.Protect(p[32..],null,DataProtectionScope.CurrentUser);Array.Clear(p);
                        AppPrefs.PutString("viewerKey",Convert.ToBase64String(secured));AppPrefs.PutString("viewerIp",address);
                        AppPrefs.PutString("viewerPort",bt.PortName); AppPrefs.PutBool("viewerReady",true);status.Text="Paired · "+address;
                    }
                    if(cmd=="VIEWOFF"&&p[30]!=82)throw new Exception("Revocation unconfirmed.");
                    if(cmd=="VIEWOFF"||cmd=="FORGET"){AppPrefs.PutBool("viewerReady",false);AppPrefs.PutString("viewerKey","");}
                    if(cmd=="OTA")status.Text=p[31]==1?"Keep Bluetooth connected. Upload the same file within 3 minutes at http://"+address+"/update":"Update not authorized.";
                }catch(Exception ex){if(!dlg.IsDisposed)status.Text=ex.Message;}
                finally{busy=false;if(!dlg.IsDisposed)actions.Enabled=true;}
            };
        }
        col.Controls.Add(Theme.Heading("Private Wi-Fi · view only"));
        col.Controls.Add(ip);col.Controls.Add(Theme.Body("Station network · 2.4 GHz"));col.Controls.Add(Theme.Row(ssid,pw));
        col.Controls.Add(actions);
        Button("Scan networks","SCAN");Button("Save network","SET");Button("Status","STATUS");
        Button("Enable Wi-Fi","ON");Button("Disable Wi-Fi","OFF");Button("Forget network","FORGET");
        Button("Pair this PC","PAIR");Button("Revoke viewer","VIEWOFF");Button("Save address","IP");
        Button("Authorize ESP32 update","OTA",245);Button("Change PIN","PIN");
        col.Controls.Add(Theme.Body("Bluetooth COM port and PIN · More"));
        dlg.ShowDialog(this);
    }
}
