package routes;

import platform.HttpExchange;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.security.MessageDigest;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeoutException;

/**
 * 弹幕域路由：搜索/列表/预取/XML（Fongmi 协议）+ 多源抓取与三层缓存。
 *
 * <p><b>为什么能干净搬出</b>（判据照 CacheRoutes）：本域只依赖
 * core.VideoCache（弹幕磁盘目录与配额，已是独立类）、core.DataPaths、
 * core.Trace 和无状态 HTTP 小工具，<b>不碰</b>站点注册表（SITES/API/EXT）、
 * 不碰鉴权（鉴权在 handle() 入口统一做过了）。域名自有的运行时状态
 * （六个内存 TtlCache、源/主机冷却表、in-flight 去重、负缓存 ThreadLocal、
 * 弹幕总数与抓取上限）全部随域迁进来，不再留在主类。
 *
 * <p><b>bind(Host) 回调解耦</b>（照 HealthRoutes/SourceProbeRoutes 的既有模式）：
 * 本类需要少量主类仍持有的公共设施——policy 快照、config.sites 表、
 * DoH 出站（openStream/idnUrl）、共享突发线程池（burstSubmit）。这些经
 * {@link Host} 在启动时注入，routes 不得 import ApiServer（机检规则）。
 *
 * <p><b>路由位置敏感</b>：5 个显式端点的 equals 路由表项仍在 ApiServer 的
 * 显式 equals 路由表里（AGENTS §4.3 三层顺序不变），这里只放处理逻辑。
 */
public final class DanmakuRoutes {

    private DanmakuRoutes() {
    }

    /** 核心注册表向弹幕域暴露的最小接口（与 SourceProbeRoutes.Host 同一套路）。 */
    public interface Host {
        /** policy.json 的进程内快照（与主类 loadPolicy() 同一对象）。 */
        JSONObject policy();

        /** config.sites.json 的 5 秒快照（弹幕域只读 danmaku 字段）。 */
        JSONObject configTables();

        /** 强制 DoH 的出站连接（与主类 openStream 同一实现）。 */
        HttpURLConnection openStream(String url, String referer, String ua, boolean forceDoh) throws IOException;

        /** IDN 转写（与主类 idnUrl 同一实现）。 */
        String idnUrl(String url);

        /** 共享短任务线程池（与主类 burstSubmit 同一实现，池不能复刻）。 */
        <T> Future<T> burst(Semaphore gate, Callable<T> task);

        /** 共享 12 线程池（与主类 POOL 同一实例；弹幕后台补全/预取提交用）。 */
        java.util.concurrent.ExecutorService pool();

        /** JSON 响应（与主类 sendJson 同一实现：applyCors + no-store + >1KB gzip）。 */
        void sendJson(HttpExchange ex, int code, String body) throws IOException;

        /** 文本响应（与主类 sendText 同一实现：applyCors + no-store + >1KB gzip）。 */
        void sendText(HttpExchange ex, int code, String body, String type) throws IOException;
    }

    private static volatile Host host;

    /** 由 ApiServer 在启动时注入一次。 */
    public static void bind(Host h) {
        host = h;
    }

    // ---------------------------------------------------------------- 主类设施转发

    private static JSONObject loadPolicy() {
        return host.policy();
    }

    private static JSONObject configTables() {
        return host.configTables();
    }

    private static HttpURLConnection openStream(String url, String referer, String ua, boolean forceDoh) throws IOException {
        return host.openStream(url, referer, ua, forceDoh);
    }

    private static String idnUrl(String url) {
        return host.idnUrl(url);
    }

    private static <T> Future<T> burstSubmit(Semaphore gate, Callable<T> task) {
        return host.burst(gate, task);
    }

    private static java.util.concurrent.ExecutorService pool() {
        return host.pool();
    }

    private static void sendJson(HttpExchange ex, int code, String body) throws IOException {
        host.sendJson(ex, code, body);
    }

    private static void sendText(HttpExchange ex, int code, String body, String type) throws IOException {
        host.sendText(ex, code, body, type);
    }

    // ---------------------------------------------------------------- 对主类的公共入口

    /** 片库缓存完成后的弹幕预取（原 ApiServer 里的 VideoCache 预取 lambda，逻辑原样搬入）。 */
    public static void prefetchForVideoCache(String vodName, String ep) {
        String clean = cleanName(vodName);
        int epNo;
        try {
            epNo = parseEpisodeNo(ep);
        } catch (Exception e) {
            epNo = 1;
        }
        String xml = fetchDanmakuAuto(clean, epNo);
        System.out.println("[cache] 弹幕预取 " + clean + " 第" + epNo + "集 → "
                + countTags(xml) + " 条");
    }

    /** 诊断面板要看的弹幕内存缓存条数（原 DANMAKU_CACHE.size()）。 */
    public static int memCacheEntries() {
        return DANMAKU_CACHE.size();
    }

    /** 弹幕内存缓存字符数（UTF-16 下约 2 字节/字符）。 */
    public static long memCacheChars() {
        return DANMAKU_CACHE.chars();
    }

    // ---------------------------------------------------------------- 弹幕域

    /** 是否配置了外部弹幕 API（policy.json 的 danmakuApi 或 MEOW_DANMAKU_API）。 */
    public static boolean danmakuApiConfigured() {
        String env = System.getenv("MEOW_DANMAKU_API");
        if (env != null && !env.trim().isEmpty()) return true;
        String p = loadPolicy().optString("danmakuApi", "");
        return !p.trim().isEmpty();
    }
    // ---------------------------------------------------------------- danmaku

    /**
     * 弹幕源的显示名（对齐影视仓/肥猫界面的中文昵称）。
     * 肥猫在 {@code merge/p016q/C0151t.java} 里硬编码了这 6 个 Tab 名，
     * 我们这里做「id → 中文名」映射，同时允许动态源（danmu_api 的 from xxx）透传。
     */
    private static final Map<String, String> DANMAKU_LABELS = new LinkedHashMap<>();
    static {
        DANMAKU_LABELS.put("iqiyi", "爱爱");
        DANMAKU_LABELS.put("qiyi", "爱爱");
        DANMAKU_LABELS.put("tencent", "腾疼");
        DANMAKU_LABELS.put("qq", "腾疼");
        DANMAKU_LABELS.put("youku", "悠悠");
        DANMAKU_LABELS.put("bilibili", "哔哔");
        DANMAKU_LABELS.put("bilibili1", "哔哔");
        DANMAKU_LABELS.put("mango", "茫茫");
        DANMAKU_LABELS.put("imgo", "茫茫");
        DANMAKU_LABELS.put("migu", "咪咕");
        DANMAKU_LABELS.put("sohu", "搜狐");
        DANMAKU_LABELS.put("leshi", "乐视");
        DANMAKU_LABELS.put("xigua", "西瓜");
        DANMAKU_LABELS.put("renren", "人人");
        DANMAKU_LABELS.put("hanjutv", "韩剧");
        DANMAKU_LABELS.put("bahamut", "巴哈");
        DANMAKU_LABELS.put("dandan", "弹弹");
        DANMAKU_LABELS.put("animeko", "Animeko");
        DANMAKU_LABELS.put("360", "采集站");
        DANMAKU_LABELS.put("cms", "采集站");
        DANMAKU_LABELS.put("danmu_api", "自建");
        DANMAKU_LABELS.put("aggregator", "聚合");
    }

    private static String danmakuLabel(String source) {
        if (source == null) return "其他";
        return DANMAKU_LABELS.getOrDefault(source.toLowerCase(), source);
    }

    /**
     * 弹幕源优先级。数值越小越先尝试；同优先级并发。
     *
     * <p>顺序依据 2026-10-21 实测：
     * <ol>
     *   <li><b>iqiyi</b> —— 官方 Bullet 链路实测 26104 条，最稳</li>
     *   <li><b>tencent</b> —— {@code MbSearchHttp} 实测 200/15 条，可用</li>
     *   <li><b>danmu_api</b> —— 用户自建（policy.json 的 danmakuApi），覆盖面广</li>
     *   <li><b>aggregator</b> —— 肥猫联盟 6 域名（已大面积失效，仅作兜底）</li>
     * </ol>
     * youku / bilibili 需要 cookie，实测返回空；采集站 {@code vs.okcdn100.top} 已 404。
     * 这几个留着开关但默认关闭，等有 cookie 方案再打开。
     */
    private static final String[] DANMAKU_PRIORITY = {"iqiyi", "tencent", "danmu_api", "aggregator"};

    /**
     * 弹幕搜索 + 自动抓取的统一入口（手动兜底）。
     *
     * <p>GET /api/proxy/danmaku/search?name=xxx&amp;episode=1
     * <pre>
     * { "name": "我不是大师",
     *   "sources": [{"id":"iqiyi","label":"爱爱","count":24}, ...],
     *   "items": [ {"name":"...第1集...","url":"/api/proxy/danmaku/xml?id=iqiyi:4255991179147000:1",
     *               "source":"iqiyi","label":"爱爱","episode":1,"host":"..."} ] }
     * </pre>
     * 排序：先按 episode 数值，再按 source 优先级，保证「第1集/第2集/…/第10集」自然递增。
     */
    /**
     * 固定胶囊顺序（对齐影视仓/肥猫的 6 个 Tab）。
     *
     * <p>无论本次搜索是否命中，前端都按这个顺序渲染胶囊；
     * 未命中的显示 0 并在点击后是空列表，这样胶囊位置不会跳动。
     * 额外抓到的平台追加在后面。
     */
    private static final String[] DANMAKU_FIXED_LABELS = {
            "采集站", "爱爱", "腾疼", "悠悠", "哔哔", "茫茫"
    };

    /**
     * 手动搜索结果短缓存（5 分钟）：同一片名反复开面板/切胶囊时不重复打三家。
     *
     * <p>缓存的是**完整响应 JSON**（含固定胶囊与截断后的 items），
     * 所以命中后「胶囊数字 == 能翻到的条数」这条不变量仍然成立。
     */
    private static final TtlCache DANMAKU_SEARCH_CACHE = new TtlCache(32, 4_000_000L);

    /**
     * 弹弹play 三段式的**前两段**缓存（2026-11-27）。
     *
     * <p>为什么必须缓存：danmu_api 自带限流 {@code RATE_LIMIT_MAX_REQUESTS=3}
     * （默认 1 分钟最多 3 次请求）。而我们取一集弹幕正好要打三次：
     * <pre>
     *   /api/v2/search/anime?keyword=…   → animeId
     *   /api/v2/bangumi/{animeId}        → episodeId
     *   /api/v2/comment/{episodeId}      → XML
     * </pre>
     * 也就是说**一集就把额度用光**，用户切到第二集立刻被限流 → 聚合源返回空 →
     * 首屏只能退回 iqiyi 的几十条，12 秒后的复查也拿不到全量。
     * 实测（.34）：三体 ep1 拿到 43,507 条，紧接着 ep2 只有 24 条。
     *
     * <p>前两段的结果对同一部剧是稳定的（animeId 不变、episodes 列表不变），
     * 缓存后每集只剩 1 次 comment 请求，连续切集才不会被自己打限流。
     * 30 分钟与弹幕缓存同寿命足够：追剧期间不会跨集变 animeId。
     */
    private static final TtlCache DM_ANIME_CACHE = new TtlCache(64, 2_000_000L);
    private static final TtlCache DM_BANGUMI_CACHE = new TtlCache(64, 2_000_000L);

    public static void handleDanmakuSearch(HttpExchange ex) throws Exception {
        Map<String, String> q = Api.query(ex);
        String name = q.getOrDefault("name", "").trim();
        if (name.isEmpty()) {
            sendJson(ex, 200, "{\"items\":[],\"sources\":[],\"fixed\":[]}");
            return;
        }
        String clean = cleanName(name);
        /*
         * 搜索源与播放源分开：policy.danmakuApi 可能是 meow 后端的
         * /api/proxy/danmaku（播放 XML），手动搜索需要 JSON 候选，不能混用。
         * 缓存键带上源集合的指纹：node 模块起来/换后端/改 policy 后旧缓存自动失效。
         */
        String[] searchHosts = danmakuSearchHosts();
        String searchCacheKey = "dms|" + clean + "|"
                + Integer.toHexString(java.util.Arrays.toString(searchHosts).hashCode());
        boolean searchFresh = "1".equals(q.getOrDefault("fresh", ""));
        if (!searchFresh) {
            String cachedJson = DANMAKU_SEARCH_CACHE.get(searchCacheKey);
            if (cachedJson != null) {
                sendText(ex, 200, cachedJson, "application/json; charset=utf-8");
                return;
            }
        }
        List<JSONObject> items = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();

        // 1) danmu_api / 聚合站 → via=aggregator
        //
        // 【性能】原先串行轮询 7 个 host、每个 8s 超时 → 最坏 56s。
        // 实测用户自建 danmu_api 5ms 就返回 200+ 条，但后面 6 个社区镜像
        // （vercel.junce.* 等）多为死域名，每个都要等满超时，导致总耗时 8s+。
        //
        // 改为：并发轮询 + 单 host 超时降到 3s + **谁先回非空用谁**。
        // 不能再按提交顺序 Future.get()：第一个慢/XML 的远端会把本机 0.1s 的
        // danmu_api 饿死（2026-12-12 投影仪实测，见 pollAggregators 注释）。
        List<JSONObject> aggregated = pollAggregators(searchHosts, clean, 4_000);
        for (JSONObject o : aggregated) {
            o.put("via", "aggregator");
            if (seen.add("aggregator|" + o.optString("source") + "|" + o.optString("name"))) {
                items.add(o);
            }
        }

        // 2) 官方 API 直连 → via=direct
        for (JSONObject o : searchOfficialSources(clean)) {
            o.put("via", "direct");
            if (seen.add("direct|" + o.optString("source") + "|" + o.optString("name"))) {
                items.add(o);
            }
        }

        // 3) 排序：episode 升序 → via(direct 先) → 源优先级 → name
        items.sort((a, b) -> {
            int ea = a.optInt("episode", 9999), eb = b.optInt("episode", 9999);
            if (ea != eb) return Integer.compare(ea, eb);
            int va = "direct".equals(a.optString("via")) ? 0 : 1;
            int vb = "direct".equals(b.optString("via")) ? 0 : 1;
            if (va != vb) return Integer.compare(va, vb);
            int pa = sourcePriority(a.optString("source")), pb = sourcePriority(b.optString("source"));
            if (pa != pb) return Integer.compare(pa, pb);
            return a.optString("name").compareTo(b.optString("name"));
        });

        // 4) 上限 3000（原 40 → 200 → 600 都曾白丢候选）
        //
        // 【2026-11-04 用户报「总数 197 只能滚动到 52」的真因】
        // 计数（下面第 5 步）原来遍历的是**未截断**的 items，而返回给前端的是
        // 截断后的 arr。实测一部剧：direct 130 + aggregator 197 = 327 条，
        // arr 只留 200 条（排序后 direct 优先，aggregator 只剩 52 条），
        // 于是胶囊写着「腾疼 197」，点进去只能翻到 52 条 —— 数字和内容对不上。
        // 现在：上限抬到 600（327 条约 60KB，局域网可接受），并且
        // **计数改成遍历截断后的 arr**，任何情况下「胶囊数字 == 能翻到的条数」。
        /*
         * 3000 是"长番兜底"而不是随意数字：海贼王/柯南这类 1000+ 集的，
         * 按集数升序排完截到 200/600 会把用户正在看的那一集（比如第 900 集）
         * 直接切掉 —— 用户在前端翻到底也找不到自己那一集。
         * 1100 条的 JSON 约 220KB，局域网一次拉完约 0.2s，可以接受。
         */
        // 3.5) 同平台同集去重：direct 已覆盖时丢掉 aggregator 的重复候选
        items = dedupeDanmakuCandidates(items);
        int cap = Math.min(items.size(), 3000);
        JSONArray arr = new JSONArray();
        for (int i = 0; i < cap; i++) arr.put(items.get(i));

        // 5) 分组：同一 label 下按 via 拆成 direct / aggregator 两路，
        //    前端用不同颜色区分，数据不混。
        //    ★ 必须数 arr（截断后）而不是 items，否则数字会大于实际可翻条数。
        Map<String, int[]> counts = new LinkedHashMap<>();
        for (String lb : DANMAKU_FIXED_LABELS) counts.put(lb, new int[2]);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.getJSONObject(i);
            int[] c = counts.computeIfAbsent(o.optString("label"), k -> new int[2]);
            if ("direct".equals(o.optString("via"))) c[0]++;
            else c[1]++;
        }
        JSONArray srcArr = new JSONArray();
        int aggregatorTotal = 0;
        for (Map.Entry<String, int[]> e : counts.entrySet()) {
            int d = e.getValue()[0], a = e.getValue()[1];
            aggregatorTotal += a;
            if (d + a == 0) continue;   // 无命中的固定胶囊由前端补 0
            srcArr.put(new JSONObject()
                    .put("label", e.getKey())
                    .put("count", d + a)
                    .put("direct", d)
                    .put("aggregator", a));
        }
        JSONArray fixedArr = new JSONArray();
        for (String lb : DANMAKU_FIXED_LABELS) fixedArr.put(lb);

        String payload = new JSONObject()
                .put("name", clean)
                .put("fixed", fixedArr)
                .put("sources", srcArr)
                .put("items", arr)
                .toString();
        /*
         * 聚合为 0 只缓存 30 秒（正常 5 分钟）。
         *
         * 踩过（2026-12-12 投影仪实测）：第一次手动搜索时 node 里的 danmu_api
         * 还没起来（或远端 XML host 吃掉轮询预算），聚合结果为 0；原来无条件
         * 缓存 5 分钟，用户之后每次搜都命中这条空聚合，表现是「只有直连」。
         * 空结果短缓存既不让一次失败冻住面板，也不至于每次刷新都打源。
         */
        long ttl = aggregatorTotal > 0 ? 5 * 60_000L : 30_000L;
        DANMAKU_SEARCH_CACHE.put(searchCacheKey, payload, ttl);
        sendText(ex, 200, payload, "application/json; charset=utf-8");
    }

    /** 源的尝试优先级（数字小的先）。 */
    private static int sourcePriority(String source) {
        if (source == null) return 99;
        for (int i = 0; i < DANMAKU_PRIORITY.length; i++) {
            if (DANMAKU_PRIORITY[i].equalsIgnoreCase(source)) return i;
        }
        return 50;
    }

    /**
     * 搜索聚合站（danmu_api / 肥猫联盟域名兼容形态），返回结构化候选。
     * 从 name 里的 {@code from xxx} 解析真实平台，映射成中文 label。
     */
    /**
     * 并发轮询多个聚合 host，返回**最先返回的非空**结果。
     *
     * <p>为什么并发：用户自建 danmu_api 通常 5ms 返回，而内置兜底里
     * 多个社区镜像已是死域名，串行会把它们的超时累加到用户身上。
     *
     * <p>★ 为什么不能按提交顺序 Future.get()（2026-12-12 投影仪实测）：
     * policy.danmakuApi 里可能留着旧的远端后端播放地址（返回 2.4MB XML），
     * 它排在列表前面；按顺序等它会把后面 0.1s 就返回的本机 danmu_api
     * 一起拖到超时，表现为「手动搜索永远只有直连」。改成 CompletionService，
     * 谁先回非空用谁，慢 host 不再饿死快 host。
     */
    private static List<JSONObject> pollAggregators(String[] hosts, String clean, int timeout) {
        List<JSONObject> out = new ArrayList<>();
        if (hosts == null || hosts.length == 0) return out;

        int perHost = Math.max(1_000, Math.min(timeout, 3_000));
        java.util.concurrent.ExecutorCompletionService<List<JSONObject>> cs =
                new java.util.concurrent.ExecutorCompletionService<>(pool());
        List<java.util.concurrent.Future<List<JSONObject>>> fs = new ArrayList<>();
        for (String h : hosts) {
            fs.add(cs.submit(() -> {
                try {
                    return searchAggregator(h, clean, perHost);
                } catch (Throwable t) {
                    core.LogBuffer.warn("danmaku",
                            "聚合源失败 " + core.LogBuffer.scrub(h) + "：" + t);
                    return new ArrayList<JSONObject>();
                }
            }));
        }

        long deadline = System.currentTimeMillis() + timeout + 500L;
        int done = 0;
        while (done < fs.size()) {
            long left = deadline - System.currentTimeMillis();
            if (left <= 0) break;
            java.util.concurrent.Future<List<JSONObject>> f;
            try {
                f = cs.poll(left, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
            if (f == null) break;
            done++;
            try {
                List<JSONObject> r = f.get();
                if (r != null && !r.isEmpty()) {
                    out.addAll(r);
                    // 首个结果足够多 → 不再等剩下的（候选高度重叠）
                    if (out.size() >= 3) break;
                }
            } catch (Exception ignored) {
            }
        }
        // 未完成的请求取消，别继续占 POOL 线程；HTTP 读不一定立刻中断，但不再等
        for (java.util.concurrent.Future<List<JSONObject>> f : fs) {
            if (!f.isDone()) f.cancel(true);
        }
        return out;
    }

    private static List<JSONObject> searchAggregator(String host, String clean, int timeout) throws Exception {
        List<JSONObject> out = new ArrayList<>();
        String searchUrl = danmakuUrl(host, URLEncoder.encode(clean, "UTF-8"), "1", "json");
        String find = fetchText(searchUrl, timeout);
        if (find == null || !find.trim().startsWith("[")) return out;
        JSONArray arr = new JSONArray(find);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String u = o.optString("url", "");
            String n = o.optString("name", "第" + (i + 1) + "集");
            if (u.isEmpty()) continue;
            String src = parseSourceFromName(n);
            out.add(new JSONObject()
                    .put("name", n)
                    .put("url", u)
                    .put("source", src)
                    .put("label", danmakuLabel(src))
                    .put("episode", parseEpisodeFromName(n))
                    // 上/中/下分段（综艺一期拆两集）：去重键与自动匹配都要用它，
                    // 否则「第1期 上」和「第1期 下」会被当成同一集只剩一条（2026-11-29）
                    .put("part", parseEpisodePart(n))
                    .put("host", host));
        }
        return out;
    }

    /** 从「...from iqiyi - 【qiyi】 第1集」里解析出 iqiyi。 */
    private static String parseSourceFromName(String name) {
        if (name == null) return "aggregator";
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("from\\s+([a-zA-Z0-9]+)", java.util.regex.Pattern.CASE_INSENSITIVE)
                .matcher(name);
        if (m.find()) return m.group(1).toLowerCase();
        java.util.regex.Matcher b = java.util.regex.Pattern.compile("【([^】]+)】").matcher(name);
        if (b.find()) return b.group(1).toLowerCase();
        return "aggregator";
    }

    /** 从「第12集」「第 3 期」里解析出 12 / 3；解析不到返回 9999（排最后）。 */
    private static int parseEpisodeFromName(String name) {
        if (name == null) return 9999;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("第\\s*(\\d+)\\s*[集期话回]").matcher(name);
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(1));
            } catch (Exception ignored) {
            }
        }
        // 「EP12」「E12」
        java.util.regex.Matcher e = java.util.regex.Pattern
                .compile("(?:EP|E)\\s*(\\d+)", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(name);
        if (e.find()) {
            try {
                return Integer.parseInt(e.group(1));
            } catch (Exception ignored) {
            }
        }
        return 9999;
    }

    /**
     * 从集名里解析「上/中/下」分段（综艺一期拆两集的形态）。
     *
     * <p>为什么需要：一期拆两集时，两个候选的集号完全一样（都是第 N 期），
     * 只靠集号会把「下」当成「上」的重复去重掉、自动抓取也永远命中的是同一条。
     * 分段是集号的**第二维**。认三种写法：「第X期 下」「第X期（下）」「第X期【下】」、
     * 结尾孤立的「上/中/下」，以及「上期/下期」这种前置写法；不认句子中间
     * 出现的单字（"上线"这类会误伤）。
     */
    static String parseEpisodePart(String name) {
        if (name == null) return "";
        String s = name.trim();
        /*
         * ★ 「期X」紧贴形态（2026-11-29 用户实操「后会友期」）：
         *   「【imgo】 第3期上：话需讲清楚 2026-10-29期」——上下字样紧贴期号、
         *   后面还有副标题和日期，末尾/括号规则都命不中 → part 全空 →
         *   同一个第 N 期 的上/下解析成同一条去重键，「下」被当重复吃掉，
         *   用户看到的就是"每期只有上集弹幕"。这条规则只对「期」放宽
         *   （「集/话」保持严格，避免「第5集：上京城」这类副标题误伤）。
         *
         * ★ 前瞻排除 CJK 汉字（2026-11-29 收紧）：分段字后面必须是分隔符/
         *   结束/数字（如「期上：」「期下 2026-…」「期上」结尾）。否则
         *   「暑期上映」「学期中」这类普通词语会被误判成分段，去重键被污染
         *   （多留候选，不丢内容——方向安全，但没必要）。英文/数字后缀不排
         *    （「期上EP1」这类写法要认）。
         */
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("期\\s*([上中下])(?![上下中\\u4e00-\\u9fff])").matcher(s);
        if (m.find()) return m.group(1);
        // 「期」后面跟分段且在末尾：「第X期 下」「第X期：下」
        m = java.util.regex.Pattern
                .compile("期\\s*[:\\-—]?\\s*([上中下])\\s*$").matcher(s);
        if (m.find()) return m.group(1);
        // 括号/方括号里的分段：「第X期（下）」「第X期[下]」「（下）」
        m = java.util.regex.Pattern
                .compile("[（(【\\[](上|中|下)[）)】\\]]").matcher(s);
        if (m.find()) return m.group(1);
        // 前置写法：「上期」「下期」
        m = java.util.regex.Pattern.compile("^([上中下])期").matcher(s);
        if (m.find()) return m.group(1);
        // 结尾孤立的分段：「… 第1期 下」以外的「… 下」结尾（前面是空格/分隔符）
        m = java.util.regex.Pattern.compile("[\\s._\\-—]([上中下])\\s*$").matcher(s);
        if (m.find()) return m.group(1);
        return "";
    }

    /**
     * 官方源搜索：iqiyi（已验证）+ tencent（已验证）。
     *
     * <p>youku / bilibili 的搜索接口实测需要 cookie（返回空），采集站 {@code vs.okcdn100.top} 已 404，
     * 所以默认不纳入。它们的协议已从肥猫 {@code merge/p016q/J.java} 还原：
     * <pre>
     * youku:    https://search.youku.com/api/search?pg=1&keyword=     → pageComponentList
     * bilibili: https://api.bilibili.com/x/web-interface/search/type?search_type=media_bangumi
     * 采集站:    https://vs.okcdn100.top/api.php/provide/vod/?ac=detail&wd=
     * </pre>
     * 有 cookie 方案后补 searchYouku / searchBilibili 即可，接口已留好。
     */
    /**
     * 片名归一：去年份/括号别名、去季号、去标点空白。
     *
     * <p>用于跨源比对，不用于展示。只做保守变换，避免把「2046」这类
     * 纯数字片名改坏；季号交给 {@link #extractSeasonNo} 单独比较。
     */
    private static String normTitleKey(String s) {
        if (s == null) return "";
        String t = s;
        t = t.replaceAll("[（(][^）)]{0,20}[)）]", " ");
        t = t.replaceAll("第\\s*[一二三四五六七八九十\\d]+\\s*[季部]", " ");
        t = t.replaceAll("(?i)\\b(?:season|s)\\s*\\d+\\b", " ");
        t = t.replaceAll("[《》\\[\\]【】:：·,，.。!！?？\\-—_/\\\\|\\s]", "");
        return t.trim();
    }

    /**
     * 候选与目标片名的匹配分：基础名相同/包含、季号一致、集数多者优先。
     *
     * <p>为什么需要它：爱奇艺/腾讯搜索对「庆余年」会同时返回第一季、第二季、
     * 解说、预告；旧实现取「第一个频道匹配的正片」，经常拿到错季 —— 弹幕
     * 时间轴与剧情对不上。360 那条已经按季度挑（{@code splitSeasonKeyword}），
     * 这里补上直连两家的同一层判据。
     *
     * <p>不做硬过滤：别名/翻译名差异会误杀，只用于**排序**选最佳候选。
     */
    private static int danmakuTitleScore(String clean, String title, int episodes,
            int wantEp, int wantYear) {
        String a = normTitleKey(clean);
        String b = normTitleKey(title);
        int score = 0;
        if (!a.isEmpty() && !b.isEmpty()) {
            if (a.equals(b)) score += 100;
            else if (b.contains(a) || a.contains(b)) score += 60;
            else {
                // 最长公共子串，给「庆余年」vs「庆余年2特别版」这类留分
                int common = 0;
                for (int i = 0; i < a.length(); i++) {
                    for (int j = i + 1; j <= a.length(); j++) {
                        if (b.contains(a.substring(i, j))) common = Math.max(common, j - i);
                    }
                }
                if (common >= Math.min(3, a.length())) score += common * 4;
            }
        }
        int want = extractSeasonNo(clean);
        int got = extractSeasonNo(title);
        if (want > 0) {
            if (got == want) score += 80;
            else if (got == 0) score -= 30;
            else score -= 120;
        } else if (got > 0) {
            // 目标没写季号：第一季优先，后续季依次降权
            score -= got * 5;
        }
        score += Math.min(20, Math.max(0, episodes) / 5);
        /*
         * ★ 集数覆盖（2026-11-27）：候选总集数不够这一集 → 直接排除。
         *
         * 旧实现只按"集数越多分越高"（上面那 +20），于是「我的三体 第四季」
         * 这种 9 集的短片也能和 30 集正片同档；更糟的是用户看第 20 集时，
         * 12 集的候选照样被选中，最后拿到的是错的集。
         * iqiyi/tencent 直连用同一份判据，和聚合源（danmakuCandidateScore）保持一致。
         */
        if (episodes > 0 && wantEp > 0) {
            if (episodes < wantEp) score -= 300;
            else score += 40;
        }
        /*
         * 年份（同名不同年）：三体 2022 动画 / 2023 剧版，iqiyi 搜索会一起返回。
         * 只在两边都拿到年份时才判，避免把"没有年份信息的老条目"一刀切掉。
         */
        if (wantYear > 0) {
            int gotYear = parseYearOf(title);
            if (gotYear > 0) score += (gotYear == wantYear) ? 80 : -150;
        }
        return score;
    }

    /**
     * 从名字/日期里抠四位年份（1990–2099）。
     *
     * <p>支持三种写法：`三体(2023)`、`三体（2023）`、`2023-01-01T00:00:00Z`。
     * 取不到返回 0（调用方据此跳过年份判据，不是"当成 0 年"）。
     */
    private static int parseYearOf(String s) {
        if (s == null || s.isEmpty()) return 0;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?<![0-9])(19[9][0-9]|20[0-9]{2})(?![0-9])").matcher(s);
        while (m.find()) {
            int y = parseIntSafe(m.group(1), 0);
            if (y >= 1990 && y <= 2099) return y;
        }
        return 0;
    }

    /** 平台名归一：360 的 qiyi/qq/bilibili1/imgo 与聚合源的 iqiyi/tencent/... 对齐。 */
    private static String normDanmakuPlatform(String source, String platform) {
        String s = platform == null ? "" : platform.trim().toLowerCase();
        if (s.isEmpty() && source != null) s = source.trim().toLowerCase();
        if (s.isEmpty() || "360".equals(s) || "aggregator".equals(s)) return s;
        if (s.equals("qiyi") || s.equals("iqiyi")) return "iqiyi";
        if (s.equals("qq") || s.equals("tencent")) return "tencent";
        if (s.equals("imgo") || s.equals("mango") || s.equals("mgtv")) return "mango";
        if (s.startsWith("bilibili")) return "bilibili";
        return s;
    }

    /** 候选优先级：direct > aggregator；带 platform 的 360 候选 > 纯 cid 的腾讯搜索。 */
    private static int danmakuCandidateRank(JSONObject o) {
        int r = "direct".equals(o.optString("via")) ? 10 : 0;
        if (!o.optString("platform").isEmpty()) r += 3;
        if ("iqiyi".equals(normDanmakuPlatform(o.optString("source"), o.optString("platform")))) r += 1;
        return r;
    }

    /**
     * 同平台同集去重：只留优先级最高的一条。
     *
     * <p>实测（2026-11-19）：360 与 danmu_api 指向同一个腾讯 video id 时，
     * 返回条数逐字节一致（仙逆 25,446 条）；用户会在面板里看到两条几乎一样的
     * 候选。保留 direct 是因为它更快、且保留顶/底模式；360 的每集 vid 比
     * 腾讯搜索的 cid（还要再转一次）更精确。aggregator 仍保留平台不同、
     * 或 direct 没覆盖的集。
     */
    private static List<JSONObject> dedupeDanmakuCandidates(List<JSONObject> items) {
        Map<String, JSONObject> best = new java.util.LinkedHashMap<>();
        Map<String, Integer> ranks = new java.util.HashMap<>();
        for (JSONObject o : items) {
            // ★ 分段（上/中/下）必须进键（2026-11-29）：综艺一期拆两集时
            //   「第N期 上」「第N期 下」集号相同、平台相同，旧键会把「下」
            //   当成重复丢掉 —— 用户看到的就是"每期只有上期弹幕"。
            String key = normDanmakuPlatform(o.optString("source"), o.optString("platform"))
                    + "|" + o.optInt("episode", 9999)
                    + "|" + o.optString("part", "");
            int rank = danmakuCandidateRank(o);
            Integer prevRank = ranks.get(key);
            if (prevRank == null) {
                best.put(key, o);
                ranks.put(key, rank);
            } else if (rank > prevRank) {
                // LinkedHashMap 替换 value 不改变首次插入位置，输出顺序仍按排序结果
                best.put(key, o);
                ranks.put(key, rank);
            }
        }
        return new ArrayList<>(best.values());
    }

    /** 官方源异常冷却（网络/解析异常 60 秒内不再打；空结果不算失败）。 */
    private static final Map<String, Long> DANMAKU_SOURCE_DOWN = new ConcurrentHashMap<>();
    private static final long DANMAKU_SOURCE_COOLDOWN_MS = 60_000L;

    private static boolean danmakuSourceDown(String src) {
        Long until = DANMAKU_SOURCE_DOWN.get(src);
        if (until == null) return false;
        if (System.currentTimeMillis() >= until) {
            DANMAKU_SOURCE_DOWN.remove(src);
            return false;
        }
        return true;
    }

    private static void markDanmakuSource(String src, boolean ok) {
        if (src == null || src.isEmpty()) return;
        if (ok) DANMAKU_SOURCE_DOWN.remove(src);
        else {
            capCache(DANMAKU_SOURCE_DOWN, 512);
            DANMAKU_SOURCE_DOWN.put(src, System.currentTimeMillis() + DANMAKU_SOURCE_COOLDOWN_MS);
        }
    }

    /**
     * 官方源搜索：爱奇艺 / 腾讯 / 360 三路并发。
     *
     * <p><b>为什么改成并发</b>（2026-11-19）：旧实现串行，爱奇艺 12s +
     * 腾讯 12s + 360 最多 3×8s，最坏四十多秒；而 360 只是补「前两家搜不到」
     * 的缺口，前两家有结果时等它纯属浪费。并发后总预算 9 秒，谁先到谁先入列。
     *
     * <p>异常退避：某一家抛异常（风控/网络）后 60 秒内跳过它；
     * **空结果不退避**——那通常只是"这部剧这家没有"，退避会误伤下一部剧。
     */
    private static List<JSONObject> searchOfficialSources(String clean) {
        List<JSONObject> out = new ArrayList<>();
        List<java.util.concurrent.Future<List<JSONObject>>> fs = new ArrayList<>();
        List<String> names = new ArrayList<>();
        if (!danmakuSourceDown("iqiyi")) {
            names.add("iqiyi");
            fs.add(pool().submit(() -> searchIqiyi(clean)));
        }
        if (!danmakuSourceDown("tencent")) {
            names.add("tencent");
            fs.add(pool().submit(() -> searchTencent(clean)));
        }
        if (!danmakuSourceDown("360")) {
            names.add("360");
            fs.add(pool().submit(() -> search360(clean)));
        }
        /*
         * 总预算 9 秒，但**每个源单独限时**（2026-11-27 改）。
         *
         * <p>原来所有源共用一个 deadline，第一个 future（iqiyi）慢就吃掉全部：
         * 实测 iqiyi 搜索 9 秒没回 → tencent / 360 根本没机会跑 →
         * 「搜索弹幕」整体 11.17 秒且结果为空。现在 iqiyi 最多占 5 秒，
         * 剩下的时间留给后面的源，总耗时不变但**能拿到结果**。
         */
        long deadline = System.currentTimeMillis() + 9_000L;
        long perSource = 5_000L;
        for (int i = 0; i < fs.size(); i++) {
            long left = deadline - System.currentTimeMillis();
            if (left <= 0) break;
            long wait = Math.min(left, perSource);
            try {
                List<JSONObject> r = fs.get(i).get(wait, java.util.concurrent.TimeUnit.MILLISECONDS);
                if (r != null && !r.isEmpty()) out.addAll(r);
            } catch (java.util.concurrent.TimeoutException te) {
                // ★ 必须 cancel：否则这个 future 继续占着 POOL 的线程，
                // 播放页并发来请求时会互相拖慢（"池内提交同池任务"同款自锁）。
                fs.get(i).cancel(true);
                System.err.println("[danmaku] search " + names.get(i) + " timeout ("
                        + wait + "ms of " + perSource + "ms per source)");
            } catch (Throwable t) {
                markDanmakuSource(names.get(i), false);
                System.err.println("[danmaku] search " + names.get(i) + " failed: " + t);
            }
        }
        return out;
    }

    /** 360 搜索的基础 URL（{@code kw} 由调用方编码）。 */
    private static final String S360_SEARCH =
            "https://api.so.360kan.com/index?force_v=1&from=&pageno=1&v_ap=1&tab=all&kw=";
    /** 360 需要桌面 Chrome 的 UA，否则返回空 rows。 */
    private static final String S360_UA =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36"
                    + " (KHTML, like Gecko) Chrome/91.0.4472.124 Safari/537.36";

    /**
     * 从「庆余年第二季」里拆出 (基础词, 季度号)。
     *
     * <p>360 的站内搜索对关键词很敏感：搜「庆余年」有 4 条（含第二季），
     * 搜「庆余年第二季」**0 条**，搜「庆余年2」只有 2 条。所以必须先拆：
     * 基础词拿去请求，季度号只用来挑哪一条。
     *
     * @return {@code [基础词, 季度号字符串]}，无季度时第二项为空串
     */
    private static String[] splitSeasonKeyword(String raw) {
        String s = raw == null ? "" : raw.trim();
        java.util.regex.Matcher cn = java.util.regex.Pattern
                .compile("第\\s*([一二三四五六七八九十\\d]+)\\s*[季部]\\s*$").matcher(s);
        if (cn.find()) {
            return new String[]{s.substring(0, cn.start()).trim(), cn.group(1)};
        }
        java.util.regex.Matcher en = java.util.regex.Pattern
                .compile("(?i)\\s*(?:season\\s*(\\d+)|\\sS(\\d{1,2}))\\s*$").matcher(s);
        if (en.find()) {
            String n = en.group(1) != null ? en.group(1) : en.group(2);
            return new String[]{s.substring(0, en.start()).trim(), n};
        }
        // 结尾纯数字：只剥一位（「庆余年2」→「庆余年」+2），
        // 避免把「2046」「1921」这类片名拆坏
        java.util.regex.Matcher num = java.util.regex.Pattern.compile("^(.*[^\\d\\s])\\s*(\\d)$").matcher(s);
        if (num.find()) {
            return new String[]{num.group(1).trim(), num.group(2)};
        }
        return new String[]{s, ""};
    }

    /** 中文数字 → 阿拉伯数字（只覆盖季度会用到的 1–20）。 */
    private static int cnNum(String s) {
        if (s == null || s.isEmpty()) return 0;
        if (s.matches("\\d+")) return Integer.parseInt(s);
        String digits = "零一二三四五六七八九十";
        if ("十".equals(s)) return 10;
        if (s.length() == 1) {
            int i = digits.indexOf(s);
            return i < 0 ? 0 : i;
        }
        if (s.length() == 2 && s.startsWith("十")) {
            int i = digits.indexOf(s.charAt(1));
            return i < 0 ? 0 : 10 + i;
        }
        if (s.length() == 2 && s.endsWith("十")) {
            int i = digits.indexOf(s.charAt(0));
            return i < 0 ? 0 : i * 10;
        }
        if (s.length() == 3 && s.charAt(1) == '十') {
            int a = digits.indexOf(s.charAt(0));
            int b = digits.indexOf(s.charAt(2));
            return a < 0 || b < 0 ? 0 : a * 10 + b;
        }
        return 0;
    }

    /**
     * 360 看（采集站）搜索：给出「哪个平台、第几集」的定位信息。
     *
     * <p>覆盖的是爱奇艺/腾讯搜索不到的正片：芒果、优酷、B站、咪咕等。
     * 候选的 {@code url} 指向我们自己的 XML 端点，由 {@link #fetchDanmakuAuto0}
     * 按 {@code id=平台:平台内id:集} 再走对应平台的弹幕接口。
     *
     * <p><b>为什么只收有 seriesPlaylinks 的</b>：那个数组是 360 抓好的
     * 「每集播放页 URL」，里面直接带平台内的视频 id（如爱奇艺
     * {@code v_16qlxcepnkk.html}），比「按标题再搜一次」精确得多。
     * 没有它的条目（电影、综艺、或只给了专辑首页）拿不到逐集 id，展开不了。
     */
    /**
     * 从 360 的搜索结果里取某一集的腾讯 vid（自动抓取用）。
     *
     * <p>为什么自动抓取也走 360：它给的 {@code seriesPlaylinks} 已经是
     * 「每集一个播放页 URL」，URL 里直接带 vid；而 {@link #searchTencent}
     * 拿到的是 cid，还要多一次 {@code float_vinfo2} 请求才能换到 vid
     * （且对未上线/超前点播的集经常换不到）。
     *
     * @return vid；360 没有这部剧、或这部剧不在腾讯时返回空串
     */
    private static String tencentVidFrom360(String clean, int ep) {
        try {
            List<JSONObject> cands = search360(clean);
            for (JSONObject o : cands) {
                String id = o.optString("id", "");
                // 候选的 id 形如 "tencent:<vid>:<集>"（360 的来源标记在 source 字段）
                if (!id.startsWith("tencent:")) continue;
                if (o.optInt("episode", 0) != ep) continue;
                String[] p = id.split(":");
                if (p.length >= 3) return p[1];
            }
        } catch (Throwable t) {
            System.err.println("[danmaku] tencentVidFrom360: " + t);
        }
        return "";
    }

    private static List<JSONObject> search360(String clean) throws Exception {
        List<JSONObject> out = new ArrayList<>();
        /*
         * 360 结果缓存 5 分钟：自动链每一集都会调 tencentVidFrom360 → search360，
         * 而 360 搜索实测 1–3 秒（还带 3 次重试）。同一部剧连看时只需搜一次，
         * 否则每集首屏都被这 1–3 秒挤占（实测 ep4 冷抓 8.08s 仍落空）。
         * 空结果不缓存：360 会间歇性返回空，缓存住会让整部剧 5 分钟没弹幕。
         */
        String cached360 = S360_CACHE.get(clean);
        if (cached360 != null && !cached360.isEmpty()) {
            try {
                JSONArray a = new JSONArray(cached360);
                for (int i = 0; i < a.length(); i++) {
                    JSONObject o = a.optJSONObject(i);
                    if (o != null) out.add(o);
                }
                if (!out.isEmpty()) return out;
            } catch (Exception ignored) {
                S360_CACHE.remove(clean);
            }
        }
        String[] parts = splitSeasonKeyword(clean);
        String base = parts[0].isEmpty() ? clean : parts[0];
        int wantSeason = cnNum(parts[1]);

        /*
         * ★ 360 会**间歇性返回空结果**（2026-11-02 实测）：
         *   同一条请求，第 1、2 次返回 {@code code:0} 但 `longData` 是空对象
         *   （连 rows 键都没有），第 3 次才给出 4 条。间隔约 2 秒。
         *   这不是限流报错，是它的缓存/预热行为——只看一次会得到"这部剧 360 没有"
         *   的错误结论（我在命令行里就因此误判过两次）。
         *
         * 所以这里重试 3 次、每次间隔 400ms。总耗时上限约 1.2s + 3×请求时间，
         * 而它在 searchOfficialSources 里是**串行最后一步**，只在这两家都没结果时
         * 才有意义，加这点延迟不影响主路径。
         */
        JSONArray rows = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            String body = fetchText(S360_SEARCH + URLEncoder.encode(base, "UTF-8"),
                    8_000, "https://www.360kan.com/", S360_UA);
            if (body != null && body.trim().startsWith("{")) {
                JSONObject data = new JSONObject(body).optJSONObject("data");
                JSONObject longData = data == null ? null : data.optJSONObject("longData");
                JSONArray r = longData == null ? null : longData.optJSONArray("rows");
                if (r != null && r.length() > 0) {
                    rows = r;
                    break;
                }
            }
            if (attempt < 2) {
                try {
                    Thread.sleep(400);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        if (rows == null || rows.length() == 0) return out;

        /*
         * 挑哪一条：优先「季度号对得上」，其次「集数最多的正片」。
         *
         * 实测 rows 里常混着「解说版」「手语版」「特别版」——它们集数少、
         * 且没有 seriesPlaylinks，天然被下面的过滤挡掉；但同一部剧的不同年份
         * 版本（凡人修仙传 2020 动漫 / 2025 电视剧）必须靠集数多来选。
         */
        JSONObject picked = null;
        int bestScore = -1;
        for (int i = 0; i < rows.length(); i++) {
            JSONObject r = rows.optJSONObject(i);
            if (r == null) continue;
            JSONArray sp = r.optJSONArray("seriesPlaylinks");
            if (sp == null || sp.length() == 0) continue;
            String title = r.optString("titleTxt", "");
            int season = extractSeasonNo(title);
            int score = sp.length();
            // 季度完全对得上 → 直接锁定，不用比集数
            if (wantSeason > 0 && season == wantSeason) {
                picked = r;
                bestScore = Integer.MAX_VALUE;
                break;
            }
            // 没有季度要求时，只要不是番外/解说就收（按集数最多）
            boolean isSpinoff = title.contains("解说") || title.contains("手语")
                    || title.contains("特别版") || title.contains("预告");
            if (wantSeason == 0 && isSpinoff) continue;
            if (wantSeason > 0 && season > 0 && season != wantSeason) continue;
            if (score > bestScore) {
                bestScore = score;
                picked = r;
            }
        }
        if (picked == null) return out;

        String title = picked.optString("titleTxt", base);
        String cat = picked.optString("cat_name", "");
        String year = picked.optString("year", "");
        String seriesSite = picked.optString("seriesSite", "");
        JSONArray links = picked.optJSONArray("seriesPlaylinks");

        // 按平台分组：seriesPlaylinks 是「第 1..N 集」的顺序数组，
        // 下标即集号（与上游 kan360.js 的 `name = i + 1` 一致）。
        java.util.LinkedHashMap<String, List<JSONObject>> bySite = new java.util.LinkedHashMap<>();
        for (int i = 0; i < links.length(); i++) {
            Object item = links.opt(i);
            String epUrl = null;
            if (item instanceof JSONObject) {
                epUrl = ((JSONObject) item).optString("url", "");
            } else if (item instanceof String) {
                // 少数节点是纯字符串（关联链接），退回专辑主链接
                JSONObject pl = picked.optJSONObject("playlinks");
                epUrl = pl == null ? "" : pl.optString(seriesSite, "");
            }
            if (epUrl == null || epUrl.isEmpty()) continue;
            // 平台归属：优先 seriesSite；它为空时按 URL 域名猜
            String site = seriesSite.isEmpty() ? guessPlatformByUrl(epUrl) : seriesSite;
            if (site.isEmpty()) continue;
            /*
             * 只收我们有取弹幕实现的平台，且**归一成 handler key**。
             *
             * 360 的平台名（qiyi / qq / bilibili1 / imgo）与 {@link #loadDanmakuById}
             * 认的 key（iqiyi / tencent）不一致；不归一的话候选全变成空 XML。
             * 归一后 url 里的 id 形如 {@code iqiyi:tvId:3} ——
             * tvId 用 {@code v_xxx} 形式，由 {@link #loadDanmakuById} 现查真实时长。
             */
            String handler = danmakuHandlerFor(site);
            if (handler == null) continue;
            String innerId = extractPlatformId(site, epUrl);
            if (innerId.isEmpty()) continue;
            int ep = i + 1;
            String label = danmakuLabel(site);
            List<JSONObject> bucket = bySite.get(site);
            if (bucket == null) {
                bucket = new ArrayList<>();
                bySite.put(site, bucket);
            }
            bucket.add(new JSONObject()
                    .put("name", title + "(" + year + ") 第" + ep + "集")
                    .put("url", "/api/proxy/danmaku/xml?id=" + handler + ":" + innerId + ":" + ep)
                    .put("id", handler + ":" + innerId + ":" + ep)
                    .put("source", "360")
                    .put("label", label)
                    .put("platform", site)
                    .put("episode", ep)
                    .put("host", "360kan.com")
                    .put("cat", cat));
        }
        for (List<JSONObject> bucket : bySite.values()) out.addAll(bucket);
        if (!out.isEmpty()) {
            System.out.println("[danmaku] 360: " + title + " → "
                    + bySite.keySet() + " 共 " + out.size() + " 集");
        }
        if (!out.isEmpty()) {
            try {
                S360_CACHE.put(clean, new JSONArray(out).toString(), 5 * 60_000L);
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    /** 360 站内搜索结果（clean → 候选 JSON），5 分钟。 */
    private static final TtlCache S360_CACHE = new TtlCache(32, 2_000_000L);

    /** 从标题里抽季度号（第2季 / 第二季 / Season 2 / S2）。 */
    private static int extractSeasonNo(String title) {
        if (title == null) return 0;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("第\\s*([一二三四五六七八九十\\d]+)\\s*[季部]").matcher(title);
        if (m.find()) return cnNum(m.group(1));
        java.util.regex.Matcher e = java.util.regex.Pattern
                .compile("(?i)(?:season\\s*(\\d+)|\\bS(\\d{1,2})\\b)").matcher(title);
        if (e.find()) {
            try {
                return Integer.parseInt(e.group(1) != null ? e.group(1) : e.group(2));
            } catch (Exception ignored) {
                return 0;
            }
        }
        return 0;
    }

    /** 按 URL 域名猜平台 key（seriesSite 为空时兜底）。 */
    private static String guessPlatformByUrl(String url) {
        if (url == null) return "";
        String u = url.toLowerCase();
        if (u.contains("iqiyi.com")) return "qiyi";
        if (u.contains("v.qq.com") || u.contains("qq.com")) return "qq";
        if (u.contains("youku.com")) return "youku";
        if (u.contains("bilibili.com")) return "bilibili1";
        if (u.contains("mgtv.com")) return "mango";
        if (u.contains("miguvideo.com")) return "migu";
        if (u.contains("sohu.com")) return "sohu";
        if (u.contains("le.com")) return "leshi";
        if (u.contains("ixigua.com")) return "xigua";
        return "";
    }

    /**
     * 从平台播放页 URL 里抽出「平台内的视频 id」。
     *
     * <p>只有抽得出 id 的平台才算「能取到弹幕」，其余返回空串 → 该集被丢弃。
     */
    private static String extractPlatformId(String site, String url) {
        if (site == null || url == null) return "";
        String u = url.trim();
        try {
            String s = site.toLowerCase();
            if (s.equals("qiyi") || s.equals("iqiyi")) {
                // http://www.iqiyi.com/v_16qlxcepnkk.html → v_16qlxcepnkk
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("/v_([a-z0-9]+)\\.html").matcher(u);
                return m.find() ? "v_" + m.group(1) : "";
            }
            if (s.equals("qq") || s.equals("tencent")) {
                // https://v.qq.com/x/cover/<cid>/<vid>.html → vid
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("/([a-z0-9]{8,})\\.html").matcher(u);
                if (m.find()) return m.group(1);
                java.util.regex.Matcher q = java.util.regex.Pattern
                        .compile("[?&]vid=([a-z0-9]+)").matcher(u);
                return q.find() ? q.group(1) : "";
            }
            if (s.equals("youku")) {
                // https://v.youku.com/v_show/id_XNTk1MjM0NTY=.html → id_XNTk1MjM0NTY=
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("id_([A-Za-z0-9=]+)").matcher(u);
                return m.find() ? "id_" + m.group(1) : "";
            }
            if (s.startsWith("bilibili")) {
                // https://www.bilibili.com/bangumi/play/ep123456 → ep123456
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("/(ep\\d+|ss\\d+|BV[a-zA-Z0-9]+)").matcher(u);
                return m.find() ? m.group(1) : "";
            }
            if (s.equals("mango") || s.equals("imgo")) {
                // https://www.mgtv.com/b/466047/19712564.html → 19712564
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("/(\\d{6,})\\.html").matcher(u);
                return m.find() ? m.group(1) : "";
            }
            if (s.equals("migu")) {
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("/(\\d{6,})").matcher(u);
                return m.find() ? m.group(1) : "";
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    /**
     * 这个平台有没有「取弹幕」的实现，返回 handler key（null = 不支持）。
     *
     * <p><b>只有腾讯能从 360 的数据里直接取到弹幕</b>（2026-11-02 实测）：
     * 360 的 `seriesPlaylinks[].url` 对腾讯是
     * {@code https://v.qq.com/x/cover/<cid>/<vid>.html}，那个 {@code vid}
     * （形如 {@code j4102tpddr4}）**正是 mfm.video.qq.com 要的 target_id**，
     * 实测一次就返回 284 条真实弹幕。这顺带解决了老实现里最绕的一步
     * （拿 cid 还要过 float_vinfo2 转 vid）。
     *
     * <p><b>爱奇艺不行</b>：360 给的 {@code v_xxx.html} 里那个 {@code v_xxx}
     * 与 Bullet 接口要的 16 位数字 tvId 是两套 id，且爱奇艺没有任何公开接口
     * 能做这个转换（pcw-api 的 baseinfo/info/videolist 全 404，播放页是 SPA
     * 外壳、HTML 里搜不到 tvId）。所以爱奇艺继续走 {@link #searchIqiyi}
     * 的「按标题搜整季」路线，360 这一路跳过它，避免产出点不动的候选。
     *
     * <p><b>新增平台时必须同步这个方法</b>，并且真的实现 {@link #loadDanmakuById}
     * 里对应的分支——否则用户会看到一堆点了只有空 XML 的候选。
     */
    private static String danmakuHandlerFor(String site) {
        if (site == null) return null;
        String s = site.toLowerCase();
        if (s.equals("qq") || s.equals("tencent")) return "tencent";
        return null;
    }


    /** 爱奇艺搜索：search.video.iqiyi.com → albumDocInfo.videoinfos（含 tvId / timeLength）。 */
    private static List<JSONObject> searchIqiyi(String clean) throws Exception {
        List<JSONObject> out = new ArrayList<>();
        String searchUrl = IQIYI_SEARCH + URLEncoder.encode(clean, "UTF-8");
        /*
         * ★ 12 秒 → 2.5 秒（2026-11-27）：fetchText 的 timeout 是
         * **connect 与 read 各一份**，所以传 2.5 秒 = 最坏 5 秒。
         * 实测爱奇艺搜索**搜不到**时要多等 8.4 秒才回（"no docinfos"），
         * 整条弹幕链因此被拖到 10 秒才判失败（[slow] 10040ms）。
         * 搜得到时它 1~2 秒就回（iqiyi ok 784996B），不受影响 ——
         * 砍的是"注定没结果"的等待，不是"慢但会成功"的等待。
         * ★ 2.5 秒 → 4 秒（connect+read 各一份 = 最坏 8 秒）：实测慢的那次
         * 是 8.4 秒才回，2.5 秒的 connect 会把"慢但搜得到"也砍掉。
         */
        String body = fetchText(searchUrl, 4_000, IQIYI_REFERER);
        if (body == null) return out;
        JSONObject data = new JSONObject(body).optJSONObject("data");
        JSONArray docs = data == null ? null : data.optJSONArray("docinfos");
        if (docs == null) return out;

        /*
         * 先挑「最像目标片名」的专辑，再展开分集。
         *
         * 旧实现遇到第一个频道匹配的正片就 break：搜「庆余年」时第一季/第二季/
         * 解说版都在 docinfos 里，顺序由上游决定，经常拿到错季 —— 弹幕时间轴
         * 和剧情对不上。评分只看标题/季号/集数，不做硬过滤（别名会误杀）。
         */
        JSONObject best = null;
        JSONArray bestVids = null;
        String bestTitle = clean;
        int bestScore = Integer.MIN_VALUE;
        for (int i = 0; i < docs.length(); i++) {
            JSONObject album = docs.optJSONObject(i).optJSONObject("albumDocInfo");
            if (album == null) continue;
            if (!IQIYI_CHANNEL.matcher(album.optString("channel", "")).matches()) continue;
            JSONArray vids = album.optJSONArray("videoinfos");
            if (vids == null || vids.length() == 0) continue;
            String title = album.optString("albumTitle", clean);
            int score = danmakuTitleScore(clean, title, vids.length(), 0, 0);
            if (score > bestScore) {
                bestScore = score;
                best = album;
                bestVids = vids;
                bestTitle = title;
            }
        }
        if (best == null || bestVids == null) return out;

        for (int k = 0; k < bestVids.length(); k++) {
            JSONObject v = bestVids.optJSONObject(k);
            if (v == null) continue;
            String tvId = String.valueOf(v.optLong("tvId", 0));
            int ep = v.optInt("itemNumber", k + 1);
            if (tvId.length() < 8) continue;
            // 把时长一起带进缓存：真正取弹幕时按 300 秒一片算分片数，
            // 没有时长就只能瞎猜（早先传集数 → 只下 1 片）。
            int dur = v.optInt("timeLength", 0);
            if (dur > 0) {
                capCache(IQIYI_DURATION, 1024);
                IQIYI_DURATION.put(tvId, dur);
            }
            out.add(new JSONObject()
                    .put("name", bestTitle + " 第" + ep + "集")
                    .put("url", "/api/proxy/danmaku/xml?id=iqiyi:" + tvId + ":" + ep)
                    .put("id", "iqiyi:" + tvId + ":" + ep)
                    .put("source", "iqiyi")
                    .put("label", "爱爱")
                    .put("episode", ep)
                    .put("host", "iqiyi.com"));
        }
        return out;
    }

    /**
     * 腾讯视频搜索：MbSearchHttp（POST JSON）→ normalList.itemList[].doc.id（cid）。
     *
     * <p>注意：搜索结果给的是 <b>cid</b>（专辑/剧集 id），弹幕接口要的是 <b>video_id</b>
     * （形如 {@code k41020ir430}）。两者需要经过 {@code float_vinfo2} 转换，
     * 所以候选里先存 cid，真正取弹幕时再解析（见 {@link #fetchTencentByCid}）。
     */
    private static List<JSONObject> searchTencent(String clean) throws Exception {
        List<JSONObject> out = new ArrayList<>();
        JSONObject payload = new JSONObject()
                .put("version", "")
                .put("sceneId", 21)
                .put("platform", "23")
                .put("filterValue", "firstTabid=150")
                .put("uuid", "05d689a9-7991-4f54-befb-b616e473b95a")
                .put("retry", 0)
                .put("query", clean);
        /*
         * ★ 12 秒 → 2.5 秒（2026-11-27）：postJson 的 timeout 同样是
         * connect/read 各一份，2.5 秒 = 最坏 5 秒。实测腾讯搜索在这台机器上
         * 会卡住 8~9 秒才放弃，**且不发任何日志**（异常被 postJson 吞掉），
         * 于是整条弹幕链的总耗时由它决定 —— 未知片实测 10.04 秒，
         * 拆开是「iqiyi ≤5s + tencent ~8.4s + aggregator 1.6s」。
         * 搜得到时腾讯 1~2 秒就回，不受影响。
         * ★ 2.5 秒 → 4 秒（connect+read 各一份 = 最坏 8 秒）。
         */
        String body = postJson(TENCENT_SEARCH, payload.toString(), TENCENT_REFERER, 4_000);
        if (body == null) return out;
        JSONObject data = new JSONObject(body).optJSONObject("data");
        JSONObject normal = data == null ? null : data.optJSONObject("normalList");
        JSONArray list = normal == null ? null : normal.optJSONArray("itemList");
        if (list == null) return out;

        /*
         * 按标题/季号排序：自动抓取只取 out.get(0)，必须把最匹配的那条放最前。
         * 腾讯搜索的 doc.title 带 <em> 高亮，评分前先剥掉。
         */
        List<JSONObject> picked = new ArrayList<>();
        List<Integer> scores = new ArrayList<>();
        for (int i = 0; i < list.length() && i < 5; i++) {
            JSONObject doc = list.optJSONObject(i).optJSONObject("doc");
            if (doc == null) continue;
            String cid = doc.optString("id", "");
            if (cid.isEmpty()) continue;
            String rawTitle = doc.optString("title", doc.optString("videoTitle", ""));
            String title = rawTitle.replaceAll("<[^>]+>", "");
            int eps = Math.max(doc.optInt("episodeCount", 0), doc.optInt("videoNum", 0));
            picked.add(new JSONObject()
                    .put("name", clean + " · 腾疼")
                    .put("url", "/api/proxy/danmaku/xml?id=tencent:" + cid + ":1")
                    .put("id", "tencent:" + cid + ":1")
                    .put("source", "tencent")
                    .put("label", "腾疼")
                    .put("episode", 1)
                    .put("host", "v.qq.com"));
            scores.add(danmakuTitleScore(clean, title, eps, 0, 0));
        }
        for (int a = 1; a < picked.size(); a++) {
            for (int b = a; b > 0 && scores.get(b) > scores.get(b - 1); b--) {
                JSONObject jo = picked.get(b);
                picked.set(b, picked.get(b - 1));
                picked.set(b - 1, jo);
                int si = scores.get(b);
                scores.set(b, scores.get(b - 1));
                scores.set(b - 1, si);
            }
        }
        out.addAll(picked);
        return out;
    }

    /**
     * 腾讯：cid → float_vinfo2 取 video_ids → 拉弹幕。
     *
     * @param cid 搜索结果里的 doc.id（专辑 id）
     * @param ep  集数（从 1 开始）；越界时取最后一个
     */
    private static String fetchTencentByCid(String cid, int ep) {
        try {
            String body = fetchTextPlain(TENCENT_VINFO + cid, 12_000, TENCENT_REFERER);
            if (body == null) return "";
            int st = body.indexOf('{');
            if (st < 0) return "";
            JSONObject o = new JSONObject(body.substring(st));
            JSONObject c = o.optJSONObject("c");
            JSONArray vids = c == null ? null : c.optJSONArray("video_ids");
            if (vids == null || vids.length() == 0) return "";
            int idx = Math.max(0, Math.min(ep - 1, vids.length() - 1));
            String vid = vids.optString(idx, "");
            if (vid.isEmpty()) return "";
            return fetchTencentXml(vid, ep);
        } catch (Throwable t) {
            System.err.println("[danmaku] tencent by cid: " + t);
            return "";
        }
    }

    /**
     * 弹幕代理。按肥猫 merge/p015p/m.java 的 Fongmi 协议实现：
     *   1. GET {host}/api/v2/fongmi/danmaku?name=&episode=&format=xml  -> [{name,url}]
     *   2. GET url                                   -> <i><d p="...">...</d></i>
     * 多源降级。
     */
    private static final String[] DANMAKU_HOSTS = {
            /*
             * ★ 2026-11-27 二次清理（每个都在 .34 上直连实测过）：
             *   vercel.junce.dpdns.org  → 402 DEPLOYMENT_DISABLED（Vercel 部署被停用）
             *   danmu.junce.dpdns.org   → DNS 无记录
             *   api.danmu.icu           → DNS 无记录
             *   fc.lyz05.cn             → 403 Cloudflare 人机挑战，脚本过不去
             *   api.dandanplay.net      → 403（带 UA/Referer 仍 403，要 AppId 签名）
             *   dmku.hls.one            → /api/v2/search/anime 等三种路径全 404
             *                             （只剩 nginx 默认页，服务已下线）
             *
             * 留着它们只会：占 POOL 的线程槽、每次搜索把片名发给死服务器、
             * 日志刷一堆超时掩盖真问题。真正可用的聚合源是用户自建的
             * danmu_api（`127.0.0.1:9321` 或自建在另一台机器上的服务），
             * 内置池只是"没自建时"的兜底。
             */
            /*
             * startling-pothos：503 usage_exceeded 是 Netlify **额度**超限，
             * 下个计费周期会自愈 —— 它是唯一有恢复可能的兜底，保留。
             * 额度耗尽期间靠 markDanmakuHost 的 60 分钟长冷却压住重试成本
             * （见 markDanmakuHost：内置 host 与自建 host 用不同冷却）。
             */
            "https://startling-pothos-0ee7cd.netlify.app",
    };

    /**
     * 内置运行时模块提供的弹幕服务（TV：node 模块里的 danmu_api）。
     *
     * <p><b>为什么走注入而不是读文件</b>：TV 壳在**主进程**里起网关
     * （ApiServer 就在这个进程），而 node 在 `:node` 进程 —— 两者静态字段不共享。
     * 模块是否安装由壳用 PackageManager 判断（跨进程可行），判断完把地址注入进来。
     * PC 没人注入，等于不生效。
     *
     * <p>每次请求都问一次（不缓存）：端口是探出来的，模块重启可能换端口，
     * 缓存住就会"模块在跑、弹幕不出来"。
     *
     * <p>兼容旧路径：壳没装 hook 时读 {@code meow.danmaku.bundled} 系统属性。
     */
    public static String bundledDanmakuHost() {
        try {
            String v = platform.Bridge.danmakuHost();
            if (v != null && !v.trim().isEmpty()) return v.trim();
        } catch (Throwable ignored) {
        }
        try {
            String v = System.getProperty("meow.danmaku.bundled", "");
            if (v != null && !v.trim().isEmpty()) return v.trim();
        } catch (Throwable ignored) {
        }
        /*
         * 文件兜底（iOS 壳）：端内 node 起来后由壳写 data/danmaku-host.txt。
         *
         * 为什么不用 JNI 设系统属性：node 比 JVM 晚起，属性只能设一次、异常难兜底；
         * 文件是壳与宿主之间唯一不依赖 JNI 的通道，node 什么时候好就什么时候写，
         * 宿主每次请求重读（文件几百字节，弹幕请求很少）。
         */
        try {
            java.io.File f = core.DataPaths.file("danmaku-host.txt");
            if (f != null && f.isFile() && f.length() > 0 && f.length() < 4096) {
                String v = new String(java.nio.file.Files.readAllBytes(f.toPath()),
                        StandardCharsets.UTF_8).trim();
                if (!v.isEmpty()) return v;
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    /** 这个 host 是不是本机回环（本机服务的失败不该进 5 分钟冷却）。 */
    private static boolean isLoopbackHost(String host) {
        if (host == null) return false;
        String h = host.toLowerCase(java.util.Locale.ROOT);
        int i = h.indexOf("://");
        if (i >= 0) h = h.substring(i + 3);
        return h.startsWith("127.0.0.1") || h.startsWith("localhost") || h.startsWith("[::1]");
    }

    /** config.sites.json 里的 `danmaku` 字段（TVBox / Fongmi 生态约定）。
     *
     * <p><b>为什么要有它</b>（2026-11-06 实测）：上游配置普遍带这个字段，形如
     * `http://127.0.0.1:2525/danmu?name={name}&epid={episode}`（指向用户自建的
     * danmu_api）。Fongmi 的 `DanmakuSetting.getEffectiveApiUrl()` 就是
     * 「用户设置 → 配置的 danmaku 字段」，而我们**以前完全没读这个字段** ——
     * 导入配置后弹幕地址被直接丢掉，表现就是"Fongmi 有弹幕、我们没有"。
     *
     * <p>读文件是有成本的（config.sites.json 几百 KB），所以缓存 30 秒；
     * 导入配置会重写该文件，到期自然生效。
     */
    private static volatile String configDanmakuUrl = "";
    private static volatile long configDanmakuAt = 0L;

    private static String configDanmakuHost() {
        long now = System.currentTimeMillis();
        if (now - configDanmakuAt < 30_000L) return configDanmakuUrl;
        String v = "";
        try {
            v = configTables().optString("danmaku", "").trim();
        } catch (Throwable ignored) {
        }
        configDanmakuUrl = v;
        configDanmakuAt = now;
        return v;
    }

    /** 这个 host 是不是"带占位符的模板"（Fongmi 的 getCall 语义）。 */
    private static boolean isDanmakuTemplate(String host) {
        return host != null && (host.contains("{name}") || host.contains("{episode}"));
    }

    /**
     * 聚合站健康记忆：host → 下次可重试的时间戳。
     *
     * <p>为什么要它：这些站全是境外域名，出口不通时**每个都要等满超时**。
     * 实测一集查无弹幕时整条链要 36.9 秒，期间播放器一直显示"加载中"。
     * 记住失败、冷却期内直接跳过，最坏耗时从 37 秒降到秒级。
     *
     * <p>冷却 5 分钟而不是永久：网络可能恢复、站点可能复活，
     * 永久拉黑会让用户重启后才恢复。冷却到期自然重试一次。
     */
    private static final Map<String, Long> DANMAKU_HOST_DOWN = new ConcurrentHashMap<>();
    /** 自建/本机 host：网络抖一下很常见，5 分钟后就该再试。 */
    private static final long DANMAKU_HOST_COOLDOWN_MS = 5 * 60_000L;
    /**
     * 内置公共镜像的冷却（2026-11-27）。
     *
     * <p>内置池只剩 netlify 一个，而它挂的方式是**额度耗尽**（503 usage_exceeded），
     * 恢复时间以"月"计、不是以"分钟"计。按 5 分钟冷却会每一集都去撞一次，
     * 白白把首屏预算耗在一个确定不会好的地址上。
     * 1 小时冷却的意义：额度真恢复了，最多一小时自动生效，不用等发版。
     */
    private static final long DANMAKU_HOST_COOLDOWN_BUILTIN_MS = 60 * 60_000L;

    /** 该 host 是否在冷却期（刚失败过，别再等它的超时） */
    private static boolean danmakuHostDown(String host) {
        Long until = DANMAKU_HOST_DOWN.get(host);
        if (until == null) return false;
        if (System.currentTimeMillis() >= until) {
            DANMAKU_HOST_DOWN.remove(host);   // 冷却到期，放它再试一次
            return false;
        }
        return true;
    }

    /** 记一次失败；成功则清除记录。 */
    private static void markDanmakuHost(String host, boolean ok) {
        if (host == null || host.isEmpty()) return;
        // 本机服务（node 模块）冷启动时端口还没听，失败是暂时的，
        // 进冷却会让"开机先播一集"永远拿不到弹幕
        if (isLoopbackHost(host)) return;
        if (ok) {
            DANMAKU_HOST_DOWN.remove(host);
            return;
        }
        // 内置镜像多为"额度耗尽/部署停用"这类持续性故障，用长冷却；
        // 自建地址是网络抖动，短冷却（见两个常量的注释）。
        long ms = isCustomDanmakuHost(host)
                ? DANMAKU_HOST_COOLDOWN_MS
                : DANMAKU_HOST_COOLDOWN_BUILTIN_MS;
        DANMAKU_HOST_DOWN.put(host, System.currentTimeMillis() + ms);
        capCache(DANMAKU_HOST_DOWN, 128);
    }

    /**
     * 实际使用的弹幕源列表：用户配置的排在最前。
     *
     * 公共弹幕站经常整体挂掉（额度耗尽 / 部署停用 / CF 拦截），
     * 写死在代码里就只能等发版，所以允许在设置里填自己的源。
     * 配置格式：host 或完整 URL，含 {name} / {episode} 占位符则直接替换，
     * 否则按 Fongmi 协议拼 /api/v2/fongmi/danmaku。
     */
    /**
     * 弹幕聚合服务地址列表（按优先级）。
     *
     * <p>来源三处，前面的优先：
     * <ol>
     *   <li>{@code MEOW_DANMAKU_API} 环境变量（PC sidecar 注入，
     *       支持逗号或换行分隔多个）</li>
     *   <li>{@code policy.json} 的 {@code danmakuApi} 字段（用户在设置页填的）</li>
     *   <li>内置 {@link #DANMAKU_HOSTS} 兜底</li>
     * </ol>
     *
     * <p>环境变量排最前，是因为桌面插件由安装器注入，比磁盘上的 policy.json 更"当前"。
     */
    private static String[] danmakuHosts() {
        List<String> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();

        // 1) 环境变量
        String env = System.getenv("MEOW_DANMAKU_API");
        if (env != null && !env.trim().isEmpty()) {
            for (String line : env.split("[\\r\\n,]+")) {
                String s = line.trim();
                if (!s.isEmpty() && seen.add(s)) out.add(s);
            }
        }

        // 2) policy.json
        try {
            String custom = loadPolicy().optString("danmakuApi", "").trim();
            if (!custom.isEmpty()) {
                for (String line : custom.split("[\\r\\n,]+")) {
                    String s = line.trim();
                    if (!s.isEmpty() && seen.add(s)) out.add(s);
                }
            }
        } catch (Throwable ignored) {
        }

        /*
         * 2.2) 本机运行时模块自带的 danmu_api（TV 装了 node 模块才有）。
         *
         * 排在用户设置之后、配置字段之前：用户显式配过就听用户的；
         * 没配过时，本机服务比境外镜像快几个数量级（回环 vs 跨境）。
         */
        String bundled = bundledDanmakuHost();
        if (!bundled.isEmpty() && seen.add(bundled)) out.add(bundled);

        /*
         * 2.5) 导入配置里的 danmaku 字段。
         *
         * 优先级语义与 Fongmi 对齐：用户设置（policy / 环境变量）> 配置里的 danmaku >
         * 内置镜像。用户显式设过就不被配置覆盖。
         */
        String fromConfig = configDanmakuHost();
        if (!fromConfig.isEmpty()) {
            for (String line : fromConfig.split("[\r\n,]+")) {
                String s = line.trim();
                if (!s.isEmpty() && seen.add(s)) out.add(s);
            }
        }

        // 3) 内置兜底（跳过冷却中的站——它们刚失败过，再等超时只是拖慢响应）
        for (String h : DANMAKU_HOSTS) {
            if (seen.add(h) && !danmakuHostDown(h)) out.add(h);
        }
        return out.toArray(new String[0]);
    }

    /**
     * 手动搜索用的聚合源（必须返回 JSON 候选）。
     *
     * <p>不能直接复用 {@link #danmakuHosts()}：policy.danmakuApi 可能是
     * meow 后端的“播放”端点 {@code /api/proxy/danmaku}，它返回 XML；手动搜索
     * 需要 {@code [{name,url}]} JSON。直接拿它当搜索源会 100% 空，还会占掉
     * 轮询预算（2026-12-12 投影仪实测：本机网关的 policy 里留着之前连 OECT
     * 时写入的播放地址，结果手动搜索永远只有直连）。
     *
     * <p>顺序：本机 node（最快）→ 环境变量/policy/配置（转成搜索端点）→ 内置。
     * 播放路径仍用 {@link #danmakuHosts()}，两者互不影响。
     */
    private static String[] danmakuSearchHosts() {
        List<String> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();

        String bundled = bundledDanmakuHost();
        if (!bundled.isEmpty() && seen.add(bundled)) out.add(bundled);

        String env = System.getenv("MEOW_DANMAKU_API");
        if (env != null && !env.trim().isEmpty()) {
            for (String line : env.split("[\\r\\n,]+")) addSearchHost(out, seen, line);
        }
        try {
            addSearchHost(out, seen, loadPolicy().optString("danmakuApi", ""));
        } catch (Throwable ignored) {
        }
        String fromConfig = configDanmakuHost();
        if (!fromConfig.isEmpty()) {
            for (String line : fromConfig.split("[\\r\\n,]+")) addSearchHost(out, seen, line);
        }
        for (String h : DANMAKU_HOSTS) {
            if (seen.add(h) && !danmakuHostDown(h)) out.add(h);
        }
        return out.toArray(new String[0]);
    }

    private static void addSearchHost(List<String> out, java.util.Set<String> seen, String raw) {
        String h = toSearchHost(raw);
        if (!h.isEmpty() && seen.add(h)) out.add(h);
    }

    /**
     * 把配置里的弹幕地址转成“手动搜索可用的 JSON 端点模板”。
     *
     * <ul>
     *   <li>meow 后端 {@code /api/proxy/danmaku}（播放 XML）→
     *       {@code /api/proxy/danmaku/search?name={name}&episode={episode}}</li>
     *   <li>已经是 {@code /api/proxy/danmaku/search} → 补占位符</li>
     *   <li>带 {@code {name}}/{@code {episode}} 的用户 danmu_api → 原样保留</li>
     *   <li>danmu_api 基址 → 原样，{@link #danmakuUrl} 会补 /api/v2/fongmi/danmaku</li>
     * </ul>
     */
    private static String toSearchHost(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty()) return "";
        int q = s.indexOf('?');
        String path = q >= 0 ? s.substring(0, q) : s;
        String query = q >= 0 ? s.substring(q) : "";
        String lower = path.toLowerCase(java.util.Locale.ROOT);
        if (lower.endsWith("/api/proxy/danmaku")) {
            String base = path.substring(0, path.length() - "/api/proxy/danmaku".length());
            return base + "/api/proxy/danmaku/search?name={name}&episode={episode}";
        }
        if (lower.endsWith("/api/proxy/danmaku/search")) {
            if (query.contains("{name}") && query.contains("{episode}")) return s;
            return path + "?name={name}&episode={episode}";
        }
        return s;
    }

    /** 拼弹幕搜索地址：支持含占位符的自定义 URL */
    private static String danmakuUrl(String host, String name, String episode, String format) {
        if (host.contains("{name}") || host.contains("{episode}")) {
            return host.replace("{name}", name).replace("{episode}", episode);
        }
        return host + "/api/v2/fongmi/danmaku?name=" + name
                + "&episode=" + episode + "&format=" + format;
    }

    /**
     * 两段式第一段（TV / Fongmi 用）。
     *
     * <p>Fongmi 的 {@code DanmakuApi.search()} 期望这个端点返回 <b>候选列表 JSON</b>：
     * <pre>
     * GET /api/proxy/danmaku/list?name=我不是大师&amp;episode=1
     * → [ {"name":"我不是大师 第1集","url":"http://host/api/proxy/danmaku/xml?id=iqiyi:...", ...} ]
     * </pre>
     * 拿到列表后 Fongmi 自己再 GET 那个 url 拿 XML。
     * 在 config.json 里把 {@code danmaku} 指向本端点即可让 TV 用上我们的弹幕。
     */
    public static void handleDanmakuList(HttpExchange ex) throws Exception {
        Map<String, String> q = Api.query(ex);
        String name = q.getOrDefault("name", "").trim();
        String episode = q.getOrDefault("episode", "1");
        if (name.isEmpty()) {
            sendJson(ex, 200, "[]");
            return;
        }
        String clean = cleanName(name);
        int ep = parseEpisodeFromName(episode);
        if (ep == 9999) {
            try {
                ep = parseEpisodeNo(episode);
            } catch (Exception ignored) {
                ep = 1;
            }
        }

        // 自动抓取路径：优先直连，拿到 XML 后包装成一条候选，让 Fongmi 走第二段
        // 上/下分段从原始集名里带下去（综艺一期拆两集，2026-11-29）
        String xml = fetchDanmakuAuto(clean, ep, parseEpisodePart(episode));
        JSONArray arr = new JSONArray();
        if (xml != null && xml.contains("<d ")) {
            arr.put(new JSONObject()
                    .put("name", clean + " 第" + ep + "集")
                    .put("url", baseUrlFor(ex) + "/api/proxy/danmaku?name="
                            + URLEncoder.encode(clean, "UTF-8") + "&episode=" + ep));
        }
        sendJson(ex, 200, arr.toString());
    }

    /**
     * 两段式第二段：按 id 取 XML。
     *
     * <pre>
     * GET /api/proxy/danmaku/xml?id=iqiyi:4255991179147000:1
     * GET /api/proxy/danmaku/xml?id=tencent:mzc00200j47k5l3:1
     * </pre>
     * id 格式 {@code 源:资源ID:集数}，由我们自己的 {@code /list} 或 {@code /search} 生成，
     * 不依赖上游临时地址（会失效）。
     */
    /**
     * 弹幕预取：片尾前把下一集的弹幕先抓好（2026-11-02 用户要求）。
     *
     * <pre>
     * POST /api/proxy/danmaku/prefetch?name=小城良方&episode=2
     * → {"ok":true,"queued":true}   立刻返回，抓取在后台线程
     * → {"ok":true,"cached":true}   已经在缓存里，什么都不用做
     * </pre>
     *
     * <p><b>为什么立刻返回</b>：预取是"顺手做的事"，前端在片尾前 2–3 分钟调，
     * 那时用户还在看片。让它阻塞 10 秒毫无意义，失败也不影响任何东西。
     *
     * <p><b>为什么只走内置源，不碰 danmu_api</b>：
     * danmu_api 默认限流 <b>3 次/分钟</b>（`RATE_LIMIT_MAX_REQUESTS`）。
     * 一次播放会预取 1 次，若连看 3 集就把额度吃光，用户真正要播的那集
     * 反而拿到 429 —— 预取反而害了主路径。
     * 内置源（爱奇艺 / 360→腾讯）没有限流，1–3 秒就能拿到，
     * 这才是值得预取的部分；danmu_api 的补全仍由 {@link #fetchDanmakuAuto0}
     * 的后台线程慢慢跑，不占预取预算。
     *
     * <p><b>幂等</b>：已有缓存直接返回 cached，不重复抓。
     * 同一集并发预取也只会有一次真正执行（靠 {@link #DANMAKU_INFLIGHT}）。
     */
    /**
     * 弹幕预取：片尾前把下一集的弹幕先抓好（2026-11-02 用户要求）。
     *
     * <pre>
     * POST /api/proxy/danmaku/prefetch?name=小城良方&episode=2
     * → {"ok":true,"queued":true}   立刻返回，抓取在后台线程
     * → {"ok":true,"cached":true}   已经在缓存里，什么都不用做
     * → {"ok":true,"disabled":true} 用户关掉了预取
     * </pre>
     *
     * <p><b>为什么立刻返回</b>：预取是"顺手做"，前端在片尾前 N 分钟调，
     * 那时用户还在看片。让它阻塞 10 秒毫无意义，失败也不影响任何东西。
     *
     * <p><b>★ 预取**优先走用户配置的降级链**（含 danmu_api）</b>
     * （2026-11-02 用户指正：「已经提前错开 3 分钟了，足够」）。
     *
     * <p>之前的实现为了躲 danmu_api 的限流（`RATE_LIMIT_MAX_REQUESTS` 默认
     * 3 次/分钟）只走内置源。但那个担心是**错估了时间尺度**：
     * 预取发生在片尾前 3 分钟，而限流窗口是 1 分钟 —— 一次播放只预取 1 集，
     * 三分钟内最多 1 次预取 + 1 次主请求，根本打不满 3 次额度。
     * 而且预取拿到的就是"更全的那份"，切集时直接命中，比"先给内置再补全"
     * 体验更好（用户不会看到弹幕从少变多）。
     *
     * <p>所以现在：预取和主请求走**同一套 {@link #fetchDanmakuAuto0}**，
     * 只是不阻塞、不返回内容。它自带并发抢占，所以即使 danmu_api 慢，
     * 内置源的结果也会先落进缓存。
     *
     * <p><b>幂等</b>：已有缓存直接返回 cached。同一集并发预取只会有一次
     * 真正执行（靠 {@link #DANMAKU_INFLIGHT}）。
     */
    public static void handleDanmakuPrefetch(HttpExchange ex) throws Exception {
        Map<String, String> q = Api.query(ex);
        String name = q.getOrDefault("name", "").trim();
        String episode = q.getOrDefault("episode", "2");
        if (name.isEmpty()) {
            sendJson(ex, 200, "{\"ok\":false,\"msg\":\"name required\"}");
            return;
        }
        // 设置页可关（policy.json 的 danmakuPrefetch，默认开）
        if (!isDanmakuPrefetchEnabled()) {
            sendJson(ex, 200, "{\"ok\":true,\"disabled\":true}");
            return;
        }
        final String clean = cleanName(name);
        int epNo;
        try {
            epNo = parseEpisodeNo(episode);
        } catch (Exception e) {
            epNo = 2;
        }
        final int ep = epNo;
        /*
         * 年份同 handleDanmaku：预取和主请求写的是同一个缓存键，若预取不带年份
         * 就会按错候选抓一份写进去，主请求随后命中的正是这份错的 ——
         * 所以预取必须和主请求用同一组入参。
         */
        int yearRaw = parseIntSafe(q.getOrDefault("year", "").trim(), 0);
        if (yearRaw <= 0) yearRaw = parseYearOf(name);
        final int year = yearRaw;
        final String cacheKey = "dm|" + clean + "|" + ep;

        // 已有缓存（内存或磁盘）→ 无事可做。
        // ★ 磁盘那半用只读探测：预取自己的"查有没有"不能篡改 activeKey/LRU
        if (DANMAKU_CACHE.get(cacheKey) != null || danmakuOnDiskUnread(cacheKey)) {
            sendJson(ex, 200, "{\"ok\":true,\"cached\":true,\"episode\":" + ep + "}");
            return;
        }

        sendJson(ex, 200, "{\"ok\":true,\"queued\":true,\"episode\":" + ep + "}");

        /*
         * 后台走完整降级链（与主请求同一条路径）。
         *
         * 直接调 fetchDanmakuAuto 而不是自己拼源：它已经有
         * 「并发抢占 + 后台补全 + 1.2 倍覆盖门槛」，重复实现只会让两边行为漂移。
         * 预取的价值就是"把主请求要做的活提前做完"，所以必须同一条路。
         */
        Thread t = new Thread(() -> {
            try {
                /*
                 * 让路 5 秒，不是 1.5 秒（2026-11-19 实测改）。
                 *
                 * 预取和主请求同时抓同一集时，两边各打一遍 360 搜索 + 90 个
                 * 腾讯分片，主请求的 6 秒首屏预算被拖爆 → 返回 0 条，而后台
                 * 补全 6 秒后才写入 27,127 条。预取提前 3 分钟触发，等 5 秒
                 * 完全不影响它的价值；用户真在这 5 秒内切集，主请求独占上游
                 * 反而更快，预取醒来看到 inflight 会自动放弃。
                 */
                Thread.sleep(5_000);
                long t0 = System.currentTimeMillis();
                String r = fetchDanmakuAutoPrefetch(clean, ep, year);
                if (r == null) {
                    // 主请求在跑 → 预取主动让路；这不是"没抓到结果"（日志 A13）
                    System.err.println("[danmaku] prefetch " + clean + " ep" + ep
                            + " 跳过（主请求进行中，由主请求写缓存）");
                    return;
                }
                int n = countTags(r);
                /*
                 * 质量门：低于 120 条基本是残缺结果（正常剧集几千条）。
                 * 不删的话主请求会直接命中这份缓存并 return，后台补全也
                 * 因为“已有缓存”而不触发 —— 用户整集只有几十条弹幕。
                 */
                if (n > 0 && n < 120) {
                    DANMAKU_CACHE.remove(cacheKey);
                    DANMAKU_SRC_CACHE.remove(cacheKey);
                    danmakuDiskRemove(cacheKey);
                    System.err.println("[danmaku] prefetch low-quality " + clean + " ep" + ep
                            + " (" + n + " 条) → 丢弃，主请求重抓");
                } else {
                    System.err.println("[danmaku] prefetch " + clean + " ep" + ep
                            + (r == null || r.isEmpty() ? " 无结果" : " ← " + n + " 条")
                            + " (" + (System.currentTimeMillis() - t0) + "ms)");
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            } catch (Throwable ignored) {
                // 预取失败不影响任何东西
            }
        }, "danmaku-prefetch-" + clean);
        t.setDaemon(true);
        t.start();
    }

    /**
     * 预取开关（policy.json 的 {@code danmakuPrefetch}，默认 **true**）。
     *
     * <p>为什么默认开：预取是纯优化，失败无副作用；关掉只是省一点点流量，
     * 而用户会在"切集后弹幕要等 1–3 秒"上明显感知到差别。
     */
    private static boolean isDanmakuPrefetchEnabled() {
        try {
            if (!core.DataPaths.exists("policy.json")) return true;
            String txt = core.DataPaths.read("policy.json");
            if (txt == null) return true;
            return new JSONObject(txt).optBoolean("danmakuPrefetch", true);
        } catch (Exception e) {
            return true;
        }
    }


    public static void handleDanmakuXml(HttpExchange ex) throws Exception {
        Map<String, String> q = Api.query(ex);
        String id = q.getOrDefault("id", "");
        String xml = id.isEmpty() ? "" : loadDanmakuById(id);
        // 空 id / 未知源也要返回合法 XML，否则客户端会把空 body 当成网络错误
        if (xml == null || xml.trim().isEmpty()) xml = "<?xml version=\"1.0\"?><i></i>";
        sendText(ex, 200, xml, "text/xml; charset=utf-8");
    }

    /**
     * 从自家弹幕 url 里取出 id；不是自家路径返回 null。
     *
     * <p>只认 {@code /api/proxy/danmaku/xml?id=} 这一种形态。允许带协议和主机
     * （前端或 TV 可能传绝对地址），也允许带别的查询参数。
     */
    private static String extractSelfDanmakuId(String url) {
        if (url == null) return null;
        int p = url.indexOf("/api/proxy/danmaku/xml");
        if (p < 0) return null;
        int qm = url.indexOf('?', p);
        if (qm < 0) return null;
        String qs = url.substring(qm + 1);
        for (String kv : qs.split("&")) {
            int eq = kv.indexOf('=');
            if (eq <= 0) continue;
            if ("id".equals(kv.substring(0, eq))) {
                try {
                    return URLDecoder.decode(kv.substring(eq + 1), "UTF-8");
                } catch (Exception e) {
                    return kv.substring(eq + 1);
                }
            }
        }
        return null;
    }

    /**
     * 按 id 取弹幕 XML。{@code 源:资源ID:集数}。
     *
     * <p><b>爱奇艺必须传时长，不能传集数</b>：Bullet 分片是按 300 秒切的，
     * 分片数 = ceil(时长/300)。早先这里把集数（1）当成分片依据，导致
     * 只下第 1 个分片 → 只能拿到前 5 分钟，42 分钟的剧只有 1/8 的弹幕。
     * 现在通过 {@link #iqiyiDurationOf} 反查该集的真实时长。
     *
     * <p><b>腾讯的第三段有两种含义</b>（2026-11-02 加 360 之后）：
     * 来自 {@link #searchTencent} 的候选第二段是 <b>cid</b>（专辑 id，需过
     * float_vinfo2 转 vid）；来自 {@link #search360} 的候选第二段**已经是 vid**
     * （360 的 playlink URL 里直接带 {@code j4102tpddr4} 这种）。
     * 两者靠 id 前缀区分：vid 形如 {@code [a-z]\d{6,}}，cid 是纯数字。
     * 判错会拿到空 XML（vid 当 cid 请求 vinfo 返回 404 的那种静默失败）。
     */
    private static String loadDanmakuById(String id) {
        String[] parts = id.split(":");
        String src = parts.length > 0 ? parts[0] : "";
        if ("iqiyi".equals(src) && parts.length >= 3) {
            String tvId = parts[1];
            int ep = parseIntSafe(parts[2], 1);
            return fetchIqiyiBulletXml(tvId, iqiyiDurationOf(tvId, ep));
        }
        if ("tencent".equals(src) && parts.length >= 3) {
            String key = parts[1];
            int ep = parseIntSafe(parts[2], 1);
            /*
             * 已经是 vid（360 给的）→ 直接取；
             * 是 cid（腾讯搜索给的纯数字）→ 先转 vid。
             */
            if (looksLikeTencentVid(key)) return fetchTencentXml(key, ep);
            return fetchTencentByCid(key, ep);
        }
        return "<?xml version=\"1.0\"?><i></i>";
    }

    /**
     * 判断一个腾讯 id 是 vid 还是 cid。
     *
     * <p>vid 的形态是「一个小写字母 + 若干数字」，如 {@code j4102tpddr4}、
     * {@code k41020ir430}（也可能夹字母）；cid 是纯数字（13 位左右）。
     * 判据取「含字母」——纯数字一定是 cid，含字母一定不是 cid。
     */
    private static boolean looksLikeTencentVid(String s) {
        if (s == null || s.isEmpty()) return false;
        if (!s.matches("[A-Za-z0-9]{6,20}")) return false;
        return s.matches(".*[A-Za-z].*");
    }

    /**
     * 反查某集的真实时长（秒），用于算分片数。
     *
     * <p>正常情况下搜索阶段已经写进 {@link #IQIYI_DURATION}，这里只是兜底
     * （比如进程重启后缓存空了，用户直接从历史记录点进来）。
     *
     * <p>兜底手段：拿 tvId 去搜索接口反查。搜索是按片名查的，我们没有片名，
     * 所以换一条路——直接请求 Bullet 的第 2 个分片探活：
     * 能拿到内容说明时长 &gt; 300s，继续往后探；拿不到就停。
     * 这样最多多花几个 HEAD 请求，但不需要额外的 API 和签名。
     */
    private static int iqiyiDurationOf(String tvId, int ep) {
        Integer cached = IQIYI_DURATION.get(tvId);
        if (cached != null && cached > 0) return cached;
        // 探活：从第 2 片开始试，找到第一个不存在的分片。
        // ★ 必须有总截止时间：每片 connect/read 各 4s，29 片最坏 232s。
        //   手选弹幕走的就是这条同步路径，会把一个 HTTP 线程占几分钟，
        //   同时浏览器同源连接一直挂着 —— 视频分片和换线请求被拖死。
        long deadline = System.currentTimeMillis() + 8_000L;
        int frag = 2;
        while (frag <= 30 && System.currentTimeMillis() < deadline) {
            String u = iqiyiBulletUrl(tvId, frag);
            String probe = fetchBulletProbe(u);
            if (probe == null) break;
            frag++;
        }
        boolean complete = frag > 30 || System.currentTimeMillis() < deadline;
        int seconds = complete ? (frag - 1) * 300 : 45 * 60;
        if (seconds <= 0) seconds = 45 * 60;   // 探测全失败，保守默认 45 分钟
        // 超时拿到的不是真实分片数，不能写缓存（否则整部剧都按 45 分钟算）
        if (complete) {
            capCache(IQIYI_DURATION, 1024);
            IQIYI_DURATION.put(tvId, seconds);
        }
        return seconds;
    }

    /** 只取响应体前几十字节判断分片是否存在（不下载整片）。 */
    private static String fetchBulletProbe(String url) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(4_000);
            c.setReadTimeout(4_000);
            c.setRequestProperty("Referer", IQIYI_REFERER);
            c.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/120 Safari/537.36");
            int code = c.getResponseCode();
            if (code != 200) {
                c.disconnect();
                return null;
            }
            // 分片是 zlib 压缩的，读一小段就够判断非空
            java.io.InputStream in = c.getInputStream();
            byte[] buf = new byte[64];
            int n = in.read(buf);
            in.close();
            c.disconnect();
            return n > 0 ? "ok" : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 自动抓取的统一入口（多源按优先级，带缓存）。
     *
     * <p>优先级见 {@link #DANMAKU_PRIORITY}：iqiyi → tencent → danmu_api → 肥猫联盟。
     * 前两个是官方直连（实测可用），后两个是聚合形态（覆盖面广但依赖第三方）。
     * 命中缓存直接返回，避免重复 14 秒下载。
     */
    private static String fetchDanmakuAuto(String clean, int ep) {
        return fetchDanmakuAuto(clean, ep, null, 0);
    }

    /** 带年份的重载：同名不同年的剧（三体 2022 动画 / 2023 剧版）靠它区分。 */
    private static String fetchDanmakuAuto(String clean, int ep, int year) {
        return fetchDanmakuAuto(clean, ep, null, year);
    }

    /**
     * 同 {@link #fetchDanmakuAuto(String, int)}，但把「哪个源命中」写进 {@code sourceOut[0]}。
     *
     * <p>为什么要回传来源：用户看不出这一集弹幕来自爱奇艺直连还是第三方聚合站，
     * 而两者质量差别很大（直连是平台原生的，聚合站可能缺集或串集）。
     * 播放器右上角显示来源，用户才能判断"这集弹幕少是源的问题还是本来就没弹幕"。
     *
     * <p>{@code sourceOut[0]} 的取值是 {@code iqiyi/tencent/danmu_api/aggregator}，
     * 空结果时写 {@code none}（与"没调用"区分开，后者保持 null）。
     */
    /**
     * 正在抓取的 key 集合（并发去重）。
     *
     * <p><b>为什么需要</b>：弹幕一次要打 3–5 个上游（iqiyi / danmu_api / 聚合站），
     * 慢的时候十几秒。这期间播放器很容易再发一次同样的请求 ——
     * seek 后重载清单、切回前台、用户手动点「重试」、前端空结果重试，
     * 任何一个都会让同一集被并发抓 N 遍，把上游打限流、也拖慢所有请求。
     *
     * <p>行为：后到的请求**短暂等待**先到的那个完成（最多 20 秒），
     * 然后直接读它写好的缓存。等待超时/先到者异常 → 自己抓一遍，不会卡死。
     */
    private static final java.util.Set<String> DANMAKU_INFLIGHT =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    /**
     * 正在跑预取的 key（低优先级标记）。
     *
     * <p>主请求撞上它只等 1 秒（2×500ms）就自己抓，不陪预取跑满 20 秒；
     * 反向：预取看到主请求在跑就直接放弃——预取是顺手优化，不能挡用户。
     */
    private static final java.util.Set<String> DANMAKU_PREFETCHING =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    /**
     * 预取线程不写负缓存。
     *
     * <p>实测（2026-11-19）：预取的 6 秒首屏预算内所有源都没返回时，
     * fetchDanmakuAuto0 会写 30 秒的空串负缓存；主请求 1 秒后自己抓，
     * 反而先命中这份空缓存 → 整集 0 条。预取是"顺手提前抓"，它没拿到
     * 不等于没有，不能替主请求做否定结论。
     */
    private static final ThreadLocal<Boolean> DM_NO_NEGATIVE_CACHE = new ThreadLocal<>();

    private static String fetchDanmakuAuto(String clean, int ep, String[] sourceOut) {
        return fetchDanmakuAuto(clean, ep, sourceOut, false, null, 0);
    }

    private static String fetchDanmakuAuto(String clean, int ep, String[] sourceOut, int year) {
        return fetchDanmakuAuto(clean, ep, sourceOut, false, null, year);
    }

    /**
     * 带上/中下分段的重载：综艺一期拆两集时，同集号的上/下是**两个不同的弹幕集**
     * （缓存键、danmu_api 的 episode 列表匹配都靠它区分，2026-11-29）。
     * {@code part} 取 {@link #parseEpisodePart} 的结果；空串 = 未指定，行为同旧。
     */
    private static String fetchDanmakuAuto(String clean, int ep, String part) {
        return fetchDanmakuAuto(clean, ep, null, false, null, 0, part);
    }

    /**
     * 预取专用入口：低优先级。
     *
     * <p>已经有主请求在抓这一集 → 直接放弃（主请求会写缓存，预取再做一遍没意义）；
     * 自己开跑时打上 {@link #DANMAKU_PREFETCHING}，让后到的主请求别等满 20 秒。
     */
    private static String fetchDanmakuAutoPrefetch(String clean, int ep, int year) {
        String cacheKey = "dm|" + clean + "|" + ep;
        if (DANMAKU_INFLIGHT.contains(cacheKey)) {
            // null = 跳过（主请求在跑），调用方不要把它记成"无结果"
            System.err.println("[danmaku] prefetch skipped (main request running): "
                    + clean + " ep" + ep);
            return null;
        }
        DANMAKU_PREFETCHING.add(cacheKey);
        DM_NO_NEGATIVE_CACHE.set(Boolean.TRUE);
        try {
            // 与主请求同一组入参（含年份）：预取写的就是主请求要读的缓存键
            return fetchDanmakuAuto(clean, ep, null, false, null, year);
        } finally {
            DM_NO_NEGATIVE_CACHE.remove();
            DANMAKU_PREFETCHING.remove(cacheKey);
        }
    }

    /**
     * fresh=true：跳过内存/磁盘缓存与并发等待，强制向上游再抓一次。
     *
     * <p>为什么需要：客户端 12 秒后台补全检查如果只绕 IndexedDB，
     * 拿到的仍是后端 30 分钟缓存里的同一份，“后台补全”永远不会生效。
     * 这个参数让那次检查真正重抓；结果仍写回同一 cacheKey，后续请求直接受益。
     * 每集最多一次（客户端 dmUpgradeChecked 保证），不会放大上游压力。
     */
    private static String fetchDanmakuAuto(
            String clean, int ep, String[] sourceOut, boolean fresh) {
        return fetchDanmakuAuto(clean, ep, sourceOut, fresh, null, 0);
    }

    private static String fetchDanmakuAuto(
            String clean, int ep, String[] sourceOut, boolean fresh, int year) {
        return fetchDanmakuAuto(clean, ep, sourceOut, fresh, null, year);
    }

    /**
     * @param prefer 用户上一集手选的平台（iqiyi/tencent/...），排在降级链最前。
     *               只影响官方源顺序；没有对应内置实现的平台（youku/mango）
     *               保持原顺序，由聚合源覆盖。
     * @param part   上/中/下分段（综艺一期拆两集，2026-11-29）。**进缓存键**——
     *               同集号的两段是不同的弹幕集；空串 = 未指定，键与旧版一致。
     */
    private static String fetchDanmakuAuto(
            String clean, int ep, String[] sourceOut, boolean fresh, String prefer, int year) {
        return fetchDanmakuAuto(clean, ep, sourceOut, fresh, prefer, year, "");
    }

    private static String fetchDanmakuAuto(
            String clean, int ep, String[] sourceOut, boolean fresh, String prefer, int year,
            String part) {
        String cacheKey = "dm|" + clean + "|" + ep
                + (part == null || part.isEmpty() ? "" : "|" + part);
        // 只有真正 add 成功的那次请求才有权在 finally 里删标记
        boolean registered = false;
        if (!fresh) {
            String cached = DANMAKU_CACHE.get(cacheKey);
            if (cached != null) {
                /*
                 * ★ 内存命中也要补一次落盘。
                 *
                 * 踩过（2026-10-30 实测）：内存 TTL 是 30 分钟、磁盘是 30 天，
                 * 但原来内存命中就直接 return —— 于是"先在线看过这一集、再点缓存"
                 * 的路径永远不会写盘（那份内容只活在内存里）。用户以为缓存好了，
                 * 断网后弹幕是空的，而日志里预取明明"成功 15280 条"。
                 *
                 * 写盘是幂等的（同 key 覆盖同一文件），重复写一次只多几 KB IO，
                 * 比"看起来成功了其实没存"好得多。空串是负缓存，不写。
                 */
                if (!cached.isEmpty()) danmakuDiskPut(cacheKey, cached);
                // 缓存里成功的结果自带来源标记（见下面的写入逻辑）；失败项无标记
                if (sourceOut != null) {
                    sourceOut[0] = cached.isEmpty() ? "none" : cachedSource(cacheKey);
                }
                return cached;
            }
            // 内存未命中 → 查磁盘。断网时上游全失败，这一步是唯一还能出弹幕的来源。
            String onDisk = danmakuDiskGet(cacheKey);
            if (onDisk != null) {
                // 回填内存，避免同一集反复读盘
                DANMAKU_CACHE.put(cacheKey, onDisk, 30 * 60_000L);
                DANMAKU_SRC_CACHE.put(cacheKey, "disk", 30 * 60_000L);
                if (sourceOut != null) sourceOut[0] = "disk";
                return onDisk;
            }

            /*
             * 并发去重：同一集已经有人在抓就等它，不要重复打上游。
             * 等不到（超时/对方异常）就自己抓，宁可多打一次也不能卡住。
             */
            registered = DANMAKU_INFLIGHT.add(cacheKey);
            if (!registered) {
                /*
                 * 对方是预取就只等 1 秒：预取可能正在跑 danmu_api 的 10+ 秒，
                 * 用户点播放不该陪它。等到缓存就赚，等不到立刻自己抓。
                 */
                int maxLoops = DANMAKU_PREFETCHING.contains(cacheKey) ? 2 : 40;
                for (int i = 0; i < maxLoops; i++) {
                    try {
                        Thread.sleep(500);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    String now = DANMAKU_CACHE.get(cacheKey);
                    if (now != null) {
                        if (sourceOut != null) {
                            sourceOut[0] = now.isEmpty() ? "none" : cachedSource(cacheKey);
                        }
                        return now;
                    }
                    if (!DANMAKU_INFLIGHT.contains(cacheKey)) break;   // 对方已结束但没写缓存
                }
            }
        }
        try {
            return fetchDanmakuAuto0(clean, ep, cacheKey, sourceOut, fresh, prefer, year, part);
        } finally {
            /*
             * 只删自己登记的标记。
             *
             * 旧实现无条件 remove：主请求等预取超时后自己抓，结束时会把
             * 预取还没完成的 inflight 标记删掉 → 第三个请求以为没人抓、
             * 又起一份。用 registered 区分“我登记的”才是正确语义。
             */
            if (registered) DANMAKU_INFLIGHT.remove(cacheKey);
        }
    }

    /**
     * 真正去各上游抓。抽出来是为了让 {@link #fetchDanmakuAuto} 能用
     * try/finally 保证 INFLIGHT 一定被清理（异常路径也不留死锁）。
     */
    /**
     * 自动抓取的降级链（顺序可由 policy.json 的 {@code danmakuOrder} 配置）。
     *
     * <p><b>为什么顺序要可配</b>（2026-11-02 用户要求）：
     * 内置直连（爱奇艺/腾讯）拿的是**官方原始弹幕**，但只覆盖两个平台；
     * 用户自建的 danmu_api 覆盖 20+ 平台、且对同一部剧常常有更全的分集与
     * 更准的标题匹配。谁先谁后取决于用户装了哪个——写死任何一方都不对。
     *
     * <p>可选值（逗号分隔，前面的先试）：
     * <pre>
     *   aggregator  自建 danmu_api / 聚合站（policy.json 的 danmakuApi + 内置镜像）
     *   iqiyi       爱奇艺官方直连
     *   tencent     腾讯官方直连（经 360 定位 vid）
     * </pre>
     * 缺省为 {@code iqiyi,tencent,aggregator}（保持旧行为）。
     * 用户在设置页配了 danmu_api 时，前端会把默认顺序改成
     * {@code aggregator,iqiyi,tencent}——这正是"自建更准就先用它"。
     *
     * <p>未列出的源**不参与**（比如只写 {@code aggregator} 就是"只用自建"）。
     * 写错的项直接跳过，不会让整条链失败。
     */
    /**
     * 并发抢先 + 后台补全（2026-11-02 用户要求「B 方案」）。
     *
     * <p><b>为什么不再按顺序串行</b>：自建 danmu_api 首次抓一集要
     * 7–10 秒（它要现抓多个上游并合并；实测 SOURCE_ORDER 有 8 个源、
     * 同平台串行且每个间隔 1 秒规避风控）。串行意味着"配了 API 优先就得
     * 先干等 7 秒"，而内置直连 1 秒就能出结果。
     *
     * <p><b>现在的行为</b>：
     * <ol>
     *   <li>把 {@code danmakuOrder()} 里所有源**同时发出去**（各占一个线程）</li>
     *   <li>**先到先用**：第一个非空结果立刻返回（一般是 iqiyi/tencent，1–3 秒）</li>
     *   <li>剩下的继续在后台跑；跑完若**比当前结果明显更全**（≥1.2 倍条数），
     *       写进缓存。下一次请求（seek / 切回 / 重进）就用上更全的那份</li>
     * </ol>
     *
     * <p><b>为什么不"返回后再替换"</b>：HTTP 是一问一答，响应已经发出去了
     * 就没法改。要"边播边换"得用 SSE/WebSocket，代价远大于收益
     * （弹幕会突然变多、位置跳动，用户观感更差）。所以做成
     * 「这次快，下次全」——用户实际感知是"点开就有弹幕"，不是"等了 7 秒"。
     *
     * <p><b>为什么要求 1.2 倍</b>：避免"7978 条 → 8100 条"这种无意义替换，
     * 那只会让弹幕位置抖动，而用户看不出区别。
     */
    /**
     * 并发抢先 + 后台补全（2026-11-02 用户要求「B 方案」）。
     *
     * <p><b>为什么不再按顺序串行</b>：自建 danmu_api 首次抓一集要 7–10 秒
     * （它要现抓多个上游并合并；实测 SOURCE_ORDER 有 8 个源、同平台串行
     * 且每个间隔 1 秒规避风控）。串行意味着"配了 API 优先就得先干等 7 秒"，
     * 而内置直连 1 秒就能出结果。
     *
     * <p><b>现在的行为</b>：
     * <ol>
     *   <li>{@code danmakuOrder()} 里所有源**同时发出去**（各占一个线程）</li>
     *   <li>**先到先用**：第一个非空结果立刻返回（一般是 iqiyi/tencent，1–3 秒）</li>
     *   <li>剩下的继续跑；跑完若**明显更全**（≥1.2 倍条数）就写进缓存，
     *       下一次请求（seek / 切回 / 重进）自动用上更全的那份</li>
     * </ol>
     *
     * <p><b>为什么不"边播边换"</b>：HTTP 一问一答，响应发出后改不了。
     * 真要边播边换得上 SSE/WebSocket，代价远大于收益 —— 弹幕会突然变多、
     * 位置跳动，观感比"慢"更糟。做成「这次快，下次全」，用户感知是
     * "点开就有弹幕"，而不是"等了 7 秒"。
     *
     * <p><b>首屏最多等 6 秒</b>：所有源都超过 6 秒还没结果时返回空，
     * 由调用方走负缓存 + 前端重试。6 秒是权衡：内置直连通常 1–3 秒，
     * 留一倍余量；再长用户已经在看转圈了，不如先给个空让界面别卡。
     */
    private static String fetchDanmakuAuto0(
            String clean, int ep, String cacheKey, String[] sourceOut, boolean skipCacheWrite,
            String prefer, int year, String part) {
        String[] order = danmakuOrder();
        /*
         * 手选源跨集沿用：上一集用户点了腾讯，这一集就把腾讯排到最前。
         * 只重排不删源 —— prefer 的平台没命中时仍然按原链兜底。
         */
        if (prefer != null && !prefer.isEmpty()) {
            String p = normDanmakuPlatform(prefer, null);
            if ("iqiyi".equals(p) || "tencent".equals(p)) {
                List<String> reordered = new ArrayList<>(order.length);
                reordered.add(p);
                for (String s : order) {
                    if (!s.equals(p)) reordered.add(s);
                }
                order = reordered.toArray(new String[0]);
                System.err.println("[danmaku] prefer " + p + " → order "
                        + java.util.Arrays.toString(order));
            }
        }
        /*
         * 异常退避：某一家刚抛过（风控/网络）就跳过 60 秒，别让每一集都
         * 先等它超时。全部都在冷却时回退原顺序——宁可试一次也不能没弹幕。
         */
        String[] filtered = filterCoolingSources(order);
        if (filtered.length > 0) order = filtered;
        // 单源不必起线程：少一层调度，也让日志更直白
        if (order.length == 1) {
            String only = order[0];
            String r = runDanmakuSource(only, clean, ep, year, part);
            if (skipCacheWrite) {
                if (sourceOut != null) {
                    sourceOut[0] = (r == null || r.isEmpty()) ? "none" : sourceTagOf(only);
                }
                return r == null ? "" : r;
            }
            return storeDanmaku(cacheKey, r, sourceTagOf(only), sourceOut);
        }

        java.util.concurrent.Semaphore gate = new java.util.concurrent.Semaphore(order.length);
        List<java.util.concurrent.Future<String>> futures = new ArrayList<>();
        List<String> srcNames = new ArrayList<>();
        for (String src : order) {
            srcNames.add(src);
            /*
             * 聚合源延迟 2 秒启动（除非它排第一）。
             *
             * 实测（2026-11-19）：三源同时发时，聚合的 7 个 host 并发抢带宽，
             * 腾讯 90 个分片从 4.7 秒拖到 10 秒+，主请求 10 秒预算落空返回 0 条，
             * 后台补全才写入 27,064 条。聚合本来就是"后台补全"角色（不排第一时
             * 用户没选它优先），晚 2 秒不影响最终结果，却能让首屏快一倍。
             */
            final boolean delayAgg = "aggregator".equals(src)
                    && !"aggregator".equals(order[0]);
            futures.add(burstSubmit(gate, () -> {
                if (delayAgg) {
                    try {
                        Thread.sleep(2_000);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
                return runDanmakuSource(src, clean, ep, year, part);
            }));
        }
        /*
         * 按「谁先完成」收，不是按提交顺序。
         *
         * ★ 不能用 `for (f : futures) f.get()` —— 那是**按数组顺序阻塞**：
         *   第一个源（聚合站）慢就白等，等于没并发。必须轮询 isDone()。
         *   轮询间隔 50ms，对 1–10 秒量级的任务完全够（多花的那点 CPU
         *   远小于一次网络往返）。
         */
        String firstResult = "";
        String firstSrc = "";
        List<Integer> pending = new ArrayList<>();
        for (int i = 0; i < futures.size(); i++) pending.add(i);
        long deadline = System.currentTimeMillis() + danmakuFirstScreenMs(order);
        while (!pending.isEmpty() && System.currentTimeMillis() < deadline) {
            boolean anyDone = false;
            for (int k = pending.size() - 1; k >= 0; k--) {
                int idx = pending.get(k);
                if (!futures.get(idx).isDone()) continue;
                pending.remove(k);
                anyDone = true;
                String r = null;
                try {
                    r = futures.get(idx).get(0, java.util.concurrent.TimeUnit.MILLISECONDS);
                } catch (Exception ignored) {
                }
                if (r != null && !r.isEmpty() && firstResult.isEmpty()) {
                    firstResult = r;
                    firstSrc = srcNames.get(idx);
                }
            }
            if (!firstResult.isEmpty()) break;   // 先到先用，剩下的交给后台
            if (!anyDone) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }

        String out;
        if (skipCacheWrite) {
            /*
             * ★ fresh 请求**只补空缓存，不覆盖已有内容**（2026-11-16 实测）。
             *
             * fresh 的本意是"这次强制重抓一份给调用方"，但它的 firstResult 是
             * **先到先用**的结果（通常腾讯）。如果照原样 storeDanmaku，就会把
             * 后台积累的更优缓存（聚合合并结果 42293）覆盖回腾讯 54535——
             * 前端 12 秒的缓存优先检查随即又能看到"变差"的一份，升级链断掉。
             *
             * 但缓存为空/负缓存时必须写：否则冷启动首抓失败后缓存永远为空，
             * 每次请求都重抓（前端 30s 重试也救不回来）。
             */
            String cachedNow = DANMAKU_CACHE.get(cacheKey);
            boolean cacheEmpty = cachedNow == null || cachedNow.isEmpty();
            if (cacheEmpty) {
                out = storeDanmaku(cacheKey, firstResult, sourceTagOf(firstSrc), sourceOut);
            } else {
                out = firstResult == null ? "" : firstResult;
                if (sourceOut != null) {
                    sourceOut[0] = (out.isEmpty()) ? "none" : sourceTagOf(firstSrc);
                }
            }
        } else {
            out = storeDanmaku(cacheKey, firstResult, sourceTagOf(firstSrc), sourceOut);
        }

        /*
         * 后台补全：没完成的源继续跑，只在"明显更全"时覆盖缓存。
         *
         * 用 daemon 线程：JVM 退出时不该被它拖住。线程池已在提交后
         * shutdown()，这里只是继续从 future 取结果；shutdown 不影响已入队
         * 任务，worker 会在任务跑完后退出。
         */
        if (!pending.isEmpty()) {
            final List<Integer> rest = new ArrayList<>(pending);
            final List<java.util.concurrent.Future<String>> fs = futures;
            final List<String> names = srcNames;
            // lambda 只能捕获 effectively-final，所以复制一份
            final String baseResult = firstResult;
            Thread t = new Thread(() -> {
                for (int idx : rest) {
                    try {
                        String r = fs.get(idx).get(30, java.util.concurrent.TimeUnit.SECONDS);
                        if (r == null || r.isEmpty()) continue;
                        tellLaterIfBetter(clean, ep, names.get(idx), r, baseResult);
                    } catch (Throwable ignored) {
                        // 单个源超时/异常不影响其它源
                    }
                }
            }, "danmaku-bg-" + clean);
            t.setDaemon(true);
            t.start();
        }
        return out;
    }

    /**
     * 后台补全写入：只有「明显更全」才覆盖缓存。
     *
     * <p>判据用条数比（≥1.2 倍）而不是"非空就覆盖"：
     * 内置直连与 danmu_api 对同一集常有几百条差异（不同源漏几集/多几段），
     * 为这点差异换一次缓存会让用户下次看到的位置对不上。
     *
     * <p><b>聚合源例外</b>（2026-11-16）：danmu_api 是**多站合并**结果，
     * 语义上就比任一单站更全（实测其内容包含腾讯 76.6% 的文本、另含
     * B站/优酷等独有弹幕），且时间轴通常与片长对齐。它比当前结果多就覆盖，
     * 不再要求 1.2 倍——否则「42293 vs 40000 = 1.06 倍」这种更干净的合并
     * 结果会被当成"差异不大"丢掉。
     *
     * @return 被采纳时返回新内容，否则 null
     */
    private static String tellLaterIfBetter(
            String clean, int ep, String src, String candidate, String current) {
        int cn = countTags(candidate);
        int cur = countTags(current);
        boolean isAgg = "aggregator".equals(src);
        String cacheKey = "dm|" + clean + "|" + ep;
        String curSrc = DANMAKU_SRC_CACHE.get(cacheKey);
        if (cur > 0) {
            if (isAgg) {
                /*
                 * 聚合源的下限放宽到 0.5 倍（2026-11-16 二轮）。
                 *
                 * 聚合结果的**有效条数**通常远高于单源（时间轴与片长对齐），
                 * 但 cap 提到 60000 后，单源的"总条数"可能反而更大——本集
                 * 腾讯 54535 条里 31% 超出片长（死数据），聚合 42293 条几乎
                 * 全在片长内。按总条数比，42293 < 54535 会被永远拒掉。
                 * 下限 0.5 倍防"聚合只返回几百条"时反向劣化。
                 */
                if (cn < (int) (cur * 0.5)) return null;
            } else if ("danmu_api".equals(curSrc)) {
                /*
                 * ★ 聚合结果不被单源覆盖（2026-11-16 复查）。
                 *
                 * 聚合是多站合并，语义上就比任一单源更全；而单源的"总条数"
                 * 里含大量超出片长的死数据。原来只按 1.2 倍总条数判，腾讯
                 * 54535 vs 聚合 42293（1.29 倍）会把聚合**覆盖回单源** →
                 * 同一集每次进来拿到的份都不一样（一次可用 42292，一次
                 * 28046），前端还会因"没更全"而不升级。
                 *
                 * 留 2 倍出口只是兜底"聚合异常地少"（比如只回几百条），
                 * 避免聚合一旦写入就永久锁死。
                 */
                if (cn < (int) (cur * 2.0)) return null;
            } else if (cn < (int) (cur * 1.2)) {
                return null;
            }
        } else if (cn <= 0) {
            return null;
        }
        DANMAKU_CACHE.put(cacheKey, candidate, 30 * 60_000L);
        DANMAKU_SRC_CACHE.put(cacheKey, sourceTagOf(src), 30 * 60_000L);
        danmakuDiskPut(cacheKey, candidate);
        System.err.println("[danmaku] bg-upgrade " + clean + " ep" + ep
                + " " + src + ": " + cur + " -> " + cn
                + (curSrc == null ? "" : " (was " + curSrc + ")"));
        return candidate;
    }

    /** 单集弹幕条数上限（2026-11-16 从 40000 提到 60000）。 */
    private static final int DANMAKU_CAP = 60_000;

    /**
     * 截断前的真实条数（`clean|ep` → total），供响应头 X-Danmaku-Total 用。
     * 只在本次抓取路径写入、响应时读走删除；缓存命中路径没有这个头（可接受）。
     */
    private static final java.util.concurrent.ConcurrentHashMap<String, Integer> DANMAKU_TOTAL =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 当前线程最近一次源抓取的"截断前总数"。
     *
     * <p>底层的分片解析函数（{@code fetchTencentXml} / {@code fetchIqiyiBulletXml}）
     * 手里只有 vid/tvId，没有 clean/ep；而 cap 发生在它们内部。用 ThreadLocal 把
     * 真实条数带回 {@link #runDanmakuSource}（同线程同步调用），由那里转存到
     * {@link #DANMAKU_TOTAL}。不改成传参是因为底层函数有 5 处调用点。
     */
    private static final ThreadLocal<int[]> DANMAKU_TOTAL_TL = new ThreadLocal<>();

    /**
     * 超上限时**按时间均匀采样**（输入已按时间升序）。
     *
     * <p>原来是直接截前 N 条——超长片会从某一分钟起整段没有弹幕（片尾全空）。
     * 均匀采样保证全片覆盖、密度按比例下降。
     */
    private static java.util.List<String[]> capDanmakuList(java.util.List<String[]> sorted) {
        int size = sorted.size();
        if (size <= DANMAKU_CAP) return sorted;
        java.util.List<String[]> out = new java.util.ArrayList<>(DANMAKU_CAP);
        for (int i = 0; i < DANMAKU_CAP; i++) {
            out.add(sorted.get((int) ((long) i * size / DANMAKU_CAP)));
        }
        return out;
    }

    /** 执行单个源。异常一律吞成空串，让并发抢先不会因一个源炸掉整条链。 */
    private static String runDanmakuSource(String src, String clean, int ep, int year, String part) {
        String r = "";
        /*
         * 入口先清空：底层解析函数（fetchTencentXml / fetchIqiyiBulletXml）还有
         * 4 处直连调用点（手动搜索面板、loadDanmakuById），那些路径 set 完没人
         * remove，会把这个值留在**线程池线程**上。不清的话，本线程下一次抓取
         * 若没触顶（size <= CAP）就会 get 到上一集的残留，把别人的总数当成
         * 这集的上报（X-Danmaku-Total 显示错数）。
         */
        DANMAKU_TOTAL_TL.remove();
        try {
            if ("aggregator".equals(src)) {
                r = fetchDanmakuFromAggregators(clean, ep, year, part);
            } else if ("iqiyi".equals(src)) {
                r = fetchIqiyiByTitle(clean, ep, year);
                if (r.isEmpty()) {
                    System.err.println("[danmaku] iqiyi returned empty for " + clean + " ep" + ep);
                } else {
                    System.err.println("[danmaku] iqiyi ok for " + clean + " ep" + ep
                            + " (" + r.length() + "B)");
                }
            } else if ("tencent".equals(src)) {
                // part 暂不参与腾讯选集（其列表内部是位置下标），行为与旧版一致
                r = fetchDanmakuFromTencent(clean, ep, year);
            }
        } catch (Throwable t) {
            if ("iqiyi".equals(src) || "tencent".equals(src)) markDanmakuSource(src, false);
            System.err.println("[danmaku] source " + src + " threw: " + t);
        }
        if (r != null && !r.isEmpty() && ("iqiyi".equals(src) || "tencent".equals(src))) {
            markDanmakuSource(src, true);
        }
        // 底层函数触顶截断时留下的真实总数 → 转存给响应头（X-Danmaku-Total）
        int[] trueTotal = DANMAKU_TOTAL_TL.get();
        DANMAKU_TOTAL_TL.remove();
        if (trueTotal != null && r != null && !r.isEmpty()) {
            // 分段进键：上/下两段并发抓时总数不能互相覆盖（2026-11-29）
            DANMAKU_TOTAL.merge(clean + "|" + ep
                    + (part == null || part.isEmpty() ? "" : "|" + part),
                    trueTotal[0], Math::max);
        }
        return r == null ? "" : r;
    }

    /** 源 key → 回传给前端的来源标记。 */
    private static String sourceTagOf(String src) {
        if ("aggregator".equals(src)) return "danmu_api";
        return src == null ? "" : src;
    }

    /** 写缓存 + 回填 sourceOut（原 fetchDanmakuAuto0 尾段的三行，抽出来复用）。 */
    private static String storeDanmaku(
            String cacheKey, String result, String hit, String[] sourceOut) {
        if (result != null && !result.isEmpty()) {
            DANMAKU_CACHE.put(cacheKey, result, 30 * 60_000L);
            DANMAKU_SRC_CACHE.put(cacheKey, hit == null || hit.isEmpty() ? "unknown" : hit,
                    30 * 60_000L);
            danmakuDiskPut(cacheKey, result);
        } else {
            /*
             * 预取失败不写负缓存：它的 6 秒预算内没拿到，不代表这一集没有；
             * 写了会让 1 秒后自己抓的主请求先命中空串（实测 2026-11-19：
             * 预取 ep2 空 → 主请求 0 条，而后台补全明明抓到了 1388806B）。
             */
            if (!Boolean.TRUE.equals(DM_NO_NEGATIVE_CACHE.get())) {
                DANMAKU_CACHE.put(cacheKey, "", 30_000L);
            }
            result = "";
        }
        if (sourceOut != null) {
            sourceOut[0] = result.isEmpty() ? "none" : (hit == null || hit.isEmpty() ? "unknown" : hit);
        }
        return result;
    }

    /** 过滤掉异常冷却中的官方源；aggregator 由 host 级冷却单独管理。 */
    private static String[] filterCoolingSources(String[] order) {
        List<String> out = new ArrayList<>(order.length);
        for (String s : order) {
            if (("iqiyi".equals(s) || "tencent".equals(s)) && danmakuSourceDown(s)) continue;
            out.add(s);
        }
        return out.toArray(new String[0]);
    }

    /**
     * 自动抓取的源顺序（policy.json 的 {@code danmakuOrder}）。
     *
     * <p>解析规则见 {@link #fetchDanmakuAuto0} 的注释。去重、去空、丢掉未知项。
     * 解析失败或全为未知项时回退到默认顺序——**永远不返回空数组**，
     * 否则一次手误的配置会让"自动播放没有弹幕"变成静默故障。
     */
    private static String[] danmakuOrder() {
        final String[] DEFAULT = {"iqiyi", "tencent", "aggregator"};
        JSONObject policy;
        try {
            policy = loadPolicy();
        } catch (Throwable t) {
            return DEFAULT;
        }
        List<String> out = new ArrayList<>();
        /*
         * 两种写法都支持：
         *   "danmakuOrder": ["aggregator","iqiyi","tencent"]   ← 设置页写的
         *   "danmakuOrder": "aggregator,iqiyi,tencent"         ← 手改 policy.json
         * 数组优先（设置页走这条）。
         */
        org.json.JSONArray arr = policy.optJSONArray("danmakuOrder");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                String s = arr.optString(i, "").trim().toLowerCase();
                if (s.isEmpty()) continue;
                if (!s.equals("aggregator") && !s.equals("iqiyi") && !s.equals("tencent")) continue;
                if (!out.contains(s)) out.add(s);
            }
        } else {
            String raw = policy.optString("danmakuOrder", "").trim();
            if (!raw.isEmpty()) {
                for (String part : raw.split("[,;\\s]+")) {
                    String s = part.trim().toLowerCase();
                    if (s.isEmpty()) continue;
                    if (!s.equals("aggregator") && !s.equals("iqiyi") && !s.equals("tencent")) continue;
                    if (!out.contains(s)) out.add(s);
                }
            }
        }
        String[] ret = out.isEmpty() ? DEFAULT : out.toArray(new String[0]);
        // 诊断：顺序直接决定"自动播放先问谁"，配错了排查起来很费劲
        // （实测踩过：policy 读到了但没生效，最后发现是网关进程没重启）。
        System.err.println("[danmaku] order = " + java.util.Arrays.toString(ret));
        return ret;
    }

    /**
     * 首屏等待预算：从所有源被提交起，最多等多久就先把结果回给播放器。
     *
     * <p><b>为什么不能写死 6 秒</b>（2026-11-02 实测）：各源耗时差一个数量级——
     * iqiyi 直连 ~0.2s（搜不到就秒回）、腾讯分片 3–5s、danmu_api 聚合
     * **11–14s**（它要串行查多个平台，再并发拉几十个分片）。
     *
     * <p><b>但给聚合 12 秒也不对</b>：用户点了播放，12 秒画面里一条弹幕都没有，
     * 体感比"少一些弹幕"差得多。折中：
     * <ul>
     *   <li>聚合<b>排第一</b> → 10s。用户明确选了"弹幕 API 优先"，就该等它；
     *       10s 是从实测 11–14s 里取的保守下界（多数命中在 9–11s）。</li>
     *   <li>聚合排后面 → 10s（2026-11-19 从 6s 提高）。腾讯 360 链冷抓实测
     *       6.10s / 8.08s 两次都卡在更低的预算上返回 0 条，而分片本身只需
     *       3–5s；差的是 360 搜索的 1–3s。360 结果现已缓存 5 分钟。</li>
     *   <li>没有聚合（纯直连）→ 10s。</li>
     * </ul>
     */
    private static long danmakuFirstScreenMs(String[] order) {
        if (order.length > 0 && "aggregator".equals(order[0])) return 10_000L;
        /*
         * 10 秒（2026-11-19 实测）。
         *
         * 腾讯 360 链冷抓（360 搜索 1–3 秒 + 分片表 + 90 个分片 4 并发）
         * 实测到 8.08 秒仍未完成：6 秒预算返回 0 条、8 秒预算也落空，
         * 后台补全随后才写入 27,127 条。360 结果已做 5 分钟缓存，同剧连看
         * 时后续集只需分片（~5 秒）；首集仍可能 8 秒+，所以给 10 秒。
         * 弹幕是异步加载，不阻塞视频播放；真没弹幕时多等 2 秒可接受。
         */
        return 10_000L;
    }

    /**
     * 腾讯自动抓取：先问 360 要这一集的精确 vid，拿不到再回退老的 cid 路。
     *
     * <p>走 360 而不是 {@link #searchTencent}：360 的 seriesPlaylinks 直接给出
     * 每集的 vid（如 {@code j4102tpddr4}），省掉 cid → float_vinfo2 → vid
     * 这一步（额外一次请求，且对未上线/超前点播的集经常换不到）。
     *
     * <p>受 {@link #isTencentAutoEnabled()} 控制：用户在设置页取消勾选
     * 「腾讯自动抓取」时，这一档整个跳过（手动搜索里仍然有腾讯候选）。
     */
    private static String fetchDanmakuFromTencent(String clean, int ep, int year) {
        if (!isTencentAutoEnabled()) {
            System.err.println("[danmaku] tencent auto disabled by policy");
            return "";
        }
        try {
            String vid = tencentVidFrom360(clean, ep);
            if (vid != null && !vid.isEmpty()) {
                String s = fetchTencentXml(vid, ep);
                if (!s.isEmpty()) {
                    System.err.println("[danmaku] tencent(360) ok for " + clean + " ep" + ep
                            + " (" + s.length() + "B)");
                    return s;
                }
            }
        } catch (Throwable t) {
            System.err.println("[danmaku] tencent via 360 threw: " + t);
        }
        try {
            List<JSONObject> tx = searchTencent(clean);
            if (!tx.isEmpty()) {
                String cid = tx.get(0).optString("id", "").split(":")[1];
                String s = fetchTencentByCid(cid, ep);
                if (!s.isEmpty()) {
                    System.err.println("[danmaku] tencent ok (" + s.length() + "B)");
                    return s;
                }
                System.err.println("[danmaku] tencent empty for " + clean);
            }
        } catch (Throwable t) {
            System.err.println("[danmaku] tencent threw: " + t);
        }
        return "";
    }

    /**
     * 聚合站抓取（自建 danmu_api + 内置镜像），并发取最快成功的那个。
     *
     * <p>两个阶段：
     * <ol>
     *   <li>Fongmi 协议（{@code /api/v2/fongmi/danmaku} 先拿候选列表再取 XML）</li>
     *   <li>简单聚合接口兜底（直接返回 XML）</li>
     * </ol>
     */
    private static String fetchDanmakuFromAggregators(String clean, int ep, int year, String part) {
        String[] hosts = danmakuHosts();
        if (hosts.length == 0) {
            // 全部在冷却期：直接跳过这一档，别白等 9 秒预算
            System.err.println("[danmaku] all aggregator hosts in cooldown, skipped");
            return "";
        }
        /*
         * ★ 自建地址优先，且**所有**自建地址都参与（2026-11-09 修）。
         *
         * 旧实现只看 hosts[0]：用户配了多个自建镜像时，后面的会被静默忽略。
         * 现在把自建 host 全部放进池里并发试，先成功先用；只有没有任何自建
         * 地址时才用内置镜像（避免死镜像把整条链拖到 9 秒以上）。
         */
        List<String> customHosts = new ArrayList<>();
        for (String h : hosts) {
            if (isCustomDanmakuHost(h)) customHosts.add(h);
        }
        boolean isCustom = !customHosts.isEmpty();
        String[] pool = isCustom ? customHosts.toArray(new String[0]) : hosts;
        System.err.println("[danmaku] aggregator trying " + pool.length
                + (isCustom ? " (custom pool)" : " (builtin pool)") + ": "
                + java.util.Arrays.toString(pool));
        long t0 = System.currentTimeMillis();

        /*
         * ★ 只有一个 host 时**在当前线程直接跑**，绝不提交回 {@link #pool()}。
         *
         * 踩过（2026-11-02 实测，17 秒 miss）：`fetchDanmakuAuto0` 现在是并发抢占，
         * 它自己就跑在 POOL 的线程上、还占着 2~3 个槽。这里再往**同一个池**
         * 提交任务，池（12 线程）一旦被别的播放/搜索请求占满，新任务就永远
         * 排不上队 —— 外层等满 deadline 判 miss，日志是
         * 「aggregator miss after 17490ms」，而同一个 host 单独测只要 1.4 秒。
         * 这是典型的"池内提交同池任务"自锁：任务等的是自己占着的资源。
         *
         * 自建地址只有 1 个时本来也没有并发收益。
         */
        if (pool.length == 1) {
            String h = pool[0];
            try {
                // 带 {name}/{episode} 的模板（配置里的 danmaku 字段常见形态）
                // 不是弹弹play 三段式，必须走模板替换后直接取
                String b = isDanmakuTemplate(h)
                        ? fetchDanmakuByTemplate(h, clean, ep)
                        : fetchDanmakuByProtocol(h, clean, ep, year, part);
                boolean ok = b != null && b.contains("<d ");
                markDanmakuHost(h, ok);
                if (ok) {
                    System.err.println("[danmaku] aggregator ok in "
                            + (System.currentTimeMillis() - t0) + "ms");
                    return b;
                }
            } catch (Throwable t) {
                markDanmakuHost(h, false);
            }
            System.err.println("[danmaku] aggregator miss after "
                    + (System.currentTimeMillis() - t0) + "ms");
            return "";
        }

        List<java.util.concurrent.Future<String>> fs = new ArrayList<>();
        for (String h : pool) {
            final int epf = ep;
            fs.add(pool().submit(() -> {
                try {
                    // 多个自建 host 里也可能混着模板地址（配置 danmaku 字段），
                    // 不能一律按弹弹play 三段式处理。
                    String b = isDanmakuTemplate(h)
                            ? fetchDanmakuByTemplate(h, clean, epf)
                            : fetchDanmakuByProtocol(h, clean, epf, year, part);
                    boolean ok = b != null && b.contains("<d ");
                    // 只记"被调用过且失败"。成功也记（清掉旧的失败标记）。
                    // 注意这里不区分"站挂了"和"这站没这部剧"——两者都是
                    // "这个 host 此刻没给结果"，冷却它对两者都合理。
                    markDanmakuHost(h, ok);
                    return ok ? b : null;
                } catch (Throwable t) {
                    markDanmakuHost(h, false);
                    return null;
                }
            }));
        }
        /*
         * ★ 自建地址的 deadline 必须 ≥ 25 秒（2026-11-02 MuMu 实测）。
         *
         * 实测三段耗时（TV → OECT danmu_api）：
         *   /api/v2/search/anime  54ms
         *   /api/v2/bangumi       91ms   （累计 ~145ms）
         *   /api/v2/comment       **9375ms**  ← 大头在这
         * 合计 9.5 秒。原来 deadline 设 8 秒，正好把**已经有完整内容**的
         * 请求判成超时，于是降级链落到 iqiyi（7978 条 vs danmu_api 的
         * 15162 条）—— 现象是"配了 API 优先但用的还是内置"。
         *
         * 为什么 comment 这么慢：danmu_api 要现从上游（爱奇艺/腾讯/360…）
         * 抓取、合并、去重、转格式，1.1MB XML 是一边抓一边吐的。
         * 自建地址值得等——它是用户明确配置的、且内容更全。
         *
         * 内置镜像保持 9 秒：它们是"兜底"，慢的就该让位给内置直连。
         */
        long deadline = System.currentTimeMillis() + (isCustom ? 28_000L : 9_000L);
        /*
         * 按「谁先成功」收，不是按数组顺序阻塞。
         *
         * 旧实现 `for (f : fs) f.get(left)` 会先等 pool[0]：用户配的多个
         * 自建镜像里第一个很慢时，第二个即使 200ms 就返回也要陪着等。
         * 现在轮询 isDone()，先成功先用（2026-11-09）。
         */
        List<Integer> pending = new ArrayList<>();
        for (int i = 0; i < fs.size(); i++) pending.add(i);
        while (!pending.isEmpty() && System.currentTimeMillis() < deadline) {
            boolean anyDone = false;
            for (int k = pending.size() - 1; k >= 0; k--) {
                int idx = pending.get(k);
                if (!fs.get(idx).isDone()) continue;
                pending.remove(k);
                anyDone = true;
                String b = null;
                try {
                    b = fs.get(idx).get(0, java.util.concurrent.TimeUnit.MILLISECONDS);
                } catch (Exception ignored) {
                }
                if (b != null && b.contains("<d ")) {
                    System.err.println("[danmaku] aggregator ok in "
                            + (System.currentTimeMillis() - t0) + "ms");
                    return b;
                }
            }
            if (!anyDone) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        System.err.println("[danmaku] aggregator miss after "
                + (System.currentTimeMillis() - t0) + "ms");
        return "";
    }

    /**
     * 这个 host 是不是用户配的（policy 的 danmakuApi 或 MEOW_DANMAKU_API）。
     *
     * <p>用来区分"自建地址"和"内置镜像"：前者通常 5ms 就返回，
     * 后者多为死域名、每个要等满超时。混在一起并发时，死镜像会把
     * 整条链拖到 9 秒以上，用户体感是"切集后弹幕半天不出来"。
     */
    private static boolean isCustomDanmakuHost(String host) {
        if (host == null || host.isEmpty()) return false;
        for (String builtin : DANMAKU_HOSTS) {
            if (builtin.equals(host)) return false;
        }
        return true;
    }

    /** 缓存命中时取回命中源；没有记录就返回 unknown（老缓存没这个字段）。 */
    private static String cachedSource(String cacheKey) {
        String s = DANMAKU_SRC_CACHE.get(cacheKey);
        return s == null || s.isEmpty() ? "unknown" : s;
    }

    /**
     * 简易 TTL 缓存：条数 + 字符数双预算，超过就清最旧的。
     *
     * <p>原实现只限 24 条。但同一个缓存同时存 `tx|vid` / `iq|tvId` / `dm|title|ep`，
     * 一集可能占 2–3 条；而一集 4.2 万条弹幕的 XML 是 4.19MB（约 3.2M 字符，
     * String 在 JVM 里 UTF-16 约 6.4MB）。24 条最坏可到 150–300MB，OECT
     * 512MB 内存的机器上很危险。现在按 8 条 / 16M 字符（约 32MB UTF-16）双限，
     * 约等于“最近 3–4 份大 XML”，够快速返回上一集，又不会把堆吃穿。
     */
    private static final class TtlCache {
        private final java.util.LinkedHashMap<String, Object[]> map =
                new java.util.LinkedHashMap<>(32, 0.75f, true);
        private final int maxEntries;
        private final long maxChars;
        /** 当前所有 value.length() 之和（字符数，非字节） */
        private long chars = 0;

        TtlCache() {
            this(24, Long.MAX_VALUE);
        }

        TtlCache(int maxEntries, long maxChars) {
            this.maxEntries = Math.max(1, maxEntries);
            this.maxChars = Math.max(1L, maxChars);
        }

        synchronized void put(String key, String value, long ttlMs) {
            Object[] old = map.put(key, new Object[]{value, System.currentTimeMillis() + ttlMs});
            if (old != null) chars -= ((String) old[0]).length();
            chars += value.length();
            /*
             * 双预算：任一条超了就淘汰最久未用的。单条 value 本身超过
             * maxChars 时，循环会把它自己淘汰掉（缓存不生效，但不会 OOM）。
             */
            while (map.size() > maxEntries || chars > maxChars) {
                /*
                 * 必须从 entrySet 迭代器直接取 value：这是 accessOrder=true 的
                 * LinkedHashMap，循环里再调 map.get(victimKey) 会把该键记一次
                 * “访问”并 modCount++，紧接着 it.remove() 就抛
                 * ConcurrentModificationException（实测 2026-11-19：put 32 次后
                 * size 仍是 31，淘汰从没生效过 → 缓存无上限增长）。
                 */
                java.util.Iterator<java.util.Map.Entry<String, Object[]>> it =
                        map.entrySet().iterator();
                if (!it.hasNext()) break;
                java.util.Map.Entry<String, Object[]> victim = it.next();
                chars -= ((String) victim.getValue()[0]).length();
                it.remove();
            }
        }

        /** 删除一个键（预取质量门用：低质量结果不能留着挡住主请求重抓）。 */
        synchronized void remove(String key) {
            Object[] old = map.remove(key);
            if (old != null) chars -= ((String) old[0]).length();
            if (chars < 0) chars = 0;
        }

        synchronized int size() {
            return map.size();
        }

        synchronized long chars() {
            return chars;
        }

        /**
         * 命中返回缓存值，未命中返回 {@code null}。
         *
         * <p><b>空串是有效值</b>：失败时写入的就是空串，当作"这次没弹幕"的负缓存。
         * 早先这里把空串当未命中返回 null，导致负缓存永远不生效——
         * 已死的源每次请求都会被重新打一遍（实测确认，工作流复核也抓到同一点）。
         * 调用方要区分"没缓存"和"缓存了空"，看返回值是否为 null 即可。
         */
        synchronized String get(String key) {
            Object[] v = map.get(key);
            if (v == null) return null;
            if ((Long) v[1] < System.currentTimeMillis()) {
                map.remove(key);
                chars -= ((String) v[0]).length();
                if (chars < 0) chars = 0;
                return null;
            }
            return (String) v[0];
        }
    }

    private static final TtlCache DANMAKU_CACHE = new TtlCache(8, 16_000_000L);

    /**
     * 弹幕落盘缓存。
     *
     * <p>内存 TtlCache 进程重启就丢，而「断网可看」要求弹幕也在本地。
     * 落盘到 {@code <data>/cache/danmaku/}，按 key 的哈希命名（key 里有剧名/集数，
     * 直接当文件名会撞上非法字符与长度限制）。
     *
     * <p>读序：内存 → 磁盘 → 网络。只在拿到非空结果时写盘——空结果表示
     * "这集没弹幕"，存下来只会把磁盘塞满空文件。
     */
    private static final long DANMAKU_DISK_TTL_MS = core.VideoCache.DANMAKU_TTL_MS;

    /**
     * 弹幕缓存格式版本（2026-11-27 起）。
     *
     * <p>抓取/解析语义一变，磁盘里的旧 XML 就不再是"同一个东西"。本次修了腾讯
     * 分片时间轴（旧数据是「满 30 秒 / 空 30 秒」的错位版），而磁盘 TTL 是 30 天 ——
     * 不加版本门的话，老用户重看老剧仍拿错位弹幕，看起来像"修复没生效"。
     *
     * <p>做法：版本拼进**文件名**（md5(key|ver)），旧文件自然不命中，按 TTL/配额淘汰，
     * 不需要启动时扫目录删除（那会拖慢冷启动）。
     * 以后凡是改动「时间轴语义 / 候选选择」，都要递增这个版本。
     */
    private static final String DANMAKU_CACHE_VER = "v2";

    private static java.io.File danmakuCacheFile(String key) {
        try {
            java.nio.file.Path dir = core.DataPaths.dir("cache/danmaku");
            return dir.resolve(md5Hex(key + "|" + DANMAKU_CACHE_VER) + ".xml").toFile();
        } catch (Throwable t) {
            return null;
        }
    }

    private static String md5Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode());
        }
    }

    /**
     * 只判断"磁盘上有没有这一集的有效缓存"，**不动任何 LRU/active 状态**。
     *
     * <p>给预取端点用：它只是想知道"还差不差这一集"，如果复用
     * {@link #danmakuDiskGet}，探测本身就会刷新 lastModified 并把 activeKey
     * 改成被探测的那一集 —— 于是"检查下一集有没有缓存"这个纯读操作，
     * 反过来把正在播那集踢出保护范围。
     */
    private static boolean danmakuOnDiskUnread(String key) {
        java.io.File f = danmakuCacheFile(key);
        if (f == null || !f.isFile()) return false;
        if (System.currentTimeMillis() - f.lastModified() > DANMAKU_DISK_TTL_MS) return false;
        return f.length() > 0;
    }

    /** 磁盘缓存命中返回内容，否则 null。过期文件不在这里删（留给清理策略）。 */
    private static String danmakuDiskGet(String key) {
        java.io.File f = danmakuCacheFile(key);
        if (f == null || !f.isFile()) return null;
        if (System.currentTimeMillis() - f.lastModified() > DANMAKU_DISK_TTL_MS) return null;
        try {
            String s = new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            if (s.isEmpty()) return null;
            /*
             * 命中即刷新 lastModified（LRU 的"最近用过"信号）+ 标记"正在播"，
             * 让 enforceDanmakuQuota 不会把这一集删掉（见那里的注释）。
             */
            core.VideoCache.touchDanmaku(key);
            core.VideoCache.touchDanmakuFile(f.toPath());
            return s;
        } catch (Exception e) {
            return null;
        }
    }

    private static void danmakuDiskPut(String key, String xml) {
        if (xml == null || xml.isEmpty()) return;
        java.io.File f = danmakuCacheFile(key);
        if (f == null) return;
        try {
            java.nio.file.Files.write(f.toPath(), xml.getBytes(StandardCharsets.UTF_8));
            /*
             * 写完立刻检查配额（照搬视频缓存：写入点是唯一会让占用增长的地方，
             * 在这里检查最及时，不需要额外定时任务）。
             *
             * ★ 用 extraProtectKey 保住刚写完的这一份，**不要**调 touchDanmaku ——
             * 那会把它标成"正在播"，顶掉真正在播那集的保护。预取下一集时
             * 尤其致命：用户还在看 ep11，预取 ep12 却让 ep11 变成可淘汰，
             * 淘汰顺序恰好从最旧的 ep11 开始删（用户口径："别淘汰正在播那一集"）。
             */
            core.VideoCache.enforceDanmakuQuota(key);
        } catch (Exception e) {
            // 磁盘满/无权限只影响离线能力，绝不能影响在线播放
            System.out.println("[danmaku] 写盘失败 " + e.getClass().getSimpleName());
        }
    }

    /** 删除一集的磁盘缓存（预取质量门：低质量结果不能挡住主请求重抓）。 */
    private static void danmakuDiskRemove(String key) {
        try {
            java.io.File f = danmakuCacheFile(key);
            if (f != null && f.exists() && !f.delete()) {
                System.err.println("[danmaku] 低质量缓存删除失败: " + key);
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * 「这一集弹幕是哪个源给的」。与 DANMAKU_CACHE 同 key、同 TTL。
     *
     * <p>为什么单独一张表而不是塞进内容里：内容是给播放器吃的 XML，
     * 混进来源标记就破坏了 XML 格式；而且来源要能在缓存命中时仍然说出来。
     */
    // 来源标记只有几个字符：条数放宽，字符预算 1M 足够
    private static final TtlCache DANMAKU_SRC_CACHE = new TtlCache(256, 1_000_000L);

    /**
     * 爱奇艺 tvId → 时长（秒）。
     *
     * <p>取弹幕分片时必须有真实时长：分片数 = ceil(时长/300)。
     * 搜索阶段顺手把 {@code timeLength} 存进来，后续按 id 取弹幕就能命中；
     * 命中不了才去回查（见 {@code iqiyiDurationOf}）。
     */
    private static final Map<String, Integer> IQIYI_DURATION = new ConcurrentHashMap<>();

    private static int parseIntSafe(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return def;
        }
    }

    /**
     * 弹幕正文转成 XML 文本节点。
     *
     * 源站返回的正文可能已经带了 HTML 实体（实测腾讯会回 {@code &#128077;}），
     * 直接再转义 {@code &} 会变成 {@code &amp;#128077;}，前端 DOMParser 还原出的
     * 是一串字面量，屏幕上就显示成 {@code &#128077;} 而不是表情。
     * 所以先把已知实体解回字符，再统一转义一次；重复调用结果稳定（幂等）。
     */
    private static String escapeXmlText(String s) {
        if (s == null || s.isEmpty()) return "";
        String v = s;
        // 只解 XML 预定义实体和数字实体，其它自定义实体原样保留由下一步转义
        if (v.indexOf('&') >= 0) {
            v = v.replace("&lt;", "<").replace("&gt;", ">")
                    .replace("&quot;", "\"").replace("&apos;", "'")
                    .replace("&amp;", "&");
            v = decodeNumericEntities(v);
        }
        return v.replace("&", "&amp;").replace("<", "&lt;")
                .replace(">", "&gt;").replace("\"", "&quot;");
    }

    /** 把 {@code &#123;} / {@code &#x1F44D;} 解成字符；越界或非法引用原样保留 */
    private static String decodeNumericEntities(String s) {
        int amp = s.indexOf("&#");
        if (amp < 0) return s;
        StringBuilder sb = new StringBuilder(s.length());
        int i = 0;
        while (i < s.length()) {
            if (s.charAt(i) == '&' && i + 2 < s.length() && s.charAt(i + 1) == '#') {
                int start = i + 2;
                boolean hex = start < s.length() && (s.charAt(start) == 'x' || s.charAt(start) == 'X');
                int numStart = hex ? start + 1 : start;
                int j = numStart;
                while (j < s.length() && j - numStart < 8
                        && Character.digit(s.charAt(j), hex ? 16 : 10) >= 0) {
                    j++;
                }
                if (j > numStart && j < s.length() && s.charAt(j) == ';') {
                    try {
                        int cp = Integer.parseInt(s.substring(numStart, j), hex ? 16 : 10);
                        if (Character.isValidCodePoint(cp)
                                && !(cp >= 0xD800 && cp <= 0xDFFF)) {
                            sb.appendCodePoint(cp);
                            i = j + 1;
                            continue;
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
            sb.append(s.charAt(i));
            i++;
        }
        return sb.toString();
    }

    /** 按片名走爱奇艺官方：搜索 → 取 tvId → Bullet 分片。 */
    private static String fetchIqiyiByTitle(String clean, int ep, int year) {
        try {
            String searchUrl = IQIYI_SEARCH + URLEncoder.encode(clean, "UTF-8");
            // ★ 12 秒 → 4 秒（2026-11-27）：与 searchIqiyi 同一个理由 ——
            // connect+read 各一份 = 最坏 8 秒；搜不到时它本来要 8.4 秒才回。
            String body = fetchText(searchUrl, 4_000, IQIYI_REFERER);
            if (body == null) {
                System.err.println("[danmaku] iqiyi search: null response");
                return "";
            }
            if (!body.trim().startsWith("{")) {
                System.err.println("[danmaku] iqiyi search: non-json " + body.length() + "B: "
                        + body.substring(0, Math.min(100, body.length())));
                return "";
            }
            JSONObject data = new JSONObject(body).optJSONObject("data");
            JSONArray docs = data == null ? null : data.optJSONArray("docinfos");
            if (docs == null) {
                System.err.println("[danmaku] iqiyi search: no docinfos");
                return "";
            }
            JSONObject best = null;
            JSONArray bestVids = null;
            int bestScore = Integer.MIN_VALUE;
            for (int i = 0; i < docs.length(); i++) {
                JSONObject album = docs.optJSONObject(i).optJSONObject("albumDocInfo");
                if (album == null) continue;
                if (!IQIYI_CHANNEL.matcher(album.optString("channel", "")).matches()) continue;
                JSONArray vids = album.optJSONArray("videoinfos");
                if (vids == null || vids.length() == 0) continue;
                int score = danmakuTitleScore(clean, album.optString("albumTitle", clean),
                        vids.length(), ep, year);
                if (score > bestScore) {
                    bestScore = score;
                    best = album;
                    bestVids = vids;
                }
            }
            if (best == null || bestVids == null) return "";
            /*
             * ★ 优先按 itemNumber 匹配（2026-11-29）：综艺一期拆两集、合集里混花絮时
             *   列表下标 ≠ 集号 —— 位置下标会拿到上一期的「下」或花絮条目。
             *   itemNumber 是爱奇艺自己的集号；没有一条相符才退回位置下标
             *   （普通剧集 itemNumber 顺序 == 下标，结果一致）。
             */
            JSONObject v = null;
            for (int k = 0; k < bestVids.length(); k++) {
                JSONObject cand = bestVids.optJSONObject(k);
                if (cand != null && cand.optInt("itemNumber", -1) == ep) {
                    v = cand;
                    break;
                }
            }
            if (v == null) {
                int idx = Math.max(0, Math.min(ep - 1, bestVids.length() - 1));
                v = bestVids.optJSONObject(idx);
            }
            if (v == null) return "";
            String tvId = String.valueOf(v.optLong("tvId", 0));
            if (tvId.length() < 8) return "";
            // 必须传真实时长：分片数 = ceil(时长/300)，传集数会只下 1 片
            int dur = v.optInt("timeLength", 0);
            return fetchIqiyiBulletXml(tvId, dur);
        } catch (Throwable t) {
            System.err.println("[danmaku] iqiyi by title: " + t);
        }
        return "";
    }

    /**
     * 腾讯弹幕：走 {@code dm.video.qq.com/barrage/} 的**分片**接口。
     *
     * <p>旧实现用 {@code mfm.video.qq.com/danmu?second=N} 翻页，实测 {@code second}
     * 完全不生效（每次都返回同一批 300 条、timepoint 全在 0~29 秒），
     * 拼出来是"全部堆在第 0 秒"，所以那条线一直被默认关闭。
     * 新实现按官方分片表逐片取，时间轴真实。
     *
     * <p>分片按 30 秒切（{@code segment_name} 形如 {@code t/v1/30000/60000}，
     * 单位毫秒）。{@code barrage_list[].time_offset} 是**片内**毫秒偏移，
     * 绝对秒 = 片起点/1000 + time_offset/1000。
     *
     * <p>并发 4：分片数可达 90+（45 分钟片），串行会把搜索拖到十几秒。
     * 只取"有内容"的分片，空片直接跳过——合集类视频常有大量空段。
     */
    /**
     * 腾讯 content_style（JSON 字符串）→ B 站模式：position 2=顶部→5、3=底部→4。
     *
     * <p><b>证据等级</b>：2/3 的语义来自 danmu_api 内置 dan-any 的
     * {@code mapPositionToMode}；我们自己抓的 34,602 条（《流浪地球2》60 个分片）
     * 只出现 position 缺失/1，没有 2/3，所以这条映射目前是**待观测**的。
     * position=1 与 track_type=1、gradient 颜色同时出现，更像"彩色普通弹幕"，
     * 不能当顶部；track_type 也不是位置（1 与渐变评论相关）。真遇到 2/3 再按
     * 实际渲染效果校准。
     */
    private static int tencentDanmakuMode(String contentStyle) {
        if (contentStyle == null || contentStyle.isEmpty()) return 1;
        try {
            int pos = new org.json.JSONObject(contentStyle).optInt("position", 0);
            if (pos == 2) return 5;
            if (pos == 3) return 4;
        } catch (Exception ignored) {
        }
        return 1;
    }

    /** 腾讯 content_style 里的颜色（"#RRGGBB" / "RRGGBB"），没有返回 null。 */
    private static String tencentStyleColor(String contentStyle) {
        if (contentStyle == null || contentStyle.isEmpty()) return null;
        try {
            String c = new org.json.JSONObject(contentStyle).optString("color", "");
            return c.isEmpty() ? null : c;
        } catch (Exception ignored) {
            return null;
        }
    }

    /** 腾讯 content_style 的 gradient_colors（数组）→ "RRGGBB,RRGGBB"；不足两色返回 null。 */
    private static String tencentStyleGradient(String contentStyle) {
        if (contentStyle == null || contentStyle.isEmpty()) return null;
        try {
            org.json.JSONArray arr = new org.json.JSONObject(contentStyle)
                    .optJSONArray("gradient_colors");
            if (arr == null || arr.length() < 2) return null;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < arr.length() && i < 4; i++) {
                String c = arr.optString(i, "").trim();
                if (c.startsWith("#")) c = c.substring(1);
                if (!c.matches("(?i)[0-9a-f]{6}")) return null;
                if (sb.length() > 0) sb.append(',');
                sb.append(c.toUpperCase());
            }
            return sb.toString();
        } catch (Exception ignored) {
            return null;
        }
    }

    /** 腾讯 vid → 正片时长（秒）；拿不到返回 0（调用方不过滤）。 */
    private static final Map<String, Integer> TENCENT_DURATION = new ConcurrentHashMap<>();

    private static int tencentDurationOf(String vid) {
        if (vid == null || vid.isEmpty()) return 0;
        Integer cached = TENCENT_DURATION.get(vid);
        if (cached != null) return cached;
        int sec = 0;
        String body = null;
        try {
            /*
             * 必须用 fetchText（DoH + Host 头），不能用 fetchTextPlain：
             * 本机挂 TUN（OpenClash）时 vv.video.qq.com 会被系统 DNS 解析成
             * 198.18.x 的 fake-ip，普通 HttpURLConnection 直接超时（实测
             * duration unknown，而同 URL 的 curl 正常）。
             */
            body = fetchText("https://vv.video.qq.com/getinfo?vids=" + vid
                    + "&platform=101001&charge=0&otype=json", 6_000, TENCENT_REFERER);
            if (body != null) {
                /*
                 * 响应是 JSONP（QZOutputJson={...};）。td 实测是**字符串**
                 * （"td":"2730.22"），不是数字——只匹配裸数字会让所有集都
                 * duration unknown（2026-11-19 实测踩过）。
                 */
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("\"td\"\\s*:\\s*\"?([0-9]+(?:\\.[0-9]+)?)")
                        .matcher(body);
                if (m.find()) sec = (int) Math.ceil(Double.parseDouble(m.group(1)));
            }
        } catch (Throwable ignored) {
        }
        if (sec > 0) {
            if (TENCENT_DURATION.size() > 512) TENCENT_DURATION.clear();
            TENCENT_DURATION.put(vid, sec);
        } else {
            System.err.println("[danmaku] tencent duration unknown for " + vid
                    + " body=" + (body == null ? "null"
                        : body.length() + ":" + body.substring(0, Math.min(120, body.length()))));
        }
        return sec;
    }

    private static String fetchTencentXml(String vid, int ep) {
        String cacheKey = "tx|" + vid;
        String cached = DANMAKU_CACHE.get(cacheKey);
        if (cached != null) return cached;

        // 1) 分片表
        String baseBody = fetchTextPlain(TENCENT_SEG_BASE + vid, 12_000, TENCENT_REFERER);
        if (baseBody == null) return "";
        int bst = baseBody.indexOf('{');
        if (bst < 0) return "";
        org.json.JSONObject base;
        org.json.JSONObject idx;
        try {
            base = new org.json.JSONObject(baseBody.substring(bst));
            idx = base.optJSONObject("segment_index");
        } catch (Exception e) {
            return "";
        }
        if (idx == null) return "";

        // 2) 按起点排序（JSON 对象无序，必须显式排序才能正确累加绝对时间）
        List<Object[]> segs = new ArrayList<>();
        java.util.Iterator<String> it = idx.keys();
        while (it.hasNext()) {
            String k = it.next();
            org.json.JSONObject s = idx.optJSONObject(k);
            if (s == null) continue;
            String name = s.optString("segment_name", "");
            if (name.isEmpty()) continue;
            long startMs = 0;
            try {
                startMs = Long.parseLong(k);
            } catch (Exception ignored) {
                // 键不是数字时退回 segment_start 字段
                try {
                    startMs = Long.parseLong(s.optString("segment_start", "0"));
                } catch (Exception ignored2) {
                }
            }
            segs.add(new Object[]{startMs, name});
        }
        if (segs.isEmpty()) return "";
        segs.sort((a, b) -> Long.compare((Long) a[0], (Long) b[0]));

        // 3) 并发取片（腾讯分片实测 90+ 片；并发 8 把 6.5s 压到 ~4s。
        //    爱奇艺那条仍是 4，别混——腾讯 dm.video.qq.com 没观察到限流）
        java.util.concurrent.Semaphore gate = new java.util.concurrent.Semaphore(8);
        List<String[]> all = java.util.Collections.synchronizedList(new ArrayList<>());
        try {
            List<java.util.concurrent.Future<?>> fs = new ArrayList<>();
            for (Object[] s : segs) {
                final long startMs = (Long) s[0];
                final String name = (String) s[1];
                fs.add(burstSubmit(gate, () -> {
                    String body = fetchTextPlain(TENCENT_SEG_PART + vid + "/" + name,
                            10_000, TENCENT_REFERER);
                    if (body == null) return null;
                    int st = body.indexOf('{');
                    if (st < 0) return null;
                    try {
                        org.json.JSONArray list = new org.json.JSONObject(body.substring(st))
                                .optJSONArray("barrage_list");
                        if (list == null || list.length() == 0) return null;
                        /*
                         * 诊断（2026-11-02，2026-11-27 收口）：腾讯原始分片到底有没有
                         * 颜色字段？抓取层把颜色写死成白色 16777215，全站 4 万条全白。
                         *
                         * ★ 原来每个分片都打一整份 key 列表 + 320 字样本（实测一次
                         *   弹幕请求 91 行、约 64KB），属于典型的"调试打印忘了关"。
                         *   现在只在打开 MEOW_LOG_LEVEL=debug 时打一次，且进环形缓冲
                         *   （tag=danmaku），不再刷 stdout。
                         */
                        if (core.LogBuffer.debugEnabled()) {
                            org.json.JSONObject probe = list.optJSONObject(0);
                            if (probe != null) {
                                String s0 = probe.toString();
                                core.LogBuffer.debug("danmaku", "tencent seg keys = "
                                        + probe.names()
                                        + " | sample = " + s0.substring(0, Math.min(320, s0.length())));
                            }
                        }
                        /*
                         * ★ time_offset 是**整集绝对毫秒**，不是片内偏移（2026-11-27 实测）。
                         *
                         * 腾讯把一集切成 30 秒一片（45 分钟 = 91 片），每片硬顶 600 条；
                         * 第 2 片的 time_offset 范围就是 30000..59000，第 3 片 60000..89000。
                         * 旧代码写 {@code absMs = startMs + off}，等于**又加了一遍片起点**：
                         * <pre>
                         *   片1 (start=30s) 的弹幕 → 落到 60..89 秒
                         *   片2 (start=60s) 的弹幕 → 落到 120..149 秒
                         * </pre>
                         * 结果时间轴变成「有弹幕 30 秒 / 空 30 秒」规律交替 ——
                         * 用户看到的就是"弹幕潮汐"（实测 45 个 31 秒空窗）。
                         * 更糟的是一半弹幕被推到片长之外，被下面的 over-duration 砍掉
                         * （庆余年第二季 ep1：54,435 条只剩 27,550 条）。
                         *
                         * 兼容老格式：有的 vid 的 time_offset 确实是片内相对值
                         * （片 1 的 min≈0）。用「该片最小 time_offset 是否 >= 片起点」
                         * 判断语义，两种格式都能对。
                         */
                        long minOff = Long.MAX_VALUE;
                        for (int i = 0; i < list.length(); i++) {
                            org.json.JSONObject c0 = list.optJSONObject(i);
                            if (c0 == null) continue;
                            try {
                                long o0 = Long.parseLong(c0.optString("time_offset", "0"));
                                if (o0 >= 0 && o0 < minOff) minOff = o0;
                            } catch (Exception ignored) {
                            }
                        }
                        /*
                         * 判据取「最小值 ≥ 片起点的一半」而不是「≥ 片起点」：
                         * 腾讯的片**允许跨片重叠** —— 实测片 330s 里的 time_offset
                         * 从 310000 起（比片头早 20 秒）。用「≥ startMs」会把这种片
                         * 误判成相对格式，再叠一次片起点，那一整片弹幕就被推到 640 秒外。
                         */
                        final boolean offIsAbsolute = minOff == Long.MAX_VALUE
                                || minOff >= startMs / 2;
                        for (int i = 0; i < list.length(); i++) {
                            org.json.JSONObject c = list.optJSONObject(i);
                            if (c == null) continue;
                            String text = c.optString("content", "").trim();
                            if (text.isEmpty()) continue;
                            long off = 0;
                            try {
                                off = Long.parseLong(c.optString("time_offset", "0"));
                            } catch (Exception ignored) {
                            }
                            long absMs = offIsAbsolute ? off : startMs + off;
                            /*
                             * 颜色：优先读上游字段，读不到退回白色（16777215）。
                             *
                             * 腾讯分片对不同的 vid 返回的字段并不一致 —— 老接口用
                             * {@code color}，部分片用 {@code content_color} / {@code fontcolor}，
                             * 还有的干脆不带颜色。做成"多字段探测 + 白色兜底"，
                             * 有新字段时不用再改代码。
                             *
                             * 值域兼容三种写法：十进制 RGB（16777215）、"#RRGGBB"、
                             * 六位十六进制（ffffff）——统一归到十进制喂给 p 字段，
                             * 前端 parseDanmakuXml 直接 parseInt(...,10) 就能用。
                             */
                            String color = "16777215";
                            /*
                             * 位置（顶部/底部）只在 content_style 的 JSON 里：
                             * position 2=顶部、3=底部（0/缺省=滚动）。腾讯没有
                             * 独立的 mode 字段（track_type 在实测样本里恒 0，
                             * 不是位置）。这里转成 B 站约定：4=底部、5=顶部。
                             * 颜色也优先从同一段 JSON 取（content_style.color）。
                             */
                            String styleRaw = c.optString("content_style", "");
                            int mode = tencentDanmakuMode(styleRaw);
                            String styleColor = tencentStyleColor(styleRaw);
                            String styleGradient = tencentStyleGradient(styleRaw);
                            int weight = Math.max(0, Math.min(100_000, c.optInt("show_weight", 0)));
                            try {
                                String raw = styleColor;
                                if (raw == null || raw.isEmpty()) {
                                    for (String k : new String[]{
                                            "color", "content_color", "fontcolor", "font_color"}) {
                                        String v = c.optString(k, "");
                                        if (!v.isEmpty()) { raw = v; break; }
                                    }
                                }
                                if (raw != null) {
                                    raw = raw.trim();
                                    if (raw.startsWith("#")) raw = raw.substring(1);
                                    int rgb;
                                    if (raw.matches("(?i)[0-9a-f]{6}")) {
                                        rgb = Integer.parseInt(raw, 16);
                                    } else if (raw.matches("\\d+")) {
                                        rgb = Integer.parseInt(raw);
                                    } else {
                                        rgb = -1;
                                    }
                                    // 只接受合法 RGB 范围；0 是"纯黑"，在多数深色背景上
                                    // 等于看不见，按上游缺省处理成白色
                                    if (rgb > 0 && rgb <= 0xFFFFFF) {
                                        color = String.valueOf(rgb);
                                    }
                                }
                            } catch (Exception ignored) {
                            }
                            /*
                             * 保留毫秒（absMs 本来就是毫秒）。原来整数除法会向下
                             * 取整到秒，弹幕最多提前 1 秒；腾讯分片自带
                             * time_offset 毫秒精度，没有理由丢掉。
                             * Double.toString 永远用 '.'，不受默认 Locale 影响。
                             */
                            all.add(new String[]{String.valueOf(absMs / 1000.0),
                                    color, escapeXmlText(text), String.valueOf(mode),
                                    styleGradient, weight > 0 ? String.valueOf(weight) : null});
                        }
                    } catch (Exception ignored) {
                    }
                    return null;
                }));
            }
            for (java.util.concurrent.Future<?> f : fs) {
                try {
                    f.get(12, java.util.concurrent.TimeUnit.SECONDS);
                } catch (Exception ignored) {
                }
            }
        } finally {
            // 共享 BURST_POOL，不需要 shutdownNow
        }
        if (all.isEmpty()) return "";

        List<String[]> sorted;
        synchronized (all) {
            sorted = new ArrayList<>(all);
        }
        // 时间现在是小数秒（保留毫秒），排序必须按 double，不能 Integer.parseInt
        sorted.sort((x, y) -> Double.compare(Double.parseDouble(x[0]), Double.parseDouble(y[0])));
        /*
         * 时长校验：腾讯分片里常见 30% 以上的弹幕时间超过正片长度
         * （花絮/预告/其他版本的死数据）。前端 filterByDuration 会过滤，
         * 但后端缓存里留着会白占内存/带宽，还会让 tellLaterIfBetter 的
         * 总条数比较被死数据带偏。拿到真实时长后在这里先删掉。
         * getinfo 失败（0）就不过滤，保持原行为。
         */
        int durSec = tencentDurationOf(vid);
        if (durSec > 0 && !sorted.isEmpty()) {
            final int limit = durSec + 5;
            int before = sorted.size();
            /*
             * 先计数再决定删不删：td 理论上可能是预告/片段/花絮的时长，
             * 一旦拿到 30 秒的 td，removeIf 会把整集 27k 条全删光。
             * 正常正片保留率实测约 50%（54,535 → 27,549）；低于 20%
             * 说明这个 td 不可信，整段过滤放弃，宁可留死数据也不能没弹幕。
             */
            int over = 0;
            for (String[] x : sorted) {
                if (Double.parseDouble(x[0]) > limit) over++;
            }
            if (over > 0 && before - over < before * 0.2) {
                System.err.println("[danmaku] tencent " + vid + " duration rejected"
                        + " (td=" + durSec + "s, would drop " + over + "/" + before + ")");
            } else if (over > 0) {
                sorted.removeIf(x -> Double.parseDouble(x[0]) > limit);
                System.err.println("[danmaku] tencent " + vid + " dropped " + over
                        + " over-duration (" + durSec + "s)");
            }
        }
        java.util.List<String[]> capped = capDanmakuList(sorted);
        if (capped.size() < sorted.size()) {
            // 截断前的真实条数 → ThreadLocal 带回 runDanmakuSource（本函数没有 clean/ep）
            DANMAKU_TOTAL_TL.set(new int[]{sorted.size()});
        }
        StringBuilder sb = new StringBuilder(capped.size() * 48 + 64);
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?><i>");
        for (String[] b : capped) {
            sb.append("<d p=\"").append(b[0]).append(",").append(b[3]).append(",25,")
                    .append(b[1]).append(",0,0,0,0\"");
            // 可选属性：g=渐变（逗号分隔 RRGGBB）、w=权重（同屏满时淘汰用）
            if (b.length > 4 && b[4] != null) sb.append(" g=\"").append(b[4]).append('"');
            if (b.length > 5 && b[5] != null) sb.append(" w=\"").append(b[5]).append('"');
            sb.append('>').append(b[2]).append("</d>");
        }
        sb.append("</i>");
        String xml = sb.toString();
        DANMAKU_CACHE.put(cacheKey, xml, 30 * 60_000L);
        return xml;
    }

    /**
     * 腾讯自动抓取开关（policy.json 的 {@code danmakuTencent}）。
     *
     * <p><b>默认值从 false 改成 true</b>（2026-11-02）：老实现用
     * {@code mfm.video.qq.com/danmu?second=N} 翻页，{@code second} 实测无效，
     * 拿到的弹幕全堆在第 0 秒 —— 那时默认关闭是对的。
     * 现在换成 {@code dm.video.qq.com/barrage/} 分片接口（见
     * {@link #fetchTencentXml}），时间轴实测覆盖 0~3983 秒、每 5 分钟约
     * 3000 条，可以放心参与自动抓取。
     *
     * <p>仍然保留开关：极少数片子的腾讯源是"预告/花絮"（分片表为空），
     * 关掉能少一次无效请求。显式写 {@code false} 才关，缺省即开。
     */
    private static boolean isTencentAutoEnabled() {
        try {
            // 走 DataPaths 而不是相对路径：工作目录可能是 /、PC 是安装目录，
            // 相对路径会读到"碰巧存在"的别人的 policy.json，表现为"开关时灵时不灵"。
            if (!core.DataPaths.exists("policy.json")) return true;
            String txt = core.DataPaths.read("policy.json");
            if (txt == null) return true;
            return new JSONObject(txt).optBoolean("danmakuTencent", true);
        } catch (Exception e) {
            return true;
        }
    }

    /** 朴素 GET（不经过 openStream 的 DoH/SSL 分支），返回文本。 */
    private static String fetchTextPlain(String url, int timeout, String referer) {
        HttpURLConnection c = null;
        try {
            url = idnUrl(url);
            c = (HttpURLConnection) new java.net.URL(url).openConnection();
            c.setConnectTimeout(timeout);
            c.setReadTimeout(timeout);
            c.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                            + "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36");
            if (referer != null) c.setRequestProperty("Referer", referer);
            if (c.getResponseCode() != 200) return null;
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    bos.write(buf, 0, n);
                    if (bos.size() > 8 * 1024 * 1024) break;
                }
                return new String(bos.toByteArray(), StandardCharsets.UTF_8);
            }
        } catch (Throwable t) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 通用 POST JSON（腾讯搜索用）。 */
    private static String postJson(String url, String json, String referer, int timeout) {
        try {
            HttpURLConnection c = openStream(url, referer, "Mozilla/5.0", true);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setConnectTimeout(timeout);
            c.setReadTimeout(timeout);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("User-Agent", "Mozilla/5.0");
            if (referer != null) c.setRequestProperty("Referer", referer);
            try (OutputStream os = c.getOutputStream()) {
                os.write(json.getBytes(StandardCharsets.UTF_8));
            }
            if (c.getResponseCode() != 200) return null;
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    bos.write(buf, 0, n);
                    if (bos.size() > 8 * 1024 * 1024) break;
                }
                return new String(bos.toByteArray(), StandardCharsets.UTF_8);
            }
        } catch (Throwable t) {
            return null;
        }
    }
    public static void handleDanmaku(HttpExchange ex) throws IOException {
        Map<String, String> q = Api.query(ex);
        String name = q.getOrDefault("name", "");
        String episode = q.getOrDefault("episode", "1");
        // 用户手选了具体弹幕源：直接用这个 url，不再走搜索
        String direct = q.getOrDefault("url", "");
        if (!direct.isEmpty()) {
            // 【坑】手动搜索里「直连」候选的 url 是我们自己的相对路径
            // （/api/proxy/danmaku/xml?id=iqiyi:...），不是外网地址。
            // 前端 proxyDanmakuByUrl() 会把它再包一层成
            // /api/proxy/danmaku?url=%2Fapi%2Fproxy%2Fdanmaku%2Fxml...
            // 这里如果直接 fetchText 相对路径，没有协议和主机，必然抛异常，
            // 结果是一条弹幕都没有 —— 表现为「直连候选点了没反应」。
            // 所以先识别自家路径，就地解析，不做 HTTP 自调用。
            String self = extractSelfDanmakuId(direct);
            if (self != null) {
                String xml = loadDanmakuById(self);
                sendText(ex, 200, xml, "text/xml; charset=utf-8");
                return;
            }
            // 手选直连源同样要短超时：20s 会把浏览器同源连接和 HTTP 线程
            // 一起占住，视频分片/换线请求排在后面。10s 拿不到就回空 XML。
            String body = fetchText(direct, 10_000);
            if (body == null || !body.contains("<d ")) body = "<?xml version=\"1.0\"?><i></i>";
            sendText(ex, 200, body, "text/xml; charset=utf-8");
            return;
        }
        if (name.isEmpty()) {
            sendText(ex, 200, "<?xml version=\"1.0\"?><i></i>", "text/xml; charset=utf-8");
            return;
        }
        String clean = cleanName(name);
        int epNo;
        try {
            epNo = parseEpisodeNo(episode);
        } catch (Exception e) {
            epNo = 1;
        }

        // 统一走多源优先级链（iqiyi → danmu_api → 联盟），带 TTL 缓存。
        // 顺序见 DANMAKU_PRIORITY；14 秒的旧串行路径已改为分片并行，命中缓存 ~0ms。
        // fresh=1：客户端 12 秒后台补全检查用，跳过缓存强制重抓一次。
        boolean fresh = "1".equals(q.getOrDefault("fresh", ""));
        // 上一集手选过平台 → 这一集优先同平台（前端 dmManualSource 透传）
        String prefer = q.getOrDefault("prefer", "").trim();
        /*
         * 年份（可选）：同名不同年的剧靠它区分（三体 2022 动画 / 2023 剧版、
         * 凡人修仙传 2020 动漫 / 2025 真人剧）。来源两处：
         *   1) 前端从详情页 vod_year 透传的 {@code year}
         *   2) 片名自带 `(2023)` —— cleanName 会剥掉括号，所以从未清洗的 name 里补
         * 只作为打分依据，**不进缓存键**：未知（0）时该维度不生效，行为与以前一致。
         */
        int year = parseIntSafe(q.getOrDefault("year", "").trim(), 0);
        if (year <= 0) year = parseYearOf(name);
        /*
         * 上/中下分段：episode 参数是**原始集名**（"第3期 下"），分段就藏在里面。
         * 前端 proxyDanmaku 传的是 epName（播放列表里的集名），所以这里一定拿得到；
         * 解不出（普通剧集名）就是空串，链路行为与旧版一致（2026-11-29）。
         */
        String dmPart = parseEpisodePart(episode);
        String[] src = new String[1];
        String xml = fetchDanmakuAuto(clean, epNo, src, fresh, prefer, year, dmPart);
        String from = src[0] == null ? "unknown" : src[0];

        /*
         * ★ 主播放路径显式声明"这一集正在播"，配额淘汰时必须跳过它。
         *
         * 为什么放在这里而不是只靠写盘：预取也会写盘，两条路都会走
         * danmakuDiskPut，从写入侧分不出"用户在看"还是"顺手提前抓"。
         * 只有这个 handler 是播放器真正来取弹幕的入口。
         */
        if (!clean.isEmpty()) core.VideoCache.touchDanmaku("dm|" + clean + "|" + epNo);

        if (xml.isEmpty()) {
            System.err.println("[danmaku] all sources failed: " + clean + " ep" + epNo
                    + " hosts=" + Arrays.toString(danmakuHosts()));
            xml = EMPTY_DANMAKU_XML;
        }
        // 来源与空态都以响应头下发。
        // 为什么不塞进 XML：XML 是给人吃的格式（播放器 DOMParser），
        // 加自定义节点会破坏 `<i><d/></i>` 的约定；
        // 而响应头对播放器透明，前端却能在 fetch 后读到。
        ex.getResponseHeaders().set("X-Danmaku-Source", from);
        ex.getResponseHeaders().set("X-Danmaku-Count", String.valueOf(countTags(xml)));
        /*
         * 触发本次抓取用到的参数，原样回给前端（2026-11-29 用户要求：
         * 「补充弹幕来源、触发弹幕搜索所用的参数，便于定位弹幕对齐问题」）。
         *
         * 为什么走响应头而不是新增接口：播放器已经在这一条响应里拿到了
         * 来源/条数/空态，诊断信息跟着同一份数据走，不存在"面板读的和
         * 播放的不是同一次抓取"这种错位。头值必须是 ISO-8859-1，
         * 片名与分段都是中文，统一 URL 编码后交给前端 decode。
         */
        ex.getResponseHeaders().set("X-Danmaku-Params",
                "q=" + urlEnc(clean) + "&ep=" + epNo
                        + "&part=" + urlEnc(dmPart)
                        + "&year=" + year
                        + "&prefer=" + urlEnc(prefer)
                        + "&fresh=" + (fresh ? 1 : 0));
        // 触顶截断时告诉前端"真实总数"（前端据此把数字显示成 60000+）
        Integer trueTotal = DANMAKU_TOTAL.remove(clean + "|" + epNo);
        if (trueTotal != null && trueTotal > countTags(xml)) {
            ex.getResponseHeaders().set("X-Danmaku-Total", String.valueOf(trueTotal));
        }
        if (xml.isEmpty() || EMPTY_DANMAKU_XML.equals(xml)) {
            ex.getResponseHeaders().set("X-Danmaku-Empty", "1");
        }
        sendText(ex, 200, xml, "text/xml; charset=utf-8");
        return;
    }

    /** 空弹幕的标准回包。抽成常量：要能被"是不是空"的判断按值比较。 */
    private static final String EMPTY_DANMAKU_XML = "<?xml version=\"1.0\"?><i></i>";

    /**
     * 响应头用的 URL 编码：头值只允许 ISO-8859-1，中文必须转义。
     * 编码失败按空串处理 —— 诊断信息缺失不能影响弹幕本身。
     */
    private static String urlEnc(String s) {
        if (s == null || s.isEmpty()) return "";
        try {
            return java.net.URLEncoder.encode(s, "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    /** 数 `<d ` 出现次数——不解析 XML，仅用于给前端一个总条数（省得它自己数 DOM）。 */
    private static int countTags(String xml) {
        if (xml == null || xml.isEmpty()) return 0;
        int n = 0, i = 0;
        while ((i = xml.indexOf("<d ", i)) >= 0) {
            n++;
            i += 3;
        }
        return n;
    }


    private static int countOccurrences(String s, String sub) {
        int n = 0, i = 0;
        while ((i = s.indexOf(sub, i)) >= 0) { n++; i += sub.length(); }
        return n;
    }

    /**
     * 从剧集名里提取集号。
     *
     * <p><b>不能直接 {@code replaceAll("[^0-9]","")}</b>：剧集名常带年份/季数，
     * 「2026 第5集」会被拼成 20265，后端去找第 20265 集 → 搜不到 → 回退到第 1 集，
     * 表现是"弹幕和画面对不上"（实测踩过）。
     *
     * <p>优先取「第N集/话/期」里的 N；其次取末尾的纯数字；都没有才退回整串数字。
     */
    static int parseEpisodeNo(String episode) {
        if (episode == null || episode.trim().isEmpty()) return 1;
        String s = episode.trim();
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("第\\s*(\\d{1,4})\\s*[集话話期]").matcher(s);
        if (m.find()) return Math.max(1, parseIntSafe(m.group(1), 1));
        m = java.util.regex.Pattern.compile("(?i)(?:\\d{1,2}|^|[\\s._-])E(?:P)?\\s*(\\d{1,4})\\b").matcher(s);
        if (m.find()) return Math.max(1, parseIntSafe(m.group(1), 1));
        m = java.util.regex.Pattern.compile("(\\d{1,4})\\s*$").matcher(s);
        if (m.find()) return Math.max(1, parseIntSafe(m.group(1), 1));
        String digits = s.replaceAll("[^0-9]", "");
        if (digits.length() > 4) digits = digits.substring(digits.length() - 2);
        return Math.max(1, parseIntSafe(digits, 1));
    }

    private static String cleanName(String s) {
        /*
         * 复合串兜底（2026-11-27）：有的源把整条 item 编码进片名，
         * 形如 `576064$$$两京十五日$$$https://img.shangesheng.com/...webp$$$0`。
         * 直接拿去搜索必然 0 结果 —— 实测同一部片用干净片名的入口一次命中
         * （iqiyi 784996B），用脏片名的入口 4 次全灭。
         * 这里按 `$$$` 拆开，取第一段"像片名"的：跳过纯数字、跳过 URL。
         */
        if (s.contains("$$$")) {
            for (String part : s.split("\\$\\$\\$", -1)) {
                String t = part.trim();
                if (t.isEmpty() || t.matches("\\d+") || t.startsWith("http")) continue;
                s = t;
                break;
            }
        }
        /*
         * 第二种脏形态（2026-11-27 实测）：搜索结果标题把**集数范围和副标题**
         * 也塞进 vod_name —— `【我的有罪之人】 第1-12集 未删减 reaction`。
         * 整串去搜索必然 0 结果（线上日志原样打出过这句，同一部片的一集
         * 连续 4 次 all sources failed）。
         * 规则：从「第N集 / 第N-M集 / 全N集 / 更新至N集」处**截断**，
         * 再把【】[]包装剥掉（只剥符号，不动内容）。
         * 片名本身带这种集数标记的极少，正则限定得比较死，误伤概率低。
         */
        java.util.regex.Matcher epMark = java.util.regex.Pattern
                .compile("第\\s*\\d+(?:\\s*-\\s*\\d+)?\\s*集|全\\s*\\d+\\s*集|更新至\\s*\\d+\\s*集")
                .matcher(s);
        if (epMark.find() && epMark.start() > 0) s = s.substring(0, epMark.start());
        s = s.replaceAll("[【】\\[\\]]", "").trim();
        // 不要用 `[（(].*?[）)]`：无括号时它会匹配空串，把整个片名吞掉。
        String r = s
                .replaceAll("[\\(（]\\s*(?:19|20)\\d{2}\\s*[\\)）]", "")
                .replaceAll("第\\s*\\d+\\s*季", "")
                .replaceAll("[\\(（][^\\)）]{0,20}[\\)）]", "")
                .trim();
        /*
         * 空格归一（2026-11-16）：不同源把同一部片写成「庆余年 第二季」/
         * 「庆余年·第二季」/「庆余年第二季」，缓存 key 因此分成三份、各抓一遍
         * （内容完全一样）。这里只删**中文语境**的空格与常见连接符。
         *
         * ★ 英文单词之间的空格必须保留：「The Last of Us」删成
         *   「TheLastofUs」会让腾讯/爱奇艺的片名搜索直接搜不到。
         */
        r = r.replaceAll("[\\u3000·・:：_/\\\\|]+", "")
                .replaceAll("(?<=[^A-Za-z0-9])[ \\t]+|[ \\t]+(?=[^A-Za-z0-9])", "");
        return r.isEmpty() ? s.trim() : r;
    }
    /** 弹幕请求统一用的 Referer（肥猫实测值） */
    private static final String DANMAKU_REFERER = "https://www.iqiyi.com/";

    /** 爱奇艺官方搜刮（肥猫 m.g() 第 2 级降级）。 */
    private static final String IQIYI_REFERER = "https://www.iqiyi.com/";
    private static final String IQIYI_SEARCH =
            "https://search.video.iqiyi.com/o?if=html5&pageNum=1&pos=1&pageSize=10&site=iqiyi&key=";

    /**
     * 腾讯视频搜索（肥猫 {@code merge/p016q/J.k()}）。
     * POST JSON：{"query":"片名","sceneId":21,"platform":"23",...} → data.normalList.itemList[].doc.id
     */
    private static final String TENCENT_SEARCH =
            "https://pbaccess.video.qq.com/trpc.videosearch.mobile_search.HttpMobileRecall/MbSearchHttp";
    private static final String TENCENT_REFERER = "https://v.qq.com";

    /** 腾讯视频弹幕：按 video_id 分段拉取（peroid=30 秒一段）。 */
    private static final String TENCENT_DANMU = "https://mfm.video.qq.com/danmu";

    /**
     * 腾讯弹幕的**分片**接口（2026-11-02 实测后改用，替代上面的 {@link #TENCENT_DANMU}）。
     *
     * <p><b>为什么必须换</b>：{@code mfm.video.qq.com/danmu} 的 {@code second}
     * 参数**完全不生效** —— 实测传 0/30/60/120/300 返回的都是同一批 300 条
     * {@code timepoint} 落在 0~29 秒的弹幕（{@code count} 也被服务端锁死 300）。
     * 用它拼出来的 XML 是「3 万条全堆在第 0 秒」，播放时屏幕上糊成一片、
     * 后面 44 分钟一条没有。这正是老代码把腾讯线默认关掉的原因
     * （注释写"timepoint 恒为 0"）。
     *
     * <p>正确姿势（对齐 danmu_api 的 tencent.js）：
     * <pre>
     * GET https://dm.video.qq.com/barrage/base/{vid}
     *   → segment_index: { "0": {segment_name:"t/v1/0/30000"}, "30000": {...}, ... }
     * GET https://dm.video.qq.com/barrage/segment/{vid}/{segment_name}
     *   → barrage_list: [{ content, time_offset, ... }]
     * </pre>
     * 分片按 30 秒切（一集 45 分钟 = 91 片，每片硬顶 600 条）。{@code time_offset}
     * 实测是**整集绝对毫秒**（第 2 片就是 30000..59000），旧注释写的"片内偏移"
     * 是错的 —— 照那个理解去 {@code startMs + off} 会把弹幕往后推一个片长，
     * 时间轴出现 30 秒空窗交替（详见 {@code fetchTencentXml} 里的注释）。
     */
    private static final String TENCENT_SEG_BASE = "https://dm.video.qq.com/barrage/base/";
    private static final String TENCENT_SEG_PART = "https://dm.video.qq.com/barrage/segment/";

    /** 腾讯 float_vinfo2：cid（专辑 id）→ video_ids（每集的 video_id）。 */
    private static final String TENCENT_VINFO =
            "https://node.video.qq.com/x/api/float_vinfo2?cid=";
    /**
     * 正片 channel 白名单（肥猫 m.java 的 `.*,(1|2|3|4|6|15)$`）。
     * 形如 "电视剧,2" / "电影,1" / "综艺,6" / "动漫,4" / "纪录片,15"。
     * 不加这层过滤会把"花絮/解读/预告"当成正片，拿到的是错的 tvId。
     */
    private static final java.util.regex.Pattern IQIYI_CHANNEL =
            java.util.regex.Pattern.compile(".*,(1|2|3|4|6|15)$");
    /**
     * Bullet 分片里的一条弹幕。
     *
     * <p>原来是一条大正则按固定顺序跨字段匹配；现在先按 {@code <bulletInfo>}
     * 切块，再逐字段取 —— 这样 {@code position} 无论排在 content 前还是后都能读到，
     * 不会因为上游改字段顺序就丢弹幕。
     *
     * <p>位置实测：0=滚动、100/108=顶部（含角色）、200/208=底部（含角色）；
     * 转成 B 站约定 1/5/4。
     */
    private static final java.util.regex.Pattern IQIYI_BULLET_BLOCK =
            java.util.regex.Pattern.compile("<bulletInfo>([\\s\\S]*?)</bulletInfo>");
    private static final java.util.regex.Pattern IQIYI_CONTENT_ID =
            java.util.regex.Pattern.compile("<contentId>(\\d+)</contentId>");
    private static final java.util.regex.Pattern IQIYI_SHOW_TIME =
            java.util.regex.Pattern.compile("<showTime>(\\d+)</showTime>");
    private static final java.util.regex.Pattern IQIYI_COLOR =
            java.util.regex.Pattern.compile("<color>([0-9a-fA-F]{6})</color>");
    private static final java.util.regex.Pattern IQIYI_CONTENT =
            java.util.regex.Pattern.compile("<content>(.*?)</content>");
    private static final java.util.regex.Pattern IQIYI_POSITION =
            java.util.regex.Pattern.compile("<position>(\\d+)</position>");

    private static final java.util.regex.Pattern IQIYI_LIKE =
            java.util.regex.Pattern.compile("<likeCount>(\\d+)</likeCount>");
    private static final java.util.regex.Pattern IQIYI_PLUS =
            java.util.regex.Pattern.compile("<plusCount>(\\d+)</plusCount>");
    private static final java.util.regex.Pattern IQIYI_DISS =
            java.util.regex.Pattern.compile("<dissCount>(\\d+)</dissCount>");

    private static String iqiyiField(java.util.regex.Pattern p, String block) {
        java.util.regex.Matcher m = p.matcher(block);
        return m.find() ? m.group(1) : null;
    }


    /**
     * 下载某个 tvId 的全部 Bullet 分片并拼成 XML。
     *
     * <p><b>并行是关键</b>：42 分钟的剧有 9 个分片，串行下载实测 13.9 秒，
     * 改成 4 线程并发后约 4~5 秒。肥猫在 {@code m.d()} 里用的是 3 线程 + 28 秒超时。
     *
     * @param tvId      爱奇艺视频 id
     * @param durationS 时长（秒）；为 0 时按 1 片处理
     */
    /**
     * 爱奇艺 Bullet 分片地址。
     *
     * <p>路径是三级：{@code 末4取2 / 末2 / 完整tvId_300_N.z}。
     * 少了中间那层会 404。抽出来是因为分片探测（{@link #iqiyiDurationOf}）
     * 和正式下载要拼同一个地址。
     */
    private static String iqiyiBulletUrl(String tvId, int frag) {
        return "https://cmts.iqiyi.com/bullet/"
                + tvId.substring(tvId.length() - 4, tvId.length() - 2) + "/"
                + tvId.substring(tvId.length() - 2) + "/"
                + tvId + "_300_" + frag + ".z";
    }

    private static String fetchIqiyiBulletXml(String tvId, int durationS) {
        String cacheKey = "iq|" + tvId;
        String cached = DANMAKU_CACHE.get(cacheKey);
        if (cached != null) return cached;

        int frags = Math.max(1, (Math.max(durationS, 1) + 299) / 300);

        List<String> raws = new ArrayList<>();
        // 并发数必须小：爱奇艺 CDN 对新建 TLS 连接有限流，实测 4 并发会大面积
        // SSLException(internal_error)。肥猫 m.d() 用的是 3 线程，这里取 2 更稳。
        java.util.concurrent.Semaphore gate = new java.util.concurrent.Semaphore(2);
        try {
            List<java.util.concurrent.Future<String>> fs = new ArrayList<>(frags);
            for (int n = 1; n <= frags; n++) {
                final String u = iqiyiBulletUrl(tvId, n);
                fs.add(burstSubmit(gate, () -> fetchBulletWithRetry(u)));
            }
            for (java.util.concurrent.Future<String> f : fs) {
                try {
                    String r = f.get(25, java.util.concurrent.TimeUnit.SECONDS);
                    if (r != null) raws.add(r);
                } catch (Exception ignored) {
                }
            }
        } finally {
            // 共享 BURST_POOL，不需要 shutdownNow
        }

        List<String[]> all = new ArrayList<>();
        java.util.Set<String> seenIds = new java.util.HashSet<>();
        for (String raw : raws) parseIqiyiBullets(raw, all, seenIds);
        if (all.isEmpty()) {
            System.err.println("[danmaku] iqiyi bullet: 0 items (tvId=" + tvId
                    + " frags=" + frags + " got=" + raws.size() + "/" + frags + ")");
            return "";
        }

        all.sort((x, y) -> Integer.compare(Integer.parseInt(x[0]), Integer.parseInt(y[0])));
        java.util.List<String[]> capped = capDanmakuList(all);
        if (capped.size() < all.size()) {
            DANMAKU_TOTAL_TL.set(new int[]{all.size()});
        }
        StringBuilder sb = new StringBuilder(capped.size() * 48 + 64);
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?><i>");
        for (String[] b : capped) {
            sb.append("<d p=\"").append(b[0]).append(",").append(b[3]).append(",25,")
                    .append(b[1]).append(",0,0,0,0\"");
            if (b.length > 4 && b[4] != null) sb.append(" g=\"").append(b[4]).append('"');
            if (b.length > 5 && b[5] != null) sb.append(" w=\"").append(b[5]).append('"');
            sb.append('>').append(b[2]).append("</d>");
        }
        sb.append("</i>");
        String xml = sb.toString();
        DANMAKU_CACHE.put(cacheKey, xml, 30 * 60_000L);
        return xml;
    }


    /** 未使用的旧 catch 分支占位（保持方法结构完整）。 */
    /** 下载单个 Bullet 分片并解压；失败返回 null。 */
    /**
     * 带重试的分片下载。
     *
     * <p>爱奇艺 CDN 对同时新建的 TLS 连接有限流，偶发
     * {@code SSLException: Received fatal alert: internal_error}。
     * 重试时加递增退避，把瞬时拒绝挡掉。
     */
    private static String fetchBulletWithRetry(String url) {
        for (int attempt = 0; attempt < 3; attempt++) {
            String r = fetchBullet(url);
            if (r != null) return r;
            try {
                Thread.sleep(200L * (attempt + 1));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }

    private static String fetchBullet(String url) {
        HttpURLConnection c = null;
        try {
            // 不用 openStream：它的 DoH/自定义 SSL 分支在 cmts.iqiyi.com 上会触发
            // SSLException(internal_error)。这里用最朴素的直连，与 Python urllib 行为一致。
            java.net.URL u = new java.net.URL(url);
            c = (HttpURLConnection) u.openConnection();
            c.setConnectTimeout(12_000);
            c.setReadTimeout(20_000);
            c.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                            + "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36");
            c.setRequestProperty("Referer", IQIYI_REFERER);
            c.setRequestProperty("Accept", "*/*");
            c.setRequestProperty("Accept-Encoding", "identity");
            int code = c.getResponseCode();
            if (code != 200) {
                System.err.println("[danmaku] bullet http " + code + ": ..."
                        + url.substring(Math.max(0, url.length() - 28)));
                return null;
            }
            try (InputStream in = c.getInputStream();
                 java.util.zip.InflaterInputStream z =
                         new java.util.zip.InflaterInputStream(in)) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream(256 * 1024);
                byte[] buf = new byte[8192];
                int n;
                while ((n = z.read(buf)) > 0) {
                    bos.write(buf, 0, n);
                    if (bos.size() > 16 * 1024 * 1024) return null;   // 防御
                }
                return new String(bos.toByteArray(), StandardCharsets.UTF_8);
            }
        } catch (Throwable t) {
            System.err.println("[danmaku] bullet fail: " + t.getClass().getSimpleName()
                    + " @ ..." + url.substring(Math.max(0, url.length() - 22)));
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 从 Bullet XML 里抠出 contentId/showTime/color/content/position，转成 [time, colorDec, escapedText, mode]。 */
    private static void parseIqiyiBullets(String xml, List<String[]> out, java.util.Set<String> seen) {
        java.util.regex.Matcher m = IQIYI_BULLET_BLOCK.matcher(xml);
        while (m.find()) {
            String block = m.group(1);
            String contentId = iqiyiField(IQIYI_CONTENT_ID, block);
            String showTime = iqiyiField(IQIYI_SHOW_TIME, block);
            String colorHex = iqiyiField(IQIYI_COLOR, block);
            String content = iqiyiField(IQIYI_CONTENT, block);
            if (content == null) continue;
            content = content.trim();
            if (content.isEmpty()) continue;
            // 分片边界可能重复（实测同一 tvId 各片 contentId 不重叠，但不同线路的
            // 分片会有交集），用 contentId 兜底去重。
            if (contentId != null && !contentId.isEmpty() && !seen.add(contentId)) continue;
            int t;
            try {
                t = Integer.parseInt(showTime);
            } catch (Exception e) {
                continue;
            }
            String color = "16777215";
            try {
                if (colorHex != null && colorHex.length() == 6) {
                    color = String.valueOf(Integer.parseInt(colorHex, 16));
                }
            } catch (Exception ignored) {
            }
            /*
             * position：实测《狂飙》分片 0×1895 / 1×164 / 100×15 / 200×7 /
             * 8×4 / 108×1 —— 顶部/底部是 100/108 和 200/208（含角色弹幕），
             * 不是接口注释里写的 1/2。1 的语义未确认且大量出现，按滚动处理
             * （误判成顶部会把 8% 的普通弹幕钉在顶上）。
             */
            int mode = 1;
            try {
                int pos = Integer.parseInt(iqiyiField(IQIYI_POSITION, block));
                if (pos == 100 || pos == 108) mode = 5;
                else if (pos == 200 || pos == 208) mode = 4;
            } catch (Exception ignored) {
            }
            // 权重：赞/顶 - 踩（负分归零）；同屏满时低权重先被淘汰
            int weight = 0;
            try {
                int like = Integer.parseInt(iqiyiField(IQIYI_LIKE, block));
                int plus = Integer.parseInt(iqiyiField(IQIYI_PLUS, block));
                int diss = Integer.parseInt(iqiyiField(IQIYI_DISS, block));
                weight = Math.max(0, Math.min(100_000, like + plus - diss));
            } catch (Exception ignored) {
            }
            String text = escapeXmlText(content);
            out.add(new String[]{String.valueOf(t), color, text, String.valueOf(mode),
                    null, weight > 0 ? String.valueOf(weight) : null});
        }
    }

    /**
     * 按 URL 模板取弹幕（Fongmi `DanmakuApi.getCall` 的等价物）。
     *
     * <p>配置里的 {@code danmaku} 常写成
     * {@code http://127.0.0.1:2525/danmu?name={name}&epid={episode}}，
     * 替换占位符后**直接 GET**，而不是当弹弹play 的 host 去拼三段式路径
     * （那样会拼出 `...?name=..{episode}/api/v2/search/anime` 这种垃圾 URL）。
     *
     * <p>两种返回都认：
     * <ul>
     *   <li>直接是 XML（含 {@code <d }）→ 用它</li>
     *   <li>候选列表 JSON（{@code [{"name","url"}]}）→ 顺着前几个 url 取 XML</li>
     * </ul>
     */
    private static String fetchDanmakuByTemplate(String tpl, String name, int episode) {
        try {
            String url = tpl
                    .replace("{name}", URLEncoder.encode(name, "UTF-8"))
                    .replace("{episode}", String.valueOf(episode))
                    .replace("{epid}", String.valueOf(episode));
            String body = fetchText(url, 12_000, DANMAKU_REFERER);
            if (body == null || body.isEmpty()) return null;
            if (body.contains("<d ")) return body;
            String t = body.trim();
            if (!t.startsWith("[")) return null;
            /*
             * Fongmi 两段式：先给候选列表，再逐个取 XML。
             *
             * ★ 但不取第一个 —— 实测 danmu_api 对「三体」给的首个候选是
             * 「我的三体 第四季(2024)」（另一部片子，只有 10 条），而正片
             * 「三体(2022)」排在第 2 个（上万条）。Fongmi 的 search() 直接
             * findFirst()，所以它也会挑错；这里按片名匹配优先。
             */
            JSONArray arr = new JSONArray(t);
            /*
             * 候选打分（越小越好）：
             *   0 = 候选名**以片名开头**（"三体(2022)"）
             *   1 = 只是**包含**片名（"我的三体 第四季" —— 实测会抢走 0 分位）
             *   2 = 都不沾
             * 同分时名字更短的优先（剧名后面挂的字越少越可能是正片）。
             */
            String want = name.replace(" ", "").trim();
            int best = 0;
            int bestScore = Integer.MAX_VALUE;
            int bestLen = Integer.MAX_VALUE;
            for (int i = 0; i < Math.min(arr.length(), 8); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String cn = o.optString("name", "").replace(" ", "").trim();
                if (cn.isEmpty()) continue;
                int score = cn.startsWith(want) ? 0 : (cn.contains(want) ? 1 : 2);
                if (score < bestScore || (score == bestScore && cn.length() < bestLen)) {
                    best = i;
                    bestScore = score;
                    bestLen = cn.length();
                }
            }
            // 先试命中的那个，失败再依次试其余（最多 3 个，别把预算耗尽）
            int[] order = new int[Math.min(arr.length(), 3)];
            int n = 0;
            order[n++] = best;
            for (int i = 0; i < Math.min(arr.length(), 3) && n < order.length; i++) {
                if (i != best) order[n++] = i;
            }
            for (int k = 0; k < n; k++) {
                JSONObject o = arr.optJSONObject(order[k]);
                if (o == null) continue;
                String target = o.optString("url", "").trim();
                if (target.isEmpty()) continue;
                String xml = fetchText(target, 15_000, DANMAKU_REFERER);
                if (xml != null && xml.contains("<d ")) return xml;
            }
            return null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static String fetchDanmakuByProtocol(String host, String name, int episode, int year,
            String part) {
        try {
            // 1) 搜动画，关键词做几种归一化后逐个试（去括号年份 / 去第N季 / 去括号内容）
            //    命中结果缓存 30 分钟：同一部剧切集时省掉这次请求（见 DM_ANIME_CACHE 注释）
            String aKey = "an|" + host + "|" + name;
            JSONArray animes = null;
            String aCached = DM_ANIME_CACHE.get(aKey);
            if (aCached != null) {
                try {
                    animes = new JSONArray(aCached);
                } catch (Exception ignored) {
                    animes = null;
                }
            }
            if (animes == null || animes.length() == 0) {
                animes = null;
                for (String kw : keywordVariants(name)) {
                    String u = host + "/api/v2/search/anime?keyword=" + URLEncoder.encode(kw, "UTF-8");
                    String find = fetchText(u, 12_000, DANMAKU_REFERER);
                    if (find == null || !find.trim().startsWith("{")) continue;
                    JSONArray a = new JSONObject(find).optJSONArray("animes");
                    if (a == null || a.length() == 0) continue;
                    animes = a;
                    break;
                }
                if (animes != null && animes.length() > 0) {
                    DM_ANIME_CACHE.put(aKey, animes.toString(), 30 * 60_000L);
                }
            }
            if (animes == null) return null;

            /*
             * ★ 不能直接取 animes[0]（2026-11-09 修）。
             *
             * danmu_api 的搜索结果是按 SOURCE_ORDER 合并的，第一条不一定是正片：
             * 实测「三体」第一条可能是「我的三体 第四季」（另一部片子，只有
             * 10 条），正片「三体(2022)」排在后面。这里按片名打分后再试：
             *   0 = 以片名开头，1 = 包含片名，2 = 不沾；同分取短名。
             * 先试最高分，失败再依次试最多 2 个备选（不把预算耗尽）。
             */
            int[] order = pickAnimeOrder(animes, name, episode, year);
            /*
             * 记下最终排序的前三名（片名 + 分 + 集数）。没有这行日志时，
             * "为什么选了错的版本"只能靠弹幕条数反推 —— 2026-11-27 排查
             * 「三体」拿到 24 条时就是靠人工猜的。一行日志省掉那次往返。
             */
            StringBuilder picks = new StringBuilder();
            for (int k = 0; k < order.length; k++) {
                JSONObject o = animes.optJSONObject(order[k]);
                if (o == null) continue;
                if (picks.length() > 0) picks.append(" | ");
                picks.append(animeTitleOf(o)).append(" score=")
                        .append(danmakuCandidateScore(name, o, episode, year))
                        .append(" eps=").append(o.optInt("episodeCount", 0));
            }
            System.err.println("[danmaku] aggregator pick for [" + name + "] ep" + episode
                    + ": " + picks);
            for (int idx : order) {
                JSONObject o = animes.optJSONObject(idx);
                if (o == null) continue;
                String animeId = o.optString("animeId", "");
                if (animeId.isEmpty()) continue;
                String xml = fetchDanmakuForAnime(host, animeId, episode, part);
                if (xml != null) return xml;
            }
            return null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 取某部番的某一集弹幕（弹弹play 三段的后两段）。 */
    private static String fetchDanmakuForAnime(String host, String animeId, int episode, String part) {
        try {
            // bangumi（episodes 列表）同样缓存：它对同一 animeId 是稳定的，
            // 缓存后切集只需打 comment 一次，避免撞 danmu_api 的 3 次/分钟限流。
            String bKey = "bg|" + host + "|" + animeId;
            String bg = DM_BANGUMI_CACHE.get(bKey);
            if (bg == null) {
                bg = fetchText(host + "/api/v2/bangumi/" + URLEncoder.encode(animeId, "UTF-8"),
                        12_000, DANMAKU_REFERER);
                if (bg == null) return null;
                DM_BANGUMI_CACHE.put(bKey, bg, 30 * 60_000L);
            }
            JSONObject bo = new JSONObject(bg).optJSONObject("bangumi");
            if (bo == null) return null;
            JSONArray eps = bo.optJSONArray("episodes");
            if (eps == null || eps.length() == 0) return null;
            /*
             * ★ 不能把越界集号夹到最后一集（2026-11-27 修）。
             *
             * 旧代码 `min(episode-1, len-1)`：用户看第 20 集、候选只有 15 集时
             * 静默返回**第 15 集**的弹幕 —— 表现为"弹幕有，但一条都对不上画面"，
             * 比"没有弹幕"更难排查（用户以为是我们时间轴错）。
             * 现在越界直接失败，让上层换下一个候选（下一个候选可能是集数够的正片）。
             *
             * ★ 位置下标只对"一集一条"的番剧成立（2026-11-29 修）：综艺一期拆
             *   两集时，episodes 里是 [第1期上, 第1期下, 第2期上, …]，位置下标
             *   会整体错位 —— 想要第 1 期拿到的永远可能是「上」，要第 2 期拿到
             *   的却是「第 1 期下」。改为**先按集名里的集号 + 上/下分段匹配**，
             *   匹配不到才退回位置下标（普通番剧集名就是 第N集，结果一致）。
             */
            int idx = -1;
            for (int i = 0; i < eps.length(); i++) {
                JSONObject e = eps.optJSONObject(i);
                if (e == null) continue;
                String title = e.optString("episodeTitle", "");
                if (title.isEmpty()) continue;
                int n = parseEpisodeNo(title);
                if (n != episode) continue;
                String p = parseEpisodePart(title);
                // 分段都未知 → 第一条集号相符的；都已知 → 必须相等
                if (part == null || part.isEmpty() || p.isEmpty() || p.equals(part)) {
                    idx = i;
                    break;
                }
            }
            if (idx < 0) {
                if (episode < 1 || episode > eps.length()) {
                    System.err.println("[danmaku] anime " + animeId + " has " + eps.length()
                            + " eps, want " + episode
                            + (part == null || part.isEmpty() ? "" : part)
                            + " → skip candidate");
                    return null;
                }
                idx = episode - 1;
            }
            int epId = eps.optJSONObject(idx).optInt("episodeId", -1);
            if (epId < 0) return null;
            String xml = fetchText(host + "/api/v2/comment/" + epId
                            + "?format=xml&withRelated=true&chConvert=1",
                    20_000, DANMAKU_REFERER);
            if (xml == null || !xml.contains("<d ") || !xml.contains("</i>")) return null;
            return xml;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 对搜索结果按片名打分，返回最多 3 个候选下标（优先正片）。
     *
     * <p><b>为什么不再只用「前缀/包含/短名」三档</b>（2026-11-27 实测）：
     * danmu_api 的 `/api/v2/search/anime` 对「三体」会同时给出
     * <pre>
     *   三体(2023)【电视剧】 30 集   ← 用户要的
     *   三体(2022)【动漫】   15 集   ← 名字一样长、同样"以片名开头"，旧排序随机胜出
     *   我的三体 第四季(2024) 9 集   ← 另一部片子
     *   三体(2016)【电影】   1 集
     * </pre>
     * 旧逻辑下前三者分数完全相同，靠"名字更短"选到动漫 → 弹幕只有 24 条且时间轴对不上。
     * 现在把候选自带的 {@code type / episodeCount / startDate} 和片名里的
     * 【类型】、from 来源一起纳入打分，见 {@link #danmakuCandidateScore}。
     */
    private static int[] pickAnimeOrder(JSONArray animes, String name, int wantEp, int wantYear) {
        int n = Math.min(animes.length(), 8);
        Integer[] idx = new Integer[n];
        for (int i = 0; i < n; i++) idx[i] = i;
        java.util.Arrays.sort(idx, (a, b) -> {
            JSONObject oa = animes.optJSONObject(a);
            JSONObject ob = animes.optJSONObject(b);
            int sa = danmakuCandidateScore(name, oa, wantEp, wantYear);
            int sb = danmakuCandidateScore(name, ob, wantEp, wantYear);
            if (sa != sb) return Integer.compare(sb, sa);   // 分高在前
            // 同分：名字短的在前面（剧名后面挂的字越少越可能是正片）
            int la = candidateNameKey(animeTitleOf(oa)).length();
            int lb = candidateNameKey(animeTitleOf(ob)).length();
            if (la != lb) return Integer.compare(la, lb);
            // 再同分：集数多的更可能是正片
            return Integer.compare(ob == null ? 0 : ob.optInt("episodeCount", 0),
                    oa == null ? 0 : oa.optInt("episodeCount", 0));
        });
        int m = Math.min(3, n);
        int[] out = new int[m];
        for (int i = 0; i < m; i++) out[i] = idx[i];
        return out;
    }

    /**
     * 单个候选的匹配分（越大越好）。出局返回 {@code -1000}。
     *
     * <p>维度与权重（每条都对应一次实测误判）：
     * <ul>
     *   <li><b>片名档位</b>：相等 120 / 前缀 90 / 包含 55 / 反向包含 30。
     *       「后宫甄嬛传」是反向包含（我们传的是「甄嬛传」），不能和相等同分。</li>
     *   <li><b>非正片</b>（解说/预告/花絮/揭秘/规则怪谈/晚会…）−260：这些站会给同名的综艺、
     *       切片、解说，集数少且时间轴完全不对。</li>
     *   <li><b>版本变体</b>（美版/日版/韩版/翻拍/新版）−80：它们是**另一个剪辑**，
     *       留着会让「甄嬛传（美版）」凭"相等"压过真正的「后宫甄嬛传」。</li>
     *   <li><b>集数覆盖</b>：候选集数 &lt; 请求集号 → −320（拿不到这一集，别当首选）；
     *       覆盖得上 +45。这条同时修掉"用户看第 20 集、候选只有 15 集"被静默夹到最后一集的问题。</li>
     *   <li><b>类型先验</b>：电视剧 +60 / 动漫 +20 / 电影 −60 / 综艺 −120。
     *       取舍说明：真人剧占绝大多数，所以电视剧优先；看动漫的用户若被剧版抢走，
     *       靠"集数覆盖"（动漫往往几百集、真人剧几十集）或手动搜索纠正。</li>
     *   <li><b>startDate 不作为主判据</b>：三体的正片是 2023 剧版而不是 2016 电影，
     *       「最早即正片」在跨形态同名作品上不成立；只有类型、集数都打平时才用于稳定排序。</li>
     * </ul>
     */
    private static int danmakuCandidateScore(String clean, JSONObject anime, int wantEp, int wantYear) {
        if (anime == null) return -1000;
        String rawTitle = animeTitleOf(anime);
        String a = candidateNameKey(clean);
        String b = candidateNameKey(rawTitle);
        if (a.isEmpty() || b.isEmpty()) return -1000;

        int score;
        if (a.equals(b)) score = 120;
        else if (b.startsWith(a)) {
            /*
             * 「我们的名字」是候选的前缀，但要区分两种：
             *   三体·周年纪念版   → 同剧精编，留在 90 档
             *   甄嬛传之鸾凤还巢 → **衍生剧**（另一个故事、另一个时间轴）
             * 实测（2026-11-27）：不区分时「甄嬛传之鸾凤还巢」(12 集) 以 195 分
             * 压过正片「后宫甄嬛传」(76 集, 160 分) —— 用户拿到的是衍生剧的弹幕。
             */
            score = isDerivativeRest(b.substring(a.length())) ? 55 : 90;
        } else if (b.contains(a)) score = 55;
        else if (a.contains(b) && b.length() >= 2) {
            /*
             * 反向包含：「后宫甄嬛传」这种**多了前缀**的命名，与"包含"同档 55。
             * 原来给 30，会让它输给任何带前缀的衍生剧；同档后靠
             * 「名字更短 + 集数更多」两条 tiebreak 决出正片。
             */
            score = 55;
        } else {
            // 别名/翻译名差异不做硬杀，但完全不沾的不该进前三
            int common = longestCommonLen(a, b);
            if (common < Math.max(2, Math.min(4, a.length()))) return -1000;
            score = common * 6;
        }

        if (isSpinoffAnime(rawTitle)) score -= 260;
        if (isVariantAnime(rawTitle)) score -= 80;

        int cnt = anime.optInt("episodeCount", 0);
        if (cnt > 0) score += cnt < wantEp ? -320 : 45;

        /*
         * 年份：同名不同年的两部剧（三体 2022 动画 / 2023 剧版），名字档位、集数
         * 覆盖、类型全都可能打平，只有年份能一锤定音。候选的年份两处可取：
         * 标题里的 `(2023)`，或 danmu_api 的 `startDate`（2023-01-01T00:00:00Z）。
         * 我们自己的 wantYear 来自详情页 vod_year 或片名括号；取不到就跳过这一维。
         */
        if (wantYear > 0) {
            int gotYear = parseYearOf(rawTitle);
            if (gotYear <= 0) gotYear = parseYearOf(anime.optString("startDate", ""));
            if (gotYear > 0) score += (gotYear == wantYear) ? 80 : -150;
        }

        String type = anime.optString("type", "");
        if (type.isEmpty()) type = animeTypeFromTitle(rawTitle);
        if ("电视剧".equals(type)) score += 60;
        else if ("动漫".equals(type)) score += 20;
        else if ("电影".equals(type)) score -= 60;
        else if ("综艺".equals(type)) score -= 120;
        return score;
    }

    /** 候选名去掉 `【类型】`、`from 平台` 这类元信息，保留年份供比较键处理。 */
    private static String stripAnimeMeta(String raw) {
        if (raw == null) return "";
        String t = raw;
        int i = t.indexOf("【");
        if (i > 0) t = t.substring(0, i);
        int j = t.indexOf(" from ");
        if (j > 0) t = t.substring(0, j);
        return t.trim();
    }

    /**
     * 候选名的比较键。
     *
     * <p>**不能直接复用 {@link #normTitleKey}**：它会把任意括号内容一起删掉，
     * 「甄嬛传（美版）(2018)」于是变成「甄嬛传」，与目标串**完全相等**，
     * 反而压过真正的「后宫甄嬛传」。这里只删**年份括号**和季数，
     * 版本标记（美版/粤语版）留在键里，让包含关系和变体惩罚都能生效。
     */
    private static String candidateNameKey(String title) {
        if (title == null) return "";
        String t = stripAnimeMeta(title);
        t = t.replaceAll("[\\(（]\\s*(?:19|20)\\d{2}\\s*[\\)）]", "");
        t = t.replaceAll("第\\s*[一二三四五六七八九十\\d]+\\s*[季部]", "");
        t = t.replaceAll("(?i)\\bseason\\s*\\d+\\b", "");
        t = t.replaceAll("[《》\\[\\]【】:：·,，.。!！?？\\-—_/\\\\|\\s]", "");
        return t.trim();
    }

    /** 标题里的【类型】（danmu_api 的 animeTitle 带这个标记）。 */
    private static String animeTypeFromTitle(String raw) {
        if (raw == null) return "";
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("【([^】]{1,6})】").matcher(raw);
        return m.find() ? m.group(1) : "";
    }

    /**
     * 明显不是正片：解说/预告/花絮/切片/盘点这类。
     * 只用于**降权**，不硬杀（片名本身可能真含这些词，极少）。
     */
    private static boolean isSpinoffAnime(String raw) {
        if (raw == null) return false;
        String[] bad = {"解说", "预告", "花絮", "特辑", "揭秘", "规则怪谈", "学者",
                "晚会", "混剪", "盘点", "速看", "合集", "片段", "彩蛋", "吐槽",
                "影评", "反应", "reaction", "幕后", "采访", "发布会"};
        for (String b : bad) if (raw.contains(b)) return true;
        return false;
    }

    /** 同名但不同剪辑的版本（美版/日版/翻拍…）：时间轴大概率对不上。 */
    private static boolean isVariantAnime(String raw) {
        if (raw == null) return false;
        String[] v = {"美版", "日版", "韩版", "泰版", "港版", "台版", "翻拍", "新版", "重制版"};
        for (String s : v) if (raw.contains(s)) return true;
        return false;
    }

    /**
     * 「我们的片名」之后剩余的那段是不是**衍生剧**标记（另一个故事，不是同一部片）。
     *
     * <p>只看"之/番外/外传/续集/前传"这类强标记；「·周年纪念版」这类同剧精编不在此列，
     * 它留在高分组是正确的（集数接近、内容同一部）。
     */
    private static boolean isDerivativeRest(String rest) {
        if (rest == null || rest.isEmpty()) return false;
        if (rest.startsWith("之")) return true;
        String[] marks = {"番外", "外传", "续集", "前传", "特别篇", "衍生"};
        for (String m : marks) if (rest.contains(m)) return true;
        return false;
    }

    /** 最长公共子串长度（a/b 都是已归一的名字，长度通常 < 30，O(n²) 足够）。 */
    private static int longestCommonLen(String a, String b) {
        int best = 0;
        for (int i = 0; i < a.length(); i++) {
            for (int j = i + best + 1; j <= a.length(); j++) {
                if (b.contains(a.substring(i, j))) best = j - i;
                else break;
            }
        }
        return best;
    }

    /** dandanplay 搜索结果的标题字段（不同镜像可能用 animeTitle / title / name）。 */
    private static String animeTitleOf(JSONObject o) {
        if (o == null) return "";
        String t = o.optString("animeTitle", "");
        if (t.isEmpty()) t = o.optString("title", "");
        if (t.isEmpty()) t = o.optString("name", "");
        return t == null ? "" : t;
    }


    /** 片名归一化变体（对应肥猫 m.o()） */
    private static List<String> keywordVariants(String name) {
        java.util.LinkedHashSet<String> set = new java.util.LinkedHashSet<>();
        set.add(name);
        set.add(name.replaceAll("[（(]?(?:19|20)\\d{2}[）)]?", "").trim());
        set.add(name.replaceAll("第\\s*\\d+\\s*季", "").trim());
        set.add(name.replaceAll("[（(].*?[）)]", "").trim());
        set.remove("");
        return new ArrayList<>(set);
    }


    // ---------------------------------------------------------------- 从主类复制的无状态小工具

    // 迁移期间与 ApiServer 里同名方法保持行为一致（见 routes/Api.java 的注释）；
    // 其余域（豆瓣演职员 / 配置加速 / 出站安全）还要用，等主类侧的弹幕调用清零后再删那边那份。


    private static String fetchText(String url, int timeout) {
        return fetchText(url, timeout, null);
    }

    /**
     * 带 Referer 的抓取。
     *
     * 弹幕源的鉴别只在 referer 上：肥猫 merge/P/m.java 里 m.h() 固定带
     * `Referer: https://www.iqiyi.com/`，不带就会被当成爬虫挡掉。
     *
     * 连接走 openStream() 而不是直接 openConnection()：本机挂 TUN 代理时，
     * 系统 DNS 会把弹幕站解析成 198.18.x.x 的 fake-ip，curl/HttpURLConnection
     * 连这个地址只会超时——这是"弹幕全挂"的真正原因，和源站是否存活无关。
     * openStream 用 DoH 拿真实 IP，再用 Host 头回指域名。
     */
    private static String fetchText(String url, int timeout, String referer) {
        return fetchText(url, timeout, referer, "Mozilla/5.0");
    }

    /**
     * 带 Referer <b>和自定义 UA</b> 的抓取。
     *
     * <p>为什么需要单独一个 UA 参数：360 看的站内搜索对 UA 极敏感 ——
     * 传默认的 {@code "Mozilla/5.0"} 会返回 {@code rows: []}（HTTP 200、
     * 结构正常，只是没数据），必须用桌面 Chrome 的完整 UA 才有结果。
     * 这类"静默空结果"最难定位，所以显式留一个入口。
     */
    /**
     * fetchText 的结果：文本 + "连接层是否失败"。
     *
     * <p>为什么要这个标记：配置抓取会对同一地址换 UA 重试（少数站只认浏览器 UA）。
     * 但**超时 / DNS / TLS 全挂**属于连接层失败，换 UA 只会再等一轮超时
     * （2026-12-09：4 候选 × 2 UA × 15s = 120s，正好撞前端超时）。
     * HTTP 4xx 才是"UA 被挡"的信号，那种才值得换 UA 重试。
     */
    private static final class FetchOut {
        final String text;
        final boolean netFail;

        FetchOut(String text, boolean netFail) {
            this.text = text;
            this.netFail = netFail;
        }
    }

    private static String fetchText(String url, int timeout, String referer, String ua) {
        return fetchTextOut(url, timeout, referer, ua).text;
    }

    private static FetchOut fetchTextOut(String url, int timeout, String referer, String ua) {
        try {
            // 强制 DoH：弹幕站被系统 DNS 解析成 TUN 的 fake-ip（198.18.x.x）时
            // 直连必然超时，与源的存活状态无关。这里不看 safeDns 开关。
            HttpURLConnection c = openStream(url, referer, ua, true);
            c.setConnectTimeout(timeout);
            c.setReadTimeout(timeout);
            c.setRequestProperty("User-Agent", ua);
            c.setRequestProperty("Accept", "*/*");
            if (referer != null) c.setRequestProperty("Referer", referer);
            int code;
            try {
                code = c.getResponseCode();
            } catch (javax.net.ssl.SSLException sslErr) {
                /*
                 * ★ DoH 直连节点的证书链老 Android 构建不出来时
                 * （Let's Encrypt 新根 YR2 → Root YR → 跨签名 X1），
                 * 握手阶段直接抛异常 —— 此时一个字节都没读到，回退最安全。
                 *
                 * 退回域名直连再试一次：让系统 DNS / 代理 / fake-ip 参与进来，
                 * 常常是另一个节点、TLS 正常（实测 2026-11-28，XGIMI Android 9：
                 * safeDns 直连 25 个 IP 全 Handshake failed，系统 DNS 走代理
                 * 同一个地址立刻 200）。超时不回退 —— 那多半是节点真挂了。
                 */
                try {
                    c.disconnect();
                } catch (Exception ignored) {
                }
                HttpURLConnection fb = (HttpURLConnection) new URL(idnUrl(url)).openConnection();
                fb.setConnectTimeout(timeout);
                fb.setReadTimeout(timeout);
                fb.setRequestProperty("User-Agent", ua);
                fb.setRequestProperty("Accept", "*/*");
                if (referer != null) fb.setRequestProperty("Referer", referer);
                c = fb;
                code = c.getResponseCode();
            }
            if (code >= 400) {
                c.disconnect();
                // HTTP 错误不是连接层失败：换 UA 有可能拿到 200（UA 分流站点）
                return new FetchOut(null, false);
            }
            InputStream in = c.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            in.close();
            c.disconnect();
            return new FetchOut(new String(out.toByteArray(), StandardCharsets.UTF_8), false);
        } catch (Exception e) {
            System.out.println("[fetch] " + url + " -> " + e.getClass().getSimpleName()
                    + ": " + e.getMessage());
            return new FetchOut(null, true);
        }
    }

    /**
     * 从请求里推断对外基址（给 /list 与 m3u8 分片改写生成绝对 url 用）。
     *
     * <p>协议按 X-Forwarded-Proto 判断：经过 nginx 反代时对外可能是 https，
     * 若这里硬编码 http，播放器会把分片请求发到 https 页面的 http 地址上，
     * 被浏览器当混合内容拦掉。
     */
    private static String baseUrlFor(HttpExchange ex) {
        String host = ex.getRequestHeaders().getFirst("Host");
        if (host == null || host.isEmpty()) host = "127.0.0.1:9979";
        String proto = ex.getRequestHeaders().getFirst("X-Forwarded-Proto");
        if (proto == null || proto.trim().isEmpty()) proto = "http";
        // 飞牛微应用（fnOS）经网关把 /app/meow/... 转到 unix socket，此时 Host 是
        // NAS:5666，真正入口却在 /app/meow 下；不补前缀，m3u8 分片会被改写成站点根
        // 地址（不属于本应用），播放必坏。TCP 直连没有该头，行为不变。
        //
        // ★ 同一层网关还常把端口丢掉（nginx `proxy_set_header Host $host` 只给主机名）。
        // 实测 fnOS 5666：Host=nas.local（无端口）→ 分片被改写成 http://nas.local/app/meow/...
        // → 打到 80 端口变成登录页 302，播放永远起不来。浏览器请求自带的 Origin/Referer
        // 是带端口的，主机名一致时优先用它（只换 authority，路径前缀仍走上面的头）。
        return externalOrigin(ex, host, proto) + forwardedPrefix(ex);
    }

    /** 取请求里更可信的外部源（含端口）；主机名必须与 Host 一致，避免被 Referer 带到别的主机。 */
    private static String externalOrigin(HttpExchange ex, String host, String proto) {
        String fallback = proto.trim().toLowerCase() + "://" + host;
        String want = authorityHost(host);
        if (want.isEmpty()) return fallback;
        String forwarded = ex.getRequestHeaders().getFirst("X-Forwarded-Host");
        if (forwarded != null && forwarded.contains(",")) forwarded = forwarded.split(",", 2)[0].trim();
        // 顺序有讲究：浏览器自带的 Origin/Referer 一定带端口；X-Forwarded-Host
        // 可能和 Host 一样被网关写成无端口，所以只在它们不可用时兜底。
        String[] candidates = {
                ex.getRequestHeaders().getFirst("Origin"),
                ex.getRequestHeaders().getFirst("Referer"),
                forwarded
        };
        for (String raw : candidates) {
            if (raw == null) continue;
            String v = raw.trim();
            if (v.isEmpty() || "null".equalsIgnoreCase(v)) continue;
            try {
                URI u = new URI(v);
                String scheme = u.getScheme();
                if (scheme == null) continue;
                if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) continue;
                String h = u.getHost();
                if (h == null || !h.equalsIgnoreCase(want)) continue;
                int port = u.getPort();
                return scheme.toLowerCase() + "://" + h + (port > 0 ? ":" + port : "");
            } catch (Exception ignored) {
            }
        }
        return fallback;
    }

    private static String authorityHost(String authority) {
        try {
            String h = new URI("http://" + authority).getHost();
            return h == null ? "" : h;
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 读 `X-Forwarded-Prefix`。只接受「以 / 开头、无空白 / `..` / `://`」的路径前缀，
     * 其余一律忽略——这个头来自客户端可见的请求头，不校验会变成任意跳转。
     */
    private static String forwardedPrefix(HttpExchange ex) {
        String raw = ex.getRequestHeaders().getFirst("X-Forwarded-Prefix");
        if (raw == null) return "";
        String p = raw.trim();
        if (p.isEmpty() || p.charAt(0) != '/') return "";
        if (p.contains("..") || p.contains("://")) return "";
        for (int i = 0; i < p.length(); i++) {
            if (Character.isWhitespace(p.charAt(i))) return "";
        }
        while (p.length() > 1 && p.endsWith("/")) p = p.substring(0, p.length() - 1);
        return p;
    }



    /** 这些表只是缓存，超过上限直接清空（和 RATE_BUCKETS 同款保底，防长期运行无限涨）。 */
    private static void capCache(java.util.Map<?, ?> m, int max) {
        if (m.size() > max) m.clear();
    }
}
