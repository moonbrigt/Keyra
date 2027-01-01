using System;
using System.Diagnostics;
using System.IO;
using System.Reflection;
using System.Text.RegularExpressions;

namespace KeyraPair {
    static class Flash {
        public static bool HasOrigin(string key){
            return key!=null && Regex.IsMatch(key,"^[0-9a-f]{64}$") &&
                File.Exists(Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
                    "KeyraPair","Backups","original-"+key+".kc3"));
        }
        public static string Detail(string error){
            switch(error){
                case "ERROR_IDENTITY":return "开发板身份无法核实或已更换。请只接原板，再重新检测。";
                case "ERROR_MISSING":return "当前账户没有这块板的原始镜像。不会使用其他板或仅有串口号的备份。";
                case "ERROR_ORIGIN":return "原始镜像不匹配、损坏或无法解密，已停止恢复。";
                case "ERROR_PROGRAM":return "固件与本版不一致，已停止解绑。请核对目标开发板。";
                case "ERROR_BUTTON":return "没有收到有效的按键确认。松开 BOOT，重新检测后再试。";
                case "ERROR_CHIP":return "仅支持 ESP32-C3、4 MB 闪存及 v0.3 或更新版本的芯片。设备未写入。";
                case "ERROR_SECURITY":return "设备已启用安全启动或闪存加密，已停止写入。";
                case "ERROR_FORMAT":return "固件校验失败，请重新获取完整的程序。";
                case "ERROR_BACKUP":return "本机备份或校验未通过，未开始写入。请检查磁盘空间和当前 Windows 账户。";
                case "ERROR_OCCUPIED":return "原固件或分区与支持的版本不符。已保留加密备份，未改动开发板。";
                case "ERROR_NATIVE":return "未能确认连接信号接口，未切换板端程序。请保留备份并检查固件。";
                case "ERROR_REBOOT":return "写入后未收到板端回应。请重插开发板，再点重新检测。";
                case "ERROR_VERIFY":return "文件回读不一致，不能确认成功。请检查 USB 数据线后重试。";
                case "ERROR_PORT":return "请只接入一块开发板，使用原 USB 接口，重新检测后再试。";
                case "ERROR_ACCESS":return "无法访问串口或备份目录，请关闭串口监视器，检查当前账户写入权限。";
                default:return "未能确认操作结果。请检查数据线和串口，松开 BOOT 后重新接入并检测。";
            }
        }
        public static void Execute(string operation,string port,string key,Action<string,string,double> progress) {
            string current;
            if(!Regex.IsMatch(operation,@"^--(init|flash|restore|forget)$"))throw new Issue(Detail("ERROR_FORMAT"));
            if(string.IsNullOrEmpty(port)||Board.Find(out current)!=port||current!=key)throw new Issue(Detail("ERROR_IDENTITY"));
            if(operation=="--forget")using(var b=new Board(port)){
                if(b.State!="PAIRED")throw new Issue("当前开发板没有已确认的绑定。");
            }
            var helper=Path.Combine(Path.GetTempPath(),"Keyra-"+Guid.NewGuid().ToString("N")+".exe");
            using(var source=Assembly.GetExecutingAssembly().GetManifestResourceStream("Flash.exe")){
                if(source==null)throw new Issue(Detail("ERROR_FORMAT"));
                using(var file=new FileStream(helper,FileMode.CreateNew,FileAccess.Write,FileShare.None))source.CopyTo(file);
            }
            try {
                var psi=new ProcessStartInfo(helper,operation+" "+port+" "+key){
                    CreateNoWindow=true,UseShellExecute=false,RedirectStandardOutput=true,RedirectStandardError=true,
                    WorkingDirectory=Path.GetDirectoryName(helper)};
                using(var process=Process.Start(psi)){
                    process.BeginErrorReadLine();
                    string result="";
                    string line;
                    while((line=process.StandardOutput.ReadLine())!=null){
                        if(!Regex.IsMatch(line,@"^KFLASH [A-Za-z_]+$"))continue;
                        result=line.Substring(7);
                        switch(result){
                            case "BUTTON":progress("请在板上确认解绑","20 秒内按住 BOOT 约 2 秒再松开。无操作将保留原绑定。",.35);break;
                            case "FORGET":progress("正在清除本板绑定","请保持连接，等待重启验证。",.80);break;
                            case "RESTORE":progress("正在恢复原固件","正在写入这块开发板的原始镜像，请勿拔线。",.66);break;
                            case "CHECK":progress("正在核对芯片","检查芯片版本、闪存容量和写入保护。",.08);break;
                            case "READ":progress("正在读取原固件","读取 4 MB 闪存，预计需要几十秒。请勿拔线。",.21);break;
                            case "BACKUP":progress("正在校验备份","核对开发板内容，并使用当前 Windows 账户加密备份。",.46);break;
                            case "UPGRADE":progress("正在升级蓝牙固件","只更新系统程序区，再回读整板核对其余数据。请勿拔线。",.60);break;
                            case "BASE":progress("正在写入系统固件","首次烧录将写入并校验 MicroPython，请保持 USB 连接。",.60);break;
                            case "KEEP":progress("基础固件已匹配","保留现有配置和绑定记录，准备更新配对程序。",.68);break;
                            case "PROGRAM":progress("正在写入配对程序","先校验临时文件，再替换板端启动程序。",.78);break;
                            case "VERIFY":progress("正在回读校验","逐字节核对写入的内容，请保持连接。",.89);break;
                            case "BOOT":progress("正在重启开发板","等待配对固件启动并返回设备状态。",.96);break;
                        }
                    }
                    process.WaitForExit();
                    if(process.ExitCode!=0 || result!="OK")throw new Issue(Detail(result));
                }
            } finally {
                try{File.Delete(helper);}catch(IOException){}catch(UnauthorizedAccessException){}
            }
        }
    }
}
