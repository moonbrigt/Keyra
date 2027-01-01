package cn.keyra.community;

import android.hardware.usb.UsbManager;
import android.os.SystemClock;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.IOException;
import static cn.keyra.community.CarSession.Action;

/** User-initiated connection check. Background polling is read-only and bounded. */
final class CarPanel {
    final MainActivity a;
    final LinearLayout body;
    final TextView status,detail;
    final Button connect,check,disconnect;
    final Runnable poll=()->request(Action.STATUS,true);
    volatile int generation;
    boolean active,reading,manualPoll;
    private String scanBoard;
    private boolean secondScan;
    long deadline;
    CarSession last;
    String message="",sample="";
    CarPanel(MainActivity a,LinearLayout card){
        this.a=a;
        body=a.row(true);a.put(card,body,0,16);
        View rule=new View(a);a.appearance.divider(rule);
        body.addView(rule,new LinearLayout.LayoutParams(-1,a.dp(1)));
        a.put(body,a.text("车辆连接",19,true),0,14);
        status=a.text("",16,false);status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        detail=a.text("",14,false);
        a.put(body,status,0,6);a.put(body,detail,0,4);
        connect=a.button("连接车辆",()->request(Action.CONNECT,false));
        check=a.button("刷新状态",()->request(Action.STATUS,false));
        disconnect=a.button("断开车辆",()->request(Action.DISCONNECT,false));
        a.style(connect,true);
        boolean stack=a.narrow || (a.wide && a.getResources().getConfiguration().screenWidthDp<1080);
        LinearLayout actions=a.row(false);
        if(stack)a.put(body,connect,0,12);else a.put(actions,connect,1,0);
        a.put(actions,check,1,stack?0:6);a.put(actions,disconnect,1,6);a.put(body,actions,0,stack?6:12);
    }
    boolean matched(){
        return a.current!=null && a.current.id.equals(a.bound()) && !a.air && !a.powerTab && !a.handleTab && !a.signalTab && !a.setupTab;
    }
    void clear(){
        ++generation;a.main.removeCallbacks(poll);
        if(active)a.busy=false;
        active=reading=manualPoll=secondScan=false;last=null;message=sample="";scanBoard=null;
    }
    void refresh(){
        boolean visible=!a.air && !a.handleTab && !a.signalTab && !a.powerTab && !a.setupTab;
        body.setVisibility(visible?View.VISIBLE:View.GONE);
        boolean bound=matched();
        if(!bound && (active || last!=null || !message.isEmpty()))clear();
        if(!visible)return;
        String hint=a.current==null?"C3 上电后等待手机回连，微动按需连车。":
                !bound?"请先绑定当前 C3。":"手动连接未搜到时会再搜一次。测试后请断开车辆。";
        String view=message.isEmpty()?hint:message;
        if(!status.getText().toString().equals(view))status.setText(view);
        detail.setText(last==null?"驻车时使用。连接检查不会开锁、锁车或下电。":last.details()+sample);
        boolean free=bound && !a.busy && !reading;
        a.enable(check,free);
        a.enable(connect,free && (last==null || last.connectable()));
        a.enable(disconnect,free && last!=null && last.ready());
    }
    void request(Action action,boolean follow){
        if(a.busy || reading || !matched() || a.car!=this || a.isFinishing() || a.isDestroyed())return;
        if(follow && SystemClock.elapsedRealtime()>=deadline){
            manualPoll=false;last=null;scanBoard=null;message="等待超时，连接结果未知，请刷新状态";refresh();return;
        }
        if(!follow){
            a.autoReader.invalidate();clear();active=a.busy=true;
            message=action==Action.CONNECT?"正在核对 C3 和车辆钥匙…":
                action==Action.DISCONNECT?"正在检查车辆连接…":"正在查询车辆状态…";
            deadline=SystemClock.elapsedRealtime()+60000;
        }
        reading=true;
        int ticket=generation;
        String board=a.bound();
        String retryBoard=follow?scanBoard:null;
        if(follow)refresh();else a.refresh();
        a.io.execute(()->{
            try{
                final CarSession result;
                synchronized(BoardLink.Usb.LOCK){
                    if(generation!=ticket)return;
                    UsbManager manager=a.getSystemService(UsbManager.class);
                    try(BoardLink.Usb usb=new BoardLink.Usb(manager,BoardLink.find(manager))){
                        CarSession.Port port=line->{
                            if(ticket!=generation || !board.equals(a.bound()))throw new IOException("请重新确认绑定");
                            return usb.exchange(line);
                        };
                        if(retryBoard!=null && action==Action.STATUS){
                            result=CarSession.followScan(port,board,retryBoard,()->ticket==generation &&
                                    SystemClock.elapsedRealtime()<deadline && !CarProbeService.boardInUse());
                        }else result=CarSession.request(port,board,action);
                    }
                }
                a.main.post(()->{
                    if(ticket!=generation || a.car!=this)return;
                    if(action==Action.CONNECT && result.startedScan)scanBoard=result.board;
                    else if(result.startedScan){scanBoard=null;secondScan=true;}
                    else if(!"SCANNING".equals(result.state))scanBoard=null;
                    complete(ticket,result,null);
                });
            }catch(Exception error){
                String reason=error instanceof IOException?error.getMessage():"无法读取车辆状态，请检查 USB 权限";
                a.main.post(()->complete(ticket,null,reason));
            }
        });
    }
    void complete(int ticket,CarSession result,String error){
        if(ticket!=generation || a.isDestroyed() || a.car!=this)return;
        if(active)a.busy=false;
        active=reading=false;
        if(!matched()){clear();a.refresh();return;}
        last=result;
        message=result!=null?result.description():error;
        if(result==null)scanBoard=null;
        else if("SCANNING".equals(result.state) && secondScan)message="第一次未找到，C3 正在第二次搜索车辆…";
        sample=result==null || result.pending()?"":"  ·  "+android.text.format.DateFormat.format("HH:mm:ss",System.currentTimeMillis())+" 读取";
        manualPoll=result!=null && result.pending();
        if(manualPoll)a.main.postDelayed(poll,1000);
        a.refresh();
    }
}
