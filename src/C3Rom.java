package cn.keyra.community;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Native C3 ROM only. No stub, memory downloads, file browser or raw command API. */
final class C3Rom {
    interface Port {
        long now();
        int read(byte[] packet,int timeout)throws IOException;
        int write(byte[] frame,int offset,int count,int timeout)throws IOException;
    }
    private static final int BEGIN=2,DATA=3,END=4,SYNC=8,WRITE_REG=9,READ_REG=10,
            PARAMS=11,ATTACH=13,MD5=19,SECURITY=20;
    private static final int SPI=0x60002000, CMD=SPI, USER=SPI+0x18, USER2=SPI+0x20,
            RD_LEN=SPI+0x28, W0=SPI+0x58;
    private static final int MAC_LO=0x60008844, MAC_HI=0x60008848, REV_LO=0x60008850, REV_HI=0x60008858;
    private final Port port;
    private final byte[] rx=new byte[64],reply=new byte[96];
    private final byte[] tx=new byte[2*(8+16+FirstImage.PACKET)+2], payload=new byte[16+FirstImage.PACKET];
    private int pos,count,encoded;
    private boolean active;
    private int expected=-1,seq;
    C3Rom(Port port){this.port=port;}

    static final class Chip {
        final String id,stamp;
        final int revision;
        private Chip(int low,int high,int rev){
            id=String.format(Locale.US,"%08X",low);
            revision=rev;
            byte[] physical=words(low,high&65535,rev);
            stamp=FirstImage.hash("SHA-256",physical,0,physical.length);
        }
    }
    private static void put(byte[] body,int offset,int value){
        for(int i=0;i<4;i++)body[offset+i]=(byte)(value>>>(8*i));
    }
    private static byte[] words(int... data){
        byte[] bytes=new byte[4*data.length];
        for(int i=0;i<data.length;i++)put(bytes,4*i,data[i]);
        return bytes;
    }
    private int integer(int start){
        int v=0;
        for(int i=0;i<4;i++)v|=(reply[start+i]&255)<<(8*i);
        return v;
    }
    private void stuff(int value){
        int v=value&255;
        if(v==0xc0 || v==0xdb){
            tx[encoded++]=(byte)0xdb;
            v=v==0xc0?0xdc:0xdd;
        }
        tx[encoded++]=(byte)v;
    }
    private static IOException bad(){return new IOException("C3 应答异常，请重新进入烧录模式再检查");}
    private static IOException timeout(){return new IOException("USB 通信超时，请检查数据线和烧录模式");}
    private int frame(long deadline)throws IOException{
        boolean inside=false,escaped=false;
        int size=0;
        while(port.now()<deadline){
            if(pos>=count){
                count=port.read(rx,(int)Math.max(1,Math.min(350,deadline-port.now())));
                pos=0;
                if(count<=0)continue;
                if(count>rx.length)throw bad();
            }
            int v=rx[pos++]&255;
            if(!inside){
                if(v==0xc0)inside=true;
                continue;
            }
            if(escaped){
                if(v!=0xdc && v!=0xdd)throw bad();
                v=v==0xdc?0xc0:0xdb;escaped=false;
            }else if(v==0xdb){escaped=true;continue;}
            else if(v==0xc0){
                if(size==0)continue;
                return size;
            }
            if(size>=reply.length)throw bad();
            reply[size++]=(byte)v;
        }
        throw timeout();
    }
    private int cmd(int op,byte[] data,int checksum,int response,int ms)throws IOException{
        encoded=0;
        tx[encoded++]=(byte)0xc0;
        stuff(0);stuff(op);stuff(data.length);stuff(data.length>>8);
        for(int i=0;i<4;i++)stuff(checksum>>>(8*i));
        for(byte c:data)stuff(c);
        tx[encoded++]=(byte)0xc0;
        long until=port.now()+ms;
        for(int offset=0;offset<encoded;){
            long left=until-port.now();
            if(left<=0)throw timeout();
            int remaining=encoded-offset;
            int n=port.write(tx,offset,remaining,(int)Math.min(1200,left));
            if(n<1 || n>remaining)throw new IOException("USB 发送中断，请重新检查");
            offset+=n;
        }
        for(int i=0;i<9;i++){
            int n=frame(until);
            if(n<12 || reply[0]!=1 || ((reply[2]&255)|((reply[3]&255)<<8))!=n-8)throw bad();
            // A ROM SYNC normally produces eight replies, possibly sharing USB packets.
            if(reply[1]==SYNC && op==SECURITY && n==12 && reply[8]==0)continue;
            if(reply[1]!=op || n!=12+response || reply[n-4]!=0)throw bad();
            return integer(4);
        }
        throw bad();
    }
    private int command(int op,int... args)throws IOException{
        return cmd(op,words(args),0,0,2400);
    }
    private int register(int address)throws IOException{
        if(address!=CMD && address!=USER && address!=USER2 && address!=RD_LEN && address!=W0 &&
                address!=MAC_LO && address!=MAC_HI && address!=REV_LO && address!=REV_HI)throw bad();
        return command(READ_REG,address);
    }
    // Only the volatile SPI1 registers needed to issue JEDEC RDID (0x9f).
    private void spi(int address,int value)throws IOException{
        if(address!=USER && address!=USER2 && address!=RD_LEN && address!=W0 &&
                !(address==CMD && value==(1<<18)))throw bad();
        command(WRITE_REG,address,value,-1,0);
    }
    private void capacity()throws IOException{
        int u=register(USER),u2=register(USER2),len=register(RD_LEN),buffer=register(W0);
        try{
            spi(RD_LEN,23);spi(USER,0x90000000);spi(USER2,0x7000009f);spi(W0,0);spi(CMD,1<<18);
            for(int i=0;i<10;i++){
                if((register(CMD)&(1<<18))!=0)continue;
                int id=register(W0),vendor=id&255,cap=(id>>>16)&255;
                if(vendor==0 || vendor==255 || (cap!=0x16 && cap!=0x36))
                    throw new IOException("未确认 4 MB 闪存，已停止");
                return;
            }
            throw new IOException("未读到闪存容量");
        }finally{spi(USER,u);spi(USER2,u2);spi(RD_LEN,len);spi(W0,buffer);}
    }
    Chip connect(String bound)throws IOException{return connect(bound,false);}
    Chip connect(String bound,boolean recovery)throws IOException{
        if(active)throw bad();
        byte[] sync=new byte[36];
        sync[0]=7;sync[1]=7;sync[2]=18;sync[3]=32;Arrays.fill(sync,4,36,(byte)0x55);
        try{cmd(SYNC,sync,0,0,1800);}
        catch(IOException e){throw new IOException("未进入烧录模式。按住 BOOT 接入 USB，插好再松开。");}
        cmd(SECURITY,new byte[0],0,20,2400);
        if(integer(20)!=5)throw new IOException("仅支持 ESP32-C3 开发板");
        if((integer(8)&0x3f)!=0 || reply[12]!=0)throw protectedChip();
        for(int i=13;i<19;i++)if(reply[i]!=0)throw protectedChip();
        int revHi=register(REV_HI),revLo=register(REV_LO);
        int revision=((revHi>>>24)&3)*100+((revHi>>>23)&1)*8+((revLo>>>18)&7);
        if(revision<3 || revision>199)throw new IOException("C3 芯片修订版不适用");
        int low=register(MAC_LO),high=register(MAC_HI);
        if(low==0 || low==-1 || (high&0x100)!=0)throw new IOException("无法核实 C3 板号");
        Chip chip=new Chip(low,high,revision);
        if(recovery && !chip.id.equals(bound))throw new IOException("仅可恢复车机已绑定的原板，板号不符");
        if(!recovery && chip.id.equals(bound))throw new IOException("这是车机已绑定的板子，请使用原板更新");
        command(ATTACH,0,0);
        capacity();
        command(PARAMS,0,FirstImage.SIZE,65536,4096,256,65535);
        active=true;
        return chip;
    }
    private static IOException protectedChip(){return new IOException("板子已启用保护或配置了密钥，不能首次烧录");}

    String checksum(int start,int size)throws IOException{
        if(!active || start<0 || size<=0 || start>FirstImage.SIZE-size || expected>=0)throw bad();
        cmd(MD5,words(start,size,0,0),0,32,2500+size/256);
        String result=new String(reply,8,32,StandardCharsets.US_ASCII).toLowerCase(Locale.US);
        if(!result.matches("[0-9a-f]{32}"))throw bad();
        return result;
    }
    private FirstImage.Part writing;
    void begin(FirstImage.Part part)throws IOException{
        if(!active || expected>=0)throw bad();
        int count=part.size/FirstImage.PACKET;
        cmd(BEGIN,words(part.size,count,FirstImage.PACKET,part.start,0),0,0,8000);
        expected=count;seq=0;writing=part;
    }
    void next(FirstImage volume)throws IOException{
        if(!active || expected<=seq)throw bad();
        put(payload,0,FirstImage.PACKET);put(payload,4,seq);
        volume.packet(writing,seq,payload);
        int check=0xef;
        for(int j=16;j<payload.length;j++)check^=payload[j]&255;
        cmd(DATA,payload,check,0,2400);
        if(++seq==expected)expected=-1;
    }
    void restart()throws IOException{
        if(!active || expected!=-1)throw bad();
        active=false;
        command(END,0);
    }
}
