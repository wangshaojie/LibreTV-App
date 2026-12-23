package com.wangshaojie.libretv;

import org.json.*;
import java.net.*;
import java.util.*;
import java.util.regex.*;

/** Portable parsers: shared phone/TV data model, no Android framework dependencies. */
public final class Catalog {
    private Catalog() {}
    public static final class Item {
        public String title="", url="", group="", source="", sourceName="", vodId="",poster="",summary="",rating="",year="",remarks="",category="",seriesName="",episodeName="";
        public boolean live;
        /** 这一集的地址是网页分享页（不是视频文件），播放前要先解析成 m3u8 直链。 */
        public boolean webpage;
        public final Map<String,String> headers = new LinkedHashMap<>();
        public JSONObject json() {
            JSONObject j=new JSONObject();
            try { j.put("title",title).put("url",url).put("group",group).put("source",source).put("sourceName",sourceName).put("vodId",vodId).put("live",live).put("webpage",webpage).put("headers",new JSONObject(headers)).put("poster",poster).put("summary",summary).put("rating",rating).put("year",year).put("remarks",remarks).put("category",category).put("seriesName",seriesName).put("episodeName",episodeName); } catch(JSONException e) { throw new IllegalStateException(e); }
            return j;
        }
        public static Item from(JSONObject j) {
            Item i=new Item(); i.title=j.optString("title"); i.url=j.optString("url"); i.group=j.optString("group");
            i.source=j.optString("source");i.sourceName=j.optString("sourceName");i.vodId=j.optString("vodId");i.live=j.optBoolean("live");
            i.webpage=j.optBoolean("webpage");
            i.poster=j.optString("poster");i.summary=j.optString("summary");i.rating=j.optString("rating");i.year=j.optString("year");i.remarks=j.optString("remarks");i.category=j.optString("category");i.seriesName=j.optString("seriesName");i.episodeName=j.optString("episodeName");
            JSONObject h=j.optJSONObject("headers");if(h!=null)for(Iterator<String> k=h.keys();k.hasNext();){String key=k.next();i.headers.put(key,h.optString(key));}return i;
        }
    }
    public static String httpUrl(String raw,String base) {
        try { URI u=base==null?new URI(raw.trim()):new URI(base).resolve(raw.trim());
            String s=u.getScheme();return ("http".equalsIgnoreCase(s)||"https".equalsIgnoreCase(s))&&u.getHost()!=null?u.toASCIIString():null;
        }catch(Exception e){return null;}
    }
    public static List<Item> m3u(String text,String base) {
        List<Item> out=new ArrayList<>(); Set<String> seen=new HashSet<>();
        if(text.contains("#EXT-X-TARGETDURATION")||text.contains("#EXT-X-STREAM-INF")){Item i=new Item();i.title="直接播放";i.url=base;i.live=true;out.add(i);return out;}
        String name="",group="";Map<String,String> headers=new LinkedHashMap<>();
        Pattern attrs=Pattern.compile("([\\w-]+)=\"([^\"]*)\"");
        for(String raw:text.replace("\uFEFF","").split("\\r?\\n")) {
            String line=raw.trim(); if(line.isEmpty())continue;
            if(line.startsWith("#EXTINF")) {
                headers=new LinkedHashMap<>();group="";Matcher m=attrs.matcher(line);
                while(m.find())if(m.group(1).equalsIgnoreCase("group-title"))group=m.group(2);
                String clean=attrs.matcher(line).replaceAll("");int comma=clean.indexOf(',');name=comma>=0?clean.substring(comma+1).trim():"";
            }else if(line.startsWith("#EXTGRP:")){group=line.substring(8).trim();}
            else if(line.startsWith("#EXTVLCOPT:")) {
                int eq=line.indexOf('=');if(eq>0){String key=line.substring(11,eq).toLowerCase(Locale.ROOT);if(key.equals("http-referrer")||key.equals("http-referer"))headers.put("Referer",line.substring(eq+1));if(key.equals("http-user-agent"))headers.put("User-Agent",line.substring(eq+1));}
            }else if(!line.startsWith("#")) {
                int pipe=line.indexOf('|');String address=pipe>=0?line.substring(0,pipe):line;
                if(pipe>=0)for(String pair:line.substring(pipe+1).split("&")){int eq=pair.indexOf('=');if(eq>0)try{String key=URLDecoder.decode(pair.substring(0,eq),"UTF-8");if(key.equalsIgnoreCase("referer"))headers.put("Referer",URLDecoder.decode(pair.substring(eq+1),"UTF-8"));if(key.equalsIgnoreCase("user-agent"))headers.put("User-Agent",URLDecoder.decode(pair.substring(eq+1),"UTF-8"));}catch(Exception ignored){}}
                String url=httpUrl(address,base);if(url!=null&&seen.add(url)){Item i=new Item();i.title=name.isEmpty()?"频道 "+(out.size()+1):name;i.url=url;i.group=group;i.live=true;i.headers.putAll(headers);out.add(i);}
                name="";group="";headers=new LinkedHashMap<>();
            }
        }return out;
    }
    public static List<Item> search(String json,String url,String name)throws JSONException {
        JSONObject data=new JSONObject(json);JSONArray list=data.optJSONArray("list");List<Item> out=new ArrayList<>();
        if(list==null){if(!data.has("list")||!data.isNull("list"))throw new JSONException("不是有效的 Apple CMS JSON 列表");return out;}
        for(int n=0;n<list.length();n++){JSONObject v=list.optJSONObject(n);if(v==null)continue;Item i=new Item();i.title=v.optString("vod_name");i.vodId=v.optString("vod_id");i.group=v.optString("vod_remarks");i.source=url;i.sourceName=name;i.poster=v.optString("vod_pic");i.summary=v.optString("vod_content");i.rating=v.optString("vod_douban_score");i.year=v.optString("vod_year");i.remarks=v.optString("vod_remarks");i.category=v.optString("type_name");if(!v.isNull("vod_name")&&!v.isNull("vod_id")&&!i.title.trim().isEmpty()&&!i.vodId.trim().isEmpty())out.add(i);}return out;
    }
    public static List<Item> recommendations(String json,String type)throws JSONException{
        JSONArray subjects=new JSONObject(json).getJSONArray("subjects");List<Item> out=new ArrayList<>();
        for(int n=0;n<subjects.length();n++){JSONObject s=subjects.getJSONObject(n);Item i=new Item();i.title=s.optString("title");i.poster=s.optString("cover");i.rating=s.optString("rate");i.category=type.equals("tv")?"剧集":"电影";if(!i.title.isEmpty())out.add(i);}return out;
    }
    public static String titleKey(String title){return title.trim().toLowerCase(Locale.ROOT).replaceAll("[\\s·•]","");}
    /**
     * 观看记录里的标题是「片名 · 第几集」，这里取片名（第一个「 · 」之前的部分）。
     *
     * 老记录没有 vodId，只能靠片名回去搜全集 —— 片名取错就搜不到那部剧。
     */
    public static String seriesTitle(Item item){if(!item.seriesName.isEmpty())return item.seriesName;int split=item.title.indexOf(" · ");return split>0?item.title.substring(0,split).trim():item.title.trim();}
    /** 集名：「片名 · 第几集」里「 · 」之后的部分。 */
    public static String episodeTitle(Item item){if(!item.episodeName.isEmpty())return item.episodeName;int split=item.title.indexOf(" · ");return split>=0?item.title.substring(split+3).trim():"";}
    public static LinkedHashMap<String,List<Item>> episodes(String json)throws JSONException {return episodes(json,"","");}
    /**
     * 解析剧集列表。
     *
     * source / sourceName / vodId 会盖到每一集上：
     *   vodId 是「这部剧」在源里的编号。观看记录里存的只是看过的那一集，
     *   带上 vodId，下次从记录打开时才能重新拉回全集 —— 否则播放页只有一集，
     *   遥控器按「下一集」只会得到「没有更多剧集」。
     */
    public static LinkedHashMap<String,List<Item>> episodes(String json,String source,String sourceName)throws JSONException {
        JSONObject data=new JSONObject(json);JSONArray list=data.optJSONArray("list");if(list==null||list.length()==0)throw new JSONException("未获取到影片详情");
        JSONObject v=list.getJSONObject(0);String[] groups=v.optString("vod_play_url").split("\\$\\$\\$");String[] names=v.optString("vod_play_from").split("\\$\\$\\$");
        LinkedHashMap<String,List<Item>> result=new LinkedHashMap<>();
        for(int g=0;g<groups.length;g++){List<Item> items=new ArrayList<>();for(String ep:groups[g].split("#")){int split=ep.indexOf('$');String u=httpUrl(split>=0?ep.substring(split+1):ep,null);if(u==null)continue;Item i=new Item();i.seriesName=v.optString("vod_name");i.episodeName=split>=0?ep.substring(0,split).trim():"正片";i.title=i.seriesName+" · "+i.episodeName;i.url=u;
                // 没有媒体扩展名的地址可能是网页分享页或直连流（量子 / 非凡 / 光速 / 极速 …），
                // 原生直连失败后由 ShareResolver 尝试解析成 m3u8；这里只做标记，不在这里发网络请求 ——
                // 一次要取几百集，逐集解析会把详情页拖死。
                i.webpage=!ShareResolver.isMedia(u);i.poster=v.optString("vod_pic");i.summary=v.optString("vod_content");i.year=v.optString("vod_year");i.vodId=v.optString("vod_id");i.source=source;i.sourceName=sourceName;items.add(i);if(items.size()==500)break;}if(!items.isEmpty()){String label=g<names.length&&!names[g].isEmpty()?names[g]:"线路 "+(g+1),key=label;int suffix=2;while(result.containsKey(key))key=label+" ("+(suffix++)+")";result.put(key,items);}}
        if(result.isEmpty())throw new JSONException("此源没有可播放的地址（连网页分享页也没取到）");
        // CMS providers often put their HTML player before the actual media route.
        // Keep extensionless streams as fallbacks, but never select them ahead of known media.
        LinkedHashMap<String,List<Item>> ordered=new LinkedHashMap<>();
        for(Map.Entry<String,List<Item>> route:result.entrySet())if(directRoute(route.getValue()))ordered.put(route.getKey(),route.getValue());
        for(Map.Entry<String,List<Item>> route:result.entrySet())if(!ordered.containsKey(route.getKey()))ordered.put(route.getKey(),route.getValue());
        return ordered;
    }
    /** Apple CMS category labels often contain 剧 even for films, e.g. 剧情片 or 喜剧片. */
    static boolean seriesListing(Item item){
        String category=item.category.trim();
        if(category.contains("电视剧")||category.contains("连续剧")||category.contains("剧集")||category.contains("综艺"))return true;
        if(category.contains("电影")||category.matches(".*(?:剧情|喜剧|动作|爱情|恐怖|科幻|战争|悬疑|犯罪|惊悚|纪录|冒险)片.*"))return false;
        if(category.endsWith("剧")&&!category.endsWith("喜剧")&&!category.endsWith("悲剧"))return true;
        // Only explicit episode markers, not arbitrary text like 合集.
        return item.remarks.matches("(?s).*(?:[0-9０-９一二三四五六七八九十百]+\\s*集|全集).*");
    }
    static boolean directRoute(List<Item> episodes){if(episodes.isEmpty())return false;try{String path=new URI(episodes.get(0).url).getPath().toLowerCase(Locale.ROOT);return path.matches(".*\\.(m3u8|mpd|mp4|m4v|mkv|webm|ts|flv|mov|avi|mp3|aac)$");}catch(Exception e){return false;}}
}
