using System;
using System.IO;
using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using KeyraPair;
class FlashUi {
    [STAThread]static int Main(string[] args){
        if(args.Length==1 && args[0]=="--probe"){
            string identity;string port=Board.Find(out identity);Console.WriteLine("Read-only probe: "+port+" / "+Firmware.Read(port,identity));return 0;
        }
        string nonce="ABCDEF012345",reply="KVER/1 ABCDEF012345 A5C8E7F6 KC3_DK 0.6.11-test";
        if(Firmware.Parse(reply,nonce)!="0.6.11-test" || Firmware.TargetVersion!="0.6.38-test")throw new Exception("Version protocol");
        foreach(string invalid in new[]{reply+"\n",reply.Replace(nonce,"000000000000"),reply.Replace("KC3_DK","OTHER"),reply.Replace("A5C8E7F6","wrong"),reply.Replace("0.6.11-test","unknown"),new string('X',300)})
            if(Firmware.Parse(invalid,nonce)!=null)throw new Exception("Untrusted version accepted");
        new Application();var p=new FlasherPage();
        if(!p.View.Title.EndsWith(Firmware.TargetVersion) ||
           !((System.Windows.Controls.TextBlock)p.View.FindName("FirmwareHeading")).Text.EndsWith(Firmware.TargetVersion) ||
           !((System.Windows.Controls.TextBlock)p.View.FindName("TargetVersion")).Text.EndsWith(Firmware.TargetVersion))
            throw new Exception("Displayed firmware version does not match the embedded target");
        if(p.BurnButton.IsEnabled || p.View.FindName("Start")!=null || p.View.FindName("KeySection")!=null)throw new Exception("Unexpected operation");
        p.CurrentVersion.Text="板上固件（本次读取）：旧版固件（未提供版本号）";
        foreach(bool dark in new[]{false,true})foreach(int width in new[]{400,640}){
            p.Theme(dark,false);var root=(FrameworkElement)p.View.Content;root.Measure(new Size(width,600));root.Arrange(new Rect(0,0,width,600));root.UpdateLayout();
            var bitmap=new RenderTargetBitmap(width,600,96,96,PixelFormats.Pbgra32);bitmap.Render(root);
            var png=new PngBitmapEncoder();png.Frames.Add(BitmapFrame.Create(bitmap));using(var f=File.Create(Path.Combine(args[0],"flash-"+width+"-"+dark+".png")))png.Save(f);
            if(p.BurnButton.ActualWidth<=0 || p.DetectButton.ActualHeight<48)throw new Exception("Layout");
        }
        p.Theme(false,true);Console.WriteLine("Flasher UI: 4 layouts and operation scope passed");return 0;
    }
}
