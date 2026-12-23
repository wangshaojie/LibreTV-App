package com.wangshaojie.libretv;

import org.junit.Test;
import java.util.List;
import static org.junit.Assert.*;

public class ShareResolverTest {
    @Test public void extensionlessIsOnlyAPossiblePage(){
        assertTrue(ShareResolver.maybePage("https://example.invalid/stream?id=1"));
        assertTrue(ShareResolver.isMedia("https://example.invalid/video.mp4?x=2#p"));
        assertFalse(ShareResolver.maybePage("https://example.invalid/video.mp4"));
    }
    @Test public void relativeManifestAndProtocolRelativeCandidates(){
        List<String> result=ShareResolver.candidates("<script>const url='/media/file.m3u8?a=1&amp;b=2';</script> \"//cdn.example.invalid/a.m3u8\"","http://example.invalid/share/id");
        assertTrue(result.contains("http://example.invalid/media/file.m3u8?a=1&b=2"));
        assertTrue(result.contains("http://cdn.example.invalid/a.m3u8"));
    }
    @Test public void queryDoesNotBecomePartOfFallbackPath(){
        List<String> result=ShareResolver.candidates("no candidate","https://example.invalid/share/id?signature=abc");
        assertEquals("https://example.invalid/share/id/index.m3u8?signature=abc",result.get(0));
    }
    @Test public void resolvedMediaCarriesHeadersWithoutChangingItem(){
        Catalog.Item item=new Catalog.Item();item.url="https://example.invalid/share/id";
        ShareResolver.Result r=ShareResolver.ok("https://cdn.example.invalid/file.m3u8","https://example.invalid/");
        assertEquals("https://example.invalid/share/id",item.url);
        assertEquals("https://example.invalid/",r.referer);
        assertNotNull(r.userAgent);
    }
    @Test public void realLoopbackPageAndManifestUseSameReferer()throws Exception{
        try(java.net.ServerSocket server=new java.net.ServerSocket(0,4,java.net.InetAddress.getByName("127.0.0.1"))){
            server.setSoTimeout(3000);
            final String origin="http://127.0.0.1:"+server.getLocalPort()+"/";
            java.util.concurrent.FutureTask<Void> fixture=new java.util.concurrent.FutureTask<>(()->{
                for(int n=0;n<2;n++)try(java.net.Socket socket=server.accept()){
                    socket.setSoTimeout(3000);
                    java.io.BufferedReader reader=new java.io.BufferedReader(new java.io.InputStreamReader(socket.getInputStream(),java.nio.charset.StandardCharsets.UTF_8));
                    String request=reader.readLine(),line,referer="",ua="";
                    while((line=reader.readLine())!=null&&!line.isEmpty()){
                        if(line.toLowerCase(java.util.Locale.ROOT).startsWith("referer:"))referer=line.substring(8).trim();
                        if(line.toLowerCase(java.util.Locale.ROOT).startsWith("user-agent:"))ua=line.substring(11).trim();
                    }
                    assertTrue(origin.equals(referer));assertTrue(ua.contains("Mozilla"));
                    String content=n==0?"<script>const url='/video.m3u8';</script>":"#EXTM3U\n#EXT-X-ENDLIST\n";
                    assertTrue(request.contains(n==0?"/share":"/video.m3u8"));
                    byte[] bytes=content.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    java.io.OutputStream out=socket.getOutputStream();
                    out.write(("HTTP/1.1 200 OK\r\nContent-Length: "+bytes.length+"\r\nConnection: close\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                    out.write(bytes);out.flush();
                }
                return null;
            });
            Thread thread=new Thread(fixture);thread.setDaemon(true);thread.start();
            ShareResolver.Result result=ShareResolver.resolve(origin+"share");
            fixture.get(4,java.util.concurrent.TimeUnit.SECONDS);
            assertTrue(result.error,result.ok());assertEquals(origin+"video.m3u8",result.url);assertEquals(origin,result.referer);
        }
    }
}
