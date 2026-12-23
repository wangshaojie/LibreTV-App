package com.wangshaojie.libretv;

import org.json.*;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.regex.*;

/** Cancellable, bounded network checks. A reachable sample is not a decoder guarantee. */
final class Probe {
    static final class Result {
        String name,url,kind,error="",endpoint="untested",catalog="untested",search="untested",details="untested",sample="untested";
        boolean ok;long millis,time=System.currentTimeMillis();int count;
        JSONObject json(){JSONObject j=new JSONObject();try{j.put("name",name).put("url",url).put("kind",kind).put("ok",ok).put("millis",millis).put("time",time).put("error",error).put("count",count)
            .put("endpoint",endpoint).put("catalog",catalog).put("search",search).put("details",details).put("sample",sample);}catch(Exception ignored){}return j;}
    }
    static String sourceHealthKey(String kind,String url){return Subscriptions.typeKey("直播源".equals(kind)?"live":"vod",url);}
    static JSONObject sourceHealth(JSONObject health,JSONObject source){
        String kind="live".equals(source.optString("type"))?"直播源":"点播源";
        String url=source.optString("url");
        JSONObject row=health.optJSONObject(sourceHealthKey(kind,url));
        if(row==null){
            JSONObject legacy=health.optJSONObject(url);
            if(legacy!=null&&kind.equals(legacy.optString("kind")))row=legacy;
        }
        return row;
    }
    static String sourceHealthText(JSONObject result){
        if(result==null)return "未检测";
        if(!result.has("endpoint"))return "旧检测仅验证接口，建议重新检测";
        String text="pass".equals(result.optString("endpoint"))?"接口正常":"接口"+stageText(result.optString("endpoint"));
        text+=" · 列表"+stageText(result.optString("catalog"))+"（"+result.optInt("count")+"）";
        if(!"直播源".equals(result.optString("kind")))text+=" · 搜索"+stageText(result.optString("search"))+" · 详情"+stageText(result.optString("details"));
        text+=" · 样本"+stageText(result.optString("sample"))+" · "+result.optLong("millis")+" ms";
        String error=result.optString("error");return error.isEmpty()?text:text+"\n"+error;
    }
    private static String stageText(String stage){
        switch(stage){case "pass":return "通过";case "empty":return "无结果";case "fail":return "失败";default:return "未验证";}
    }
    interface Listener {void result(Result result,int completed,int total);void finished(boolean cancelled);}
    static final class Session {
        private final AtomicBoolean stopped=new AtomicBoolean();
        private final Set<HttpURLConnection> connections=Collections.newSetFromMap(new ConcurrentHashMap<>());
        private final Set<Socket> sockets=Collections.newSetFromMap(new ConcurrentHashMap<>());
        private final ExecutorService workers=Executors.newFixedThreadPool(4);
        void cancel(){stopped.set(true);workers.shutdownNow();List<HttpURLConnection> active=new ArrayList<>(connections);List<Socket> raw=new ArrayList<>(sockets);if(!active.isEmpty()||!raw.isEmpty()){Thread close=new Thread(()->{for(Socket socket:raw)try{socket.close();}catch(IOException ignored){}for(HttpURLConnection c:active)c.disconnect();},"probe-disconnect");close.setDaemon(true);close.start();}}
        boolean cancelled(){return stopped.get();}
        String text(String url)throws IOException{return new String(fetch(url,Collections.emptyMap(),12*1024*1024,false).data,java.nio.charset.StandardCharsets.UTF_8);}
        /** Reuse the cancellable probe transport for a short related sequence of CMS requests. */
        String text(String url,long deadlineNanos)throws IOException{
            deadline.set(deadlineNanos);
            try{return text(url);}finally{deadline.remove();}
        }
        void start(List<Catalog.Item> targets,boolean sources,Listener listener){
            AtomicInteger next=new AtomicInteger(),completed=new AtomicInteger(),remaining=new AtomicInteger(4);
            for(int n=0;n<4;n++)workers.execute(()->{try{int index;while(!stopped.get()&&(index=next.getAndIncrement())<targets.size()){
                Result result=check(targets.get(index),sources);if(!stopped.get())listener.result(result,completed.incrementAndGet(),targets.size());
            }}finally{if(remaining.decrementAndGet()==0){workers.shutdown();listener.finished(stopped.get());}}});
        }
        // A source check uses a single known film/channel; it is NOT a promise that all
        // films are usable. Bound the number of stage requests and the wall-time spent
        // initiating new ones. Each network hop still has independent timeouts.
        private final ThreadLocal<Long> deadline=new ThreadLocal<>();
        private void checkStopped()throws IOException{
            Long limit=deadline.get();
            if(stopped.get()||Thread.currentThread().isInterrupted())throw new IOException("已停止");
            if(limit!=null&&System.nanoTime()>limit)throw new IOException("检测时间已达上限");
        }
        Result check(Catalog.Item item,boolean source){
            Result result=new Result();result.name=item.title;result.url=source&&!item.source.isEmpty()?item.source:item.url;result.kind=source?(item.live?"直播源":"点播源"):"频道";long started=System.nanoTime();
            deadline.set(started+TimeUnit.SECONDS.toNanos(30));
            try{
                if(source)checkSource(item,result);
                else{stream(item.url,item.headers,0);result.ok=true;}
            }catch(Exception e){result.error=e.getMessage()==null?e.getClass().getSimpleName():e.getMessage();}
            finally{deadline.remove();result.millis=(System.nanoTime()-started)/1000000;}
            return result;
        }
        // Reuse the Activity's CMS URL builder without propagating its Media3 opt-in.
        @androidx.annotation.OptIn(markerClass=androidx.media3.common.util.UnstableApi.class)
        private void checkSource(Catalog.Item item,Result r)throws Exception{
            r.endpoint="fail";
            String base=r.url;
            // Use the same URL builder as playback/search, preserving user-supplied
            // API tokens and all non-reserved parameters. Use the actual configured URL
            // for source identity, not the temporary ac=videolist request.
            String url=item.live?base:MainActivity.cmsUrl(base,"videolist",null,null);
            Response response=fetch(url,item.headers,12*1024*1024,false);
            r.endpoint="pass";r.catalog="fail";
            String body=new String(response.data,"UTF-8");
            if(item.live){
                if(body.trim().startsWith("<")||body.trim().startsWith("{")||body.trim().startsWith("["))
                    throw new IOException("不是 M3U 直播列表，请检查片源类型");
                List<Catalog.Item> channels=Catalog.m3u(body,response.url);r.count=channels.size();
                r.catalog=channels.isEmpty()?"empty":"pass";
                if(channels.isEmpty())throw new IOException("接口可达，但列表没有有效 HTTP/HTTPS 频道");
                Catalog.Item channel=channels.get(0);
                r.sample="fail";stream(channel.url,channel.headers,0);r.sample="pass";r.ok=true;return;
            }
            List<Catalog.Item> listed=Catalog.search(body,base,item.title);r.count=listed.size();r.catalog=listed.isEmpty()?"empty":"pass";
            if(listed.isEmpty())throw new IOException("接口可达，但目录没有有效影片；搜索和播放未验证");
            // Search a known title obtained from this very source; a genuine empty
            // response is not a network error, but it has not established usability.
            Catalog.Item known=listed.get(0);
            r.search="fail";
            String searchUrl=MainActivity.cmsUrl(base,"videolist","wd",known.title);
            List<Catalog.Item> results=Catalog.search(new String(fetch(searchUrl,item.headers,12*1024*1024,false).data,"UTF-8"),base,item.title);
            Catalog.Item matched=null;
            for(Catalog.Item found:results)if(known.vodId.equals(found.vodId)||Catalog.titleKey(known.title).equals(Catalog.titleKey(found.title))){matched=found;break;}
            if(matched==null){r.search="empty";throw new IOException("目录可读，但搜索样本片名未返回匹配影片；检查 CMS 搜索接口");}
            r.search="pass";r.details="fail";
            String detailsUrl=MainActivity.cmsUrl(base,"videolist","ids",matched.vodId);
            String detailsBody=new String(fetch(detailsUrl,item.headers,12*1024*1024,false).data,"UTF-8");
            // Reject a detail endpoint that simply returns an unrelated catalogue.
            JSONArray detailRows=new JSONObject(detailsBody).optJSONArray("list");
            JSONObject detail=detailRows==null||detailRows.length()==0?null:detailRows.optJSONObject(0);
            if(detail==null||!matched.vodId.equals(detail.optString("vod_id")))throw new IOException("详情接口未返回样本影片的 ID");
            LinkedHashMap<String,List<Catalog.Item>> routes=Catalog.episodes(detailsBody,base,item.title);
            r.details="pass";
            Catalog.Item sample=routes.values().iterator().next().get(0);
            r.sample="fail";
            if(sample.url.toLowerCase(Locale.ROOT).matches(".*\\.mpd(?:[?#].*)?$")){
                r.sample="untested";throw new IOException("DASH 样本需在播放器实际验证");
            }
            try{stream(sample.url,sample.headers,0);}
            catch(Exception e){if(sample.webpage)throw new IOException("样本不是可直接探测的媒体流，可能需要播放器网页解析；请实际试播（"+e.getMessage()+"）",e);throw e;}
            r.sample="pass";r.ok=true;
        }
        private void stream(String url,Map<String,String> headers,int depth)throws Exception{
            if(depth>3)throw new IOException("播放列表嵌套过多");Response response=fetch(url,headers,256*1024,true);String text=new String(response.data,"UTF-8").trim();
            if(text.startsWith("#EXTM3U")){
                Matcher key=Pattern.compile("#EXT-X-KEY:[^\\n]*METHOD=AES-128[^\\n]*URI=\"([^\"]+)\"").matcher(text);if(key.find()){Response secret=fetch(resolve(response.url,key.group(1)),headers,32,true);if(secret.data.length!=16)throw new IOException("加密密钥不可达");}
                String child=null;for(String line:text.split("\\r?\\n")){line=line.trim();if(!line.isEmpty()&&!line.startsWith("#")){child=resolve(response.url,line);break;}}
                if(child==null)throw new IOException("播放列表没有媒体片段");stream(child,headers,depth+1);return;
            }
            String type=response.type.toLowerCase(Locale.ROOT);if(text.startsWith("<!")||text.toLowerCase(Locale.ROOT).startsWith("<html")||type.contains("text/html")||type.contains("application/json"))throw new IOException("返回网页或错误信息");
            byte[] b=response.data;boolean known=b.length>=8&&((b[0]&255)==0x47||(b[0]=='F'&&b[1]=='L'&&b[2]=='V')||(b[4]=='f'&&b[5]=='t'&&b[6]=='y'&&b[7]=='p')||((b[0]&255)==0x1A&&(b[1]&255)==0x45));
            if(b.length<16||(!known&&!type.startsWith("video/")&&!type.startsWith("audio/")&&!type.contains("octet-stream")))throw new IOException("未收到可识别的媒体数据");
        }
        private String resolve(String base,String child)throws IOException{String url=Catalog.httpUrl(child,base);if(url==null)throw new IOException("不支持的媒体地址");return url;}
        private Response fetch(String address,Map<String,String> headers,int limit,boolean sample)throws IOException{
            for(int hop=0;hop<6;hop++){
                checkStopped();if(Catalog.httpUrl(address,null)==null)throw new IOException("仅支持 HTTP/HTTPS");
                Response response=attempt(address,headers,limit,sample);
                if(response.location!=null){address=response.location;continue;}
                return response;
            }throw new IOException("跳转次数过多");
        }
        /**
         * 与 Net.get 保持一致：默认走系统行为，只有在 IPv6 地址不可达时
         * 才改用该主机的 IPv4 重试一次，否则老电视会把可用源误判成异常。
         */
        private Response attempt(String address,Map<String,String> headers,int limit,boolean sample)throws IOException{
            checkStopped();String host=Net.hostOf(address);
            if(host!=null&&Net.pinnedIpv4.contains(host))return ipv4(address,headers,limit,sample);
            try{return hop(address,headers,limit,sample);}
            catch(IOException e){
                // 服务端回了错误状态：换个地址族再试一次，边缘线路有时会回错页
                if(host!=null&&e.getMessage()!=null&&e.getMessage().startsWith("HTTP ")){
                    try{Response second=ipv4(address,headers,limit,sample);if(second.code<400){Net.pinnedIpv4.add(host);return second;}}
                    catch(Exception retry){if(retry.getMessage()==null||!retry.getMessage().startsWith("HTTP "))throw new IOException(e.getMessage()+"，换 IPv4 重试也失败："+Net.brief(retry),retry);}
                    throw e;
                }
                if(host==null||!Net.unreachable(e))throw e;
                Net.pinnedIpv4.add(host);
                try{return ipv4(address,headers,limit,sample);}
                catch(IOException retry){throw new IOException("IPv6 不可达（"+Net.brief(e)+"），IPv4 直连也失败："+Net.brief(retry),retry);}
            }
        }
        /** IPv4 回退：自己连 IPv4 地址，SNI 与证书校验仍按原主机名。 */
        private Response ipv4(String address,Map<String,String> headers,int limit,boolean sample)throws IOException{
            checkStopped();Ipv4Client.Response raw=Ipv4Client.get(new URL(address),headers,Net.BROWSER_UA,limit,sample,sockets,deadline.get()==null?Long.MAX_VALUE:deadline.get(),stopped);checkStopped();
            if(raw.code>=400)throw new IOException("HTTP "+raw.code);
            if(raw.location==null&&(raw.code<200||raw.code>=300))throw new IOException("HTTP "+raw.code);
            if(raw.location==null&&raw.data.length==0)throw new IOException("返回空数据");
            if(raw.location==null&&!sample&&raw.data.length>=limit)throw new IOException("源列表超过大小限制");
            Response response=new Response();response.url=address;response.code=raw.code;response.type=raw.type;response.data=raw.data;
            if(raw.location!=null)response.location=resolve(address,raw.location);
            return response;
        }
        private Response hop(String address,Map<String,String> headers,int limit,boolean sample)throws IOException{
            checkStopped();HttpURLConnection c=Net.open(new URL(address),headers,Net.BROWSER_UA,6000,6000);connections.add(c);if(stopped.get()){connections.remove(c);c.disconnect();throw new IOException("已停止");}if(sample)c.setRequestProperty("Range","bytes=0-"+(Math.min(limit,8192)-1));
            try{int code=c.getResponseCode();if(code>=300&&code<400){String location=c.getHeaderField("Location");if(location==null)throw new IOException("跳转地址缺失");Response redirect=new Response();redirect.url=address;redirect.code=code;redirect.location=resolve(address,location);return redirect;}if(code<200||code>=300)throw new IOException("HTTP "+code);
                long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);ByteArrayOutputStream out=new ByteArrayOutputStream();try(InputStream in=c.getInputStream()){byte[] buffer=new byte[4096];int n;boolean playlist=c.getContentType()!=null&&(c.getContentType().contains("mpegurl")||c.getContentType().contains("text/"));while((n=in.read(buffer,0,Math.min(buffer.length,limit-out.size())))!=-1){checkStopped();out.write(buffer,0,n);if(out.size()>=limit)break;if(sample&&!playlist&&out.size()>=8192)break;if(System.nanoTime()>deadline)throw new IOException("请求超时");}}
                if(out.size()==0)throw new IOException("返回空数据");if(!sample&&out.size()>=limit)throw new IOException("源列表超过大小限制");Response response=new Response();response.url=address;response.code=code;response.type=c.getContentType()==null?"":c.getContentType();response.data=out.toByteArray();return response;
            }finally{connections.remove(c);c.disconnect();}
        }
    }
    private static final class Response{String url,type,location;int code;byte[] data;}
}
