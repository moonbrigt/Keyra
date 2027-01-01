package cn.keyra.community;
import android.hardware.usb.UsbManager;
import android.os.SystemClock;
import android.widget.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
class BoardUpdate {
    final BoardLink.Usb u;
    final byte[] rx = new byte[128];
    final TextView note;
    int old=-1;
    byte[][] payload;
    String step="PRE";
    boolean prompt;
    BoardUpdate(BoardLink.Usb u, TextView n,String id,Guard guard){this.u=u;this.note=n;this.id=id;this.guard=guard;}
    static void require(boolean pass)throws IOException{if(!pass)throw new IOException();}
    void send(String text)throws IOException{
        byte[] data=text.getBytes(StandardCharsets.US_ASCII);
        for(int i=0;i<data.length;i+=64){
            int len=Math.min(64,data.length-i);
            require(u.conn.bulkTransfer(u.out,data,i,len,1200)==len);
            if(i+len<data.length)SystemClock.sleep(8);
        }
    }
    String until(String end,int ms)throws IOException{
        long stop=SystemClock.elapsedRealtime()+ms;
        StringBuilder r=new StringBuilder();
        while(SystemClock.elapsedRealtime()<stop && r.length()<2400){
            int n=u.conn.bulkTransfer(u.in,rx,rx.length,220);
            if(n>0){
                r.append(new String(rx,0,n,StandardCharsets.US_ASCII));
                if(r.toString().endsWith(end))return r.toString();
            }
        }
        throw new IOException();
    }
    String call(String line)throws IOException{
        require(prompt);prompt=false;
        send(line+"\004");
        String r;try{r=until("\004>",7000);}catch(IOException e){step+="_TIME";throw e;}
        prompt=true;
        if(!r.startsWith("OK") || !r.endsWith("\004\004>")){
            step+=r.contains("MemoryError")?"_MEM":r.contains("OSError")?"_IO":r.contains("Traceback")?"_ERR":"_USB";
            throw new IOException();
        }
        return r.substring(2,r.length()-3).trim();
    }
    String hash(String p)throws IOException{
        String out=call("gc.collect();print(h('"+p+"'))");
        if(!out.equals("-") && !out.matches("[0-9a-f]{64}")){step+="_REPLY";throw new IOException();}return out;
    }
    void message(String s){if(note!=null)note.post(()->note.setText(s));}
    private String temporary()throws IOException{
        String t="/k"+UUID.randomUUID().toString().substring(0,10)+".tmp";
        require(hash(t).equals("-"));
        return t;
    }
    void stage(int i,String path,String sha)throws IOException{
        String t=temporary();
        byte[] raw=payload[i];
        call("gc.collect(); f=open('"+t+"','wb')");
        for(int j=0;j<raw.length;j+=384){
            if(j%3072==0)call("gc.collect()");
            int n=Math.min(384,raw.length-j);
            String b=android.util.Base64.encodeToString(raw,j,n,android.util.Base64.NO_WRAP);
            require(Integer.toString(n).equals(call("print(f.write(binascii.a2b_base64('"+b+"')))")));
        }
        call("f.close();os.sync();gc.collect()");
        require(hash(t).equals(sha));
        if(path.equals("/main.py")){
            String[][] before=BoardFirmware.builds[old];
            String main=before[before.length-1][1];
            require(hash(path).equals(main) && hash("/keyra-prev-"+main.substring(0,10)+".py").equals(main));
        }else require(hash(path).equals("-"));
        require(guard.allowed());
        call("os.rename('"+t+"','"+path+"');os.sync()");
        require(hash(path).equals(sha));
    }
    long free()throws IOException{
        String free=call("gc.collect();v=os.statvfs('/');print(v[0]*v[3])");
        require(free.matches("[0-9]{1,9}"));
        return Long.parseLong(free);
    }
    interface Guard {boolean allowed();}
    final String id;
    final Guard guard;
    static volatile boolean installing;
    static int index(String version){
        for(int i=0;i<BoardFirmware.versions.length;i++)if(BoardFirmware.versions[i].equals(version))return i;
        return -1;
    }
    static final class Snapshot {
        final Profile profile;
        final String version,slots,radio;
        final int count;
        final boolean key,auto,standby,offline,retrying;
        final int image;
        final String trace;
        Snapshot(BoardLink.Usb u,String expected)throws Exception{this(u::exchange,expected,null);}
        Snapshot(CarSession.Port u,String expected,TailCheck requested)throws Exception{
            profile=Profile.parse(u.exchange("KGET?"));
            require(expected.matches("[0-9A-F]{8}") && profile.id.equals(expected) && profile.kind!='P');
            String nonce=Proximity.nonce(),header="KVER/1 "+nonce+" "+expected+" KC3_DK ";
            String reply=u.exchange("KVER? "+nonce);
            require(reply.startsWith(header));
            version=reply.substring(header.length());
            image=index(version);
            require(image>=0);
            CarSession state=CarSession.parse(u.exchange("KCAR?"),requested);
            PhoneList list=state.phones;
            require(list!=null && !list.busy() && !"UNCERTAIN".equals(list.phase) && list.count>=0 && list.count<=4);
            require(state.paired==(list.count>0));
            require(state.state.matches("NO_KEY|IDLE|DISCONNECTED|CAR_NOT_FOUND|SCAN_FAILED|CONNECT_FAILED|AUTH_REJECTED|TIMEOUT|PREPARED|PREPARING|NOTIFICATION_MISSING|SERVICE_MISSING|CHARACTERISTIC_MISSING"));
            standby=state.state.equals("PREPARED") || state.state.equals("PREPARING");
            retrying=state.advertisingRetry() && !standby;
            key=state.key;auto=state.autonomous;slots=list.version;count=list.count;radio=state.board;
            offline=state.solo && state.rest && state.microScan>=3;
            if(BoardLink.supportsDiagnostics(version)){
                String tag="KD29 "+nonce+" "+expected+" ";
                String line=u.exchange("KD29? "+nonce);
                require(line.startsWith(tag) && line.substring(tag.length()).matches("[0-9A-F]{2}"));
                trace=describe(Integer.parseInt(line.substring(tag.length()),16),list.phase);
            }else trace="此版本未记录数字请求的先后顺序";
        }
        boolean same(Snapshot other){
            return profile.same(other.profile) && slots.equals(other.slots) && key==other.key && radio.equals(other.radio);
        }
    }
    static String describe(int flags,String phase){
        if(flags==0)return "本次启动后没有可用的配对连接记录";
        String result=(flags&2)==0?"未收到数字核对请求":(flags&4)==0?"收到数字请求，车机未提交确认":"车机已提交确认";
        if((flags&8)!=0){
            if((flags&16)==0)result+=" · 连接未加密";
            else if((flags&32)==0)result+=" · 未通过身份验证";
            else if((flags&64)==0)result+=" · 未完成绑定";
            else if((flags&128)==0)result+=" · 安全参数未达标";
            else result+=" · 已收到完整安全状态";
        }else result+=" · 未收到加密结果";
        return "本次启动后最近一次手机配对 · "+result;
    }
    // Dedicated recovery: no firmware, file cleanup, pairing, or configuration writes.
    void restartRadio(Snapshot before)throws Exception{
        require(before.retrying && before.image==BoardFirmware.TARGET && before.profile.id.equals(id));
        Snapshot now=new Snapshot(u,id);
        require(now.retrying && now.same(before) && now.image==before.image && !now.auto && guard.allowed());
        step="重启原板";
        try{
            send("\r\003");SystemClock.sleep(180);send("\r\001");
            until("raw REPL; CTRL-B to exit\r\n>",4800);
            prompt=true;
        }finally{
            if(prompt){send("import machine;machine.reset()\004");SystemClock.sleep(450);}
            else send("\r\002\r\004");
        }
    }
    int removed,skipped;
    boolean intact(int version,boolean backup)throws IOException{
        String[][] set=BoardFirmware.builds[version];
        for(int j=set.length-1;j>=0;j--){
            String path=backup?archiveName(set[j]):set[j][0];
            if(!hash(path).equals(set[j][1]))return false;
        }
        return true;
    }
    static String archiveName(String[] row){
        return row[0].equals("/main.py")?"/keyra-prev-"+row[1].substring(0,10)+".py":row[0];
    }
    static boolean safe(String path,int active,int keep){
        if(!path.matches("/(keyra-prev-[0-9a-f]{10}|kr_[0-9a-f]{12}_(presence|dk_codec|vehicle|tuning|handle|power|provision|rest))[.]py"))return false;
        for(int i:new int[]{active,keep,BoardFirmware.TARGET}){
            if(i<0)continue;
            for(String[] row:BoardFirmware.builds[i])if(path.equals(row[0]) || path.equals(archiveName(row)))return false;
        }
        return true;
    }
    void discard(String path,String sha)throws IOException{
        require("1".equals(call("gc.collect()\nif h('"+path+"')=='"+sha+"':\n os.remove('"+path+"')\n os.sync()\n print(1)")));
        require("-".equals(hash(path)));
    }
    // Delete in manifest order, archived main last. A retry may find a missing
    // prefix. Never follow a gap or a different digest into a partial set.
    private int verifiedStart(String[][] group)throws IOException{
        int start=group.length;
        for(int j=group.length-1;j>=0;j--){
            String actual=hash(archiveName(group[j]));
            if(actual.equals("-")){
                if(j==group.length-1)return group.length;
            }else if(group[j][1].equals(actual) && start==j+1)start=j;
            else return -1;
        }
        return start;
    }
    // During an upgrade the verified running image is the rollback version.
    // Cleanup on an up-to-date board instead keeps the newest complete backup.
    private void clean(int active)throws IOException{
        boolean upgrade=active!=BoardFirmware.TARGET;
        int keep=upgrade?active:-1;
        require(guard.allowed() && intact(active,false) && (!upgrade || intact(active,true)));
        for(int i=BoardFirmware.TARGET-1;i>=0;i--){
            if(i==keep)continue;
            String[][] group=BoardFirmware.builds[i];
            int start=verifiedStart(group);
            if(start==group.length)continue;
            if(start<0 || (start>0 && !upgrade)){skipped++;continue;}
            if(keep<0){keep=i;continue;}
            for(String[] row:group)require(safe(archiveName(row),active,keep));
            require(intact(active,false) && intact(keep,true) && guard.allowed());
            step="清理 "+BoardFirmware.versions[i];
            message(step+" 的旧程序");
            for(int j=start;j<group.length;j++){
                String[] row=group[j];
                require(guard.allowed());
                discard(archiveName(row),row[1]);
            }
            removed++;
        }
        require(intact(active,false) && (keep<0 || intact(keep,true)) && guard.allowed());
    }
    void validatePayload()throws Exception{
        String[][] files=BoardFirmware.builds[BoardFirmware.TARGET];
        require(payload!=null && files.length==9 && files.length==payload.length);
        java.security.MessageDigest md=java.security.MessageDigest.getInstance("SHA-256");
        for(int i=0;i<files.length;i++){
            byte[] bytes=payload[i];
            StringBuilder hex=new StringBuilder();
            for(byte b:md.digest(bytes))hex.append(String.format(java.util.Locale.ROOT,"%02x",b&255));
            require(bytes.length>0 && bytes.length<16384 && files[i][1].equals(hex.toString()));
        }
    }
    void run(Snapshot before)throws Exception{
        if(before.image!=BoardFirmware.TARGET)validatePayload();
        old=before.image;
        require(old>=0 && old<=BoardFirmware.TARGET && id.equals(before.profile.id));
        require(!before.standby && !before.auto && before.profile.same(u.read()) && !CarProbeService.active && guard.allowed());
        maintenance(null);
    }
    private void maintenance(BoardUpdate origin)throws IOException{
        require(guard.allowed());
        step="进入维护";
        message("正在核对板型和在用程序，请保持供电");
        try{
            send("\r\003");SystemClock.sleep(180);send("\r\001");
            String resp="raw REPL; CTRL-B to exit\r\n>";
            until(resp,4800);prompt=true;
            step="SOFT";send("\004");prompt=false;until(resp,6400);prompt=true;
            step="校验板型";
            require("True".equals(call("import sys,os,gc,hashlib,machine,binascii\nprint(sys.implementation._build=='ESP32_GENERIC_C3' and binascii.hexlify(machine.unique_id()[-4:])==b'"+id.toLowerCase(java.util.Locale.ROOT)+"')")));
            step="核对原程序";
            call("def h(p):\n if p[1:] not in os.listdir('/'):return '-'\n a=hashlib.sha256()\n buf=bytearray(512)\n with open(p,'rb') as f:\n  while True:\n   n=f.readinto(buf)\n   if not n:break\n   a.update(buf if n==512 else buf[:n])\n return binascii.hexlify(a.digest()).decode()\n");
            require("True".equals(call("import keyra_rssi;print(callable(keyra_rssi.read))")));
            if(origin!=null)restorePrevious(origin);else publish();
        }finally{
            if(prompt){send("import machine;machine.reset()\004");SystemClock.sleep(450);}
            else if(step.equals("进入维护"))send("\r\002\r\004");
            else if(!step.equals("SOFT")){send("\003\003");SystemClock.sleep(160);send("\r\002\r\004");}
        }
    }
    // Retain both complete images. The only activation step replaces main.py atomically.
    static String[] entry(int image){
        String[][] files=BoardFirmware.builds[image];
        return files[files.length-1];
    }
    void preserveEntry(int image)throws IOException{
        String[] entry=entry(image);
        String path=archiveName(entry);
        require(entry[0].equals("/main.py") && hash(entry[0]).equals(entry[1]));
        if(hash(path).equals("-")){
            // A short write must never occupy the verified backup name.
            String t=temporary();
            require(guard.allowed());
            call("gc.collect()\nwith open('/main.py','rb') as a,open('"+t+"','wb') as b:\n while True:\n  x=a.read(512)\n  if not x:break\n  b.write(x)\nos.sync()");
            require(hash(t).equals(entry[1]) && hash(entry[0]).equals(entry[1]) && hash(path).equals("-") && guard.allowed());
            call("os.rename('"+t+"','"+path+"');os.sync()");
        }
        require(intact(image,true));
    }
    private boolean newlyInstalled;
    boolean triedRestore;
    BootFailure failure;

    boolean canRestore(){
        return newlyInstalled && !triedRestore && old>=0 && old<BoardFirmware.TARGET;
    }
    // The live post-restart USB connection must also be used for the board identity check and write.
    boolean confirmFailure(CarSession.Port port){
        if(!canRestore() || !guard.allowed())return false;
        BootFailure report=BootFailure.confirm(id,port);
        if(report==null)return false;
        failure=report;
        triedRestore=true;
        return true;
    }
    boolean restoreIfFailed(BoardLink.Usb connection)throws IOException{
        if(!confirmFailure(request->connection.exchange(request,680)))return false;
        step=failure.detail()+"，复查驻车和原板";
        message(step+"。请保持供电。");
        require(guard.allowed());
        BoardUpdate restore=new BoardUpdate(connection,note,id,guard);
        restore.old=old;
        try{
            restore.maintenance(this);
        }catch(IOException interrupted){
            step=failure.detail()+" · 恢复未确认 · "+restore.step;
            throw interrupted;
        }
        step=failure.detail()+" · 重启后核对上一版";
        return true;
    }
    void restorePrevious(BoardUpdate origin)throws IOException{
        // A failed or interrupted attempt cannot be retried with the same two reports.
        require(origin!=null && origin.newlyInstalled && origin.triedRestore && origin.failure!=null
                && old==origin.old && id.equals(origin.id) && guard==origin.guard);
        origin.newlyInstalled=false;
        final int active=BoardFirmware.TARGET;
        step="核对新旧程序";
        require(old>=0 && old<active && guard.allowed());
        require(intact(active,false) && intact(old,true));
        String[] previous=entry(old);
        String[] current=entry(active);
        String from=archiveName(previous);
        require(previous[0].equals("/main.py") && !from.equals(archiveName(current)));
        step="保留启动失败的程序";
        preserveEntry(active);
        step="恢复 "+BoardFirmware.versions[old];
        message("新版启动失败，正在恢复 "+BoardFirmware.versions[old]+"。请保持供电。");
        require(hash("/main.py").equals(current[1]) && hash(from).equals(previous[1]) && guard.allowed());
        call("os.rename('"+from+"','/main.py');os.sync()");
        step="回读上一版文件";
        require(intact(old,false) && intact(active,true));
        message("已核对上一版文件，等待 C3 重启。");
    }

    void publish()throws IOException{
        require(intact(old,false) && guard.allowed());
        if(old==BoardFirmware.TARGET){
            step="检查旧版本";
            clean(old);
            return;
        }
        int target=BoardFirmware.TARGET;
        String[][] next=BoardFirmware.builds[target];
        // Catch conflicting files (including the recovery path) before any
        // deletion. Exact files from an interrupted attempt are reusable.
        step="核对新版文件";
        for(String[] row:next){
            String found=hash(archiveName(row));
            require(found.equals("-") || found.equals(row[1]));
        }
        step="备份并核对当前固件";
        message("正在"+step+"，请保持供电");
        preserveEntry(old);
        step="清理更早的固件";
        clean(old);
        step="清理后空间不足，未写入新版";
        require(free()>180000);
        String sha=entry(old)[1];
        for(int i=0;i<next.length;i++){
            step="写入 "+(i+1)+"/"+next.length;
            String[] row=next[i];
            message("已保留上一版 · "+step+"，请勿断电");
            String existing=hash(row[0]);
            if(existing.equals(row[1]))continue;
            if(i==next.length-1){
                require(row[0].equals("/main.py") && existing.equals(sha) && intact(old,true));
                for(int j=0;j<i;j++)require(hash(next[j][0]).equals(next[j][1]));
            }else require(existing.equals("-"));
            require(guard.allowed());
            stage(i,row[0],row[1]);
        }
        step="复核新旧程序";
        require(intact(target,false) && intact(old,true));
        newlyInstalled=true;
        message("文件校验完成，等待 C3 重启");
    }
}
