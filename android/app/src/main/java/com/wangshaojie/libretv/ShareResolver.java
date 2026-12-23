package com.wangshaojie.libretv;

import java.io.*;
import java.net.*;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.*;

/**
 * 网页分享页 → m3u8 直链 的解析器。
 *
 * 背景：不少采集站（量子 / 非凡 / 光速 / 极速 / 金鹰 / 新浪 …）给出的播放地址不是视频，
 * 而是一个 HTML 分享页，例如：
 *   https://v.gsuus.com/play/kazVzrma
 *   https://vip.ffzy-online2.com/share/116b896114ff71245852cace1f9f69c5
 * 这些站点其实都把真实地址写在页面里，主要有三种写法：
 *   const vid = "kazVzrma";                 → 页面地址 + /index.m3u8
 *   const url = "/20250420/49523_x/index.m3u8?sign=..."  → 相对路径，按页面域名补全
 *   "url": "https://cdn.example/x/index.m3u8"            → 直接取
 * 本类把这些候选全部提取出来，逐个用 Range 请求验证（必须 200/206 且正文含 #EXTM3U），
 * 第一个通过的即为直链。
 *
 * 纯 Java 实现，不依赖 Android 框架，便于在 JVM 单元测试里跑；
 * 也不依赖 Net（Net 带 IPv4 回退与 Android 日志），避免把老电视的兼容逻辑复制一份。
 */
public final class ShareResolver {
    /** 桌面版 UA：部分分享页对 Android UA 会返回不同的页面结构。 */
    private static final String UA="Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36";
    /** 单次解析的候选上限：正常页面只有一两个，超过这个数说明抓错了内容。 */
    private static final int MAX_CANDIDATES=24;
    /** 页面正文上限：分享页只有几 KB，超过 4 MB 一定是别的东西。 */
    private static final int MAX_PAGE=4*1024*1024;

    private static final Pattern P_ABSOLUTE=Pattern.compile("https?://[^\"'\\s<>\\\\)]+\\.m3u8[^\"'\\s<>\\\\)]*");
    private static final Pattern P_PROTOCOL=Pattern.compile("[\"'](//[^\"'\\s<>]+?\\.m3u8[^\"'\\s<>]*)[\"']");
    private static final Pattern P_ASSIGN=Pattern.compile("(?:const|var|let)\\s+(?:url|vid|src|video|videoUrl|playUrl|m3u8)\\s*=\\s*[\"']([^\"']+)[\"']");
    private static final Pattern P_JSON=Pattern.compile("[\"']url[\"']\\s*:\\s*[\"']([^\"']+)[\"']");
    private static final Pattern P_PATH=Pattern.compile("[\"'](/[^\"'\\s<>]+\\.m3u8[^\"'\\s<>]*)[\"']");

    private ShareResolver(){}

    /** 解析结果：成功时 url 为直链，失败时 error 为可读原因。 */
    public static final class Result {
        public final String url;
        public final String error;
        public final String referer,userAgent;
        private Result(String url,String error,String referer){this.url=url;this.error=error;this.referer=referer;this.userAgent=UA;}
        public boolean ok(){return url!=null&&!url.isEmpty();}
    }
    static Result ok(String url){return ok(url,origin(url));}
    static Result ok(String url,String referer){return new Result(url,null,referer);}
    static Result fail(String error){return new Result(null,error,null);}

    /** 是否已是可直连的媒体地址（有明确扩展名）。 */
    public static boolean isMedia(String url){
        if(url==null)return false;
        String path=url.toLowerCase(Locale.ROOT).split("[?#]")[0];
        return path.matches(".*\\.(m3u8|mpd|mp4|m4v|mkv|webm|ts|flv|mov|avi|mp3|aac)$");
    }
    /** 是否需要当作网页去解析：HTTP(S) 且不带媒体扩展名。 */
    public static boolean maybePage(String url){
        if(url==null)return false;
        String lower=url.trim().toLowerCase(Locale.ROOT);
        return (lower.startsWith("http://")||lower.startsWith("https://"))&&!isMedia(lower);
    }

    /**
     * 解析一个分享页。
     *
     * 注意：这里可能发 1 + N 次请求（1 次取页面，N 次验证候选），耗时通常在 1~3 秒，
     * 必须在后台线程调用 —— 播放页在切集的路径上调用它，绝不能放在主线程。
     */
    public static Result resolve(String page){
        if(!maybePage(page))return ok(page);
        final long deadline=System.nanoTime()+25L*1000000000L;
        String body;String finalUrl=page;
        try{
            Fetched fetched=fetch(page,deadline);
            body=fetched.body;finalUrl=fetched.url;
        }catch(Exception e){return fail("页面打不开："+brief(e));}

        // 少数分享地址会直接 302 到播放列表本身
        if(body!=null&&body.replace("\uFEFF","").trim().startsWith("#EXTM3U"))return ok(finalUrl,origin(finalUrl));
        if(body==null||body.isEmpty())return fail("页面没有内容");

        List<String> candidates=candidates(body,finalUrl);
        if(candidates.isEmpty())return fail("页面里没有找到 m3u8 地址");
        String referer=origin(finalUrl);
        for(String candidate:candidates){
            if(Thread.currentThread().isInterrupted()||System.nanoTime()>=deadline)return fail("解析已取消或超时");
            if(playable(candidate,referer,deadline))return ok(candidate,referer);
        }
        return fail("页面里的 "+candidates.size()+" 个候选地址都拉不到（可能已失效或需要登录）");
    }

    /**
     * 从页面正文里提取候选地址，按可信度排序、去重。
     *
     * 顺序很关键：先绝对地址，再 JS 变量，最后才是「页面地址 + /index.m3u8」这种兜底猜测。
     * 兜底放最后是因为它对不匹配的站点一定 404，先试会白白多等一个超时。
     */
    static List<String> candidates(String body,String pageUrl){
        // 有的站点把地址写成 \/ 转义形式（JSON 里常见），先还原
        String text=body.replace("\\/","/").replace("&amp;","&");
        LinkedHashSet<String> out=new LinkedHashSet<>();
        for(Matcher m=P_ABSOLUTE.matcher(text);m.find();)add(out,m.group());
        for(Matcher m=P_PROTOCOL.matcher(text);m.find();)add(out,absolute(pageUrl,m.group(1)));
        for(Matcher m=P_ASSIGN.matcher(text);m.find();)add(out,absolute(pageUrl,m.group(1)));
        for(Matcher m=P_JSON.matcher(text);m.find();){
            String value=m.group(1);
            if(value.contains(".m3u8"))add(out,absolute(pageUrl,value));
        }
        for(Matcher m=P_PATH.matcher(text);m.find();)add(out,absolute(pageUrl,m.group(1)));
        try{
            URI page=new URI(pageUrl);
            URI fallback=new URI(page.getScheme(),page.getAuthority(),page.getPath().replaceAll("/+$","")+"/index.m3u8",page.getQuery(),null);
            add(out,fallback.toString());
        }catch(Exception ignored){}
        List<String> list=new ArrayList<>(out);
        return list.size()>MAX_CANDIDATES?list.subList(0,MAX_CANDIDATES):list;
    }
    private static void add(Set<String> out,String url){
        if(url==null)return;
        String value=url.trim();
        if(value.isEmpty()||!value.matches("(?i)^https?://.*"))return;
        if(!value.toLowerCase(Locale.ROOT).contains(".m3u8"))return;
        out.add(value);
    }
    /** 把相对地址按页面地址补全；已经是绝对地址时原样返回。 */
    static String absolute(String base,String value){
        if(value==null)return null;
        String raw=value.trim();
        if(raw.isEmpty())return null;
        if(raw.matches("(?i)^https?://.*"))return raw;
        if(raw.startsWith("//")){try{return new URI(base).getScheme()+":"+raw;}catch(Exception e){return null;}}
        try{return new URI(base).resolve(raw).toString();}catch(Exception e){return null;}
    }
    /** 页面的协议 + 主机，用作 Referer（这些源站用 Referer 区分站内跳转）。 */
    static String origin(String url){
        try{
            URI uri=new URI(url);
            String scheme=uri.getScheme();String host=uri.getHost();
            if(scheme==null||host==null)return url;
            int port=uri.getPort();
            return scheme+"://"+host+(port>0&&port!=80&&port!=443?":"+port:"")+"/";
        }catch(Exception e){return url;}
    }

    /** 取回页面正文（跟随最多 5 次跳转）。 */
    private static Fetched fetch(String address,long deadline)throws IOException{
        String current=address;
        for(int hop=0;hop<5;hop++){
            if(Thread.currentThread().isInterrupted()||System.nanoTime()>=deadline)throw new InterruptedIOException("已取消或超时");
            HttpURLConnection c=open(current,deadline);
            try{
                int code=c.getResponseCode();
                if(code>=300&&code<400){
                    String location=c.getHeaderField("Location");
                    if(location==null)throw new IOException("跳转缺少地址");
                    current=new URL(new URL(current),location).toString();continue;
                }
                if(code<200||code>=300)throw new IOException("HTTP "+code);
                Charset charset=charsetOf(c.getContentType());
                String body=read(c.getInputStream(),charset,deadline);
                return new Fetched(current,body);
            }finally{c.disconnect();}
        }
        throw new IOException("跳转次数过多");
    }

    /** 候选地址探活：只取前 1 KB，够判断是不是 #EXTM3U 就行。 */
    static boolean playable(String url,String referer,long deadline){
        if(url==null)return false;
        HttpURLConnection c=null;
        try{
            c=open(url,deadline);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("Referer",referer);
            c.setRequestProperty("Range","bytes=0-1023");
            int code=c.getResponseCode();
            if(code!=200&&code!=206)return false;
            try(InputStream in=c.getInputStream()){
                byte[] buffer=new byte[1024];int read=0,n;while(read<buffer.length&&(n=in.read(buffer,read,buffer.length-read))!=-1){read+=n;if(read>=128||System.nanoTime()>=deadline)break;}
                if(read<=0)return false;
                // 播放列表是纯 ASCII 头，用 ISO-8859-1 读不会因为编码问题误判
                return new String(buffer,0,read,StandardCharsets.UTF_8).replace("\uFEFF","").trim().startsWith("#EXTM3U");
            }
        }catch(Exception e){return false;}
        finally{if(c!=null)c.disconnect();}
    }

    private static HttpURLConnection open(String address,long deadline)throws IOException{
        HttpURLConnection c=(HttpURLConnection)new URL(address).openConnection();
        int remaining=(int)Math.min(8000L,Math.max(1L,(deadline-System.nanoTime())/1000000L));
        c.setConnectTimeout(remaining);c.setReadTimeout(remaining);
        c.setInstanceFollowRedirects(false);
        c.setRequestProperty("User-Agent",UA);
        c.setRequestProperty("Accept","text/html,application/xhtml+xml,*/*");
        // 这些站普遍校验 Referer：直接裸请求会拿到 403，带上自己的域名才正常返回页面
        try{URI uri=new URI(address);if(uri.getHost()!=null)c.setRequestProperty("Referer",origin(address));}catch(Exception ignored){}
        return c;
    }
    private static Charset charsetOf(String type){
        if(type!=null){
            String lower=type.toLowerCase(Locale.ROOT);
            int at=lower.indexOf("charset=");
            if(at>=0){
                String name=lower.substring(at+8).split(";")[0].trim().replace("\"","");
                try{return Charset.forName(name);}catch(Exception ignored){}
            }
        }
        return Charset.forName("UTF-8");
    }
    private static String read(InputStream raw,Charset charset,long deadline)throws IOException{
        try(InputStream in=raw;ByteArrayOutputStream out=new ByteArrayOutputStream()){
            byte[] buffer=new byte[8192];int count;
            while((count=in.read(buffer))!=-1){
                if(Thread.currentThread().isInterrupted()||System.nanoTime()>=deadline)throw new InterruptedIOException("已取消或超时");
                if(out.size()+count>MAX_PAGE)break;
                out.write(buffer,0,count);
            }
            return out.toString(charset.name());
        }
    }
    private static String brief(Throwable error){
        String message=error==null?null:error.getMessage();
        if(message==null||message.isEmpty())return error==null?"未知原因":error.getClass().getSimpleName();
        return message.length()>120?message.substring(0,120)+"…":message;
    }
    private static final class Fetched{
        final String url;final String body;
        Fetched(String url,String body){this.url=url;this.body=body;}
    }
}