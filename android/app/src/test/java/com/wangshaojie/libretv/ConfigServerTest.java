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
        return request(server,method,path,key,json,null);
    }
    static String request(ConfigServer server,String method,String path,String key,String json,String confirmation)throws Exception{
        HttpURLConnection c=(HttpURLConnection)new URL("http://127.0.0.1:"+server.port()+path).openConnection(Proxy.NO_PROXY);
        c.setConnectTimeout(2000);c.setReadTimeout(2000);c.setRequestMethod(method);
        if(key!=null)c.setRequestProperty("X-Config-Token",key);
        if(confirmation!=null)c.setRequestProperty("X-Import-Confirmation",confirmation);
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
            assertTrue(request(search,"POST","/api/import/preview",first,"{}").startsWith("403 "));
            assertTrue(request(search,"POST","/api/import",first,"{}").startsWith("403 "));
            assertTrue(request(search,"POST","/api/type",first,"{\"q\":\"hello\"}").startsWith("200 "));
            assertEquals(1,host.searches.get());
        }finally{search.stop();}
        ConfigServer replacement=new ConfigServer(host,true);replacement.start();try{
            assertNotEquals(first,key(replacement));
            assertTrue(request(replacement,"GET","/api/state",first,null).startsWith("403 "));
        }finally{replacement.stop();}
    }
    @Test public void legacyImportRequiresPairedPreviewOfExactBytesAndOneTimeConfirmation()throws Exception{
        Store store=new Store(new StoreHistoryTest.MemPrefs());
        Catalog.Item item=new Catalog.Item();item.title="Existing";item.url="https://example.invalid/video";
        store.remember(item,123);store.toggleFavorite(item);
        AtomicInteger changed=new AtomicInteger(),previews=new AtomicInteger();
        ConfigServer server=new ConfigServer(new ConfigServer.Host(){
            public JSONObject snapshot(){return new JSONObject();}
            public String apply(JSONObject command){return "unexpected";}
            public void onChanged(){changed.incrementAndGet();}
            public JSONObject previewImport(String text)throws Exception{
                previews.incrementAndGet();return ConfigImport.parse(text).preview();
            }
            public String importJson(String text){
                try{ConfigImport.parse(text).applyConfiguration(store);return null;}
                catch(Exception e){return e.getMessage();}
            }
        },true);
        server.start();try{
            String k=key(server);
            String legacy="{\"version\":1,\"sources\":[{\"url\":\"https://example.invalid/a\"}],\"favorites\":[],\"history\":[],\"positions\":{}}";
            assertTrue(request(server,"POST","/api/import/preview",null,legacy).startsWith("403 "));
            assertTrue(request(server,"POST","/api/import",null,legacy).startsWith("403 "));
            assertEquals(0,previews.get());
            assertTrue(request(server,"POST","/api/import",k,legacy).startsWith("409 "));
            assertTrue(request(server,"POST","/api/import/preview",k,"{}").startsWith("400 "));
            String response=request(server,"POST","/api/import/preview",k,legacy);
            assertTrue(response,response.startsWith("200 "));
            JSONObject preview=new JSONObject(response.substring(4));
            assertEquals("sources",preview.getString("kind"));assertEquals(1,preview.getInt("sources"));
            String id=preview.getString("confirmation");
            assertFalse(preview.toString().contains("example.invalid"));
            assertEquals(0,store.array("sources").length());assertEquals(0,changed.get());
            assertTrue(request(server,"POST","/api/import",k,legacy.replace("/a","/b"),id).startsWith("409 "));
            assertTrue(request(server,"POST","/api/import",k,legacy,id).startsWith("200 "));
            assertEquals(1,changed.get());
            assertEquals("https://example.invalid/a",store.array("sources").getJSONObject(0).getString("url"));
            assertEquals(1,store.array("favorites").length());assertEquals(1,store.array("history").length());assertEquals(123,store.position(item.url));
            assertTrue(request(server,"POST","/api/import",k,legacy,id).startsWith("409 "));
            assertEquals(1,changed.get());
            // Older complete backups may exceed the old 256 KiB generic API cap.
            String large=new JSONObject(legacy).put("ignored-history-padding","x".repeat(300*1024)).toString();
            String largeResponse=request(server,"POST","/api/import/preview",k,large);
            assertTrue(largeResponse,largeResponse.startsWith("200 "));
            assertEquals(1,changed.get()); // Closing the preview does not apply it.
            String largeId=new JSONObject(largeResponse.substring(4)).getString("confirmation");
            assertTrue(request(server,"POST","/api/import",k,large,largeId).startsWith("200 "));
            assertEquals(2,changed.get());
            try(Socket socket=new Socket("127.0.0.1",server.port())){
                socket.setSoTimeout(2000);
                String header="POST /api/import/preview HTTP/1.1\r\nHost: localhost\r\nX-Config-Token: "+k+"\r\nContent-Length: "+(ConfigImport.MAX_BYTES+1)+"\r\n\r\n";
                socket.getOutputStream().write(header.getBytes(StandardCharsets.UTF_8));
                String status=new BufferedReader(new InputStreamReader(socket.getInputStream(),StandardCharsets.UTF_8)).readLine();
                assertTrue(status,status.startsWith("HTTP/1.1 413 "));
            }
            assertEquals(2,changed.get());
        }finally{server.stop();}
    }
}
