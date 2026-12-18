package com.wangshaojie.libretv;

import org.json.*;
import java.util.*;

/**
 * 把本地片源导出为 TVBox 订阅配置（JSON）。
 *
 * 输出结构对齐上游 LibreTV 2.24.3 的 src/lib/tvbox-export.ts：
 *   { spider:"", sites:[...], lives:[...], parses:[], rules:[], ads:[] }
 * - 点播源 → sites：type=1（Apple CMS JSON 接口），searchable/quickSearch/filterable 都是 1，ext 留空；
 * - 直播源 → lives：type=0，url 为 m3u 列表地址（若源条目带 epg 也一并带出）；
 * - site.key 只允许字母、数字、下划线、连字符（TVBox 对含点号的 key 兼容性差），重复时追加 _2、_3…；
 * - 只导出当前启用的源（停用的源不带走），同一地址只出现一次。
 */
final class TvboxExport {
    private TvboxExport() {}

    static JSONObject build(JSONArray sources) throws JSONException {
        JSONArray sites = new JSONArray(), lives = new JSONArray();
        Set<String> usedKeys = new HashSet<>(), seenApis = new HashSet<>(), seenLives = new HashSet<>();
        if (sources != null) for (int n = 0; n < sources.length(); n++) {
            JSONObject source = sources.optJSONObject(n);
            if (source == null || !source.optBoolean("enabled", true)) continue;
            String url = Catalog.httpUrl(source.optString("url"), null);
            if (url == null) continue;
            String name = source.optString("name").trim();
            if ("live".equals(source.optString("type", "vod"))) {
                if (!seenLives.add(url)) continue;
                JSONObject live = new JSONObject().put("name", name.isEmpty() ? host(url) : name).put("type", 0).put("url", url);
                String epg = Catalog.httpUrl(source.optString("epg"), null);
                if (epg != null) live.put("epg", epg);
                lives.put(live);
            } else {
                String api = url.replaceAll("/+$", "");
                if (!seenApis.add(api)) continue;
                String label = name.isEmpty() ? host(api) : name;
                sites.put(new JSONObject()
                        .put("key", siteKey(label, sites.length(), usedKeys))
                        .put("name", label)
                        .put("type", 1)
                        .put("api", api)
                        .put("searchable", 1)
                        .put("quickSearch", 1)
                        .put("filterable", 1)
                        .put("ext", ""));
            }
        }
        return new JSONObject().put("spider", "").put("sites", sites).put("lives", lives)
                .put("parses", new JSONArray()).put("rules", new JSONArray()).put("ads", new JSONArray());
    }

    /** 站点 key：清洗成 [A-Za-z0-9_-]，空则用 site_N；忽略大小写去重，重复追加 _2、_3… */
    static String siteKey(String name, int index, Set<String> used) {
        String cleaned = name == null ? "" : name.trim();
        if (cleaned.length() > 48) cleaned = cleaned.substring(0, 48);
        StringBuilder sb = new StringBuilder();
        for (int n = 0; n < cleaned.length(); n++) {
            char c = cleaned.charAt(n);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-';
            sb.append(ok ? c : '_');
        }
        String base = sb.toString().replaceAll("^_+|_+$", "");
        if (base.isEmpty()) base = "site_" + (index + 1);
        String key = base;
        int suffix = 2;
        while (used.contains(key.toLowerCase(Locale.ROOT))) key = base + "_" + (suffix++);
        used.add(key.toLowerCase(Locale.ROOT));
        return key;
    }

    private static String host(String url) {
        try { String h = new java.net.URI(url).getHost(); return h == null || h.isEmpty() ? url : h; }
        catch (Exception e) { return url; }
    }
}