package com.wangshaojie.libretv;

import android.graphics.Bitmap;

import com.google.zxing.EncodeHintType;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;
import com.google.zxing.qrcode.encoder.ByteMatrix;
import com.google.zxing.qrcode.encoder.Encoder;

import java.util.Arrays;
import java.util.EnumMap;
import java.util.Map;

/**
 * 配置页地址的二维码。
 *
 * 电视上最麻烦的一步是「把 IP 和端口敲进手机浏览器」，所以这里把地址画成二维码贴出来，
 * 手机扫一下就能直达。编码交给 zxing 的 core（纯 Java，约 600 KB，不含 Android 依赖），
 * 这里只负责按整数倍放大——非整数倍会让模块宽窄不一，远距离很难扫。
 */
final class QrCode {
    /** 二维码四周的静默区，标准要求 4 个模块宽，少了识别率明显下降。 */
    private static final int QUIET = 4;

    private QrCode() { }

    static ByteMatrix encode(String text) throws Exception {
        Map<EncodeHintType, Object> hints = new EnumMap<>(EncodeHintType.class);
        hints.put(EncodeHintType.CHARACTER_SET, "UTF-8");
        hints.put(EncodeHintType.MARGIN, QUIET);
        // M 级纠错：能容忍约 15% 面积污损，黑白对比下体积也还小
        return Encoder.encode(text, ErrorCorrectionLevel.M, hints).getMatrix();
    }

    /**
     * 生成 ARGB 像素。单独抽出来是为了能在 JVM 上直接验证：
     * 测试程序拿到的和 Android 画进 Bitmap 的是同一组像素。
     *
     * outDim[0] 回传实际边长（total × scale），调用方据此居中。
     */
    static int[] pixels(String text, int sizePx, int[] outDim) throws Exception {
        ByteMatrix matrix = encode(text);
        int modules = matrix.getWidth();
        int total = modules + QUIET * 2;
        int scale = Math.max(1, sizePx / total);
        int dim = total * scale;
        int[] pixels = new int[dim * dim];
        Arrays.fill(pixels, 0xFFFFFFFF);
        for (int y = 0; y < modules; y++) {
            for (int x = 0; x < modules; x++) {
                if (matrix.get(x, y) != 1) continue;
                int left = (x + QUIET) * scale, top = (y + QUIET) * scale;
                for (int dy = 0; dy < scale; dy++) {
                    int offset = (top + dy) * dim + left;
                    for (int dx = 0; dx < scale; dx++) pixels[offset + dx] = 0xFF000000;
                }
            }
        }
        if (outDim != null && outDim.length > 0) outDim[0] = dim;
        return pixels;
    }

    /**
     * 画成 Bitmap；任何失败都返回 null，调用方按「没有二维码」处理。
     *
     * 这里刻意 catch Throwable 而不是 Exception：二维码只是锦上添花，
     * 万一 zxing 因为混淆、缺类（NoClassDefFoundError）或图片过大（OutOfMemoryError）
     * 出问题，也绝不能让整个「源管理」页面跟着崩掉。
     */
    static Bitmap bitmap(String text, int sizePx) {
        try {
            int[] dim = new int[1];
            int[] pixels = pixels(text, sizePx, dim);
            Bitmap bitmap = Bitmap.createBitmap(dim[0], dim[0], Bitmap.Config.ARGB_8888);
            bitmap.setPixels(pixels, 0, dim[0], 0, 0, dim[0], dim[0]);
            return bitmap;
        } catch (Throwable e) {
            return null;
        }
    }
}