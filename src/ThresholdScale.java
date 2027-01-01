package cn.keyra.community;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

/** A gesture previews a single threshold. Only release commits the local draft. */
final class ThresholdScale extends View {
    private final MainActivity a;
    private final Paint pen=new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int slop;
    private Profile board;
    private boolean dragging,entry;
    private float startX,startY,offset;
    private int n,f;

    ThresholdScale(MainActivity host){
        super(host);a=host;
        slop=ViewConfiguration.get(host).getScaledTouchSlop();
        // The four named buttons are the keyboard and accessibility equivalents.
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        pen.setTextSize(13*getResources().getDisplayMetrics().scaledDensity);
        pen.setStrokeCap(Paint.Cap.ROUND);
    }
    int trackHeight(){return a.dp(53)+(int)Math.ceil(pen.getFontSpacing());}
    private float width(){return getWidth()-2*a.dp(12);}
    float position(int value){return a.dp(12)+width()*(Profile.FAR_MAX-value)/(Profile.FAR_MAX-Profile.NEAR_MIN);}
    private boolean valid(){return board!=null && board==a.current && !a.busy && isShown();}
    void sync(){
        setEnabled(a.current!=null && !a.busy);
        if(board!=null && !valid())finish(false);
        if(dragging)preview();
        invalidate();
    }
    private void preview(){
        a.nearText.setText("−"+n+" dBm");a.farText.setText("−"+f+" dBm");
        a.summary.setText("间隔 "+(f-n)+" dB · 松手后保留草稿，写入后生效");
        invalidate();
    }
    private void finish(boolean commit){
        boolean changed=commit && valid() && dragging && (n!=a.near || f!=a.far);
        boolean restore=dragging && board==a.current && !a.busy;
        board=null;dragging=false;
        if(getParent()!=null)getParent().requestDisallowInterceptTouchEvent(false);
        if(changed)a.edit(n,f);
        else if(restore)a.refresh();
        invalidate();
    }
    private void move(float x){
        int value=Profile.FAR_MAX-Math.round((x-offset-a.dp(12))*(Profile.FAR_MAX-Profile.NEAR_MIN)/width());
        if(entry)n=Math.max(Profile.NEAR_MIN,Math.min(Math.min(Profile.NEAR_MAX,f-Profile.GAP),value));
        else f=Math.min(Profile.FAR_MAX,Math.max(Math.max(Profile.FAR_MIN,n+Profile.GAP),value));
        preview();
    }
    @Override public boolean onTouchEvent(MotionEvent event){
        float x=event.getX(),y=event.getY();
        int action=event.getActionMasked();
        if(action==MotionEvent.ACTION_DOWN){
            if(!isEnabled() || a.busy || a.current==null || width()<=0 || y>a.dp(50))return false;
            n=a.near;f=a.far;
            entry=x>=(position(n)+position(f))*.5f;
            offset=x-position(entry?n:f);
            if(Math.abs(offset)>a.dp(26))return false;
            startX=x;startY=y;board=a.current;
            getParent().requestDisallowInterceptTouchEvent(true);
            return true;
        }
        if(!valid() || action==MotionEvent.ACTION_CANCEL || event.getPointerCount()!=1){finish(false);return true;}
        if(action==MotionEvent.ACTION_MOVE || action==MotionEvent.ACTION_UP){
            float dx=Math.abs(x-startX),dy=Math.abs(y-startY);
            if(!dragging && dy>slop && dy>dx){finish(false);return true;}
            if(dx>=slop)dragging=true;
            if(dragging)move(x);
            if(action==MotionEvent.ACTION_UP)finish(true);
        }
        return true;
    }
    @Override protected void onDraw(Canvas g){
        float y=a.dp(25),left=position(dragging?f:a.far),right=position(dragging?n:a.near);
        pen.setStrokeWidth(a.dp(6));pen.setColor(a.fill);
        g.drawLine(position(Profile.FAR_MAX),y,position(Profile.NEAR_MIN),y,pen);
        pen.setColor(a.blue);g.drawLine(left,y,right,y,pen);
        pen.setColor(a.dark?0xff69b8ff:a.blue);
        if(dragging){
            pen.setAlpha(52);g.drawCircle(entry?right:left,y,a.dp(21),pen);pen.setAlpha(255);
        }
        float r=Math.min(a.dp(9),(right-left)*.44f);
        g.drawCircle(left,y,r,pen);g.drawCircle(right,y,r,pen);
        pen.setColor(a.quiet);float base=getHeight()-pen.descent()-a.dp(3);
        pen.setTextAlign(Paint.Align.LEFT);g.drawText("弱   −100",0,base,pen);
        pen.setTextAlign(Paint.Align.RIGHT);g.drawText("−30   强",getWidth(),base,pen);
    }
}
