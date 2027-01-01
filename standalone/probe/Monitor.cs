using System;
using System.IO;
using System.IO.Ports;
using System.Reflection;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Markup;
using System.Windows.Media;
using System.Windows.Media.Imaging;

[assembly:AssemblyTitle("Keyra 手机连接测试")]
[assembly:AssemblyVersion("0.1.0.0")]

namespace KeyraPair {
    sealed class ProbeStatus {
        public string Name, State, Line;
        public bool Saved;
        public int Links, Drops, Boot;
        public long Seconds;
        public static ProbeStatus Parse(string value) {
            if(!Regex.IsMatch(value,@"^KC3P/1 Keyra-P-[A-F0-9]{6} [A-Z_]{2,20} [01] [0-9]{1,9} [0-9]{1,9} [0-9]{1,9} [0-9]{1,10}$"))return null;
            var p=value.Split(' ');
            return new ProbeStatus{Name=p[1],State=p[2],Saved=p[3]=="1",Links=int.Parse(p[4]),
                Drops=int.Parse(p[5]),Boot=int.Parse(p[6]),Seconds=long.Parse(p[7]),Line=value};
        }
    }

    sealed class ProbeConnection:IDisposable {
        readonly SerialPort port;
        string name;
        public ProbeConnection(string device) {
            port=new SerialPort(device,115200){DtrEnable=false,RtsEnable=false,ReadTimeout=700,WriteTimeout=800,NewLine="\n"};
            try {port.Open();port.DiscardInBuffer();}catch{port.Dispose();throw;}
        }
        public ProbeStatus Status(string command="KC3P?") {
            port.WriteLine(command);
            for(int i=0;i<5;i++){
                var value=ProbeStatus.Parse(port.ReadLine().Trim());
                if(value==null)continue;
                if(name!=null && value.Name!=name)throw new Issue("开发板已更换，请关闭窗口后重新接入原板。");
                name=value.Name;return value;
            }
            throw new TimeoutException();
        }
        public string Number(string token) {
            port.WriteLine("KC3P COMPARE "+token);
            var result=Regex.Match(port.ReadLine().Trim(),@"^KC3P/C "+token+@" ([0-9]{6})$");
            if(!result.Success)throw new Issue("配对确认已过期，请重新开始。");
            return result.Groups[1].Value;
        }
        public void Dispose(){port.Dispose();}
    }

    sealed class ProbeWindow {
        internal readonly Window View;
        readonly Button start,agree,cancel;
        readonly TextBlock device,state,help,code,counters;
        readonly string folder;
        volatile bool closed;
        int command;
        string presentedCode,confirmedCode;
        public ProbeWindow(string logFolder) {
            folder=logFolder;
            using(var source=Assembly.GetExecutingAssembly().GetManifestResourceStream("Monitor.xaml"))
                View=(Window)XamlReader.Load(source);
            start=(Button)View.FindName("Start");agree=(Button)View.FindName("Agree");cancel=(Button)View.FindName("Cancel");
            device=Text("Device");state=Text("State");help=Text("Help");code=Text("Code");counters=Text("Counters");
            start.Click+=(s,e)=>{start.IsEnabled=false;Interlocked.Exchange(ref command,1);};
            agree.Click+=(s,e)=>{confirmedCode=presentedCode;agree.IsEnabled=false;Interlocked.Exchange(ref command,2);};
            cancel.Click+=(s,e)=>{cancel.IsEnabled=false;Interlocked.Exchange(ref command,3);};
            View.Closed+=(s,e)=>closed=true;
        }
        TextBlock Text(string name){return (TextBlock)View.FindName(name);}
        void UI(Action action){if(!closed)View.Dispatcher.Invoke(action);}
        internal void Show(ProbeStatus value,string number=null) {
            device.Text=value.Name;
            presentedCode=number;
            code.Text=number??"";
            code.Visibility=number==null?Visibility.Collapsed:Visibility.Visible;
            agree.Visibility=number==null?Visibility.Collapsed:Visibility.Visible;
            agree.IsEnabled=number!=null;
            start.IsEnabled=!value.Saved && (value.State=="IDLE" || value.State=="EXPIRED" || value.State=="CANCEL" ||
                value.State=="DROPPED" || value.State=="REJECTED" || value.State=="UNSUPPORTED");
            cancel.IsEnabled=!value.Saved && (value.State=="OPEN" || value.State=="LINK" || value.State=="COMPARE" || value.State=="WAIT");
            counters.Text=string.Format("本次启动：已识别连接 {0} 次 · 断开 {1} 次 · 运行 {2} 秒",value.Links,value.Drops,value.Seconds);
            switch(value.State){
                case "IDLE":state.Text="可以开始配对";help.Text="先在手机上取消配对旧的 Keyra-C3 设备，再点下方“开始配对”。";break;
                case "OPEN":state.Text="等待手机选择";help.Text="打开手机系统蓝牙，选择 "+value.Name+"。110 秒内未完成会自动结束。";break;
                case "LINK":state.Text="手机已接入，等待配对";help.Text="留意手机上的系统配对提示。";break;
                case "COMPARE":state.Text="核对两边的数字";help.Text="确认手机和这里显示相同数字，再在两端确认。数字不同请取消。";break;
                case "WAIT":case "SAVING":state.Text="正在保存绑定";help.Text="请完成手机端确认，并保持连接。";break;
                case "NEW_LINK":state.Text="首次配对成功，当前已连接";help.Text="现在可以息屏，保持窗口开启以观察连接是否稳定。随后关闭再开启手机蓝牙，验证回连。";break;
                case "KNOWN_LINK":state.Text="已识别原手机，当前已连接";help.Text="已使用保存的绑定凭据识别手机。继续测试息屏、走远后返回和断电恢复。";break;
                case "WAIT_PHONE":state.Text="当前未连接，等待手机返回";help.Text="保持手机系统蓝牙开启，观察是否自动回连，无需运行 Keyra。";break;
                case "RECONNECT":state.Text="手机正在重新接入";help.Text="正在核对已保存的绑定身份。";break;
                case "ENCRYPTED":state.Text="链路已加密，身份尚未验证";help.Text="这次连接不能计为已识别手机，需要检查板端凭据查找过程。";break;
                default:state.Text="配对未完成（"+value.State+"）";help.Text="如有旧的配对记录，请先在手机上取消配对，再重新开始。";break;
            }
        }
        void Record(string line,ref string previous) {
            // Only fixed status fields are persisted. Numeric-comparison values never enter this path.
            var value=ProbeStatus.Parse(line);
            if(value==null)throw new InvalidDataException();
            string stamp=DateTimeOffset.Now.ToString("o")+" "+line;
            string signature=value.Name+" "+value.State+" "+value.Saved+" "+value.Links+" "+value.Drops+" "+value.Boot;
            File.WriteAllText(Path.Combine(folder,"current.txt"),stamp+Environment.NewLine,Encoding.UTF8);
            if(signature!=previous){File.AppendAllText(Path.Combine(folder,"events.txt"),stamp+Environment.NewLine,Encoding.UTF8);previous=signature;}
        }
        public void Start() {Task.Run((Action)Run);}
        void Run() {
            ProbeConnection board=null;
            string target=null,token=null,previous=null;
            ProbeStatus value=null;
            try{
                Directory.CreateDirectory(folder);
                while(!closed){
                    try{
                        string key;string port=Board.Find(out key);
                        if(target!=null && key!=target)throw new Issue("开发板身份与本次测试不一致，请重新接入原板。");
                        target=key;
                        if(board==null)board=new ProbeConnection(port);
                        value=board.Status();
                        int next=Interlocked.Exchange(ref command,0);
                        if(next==1 && !value.Saved){
                            token=Guid.NewGuid().ToString("N").Substring(0,12).ToUpperInvariant();
                            value=board.Status("KC3P OPEN "+token);
                        }else if(next==2 && value.State=="COMPARE" && token!=null){
                            string actual=board.Number(token);
                            if(actual!=confirmedCode)throw new Issue("配对码已变化，已停止确认，请重新配对。");
                            confirmedCode=null;value=board.Status("KC3P YES "+token);
                        }else if(next==3 && token!=null && !value.Saved){value=board.Status("KC3P CANCEL "+token);}
                        string number=value.State=="COMPARE" && token!=null?board.Number(token):null;
                        Record(value.Line,ref previous);
                        UI(()=>Show(value,number));
                    }catch(Exception error){
                        if(board!=null){board.Dispose();board=null;}
                        token=null;presentedCode=confirmedCode=null;
                        Interlocked.Exchange(ref command,0);
                        string message=error is Issue?error.Message:"连接暂不可用，正在等待开发板。请关闭其他串口工具，并保留 USB 连接。";
                        UI(()=>{state.Text="等待开发板";help.Text=message;code.Text="";code.Visibility=agree.Visibility=Visibility.Collapsed;
                            start.IsEnabled=agree.IsEnabled=cancel.IsEnabled=false;});
                    }
                    for(int i=0;i<10 && !closed;i++)Thread.Sleep(100);
                }
            }finally{
                if(board!=null){
                    try{if(value!=null && !value.Saved && token!=null)board.Status("KC3P CANCEL "+token);}catch{}
                    board.Dispose();
                }
            }
        }
    }

    static class PresenceApp {
        [STAThread] static int Main(string[] args) {
            var app=new Application();
            if(args.Length==2 && args[0]=="--snapshot"){
                var page=new ProbeWindow(args[1]);
                Directory.CreateDirectory(args[1]);
                foreach(var sample in new[]{"IDLE","COMPARE","NEW_LINK","KNOWN_LINK","WAIT_PHONE","ENCRYPTED"}){
                    foreach(int width in new[]{400,600}){
                        page.Show(ProbeStatus.Parse("KC3P/1 Keyra-P-ABCDEF "+sample+" 0 1 1 2 120"),sample=="COMPARE"?"123456":null);
                        var content=(FrameworkElement)page.View.Content;
                        content.Measure(new Size(width-16,600));content.Arrange(new Rect(0,0,width-16,600));content.UpdateLayout();
                        if(((ScrollViewer)content).ScrollableWidth>0)throw new Exception("Horizontal overflow");
                        var bmp=new RenderTargetBitmap(width-16,600,96,96,PixelFormats.Pbgra32);bmp.Render(content);
                        var png=new PngBitmapEncoder();png.Frames.Add(BitmapFrame.Create(bmp));
                        using(var file=File.Create(Path.Combine(args[1],sample+"-"+width+".png")))png.Save(file);
                    }
                }
                return 0;
            }
            string log=Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),"KeyraPair","PresenceTests",DateTime.Now.ToString("yyyyMMdd-HHmmss"));
            if(args.Length==2 && args[0]=="--log")log=Path.GetFullPath(args[1]);
            var live=new ProbeWindow(log);live.View.Loaded+=(s,e)=>live.Start();app.Run(live.View);return 0;
        }
    }
}
