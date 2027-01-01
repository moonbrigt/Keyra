package cn.keyra.community;

import android.content.Context;
import android.content.pm.*;
import android.os.Build;
import java.io.*;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import javax.net.ssl.HttpsURLConnection;
import org.json.*;

/** The app channel is independent of firmware distribution. Metadata never chooses a host. */
final class AppRelease {
    static final String SITE="";
    static final String PACKAGE="cn.keyra.community";
    final int code,bytes;
    final String version,digest,notes;
    AppRelease(String json)throws IOException{
        try{
            JSONTokener parser=new JSONTokener(json);
            JSONObject o=(JSONObject)parser.nextValue();
            code=o.getInt("versionCode");bytes=o.getInt("bytes");
            version=o.getString("versionName");digest=o.getString("sha256");notes=o.getString("notes").trim();
            if(parser.nextClean()!=0 || !PACKAGE.equals(o.getString("package")) || !"community".equals(o.getString("channel"))
                    || !(o.get("versionCode") instanceof Integer) || !(o.get("bytes") instanceof Integer)
                    || code<1 || bytes<1 || bytes>32*1024*1024 || !version.matches("[0-9]{1,3}(\\.[0-9]{1,4}){2}-community")
                    || !digest.matches("[a-f0-9]{64}") || notes.isEmpty() || notes.length()>1600)
                throw new JSONException("format");
        }catch(JSONException | RuntimeException bad){throw new IOException("更新清单无效，请稍后重试");}
    }
    String fileName(){return "Keyra-"+version+".apk";}
    static HttpsURLConnection open(String file)throws IOException{
        if(!SITE.startsWith("https://") || !SITE.endsWith("/"))throw new IOException("社区版未配置更新源");
        HttpsURLConnection c=(HttpsURLConnection)new URL(SITE+file).openConnection();
        c.setConnectTimeout(10000);c.setReadTimeout(20000);c.setUseCaches(false);
        c.setInstanceFollowRedirects(false);c.setRequestProperty("Accept-Encoding","identity");
        try{
            int status=c.getResponseCode();
            if(status!=200)throw new IOException("更新服务暂不可用（"+status+"）");
            return c;
        }catch(IOException failure){c.disconnect();throw failure;}
    }
    static AppRelease latest()throws IOException{
        HttpsURLConnection conn=open("latest.json");
        try(InputStream in=conn.getInputStream()){
            ByteArrayOutputStream data=new ByteArrayOutputStream();
            byte[] buf=new byte[2048];
            for(int n;(n=in.read(buf))!=-1;){
                if(data.size()+n>16384)throw new IOException("更新清单过大");
                data.write(buf,0,n);
            }
            return new AppRelease(new String(data.toByteArray(),StandardCharsets.UTF_8));
        }finally{conn.disconnect();}
    }
    static int flags(){return Build.VERSION.SDK_INT>=28?PackageManager.GET_SIGNING_CERTIFICATES:PackageManager.GET_SIGNATURES;}
    // Some framework versions only collect certificates for an APK file if
    // GET_SIGNATURES is present. On API 28+ still trust only the current signer.
    static int archiveFlags(){return flags() | PackageManager.GET_SIGNATURES;}
    static long number(PackageInfo p){return Build.VERSION.SDK_INT>=28?p.getLongVersionCode():p.versionCode;}
    static Signature[] certs(PackageInfo p){
        if(Build.VERSION.SDK_INT<28)return p.signatures;
        return p.signingInfo==null?null:p.signingInfo.getApkContentsSigners();
    }
    static boolean sameSigner(Signature[] current,Signature[] received){
        return current!=null && received!=null && current.length==1 && received.length==1
                && current[0]!=null && current[0].equals(received[0]);
    }
    void verify(Context context,File file)throws Exception{
        PackageManager pm=context.getPackageManager();
        PackageInfo installed=pm.getPackageInfo(context.getPackageName(),flags());
        PackageInfo next=pm.getPackageArchiveInfo(file.getAbsolutePath(),archiveFlags());
        if(next==null || !PACKAGE.equals(next.packageName) || !PACKAGE.equals(installed.packageName)
                || !version.equals(next.versionName) || code!=number(next) || code<=number(installed))
            throw new IOException("安装包与目标应用或版本不符，已停止");
        Signature[] current=certs(installed),received=certs(next);
        if(current==null || received==null || current.length==0 || received.length==0)
            throw new IOException("无法读取应用或安装包签名，已停止");
        if(!sameSigner(current,received))throw new IOException("安装包签名与当前应用不一致，已停止");
    }
    interface Progress {void show(int percent);}
    void transfer(InputStream in,OutputStream out,Progress progress)throws Exception{
        MessageDigest hash=MessageDigest.getInstance("SHA-256");
        int total=0,previous=-1;
        byte[] buf=new byte[16384];
        for(int n;(n=in.read(buf))!=-1;){
            total+=n;
            if(total>bytes)throw new IOException("安装包大小不符");
            if(Thread.currentThread().isInterrupted())throw new InterruptedIOException();
            out.write(buf,0,n);hash.update(buf,0,n);
            int percent=(int)(100L*total/bytes);
            if(percent!=previous){progress.show(percent);previous=percent;}
        }
        if(total!=bytes)throw new IOException("下载未完成，请重试");
        StringBuilder hex=new StringBuilder();
        for(byte b:hash.digest())hex.append(Integer.toHexString((b&255)+256).substring(1));
        if(!digest.contentEquals(hex))throw new IOException("安装包校验失败，请重新下载");
    }
    synchronized static File download(Context c,AppRelease r,Progress progress)throws Exception{
        File dir=new File(c.getCacheDir(),"keyra-ota");
        if(!dir.isDirectory() && !dir.mkdirs())throw new IOException("无法创建下载目录");
        File part=File.createTempFile("incoming-",".apk",dir),verified=new File(dir,r.digest+".apk");
        try{
            HttpsURLConnection conn=open(r.fileName());
            try(InputStream in=conn.getInputStream();FileOutputStream out=new FileOutputStream(part)){
                r.transfer(in,out,progress);out.getFD().sync();
            }finally{conn.disconnect();}
            r.verify(c,part);
            if(!part.renameTo(verified))throw new IOException("无法保存已校验的安装包");
            return verified;
        }finally{if(part.exists())part.delete();}
    }
}
