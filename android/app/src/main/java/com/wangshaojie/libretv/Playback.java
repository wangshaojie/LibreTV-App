package com.wangshaojie.libretv;

import android.content.*;
import java.io.*;
import java.util.*;
import org.json.*;

@androidx.media3.common.util.UnstableApi
final class Playback {
    static void open(Context context,List<Catalog.Item> items,int index){open(context,items,index,false);}
    /** expandSeries=true：先用这一集立即开播，播放页后台再补全整部剧的剧集列表。 */
    static void open(Context context,List<Catalog.Item> items,int index,boolean expandSeries){
        try{
            String file=storePlaylist(context,items);
            Intent intent=new Intent(context,PlayerActivity.class).putExtra("playlistFile",file).putExtra("index",index);
            if(expandSeries)intent.putExtra("expandSeries",true);
            context.startActivity(intent);
        }catch(Exception e){Ui.message(context,"无法打开播放器："+e.getMessage());}
    }
    static String storePlaylist(Context context,List<Catalog.Item> items)throws Exception{
        JSONArray json=new JSONArray();for(Catalog.Item item:items){JSONObject compact=item.json();compact.remove("summary");json.put(compact);}
        byte[] body=json.toString().getBytes("UTF-8");if(body.length>20*1024*1024)throw new IOException("播放列表过大");
        File file=new File(context.getCacheDir(),"play-"+UUID.randomUUID()+".json");
        try(OutputStream out=new FileOutputStream(file)){out.write(body);}catch(IOException e){file.delete();throw e;}
        return file.getName();
    }
    static void deletePlaylist(Context context,String name){
        if(name!=null&&name.startsWith("play-")&&name.endsWith(".json")&&!name.contains("/")&&!name.contains("\\"))new File(context.getCacheDir(),name).delete();
    }
    static String read(Context context,String name)throws IOException{
        File file=new File(context.getCacheDir(),name);if(!file.getCanonicalFile().getParentFile().equals(context.getCacheDir().getCanonicalFile()))throw new IOException("无效播放列表");try(InputStream in=new FileInputStream(file);ByteArrayOutputStream out=new ByteArrayOutputStream()){byte[] b=new byte[4096];int n;while((n=in.read(b))!=-1){if(out.size()+n>20*1024*1024)throw new IOException("播放列表过大");out.write(b,0,n);}return out.toString("UTF-8");}
    }
}
