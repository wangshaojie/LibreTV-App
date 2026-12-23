package com.wangshaojie.libretv;

import org.json.*;
import java.io.IOException;
import java.text.Normalizer;
import java.util.*;
import java.util.regex.*;

/** Conservative same-program/episode matching for explicit playback route changes. */
final class RouteSwitch {
    interface Fetcher {String get(String url)throws Exception;}
    static final class Route {
        final String label; final List<Catalog.Item> playlist; final int index;
        Route(String label,List<Catalog.Item> playlist,int index){this.label=label;this.playlist=playlist;this.index=index;}
        Catalog.Item item(){return playlist.get(index);}
    }
    private static final Pattern NUMBER=Pattern.compile("^(?:第\\s*)?([0-9]{1,4}|[零〇一二两三四五六七八九十百千]{1,8})(?:\\s*[集话期])?$");
    private static final Pattern ENGLISH=Pattern.compile("^(?:ep(?:isode)?\\s*[- .]?\\s*)([0-9]{1,4})$");
    private RouteSwitch(){}

    static String normalized(String text){
        return Normalizer.normalize(text==null?"":text,Normalizer.Form.NFKC).trim().toLowerCase(Locale.ROOT).replaceAll("\\s+"," ");
    }
    private static String year(String year){
        String value=normalized(year);
        return value.matches("[0-9]{4}(?:年|[-/.][0-9]{1,2}(?:[-/.][0-9]{1,2})?)?")?value.substring(0,4):"";
    }
    static String showName(Catalog.Item item){
        if(!normalized(item.seriesName).isEmpty())return item.seriesName.trim();
        // Old backups have no explicit episode metadata. A title with multiple delimiters
        // might contain an actual middle dot in the show name; don't guess its identity.
        int split=item.title.indexOf(" · ");
        if(split>=0&&split!=item.title.lastIndexOf(" · "))return "";
        return split<0?item.title.trim():item.title.substring(0,split).trim();
    }
    static String episodeName(Catalog.Item item){
        if(!normalized(item.episodeName).isEmpty())return item.episodeName.trim();
        int split=item.title.indexOf(" · ");
        return split<0||split!=item.title.lastIndexOf(" · ")?"":item.title.substring(split+3).trim();
    }
    private static int chineseDigit(char c){return "零一二三四五六七八九".indexOf(c);}
    private static int episodeNumber(String label){
        String value=normalized(label);Matcher matcher=NUMBER.matcher(value);
        if(!matcher.matches()){matcher=ENGLISH.matcher(value);if(!matcher.matches())return -1;}
        String number=matcher.group(1);
        try{return Integer.parseInt(number);}catch(NumberFormatException ignored){}
        number=number.replace('〇','零').replace('两','二');
        // Chinese episode numbers: validate canonical forms; avoid matching ambiguous labels.
        int total=0,pending=-1,lastUnit=10000;
        boolean usedUnit=false,zero=false;
        for(int i=0;i<number.length();i++){
            char c=number.charAt(i);int digit=chineseDigit(c);
            if(digit>=0){
                if(digit==0){if(!usedUnit||lastUnit<100||pending>=0||zero||i==number.length()-1)return -1;zero=true;continue;}
                if(pending>=0)return -1;
                pending=digit;continue;
            }
            int unit=c=='十'?10:c=='百'?100:c=='千'?1000:0;
            if(unit==0||unit>=lastUnit||zero&&pending<0)return -1;
            if(pending<0&&!(i==0&&unit==10))return -1;
            total+=(pending<0?1:pending)*unit;pending=-1;lastUnit=unit;usedUnit=true;zero=false;
        }
        // Reject shorthand like "一百二" (may mean 102 or 120).
        if(usedUnit&&pending>=0&&lastUnit>10&&!zero)return -1;
        return total+(pending<0?0:pending);
    }
    private static boolean featureLabel(String label){
        String value=normalized(label).replace(" ","");
        return value.isEmpty()||value.matches("正片|全片|完整(?:版|电影)?|电影|高清|超清|蓝光|hd|fhd|uhd|4k|8k|720p|1080p|2160p");
    }
    private static boolean sameEpisode(Catalog.Item current,int oldCount,Catalog.Item candidate,int newCount){
        String a=episodeName(current),b=episodeName(candidate);
        int na=episodeNumber(a),nb=episodeNumber(b);
        if(na>=0||nb>=0)return na>=0&&na==nb;
        if(!normalized(a).isEmpty()&&normalized(a).equals(normalized(b)))return true;
        return oldCount==1&&newCount==1&&featureLabel(a)&&featureLabel(b);
    }
    /** Match one and only one corresponding episode. Never select by index. */
    static Route match(String label,Catalog.Item current,int oldCount,List<Catalog.Item> incoming){
        if(showName(current).isEmpty())return null;
        List<Catalog.Item> route=new ArrayList<>(incoming);Catalog.Item selected=null;
        for(Catalog.Item item:route)if(normalized(showName(current)).equals(normalized(showName(item)))&&(year(current.year).isEmpty()||year(item.year).isEmpty()||year(current.year).equals(year(item.year)))&&sameEpisode(current,oldCount,item,route.size())){
            if(selected!=null)return null;
            selected=item;
        }
        if(selected==null)return null;
        // A reversed numeric episode listing must not turn Next into Previous.
        Set<Integer> ordered=new HashSet<>();boolean numeric=true;
        for(Catalog.Item i:route){int n=episodeNumber(episodeName(i));if(n<0||!ordered.add(n)){numeric=false;break;}}
        if(numeric)Collections.sort(route,(a,b)->Integer.compare(episodeNumber(episodeName(a)),episodeNumber(episodeName(b))));
        return new Route(label,route,route.indexOf(selected));
    }
    /** Reject same title collisions (including different known years). */
    static Catalog.Item uniqueFilm(Catalog.Item current,List<Catalog.Item> candidates)throws IOException{
        String title=normalized(showName(current)),knownYear=year(current.year);
        Catalog.Item selected=null;
        for(Catalog.Item item:candidates){
            if(title.isEmpty()||!title.equals(normalized(item.title)))continue;
            String otherYear=year(item.year);
            if(!knownYear.isEmpty()&&!otherYear.isEmpty()&&!knownYear.equals(otherYear))continue;
            if(selected!=null){
                if(!selected.vodId.isEmpty()&&selected.vodId.equals(item.vodId))continue;
                throw new IOException("找到多部同名影片，无法安全判断同一部");
            }
            selected=item;
        }
        if(selected==null)throw new IOException("此源未找到名称和年份匹配的影片");
        return selected;
    }
    /** One search (other source) and one detail request, both via caller's bounded fetcher. */
    @androidx.annotation.OptIn(markerClass=androidx.media3.common.util.UnstableApi.class)
    static List<Route> load(Catalog.Item current,int oldCount,String source,String sourceName,Fetcher fetch)throws Exception{
        String show=showName(current);
        if(current.live||show.isEmpty())throw new IOException("当前影片缺少可验证的片名信息");
        if(oldCount>1&&episodeName(current).isEmpty())throw new IOException("当前影片缺少可验证的剧集信息");
        boolean sameSource=source.equals(current.source)&&!current.vodId.isEmpty()&&!"null".equals(current.vodId);
        Catalog.Item selected;
        if(sameSource){selected=new Catalog.Item();selected.title=show;selected.vodId=current.vodId;selected.year=current.year;}
        else selected=uniqueFilm(current,Catalog.search(fetch.get(MainActivity.cmsUrl(source,"videolist","wd",show)),source,sourceName));
        String details=fetch.get(MainActivity.cmsUrl(source,"videolist","ids",selected.vodId));
        JSONArray rows=new JSONObject(details).optJSONArray("list");
        if(rows==null||rows.length()!=1)throw new IOException("详情不是唯一影片，已停止切换");
        JSONObject detail=rows.optJSONObject(0);
        if(detail==null||!selected.vodId.equals(detail.optString("vod_id"))||!normalized(show).equals(normalized(detail.optString("vod_name"))))
            throw new IOException("详情的影片身份与当前影片不一致");
        String knownYear=year(current.year),searchYear=year(selected.year),detailYear=year(detail.optString("vod_year"));
        if(!searchYear.isEmpty()&&!detailYear.isEmpty()&&!searchYear.equals(detailYear))throw new IOException("搜索和详情的影片年份不一致");
        String actualYear=detailYear.isEmpty()?searchYear:detailYear;
        if(!knownYear.isEmpty()&&!knownYear.equals(actualYear))throw new IOException("目标片源的年份无法验证一致性");
        List<Route> matches=new ArrayList<>();
        for(Map.Entry<String,List<Catalog.Item>> entry:Catalog.episodes(details,source,sourceName).entrySet()){
            for(Catalog.Item item:entry.getValue())if(year(item.year).isEmpty())item.year=actualYear;
            Route match=match(entry.getKey(),current,oldCount,entry.getValue());
            if(match!=null)matches.add(match);
        }
        if(matches.isEmpty())throw new IOException("没有唯一匹配当前剧集的线路");
        return matches;
    }
    /** Preserve a position only when both versions are seekable and runtimes closely match. */
    static long compatibleResume(long position,long oldDuration,boolean oldSeekable,long newDuration,boolean newSeekable){
        if(position<=0||oldDuration<=0||newDuration<=0||!oldSeekable||!newSeekable||position>=oldDuration||position>=newDuration)return 0L;
        long delta=Math.abs(oldDuration-newDuration);
        long allowed=Math.min(30000L,Math.max(1000L,Math.min(oldDuration,newDuration)/50L));
        return delta<=allowed?position:0L;
    }
}
