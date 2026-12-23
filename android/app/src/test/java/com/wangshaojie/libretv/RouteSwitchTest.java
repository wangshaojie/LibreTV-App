package com.wangshaojie.libretv;

import org.junit.Test;
import static org.junit.Assert.*;
import java.util.*;

public class RouteSwitchTest {
    private static Catalog.Item episode(String show,String year,String label,String url){
        Catalog.Item i=new Catalog.Item();i.seriesName=show;i.episodeName=label;i.title=show+(label.isEmpty()?"":" · "+label);i.year=year;i.url=url;return i;
    }
    private static Catalog.Item film(String show,String year,String id){
        Catalog.Item i=new Catalog.Item();i.title=show;i.year=year;i.vodId=id;return i;
    }
    @Test public void exactShowAndYearAvoidRemakeAndFuzzyCollision()throws Exception{
        Catalog.Item current=episode("科幻 · 故事","2024","第2集","old");
        Catalog.Item good=film("科幻 · 故事","2024","a");
        assertSame(good,RouteSwitch.uniqueFilm(current,Arrays.asList(film("科幻故事","2024","not-same"),film("科幻 · 故事","2020","remake"),good)));
        try{RouteSwitch.uniqueFilm(current,Arrays.asList(good,film("科幻 · 故事","2024","dup")));fail("同名同年不同 ID 仍不能猜测");}
        catch(java.io.IOException expected){}
        try{RouteSwitch.uniqueFilm(current,Collections.singletonList(film("科幻 · 故事","2020","remake")));fail("不能换成其他年份影片");}
        catch(java.io.IOException expected){}
    }
    @Test public void sameEpisodeByCanonicalNumberSortsReversedPlaylist(){
        Catalog.Item current=episode("剧名","2024","第二集","old");
        Catalog.Item third=episode("剧名","2024","EP03","third"),second=episode("剧名","2024","第０２集","second"),first=episode("剧名","2024","1","first");
        RouteSwitch.Route route=RouteSwitch.match("备用",current,3,Arrays.asList(third,second,first));
        assertNotNull(route);assertEquals("second",route.item().url);assertEquals(1,route.index);assertEquals("first",route.playlist.get(0).url);assertEquals("third",route.playlist.get(2).url);
        assertNull(RouteSwitch.match("歧义",current,3,Arrays.asList(second,episode("剧名","2024","2","second-other"))));
        assertNull(RouteSwitch.match("缺集",current,3,Arrays.asList(first,third)));
        assertNull(RouteSwitch.match("其他季",current,3,Collections.singletonList(episode("剧名 第二季","2024","第2集","wrong"))));
        assertNull(RouteSwitch.match("其他年份",current,3,Collections.singletonList(episode("剧名","2020","第2集","wrong"))));
    }
    @Test public void namedEpisodesAndSingleFilmsAreNotGuessed(){
        Catalog.Item current=episode("片名","2024","下集","old");
        assertNull(RouteSwitch.match("上集",current,2,Collections.singletonList(episode("片名","2024","上集","wrong"))));
        assertNotNull(RouteSwitch.match("同名",current,2,Collections.singletonList(episode("片名","2024","下集","right"))));
        Catalog.Item film=episode("片名","2024","正片","old");
        assertNotNull(RouteSwitch.match("高清",film,1,Collections.singletonList(episode("片名","2024","1080P","right"))));
        assertNull(RouteSwitch.match("剧集",film,1,Collections.singletonList(episode("片名","2024","第1集","wrong"))));
        assertNull(RouteSwitch.match("剪辑版",film,1,Collections.singletonList(episode("片名","2024","预告片","wrong"))));
        Catalog.Item oneEpisode=episode("片名","2024","第1集","old");
        assertNull(RouteSwitch.match("另一集",oneEpisode,1,Collections.singletonList(episode("片名","2024","第2集","wrong"))));
    }
    @Test public void explicitSeriesAndEpisodeMetadataSurviveSerialization()throws Exception{
        String json="{\"list\":[{\"vod_id\":42,\"vod_name\":\"电影 · 特别版\",\"vod_year\":\"2024\",\"vod_play_from\":\"线路\",\"vod_play_url\":\"特别篇 · 后篇$https://example.invalid/a.mp4\"}]}";
        Catalog.Item parsed=Catalog.episodes(json,"https://example.invalid/api","源").values().iterator().next().get(0);
        Catalog.Item restored=Catalog.Item.from(parsed.json());
        assertEquals("电影 · 特别版",RouteSwitch.showName(restored));assertEquals("特别篇 · 后篇",RouteSwitch.episodeName(restored));assertEquals("2024",restored.year);
        Catalog.Item legacy=new Catalog.Item();legacy.title="电影 · 特别版 · 后篇";assertEquals("",RouteSwitch.showName(legacy));
    }
    @Test public void resumeOnlyWhenBothDurationsKnownCompatibleAndSeekable(){
        assertEquals(120000L,RouteSwitch.compatibleResume(120000L,3600000L,true,3599000L,true));
        assertEquals(0L,RouteSwitch.compatibleResume(120000L,3600000L,true,3000000L,true));
        assertEquals(0L,RouteSwitch.compatibleResume(120000L,3600000L,true,3600000L,false));
        assertEquals(0L,RouteSwitch.compatibleResume(120000L,-1L,true,3600000L,true));
        assertEquals(0L,RouteSwitch.compatibleResume(3600000L,3600000L,true,3600000L,true));
    }
}
