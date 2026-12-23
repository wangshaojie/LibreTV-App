package com.wangshaojie.libretv;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import org.json.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class ConfigImportTest {
    private static JSONObject source(String url)throws JSONException{return new JSONObject().put("name","自定义源").put("url",url);}
    private static Store seeded()throws JSONException{
        Store store=new Store(new StoreHistoryTest.MemPrefs());
        store.put("sources",new JSONArray().put(source("https://example.invalid/old").put("type","vod")));
        store.putObject("preferences",new JSONObject().put("discover","cms").put("private-marker",true));
        Subscriptions.add(store,"https://example.invalid/sub");
        Catalog.Item item=new Catalog.Item();item.url="https://example.invalid/video";item.title="保留";
        store.remember(item,5432);store.toggleFavorite(item);store.searchHistory("local-history");
        return store;
    }
    private static void assertViewingData(Store store){
        assertEquals(1,store.array("favorites").length());
        assertEquals(1,store.array("history").length());
        assertEquals(5432,store.position("https://example.invalid/video"));
        assertEquals("local-history",store.array("searches").optString(0));
    }
    @Test public void legacySourceOnlyPreservesViewingDataSubscriptionsAndPreferences()throws Exception{
        Store store=seeded();
        JSONObject root=new JSONObject().put("version",1)
            .put("sources",new JSONArray().put(source("https://example.invalid/new").put("enabled",false)
                .put("official",true).put("subscriptions",new JSONArray().put("https://attacker.invalid")).put("token","injected")))
            .put("liveSources",new JSONArray().put(source("https://example.invalid/list.m3u").put("epg","https://example.invalid/list.xml")))
            .put("favorites",new JSONArray()).put("history",new JSONArray()).put("positions",new JSONObject())
            .put("preferences",new JSONObject().put("discover","douban"));
        ConfigImport.Plan plan=ConfigImport.parse(root.toString());
        JSONObject preview=plan.preview();
        assertEquals("sources",preview.getString("kind"));
        assertEquals(1,preview.getInt("vod"));assertEquals(1,preview.getInt("live"));
        // Preview is strictly read-only.
        assertEquals("https://example.invalid/old",store.array("sources").getJSONObject(0).getString("url"));
        assertViewingData(store);
        plan.applyConfiguration(store);
        assertEquals(2,store.array("sources").length());
        JSONObject vod=store.array("sources").getJSONObject(0);
        assertTrue(vod.getBoolean("manual"));assertFalse(vod.getBoolean("enabled"));
        assertFalse(vod.has("official"));assertFalse(vod.has("subscriptions"));assertFalse(vod.has("token"));
        assertEquals("https://example.invalid/list.xml",store.array("sources").getJSONObject(1).getString("epg"));
        assertEquals(1,Subscriptions.urls(store).size());
        assertEquals("cms",store.object("preferences").getString("discover"));
        assertTrue(store.object("preferences").getBoolean("private-marker"));
        assertViewingData(store);
    }
    @Test public void acceptsWindowsExportAndSimpleLegacyListsWithDeterministicDeduplication()throws Exception{
        JSONObject state=new JSONObject().put("customAPIs",new JSONArray()
            .put(source("https://example.invalid/a")).put(source("https://example.invalid/a/")))
            .put("liveSubscriptions",new JSONArray().put(source("https://example.invalid/feed.m3u")));
        JSONObject desktop=new JSONObject().put("name","LibreTV-Settings").put("data",new JSONObject()
            .put("libretv-settings",new JSONObject().put("state",state).toString()));
        ConfigImport.Plan plan=ConfigImport.parse("\ufeff"+desktop.toString());
        assertEquals(2,plan.sources.length());assertEquals(1,plan.preview().getInt("duplicates"));
        assertEquals("live",plan.sources.getJSONObject(1).getString("type"));
        assertEquals(1,ConfigImport.parse(new JSONArray().put(source("https://example.invalid/raw")).toString()).sources.length());
    }
    @Test public void malformedOrEmptyLegacyNeverClearsCurrentConfiguration()throws Exception{
        Store store=seeded();String before=store.array("sources").toString();
        String[] invalid={"{}", "{\"sources\":[]}", "{\"sources\":{}}",
            "{\"sources\":[{\"url\":\"https://example.invalid/valid\"},{\"url\":\"file:///private\"}]}",
            "{\"sources\":[{\"url\":\"https://example.invalid/api\",\"type\":\"spider\"}]}",
            "{\"format\":\"libretv-config-v9\",\"sources\":[{\"url\":\"https://example.invalid/new\"}]}",
            "{\"sources\":[{\"url\":\"https://example.invalid/new\"}]} trailing", "{\"sources\":["
        };
        for(String content:invalid){
            try{ConfigImport.parse(content).applyConfiguration(store);fail("Accepted invalid import: "+content);}
            catch(JSONException expected){}
            assertEquals(before,store.array("sources").toString());assertViewingData(store);
        }
    }
    @Test public void v2ConfigurationStillReplacesOnlyConfigurationWhenFullBackupUploaded()throws Exception{
        Store source=new Store(new StoreHistoryTest.MemPrefs());
        source.put("sources",new JSONArray().put(source("https://example.invalid/new").put("type","vod")));
        Subscriptions.add(source,"https://example.invalid/new-sub");
        Store target=seeded();
        JSONObject full=ConfigBackup.export(source).put("backup","full").put("favorites",new JSONArray())
            .put("history",new JSONArray()).put("positions",new JSONObject());
        ConfigImport.Plan plan=ConfigImport.parse(full.toString());
        assertEquals("config",plan.preview().getString("kind"));
        assertEquals(1,plan.preview().getInt("subscriptions"));
        plan.applyConfiguration(target);
        assertEquals("https://example.invalid/new",target.array("sources").getJSONObject(0).getString("url"));
        assertEquals("https://example.invalid/new-sub",Subscriptions.urls(target).get(0));
        assertViewingData(target);
    }
    @Test public void inputSizeAndNestingAreBounded()throws Exception{
        try{ConfigImport.read(new ByteArrayInputStream(new byte[ConfigImport.MAX_BYTES+1]));fail("accepted oversize file");}
        catch(IOException expected){}
        try{ConfigImport.read(null);fail("accepted unreadable file");}catch(IOException expected){}
        StringBuilder deep=new StringBuilder();
        for(int n=0;n<100;n++)deep.append('[');
        for(int n=0;n<100;n++)deep.append(']');
        try{ConfigImport.parse(deep.toString());fail("accepted deeply nested file");}catch(JSONException expected){}
    }
}
