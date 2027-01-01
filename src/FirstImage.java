package cn.keyra.community;

import java.io.*;
import java.security.*;
import java.util.*;

/** The only writable image. Flash addresses never come from USB or a caller. */
final class FirstImage {
    static final int SIZE=0x400000, VFS=0x200000, SECTOR=4096, PACKET=1024;
    private final byte[] memory=new byte[SIZE];
    private static final byte[] ERASED=new byte[SECTOR];
    static {Arrays.fill(ERASED,(byte)0xff);}
    static final String BLANK=erased(SIZE);
    final String tag,whole;
    final List<Part> parts;
    final int total;
    interface Assets { InputStream open(String name)throws IOException; }

    static final class Part {
        final int start,size;
        final boolean invalidate;
        private Part(int lo,int hi){this(lo,hi,false);}
        private Part(int lo,int hi,boolean erase){start=lo;size=hi-lo;invalidate=erase;}
    }

    // Invalidate boot first. Include erased gaps (including old NVS), then boot last.
    static List<Part> recoveryPlan(){
        List<Part> plan=new ArrayList<>();
        plan.add(new Part(0,SECTOR,true));
        for(int lo=SECTOR;lo<SIZE;lo+=65536)plan.add(new Part(lo,Math.min(SIZE,lo+65536)));
        plan.add(new Part(0,SECTOR));
        return Collections.unmodifiableList(plan);
    }

    FirstImage(Assets assets)throws IOException{
        Arrays.fill(memory,(byte)0xff);
        load(assets,"c3-first.bin",0,1754944,FirstFiles.BASE);
        load(assets,"c3-first.vfs",VFS,SIZE-VFS,FirstFiles.VOLUME);
        if(!FirstFiles.VERSION.equals(BoardFirmware.VERSION) || (memory[0]&255)!=0xe9 ||
                memory[12]!=5 || memory[13]!=0 || (memory[3]>>4)!=2 ||
                !BoardFirmware.builds[BoardFirmware.TARGET][0][0].startsWith("/kr_"+FirstFiles.PROGRAM.substring(0,12)+"_"))
            throw new IOException("安装包与 C3 程序不一致");
        tag=hash("SHA-256",memory,0,SIZE);
        whole=check(0,SIZE);
        // High addresses first. Empty sectors (including NVS) stay untouched.
        // The boot header is a separate, final sector so an interruption is resumable.
        List<Part> plan=new ArrayList<>();
        int end=SIZE,bytes=0;
        while(end>SECTOR){
            if(empty(end-SECTOR)){end-=SECTOR;continue;}
            int lo=end-SECTOR;
            while(lo>SECTOR && end-lo<65536 && !empty(lo-SECTOR))lo-=SECTOR;
            plan.add(new Part(lo,end));bytes+=end-lo;
            end=lo;
        }
        plan.add(new Part(0,SECTOR));
        parts=Collections.unmodifiableList(plan);
        total=bytes+SECTOR;
    }
    void clear(){Arrays.fill(memory,(byte)0);}
    private boolean empty(int start){
        for(int i=start;i<start+SECTOR;i++)if(memory[i]!=(byte)0xff)return false;
        return true;
    }
    private void load(Assets assets,String name,int offset,int size,String sha)throws IOException{
        try(InputStream in=assets.open(name)){
            int pos=offset;
            while(pos<offset+size){
                int n=in.read(memory,pos,offset+size-pos);
                if(n<=0)throw new IOException("烧录包不完整");
                pos+=n;
            }
            if(in.read()!=-1 || !sha.equals(hash("SHA-256",memory,offset,size)))
                throw new IOException("烧录包校验失败");
        }
    }
    private static MessageDigest digest(String algorithm){
        try{return MessageDigest.getInstance(algorithm);}
        catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
    static String hex(byte[] data){
        String digits="0123456789abcdef";
        StringBuilder b=new StringBuilder(2*data.length);
        for(byte v:data)b.append(digits.charAt((v>>4)&15)).append(digits.charAt(v&15));
        return b.toString();
    }
    static String hash(String algorithm,byte[] data,int offset,int count){
        MessageDigest d=digest(algorithm);
        d.update(data,offset,count);
        return hex(d.digest());
    }
    // MD5 is the ROM's transfer checksum only. Package trust uses APK signing
    // and the fixed SHA-256 pins above. No user flash data is downloaded.
    String check(int offset,int size){return hash("MD5",memory,offset,size);}
    static String erased(int count){
        MessageDigest d=digest("MD5");
        for(int i=0;i<count;i+=SECTOR)d.update(ERASED,0,Math.min(count-i,SECTOR));
        return hex(d.digest());
    }
    void packet(Part part,int seq,byte[] dest){
        if(seq<0 || seq>=part.size/PACKET || dest.length!=16+PACKET)throw new IllegalArgumentException();
        if(part.invalidate){Arrays.fill(dest,16,dest.length,(byte)0xff);return;}
        System.arraycopy(memory,part.start+seq*PACKET,dest,16,PACKET);
    }
}
