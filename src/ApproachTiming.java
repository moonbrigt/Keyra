package cn.keyra.community;

/** Monotonic timestamps of the first observed phase transitions. A missed
 * phase stays unknown. No extra USB traffic, phone samples or wall clock. */
final class ApproachTiming {
    static volatile String latest="";
    private final long start;
    private long connecting=-1,proximity=-1,verify=-1,unlocking=-1,receipt=-1;
    private String outcome="未确认";
    ApproachTiming(long at){start=at;}
    void sample(String state,long at){
        if(at<start)return;
        switch(state){
            case "CONNECTING":if(connecting<0)connecting=at;break;
            case "PROXIMITY":if(proximity<0)proximity=at;break;
            case "VERIFY":if(verify<0)verify=at;break;
            case "UNLOCKING":if(unlocking<0)unlocking=at;break;
            case "VERIFY_UNLOCK":if(receipt<0)receipt=at;break;
        }
    }
    void outcome(String state){
        outcome="UNLOCKED".equals(state)?"已解锁":"SKIPPED".equals(state)?"已跳过":"未确认";
    }
    private static String span(long from,long to){
        return from<0 || to<from?"—":Long.toString(to-from);
    }
    String summary(long end){
        String stages="车况 "+span(start,connecting<0?end:connecting);
        if(connecting>=0){
            stages+=" · 连接认证 "+span(connecting,proximity)+" · 信号复核 "+span(proximity,verify);
            if(verify>=0)stages+="\n发送前复查 "+span(verify,unlocking)+" · 车辆回执 "+span(unlocking,receipt)
                    +" · 回读 "+span(receipt,end);
        }
        return "上次靠近 · "+outcome+" · 判定后 "+span(start,end)+" 毫秒\n"+stages+"（毫秒）";
    }
}
