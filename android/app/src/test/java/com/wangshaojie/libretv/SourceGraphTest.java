package com.wangshaojie.libretv;

import java.util.*;
import org.json.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class SourceGraphTest {
    private static JSONObject source(String url,boolean enabled)throws Exception{return new JSONObject().put("type","vod").put("url",url).put("name","同名源").put("enabled",enabled);}
    private static Catalog.Item film(String url){Catalog.Item item=new Catalog.Item();item.source=url;item.title="测试片目";item.vodId="42";return item;}
    @Test public void filtersDisabledRemovedAndWrongTypeOldCaches()throws Exception{
        Store store=new Store(new StoreHistoryTest.MemPrefs());
        String manual="https://manual.invalid/api?token=abc",disabled="https://builtin.invalid/api",removed="https://old.invalid/api",live="https://live.invalid/api";
        store.put("sources",new JSONArray().put(source(manual,true)).put(source(disabled,false)).put(source(live,true).put("type","live")));
        // Simulate old pre-fix cache containing disabled/removed/wrong-type records.
        store.cache(Discover.key("movie","热门"),Arrays.asList(film(manual),film(disabled),film(removed),film(live),film("")));
        List<Catalog.Item> cards=Discover.cached(store,"movie","热门");
        assertEquals(2,cards.size());assertEquals(manual,cards.get(0).source);assertEquals("",cards.get(1).source);
        assertFalse(SourceGraph.enabled(store.array("sources"),"vod",disabled));
        assertFalse(SourceGraph.enabled(store.array("sources"),"vod",removed));
        store.putObject("preferences",new JSONObject().put("discover","cms"));
        assertTrue("Mode switch invalidates all prior recommendations",store.cached(Discover.key("movie","热门")).isEmpty());
        store.cache(Discover.key("movie","冷门"),Arrays.asList(film(manual),film(""),film(disabled)));
        cards=Discover.cached(store,"movie","冷门");
        assertEquals(1,cards.size());assertEquals(manual,cards.get(0).source);
    }
    @Test public void invalidatesArbitraryTagsOnEnabledGraphChangeNotNoopSync()throws Exception{
        Store store=new Store(new StoreHistoryTest.MemPrefs());String a="https://a.invalid",b="https://b.invalid";
        JSONArray initial=new JSONArray().put(source(a,true)).put(source(b,false));
        store.put("sources",initial);String key=Discover.key("movie","自定义栏目");
        store.cache(key,Collections.singletonList(film(a)));store.cache("playlist:unrelated",Collections.singletonList(film(a)));
        store.put("sources",new JSONArray(initial.toString()));assertEquals(1,store.cached(key).size());
        store.putObject("preferences",new JSONObject().put("refreshHours",6));assertEquals(1,store.cached(key).size());
        store.put("sources",new JSONArray().put(source(a,false)).put(source(b,true)));
        assertTrue(store.cached(key).isEmpty());assertEquals(1,store.cached("playlist:unrelated").size());
        store.cache(key,Collections.singletonList(film(b)));
        store.replaceConfig(new JSONArray().put(source(a,true)),new JSONArray(),new JSONObject());
        assertTrue("Validated config restore invalidates source-backed recommendations",store.cached(key).isEmpty());
    }
    @Test public void graphChangeRetainsEnabledStaleAndGenericDouban()throws Exception{
        Store store=new Store(new StoreHistoryTest.MemPrefs());String a="https://a.invalid",b="https://b.invalid";
        store.put("sources",new JSONArray().put(source(a,true)).put(source(b,true)));
        String mixed=Discover.key("movie","混合"),generic=Discover.key("tv","豆瓣");
        store.cache(mixed,Arrays.asList(film(a),film(b)));
        store.cache(generic,Collections.singletonList(film("")));
        long genericTime=store.object(generic).optLong("time");
        store.put("sources",new JSONArray().put(source(a,false)).put(source(b,true)));
        List<Catalog.Item> left=Discover.cached(store,"movie","混合");
        assertEquals(1,left.size());assertEquals(b,left.get(0).source);
        assertEquals(0L,store.object(mixed).optLong("time"));
        assertEquals(genericTime,store.object(generic).optLong("time"));assertEquals(1,store.cached(generic).size());
    }
    @Test public void oldHealthAndSameAddressDifferentTypesCannotBeConfused()throws Exception{
        JSONObject vod=source("https://example.invalid/main",true),live=source("https://example.invalid/main",true).put("type","live");
        Probe.Result v=new Probe.Result();v.kind="点播源";v.url=vod.optString("url");v.endpoint="pass";v.catalog="empty";
        Probe.Result l=new Probe.Result();l.kind="直播源";l.url=live.optString("url");l.endpoint="pass";l.catalog="pass";l.sample="pass";l.ok=true;
        JSONObject health=new JSONObject().put(Probe.sourceHealthKey(v.kind,v.url),v.json()).put(Probe.sourceHealthKey(l.kind,l.url),l.json());
        assertFalse(Probe.sourceHealth(health,vod).optBoolean("ok"));assertTrue(Probe.sourceHealth(health,live).optBoolean("ok"));
        assertTrue(Probe.sourceHealthText(v.json()).contains("列表无结果"));assertTrue(Probe.sourceHealthText(v.json()).contains("搜索未验证"));
        assertTrue(Probe.sourceHealthText(l.json()).contains("样本通过"));
        assertTrue(Probe.sourceHealthText(new JSONObject().put("ok",true)).contains("重新检测"));
    }
}
