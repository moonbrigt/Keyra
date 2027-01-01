package cn.keyra.community;

import java.io.IOException;
import java.util.Locale;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

/** Only synthetic data. No card, vehicle, USB device or SDK required. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk=33,manifest=Config.NONE)
public class KeyProvisionTest {
    static JSONObject sample()throws Exception{
        return new JSONObject().put("schema",1).put("family","dk")
                .put("vin","TEST0000000"+"123456").put("key_no",3)
                .put("mac","02:00:00:00:00:01").put("dk",String.format(Locale.ROOT,"%032X",1));
    }
    static final class Port implements CarSession.Port {
        String board="ABCDEF01",tail="",session="";
        boolean lose,wrong;
        int writes;
        public synchronized String exchange(String line)throws IOException{
            if(line.equals("KGET?"))return "K1"+board+"00024650S";
            String token=session,state;
            if(line.equals("KKEY OPEN "+board)){
                state="OPEN";
                token=session=String.format(Locale.ROOT,"%024X",7);
            }else if(line.equals("KKEY?"))state=session.isEmpty()?"IDLE":"OPEN";
            else if(!session.isEmpty() && line.startsWith("KKEY WRITE "+session+" ")){
                writes++;
                session="";
                if(lose)throw new IOException();
                tail=wrong?"555555":"123456";
                state="SAVED";
            }else if(line.equals("KKEY CANCEL "+session)){
                state="IDLE";
                session=token="";
            }else throw new IOException("Unexpected request");
            return "KKEY/1 {\"board\":\""+board+"\",\"session\":\""+token+"\",\"has_key\":"+(!tail.isEmpty())
                    +",\"vin_tail\":\""+tail+"\",\"state\":\""+state+"\"}";
        }
    }
    private static void denied(KeyProvision p,Port port)throws Exception{
        try{p.write(port,sample());fail("Unexpected success");}catch(IOException expected){}
    }
    @Test public void oneWriteVerified()throws Exception{
        Port port=new Port();
        KeyProvision p=KeyProvision.open(port,port.board);
        p.write(port,sample());
        denied(p,port);
        assertEquals(1,port.writes);
    }
    @Test public void changedBoardSessionOrPreviousVehicleStopsBeforeWrite()throws Exception{
        for(int i=0;i<3;i++){
            Port port=new Port();
            KeyProvision p=KeyProvision.open(port,port.board);
            if(i==0)port.board="ABCDEF02";
            if(i==1)port.session="";
            if(i==2)port.tail="654321";
            denied(p,port);
            assertEquals(0,port.writes);
        }
    }
    @Test public void noRetryOnAmbiguousOrWrongReceipt()throws Exception{
        for(boolean lost:new boolean[]{true,false}){
            Port port=new Port();
            port.lose=lost;
            port.wrong=!lost;
            KeyProvision p=KeyProvision.open(port,port.board);
            denied(p,port);
            denied(p,port);
            assertEquals(1,port.writes);
        }
    }
    @Test public void invalidOrAmbiguousDataRejected()throws Exception{
        for(JSONObject bad:new JSONObject[]{sample().put("more",1),sample().put("key_no",256),
                sample().put("vin","bad"),sample().put("mac","00:00:00:00:00:00"),
                sample().put("dk",""),sample().put("family","other"),sample().put("schema","1")}){
            try{KeyProvision.reviewed(bad);fail("Accepted invalid data");}catch(IOException expected){}
        }
        JSONObject supplied=sample(),copy=KeyProvision.reviewed(supplied);
        supplied.put("vin","changed");
        assertNotEquals("changed",copy.getString("vin"));
    }
    @Test public void cancelledBeforeUserConfirmation()throws Exception{
        Port port=new Port();
        KeyProvision p=KeyProvision.open(port,port.board);
        p.cancel(port);
        denied(p,port);
        assertEquals(0,port.writes);
    }
}
