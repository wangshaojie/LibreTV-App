package com.wangshaojie.libretv;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.util.*;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class DocumentPickerTest {
    @Test public void legacyPickerIsTriedOnlyWhenDocumentsUiIsMissing(){
        List<String> actions=new ArrayList<>();
        assertTrue(DocumentPicker.openImport((intent,request)->{
            actions.add(intent.getAction());
            assertEquals(21,request);assertTrue(intent.hasCategory(Intent.CATEGORY_OPENABLE));
            if(Intent.ACTION_OPEN_DOCUMENT.equals(intent.getAction()))throw new ActivityNotFoundException("No DocumentsUI");
        },21));
        assertEquals(Arrays.asList(Intent.ACTION_OPEN_DOCUMENT,Intent.ACTION_GET_CONTENT),actions);
        actions.clear();
        assertTrue(DocumentPicker.openImport((intent,request)->actions.add(intent.getAction()),21));
        assertEquals(Collections.singletonList(Intent.ACTION_OPEN_DOCUMENT),actions);
    }
    @Test public void noFilePickerReturnsFailureInsteadOfCrashingAndNoFakeExport(){
        List<String> actions=new ArrayList<>();
        assertFalse(DocumentPicker.openImport((intent,request)->{
            actions.add(intent.getAction());
            throw new ActivityNotFoundException("No picker");
        },21));
        assertEquals(Arrays.asList(Intent.ACTION_OPEN_DOCUMENT,Intent.ACTION_GET_CONTENT),actions);
        assertFalse(DocumentPicker.openExport((intent,request)->{
            assertEquals(Intent.ACTION_CREATE_DOCUMENT,intent.getAction());assertEquals(22,request);
            throw new SecurityException("Unavailable save provider");
        },22,"backup.json"));
    }
}
