package cn.keyra.community;

import android.graphics.*;
import android.view.View;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.view.GestureDetector;
import android.view.KeyEvent;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.text.SimpleDateFormat;
import android.os.SystemClock;

/** Same time and dBm axes as the phone. Only real samples form bars and lines. */
final class SignalChart extends View {
    private final MainActivity a;
    private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
    static final int DEFAULT=120, MIN=15, MAX=SignalHistory.CAPACITY;
    private int[] data=new int[DEFAULT],events=new int[DEFAULT];
    private long revision=-1;
    private List<ActionLog.Entry> rows;
    final SimpleDateFormat clock=new SimpleDateFormat("HH:mm:ss",Locale.CHINA);
    private final GestureDetector gestures;
    private final int slop;
    private float downX,downY,pinchDistance;
    private long panEnd,anchor;
    private int pinchSpan;
    private boolean panning,multi;
    private long fixedEnd;
    private long end(long now){
        if(fixedEnd==0)return now;
        return Math.min(now,Math.max(now-(MAX-data.length)*1000L,fixedEnd));
    }
    private float fraction(float x){return Math.min(1f,Math.max(0f,(x-left)/Math.max(1,right-left)));}
    int span(){return data.length;}
    boolean live(){return fixedEnd==0;}
    long viewEnd(){return end(SystemClock.elapsedRealtime());}
    void range(int seconds,long requested){
        int n=Math.max(MIN,Math.min(seconds,MAX));
        if(n!=data.length){data=new int[n];events=new int[n];}
        long now=SystemClock.elapsedRealtime();
        fixedEnd=requested>=now-250 || n==MAX?0:Math.max(Math.max(1,now-(MAX-n)*1000L),requested);
        invalidate();
    }
    void reset(){range(DEFAULT,Long.MAX_VALUE);}
    private float distance(MotionEvent e){
        return Math.max(1,(float)Math.hypot(e.getX(1)-e.getX(0),e.getY(1)-e.getY(0)));
    }
    private void capture(boolean on){
        if(getParent()!=null)getParent().requestDisallowInterceptTouchEvent(on);
    }
    @Override public boolean performClick(){super.performClick();return true;}
    @Override public boolean onTouchEvent(MotionEvent e){
        gestures.onTouchEvent(e);
        switch(e.getActionMasked()){
            case MotionEvent.ACTION_DOWN:
                panning=multi=false;downX=e.getX();downY=e.getY();panEnd=viewEnd();return true;
            case MotionEvent.ACTION_POINTER_DOWN:
                if(e.getPointerCount()==2){
                    capture(true);multi=true;pinchSpan=span();pinchDistance=distance(e);
                    anchor=viewEnd()-Math.round((1-fraction((e.getX(0)+e.getX(1))/2))*pinchSpan*1000);
                }
                return true;
            case MotionEvent.ACTION_MOVE:
                if(multi){
                    if(e.getPointerCount()==2 && pinchDistance>0){
                        int n=Math.max(MIN,Math.min(MAX,Math.round(pinchSpan*pinchDistance/distance(e))));
                        range(n,anchor+Math.round((1-fraction((e.getX(0)+e.getX(1))/2))*n*1000));
                    }
                }else{
                    float dx=e.getX()-downX;
                    if(!panning && Math.abs(dx)>slop && Math.abs(dx)>Math.abs(e.getY()-downY)){
                        capture(true);panning=true;
                    }
                    if(panning)range(span(),panEnd-Math.round(dx*span()*1000/Math.max(1,right-left)));
                }
                return true;
            case MotionEvent.ACTION_POINTER_UP:pinchDistance=0;return true;
            case MotionEvent.ACTION_UP:
                if(!multi && !panning)performClick();
                capture(false);return true;
            case MotionEvent.ACTION_CANCEL:capture(false);return true;
            default:return true;
        }
    }
    @Override public boolean onKeyDown(int key,KeyEvent e){
        switch(key){
            case KeyEvent.KEYCODE_DPAD_LEFT:range(span(),viewEnd()-span()*250L);return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:range(span(),viewEnd()+span()*250L);return true;
            case KeyEvent.KEYCODE_PLUS:case KeyEvent.KEYCODE_EQUALS:range(span()/2,viewEnd());return true;
            case KeyEvent.KEYCODE_MINUS:range(span()*2,viewEnd());return true;
            case KeyEvent.KEYCODE_MOVE_HOME:reset();return true;
            default:return super.onKeyDown(key,e);
        }
    }
    private final DashPathEffect dash;
    private float top,bottom,left,right;
    SignalChart(MainActivity a){
        super(a);this.a=a;
        slop=ViewConfiguration.get(a).getScaledTouchSlop();
        gestures=new GestureDetector(a,new GestureDetector.SimpleOnGestureListener(){
            @Override public boolean onDown(MotionEvent e){return true;}
            @Override public boolean onDoubleTap(MotionEvent e){reset();return true;}
        });
        gestures.setIsLongpressEnabled(false);
        dash=new DashPathEffect(new float[]{a.dp(5),a.dp(4)},0);
        setFocusable(true);
        paint.setTextSize(12*getResources().getDisplayMetrics().scaledDensity);
        setMinimumHeight(a.dp(162)+(int)(5.6f*paint.getTextSize()));
    }
    private float y(int db){return bottom-(100+db)*(bottom-top)/100f;}
    private void reference(Canvas c,int db,int color,boolean dotted){
        paint.setColor(color);paint.setStrokeWidth(a.dp(1)+0.5f);
        paint.setPathEffect(dotted?dash:null);
        c.drawLine(left,y(db),right,y(db),paint);paint.setPathEffect(null);
    }
    private void lane(Canvas c,float base,int kind,int color,String label,float step){
        paint.setTextAlign(Paint.Align.RIGHT);paint.setColor(color);
        c.drawText(label,left-a.dp(6),base+paint.getTextSize()*.34f,paint);
        paint.setColor(a.fill);paint.setStrokeWidth(a.dp(1));c.drawLine(left,base,right,base,paint);
        paint.setColor(color);
        float r=Math.max(a.dp(4),Math.min(a.dp(6),step*.44f));
        int shift=kind==Micro.UNLOCK?0:4;
        for(int i=0;i<events.length;i++){
            int flags=(events[i]>>shift)&15;
            if(flags==0)continue;
            float x=Math.max(left+r,Math.min(right-r,left+(i+.5f)*step));
            paint.setColor(color);paint.setStrokeWidth(Math.max(2,a.dp(2)));
            if((flags&1)!=0){
                paint.setStyle(Paint.Style.FILL);
                if(kind==Micro.UNLOCK)c.drawCircle(x,base,r,paint);
                else c.drawRoundRect(x-r,base-r,x+r,base+r,a.dp(1),a.dp(1),paint);
            }
            if((flags&2)!=0){
                paint.setColor(a.dark?0xffff9292:0xffad2020);
                c.drawLine(x-r,base-r,x+r,base+r,paint);c.drawLine(x-r,base+r,x+r,base-r,paint);
            }
            if((flags&4)!=0){
                paint.setStyle(Paint.Style.STROKE);
                c.drawCircle(x,base,r,paint);paint.setStyle(Paint.Style.FILL);
            }
            if((flags&8)!=0)c.drawLine(x-r,base,x+r,base,paint);
        }
    }
    static int mark(int direction,int result){
        if(direction!=Micro.UNLOCK && direction!=Micro.LOCK)return 0;
        int bit=result==ActionLog.OK?1:result==ActionLog.DENIED?2:result==ActionLog.SKIP?8:4;
        return bit<<(direction==Micro.LOCK?4:0);
    }
    int marker(int second){return events[second];}
    private void markers(long now,long until){
        long rev=ActionLog.revision();
        if(revision!=rev){rows=ActionLog.recent(a.prefs);revision=rev;}
        // In-memory marks include legacy samples. The journal also survives reconnections.
        for(int i=0;i<events.length;i++)
            events[i]=rows.isEmpty()?((events[i]&1)|((events[i]&2)<<3)):0;
        long offset=System.currentTimeMillis()-now;
        boolean failures=ActionHistory.BLUETOOTH.showFailures(a.prefs);
        for(ActionLog.Entry row:rows){
            if(!ActionHistory.BLUETOOTH.visible(row,failures))continue;
            long index=events.length-1-(until/1000-Math.floorDiv(row.when-offset,1000L));
            if(index>=0 && index<events.length)events[(int)index]|=mark(row.direction,row.result);
        }
    }
    private void threshold(Canvas c,String text,int color,float y,float labelY){
        paint.setColor(color);paint.setStrokeWidth(a.dp(1));
        c.drawLine(right,y,right+a.dp(6),labelY,paint);
        paint.setTextAlign(Paint.Align.LEFT);
        c.drawText(text,right+a.dp(9),labelY+paint.getTextSize()*.34f,paint);
    }
    @Override protected void onDraw(Canvas c){
        super.onDraw(c);
        int line=a.dark?0xff82c3ff:a.blue;
        int nearColor=a.dark?0xff57dfbe:0xff006e59;
        int farColor=a.dark?0xffffb66d:0xffa14a00;
        Profile p=a.current;
        float size=paint.getTextSize();
        paint.setStrokeCap(Paint.Cap.BUTT);
        left=Math.max(paint.measureText("−100"),paint.measureText("解锁"))+a.dp(8);
        float margin=Math.max(paint.measureText("解锁"),paint.measureText("锁车"))+a.dp(12);
        boolean direct=getWidth()-left-margin>=Math.max(a.dp(100),6*size);
        right=getWidth()-(direct?margin:a.dp(7));
        top=size*4.1f;bottom=getHeight()-size*1.9f;
        if(right-left<a.dp(60) || bottom<=top)return;
        long now=SystemClock.elapsedRealtime();
        long until=end(now);
        synchronized(SignalHistory.live){
            SignalHistory.live.copy(until,data);
            SignalHistory.live.markers(until,events);
        }
        paint.setTextAlign(Paint.Align.RIGHT);
        for(int db=0;db>=-100;db-=25){
            reference(c,db,a.fill,false);
            paint.setColor(a.quiet);c.drawText(db==0?"0":"−"+(-db),left-a.dp(6),y(db)+size*.34f,paint);
        }
        float label=bottom+size*1.45f;
        long wall=System.currentTimeMillis()-(now-until);
        if(right-left>paint.measureText("00:00:00  00:00:00")){
            paint.setTextAlign(Paint.Align.LEFT);c.drawText(clock.format(new Date(wall-span()*1000L)),left,label,paint);
            paint.setTextAlign(Paint.Align.RIGHT);c.drawText(live()?"现在":clock.format(new Date(wall)),right,label,paint);
        }
        if(right-left>17*size){
            paint.setTextAlign(Paint.Align.CENTER);c.drawText(span()+" 秒"+(live()?"":" · 历史"),(left+right)/2,label,paint);
        }
        if(a.bound().isEmpty())return;
        markers(now,until);
        float step=(right-left)/span();
        lane(c,size*.8f,Micro.UNLOCK,nearColor,"解锁",step);
        lane(c,size*2.35f,Micro.LOCK,farColor,"锁车",step);
        if(p==null || !p.id.equals(a.bound()))return;
        paint.setColor(line);paint.setAlpha(a.dark?78:58);
        for(int i=0;i<span();i++)if(data[i]!=0)
            c.drawRect(left+(i+.1f)*step,y(data[i]),left+(i+.9f)*step,bottom,paint);
        reference(c,-p.near,nearColor,false);reference(c,-p.far,farColor,true);
        if(direct){
            float lockY=y(-p.far),unlockY=y(-p.near);
            float gap=size*1.32f;
            if(lockY-unlockY<gap){
                lockY=Math.min(bottom,(lockY+unlockY+gap)*.5f);
                unlockY=lockY-gap;
            }
            threshold(c,"解锁",nearColor,y(-p.near),unlockY);
            threshold(c,"锁车",farColor,y(-p.far),lockY);
        }
        paint.setColor(line);paint.setStrokeWidth(a.dp(2));paint.setStrokeCap(Paint.Cap.ROUND);
        boolean empty=true;
        for(int i=0;i<span();i++){
            if(data[i]==0)continue;
            empty=false;
            float x=left+(i+.5f)*step;
            if(i>0 && data[i-1]!=0)c.drawLine(x-step,y(data[i-1]),x,y(data[i]),paint);
            else c.drawCircle(x,y(data[i]),a.dp(2),paint);
        }
        if(empty){
            paint.setColor(a.quiet);paint.setTextAlign(Paint.Align.CENTER);
            if(paint.measureText("等待手机新信号")<right-left)c.drawText(live()?"等待手机新信号":"此时段没有信号",(left+right)/2,y(-19),paint);
        }
    }
}
