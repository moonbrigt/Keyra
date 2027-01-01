package cn.keyra.community;

import android.content.Context;
import java.lang.reflect.Method;

/** One DiLink ACC lock. Never changes the vehicle power level or releases another owner. */
final class AccLease implements AutoCloseable {
    static final String TAG="Keyra:Media";
    private final Object lock;
    private final Method acquire,release,held;

    static AccLease create(Context context) throws ReflectiveOperationException {
        Object manager=context.getSystemService("accmodemanager");
        if(manager==null)throw new UnsupportedOperationException();
        Class<?> type=manager.getClass();
        Object lock=type.getMethod("newAccLock",int.class,String.class)
                .invoke(manager,type.getField("ACC_LOCK").getInt(null),TAG);
        return new AccLease(lock);
    }
    AccLease(Object lock) throws ReflectiveOperationException {
        this.lock=lock;
        Class<?> type=lock.getClass();
        acquire=type.getMethod("acquire");
        release=type.getMethod("release");
        held=type.getMethod("isHeld");
    }
    boolean held() throws ReflectiveOperationException {return Boolean.TRUE.equals(held.invoke(lock));}
    void start() throws ReflectiveOperationException {
        if(!held())acquire.invoke(lock);
        if(!held())throw new IllegalStateException();
    }
    @Override public void close() throws ReflectiveOperationException {
        if(held())release.invoke(lock);
        if(held())throw new IllegalStateException();
    }
}
