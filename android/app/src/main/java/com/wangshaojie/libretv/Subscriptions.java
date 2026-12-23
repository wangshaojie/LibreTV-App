package com.wangshaojie.libretv;

import org.json.*;
import java.util.*;

/**
 * 在线订阅源：用户填一个地址，应用定期拉取并合并进本地片源。
 *
 * 支持三种清单格式（和网页端 LibreTV 保持一致的宽容度）：
 *   1. LibreTV 原生：{ "name"?, "version"?, "sources":[...], "liveSources":[...] }
 *   2. 裸数组：      [ { "name":"...", "url":"..." }, ... ]（全部按点播源处理）
 *   3. TVBox 单仓：   { "sites":[ { "key","name","type","api","searchable" } ], "lives":[...] }
 *      只取 type==1（CMS JSON 接口）的站点；type==0/3（XML、spider）跳过，
 *      因为本应用是原生播放器，跑不了网页和 spider。
 *      多仓配置（顶层是 urls 数组）不支持 —— 那种要先选仓库，语义不明确。
 *
 * 合并语义与官方清单一致，并且多做一件事：订阅里删掉的源会被同步删除，
 * 这样你在 Gitee 上改 JSON 就能直接生效，不必动手机。
 */
public final class Subscriptions {
    /** 订阅地址列表：JSONArray，元素为 { url, name, updatedAt, count, error } */
    static final String KEY="subs";
    /** 上次批量同步尝试的时间戳 */
    static final String SYNCED="subs-synced-at";
    /** 用户手动删掉的订阅源，按「类型:地址」记录，之后不再自动加回 */
    static final String DISMISSED="subs-dismissed";
    /** 默认的自动同步间隔（6 小时）；实际间隔由用户设置决定，见 refreshHours() */
    public static final long RESYNC_INTERVAL=6*60*60*1000L;
    /** 用户设置里保存自动刷新周期（小时）的键，存在 preferences 对象里，随配置导出一起备份 */
    public static final String PREF_REFRESH="subRefreshHours";
    /** 可选档位（小时）；不在档位里的值一律回落为默认 6 小时。0 表示仅手动更新 */
    public static final int[] REFRESH_HOURS={1,3,6,12,24};
    public static final int DEFAULT_REFRESH_HOURS=6;

    static final Object LOCK = new Object();
    private Subscriptions(){}
    /** Explicit manual, official and all subscription origins are independent. */
    static Set<String> owners(JSONObject source){
        Set<String> result=new LinkedHashSet<>();
        JSONArray list=source.optJSONArray("subscriptions");
        if(list!=null)for(int n=0;n<list.length();n++){String url=list.optString(n);if(!url.isEmpty())result.add(url);}
        String legacy=source.optString("sub");if(!legacy.isEmpty())result.add(legacy);
        return result;
    }
    static boolean manual(JSONObject source){return source.optBoolean("manual",owners(source).isEmpty()&&!source.optBoolean("official",false));}
    static boolean ownedBy(JSONObject source,String url){return owners(source).contains(url);}
    private static void setOwners(JSONObject source,Set<String> owners)throws JSONException{
        // Make origin explicit before changing the owner collection.
        boolean manual=manual(source);source.put("manual",manual);
        source.remove("sub");source.put("subscriptions",new JSONArray(owners));
    }
    static JSONArray withoutSubscription(JSONArray sources,String url)throws JSONException{
        JSONArray keep=new JSONArray();
        for(int n=0;n<sources.length();n++){
            JSONObject source=sources.optJSONObject(n);if(source==null)continue;
            Set<String> owners=owners(source);
            if(owners.remove(url)){
                setOwners(source,owners);
                if(owners.isEmpty()&&!manual(source)&&!source.optBoolean("official",false))continue;
            }
            keep.put(source);
        }
        return keep;
    }
    static boolean isManaged(JSONObject source){return !owners(source).isEmpty();}
    static String sourceKey(JSONObject source){return typeKey(source.optString("type"),source.optString("url"));}


    // ================= 订阅列表 =================

    public static List<String> urls(Store store){
        List<String> out=new ArrayList<>();
        JSONArray array=store.array(KEY);
        for(int n=0;n<array.length();n++){
            String url=array.optJSONObject(n)!=null?array.optJSONObject(n).optString("url"):array.optString(n);
            if(url!=null&&!url.trim().isEmpty()&&!out.contains(url.trim()))out.add(url.trim());
        }
        return out;
    }
    public static void save(Store store,List<String> urls){
        JSONArray array=new JSONArray();
        JSONArray old=store.array(KEY);
        for(String url:urls){
            JSONObject entry=null;
            for(int n=0;n<old.length();n++){
                JSONObject candidate=old.optJSONObject(n);
                if(candidate!=null&&url.equals(candidate.optString("url"))){entry=candidate;break;}
            }
            if(entry==null)entry=new JSONObject();
            try{entry.put("url",url);if(entry.optString("id").isEmpty())entry.put("id",UUID.randomUUID().toString());}catch(Exception ignored){}
            array.put(entry);
        }
        store.put(KEY,array);
    }
    public static void add(Store store,String url){synchronized(LOCK){List<String> list=urls(store);if(!list.contains(url)){list.add(url);save(store,list);}}}
    public static void remove(Store store,String url){
        synchronized(LOCK){
            List<String> list=urls(store);list.remove(url);
            try{
                JSONArray keep=withoutSubscription(store.array("sources"),url);
                save(store,list);store.put("sources",keep);
            }catch(JSONException e){throw new IllegalStateException(e);}
        }
    }
    static String activeId(Store store,String url){
        synchronized(LOCK){
            List<String> urls=urls(store);if(!urls.contains(url))return "";
            JSONObject entry=info(store,url);
            if(entry.optString("id").isEmpty()){save(store,urls);entry=info(store,url);}
            return entry.optString("id");
        }
    }
    public static void record(Store store,String url,long at,int count,String error){
        synchronized(LOCK){
            JSONArray array=store.array(KEY);boolean found=false;
            for(int n=0;n<array.length();n++){
                JSONObject entry=array.optJSONObject(n);
                if(entry==null||!url.equals(entry.optString("url")))continue;
                try{entry.put("updatedAt",at).put("count",count).put("error",error==null?"":error);}catch(Exception ignored){}
                found=true;
            }
            // A fetch completing after removal must not resurrect an entry.
            if(found)store.put(KEY,array);
        }
    }
    /** 取某个订阅的展示信息。 */
    public static JSONObject info(Store store,String url){
        JSONArray array=store.array(KEY);
        for(int n=0;n<array.length();n++){
            JSONObject entry=array.optJSONObject(n);
            if(entry!=null&&url.equals(entry.optString("url")))return entry;
        }
        return new JSONObject();
    }
    /** 自动刷新周期（小时）：0 表示仅手动更新；未设置过或值非法时为默认 6 小时 */
    public static int refreshHours(Store store){
        int hours=DEFAULT_REFRESH_HOURS;
        try{hours=store.object("preferences").optInt(PREF_REFRESH,DEFAULT_REFRESH_HOURS);}catch(Exception ignored){}
        if(hours==0)return 0;
        for(int option:REFRESH_HOURS)if(option==hours)return option;
        return DEFAULT_REFRESH_HOURS;
    }
    public static void setRefreshHours(Store store,int hours){
        try{JSONObject prefs=store.object("preferences");prefs.put(PREF_REFRESH,hours);store.putObject("preferences",prefs);}catch(Exception ignored){}
    }
    /** 周期文案：用于订阅页按钮与说明文字 */
    public static String refreshLabel(int hours){return hours<=0?"仅手动更新":"每 "+hours+" 小时";}
    public static String refreshNote(int hours){return hours<=0?"不自动更新，点「立即全部更新」时才拉取":"应用前台按每 "+hours+" 小时自动拉取合并";}
    /** 按用户设置的周期判断该不该自动同步；仅手动模式（0）永远返回 false */
    public static boolean due(Store store,long now){
        int hours=refreshHours(store);
        if(hours<=0)return false;
        return due(store.object(SYNCED).optLong("at",0),now,hours*60*60*1000L);
    }
    /** 默认 6 小时间隔的判定（保留给旧调用与测试） */
    public static boolean due(long last,long now){return due(last,now,RESYNC_INTERVAL);}
    static boolean due(long last,long now,long interval){return last<=0||now-last>=interval;}
    public static void markSynced(Store store,long now){
        try{store.putObject(SYNCED,new JSONObject().put("at",now));}catch(Exception ignored){}
    }

    // ================= 清单解析 =================

    /**
     * 解析清单文本为源条目列表，每个条目含 type（vod/live）、name、url。
     *
     * 类型只由所在分组决定，不按地址猜：TVBox 的 sites 是点播、lives 是直播；
     * LibreTV 的 sources 是点播、liveSources 是直播。
     */
    public static List<JSONObject> parse(String text)throws Exception{
        if(text==null||text.trim().isEmpty())throw new Exception("订阅内容为空");
        String body=text.trim();
        if(body.startsWith("\uFEFF"))body=body.substring(1);
        List<JSONObject> out=new ArrayList<>();boolean explicitlyEmpty=false;
        if(body.startsWith("[")){
            JSONArray array=new JSONArray(body);explicitlyEmpty=array.length()==0;collect(out,array,"vod");
        }else{
            JSONObject root=new JSONObject(body);
            if(root.has("urls"))throw new Exception("这是 TVBox 多仓配置（urls），不支持：请在仓库里选一个站点配置，填它的单仓 JSON");
            if(root.has("sites")||root.has("lives")){
                JSONArray sites=root.optJSONArray("sites"),lives=root.optJSONArray("lives");
                explicitlyEmpty=(sites!=null||lives!=null)&&(sites==null||sites.length()==0)&&(lives==null||lives.length()==0);
                collectSites(out,sites);collectLives(out,lives);
            }else{
                JSONArray vod=root.optJSONArray("sources"),live=root.optJSONArray("liveSources");
                explicitlyEmpty=(vod!=null||live!=null)&&(vod==null||vod.length()==0)&&(live==null||live.length()==0);
                collect(out,vod,"vod");collect(out,live,"live");
            }
        }
        if(out.isEmpty()&&!explicitlyEmpty)throw new Exception("清单里没有可用的源（网页解析站点和 spider 站点无法在本应用里播放）");
        return out;
    }
    /** LibreTV 的 sources / liveSources：{name,url}。 */
    private static void collect(List<JSONObject> out,JSONArray list,String type)throws JSONException{
        if(list==null)return;
        Set<String> seen=new HashSet<>();
        for(int n=0;n<list.length();n++){
            JSONObject entry=list.optJSONObject(n);
            if(entry==null)continue;
            String url=clean(entry.optString("url"));
            if(url==null)continue;
            // 点播地址去掉尾部斜杠：同一接口写成 /vod 和 /vod/ 是同一个源，不该算两条
            if("vod".equals(type))url=key(url);
            if(!seen.add(typeKey(type,url)))continue;
            out.add(new JSONObject().put("type",type).put("name",name(entry,type)).put("url",url));
        }
    }
    /** TVBox 的 sites：只保留 type==1 的 CMS JSON 接口。 */
    private static void collectSites(List<JSONObject> out,JSONArray sites)throws JSONException{
        if(sites==null)return;
        Set<String> seen=new HashSet<>();
        for(int n=0;n<sites.length();n++){
            JSONObject site=sites.optJSONObject(n);
            if(site==null)continue;
            // 0 = XML 采集，3 = spider（需要 jar），1 = JSON 接口 —— 只有 1 能直接用
            if(site.optInt("type",-1)!=1)continue;
            if(site.has("searchable")&&!site.optBoolean("searchable",true))continue;
            String url=clean(site.optString("api"));
            if(url==null||!seen.add("vod:"+key(url)))continue;
            out.add(new JSONObject().put("type","vod").put("name",name(site,"vod")).put("url",url));
        }
    }
    /** TVBox 的 lives：{name,url}，url 一般是 m3u 列表地址。 */
    private static void collectLives(List<JSONObject> out,JSONArray lives)throws JSONException{
        if(lives==null)return;
        Set<String> seen=new HashSet<>();
        for(int n=0;n<lives.length();n++){
            JSONObject live=lives.optJSONObject(n);
            if(live==null)continue;
            String url=clean(live.optString("url"));
            if(url==null||!url.toLowerCase(Locale.ROOT).contains(".m3u"))continue;
            if(!seen.add(typeKey("live",url)))continue;
            out.add(new JSONObject().put("type","live").put("name",name(live,"live")).put("url",url));
        }
    }
    private static String name(JSONObject entry,String type){
        String value=entry.optString("name").trim();
        if(value.isEmpty())value=entry.optString("key").trim();
        return value.isEmpty()?(type.equals("live")?"直播源":"采集站"):value;
    }
    /** 只接受 http/https 地址；其他一律视为非法条目。 */
    private static String clean(String raw){
        if(raw==null)return null;
        String url=raw.trim();
        if(url.isEmpty())return null;
        if(!url.matches("(?i)^https?://.+"))return null;
        return Catalog.httpUrl(url,null);
    }
    private static String key(String url){return url==null?"":url.trim().replaceAll("/+$","");}

    // ================= 合并 =================

    public static final class Result{
        public int added,updated,removed,total,skipped;
        public String summary(){
            StringBuilder text=new StringBuilder();
            if(added>0)text.append("新增 ").append(added).append(" 个");
            if(updated>0)text.append(text.length()>0?"，":"").append("更新 ").append(updated).append(" 个");
            if(removed>0)text.append(text.length()>0?"，":"").append("移除 ").append(removed).append(" 个");
            if(text.length()==0)text.append("没有变化");
            return text.append("，共 ").append(total).append(" 个源").toString();
        }
    }

    /**
     * 把一份订阅的源合并进本地列表。
     *
     * - 本地已有同地址：只更新名称，保留用户的启用状态；
     * - 本地没有：新增并默认启用，打上 sub 标记（记住它来自哪个订阅）；
     * - 用户删过的：跳过，不再自动加回；
     * - 上次由这个订阅带进来、这次清单里没有了的：删掉（订阅里删源要能同步生效）。
     */
    public static Result merge(JSONArray local,List<JSONObject> incoming,Set<String> dismissed,String sub)throws JSONException{
        Result result=new Result();
        Set<String> wanted=new HashSet<>();
        for(JSONObject source:incoming)wanted.add(sourceKey(source));
        Map<String,JSONObject> byKey=new LinkedHashMap<>();
        JSONArray kept=new JSONArray();
        for(int n=0;n<local.length();n++){
            JSONObject source=local.optJSONObject(n);if(source==null)continue;
            String id=sourceKey(source);
            Set<String> owners=owners(source);
            if(owners.contains(sub)&&(!wanted.contains(id)||dismissed.contains(id))){
                owners.remove(sub);setOwners(source,owners);
                if(owners.isEmpty()&&!manual(source)&&!source.optBoolean("official",false)){result.removed++;continue;}
            }
            kept.put(source);byKey.put(id,source);
        }
        for(JSONObject source:incoming){
            String id=sourceKey(source);
            if(dismissed.contains(id)){result.skipped++;continue;}
            JSONObject existing=byKey.get(id);
            if(existing==null){
                JSONObject added=new JSONObject(source.toString()).put("enabled",true).put("manual",false);
                setOwners(added,Collections.singleton(sub));
                kept.put(added);byKey.put(id,added);result.added++;
            }else{
                Set<String> owners=owners(existing);
                // Never overwrite a user-owned name or the enabled state.
                if(!manual(existing)&&!existing.optBoolean("official",false)){
                    String name=source.optString("name");
                    if(!name.isEmpty()&&!name.equals(existing.optString("name"))){existing.put("name",name);result.updated++;}
                }
                owners.add(sub);setOwners(existing,owners);
            }
        }
        result.total=kept.length();
        while(local.length()>0)local.remove(local.length()-1);
        for(int n=0;n<kept.length();n++)local.put(kept.optJSONObject(n));
        return result;
    }

    public static Set<String> readDismissed(Store store){
        Set<String> out=new HashSet<>();
        JSONArray list=store.array(DISMISSED);
        for(int n=0;n<list.length();n++){String value=list.optString(n);if(!value.isEmpty())out.add(value);}
        return out;
    }
    public static void dismiss(Store store,String type,String url){
        Set<String> set=readDismissed(store);
        if(!set.add(typeKey(type,url)))return;
        JSONArray list=new JSONArray();
        for(String value:set)list.put(value);
        store.put(DISMISSED,list);
    }
    /** 源的身份：类型 + 地址（点播去尾部斜杠，直播保留）。 */
    public static String typeKey(String type,String url){
        String value=url==null?"":url.trim();
        if("live".equals(type))return type+":"+value;
        return type+":"+key(value);
    }
}