package com.wangshaojie.libretv;
import org.json.*;
import org.junit.Test;
import java.util.*;
import static org.junit.Assert.*;
public class ContributorFeatureTest {
    @Test public void categoryIdsAreUniqueAndInputBounded()throws Exception{
        JSONArray raw=new JSONArray();
        for(int i=0;i<25;i++)raw.put(new JSONObject().put("id","same").put("name","long category name "+i).put("tag","热门").put("type","tv"));
        List<DoubanCategories.Cat> cats=DoubanCategories.normalize(raw);
        assertEquals(20,cats.size());Set<String> ids=new HashSet<>();
        for(DoubanCategories.Cat c:cats){assertTrue(ids.add(c.id));assertTrue(c.name.length()<=12);}
    }
    @Test public void tvboxExportOnlyEnabledDistinctSources()throws Exception{
        JSONArray sources=new JSONArray()
            .put(new JSONObject().put("type","vod").put("url","https://example.invalid/a/").put("name","A"))
            .put(new JSONObject().put("type","vod").put("url","https://example.invalid/a").put("name","duplicate"))
            .put(new JSONObject().put("type","vod").put("url","https://example.invalid/b").put("enabled",false))
            .put(new JSONObject().put("type","live").put("url","https://example.invalid/list.m3u").put("epg","https://example.invalid/epg.xml"));
        JSONObject out=TvboxExport.build(sources);
        assertEquals(1,out.getJSONArray("sites").length());
        assertEquals(1,out.getJSONArray("lives").length());
        assertEquals("https://example.invalid/epg.xml",out.getJSONArray("lives").getJSONObject(0).getString("epg"));
    }
    @Test public void deliberateEmptyManifestIsNotMalformed()throws Exception{
        assertTrue(Subscriptions.parse("{\"sources\":[],\"liveSources\":[]}").isEmpty());
        try{Subscriptions.parse("{\"garbage\":42}");fail("accepted invalid manifest");}catch(Exception expected){}
    }
}
