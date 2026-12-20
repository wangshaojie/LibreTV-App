package com.wangshaojie.libretv;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.os.Build;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * 把网页上传上来的 APK 交给系统安装器。
 *
 * 两点要先说清楚：
 * 1. 非系统签名的应用做不到静默安装，最后一定会弹系统的「是否安装」确认框，
 *    遥控器按一下「安装」即可 —— 但省掉了拷 U 盘、找文件管理器的一整套动作。
 * 2. 主路径用 {@link PackageInstaller}（Android 5.0 就有），它不依赖 content:// 授权，
 *    国产电视 ROM 上更稳；万一被 ROM 禁掉，再退回传统的 ACTION_VIEW 安装界面。
 */
final class ApkInstaller {

    /** 安装结果广播，对应的接收器在清单里声明。 */
    static final String ACTION_RESULT = "com.wangshaojie.libretv.INSTALL_RESULT";
    private static final String SESSION_NAME = "libretv-update.apk";

    private ApkInstaller() { }

    /** 开始安装。调用方负责放到界面线程。 */
    static void install(Activity activity, File apk) {
        install(activity, apk, null);
    }

    /**
     * 开始安装；两条路都被系统挡住时回调 onBlocked，让调用方去引导授权。
     *
     * 调用方不该事先用 canRequestPackageInstalls() 判死：有些电视 ROM 没做
     * 「按应用授权安装未知应用」那一页，这个查询会误报 false，可它的系统安装界面照样能装。
     * 交给系统实际拒绝，我们再补引导，才不会把能装的机器挡住。
     */
    static void install(Activity activity, File apk, Runnable onBlocked) {
        if (apk == null || !apk.isFile()) {
            Ui.message(activity, "安装包不见了，请重新上传");
            return;
        }
        try {
            if (session(activity, apk)) return;
        } catch (Throwable e) {
            // 会话被拒（典型就是没开「安装未知应用」）：记一笔，退到系统安装界面
            android.util.Log.w("LibreTV-Install", "PackageInstaller 不可用，改用安装界面", e);
        }
        try {
            legacy(activity, apk);
            return;
        } catch (Throwable e) {
            android.util.Log.w("LibreTV-Install", "系统安装界面也打不开", e);
        }
        if (onBlocked != null) onBlocked.run();
        else Ui.message(activity, "打开安装程序失败");
    }

    /**
     * 走 PackageInstaller：把文件拷进会话再 commit。
     *
     * commit 要在 session.close() 之前调用，关掉之后再提交会抛异常。
     */
    private static boolean session(Activity activity, File apk) throws Exception {
        PackageInstaller installer = activity.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params =
                new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        int id = installer.createSession(params);
        PackageInstaller.Session session = installer.openSession(id);
        try {
            InputStream in = new FileInputStream(apk);
            try {
                OutputStream out = session.openWrite(SESSION_NAME, 0, apk.length());
                try {
                    byte[] buffer = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
                    session.fsync(out);
                } finally {
                    try { out.close(); } catch (Exception ignored) { }
                }
            } finally {
                try { in.close(); } catch (Exception ignored) { }
            }
            Intent result = new Intent(ACTION_RESULT).setPackage(activity.getPackageName());
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            // Android 12 起必须显式声明可变性：系统要往这个 intent 里回填状态
            if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
            PendingIntent pending = PendingIntent.getBroadcast(activity, id, result, flags);
            session.commit(pending.getIntentSender());
        } finally {
            try { session.close(); } catch (Exception ignored) { }
        }
        return true;
    }

    /** 退路：用系统安装界面打开这个 APK。 */
    private static void legacy(Activity activity, File apk) {
        Uri uri = UpdateProvider.uriFor(apk);
        Intent intent = new Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        activity.startActivity(intent);
    }

    /**
     * 清掉上一次网页上传留下的安装包。
     *
     * 传上来的包一直躺在 cache/update/ 里没人收拾：那是应用私有缓存目录，文件管理器看不见，
     * 文件名又固定成 update.apk，每次上传只是覆盖 —— 所以真正的浪费只有一处：
     * 上次装成功之后，那个几十 MB 的包还占着地方。
     *
     * 放在启动时收拾最稳（那一刻不可能有上传正在进行，ConfigServer 的连接随进程重建）。
     * 两道保险防误删：自己的安装会话还没结束（用户正停在系统确认框）就跳过；
     * 文件是两分钟内刚写下的也不动 —— legacy 那条路上系统安装器可能正读着它。
     */
    static void cleanStale(Context context) {
        try {
            File dir = new File(context.getCacheDir(), "update");
            if (!dir.isDirectory()) return;
            // 上传中断留下的半截文件，肯定没用了，直接清
            File part = new File(dir, "update.apk.part");
            try { if (part.isFile()) part.delete(); } catch (Throwable ignored) { }
            File apk = new File(dir, UpdateProvider.FILE_NAME);
            if (!apk.isFile()) return;
            try {
                if (!context.getPackageManager().getPackageInstaller().getMySessions().isEmpty()) return;
            } catch (Throwable ignored) { }
            if (System.currentTimeMillis() - apk.lastModified() < 2 * 60 * 1000L) return;
            apk.delete();
        } catch (Throwable ignored) { }
    }

    /** 安装结果：只在电视上弹一句，浏览器那边管不到（那边已经收到「已交给安装器」了）。 */
    public static final class ResultReceiver extends BroadcastReceiver {
        @Override public void onReceive(Context context, Intent intent) {
            int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            String message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            String text;
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                text = "请在电视上确认安装";
            } else if (status == PackageInstaller.STATUS_SUCCESS) {
                text = "安装完成";
            } else {
                // 签名冲突是最常见的「传上去装不上」：CI 每次重建 debug 签名时两个包签得不一样。
                // 原生报错是一串英文常量，直接弹给用户看不懂，这里翻成人话。
                String reason = message == null ? "" : message;
                if (reason.contains("INSTALL_FAILED_UPDATE_INCOMPATIBLE") || reason.contains("signatures")) {
                    text = "覆盖安装失败：新包和电视上这版的签名不同，只能先卸载旧版再装";
                } else if (reason.toUpperCase().contains("PERMISSION") || reason.contains("REQUEST_INSTALL_PACKAGES")) {
                    // 走到这里说明会话确实被「安装未知应用」挡住了：下次上传会弹引导
                    text = "电视没允许本应用安装应用：重新上传一次，按电视上的引导授权";
                } else {
                    text = "安装未完成" + (reason.isEmpty() ? "" : "：" + reason);
                }
            }
            try {
                Toast.makeText(context, text, Toast.LENGTH_LONG).show();
            } catch (Throwable ignored) { }
        }
    }
}