using System;
using System.Diagnostics;
using System.IO;
using System.IO.Ports;
using System.Linq;
using System.Management;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using System.Xml.Linq;

namespace KeyraPair {
    sealed class Issue : Exception {
        public Issue(string message) : base(message) {}
    }

    sealed class Board : IDisposable {
        readonly SerialPort usb;
        public string Name, State, Token;
        public string Port {get {return usb.PortName;}}
        internal static bool Valid(string line) {
            return Regex.IsMatch(line, @"^KC3/1 Keyra-C3-[A-F0-9]{6} [A-Z]{2,14} (?:-|[0-9A-F]{12})$");
        }
        internal static bool TuningProfile(string line) {
            return Regex.IsMatch(line, @"^K1[0-9A-F]{16}[DS]$");
        }
        [DllImport("cfgmgr32.dll",CharSet=CharSet.Unicode)]
        static extern int CM_Locate_DevNodeW(out uint node,string device,uint flags);
        [DllImport("cfgmgr32.dll")]
        static extern int CM_Get_Parent(out uint parent,uint node,uint flags);
        [DllImport("cfgmgr32.dll",CharSet=CharSet.Unicode)]
        static extern int CM_Get_Device_IDW(uint node,StringBuilder id,uint len,uint flags);
        internal static string Identity(string device){
            uint node,parent;
            var name=new StringBuilder(512);
            if(CM_Locate_DevNodeW(out node,device,0)!=0 || CM_Get_Parent(out parent,node,0)!=0 ||
                CM_Get_Device_IDW(parent,name,512,0)!=0)throw new Issue(Flash.Detail("ERROR_IDENTITY"));
            var match=Regex.Match(name.ToString().ToUpperInvariant(),@"^USB\\VID_303A&PID_1001\\((?:[A-F0-9]{2}:){5}[A-F0-9]{2})$");
            if(!match.Success)throw new Issue(Flash.Detail("ERROR_IDENTITY"));
            using(var sha=SHA256.Create())
                return BitConverter.ToString(sha.ComputeHash(Encoding.ASCII.GetBytes(match.Groups[1].Value))).Replace("-","").ToLowerInvariant();
        }
        public static string Find(out string key){
            key=null;
            using(var query = new ManagementObjectSearcher(
                "SELECT Name,PNPDeviceID FROM Win32_PnPEntity WHERE PNPClass='Ports' AND ConfigManagerErrorCode=0"))
            using(var result=query.Get()){
                var ports=result.Cast<ManagementObject>().Where(x=>Convert.ToString(x["PNPDeviceID"])
                    .StartsWith(@"USB\VID_303A&PID_1001&MI_00\",StringComparison.OrdinalIgnoreCase))
                    .Select(x=>new{Port=Regex.Match(Convert.ToString(x["Name"]),@"\((COM\d+)\)").Groups[1].Value,
                        Device=Convert.ToString(x["PNPDeviceID"])}).Where(x=>x.Port.Length>0).ToArray();
                if(ports.Length>1) throw new Issue("检测到多块开发板，请只保留要配对的这一块。");
                if(ports.Length==0) throw new Issue("未检测到开发板，请接入 C3 的 USB 数据线。");
                key=Identity(ports[0].Device);
                return ports[0].Port;
            }
        }
        public Board(string port) {
            usb=new SerialPort(port,115200){ DtrEnable=false,RtsEnable=false, ReadTimeout=400,WriteTimeout=800,NewLine="\n" };
            try {
                usb.Open(); usb.DiscardInBuffer();
                for(int i=0;i<4;i++){
                    try{ Status();return; }catch(TimeoutException){}
                }
                try{
                    usb.WriteLine("KGET?");
                    for(int i=0;i<3;i++){
                        string value=usb.ReadLine().Trim();
                        if(TuningProfile(value)){Name="C3 · "+value.Substring(2,8);State="TUNER";return;}
                    }
                }catch(TimeoutException){}
                throw new Issue("板子没有响应，请确认已烧录系统蓝牙配对固件。");
            }catch{usb.Dispose();throw;}
        }
        string Request(string command,bool number){
            usb.WriteLine(command);
            for(int i=0;i<6;i++){
                string line=usb.ReadLine().Trim();
                if(number && line.StartsWith("KC3/C "+Token+" ",StringComparison.Ordinal)){
                    var value=line.Split(' ')[2];
                    if(Regex.IsMatch(value,@"^[0-9]{6}$"))return value;
                }
                if(!Valid(line)) continue;
                var p=line.Split(' ');
                if(Name!=null && Name!=p[1]) throw new Issue("开发板已更换，请重新检测。");
                Name=p[1]; State=p[2]; Token=p[3];
                if(!number)return null;
                throw new Issue("确认请求已失效，请重新配对。");
            }
            throw new TimeoutException();
        }
        public void Status(){Request("KC3?",false);}
        public void Open(string sid){Request("KC3 OPEN "+sid,false);}
        public string Number(){return Request("KC3 COMPARE "+Token,true);}
        public void Yes(){Request("KC3 YES "+Token,false);}
        public void Cancel(){Request("KC3 CANCEL "+Token,false);}
        public void Dispose(){usb.Dispose();}
    }

    sealed class Phone {
        static string PathToAdb(){
            string root=AppDomain.CurrentDomain.BaseDirectory;
            var options=new [] {
                Path.Combine(root,"platform-tools","adb.exe"),
                Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),"Android","Sdk","platform-tools","adb.exe"),
                Environment.ExpandEnvironmentVariables(@"%ANDROID_HOME%\platform-tools\adb.exe"),
                Environment.ExpandEnvironmentVariables(@"%ANDROID_SDK_ROOT%\platform-tools\adb.exe")
            };
            var found=options.FirstOrDefault(File.Exists);
            if(found==null)throw new Issue("缺少 ADB，请将 Android platform-tools 目录放到本程序旁边。");
            return found;
        }
        readonly string adb=PathToAdb();
        public string Model {get;private set;}
        string target;
        string Run(string args,int timeout=4600){
            var psi=new ProcessStartInfo(adb,args){UseShellExecute=false,CreateNoWindow=true,
                RedirectStandardOutput=true,RedirectStandardError=true,StandardOutputEncoding=Encoding.UTF8,StandardErrorEncoding=Encoding.UTF8};
            using(var p=Process.Start(psi)){
                var stdout=p.StandardOutput.ReadToEndAsync();
                var stderr=p.StandardError.ReadToEndAsync();
                if(!p.WaitForExit(timeout)){
                    try{p.Kill();}catch(InvalidOperationException){}
                    throw new TimeoutException();
                }
                string err=stderr.Result;
                if(p.ExitCode!=0){
                    if(err.Contains("unauthorized"))throw new Issue("请在手机上允许这台电脑进行 USB 调试。");
                    if(err.Contains("more than one"))throw new Issue("检测到多部手机，请只接一部。");
                    throw new Issue("未能连接手机，请检查 USB 调试授权和数据线。");
                }
                return stdout.Result.Trim();
            }
        }
        public Phone(){
            string serial=Run("-d get-serialno");
            if(!Regex.IsMatch(serial,@"^[a-zA-Z0-9._-]{3,96}$")||serial=="unknown")
                throw new Issue("请接入一部已允许 USB 调试的安卓手机。");
            string devices=Run("devices -l");
            var match=Regex.Match(devices,@"(?m)^"+Regex.Escape(serial)+@"\s+device\s+[^\n]*transport_id:(\d+)");
            if(!match.Success)throw new Issue("手机未就绪，请解锁手机并允许 USB 调试。");
            target="-t "+match.Groups[1].Value+" ";
            Model=Shell("getprop ro.product.model");
            if(Model.Length<1 || Model.Length>48)throw new Issue("未能识别手机型号。");
        }
        string Shell(string cmd){return Run(target+"shell "+cmd);}
        public void Check(){
            if(Shell("settings get global bluetooth_on")!="1")throw new Issue("请先在手机上打开蓝牙。");
            if(Shell("dumpsys window policy").Contains("inputRestricted=true"))throw new Issue("请先解锁手机，再点一键配对。");
        }
        public void Settings(){
            Shell("am start -a android.settings.BLUETOOTH_SETTINGS");
        }
        public static bool Bonded(string report,string label){
            var block=Regex.Match(report,@"(?im)^\s*Bonded devices:\s*\d*[^\n]*\n(?<body>(?:[ \t]{3,}[^\n]*\n?)+)");
            if(!block.Success || !Regex.IsMatch(label,@"^Keyra-C3-[A-F0-9]{6}$"))return false;
            string suffix=string.Join(":",Enumerable.Range(0,3).Select(i=>label.Substring(label.Length-6+2*i,2)));
            foreach(string line in block.Groups["body"].Value.Split('\n')){
                if(!line.Contains(label))continue;
                var address=Regex.Match(line,@"(?i)^\s*(?:[xa-f0-9]{2}:){3}((?:[xa-f0-9]{2}:){2}[xa-f0-9]{2})");
                if(address.Success && !address.Groups[1].Value.ToUpperInvariant().Contains("X") &&
                    !address.Groups[1].Value.Equals(suffix,StringComparison.OrdinalIgnoreCase)) continue;
                return true;
            }
            return false;
        }
        public bool HasBond(string name){return Bonded(Shell("dumpsys bluetooth_manager"),name);}
        static bool SettingsPackage(string package){
            return package=="com.android.settings" || package=="com.oplus.wirelesssettings" ||
                package=="com.oplus.settings" || package=="com.android.bluetooth";
        }
        public static string TargetRow(string xml,string label){
            int start=xml.IndexOf("<hierarchy",StringComparison.Ordinal);
            int end=xml.LastIndexOf("</hierarchy>",StringComparison.Ordinal);
            if(start<0||end<start)return null;
            var tree=XElement.Parse(xml.Substring(start,end+12-start));
            var nodes=tree.Descendants("node").ToList();
            if(nodes.Any(n=>(string)n.Attribute("class")=="android.widget.Button" &&
                Regex.IsMatch((string)n.Attribute("text")??"", @"^(配对|同意|允许|取消|确定|Pair|Cancel|Allow|OK)$", RegexOptions.IgnoreCase)))return null;
            var hit=nodes.Where(n=>(string)n.Attribute("text")==label && SettingsPackage((string)n.Attribute("package"))
                && (string)n.Attribute("enabled")=="true" && n.AncestorsAndSelf()
                    .Any(a=>(string)a.Attribute("clickable")=="true" && (string)a.Attribute("class")!="android.widget.Button")).ToArray();
            if(hit.Length!=1)return null;
            var m=Regex.Match((string)hit[0].Attribute("bounds")??"", @"^\[(\d{1,5}),(\d{1,5})\]\[(\d{1,5}),(\d{1,5})\]$");
            if(!m.Success)return null;
            var b=Enumerable.Range(1,4).Select(i=>int.Parse(m.Groups[i].Value)).ToArray();
            if(b[2]-b[0]<32 || b[3]-b[1]<12)return null;
            return ((b[0]+b[2])/2)+" "+((b[1]+b[3])/2);
        }
        bool InSettings(){
            var m=Regex.Match(Shell("dumpsys window"),@"mCurrentFocus=Window\{[^\r\n]*?\s([a-z0-9._]+)/([^\s}]+)");
            return m.Success && SettingsPackage(m.Groups[1].Value) &&
                !Regex.IsMatch(m.Groups[2].Value,"pair|dialog|permission",RegexOptions.IgnoreCase);
        }
        public bool SelectRow(string label,Board board,CancellationToken cancel){
            if(!InSettings())return false;
            string xml=Run(target+"exec-out uiautomator dump /dev/tty",7000);
            string point=TargetRow(xml,label);
            if(point==null || !InSettings())return false;
            board.Status();
            if(board.State!="OPEN"||cancel.IsCancellationRequested)return false;
            Shell("input tap "+point);
            return true;
        }
    }
}
