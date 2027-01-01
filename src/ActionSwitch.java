package cn.keyra.community;

import android.content.res.ColorStateList;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.Drawable;
import android.widget.*;

final class ActionSwitch {
    static Switch create(MainActivity a,String name){
        Switch v=new Switch(a);v.setText(name);v.setTextColor(a.ink);v.setTextSize(17);
        v.setMinHeight(a.dp(56));v.setMinimumHeight(a.dp(56));v.setSwitchPadding(a.dp(12));
        v.setSwitchMinWidth(a.dp(54));v.setShowText(false);v.setSplitTrack(false);
        GradientDrawable base=a.shape(a.blue,16);base.setSize(a.dp(54),a.dp(30));v.setTrackDrawable(base);
        v.setThumbTintList(null);
        v.setThumbDrawable(new Drawable(){
            final Paint brush=new Paint(Paint.ANTI_ALIAS_FLAG);
            public int getIntrinsicHeight(){return a.dp(30);}
            public int getIntrinsicWidth(){return a.dp(30);}
            public void draw(Canvas c){
                Rect r=getBounds();brush.setColor(Color.WHITE);
                c.drawCircle(r.exactCenterX(),r.exactCenterY(),Math.min(r.width(),r.height())*.4f,brush);
            }
            public int getOpacity(){return PixelFormat.TRANSLUCENT;}
            public void setAlpha(int n){brush.setAlpha(n);}
            public void setColorFilter(ColorFilter f){brush.setColorFilter(f);}
        });
        a.appearance.bind(v,Appearance.Role.SWITCH);
        tint(a,v);
        return v;
    }
    static void tint(MainActivity a,Switch v){
        v.setTextColor(a.ink);
        v.setTrackTintList(new ColorStateList(new int[][]{new int[]{android.R.attr.state_checked},new int[]{}},
                new int[]{a.dark?0xff3396fb:a.blue,a.dark?0xff696971:0xffb5b6be}));
    }
}
