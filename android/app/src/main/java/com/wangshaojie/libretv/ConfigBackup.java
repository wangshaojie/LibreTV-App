package com.wangshaojie.libretv;

import org.json.*;
import java.util.*;

/** Versioned, deliberately limited backup of user configuration; never copies arbitrary preferences. */
final class ConfigBackup {
    static final String FORMAT="libretv-config-v2";
    private ConfigBackup(){}
    static JSONObject export(Store store)throws JSONException{
        synchronized(Subscriptions.LOCK){
            JSONArray subscriptions=new JSONArray();
            for(String url:Subscriptions.urls(store))subscriptions.put(new JSONObject().put("url",url));
            return new JSONObject().put("format",FORMAT).put("data",new JSONObject()
                .put("sources",store.array("sources")).put("subs",subscriptions).put("preferences",store.object("preferences")));
        }
    }
    static final class Validated {
        final JSONArray sources,subscriptions;final JSONObject preferences;
        Validated(JSONArray sources,JSONArray subscriptions,JSONObject preferences){this.sources=sources;this.subscriptions=subscriptions;this.preferences=preferences;}
        void apply(Store store){store.replaceConfig(sources,subscriptions,preferences);}
    }
    static Validated parse(JSONObject root)throws JSONException{
        if(!FORMAT.equals(root.optString("format")))throw new JSONException("配置格式不支持，请重新导出");
        JSONObject data=root.getJSONObject("data");
        JSONArray rawSources=data.getJSONArray("sources"),rawSubs=data.getJSONArray("subs");
        JSONObject rawPrefs=data.getJSONObject("preferences");
        Set<String> urls=new LinkedHashSet<>();
        for(int n=0;n<rawSubs.length();n++){
            String url=Catalog.httpUrl(rawSubs.getJSONObject(n).optString("url"),null);
            if(url==null)throw new JSONException("配置中存在无效订阅地址");
            urls.add(url);
        }
        JSONArray subscriptions=new JSONArray();
        for(String url:urls)subscriptions.put(new JSONObject().put("url",url).put("id",UUID.randomUUID().toString()));
        JSONArray sources=new JSONArray();Set<String> keys=new HashSet<>();
        for(int n=0;n<rawSources.length();n++){
            JSONObject src=rawSources.getJSONObject(n);
            String url=Catalog.httpUrl(src.optString("url"),null),type=src.optString("type");
            if(url==null||(!type.equals("vod")&&!type.equals("live")))throw new JSONException("配置中存在无效片源");
            if(!keys.add(Subscriptions.typeKey(type,url)))throw new JSONException("配置中存在重复片源");
            Set<String> owners=Subscriptions.owners(src);owners.retainAll(urls);
            // Unknown/orphaned owners become local user choices to avoid data loss.
            JSONObject item=new JSONObject().put("type",type).put("url",url).put("name",src.optString("name","导入的源"))
                .put("enabled",src.optBoolean("enabled",true)).put("manual",Subscriptions.manual(src)||(!src.optBoolean("official",false)&&owners.isEmpty()))
                .put("official",src.optBoolean("official",false)).put("subscriptions",new JSONArray(owners));
            String epg=Catalog.httpUrl(src.optString("epg"),null);if(epg!=null)item.put("epg",epg);
            sources.put(item);
        }
        JSONObject prefs=new JSONObject();
        prefs.put("discover","cms".equals(rawPrefs.optString("discover"))?"cms":"douban");
        int interval=rawPrefs.optInt(Subscriptions.PREF_REFRESH,6);
        boolean valid=interval==0;for(int h:Subscriptions.REFRESH_HOURS)if(interval==h)valid=true;
        prefs.put(Subscriptions.PREF_REFRESH,valid?interval:6);
        JSONArray cats=new JSONArray();for(DoubanCategories.Cat cat:DoubanCategories.normalize(rawPrefs.optJSONArray(DoubanCategories.PREF)))cats.put(cat.json());
        if(cats.length()>0)prefs.put(DoubanCategories.PREF,cats);
        return new Validated(sources,subscriptions,prefs);
    }
}
