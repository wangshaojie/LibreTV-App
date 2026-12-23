package com.wangshaojie.libretv;

import android.graphics.Rect;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Explicit remote-control navigation for the source-management screen.
 *
 * Geometric FocusFinder cannot reliably traverse nested buttons in a scrolling
 * card (especially when the next card is below the viewport). Each source has
 * four logical positions: card, toggle, edit and more. Up/down keep the same
 * action on the adjacent source; left/right traverse actions; left from the
 * card returns to TV navigation. Touch remains handled by the actual buttons.
 */
final class SourceFocusNavigator {
    private static final String[] ACTIONS = {"card", "toggle", "edit", "more"};
    private static final class Cell {
        final int row, column;
        final String key;
        Cell(int row, int column, String key) { this.row=row; this.column=column; this.key=key; }
    }

    private final List<View[]> rows=new ArrayList<>();
    private final List<View> tools=new ArrayList<>();
    private final Map<String,View> controls=new HashMap<>();
    private String lastKey;

    /** Clear references when a page is rebuilt or left. */
    void clear(){rows.clear();tools.clear();controls.clear();lastKey=null;}

    void addTools(ViewGroup bar){
        for(int n=0;n<bar.getChildCount();n++){
            View view=bar.getChildAt(n);
            if(!view.isFocusable())continue;
            int column=tools.size();
            tools.add(view);
            register(view,new Cell(-1,column,"source-tools:"+column));
        }
    }

    void addRow(String sourceKey,View card,View enabled,View edit,View more){
        View[] row={card,enabled,edit,more};
        int index=rows.size();
        rows.add(row);
        for(int n=0;n<row.length;n++){
            // Private view tag (not contentDescription): duplicate display names
            // remain independent, and a source URL is never an accessibility label.
            register(row[n],new Cell(index,n,"source-row:"+ACTIONS[n]+":"+sourceKey));
        }
    }

    private void register(View view,Cell cell){
        view.setTag(cell);
        controls.put(cell.key,view);
        View.OnFocusChangeListener prior=view.getOnFocusChangeListener();
        view.setOnFocusChangeListener((v,focused)->{
            if(focused)lastKey=cell.key;
            if(prior!=null)prior.onFocusChange(v,focused);
        });
    }

    static String keyOf(View view){
        Object tag=view==null?null:view.getTag();
        return tag instanceof Cell?((Cell)tag).key:null;
    }

    String lastKey(){return lastKey;}

    boolean move(View focused,int direction,View nav,View back,boolean fromNavigation){
        if(focused==null)return false;
        Object tag=focused.getTag();
        View target=null;
        if(tag instanceof Cell){
            Cell cell=(Cell)tag;
            if(cell.row==-1){
                switch(direction){
                    case KeyEvent.KEYCODE_DPAD_DOWN:
                        target=rows.isEmpty()?focused:rows.get(0)[0];break;
                    case KeyEvent.KEYCODE_DPAD_UP:
                        target=back==null?focused:back;break;
                    case KeyEvent.KEYCODE_DPAD_LEFT:
                        target=cell.column>0?tools.get(cell.column-1):(nav==null?focused:nav);break;
                    case KeyEvent.KEYCODE_DPAD_RIGHT:
                        target=cell.column+1<tools.size()?tools.get(cell.column+1):focused;break;
                    default:return false;
                }
            }else{
                switch(direction){
                    case KeyEvent.KEYCODE_DPAD_UP:
                        target=cell.row>0?rows.get(cell.row-1)[cell.column]:(tools.isEmpty()?focused:tools.get(Math.min(cell.column,tools.size()-1)));break;
                    case KeyEvent.KEYCODE_DPAD_DOWN:
                        target=cell.row+1<rows.size()?rows.get(cell.row+1)[cell.column]:focused;break;
                    case KeyEvent.KEYCODE_DPAD_LEFT:
                        target=cell.column>0?rows.get(cell.row)[cell.column-1]:(nav==null?focused:nav);break;
                    case KeyEvent.KEYCODE_DPAD_RIGHT:
                        target=cell.column+1<ACTIONS.length?rows.get(cell.row)[cell.column+1]:focused;break;
                    default:return false;
                }
            }
        }else if(fromNavigation&&direction==KeyEvent.KEYCODE_DPAD_RIGHT){
            target=controls.get(lastKey);
            if(target==null)target=rows.isEmpty()?(tools.isEmpty()?null:tools.get(0)):rows.get(0)[0];
        }else if(focused==back&&direction==KeyEvent.KEYCODE_DPAD_DOWN){
            target=tools.isEmpty()?null:tools.get(0);
        }
        if(target==null)return false;
        if(target==focused)return true; // no accidental jump to another column at an edge
        if(!target.isShown()||!target.requestFocus())return false;
        // The next row can be outside ScrollView's arrowScroll limit; focus it
        // first and request the exact descendant rectangle instead of scrolling
        // a screenful while leaving the old card focused.
        Rect bounds=new Rect();
        target.getDrawingRect(bounds);
        target.requestRectangleOnScreen(bounds,true);
        return true;
    }
}
