package com.wangshaojie.libretv;

import org.json.*;
import java.util.*;

/**
 * 首页豆瓣推荐栏目。
 *
 * 首页原来写死「热门电影」「热播剧集」两栏；现在允许用户自定义：
 * 每栏是 { name 栏目名, type movie/tv, tag 豆瓣标签 }，最多 20 栏。
 * 规则与上游 LibreTV 2.24.x 的 src/lib/douban-categories.ts 保持一致：
 * 名称截 12 字、标签截 20 字，名称或标签为空的条目丢弃，id 去重（重复时追加 #2、#3…）。
 *
 * 持久化在 preferences.doubanCategories；键不存在（或内容全部无效）时回退到默认两栏。
 */
final class DoubanCategories {
    static final String PREF = "doubanCategories";
    static final int MAX = 20, MAX_NAME = 12, MAX_TAG = 20;
    /** 上游预置的豆瓣标签，供「编辑栏目」里点选，省去遥控器打字 */
    static final String[] MOVIE_TAGS = {"热门", "最新", "经典", "豆瓣高分", "冷门佳片", "华语", "欧美", "韩国", "日本", "动画"};
    static final String[] TV_TAGS = {"热门", "美剧", "英剧", "韩剧", "日剧", "国产剧", "港剧", "日本动画", "综艺", "纪录片"};

    /** 一个栏目。id 是稳定标识：供列表定位与焦点/键名使用，重名栏目也不会撞。 */
    static final class Cat {
        final String id, name, type, tag;
        Cat(String id, String name, String type, String tag) { this.id = id; this.name = name; this.type = type; this.tag = tag; }
        JSONObject json() throws JSONException { return new JSONObject().put("id", id).put("name", name).put("type", type).put("tag", tag); }
    }

    private DoubanCategories() {}

    /** 默认两栏：与自定义功能之前的首页一致。 */
    static List<Cat> defaults() {
        return new ArrayList<>(Arrays.asList(
                new Cat("movie:热门", "热门电影", "movie", "热门"),
                new Cat("tv:热门", "热播剧集", "tv", "热门")));
    }

    /** 归一化：剔除空项、截断超长、补全 id 并去重。纯计算，便于单测。 */
    static List<Cat> normalize(JSONArray raw) {
        List<Cat> out = new ArrayList<>();
        if (raw == null) return out;
        Set<String> seen = new HashSet<>();
        for (int n = 0; n < raw.length() && out.size() < MAX; n++) {
            JSONObject item = raw.optJSONObject(n);
            if (item == null) continue;
            String name = item.optString("name").trim();
            if (name.length() > MAX_NAME) name = name.substring(0, MAX_NAME);
            String tag = item.optString("tag").trim();
            if (tag.length() > MAX_TAG) tag = tag.substring(0, MAX_TAG);
            if (name.isEmpty() || tag.isEmpty()) continue;
            String type = "tv".equals(item.optString("type")) ? "tv" : "movie";
            String base = item.optString("id").trim();
            if (base.length() > 40) base = base.substring(0, 40);
            if (base.isEmpty()) base = type + ":" + tag;
            String id = base;
            int suffix = 2;
            while (!seen.add(id)) id = base + "#" + (suffix++);
            out.add(new Cat(id, name, type, tag));
        }
        return out;
    }

    /** 当前生效的栏目列表：没自定义过（或自定义内容全部无效）时返回默认两栏。 */
    static List<Cat> list(Store store) {
        JSONObject prefs = store.object("preferences");
        if (!prefs.has(PREF)) return defaults();
        List<Cat> out = normalize(prefs.optJSONArray(PREF));
        return out.isEmpty() ? defaults() : out;
    }

    static void save(Store store, List<Cat> cats) throws JSONException {
        JSONArray array = new JSONArray();
        for (Cat cat : normalize(toArray(cats))) array.put(cat.json());
        JSONObject prefs = store.object("preferences");
        prefs.put(PREF, array);
        store.putObject("preferences", prefs);
    }

    /** 恢复默认：去掉自定义键，回到写死的两栏。 */
    static void reset(Store store) {
        JSONObject prefs = store.object("preferences");
        if (!prefs.has(PREF)) return;
        prefs.remove(PREF);
        store.putObject("preferences", prefs);
    }

    private static JSONArray toArray(List<Cat> cats) throws JSONException {
        JSONArray array = new JSONArray();
        if (cats != null) for (Cat cat : cats) array.put(cat.json());
        return array;
    }
}