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
 * 所以「我的」页右上角常挂一张二维码，手机或电脑用浏览器打开
 * http://电视IP:8899 就能改全部配置；离开「我的」页立刻关闭监听，平时不占端口。
 * 网页和电视上同一套层级：一级列表进去是二级页，需要表单的地方弹窗。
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
        /**
         * 网页上「下载配置文件」要写进文件的 JSON 文本。
         *
         * 同样是 default：只测 HTTP 协议的测试替身不必关心导出格式。
         */
        default String exportJson() { return "{}"; }
        /** 网页上传的配置文件原文；返回 null 表示已写入，否则是给用户看的错误文案。 */
        default String importJson(String text) { return "这一版还不支持导入配置"; }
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
            } else if (path.equals("/api/export")) {
                // 浏览器里点「下载配置文件」：口令走查询串 —— 下载链接没法带自定义头
                String given = param(target, "t");
                if (given == null || !given.equals(token)) {
                    respondJson(client, 403, error("页面已过期，请刷新网页再导出"));
                    return;
                }
                respond(client, 200, "application/json; charset=utf-8", utf8(host.exportJson()));
            } else if (path.equals("/api/import") && method.equals("POST")) {
                if (headerToken == null || !headerToken.equals(token)) {
                    respondJson(client, 403, error("页面已过期，请刷新网页再导入"));
                    return;
                }
                String failure = host.importJson(new String(body, "UTF-8"));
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

    /** 取查询串里的一个参数；没有就返回 null */
    private static String param(String target, String name) {
        int at = target.indexOf('?');
        if (at < 0) return null;
        for (String pair : target.substring(at + 1).split("&")) {
            int eq = pair.indexOf('=');
            String key = eq < 0 ? pair : pair.substring(0, eq);
            if (key.equals(name)) {
                if (eq < 0) return "";
                try {
                    return java.net.URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                } catch (Exception e) {
                    return pair.substring(eq + 1);
                }
            }
        }
        return null;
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
            "<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">\n"
            + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1,viewport-fit=cover\">\n"
            + "<title>静观 TV · 配置</title><style>\n"
            + ":root{--bg:#f2f0ea;--surface:#fff;--chip:#eeeae2;--line:#e0dbd0;--text:#22252b;--muted:#6e7480;--faint:#9aa0a6;--accent:#3f7d77;--deep:#2d5e5a;--soft:#e2f0ed}\n"
            + "*{box-sizing:border-box;-webkit-tap-highlight-color:transparent}\n"
            + "body{margin:0;background:var(--bg);color:var(--text);font:16px/1.6 -apple-system,\"PingFang SC\",\"Microsoft YaHei\",sans-serif}\n"
            + "header{position:sticky;top:0;z-index:5;background:var(--bg);border-bottom:1px solid var(--line);padding:14px 18px 12px}\n"
            + ".bar{display:flex;align-items:center;gap:12px;max-width:760px;margin:0 auto}\n"
            + "h1{margin:0;font-size:21px;font-weight:700}\n"
            + ".sub{margin:2px 0 0;font-size:13px;color:var(--muted)}\n"
            + "#back{border:1px solid var(--line);background:var(--surface);color:var(--text);border-radius:10px;width:40px;height:40px;font-size:18px;cursor:pointer;flex:none}\n"
            + "main{max-width:760px;margin:0 auto;padding:14px 18px 40px}\n"
            + ".card{background:var(--surface);border:1px solid var(--line);border-radius:14px;padding:14px 16px;margin-bottom:12px}\n"
            + ".note{font-size:13px;color:var(--muted);margin:8px 0 0}\n"
            + ".hint{font-size:13px;color:var(--faint);margin:6px 0}\n"
            + "input,select{width:100%;font:inherit;color:var(--text);background:var(--bg);border:1px solid var(--line);border-radius:10px;padding:11px 12px}\n"
            + "input:focus,select:focus{outline:none;border-color:var(--accent);background:#fff}\n"
            + "button{font:inherit;cursor:pointer;border:1px solid var(--line);background:var(--surface);color:var(--text);border-radius:10px;padding:9px 14px}\n"
            + "button.primary{background:var(--accent);border-color:var(--accent);color:#fff;font-weight:600}\n"
            + "button.danger{color:#a4392f}\n"
            + "button:disabled{opacity:.5}\n"
            + ".tools{display:flex;gap:10px;flex-wrap:wrap;margin-bottom:12px}\n"
            + ".menu{display:block;text-decoration:none;color:var(--text);background:var(--surface);border:1px solid var(--line);border-radius:14px;padding:14px 16px;margin-bottom:10px}\n"
            + ".menu-t{font-weight:600}\n"
            + ".menu-s{font-size:13px;color:var(--muted);margin-top:2px}\n"
            + ".item{padding:12px 0;border-top:1px solid var(--line)}\n"
            + ".item:first-child{border-top:0}\n"
            + ".item .t{display:flex;gap:8px;align-items:center;flex-wrap:wrap}\n"
            + ".name{font-weight:600;word-break:break-all}\n"
            + ".tag{font-size:12px;padding:1px 8px;border-radius:999px;background:var(--chip);color:var(--muted);white-space:nowrap}\n"
            + ".tag.on{background:var(--soft);color:var(--deep)}\n"
            + ".tag.off{background:#f1e6e2;color:#a4392f}\n"
            + ".url{font-size:12px;color:var(--faint);word-break:break-all;margin-top:4px}\n"
            + ".row{display:flex;gap:8px;flex-wrap:wrap;margin-top:10px}\n"
            + ".searchbar{display:flex;gap:10px}\n"
            + ".searchbar input{flex:1}\n"
            + ".mask{position:fixed;inset:0;background:rgba(24,26,30,.45);display:flex;align-items:center;justify-content:center;padding:18px;z-index:20}\n"
            + ".mask[hidden]{display:none}\n"
            + ".dialog{background:var(--surface);border-radius:16px;padding:18px;width:100%;max-width:480px;max-height:86vh;overflow:auto}\n"
            + ".dialog h2{margin:0 0 14px;font-size:18px}\n"
            + ".f{display:block;margin-bottom:12px;font-size:13px;color:var(--muted)}\n"
            + ".f input,.f select{margin-top:6px;font-size:16px;color:var(--text)}\n"
            + ".dactions{display:flex;justify-content:flex-end;gap:10px;margin-top:16px;flex-wrap:wrap}\n"
            + ".chips{display:flex;gap:8px;flex-wrap:wrap;margin-top:6px}\n"
            + ".chip{font-size:13px;padding:6px 10px;border-radius:999px;border:1px solid var(--line);background:var(--bg)}\n"
            + ".chip.on{background:var(--soft);border-color:var(--accent);color:var(--deep);font-weight:600}\n"
            + ".pick{display:flex;gap:10px;align-items:flex-start;padding:12px;border:1px solid var(--line);border-radius:12px;margin-bottom:10px;cursor:pointer}\n"
            + ".pick.on{border-color:var(--accent);background:var(--soft)}\n"
            + ".pick b{display:block}\n"
            + ".pick small{color:var(--muted);font-size:13px}\n"
            + "#toast{position:fixed;left:50%;bottom:26px;transform:translateX(-50%);background:rgba(34,37,43,.92);color:#fff;padding:9px 16px;border-radius:10px;font-size:14px;opacity:0;transition:opacity .2s;pointer-events:none;z-index:30}\n"
            + "#toast.on{opacity:1}\n"
            + "progress{width:100%;height:8px;margin-top:12px}\n"
            + "footer{max-width:760px;margin:0 auto;padding:0 18px 30px;font-size:12px;color:var(--faint)}\n"
            + "</style></head><body>\n"
            + "<header><div class=\"bar\"><button id=\"back\" hidden>&#8592;</button><div style=\"min-width:0\"><h1 id=\"title\">配置</h1><p class=\"sub\" id=\"subtitle\"></p></div></div></header>\n"
            + "<main id=\"main\"></main><footer id=\"foot\"></footer>\n"
            + "<div class=\"mask\" id=\"mask\" hidden><div class=\"dialog\" id=\"dialog\"></div></div>\n"
            + "<div id=\"toast\"></div>\n"
            + "<script>\n"
            + "var TOKEN=\"__TOKEN__\",ADDRESS=\"__ADDRESS__\",D={},lastSig=\"\";\n"
            + "function $(id){return document.getElementById(id);}\n"
            + "function esc(s){return String(s==null?\"\":s).replace(/[&<>\"']/g,function(c){return{\"&\":\"&amp;\",\"<\":\"&lt;\",\">\":\"&gt;\",'\"':\"&quot;\",\"'\":\"&#39;\"}[c];});}\n"
            + "function toast(t){var el=$(\"toast\");el.textContent=t;el.className=\"on\";clearTimeout(el._t);el._t=setTimeout(function(){el.className=\"\";},1900);}\n"
            + "function keyOf(type,url){return (type===\"live\"?\"live\":\"vod\")+\":\"+String(url||\"\").replace(/\\/+$/,\"\");}\n"
            + "function hoursLabel(n){n=+n||0;return n<=0?\"仅手动更新\":\"每 \"+n+\" 小时\";}\n"
            + "function when(ts){if(!ts)return\"还没有更新过\";var d=new Date(ts),p=function(x){return(x<10?\"0\":\"\")+x;};return d.getFullYear()+\"-\"+p(d.getMonth()+1)+\"-\"+p(d.getDate())+\" \"+p(d.getHours())+\":\"+p(d.getMinutes());}\n"
            + "function apply(cmd){\n"
            + "  return fetch(\"/api/apply\",{method:\"POST\",headers:{\"Content-Type\":\"application/json\",\"X-Config-Token\":TOKEN},body:JSON.stringify(cmd)})\n"
            + "   .then(function(r){return r.json().catch(function(){return{ok:false,error:\"服务返回异常（HTTP \"+r.status+\"）\"};});})\n"
            + "   .then(function(j){if(!j.ok){toast(j.error||\"操作失败\");return false;}lastSig=\"\";return load();})\n"
            + "   .catch(function(){toast(\"网络中断，重试一次\");return false;});\n"
            + "}\n"
            + "function load(){\n"
            + "  return fetch(\"/api/state\",{cache:\"no-store\"}).then(function(r){return r.json();}).then(function(j){\n"
            + "    var data=(j&&j.data)||{},sig=JSON.stringify(data);\n"
            + "    D=data;if(sig!==lastSig){lastSig=sig;render();}return true;\n"
            + "  }).catch(function(){toast(\"读取失败，请刷新页面\");return false;});\n"
            + "}\n"
            + "function go(h){if(location.hash===h)render();else location.hash=h;}\n"
            + "window.addEventListener(\"hashchange\",function(){render();window.scrollTo(0,0);});\n"
            + "function head(title,sub,back){\n"
            + "  $(\"title\").textContent=title;$(\"subtitle\").textContent=sub||\"\";\n"
            + "  $(\"back\").hidden=!back;$(\"back\").onclick=function(){go(\"#/\");};\n"
            + "}\n"
            + "function menu(title,sub,hash){return '<a class=\"menu\" href=\"'+hash+'\"><div class=\"menu-t\">'+esc(title)+'</div><div class=\"menu-s\">'+esc(sub)+'</div></a>';}\n"
            + "function render(){\n"
            + "  var path=(location.hash||\"#/\").replace(/^#\\/?/,\"\").split(\"/\")[0];\n"
            + "  if(path===\"sources\")return viewSources();\n"
            + "  if(path===\"subs\")return viewSubs();\n"
            + "  if(path===\"cats\")return viewCats();\n"
            + "  if(path===\"discover\")return viewDiscover();\n"
            + "  if(path===\"transfer\")return viewTransfer();\n"
            + "  if(path===\"update\")return viewUpdate();\n"
            + "  if(path===\"privacy\")return viewPrivacy();\n"
            + "  if(path===\"about\")return viewAbout();\n"
            + "  return viewHome();\n"
            + "}\n"
            + "function viewHome(){\n"
            + "  head(\"静观 TV\",\"配置在手机上改，电视上不用按遥控器\",false);\n"
            + "  var sources=D.sources||[],subs=D.subs||[],cats=D.cats||[],on=0;\n"
            + "  for(var i=0;i<sources.length;i++)if(sources[i].enabled!==false)on++;\n"
            + "  var names=cats.map(function(c){return c.name;}).join(\"、\");\n"
            + "  var html='<div class=\"card\"><div class=\"searchbar\"><input id=\"q\" placeholder=\"输入片名，直接在电视上搜索\" autocomplete=\"off\" enterkeyhint=\"search\"><button class=\"primary\" id=\"qbtn\">搜索</button></div><p class=\"note\">敲进去的词会直接填进电视上的搜索框并开始搜索。</p></div>';\n"
            + "  html+=menu(\"源管理\",sources.length+\" 个片源（启用 \"+on+\"）· 添加、启停、编辑、删除\",\"#/sources\");\n"
            + "  html+=menu(\"订阅管理\",subs.length+\" 个订阅 · 自动更新：\"+hoursLabel(D.subHours),\"#/subs\");\n"
            + "  html+=menu(\"首页片单来源\",(D.discover===\"cms\"?\"只使用已启用的片源\":\"豆瓣热门，失败时用已启用的片源\"),\"#/discover\");\n"
            + "  html+=menu(\"首页推荐栏目\",(cats.length+\" 个栏目：\"+names).slice(0,64),\"#/cats\");\n"
            + "  html+=menu(\"配置导入 / 导出\",\"备份片源、订阅与偏好（不含收藏和观看记录）\",\"#/transfer\");\n"
            + "  html+=menu(\"安装包更新\",\"从手机上传 APK，电视上立即弹出安装\",\"#/update\");\n"
            + "  html+=menu(\"隐私与许可\",\"本地数据、权限说明与开源信息\",\"#/privacy\");\n"
            + "  html+=menu(\"关于 静观 TV\",\"版本 \"+(D.version||\"\")+\" · 本机配置页\",\"#/about\");\n"
            + "  $(\"main\").innerHTML=html;\n"
            + "  $(\"qbtn\").onclick=sendSearch;\n"
            + "  $(\"q\").onkeydown=function(e){if(e.key===\"Enter\")sendSearch();};\n"
            + "}\n"
            + "function sendSearch(){\n"
            + "  var v=($(\"q\").value||\"\").trim();\n"
            + "  if(!v){toast(\"先输入片名\");return;}\n"
            + "  fetch(\"/api/type\",{method:\"POST\",headers:{\"Content-Type\":\"application/json\",\"X-Config-Token\":TOKEN},body:JSON.stringify({q:v})})\n"
            + "   .then(function(r){return r.json();})\n"
            + "   .then(function(j){toast(j&&j.ok?\"已发给电视：正在搜索「\"+v+\"」\":\"发送失败\");})\n"
            + "   .catch(function(){toast(\"网络中断\");});\n"
            + "}\n"
            + "function viewSources(){\n"
            + "  var list=D.sources||[];\n"
            + "  head(\"我的片源 · \"+list.length,\"停用的源不参与搜索、推荐和直播列表\",true);\n"
            + "  var html='<div class=\"tools\"><button class=\"primary\" id=\"addSrc\">添加源</button><button id=\"impExp\">导入 / 导出</button></div><div class=\"card\" id=\"srcList\">';\n"
            + "  if(!list.length)html+='<p class=\"hint\">还没有片源。点上面的「添加源」手动加一个。</p>';\n"
            + "  list.forEach(function(s,i){\n"
            + "    var live=s.type===\"live\",enabled=s.enabled!==false;\n"
            + "    html+='<div class=\"item\"><div class=\"t\"><span class=\"name\">'+esc(s.name||\"(未命名)\")+'</span>'\n"
            + "     +'<span class=\"tag\">'+(live?\"直播\":\"点播\")+'</span>'\n"
            + "     +'<span class=\"tag '+(enabled?\"on\":\"off\")+'\">'+(enabled?\"已启用\":\"已停用\")+'</span>'\n"
            + "     +(s.official?'<span class=\"tag\">官方</span>':\"\")+(s.sub?'<span class=\"tag\">订阅</span>':\"\")+'</div>'\n"
            + "     +'<div class=\"url\">'+esc(s.url)+'</div>'\n"
            + "     +'<div class=\"row\"><button data-act=\"toggle\" data-i=\"'+i+'\">'+(enabled?\"停用\":\"启用\")+'</button>'\n"
            + "     +'<button data-act=\"edit\" data-i=\"'+i+'\">编辑</button>'\n"
            + "     +'<button class=\"danger\" data-act=\"del\" data-i=\"'+i+'\">删除</button></div></div>';\n"
            + "  });\n"
            + "  html+='</div>';\n"
            + "  $(\"main\").innerHTML=html;\n"
            + "  $(\"addSrc\").onclick=function(){openSource(-1);};\n"
            + "  $(\"impExp\").onclick=function(){go(\"#/transfer\");};\n"
            + "  $(\"srcList\").onclick=function(e){\n"
            + "    var b=e.target.closest(\"button[data-act]\");if(!b)return;\n"
            + "    var i=+b.getAttribute(\"data-i\"),s=list[i];if(!s)return;\n"
            + "    var act=b.getAttribute(\"data-act\");\n"
            + "    if(act===\"toggle\")apply({op:\"source.toggle\",key:keyOf(s.type,s.url)});\n"
            + "    else if(act===\"edit\")openSource(i);\n"
            + "    else if(act===\"del\"&&confirm(\"删除「\"+(s.name||s.url)+\"」？\"))apply({op:\"source.remove\",key:keyOf(s.type,s.url)});\n"
            + "  };\n"
            + "}\n"
            + "function openSource(i){\n"
            + "  var s=i>=0?(D.sources||[])[i]:null;\n"
            + "  var body='<label class=\"f\">名称<input id=\"sName\" autocomplete=\"off\" placeholder=\"可留空，默认「自定义源」\" value=\"'+esc(s?s.name:\"\")+'\"></label>'\n"
            + "   +'<label class=\"f\">类型<select id=\"sType\"><option value=\"vod\">点播（Apple CMS 接口）</option><option value=\"live\">直播（M3U 频道）</option></select></label>'\n"
            + "   +'<label class=\"f\">地址<input id=\"sUrl\" inputmode=\"url\" autocomplete=\"off\" placeholder=\"https://…\" value=\"'+esc(s?s.url:\"\")+'\"></label>';\n"
            + "  dialog(i>=0?\"编辑源\":\"添加源\",body,[{label:\"取消\",fn:closeDialog},{label:i>=0?\"保存修改\":\"添加\",cls:\"primary\",fn:function(){saveSource(i);}}]);\n"
            + "  if(s)$(\"sType\").value=s.type===\"live\"?\"live\":\"vod\";\n"
            + "  $(\"sName\").focus();\n"
            + "}\n"
            + "function saveSource(i){\n"
            + "  var name=($(\"sName\").value||\"\").trim(),type=$(\"sType\").value,url=($(\"sUrl\").value||\"\").trim();\n"
            + "  if(!url){toast(\"请填写地址\");return;}\n"
            + "  var s=i>=0?(D.sources||[])[i]:null;\n"
            + "  var cmd=i>=0?{op:\"source.update\",key:keyOf(s.type,s.url),name:name,type:type,url:url}:{op:\"source.add\",name:name,type:type,url:url,enabled:true};\n"
            + "  apply(cmd).then(function(ok){if(ok)closeDialog();});\n"
            + "}\n"
            + "function viewSubs(){\n"
            + "  var list=D.subs||[];\n"
            + "  head(\"在线订阅 · \"+list.length,\"清单里的源会合并进片源，可按周期自动更新\",true);\n"
            + "  var html='<div class=\"tools\"><button class=\"primary\" id=\"addSub\">添加订阅</button><button id=\"hours\">自动更新：'+esc(hoursLabel(D.subHours))+'</button></div><div class=\"card\" id=\"subList\">';\n"
            + "  if(!list.length)html+='<p class=\"hint\">还没有订阅。填一个 JSON 清单地址就能批量拿到片源。</p>';\n"
            + "  list.forEach(function(s,i){\n"
            + "    var detail=(s.count||0)+\" 个源 · \"+(s.error?\"上次失败：\"+s.error:\"更新于 \"+when(s.updatedAt));\n"
            + "    html+='<div class=\"item\"><div class=\"name\">'+esc(s.url)+'</div><div class=\"note\">'+esc(detail)+'</div>'\n"
            + "     +'<div class=\"row\"><button data-act=\"sync\" data-i=\"'+i+'\">立即更新</button><button class=\"danger\" data-act=\"del\" data-i=\"'+i+'\">删除</button></div></div>';\n"
            + "  });\n"
            + "  html+='</div>';\n"
            + "  $(\"main\").innerHTML=html;\n"
            + "  $(\"addSub\").onclick=openSub;\n"
            + "  $(\"hours\").onclick=openHours;\n"
            + "  $(\"subList\").onclick=function(e){\n"
            + "    var b=e.target.closest(\"button[data-act]\");if(!b)return;\n"
            + "    var i=+b.getAttribute(\"data-i\"),s=list[i];if(!s)return;\n"
            + "    if(b.getAttribute(\"data-act\")===\"sync\"){toast(\"正在更新…\");apply({op:\"sub.sync\",url:s.url});}\n"
            + "    else if(confirm(\"删除这个订阅？已经合并进来的源不会自动删掉。\"))apply({op:\"sub.remove\",url:s.url});\n"
            + "  };\n"
            + "}\n"
            + "function openSub(){\n"
            + "  dialog(\"添加订阅\",'<label class=\"f\">清单地址（JSON）<input id=\"subUrl\" inputmode=\"url\" autocomplete=\"off\" placeholder=\"https://…/sources.json\"></label><p class=\"note\">添加后立刻拉一次，失败原因会写在列表里。</p>',\n"
            + "   [{label:\"取消\",fn:closeDialog},{label:\"添加\",cls:\"primary\",fn:function(){\n"
            + "      var v=($(\"subUrl\").value||\"\").trim();if(!v){toast(\"请填写地址\");return;}\n"
            + "      apply({op:\"sub.add\",url:v}).then(function(ok){if(ok)closeDialog();});\n"
            + "   }}]);\n"
            + "}\n"
            + "function openHours(){\n"
            + "  var options=[0,1,3,6,12,24],body='<p class=\"note\">到点后由应用在后台拉一次，应用没运行时不会更新。</p><div class=\"chips\">';\n"
            + "  options.forEach(function(n){body+='<button class=\"chip '+(+D.subHours===n?\"on\":\"\")+'\" data-h=\"'+n+'\">'+hoursLabel(n)+'</button>';});\n"
            + "  body+='</div>';\n"
            + "  dialog(\"订阅自动更新周期\",body,[{label:\"关闭\",fn:closeDialog}]);\n"
            + "  Array.prototype.forEach.call($(\"dialog\").querySelectorAll(\"button[data-h]\"),function(el){\n"
            + "    el.onclick=function(){apply({op:\"sub.hours\",hours:+el.getAttribute(\"data-h\")}).then(function(ok){if(ok)closeDialog();});};\n"
            + "  });\n"
            + "}\n"
            + "function viewDiscover(){\n"
            + "  head(\"首页片单来源\",\"决定首页「今日精选」「热门电影」这些栏目从哪里取片单\",true);\n"
            + "  var cur=D.discover===\"cms\"?\"cms\":\"douban\";\n"
            + "  var html='<div class=\"card\"><div class=\"pick '+(cur===\"douban\"?\"on\":\"\")+'\" data-v=\"douban\"><div><b>豆瓣热门</b><small>栏目内容来自豆瓣榜单，再用已启用的片源换直链；片源越多，能点开的机会越大。豆瓣接口失败时自动改用片源。</small></div></div>'\n"
            + "   +'<div class=\"pick '+(cur===\"cms\"?\"on\":\"\")+'\" data-v=\"cms\"><div><b>仅使用已启用的片源</b><small>不看豆瓣，直接把已启用片源的最近更新铺到首页。</small></div></div>'\n"
            + "   +'<p class=\"note\">切换后回电视首页即可看到效果，片单缓存会一并清掉。</p></div>';\n"
            + "  $(\"main\").innerHTML=html;\n"
            + "  $(\"main\").onclick=function(e){\n"
            + "    var p=e.target.closest(\".pick\");if(!p)return;\n"
            + "    apply({op:\"pref.discover\",value:p.getAttribute(\"data-v\")});\n"
            + "  };\n"
            + "}\n"
            + "function viewCats(){\n"
            + "  var list=D.cats||[];\n"
            + "  head(\"首页推荐栏目 · \"+list.length,\"最多 \"+(D.maxCats||20)+\" 栏，可改名、换类型或换豆瓣标签\",true);\n"
            + "  var html='<div class=\"tools\"><button class=\"primary\" id=\"addCat\">添加栏目</button><button id=\"resetCat\">恢复默认</button></div><div class=\"card\" id=\"catList\">';\n"
            + "  if(!list.length)html+='<p class=\"hint\">还没有栏目，首页会退回默认的两栏。</p>';\n"
            + "  list.forEach(function(c,i){\n"
            + "    html+='<div class=\"item\"><div class=\"t\"><span class=\"name\">'+esc(c.name)+'</span><span class=\"tag\">'+(c.type===\"tv\"?\"剧集\":\"电影\")+'</span><span class=\"tag\">'+esc(c.tag)+'</span></div>'\n"
            + "     +'<div class=\"row\">'+(i>0?'<button data-act=\"up\" data-i=\"'+i+'\">上移</button>':\"\")\n"
            + "     +(i<list.length-1?'<button data-act=\"down\" data-i=\"'+i+'\">下移</button>':\"\")\n"
            + "     +'<button data-act=\"edit\" data-i=\"'+i+'\">编辑</button><button class=\"danger\" data-act=\"del\" data-i=\"'+i+'\">删除</button></div></div>';\n"
            + "  });\n"
            + "  html+='</div>';\n"
            + "  $(\"main\").innerHTML=html;\n"
            + "  $(\"addCat\").onclick=function(){openCat(-1);};\n"
            + "  $(\"resetCat\").onclick=function(){if(confirm(\"恢复默认栏目？首页将回到「热门电影」和「热播剧集」两栏。\"))apply({op:\"cat.reset\"});};\n"
            + "  $(\"catList\").onclick=function(e){\n"
            + "    var b=e.target.closest(\"button[data-act]\");if(!b)return;\n"
            + "    var i=+b.getAttribute(\"data-i\"),c=list[i];if(!c)return;\n"
            + "    var act=b.getAttribute(\"data-act\");\n"
            + "    if(act===\"up\")apply({op:\"cat.move\",id:c.id,delta:-1});\n"
            + "    else if(act===\"down\")apply({op:\"cat.move\",id:c.id,delta:1});\n"
            + "    else if(act===\"edit\")openCat(i);\n"
            + "    else if(act===\"del\"&&confirm(\"删除栏目「\"+c.name+\"」？只是首页不再展示这一栏。\"))apply({op:\"cat.remove\",id:c.id});\n"
            + "  };\n"
            + "}\n"
            + "function openCat(i){\n"
            + "  var c=i>=0?(D.cats||[])[i]:null;\n"
            + "  var tags=(D.movieTags||[]).concat(D.tvTags||[]),seen={},chips=\"\";\n"
            + "  tags.forEach(function(t){if(!seen[t]){seen[t]=1;chips+='<button class=\"chip\" data-t=\"'+esc(t)+'\">'+esc(t)+'</button>';}});\n"
            + "  var body='<label class=\"f\">名称<input id=\"cName\" autocomplete=\"off\" maxlength=\"12\" placeholder=\"如：高分悬疑\" value=\"'+esc(c?c.name:\"\")+'\"></label>'\n"
            + "   +'<label class=\"f\">类型<select id=\"cType\"><option value=\"movie\">电影</option><option value=\"tv\">剧集</option></select></label>'\n"
            + "   +'<label class=\"f\">豆瓣标签<input id=\"cTag\" autocomplete=\"off\" maxlength=\"20\" placeholder=\"如：热门、悬疑、日剧\" value=\"'+esc(c?c.tag:\"\")+'\"></label>'\n"
            + "   +'<div class=\"f\">常用标签<div class=\"chips\">'+chips+'</div></div>';\n"
            + "  dialog(i>=0?\"编辑栏目\":\"添加栏目\",body,[{label:\"取消\",fn:closeDialog},{label:\"保存\",cls:\"primary\",fn:function(){saveCat(i);}}]);\n"
            + "  if(c)$(\"cType\").value=c.type===\"tv\"?\"tv\":\"movie\";\n"
            + "  $(\"dialog\").onclick=function(e){\n"
            + "    var b=e.target.closest(\"button[data-t]\");if(b)$(\"cTag\").value=b.getAttribute(\"data-t\");\n"
            + "  };\n"
            + "  $(\"cName\").focus();\n"
            + "}\n"
            + "function saveCat(i){\n"
            + "  var name=($(\"cName\").value||\"\").trim(),tag=($(\"cTag\").value||\"\").trim(),type=$(\"cType\").value;\n"
            + "  if(!name){toast(\"请填栏目名称\");return;}\n"
            + "  if(!tag){toast(\"请填豆瓣标签\");return;}\n"
            + "  var c=i>=0?(D.cats||[])[i]:null;\n"
            + "  var cmd=i>=0?{op:\"cat.update\",id:c.id,name:name,type:type,tag:tag}:{op:\"cat.add\",name:name,type:type,tag:tag};\n"
            + "  apply(cmd).then(function(ok){if(ok)closeDialog();});\n"
            + "}\n"
            + "function viewTransfer(){\n"
            + "  head(\"配置导入 / 导出\",\"整包带走片源、订阅、栏目和偏好；收藏与观看记录不包含在内\",true);\n"
            + "  var html='<div class=\"card\"><div class=\"row\"><button class=\"primary\" id=\"down\">下载配置文件</button><button id=\"uploadPick\">上传配置文件</button></div>'\n"
            + "   +'<input type=\"file\" id=\"uploadFile\" accept=\"application/json,.json\" hidden>'\n"
            + "   +'<p class=\"note\">导出的是本机全部配置项，换机或重装后在这里上传同一个文件就能恢复。收藏、观看记录、续播进度的数据不会被导出，也不会被覆盖。</p><div class=\"note\" id=\"trnote\"></div></div>';\n"
            + "  $(\"main\").innerHTML=html;\n"
            + "  $(\"down\").onclick=function(){\n"
            + "    fetch(\"/api/export?t=\"+encodeURIComponent(TOKEN)).then(function(r){\n"
            + "      if(!r.ok)throw new Error(\"HTTP \"+r.status);return r.blob();\n"
            + "    }).then(function(blob){\n"
            + "      var a=document.createElement(\"a\"),url=URL.createObjectURL(blob);\n"
            + "      a.href=url;a.download=\"jingguan-tv-config.json\";document.body.appendChild(a);a.click();\n"
            + "      setTimeout(function(){URL.revokeObjectURL(url);a.remove();},4000);\n"
            + "      $(\"trnote\").textContent=\"已导出 jingguan-tv-config.json\";\n"
            + "    }).catch(function(e){$(\"trnote\").textContent=\"导出失败：\"+e.message;});\n"
            + "  };\n"
            + "  $(\"uploadPick\").onclick=function(){$(\"uploadFile\").click();};\n"
            + "  $(\"uploadFile\").onchange=function(){\n"
            + "    var f=$(\"uploadFile\").files[0];if(!f)return;\n"
            + "    var reader=new FileReader();\n"
            + "    reader.onload=function(){\n"
            + "      if(!confirm(\"用这份配置覆盖电视上的同名配置？收藏和观看记录不受影响。\"))return;\n"
            + "      fetch(\"/api/import\",{method:\"POST\",headers:{\"Content-Type\":\"application/json\",\"X-Config-Token\":TOKEN},body:String(reader.result)})\n"
            + "       .then(function(r){return r.json();})\n"
            + "       .then(function(j){$(\"trnote\").textContent=j.ok?\"已导入，电视上的配置已经更新\":(j.error||\"导入失败\");if(j.ok){lastSig=\"\";load();}})\n"
            + "       .catch(function(){$(\"trnote\").textContent=\"网络中断，重试一次\";});\n"
            + "    };\n"
            + "    reader.readAsText(f);\n"
            + "  };\n"
            + "}\n"
            + "function viewUpdate(){\n"
            + "  head(\"安装包更新\",\"上传 APK 后电视上会立刻弹出系统安装界面\",true);\n"
            + "  var html='<div class=\"card\"><label class=\"f\">选择安装包<input type=\"file\" id=\"uploadApk\" accept=\".apk,application/vnd.android.package-archive\"></label>'\n"
            + "   +'<div class=\"row\"><button class=\"primary\" id=\"uploadGo\">上传并安装</button></div>'\n"
            + "   +'<progress id=\"uploadProg\" value=\"0\" max=\"100\" hidden></progress><p class=\"note\" id=\"uploadNote\">电视当前版本 '+(D.version||\"\")+'。上传时别锁屏、别切走这个页面。</p></div>';\n"
            + "  $(\"main\").innerHTML=html;\n"
            + "  $(\"uploadGo\").onclick=function(){\n"
            + "    var f=$(\"uploadApk\").files[0];\n"
            + "    if(!f){toast(\"先选一个 .apk 文件\");return;}\n"
            + "    var xhr=new XMLHttpRequest();\n"
            + "    $(\"uploadProg\").hidden=false;$(\"uploadProg\").value=0;$(\"uploadGo\").disabled=true;\n"
            + "    $(\"uploadNote\").textContent=\"正在上传 \"+Math.max(1,Math.round(f.size/1048576))+\" MB…\";\n"
            + "    xhr.upload.onprogress=function(e){if(e.lengthComputable)$(\"uploadProg\").value=Math.round(e.loaded/e.total*100);};\n"
            + "    xhr.onload=function(){\n"
            + "      $(\"uploadGo\").disabled=false;\n"
            + "      var j={};try{j=JSON.parse(xhr.responseText);}catch(err){}\n"
            + "      $(\"uploadNote\").textContent=j.ok?\"上传完成，电视上应该已经弹出安装界面\":(j.error||(\"上传失败（HTTP \"+xhr.status+\"）\"));\n"
            + "    };\n"
            + "    xhr.onerror=function(){$(\"uploadGo\").disabled=false;$(\"uploadNote\").textContent=\"网络中断，重试一次\";};\n"
            + "    xhr.open(\"POST\",\"/api/upload\");\n"
            + "    xhr.setRequestHeader(\"X-Config-Token\",TOKEN);\n"
            + "    xhr.setRequestHeader(\"Content-Type\",\"application/octet-stream\");\n"
            + "    xhr.send(f);\n"
            + "  };\n"
            + "}\n"
            + "function viewPrivacy(){\n"
            + "  head(\"隐私与许可\",\"数据都在这台电视上\",true);\n"
            + "  $(\"main\").innerHTML='<div class=\"card\"><p class=\"note\">源配置、收藏、观看记录和搜索历史保存在设备本地。应用不设账号，不收集遥测，也没有内置广告。搜索、推荐、封面和播放请求会直接发送到你配置的源及推荐服务。</p>'\n"
            + "   +'<p class=\"note\">推荐优先使用豆瓣接口，失败时改用已配置的点播源；图片缓存在应用私有目录。配置由你手动导出，卸载应用会删除本地数据。</p>'\n"
            + "   +'<p class=\"note\">本项目基于 LibreSpark / LibreTV，按 AGPL-3.0-or-later 提供源码。Media3 使用 Apache-2.0；兼容版 CA 数据使用 MPL-2.0。</p></div>';\n"
            + "}\n"
            + "function viewAbout(){\n"
            + "  head(\"关于 静观 TV\",\"发现你的下一部好片\",true);\n"
            + "  $(\"main\").innerHTML='<div class=\"card\"><p class=\"note\">版本 '+(D.version||\"\")+' · 配置页地址 '+esc(ADDRESS)+'</p>'\n"
            + "   +'<p class=\"note\">遥控器改配置要点太多下方向键，所以这台电视上挂了一张常驻二维码：手机扫一下就能改片源、订阅、栏目和片单来源，改完电视上立刻生效。</p></div>';\n"
            + "}\n"
            + "function dialog(title,body,buttons){\n"
            + "  var html='<h2>'+esc(title)+'</h2>'+body+'<div class=\"dactions\">';\n"
            + "  buttons.forEach(function(b,i){html+='<button class=\"'+(b.cls||\"\")+'\" data-b=\"'+i+'\">'+esc(b.label)+'</button>';});\n"
            + "  html+='</div>';\n"
            + "  $(\"dialog\").innerHTML=html;$(\"mask\").hidden=false;\n"
            + "  Array.prototype.forEach.call($(\"dialog\").querySelectorAll(\"button[data-b]\"),function(el){\n"
            + "    el.onclick=function(){var b=buttons[+el.getAttribute(\"data-b\")];if(b.fn)b.fn();};\n"
            + "  });\n"
            + "  var first=$(\"dialog\").querySelector(\"input,select\");if(first)first.focus();\n"
            + "}\n"
            + "function closeDialog(){$(\"mask\").hidden=true;$(\"dialog\").innerHTML=\"\";}\n"
            + "$(\"mask\").onclick=function(e){if(e.target===$(\"mask\"))closeDialog();};\n"
            + "document.addEventListener(\"keydown\",function(e){if(e.key===\"Escape\"&&!$(\"mask\").hidden)closeDialog();});\n"
            + "render();load();\n"
            + "setInterval(function(){if($(\"mask\").hidden)load();},15000);\n"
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