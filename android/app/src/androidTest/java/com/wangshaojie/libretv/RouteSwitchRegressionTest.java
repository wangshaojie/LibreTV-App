package com.wangshaojie.libretv;

import android.app.*;
import android.content.*;
import android.view.*;
import android.widget.*;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry;
import androidx.test.runner.lifecycle.Stage;
import org.json.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

@RunWith(AndroidJUnit4.class)
@androidx.media3.common.util.UnstableApi
public class RouteSwitchRegressionTest {
    private final Instrumentation inst=InstrumentationRegistry.getInstrumentation();
    private final Context target=inst.getTargetContext();

    @Test public void sameEpisodeSwitchAndFailedMediaRollbackReusePlayerAndProgress()throws Exception{
        SharedPreferences prefs=target.getSharedPreferences("libretv",Context.MODE_PRIVATE);Map<String,?> saved=prefs.getAll();
        PlayerActivity activity=null;
        try(StudioFixture fixture=new StudioFixture(inst.getContext())){
            Store store=configure(fixture);
            store.setVodPlaybackSpeed(1.25f);
            List<Catalog.Item> old=oldPlaylist(fixture);
            store.remember(old.get(1),1800);
            activity=start(old,1);final PlayerActivity a=activity;
            await(()->ready(a),15000);ExoPlayer[] original={null};long[] position={0};
            inst.runOnMainSync(()->{original[0]=player(a);original[0].pause();original[0].seekTo(1800);});
            await(()->ready(a)&&!player(a).getPlayWhenReady()&&Math.abs(player(a).getCurrentPosition()-1800)<400,10000);
            inst.runOnMainSync(()->position[0]=player(a).getCurrentPosition());
            openSwitch(a);
            if(Ui.tv(a)){
                // Cancel through the remote; reopening must still work without touching the screen.
                await(()->dialog(a)!=null&&dialog(a).getWindow().getDecorView().hasWindowFocus(),5000);
                press(KeyEvent.KEYCODE_BACK);
                await(()->dialog(a)==null&&a.hasWindowFocus(),5000);
                inst.runOnMainSync(()->assertNotNull("Remote focus after Back",a.getCurrentFocus()));
                openSwitch(a);
            }
            inst.runOnMainSync(()->assertFalse("Disabled alternative not exposed",hasDialogText(a,"5. 禁用")));
            clickDialog(a,"2. B");
            await(()->hasDialogText(a,"直连线路 · 直连 · 第02集"),10000);
            clickDialog(a,"直连线路 · 直连 · 第02集");
            String b=sourceUrl(fixture,"b"),bad=sourceUrl(fixture,"bad");
            await(()->routeCommitted(a,b),20000);
            inst.runOnMainSync(()->{
                assertSame("MStar-compatible switch reuses player",original[0],player(a));
                assertEquals("Global VOD speed survives route switch",1.25f,player(a).getPlaybackParameters().speed,0.001f);
                Catalog.Item item=bound(a);assertEquals("第02集",item.episodeName);
                assertEquals(1,number(a,"index"));
                List<Catalog.Item> playlist=playlist(a);assertEquals("第01集",playlist.get(0).episodeName);assertEquals("第03集",playlist.get(2).episodeName);
                assertFalse("Pause state retained",player(a).getPlayWhenReady());
                assertTrue("Compatible media retains position",Math.abs(player(a).getCurrentPosition()-position[0])<500);
            });
            assertEquals(b,store.items("history").get(0).source);
            assertTrue(store.position(boundUrl(a))>0);
            openSwitch(a);clickDialog(a,"3. 故障");
            await(()->hasDialogText(a,"直连线路 · 直连 · 第02集"),10000);clickDialog(a,"直连线路 · 直连 · 第02集");
            // The sampled target media returns 404. The original B instance and
            // position must be restored without recording the failed attempt.
            await(()->fixture.switchBadMediaRequests.get()>0&&routeCommitted(a,b)&&dialog(a)==null,25000);
            inst.runOnMainSync(()->{
                assertSame(original[0],player(a));assertFalse(player(a).getPlayWhenReady());
                assertEquals("Global speed survives rollback",1.25f,player(a).getPlaybackParameters().speed,0.001f);
                assertEquals(b,bound(a).source);assertTrue(Math.abs(player(a).getCurrentPosition()-position[0])<650);
            });
            for(Catalog.Item item:store.items("history"))assertNotEquals("Failed trial must not enter history",bad,item.source);
        }finally{finish(activity);restore(prefs,saved);}
    }
    @Test public void expiredResolvedUrlRefreshesOnceAfterFailedSwitch()throws Exception{
        SharedPreferences prefs=target.getSharedPreferences("libretv",Context.MODE_PRIVATE);Map<String,?> saved=prefs.getAll();
        PlayerActivity activity=null;
        try(StudioFixture fixture=new StudioFixture(inst.getContext())){
            Store store=configure(fixture);store.setVodPlaybackSpeed(1.25f);
            List<Catalog.Item> old=oldPlaylist(fixture);Catalog.Item original=old.get(1);
            original.url=fixture.base+"/switch-share";store.remember(original,1800);
            activity=start(old,1);final PlayerActivity a=activity;
            await(()->ready(a)&&field(a,"boundResolution")!=null,25000);
            ExoPlayer[] instance={null};long[] position={0};
            inst.runOnMainSync(()->{instance[0]=player(a);instance[0].pause();instance[0].seekTo(1800);});
            await(()->ready(a)&&!player(a).getPlayWhenReady()&&Math.abs(player(a).getCurrentPosition()-1800)<500,12000);
            inst.runOnMainSync(()->position[0]=player(a).getCurrentPosition());
            openSwitch(a);clickDialog(a,"3. 故障");
            await(()->hasDialogText(a,"直连线路 · 直连 · 第02集"),10000);
            clickDialog(a,"直连线路 · 直连 · 第02集");
            await(()->fixture.expiredManifestRequests.get()>0&&fixture.freshManifestRequests.get()>0
                &&routeCommitted(a,sourceUrl(fixture,"a"))&&boundUrlOnMain(a).equals(original.url),30000);
            inst.runOnMainSync(()->{
                assertSame(instance[0],player(a));assertFalse(player(a).getPlayWhenReady());
                assertEquals(1.25f,player(a).getPlaybackParameters().speed,0.001f);
                assertTrue(Math.abs(player(a).getCurrentPosition()-position[0])<800);
                assertTrue(((String)field(a,"boundPlaybackUrl")).contains("generation=2"));
            });
            for(Catalog.Item item:store.items("history"))assertNotEquals("Failed trial in history",sourceUrl(fixture,"bad"),item.source);
            assertEquals(original.url,store.items("history").get(0).url);
        }finally{finish(activity);restore(prefs,saved);}
    }
    private static String boundUrlOnMain(PlayerActivity a){return bound(a)==null?"":bound(a).url;}
    @Test public void cancellingAndActivityRecreationDiscardSlowLookup()throws Exception{
        SharedPreferences prefs=target.getSharedPreferences("libretv",Context.MODE_PRIVATE);Map<String,?> saved=prefs.getAll();
        PlayerActivity activity=null;
        try(StudioFixture fixture=new StudioFixture(inst.getContext())){
            Store store=configure(fixture);List<Catalog.Item> old=oldPlaylist(fixture);
            store.remember(old.get(1),1200);
            activity=start(old,1);final PlayerActivity a=activity;
            await(()->ready(a),15000);inst.runOnMainSync(()->player(a).pause());
            await(()->ready(a),5000);ExoPlayer[] original={null};inst.runOnMainSync(()->original[0]=player(a));
            openSwitch(a);clickDialog(a,"4. 慢源");
            assertTrue("Alternative source request entered",fixture.switchSlowEntered.await(6,TimeUnit.SECONDS));
            inst.runOnMainSync(()->{assertSame(original[0],player(a));assertEquals(sourceUrl(fixture,"a"),bound(a).source);assertFalse(player(a).getPlayWhenReady());});
            // Recreation stops the Activity and cancels its outstanding lookup.
            // The old request may complete after recreation but cannot change playback.
            inst.runOnMainSync(a::recreate);
            await(()->currentOtherPlayer(a)!=null,12000);
            PlayerActivity[] next={null};inst.runOnMainSync(()->next[0]=currentOtherPlayer(a));
            assertNotNull(next[0]);fixture.switchSlowRelease.countDown();
            await(()->ready(next[0]),15000);
            inst.runOnMainSync(()->{assertEquals(sourceUrl(fixture,"a"),bound(next[0]).source);assertNull(dialog(next[0]));assertFalse(player(next[0]).getPlayWhenReady());});
            assertEquals(sourceUrl(fixture,"a"),store.items("history").get(0).source);
            activity=next[0];
        }finally{finish(activity);restore(prefs,saved);}
    }
    private PlayerActivity currentOtherPlayer(PlayerActivity old){
        for(Activity a:ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED))if(a instanceof PlayerActivity&&a!=old)return (PlayerActivity)a;
        return null;
    }
    private Store configure(StudioFixture fixture)throws Exception{
        Store store=new Store(target);
        JSONArray graph=new JSONArray();
        String[] keys={"a","b","bad","slow","disabled"},names={"A","B","故障","慢源","禁用"};
        for(int n=0;n<keys.length;n++)graph.put(new JSONObject().put("name",names[n]).put("type","vod").put("url",sourceUrl(fixture,keys[n])).put("enabled",n!=4));
        store.put("sources",graph);store.put("history",new JSONArray());return store;
    }
    private static String sourceUrl(StudioFixture fixture,String key){return fixture.base+"/cms-switch-"+key+"?token=keep";}
    private static List<Catalog.Item> oldPlaylist(StudioFixture fixture){
        List<Catalog.Item> out=new ArrayList<>();for(int n=1;n<=3;n++){
            Catalog.Item i=new Catalog.Item();i.seriesName="切源测试";i.episodeName="第"+n+"集";i.title=i.seriesName+" · "+i.episodeName;i.year="2024";i.vodId="100";i.source=sourceUrl(fixture,"a");i.sourceName="A";i.url=fixture.base+"/video.mp4?route=a&ep="+n;out.add(i);
        }return out;
    }
    private PlayerActivity start(List<Catalog.Item> items,int index){
        JSONArray data=new JSONArray();for(Catalog.Item item:items)data.put(item.json());
        return (PlayerActivity)inst.startActivitySync(new Intent(target,PlayerActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("items",data.toString()).putExtra("index",index));
    }
    private void openSwitch(PlayerActivity activity)throws Exception{
        if(Ui.tv(activity))inst.setInTouchMode(false);
        inst.runOnMainSync(()->{
            try{
                Method m=PlayerActivity.class.getDeclaredMethod("showPanel",boolean.class);m.setAccessible(true);m.invoke(activity,false);
                Button button=(Button)field(activity,"lineButton");assertNotNull(button);assertEquals("切源",button.getText().toString());if(!Ui.tv(activity))button.performClick();
            }catch(Exception e){throw new AssertionError(e);}
        });
        if(Ui.tv(activity)){
            await(()->activity.hasWindowFocus()&&activity.getCurrentFocus()==field(activity,"seek"),5000);
            press(KeyEvent.KEYCODE_DPAD_DOWN);
            await(()->activity.getCurrentFocus()==field(activity,"playButton"),3000);
            // Walk to the visible Switch button using the real horizontal focus order.
            for(int n=0;n<10;n++){
                boolean[] focused={false};
                inst.runOnMainSync(()->focused[0]=activity.getCurrentFocus()==field(activity,"lineButton"));
                if(focused[0])break;
                press(KeyEvent.KEYCODE_DPAD_RIGHT);
            }
            inst.runOnMainSync(()->assertSame(field(activity,"lineButton"),activity.getCurrentFocus()));
            press(KeyEvent.KEYCODE_DPAD_CENTER);
        }
        await(()->hasDialogText(activity,"1. A（当前片源）")||hasDialogText(activity,"1. A"),5000);
    }
    private static boolean hasDialogText(PlayerActivity activity,String prefix){Dialog dialog=dialog(activity);return dialog!=null&&dialog.isShowing()&&dialog.getWindow()!=null&&find(dialog.getWindow().getDecorView(),prefix)!=null;}
    private void clickDialog(PlayerActivity activity,String prefix)throws Exception{
        if(Ui.tv(activity)){
            await(()->dialog(activity)!=null&&dialog(activity).getWindow().getDecorView().hasWindowFocus(),5000);
            // Traverse from the actual focused item (Android may restore a
            // previously focused row). Use real D-pad events in either direction.
            List<String> trace=new ArrayList<>();
            for(int n=0;n<12;n++){
                boolean[] reached={false};
                int[] direction={KeyEvent.KEYCODE_DPAD_DOWN};
                inst.runOnMainSync(()->{
                    Dialog d=dialog(activity);View text=find(d.getWindow().getDecorView(),prefix);
                    assertNotNull("Missing dialog row "+prefix,text);
                    View row=text;
                    while(row!=null&&!row.isClickable())row=row.getParent() instanceof View?(View)row.getParent():null;
                    assertNotNull("Missing clickable row "+prefix,row);
                    View focus=d.getCurrentFocus();
                    reached[0]=row.hasFocus();
                    if(focus!=null){
                        int[] targetLocation=new int[2],focusLocation=new int[2];
                        row.getLocationOnScreen(targetLocation);focus.getLocationOnScreen(focusLocation);
                        direction[0]=focusLocation[1]>targetLocation[1]?KeyEvent.KEYCODE_DPAD_UP:KeyEvent.KEYCODE_DPAD_DOWN;
                    }
                    trace.add(describeFocus(focus)+" => "+describeFocus(row)+" key="+direction[0]);
                });
                if(reached[0]){press(KeyEvent.KEYCODE_DPAD_CENTER);return;}
                press(direction[0]);
            }
            fail("D-pad could not reach "+prefix+": "+trace);
        }
        inst.runOnMainSync(()->{
            Dialog dialog=dialog(activity);assertNotNull(dialog);
            View text=find(dialog.getWindow().getDecorView(),prefix);assertNotNull("Missing dialog row "+prefix,text);
            // UiDialog.list's clickable row wraps the text.
            View row=text;while(row!=null&&!row.isClickable())row=row.getParent() instanceof View?(View)row.getParent():null;
            assertNotNull(row);assertTrue(row.performClick());
        });
    }
    private static String describeFocus(View view){
        if(view==null)return "none";
        int[] location=new int[2];view.getLocationOnScreen(location);
        String label=view instanceof TextView?((TextView)view).getText().toString():"";
        if(view instanceof ViewGroup){ViewGroup group=(ViewGroup)view;for(int n=0;n<group.getChildCount();n++){View child=group.getChildAt(n);if(child instanceof TextView)label+=" "+((TextView)child).getText();}}
        return view.getClass().getSimpleName()+"#"+view.getId()+"["+label+"]@"+location[1]+" focused="+view.hasFocus()+" up="+view.getNextFocusUpId()+" down="+view.getNextFocusDownId();
    }
    private void press(int key){
        inst.sendKeyDownUpSync(key);
        inst.waitForIdleSync();
    }
    private static View find(View root,String prefix){
        if(root instanceof TextView&&((TextView)root).getText().toString().startsWith(prefix))return root;
        if(root instanceof ViewGroup){ViewGroup group=(ViewGroup)root;for(int n=0;n<group.getChildCount();n++){View v=find(group.getChildAt(n),prefix);if(v!=null)return v;}}
        return null;
    }
    private void await(Check check,long ms)throws Exception{
        long end=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(ms);boolean[] ok={false};
        do{inst.runOnMainSync(()->ok[0]=check.test());if(ok[0])return;Thread.sleep(100);}while(System.nanoTime()<end);
        assertTrue("Playback/dialog did not reach expected state",ok[0]);
    }
    private interface Check{boolean test();}
    private static boolean routeCommitted(PlayerActivity a,String source){return ready(a)&&field(a,"trial")==null&&bound(a)!=null&&source.equals(bound(a).source);}
    private static boolean ready(PlayerActivity a){ExoPlayer p=player(a);return p!=null&&p.getPlaybackState()==Player.STATE_READY&&p.getVideoSize().width>0;}
    private static ExoPlayer player(PlayerActivity a){return (ExoPlayer)field(a,"player");}
    private static Dialog dialog(PlayerActivity a){return (Dialog)field(a,"routeDialog");}
    private static Catalog.Item bound(PlayerActivity a){return (Catalog.Item)field(a,"boundItem");}
    private String boundUrl(PlayerActivity a){String[] url={null};inst.runOnMainSync(()->url[0]=bound(a).url);return url[0];}
    @SuppressWarnings("unchecked") private static List<Catalog.Item> playlist(PlayerActivity a){return (List<Catalog.Item>)field(a,"items");}
    private static int number(PlayerActivity a,String name){return (Integer)field(a,name);}
    private static Object field(PlayerActivity a,String name){
        try{Field f=PlayerActivity.class.getDeclaredField(name);f.setAccessible(true);return f.get(a);}catch(Exception e){throw new AssertionError(e);}
    }
    private void finish(PlayerActivity a){
        // A failed recreate assertion must not leave any test player running.
        inst.runOnMainSync(()->{for(Stage stage:Stage.values())for(Activity activity:new ArrayList<>(ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(stage)))if(activity instanceof PlayerActivity&&!activity.isFinishing()&&!activity.isDestroyed())activity.finish();});
        inst.waitForIdleSync();
    }
    @SuppressWarnings("unchecked") private static void restore(SharedPreferences prefs,Map<String,?> snapshot){
        SharedPreferences.Editor editor=prefs.edit().clear();
        for(Map.Entry<String,?> entry:snapshot.entrySet()){
            String key=entry.getKey();Object value=entry.getValue();
            if(value instanceof String)editor.putString(key,(String)value);else if(value instanceof Long)editor.putLong(key,(Long)value);
            else if(value instanceof Boolean)editor.putBoolean(key,(Boolean)value);else if(value instanceof Integer)editor.putInt(key,(Integer)value);
            else if(value instanceof Float)editor.putFloat(key,(Float)value);else if(value instanceof Set)editor.putStringSet(key,(Set<String>)value);
        }editor.commit();
    }
}
