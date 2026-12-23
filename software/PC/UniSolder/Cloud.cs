using System;
using System.IO;
using System.Linq;
using System.Text;
using System.Security.Cryptography;
using System.Windows.Forms;
using System.Threading.Tasks;
namespace UniSolder;
internal static class Cloud {
    const string Magic="UniSolder history 1";
    static string Hash(string s)=>Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(s))).ToLowerInvariant();
    internal static string[] Read(string text){
        if(!text.StartsWith(Magic))return new[]{text};
        var lines=text.TrimEnd().Replace("\r","").Split('\n');
        if(lines.Length<3||lines.Length>12||lines[0]!=Magic||Hash(string.Join("\n",lines.Skip(2)))!=lines[1])throw new InvalidDataException("Backup integrity check failed");
        return lines.Skip(2).Select(v=>Encoding.UTF8.GetString(Convert.FromBase64String(v))).ToArray();
    }
    internal static string Archive(string current,string[] old){
        string body=string.Join("\n",old.Prepend(current).Take(10).Select(v=>Convert.ToBase64String(Encoding.UTF8.GetBytes(v))));
        return Magic+"\n"+Hash(body)+"\n"+body+"\n";
    }
    static string Content(string s)=>string.Join("\n",s.Split('\n').Where(x=>!x.StartsWith("saved=")));
    static void Write(string file,string data){
        Directory.CreateDirectory(Path.GetDirectoryName(file));
        string temp=file+"."+Guid.NewGuid()+".tmp";
        try{
            File.WriteAllText(temp,data,new UTF8Encoding(false));
            if(File.ReadAllText(temp)!=data)throw new IOException("Backup verification failed.");
            File.Move(temp,file,true);
        }finally{if(File.Exists(temp))File.Delete(temp);}
    }
    internal static string Local(string source)=>Path.Combine(AppPrefs.Dir,"history-"+source+".txt");
    internal static void Save(string source,string current,string folder){
        string file=Local(source);
        string[] old=File.Exists(file)?Read(File.ReadAllText(file)):Array.Empty<string>();
        string archive=old.Length>0 && Content(old[0])==Content(current)?File.ReadAllText(file):Archive(current,old);
        if(!File.Exists(file)||File.ReadAllText(file)!=archive)Write(file,archive);
        string dest=Path.Combine(folder,"UniSolder-"+Environment.MachineName+"-"+source+".txt");
        if(!File.Exists(dest)||File.ReadAllText(dest)!=archive)Write(dest,archive);
    }
    internal static string Pick(string title){
        using var pick=new FolderBrowserDialog{Description=title,UseDescriptionForTitle=true};
        return pick.ShowDialog()==DialogResult.OK?pick.SelectedPath:null;
    }
    internal static async Task CopySession(string path){
        string dest=AppPrefs.GetString("session_folder","");
        if(dest=="")return;
        if(dest=="?"){
            using var save=new SaveFileDialog{FileName=Path.GetFileName(path),Filter="Session CSV|*.csv"};
            if(save.ShowDialog()!=DialogResult.OK)return;
            dest=save.FileName;
        }else dest=Path.Combine(dest,Path.GetFileName(path));
        try{
            await Task.Run(()=>{
                if(string.Equals(Path.GetFullPath(dest),Path.GetFullPath(path),StringComparison.OrdinalIgnoreCase))return;
                File.Copy(path,dest,AppPrefs.GetString("session_folder","")=="?");
                using var a=File.OpenRead(path);using var b=File.OpenRead(dest);
                if(!SHA256.HashData(a).SequenceEqual(SHA256.HashData(b)))throw new IOException("Verification failed.");
            });
        }catch(Exception e){MessageBox.Show("Local CSV retained. Export again from Tools. "+e.Message);}
    }
}