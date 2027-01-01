package cn.keyra.community;

import java.io.IOException;

/** Only a failed startup answers KBOOT. Silence and unrelated replies cannot authorise a write. */
final class BootFailure {
    private static final String[] PHASE={"","读取配对","写启动计数","保存启动计数","注册蓝牙监听","启动蓝牙",
            "配置蓝牙","注册蓝牙服务","加载车控模块","启动离线监听"};
    final int phase,freeKb;
    final String code;
    private BootFailure(int phase,String code,int freeKb){this.phase=phase;this.code=code;this.freeKb=freeKb;}
    String detail(){
        String why=code.equals("M")?"内存分配失败":code.equals("X")?"无错误码":"错误码 "+code;
        return PHASE[phase]+"失败（"+why+"，回收后可用 "+freeKb+" KiB）";
    }
    static BootFailure parse(String board,String nonce,String response){
        if(board==null || nonce==null || !board.matches("[0-9A-F]{8}") || !nonce.matches("[0-9A-F]{12}"))return null;
        String prefix="KBOOT/1 "+nonce+" "+board+" "+BoardFirmware.VERSION+" ";
        if(response==null || !response.startsWith(prefix) || response.length()>96)return null;
        String[] parts=response.substring(prefix.length()).split(" ",-1);
        if(parts.length!=3 || !parts[0].matches("[1-9]") ||
                !parts[1].matches("M|X|0|-?[1-9][0-9]{0,4}") || !parts[2].matches("0|[1-9][0-9]{0,3}"))return null;
        int phase=Integer.parseInt(parts[0]),kb=Integer.parseInt(parts[2]);
        if(kb>4096 || (parts[1].length()>4 && Math.abs(Integer.parseInt(parts[1]))>65535))return null;
        return new BootFailure(phase,parts[1],kb);
    }
    static BootFailure confirm(String board,CarSession.Port port){
        try{
            String a=Proximity.nonce(),b=Proximity.nonce();
            if(a.equals(b))return null;
            BootFailure first=parse(board,a,port.exchange("KBOOT? "+a));
            if(first==null)return null;
            BootFailure next=parse(board,b,port.exchange("KBOOT? "+b));
            return next!=null && first.phase==next.phase && first.code.equals(next.code)?next:null;
        }catch(IOException | RuntimeException unavailable){return null;}
    }
}
