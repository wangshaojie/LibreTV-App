package com.wangshaojie.libretv;

import org.json.*;
import org.junit.Test;
import java.util.*;
import static org.junit.Assert.*;

public class SubscriptionsTest {
    private static JSONObject src(String url,String name)throws Exception{
        return new JSONObject().put("type","vod").put("url",url).put("name",name);
    }
    @Test public void manualSourceSurvivesSubscriptionAndUnsubscribe()throws Exception{
        JSONObject manual=src("https://example.invalid/a","My name").put("enabled",false);
        JSONArray sources=new JSONArray().put(manual);
        Subscriptions.merge(sources,Collections.singletonList(src("https://example.invalid/a/","Remote name")),Collections.emptySet(),"subA");
        assertEquals(1,sources.length());
        JSONObject merged=sources.getJSONObject(0);
        assertEquals("My name",merged.getString("name"));
        assertFalse(merged.getBoolean("enabled"));
        assertTrue(Subscriptions.manual(merged));
        assertTrue(Subscriptions.ownedBy(merged,"subA"));
        assertEquals(1,Subscriptions.withoutSubscription(sources,"subA").length());
    }
    @Test public void twoSubscriptionsShareOwnershipUntilLastRemoval()throws Exception{
        JSONArray sources=new JSONArray();
        List<JSONObject> items=Collections.singletonList(src("https://example.invalid/a","A"));
        Subscriptions.merge(sources,items,Collections.emptySet(),"subA");
        Subscriptions.merge(sources,items,Collections.emptySet(),"subB");
        assertFalse(Subscriptions.manual(sources.getJSONObject(0)));
        assertEquals(2,Subscriptions.owners(sources.getJSONObject(0)).size());
        Subscriptions.merge(sources,Collections.emptyList(),Collections.emptySet(),"subA");
        assertEquals(1,sources.length());
        assertTrue(Subscriptions.ownedBy(sources.getJSONObject(0),"subB"));
        assertEquals(0,Subscriptions.withoutSubscription(sources,"subB").length());
    }
    @Test public void officialSourceSurvivesUnsubscribe()throws Exception{
        JSONArray sources=new JSONArray().put(src("https://example.invalid/a","official").put("official",true));
        Subscriptions.merge(sources,Collections.singletonList(src("https://example.invalid/a","remote")),Collections.emptySet(),"subA");
        assertEquals(1,Subscriptions.withoutSubscription(sources,"subA").length());
        assertEquals("official",sources.getJSONObject(0).optString("name"));
    }
    @Test public void staleResultCannotResurrectRemovedSubscription(){
        Store store=new Store(new StoreHistoryTest.MemPrefs());
        Subscriptions.add(store,"https://example.invalid/sub");
        String id=Subscriptions.activeId(store,"https://example.invalid/sub");
        Subscriptions.remove(store,"https://example.invalid/sub");
        Subscriptions.record(store,"https://example.invalid/sub",123,12,null);
        assertTrue(Subscriptions.urls(store).isEmpty());
        Subscriptions.add(store,"https://example.invalid/sub");
        assertNotEquals(id,Subscriptions.activeId(store,"https://example.invalid/sub"));
    }
    @Test public void legacySubscriptionOnlySourceStillRemovable()throws Exception{
        JSONArray old=new JSONArray().put(src("https://example.invalid/a","legacy").put("sub","subA"));
        assertEquals(0,Subscriptions.withoutSubscription(old,"subA").length());
    }
    @Test public void dismissedSourceNotResurrected()throws Exception{
        JSONArray list=new JSONArray();List<JSONObject> in=Collections.singletonList(src("https://example.invalid/a","a"));
        Subscriptions.merge(list,in,Collections.singleton(Subscriptions.typeKey("vod","https://example.invalid/a")),"subA");
        assertEquals(0,list.length());
    }
}
