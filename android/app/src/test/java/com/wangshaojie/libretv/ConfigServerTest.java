package com.wangshaojie.libretv;

import org.json.JSONObject;
import org.junit.Test;
import java.net.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.*;

public class ConfigServerTest {
    static final class Host implements ConfigServer.Host {
        AtomicInteger reads=new AtomicInteger(), writes=new AtomicInteger(), searches=new AtomicInteger();
        public JSONObject snapshot(){reads.incrementAndGet();try{return new JSONObject().put("private","fixture");}catch(org.json.JSONException e){throw new IllegalStateException(e);}}
        public String apply(JSONObject command){writes.incrementAndGet();return null;}
        public void onChanged(){}
        public void typed(String text){searches.incrementAndGet();}
        public String exportJson(){reads.incrementAndGet();return "{\"test\":true}";}
    }
    static String request(ConfigServer server,String method,String path,String key,String json)throws Exception{
        HttpURLConnection c=(HttpURLConnection)new URL("http://127.0.0.1:"+server.port()+path).openConnection(Proxy.NO_PROXY);
        c.setConnectTimeout(2000);c.setReadTimeout(2000);c.setRequestMethod(method);
        if(key!=null)c.setRequestProperty("X-Config-Token",key);
        if(json!=null){c.setDoOutput(true);byte[] bytes=json.getBytes(StandardCharsets.UTF_8);c.setFixedLengthStreamingMode(bytes.length);
            try(OutputStream out=c.getOutputStream()){out.write(bytes);}}
        int status=c.getResponseCode();
        InputStream raw=status>=400?c.getErrorStream():c.getInputStream();
        try(InputStream in=raw){return status+" "+(in==null?"":new String(in.readAllBytes(),StandardCharsets.UTF_8));}
        finally{c.disconnect();}
    }
    static String key(ConfigServer server){return server.pairingAddress().split("\\?t=")[1];}
    @Test public void unpairedRequestsCannotReadWriteOrDiscoverToken()throws Exception{
        Host host=new Host();ConfigServer server=new ConfigServer(host,true);
        server.start();try{
            String k=key(server);
            for(String path:new String[]{"/","/type","/api/state","/api/export"}){
                String result=request(server,"GET",path,null,null);
                assertTrue(result,result.startsWith("403 "));assertFalse(result.contains(k));
            }
            assertTrue(request(server,"POST","/api/apply","incorrect","{}").startsWith("403 "));
            assertTrue(request(server,"GET","/api/state",k,null).startsWith("200 "));
            assertTrue(request(server,"GET","/?t="+k,null,null).startsWith("200 "));
            assertTrue(request(server,"POST","/api/apply",k,"{}").startsWith("200 "));
            assertTrue(request(server,"POST","/api/upload",k,"{}").startsWith("404 "));
            assertEquals(1,host.reads.get());assertEquals(1,host.writes.get());
        }finally{server.stop();}
    }
    @Test public void inputTokenCannotOperateConfigurationAndNewSessionRotatesToken()throws Exception{
        Host host=new Host();ConfigServer search=new ConfigServer(host,false);search.start();
        String first=key(search);
        try{
            assertTrue(request(search,"GET","/type?t="+first,null,null).startsWith("200 "));
            assertTrue(request(search,"GET","/api/state",first,null).startsWith("403 "));
            assertTrue(request(search,"POST","/api/apply",first,"{}").startsWith("403 "));
            assertTrue(request(search,"POST","/api/type",first,"{\"q\":\"hello\"}").startsWith("200 "));
            assertEquals(1,host.searches.get());
        }finally{search.stop();}
        ConfigServer replacement=new ConfigServer(host,true);replacement.start();try{
            assertNotEquals(first,key(replacement));
            assertTrue(request(replacement,"GET","/api/state",first,null).startsWith("403 "));
        }finally{replacement.stop();}
    }
}
