package com.wangshaojie.libretv;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.json.*;

/** One side-effect-free validator for file picker and paired browser imports. */
final class ConfigImport {
    static final int MAX_BYTES=2*1024*1024;
    private static final int MAX_DEPTH=64;
    private ConfigImport(){}

    static String read(InputStream in)throws IOException{
        if(in==null)throw new IOException("无法读取所选文件");
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        byte[] bytes=new byte[4096];
        for(int n;(n=in.read(bytes))!=-1;){
            if(out.size()+n>MAX_BYTES)throw new IOException("配置超过 2 MB");
            if(n>0)out.write(bytes,0,n);
        }
        return out.toString("UTF-8");
    }

    /** Reject oversize or deeply nested documents before the platform JSON parser recurses. */
    private static Object json(String input)throws JSONException{
        if(input==null||input.length()>MAX_BYTES||input.getBytes(StandardCharsets.UTF_8).length>MAX_BYTES)
            throw new JSONException("配置超过 2 MB");
        if(input.indexOf(0)>=0)throw new JSONException("配置包含无效字符");
        String text=input.trim();
        if(text.startsWith("\ufeff"))text=text.substring(1);
        int depth=0;
        char quote=0;
        boolean escape=false;
        for(int n=0;n<text.length();n++){
            char c=text.charAt(n);
            if(quote!=0){
                if(escape)escape=false;
                else if(c=='\\')escape=true;
                else if(c==quote)quote=0;
            }else if(c=='"')quote=c;
            // Android's JSONTokener permits comments and single quotes; rejecting them
            // prevents comment text from hiding deep structural nesting from this check.
            else if(c=='/'||c=='\'')throw new JSONException("配置必须是标准 JSON");
            else if(c=='{'||c=='['){
                if(++depth>MAX_DEPTH)throw new JSONException("配置嵌套过深");
            }else if(c=='}'||c==']'){
                if(--depth<0)throw new JSONException("配置格式不正确");
            }
        }
        if(depth!=0||quote!=0)throw new JSONException("配置格式不完整");
        JSONTokener tokener=new JSONTokener(text);
        Object value=tokener.nextValue();
        if(tokener.nextClean()!=0)throw new JSONException("配置文件包含多余内容");
        return value;
    }

    static final class Plan {
        final JSONObject root;
        final ConfigBackup.Validated config;
        final JSONArray sources;
        final int duplicates;
        Plan(JSONObject root,ConfigBackup.Validated config,JSONArray sources,int duplicates){
            this.root=root;this.config=config;this.sources=sources;this.duplicates=duplicates;
        }
        boolean versioned(){return config!=null;}
        /** This is the only action exposed over LAN: legacy source list OR v2 configuration; never viewing data. */
        void applyConfiguration(Store store){
            if(versioned()){config.apply(store);return;}
            synchronized(Subscriptions.LOCK){store.put("sources",sources);}
        }
        JSONObject preview()throws JSONException{
            int vod=0,live=0;
            for(int n=0;n<sources.length();n++){
                if("live".equals(sources.getJSONObject(n).optString("type")))live++;
                else vod++;
            }
            return new JSONObject().put("kind",versioned()?"config":"sources")
                .put("sources",sources.length()).put("vod",vod).put("live",live)
                .put("duplicates",duplicates).put("subscriptions",versioned()?config.subscriptions.length():0);
        }
        String summary()throws JSONException{
            JSONObject p=preview();
            return p.optInt("vod")+" 个点播源、"+p.optInt("live")+" 个直播源"
                +(duplicates>0?"（已去除 "+duplicates+" 个重复源）":"");
        }
    }

    static Plan parse(String text)throws JSONException{
        Object decoded=json(text);
        if(!(decoded instanceof JSONObject)&&!(decoded instanceof JSONArray))
            throw new JSONException("不是支持的配置文件");
        JSONObject root=decoded instanceof JSONObject?(JSONObject)decoded:new JSONObject().put("sources",decoded);
        if(root.has("format")){
            if(!ConfigBackup.FORMAT.equals(root.optString("format")))throw new JSONException("配置版本不支持，请重新导出");
            ConfigBackup.Validated config=ConfigBackup.parse(root);
            return new Plan(root,config,config.sources,0);
        }
        JSONArray sources=new JSONArray();
        Set<String> keys=new HashSet<>();
        int duplicates=0;
        duplicates+=append(sources,keys,root,"sources","vod");
        duplicates+=append(sources,keys,root,"liveSources","live");
        // Legacy native/LibreTV SourceList, plain source array, desktop raw settings or Windows export wrapper.
        duplicates+=append(sources,keys,root,"customAPIs","vod");
        duplicates+=append(sources,keys,root,"liveSubscriptions","live");
        JSONObject settings=objectIfPresent(root,"settings");
        JSONObject data=objectIfPresent(root,"data");
        if(data!=null&&data.has("libretv-settings")){
            Object state=data.get("libretv-settings");
            Object wrapped=state instanceof String?json((String)state):state;
            if(!(wrapped instanceof JSONObject))throw new JSONException("Windows 配置中的设置格式不正确");
            settings=objectIfPresent((JSONObject)wrapped,"state");
            if(settings==null)throw new JSONException("Windows 配置缺少 state");
        }
        if(settings!=null){
            duplicates+=append(sources,keys,settings,"customAPIs","vod");
            duplicates+=append(sources,keys,settings,"liveSubscriptions","live");
        }
        if(sources.length()==0)throw new JSONException("配置中没有有效的源（支持 LibreTV SourceList、旧版静观 TV 或 Windows 配置）");
        return new Plan(root,null,sources,duplicates);
    }

    private static JSONObject objectIfPresent(JSONObject object,String name)throws JSONException{
        if(!object.has(name)||object.isNull(name))return null;
        JSONObject value=object.optJSONObject(name);
        if(value==null)throw new JSONException(name+" 格式不正确");
        return value;
    }
    /** Only accepted source fields survive. Malformed records fail the entire import, never partially overwrite sources. */
    private static int append(JSONArray out,Set<String> keys,JSONObject object,String field,String fallback)throws JSONException{
        if(!object.has(field))return 0;
        JSONArray entries=object.optJSONArray(field);
        if(entries==null)throw new JSONException(field+" 必须是源列表");
        int duplicate=0;
        for(int n=0;n<entries.length();n++){
            JSONObject s=entries.optJSONObject(n);
            String location=field+" 第 "+(n+1)+" 项";
            if(s==null)throw new JSONException(location+" 不是有效源");
            String url=Catalog.httpUrl(s.optString("url"),null),type=s.optString("type",fallback);
            if(!"live".equals(type)&&!"vod".equals(type))throw new JSONException(location+" 类型不支持");
            if(url==null)throw new JSONException(location+" 缺少有效 HTTP/HTTPS 地址");
            if(!keys.add(Subscriptions.typeKey(type,url))){duplicate++;continue;}
            String name=s.optString("name","导入的源").trim();
            JSONObject row=new JSONObject().put("name",name.isEmpty()?"导入的源":name)
                .put("url",url).put("type",type).put("enabled",s.optBoolean("enabled",true)).put("manual",true);
            if("live".equals(type)){
                String epg=Catalog.httpUrl(s.optString("epg"),null);
                if(epg!=null)row.put("epg",epg);
            }
            out.put(row);
        }
        return duplicate;
    }
}
