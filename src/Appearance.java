package cn.keyra.community;

import android.app.AlertDialog;
import android.content.res.Configuration;
import android.graphics.*;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.Window;
import android.widget.Button;
import android.widget.Switch;
import android.widget.TextView;
import java.util.Map;
import java.util.WeakHashMap;

/** Repaint in place so a night-mode change never restarts pairing or a pending read. */
final class Appearance {
    static final int SYSTEM=0,LIGHT=1,DARK=2;
    static final String KEY="appearance-mode-v1";
    private static final String[] LABELS={"跟随系统","浅色","深色"};
    enum Role {TITLE,BODY,PRIMARY,BUTTON,TAB,CARD,BAR,DIVIDER,SWITCH}
    private final MainActivity a;
    private final WeakHashMap<View,Role> roles=new WeakHashMap<>();
    private boolean systemDark;
    private int mode;
    Button picker;
    java.lang.ref.WeakReference<KeyraDialog> modal=new java.lang.ref.WeakReference<>(null);

    Appearance(MainActivity a){this.a=a;}
    void bind(View v,Role role){roles.put(v,role);}
    void divider(View v){bind(v,Role.DIVIDER);v.setBackgroundColor(a.fill);}
    void bar(View v){bind(v,Role.BAR);v.setBackground(a.shape(a.fill,16));}

    void begin(Configuration config){
        roles.clear();
        picker=null;
        mode=a.prefs.getInt(KEY,SYSTEM);
        if(mode<LIGHT || mode>DARK)mode=SYSTEM;
        systemDark=night(config);
        palette();
    }
    private static boolean night(Configuration c){
        return (c.uiMode & Configuration.UI_MODE_NIGHT_MASK)==Configuration.UI_MODE_NIGHT_YES;
    }
    private boolean dark(){return mode==SYSTEM?systemDark:mode==DARK;}
    private void palette(){
        a.dark=dark();
        a.ink=a.dark?0xfff5f5f7:0xff1d1d1f;
        a.quiet=a.dark?0xffc1c2c8:0xff555860;
        a.canvas=a.dark?0xff101012:0xfff3f4f7;
        a.panel=a.dark?0xff202125:Color.WHITE;
        a.fill=a.dark?0xff34363b:0xffeceef3;
        a.blue=0xff0066cc;
        Window w=a.getWindow();
        w.setStatusBarColor(a.canvas);w.setNavigationBarColor(a.canvas);
        int light=View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR|View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        View decor=w.getDecorView();
        int flags=decor.getSystemUiVisibility();
        decor.setSystemUiVisibility(a.dark?flags&~light:flags|light);
    }
    void systemChanged(Configuration config){
        systemDark=night(config);
        if(mode==SYSTEM && a.dark!=systemDark)repaint();
    }
    void choose(int which){
        if(which<0 || which>=LABELS.length || mode==which)return;
        mode=which;
        a.prefs.edit().putInt(KEY,mode).apply();
        if(a.dark!=dark())repaint();else label();
    }
    Button control(){
        picker=a.button("",()->new KeyraDialog(a).setTitle("外观主题")
                .setSingleChoiceItems(LABELS,mode,(dialog,which)->{
                    dialog.dismiss();
                    if(!a.isFinishing() && !a.isDestroyed())choose(which);
                }).setNegativeButton("取消",null).show());
        picker.setTextSize(15);picker.setMinHeight(a.dp(48));picker.setMinimumHeight(a.dp(48));
        picker.setPadding(a.dp(12),a.dp(6),a.dp(12),a.dp(6));
        picker.setCompoundDrawablePadding(a.dp(7));
        picker.setStateListAnimator(null);
        picker.setElevation(0);
        label();
        return picker;
    }
    private void label(){
        if(picker==null)return;
        Configuration c=a.getResources().getConfiguration();
        boolean small=c.screenWidthDp<380 || c.fontScale>1.15f;
        String name=LABELS[mode];
        picker.setText(small && mode==SYSTEM?"自动":name);
        picker.setContentDescription("外观主题，"+name+(mode==SYSTEM?(a.dark?"，当前深色":"，当前浅色"):""));
        picker.setCompoundDrawablesWithIntrinsicBounds(new Symbol(a.dp(19),a.ink,mode),null,null,null);
    }
    private void repaint(){
        palette();
        a.scroll.setBackgroundColor(a.canvas);
        for(Map.Entry<View,Role> entry:roles.entrySet()){
            View v=entry.getKey();
            if(v==null)continue;
            switch(entry.getValue()){
                case TITLE:((TextView)v).setTextColor(a.ink);break;
                case BODY:((TextView)v).setTextColor(a.quiet);break;
                case PRIMARY:case BUTTON:a.style((Button)v,entry.getValue()==Role.PRIMARY);break;
                case TAB:a.segment((Button)v,v.isSelected());break;
                case CARD:v.setBackground(a.shape(a.panel,23));break;
                case BAR:v.setBackground(a.shape(a.fill,16));break;
                case DIVIDER:v.setBackgroundColor(a.fill);break;
                case SWITCH:ActionSwitch.tint(a,(Switch)v);break;
            }
        }
        label();
        KeyraDialog shown=modal.get();
        if(shown!=null)shown.refresh();
        a.scale.invalidate();
        a.bluetooth.chart.invalidate();
    }
    private static final class Symbol extends Drawable {
        private final int size,mode;
        private final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
        Symbol(int size,int color,int mode){
            this.size=size;this.mode=mode;
            p.setColor(color);p.setStrokeCap(Paint.Cap.ROUND);
        }
        public int getIntrinsicWidth(){return size;}
        public int getIntrinsicHeight(){return size;}
        public void draw(Canvas g){
            Rect r=getBounds();int saved=g.save();
            g.translate(r.left,r.top);g.scale(r.width()/24f,r.height()/24f);
            p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(1.9f);
            if(mode==LIGHT){
                g.drawCircle(12,12,5,p);
                for(int i=0;i<8;i++){g.drawLine(12,1.5f,12,4,p);g.rotate(45,12,12);}
            }else if(mode==DARK){
                Path moon=new Path();
                moon.moveTo(10,2.5f);moon.cubicTo(0,5,0,19,10,21);moon.cubicTo(16,22,21,18,21.5f,13.5f);
                moon.cubicTo(14,17,7,10,10,2.5f);moon.close();g.drawPath(moon,p);
            }else{
                g.drawCircle(12,12,9.5f,p);p.setStyle(Paint.Style.FILL);
                g.drawArc(2.5f,2.5f,21.5f,21.5f,90,180,true,p);
            }
            g.restoreToCount(saved);
        }
        public int getOpacity(){return PixelFormat.TRANSLUCENT;}
        public void setAlpha(int alpha){p.setAlpha(alpha);invalidateSelf();}
        public void setColorFilter(ColorFilter filter){p.setColorFilter(filter);invalidateSelf();}
    }
}
