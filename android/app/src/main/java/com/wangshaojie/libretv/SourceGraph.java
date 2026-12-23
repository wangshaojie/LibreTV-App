package com.wangshaojie.libretv;

import java.util.*;
import org.json.*;

/** A snapshot of the usable source configuration, not of source ownership or health. */
final class SourceGraph {
    private SourceGraph(){}
    static List<JSONObject> enabled(JSONArray sources,String type){
        List<JSONObject> out=new ArrayList<>();
        for(int n=0;n<sources.length();n++){
            JSONObject s=sources.optJSONObject(n);
            if(s!=null&&type.equals(s.optString("type"))&&s.optBoolean("enabled",true)&&!s.optString("url").isEmpty())out.add(s);
        }
        return out;
    }
    static Set<String> enabledUrls(JSONArray sources,String type){
        Set<String> urls=new HashSet<>();
        for(JSONObject s:enabled(sources,type))urls.add(s.optString("url"));
        return urls;
    }
    static boolean enabled(JSONArray sources,String type,String url){
        for(JSONObject s:enabled(sources,type))if(url.equals(s.optString("url")))return true;
        return false;
    }
    /** Include order/name because a cached recommendation also contains its source label. */
    static String signature(JSONArray sources,String type){
        JSONArray graph=new JSONArray();
        for(JSONObject s:enabled(sources,type))graph.put(new JSONArray().put(s.optString("url")).put(s.optString("name")));
        return graph.toString();
    }
    static String discoverMode(JSONObject prefs){return "cms".equals(prefs.optString("discover"))?"cms":"douban";}
    static List<Catalog.Item> recommendations(JSONArray sources,JSONObject prefs,List<Catalog.Item> candidates){
        Set<String> urls=enabledUrls(sources,"vod");
        List<Catalog.Item> out=new ArrayList<>();
        boolean allowSourceFree=!"cms".equals(discoverMode(prefs));
        for(Catalog.Item item:candidates)if(item.source.isEmpty()?allowSourceFree:urls.contains(item.source))out.add(item);
        return out;
    }
}
