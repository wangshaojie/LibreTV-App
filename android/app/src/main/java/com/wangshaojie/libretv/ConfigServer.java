package com.wangshaojie.libretv;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;

/**
 * 局域网配置服务。
 *
 * 遥控器上改一个源地址要按几十下方向键，这是整个应用最难用的地方。
 * 所以这里在「源管理 / 订阅管理」页面临时起一个 HTTP 服务，手机或电脑用浏览器打开
 * http://电视IP:8899 就能批量编辑；离开这两个页面立刻关闭监听，平时不占端口。
 *
 * 只依赖 java.net 和 org.json，不引入任何第三方库（Android 没有 com.sun.net.httpserver）。
 */
final class ConfigServer {
    /** 数据读写都交回给 Activity：这里只管 HTTP，不碰 UI。 */
    interface Host {
        JSONObject snapshot();
        /** 执行一条修改指令，返回 null 表示成功，否则是给用户看的错误文案。 */
        String apply(JSONObject command);
        /** 数据变了，让界面重建一次。 */
        void onChanged();
        /**
         * 收到一个已经落盘的安装包。
         *
         * 返回 null 表示已交给系统安装器，否则是要显示给浏览器的错误文案。
         * 用 default 实现，是为了让只测协议的测试替身不用跟着实现这个方法。
         */
        default String installPackage(File apk) { return "这一版还不支持在线上传安装包"; }
        /**
         * 手机网页上提交了一个搜索词。
         *
         * 遥控器打一行字要按几十下，所以电视端搜索框一聚焦就挂个二维码出来，
         * 手机上打完之后走这个回调，界面当场把词填进搜索框并搜。
         * 同样是 default 实现：只测协议的替身不需要关心它。
         */
        default void typed(String text) { }
    }

    private static final int FIRST_PORT = 8899;
    private static final int MAX_BODY = 256 * 1024;
    /** 安装包单独放宽：动辄几十 MB，但也不能让一个请求把电视的内存/磁盘写满。 */
    private static final long MAX_PACKAGE = 200L * 1024 * 1024;

    private final Host host;
    private final String token;
    /** 上传的安装包落盘位置；为 null 表示这一版不支持在线更新（不会注册 /api/upload）。 */
    private final File updateDir;
    private ServerSocket socket;
    private Thread acceptor;
    private volatile boolean running;
    private int port;

    ConfigServer(Host host) {
        this(host, null, null);
    }

    /**
     * token 由调用方给定时可以跨实例复用 —— 页面在 onPause 里关服务、回来再开，
     * 浏览器上那个已经打开的控制台不能因此变成「页面已过期」。
     */
    ConfigServer(Host host, String token) {
        this(host, token, null);
    }

    ConfigServer(Host host, String token, File updateDir) {
        this.host = host;
        this.updateDir = updateDir;
        // 随机口令：防止同网段的其它网页偷偷往这个服务提交表单（浏览器跨域 POST 也带不上这个头）
        this.token = token != null && !token.isEmpty()
                ? token
                : Long.toHexString(System.nanoTime()) + Integer.toHexString((int) (Math.random() * 0xFFFFFF));
    }

    String token() { return token; }

    int port() { return port; }
    boolean running() { return running; }

    /** 启动监听；已在运行就直接返回原端口，避免重建页面时换端口。 */
    synchronized int start() throws IOException {
        if (running) return port;
        ServerSocket server = null;
        for (int p = FIRST_PORT; p > FIRST_PORT - 10 && server == null; p--) {
            ServerSocket candidate = new ServerSocket();
            try {
                candidate.setReuseAddress(true);
                candidate.bind(new InetSocketAddress("0.0.0.0", p), 8);
                server = candidate;
                port = p;
            } catch (IOException e) {
                try { candidate.close(); } catch (IOException ignored) { }
            } catch (RuntimeException e) {
                // 某些定制 ROM / 电视固件会在 bind 上抛 SecurityException，
                // 那是这一个端口不行，换下一个，不代表整个服务起不来
                try { candidate.close(); } catch (IOException ignored) { }
            }
        }
        if (server == null) {
            // 固定端口全被占了就退回系统分配，功能不受影响，只是地址里的端口号不好记
            server = new ServerSocket();
            server.bind(new InetSocketAddress("0.0.0.0", 0), 8);
            port = server.getLocalPort();
        }
        socket = server;
        running = true;
        final ServerSocket listening = server;
        acceptor = new Thread(() -> acceptLoop(listening), "config-server");
        acceptor.setDaemon(true);
        acceptor.start();
        return port;
    }

    /**
     * 停止监听。
     *
     * 关掉 socket 之后等 accept 线程退出一小会儿：下一次 start() 通常就在
     * 几百毫秒之后（页面重建），端口还没被内核释放的话 bind 会失败、
     * 用户看到的地址就会莫名其妙换一个端口。最多等 200 ms，等不到也继续。
     */
    synchronized void stop() {
        running = false;
        if (socket != null) {
            try { socket.close(); } catch (IOException ignored) { }
            socket = null;
        }
        Thread waiting = acceptor;
        acceptor = null;
        if (waiting != null) {
            try { waiting.join(200); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }

    private void acceptLoop(ServerSocket server) {
        while (running && !server.isClosed()) {
            Socket client;
            try {
                client = server.accept();
            } catch (IOException e) {
                if (!running || server.isClosed()) return;
                continue;
            }
            final Socket connection = client;
            try {
                Thread worker = new Thread(() -> handle(connection), "config-request");
                worker.setDaemon(true);
                worker.start();
            } catch (Throwable e) {
                // 线程起不来（极端内存压力）只影响这一个请求，不能让监听线程死掉
                try { connection.close(); } catch (IOException ignored) { }
            }
        }
    }

    private void handle(Socket client) {
        try {
            client.setSoTimeout(15000);
            InputStream in = new BufferedInputStream(client.getInputStream());
            String requestLine = readLine(in);
            if (requestLine == null) return;
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) return;
            String method = parts[0], target = parts[1];

            int length = 0;
            String headerToken = null;
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon <= 0) continue;
                String name = line.substring(0, colon).trim().toLowerCase();
                String value = line.substring(colon + 1).trim();
                if (name.equals("content-length")) {
                    try { length = Integer.parseInt(value); } catch (NumberFormatException ignored) { }
                } else if (name.equals("x-config-token")) {
                    headerToken = value;
                }
            }
            byte[] body = new byte[0];
            String path = target;
            int cut = path.indexOf('?');
            if (cut >= 0) path = path.substring(0, cut);

            // 上传安装包必须边收边写：几十 MB 读进内存会直接 OOM，
            // 而且 MAX_BODY 那 256 KB 的限制对 APK 也不适用。
            if (path.equals("/api/upload")) {
                upload(client, in, method, length, headerToken);
                return;
            }

            if (length > 0) {
                if (length > MAX_BODY) {
                    respond(client, 413, "text/plain; charset=utf-8", utf8("请求体过大"));
                    return;
                }
                body = readBody(in, length);
            }

            if (path.equals("/") || path.equals("/index.html")) {
                respond(client, 200, "text/html; charset=utf-8", utf8(page()));
            } else if (path.equals("/api/state")) {
                respond(client, 200, "application/json; charset=utf-8", utf8(state()));
            } else if (path.equals("/api/apply") && method.equals("POST")) {
                if (headerToken == null || !headerToken.equals(token)) {
                    respondJson(client, 403, error("页面已过期，请刷新网页再操作"));
                    return;
                }
                JSONObject command;
                try {
                    command = new JSONObject(new String(body, "UTF-8"));
                } catch (Exception e) {
                    respondJson(client, 400, error("请求格式不对"));
                    return;
                }
                String failure = host.apply(command);
                if (failure == null) {
                    host.onChanged();
                    respondJson(client, 200, new JSONObject().put("ok", true).toString());
                } else {
                    respondJson(client, 400, error(failure));
                }
            } else if (path.equals("/type")) {
                respond(client, 200, "text/html; charset=utf-8", utf8(typePage()));
            } else if (path.equals("/api/type") && method.equals("POST")) {
                if (headerToken == null || !headerToken.equals(token)) {
                    respondJson(client, 403, error("页面已过期，请刷新网页再输入"));
                    return;
                }
                String text;
                try {
                    text = new JSONObject(new String(body, "UTF-8")).optString("q", "");
                } catch (Exception e) {
                    text = new String(body, "UTF-8");   // 兼容直接提交纯文本
                }
                text = text.trim();
                if (text.length() == 0) {
                    respondJson(client, 400, error("没有收到要搜索的内容"));
                    return;
                }
                // 手机键盘上能打的东西没有上限，但电视那张搜索框塞不下 200 个字
                if (text.length() > 80) text = text.substring(0, 80);
                host.typed(text);
                respondJson(client, 200, new JSONObject().put("ok", true).toString());
            } else if (path.equals("/favicon.ico")) {
                respond(client, 204, "text/plain", new byte[0]);
            } else {
                respond(client, 404, "text/plain; charset=utf-8", utf8("找不到页面"));
            }
        } catch (Throwable ignored) {
            // 单个连接出错不影响服务，浏览器刷新一下就好。
            // 这里连 Error 一起吞：请求线程上任何未捕获异常都会让整个应用闪退，
            // 而一个坏请求（半截报文、超大头）绝不值得把用户正在看的界面一起带走。
        } finally {
            try { client.close(); } catch (IOException ignored) { }
        }
    }

    /**
     * 接收上传的安装包。
     *
     * 从 socket 直接读到磁盘，中途不攒内存；先写 .part，收满且校验通过才改名，
     * 这样半截文件不会被当成安装包递出去。
     */
    private void upload(Socket client, InputStream in, String method, int length, String headerToken) throws IOException {
        if (!method.equals("POST")) {
            respond(client, 404, "text/plain; charset=utf-8", utf8("找不到页面"));
            return;
        }
        if (headerToken == null || !headerToken.equals(token)) {
            respondJson(client, 403, error("页面已过期，请刷新网页再操作"));
            return;
        }
        if (updateDir == null) {
            respondJson(client, 501, error("这一版还不支持在线上传安装包，请用 U 盘或 adb 安装"));
            return;
        }
        if (length <= 0) {
            respondJson(client, 400, error("没有收到文件内容"));
            return;
        }
        if (length > MAX_PACKAGE) {
            respondJson(client, 413, error("安装包超过 200 MB，请换用别的安装方式"));
            return;
        }
        if (!updateDir.isDirectory() && !updateDir.mkdirs()) {
            respondJson(client, 500, error("电视上无法创建缓存目录"));
            return;
        }

        File part = new File(updateDir, "update.apk.part");
        File saved = new File(updateDir, "update.apk");
        long received = 0;
        byte[] buffer = new byte[64 * 1024];
        OutputStream out = new BufferedOutputStream(new FileOutputStream(part));
        try {
            while (received < length) {
                int want = (int) Math.min(buffer.length, length - received);
                int n = in.read(buffer, 0, want);
                if (n < 0) break;
                out.write(buffer, 0, n);
                received += n;
            }
            out.flush();
        } finally {
            try { out.close(); } catch (IOException ignored) { }
        }

        if (received < length) {
            try { part.delete(); } catch (Throwable ignored) { }
            respondJson(client, 400, error("上传中断，只收到 " + (received / 1048576) + " MB，请重试"));
            return;
        }
        // APK 本质是 ZIP，头两个字节必须是 PK。拦掉误传的图片、视频。
        if (!looksLikeZip(part)) {
            try { part.delete(); } catch (Throwable ignored) { }
            respondJson(client, 400, error("这不是有效的 APK 文件"));
            return;
        }
        if (saved.exists() && !saved.delete()) {
            try { part.delete(); } catch (Throwable ignored) { }
            respondJson(client, 500, error("旧的安装包删不掉，请重启一次应用再试"));
            return;
        }
        if (!part.renameTo(saved)) {
            try { part.delete(); } catch (Throwable ignored) { }
            respondJson(client, 500, error("保存安装包失败，可能是存储空间不足"));
            return;
        }

        String failure = host.installPackage(saved);
        if (failure == null) {
            String ok;
            try {
                ok = new JSONObject().put("ok", true).put("size", received).toString();
            } catch (Exception e) {
                ok = "{\"ok\":true}";
            }
            respondJson(client, 200, ok);
        } else {
            respondJson(client, 400, error(failure));
        }
    }

    private static boolean looksLikeZip(File file) {
        InputStream in = null;
        try {
            in = new FileInputStream(file);
            return in.read() == 'P' && in.read() == 'K';
        } catch (IOException e) {
            return false;
        } finally {
            if (in != null) try { in.close(); } catch (IOException ignored) { }
        }
    }

    private String state() {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            out.put("ip", localIpv4());
            out.put("port", port);
            out.put("data", host.snapshot());
        } catch (Exception ignored) { }
        return out.toString();
    }

    private String page() {
        return HTML.replace("__TOKEN__", token).replace("__ADDRESS__", address());
    }

    /** 手机端输入页：只做一件事 —— 把打好的片名发回电视 */
    private String typePage() {
        return HTML_TYPE.replace("__TOKEN__", token);
    }

    String address() {
        String ip = localIpv4();
        return "http://" + (ip.isEmpty() ? "电视的局域网 IP" : ip) + ":" + port;
    }

    /**
     * 取本机的局域网 IPv4。
     *
     * 优先 192.168 / 10 / 172.16-31 三段私网地址，其次其它公网地址；
     * 169.254 是链路本地地址，给了也没法用，直接排除。取不到返回空串。
     */
    static String localIpv4() {
        List<String> privateOnes = new ArrayList<>();
        List<String> others = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            for (NetworkInterface network : Collections.list(interfaces)) {
                if (!network.isUp() || network.isLoopback()) continue;
                for (InetAddress address : Collections.list(network.getInetAddresses())) {
                    if (!(address instanceof Inet4Address)) continue;
                    if (address.isLoopbackAddress() || address.isLinkLocalAddress()) continue;
                    String ip = address.getHostAddress();
                    if (ip.startsWith("192.168.") || ip.startsWith("10.") || is172Private(ip)) privateOnes.add(ip);
                    else if (!ip.startsWith("169.254.")) others.add(ip);
                }
            }
        } catch (Exception ignored) { }
        if (!privateOnes.isEmpty()) return privateOnes.get(0);
        return others.isEmpty() ? "" : others.get(0);
    }

    private static boolean is172Private(String ip) {
        if (!ip.startsWith("172.")) return false;
        int dot = ip.indexOf('.', 4);
        if (dot < 0) return false;
        try {
            int second = Integer.parseInt(ip.substring(4, dot));
            return second >= 16 && second <= 31;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static String error(String message) {
        try {
            return new JSONObject().put("ok", false).put("error", message).toString();
        } catch (Exception e) {
            return "{\"ok\":false}";
        }
    }

    private void respondJson(Socket client, int code, String body) throws IOException {
        respond(client, code, "application/json; charset=utf-8", utf8(body));
    }

    private static byte[] utf8(String text) {
        try {
            return text.getBytes("UTF-8");
        } catch (Exception e) {
            return new byte[0];
        }
    }

    private static void respond(Socket client, int code, String type, byte[] body) throws IOException {
        StringBuilder head = new StringBuilder();
        head.append("HTTP/1.1 ").append(code).append(' ').append(reason(code)).append("\r\n");
        head.append("Content-Type: ").append(type).append("\r\n");
        head.append("Content-Length: ").append(body.length).append("\r\n");
        head.append("Cache-Control: no-store\r\n");
        head.append("Connection: close\r\n\r\n");
        OutputStream out = client.getOutputStream();
        out.write(utf8(head.toString()));
        if (body.length > 0) out.write(body);
        out.flush();
    }

    private static String reason(int code) {
        if (code == 200) return "OK";
        if (code == 204) return "No Content";
        if (code == 400) return "Bad Request";
        if (code == 403) return "Forbidden";
        if (code == 404) return "Not Found";
        if (code == 413) return "Payload Too Large";
        if (code == 500) return "Internal Server Error";
        if (code == 501) return "Not Implemented";
        return "OK";
    }

    /** 逐字节读到 \n，去掉行尾 \r；超过 8 KB 视为异常请求。 */
    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (buffer.size() > 8192) throw new IOException("请求头过长");
            buffer.write(b);
        }
        if (b == -1 && buffer.size() == 0) return null;
        String line = buffer.toString("UTF-8");
        if (line.endsWith("\r")) line = line.substring(0, line.length() - 1);
        return line;
    }

    private static byte[] readBody(InputStream in, int length) throws IOException {
        byte[] data = new byte[length];
        int read = 0;
        while (read < length) {
            int n = in.read(data, read, length - read);
            if (n < 0) break;
            read += n;
        }
        if (read == length) return data;
        byte[] shorter = new byte[read];
        System.arraycopy(data, 0, shorter, 0, read);
        return shorter;
    }

    // 页面本身写成常量，不放进 assets：少一个打包环节，也不会因为资源没加进去而白屏
    private static final String HTML =
            "<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">"
            + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
            + "<title>静观 TV · 配置</title><style>"
            + ":root{color-scheme:light}"
            + "*{box-sizing:border-box}"
            + "body{margin:0;padding:18px;background:#f2f0ea;color:#22252b;"
            + "font:15px/1.5 -apple-system,'Segoe UI','PingFang SC','Microsoft YaHei',sans-serif}"
            + "header{max-width:880px;margin:0 auto 16px}"
            + "h1{font-size:20px;margin:0 0 6px}"
            + "h2{font-size:16px;margin:0 0 12px}"
            + ".sub{margin:0;color:#6e7480;font-size:13px}"
            + ".sub b{color:#3f7d77}"
            + "main{max-width:880px;margin:0 auto;display:grid;gap:16px}"
            + ".card{background:#fff;border-radius:12px;padding:16px;box-shadow:0 1px 2px rgba(0,0,0,.06)}"
            + ".form{display:grid;gap:8px;margin-bottom:14px}"
            + "input,select{width:100%;padding:10px 12px;border:1px solid #e0dbd0;border-radius:10px;"
            + "font:inherit;background:#fff;color:#22252b}"
            + "input:focus,select:focus{outline:2px solid #b7dcd6;border-color:#3f7d77}"
            + ".row{display:flex;gap:8px;flex-wrap:wrap}"
            + "button{font:inherit;border:0;border-radius:10px;padding:9px 14px;cursor:pointer;background:#eee9df;color:#22252b}"
            + "button.primary{background:#3f7d77;color:#fff}"
            + "button.danger{background:#f7e6e5;color:#c0524f}"
            + ".item{border-top:1px solid #efece3;padding:12px 0;display:grid;gap:6px}"
            + ".item:first-child{border-top:0}"
            + ".title{display:flex;gap:8px;align-items:center;flex-wrap:wrap}"
            + ".name{font-weight:600}"
            + ".tag{font-size:12px;padding:1px 8px;border-radius:999px;background:#e2f0ed;color:#2d5e5a}"
            + ".tag.off{background:#f1eee6;color:#8b8f97}"
            + ".tag.live{background:#eae6f7;color:#4b3f8f}"
            + ".url{font-size:12px;color:#6e7480;word-break:break-all}"
            + ".note{font-size:12px;color:#6e7480}"
            + ".note.bad{color:#c0524f}"
            + ".empty{color:#8b8f97;font-size:13px;padding:6px 0}"
            + ".bar{height:6px;border-radius:999px;background:#eee9df;overflow:hidden;margin-top:10px}"
            + ".bar>div{height:100%;width:0;background:#3f7d77;transition:width .2s}"
            + "input[type=file]{padding:8px;background:#fbfaf6}"
            + "footer{max-width:880px;margin:18px auto 0;color:#8b8f97;font-size:12px}"
            + "</style></head><body>"
            + "<header><h1>静观 TV 配置</h1><p class=\"sub\">电视和这台设备要在同一个局域网。<br>"
            + "在浏览器打开 <b>__ADDRESS__</b> 就是本页；离开电视上的配置页，这个服务会自动关闭。</p></header>"
            + "<main>"
            + "<section class=\"card\"><h2>片源 <span class=\"note\" id=\"count\"></span></h2>"
            + "<div class=\"form\">"
            + "<input id=\"fName\" placeholder=\"名称，可留空\" autocomplete=\"off\">"
            + "<select id=\"fType\"><option value=\"vod\">点播 Apple CMS</option><option value=\"live\">直播 M3U</option></select>"
            + "<input id=\"fUrl\" placeholder=\"https://…（CMS 接口或 M3U 地址）\" inputmode=\"url\" autocomplete=\"off\">"
            + "<div class=\"row\"><button class=\"primary\" id=\"save\" onclick=\"saveSource()\">添加片源</button>"
            + "<button id=\"cancel\" onclick=\"cancelEdit()\" hidden>取消修改</button></div>"
            + "</div><div id=\"sources\"></div></section>"
            + "<section class=\"card\"><h2>在线订阅</h2>"
            + "<div class=\"form\"><input id=\"sUrl\" placeholder=\"https://…/sources.json\" inputmode=\"url\" autocomplete=\"off\">"
            + "<div class=\"row\"><button class=\"primary\" onclick=\"addSub()\">添加订阅</button></div></div>"
            + "<div id=\"subs\"></div></section>"
            + "<section class=\"card\"><h2>安装包更新</h2>"
            + "<p class=\"note\">选一个 APK 传上去，电视会自己弹出安装界面；系统的确认框按一下遥控器的「安装」就行。</p>"
            + "<div class=\"form\"><input type=\"file\" id=\"apk\" accept=\".apk,application/vnd.android.package-archive\"></div>"
            + "<div class=\"row\"><button class=\"primary\" onclick=\"uploadApk()\">上传并安装</button></div>"
            + "<div class=\"note\" id=\"upNote\">还没选择文件</div>"
            + "<div class=\"bar\"><div id=\"upFill\"></div></div></section>"
            + "</main><footer>改动即时写入电视端，原界面里的配置照旧可用。</footer>"
            + "<script>"
            + "var TOKEN=\"__TOKEN__\",editing=null;"
            + "function esc(s){return String(s==null?'':s).replace(/[&<>\"']/g,function(c){return {'&':'&amp;','<':'&lt;','>':'&gt;','\"':'&quot;',\"'\":'&#39;'}[c];});}"
            + "function keyOf(type,url){return type+':'+String(url).replace(/\\/+$/,'');}"
            + "function when(ts){if(!ts)return '尚未同步';var m=Math.floor((Date.now()-ts)/60000);if(m<1)return '刚刚';"
            + "if(m<60)return m+' 分钟前';var h=Math.floor(m/60);if(h<24)return h+' 小时前';return Math.floor(h/24)+' 天前';}"
            + "function apply(cmd){return fetch('/api/apply',{method:'POST',headers:{'Content-Type':'application/json','X-Config-Token':TOKEN},"
            + "body:JSON.stringify(cmd)}).then(function(r){return r.json().catch(function(){return {ok:false,error:'服务返回异常'};});})"
            + ".then(function(j){if(!j.ok){alert(j.error||'操作失败');return false;}lastSig='';return load().then(function(){return true;});});}"
            + "var lastSig='';"
            + "function load(){return fetch('/api/state',{cache:'no-store'}).then(function(r){return r.json();}).then(function(d){"
            + "var data=d.data||{};var sig=JSON.stringify(data);"
            + "if(sig===lastSig)return;lastSig=sig;render(data);})"
            + ".catch(function(){document.getElementById('sources').innerHTML='<div class=\"empty\">读取失败，刷新页面重试</div>';});}"
            + "function render(data){window.__data=data;var list=data.sources||[];document.getElementById('count').textContent='共 '+list.length+' 个';"
            + "var box=document.getElementById('sources');"
            + "if(!list.length){box.innerHTML='<div class=\"empty\">还没有片源，用上面的表单添加一个</div>';}"
            + "else{box.innerHTML=list.map(function(s,i){var on=s.enabled!==false;var type=(s.type==='live')?'live':'vod';"
            + "return '<div class=\"item\"><div class=\"title\"><span class=\"name\">'+esc(s.name||'未命名')+'</span>'"
            + "+'<span class=\"tag '+(type==='live'?'live':'')+'\">'+(type==='live'?'直播':'点播')+'</span>'"
            + "+'<span class=\"tag '+(on?'':'off')+'\">'+(on?'已启用':'已停用')+'</span></div>'"
            + "+'<div class=\"url\">'+esc(s.url)+'</div>'"
            + "+'<div class=\"row\">'"
            + "+'<button data-act=\"toggle\" data-i=\"'+i+'\">'+(on?'停用':'启用')+'</button>'"
            + "+'<button data-act=\"edit\" data-i=\"'+i+'\">编辑</button>'"
            + "+'<button class=\"danger\" data-act=\"del\" data-i=\"'+i+'\">删除</button>'"
            + "+'</div></div>';}).join('');}"
            + "var subs=data.subs||[];var sbox=document.getElementById('subs');"
            + "if(!subs.length){sbox.innerHTML='<div class=\"empty\">还没有订阅。填一个 JSON 清单地址，改源就不用重装应用了</div>';}"
            + "else{sbox.innerHTML=subs.map(function(s){"
            + "var bad=s.error?' <span class=\"note bad\">'+esc(s.error)+'</span>':'';"
            + "return '<div class=\"item\"><div class=\"url\">'+esc(s.url)+'</div>'"
            + "+'<div class=\"note\">'+when(s.updatedAt)+' · '+(s.count||0)+' 个源'+bad+'</div>'"
            + "+'<div class=\"row\"><button data-act=\"sync\" data-url=\"'+esc(s.url)+'\">立即同步</button>'"
            + "+'<button class=\"danger\" data-act=\"subdel\" data-url=\"'+esc(s.url)+'\">删除</button></div></div>';}).join('');}}"
            + "function saveSource(){var name=document.getElementById('fName').value.trim();"
            + "var type=document.getElementById('fType').value;var url=document.getElementById('fUrl').value.trim();"
            + "if(!url){alert('请填写地址');return;}"
            + "var cmd=editing?{op:'source.update',key:editing,name:name,type:type,url:url}"
            + ":{op:'source.add',name:name,type:type,url:url,enabled:true};"
            + "apply(cmd).then(function(ok){if(ok)cancelEdit();});}"
            + "function editSource(i){var s=(window.__data.sources||[])[i];if(!s)return;"
            + "editing=keyOf(s.type,s.url);document.getElementById('fName').value=s.name||'';"
            + "document.getElementById('fType').value=(s.type==='live')?'live':'vod';"
            + "document.getElementById('fUrl').value=s.url||'';"
            + "document.getElementById('save').textContent='保存修改';"
            + "document.getElementById('cancel').hidden=false;window.scrollTo({top:0,behavior:'smooth'});}"
            + "function cancelEdit(){editing=null;document.getElementById('save').textContent='添加片源';"
            + "document.getElementById('cancel').hidden=true;document.getElementById('fName').value='';"
            + "document.getElementById('fUrl').value='';}"
            + "function toggleSource(i){var s=(window.__data.sources||[])[i];if(!s)return;"
            + "apply({op:'source.toggle',key:keyOf(s.type,s.url),enabled:!(s.enabled!==false)});}"
            + "function removeSource(i){var s=(window.__data.sources||[])[i];if(!s)return;"
            + "if(!confirm('删除『'+(s.name||s.url)+'』？'))return;"
            + "apply({op:'source.remove',key:keyOf(s.type,s.url)});}"
            + "function addSub(){var url=document.getElementById('sUrl').value.trim();if(!url){alert('请填写清单地址');return;}"
            + "apply({op:'sub.add',url:url}).then(function(ok){if(ok)document.getElementById('sUrl').value='';});}"
            + "function syncSub(url){apply({op:'sub.sync',url:url}).then(function(ok){if(ok)setTimeout(load,2000);});}"
            + "function removeSub(url){if(!confirm('删除这个订阅？它带进来的源会一起移除，你手动加的源不受影响。'))return;"
            + "apply({op:'sub.remove',url:url});}"
            // ---- 安装包上传：直接用 XHR 把文件当请求体发，边传边显示进度 ----
            + "function mb(n){return (n/1048576).toFixed(1);}"
            + "function uploadApk(){var input=document.getElementById('apk');"
            + "var file=input.files&&input.files[0];"
            + "if(!file){alert('先选择一个 APK 文件');return;}"
            + "var note=document.getElementById('upNote'),fill=document.getElementById('upFill');"
            + "var xhr=new XMLHttpRequest();xhr.open('POST','/api/upload');"
            + "xhr.setRequestHeader('X-Config-Token',TOKEN);"
            + "xhr.setRequestHeader('Content-Type','application/octet-stream');"
            + "xhr.upload.onprogress=function(e){if(!e.lengthComputable)return;"
            + "var p=Math.floor(e.loaded*100/e.total);fill.style.width=p+'%';"
            + "note.textContent='正在上传 '+mb(e.loaded)+' / '+mb(e.total)+' MB（'+p+'%）';};"
            + "xhr.onload=function(){var j={};try{j=JSON.parse(xhr.responseText);}catch(err){}"
            + "if(j.ok){fill.style.width='100%';note.textContent='已上传 '+mb(file.size)+' MB，电视上正在打开安装界面';}"
            + "else{fill.style.width='0';note.textContent='失败：'+(j.error||('HTTP '+xhr.status));}};"
            + "xhr.onerror=function(){fill.style.width='0';"
            + "note.textContent='上传中断：确认这台设备与电视在同一个 Wi-Fi，且电视没有离开配置页';};"
            + "fill.style.width='0';note.textContent='准备上传 '+mb(file.size)+' MB…';xhr.send(file);}"
            // 列表每次重建都会换掉 DOM 节点，用事件委托挂在容器上，按钮才不会点空
            + "function pick(event){var node=event.target;while(node&&node.tagName!=='BUTTON'){node=node.parentNode;}return node;}"
            + "document.getElementById('sources').addEventListener('click',function(e){"
            + "var b=pick(e);if(!b||!b.getAttribute('data-act'))return;"
            + "var i=parseInt(b.getAttribute('data-i'),10),act=b.getAttribute('data-act');"
            + "if(act==='toggle')toggleSource(i);else if(act==='edit')editSource(i);else if(act==='del')removeSource(i);});"
            + "document.getElementById('subs').addEventListener('click',function(e){"
            + "var b=pick(e);if(!b||!b.getAttribute('data-act'))return;var url=b.getAttribute('data-url');"
            + "if(b.getAttribute('data-act')==='sync')syncSub(url);else removeSub(url);});"
            + "load();setInterval(load,15000);"
            + "</script></body></html>";

    /**
     * 手机输入页：电视的搜索框一聚焦，就在输入框下面挂出这个页面的二维码。
     *
     * 只做一件事 —— 把手机上打好的词发回电视。不展示搜索结果、不跳转，
     * 链路越短越不容易出错；提交成功就清空输入框并把词记进「最近」，方便接着换下一个。
     */
    private static final String HTML_TYPE =
            "<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">"
            + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1,viewport-fit=cover\">"
            + "<title>输入片名 · 静观 TV</title><style>"
            + ":root{color-scheme:light}*{box-sizing:border-box}"
            + "body{margin:0;padding:22px;background:#f2f0ea;color:#22252b;"
            + "font:16px/1.55 -apple-system,'Segoe UI','PingFang SC','Microsoft YaHei',sans-serif}"
            + "h1{font-size:19px;margin:0 0 6px}"
            + "p{margin:0 0 18px;color:#6e7480;font-size:13px}"
            + "form{display:grid;gap:12px}"
            + "input{width:100%;padding:14px;border:1px solid #e0dbd0;border-radius:12px;font:inherit;background:#fff;color:#22252b}"
            + "input:focus{outline:2px solid #b7dcd6;border-color:#3f7d77}"
            + "button{font:inherit;border:0;border-radius:12px;padding:15px;background:#3f7d77;color:#fff;font-weight:600}"
            + "button:disabled{opacity:.55}"
            + ".status{min-height:22px;font-size:13px;color:#3f7d77;padding-top:4px}"
            + ".status.bad{color:#c0524f}"
            + ".recent{display:flex;flex-wrap:wrap;gap:8px;margin-top:18px}"
            + ".recent button{background:#fff;color:#2d5e5a;border:1px solid #e0dbd0;padding:9px 12px;font-weight:400;font-size:14px}"
            + "</style></head><body>"
            + "<h1>在手机上输入</h1>"
            + "<p>电视上正等着你输入片名，点下面的按钮，电视会立刻开始搜索。可以连续提交，换一个词就再打一次。</p>"
            + "<form id=\"f\" autocomplete=\"off\">"
            + "<input id=\"q\" placeholder=\"电影、剧集或频道名\" autofocus enterkeyhint=\"search\">"
            + "<button type=\"submit\" id=\"go\">在电视上搜索</button>"
            + "</form><div class=\"status\" id=\"s\"></div><div class=\"recent\" id=\"r\"></div>"
            + "<script>"
            + "var TOKEN=\"__TOKEN__\";"
            + "var input=document.getElementById('q'),status=document.getElementById('s'),go=document.getElementById('go');"
            + "var recent=[];"
            + "function render(){var box=document.getElementById('r');box.innerHTML='';"
            + "recent.slice(0,8).forEach(function(word){var b=document.createElement('button');b.type='button';b.textContent=word;"
            + "b.onclick=function(){input.value=word;send();};box.appendChild(b);});}"
            + "function send(){var q=(input.value||'').trim();if(!q){input.focus();return;}"
            + "go.disabled=true;status.className='status';status.textContent='发送中…';"
            + "fetch('/api/type',{method:'POST',headers:{'Content-Type':'application/json','X-Config-Token':TOKEN},body:JSON.stringify({q:q})})"
            + ".then(function(r){return r.json().then(function(j){return {ok:r.ok,body:j};});})"
            + ".then(function(res){go.disabled=false;"
            + "if(!res.ok){status.className='status bad';status.textContent=(res.body&&res.body.error)||'发送失败';return;}"
            + "status.textContent='已发送：'+q;"
            + "recent=[q].concat(recent.filter(function(x){return x!==q;}));render();"
            + "input.value='';input.focus();})"
            + ".catch(function(){go.disabled=false;status.className='status bad';status.textContent='连不上电视，确认手机和电视在同一个 Wi-Fi';});}"
            + "document.getElementById('f').addEventListener('submit',function(e){e.preventDefault();send();});"
            + "</script></body></html>";
}