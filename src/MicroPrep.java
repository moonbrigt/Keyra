package cn.keyra.community;

import android.hardware.usb.UsbManager;
import java.io.IOException;

/** Background preparation has no actuator messages. A press still obtains its own ticket. */
final class MicroPrep {
    static final String PREF="micro-standby-v1";
    static volatile String status="";
    private final CarProbeService service;
    private volatile String client;
    private int generation=-1,epoch=-1;
    private String board="";
    private boolean capable,trace;
    MicroPrep(CarProbeService service){this.service=service;}

    static String plan(int bits){
        return bits!=0 && Micro.options(bits)==bits?"ON":"OFF";
    }
    static String describe(String target,String nonce,String answer)throws IOException{
        String prefix="KPRE "+target+" "+nonce+" ";
        if(answer==null || !answer.startsWith(prefix))throw new IOException("预连接回执不匹配");
        switch(answer.substring(prefix.length())){
            case "READY":return "已就绪，等待按压";
            case "BUSY":return "正在认证车辆";
            case "DONE":return "待命已结束，按压时重新认证";
            case "IDLE":return "等待 C3 和车辆钥匙就绪";
            case "WAIT":return "等待已绑定手机安全回连";
            default:throw new IOException("预连接状态未知");
        }
    }
    private String liveClient(){
        String current=client;
        return current!=null && service.prepareEnabled() && generation==service.generation()
                && epoch==service.epoch() && board.equals(service.bound())?current:null;
    }
    String request(String line,CarSession session){
        if(!session.prep || !("KHM2? STATEU BUTTON".equals(line)||"KHM2? STATE BUTTON".equals(line)))return line;
        String current=liveClient();
        return current==null?line:line+" "+current;
    }
    String approach(String line){
        return line.startsWith("KHM2? STATEU ")?approach(line,liveClient()):line;
    }
    static String approach(String line,String current){
        if(current==null || !line.matches("KHM2[?] STATEU [0-9A-F]{8} [0-9A-F]{12} 17"))return line;
        return line+" "+current;
    }
    String departure(String line){return departure(line,liveClient());}
    static String departure(String line,String current){
        return current!=null && line.matches("KHM2[?] FAR5 [0-9A-F]{8} [0-9A-F]{12} (18|86|90|94)")?line+" "+current:line;
    }
    void poll(){
        if(CarProbeService.pressPending())return;
        boolean enabled=service.prepareEnabled();
        if(!enabled && client==null){status="";return;}
        int gen=service.generation(),cycle=service.epoch(),press=service.pressNumber();
        String target=service.bound();
        if(!target.matches("[0-9A-F]{8}") || !target.equals(board) || gen!=generation || cycle!=epoch){
            client=null;capable=false;status="";board=target;generation=gen;epoch=cycle;
            if(!enabled || !board.matches("[0-9A-F]{8}")){status="";return;}
        }
        int bits=enabled?service.choices():0;
        String value=plan(bits),phase=null,extra=null;
        long before=0,after=0;
        try{
            synchronized(BoardLink.Usb.LOCK){
                if(CarProbeService.pressPending() || press!=service.pressNumber() || cycle!=service.epoch()
                        || gen!=service.generation() || !target.equals(service.bound())
                        || enabled!=service.prepareEnabled() || !CarProbeService.active)return;
                UsbManager m=service.getSystemService(UsbManager.class);
                try(BoardLink.Usb usb=new BoardLink.Usb(m,BoardLink.find(m))){
                    if(!capable){
                        CarSession current=CarSession.parse(usb.exchange("KCAR?",340));
                        trace=current.passive23;
                        if(!current.prep){
                            status="需配套 C3 0.6.14";return;
                        }
                        capable=true;
                    }
                    if(CarProbeService.pressPending() || press!=service.pressNumber()
                            || gen!=service.generation() || cycle!=service.epoch()
                            || enabled!=service.prepareEnabled() || !CarProbeService.active)return;
                    if(client==null)client=Proximity.nonce();
                    String nonce=Proximity.nonce();
                    boolean observe=trace && "ON".equals(value);
                    String request="KPRE "+target+" "+client+" "+nonce+" "+bits+" "+value+(observe?" P23":"");
                    before=android.os.SystemClock.elapsedRealtime();
                    String answer=usb.exchange(request,340);
                    after=android.os.SystemClock.elapsedRealtime();
                    int suffix=observe && answer!=null?answer.indexOf(" P"):-1;
                    String main=suffix<0?answer:answer.substring(0,suffix);
                    status=describe(target,nonce,main);
                    if(suffix>=0){
                        phase=main.substring(main.lastIndexOf(' ')+1);
                        extra=answer.substring(suffix+2);
                    }
                }
            }
        }catch(Exception unavailable){
            capable=false;client=null;status=unavailable instanceof BoardLink.UsbUnavailable?"待命暂停 · "+unavailable.getMessage():"暂不可用，按压时正常连接";
        }finally{
            if(!enabled){client=null;capable=false;status="";}
        }
        // The base receipt has already passed its board and nonce checks. The USB lock is free.
        if(extra!=null)service.comparison.report(gen,before,after,phase,extra);
    }
}
