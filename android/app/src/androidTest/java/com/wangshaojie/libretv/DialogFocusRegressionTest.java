package com.wangshaojie.libretv;

import android.app.Dialog;
import android.app.Instrumentation;
import android.content.Intent;
import android.graphics.Rect;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

/** Check the shared list dialog across more than one viewport. */
@RunWith(AndroidJUnit4.class)
public class DialogFocusRegressionTest {
    private final Instrumentation inst=InstrumentationRegistry.getInstrumentation();
    @Test public void longListCanScrollPickExactRowAndCancel()throws Exception{
        MainActivity a=(MainActivity)inst.startActivitySync(new Intent(inst.getTargetContext(),MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        Dialog[] dialog={null};int[] selected={-1};String[] labels=new String[16];
        for(int n=0;n<labels.length;n++)labels[n]="验收选项 "+(n+1);
        try{
            inst.setInTouchMode(false);
            inst.runOnMainSync(()->dialog[0]=UiDialog.list(a,"长列表验收",labels,0,n->selected[0]=n));
            await("window focus",dialog[0],()->dialog[0].getWindow().getDecorView().hasWindowFocus());
            if(Ui.tv(a)){
                // Close remains reachable and visible, then navigate upward across
                // viewport boundaries. Never select a row programmatically on TV.
                await("initial Close",dialog[0],()->focused(dialog[0],"关闭")&&visible(dialog[0],"关闭"));
                press(KeyEvent.KEYCODE_DPAD_UP);
                await("last row after UP",dialog[0],()->focused(dialog[0],labels[15])&&visible(dialog[0],labels[15]));
                for(int n=14;n>=1;n--){final String expected=labels[n];press(KeyEvent.KEYCODE_DPAD_UP);await("UP to "+expected,dialog[0],()->focused(dialog[0],expected)&&visible(dialog[0],expected));}
                press(KeyEvent.KEYCODE_DPAD_DOWN);await("DOWN to row 3",dialog[0],()->focused(dialog[0],labels[2])&&visible(dialog[0],labels[2]));
                press(KeyEvent.KEYCODE_DPAD_CENTER);
            }else{
                inst.runOnMainSync(()->{
                    View label=find(dialog[0].getWindow().getDecorView(),labels[2]);assertNotNull(label);
                    View row=label;while(!row.isClickable())row=(View)row.getParent();
                    assertTrue(row.performClick());
                });
            }
            await("selected and dismissed",dialog[0],()->!dialog[0].isShowing());assertEquals(2,selected[0]);
            inst.runOnMainSync(()->dialog[0]=UiDialog.list(a,"长列表取消",labels,0,n->selected[0]=n));
            await("window focus",dialog[0],()->dialog[0].getWindow().getDecorView().hasWindowFocus());
            press(KeyEvent.KEYCODE_BACK);
            await("Back return focus",dialog[0],()->!dialog[0].isShowing()&&a.hasWindowFocus());assertEquals(2,selected[0]);
            if(Ui.tv(a))inst.runOnMainSync(()->assertNotNull(a.getCurrentFocus()));
        }finally{inst.runOnMainSync(()->{if(dialog[0]!=null)dialog[0].dismiss();a.finish();});inst.waitForIdleSync();}
    }
    private static boolean focused(Dialog d,String label){View view=find(d.getWindow().getDecorView(),label);if(view==null)return false;while(!view.isClickable()&&view.getParent() instanceof View)view=(View)view.getParent();return view.hasFocus();}
    private static boolean visible(Dialog d,String label){View view=find(d.getWindow().getDecorView(),label);Rect rect=new Rect();return view!=null&&view.getGlobalVisibleRect(rect)&&rect.height()>=view.getHeight();}
    private static View find(View view,String label){if(view instanceof TextView&&label.contentEquals(((TextView)view).getText()))return view;if(view instanceof ViewGroup){ViewGroup group=(ViewGroup)view;for(int n=0;n<group.getChildCount();n++){View found=find(group.getChildAt(n),label);if(found!=null)return found;}}return null;}
    private void press(int key){inst.sendKeyDownUpSync(key);inst.waitForIdleSync();}
    private interface Check{boolean ok();}
    private void await(String stage,Dialog dialog,Check check)throws Exception{long deadline=System.currentTimeMillis()+5000;boolean[] passed={false};do{inst.runOnMainSync(()->passed[0]=check.ok());if(passed[0])return;Thread.sleep(100);}while(System.currentTimeMillis()<deadline);
        String[] actual={"none"};inst.runOnMainSync(()->{View focus=dialog.getCurrentFocus();if(focus!=null){actual[0]=focus.toString();if(focus instanceof TextView)actual[0]+=" "+((TextView)focus).getText();else if(focus instanceof ViewGroup){ViewGroup group=(ViewGroup)focus;for(int n=0;n<group.getChildCount();n++)if(group.getChildAt(n) instanceof TextView)actual[0]+=" "+((TextView)group.getChildAt(n)).getText();}}});
        fail(stage+" focus/visibility did not settle; actual="+actual[0]);
    }
}
