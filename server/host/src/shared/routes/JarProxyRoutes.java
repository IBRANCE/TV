package routes;

import platform.HttpExchange;

import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * jar 内 Proxy 类的握手与转发端点（{@code /proxy}）。
 *
 * <p><b>为什么能干净搬出</b>：本域只依赖 core.Jars（多包 Proxy 发现 + Guard
 * companion 兜底）、platform.Bridge（jar 未装时按类加载）和无状态 HTTP 小工具；
 * 不碰站点注册表（SITES/API/EXT），也不碰鉴权（鉴权在 handle() 入口统一做过了）。
 * DASH MPD 的 BaseURL 重写属于本域——它只服务于 jar proxy 吐出的清单。
 *
 * <p><b>bind(Host) 回调解耦</b>：CORS 与失败响应必须与主类同规则（policy 白名单
 * + no-store），经 {@link Host} 注入；routes 不得 import ApiServer（机检规则）。
 *
 * <p><b>路由位置敏感</b>：{@code /proxy}（无 /api 前缀）必须排在
 * {@code /api/proxy/} 兜底之前（AGENTS §4.3），显式表项仍留在 ApiServer.call()。
 */
public final class JarProxyRoutes {

    private JarProxyRoutes() {
    }

    /** 核心注册表向 jar proxy 域暴露的最小接口。 */
    public interface Host {
        /** 按 policy 白名单重算 CORS 头（与主类 applyCors 同一实现）。 */
        void applyCors(HttpExchange ex);

        /** 失败响应（与主类 sendJson 同一实现：带 CORS + no-store）。 */
        void sendJson(HttpExchange ex, int code, String body) throws IOException;

        /** 文本响应（与主类 sendText 同一实现：带 CORS + no-store）。 */
        void sendText(HttpExchange ex, int code, String body, String type) throws IOException;
    }

    private static volatile Host host;

    /** 由 ApiServer 在启动时注入一次。 */
    public static void bind(Host h) {
        host = h;
    }

    // ---------------------------------------------------------------- 主类设施转发

    private static void applyCors(HttpExchange ex) {
        host.applyCors(ex);
    }

    private static void sendJson(HttpExchange ex, int code, String body) throws IOException {
        host.sendJson(ex, code, body);
    }

    private static void sendText(HttpExchange ex, int code, String body, String type) throws IOException {
        host.sendText(ex, code, body, type);
    }

    /** 与主类 query 同口径：没有 '=' 的段直接丢弃（搬移期不改行为，故不换 routes.Api.query）。 */
    private static Map<String, String> query(HttpExchange ex) throws IOException {
        Map<String, String> q = new HashMap<>();
        String raw = ex.getRequestURI().getRawQuery();
        if (raw == null) return q;
        for (String kv : raw.split("&")) {
            int i = kv.indexOf('=');
            if (i < 0) continue;
            q.put(URLDecoder.decode(kv.substring(0, i), "UTF-8"),
                    URLDecoder.decode(kv.substring(i + 1), "UTF-8"));
        }
        return q;
    }

    // ---------------------------------------------------------------- jar proxy

    /**
     * jar 内 Proxy 类的握手 + 转发端点。
     *
     * <p>{@code do=ck} 是端口探测握手，正文必须恰为 {@code "ok"}：javap 反编译可见
     * Proxy.a() 用 {@code String.equals} 精确比较返回值，多一个换行它就不认宿主。
     */
    public static void handleJarProxy(HttpExchange ex) throws IOException {
        Map<String, String> q = query(ex);
        String d = q.getOrDefault("do", "");
        /*
         * 前端把播放结果的 header 塞在 __h 里，只给本函数做 MPD BaseURL 重写，
         * 不能转给载荷的 ProxyOrigin（它不认识这个键）。
         */
        String playHeader = q.remove("__h");

        if ("ck".equals(d)) {
            sendText(ex, 200, "ok", "text/plain; charset=utf-8");
            return;
        }

        Object[] r = null;
        boolean anyProxy = false;
        Throwable lastErr = null;
        /*
         * 多包：每个包的主 jar 可能各带自己的 Proxy。按包依次尝试，
         * 哪个返回非 null 就用哪个；都对 do 返回 null 才报“没这个处理器”。
         */
        List<Class<?>> proxies = new ArrayList<>(core.Jars.proxyClasses());
        if (proxies.isEmpty()) {
            try {
                proxies.add(platform.Bridge.loadClass("com.github.catvod.spider.Proxy"));
            } catch (Throwable ignored) {
            }
        }
        for (Class<?> c : proxies) {
            anyProxy = true;
            try {
                // Proxy.proxy 是 static 方法，返回 Object[]{code, contentType, InputStream}，
                // 与 SpiderHost.proxy 的约定一致（server/host/src/SpiderHost.java:223 起）。
                Method m = c.getMethod("proxy", Map.class);
                Object[] rr = (Object[]) m.invoke(null, q);
                if (rr != null) {
                    r = rr;
                    break;
                }
            } catch (Throwable t) {
                lastErr = t;
            }
        }
        if (r == null) {
            /*
             * Guard 载荷的 ProxyOrigin 不在 com.github.catvod.spider.Proxy 里，
             * 但 Bili/BiliYs 的 playerContent 会返回 proxy://do=...；这里兜底
             * 转到 companion 执行。没有 Guard 包时返回 null，走下面的 501。
             */
            r = core.Jars.guardProxy(q);
            if (r != null) anyProxy = true;
        }
        if (r == null && !anyProxy) {
            // 501 而不是 500：这是宿主能力缺失（jar 版本不匹配），不是源站失效。
            // 500 在约定里代表"这个源/服务出错"，容易被前端当成站点挂了。
            sendJson(ex, 501, "{\"code\":-1,\"msg\":" + JSONObject.quote(
                    "jar proxy unavailable: " + (lastErr == null ? "no jar" : lastErr)) + "}");
            return;
        }

        if (r == null) {
            // 实测（Probe2 反射调用）：jar 对未实现的 do 直接返回 null，不抛异常。
            // 这同样是能力缺失而非上游故障，跟反射失败一样走 501，避免被当成源失效。
            String why = lastErr != null ? String.valueOf(lastErr)
                    : "jar proxy has no handler for do=" + d;
            sendJson(ex, 501, "{\"code\":-1,\"msg\":" + JSONObject.quote(why) + "}");
            return;
        }
        if (r.length < 3 || !(r[2] instanceof InputStream)) {
            sendJson(ex, 502, "{\"code\":-1,\"msg\":\"jar proxy returned no body\"}");
            return;
        }

        int code = r[0] instanceof Number ? ((Number) r[0]).intValue() : 200;
        String ct = r[1] == null ? "application/octet-stream" : String.valueOf(r[1]);
        boolean dash = ct.toLowerCase(Locale.ROOT).contains("dash+xml")
                || ex.getRequestURI().getPath().endsWith(".mpd");
        if (dash) {
            /*
             * DASH 的分片在 B 站 CDN 上要求 Referer/UA；dash.js 在浏览器里
             * 不能设置 Referer（禁止头），所以 MPD 的 BaseURL 必须改成走
             * 本机分片代理。header 由前端从 play 结果带下来（__h）。
             */
            byte[] raw;
            try (InputStream in = (InputStream) r[2]) {
                raw = in.readAllBytes();
            }
            String xml = new String(raw, StandardCharsets.UTF_8);
            xml = rewriteDashBaseUrls(xml, playHeader);
            byte[] body = xml.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/dash+xml; charset=utf-8");
            applyCors(ex);
            ex.sendResponseHeaders(code, body.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(body);
            }
            return;
        }
        ex.getResponseHeaders().set("Content-Type", ct);
        applyCors(ex);
        ex.sendResponseHeaders(code, 0);
        try (InputStream in = (InputStream) r[2]; OutputStream os = ex.getResponseBody()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) os.write(buf, 0, n);
        }
    }

    /**
     * 把 DASH MPD 里的绝对 BaseURL 改成本机 /api/proxy/stream。
     *
     * <p>只处理 {@code <BaseURL>http…</BaseURL>}（Bili/BiliYs 的形状）。分片的
     * Referer/UA 从 play 返回的 header 里取，浏览器不能自己设 Referer。
     */
    private static String rewriteDashBaseUrls(String xml, String headerJson) {
        if (xml == null || xml.isEmpty()) return xml == null ? "" : xml;
        if (headerJson == null || headerJson.trim().isEmpty()) return xml;
        String referer = "", ua = "";
        try {
            JSONObject h = new JSONObject(headerJson);
            referer = h.optString("Referer", h.optString("referer", ""));
            ua = h.optString("User-Agent", h.optString("user-agent", ""));
        } catch (Throwable ignored) {
        }
        if (referer.isEmpty() && ua.isEmpty()) return xml;
        StringBuilder tail = new StringBuilder();
        try {
            if (!referer.isEmpty()) tail.append("&referer=").append(URLEncoder.encode(referer, "UTF-8"));
            if (!ua.isEmpty()) tail.append("&ua=").append(URLEncoder.encode(ua, "UTF-8"));
        } catch (Throwable ignored) {
        }
        if (tail.length() == 0) return xml;
        java.util.regex.Pattern p = java.util.regex.Pattern.compile("<BaseURL>([^<]+)</BaseURL>");
        java.util.regex.Matcher m = p.matcher(xml);
        StringBuffer out = new StringBuffer(xml.length() + 256);
        while (m.find()) {
            String u = m.group(1).trim();
            if (!u.startsWith("http://") && !u.startsWith("https://")) continue;
            // XML 里的 & 是 &amp;，要还原成真实 URL 再编码，否则分片地址带
            // 字面量 "&amp;" 发给 CDN 会 403（2026-12-14 实测）。
            u = u.replace("&amp;", "&").replace("&lt;", "<")
                 .replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'");
            String proxied = "/api/proxy/stream?url=" + URLEncoder.encode(u, StandardCharsets.UTF_8) + tail;
            // XML 文本里 & 必须转义；dash.js 解析后会还原成正常 query
            proxied = proxied.replace("&", "&amp;");
            m.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(
                    "<BaseURL>" + proxied + "</BaseURL>"));
        }
        m.appendTail(out);
        return out.toString();
    }
}
