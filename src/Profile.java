package cn.keyra.community;

import java.util.Locale;

final class Profile {
    final String id;
    final int rev, near, far;
    final char kind;
    Profile(String id,int rev,int near,int far,char kind){
        this.id=id;this.rev=rev;this.near=near;this.far=far;this.kind=kind;
    }
    static final int NEAR_MIN=30,NEAR_MAX=90,FAR_MIN=40,FAR_MAX=100,GAP=5;
    static boolean valid(int n,int f){return n>=NEAR_MIN && n<=NEAR_MAX && f>=FAR_MIN && f<=FAR_MAX && f-n>=GAP;}
    static Profile parse(String s){
        if(s==null || !s.matches("K1[0-9A-F]{16}[DSP]"))throw new IllegalArgumentException("不是配套调参固件，或返回的数据不完整");
        int v=Integer.parseInt(s.substring(10,14),16), n=Integer.parseInt(s.substring(14,16),16), f=Integer.parseInt(s.substring(16,18),16);
        char k=s.charAt(18);
        if(!valid(n,f)||v>32767||(k=='S' && v==0)||(k=='D' && (v!=0||n!=70||f!=80)))throw new IllegalArgumentException("板端参数无效，请重新读取");
        return new Profile(s.substring(2,10),v,n,f,k);
    }
    String command(int n,int f){
        if(!valid(n,f)||kind=='P')throw new IllegalArgumentException("请重新读取并确认两条阈值相隔至少 5 dB");
        return String.format(Locale.ROOT,"KSET%s%04X%02X%02X",id,rev,n,f);
    }
    boolean same(Profile p){
        return p!=null && p.kind==kind && id.equals(p.id) && rev==p.rev && near==p.near && far==p.far;
    }
    String draftKey(){return "draft."+id;}
    String draft(int n,int f){return command(near,far)+kind+"/"+n+"/"+f;}
    int[] restore(String value){
        if(value!=null && value.matches("KSET[0-9A-F]{16}[DS]/[0-9]{2}/[0-9]{2,3}")){
            String[] pair=value.split("/");
            int n=Integer.parseInt(pair[1]), f=Integer.parseInt(pair[2]);
            if(valid(n,f) && draft(n,f).equals(value))return new int[]{n,f};
        }
        return null;
    }
    static String band(int n,int f,int rssi){
        if(!valid(n,f) || rssi< -100 || rssi> -30)throw new IllegalArgumentException();
        return rssi>=-n?"达到开锁阈值":rssi<=-f?"达到锁车阈值":"保持原状";
    }
    boolean saved(Profile p,int n,int f){
        return p.kind=='S' && p.id.equals(id) && p.near==n && p.far==f &&
          p.rev==(near==n && far==f && kind=='S'?rev:rev%32767+1);
    }
}
