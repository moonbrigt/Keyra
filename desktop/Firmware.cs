using System;
using System.Diagnostics;
using System.IO;
using System.IO.Ports;
using System.Reflection;
using System.Text;
using System.Text.RegularExpressions;

namespace KeyraPair {
    // Read-only application protocol. Never interrupts Python or resets the board.
    static class Firmware {
        internal static string TargetVersion {
            get {using(var s=Assembly.GetExecutingAssembly().GetManifestResourceStream("FirmwareVersion"))
                using(var r=new StreamReader(s))return r.ReadToEnd().Trim();}
        }
        internal static string Parse(string line,string nonce) {
            if(line==null || line.Length>128 || !Regex.IsMatch(nonce,@"\A[0-9A-F]{12}\z"))return null;
            var m=Regex.Match(line,@"\AKVER/1 "+nonce+@" ([0-9A-F]{8}) KC3_DK ([0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3}(?:-[a-z0-9]{1,16})?)\z");
            return m.Success?m.Groups[2].Value:null;
        }
        static void Same(string port,string identity) {
            string actual;string found=Board.Find(out actual);
            if(found!=port || actual!=identity)throw new Issue("开发板连接已变化，请重新检测。");
        }
        static string Request(SerialPort usb,string command,Func<string,string> parse) {
            usb.DiscardInBuffer();usb.WriteLine(command);
            var time=Stopwatch.StartNew();var line=new StringBuilder();bool overflow=false;
            while(time.ElapsedMilliseconds<2200) {
                int ch;try{ch=usb.ReadChar();}catch(TimeoutException){continue;}
                if(ch=='\n' || ch=='\r') {
                    if(!overflow && line.Length>0){string value=parse(line.ToString());if(value!=null)return value;}
                    line.Length=0;overflow=false;
                } else if(ch>=32 && ch<=126 && line.Length<256 && !overflow)line.Append((char)ch);
                else overflow=true;
            }
            return null;
        }
        internal static string Read(string port,string identity) {
            Same(port,identity);string result;
            try {
                using(var usb=new SerialPort(port,115200){DtrEnable=false,RtsEnable=false,ReadTimeout=120,WriteTimeout=800,NewLine="\n"}) {
                    usb.Open();string nonce=Guid.NewGuid().ToString("N").Substring(0,12).ToUpperInvariant();
                    result=Request(usb,"KVER? "+nonce,line=>Parse(line,nonce));
                    if(result==null) {
                        string legacy=Request(usb,"KGET?",line=>Board.TuningProfile(line)?"旧版固件（未提供版本号）":null);
                        result=legacy??"未读取到版本，请确认固件正在运行";
                    }
                }
            } catch(UnauthorizedAccessException){result="串口被占用，未读取版本";}
              catch(IOException){result="USB 读取失败，版本未确认";}
              catch(TimeoutException){result="读取超时，版本未确认";}
            Same(port,identity);return result;
        }
    }
}
