package cn.keyra.community;

import android.content.*;
import android.database.*;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.*;

/** Read-only URI grants for verified app downloads only. Never maps arbitrary paths. */
public final class UpdateFile extends ContentProvider {
    static final String AUTH=AppRelease.PACKAGE+".updates";
    static final String MIME="application/vnd.android.package-archive";
    static Uri uri(File f){return new Uri.Builder().scheme("content").authority(AUTH).appendPath(f.getName()).build();}
    @Override public boolean onCreate(){return true;}
    static String name(Uri u){
        String name=u.getLastPathSegment();
        if(!"content".equals(u.getScheme()) || !AUTH.equals(u.getAuthority()) || u.getPathSegments().size()!=1
                || name==null || !name.matches("[a-f0-9]{64}\\.apk"))throw new IllegalArgumentException("file");
        return name;
    }
    private File file(Uri u){return new File(new File(getContext().getCacheDir(),"keyra-ota"),name(u));}
    @Override public String getType(Uri uri){name(uri);return MIME;}
    @Override public ParcelFileDescriptor openFile(Uri uri,String mode)throws FileNotFoundException{
        if(!"r".equals(mode))throw new FileNotFoundException("read only");
        return ParcelFileDescriptor.open(file(uri),ParcelFileDescriptor.MODE_READ_ONLY);
    }
    @Override public Cursor query(Uri uri,String[] columns,String where,String[] args,String order){
        File f=file(uri);
        if(columns==null)columns=new String[]{OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE};
        MatrixCursor c=new MatrixCursor(columns);
        MatrixCursor.RowBuilder row=c.newRow();
        for(String key:columns){
            if(OpenableColumns.DISPLAY_NAME.equals(key))row.add("Keyra.apk");
            else if(OpenableColumns.SIZE.equals(key))row.add(f.length());
            else row.add(null);
        }
        return c;
    }
    @Override public Uri insert(Uri u,ContentValues values){throw new UnsupportedOperationException();}
    @Override public int update(Uri u,ContentValues values,String where,String[] args){throw new UnsupportedOperationException();}
    @Override public int delete(Uri u,String where,String[] args){throw new UnsupportedOperationException();}
}
