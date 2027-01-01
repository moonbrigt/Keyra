package cn.keyra.community;

import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.*;
import android.view.*;
import android.widget.*;
import java.lang.ref.WeakReference;

/** Keep AlertDialog's listeners, keyboard handling, security flags and selection model. */
final class KeyraDialog extends AlertDialog.Builder {
    private final MainActivity a;
    private CharSequence heading,message;
    private View custom;
    private boolean danger;
    private AlertDialog dialog;
    private LinearLayout panel;
    private TextView title,body;
    private Button cancel,action;
    private ListView choices;

    KeyraDialog(MainActivity host){
        super(host,host.dark?android.R.style.Theme_Material_Dialog_Alert:android.R.style.Theme_Material_Light_Dialog_Alert);
        a=host;
    }
    KeyraDialog destructive(){danger=true;return this;}
    @Override public AlertDialog.Builder setTitle(CharSequence value){heading=value;return super.setTitle(value);}
    @Override public AlertDialog.Builder setMessage(CharSequence value){message=value;return super.setMessage(value);}
    @Override public AlertDialog.Builder setView(View value){custom=value;return super.setView(value);}
    @Override public AlertDialog.Builder setSingleChoiceItems(CharSequence[] values,int checked,DialogInterface.OnClickListener listener){
        return super.setSingleChoiceItems(new ArrayAdapter<CharSequence>(getContext(),android.R.layout.simple_list_item_single_choice,values){
            @Override public View getView(int index,View recycled,ViewGroup parent){
                CheckedTextView row=(CheckedTextView)super.getView(index,recycled,parent);
                row.setTextSize(18);row.setTextColor(a.ink);row.setMinHeight(a.dp(58));
                row.setPadding(a.dp(14),a.dp(8),a.dp(14),a.dp(8));
                // A static mark avoids an animated radio starting in the opposite state.
                GradientDrawable mark=new GradientDrawable();
                mark.setShape(GradientDrawable.OVAL);mark.setSize(a.dp(20),a.dp(20));
                mark.setStroke(a.dp(2),index==checked?accent():a.quiet);
                mark.setColor(index==checked?accent():Color.TRANSPARENT);
                if(index==checked){
                    GradientDrawable dot=new GradientDrawable();
                    dot.setShape(GradientDrawable.OVAL);dot.setColor(a.panel);
                    LayerDrawable selected=new LayerDrawable(new Drawable[]{mark,dot});
                    int pad=a.dp(6);selected.setLayerInset(1,pad,pad,pad,pad);
                    row.setCheckMarkDrawable(selected);
                }else row.setCheckMarkDrawable(mark);
                row.setCheckMarkTintList(null);
                row.setBackground(new RippleDrawable(ColorStateList.valueOf(0x303f95fd),
                        a.shape(index==checked?tint():Color.TRANSPARENT,12),null));
                return row;
            }
        },checked,listener);
    }
    private int accent(){return a.dark?0xff7ebaff:0xff005bbc;}
    private int tint(){return a.dark?0xff253954:0xffe7f1ff;}
    private static void detach(View v){
        if(v!=null && v.getParent() instanceof ViewGroup)((ViewGroup)v.getParent()).removeView(v);
    }
    private Button take(int which){
        Button b=dialog.getButton(which);
        if(b==null || b.getVisibility()!=View.VISIBLE)return null;
        detach(b);b.setAllCaps(false);b.setSingleLine(false);b.setMaxLines(3);
        b.setTextSize(17);b.setTypeface(Typeface.DEFAULT,Typeface.BOLD);
        b.setMinimumWidth(0);b.setMinWidth(0);b.setMinimumHeight(a.dp(54));b.setMinHeight(a.dp(54));
        b.setStateListAnimator(null);b.setGravity(Gravity.CENTER);
        b.setPadding(a.dp(8),a.dp(8),a.dp(8),a.dp(8));
        return b;
    }
    private void paint(Button b,boolean primary){
        if(b==null)return;
        int bg=primary?(danger?0xffbc3333:a.blue):a.fill;
        GradientDrawable focus=a.shape(bg,14);
        focus.setStroke(a.dp(3),primary?0xff8bdcff:accent());
        StateListDrawable states=new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_focused},focus);
        states.addState(new int[]{},a.shape(bg,14));
        b.setTextColor(primary?Color.WHITE:a.ink);
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x356ab4ff),states,null));
    }
    void refresh(){
        Configuration cfg=a.getResources().getConfiguration();
        int inset=a.dp(cfg.screenWidthDp<480?18:26);
        int width=Math.min(a.dp(custom instanceof ScrollView?684:552),a.dp(cfg.screenWidthDp-28));
        Window window=dialog.getWindow();
        window.setLayout(width,WindowManager.LayoutParams.WRAP_CONTENT);
        panel.setPadding(inset,a.dp(20),inset,a.dp(18));
        panel.setBackground(a.shape(a.panel,24));panel.setClipToOutline(true);
        title.setTextColor(a.ink);
        if(body!=null)body.setTextColor(a.quiet);
        paint(cancel,false);paint(action,true);
        if(custom instanceof EditText){
            EditText input=(EditText)custom;
            input.setTextColor(a.ink);input.setHintTextColor(a.quiet);input.setTextSize(16);
            input.setMinHeight(a.dp(58));input.setPadding(a.dp(14),a.dp(10),a.dp(14),a.dp(10));
            GradientDrawable field=a.shape(a.fill,13);field.setStroke(a.dp(1),accent());input.setBackground(field);
        }
        if(choices!=null)choices.invalidateViews();
    }
    @Override public AlertDialog create(){
        dialog=super.create();
        dialog.create();
        Window window=dialog.getWindow();
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.setDimAmount(a.dark?.60f:.40f);
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        cancel=take(AlertDialog.BUTTON_NEGATIVE);
        action=take(AlertDialog.BUTTON_POSITIVE);
        choices=dialog.getListView();
        panel=new LinearLayout(a){
            @Override protected void onMeasure(int width,int height){
                int limit=Math.min(MeasureSpec.getSize(height),a.dp(getResources().getConfiguration().screenHeightDp-32));
                super.onMeasure(width,MeasureSpec.makeMeasureSpec(limit,MeasureSpec.AT_MOST));
            }
        };
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setTag("keyra-sheet");
        title=a.text(heading.toString(),22,true);
        title.setLineSpacing(a.dp(2),1);title.setPadding(0,0,0,a.dp(14));
        if(android.os.Build.VERSION.SDK_INT>=28)title.setAccessibilityHeading(true);
        a.put(panel,title,0,0);
        View content;
        if(choices!=null){
            detach(choices);choices.setDivider(null);choices.setDividerHeight(a.dp(4));
            choices.setPadding(0,0,0,0);content=choices;
        }else if(custom instanceof ScrollView){
            detach(custom);content=custom;
            ((ScrollView)custom).getChildAt(0).setPadding(0,0,a.dp(6),a.dp(4));
        }else{
            ScrollView scroll=new ScrollView(a);
            if(custom!=null){
                detach(custom);
                FrameLayout holder=new FrameLayout(a);holder.setId(android.R.id.custom);
                if(custom instanceof LinearLayout)custom.setPadding(0,0,0,0);
                holder.addView(custom,new FrameLayout.LayoutParams(-1,-2));scroll.addView(holder);
            }else{
                body=a.text(message.toString(),17,false);body.setId(android.R.id.message);
                body.setMinHeight(a.dp(48));body.setLineSpacing(a.dp(5),1);body.setTypeface(Typeface.DEFAULT);
                scroll.addView(body,new ScrollView.LayoutParams(-1,-2));
            }
            content=scroll;
        }
        panel.addView(content,new LinearLayout.LayoutParams(-1,-2,1));
        LinearLayout footer=a.row(false);
        if(cancel!=null)a.put(footer,cancel,1,0);
        if(action!=null)a.put(footer,action,1,cancel==null?0:12);
        a.put(panel,footer,0,20);
        window.setContentView(panel,new ViewGroup.LayoutParams(-1,-2));
        a.appearance.modal=new WeakReference<>(this);
        refresh();
        return dialog;
    }
}
