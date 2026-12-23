package com.wangshaojie.libretv;

import android.net.Uri;
import java.util.*;
import java.io.IOException;
import org.json.*;

@androidx.media3.common.util.UnstableApi
final class Discover {
    static String key(String type,String tag){return "discover:"+type+":"+tag;}
    /** Filter old cache entries even if they predate source-change invalidation. */
    static List<Catalog.Item> cached(Store store,String type,String tag){return eligible(store,store.cached(key(type,tag)));}
    /** Recheck at consumption time, e.g. as a queued UI callback runs. */
    static List<Catalog.Item> eligible(Store store,List<Catalog.Item> cards){
        synchronized(Subscriptions.LOCK){return SourceGraph.recommendations(store.array("sources"),store.object("preferences"),cards);}
    }
    static boolean enabled(Store store,String type,String url){return SourceGraph.enabled(store.array("sources"),type,url);}
    static List<Catalog.Item> load(Store store,String type,String tag,int offset)throws Exception{
        final JSONArray sources;
        final JSONObject prefs;
        final String signature,mode;
        final List<Catalog.Item> cached;
        synchronized(Subscriptions.LOCK){
            sources=store.array("sources");prefs=store.object("preferences");signature=SourceGraph.signature(sources,"vod");mode=SourceGraph.discoverMode(prefs);
            cached=SourceGraph.recommendations(sources,prefs,store.cached(key(type,tag)));
            if(offset==0&&!cached.isEmpty()&&System.currentTimeMillis()-store.object(key(type,tag)).optLong("time")<10*60*1000)return cached;
        }
        Map<String,String> headers=new HashMap<>();headers.put("User-Agent",Net.BROWSER_UA);headers.put("Referer","https://movie.douban.com/");headers.put("Accept","application/json");
        if(!mode.equals("cms"))try{
            List<Catalog.Item> result=Catalog.recommendations(Net.get("https://movie.douban.com/j/search_subjects?type="+type+"&tag="+Uri.encode(tag)+"&sort=recommend&page_limit=24&page_start="+offset,headers),type);
            if(!result.isEmpty())return finish(store,type,tag,offset,signature,mode,result,true);
        }catch(Exception e){if(Thread.currentThread().isInterrupted())throw e;}
        if(offset>0)return Collections.emptyList();
        List<Catalog.Item> fallback=new ArrayList<>();int tried=0;
        for(JSONObject s:SourceGraph.enabled(sources,"vod")){
            if(tried>=3||uniqueSources(eligible(store,fallback)).size()>=16)break;
            String url=s.optString("url");
            if(!enabled(store,"vod",url))continue;
            tried++;
            try{
                List<Catalog.Item> list=Catalog.search(Net.get(MainActivity.cmsUrl(url,"videolist",null,null)),url,s.optString("name"));
                if(!enabled(store,"vod",url))continue;
                // Preserve duplicate titles from different sources until filtering
                // against the latest graph. Otherwise a disabled A can hide enabled B.
                Set<String> localSeen=new HashSet<>();int count=0;
                for(Catalog.Item item:list){boolean tv=item.category.contains("剧")||item.remarks.contains("集");if(type.equals("tv")!=tv)continue;if(localSeen.add(Catalog.titleKey(item.title))){fallback.add(item);if(++count>=16)break;}}
            }catch(Exception e){if(Thread.currentThread().isInterrupted())throw e;}
        }
        List<Catalog.Item> result=finish(store,type,tag,offset,signature,mode,fallback,true);
        if(result.isEmpty())result=finish(store,type,tag,offset,signature,mode,cached,false);
        if(result.isEmpty())throw new IOException("推荐暂未加载成功，可重试或直接搜索片名");
        return result;
    }
    private static List<Catalog.Item> uniqueSources(List<Catalog.Item> cards){
        Set<String> seen=new HashSet<>();List<Catalog.Item> out=new ArrayList<>();
        for(Catalog.Item item:cards){if(seen.add(Catalog.titleKey(item.title)))out.add(item);if(out.size()>=16)break;}
        return out;
    }
    private static List<Catalog.Item> finish(Store store,String type,String tag,int offset,String signature,String mode,List<Catalog.Item> cards,boolean write){
        synchronized(Subscriptions.LOCK){
            JSONArray now=store.array("sources");JSONObject prefs=store.object("preferences");
            List<Catalog.Item> result=SourceGraph.recommendations(now,prefs,cards);
            boolean hasSource=false;
            for(Catalog.Item item:result)if(!item.source.isEmpty()){hasSource=true;break;}
            if(hasSource)result=uniqueSources(result);
            // An old in-flight request must never recreate a cache removed by a source/mode change.
            if(write&&offset==0&&!result.isEmpty()&&signature.equals(SourceGraph.signature(now,"vod"))&&mode.equals(SourceGraph.discoverMode(prefs)))store.cache(key(type,tag),result);
            return result;
        }
    }
}
