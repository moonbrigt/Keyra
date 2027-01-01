using System;
using System.Reflection;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Markup;
using System.Windows.Media;

[assembly:AssemblyTitle("Keyra 固件烧录")]
[assembly:AssemblyVersion("0.6.38.0")]
namespace KeyraPair {
    sealed class FlasherPage {
        internal readonly Window View;
        internal readonly Button DetectButton,BurnButton;
        internal readonly TextBlock Status,Help,Device,CurrentVersion;
        readonly ProgressBar progress;
        string port,identity;
        bool busy,writing;
        internal FlasherPage(){
            using(var stream=Assembly.GetExecutingAssembly().GetManifestResourceStream("FlashWindow.xaml"))View=(Window)XamlReader.Load(stream);
            DetectButton=(Button)View.FindName("Detect");BurnButton=(Button)View.FindName("Burn");
            Status=(TextBlock)View.FindName("Status");Help=(TextBlock)View.FindName("Help");Device=(TextBlock)View.FindName("Device");progress=(ProgressBar)View.FindName("Progress");
            CurrentVersion=(TextBlock)View.FindName("CurrentVersion");
            string version=Firmware.TargetVersion;
            View.Title="Keyra · 固件烧录 "+version;
            ((TextBlock)View.FindName("FirmwareHeading")).Text="固件烧录 · "+version;
            ((TextBlock)View.FindName("TargetVersion")).Text="待烧录固件："+version;
            DetectButton.Click+=(s,e)=>Detect();BurnButton.Click+=(s,e)=>Burn();
            View.Closing+=(s,e)=>{if(writing){e.Cancel=true;Help.Text="正在备份、烧录或校验，请等完成后再关闭。";}};
            View.CommandBindings.Add(new CommandBinding(NavigationCommands.Refresh,(s,e)=>Detect(),(s,e)=>e.CanExecute=!busy));
            View.InputBindings.Add(new KeyBinding(NavigationCommands.Refresh,Key.F5,ModifierKeys.None));
            View.Activated+=(s,e)=>SystemTheme();SystemTheme();
        }
        void SystemTheme(){
            bool dark=false;try{dark=Equals(0,Microsoft.Win32.Registry.GetValue(@"HKEY_CURRENT_USER\Software\Microsoft\Windows\CurrentVersion\Themes\Personalize","AppsUseLightTheme",1));}catch(Exception){}
            Theme(dark,SystemParameters.HighContrast);
        }
        internal void Theme(bool dark,bool high){
            View.Resources["Canvas"]=high?SystemColors.WindowBrush:(Brush)new SolidColorBrush((Color)ColorConverter.ConvertFromString(dark?"#101012":"#F3F4F7"));
            View.Resources["Panel"]=high?SystemColors.WindowBrush:(Brush)new SolidColorBrush((Color)ColorConverter.ConvertFromString(dark?"#202125":"#FFFFFF"));
            View.Resources["Ink"]=high?SystemColors.WindowTextBrush:(Brush)new SolidColorBrush((Color)ColorConverter.ConvertFromString(dark?"#F5F5F7":"#1D1D1F"));
            View.Resources["Quiet"]=high?SystemColors.WindowTextBrush:(Brush)new SolidColorBrush((Color)ColorConverter.ConvertFromString(dark?"#C1C2C8":"#555860"));
        }
        void Enable(){DetectButton.IsEnabled=!busy;BurnButton.IsEnabled=!busy && port!=null && identity!=null;}
        internal async void Detect(){
            if(busy)return;busy=true;port=identity=null;CurrentVersion.Text="板上固件：正在读取…";Enable();Status.Text="正在检测 C3…";Help.Text="请只连接一块 ESP32-C3，并使用 USB 数据线。";
            try{string key=null;string found=await Task.Run(()=>Board.Find(out key));
                string version=await Task.Run(()=>Firmware.Read(found,key));
                CurrentVersion.Text="板上固件（本次读取）："+version;port=found;identity=key;Device.Text="ESP32-C3 · "+port;Status.Text="开发板已识别";Help.Text="可烧录内置固件。已有手机绑定、车辆钥匙和阈值会保留。";}
            catch(Issue e){Status.Text="请检查开发板连接";Help.Text=e.Message;Device.Text="等待连接";CurrentVersion.Text="板上固件：未读取";}
            catch(Exception){CurrentVersion.Text="板上固件：未读取";Status.Text="检测未完成";Help.Text="请检查数据线、USB 接口及串口占用后重试。";}
            finally{busy=false;Enable();}
        }
        internal async void Burn(){
            if(busy || port==null || identity==null)return;
            if(MessageBox.Show(View,Device.Text+"\n\n将备份当前内容、烧录 "+Firmware.TargetVersion+" 固件并回读校验。将更新蓝牙底层，断电可能导致无法启动。仅用于本项目 C3，请勿拔线。\n\n接回车机前，请先关闭自动感应、冻结复核和微动联动，重新核对触发距离。", "确认烧录",MessageBoxButton.OKCancel,MessageBoxImage.Information,MessageBoxResult.Cancel)!=MessageBoxResult.OK)return;
            string target=port,key=identity;CurrentVersion.Text="板上固件：烧录后重新读取";busy=writing=true;Enable();progress.Visibility=Visibility.Visible;progress.Value=0;
            try{
                await Task.Run(()=>Flash.Execute("--flash",target,key,(title,detail,value)=>View.Dispatcher.Invoke(new Action(()=>{Status.Text=title;Help.Text=detail;progress.Value=value;}))));
                string version;
                try{version=await Task.Run(()=>Firmware.Read(target,key));}catch(Exception){version="未读取，请重新检测开发板";}
                CurrentVersion.Text="板上固件（烧录后读取）："+version;
                if(version!=Firmware.TargetVersion){Status.Text="启动版本未确认";Help.Text="请重新检测。板上版本与待烧录版本一致前，请勿接回车机。";return;}
                Status.Text="烧录与回读校验已通过";Help.Text="接回车机前先关闭自动感应、冻结复核和微动联动。回连后在「蓝牙感应」核对信号。";
            }catch(Issue e){Status.Text="烧录未完成";Help.Text=e.Message;}
            catch(Exception){Status.Text="无法确认烧录结果";Help.Text="请检查 USB 和本机备份目录，重新检测后再操作。";}
            finally{busy=writing=false;port=identity=null;progress.Visibility=Visibility.Collapsed;Enable();}
        }
    }
    static class FlasherApp {
        [STAThread]static void Main(){var app=new Application();var page=new FlasherPage();page.View.Loaded+=(s,e)=>page.Detect();app.Run(page.View);}
    }
}
