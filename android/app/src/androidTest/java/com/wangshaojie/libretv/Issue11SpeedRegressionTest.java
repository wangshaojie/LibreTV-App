package com.wangshaojie.libretv;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;

import androidx.media3.common.Player;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry;
import androidx.test.runner.lifecycle.Stage;

import org.json.JSONArray;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/** #11: select the speed through the actual player control and assert real Media3 parameters. */
@RunWith(AndroidJUnit4.class)
@androidx.media3.common.util.UnstableApi
public class Issue11SpeedRegressionTest {
    private Instrumentation i;
    private Context context;
    private Store store;
    private SharedPreferences prefs;
    private Object oldSpeed;
    private JSONArray oldHistory;
    private final List<File> samples=new ArrayList<>();
    private Field playerField,boundField;
    private Catalog.Item episode1,episode2,live;

    @Before public void setup()throws Exception{
        i=InstrumentationRegistry.getInstrumentation();
        context=i.getTargetContext();
        prefs=context.getSharedPreferences("libretv",Context.MODE_PRIVATE);
        store=new Store(context);
        oldSpeed=prefs.getAll().get(Store.VOD_PLAYBACK_SPEED);
        oldHistory=store.array("history");
        prefs.edit().remove(Store.VOD_PLAYBACK_SPEED).commit();
        playerField=PlayerActivity.class.getDeclaredField("player");
        playerField.setAccessible(true);
        boundField=PlayerActivity.class.getDeclaredField("boundItem");
        boundField.setAccessible(true);
        episode1=sample("第1集 测试",false);
        episode2=sample("第2集 测试",false);
        live=sample("直播测试",true);
        i.setInTouchMode(false);
    }

    @After public void cleanup(){
        if(i==null)return;
        i.runOnMainSync(()->{
            for(Stage stage:Stage.values())
                for(Activity activity:new ArrayList<>(ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(stage)))
                    if(activity instanceof PlayerActivity&&!activity.isFinishing()&&!activity.isDestroyed())activity.finish();
        });
        i.waitForIdleSync();
        if(oldHistory!=null)store.put("history",oldHistory);
        if(prefs!=null){
            SharedPreferences.Editor editor=prefs.edit().remove(Store.VOD_PLAYBACK_SPEED);
            if(oldSpeed instanceof Float)editor.putFloat(Store.VOD_PLAYBACK_SPEED,(Float)oldSpeed);
            else if(oldSpeed instanceof String)editor.putString(Store.VOD_PLAYBACK_SPEED,(String)oldSpeed);
            else if(oldSpeed instanceof Integer)editor.putInt(Store.VOD_PLAYBACK_SPEED,(Integer)oldSpeed);
            else if(oldSpeed instanceof Long)editor.putLong(Store.VOD_PLAYBACK_SPEED,(Long)oldSpeed);
            else if(oldSpeed instanceof Boolean)editor.putBoolean(Store.VOD_PLAYBACK_SPEED,(Boolean)oldSpeed);
            for(File file:samples){editor.remove("position:"+file.toURI().toString());file.delete();}
            editor.commit();
        }
    }

    @Test public void speedSurvivesEpisodeChangeRecreationAndReopenAndNeverLeaksToLive()throws Exception{
        PlayerActivity player=launch(episode1,episode2);
        pauseReady(player,episode1);
        assertSpeed(player,1f,false);
        chooseSpeed(player,"1.5×");
        assertSpeed(player,1.5f,false);
        assertEquals(1.5f,store.vodPlaybackSpeed(),0f);

        // TV next-episode button / phone episode picker are real UI entry points.
        nextEpisode(player,episode2);
        pauseReady(player,episode2);
        assertSpeed(player,1.5f,false);

        // Real Activity recreation releases ExoPlayer and creates another one;
        // preference must be applied even when the Java Activity fields are new.
        PlayerActivity beforeRecreate=player;
        ExoPlayer[] previous={null};
        i.runOnMainSync(()->{previous[0]=exo(beforeRecreate);beforeRecreate.recreate();});
        player=awaitRecreated(beforeRecreate);
        pauseReady(player,null);
        PlayerActivity recreated=player;
        i.runOnMainSync(()->assertNotSame(previous[0],exo(recreated)));
        assertSpeed(player,1.5f,false);
        close(player);

        // Reopen a VOD in an independent PlayerActivity, then switch to a
        // live-marked fixture within the same instance (detect an inherited rate).
        player=launch(episode1,live,episode2);
        pauseReady(player,episode1);
        assertSpeed(player,1.5f,false);
        nextEpisode(player,live);
        pauseReady(player,live);
        assertSpeed(player,1f,true);
        clickControl(player,"直播固定");
        assertSpeed(player,1f,true);
        assertEquals("Live control must not modify the VOD preference",1.5f,store.vodPlaybackSpeed(),0f);
        nextEpisode(player,episode2);
        pauseReady(player,episode2);
        assertSpeed(player,1.5f,false);
        chooseSpeed(player,"1.0×");
        assertSpeed(player,1f,false);
        assertEquals(1f,store.vodPlaybackSpeed(),0f);
        close(player);

        // Android SharedPreferences throws on a type mismatch; playback must
        // still launch at normal rate with a malformed stored value.
        prefs.edit().putString(Store.VOD_PLAYBACK_SPEED,"not-a-float").commit();
        player=launch(episode1);
        pauseReady(player,episode1);
        assertSpeed(player,1f,false);
        close(player);
    }

    private Catalog.Item sample(String title,boolean isLive)throws Exception{
        File file=File.createTempFile("speed-regression-", ".mp4",context.getCacheDir());
        samples.add(file);
        try(InputStream in=i.getContext().getAssets().open("sample.mp4");OutputStream out=new FileOutputStream(file)){
            byte[] bytes=new byte[8192];int n;while((n=in.read(bytes))!=-1)out.write(bytes,0,n);
        }
        Catalog.Item item=new Catalog.Item();
        item.title=title;item.url=file.toURI().toString();item.live=isLive;
        return item;
    }

    private PlayerActivity launch(Catalog.Item... items){
        JSONArray list=new JSONArray();
        for(Catalog.Item item:items)list.put(item.json());
        Intent intent=new Intent(context,PlayerActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra("items",list.toString());
        PlayerActivity activity=(PlayerActivity)i.startActivitySync(intent);
        i.waitForIdleSync();
        return activity;
    }

    private ExoPlayer exo(PlayerActivity activity){
        try{return (ExoPlayer)playerField.get(activity);}catch(IllegalAccessException e){throw new AssertionError(e);}
    }
    private Catalog.Item bound(PlayerActivity activity){
        try{return (Catalog.Item)boundField.get(activity);}catch(IllegalAccessException e){throw new AssertionError(e);}
    }

    private interface Check{boolean check();}
    private void await(String message,Check check,long timeout)throws Exception{
        long deadline=SystemClock.uptimeMillis()+timeout;
        boolean[] ok={false};
        do{
            i.runOnMainSync(()->ok[0]=check.check());
            if(ok[0])return;
            Thread.sleep(100);
        }while(SystemClock.uptimeMillis()<deadline);
        assertTrue(message,ok[0]);
    }

    private void pauseReady(PlayerActivity activity,Catalog.Item expected)throws Exception{
        // Pause as soon as the intended source is READY so the short fixture
        // cannot auto-advance before the subsequent UI interaction.
        await("Expected media did not become playable",()->{
            ExoPlayer p=exo(activity);Catalog.Item b=bound(activity);
            if(p==null||b==null||(expected!=null&&!expected.url.equals(b.url)))return false;
            if(p.getPlaybackState()!=Player.STATE_READY||p.getVideoSize().width<=0)return false;
            p.pause();return true;
        },15000);
    }

    private PlayerActivity awaitRecreated(PlayerActivity previous)throws Exception{
        PlayerActivity[] result={null};
        await("PlayerActivity did not recreate",()->{
            for(Activity a:ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED))
                if(a instanceof PlayerActivity&&a!=previous&&!a.isFinishing()&&!a.isDestroyed()){
                    result[0]=(PlayerActivity)a;return true;
                }
            return false;
        },15000);
        return result[0];
    }

    private void close(PlayerActivity activity)throws Exception{
        i.runOnMainSync(activity::finish);
        await("Player was not destroyed",activity::isDestroyed,5000);
        i.waitForIdleSync();
    }

    private void assertSpeed(PlayerActivity activity,float expected,boolean isLive){
        i.runOnMainSync(()->{
            assertNotNull(exo(activity));
            assertEquals(expected,exo(activity).getPlaybackParameters().speed,.001f);
            String expectedLabel=(isLive?"直播固定 ":"默认点播倍速 ")+PlaybackSpeed.label(expected);
            Button speed=findControl(activity.getWindow().getDecorView(),expectedLabel);
            assertNotNull("Current speed control should expose "+expectedLabel,speed);
            assertEquals(PlaybackSpeed.label(expected),speed.getText().toString());
        });
    }

    private void chooseSpeed(PlayerActivity activity,String label)throws Exception{
        clickControl(activity,"默认点播倍速 ");
        clickDialogText(label);
        i.waitForIdleSync();
    }

    private void nextEpisode(PlayerActivity activity,Catalog.Item item)throws Exception{
        if(Ui.tv(activity))clickControl(activity,boundIsLive(activity)?"下一台":"下一集");
        else{
            clickControl(activity,"选集");
            clickDialogText(sheetCellLabel(activity,item));
        }
    }
    /** 新版选集弹层用两位集号数字格（第 2 集 → 02），按目标集在播放列表里的位置算标签。 */
    private String sheetCellLabel(PlayerActivity activity,Catalog.Item target)throws Exception{
        Field itemsField=PlayerActivity.class.getDeclaredField("items");itemsField.setAccessible(true);
        int[] position={-1};
        i.runOnMainSync(()->{try{
            List<?> items=(List<?>)itemsField.get(activity);
            for(int n=0;n<items.size();n++)if(((Catalog.Item)items.get(n)).title.equals(target.title)){position[0]=n;break;}
        }catch(Exception e){throw new RuntimeException(e);}});
        assertTrue("Episode missing from player list: "+target.title,position[0]>=0);
        return String.format(java.util.Locale.ROOT,"%02d",position[0]+1);
    }
    private boolean boundIsLive(PlayerActivity activity){
        boolean[] live={false};
        i.runOnMainSync(()->live[0]=bound(activity).live);
        return live[0];
    }

    private void clickControl(PlayerActivity activity,String startsWith)throws Exception{
        Button[] button={null};
        i.runOnMainSync(()->button[0]=findControl(activity.getWindow().getDecorView(),startsWith));
        assertNotNull("Player control missing: "+startsWith,button[0]);
        boolean[] visible={false};
        i.runOnMainSync(()->visible[0]=button[0].isShown());
        if(!visible[0])i.sendKeyDownUpSync(KeyEvent.KEYCODE_MENU);
        await("Control did not become visible: "+startsWith,()->button[0].isShown(),3000);
        // Test the actual visible button callback, not pickSpeed()/change() directly.
        i.runOnMainSync(()->assertTrue(button[0].performClick()));
        i.waitForIdleSync();
    }

    private static Button findControl(View view,String prefix){
        CharSequence description=view.getContentDescription();
        if(view instanceof Button&&description!=null&&description.toString().startsWith(prefix))return (Button)view;
        if(view instanceof ViewGroup)for(int n=0;n<((ViewGroup)view).getChildCount();n++){
            Button found=findControl(((ViewGroup)view).getChildAt(n),prefix);
            if(found!=null)return found;
        }
        return null;
    }

    private void clickDialogText(String exact)throws Exception{
        // Dialog owns a separate window: select the actual row via Android's
        // accessibility UI automation, rather than invoking a private callback.
        long deadline=SystemClock.uptimeMillis()+5000;
        do{
            AccessibilityNodeInfo root=i.getUiAutomation().getRootInActiveWindow();
            if(root!=null){
                List<AccessibilityNodeInfo> nodes=root.findAccessibilityNodeInfosByText(exact);
                boolean clicked=false;
                try{
                    for(AccessibilityNodeInfo node:nodes){
                        CharSequence text=node.getText(),description=node.getContentDescription();
                        if(((text!=null&&exact.contentEquals(text))||(description!=null&&exact.contentEquals(description)))&&clickAncestor(node)){
                            clicked=true;break;
                        }
                    }
                }finally{
                    for(AccessibilityNodeInfo node:nodes)node.recycle();
                    root.recycle();
                }
                if(clicked){i.waitForIdleSync();return;}
            }
            Thread.sleep(100);
        }while(SystemClock.uptimeMillis()<deadline);
        fail("Could not select dialog row: "+exact);
    }

    private static boolean clickAncestor(AccessibilityNodeInfo node){
        AccessibilityNodeInfo current=node;
        try{
            while(current!=null){
                if(current.isClickable()&&current.isVisibleToUser()&&current.performAction(AccessibilityNodeInfo.ACTION_CLICK))return true;
                AccessibilityNodeInfo parent=current.getParent();
                if(current!=node)current.recycle();
                current=parent;
            }
            return false;
        }finally{if(current!=null&&current!=node)current.recycle();}
    }
}
