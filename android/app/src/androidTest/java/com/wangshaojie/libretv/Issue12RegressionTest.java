package com.wangshaojie.libretv;

import android.app.Instrumentation;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.ActivityTestRule;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/** Issue #12: reproduce the actual source-management D-pad flow, not isolated focus helpers. */
@RunWith(AndroidJUnit4.class)
@androidx.media3.common.util.UnstableApi
public class Issue12RegressionTest {
    private static final String SAME_NAME="同名回归源";
    private static final String URL_PREFIX="https://example.invalid/issue12/";
    private static final int SOURCE_COUNT=9;
    @Rule public ActivityTestRule<MainActivity> main=new ActivityTestRule<>(MainActivity.class,false,false);

    private Instrumentation instrumentation;
    private Store store;
    private JSONArray previousSources,previousSubs;
    private JSONObject previousOfficialSync;
    private MainActivity activity;

    @Before public void setup()throws Exception{
        instrumentation=InstrumentationRegistry.getInstrumentation();
        store=new Store(instrumentation.getTargetContext());
        previousSources=store.array("sources");
        previousSubs=store.array(Subscriptions.KEY);
        previousOfficialSync=store.object(OfficialSources.SYNCED_AT);
        JSONArray sources=new JSONArray();
        for(int n=0;n<SOURCE_COUNT;n++){
            sources.put(new JSONObject().put("type","vod").put("url",URL_PREFIX+n)
                .put("name",n==1||n==7?SAME_NAME:"回归源 "+n)
                .put("manual",true).put("enabled",true));
        }
        store.put("sources",sources);
        store.put(Subscriptions.KEY,new JSONArray());
        OfficialSources.markSynced(store,System.currentTimeMillis());
        instrumentation.setInTouchMode(false);
        activity=main.launchActivity(null);
        instrumentation.waitForIdleSync();
    }

    @After public void cleanup(){
        if(activity!=null)instrumentation.runOnMainSync(activity::finish);
        instrumentation.waitForIdleSync();
        if(store!=null&&previousSources!=null)store.put("sources",previousSources);
        if(store!=null&&previousSubs!=null)store.put(Subscriptions.KEY,previousSubs);
        if(store!=null&&previousOfficialSync!=null)store.putObject(OfficialSources.SYNCED_AT,previousOfficialSync);
    }

    @Test public void sourceRowsKeepActionFocusHighlightAndScrollAcrossToggleAndReturn()throws Exception{
        focusButtonByText("我的");
        press(KeyEvent.KEYCODE_DPAD_CENTER);
        enterSourcesFromMyPage();

        final List<View> cards=cards();
        assertEquals(SOURCE_COUNT,cards.size());
        // Start with the real toolbar and navigate with key events down to the first card.
        focusButtonByText("全部测活");
        press(KeyEvent.KEYCODE_DPAD_DOWN);
        assertFocused(cards.get(0));
        // Sony report: entering from the left rail must be as reliable as
        // entering from the toolbar. Return to the very same card/control.
        if(Ui.tv(activity)){
            press(KeyEvent.KEYCODE_DPAD_LEFT);
            instrumentation.runOnMainSync(()->assertEquals("我的",((Button)activity.getCurrentFocus()).getText().toString()));
            press(KeyEvent.KEYCODE_DPAD_RIGHT);
            assertFocused(cards.get(0));
        }
        instrumentation.runOnMainSync(()->{
            assertEquals(Ui.ACCENT_SOFT,backgroundCenter(cards.get(0)));
            assertEquals(Ui.CARD,backgroundCenter(cards.get(1)));
        });
        press(KeyEvent.KEYCODE_DPAD_DOWN);
        assertFocused(cards.get(1));
        press(KeyEvent.KEYCODE_DPAD_DOWN);
        assertFocused(cards.get(2));
        press(KeyEvent.KEYCODE_DPAD_UP);
        assertFocused(cards.get(1));

        // Right enters the toggle; down continues into the corresponding toggle
        // on subsequent sources (including below the viewport and same-name rows).
        press(KeyEvent.KEYCODE_DPAD_RIGHT);
        assertFocused(toggle(cards.get(1)));
        for(int n=2;n<=7;n++){
            press(KeyEvent.KEYCODE_DPAD_DOWN);
            assertFocused(toggle(cards.get(n)));
        }
        final Button target=toggle(cards.get(7));
        final Button duplicate=toggle(cards.get(1));
        assertEquals(duplicate.getContentDescription(),target.getContentDescription());
        assertFalse(target.getContentDescription().toString().contains(URL_PREFIX));
        instrumentation.runOnMainSync(()->{
            assertEquals(Ui.ACCENT,backgroundCenter(target));
            assertEquals(Ui.ON_ACCENT,target.getCurrentTextColor());
        });
        press(KeyEvent.KEYCODE_DPAD_RIGHT);
        assertFocused(action(cards.get(7),"编辑"));
        press(KeyEvent.KEYCODE_DPAD_RIGHT);
        assertFocused(action(cards.get(7),"更多"));
        press(KeyEvent.KEYCODE_DPAD_LEFT);
        assertFocused(action(cards.get(7),"编辑"));
        press(KeyEvent.KEYCODE_DPAD_LEFT);
        assertFocused(target);

        ScrollView scroll=scrollOf(target);
        int before=scrollY(scroll);
        assertTrue("Navigate far enough to require list scrolling",before>0);
        // A held OK has one key-up; it must toggle this source only once.
        long down=SystemClock.uptimeMillis();
        instrumentation.sendKeySync(new KeyEvent(down,down,KeyEvent.ACTION_DOWN,KeyEvent.KEYCODE_DPAD_CENTER,0));
        instrumentation.sendKeySync(new KeyEvent(down,SystemClock.uptimeMillis(),KeyEvent.ACTION_DOWN,KeyEvent.KEYCODE_DPAD_CENTER,1));
        instrumentation.sendKeySync(new KeyEvent(down,SystemClock.uptimeMillis(),KeyEvent.ACTION_UP,KeyEvent.KEYCODE_DPAD_CENTER,0));
        instrumentation.waitForIdleSync();
        assertFocused(target);
        instrumentation.runOnMainSync(()->{
            assertEquals("已停用",target.getText().toString());
            assertEquals("已启用",duplicate.getText().toString());
            assertEquals("In-place toggle must not scroll or rebuild row",before,scroll.getScrollY());
        });
        assertFalse(isEnabled(7));
        assertTrue(isEnabled(1));

        // Leave the page then open it again; focus identity must survive rebuilding
        // and distinguish identical accessible names without putting the URL in a label.
        press(KeyEvent.KEYCODE_BACK);
        enterSourcesFromMyPage();
        List<View> restored=cards();
        assertEquals(SOURCE_COUNT,restored.size());
        Button restoredTarget=toggle(restored.get(7));
        assertNotSame(target,restoredTarget);
        assertFocused(restoredTarget);
        assertTrue(scrollY(scrollOf(restoredTarget))>0);
        instrumentation.runOnMainSync(()->assertEquals("已停用",restoredTarget.getText().toString()));
        press(KeyEvent.KEYCODE_DPAD_UP);
        assertFocused(toggle(restored.get(6)));
        press(KeyEvent.KEYCODE_DPAD_DOWN);
        assertFocused(restoredTarget);
        press(KeyEvent.KEYCODE_DPAD_CENTER);
        instrumentation.waitForIdleSync();
        assertFocused(restoredTarget);
        assertTrue(isEnabled(7));

        // Phone variant: a first real touch on a different button must still
        // click immediately (not be eaten by the new remote-focus routing).
        if(!Ui.tv(activity)){
            press(KeyEvent.KEYCODE_DPAD_RIGHT);
            assertFocused(action(restored.get(7),"编辑"));
            tap(restoredTarget);
            assertFalse("A single touch must toggle, even if focus was on Edit",isEnabled(7));
            instrumentation.runOnMainSync(()->assertEquals("已停用",restoredTarget.getText().toString()));
        }
    }

    private void tap(View target){
        Rect[] bounds={null};
        instrumentation.runOnMainSync(()->{
            Rect local=new Rect();
            assertTrue(target.getGlobalVisibleRect(local));
            int[] screen=new int[2],window=new int[2];
            target.getLocationOnScreen(screen);
            target.getLocationInWindow(window);
            local.offset(screen[0]-window[0],screen[1]-window[1]);
            bounds[0]=local;
        });
        long now=SystemClock.uptimeMillis();
        MotionEvent down=MotionEvent.obtain(now,now,MotionEvent.ACTION_DOWN,bounds[0].centerX(),bounds[0].centerY(),0);
        MotionEvent up=MotionEvent.obtain(now,SystemClock.uptimeMillis(),MotionEvent.ACTION_UP,bounds[0].centerX(),bounds[0].centerY(),0);
        try{
            instrumentation.sendPointerSync(down);
            instrumentation.sendPointerSync(up);
            instrumentation.waitForIdleSync();
        }finally{down.recycle();up.recycle();}
    }

    private void enterSourcesFromMyPage(){
        instrumentation.runOnMainSync(()->{
            View entry=exactText(activity.getWindow().getDecorView(),"源管理");
            assertNotNull("My-page source management entry exists",entry);
            View card=entry;
            while(card!=null&&(!card.isClickable()||!card.isFocusable())){
                card=card.getParent() instanceof View?(View)card.getParent():null;
            }
            assertNotNull(card);
            assertTrue(card.requestFocus());
        });
        press(KeyEvent.KEYCODE_DPAD_CENTER);
        instrumentation.waitForIdleSync();
    }
    private void focusButtonByText(String text){
        instrumentation.runOnMainSync(()->{
            View button=exactText(activity.getWindow().getDecorView(),text);
            assertTrue("Expected focusable button "+text,button instanceof Button);
            assertTrue(button.requestFocus());
        });
    }
    private void press(int key){
        instrumentation.sendKeyDownUpSync(key);
        instrumentation.waitForIdleSync();
    }
    private void assertFocused(View view){
        instrumentation.runOnMainSync(()->assertSame("Remote must focus expected action",view,activity.getCurrentFocus()));
    }
    private boolean isEnabled(int index){
        return store.array("sources").optJSONObject(index).optBoolean("enabled",true);
    }
    private List<View> cards(){
        List<View> found=new ArrayList<>();
        instrumentation.runOnMainSync(()->collectCards(activity.getWindow().getDecorView(),found));
        return found;
    }
    private static void collectCards(View view,List<View> found){
        CharSequence desc=view.getContentDescription();
        if(desc!=null&&desc.toString().startsWith("源 ")&&view instanceof ViewGroup){found.add(view);return;}
        if(view instanceof ViewGroup){
            ViewGroup group=(ViewGroup)view;
            for(int n=0;n<group.getChildCount();n++)collectCards(group.getChildAt(n),found);
        }
    }
    private static View exactText(View view,String text){
        if(view instanceof TextView&&text.contentEquals(((TextView)view).getText()))return view;
        if(view instanceof ViewGroup)for(int n=0;n<((ViewGroup)view).getChildCount();n++){
            View found=exactText(((ViewGroup)view).getChildAt(n),text);
            if(found!=null)return found;
        }
        return null;
    }
    private Button toggle(View card){
        Button[] result={null};
        instrumentation.runOnMainSync(()->{
            View view=exactText(card,"已启用");
            if(view==null)view=exactText(card,"已停用");
            assertTrue(view instanceof Button);
            result[0]=(Button)view;
        });
        return result[0];
    }
    private View action(View card,String text){
        View[] result={null};
        instrumentation.runOnMainSync(()->{
            result[0]=exactText(card,text);
            assertNotNull(result[0]);
        });
        return result[0];
    }
    private static ScrollView scrollOf(View view){
        for(View current=view;current!=null;current=current.getParent() instanceof View?(View)current.getParent():null)
            if(current instanceof ScrollView)return (ScrollView)current;
        throw new AssertionError("Expected a source-card scroll container");
    }
    private int scrollY(ScrollView scroll){
        int[] result={0};
        instrumentation.runOnMainSync(()->result[0]=scroll.getScrollY());
        return result[0];
    }
    /** Drawable rendering verifies actual state-selected color even on API 21 (getColor requires API 24). */
    private static int backgroundCenter(View view){
        Drawable drawable=view.getBackground();
        assertNotNull(drawable);
        Rect old=new Rect(drawable.getBounds());
        Bitmap bitmap=Bitmap.createBitmap(64,64,Bitmap.Config.ARGB_8888);
        try{
            drawable.setBounds(0,0,64,64);
            drawable.draw(new Canvas(bitmap));
            return bitmap.getPixel(32,32);
        }finally{
            drawable.setBounds(old);
            bitmap.recycle();
        }
    }
}
