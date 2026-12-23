package com.wangshaojie.libretv;
import org.json.*;
import org.junit.Test;
import static org.junit.Assert.*;
public class ConfigBackupTest {
    @Test public void configRoundTripRetainsViewingDataAndDoesNotExportPrivateToken()throws Exception{
        Store source=new Store(new StoreHistoryTest.MemPrefs());
        source.put("sources",new JSONArray().put(new JSONObject().put("type","vod").put("url","https://example.invalid/a").put("name","A")));
        source.putObject("config",new JSONObject().put("token","old-private-token"));
        Subscriptions.add(source,"https://example.invalid/list");
        Store target=new Store(new StoreHistoryTest.MemPrefs());
        Catalog.Item item=new Catalog.Item();item.url="https://example.invalid/film";item.title="Local";
        target.remember(item,1234);target.toggleFavorite(item);
        JSONObject backup=ConfigBackup.export(source);
        assertFalse(backup.toString().contains("old-private-token"));
        assertFalse(backup.toString().contains("history"));
        ConfigBackup.parse(backup).apply(target);
        assertEquals(1,target.array("sources").length());
        assertEquals(1,target.array(Subscriptions.KEY).length());
        assertEquals(1,target.array("favorites").length());
        assertEquals(1234,target.position(item.url));
    }
    @Test public void invalidPayloadHasNoPartialWrites()throws Exception{
        Store target=new Store(new StoreHistoryTest.MemPrefs());
        target.put("sources",new JSONArray().put(new JSONObject().put("url","https://example.invalid/safe")));
        JSONObject bad=new JSONObject().put("format",ConfigBackup.FORMAT).put("data",new JSONObject()
            .put("sources",new JSONArray().put(new JSONObject().put("type","vod").put("url","file:///private")))
            .put("subs",new JSONArray()).put("preferences",new JSONObject()));
        try{ConfigBackup.parse(bad).apply(target);fail("accepted invalid source");}catch(JSONException expected){}
        assertEquals("https://example.invalid/safe",target.array("sources").getJSONObject(0).getString("url"));
    }
    @Test public void explicitViewingRestoreCanClearData(){
        Store store=new Store(new StoreHistoryTest.MemPrefs());
        Catalog.Item item=new Catalog.Item();item.url="https://example.invalid/film";store.remember(item,333);store.toggleFavorite(item);
        store.restoreViewingData(new JSONArray(),new JSONArray(),new JSONObject());
        assertEquals(0,store.array("favorites").length());assertEquals(0,store.array("history").length());assertEquals(0,store.position(item.url));
    }
    @Test public void oldOwnerNotInBackupCannotLaterDeleteImportedSource()throws Exception{
        Store store=new Store(new StoreHistoryTest.MemPrefs());
        store.put("sources",new JSONArray().put(new JSONObject().put("type","vod").put("url","https://example.invalid/source").put("sub","https://example.invalid/old")));
        ConfigBackup.Validated v=ConfigBackup.parse(ConfigBackup.export(store));v.apply(store);
        assertTrue(Subscriptions.manual(store.array("sources").getJSONObject(0)));
    }
}
