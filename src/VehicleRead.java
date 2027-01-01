package cn.keyra.community;

import android.content.Context;
import android.os.SystemClock;
import java.lang.reflect.Method;

/** DiLink reads inside the existing collector. Never infer missing signals. */
final class VehicleRead {
    private static final String BASE="android.hardware.bydauto.";
    private static final String[] AREAS={"LEFT_FRONT","LEFT_REAR","RIGHT_FRONT","RIGHT_REAR","BACK"};
    private static Object instance(Class<?> type,Context ctx)throws ReflectiveOperationException{
        Context application=ctx.getApplicationContext();
        return type.getMethod("getInstance",Context.class).invoke(null,application==null?ctx:application);
    }
    static boolean parked(Class<?> type,Object device)throws ReflectiveOperationException{
        // Use the named P constant from the same API as its getter; never infer P from zero.
        try{
            int expected=type.getField("GEARBOX_AUTO_MODE_P").getInt(null);
            return ((Number)type.getMethod("getGearboxAutoModeType").invoke(device)).intValue()==expected;
        }catch(NoSuchMethodException|NoSuchFieldException unavailable){
            int expected=type.getField("GEAR_P").getInt(null);
            return ((Number)type.getMethod("getCurrentGear").invoke(device)).intValue()==expected;
        }
    }
    // Optional veto only. Explicit transmission and speed readings, never a door report.
    static String motion(Boolean park,double speed){
        if(speed>0 || Boolean.FALSE.equals(park))return "M";
        return Boolean.TRUE.equals(park) && speed==0?"P":"X";
    }
    static String motion(Context ctx){
        Boolean park=null;
        double speed=Double.NaN;
        try{
            Class<?> g=Class.forName(BASE+"gearbox.BYDAutoGearboxDevice");
            park=parked(g,instance(g,ctx));
        }catch(ReflectiveOperationException|RuntimeException|LinkageError absent){}
        try{
            Class<?> s=Class.forName(BASE+"speed.BYDAutoSpeedDevice");
            speed=((Number)s.getMethod("getCurrentSpeed").invoke(instance(s,ctx))).doubleValue();
        }catch(ReflectiveOperationException|RuntimeException|LinkageError absent){}
        return motion(park,speed);
    }
    // On the maintenance path only, both DiLink gear signals must explicitly report P.
    private static char unavailable(Throwable error){
        return error instanceof SecurityException || error.getCause() instanceof SecurityException?'D':'X';
    }
    private static char gearSignal(Class<?> type,Object device,String getter,String park){
        try{
            int value=((Number)type.getMethod(getter).invoke(device)).intValue();
            return value==type.getField(park).getInt(null)?'P':'N';
        }catch(ReflectiveOperationException|RuntimeException|LinkageError e){return unavailable(e);}
    }
    static String gearSignals(Class<?> type,Object gear){
        return ""+gearSignal(type,gear,"getGearboxAutoModeType","GEARBOX_AUTO_MODE_P")
                +gearSignal(type,gear,"getCurrentGear","GEAR_P");
    }
    static boolean maintenanceGear(Class<?> type,Object gear){
        return "PP".equals(gearSignals(type,gear));
    }
    static boolean maintenanceReady(boolean dualP,double speed,String five){
        return ParkingCheck.READY.equals((dualP?"PP":"XX")+ParkingCheck.speed(speed)+five);
    }
    private static double currentSpeed(Context ctx)throws ReflectiveOperationException{
        Class<?> s=Class.forName(BASE+"speed.BYDAutoSpeedDevice");
        return ((Number)s.getMethod("getCurrentSpeed").invoke(instance(s,ctx))).doubleValue();
    }
    static boolean maintenance(Context ctx){
        try{
            Class<?> g=Class.forName(BASE+"gearbox.BYDAutoGearboxDevice");
            return maintenanceReady(maintenanceGear(g,instance(g,ctx)),currentSpeed(ctx),doorStates(ctx));
        }catch(ReflectiveOperationException|RuntimeException|LinkageError absent){return false;}
    }
    // Do not retry failed signals or mix data from separate samples to produce a pass.
    static String parkingReport(Context ctx){
        String gears,five;
        char speed;
        try{
            Class<?> g=Class.forName(BASE+"gearbox.BYDAutoGearboxDevice");
            gears=gearSignals(g,instance(g,ctx));
        }catch(ReflectiveOperationException|RuntimeException|LinkageError e){
            gears=unavailable(e)=='D'?"DD":"XX";
        }
        try{speed=ParkingCheck.speed(currentSpeed(ctx));}
        catch(ReflectiveOperationException|RuntimeException|LinkageError e){speed=unavailable(e);}
        try{
            Class<?> body=Class.forName(BASE+"bodywork.BYDAutoBodyworkDevice");
            five=doorStates(body,instance(body,ctx),true);
        }catch(ReflectiveOperationException|RuntimeException|LinkageError e){
            five=unavailable(e)=='D'?"DDDDD":"XXXXX";
        }
        return gears+speed+five;
    }
    static Boolean directStopped(Context ctx){
        try{
            Class<?> g=Class.forName(BASE+"gearbox.BYDAutoGearboxDevice");
            Class<?> s=Class.forName(BASE+"speed.BYDAutoSpeedDevice");
            if(parked(g,instance(g,ctx)) &&
                    ((Number)s.getMethod("getCurrentSpeed").invoke(instance(s,ctx))).doubleValue()==0d)return true;
            return false;
        }catch(ReflectiveOperationException|RuntimeException|LinkageError unavailable){return null;}
    }
    static boolean stopped(Context ctx,RootSensorBridge parking)throws ParkingCheck.Failure{
        long start=SystemClock.elapsedRealtime();
        Boolean direct=directStopped(ctx);
        boolean pass;
        if(direct!=null)pass=direct;
        else if(parking!=null){
            if(!AccessMode.root(ctx))return false;
            String report=parking.parkingReport();
            pass=ParkingCheck.valid(report) && report.startsWith("PPZ");
        }else{
            String report=VehicleState.report(ctx,"00000000 000000000000",false,true);
            pass=report.length()==5 && report.startsWith("11",1);
        }
        long elapsed=SystemClock.elapsedRealtime()-start;
        return pass && elapsed>=0 && elapsed<=ParkingCheck.FRESH_MS;
    }
    // One poll of the physical doors. Lock status and a missing value are never a door edge.
    static String doorStates(Class<?> body,Object device)throws ReflectiveOperationException{
        return doorStates(body,device,false);
    }
    static String doorStates(Class<?> body,Object device,boolean explain)throws ReflectiveOperationException{
        int open=body.getField("BODYWORK_STATE_OPEN").getInt(null);
        int shut=body.getField("BODYWORK_STATE_CLOSED").getInt(null);
        if(open==shut)return "XXXXX";
        Method read=body.getMethod("getDoorState",int.class);
        StringBuilder snapshot=new StringBuilder(5);
        for(String area:AREAS){
            char value='X';
            try{
                int zone=doorArea(body,area);
                int state=(Integer)read.invoke(device,zone);
                if(state==open)value='O';
                else if(state==shut)value='C';
            }catch(ReflectiveOperationException|RuntimeException|LinkageError e){
                if(explain)value=unavailable(e);
            }
            snapshot.append(value);
        }
        return snapshot.toString();
    }
    private static int doorArea(Class<?> body,String area)throws ReflectiveOperationException{
        return body.getField("BODYWORK_CMD_DOOR_"+(area.equals("BACK")?"LUGGAGE_DOOR":area)).getInt(null);
    }
    static String doorStates(Context ctx){
        try{
            Class<?> b=Class.forName(BASE+"bodywork.BYDAutoBodyworkDevice");
            return doorStates(b,instance(b,ctx));
        }catch(ReflectiveOperationException|RuntimeException|LinkageError absent){return "XXXXX";}
    }
    static String departureDoor(String state){
        if(state==null || !state.matches("[OC]{5}"))return "X";
        return state.indexOf('O')<0?"C":"O";
    }
    static String driverDoor(Context ctx){
        try{
            Class<?> body=Class.forName(BASE+"bodywork.BYDAutoBodyworkDevice");
            int area=body.getField("BODYWORK_CMD_DOOR_LEFT_FRONT").getInt(null);
            int state=(Integer)body.getMethod("getDoorState",int.class).invoke(instance(body,ctx),area);
            int open=body.getField("BODYWORK_STATE_OPEN").getInt(null),closed=body.getField("BODYWORK_STATE_CLOSED").getInt(null);
            if(open!=closed)return state==open?"O":state==closed?"C":"X";
        }catch(ReflectiveOperationException|RuntimeException|LinkageError absent){/* do not infer a door edge */}
        return "X";
    }
    interface Property { String read(String name)throws ReflectiveOperationException; }
    static String property(String name)throws ReflectiveOperationException{
        return (String)Class.forName("android.os.SystemProperties").getMethod("get",String.class).invoke(null,name);
    }
    // Never truncate a virtual ID. Both the legacy challenge and manual comparison
    // require the same verified source. The full VIN stays inside this read.
    private static final class VinSource {
        final String vin;
        final TailCheck.Verdict problem;
        VinSource(String vin,TailCheck.Verdict problem){this.vin=vin;this.problem=problem;}
    }
    private static boolean validFlag(String flag){return "1".equals(flag) || "true".equals(flag);}
    private static VinSource verifiedVin(String body,Property properties){
        if(HandleEvent.validVin(body))return new VinSource(body,null);
        if(body==null || body.isEmpty())return new VinSource(null,TailCheck.Verdict.MISSING);
        if(!body.matches("[A-Za-z0-9]{19}"))return new VinSource(null,TailCheck.Verdict.INVALID);
        try{
            if(!body.equals(properties.read("sys.virtual.vin")))return new VinSource(null,TailCheck.Verdict.VIRTUAL);
            String valid=properties.read("persist.sys.vin_valid");
            if(!validFlag(valid))return new VinSource(null,TailCheck.Verdict.UNCONFIRMED);
            String vin=properties.read("persist.rdm.vin");
            return HandleEvent.validVin(vin)?new VinSource(vin,null):new VinSource(null,TailCheck.Verdict.INVALID);
        }catch(ReflectiveOperationException|RuntimeException|LinkageError e){
            return new VinSource(null,vinFailure(e));
        }
    }
    private static TailCheck.Verdict vinFailure(Throwable failure){
        return unavailable(failure)=='D'?TailCheck.Verdict.DENIED:TailCheck.Verdict.UNAVAILABLE;
    }
    static String identity(String challenge,String body,Property properties){
        return HandleEvent.scope(challenge,verifiedVin(body,properties).vin);
    }
    static TailCheck.Verdict compareSource(String tail,String body,Property properties){
        if(!TailCheck.valid(tail))return TailCheck.Verdict.INVALID;
        VinSource source=verifiedVin(body,properties);
        if(source.vin==null)return source.problem;
        return source.vin.endsWith(tail)?TailCheck.Verdict.MATCH:TailCheck.Verdict.DIFFERENT;
    }
    static String compareTail(String tail,String body,Property properties){
        TailCheck.Verdict result=compareSource(tail,body,properties);
        return result.resolved()?result.detail:"无法核对";
    }
    // Manual diagnosis only. Some DiLink builds publish a virtual ID without
    // vin_valid. A missing flag alone never establishes a vehicle identity.
    interface RealVin { String read()throws ReflectiveOperationException; }
    static TailCheck.Verdict manualTail(String tail,String body,Property properties,RealVin real){
        return manualTail(tail,body,properties,real,false);
    }
    static TailCheck.Verdict manualTail(String tail,String body,Property properties,RealVin real,boolean repair){
        if(!TailCheck.valid(tail))return TailCheck.Verdict.INVALID;
        boolean original=HandleEvent.validVin(body);
        if(!(repair && original) && (body==null || !body.matches("[A-Za-z0-9]{19}")))
            return compareSource(tail,body,properties);
        try{
            if(!original && !body.equals(properties.read("sys.virtual.vin")))return TailCheck.Verdict.VIRTUAL;
            String flag=properties.read("persist.sys.vin_valid");
            if(validFlag(flag)){
                if(!repair)return compareSource(tail,body,properties);
            }else if(!"".equals(flag))return TailCheck.Verdict.UNCONFIRMED;
            String vin=real.read();
            if(!HandleEvent.validVin(vin))return repair?TailCheck.Verdict.INVALID:TailCheck.Verdict.UNCONFIRMED;
            if((original && !vin.equals(body)) || !vin.equals(properties.read("persist.rdm.vin"))
                    || !vin.equals(real.read()) || !vin.equals(properties.read("persist.rdm.vin"))
                    || (!original && !body.equals(properties.read("sys.virtual.vin")))
                    || !flag.equals(properties.read("persist.sys.vin_valid")))
                return repair?TailCheck.Verdict.CONFLICT:TailCheck.Verdict.UNCONFIRMED;
            return vin.endsWith(tail)?TailCheck.Verdict.MATCH:TailCheck.Verdict.DIFFERENT;
        }catch(ReflectiveOperationException|RuntimeException|LinkageError e){
            return repair?TailCheck.Verdict.REAL_UNAVAILABLE:TailCheck.Verdict.UNCONFIRMED;
        }
    }
    static TailCheck.Verdict checkTail(Context ctx,String tail){
        return checkTail(ctx,tail,false);
    }
    static TailCheck.Verdict checkTail(Context ctx,String tail,boolean repair){
        if(!TailCheck.valid(tail))return TailCheck.Verdict.INVALID;
        try{
            Class<?> b=Class.forName(BASE+"bodywork.BYDAutoBodyworkDevice");
            Object device=instance(b,ctx);
            String body=(String)b.getMethod("getAutoVIN").invoke(device);
            TailCheck.Verdict result=manualTail(tail,body,VehicleRead::property,
                    ()->(String)b.getMethod("getRealAutoVIN").invoke(device),repair);
            // Once a virtual identifier was seen, a property read failure must not
            // be mistaken for an unavailable SDK and retried without corroboration.
            if(body!=null && body.length()==19 && (result==TailCheck.Verdict.DENIED ||
                    result==TailCheck.Verdict.UNAVAILABLE))return TailCheck.Verdict.VIRTUAL;
            return result;
        }catch(ReflectiveOperationException|RuntimeException|LinkageError e){return vinFailure(e);}
    }
    // Manual inspection only, when the SDK did not supply an identifier. Never
    // use this property-only source for identity(), parking, or any vehicle action.
    static TailCheck.Verdict registeredTail(String tail){return registeredTail(tail,VehicleRead::property);}
    static TailCheck.Verdict registeredTail(String tail,Property properties){
        if(!TailCheck.valid(tail))return TailCheck.Verdict.INVALID;
        try{
            String first=properties.read("persist.sys.vin_valid");
            if(!validFlag(first))return TailCheck.Verdict.UNCONFIRMED;
            String vin=properties.read("persist.rdm.vin");
            if(vin==null || vin.isEmpty())return TailCheck.Verdict.MISSING;
            if(!HandleEvent.validVin(vin))return TailCheck.Verdict.INVALID;
            if(!vin.equals(properties.read("persist.rdm.vin")) ||
                    !first.equals(properties.read("persist.sys.vin_valid")))return TailCheck.Verdict.UNCONFIRMED;
            return vin.endsWith(tail)?TailCheck.Verdict.MATCH:TailCheck.Verdict.DIFFERENT;
        }catch(ReflectiveOperationException|RuntimeException|LinkageError e){return vinFailure(e);}
    }
    static String report(Context ctx,String challenge){
        Micro.Snapshot state=sample(ctx);
        String door=state.rearOnly?"R":state.doors==Micro.Doors.LOCKED?"L":state.doors==Micro.Doors.UNLOCKED?"U":state.doors==Micro.Doors.MIXED?"M":"X";
        String power=state.power==Micro.Power.OFF?"D":state.power==Micro.Power.ON?"A":"X";
        boolean parked=false,stationary=false,closed=false;
        String scope=challenge==null?"":HandleEvent.scope(challenge,null);
        try{
            Class<?> g=Class.forName(BASE+"gearbox.BYDAutoGearboxDevice");
            parked=parked(g,instance(g,ctx));
            Class<?> s=Class.forName(BASE+"speed.BYDAutoSpeedDevice");
            stationary=((Number)s.getMethod("getCurrentSpeed").invoke(instance(s,ctx))).doubleValue()==0d;
            Class<?> b=Class.forName(BASE+"bodywork.BYDAutoBodyworkDevice");
            Object dev=instance(b,ctx);
            int shut=b.getField("BODYWORK_STATE_CLOSED").getInt(null);
            Method read=b.getMethod("getDoorState",int.class);
            boolean all=true;
            for(String area:AREAS){
                int zone=doorArea(b,area);
                all&=((Integer)read.invoke(dev,zone))==shut;
            }
            closed=all;
            if(challenge!=null)scope=identity(challenge,(String)b.getMethod("getAutoVIN").invoke(dev),VehicleRead::property);
        }catch(ReflectiveOperationException|RuntimeException|LinkageError unavailable){/* missing fields remain unsafe */}
        return door+(parked?"1":"0")+(stationary?"1":"0")+(closed?"1":"0")+power+scope;
    }
    // Some CAN FD SDKs still query legacy side-door IDs but correctly select the rear lock.
    // Match the named signals in AREAS order. Never fill in a partial reading or copy a lock.
    private static final String[] LOCK_FIELDS={"OTA_LF_DOOR_LOCK","BODYWORK_LR_DOOR_LOCK_STATUS",
            "BODYWORK_RF_DOOR_LOCK_STATUS","BODYWORK_RR_DOOR_LOCK_STATUS","DOOR_LOCK_COMMAND_AREA_BACK"};
    private static final int[] CAN_FD_LOCKS={0x40700008,0x4070000c,0x4070000a,0x4070000e,0x40700010};
    static boolean matchesLockMap(Class<?> ids)throws ReflectiveOperationException{
        for(int i=0;i<LOCK_FIELDS.length;i++)
            if(ids.getField(LOCK_FIELDS[i]).getInt(null)!=CAN_FD_LOCKS[i])return false;
        return true;
    }
    interface SideLocks { int[] read()throws ReflectiveOperationException; }
    static final class LockReading {
        final Micro.Doors state;
        final boolean rearOnly;
        LockReading(int[] values,int locked,int unlocked){
            state=Micro.doors(values,locked,unlocked);
            rearOnly=state==Micro.Doors.MIXED && values[4]==locked && values[0]==unlocked &&
                    values[1]==unlocked && values[2]==unlocked && values[3]==unlocked;
        }
    }
    static LockReading resolveLocks(int[] direct,int locked,int unlocked,SideLocks alternate)
            throws ReflectiveOperationException{
        LockReading normal=new LockReading(direct,locked,unlocked);
        if(normal.state!=Micro.Doors.UNKNOWN || direct.length!=5 || locked!=2 || unlocked!=1 ||
                (direct[4]!=locked && direct[4]!=unlocked))return normal;
        for(int i=0;i<4;i++)if(direct[i]!=0)return normal;
        int[] fresh=alternate.read();
        if(fresh==null || fresh.length!=5 || fresh[4]!=direct[4])return normal;
        return new LockReading(fresh,locked,unlocked);
    }
    private static int[] bodyLocks(Context ctx,Class<?> type,Object lock,Method rear)throws ReflectiveOperationException{
        if(type.getField("DOOR_LOCK_STATE_INVALID").getInt(null)!=0 ||
                !matchesLockMap(Class.forName(BASE+"BYDAutoFeatureIds")))return null;
        Class<?> body=Class.forName(BASE+"bodywork.BYDAutoBodyworkDevice");
        Object device=instance(body,ctx);
        int group=(Integer)body.getMethod("getDevicetype").invoke(device);
        if(group!=1001)return null;
        Method get=Class.forName(BASE+"AbsBYDAutoDevice").getDeclaredMethod("get",int.class,int.class);
        get.setAccessible(true);
        int[] fresh=new int[AREAS.length];
        for(int i=0;i<4;i++)fresh[i]=(Integer)get.invoke(device,group,CAN_FD_LOCKS[i]);
        fresh[4]=(Integer)rear.invoke(lock,type.getField("DOOR_LOCK_AREA_BACK").getInt(null));
        return fresh;
    }
    static Micro.Snapshot sample(Context ctx){
        long started=SystemClock.elapsedRealtime();
        LockReading locks=null;
        Micro.Power power=Micro.Power.UNKNOWN;
        try{
            Class<?> type=Class.forName(BASE+"doorlock.BYDAutoDoorLockDevice");
            Object device=instance(type,ctx);
            Method read=type.getMethod("getDoorLockStatus",int.class);
            int[] states=new int[AREAS.length];
            for(int i=0;i<states.length;i++)
                states[i]=(Integer)read.invoke(device,type.getField("DOOR_LOCK_AREA_"+AREAS[i]).getInt(null));
            locks=resolveLocks(states,type.getField("DOOR_LOCK_STATE_LOCK").getInt(null),
                    type.getField("DOOR_LOCK_STATE_UNLOCK").getInt(null),()->bodyLocks(ctx,type,device,read));
            if(locks.state==Micro.Doors.UNKNOWN || locks.state==Micro.Doors.MIXED)
                android.util.Log.i("KeyraRead","lock check "+locks.state.name());
        }catch(ReflectiveOperationException|RuntimeException|LinkageError denied){
            Throwable why=denied.getCause()==null?denied:denied.getCause();
            android.util.Log.i("KeyraRead","lock API "+why.getClass().getSimpleName());
        }
        try{
            Class<?> type=Class.forName(BASE+"bodywork.BYDAutoBodyworkDevice");
            int actual=(Integer)type.getMethod("getPowerLevel").invoke(instance(type,ctx));
            if(actual==type.getField("BODYWORK_POWER_LEVEL_OFF").getInt(null))power=Micro.Power.OFF;
            else if(actual==type.getField("BODYWORK_POWER_LEVEL_ON").getInt(null) ||
                    actual==type.getField("BODYWORK_POWER_LEVEL_ACC").getInt(null))power=Micro.Power.ON;
        }catch(ReflectiveOperationException|RuntimeException|LinkageError denied){/* independent of lock support */}
        return new Micro.Snapshot(locks==null?Micro.Doors.UNKNOWN:locks.state,power,started,locks!=null && locks.rearOnly);
    }
}
