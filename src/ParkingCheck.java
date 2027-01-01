package cn.keyra.community;

import java.io.IOException;

/** A single maintenance sample. Only the exact all-clear value permits flashing. */
final class ParkingCheck {
    static final int START_MS=5000, FRESH_MS=500;
    static final String QUERY="PCHK";
    static final String READY="PPZCCCCC";
    private static final String[] DOORS={"左前门","左后门","右前门","右后门","后备厢"};
    private ParkingCheck(){}

    static final class Failure extends IOException {
        Failure(String reason){super(reason);}
    }
    // Two independent P readings, speed and five physical doors. X = unknown, D = denied.
    static boolean valid(String value){
        return value!=null && value.length()==8 && value.matches("[PNXD]{2}[ZMXD][COXD]{5}");
    }
    static char speed(double value){
        if(value==0)return 'Z';
        return value>0 && Double.isFinite(value)?'M':'X';
    }
    static void require(String value,long elapsed)throws Failure{
        if(elapsed<0 || elapsed>FRESH_MS)
            throw new Failure("车况读取超时（限 "+FRESH_MS+" 毫秒），请保持驻车后重试");
        if(READY.equals(value))return;
        if(!valid(value))throw new Failure("驻车数据不完整，请重新检查");
        StringBuilder issues=new StringBuilder();
        for(int i=0;i<2;i++){
            String name=i==0?"挡位模式":"当前挡位";
            char signal=value.charAt(i);
            if(signal=='N')add(issues,name+"未确认 P 挡");
            else if(signal!='P')add(issues,unreadable(name,signal));
        }
        char speed=value.charAt(2);
        if(speed!='Z')add(issues,speed=='M'?"车速不为零":unreadable("车速",speed));
        for(char state:new char[]{'O','X','D'}){
            StringBuilder names=new StringBuilder();int count=0;
            for(int i=0;i<DOORS.length;i++)if(value.charAt(3+i)==state){
                if(names.length()!=0)names.append("、");
                names.append(DOORS[i]);count++;
            }
            if(names.length()!=0){
                String which=count==DOORS.length?"五门":names.toString();
                add(issues,state=='O'?which+"未关":unreadable(which+"状态",state));
            }
        }
        throw new Failure(issues.toString());
    }
    private static String unreadable(String name,char signal){
        return signal=='D'?name+"读取权限被拒绝":"未读到"+name;
    }
    private static void add(StringBuilder list,String issue){
        if(list.length()!=0)list.append("，");
        list.append(issue);
    }
}
