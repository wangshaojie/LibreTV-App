package com.wangshaojie.libretv;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.*;

public class PlaybackSpeedTest {
    @Test public void onlyListedRatesAreAllowedAndLiveIsNormal(){
        float[] values={.75f,1f,1.25f,1.5f,2f};
        for(int n=0;n<values.length;n++){
            assertEquals(n,PlaybackSpeed.index(values[n]));
            assertEquals(values[n],PlaybackSpeed.fromIndex(n),0f);
            assertEquals(values[n],PlaybackSpeed.forItem(values[n],false),0f);
            assertEquals(1f,PlaybackSpeed.forItem(values[n],true),0f);
        }
        for(float invalid:new float[]{Float.NaN,Float.NEGATIVE_INFINITY,Float.POSITIVE_INFINITY,0f,-1f,1.1f,1.499f,3f})
            assertEquals(1f,PlaybackSpeed.normalize(invalid),0f);
        assertEquals(1f,PlaybackSpeed.fromIndex(-1),0f);
        assertEquals(1f,PlaybackSpeed.fromIndex(5),0f);
        String[] labels=PlaybackSpeed.options();
        assertArrayEquals(new String[]{"0.75×","1.0×","1.25×","1.5×","2.0×"},labels);
        labels[0]="invalid";
        assertEquals("0.75×",PlaybackSpeed.options()[0]);
    }

    @Test public void preferencePersistsAcrossStoreInstancesAndMalformedValueFallsBack()throws Exception{
        StoreHistoryTest.MemPrefs prefs=new StoreHistoryTest.MemPrefs();
        Store store=new Store(prefs);
        assertEquals(1f,store.vodPlaybackSpeed(),0f);
        store.putObject("preferences",new JSONObject().put("discover","cms"));
        store.setVodPlaybackSpeed(1.5f);
        assertEquals(1.5f,new Store(prefs).vodPlaybackSpeed(),0f);
        assertEquals("cms",store.object("preferences").getString("discover"));
        prefs.edit().putFloat(Store.VOD_PLAYBACK_SPEED,Float.NaN).apply();
        assertEquals(1f,store.vodPlaybackSpeed(),0f);
        prefs.edit().putString(Store.VOD_PLAYBACK_SPEED,"2").apply();
        assertEquals(1f,store.vodPlaybackSpeed(),0f);
        store.setVodPlaybackSpeed(9f);
        assertEquals(1f,prefs.getFloat(Store.VOD_PLAYBACK_SPEED,-1f),0f);
        store.setVodPlaybackSpeed(.75f);
        store.setVodPlaybackSpeed(1f);
        assertEquals(1f,new Store(prefs).vodPlaybackSpeed(),0f);
    }

    @Test public void sourceRestoreAndViewingRestoreDoNotOverwriteDeviceLocalSpeed()throws Exception{
        Store source=new Store(new StoreHistoryTest.MemPrefs());
        source.setVodPlaybackSpeed(2f);
        source.put("sources",new JSONArray().put(new JSONObject().put("type","vod").put("url","https://example.invalid/a")));
        JSONObject backup=ConfigBackup.export(source);
        assertFalse(backup.toString().contains(Store.VOD_PLAYBACK_SPEED));
        // Even an imported preference under the wrong namespace must not change it.
        backup.getJSONObject("data").getJSONObject("preferences").put(Store.VOD_PLAYBACK_SPEED,2);
        Store target=new Store(new StoreHistoryTest.MemPrefs());
        target.setVodPlaybackSpeed(1.25f);
        ConfigBackup.parse(backup).apply(target);
        assertEquals(1,target.array("sources").length());
        assertEquals(1.25f,target.vodPlaybackSpeed(),0f);
        target.restoreViewingData(new JSONArray(),new JSONArray(),new JSONObject());
        assertEquals(1.25f,target.vodPlaybackSpeed(),0f);
    }
}
