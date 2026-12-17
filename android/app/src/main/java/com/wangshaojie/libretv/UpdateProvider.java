package com.wangshaojie.libretv;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * 只读、只暴露一个文件的 ContentProvider。
 *
 * Android 7 以后不能再用 file:// 把文件交给别的应用，而引入 androidx 的 FileProvider
 * 就为这一个用途多背一份依赖，不如手写几十行。
 *
 * 它只在 PackageInstaller 走不通、退回 ACTION_VIEW 时才被用到；
 * 开放路径写死在 getCacheDir()/update/update.apk，外部传不进任何路径。
 */
public final class UpdateProvider extends ContentProvider {

    static final String AUTHORITY_SUFFIX = ".update";
    static final String FILE_NAME = "update.apk";
    private static final String MIME = "application/vnd.android.package-archive";

    /** 把安装包转成可以跨应用读取的 content:// 地址。 */
    static Uri uriFor(File apk) {
        return Uri.parse("content://" + BuildConfig.APPLICATION_ID + AUTHORITY_SUFFIX + "/" + FILE_NAME);
    }

    @Override public boolean onCreate() { return true; }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (getContext() == null) throw new FileNotFoundException("没有上下文");
        File file = new File(new File(getContext().getCacheDir(), "update"), FILE_NAME);
        if (!file.isFile()) throw new FileNotFoundException("安装包不存在");
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public String getType(Uri uri) { return MIME; }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override public Uri insert(Uri uri, ContentValues values) { return null; }

    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { return 0; }

    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { return 0; }
}