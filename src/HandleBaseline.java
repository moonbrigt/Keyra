package cn.keyra.community;

import java.lang.reflect.Method;
import java.util.Set;

/** One start of the root listener. A failed read is never a released handle. */
final class HandleBaseline {
    static final int FEATURE=0x29900016;
    static final int UNKNOWN=-1;
    private static final String BASE="android.hardware.bydauto.";
    private int observed=UNKNOWN;
    private boolean ready,held;

    interface Reader {
        int group() throws ReflectiveOperationException;
        int feature() throws ReflectiveOperationException;
        boolean supports(int group,int feature) throws ReflectiveOperationException;
        int level(int group,int feature) throws ReflectiveOperationException;
    }

    static int read(Reader reader){
        try{
            int group=reader.group();
            if(group!=1001 || reader.feature()!=FEATURE || !reader.supports(group,FEATURE))return UNKNOWN;
            int value=reader.level(group,FEATURE);
            return value==0 || value==1 ? value : UNKNOWN;
        }catch(ReflectiveOperationException|RuntimeException|LinkageError unavailable){
            return UNKNOWN;
        }
    }

    static int fromBody(final Object body){
        return read(new Reader(){
            public int group()throws ReflectiveOperationException{
                return (Integer)body.getClass().getMethod("getDevicetype").invoke(body);
            }
            public int feature()throws ReflectiveOperationException{
                return Class.forName(BASE+"BYDAutoFeatureIds$Bodywork")
                        .getField("BODYWORK_LF_DOOR_HANDLE_FRETTING_SIGNAL").getInt(null);
            }
            public boolean supports(int group,int feature)throws ReflectiveOperationException{
                Object list=Class.forName(BASE+"BYDAutoDeviceFeaturesMap")
                        .getMethod("getFeatureIdsFromDevice",int.class).invoke(null,group);
                return list instanceof Set && ((Set<?>)list).contains(feature);
            }
            public int level(int group,int feature)throws ReflectiveOperationException{
                Method get=Class.forName(BASE+"AbsBYDAutoDevice").getDeclaredMethod("get",int.class,int.class);
                get.setAccessible(true);
                return (Integer)get.invoke(body,group,feature);
            }
        });
    }

    // Under the output lock a possible held button takes priority over a racing read.
    boolean begin(int read){
        if(ready)return false;
        ready=true;
        held=observed==1 || read==1;
        return !held && (observed==0 || read==0);
    }
    boolean accept(int level){
        if(level!=0 && level!=1)return false;
        if(!ready){observed=level;return false;}
        if(held && level==1)return false;
        held=false;
        return true;
    }
}
