package routes;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import core.DataPaths;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 源探测修复的复现/回归自测（仓库无 JUnit，main + 退出码）。
 *
 * <p>覆盖：媒体预检不再把超时/空响应/HTML/JSON/普通文本/私网/坏 HLS 当成功；
 * 探测调用不写健康账、不读/改熔断；单站预算/取消/增量落盘/清理互斥；
 * sample 与 full 口径、解析结果地址校验、图集协议与前端口径一致；
 * 锁源脱敏保留匿名稳定键和统计；解析 fallback 与请求头白名单对齐。
 *
 * <p>修复前故意可编译：用反射与动态代理调用可能尚不存在的方法，失败逐条打印。
 */
public final class SourceProbePlaybackSelfTest {

    private static int failed = 0;
    private static int passed = 0;
    private static String base;
    private static HttpServer server;

    public static void main(String[] args) throws Exception {
        startServer();
        try {
            mediaChecks();
            lineProbeChecks();
            playAndImageChecks();
            parseLineChecks();
            runtimeFaultChecks();
            probeFlagChecks();
            taskConsistencyChecks();
        } finally {
            stopServer();
        }
        if (failed > 0) {
            System.err.println("SourceProbePlaybackSelfTest FAILED: " + failed + " (passed=" + passed + ")");
            System.exit(1);
        }
        System.out.println("SourceProbePlaybackSelfTest OK (passed=" + passed + ")");
    }

    // ------------------------------------------------------------ P0-1 媒体预检

    private static void mediaChecks() throws Exception {
        JSONObject v = invokeProbe("probeMediaUrl", base + "/media", "");
        check("deep 200 二进制媒体通过", v.optBoolean("ok", false));

        v = invokeProbe("probeMediaUrl", base + "/empty", "");
        check("deep 空响应判失败", !v.optBoolean("ok", true));

        v = invokeProbe("probeMediaUrl", base + "/json", "");
        check("deep JSON 响应判失败", !v.optBoolean("ok", true));

        v = invokeProbe("probeMediaUrl", base + "/text", "");
        check("deep 普通文本响应判失败", !v.optBoolean("ok", true));

        v = invokeProbe("probeMediaUrl", base + "/html", "");
        check("deep HTML 响应判失败", !v.optBoolean("ok", true));
        Object why = invokeProbeMethod("mediaReason", new Class<?>[]{JSONObject.class, String.class},
                v, "URL 不可达");
        check("预检失败原因不被默认值覆盖", String.valueOf(why).contains("网页而非媒体"));

        JSONObject okv = invokeProbe("probeMediaUrl", base + "/media", "");
        Object okWhy = invokeProbeMethod("mediaReason", new Class<?>[]{JSONObject.class, String.class},
                okv, "URL 不可达");
        check("预检成功原因可读", String.valueOf(okWhy).startsWith("HTTP "));

        v = invokeProbe("probeMediaUrl", base + "/redir", "");
        check("deep 跟随 302 到有效媒体通过", v.optBoolean("ok", false));

        v = invokeProbe("probeMediaUrl", base + "/redir-dead", "");
        check("deep 302 到 404 判失败", !v.optBoolean("ok", true));

        v = invokeProbe("probeMediaUrl", base + "/redir-noloc", "");
        check("deep 302 缺 Location 判失败", !v.optBoolean("ok", true));

        v = invokeProbe("probeMediaUrl", base + "/redir-loop", "");
        check("deep 重定向循环判失败", !v.optBoolean("ok", true));

        v = invokeProbe("probeMediaUrl", base + "/redir-private", "");
        check("deep 重定向到私网判失败", !v.optBoolean("ok", true));

        v = invokeProbe("probeMediaUrl", base + "/m3u8-bom", "");
        check("deep HLS BOM 清单通过", v.optBoolean("ok", false));

        v = invokeProbe("probeMediaUrl", base + "/m3u8-ws", "");
        check("deep HLS 前导空白清单通过", v.optBoolean("ok", false));

        v = invokeProbe("probeMediaUrl", base + "/m3u8-empty", "");
        check("deep .m3u8 空响应判失败", !v.optBoolean("ok", true));

        v = invokeProbe("probeMediaUrl", base + "/m3u8-json", "");
        check("deep .m3u8 JSON 响应判失败", !v.optBoolean("ok", true));

        v = invokeProbe("probeMediaUrl", base + "/m3u8-text", "");
        check("deep .m3u8 普通文本判失败", !v.optBoolean("ok", true));

        v = invokeProbe("probeMediaUrl", base + "/m3u8-badseg", "");
        check("deep HLS 空分片判失败", !v.optBoolean("ok", true));

        v = invokeProbe("probeMediaUrl", base + "/m3u8-taildead", "");
        check("deep HLS 尾部分片 404 判失败（只验首片会漏）", !v.optBoolean("ok", true));

        v = invokeProbe("probeMediaUrl", base + "/master-good", "");
        check("deep master 清单递归分片通过", v.optBoolean("ok", false));

        v = invokeProbe("probeMediaUrl", base + "/master-bad", "");
        check("deep master 清单坏分片判失败", !v.optBoolean("ok", true));

        v = invokeProbe("probeMediaUrl", base + "/master-loop", "");
        check("deep master 自循环判失败", !v.optBoolean("ok", true));

        v = invokeProbe("probeMediaUrl", base + "/slow", "");
        check("deep 读超时判失败", !v.optBoolean("ok", true));

        v = invokeProbe("probeMediaUrlShallow", base + "/seg", "");
        check("shallow 有效响应通过", v.optBoolean("ok", false));

        v = invokeProbe("probeMediaUrlShallow", base + "/empty", "");
        check("shallow 空响应判失败", !v.optBoolean("ok", true));

        v = invokeProbe("probeMediaUrlShallow", base + "/redir-dead", "");
        check("shallow 3xx 到 404 判失败", !v.optBoolean("ok", true));

        v = invokeProbe("probeMediaUrlShallow", base + "/redir", "");
        check("shallow 跟随 3xx 到有效响应通过", v.optBoolean("ok", false));

        v = invokeProbe("probeMediaUrlShallow", base + "/slow", "");
        check("shallow 读超时判失败", !v.optBoolean("ok", true));

        v = invokeProbe("probeMediaUrlShallow", base + "/redir-noloc", "");
        check("shallow 3xx 缺 Location 判失败", !v.optBoolean("ok", true));

        v = invokeProbe("probeMediaUrl", "ftp://example.com/a.mp4", "");
        check("deep 非 http 地址判失败", !v.optBoolean("ok", true));

        v = invokeProbe("probeMediaUrl", "http://10.0.0.1/a.mp4", "");
        check("deep 私网 URL 判失败", !v.optBoolean("ok", true));

        v = invokeProbe("probeMediaUrlShallow", "http://10.0.0.1/a.jpg", "");
        check("shallow 私网 URL 判失败", !v.optBoolean("ok", true));

        v = invokeProbe("probeMediaUrlShallow", "ftp://example.com/a.jpg", "");
        check("shallow 非 http 地址判失败", !v.optBoolean("ok", true));

        String hdr = new JSONObject().put("X-Custom", "abc").put("User-Agent", "TestUA")
                .put("Range", "bytes=999-1000").put("Host", "evil.example").toString();
        v = invokeProbe("probeMediaUrl", base + "/hdr-check", hdr);
        check("预检透传自定义头且屏蔽 Range/Host", v.optBoolean("ok", false));
    }

    // ------------------------------------------------------------ 起播前线路预检

    private static void lineProbeChecks() throws Exception {
        JSONObject r = invokeLineProbe(base + "/line-ok.m3u8");
        check("线路预检：清单与分片都可达判 ok", "ok".equals(r.optString("state")));

        r = invokeLineProbe(base + "/line-dead.m3u8");
        check("线路预检：清单 200 但分片 404 判 dead", "dead".equals(r.optString("state")));
        check("线路预检：分片状态码回传", r.optInt("status", 0) == 404);

        r = invokeLineProbe(base + "/line-page");
        check("线路预检：HTML 播放页判 dead", "dead".equals(r.optString("state")));
    }

    private static JSONObject invokeLineProbe(String url) throws Exception {
        Method m = Class.forName("ApiServer").getDeclaredMethod("probeLineOnce",
                String.class, String.class, boolean.class);
        m.setAccessible(true);
        return (JSONObject) m.invoke(null, url, "", true);
    }

    // ------------------------------------------------------------ P0-2 / P1-5 播放判定

    private static void playAndImageChecks() throws Exception {
        final AtomicInteger parseCalls = new AtomicInteger(0);
        SourceProbeRoutes.bind(hostProxy((site, action, body) -> {
            if ("play".equals(action)) {
                JSONObject o = new JSONObject();
                o.put("url", base + "/page-needs-parse");
                o.put("parse", 1);
                o.put("flag", "f");
                return o.toString();
            }
            return "{}";
        }, (site, webUrl, flag) -> {
            parseCalls.incrementAndGet();
            return new JSONObject().put("ok", true).put("url", "");
        }));
        JSONObject j = invokeJudgePlay("siteA", "f", "ep1");
        check("parse 返回空地址判失败", !j.optBoolean("ok", true));

        // 与前端 needsParse 对齐：parse=0 的 .html 播放页也必须走解析，不能直接当媒体。
        final AtomicInteger htmlParse = new AtomicInteger(0);
        SourceProbeRoutes.bind(hostProxy((site, action, body) -> {
            if ("play".equals(action)) {
                return new JSONObject().put("url", base + "/page.html").put("parse", 0).toString();
            }
            return "{}";
        }, (site, webUrl, flag) -> {
            htmlParse.incrementAndGet();
            return new JSONObject().put("ok", true).put("url", base + "/media");
        }));
        j = invokeJudgePlay("siteA", "f", "ep1");
        check("parse=0 的 .html 播放页走解析并可播", j.optBoolean("ok", false));
        check("parse=0 的 .html 播放页确实调用了解析", htmlParse.get() > 0);

        SourceProbeRoutes.bind(hostProxy((site, action, body) -> {
            if ("play".equals(action)) {
                return new JSONObject().put("url", base + "/page-needs-parse")
                        .put("parse", 1).put("flag", "f").toString();
            }
            return "{}";
        }, (site, webUrl, flag) -> new JSONObject().put("ok", true).put("url", "file:///etc/passwd")));
        j = invokeJudgePlay("siteA", "f", "ep1");
        check("parse 返回非 http 地址判失败", !j.optBoolean("ok", true));

        SourceProbeRoutes.bind(hostProxy((site, action, body) -> {
            if ("play".equals(action)) {
                return new JSONObject().put("url", "manga://" + base + "/img-dead&&" + base + "/media")
                        .put("parse", 0).toString();
            }
            return "{}";
        }, (site, webUrl, flag) -> new JSONObject()));
        j = invokeJudgePlay("siteA", "f", "ep1");
        check("旧图集协议先剥前缀再验首图（坏图判失败）", !j.optBoolean("ok", true));

        SourceProbeRoutes.bind(hostProxy((site, action, body) -> {
            if ("play".equals(action)) {
                return new JSONObject().put("url", "pics://" + base + "/media&&" + base + "/img-dead")
                        .put("parse", 0).toString();
            }
            return "{}";
        }, (site, webUrl, flag) -> new JSONObject()));
        j = invokeJudgePlay("siteA", "f", "ep1");
        check("旧图集协议有效首图通过", j.optBoolean("ok", false));

        SourceProbeRoutes.bind(hostProxy((site, action, body) -> {
            if ("play".equals(action)) {
                return new JSONObject().put("url", base + "/page-needs-parse")
                        .put("parse", 1).put("flag", "f").toString();
            }
            return "{}";
        }, (site, webUrl, flag) -> new JSONObject().put("ok", true).put("url", "ftp://x/y.mp4")));
        j = invokeJudgePlay("siteA", "f", "ep1");
        check("parse 返回非 http 协议判失败", !j.optBoolean("ok", true));

        // 请求头透传：ApiServer.applyProbeHeaders 也按 HeaderPass 黑名单
        HttpURLConnection c = (HttpURLConnection) new URL(base + "/media").openConnection();
        Method aph = Class.forName("ApiServer").getDeclaredMethod("applyProbeHeaders",
                HttpURLConnection.class, String.class);
        aph.setAccessible(true);
        aph.invoke(null, c, new JSONObject().put("X-Custom", "abc")
                .put("Range", "bytes=9-9").put("Connection", "close").toString());
        check("ApiServer 预检头透传自定义头", "abc".equals(c.getRequestProperty("X-Custom")));
        check("ApiServer 预检头不让 Range 透传",
                c.getRequestProperty("Range") == null || !"bytes=9-9".equals(c.getRequestProperty("Range")));
        check("ApiServer 预检头不让 Connection 透传", c.getRequestProperty("Connection") == null);
    }

    // ------------------------------------------------------------ P1-5 剧集解析

    private static void parseLineChecks() throws Exception {
        Method m = SourceProbeRoutes.class.getDeclaredMethod("parsePlayLines", String.class, String.class);
        m.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<Object> lines = (List<Object>) m.invoke(null, "", "u$$$v");
        check("缺 vod_play_from 时与前端一致返回空线路", lines.isEmpty());
        @SuppressWarnings("unchecked")
        List<Object> linesNull = (List<Object>) m.invoke(null, null, "u");
        check("vod_play_from 为 null 返回空线路", linesNull.isEmpty());

        @SuppressWarnings("unchecked")
        List<Object> one = (List<Object>) m.invoke(null, "a", "u1$$$u2");
        check("线路数以 froms 为准（只取 1 条）", one.size() == 1);

        @SuppressWarnings("unchecked")
        List<Object> good = (List<Object>) m.invoke(null, "a$$$b",
                "第1集$http://1#第2集$http://2$$$x$http://3");
        check("正常两线路两集解析正确", good.size() == 2);
    }

    // ------------------------------------------------------------ P0-2 运行时故障与健康账

    private static void runtimeFaultChecks() throws Exception {
        Method looks = Class.forName("ApiServer").getDeclaredMethod("looksLikeRuntimeFault", String.class);
        looks.setAccessible(true);
        String drpyTimeout = "{\"code\":-1,\"msg\":\"drpy task timeout after 6000ms\"}";
        check("drpy task timeout 计为运行时故障", (Boolean) looks.invoke(null, drpyTimeout));
        String workerKilled = "{\"code\":-1,\"msg\":\"worker killed\"}";
        check("worker killed 计为运行时故障", (Boolean) looks.invoke(null, workerKilled));

        Method real = Class.forName("ApiServer").getDeclaredMethod("hasRealPayload", String.class, String.class);
        real.setAccessible(true);
        check("错误 JSON 不算有效载荷", !(Boolean) real.invoke(null, "home", drpyTimeout));
        check("错误 JSON 不算搜索载荷", !(Boolean) real.invoke(null, "search", drpyTimeout));
        check("search 空 list 不算有效载荷",
                !(Boolean) real.invoke(null, "search", "{\"list\":[]}"));
        check("正常 home 载荷有效", (Boolean) real.invoke(null, "home",
                "{\"class\":[{\"type_id\":\"1\"}]}"));

        // callTimed 复用共享有界池：同一 worker 线程引用，不再每次 new Thread。
        final Set<Thread> threads = Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        SourceProbeRoutes.bind(hostProxy((site, action, body) -> {
            threads.add(Thread.currentThread());
            return "{\"ok\":true}";
        }, (site, webUrl, flag) -> new JSONObject()));
        Method callTimed = SourceProbeRoutes.class.getDeclaredMethod("callTimed",
                String.class, String.class, String.class, long.class);
        callTimed.setAccessible(true);
        for (int i = 0; i < 4; i++) {
            Object r = callTimed.invoke(null, "demo", "home", "{}", 2000L);
            Field ok = r.getClass().getDeclaredField("ok");
            ok.setAccessible(true);
            check("callTimed 第 " + i + " 次成功", ok.getBoolean(r));
        }
        check("callTimed 复用共享线程池线程", threads.size() == 1);

        // Host 新增 callProbe：探测走不写健康账的路径。
        boolean hasProbe = false;
        for (Method hm : SourceProbeRoutes.Host.class.getDeclaredMethods()) {
            if (hm.getName().equals("callProbe") && hm.getParameterCount() == 3) hasProbe = true;
        }
        check("Host 提供 callProbe 专用入口", hasProbe);

        boolean hasApiCallProbe = false;
        try {
            Class.forName("ApiServer").getDeclaredMethod("callProbe", String.class, String.class, String.class);
            hasApiCallProbe = true;
        } catch (NoSuchMethodException ignored) {
        }
        check("ApiServer 提供 callProbe", hasApiCallProbe);
        if (hasApiCallProbe) {
            Map<String, Object> map = nativeMap();
            Object saved = map.get("ProbeFakeNative");
            Object fake = Proxy.newProxyInstance(SourceProbeRoutes.class.getClassLoader(),
                    new Class[]{Class.forName("sources.NativeSource")}, (p, m, a) -> {
                        if (m.getName().equals("home")) return "{\"class\":[{\"type_id\":\"1\"}]}";
                        if (m.getName().equals("search")) return null;
                        if (m.getName().equals("category")) return "{\"list\":[]}";
                        if (m.getName().equals("detail")) return "{\"list\":[]}";
                        return null;
                    });
            map.put("ProbeFakeNative", fake);
            try {
                Method cp = Class.forName("ApiServer").getDeclaredMethod("callProbe",
                        String.class, String.class, String.class);
                cp.setAccessible(true);
                String out = (String) cp.invoke(null, "ProbeFakeNative", "home", "{}");
                check("callProbe 可调用原生源", out != null && out.contains("class"));
                Field health = Class.forName("routes.HealthRoutes").getDeclaredField("HEALTH");
                health.setAccessible(true);
                Object healthMap = health.get(null);
                Method peek = Class.forName("routes.HealthRoutes")
                        .getDeclaredMethod("peek", String.class);
                peek.setAccessible(true);
                check("callProbe 不写健康账", peek.invoke(null, "ProbeFakeNative") == null);
            } finally {
                if (saved == null) map.remove("ProbeFakeNative");
                else map.put("ProbeFakeNative", saved);
            }
        }

        // probeOne 实际走 callProbe 而非 call。
        final AtomicInteger callProbeN = new AtomicInteger();
        final AtomicInteger callN = new AtomicInteger();
        InvocationHandler ih = new InvocationHandler() {
            @Override
            public Object invoke(Object proxy, Method method, Object[] a) throws Throwable {
                String n = method.getName();
                if ("callProbe".equals(n)) {
                    callProbeN.incrementAndGet();
                    return "{\"class\":[{\"type_id\":\"1\",\"type_name\":\"t\"}]}";
                }
                if ("call".equals(n)) {
                    callN.incrementAndGet();
                    return "{\"class\":[{\"type_id\":\"1\",\"type_name\":\"t\"}]}";
                }
                return defaultHostMethod(method, a);
            }
        };
        SourceProbeRoutes.bind((SourceProbeRoutes.Host) Proxy.newProxyInstance(
                SourceProbeRoutes.class.getClassLoader(),
                new Class[]{SourceProbeRoutes.Host.class}, ih));
        JSONObject alive = SourceProbeRoutes.probeOneRounds("S", "alive", 0, 1, 1);
        check("probeOne alive 成功", alive.optBoolean("ok", false));
        check("probeOne 走 callProbe", callProbeN.get() > 0 && callN.get() == 0);

        // 白名单：ApiServer.applyProbeHeaders 不丢自定义头，但对禁止头不放宽
        check("probeOne alive scope=alive",
                "alive".equals(alive.optString("scope", "")));
        check("probeOne alive verified=false", !alive.optBoolean("verified", true));
    }

    // ------------------------------------------------------------ P1-4 / P1-5 探测口径

    private static void probeFlagChecks() throws Exception {
        final AtomicInteger playCalls = new AtomicInteger();
        String detail = new JSONObject().put("list", new JSONArray().put(
                new JSONObject().put("vod_id", "v").put("vod_name", "V")
                        .put("vod_play_from", "line")
                        .put("vod_play_url", "e1$u1#e2$u2#e3$u3"))).toString();
        SourceProbeRoutes.bind(hostProxy((site, action, body) -> {
            switch (action) {
                case "home":
                    return "{\"class\":[{\"type_id\":\"1\",\"type_name\":\"t\"}],"
                            + "\"list\":[{\"vod_id\":\"v\",\"vod_name\":\"V\"}]}";
                case "category":
                    return "{\"list\":[{\"vod_id\":\"v\",\"vod_name\":\"V\"}]}";
                case "detail":
                    return detail;
                case "play":
                    playCalls.incrementAndGet();
                    return new JSONObject().put("url", base + "/media").toString();
                default:
                    return "{}";
            }
        }, (site, webUrl, flag) -> new JSONObject()));

        JSONObject full = SourceProbeRoutes.probeOneRounds("S", "full", 0, 1, 1);
        check("full 全量通过", full.optBoolean("ok", false));
        check("full scope=full", "full".equals(full.optString("scope", "")));
        check("full verified=true", full.optBoolean("verified", false));
        check("full note 不含抽检", !full.optString("note", "").contains("抽检"));

        JSONObject partial = SourceProbeRoutes.probeOne("S", "full", 2, 1);
        check("full maxEpisodes=2 scope=partial", "partial".equals(partial.optString("scope", "")));
        check("full maxEpisodes=2 verified=false", !partial.optBoolean("verified", true));
        JSONObject pPlay = partial.optJSONObject("play");
        check("full maxEpisodes=2 play.limited=true", pPlay != null && pPlay.optBoolean("limited", false));
        check("full maxEpisodes=2 有截断说明", partial.optString("note", "").contains("最多验"));

        JSONObject sample = SourceProbeRoutes.probeOne("S", "sample", 0, 1);
        check("sample scope=sample", "sample".equals(sample.optString("scope", "")));
        check("sample verified=false", !sample.optBoolean("verified", true));
        check("sample note 明示抽检", sample.optString("note", "").contains("抽检"));
        check("sample 仍 ok 兼容", sample.optBoolean("ok", false));

        JSONObject display = SourceProbeRoutes.probeOne("S", "display", 0, 1);
        check("display scope=display", "display".equals(display.optString("scope", "")));
        check("display verified=false", !display.optBoolean("verified", true));

        // rounds：任一轮过即通过，但 instability 必须把 verified 降为 false
        playCalls.set(0);
        String detail3 = new JSONObject().put("list", new JSONArray().put(
                new JSONObject().put("vod_id", "v").put("vod_name", "V")
                        .put("vod_play_from", "line")
                        .put("vod_play_url", "e1$u1"))).toString();
        SourceProbeRoutes.bind(hostProxy((site, action, body) -> {
            switch (action) {
                case "home":
                    return "{\"class\":[{\"type_id\":\"1\",\"type_name\":\"t\"}],"
                            + "\"list\":[{\"vod_id\":\"v\",\"vod_name\":\"V\"}]}";
                case "category":
                    return "{\"list\":[{\"vod_id\":\"v\",\"vod_name\":\"V\"}]}";
                case "detail":
                    return detail3;
                case "play":
                    return playCalls.incrementAndGet() <= 1
                            ? new JSONObject().put("url", "ftp://bad/x.mp4").toString()
                            : new JSONObject().put("url", base + "/media").toString();
                default:
                    return "{}";
            }
        }, (site, webUrl, flag) -> new JSONObject()));
        playCalls.set(0);
        JSONObject rounds = SourceProbeRoutes.probeOneRounds("S", "full", 0, 1, 2);
        check("rounds 任一轮通过 ok=true", rounds.optBoolean("ok", false));
        check("rounds=2 标记 unstable", rounds.optBoolean("unstable", false));
        check("rounds=2 unstable 时 verified=false", !rounds.optBoolean("verified", true));
        check("rounds okRounds=1", rounds.optInt("okRounds", 0) == 1);

        // maxEpisodes=0 仍按 50 上限截断，且结果不冒充 full
        StringBuilder eps = new StringBuilder();
        for (int i = 1; i <= 55; i++) {
            if (i > 1) eps.append("#");
            eps.append("e").append(i).append("$u").append(i);
        }
        String detail55 = new JSONObject().put("list", new JSONArray().put(
                new JSONObject().put("vod_id", "v").put("vod_name", "V")
                        .put("vod_play_from", "line").put("vod_play_url", eps.toString()))).toString();
        SourceProbeRoutes.bind(hostProxy((site, action, body) -> {
            switch (action) {
                case "home":
                    return "{\"class\":[{\"type_id\":\"1\",\"type_name\":\"t\"}],"
                            + "\"list\":[{\"vod_id\":\"v\",\"vod_name\":\"V\"}]}";
                case "category":
                    return "{\"list\":[{\"vod_id\":\"v\",\"vod_name\":\"V\"}]}";
                case "detail":
                    return detail55;
                case "play":
                    return new JSONObject().put("url", base + "/media").toString();
                default:
                    return "{}";
            }
        }, (site, webUrl, flag) -> new JSONObject()));
        JSONObject cap0 = SourceProbeRoutes.probeOne("S", "full", 0, 1);
        check("maxEpisodes=0 实际按 50 上限", cap0.optJSONObject("play") != null
                && cap0.optJSONObject("play").optInt("checked", 0) == 50);
        check("maxEpisodes=0 截断标 partial", "partial".equals(cap0.optString("scope", "")));
        check("maxEpisodes=0 截断 verified=false", !cap0.optBoolean("verified", true));

        // 单站预算：已过期 deadline 应直接失败并注明。
        Method budget = null;
        for (Method m : SourceProbeRoutes.class.getDeclaredMethods()) {
            if (m.getName().equals("probeOne") && m.getParameterCount() == 6) budget = m;
        }
        check("probeOne 有 budget/cancel 重载", budget != null);
        if (budget != null) {
            budget.setAccessible(true);
            java.util.function.BooleanSupplier noCancel = () -> false;
            JSONObject expired = (JSONObject) budget.invoke(null, "S", "full", 0, 1,
                    System.currentTimeMillis() - 1, noCancel);
            check("过期单站预算判失败", !expired.optBoolean("ok", true));
            check("过期单站预算注明预算耗尽", expired.optString("note", "").contains("预算"));
            check("过期结果带失败 check（前端不再显示未测）", hasFailedCheck(expired));
            JSONObject cancelled = (JSONObject) budget.invoke(null, "S", "full", 0, 1,
                    System.currentTimeMillis() + 10_000, (java.util.function.BooleanSupplier) () -> true);
            check("已取消探测判失败", !cancelled.optBoolean("ok", true));
            check("已取消探测注明取消", cancelled.optString("note", "").contains("取消"));
            check("取消结果带失败 check（前端不再显示未测）", hasFailedCheck(cancelled));
        }
    }

    // ------------------------------------------------------------ P1-3 任务状态/落盘/清理互斥

    private static void taskConsistencyChecks() throws Exception {
        String alive = "{\"class\":[{\"type_id\":\"1\",\"type_name\":\"t\"}]}";
        final CountDownLatch s2Enter = new CountDownLatch(1);
        final CountDownLatch s2Release = new CountDownLatch(1);
        SourceProbeRoutes.bind(hostProxy((site, action, body) -> {
            if ("S2".equals(site) && "home".equals(action)) {
                s2Enter.countDown();
                try {
                    s2Release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                }
            }
            return alive;
        }, (site, webUrl, flag) -> new JSONObject()));

        clearState();
        Object task = newTask("t-inc", Arrays.asList("S1", "S2"), "alive");
        Thread th = new Thread(() -> invokeRunTask(task), "probe-test-task");
        th.setDaemon(true);
        th.start();
        check("S2 home 已进入阻塞", s2Enter.await(3, TimeUnit.SECONDS));
        boolean sawS1 = false;
        String partialFile = "";
        long deadline = System.currentTimeMillis() + 2500;
        while (System.currentTimeMillis() < deadline) {
            String file = DataPaths.read("source-probe.json");
            if (file != null && file.contains("\"S1\"")) {
                partialFile = file;
                sawS1 = true;
                break;
            }
            Thread.sleep(50);
        }
        check("S1 完成后在 S2 阻塞期间已增量落盘", sawS1);
        Map<String, JSONObject> results = results();
        check("S1 完成结果已进内存", results.containsKey("S1"));
        check("S2 未完成不在结果里", !results.containsKey("S2"));

        JSONObject state = invokeStateJson();
        check("running 指向当前任务", "t-inc".equals(state.optString("running", "")));
        JSONObject rt = state.optJSONObject("runningTask");
        check("state 提供 runningTask 明确当前任务信息",
                rt != null && "t-inc".equals(rt.optString("id", ""))
                        && rt.optInt("total", -1) == 2 && rt.optInt("finished", -1) == 1);

        s2Release.countDown();
        th.join(5000);
        check("任务结束后 completed", results.containsKey("S2"));
        check("任务结束后 running 置空", "".equals(invokeStateJson().optString("running", "?")));

        // 取消：S2 阻塞期间标记取消，返回后不得写入结果。
        final CountDownLatch cEnter = new CountDownLatch(1);
        final CountDownLatch cRelease = new CountDownLatch(1);
        SourceProbeRoutes.bind(hostProxy((site, action, body) -> {
            if ("S2".equals(site) && "home".equals(action)) {
                cEnter.countDown();
                try {
                    cRelease.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                }
            }
            return alive;
        }, (site, webUrl, flag) -> new JSONObject()));
        clearState();
        Object cancelTask = newTask("t-cancel", Arrays.asList("S1", "S2"), "alive");
        Thread ct = new Thread(() -> invokeRunTask(cancelTask), "probe-test-cancel");
        ct.setDaemon(true);
        ct.start();
        check("取消场景 S2 已阻塞", cEnter.await(3, TimeUnit.SECONDS));
        try {
            setField(cancelTask, "cancelled", true);
        } catch (NoSuchFieldException e) {
            setField(cancelTask, "cancelled", true);
        }
        cRelease.countDown();
        ct.join(5000);
        check("取消后不落 S2 结果", !results().containsKey("S2"));

        // clearState 与运行任务互斥：清理后晚到结果不覆盖已清状态与文件。
        final CountDownLatch xEnter = new CountDownLatch(1);
        final CountDownLatch xRelease = new CountDownLatch(1);
        SourceProbeRoutes.bind(hostProxy((site, action, body) -> {
            if ("S2".equals(site) && "home".equals(action)) {
                xEnter.countDown();
                try {
                    xRelease.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                }
            }
            return alive;
        }, (site, webUrl, flag) -> new JSONObject()));
        clearState();
        Object clearTask = newTask("t-clear", Arrays.asList("S1", "S2"), "alive");
        Thread xt = new Thread(() -> invokeRunTask(clearTask), "probe-test-clear");
        xt.setDaemon(true);
        xt.start();
        check("清理场景 S2 已阻塞", xEnter.await(3, TimeUnit.SECONDS));
        clearState();
        xRelease.countDown();
        xt.join(5000);
        check("clearState 后内存结果为空", results().isEmpty());
        check("clearState 后状态 total=0", invokeStateJson().optInt("total", -1) == 0);
        String afterClear = DataPaths.read("source-probe.json");
        check("clearState 后文件不含晚到结果",
                afterClear == null || (!afterClear.contains("S1") && !afterClear.contains("S2")));

        // P1-6 脱敏：隐藏源保留匿名稳定键与非身份统计，不泄露身份/明细。
        JSONArray checks = new JSONArray();
        checks.put(new JSONObject().put("id", "alive").put("ok", true).put("detail", "secret-site"));
        JSONObject raw = new JSONObject();
        raw.put("site", "hidden-site");
        raw.put("name", "私密源名");
        raw.put("ok", true);
        raw.put("depth", "full");
        raw.put("at", 123L);
        raw.put("ms", 45L);
        raw.put("scope", "full");
        raw.put("verified", true);
        raw.put("rounds", 2);
        raw.put("okRounds", 1);
        raw.put("unstable", true);
        raw.put("note", "复跑抖动：secret-site");
        raw.put("checks", checks);
        raw.put("problems", new JSONArray().put("private problem"));
        raw.put("play", new JSONObject().put("total", 3).put("checked", 2)
                .put("okCount", 2).put("failCount", 0).put("failed", new JSONArray())
                .put("limited", true).put("ms", 12L));
        raw.put("sample", new JSONObject().put("mode", "sample").put("tabId", "tid")
                .put("tabName", "秘密分类").put("vodId", "vid").put("vodName", "秘密剧名")
                .put("episodes", 9).put("lines", 2).put("tabs", new JSONArray().put("秘密"))
                .put("episodeName", "秘密集"));
        JSONObject masked = invokePublicResult(raw);
        check("脱敏 site 为空", masked.optString("site", "x").isEmpty());
        check("脱敏 name 为空", masked.optString("name", "x").isEmpty());
        check("脱敏保留 maskedKey 且稳定",
                !masked.optString("maskedKey", "").isEmpty()
                        && masked.optString("maskedKey").equals(invokePublicResult(raw).optString("maskedKey", "?")));
        check("脱敏 maskedKey 不暴露原 site",
                !masked.optString("maskedKey", "").contains("hidden"));
        check("脱敏保留 scope/verified/rounds/unstable/okRounds",
                "full".equals(masked.optString("scope", ""))
                        && masked.optBoolean("verified", false)
                        && masked.optInt("rounds", -1) == 2
                        && masked.optBoolean("unstable", false)
                        && masked.optInt("okRounds", -1) == 1);
        JSONObject mp = masked.optJSONObject("play");
        check("脱敏保留 play 统计", mp != null && mp.optInt("total", -1) == 3
                && mp.optInt("checked", -1) == 2 && mp.optBoolean("limited", false));
        check("脱敏 play 不含 failed 明细", mp != null && mp.optJSONArray("failed") == null);
        JSONObject ms = masked.optJSONObject("sample");
        check("脱敏保留 sample 统计但不含内容标识",
                ms != null && "sample".equals(ms.optString("mode", ""))
                        && ms.optInt("episodes", -1) == 9 && ms.optInt("lines", -1) == 2
                        && !ms.has("tabId") && !ms.has("tabName") && !ms.has("vodId")
                        && !ms.has("vodName") && !ms.has("episodeName") && !ms.has("tabs"));
        check("脱敏 checks/problems 清空", masked.optJSONArray("checks") != null
                && masked.optJSONArray("checks").length() == 0
                && masked.optJSONArray("problems") != null
                && masked.optJSONArray("problems").length() == 0);
        check("脱敏 note 不含源标识", !masked.optString("note", "").contains("secret-site"));
        check("脱敏明文不出现私密串", !masked.toString().contains("秘密")
                && !masked.toString().contains("hidden-site"));
    }

    // ------------------------------------------------------------ 测试基础设施

    private interface Responder {
        String respond(String site, String action, String body) throws Exception;
    }

    private interface Parser {
        JSONObject parse(String site, String webUrl, String flag) throws Exception;
    }

    private static SourceProbeRoutes.Host hostProxy(final Responder responder, final Parser parser) {
        InvocationHandler ih = new InvocationHandler() {
            @Override
            public Object invoke(Object proxy, Method method, Object[] a) throws Throwable {
                String n = method.getName();
                if ("call".equals(n) || "callProbe".equals(n)) {
                    return responder.respond((String) a[0], (String) a[1], (String) a[2]);
                }
                if ("parseForProbe".equals(n)) {
                    return parser.parse((String) a[0], (String) a[1], (String) a[2]);
                }
                return defaultHostMethod(method, a);
            }
        };
        return (SourceProbeRoutes.Host) Proxy.newProxyInstance(
                SourceProbeRoutes.class.getClassLoader(),
                new Class[]{SourceProbeRoutes.Host.class}, ih);
    }

    private static Object defaultHostMethod(Method method, Object[] a) {
        String n = method.getName();
        if ("siteKeys".equals(n) || "allSiteKeys".equals(n)) {
            return Arrays.asList("S", "S1", "S2", "siteA");
        }
        if ("isHidden".equals(n)) return a != null && a.length == 1 && "hidden-site".equals(a[0]);
        if ("siteName".equals(n)) return "name-" + (a == null || a.length == 0 ? "" : a[0]);
        if ("toString".equals(n)) return "test-host";
        if ("hashCode".equals(n)) return System.identityHashCode(method);
        if ("equals".equals(n)) return a != null && a.length == 1 && a[0] != null;
        return null;
    }

    private static JSONObject invokeProbe(String method, String url, String header) throws Exception {
        Method m = SourceProbeRoutes.class.getDeclaredMethod(method, String.class, String.class);
        m.setAccessible(true);
        return (JSONObject) m.invoke(null, url, header);
    }

    private static Object invokeProbeMethod(String method, Class<?>[] sig, Object... args) throws Exception {
        Method m = SourceProbeRoutes.class.getDeclaredMethod(method, sig);
        m.setAccessible(true);
        return m.invoke(null, args);
    }

    private static JSONObject invokeJudgePlay(String site, String flag, String epUrl) throws Exception {
        Method m = SourceProbeRoutes.class.getDeclaredMethod("judgePlay",
                String.class, String.class, String.class);
        m.setAccessible(true);
        return (JSONObject) m.invoke(null, site, flag, epUrl);
    }

    private static JSONObject invokeStateJson() throws Exception {
        Method m = SourceProbeRoutes.class.getDeclaredMethod("stateJson");
        m.setAccessible(true);
        return (JSONObject) m.invoke(null);
    }

    private static void clearState() throws Exception {
        Method m = SourceProbeRoutes.class.getDeclaredMethod("clearState");
        m.setAccessible(true);
        m.invoke(null);
    }

    private static JSONObject invokePublicResult(JSONObject raw) throws Exception {
        Method m = SourceProbeRoutes.class.getDeclaredMethod("publicResult", JSONObject.class);
        m.setAccessible(true);
        return (JSONObject) m.invoke(null, raw);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, JSONObject> results() throws Exception {
        Field f = SourceProbeRoutes.class.getDeclaredField("RESULTS");
        f.setAccessible(true);
        return (Map<String, JSONObject>) f.get(null);
    }

    private static Object newTask(String id, List<String> sites, String depth) throws Exception {
        Class<?> tc = Class.forName("routes.SourceProbeRoutes$Task");
        long gen = 0L;
        try {
            Field g = SourceProbeRoutes.class.getDeclaredField("STATE_GEN");
            g.setAccessible(true);
            gen = g.getLong(null);
        } catch (NoSuchFieldException ignored) {
        }
        Constructor<?> ctor = null;
        for (Constructor<?> c : tc.getDeclaredConstructors()) {
            if (c.getParameterCount() == 6 || c.getParameterCount() == 7) ctor = c;
        }
        if (ctor == null) throw new IllegalStateException("Task constructor not found");
        ctor.setAccessible(true);
        if (ctor.getParameterCount() == 6) {
            return ctor.newInstance(id, sites, depth, 0, 1, 1);
        }
        return ctor.newInstance(id, sites, depth, 0, 1, 1, gen);
    }

    private static void invokeRunTask(Object task) {
        try {
            Method m = SourceProbeRoutes.class.getDeclaredMethod("runTask",
                    Class.forName("routes.SourceProbeRoutes$Task"));
            m.setAccessible(true);
            m.invoke(null, task);
        } catch (Throwable t) {
            t.printStackTrace();
        }
    }

    private static boolean hasFailedCheck(JSONObject r) {
        JSONArray cs = r.optJSONArray("checks");
        if (cs == null) return false;
        for (int i = 0; i < cs.length(); i++) {
            JSONObject c = cs.optJSONObject(i);
            if (c != null && !c.optBoolean("ok", true)) return true;
        }
        return false;
    }

    private static void setField(Object o, String name, Object value) throws Exception {
        Field f = o.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(o, value);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> nativeMap() throws Exception {
        Field f = Class.forName("sources.NativeSources").getDeclaredField("MAP");
        f.setAccessible(true);
        return (Map<String, Object>) f.get(null);
    }

    private static synchronized void startServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newFixedThreadPool(12, r -> {
            Thread t = new Thread(r, "probe-test-http");
            t.setDaemon(true);
            return t;
        }));
        server.createContext("/", SourceProbePlaybackSelfTest::handleHttp);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static void stopServer() {
        if (server != null) server.stop(0);
    }

    private static void handleHttp(HttpExchange ex) throws java.io.IOException {
        String path = ex.getRequestURI().getPath();
        try {
            switch (path) {
                case "/media":
                case "/seg":
                    send(ex, 200, "application/octet-stream", "1234567890".getBytes(StandardCharsets.UTF_8));
                    return;
                case "/img-dead":
                    send(ex, 404, "text/plain", "no".getBytes(StandardCharsets.UTF_8));
                    return;
                case "/empty":
                    send(ex, 200, "video/mp2t", new byte[0]);
                    return;
                case "/html":
                case "/page.html":
                    send(ex, 200, "text/html", "<html>no</html>".getBytes(StandardCharsets.UTF_8));
                    return;
                case "/json":
                    send(ex, 200, "application/json", "{\"code\":0}".getBytes(StandardCharsets.UTF_8));
                    return;
                case "/text":
                    send(ex, 200, "text/plain", "hello".getBytes(StandardCharsets.UTF_8));
                    return;
                case "/redir":
                    redirect(ex, base + "/media");
                    return;
                case "/redir-dead":
                    redirect(ex, base + "/missing");
                    return;
                case "/redir-loop":
                    redirect(ex, base + "/redir-loop");
                    return;
                case "/redir-noloc":
                    ex.sendResponseHeaders(302, -1);
                    ex.close();
                    return;
                case "/redir-private":
                    redirect(ex, "http://10.0.0.1/private");
                    return;
                case "/m3u8-bom":
                    send(ex, 200, "application/vnd.apple.mpegurl", utf8(
                            "\uFEFF#EXTM3U\n#EXTINF:1,\n" + base + "/seg"));
                    return;
                case "/m3u8-ws":
                    send(ex, 200, "application/vnd.apple.mpegurl", utf8(
                            "  \n\t#EXTM3U\n#EXTINF:1,\n" + base + "/seg"));
                    return;
                case "/m3u8-empty":
                    send(ex, 200, "application/vnd.apple.mpegurl", new byte[0]);
                    return;
                case "/m3u8-json":
                    send(ex, 200, "application/vnd.apple.mpegurl", utf8("{\"x\":1}"));
                    return;
                case "/m3u8-text":
                    send(ex, 200, "application/vnd.apple.mpegurl", utf8("plain text"));
                    return;
                case "/m3u8-badseg":
                    send(ex, 200, "application/vnd.apple.mpegurl", utf8(
                            "#EXTM3U\n#EXTINF:1,\n" + base + "/empty"));
                    return;
                case "/m3u8-taildead":
                    send(ex, 200, "application/vnd.apple.mpegurl", utf8(
                            "#EXTM3U\n#EXTINF:1,\n" + base + "/seg"
                                    + "\n#EXTINF:1,\n" + base + "/seg"
                                    + "\n#EXTINF:1,\n" + base + "/missing"));
                    return;
                case "/master-good":
                    send(ex, 200, "application/vnd.apple.mpegurl", utf8(
                            "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\n" + base + "/variant-good"));
                    return;
                case "/variant-good":
                    send(ex, 200, "application/vnd.apple.mpegurl", utf8(
                            "#EXTM3U\n#EXTINF:1,\n" + base + "/seg"));
                    return;
                case "/master-bad":
                    send(ex, 200, "application/vnd.apple.mpegurl", utf8(
                            "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\n" + base + "/variant-bad"));
                    return;
                case "/variant-bad":
                    send(ex, 200, "application/vnd.apple.mpegurl", utf8(
                            "#EXTM3U\n#EXTINF:1,\n" + base + "/empty"));
                    return;
                case "/master-loop":
                    send(ex, 200, "application/vnd.apple.mpegurl", utf8(
                            "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\n" + base + "/master-loop"));
                    return;
                case "/slow":
                    try {
                        Thread.sleep(4500);
                    } catch (InterruptedException ignored) {
                    }
                    send(ex, 200, "application/octet-stream", utf8("abc"));
                    return;
                case "/hdr-check": {
                    String x = ex.getRequestHeaders().getFirst("X-Custom");
                    String range = ex.getRequestHeaders().getFirst("Range");
                    String ua = ex.getRequestHeaders().getFirst("User-Agent");
                    boolean ok = "abc".equals(x) && range != null && range.startsWith("bytes=0-65535")
                            && "TestUA".equals(ua);
                    send(ex, ok ? 200 : 403, "application/octet-stream",
                            utf8(ok ? "media" : "bad headers"));
                    return;
                }
                case "/page-needs-parse":
                    send(ex, 200, "text/html", utf8("<html>player</html>"));
                    return;
                case "/sniff-page":
                    send(ex, 200, "text/html", utf8(
                            "<script>player_aaaa={\"url\":\"" + base + "/media.m3u8\"}</script>"));
                    return;
                case "/media.m3u8":
                    send(ex, 200, "application/vnd.apple.mpegurl", utf8(
                            "#EXTM3U\n#EXTINF:1,\n" + base + "/seg"));
                    return;
                case "/line-ok.m3u8":
                    send(ex, 200, "application/vnd.apple.mpegurl", utf8(
                            "#EXTM3U\n#EXTINF:1,\n" + base + "/seg"));
                    return;
                case "/line-dead.m3u8":
                    send(ex, 200, "application/vnd.apple.mpegurl", utf8(
                            "#EXTM3U\n#EXTINF:1,\n" + base + "/missing"));
                    return;
                case "/line-page":
                    send(ex, 200, "text/html", utf8("<!DOCTYPE html><html>player</html>"));
                    return;
                default:
                    send(ex, 404, "text/plain", utf8("missing"));
            }
        } catch (Exception e) {
            try {
                send(ex, 500, "text/plain", utf8("err"));
            } catch (Exception ignored) {
            }
        }
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static void send(HttpExchange ex, int code, String ct, byte[] body) throws java.io.IOException {
        if (ct != null) ex.getResponseHeaders().set("Content-Type", ct);
        if (body == null || body.length == 0) {
            ex.sendResponseHeaders(code, -1);
        } else {
            ex.sendResponseHeaders(code, body.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(body);
            }
        }
        ex.close();
    }

    private static void redirect(HttpExchange ex, String location) throws java.io.IOException {
        ex.getResponseHeaders().set("Location", location);
        ex.sendResponseHeaders(302, -1);
        ex.close();
    }

    private static void check(String name, boolean ok) {
        if (ok) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL " + name);
        }
    }
}
