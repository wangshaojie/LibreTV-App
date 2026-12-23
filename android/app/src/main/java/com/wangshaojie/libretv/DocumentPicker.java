package com.wangshaojie.libretv;

import android.content.ActivityNotFoundException;
import android.content.Intent;

/** A number of Android TV ROMs ship a legacy picker but no DocumentsUI; some have neither. */
final class DocumentPicker {
    private DocumentPicker(){}
    interface Starter { void start(Intent intent,int request); }
    static boolean openImport(Starter starter,int request){
        return tryStart(starter,new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE),request)
            ||tryStart(starter,new Intent(Intent.ACTION_GET_CONTENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE),request);
    }
    static boolean openExport(Starter starter,int request,String filename){
        return tryStart(starter,new Intent(Intent.ACTION_CREATE_DOCUMENT).setType("application/json")
            .addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_TITLE,filename),request);
    }
    private static boolean tryStart(Starter starter,Intent intent,int request){
        try{starter.start(intent,request);return true;}
        catch(ActivityNotFoundException|SecurityException e){return false;}
    }
}
