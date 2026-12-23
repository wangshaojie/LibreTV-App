package com.wangshaojie.libretv;

import android.app.*;
import android.content.*;
import android.view.*;
import android.widget.*;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.ActivityTestRule;
import org.junit.*;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;
import org.json.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

@RunWith(AndroidJUnit4.class)
@androidx.media3.common.util.UnstableApi
public class Issue4RegressionTest {
    @Rule public ActivityTestRule<MainActivity> main=new ActivityTestRule<>(MainActivity.class,false,false);
    private final Instrumentation instrumentation=InstrumentationRegistry.getInstrumentation();

    private static Catalog.Item job(String url){Catalog.Item i=new Catalog.Item();i.title="本地片源";i.source=url;i.url=url;return i;}
    private static JSONObject source(String url,boolean enabled)throws Exception{return new JSONObject().put("type","vod").put("name","本地片源").put("url",url).put("enabled",enabled);}
    @Test public void sourceProbeSeparatesReachabilitySearchDetailsAndSample()throws Exception{
        try(StudioFixture fixture=new StudioFixture(instrumentation.getContext())){
            Probe.Session session=new Probe.Session();
            try{
                // The fixture rejects requests dropped/replaced by the URL builder.
                String custom=fixture.base+"/cms-parameter?token=keep&token=second&region=local&ac=old&wd=old&ids=old&pg=9";
                Probe.Result healthy=session.check(job(custom),true);
                assertTrue(Probe.sourceHealthText(healthy.json()),healthy.ok);
                assertEquals("pass",healthy.endpoint);assertEquals("pass",healthy.catalog);assertEquals("pass",healthy.search);
                assertEquals("pass",healthy.details);assertEquals("pass",healthy.sample);
                assertEquals(custom,healthy.url);assertEquals(3,fixture.preservedRequests.get());assertEquals(1,healthy.count);
                Probe.Result empty=session.check(job(fixture.base+"/cms-empty?token=keep"),true);
                assertFalse(empty.ok);assertEquals("pass",empty.endpoint);assertEquals("empty",empty.catalog);assertEquals("untested",empty.search);assertEquals("untested",empty.sample);
                Probe.Result malformed=session.check(job(fixture.base+"/cms-malformed?token=keep"),true);
                assertFalse(malformed.ok);assertEquals("pass",malformed.endpoint);assertEquals("fail",malformed.catalog);
                Probe.Result noSearch=session.check(job(fixture.base+"/cms-search-empty?token=keep"),true);
                assertFalse(noSearch.ok);assertEquals("pass",noSearch.catalog);assertEquals("empty",noSearch.search);assertEquals("untested",noSearch.details);
                Probe.Result badDetail=session.check(job(fixture.base+"/cms-bad-detail?token=keep"),true);
                assertFalse(badDetail.ok);assertEquals("pass",badDetail.search);assertEquals("fail",badDetail.details);assertEquals("untested",badDetail.sample);
                Probe.Result badStream=session.check(job(fixture.base+"/cms-bad-stream?token=keep"),true);
                assertFalse(badStream.ok);assertEquals("pass",badStream.details);assertEquals("fail",badStream.sample);
            }finally{session.cancel();}
        }
    }
    @Test public void disablingSourceDuringLoadDoesNotRepopulateRecommendationCache()throws Exception{
        Context target=instrumentation.getTargetContext();
        SharedPreferences prefs=target.getSharedPreferences("issue4-discovery-test",Context.MODE_PRIVATE);
        prefs.edit().clear().commit();
        try(StudioFixture fixture=new StudioFixture(instrumentation.getContext())){
            Store store=new Store(prefs);store.putObject("preferences",new JSONObject().put("discover","cms"));
            String url=fixture.base+"/cms-slow?token=keep",enabled=fixture.base+"/cms?token=keep";
            store.put("sources",new JSONArray().put(source(url,true)).put(source(enabled,true)));
            AtomicReference<List<Catalog.Item>> result=new AtomicReference<>();
            AtomicReference<Exception> failure=new AtomicReference<>();
            Thread fetch=new Thread(()->{try{result.set(Discover.load(store,"movie","自定义栏目",0));}catch(Exception e){failure.set(e);}},"issue4-discover-test");fetch.setDaemon(true);fetch.start();
            try{
                assertTrue("Local catalog request started",fixture.cmsSlowEntered.await(5,TimeUnit.SECONDS));
                store.put("sources",new JSONArray().put(source(url,false)).put(source(enabled,true)));
            }finally{fixture.cmsSlowRelease.countDown();}
            fetch.join(10000);
            assertFalse("Catalog task finished",fetch.isAlive());
            // The same title exists in both sources; disabled A must not shadow
            // the still-enabled B. Since the old query graph changed, do not cache it.
            assertNull(failure.get());assertNotNull(result.get());assertEquals(1,result.get().size());
            assertEquals(enabled,result.get().get(0).source);
            assertTrue(store.cached(Discover.key("movie","自定义栏目")).isEmpty());
            assertTrue(Discover.cached(store,"movie","自定义栏目").isEmpty());
        }finally{prefs.edit().clear().commit();}
    }
    @Test public void actualManualOnlySearchExcludesDisabledSourcesAndDropsStaleCards()throws Exception{
        Context target=instrumentation.getTargetContext();
        SharedPreferences prefs=target.getSharedPreferences("libretv",Context.MODE_PRIVATE);
        Map<String,?> previous=prefs.getAll();
        MainActivity activity=null;
        try(StudioFixture fixture=new StudioFixture(instrumentation.getContext())){
            Store store=new Store(target);OfficialSources.markSynced(store,System.currentTimeMillis());
            store.put(Subscriptions.KEY,new JSONArray());store.putObject("preferences",new JSONObject().put("discover","cms"));
            String disabled=fixture.base+"/cms-disabled?token=keep",manual=fixture.base+"/cms?token=keep";
            store.put("sources",new JSONArray().put(source(disabled,false)).put(source(manual,true)));
            store.cache(Discover.key("movie","热门"),fixture.posters("movie"));
            store.cache(Discover.key("tv","热门"),fixture.posters("tv"));
            activity=main.launchActivity(null);
            final Activity opened=activity;
            instrumentation.runOnMainSync(()->{
                View nav=find(opened.getWindow().getDecorView(),"点播",Button.class);
                assertNotNull("点播 navigation",nav);nav.performClick();
                EditText input=(EditText)find(opened.getWindow().getDecorView(),null,EditText.class);
                assertNotNull(input);input.setText("光影纪事");
                View search=find(opened.getWindow().getDecorView(),"搜索",View.class);
                assertNotNull("search button",search);search.performClick();
            });
            awaitGrid(opened,1);
            assertTrue("Custom source used through real search UI",fixture.searchRequests.get()>0);
            assertEquals("Disabled built-in equivalent never requested",0,fixture.disabledRequests.get());
            final JSONArray next=new JSONArray().put(source(disabled,false)).put(source(manual,false));
            instrumentation.runOnMainSync(()->store.put("sources",next));
            awaitGrid(opened,0);
            assertTrue("Source-backed recommendations invalidated",store.cached(Discover.key("movie","热门")).isEmpty());
        }finally{
            if(activity!=null){final Activity a=activity;instrumentation.runOnMainSync(a::finish);instrumentation.waitForIdleSync();}
            restore(prefs,previous);
        }
    }
    @Test public void ipv4FallbackProbeCanBeCancelledDuringSlowSourceRequest()throws Exception{
        String host="127.0.0.1";boolean previouslyPinned=Net.pinnedIpv4.contains(host);Net.pinnedIpv4.add(host);
        try(StudioFixture fixture=new StudioFixture(instrumentation.getContext())){
            Probe.Session session=new Probe.Session();CountDownLatch stopped=new CountDownLatch(1);
            try{
                session.start(Collections.singletonList(job(fixture.base+"/cms-slow?token=keep")),true,new Probe.Listener(){
                    @Override public void result(Probe.Result result,int done,int total){}
                    @Override public void finished(boolean cancelled){if(cancelled)stopped.countDown();}
                });
                assertTrue(fixture.cmsSlowEntered.await(5,TimeUnit.SECONDS));
                session.cancel();
                assertTrue("Cancellation closes raw IPv4 fallback socket",stopped.await(5,TimeUnit.SECONDS));
            }finally{session.cancel();fixture.cmsSlowRelease.countDown();}
        }finally{if(!previouslyPinned)Net.pinnedIpv4.remove(host);}
    }
    private void awaitGrid(Activity activity,int size)throws Exception{
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);int[] count={-1};
        do{
            instrumentation.runOnMainSync(()->{GridView grid=(GridView)find(activity.getWindow().getDecorView(),null,GridView.class);count[0]=grid==null||grid.getAdapter()==null?-1:grid.getAdapter().getCount();});
            if(count[0]==size)return;
            Thread.sleep(100);
        }while(System.nanoTime()<end);
        assertEquals(size,count[0]);
    }
    private static View find(View view,String label,Class<?> type){
        if(type.isInstance(view)&&(label==null||(view.getContentDescription()!=null&&label.contentEquals(view.getContentDescription()))||(view instanceof TextView&&label.contentEquals(((TextView)view).getText()))))return view;
        if(view instanceof ViewGroup){ViewGroup group=(ViewGroup)view;for(int n=0;n<group.getChildCount();n++){View found=find(group.getChildAt(n),label,type);if(found!=null)return found;}}
        return null;
    }
    @SuppressWarnings("unchecked") private static void restore(SharedPreferences prefs,Map<String,?> snapshot){
        SharedPreferences.Editor editor=prefs.edit().clear();
        for(Map.Entry<String,?> entry:snapshot.entrySet()){
            String key=entry.getKey();Object value=entry.getValue();
            if(value instanceof String)editor.putString(key,(String)value);else if(value instanceof Long)editor.putLong(key,(Long)value);
            else if(value instanceof Boolean)editor.putBoolean(key,(Boolean)value);else if(value instanceof Integer)editor.putInt(key,(Integer)value);
            else if(value instanceof Float)editor.putFloat(key,(Float)value);else if(value instanceof Set)editor.putStringSet(key,(Set<String>)value);
        }
        editor.commit();
    }
}
