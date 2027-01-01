package cn.keyra.community;

import java.io.IOException;
import java.util.Locale;

/** Non-secret list revision and per-slot generations. Names never leave the head unit. */
final class PhoneList {
    final String version,phase,session;
    private final String[] ids;
    final int active,target,count,free;
    PhoneList(String frame)throws IOException{
        if(!frame.matches("[0-9A-F]{8}([.][0-9A-F]{8}){4} [0-4] [A-Z_]{2,16} (-|[0-9A-F]{12}) [0-4]"))
            throw invalid();
        String[] parts=frame.split(" ");
        version=parts[0];ids=version.split("[.]");
        active=Integer.parseInt(parts[1]);phase=parts[2];session=parts[3];target=Integer.parseInt(parts[4]);
        int n=0,empty=0;
        for(int i=1;i<=4;i++){
            if(!has(i)){if(empty==0)empty=i;continue;}
            if(ids[i].compareTo(ids[0])>0)throw invalid();
            for(int j=1;j<i;j++)if(ids[i].equals(ids[j]))throw invalid();
            n++;
        }
        count=n;free=empty;
        if((active>0 && !has(active)) || (busy() && (target==0 || "-".equals(session))))throw invalid();
    }
    static IOException invalid(){return new IOException("手机列表已变化，请刷新后重新操作");}
    boolean busy(){return phase.matches("PRESS|ARMED|PAIR");}
    boolean has(int slot){return slot>0 && slot<=4 && !"00000000".equals(ids[slot]);}
    String pref(String board,int slot){return "phone-label-"+board+"-"+slot+"-"+ids[slot];}
    String request(String op,String board,int slot,String sid){
        return "KPH "+op+" "+board+" "+ids[0]+" "+slot+" "+sid;
    }
    boolean confirmed(PhoneList after,int slot,boolean remove){
        String next=String.format(Locale.ROOT,"%08X",Math.max(2,Long.parseLong(ids[0],16)+1));
        if(!next.equals(after.ids[0]) || !after.phase.equals(remove?"REMOVED":"ADDED"))return false;
        for(int i=1;i<=4;i++)
            if(!(i==slot?(remove?"00000000":next):ids[i]).equals(after.ids[i]))return false;
        return true;
    }
}
