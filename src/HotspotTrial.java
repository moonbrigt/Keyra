package cn.keyra.community;

import android.app.AlertDialog;
import android.text.InputType;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** An explicit, single-use test on the bound USB board. No stored network profile. */
final class HotspotTrial {
    final MainActivity a;
    final BoardPanel parent;
    final Button run,stop;
    final TextView note;
    volatile boolean running;
    private int revision;

    HotspotTrial(BoardPanel panel,LinearLayout layout){
        parent=panel;a=panel.a;
        a.put(layout,a.text("车机热点测试",19,true),0,24);
        note=a.text("先开启 2.4 GHz 热点。亮屏联网成功后，C3 将在车机停止通信两分钟后再测一次。",16,false);
        note.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        a.put(layout,note,0,8);
        LinearLayout bar=a.row(false);
        run=a.button("设置并测试",this::show);
        stop=a.button("停止测试",()->submit("STOP"));
        bar.setBaselineAligned(false);
        a.put(bar,run,1,0);a.put(bar,stop,1,12);a.put(layout,bar,0,12);
    }
    void refresh(boolean ready){
        a.enable(run,ready && !running);
        a.enable(stop,ready && !running);
    }
    private EditText field(LinearLayout box,String label,boolean secret){
        EditText input=new EditText(a);
        input.setId(View.generateViewId());
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS|
                (secret?InputType.TYPE_TEXT_VARIATION_PASSWORD:InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD));
        input.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING|
                (secret?EditorInfo.IME_ACTION_DONE:EditorInfo.IME_ACTION_NEXT));
        input.setSaveEnabled(false);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        input.setMinHeight(a.dp(52));input.setTextSize(18);input.setTextColor(a.ink);
        input.setPadding(a.dp(12),a.dp(8),a.dp(12),a.dp(8));
        input.setBackground(a.shape(a.fill,10));
        TextView title=a.text(label,16,true);title.setLabelFor(input.getId());
        a.put(box,title,0,12);a.put(box,input,0,6);
        return input;
    }
    void show(){
        if(!parent.available() || running)return;
        LinearLayout box=a.row(true);
        a.put(box,a.text("停车后输入本车热点信息，仅本次使用。测试会短时启用 Wi-Fi，向公共 DNS 查询 example.com，不发送车辆信息。",16,false),0,0);
        EditText name=field(box,"热点名称",false),key=field(box,"热点密码",true);
        AlertDialog dialog=new KeyraDialog(a).setTitle("测试 2.4 GHz 热点").setView(box)
            .setNegativeButton("取消",null).setPositiveButton("开始测试",null).create();
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.setOnDismissListener(d->{name.getText().clear();key.getText().clear();});
        dialog.show();
        Button ok=dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        ok.setFilterTouchesWhenObscured(true);
        ok.setOnClickListener(v->{
            if(!dialog.getWindow().getDecorView().hasWindowFocus() || !parent.available() || running)return;
            String n=name.getText().toString(),s=key.getText().toString();
            if(!valid(n,false)){name.setError("请输入 1 至 32 字节的热点名称");name.requestFocus();return;}
            if(!valid(s,true)){key.setError("请输入 8 至 63 位英文、数字或半角符号");key.requestFocus();return;}
            dialog.dismiss();
            submit("RUN "+hex(n)+" "+hex(s));
        });
        key.setOnEditorActionListener((v,id,event)->id==EditorInfo.IME_ACTION_DONE && ok.performClick());
    }
    static boolean valid(String s,boolean password){
        return password?s.matches("[ -~]{8,63}"):!s.isEmpty() && !s.matches("(?s).*\\p{Cntrl}.*")
                && s.getBytes(StandardCharsets.UTF_8).length<=32;
    }
    private static String hex(String s){
        String digits="0123456789ABCDEF";
        StringBuilder out=new StringBuilder();
        for(byte b:s.getBytes(StandardCharsets.UTF_8))out.append(digits.charAt((b>>4)&15)).append(digits.charAt(b&15));
        return out.toString();
    }
    void submit(String command){
        if(!parent.available() || running)return;
        String board=a.bound();
        int id=++revision;
        parent.seen=null;
        note.setText(command.equals("STOP")?"正在停止测试":"正在检查驻车状态和 C3 版本");
        query(command,board,id,0);
    }
    void query(String command,String board,int id,int count){
        if(id!=revision || !board.equals(a.bound()) || !parent.available() || running)return;
        boolean start=command.startsWith("RUN ");
        running=true;a.refresh();
        a.io.execute(()->{
            String status="ERROR";
            try{
                synchronized(BoardLink.Usb.LOCK){
                    if(BoardUpdate.installing || CarProbeService.pressPending() || !board.equals(a.bound()))throw new IOException();
                    try(BoardLink.Usb usb=parent.open()){
                        String r=Proximity.nonce();
                        if(!board.equals(usb.sample().id) ||
                                !BoardLink.matchesDiagnostics(board,r,usb.exchange("KVER? "+r,480)))
                            status="VERSION";
                        else if(start && (!CarProbeService.active || !RootSensorBridge.parkedForTest(a)))status="PARK";
                        else if(!CarProbeService.pressPending() && board.equals(a.bound()) && !a.isDestroyed()){
                            String head="KNET "+board+" "+r+" ";
                            String reply=usb.exchange(head+command,700);
                            if(reply.startsWith(head))status=reply.substring(head.length());
                        }
                    }
                }
            }catch(Exception ignored){}
            String result=status;
            a.main.post(()->{
                running=false;
                if(a.isDestroyed())return;
                a.refresh();
                if(id!=revision || !board.equals(a.bound()))return;
                note.setText(message(result));
                if(count<25 && result.matches("BASE|WIFI|UDP|TCP|DONE"))
                    a.main.postDelayed(()->query("GET",board,id,count+1),1150);
            });
        });
    }
    private static String fault(String data)throws IOException{
        if(!data.matches("(?:[0-9]|10)[.][0-7][.](?:-[1-9][0-9]{0,4}|[0-9]{1,6})[.](?:-1|[0-9]{1,6})"))throw new IOException();
        String[] f=data.split("[.]");
        int stage=Integer.parseInt(f[0]),kind=Integer.parseInt(f[1]),code=Integer.parseInt(f[2]),heap=Integer.parseInt(f[3]);
        if(kind!=3 && code!=0)throw new IOException();
        String[] steps={"记录基线","整理内存","加载网络模块","创建 Wi-Fi 接口","启用 Wi-Fi","配置重连","发起连接",
                "等待分配地址","UDP 查询","TCP 查询","关闭 Wi-Fi"};
        String[] errors={"未分类异常","内存不足","模块不可用","系统错误","参数错误","类型错误","接口不可用","运行错误"};
        return steps[stage]+"时出现"+errors[kind]+(code==0?"":"（"+code+"）")+(heap<0?"":" · 可用内存 "+heap+" KiB");
    }
    static String message(String result){
        if(result.startsWith("AERR.") || result.startsWith("SERR.")){
            try{return "C3 "+fault(result.substring(5));}catch(IOException invalid){return "热点诊断记录格式异常";}
        }
        switch(result){
            case "IDLE":return "测试已停止，临时热点信息已释放";
            case "VERSION":return "请先更新并核对原板 C3 版本";
            case "PARK":return "请确认 P 挡、零速、五门关闭，钥匙监听已启动";
            case "BASE":return "正在记录蓝牙基线，请等候约 5 秒";
            case "WIFI":return "C3 正在连接热点";
            case "UDP":case "TCP":case "DONE":return "正在测试公网连接并记录蓝牙耗时";
            case "WAIT":return "亮屏联网成功。请在 10 分钟内正常离车，黑屏后等 2 分 40 秒再返回，在「蓝牙感应」的「开关锁记录」查看结果。";
            case "AAP":return "未连上热点，请核对 2.4 GHz、名称和密码";
            case "ANET":return "已连热点，未收到公网 DNS 回应。请核对热点能否上网";
            case "ABUSY":return "车控或蓝牙正在使用，请稍后再测";
            default:return "测试未确认，请检查 C3 版本、监听和开关锁记录";
        }
    }
    static String radio(int[] v,int i)throws IOException{
        if(v[i+1]>v[i] || v[i+5]>1 || v[i+3]>v[i+2])throw new IOException();
        return (v[i]==0?"无手机样本":"有效 "+v[i+1]+"/"+v[i]+"，读取平均 "+v[i+2]/v[i]+" ms，最长 "+v[i+3]+" ms")
                +"，主循环最大间隔 "+v[i+4]+" ms"+(v[i+5]==1?"，连接变化":"");
    }
    static String describe(String code,String data)throws IOException{
        String detail="";
        if(code.matches("[AS]ERR") && data.length()<=180){
            String[] fields=data.split("[.]",-1);
            if(fields.length==20){
                String extra=String.join(".",java.util.Arrays.copyOfRange(fields,16,20));
                detail=fault(extra);
                data=data.substring(0,data.length()-extra.length()-1);
            }
        }
        if(!code.matches("[AS](OK|AP|NET|ERR|LOST|WAKE|EXPIRE|LATE|STOP|BUSY)") ||
                !data.matches("[0-9]{1,6}(?:[.](?:-1|[0-9]{1,6})){3}(?:[.][0-9]{1,6}){12}"))throw new IOException();
        String[] parts=data.split("[.]");int[] v=new int[16];
        for(int i=0;i<v.length;i++)v[i]=Integer.parseInt(parts[i]);
        if(code.endsWith("OK") && (v[1]<0 || Math.max(v[2],v[3])<v[1] || code.startsWith("S") && v[0]<120000))throw new IOException();
        String why;
        switch(code.substring(1)){
            case "OK":why="收到公网 DNS 回复";break;
            case "AP":why="未连上热点或未分配地址";break;
            case "NET":why="公网 DNS 未回应";break;
            case "LOST":why="热点断开";break;
            case "WAKE":why="车机已恢复通信";break;
            case "EXPIRE":why="等待休眠超时";break;
            case "LATE":why="已超过测试时间";break;
            case "STOP":why="保护条件变化";break;
            case "BUSY":why="优先处理车控或蓝牙";break;
            default:why=detail.isEmpty()?"Wi-Fi 或网络测试异常":detail;
        }
        return (v[0]>0?"车机通信中断 "+v[0]+" ms · ":"")+why+(v[1]<0?"":" · 获取地址 "+v[1]+" ms")
                +(v[2]<0?"":" · UDP "+v[2]+" ms")+(v[3]<0?"":" · TCP "+v[3]+" ms")
                +" · 联网前 "+radio(v,4)+" · 联网时 "+radio(v,10);
    }
}
