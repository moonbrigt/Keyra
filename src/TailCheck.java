package cn.keyra.community;

import android.content.Context;

/** One manual board inspection. Only a redacted result may reach the screen. */
final class TailCheck {
    static final String QUERY="TAIL", REPAIR="VFIX";
    static boolean isQuery(String mode){return QUERY.equals(mode) || REPAIR.equals(mode);}
    enum Verdict {
        MATCH("T1","一致"), DIFFERENT("T0","不一致"),
        DENIED("TD","车架号读取权限受限"), MISSING("TM","未读到车身标识"),
        VIRTUAL("TV","虚拟标识未通过原车校验"), UNCONFIRMED("TF","原车未确认车架号有效"),
        INVALID("TI","未读到有效的车架号"), UNAVAILABLE("TX","车身接口不可用"),
        CONFLICT("TC","原车读数变化或与登记值冲突，请核实车辆信息"),
        REAL_UNAVAILABLE("TR","无法读取原车真实车架号，请检查车况读取权限");

        final String code,detail;
        Verdict(String code,String detail){this.code=code;this.detail=detail;}
        boolean resolved(){return this==MATCH || this==DIFFERENT;}
        static Verdict decode(String value){
            for(Verdict v:values())if(v.code.equals(value))return v;
            return null;
        }
    }

    private String pending;
    private String unavailable="未取得本次 C3 应答";
    static boolean valid(String tail){return tail!=null && tail.matches("[A-HJ-NPR-Z0-9]{6}");}

    void capture(boolean key,Object value){
        pending=null;
        if(!key)unavailable="C3 未保存车辆钥匙";
        else if(!(value instanceof String) || !valid((String)value))unavailable="C3 未返回有效的六位尾号";
        else pending=(String)value;
    }

    static String describe(Verdict result,boolean root){
        if(result==Verdict.DIFFERENT)return "不一致 · 请核实车辆和原板";
        if(result==Verdict.MATCH)return root?"一致 · ROOT 只读核对":"一致";
        return "无法核对 · "+result.detail;
    }

    private static String from(Verdict value,String source){
        if(value==Verdict.DIFFERENT)return "不一致 · "+source+" · 请核实车辆和原板";
        if(value==Verdict.MATCH)return "一致 · "+source;
        return "无法核对 · "+source+" · "+value.detail;
    }

    // Called after the USB connection has been released. Never retry a real mismatch.
    String finish(Context ctx){
        return finish(ctx,false);
    }
    String finish(Context ctx,boolean repair){
        String tail=pending;
        pending=null;
        if(tail==null)return "无法核对 · "+unavailable;
        boolean root=AccessMode.root(ctx);
        // A repair always requests the real SDK value, even on cars where a
        // property-only lookup would normally finish the check first.
        if(repair && root)return collect(ctx,tail,true,null);
        Verdict direct=repair?VehicleRead.checkTail(ctx,tail,true):VehicleRead.checkTail(ctx,tail);
        if(root!=AccessMode.root(ctx))return "无法核对 · 读取模式已变化";
        if(direct.resolved())return repair?from(direct,"原车接口交叉核对"):describe(direct,false);
        // Never substitute a property alone for an explicit, conflicting SDK answer.
        if(direct==Verdict.DENIED || direct==Verdict.UNAVAILABLE || direct==Verdict.MISSING){
            AdbTail.Reply adb=AdbTail.check(ctx,tail);
            if(root!=AccessMode.root(ctx))return "无法核对 · 读取模式已变化";
            if(adb.result!=null && adb.result.resolved())
                return from(adb.result,repair?"普通 ADB 核对 · 原车接口不可用":"普通 ADB 核对");
            if(!root){
                if(adb.result!=null)return from(adb.result,"普通 ADB");
                // Some builds also allow the normal application to read the original
                // property. Never report that as a successful ADB session.
                Verdict local=VehicleRead.registeredTail(tail);
                if(root!=AccessMode.root(ctx))return "无法核对 · 读取模式已变化";
                if(local.resolved())return from(local,repair?"本机原车属性核对 · 原车接口不可用":"本机原车属性核对");
                return "无法核对 · "+direct.detail+" · "+adb.issue;
            }
        }
        if(!root)return describe(direct,false);
        return collect(ctx,tail,false,direct);
    }
    private static String collect(Context ctx,String tail,boolean repair,Verdict direct){
        RootSensorBridge lease=RootSensorBridge.openParking(ctx);
        if(lease==null)return "无法核对 · 读取模式已变化";
        try{
            lease.awaitParkingStart();
            if(!AccessMode.root(ctx))return "无法核对 · 读取模式已变化";
            Verdict verified=lease.tailVerdict(tail,repair);
            if(!AccessMode.root(ctx))return "无法核对 · 读取模式已变化";
            if(repair)return from(verified,"原车接口交叉核对（ROOT 只读）");
            if(verified!=Verdict.MATCH)return describe(verified,true);
            // Do not append a failed ADB attempt to a verified result.
            switch(direct){
                case VIRTUAL:case UNCONFIRMED:return "一致 · 普通接口返回虚拟标识，已用 ROOT 核对";
                case DENIED:return "一致 · 普通读取权限受限，已用 ROOT 核对";
                case MISSING:return "一致 · 普通接口未返回车身标识，已用 ROOT 核对";
                case INVALID:return "一致 · 普通接口未返回有效车架号，已用 ROOT 核对";
                default:return describe(verified,true);
            }
        }catch(ParkingCheck.Failure e){
            return "无法核对 · "+e.getMessage();
        }finally{
            lease.stop();
        }
    }
}
