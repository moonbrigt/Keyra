package cn.keyra.community;

import java.io.IOException;

/** Guarded initial provisioning and same-board recovery. Checking, confirming and accepting a boot
 * are separate actions. A saved checkpoint never authorizes a write. */
final class FirstFlash {
    interface Host {
        String bound();
        void guard(boolean refresh)throws IOException;
        int checkpoint(String key);
        void save(String key,int index)throws IOException;
        void pending(String key,String id)throws IOException;
        void progress(String text);
    }
    static final class Ticket {
        final String id,key,attached,contents;
        final FirstImage approvedImage;
        final int from,revision;
        final boolean recovery;
        private Ticket(C3Rom.Chip chip,FirstImage image,String original,String signature,int step,boolean recover){
            recovery=recover;
            id=chip.id;revision=chip.revision;key=(recovery?"recover-":"")+chip.stamp+"-"+image.tag;
            attached=original;contents=signature;from=step;approvedImage=image;
        }
        boolean matches(Ticket read){
            return read!=null && read.id.equals(id) && read.key.equals(key) && read.from==from &&
                    attached.equals(read.attached) && contents.equals(read.contents);
        }
        boolean resume(){return recovery?from>0:!FirstImage.BLANK.equals(contents);}
    }
    interface Source {FirstImage load(C3Rom.Chip chip,boolean empty)throws IOException;}
    private final Source source;
    private final boolean recovery;
    private java.util.List<FirstImage.Part> parts;
    private FirstImage image;
    private final Host host;
    private final C3Rom rom;
    private String original;
    boolean started,verified;
    FirstFlash(Host host,FirstImage image,C3Rom.Port port){
        this(host,(chip,empty)->image,port);
    }
    FirstFlash(Host host,Source source,C3Rom.Port port){
        this(host,source,port,false);
    }
    FirstFlash(Host host,Source source,C3Rom.Port port,boolean recovery){
        this.recovery=recovery;
        this.host=host;this.source=source;rom=new C3Rom(port);
    }
    private void guard(boolean force)throws IOException{
        host.guard(force);
        if(!original.equals(host.bound()))throw changed();
    }
    private static IOException changed(){return new IOException("连接、绑定或板上内容已变化，请重新检查");}
    private static IOException occupied(){
        return new IOException("板上有未核实的数据，已停止。已有 Keyra 请用「C3 更新与配对诊断」。");
    }
    void discardPreview(){if(image!=null)image.clear();}
    Ticket inspect()throws IOException{
        original=host.bound();
        guard(true);
        C3Rom.Chip chip=rom.connect(original,recovery);
        guard(true);
        host.progress("正在核对整板内容，请保持停车和供电…");
        String sum=rom.checksum(0,FirstImage.SIZE);
        guard(true);
        image=source.load(chip,sum.equals(FirstImage.BLANK));
        guard(true);
        int from=0;
        parts=recovery?FirstImage.recoveryPlan():image.parts;
        String key=(recovery?"recover-":"")+chip.stamp+"-"+image.tag;
        if(recovery){
            from=recovered(host.checkpoint(key),sum);
        }else if(!sum.equals(FirstImage.BLANK)){
            int saved=host.checkpoint(key);
            if(saved<0 || saved>=image.parts.size())throw occupied();
            if(sum.equals(image.whole)){
                if(saved!=image.parts.size()-1)throw occupied();
                from=image.parts.size();
            }else{
                host.progress("正在核对上次中断的位置…");
                from=resume(saved);
            }
        }
        guard(true);
        return new Ticket(chip,image,original,sum,from,recovery);
    }
    // A checkpoint alone never proves a byte. Ignore any unverified prefix,
    // then show a new full-erase preview instead of attempting a partial boot.
    private int recovered(int saved,String sum)throws IOException{
        if(saved<0 || saved>=parts.size())return 0;
        if(saved==parts.size()-1 && image.whole.equals(sum))return parts.size();
        if(!FirstImage.erased(FirstImage.SECTOR).equals(rom.checksum(0,FirstImage.SECTOR)))return 0;
        if(saved==0)return 1;
        guard(true);
        int n=parts.get(saved).start-FirstImage.SECTOR;
        if(saved==parts.size()-1)n=FirstImage.SIZE-FirstImage.SECTOR;
        if(n>0 && !image.check(FirstImage.SECTOR,n).equals(rom.checksum(FirstImage.SECTOR,n)))return 0;
        return saved;
    }
    private int resume(int saved)throws IOException{
        // Check the complete complement of the last region. Older regions must
        // match the exact image and everything not started must still be blank.
        FirstImage.Part part=image.parts.get(saved);
        int high=part.start+part.size;
        guard(true);
        if(part.start>0 && !rom.checksum(0,part.start).equals(FirstImage.erased(part.start)))throw occupied();
        guard(true);
        if(high<FirstImage.SIZE && !rom.checksum(high,FirstImage.SIZE-high).equals(image.check(high,FirstImage.SIZE-high)))
            throw occupied();
        guard(true);
        String here=rom.checksum(part.start,part.size);
        if(here.equals(image.check(part.start,part.size)))return saved+1;
        if(here.equals(FirstImage.erased(part.size)))return saved;
        // A power cut may leave a prefix of complete packets or flash pages.
        // Compare against the signed package only. Never read back user bytes.
        boolean gap=false;
        for(int at=part.start;at<high;at+=FirstImage.PACKET){
            guard(false);
            String packet=rom.checksum(at,FirstImage.PACKET);
            if(!gap && packet.equals(image.check(at,FirstImage.PACKET)))continue;
            if(packet.equals(FirstImage.erased(FirstImage.PACKET))){gap=true;continue;}
            if(gap)throw occupied();
            for(int page=at;page<at+FirstImage.PACKET;page+=256){
                String p=rom.checksum(page,256);
                if(!gap && p.equals(image.check(page,256)))continue;
                if(!p.equals(FirstImage.erased(256)))throw occupied();
                gap=true;
            }
        }
        return saved;
    }
    void install(Ticket approval)throws IOException{
        if(approval==null || recovery!=approval.recovery || !approval.attached.equals(host.bound()))throw changed();
        Ticket now=inspect();
        if(!approval.matches(now))throw changed();
        int written=0;
        for(int index=0;index<parts.size();index++){
            FirstImage.Part part=parts.get(index);
            if(index>=now.from){
                guard(true);
                host.save(now.key,index);
                if(part.start==0 && !part.invalidate){
                    host.progress("复核程序和文件，准备写入启动入口…");
                    int n=FirstImage.SIZE-FirstImage.SECTOR;
                    boolean bodyOk=image.check(FirstImage.SECTOR,n).equals(rom.checksum(FirstImage.SECTOR,n));
                    boolean empty=FirstImage.erased(FirstImage.SECTOR).equals(rom.checksum(0,FirstImage.SECTOR));
                    if(!bodyOk || !(empty || (!recovery && isResumingBoot(now,index))))throw new IOException("启动前完整性检查未通过");
                }
                guard(true);
                started=true;
                host.progress((recovery?"正在擦除并重烧 ":"正在写入 ")+(written*100/(recovery?FirstImage.SIZE+FirstImage.SECTOR:image.total))+"% · 请勿拔线");
                rom.begin(part);
                for(int seq=0;seq<part.size/FirstImage.PACKET;seq++){
                    guard(false);
                    rom.next(image);
                }
                guard(true);
                if(!rom.checksum(part.start,part.size).equals(part.invalidate?FirstImage.erased(part.size):image.check(part.start,part.size)))
                    throw new IOException("分段回读不一致，已停止写入");
            }
            written+=part.size;
        }
        guard(true);
        host.progress("正在核对完整的 4 MB 闪存…");
        if(!image.whole.equals(rom.checksum(0,FirstImage.SIZE)))throw new IOException("整板回读未通过");
        guard(true);
        host.pending(now.key,now.id);
        verified=true;
        host.progress("写入已核对，等待 C3 启动…");
        // A USB reset can interrupt the last acknowledgement. Only a subsequent
        // live Keyra version/empty-state response can complete the operation.
        if(now.from<parts.size() || recovery){guard(true);rom.restart();}
    }
    private boolean isResumingBoot(Ticket ticket,int index)throws IOException{
        return ticket.from==index && ticket.resume() && resume(index)==index;
    }
}
