package cn.keyra.community;

import android.content.Context;
import cn.keyra.community.usb.UsbParking;
import java.net.Socket;
import java.io.IOException;
import java.util.concurrent.*;

/** Activity-owned, so a day/night redraw cannot drop an in-flight diagnostic. */
final class AdbCheck {
    interface Probe { String check(Context context,Socket socket,UsbParking.Progress progress); }
    private final MainActivity host;
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private boolean reading,visible;
    private int revision;
    private final Runnable poll=this::inspect;
    void schedule(boolean show){
        visible=show;revision++;
        host.main.removeCallbacks(poll);
        if(show)host.main.postDelayed(poll,250);
    }
    private void inspect(){
        if(!visible || host.isDestroyed())return;
        host.main.removeCallbacks(poll);
        host.main.postDelayed(poll,15000);
        if(reading || running() || host.busy)return;
        int gen=revision;
        reading=true;
        worker.execute(()->{
            String code=UsbPower.run(host.getApplicationContext(),"STATUS");
            host.main.post(()->{
                reading=false;
                if(!visible || host.isDestroyed() || host.busy || running())return;
                if(gen!=revision){schedule(true);return;}
                if("NEED_AUTH".equals(code))result="NEED_AUTH";
                else if("OFFLINE".equals(code))result="CONNECT";
                else if("ERROR".equals(code) || "MISMATCH".equals(code))result="UNCERTAIN";
                else result=UsbParking.hasBodyPermission(host)?"GRANTED":"DENIED";
                host.powerPanel.showResult(code);
            });
        });
    }
    void invalidate(){revision++;}
    private Socket active;
    private Future<?> task;
    private Runnable timeout;
    private String phase="IDLE",result="";
    AdbCheck(MainActivity host){this.host=host;}
    boolean running(){return active!=null;}
    void toggle(){
        if(running())finish(active,"CANCELLED");
        else start(UsbParking::authorize);
    }
    void start(Probe probe){
        if(running() || host.busy || host.isDestroyed())return;
        invalidate();
        final Socket socket=new Socket();
        active=socket;phase="CONNECT";result="";
        timeout=()->finish(socket,"WAIT".equals(phase)?"NEED_AUTH":phase);
        host.main.postDelayed(timeout,40000);
        host.refresh();
        task=worker.submit(()->{
            String code;
            try(Socket link=socket){
                code=probe.check(host.getApplicationContext(),link,step->host.main.post(()->{
                    if(active==socket){phase=step;host.powerPanel.refresh();}
                }));
            }catch(Exception ex){code="FAILED";}
            String end=code;
            host.main.post(()->finish(socket,end));
        });
    }
    private void finish(Socket socket,String code){
        if(active!=socket)return;
        active=null;result=code;
        host.main.removeCallbacks(timeout);
        if(task!=null)task.cancel(true);
        try{socket.close();}catch(IOException ignored){}
        if(!host.isDestroyed())host.refresh();
    }
    void close(){
        if(running())finish(active,"CANCELLED");
        schedule(false);worker.shutdownNow();
    }
    String message(){
        if(running())switch(phase){
            case "CONNECT":return "正在连接本机 ADB…";
            case "IDENTITY":return "正在检查应用调试身份…";
            case "WAIT":return "等待系统确认调试授权，请在车机弹窗中选择。";
            case "SHELL":return "ADB 已连接，正在核对调试身份…";
            case "GRANT":return "ADB 已连接，正在申请并回读车身权限…";
            default:return "正在验证本机 ADB 连接…";
        }
        switch(result){
            case "GRANTED":return UsbParking.hasBodyPermission(host)?"ADB 已连接，车身通用权限已授予。车况以实际读取为准。":"车身权限已变化，请重新检查。";
            case "DENIED":return "ADB 已连接，车身通用权限未授予。仍可检查供电和车辆尾号。";
            case "WRONG_UID":return "调试身份不是普通 shell，无法使用 ADB 保电方案。";
            case "NEED_AUTH":return "系统未确认调试授权，请重新申请并查看车机弹窗。";
            case "UNCERTAIN":return "暂未确认普通 ADB 供电通道。";
            case "CONNECT":return "本机 ADB 端口连接失败，请检查调试服务。";
            case "IDENTITY":return "应用调试身份不可用，请检查系统密钥服务。";
            case "HANDSHAKE":return "调试服务可达，ADB 身份验证未完成。";
            case "SHELL":return "ADB 已连接，调试命令通道未返回有效身份。";
            case "GRANT":return "ADB 已连接，车身权限申请未完成，请重新检查。";
            case "CANCELLED":return "已停止等待，可重新检查 ADB。";
            case "FAILED":return "本次检查未完成，请重试。";
            default:return UsbParking.hasBodyPermission(host)?"车身通用权限已授予，ADB 连接待检查。":"本机 ADB 尚未检查。";
        }
    }
}
