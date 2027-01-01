package cn.keyra.community;

import java.util.ArrayDeque;
import org.json.*;

/** A diagnostic consumer only. No references to vehicle controls, radios or USB. */
final class PassiveTrace {
    static final int WINDOW=1000, LIMIT=40;
    static final class Sample {
        final String phase,raw;
        final int link,total,conditions,frames,seq,age,level,radius,count;
        final long at;
        int hex(int offset,int width){return Integer.parseInt(raw.substring(offset,offset+width),16);}
        Sample(String phase,String raw,long before,long after){
            if(before<0 || after<before || after-before>700 || raw==null || raw.length()>53 ||
                    !raw.matches("[0-9A-F]{24}[012](?:[0-9A-F]{2}[123][0-9A-F]{4}){0,4}") ||
                    !phase.matches("WAIT|READY|BUSY|IDLE|DONE"))throw new IllegalArgumentException();
            this.phase=phase;this.raw=raw;at=before+(after-before)/2;radius=(int)((after-before+1)/2);
            link=hex(0,4);total=hex(4,4);conditions=hex(8,4);frames=hex(12,4);seq=hex(16,4);
            age=hex(20,4);level=hex(24,1);count=(raw.length()-25)/7;
        }
    }
    private final ArrayDeque<Sample> recent=new ArrayDeque<>();
    private final long run;
    private final int generation;
    private int gaps;
    boolean important;
    private Sample last;
    final JSONArray events;
    PassiveTrace(int generation,long run,JSONObject old){
        this.generation=generation;this.run=run;
        JSONArray history=old!=null && old.optInt("generation",-1)==generation?old.optJSONArray("events"):null;
        events=history==null || history.length()>LIMIT?new JSONArray():history;
    }
    private static int diff(int a,int b){return (a-b)&65535;}
    private static boolean reset(Sample s,Sample prev){
        return s.at<=prev.at || s.at-prev.at>65000 || diff(s.link,prev.link)>255 ||
                diff(s.total,prev.total)>32767 || diff(s.frames,prev.frames)>32767 ||
                diff(s.conditions,prev.conditions)>32767 || diff(s.seq,prev.seq)>32767;
    }
    private JSONObject append(String type,long at,long wall,String acc)throws JSONException{
        JSONObject e=new JSONObject().put("type",type).put("at",at).put("time",wall).put("acc",acc).put("run",run);
        if(events.length()>=LIMIT)events.remove(0);
        events.put(e);
        return e;
    }
    private Sample before(long at){
        Sample found=null;
        for(Sample s:recent)if(s.at+s.radius<=at && at-s.at<=3500)found=s;
        return found;
    }
    void usb(long at,long wall,String acc)throws JSONException{
        JSONObject e=append("U",at,wall,acc);
        Sample pre=before(at);
        if(pre!=null)e.put("pre",pre.phase).put("link",pre.link&255).put("lead",at-pre.at);
        else e.put("pre","GAP");
        // Compare around the physical rising edge, never the later release or action result.
        Sample first=before(at-WINDOW);
        if(first!=null)e.put("from",first.at).put("n",first.total).put("d",first.conditions)
                .put("f",first.frames).put("initial",first.link).put("gaps",gaps);
        if(last!=null)finish(last);
    }
    private boolean finish(Sample s)throws JSONException{
        boolean changed=false;
        for(int i=events.length()-1;i>=0;i--){
            JSONObject e=events.getJSONObject(i);
            if(!"U".equals(e.optString("type")) || e.optLong("run")!=run || e.has("end"))continue;
            long delay=s.at-e.getLong("at");
            if(delay<WINDOW+s.radius)continue;
            boolean ok=e.has("from") && delay<=15000 && gaps==e.optInt("gaps",-1);
            e.put("end",ok?"OK":"GAP").put("lag",delay);
            if(ok)e.put("deltaN",diff(s.total,e.getInt("n"))).put("delta3D",diff(s.conditions,e.getInt("d")))
                    .put("delta23",diff(s.frames,e.getInt("f"))).put("links",diff(s.link,e.getInt("initial")));
            changed=true;
        }
        return changed;
    }
    boolean sample(Sample s,long wall,String acc)throws JSONException{
        boolean changed=last==null;
        important=false;
        if(last!=null && reset(s,last)){
            recent.clear();last=null;gaps++;changed=true;
        }
        // Ignore pre-existing ring entries on first contact or a clock/counter reset.
        if(last!=null){
            int n=diff(s.seq,last.seq);
            if(n>s.count){gaps++;changed=true;}
            for(int i=s.count-Math.min(s.count,n);i<s.count;i++){
                int offset=25+7*i,age=s.hex(offset+3,4);
                changed=important=true;
                if(age==65535 || age>s.at || s.at-age<last.at-last.radius-s.radius-1000){gaps++;continue;}
                String type=new String[]{"","B","H","C"}[s.hex(offset+2,1)];
                append(type,s.at-age,wall-age,age<=3500?acc:"?")
                        .put("link",s.hex(offset,2)).put("radius",s.radius);
            }
            changed|=last.link!=s.link || !last.phase.equals(s.phase) || last.frames!=s.frames;
        }
        recent.addLast(s);
        while(recent.size()>40 || s.at-recent.getFirst().at>20000)recent.removeFirst();
        last=s;
        important|=finish(s);
        return important || changed;
    }
    JSONObject snapshot(long wall,String acc)throws JSONException{
        JSONObject o=new JSONObject().put("generation",generation).put("run",run).put("events",events)
                .put("gaps",gaps).put("saved",wall).put("acc",acc);
        if(last!=null)o.put("phase",last.phase).put("at",last.at).put("links",last.link)
                .put("n",last.total).put("d",last.conditions).put("f",last.frames).put("seq",last.seq)
                .put("age",last.age).put("level",last.level).put("radius",last.radius);
        return o;
    }
    // Unique in both directions. A pair that straddles the timing boundary is ambiguous.
    static int neighbor(JSONArray events,int index)throws JSONException{
        JSONObject a=events.getJSONObject(index);
        String other="U".equals(a.optString("type"))?"B":"U";
        int found=-1;
        for(int i=0;i<events.length();i++){
            JSONObject b=events.getJSONObject(i);
            if(!other.equals(b.optString("type")) || a.getLong("run")!=b.getLong("run"))continue;
            long dt=Math.abs(a.getLong("at")-b.getLong("at"));
            int radius=a.optInt("radius",0)+b.optInt("radius",0);
            if(dt>WINDOW+radius)continue;
            if(found>=0 || dt+radius>WINDOW)return -2;
            found=i;
        }
        return found;
    }
    static int match(JSONArray events,int index)throws JSONException{
        String type=events.getJSONObject(index).optString("type");
        if(!"U".equals(type) && !"B".equals(type))return -1;
        int peer=neighbor(events,index);
        return peer>=0 && neighbor(events,peer)!=index?-2:peer;
    }
}
