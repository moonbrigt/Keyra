package cn.keyra.community;

/** One USB worker records elapsed times only. No frame contents, identifiers,
 * wall time, or additional reads. Publish the finished instance on the UI thread. */
final class PressTiming {
    private final long down,up,handler;
    private long usb=-1,first=-1,firstEnd=-1,connecting=-1,signal=-1,verify=-1;
    private long second=-1,secondEnd=-1,sent=-1,receipt=-1,end=-1;
    private String action="微动";
    private final int[] radio={-1,-1,-1,-1,-1,-1,-1};
    // Timed progress replaces a normal poll. Never use durations to choose an action.
    String decode(String id,String reply)throws java.io.IOException{
        String prefix="KTS2 "+id+" ";
        if(reply==null || !reply.startsWith(prefix))throw new java.io.IOException("微动计时回执不匹配");
        String[] fields=reply.substring(prefix.length()).split(" ",-1);
        if(fields.length!=2 || !fields[0].matches("[A-Z_]{3,28}") || !fields[1].matches("-|(?:[0-9A-F]{4}){1,7}"))
            throw new java.io.IOException("微动计时回执格式有误");
        for(int i=0;i<fields[1].length()/4;i++)radio[i]=Integer.parseInt(fields[1].substring(4*i,4*i+4),16);
        return "KHA2 "+id+" "+fields[0];
    }
    private String duration(int i){return radio[i]<0?"—":radio[i]+" 毫秒";}
    PressTiming(long down,long up){this(down,up,up);}
    PressTiming(long down,long up,long handler){this.down=down;this.up=up;this.handler=handler;}
    void acquired(long now){usb=now;}
    void read(long begin,long done){
        if(first<0){first=begin;firstEnd=done;}
        else if(verify>=0 && sent<0 && second<0){second=begin;secondEnd=done;}
    }
    void phase(String step,long now){
        switch(step){
            case "CONNECTING":if(connecting<0)connecting=now;break;
            case "PROXIMITY":if(signal<0)signal=now;break;
            case "VERIFY":if(verify<0)verify=now;break;
            case "LOCKING":case "UNLOCKING":
                if(sent<0){sent=now;action="LOCKING".equals(step)?"锁车":"解锁";}
                break;
            case "VERIFY_LOCK":case "VERIFY_UNLOCK":
                if(sent>=0 && receipt<0)receipt=now;
                break;
        }
    }
    void finish(long now){if(end<0)end=now;}
    private static String elapsed(long from,long to){
        return from<0 || to<from?"—":(to-from)+" 毫秒";
    }
    String connectionNote(String initial){
        String start="PREPARED".equals(initial)?"已就绪":"PREPARING".equals(initial)?"认证中":"未就绪";
        return " · 按压后首次查询"+start+(signal<0 || connecting<0?"":"，"+("PREPARED".equals(initial)?"已就绪连接复查 ":"连接阶段等待 ")+elapsed(connecting,signal));
    }
    String logNote(String initial){
        return " · 本次按下采集至结束 "+elapsed(down,end)
                +" · 至下发 "+elapsed(down,sent)+" · 至门锁回执 "+elapsed(down,receipt)
                +" · 松开后传递 "+elapsed(up,handler)+connectionNote(initial);
    }
    String title(){
        return sent<0?"上次微动 · 查看耗时":"上次"+action+" · 按下至下发 "+elapsed(down,sent)+" · 详情";
    }
    String[][] summaryRows(){
        return new String[][]{{"按下至下发",elapsed(down,sent)},{"按下至车辆回执",elapsed(down,receipt)},
                {"按下至本轮结束",elapsed(down,end)}};
    }
    String[][] stageRows(){
        return new String[][]{{"按住把手",elapsed(down,up)},{"松开后传递",elapsed(up,handler)},{"任务及 USB 排队",elapsed(handler,usb)},
                {"USB 准备及握手",elapsed(usb,first)},{"首次读取车况",elapsed(first,firstEnd)},
                {"提交连接请求",elapsed(firstEnd,connecting)},{"搜索、连接和认证",elapsed(connecting,signal)},
                {"手机新信号",elapsed(signal,verify)},{"发送前读取车况",elapsed(second,secondEnd)},
                {"提交门锁指令",elapsed(secondEnd,sent)},{"等待车辆回执",elapsed(sent,receipt)},
                {"回读及后续处理",elapsed(receipt,end)}};
    }
    String[][] radioRows(){
        if(radio[0]<0)return new String[0][];
        return new String[][]{{"搜索车辆",duration(0)},{"建立蓝牙连接",duration(1)},{"发现服务并订阅",duration(2)},
                {"唤醒后等待",duration(3)},{"交换随机数",duration(4)},{"认证前等待",duration(5)},{"认证往返",duration(6)}};
    }
    private static void line(StringBuilder text,String[] row,boolean sub){
        if(text.length()!=0)text.append('\n');
        if(sub)text.append('　');
        text.append(row[0]).append("   ").append(row[1]);
    }
    String totals(){
        StringBuilder text=new StringBuilder();
        for(String[] row:summaryRows())line(text,row,false);
        return text.toString();
    }
    String stages(){
        StringBuilder text=new StringBuilder();
        for(String[] row:stageRows()){
            line(text,row,false);
            if(row[0].equals("搜索、连接和认证"))for(String[] detail:radioRows())line(text,detail,true);
        }
        return text.toString();
    }
}
