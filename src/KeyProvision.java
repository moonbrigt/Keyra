package cn.keyra.community;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.json.*;

/** One key write against the board and short-lived session that the user reviewed. */
final class KeyProvision {
    final String board,session,previousTail;
    final boolean hadKey;
    private boolean attempted;
    private KeyProvision(JSONObject r)throws Exception{
        board=r.getString("board");session=r.getString("session");hadKey=r.getBoolean("has_key");previousTail=r.getString("vin_tail");
        if(!board.matches("[0-9A-F]{8}") || !session.matches("[0-9A-F]{24}") || !(hadKey?previousTail.matches("[A-HJ-NPR-Z0-9]{6}"):previousTail.isEmpty()))throw new IOException("KEY_RESPONSE");
    }
    // Retain a private snapshot, never the SDK-owned mutable response.
    static JSONObject reviewed(JSONObject r)throws Exception{
        if(r==null || r.length()!=6 || !Integer.valueOf(1).equals(r.opt("schema"))
                || !"dk".equals(r.opt("family")) || !(r.opt("vin") instanceof String)
                || !(r.opt("mac") instanceof String) || !(r.opt("dk") instanceof String)
                || !(r.opt("key_no") instanceof Integer))throw new IOException("VEHICLE_INVALID");
        String vin=r.getString("vin"),mac=r.getString("mac"),dk=r.getString("dk");
        int n=r.getInt("key_no");
        if(!vin.matches("[A-HJ-NPR-Z0-9]{17}") || !dk.matches("[0-9A-F]{32}") || n<0 || n>255
                || !mac.matches("([0-9A-F]{2}:){5}[0-9A-F]{2}") || mac.equals("00:00:00:00:00:00")
                || mac.equals("FF:FF:FF:FF:FF:FF") || mac.equals("02:00:00:00:00:00"))
            throw new IOException("VEHICLE_INVALID");
        return new JSONObject().put("schema",1).put("family","dk").put("vin",vin)
                .put("mac",mac).put("dk",dk).put("key_no",n);
    }
    static JSONObject parse(String line)throws IOException{
        try{
            if(line==null || !line.startsWith("KKEY/1 ") || line.length()>384)throw new Exception();
            JSONTokener t=new JSONTokener(line.substring(7));JSONObject r=(JSONObject)t.nextValue();
            if(t.nextClean()!=0 || !(r.get("board") instanceof String) || !(r.get("state") instanceof String)
                    || !(r.get("vin_tail") instanceof String) || !(r.get("session") instanceof String) || !(r.get("has_key") instanceof Boolean) || !r.getString("board").matches("[A-F0-9]{8}")
                || !r.getString("state").matches("IDLE|OPEN|SAVED") || !r.getString("session").matches("([A-F0-9]{24})?"))throw new Exception();
            return r;
        }catch(Exception e){throw new IOException("KEY_RESPONSE");}
    }
    static void board(CarSession.Port usb,String bound)throws IOException{
        Profile p;try{p=Profile.parse(usb.exchange("KGET?"));}catch(IllegalArgumentException e){throw new IOException("KEY_BOARD");}
        if(!bound.equals(p.id) || p.kind=='P')throw new IOException("KEY_BOARD");
    }
    static KeyProvision open(CarSession.Port usb,String bound)throws Exception{
        board(usb,bound);JSONObject r=parse(usb.exchange("KKEY OPEN "+bound));
        KeyProvision s=new KeyProvision(r);if(!bound.equals(s.board) || !"OPEN".equals(r.getString("state")))throw new IOException("KEY_RESPONSE");return s;
    }
    void verify(CarSession.Port usb)throws Exception{
        board(usb,board);JSONObject r=parse(usb.exchange("KKEY?"));
        if(!board.equals(r.getString("board")) || !session.equals(r.getString("session")) || !"OPEN".equals(r.getString("state"))
            || hadKey!=r.getBoolean("has_key") || !previousTail.equals(r.getString("vin_tail")))throw new IOException("KEY_SESSION");
    }
    void write(CarSession.Port usb,JSONObject material)throws Exception{
        if(attempted)throw new IOException("KEY_ATTEMPTED");
        material=reviewed(material);
        verify(usb);attempted=true;
        String tail=material.getString("vin").substring(11);
        JSONObject r=parse(usb.exchange("KKEY WRITE "+session+" "+FirstImage.hex(material.toString().getBytes(StandardCharsets.UTF_8))));
        if(!board.equals(r.getString("board")) || !session.equals(r.getString("session")) || !"SAVED".equals(r.getString("state"))
            || !r.getBoolean("has_key") || !tail.equals(r.getString("vin_tail")))throw new IOException("KEY_UNCONFIRMED");
        board(usb,board);r=parse(usb.exchange("KKEY?"));
        if(!board.equals(r.getString("board")) || !"IDLE".equals(r.getString("state")) || !r.getString("session").isEmpty() || !r.getBoolean("has_key") || !tail.equals(r.getString("vin_tail")))throw new IOException("KEY_UNCONFIRMED");
    }
    void cancel(CarSession.Port usb)throws Exception{
        board(usb,board);
        usb.exchange("KKEY CANCEL "+session);
    }
}
