package routes;

import core.DataPaths;
import core.Jars;
import core.LogBuffer;
import core.Outbound;
import core.UrlSafety;

import org.json.JSONArray;
import org.json.JSONObject;

import platform.HttpExchange;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/**
 * 源探测：一次把「这个源在 TV 里到底能不能用」拆成三条件逐层验证。
 *
 * <p>条件一 <b>探活</b>：home 能不能调通（响应非空、不是 code&lt;0 的错误包、是 JSON）。
 * 条件二 <b>展示</b>：home 的 class 里有没有 tab、点 tab 的 category 有没有列表、
 * 列表项的 detail 有没有剧集（vod_play_url 能拆出集）。
 * 条件三 <b>播放</b>：每集调 play 拿到地址，再按**应用页面实际使用的链路**验证
 * （/api/proxy/stream、/api/proxy/image、/proxy/&lt;do&gt;.mpd）：代理返回的清单、
 * 首个分片/密钥、DASH BaseURL 都能取到字节才算可播。源站直链私网不算数，
 * 网盘分享页只能外部打开，也不算应用内可播。
 *
 * <p>三条缺一不可：全过才是「正常源」（{@code ok:true}），否则 {@code problems}
 * 里逐条给出坏点（哪一档、具体哪一集/哪条线路、为什么）。
 *
 * <p><b>为什么单独一个模块</b>：探测是纯只读的编排（home→category→detail→play→
 * 探 URL），和健康状态机（HealthRoutes）不是一回事：后者是成功/失败计数与降级，
 * 这里回答的是「这个源现在的完整可用性画像」。调用面也独立（/api/source-probe）。
 *
 * <p><b>和 /api/health/probe 的区别</b>：那个只调一次 home 就交卷（探活），
 * 会漏掉「首页有 tab 但点进去没列表」「能看详情但每集都是死链」的源——
 * 用户眼里的「源坏了」正是从这些失败点开始。这里是完整链路探测，慢得多，
 * 但结论才是「正常源」。
 */
public final class SourceProbeRoutes {

    /** 核心注册表向探测域暴露的最小接口（与 HealthRoutes.SiteSource 同一套路）。 */
    public interface Host {
        /** 调站点：与 /api/{site}/{action} 同一入口，会记健康账。 */
        String call(String site, String action, String body) throws Exception;

        /**
         * 探测专用调用：走同一执行路径但不写健康/慢源/熔断等生产状态。
         * 默认退回 call，保持旧 Host 实现与自测兼容。
         */
        default String callProbe(String site, String action, String body) throws Exception {
            return call(site, action, body);
        }

        /** 对外可见的站点 key（已剔除隐私锁定/未实现）。 */
        List<String> siteKeys();

        /** 所有已实现站点 key（含锁定中的隐私源）：探测默认全集专用。 */
        List<String> allSiteKeys();

        /** 站点当前是否处于隐私锁定（结果里标记用）。 */
        boolean isHidden(String site);

        /** 站点显示名。 */
        String siteName(String site);

        /** 与 POST /api/parse 同一条候选选择，返回 {ok,url,header,from,msg}。 */
        JSONObject parseForProbe(String site, String webUrl, String flag);

        /**
         * 本机后端基址（如 {@code http://127.0.0.1:9979}）。
         *
         * <p>播放判定必须走“应用内页面真正使用的那条链路”（/api/proxy/stream、
         * /proxy/{do}.mpd、/api/proxy/image），而不是只看源站直链。探测通过回环
         * 调自己的代理端点，才能覆盖 pyrt 代理解包、hosts 映射、清单重写、
         * 本机 jar 分片代理等只在应用内生效的行为。空串=未启动/自测环境。
         */
        default String appBase() {
            return "";
        }

        /** 回环自检的内部令牌：只用于跳过代理/解析限流，见 ApiServer.INTERNAL_TOKEN。 */
        default String internalToken() {
            return "";
        }
    }

    private static volatile Host host;

    /** 由 ApiServer 在启动时注入一次。 */
    public static void bind(Host h) {
        host = h;
    }

    // ---------------------------------------------------------------- 常量

    /** 单次 action 调用（home/category/detail/play）的超时。 */
    private static final int CALL_TIMEOUT_MS = 15_000;
    /** 媒体 URL 预检的 connect/read 超时（与 /api/line/probe 的 2 秒同量级，宽容到 4 秒）。 */
    private static final int URL_TIMEOUT_MS = 4_000;
    /** 应用内代理自检的单跳超时；总时长仍受单站预算约束。 */
    private static final int APP_HOP_TIMEOUT_MS = 8_000;
    /** 应用内自检单次读取上限：清单可能带很多 Representation，256KB 足够且不拉整片。 */
    private static final int APP_BODY_LIMIT = 256 * 1024;
    /** HLS master → 变体最多跟进几层，防嵌套。 */
    private static final int APP_HLS_MAX_DEPTH = 2;
    /** problems 数组最多保留多少条（避免一个坏源刷出几千条）。 */
    private static final int MAX_PROBLEMS = 30;
    /** 失败样本最多保留多少条。 */
    private static final int MAX_FAIL_SAMPLES = 20;
    /** 分类名 / 剧集名的展示样本上限。 */
    private static final int MAX_NAME_SAMPLES = 12;

    /** 纯搜索源验证词：聚合源对任意词都应出结果，选常用字避免冷门词空结果。 */
    private static final String SEARCH_KEYWORD = "海";
    /** 图集源验证时最多逐张验几张首图（漫画图床偶发单张 404，全验既慢又易误杀）。 */
    private static final int IMAGE_CHECK_LIMIT = 3;

    /** 常见网盘分享域。命中即降级预检（见 judgePlay 的网盘分支），不做媒体预检。 */
    private static final String[] NETDISK_SHARE_HOSTS = {
            "pan.quark.cn", "pan.baidu.com", "cloud.189.cn", "115.com", "115cdn.com",
            "1024tera.com", "1024terabox.com", "terabox.com", "caiyun.feixin.10086.cn",
            "www.alipan.com", "www.aliyundrive.com", "drive.uc.cn", "pan.xunlei.com",
            "www.123pan.com", "share.weiyun.com", "mypikpak.com",
    };
    /** 多轮探活的轮数上限（每轮是完整探测，成本线性）。 */
    private static final int MAX_ROUNDS = 5;
    /** 站级并行上限：I/O 等待占主导，16 路足够；再多只会挤占代理/脚本运行时。 */
    private static final int MAX_PARALLEL_SITES = 16;
    /**
     * 默认站级并行度。全量盘点原来是「一个任务串行跑 900 多个源」，
     * 实测 8/936 用了 85s，整轮要 2 小时以上；源探测基本都是网络等待，
     * 并行度提到 8 后同一批数据约十几分钟。可用 -Dtv.probe.parallelism 覆盖。
     */
    private static final int DEFAULT_PARALLEL_SITES = Math.max(1, Math.min(MAX_PARALLEL_SITES,
            Integer.getInteger("tv.probe.parallelism", 8)));
    /**
     * Guard 源专用并行度。实测 Guard forward 并发 4 路时 10 个 Guard 源全部超时，
     * 串行/2 路才有正常结论；单独一条低并行通道，别拖累普通源。
     */
    private static final int GUARD_PARALLEL_SITES = Math.max(1, Math.min(4,
            Integer.getInteger("tv.probe.guardParallelism", 2)));
    /**
     * full 档默认最多验多少集（maxEpisodes 传 0 或不传也按这个上限，不是“全部”）：
     * 一集要预检媒体地址，全站逐集会把探测拖成小时级。
     */
    private static final int MAX_FULL_EPISODES = 50;
    /** 单站总预算：避免一个慢源占住探测线程拖垮整批盘点。 */
    private static final long ALIVE_BUDGET_MS = 20_000L;
    private static final long DISPLAY_BUDGET_MS = 60_000L;
    private static final long SAMPLE_BUDGET_MS = 60_000L;
    private static final long FULL_BUDGET_MS = 180_000L;
    /** 异步任务按站增量落盘的最小间隔（首站必写，后续避免每站都写盘）。 */
    private static final long INCREMENTAL_SAVE_MS = 1_000L;
    /** 媒体预检最多跟随的重定向次数。 */
    private static final int MAX_REDIRECTS = 5;
    /** HLS 嵌套（master → variant → ...）最大深度与 master 最多尝试的变体数。 */
    private static final int HLS_MAX_DEPTH = 3;
    private static final int HLS_MAX_VARIANTS = 3;

    private static final String STATE_FILE = "source-probe.json";

    private SourceProbeRoutes() {
    }

    // ---------------------------------------------------------------- 结果状态

    /** site -> 最近一次探测结果（完整 JSON）。 */
    private static final Map<String, JSONObject> RESULTS = new ConcurrentHashMap<>();

    private static volatile long LAST_AT = 0L;
    private static volatile long LAST_DURATION_MS = 0L;

    /**
     * 探测深度：alive（只探活）/ display（到剧集）/ full（逐集播放）/
     * sample（每站覆盖：随机一个 tab + 随机一部剧 + 随机一集，只验这一集）。
     */
    public static final String DEPTH_ALIVE = "alive";
    public static final String DEPTH_DISPLAY = "display";
    public static final String DEPTH_FULL = "full";
    public static final String DEPTH_SAMPLE = "sample";

    // ---------------------------------------------------------------- 任务

    private static final class Task {
        final String id;
        final List<String> sites;
        final String depth;
        final int maxEpisodes;
        final int maxItems;
        final int rounds;
        final int parallelism;
        /** 创建时的状态代数：clearState 后旧任务晚到的结果不得回写。 */
        final long gen;
        final long startedAt = System.currentTimeMillis();
        final List<JSONObject> results = Collections.synchronizedList(new ArrayList<JSONObject>());
        volatile int finished = 0;
        volatile boolean done = false;
        volatile boolean cancelled = false;
        volatile long endedAt = 0L;
        volatile long lastSaveAt = 0L;
        /** runTask 为本次任务创建的站级线程池；取消时先停它，别让排队任务继续跑。 */
        volatile ExecutorService sitePool;
        /** Guard 源的低并行通道（见 GUARD_PARALLEL_SITES）。 */
        volatile ExecutorService guardPool;

        Task(String id, List<String> sites, String depth, int maxEpisodes, int maxItems, int rounds,
                int parallelism, long gen) {
            this.id = id;
            this.sites = sites;
            this.depth = depth;
            this.maxEpisodes = maxEpisodes;
            this.maxItems = maxItems;
            this.rounds = rounds;
            this.parallelism = parallelism;
            this.gen = gen;
        }
    }

    private static final Map<String, Task> TASKS = new ConcurrentHashMap<>();
    private static final AtomicInteger TASK_SEQ = new AtomicInteger(0);
    private static final AtomicInteger TASK_ALIVE = new AtomicInteger(0);
    /** 结果表/落盘/清理的状态锁；clearState 与运行任务靠 gen + 锁互斥。 */
    private static final Object STATE_LOCK = new Object();
    private static volatile Task activeTask;
    private static volatile long STATE_GEN = 0L;

    /**
     * 任务编排池：只跑 runTask 本身，站级并发在 runTask 内部另开有界池。
     *
     * <p>不能借搜索的 FANOUT（64 线程）：一次全量探测会常驻几十秒到几分钟，
     * 占满就把搜索也堵死。这里保留 4 个槽位给历史/并发任务编排。
     */
    private static final ExecutorService PROBE_POOL = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(null, r, "tv-source-probe", 8L * 1024 * 1024);
        t.setDaemon(true);
        return t;
    });

    /**
     * 单次 action 调用的共享有界池：不再每次探测都新建 8MB 栈线程。
     * core=1 + SynchronousQueue：顺序调用复用同一 worker，并发时才扩到 8（有界）。
     */
    private static final ThreadPoolExecutor CALL_POOL = new ThreadPoolExecutor(
            2, 32, 60L, TimeUnit.SECONDS, new SynchronousQueue<>(), r -> {
        Thread t = new Thread(null, r, "tv-source-probe-call", 8L * 1024 * 1024);
        t.setDaemon(true);
        return t;
    });

    private static long budgetFor(String depth) {
        if (DEPTH_ALIVE.equals(depth)) return ALIVE_BUDGET_MS;
        if (DEPTH_DISPLAY.equals(depth)) return DISPLAY_BUDGET_MS;
        if (DEPTH_SAMPLE.equals(depth)) return SAMPLE_BUDGET_MS;
        return FULL_BUDGET_MS;
    }

    // ---------------------------------------------------------------- HTTP 入口

    public static void handle(HttpExchange ex) throws java.io.IOException {
        String method = ex.getRequestMethod();
        String path = ex.getRequestURI().getPath();
        if ("OPTIONS".equalsIgnoreCase(method)) {
            Api.cors(ex);
            ex.sendResponseHeaders(204, -1);
            ex.close();
            return;
        }
        try {
            if (path.equals("/api/source-probe")) {
                if ("POST".equalsIgnoreCase(method)) {
                    handleStart(ex);
                    return;
                }
                Api.sendError(ex, 405, "只支持 POST（探测）或 GET /api/source-probe/state");
                return;
            }
            if (path.equals("/api/source-probe/state")) {
                if ("DELETE".equalsIgnoreCase(method)) {
                    clearState();
                    Api.sendJson(ex, 200, "{\"ok\":true}");
                    return;
                }
                Api.sendJson(ex, 200, stateJson().toString());
                return;
            }
            if (path.startsWith("/api/source-probe/task/")) {
                String id = path.substring("/api/source-probe/task/".length());
                if (id.endsWith("/cancel")) {
                    if (!"POST".equalsIgnoreCase(method)) {
                        Api.sendError(ex, 405, "取消探测只支持 POST");
                        return;
                    }
                    String taskId = id.substring(0, id.length() - "/cancel".length());
                    Task task = TASKS.get(taskId);
                    if (task == null) {
                        Api.sendError(ex, 404, "探测任务不存在或已过期");
                        return;
                    }
                    task.cancelled = true;
                    stopSitePool(task);
                    Api.sendJson(ex, 200, new JSONObject().put("ok", true)
                            .put("taskId", taskId).put("cancelled", true).toString());
                    return;
                }
                Task t = TASKS.get(id);
                if (t == null) {
                    Api.sendError(ex, 404, "探测任务不存在或已过期");
                    return;
                }
                Api.sendJson(ex, 200, taskJson(t).toString());
                return;
            }
            Api.sendError(ex, 404, "unknown source-probe endpoint");
        } catch (Throwable t) {
            try {
                Api.sendError(ex, 500, "源探测失败：" + t);
            } catch (Throwable ignored) {
            }
        }
    }

    private static void handleStart(HttpExchange ex) throws Exception {
        JSONObject in = Api.readJson(ex);
        List<String> targets = new ArrayList<>();
        JSONArray arr = in.optJSONArray("sites");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                String s = arr.optString(i, "");
                if (!s.trim().isEmpty()) targets.add(s.trim());
            }
        }
        String one = in.optString("site", "").trim();
        if (!one.isEmpty()) targets.add(one);
        /*
         * 显式 sites: [] = 空目标，必须由调用方自己收口；只有「完全没给站点」才是
         * 默认全量（含锁定隐私源）。原来的 targets.isEmpty() 把两者混成一个口径，
         * 「当前筛选没有源」会静默升级成「探测全部」。
         */
        boolean sitesSpecified = arr != null || !one.isEmpty();
        boolean all = in.optBoolean("all", false) || !sitesSpecified;
        if (all && targets.isEmpty()) {
            // 探测是运维视角：默认覆盖所有已实现源，包括锁定中的隐私源。
            // 对外站点表 / health 仍继续隐藏它们，避免改变产品隐私口径。
            targets.addAll(host.allSiteKeys());
        }
        String depth = in.optString("depth", DEPTH_FULL);
        if (!DEPTH_ALIVE.equals(depth) && !DEPTH_DISPLAY.equals(depth)
                && !DEPTH_SAMPLE.equals(depth)) depth = DEPTH_FULL;
        int maxEpisodes = in.optInt("maxEpisodes", 0);
        int maxItems = in.optInt("maxItems", 1);
        int rounds = Math.max(1, Math.min(MAX_ROUNDS, in.optInt("rounds", 1)));
        int parallelism = in.optInt("parallelism", in.optInt("concurrency", DEFAULT_PARALLEL_SITES));
        parallelism = Math.max(1, Math.min(MAX_PARALLEL_SITES, parallelism));
        boolean async = in.optBoolean("async", targets.size() > 1);

        if (targets.isEmpty()) {
            Api.sendJson(ex, 200, new JSONObject().put("ok", true).put("results", new JSONArray())
                    .put("total", 0).put("normal", 0).put("depth", depth).toString());
            return;
        }

        if (async) {
            String id = "sp-" + System.currentTimeMillis() + "-" + TASK_SEQ.incrementAndGet();
            synchronized (STATE_LOCK) {
                Task t = new Task(id, targets, depth, maxEpisodes, maxItems, rounds, parallelism,
                        STATE_GEN);
                TASKS.put(id, t);
                activeTask = t;
                pruneTasks();
                PROBE_POOL.execute(() -> runTask(t));
            }
            Api.sendJson(ex, 200, new JSONObject().put("ok", true).put("taskId", id)
                    .put("total", targets.size()).put("depth", depth)
                    .put("parallelism", parallelism).toString());
            return;
        }

        JSONArray results = new JSONArray();
        int normal = 0;
        for (String site : targets) {
            JSONObject r = probeOneRounds(site, depth, maxEpisodes, maxItems, rounds);
            results.put(r);
            if (isNormalResult(r)) normal++;
            store(r);
        }
        LAST_AT = System.currentTimeMillis();
        saveQuietly();
        Api.sendJson(ex, 200, new JSONObject().put("ok", true).put("total", targets.size())
                .put("normal", normal).put("depth", depth).put("results", publicResults(results)).toString());
    }

    private static void runTask(Task t) {
        ExecutorService pool = newSitePool(t.parallelism, "tv-source-probe-site");
        ExecutorService guardPool = newSitePool(GUARD_PARALLEL_SITES, "tv-source-probe-guard");
        t.sitePool = pool;
        t.guardPool = guardPool;
        try {
            synchronized (STATE_LOCK) {
                if (t.gen == STATE_GEN && !t.cancelled) activeTask = t;
            }
            for (String site : t.sites) {
                if (stopped(t)) break;
                ExecutorService target = Jars.isGuardSite(site) ? guardPool : pool;
                try {
                    target.execute(() -> probeSite(t, site));
                } catch (RejectedExecutionException ignored) {
                    // 取消时线程池可能已被 shutdownNow，剩余站点不再提交。
                    break;
                }
            }
            pool.shutdown();
            guardPool.shutdown();
            // 取消/清空状态后不必等仍在挂起的源站请求；shutdownNow 会中断排队任务。
            while (!pool.awaitTermination(1, TimeUnit.SECONDS)
                    || !guardPool.awaitTermination(1, TimeUnit.SECONDS)) {
                if (stopped(t)) {
                    pool.shutdownNow();
                    guardPool.shutdownNow();
                    break;
                }
            }
        } catch (Throwable e) {
            LogBuffer.warn("probe", "源探测任务 " + t.id + " 异常：" + e);
        } finally {
            pool.shutdownNow();
            guardPool.shutdownNow();
            t.sitePool = null;
            t.guardPool = null;
            t.endedAt = System.currentTimeMillis();
            t.done = true;
            synchronized (STATE_LOCK) {
                if (t.gen == STATE_GEN) {
                    LAST_AT = t.endedAt;
                    LAST_DURATION_MS = t.endedAt - t.startedAt;
                    saveSnapshotLocked(LAST_AT, LAST_DURATION_MS);
                }
                if (activeTask == t) activeTask = null;
            }
            LogBuffer.info("probe", "源探测任务 " + t.id + (t.cancelled ? " 取消" : " 完成")
                    + "：" + t.finished + "/" + t.sites.size()
                    + "（并行 " + t.parallelism + "）");
        }
    }

    private static void probeSite(Task t, String site) {
        if (stopped(t)) return;
        try {
            JSONObject r = probeOneRounds(site, t.depth, t.maxEpisodes, t.maxItems, t.rounds,
                    System.currentTimeMillis() + budgetFor(t.depth), () -> stopped(t));
            synchronized (STATE_LOCK) {
                if (stopped(t)) return;
                t.results.add(r);
                t.finished++;
                store(r);
                long now = System.currentTimeMillis();
                LAST_AT = now;
                LAST_DURATION_MS = now - t.startedAt;
                if (t.lastSaveAt == 0L || now - t.lastSaveAt >= INCREMENTAL_SAVE_MS
                        || t.finished == t.sites.size()) {
                    t.lastSaveAt = now;
                    saveSnapshotLocked(LAST_AT, LAST_DURATION_MS);
                }
            }
        } catch (Throwable e) {
            if (!stopped(t)) LogBuffer.warn("probe", "源探测单站异常 " + t.id + " " + site + "：" + e);
        }
    }

    private static boolean stopped(Task t) {
        return t.done || t.cancelled || t.gen != STATE_GEN;
    }

    private static void stopSitePool(Task t) {
        ExecutorService p = t.sitePool;
        if (p != null) p.shutdownNow();
        ExecutorService g = t.guardPool;
        if (g != null) g.shutdownNow();
    }

    private static ExecutorService newSitePool(int n, String name) {
        return Executors.newFixedThreadPool(n, r -> {
            Thread w = new Thread(null, r, name, 8L * 1024 * 1024);
            w.setDaemon(true);
            return w;
        });
    }

    private static void pruneTasks() {
        if (TASKS.size() <= 12) return;
        List<String> done = new ArrayList<>();
        for (Map.Entry<String, Task> e : TASKS.entrySet()) {
            if (e.getValue().done) done.add(e.getKey());
        }
        Collections.sort(done);
        for (int i = 0; i < done.size() - 6; i++) TASKS.remove(done.get(i));
    }

    private static JSONObject taskJson(Task t) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true);
            o.put("taskId", t.id);
            o.put("done", t.done);
            o.put("cancelled", t.cancelled);
            o.put("depth", t.depth);
            o.put("parallelism", t.parallelism);
            o.put("total", t.sites.size());
            o.put("finished", t.finished);
            o.put("startedAt", t.startedAt);
            o.put("endedAt", t.endedAt);
            int normal = 0;
            JSONArray arr = new JSONArray();
            // results 是 synchronizedList：复合遍历必须自己持锁，否则轮询与后台 add 交叠会 CME。
            synchronized (t.results) {
                for (JSONObject r : t.results) if (isNormalResult(r)) normal++;
                o.put("normal", normal);
                o.put("abnormal", t.results.size() - normal);
                for (JSONObject r : t.results) arr.put(publicResult(r));
            }
            o.put("results", arr);
        } catch (Exception ignored) {
        }
        return o;
    }

    private static JSONObject stateJson() {
        JSONObject o = new JSONObject();
        try {
            synchronized (STATE_LOCK) {
                o.put("ok", true);
                o.put("at", LAST_AT);
                o.put("durationMs", LAST_DURATION_MS);
                /*
                 * 只出口「当前已实现站点」的结果。
                 *
                 * 实测（2026-12-18 验收）：RESULTS 按 site key 累积，配置删站/改名后旧结果
                 * 永远留在 state 里（897 条历史 vs 当前 101 源/100 配置），诊断页会把已不
                 * 存在的源当成"现在的盘点"。total/normal/abnormal 必须与 results 同口径，
                 * 否则统计数和明细对不上。锁定隐私源仍在 allSiteKeys 内，出口照旧 masked。
                 */
                Set<String> current = currentStateSiteKeys();
                int total = 0;
                int normal = 0;
                JSONArray arr = new JSONArray();
                for (Map.Entry<String, JSONObject> e : RESULTS.entrySet()) {
                    if (current != null && !current.contains(e.getKey())) continue;
                    JSONObject r = e.getValue();
                    if (isNormalResult(r)) normal++;
                    arr.put(publicResult(r));
                    total++;
                }
                o.put("total", total);
                o.put("normal", normal);
                o.put("abnormal", total - normal);
                o.put("results", arr);
                Task active = activeTask;
                boolean live = active != null && !active.done && active.gen == STATE_GEN;
                o.put("running", live ? active.id : "");
                JSONObject rt = new JSONObject();
                if (live) {
                    rt.put("id", active.id);
                    rt.put("depth", active.depth);
                    rt.put("total", active.sites.size());
                    rt.put("finished", active.finished);
                    rt.put("startedAt", active.startedAt);
                    rt.put("elapsedMs", Math.max(0L, System.currentTimeMillis() - active.startedAt));
                    rt.put("cancelled", active.cancelled);
                    rt.put("parallelism", active.parallelism);
                }
                o.put("runningTask", rt);
            }
        } catch (Exception ignored) {
        }
        return o;
    }

    /**
     * 当前已实现站点 key 的集合；null = 宿主未注入（保持旧行为，别把结果全吞掉）。
     *
     * <p>集合包含锁定中的隐私源：探测默认覆盖它们，出口再由 publicResult 脱敏。
     */
    private static Set<String> currentStateSiteKeys() {
        Host h = host;
        if (h == null) return null;
        try {
            List<String> keys = h.allSiteKeys();
            return keys == null ? null : new HashSet<>(keys);
        } catch (Throwable t) {
            // 站点表正在重建（导入源包）时宁可按旧行为全出，也不要让整个 state 500
            return null;
        }
    }

    private static void clearState() {
        synchronized (STATE_LOCK) {
            STATE_GEN++;
            Task active = activeTask;
            if (active != null) {
                active.cancelled = true;
                stopSitePool(active);
            }
            for (Task t : TASKS.values()) {
                if (!t.done) {
                    t.cancelled = true;
                    stopSitePool(t);
                }
            }
            activeTask = null;
            RESULTS.clear();
            LAST_AT = 0L;
            LAST_DURATION_MS = 0L;
            try {
                DataPaths.write(STATE_FILE, "{}");
            } catch (Throwable ignored) {
            }
        }
    }

    private static void store(JSONObject result) {
        String site = result.optString("site", "");
        if (!site.isEmpty()) RESULTS.put(site, result);
    }

    /**
     * 探测结果出口的统一脱敏点：锁定中的隐私源仍参与探测（用户口径），但结果里
     * site/name/sample/failed 都不能出网，否则等于绕过 /api/sites 的隐藏。
     * 只留状态、耗时、深度与「已隐藏」标记，前端据此显示「隐私源结果已隐藏」。
     */
    private static JSONObject publicResult(JSONObject r) {
        JSONObject out = new JSONObject();
        if (r == null) return out;
        try {
            String site = r.optString("site", "");
            // 以「当前锁定态」为准，而不是探测当时的 privacy 快照：解锁后旧结果应恢复可见。
            boolean hidden = host != null && !site.isEmpty() && host.isHidden(site);
            if (!hidden) return new JSONObject(r.toString());
            out.put("site", "");
            out.put("name", "");
            out.put("privacy", true);
            out.put("masked", true);
            // 出口不带明文 site/name，但保留稳定匿名键，前端按它合并同一源而不再互相覆盖。
            out.put("maskedKey", maskedKey(site));
            out.put("ok", r.optBoolean("ok", false));
            out.put("at", r.optLong("at", 0L));
            out.put("ms", r.optLong("ms", 0L));
            out.put("depth", r.optString("depth", DEPTH_FULL));
            if (r.has("scope")) out.put("scope", r.optString("scope", ""));
            if (r.has("verified")) out.put("verified", r.optBoolean("verified", false));
            if (r.has("rounds")) out.put("rounds", r.optInt("rounds", 1));
            if (r.has("okRounds")) out.put("okRounds", r.optInt("okRounds", 0));
            if (r.has("unstable")) out.put("unstable", r.optBoolean("unstable", false));
            JSONObject play = r.optJSONObject("play");
            if (play != null) {
                JSONObject p = new JSONObject();
                p.put("total", play.optInt("total", 0));
                p.put("checked", play.optInt("checked", 0));
                p.put("okCount", play.optInt("okCount", 0));
                p.put("failCount", play.optInt("failCount", 0));
                p.put("external", play.optInt("external", 0));
                p.put("limited", play.optBoolean("limited", false));
                p.put("ms", play.optLong("ms", 0L));
                out.put("play", p);
            }
            JSONObject sample = r.optJSONObject("sample");
            if (sample != null) {
                JSONObject s = new JSONObject();
                s.put("mode", sample.optString("mode", ""));
                if (sample.has("searchOnly")) s.put("searchOnly", sample.optBoolean("searchOnly", false));
                s.put("episodes", sample.optInt("episodes", 0));
                s.put("lines", sample.optInt("lines", 0));
                out.put("sample", s);
            }
            // note 可能含源名/剧名/分类名等探测上下文；锁源只给由匿名统计重建的提示。
            String note = "";
            String scope = r.optString("scope", "");
            if ("sample".equals(scope)) note = "抽检模式";
            else if ("partial".equals(scope)) note = "截断抽验";
            if (r.optBoolean("unstable", false)) note += (note.isEmpty() ? "" : "；") + "多轮结论不稳";
            out.put("note", note);
            out.put("checks", new JSONArray());
            out.put("problems", new JSONArray());
        } catch (Exception ignored) {
        }
        return out;
    }

    private static String maskedKey(String site) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(("source-probe:" + site).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder("m-");
            for (int i = 0; i < 6; i++) sb.append(String.format("%02x", d[i]));
            return sb.toString();
        } catch (Exception e) {
            return "m-" + Integer.toHexString(String.valueOf(site).hashCode());
        }
    }

    private static JSONArray publicResults(JSONArray src) {
        JSONArray out = new JSONArray();
        if (src == null) return out;
        for (int i = 0; i < src.length(); i++) out.put(publicResult(src.optJSONObject(i)));
        return out;
    }

    private static void saveQuietly() {
        synchronized (STATE_LOCK) {
            saveSnapshotLocked(LAST_AT, LAST_DURATION_MS);
        }
    }

    /** 调用方必须持有 STATE_LOCK：按当前站点集合收敛后整份快照落盘。 */
    private static void saveSnapshotLocked(long at, long durationMs) {
        try {
            JSONObject o = new JSONObject();
            o.put("at", at);
            o.put("durationMs", durationMs);
            JSONArray arr = new JSONArray();
            // 落盘也按当前站点集合收敛，否则文件里会留住几千条历史，下次重启又读回内存。
            Set<String> current = currentStateSiteKeys();
            for (Map.Entry<String, JSONObject> e : RESULTS.entrySet()) {
                if (current != null && !current.contains(e.getKey())) continue;
                arr.put(e.getValue());
            }
            o.put("results", arr);
            DataPaths.write(STATE_FILE, o.toString());
        } catch (Throwable ignored) {
        }
    }

    /** 启动时读回上一次的探测结果。 */
    public static synchronized void load() {
        try {
            String s = DataPaths.read(STATE_FILE);
            if (s == null || s.trim().isEmpty()) return;
            JSONObject o = new JSONObject(s);
            LAST_AT = o.optLong("at", 0L);
            LAST_DURATION_MS = o.optLong("durationMs", 0L);
            JSONArray arr = o.optJSONArray("results");
            if (arr == null) return;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject r = arr.optJSONObject(i);
                if (r != null && !r.optString("site", "").isEmpty()) RESULTS.put(r.optString("site"), r);
            }
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------- 单站探测

    public static JSONObject probeOne(String site, String depth, int maxEpisodes, int maxItems) {
        return probeOne(site, depth, maxEpisodes, maxItems,
                System.currentTimeMillis() + budgetFor(depth), () -> false);
    }

    private static JSONObject probeOne(String site, String depth, int maxEpisodes, int maxItems,
                                       long deadline, BooleanSupplier cancelled) {
        long t0 = System.currentTimeMillis();
        JSONObject res = new JSONObject();
        JSONArray checks = new JSONArray();
        JSONArray problems = new JSONArray();
        try {
            res.put("site", site);
            res.put("name", host.siteName(site));
            res.put("privacy", host.isHidden(site));
            res.put("at", t0);
            res.put("depth", depth);
            String scope = DEPTH_SAMPLE.equals(depth) ? "sample"
                    : DEPTH_ALIVE.equals(depth) ? "alive"
                    : DEPTH_DISPLAY.equals(depth) ? "display" : "full";
            res.put("scope", scope);
            res.put("verified", false);
            res.put("checks", checks);
            res.put("problems", problems);

            String stop = stopReason(deadline, cancelled);
            if (!stop.isEmpty()) return stopProbe(res, problems, t0, stop);

            // ---------- ① 探活：home ----------
            CallResult hr = callTimedWithin(site, "home", "{}", deadline);
            stop = stopReason(deadline, cancelled);
            if (!stop.isEmpty()) return stopProbe(res, problems, t0, stop);
            JSONObject home = null;
            String aliveErr = "";
            if (!hr.ok) aliveErr = hr.error;
            else if (hr.text.trim().isEmpty()) aliveErr = "home 返回空响应";
            else if (isErrorPayload(hr.text)) aliveErr = "home 返回错误：" + shortText(hr.text, 200);
            else {
                try {
                    home = new JSONObject(hr.text);
                } catch (Throwable e) {
                    aliveErr = "home 返回的不是 JSON：" + shortText(hr.text, 120);
                }
            }
            /*
             * 有些源（实测 Bili）把内部异常吞成 {"list":[],"msg":"guard: …"}：
             * code 不是负数，只看 isErrorPayload 会当成“活着”。msg 有值而
             * class/list 都空 → 这是错误响应，不是活着。
             */
            if (home != null) {
                JSONArray hc = home.optJSONArray("class");
                JSONArray hl = home.optJSONArray("list");
                if ((hc == null || hc.length() == 0) && (hl == null || hl.length() == 0)
                        && !home.optString("msg", "").isEmpty()) {
                    aliveErr = "home 返回错误：" + shortText(home.optString("msg", ""), 200);
                    home = null;
                }
            }
            boolean alive = aliveErr.isEmpty() && home != null;
            checks.put(check("alive", alive, alive ? ("home 正常（" + hr.ms + "ms）") : aliveErr));
            if (!alive) {
                problems.put("探活失败：" + aliveErr);
                res.put("ok", false);
                res.put("ms", System.currentTimeMillis() - t0);
                return res;
            }
            if (DEPTH_ALIVE.equals(depth)) {
                res.put("ok", true);
                res.put("ms", System.currentTimeMillis() - t0);
                return res;
            }

            // ---------- ② tab：home.class（sample 模式随机抽一个） ----------
            JSONArray classes = home.optJSONArray("class");
            int tabCount = 0;
            StringBuilder tabNames = new StringBuilder();
            JSONArray tabSample = new JSONArray();
            List<JSONObject> validTabs = new ArrayList<>();
            String firstTid = "";
            String sampledTabId = "";
            String sampledTabName = "";
            if (classes != null) {
                for (int i = 0; i < classes.length(); i++) {
                    JSONObject c = classes.optJSONObject(i);
                    if (c == null) continue;
                    String tid = c.optString("type_id", "").trim();
                    String tname = c.optString("type_name", "").trim();
                    if (tid.isEmpty() && tname.isEmpty()) continue;
                    tabCount++;
                    JSONObject tabObj = new JSONObject().put("id", tid).put("name", tname);
                    validTabs.add(tabObj);
                    if (firstTid.isEmpty() && !tid.isEmpty()) firstTid = tid;
                    if (tabSample.length() < MAX_NAME_SAMPLES) tabSample.put(tabObj);
                    if (tabNames.length() < 80) tabNames.append(tabNames.length() == 0 ? "" : "/").append(tname);
                }
            }
            if (DEPTH_SAMPLE.equals(depth) && !validTabs.isEmpty()) {
                JSONObject pick = validTabs.get(
                        java.util.concurrent.ThreadLocalRandom.current().nextInt(validTabs.size()));
                sampledTabId = pick.optString("id", "");
                sampledTabName = pick.optString("name", "");
                firstTid = sampledTabId;
            }
            boolean tabsOk = tabCount > 0;
            String tabDetail = tabsOk
                    ? ("分类 " + tabCount + " 个：" + tabNames)
                    : "home.class 为空（没有可展示的 tab）";
            if (!sampledTabName.isEmpty()) tabDetail += "（抽检「" + sampledTabName + "」）";

            /*
             * 纯搜索源特例：home 无分类/无列表不代表源坏（实测 2026-12-17 抽检：
             * 珈珈搜索/TG搜索/盘搜等聚合源唯一入口就是搜索）。tab 或列表验不过时
             * 用一次真实搜索验证，搜得到就按搜索链路继续 detail/play——
             * tab/list 记"以搜索代替"，不再算展示层失败。
             */
            boolean searchOnly = false;
            int searchCount = 0;
            String searchVid = "";
            if (!tabsOk) {
                stop = stopReason(deadline, cancelled);
                if (!stop.isEmpty()) return stopProbe(res, problems, t0, stop);
                JSONObject sv = searchValidate(site, deadline, cancelled);
                stop = stopReason(deadline, cancelled);
                if (!stop.isEmpty()) return stopProbe(res, problems, t0, stop);
                if (sv.optBoolean("ok", false)) {
                    searchOnly = true;
                    tabsOk = true;
                    searchCount = sv.optInt("count", 0);
                    searchVid = sv.optString("vid", "");
                    tabDetail = "纯搜索源：home 无分类，以搜索验证代替（搜索『"
                            + SEARCH_KEYWORD + "』" + searchCount + " 条）";
                }
            }
            checks.put(check("tab", tabsOk, tabDetail));
            if (!tabsOk) problems.put("不展示 tab：home.class 为空");

            // ---------- ② 列表：sample 模式验抽检 tab 的 category ----------
            JSONArray homeList = home.optJSONArray("list");
            int homeListCount = homeList == null ? 0 : homeList.length();
            String firstVid = "";
            String listFrom = "";
            String listDetail;
            int catCount = -1;
            JSONArray catList = null;
            if (searchOnly) {
                // 搜索已代替展示层：跳过 category，直接用搜索命中的条目走后续链路
                firstVid = searchVid;
                listFrom = "search";
            } else if (tabsOk) {
                stop = stopReason(deadline, cancelled);
                if (!stop.isEmpty()) return stopProbe(res, problems, t0, stop);
                CallResult lr = callTimedWithin(site, "category",
                        new JSONObject().put("id", firstTid).put("page", 1).toString(), deadline);
                stop = stopReason(deadline, cancelled);
                if (!stop.isEmpty()) return stopProbe(res, problems, t0, stop);
                if (lr.ok && !lr.text.trim().isEmpty() && !isErrorPayload(lr.text)) {
                    try {
                        catList = new JSONObject(lr.text).optJSONArray("list");
                        catCount = catList == null ? 0 : catList.length();
                    } catch (Throwable e) {
                        catCount = 0;
                    }
                }
            }
            JSONArray pickList = (catList != null && catList.length() > 0) ? catList : homeList;
            if (!searchOnly && pickList != null && pickList.length() > 0) {
                int pickIdx = DEPTH_SAMPLE.equals(depth)
                        ? java.util.concurrent.ThreadLocalRandom.current().nextInt(pickList.length()) : 0;
                JSONObject pick = pickList.optJSONObject(pickIdx);
                if (pick != null) {
                    firstVid = pick.optString("vod_id", "");
                    listFrom = pickList == catList ? "category" : "home";
                }
            }
            boolean listOk = searchOnly || (catCount > 0) || (homeListCount > 0);
            if (searchOnly) {
                listDetail = "以搜索验证代替：搜索『" + SEARCH_KEYWORD + "』" + searchCount + " 条命中";
            } else {
                listDetail = "分类列表 " + Math.max(catCount, 0) + " 条 / 首页 " + homeListCount + " 条";
                if (!listFrom.isEmpty()) {
                    listDetail += "（抽检" + ("category".equals(listFrom)
                            ? ("tab「" + sampledTabName + "」") : "首页") + "）";
                }
                if (!listOk) {
                    // tab 在但列表空：同样给搜索一次机会（部分源首页/分类常年空、只有搜索可用）
                    stop = stopReason(deadline, cancelled);
                    if (!stop.isEmpty()) return stopProbe(res, problems, t0, stop);
                    JSONObject sv = searchValidate(site, deadline, cancelled);
                    stop = stopReason(deadline, cancelled);
                    if (!stop.isEmpty()) return stopProbe(res, problems, t0, stop);
                    if (sv.optBoolean("ok", false)) {
                        searchOnly = true;
                        listOk = true;
                        searchCount = sv.optInt("count", 0);
                        firstVid = sv.optString("vid", "");
                        listFrom = "search";
                        listDetail = "以搜索验证代替：搜索『" + SEARCH_KEYWORD + "』" + searchCount + " 条命中";
                    }
                }
            }
            checks.put(check("list", listOk, listOk ? listDetail : "列表为空（category 与 home.list 都没有条目）"));
            if (!listOk) problems.put("不展示列表：category 与 home.list 都为空");
            if (!listOk || firstVid.isEmpty()) {
                // 没有条目就没法继续；把后面的检查记成未执行，不混成独立失败
                checks.put(check("episode", false, "未执行（没有可用的列表项）"));
                checks.put(check("play", false, "未执行（没有可用的列表项）"));
                res.put("ok", false);
                res.put("ms", System.currentTimeMillis() - t0);
                return res;
            }

            // ---------- ② 剧集：detail → vod_play_url ----------
            stop = stopReason(deadline, cancelled);
            if (!stop.isEmpty()) return stopProbe(res, problems, t0, stop);
            CallResult dr = callTimedWithin(site, "detail",
                    new JSONObject().put("id", firstVid).toString(), deadline);
            stop = stopReason(deadline, cancelled);
            if (!stop.isEmpty()) return stopProbe(res, problems, t0, stop);
            JSONObject detailVod = null;
            String epErr = "";
            if (!dr.ok) epErr = dr.error;
            else if (dr.text.trim().isEmpty()) epErr = "detail 空响应";
            else if (isErrorPayload(dr.text)) epErr = "detail 返回错误：" + shortText(dr.text, 200);
            else {
                try {
                    JSONArray dl = new JSONObject(dr.text).optJSONArray("list");
                    if (dl == null || dl.length() == 0) epErr = "detail.list 为空";
                    else detailVod = dl.optJSONObject(0);
                } catch (Throwable e) {
                    epErr = "detail 返回的不是 JSON";
                }
            }
            List<Line> lines = new ArrayList<>();
            int epCount = 0;
            if (detailVod != null) {
                lines = parsePlayLines(detailVod.optString("vod_play_from", ""),
                        detailVod.optString("vod_play_url", ""));
                for (Line ln : lines) epCount = Math.max(epCount, ln.eps.size());
                if (epCount == 0) epErr = "detail 的 vod_play_url 里没有剧集";
            }
            boolean epsOk = epCount > 0 && epErr.isEmpty();
            String vodName = detailVod == null ? "" : detailVod.optString("vod_name", "");
            String epDetail = epsOk ? ("《" + vodName + "》" + epCount + " 集")
                    : (epErr.isEmpty() ? "无剧集" : epErr);
            checks.put(check("episode", epsOk, epDetail));
            if (!epsOk) problems.put("不展示剧集：" + epDetail);
            if (!epsOk) {
                checks.put(check("play", false, "未执行（没有剧集）"));
                res.put("ok", false);
                res.put("ms", System.currentTimeMillis() - t0);
                return res;
            }
            if (DEPTH_DISPLAY.equals(depth)) {
                res.put("ok", true);
                res.put("ms", System.currentTimeMillis() - t0);
                return res;
            }

            // ---------- ③ 播放：sample 模式随机抽一到三集 ----------
            // 直播类源常把“并列的几条流”当剧集列（实测咖啡直播 3 条里 2 条已死），
            // 只抽 1 集会抽到活着的那条就把整源判通过。
            Line main = lines.get(0);
            for (Line ln : lines) if (ln.eps.size() > main.eps.size()) main = ln;
            int total = main.eps.size();
            boolean sampling = DEPTH_SAMPLE.equals(depth);
            int cap = sampling ? Math.min(total, 3)
                    : Math.min(total, Math.max(1, maxEpisodes > 0
                            ? Math.min(maxEpisodes, MAX_FULL_EPISODES) : MAX_FULL_EPISODES));
            boolean truncated = !sampling && cap < total;
            String capNote = truncated ? "（最多验 " + cap + " 集，共 " + total + " 集）" : "";
            int start = sampling
                    ? java.util.concurrent.ThreadLocalRandom.current()
                            .nextInt(Math.max(1, total - cap + 1)) : 0;

            int playOk = 0;
            int playFail = 0;
            int externalFail = 0;
            int checkedCount = 0;
            boolean parseFallback = false;
            JSONArray failSamples = new JSONArray();
            long pt0 = System.currentTimeMillis();
            String sampledEpName = "";
            int sampledEpIndex = 0;
            String sampledEpError = "";
            String stopped = "";
            for (int k = 0; k < cap; k++) {
                stop = stopReason(deadline, cancelled);
                if (!stop.isEmpty()) {
                    stopped = stop;
                    break;
                }
                int i = start + k;
                String epName = main.eps.get(i).name;
                checkedCount++;
                // 一个剧集有多条线路时，任一一条能播就算这一集能播（与播放器自动换线一致）。
                JSONObject got = null;
                String lastErr = "";
                String lastKind = "";
                for (Line ln : lines) {
                    stop = stopReason(deadline, cancelled);
                    if (!stop.isEmpty()) {
                        stopped = stop;
                        break;
                    }
                    if (i >= ln.eps.size()) continue;
                    Ep ep = ln.eps.get(i);
                    JSONObject j = judgePlay(site, ln.name, ep.url, deadline, cancelled);
                    stop = stopReason(deadline, cancelled);
                    if (!stop.isEmpty()) {
                        stopped = stop;
                        break;
                    }
                    if (j.optBoolean("ok", false)) {
                        got = j;
                        if (j.optBoolean("parseFallback", false)) parseFallback = true;
                        break;
                    }
                    lastErr = j.optString("error", "未知错误");
                    lastKind = j.optString("kind", "");
                }
                if (!stopped.isEmpty()) break;
                if (sampling) {
                    if (sampledEpIndex == 0) {
                        sampledEpIndex = i + 1;
                        sampledEpName = epName;
                    }
                    if (got == null && sampledEpError.isEmpty()) sampledEpError = lastErr;
                }
                if (got != null) {
                    playOk++;
                } else {
                    playFail++;
                    if ("netdisk".equals(lastKind)) externalFail++;
                    if (failSamples.length() < MAX_FAIL_SAMPLES) {
                        JSONObject fs = new JSONObject();
                        fs.put("index", i + 1);
                        fs.put("name", epName);
                        fs.put("error", lastErr);
                        failSamples.put(fs);
                    }
                }
            }
            if (!stopped.isEmpty()) return stopProbe(res, problems, t0, stopped);
            boolean playOkAll = playFail == 0;
            // 包内无服务端解析器、靠顶层表回退解析成功时结论仍算可播，但必须留痕：
            // 这类站该去补包内 parses，而不是被当成源坏。
            String fallbackNote = parseFallback ? "（包内无服务端解析器，探测回退顶层表解析验证）" : "";
            String playDetail;
            String sampledRange = "";
            boolean externalAll = !playOkAll && externalFail == playFail;
            if (sampling) {
                sampledRange = checkedCount <= 1
                        ? ("第 " + sampledEpIndex + " 集「" + shortText(sampledEpName, 40) + "」")
                        : ("随机 " + checkedCount + " 集（第 " + sampledEpIndex + "–"
                        + (sampledEpIndex + checkedCount - 1) + " 集）");
                if (externalAll) {
                    playDetail = "抽检" + sampledRange + "为网盘分享链接（需网盘应用打开），应用内不可播";
                } else {
                    playDetail = playOkAll
                            ? ("抽检" + sampledRange + "应用内可播" + fallbackNote + capNote)
                            : ("抽检" + sampledRange + "：" + playOk + " 集应用内可播，" + playFail
                            + " 集失败：" + shortText(sampledEpError, 120));
                }
            } else if (externalAll) {
                playDetail = playOk + "/" + total + " 集应用内可播，"
                        + playFail + " 集为网盘分享链接（需网盘应用打开）";
            } else {
                playDetail = playOkAll ? (playOk + "/" + total + " 集应用内可播" + fallbackNote + capNote)
                        : (playOk + "/" + total + " 集应用内可播，" + playFail + " 集失败");
            }
            checks.put(check("play", playOkAll, playDetail));
            if (!playOkAll) {
                if (externalAll) {
                    String badScope = sampling ? ("抽检" + sampledRange) : (playFail + " 集");
                    problems.put("应用内不能播放：" + badScope + "为网盘分享链接，"
                            + "需在网盘应用里打开");
                } else if (sampling) {
                    problems.put("不能播放：抽检" + sampledRange + "，"
                            + playFail + " 集失败（" + shortText(sampledEpError, 120) + "）");
                } else {
                    JSONObject firstFail = failSamples.optJSONObject(0);
                    problems.put("不能播放：" + playFail + "/" + total + " 集失败（"
                            + (firstFail == null ? "" : firstFail.optString("name", "")) + " "
                            + (firstFail == null ? "" : firstFail.optString("error", "")) + "）");
                }
            }

            JSONObject play = new JSONObject();
            play.put("total", total);
            play.put("checked", checkedCount);
            play.put("okCount", playOk);
            play.put("failCount", playFail);
            play.put("failed", failSamples);
            play.put("external", externalFail);
            play.put("limited", truncated);
            play.put("ms", System.currentTimeMillis() - pt0);
            res.put("play", play);
            res.put("ok", playOkAll);
            res.put("ms", System.currentTimeMillis() - t0);
            if (truncated) res.put("scope", "partial");
            res.put("verified", !sampling && !truncated && playOkAll);
            if (sampling) {
                addNote(res, "抽检模式：只验证随机 " + checkedCount + " 集，不等同全量");
            } else if (truncated) {
                addNote(res, "截断抽验：最多验 " + cap + " 集，共 " + total + " 集");
            }

            JSONObject sample = new JSONObject();
            sample.put("mode", sampling ? "sample" : "full");
            if (searchOnly) sample.put("searchOnly", true);
            sample.put("tabId", sampledTabId);
            sample.put("tabName", sampledTabName);
            sample.put("tabs", tabSample);
            sample.put("listFrom", listFrom);
            sample.put("vodId", firstVid);
            sample.put("vodName", vodName);
            sample.put("episodes", epCount);
            sample.put("lines", lines.size());
            if (sampling) {
                sample.put("episodeIndex", sampledEpIndex);
                sample.put("episodeName", sampledEpName);
            }
            res.put("sample", sample);
        } catch (Throwable t) {
            try {
                String why = "探测异常：" + t;
                failCurrentStage(res, why, t0);
                problems.put(why);
            } catch (Throwable ignored) {
            }
        }
        return res;
    }

    private static String stopReason(long deadline, BooleanSupplier cancelled) {
        try {
            if (cancelled != null && cancelled.getAsBoolean()) return "取消";
        } catch (Throwable ignored) {
        }
        if (deadline > 0 && System.currentTimeMillis() >= deadline) return "单站预算耗尽";
        return "";
    }

    private static JSONObject stopProbe(JSONObject res, JSONArray problems, long t0, String why) {
        try {
            String note = "取消".equals(why) ? "探测被取消" : "单站预算耗尽";
            failCurrentStage(res, note, t0);
            addNote(res, note);
            problems.put(note);
        } catch (Throwable ignored) {
        }
        return res;
    }

    /**
     * 预算/取消/异常发生在某一档中途时，必须把当前档标成失败。
     *
     * <p>只写 {@code ok=false} + problems 的话，前端找不到失败 check，会把结果
     * 当成「未测」（{@code probeStatusOf} 的兜底），用户看到的是「没测过」而不是
     * 「测到一半超时了」；多轮探测还会产生空坏点序列。
     */
    private static void failCurrentStage(JSONObject res, String why, long t0) {
        try {
            res.put("ok", false);
            res.put("verified", false);
            res.put("ms", System.currentTimeMillis() - t0);
            JSONArray checks = res.optJSONArray("checks");
            if (checks == null) {
                checks = new JSONArray();
                res.put("checks", checks);
            }
            String id = nextStageId(checks);
            for (int i = 0; i < checks.length(); i++) {
                JSONObject c = checks.optJSONObject(i);
                if (c != null && id.equals(c.optString("id", ""))) return;
            }
            checks.put(check(id, false, why));
        } catch (Exception ignored) {
        }
    }

    /** 下一个应该出现的检查项：与 probeOne 的推进顺序一致。 */
    private static String nextStageId(JSONArray checks) {
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < checks.length(); i++) {
            JSONObject c = checks.optJSONObject(i);
            if (c != null) ids.add(c.optString("id", ""));
        }
        if (!ids.contains("alive")) return "alive";
        if (!ids.contains("tab")) return "tab";
        if (!ids.contains("list")) return "list";
        if (!ids.contains("episode")) return "episode";
        return "play";
    }

    private static void addNote(JSONObject res, String note) {
        if (note == null || note.isEmpty()) return;
        try {
            String prev = res.optString("note", "");
            res.put("note", prev.isEmpty() ? note : (prev + "；" + note));
        } catch (Exception ignored) {
        }
    }

    /** 只有 full / sample 才计入 normal；sample 是抽检（ok 兼容但 verified=false，见 scope/verified）。 */
    private static boolean isNormalResult(JSONObject r) {
        if (r == null || !r.optBoolean("ok", false)) return false;
        String d = r.optString("depth", DEPTH_FULL);
        return !DEPTH_ALIVE.equals(d) && !DEPTH_DISPLAY.equals(d);
    }

    private static JSONObject check(String id, boolean ok, String detail) {
        JSONObject o = new JSONObject();
        try {
            o.put("id", id);
            o.put("ok", ok);
            o.put("detail", detail == null ? "" : detail);
        } catch (Exception ignored) {
        }
        return o;
    }

    // ---------------------------------------------------------------- 多轮与特例

    /**
     * 多轮探活：单轮 sample 的结论有抖动（实测 2026-12-17 抽检：12 站重探 4 处
     * 坏点漂移，getav_py / 天堂资源第三轮又翻回正常）。rounds=N 时同站独立探
     * N 轮：任一轮通过即算通过（防误杀），全失败取多数坏点轮作结论；轮间结论
     * 有分歧时结果里标 unstable/note + verified=false。
     * 成本随 N 线性，全量盘点建议 2–3；多轮共享同一个单站总预算。
     */
    public static JSONObject probeOneRounds(String site, String depth, int maxEpisodes, int maxItems, int rounds) {
        return probeOneRounds(site, depth, maxEpisodes, maxItems, rounds,
                System.currentTimeMillis() + budgetFor(depth), () -> false);
    }

    private static JSONObject probeOneRounds(String site, String depth, int maxEpisodes, int maxItems, int rounds,
                                             long deadline, BooleanSupplier cancelled) {
        int n = Math.max(1, Math.min(MAX_ROUNDS, rounds));
        JSONObject first = probeOne(site, depth, maxEpisodes, maxItems, deadline, cancelled);
        if (n == 1) {
            try {
                first.put("rounds", 1);
                first.put("okRounds", first.optBoolean("ok", false) ? 1 : 0);
            } catch (Exception ignored) {
            }
            return first;
        }
        List<JSONObject> all = new ArrayList<>();
        all.add(first);
        for (int i = 1; i < n; i++) {
            if (!stopReason(deadline, cancelled).isEmpty()) break;
            all.add(probeOne(site, depth, maxEpisodes, maxItems, deadline, cancelled));
        }
        int used = all.size();
        if (used == 1) {
            try {
                first.put("rounds", 1);
                first.put("okRounds", first.optBoolean("ok", false) ? 1 : 0);
            } catch (Exception ignored) {
            }
            return first;
        }
        int okRounds = 0;
        JSONObject passing = null;
        List<String> badSeq = new ArrayList<>();
        for (JSONObject r : all) {
            if (r.optBoolean("ok", false)) {
                okRounds++;
                if (passing == null) passing = r;
            } else {
                badSeq.add(firstBadId(r));
            }
        }
        try {
            if (passing != null) {
                passing.put("rounds", used);
                passing.put("okRounds", okRounds);
                if (okRounds < used) {
                    passing.put("unstable", true);
                    passing.put("verified", false);
                    addNote(passing, "复跑 " + used + " 轮仅 " + okRounds + " 轮通过（坏点："
                            + String.join("→", badSeq) + "），单轮结论有抖动");
                }
                return passing;
            }
            // 全失败：取多数坏点轮作结论，坏点漂移要显式标出来
            JSONObject base = majorityRound(all, badSeq);
            base.put("rounds", used);
            base.put("okRounds", 0);
            base.put("verified", false);
            java.util.LinkedHashSet<String> distinct = new java.util.LinkedHashSet<>(badSeq);
            if (distinct.size() > 1) {
                base.put("unstable", true);
                addNote(base, "复跑 " + used + " 轮坏点漂移：" + String.join("→", badSeq)
                        + "，取多数坏点作结论");
                JSONArray ps = base.optJSONArray("problems");
                if (ps != null) ps.put("结论不稳：复跑 " + used + " 轮坏点在 "
                        + String.join("、", distinct) + " 间漂移，取多数坏点作结论");
            }
            return base;
        } catch (Throwable t) {
            return first;
        }
    }

    /** checks 里按顺序第一个 ok=false 的 id（与报告"首个坏点"同口径）。 */
    private static String firstBadId(JSONObject r) {
        JSONArray cs = r.optJSONArray("checks");
        if (cs == null) return "";
        for (int i = 0; i < cs.length(); i++) {
            JSONObject c = cs.optJSONObject(i);
            if (c != null && !c.optBoolean("ok", false)) return c.optString("id", "");
        }
        return "";
    }

    /** 多数坏点轮：坏点出现最多的那一轮作为全失败的结论（并列取先出现）。 */
    private static JSONObject majorityRound(List<JSONObject> rounds, List<String> badSeq) {
        String modal = "";
        int best = -1;
        for (String b : badSeq) {
            int c = 0;
            for (String x : badSeq) if (x.equals(b)) c++;
            if (c > best) {
                best = c;
                modal = b;
            }
        }
        for (int i = 0; i < rounds.size() && i < badSeq.size(); i++) {
            if (badSeq.get(i).equals(modal)) return rounds.get(i);
        }
        return rounds.get(0);
    }

    /**
     * 纯搜索源验证：home 无分类/列表的聚合源（盘搜、TG搜索、珈珈搜索…）唯一
     * 入口是 searchContent，用一次真实搜索判断展示层是否可用。
     * 返回 {ok, count, vid}；ok=true 表示搜到 ≥1 条。
     */
    private static JSONObject searchValidate(String site, long deadline, BooleanSupplier cancelled) {
        JSONObject out = new JSONObject();
        try {
            CallResult sr = callTimedWithin(site, "search",
                    new JSONObject().put("wd", SEARCH_KEYWORD).put("pg", "1").toString(), deadline);
            if (!sr.ok) return failObj(out, "搜索失败：" + sr.error);
            if (sr.text.trim().isEmpty() || isErrorPayload(sr.text)) {
                return failObj(out, "搜索返回错误：" + shortText(sr.text, 120));
            }
            String t = sr.text.trim();
            JSONArray list = t.startsWith("[") ? new JSONArray(t) : new JSONObject(t).optJSONArray("list");
            int n = list == null ? 0 : list.length();
            if (n == 0) return failObj(out, "搜索无结果");
            JSONObject first = list.optJSONObject(0);
            out.put("ok", true);
            out.put("count", n);
            out.put("vid", first == null ? "" : first.optString("vod_id", ""));
            return out;
        } catch (Throwable e) {
            return failObj(out, "搜索异常：" + e);
        }
    }

    /** 与 ApiServer.isImageListUrl 同口径（manga:// / pics://）；扩展协议时两处同步。 */
    private static boolean isImageListUrl(String url) {
        if (url == null) return false;
        String t = url.trim().toLowerCase(java.util.Locale.ROOT);
        return t.startsWith("manga://") || t.startsWith("pics://");
    }

    /**
     * 图集源播放判定：manga:// / pics:// 后面是 && 分隔的图片直链（正式链路里
     * normalizePlay 折成 images 交给前端图集阅读器，parse 恒为 0）。探测按普通
     * 媒体地址走解析器会误报"解析失败"（实测 2026-12-17 抽检：lclf_py /
     * sise_image_py 等图片源全中），这里改为抽验前几张图可达。
     */
    private static JSONObject judgeImageList(JSONObject out, String rawUrl, String headerJson,
                                             long deadline, BooleanSupplier cancelled) {
        try {
            List<String> images = new ArrayList<>();
            for (String p : rawUrl.split("&&")) {
                String img = stripImageScheme(p);
                if (img.startsWith("http://") || img.startsWith("https://")) images.add(img);
            }
            if (images.isEmpty()) return failObj(out, "图集地址里没有可验证的图片直链");
            for (int i = 0; i < images.size() && i < IMAGE_CHECK_LIMIT; i++) {
                if (!stopReason(deadline, cancelled).isEmpty()) return failObj(out, "单站预算耗尽");
                JSONObject v = appProbeImage(images.get(i), headerJson, deadline);
                if (!v.optBoolean("ok", false)) {
                    return failObj(out, "应用内图集首图不可达：" + mediaReason(v, ""));
                }
            }
            out.put("ok", true);
            out.put("url", images.get(0));
            out.put("images", images.size());
            out.put("reason", "图集源：" + images.size() + " 张图，抽验前 "
                    + Math.min(images.size(), IMAGE_CHECK_LIMIT) + " 张可达");
            return out;
        } catch (Throwable t) {
            return failObj(out, "图集判定异常：" + t);
        }
    }

    // ---------------------------------------------------------------- play 判定

    /**
     * 判定一条剧集的 {@code play} 返回值能不能真的播。
     *
     * <p>顺序：play 返回 url → 需要解析就解析（与 /api/parse 同源）→
     * HTTP 可达（同 /api/line/probe 的判据）→ HLS 再验清单与首个分片。
     */
    private static JSONObject judgePlay(String site, String flag, String epUrl) {
        return judgePlay(site, flag, epUrl, 0L, () -> false);
    }

    private static JSONObject judgePlay(String site, String flag, String epUrl,
                                        long deadline, BooleanSupplier cancelled) {
        JSONObject out = new JSONObject();
        try {
            if (!stopReason(deadline, cancelled).isEmpty()) return failObj(out, "单站预算耗尽");
            CallResult pr = callTimedWithin(site, "play",
                    new JSONObject().put("flag", flag == null ? "" : flag).put("id", epUrl == null ? "" : epUrl)
                            .toString(), deadline);
            if (!pr.ok) return failObj(out, "播放接口失败：" + pr.error);
            if (!stopReason(deadline, cancelled).isEmpty()) return failObj(out, "单站预算耗尽");
            if (pr.text.trim().isEmpty()) return failObj(out, "播放接口空响应");
            if (isErrorPayload(pr.text)) return failObj(out, "播放接口错误：" + shortText(pr.text, 200));
            JSONObject pj = new JSONObject(pr.text);
            String url = pj.optString("url", "").trim();
            String header = headerText(pj);
            if (url.isEmpty()) {
                return failObj(out, "播放地址为空" + (pj.optString("msg", "").isEmpty() ? "" : "：" + pj.optString("msg", "")));
            }
            // 图集源不是媒体流：验首图可达即可，绝不能送进网页解析器。
            java.util.List<String> images = imageListFrom(pj);
            if (!images.isEmpty()) {
                if (!(images.get(0).startsWith("http://") || images.get(0).startsWith("https://"))) {
                    return failObj(out, "图集首图不是 http 地址");
                }
                JSONObject v = appProbeImage(images.get(0), header, deadline);
                if (!v.optBoolean("ok", false)) return failObj(out, mediaReason(v, "应用内首图不可达"));
                out.put("ok", true);
                out.put("kind", "images");
                out.put("count", images.size());
                out.put("url", images.get(0));
                return out;
            }
            int parse = pj.optInt("parse", 0);
            // 图集源特例：manga:// / pics:// 是图片直链列表（正式链路 normalizePlay
            // 折成 images 且 parse=0），探测丢给解析器会误报"解析失败"。
            if (isImageListUrl(url)) {
                return judgeImageList(out, url, header, deadline, cancelled);
            }
            /*
             * Guard 源的 play 返回 proxy://do=...，前端把它翻成 /proxy/<do>.mpd
             * 交给 dash.js。它不是“非 http 坏地址”，必须走同一条本地代理验，
             * 否则加密源会被误判成不能播。
             */
            if (url.toLowerCase(java.util.Locale.ROOT).startsWith("proxy://")) {
                JSONObject g = appProbeGuard(url, header, deadline);
                if (!g.optBoolean("ok", false)) {
                    return failObj(out, mediaReason(g, "加密源本地代理不可用"));
                }
                out.put("ok", true);
                out.put("kind", "guard");
                out.put("url", url);
                return out;
            }
            /*
             * 网盘聚合 js 源（GG盘/盘搜/清欢短剧/TG搜索/TRex/无名小站等）play 返回
             * {parse:0, url:网盘分享页}。分享页是 HTML，应用内 <video> 打不开，
             * 只能跳网盘客户端 —— 因此它不算“应用内可播”。先做浅层可达性把
             * “链接失效”和“链接有效但本应用不播”分开，用户才不会以为源坏了。
             */
            if (parse == 0 && isNetdiskShareUrl(url)) {
                JSONObject v = probeMediaUrlShallow(url, header, deadline);
                out.put("url", url);
                if (!v.optBoolean("ok", false)) {
                    // 链接本身失效是真坏点，不能标成“外部链接”放过去。
                    return failObj(out, "网盘分享链接不可达：" + mediaReason(v, "URL 不可达"));
                }
                out.put("kind", "netdisk");
                return failObj(out, "网盘分享链接有效，但只能在网盘应用里打开，应用内不能播放");
            }
            /*
             * rtmp/rtsp 不是“加密串”：前端交给后端 ffmpeg 转 HLS。源探测不启动
             * 转码（有副作用且吃 CPU），因此明确说“未覆盖”，不要报成解析失败。
             */
            String lowerUrl = url.toLowerCase(java.util.Locale.ROOT);
            if (lowerUrl.startsWith("rtmp:") || lowerUrl.startsWith("rtmps:")
                    || lowerUrl.startsWith("rtsp:")) {
                return failObj(out, "直播流协议（rtmp/rtsp）需要应用内转码，源探测未覆盖");
            }
            /*
             * parse=0 也可能是播放页：实测「影视 建安」的 qq 线路返回
             * {parse:0,url:"https://v.qq.com/x/cover/.../p410314lrd4.html"}。
             * 前端 needsParse() 对 .html/.shtml 也走解析；探测必须同口径，
             * 否则会把应用内能解析播放的线路误判成“网页而非媒体”。
             */
            if (parse != 0 || !isHttpUrl(url) || looksHtmlPage(url)) {
                JSONObject ps = host.parseForProbe(site, url, flag == null ? "" : flag);
                if (!stopReason(deadline, cancelled).isEmpty()) return failObj(out, "单站预算耗尽");
                if (ps == null || !ps.optBoolean("ok", false)) {
                    // 解析链自己的 msg 已带"解析失败："前缀（实测双前缀），别再叠一层
                    String msg = ps == null ? "无结果" : ps.optString("msg", "未知");
                    if (!msg.startsWith("解析失败：")) msg = "解析失败：" + msg;
                    return failObj(out, msg);
                }
                if (ps.optBoolean("fallback", false)) out.put("parseFallback", true);
                String pu = ps.optString("url", "").trim();
                if (pu.isEmpty() || !isHttpUrl(pu)) {
                    return failObj(out, "解析返回无效地址：" + shortText(pu, 80));
                }
                url = pu;
                if (!ps.optString("header", "").isEmpty()) header = ps.optString("header", "");
            }
            JSONObject v = appProbeVideo(site, url, header, deadline);
            if (!v.optBoolean("ok", false)) return failObj(out, mediaReason(v, "应用内播放不可用"));
            out.put("ok", true);
            out.put("url", url);
            out.put("via", "app");
            return out;
        } catch (Throwable t) {
            return failObj(out, "异常：" + t);
        }
    }

    // ---------------------------------------------------------------- 应用内链路

    /**
     * “能不能播”以应用页面实际使用的链路为准，而不是源站直链能不能打开。
     *
     * <p>网页播放器把 http 媒体包成 {@code /api/proxy/stream}，图集走
     * {@code /api/proxy/image}，Guard 的 {@code proxy://} 变成
     * {@code /proxy/<do>.mpd}。这些端点里有 pyrt 代理解包、hosts 映射、m3u8
     * 重写、本机 jar 分片代理、代理出口直连重试——只在应用内生效。探测直接
     * 回环调它们，才知道用户点播放后的真实结果。
     */
    private static String appBase() {
        try {
            Host h = host;
            if (h == null) return "";
            String b = h.appBase();
            if (b == null) return "";
            while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
            return b;
        } catch (Throwable t) {
            return "";
        }
    }

    private static final class AppReply {
        int code;
        String contentType = "";
        byte[] body = new byte[0];
        String error = "";
    }

    /** 回环 GET 本机后端：不跟随 302（我们的代理端点不靠重定向交付媒体）。 */
    private static AppReply appGet(String url, long deadline, String range) {
        AppReply r = new AppReply();
        HttpURLConnection c = null;
        try {
            long left = deadline > 0 ? deadline - System.currentTimeMillis() : APP_HOP_TIMEOUT_MS;
            if (left <= 0) {
                r.error = "timeout";
                return r;
            }
            int timeout = (int) Math.max(1L, Math.min(APP_HOP_TIMEOUT_MS, left));
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(timeout);
            c.setReadTimeout(timeout);
            c.setRequestMethod("GET");
            c.setRequestProperty("Accept", "*/*");
            Host h = host;
            String token = h == null ? "" : h.internalToken();
            if (token != null && !token.isEmpty()) c.setRequestProperty("X-TV-Internal", token);
            if (range != null && !range.isEmpty()) c.setRequestProperty("Range", range);
            r.code = c.getResponseCode();
            String ct = c.getContentType();
            r.contentType = ct == null ? "" : ct;
            InputStream in = null;
            try {
                in = r.code >= 400 ? c.getErrorStream() : c.getInputStream();
            } catch (Throwable ignored) {
            }
            if (in != null) r.body = readLimited(in, APP_BODY_LIMIT);
            return r;
        } catch (SocketTimeoutException te) {
            r.error = "timeout";
            return r;
        } catch (Throwable t) {
            r.error = t.getClass().getSimpleName();
            return r;
        } finally {
            if (c != null) {
                try { c.disconnect(); } catch (Throwable ignored) {}
            }
        }
    }

    /**
     * 分片先用 1 字节 Range 限制下载量；源站不认 Range（400/403/416）时再按
     * hls.js 的真实行为无 Range 取一次。只影响探测读取量，不影响结论。
     */
    private static AppReply appFetchSegment(String url, long deadline) {
        AppReply r = appGet(url, deadline, "bytes=0-1");
        if (r.code >= 200 && r.code < 300 && r.body.length > 0) return r;
        AppReply again = appGet(url, deadline, null);
        if (again.code >= 200 && again.code < 300 && again.body.length > 0) return again;
        return r;
    }

    private static byte[] readLimited(InputStream in, int max) throws IOException {
        try (InputStream src = in) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while (bo.size() < max && (n = src.read(buf)) != -1) {
                bo.write(buf, 0, Math.min(n, max - bo.size()));
            }
            return bo.toByteArray();
        }
    }

    private static String appText(byte[] body) {
        return stripBomAndTrim(new String(body == null ? new byte[0] : body, StandardCharsets.UTF_8));
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    private static String encPath(String s) {
        return enc(s).replace("+", "%20");
    }

    /** 与前端 proxyStream 同形：Referer/UA 单列，其余头塞 headers（后端仍会过黑名单）。 */
    private static String appProxyStreamUrl(String base, String site, String url, String headerJson) {
        StringBuilder sb = new StringBuilder(base).append("/api/proxy/stream?url=").append(enc(url));
        String referer = "";
        String ua = "";
        JSONObject extra = new JSONObject();
        try {
            for (Map.Entry<String, String> e : core.HeaderPass.parseHeaderMap(headerJson).entrySet()) {
                if ("referer".equalsIgnoreCase(e.getKey())) referer = e.getValue();
                else if ("user-agent".equalsIgnoreCase(e.getKey())) ua = e.getValue();
                else extra.put(e.getKey(), e.getValue());
            }
        } catch (Throwable ignored) {
        }
        if (!referer.isEmpty()) sb.append("&referer=").append(enc(referer));
        if (!ua.isEmpty()) sb.append("&ua=").append(enc(ua));
        if (extra.length() > 0) sb.append("&headers=").append(enc(extra.toString()));
        if (site != null && !site.isEmpty()) sb.append("&site=").append(enc(site));
        return sb.toString();
    }

    /** 与前端 proxyImage 同形：只有 Referer / User-Agent 两个查询参数。 */
    private static String appProxyImageUrl(String base, String url, String headerJson) {
        StringBuilder sb = new StringBuilder(base).append("/api/proxy/image?url=").append(enc(url));
        try {
            JSONObject h = headerJson == null || headerJson.isEmpty() ? null : new JSONObject(headerJson);
            String referer = h == null ? "" : h.optString("Referer", "");
            String ua = h == null ? "" : h.optString("User-Agent", "");
            if (!referer.isEmpty()) sb.append("&referer=").append(enc(referer));
            if (!ua.isEmpty()) sb.append("&ua=").append(enc(ua));
        } catch (Throwable ignored) {
        }
        return sb.toString();
    }

    /** 与前端 PlayView 的 proxy:// 映射同形：/proxy/<do>.mpd?<原查询>&__h=<header>。 */
    private static String appGuardUrl(String base, String raw, String headerJson) {
        String rest = raw.startsWith("proxy://") ? raw.substring("proxy://".length()) : "";
        String doName = "proxy";
        try {
            for (String kv : rest.split("&")) {
                int eq = kv.indexOf('=');
                if (eq <= 0) continue;
                if ("do".equals(URLDecoder.decode(kv.substring(0, eq), "UTF-8"))) {
                    String v = URLDecoder.decode(kv.substring(eq + 1), "UTF-8");
                    if (!v.isEmpty()) doName = v;
                    break;
                }
            }
        } catch (Throwable ignored) {
        }
        StringBuilder sb = new StringBuilder(base).append("/proxy/").append(encPath(doName)).append(".mpd");
        if (!rest.isEmpty()) sb.append("?").append(rest);
        if (headerJson != null && !headerJson.trim().isEmpty()) {
            sb.append(sb.indexOf("?") >= 0 ? "&" : "?").append("__h=").append(enc(headerJson));
        }
        return sb.toString();
    }

    private static String appResolve(String base, String uri) {
        if (uri == null || uri.isEmpty()) return "";
        if (isHttpUrl(uri)) return uri;
        if (uri.startsWith("/")) return base + uri;
        try {
            return new URL(new URL(base + "/"), uri).toString();
        } catch (Throwable t) {
            return "";
        }
    }

    private static void putQuiet(JSONObject o, String key, Object value) {
        try {
            o.put(key, value);
        } catch (Exception ignored) {
        }
    }

    /** play 结果的 header 可能是字符串也可能是对象；统一成 JSON 串。 */
    private static String headerText(JSONObject pj) {
        if (pj == null) return "";
        Object h = pj.opt("header");
        if (h instanceof String) return (String) h;
        if (h instanceof JSONObject) return ((JSONObject) h).toString();
        return "";
    }

    /** 应用内视频：代理返回的清单/二进制通过才算可播；分片和密钥也走同一代理。 */
    private static JSONObject appProbeVideo(String site, String url, String headerJson, long deadline) {
        JSONObject out = new JSONObject();
        String base = appBase();
        if (base.isEmpty()) {
            // 自测/未启动宿主：退回直连，生产不会走到这里（Host 由 ApiServer 注入）。
            return probeMediaUrl(url, headerJson, deadline);
        }
        String proxied = appProxyStreamUrl(base, site, url, headerJson);
        AppReply r = appGet(proxied, deadline, null);
        if (!r.error.isEmpty()) return failObj(out, "应用内代理不可用：" + r.error);
        if (r.code < 200 || r.code >= 300) {
            String msg = shortText(appText(r.body), 120);
            return failObj(out, "应用内代理返回 HTTP " + r.code + (msg.isEmpty() ? "" : "：" + msg));
        }
        if (r.body.length == 0) return failObj(out, "应用内代理空响应");
        String text = appText(r.body);
        String ct = r.contentType.toLowerCase(java.util.Locale.ROOT);
        if (text.startsWith("#EXTM3U") || ct.contains("mpegurl")) {
            JSONObject v = appVerifyHls(text, base, 0, deadline);
            if (!v.optBoolean("ok", false)) return failObj(out, "应用内" + mediaReason(v, "HLS 校验失败"));
            putQuiet(out, "ok", true);
            putQuiet(out, "reason", "应用内清单与分片可达");
            return out;
        }
        if (text.startsWith("<") && (ct.contains("dash+xml") || text.contains("<MPD"))) {
            JSONObject v = appVerifyDash(text, base, deadline);
            if (!v.optBoolean("ok", false)) return failObj(out, "应用内" + mediaReason(v, "DASH 校验失败"));
            putQuiet(out, "ok", true);
            putQuiet(out, "reason", "应用内 DASH 清单与首个分片可达");
            return out;
        }
        if (ct.startsWith("image/")) {
            return failObj(out, "应用内代理返回的是图片而非视频");
        }
        if (text.startsWith("<") || text.startsWith("{") || text.startsWith("[")
                || ct.startsWith("text/")) {
            return failObj(out, "应用内代理返回的是网页/文本而非媒体");
        }
        putQuiet(out, "ok", true);
        putQuiet(out, "reason", "应用内代理可取流（HTTP " + r.code + "）");
        return out;
    }

    /** 应用内图集：前端 <img> 实际走 /api/proxy/image；只认图片响应。 */
    private static JSONObject appProbeImage(String url, String headerJson, long deadline) {
        JSONObject out = new JSONObject();
        String base = appBase();
        if (base.isEmpty()) return probeMediaUrl(url, headerJson, deadline);
        AppReply r = appGet(appProxyImageUrl(base, url, headerJson), deadline, null);
        if (!r.error.isEmpty()) return failObj(out, "应用内图片代理不可用：" + r.error);
        if (r.code < 200 || r.code >= 300) {
            return failObj(out, "应用内图片代理返回 HTTP " + r.code);
        }
        if (r.body.length == 0) return failObj(out, "应用内图片代理空响应");
        String ct = r.contentType.toLowerCase(java.util.Locale.ROOT);
        if (!ct.startsWith("image/") && !looksImageMagic(r.body)
                && !appText(r.body).toLowerCase(java.util.Locale.ROOT).startsWith("<svg")) {
            return failObj(out, "应用内图片代理返回的不是图片");
        }
        putQuiet(out, "ok", true);
        putQuiet(out, "reason", "应用内图片代理可取图（HTTP " + r.code + "）");
        return out;
    }

    private static boolean looksImageMagic(byte[] b) {
        if (b == null || b.length < 4) return false;
        if ((b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8) return true; // JPEG
        if ((b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') return true;
        if (b[0] == 'G' && b[1] == 'I' && b[2] == 'F') return true;
        if (b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F') return true;
        if (b[0] == 'B' && b[1] == 'M') return true;
        return false;
    }

    /** Guard 源的 proxy://：验本地代理端点返回的 MPD/流，而不是把它当坏地址。 */
    private static JSONObject appProbeGuard(String raw, String headerJson, long deadline) {
        JSONObject out = new JSONObject();
        String base = appBase();
        if (base.isEmpty()) return failObj(out, "应用内本地代理未启动");
        AppReply r = appGet(appGuardUrl(base, raw, headerJson), deadline, null);
        if (!r.error.isEmpty()) return failObj(out, "加密源本地代理不可用：" + r.error);
        if (r.code < 200 || r.code >= 300) {
            String msg = shortText(appText(r.body), 160);
            return failObj(out, "加密源本地代理返回 HTTP " + r.code + (msg.isEmpty() ? "" : "：" + msg));
        }
        if (r.body.length == 0) return failObj(out, "加密源本地代理空响应");
        String text = appText(r.body);
        String ct = r.contentType.toLowerCase(java.util.Locale.ROOT);
        if (text.startsWith("#EXTM3U") || ct.contains("mpegurl")) {
            JSONObject v = appVerifyHls(text, base, 0, deadline);
            if (!v.optBoolean("ok", false)) return failObj(out, "本地代理" + mediaReason(v, "HLS 校验失败"));
            putQuiet(out, "ok", true);
            return out;
        }
        if (text.contains("<MPD") || ct.contains("dash+xml")) {
            JSONObject v = appVerifyDash(text, base, deadline);
            if (!v.optBoolean("ok", false)) return failObj(out, "本地代理" + mediaReason(v, "DASH 校验失败"));
            putQuiet(out, "ok", true);
            return out;
        }
        if (text.startsWith("<") || text.startsWith("{") || text.startsWith("[")) {
            return failObj(out, "加密源本地代理返回的不是媒体");
        }
        putQuiet(out, "ok", true);
        putQuiet(out, "reason", "加密源本地代理可取流（HTTP " + r.code + "）");
        return out;
    }

    /** HLS：master 跟一个变体；媒体清单再验首个 key/map 与首个分片。 */
    private static JSONObject appVerifyHls(String text, String base, int depth, long deadline) {
        String t = stripBomAndTrim(text);
        if (!t.startsWith("#EXTM3U")) return hlsFail("清单缺少 #EXTM3U");
        if (depth > APP_HLS_MAX_DEPTH) return hlsFail("HLS 嵌套过深");
        String[] lines = t.split("\\r?\\n");
        /*
         * master 里常有多档清晰度；只验第一档会把“第一档挂了、第二档能播”的源
         * 误判死。应用端 hls.js 也会按带宽选档，所以最多试 3 个变体。
         */
        int tried = 0;
        String last = "HLS 变体不可达";
        for (int i = 0; i < lines.length && tried < 3; i++) {
            String l = lines[i].trim();
            if (!l.startsWith("#EXT-X-STREAM-INF")) continue;
            for (int j = i + 1; j < lines.length && tried < 3; j++) {
                String v = lines[j].trim();
                if (v.isEmpty() || v.startsWith("#")) continue;
                tried++;
                String vu = appResolve(base, v);
                if (!isHttpUrl(vu)) {
                    last = "HLS 变体地址无效";
                    continue;
                }
                AppReply r = appGet(vu, deadline, null);
                if (r.code < 200 || r.code >= 300) {
                    last = "HLS 变体不可达：HTTP " + r.code;
                    continue;
                }
                if (r.body.length == 0) {
                    last = "HLS 变体空响应";
                    continue;
                }
                JSONObject sub = appVerifyHls(appText(r.body), vu, depth + 1, deadline);
                if (sub.optBoolean("ok", false)) return sub;
                last = mediaReason(sub, "HLS 变体校验失败");
            }
        }
        if (tried > 0) return hlsFail(last);
        java.util.Set<String> checked = new java.util.HashSet<>();
        int refChecks = 0;
        for (String raw : lines) {
            if (refChecks >= 2) break;
            String l = raw.trim();
            if (!l.startsWith("#EXT-X-KEY") && !l.startsWith("#EXT-X-MAP")) continue;
            int a = l.indexOf("URI=\"");
            if (a < 0) continue;
            int b = l.indexOf('"', a + 5);
            if (b <= a + 5) continue;
            String u = appResolve(base, l.substring(a + 5, b));
            if (!isHttpUrl(u)) return hlsFail("HLS 密钥/初始化地址无效");
            if (!checked.add(u)) continue;
            refChecks++;
            // hls.js 取密钥/初始化段不带 Range；带上会让部分源返回 400/416。
            AppReply r = appGet(u, deadline, null);
            if (r.code < 200 || r.code >= 300) {
                return hlsFail("HLS " + (l.startsWith("#EXT-X-KEY") ? "密钥" : "初始化段")
                        + "不可达：HTTP " + r.code);
            }
            if (r.body.length == 0) return hlsFail("HLS 密钥/初始化段空响应");
        }
        for (String raw : lines) {
            String l = raw.trim();
            if (l.isEmpty() || l.startsWith("#")) continue;
            String su = appResolve(base, l);
            if (!isHttpUrl(su)) return hlsFail("HLS 分片地址无效");
            AppReply r = appFetchSegment(su, deadline);
            if (r.code < 200 || r.code >= 300) return hlsFail("HLS 分片不可达：HTTP " + r.code);
            if (r.body.length == 0) return hlsFail("HLS 分片空响应");
            return hlsOk("清单与分片可达");
        }
        return hlsFail("清单没有可用分片");
    }

    /** DASH：应用端 dash.js 只认 BaseURL；验首个 BaseURL 真能取到字节。 */
    private static JSONObject appVerifyDash(String xml, String base, long deadline) {
        if (xml == null || !xml.contains("<MPD")) return hlsFail("不是 DASH 清单");
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("<BaseURL>([^<]+)</BaseURL>").matcher(xml);
        if (!m.find()) return hlsFail("DASH 清单没有 BaseURL");
        String u = xmlUnescape(m.group(1).trim());
        String target;
        if (u.startsWith("/api/")) {
            // Guard 的 MPD 已被 rewriteDashBaseUrls 改成本机代理路径。
            target = base + u;
        } else if (isHttpUrl(u)) {
            // 直链 MPD 的 BaseURL 是源站绝对地址；应用内 dash.js 也是直连。
            // 这里只验源站能返回字节，CORS 由浏览器决定、服务端无法代替。
            target = u;
        } else {
            return hlsFail("DASH 分片地址是相对路径，应用内解析不到");
        }
        AppReply r = appFetchSegment(target, deadline);
        if (r.code < 200 || r.code >= 300) return hlsFail("DASH 分片不可达：HTTP " + r.code);
        if (r.body.length == 0) return hlsFail("DASH 分片空响应");
        String t = appText(r.body);
        if (t.startsWith("<")) return hlsFail("DASH 分片返回的是网页");
        return hlsOk("DASH 清单与首个分片可达");
    }

    private static String xmlUnescape(String s) {
        return s.replace("&amp;", "&").replace("&lt;", "<")
                .replace("&gt;", ">").replace("&quot;", "\"")
                .replace("&apos;", "'");
    }

    private static String stripImageScheme(String raw) {
        String u = raw == null ? "" : raw.trim();
        String lower = u.toLowerCase(java.util.Locale.ROOT);
        if (lower.startsWith("manga://")) return u.substring("manga://".length()).trim();
        if (lower.startsWith("pics://")) return u.substring("pics://".length()).trim();
        return u;
    }

    /**
     * 图集协议折成图片列表。后端 normalizePlay 已经产出 images；
     * 这里再兼容一次老输出（manga:// / pics:// + &&），逐项剥协议前缀。
     */
    private static java.util.List<String> imageListFrom(JSONObject pj) {
        java.util.List<String> out = new ArrayList<>();
        try {
            JSONArray arr = pj.optJSONArray("images");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    String u = stripImageScheme(arr.optString(i, ""));
                    if (!u.isEmpty()) out.add(u);
                }
                return out;
            }
            String url = pj.optString("url", "").trim();
            if (isImageListUrl(url)) {
                for (String p : url.split("&&")) {
                    String u = stripImageScheme(p);
                    if (!u.isEmpty()) out.add(u);
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static boolean isHttpUrl(String u) {
        if (u == null) return false;
        String t = u.trim().toLowerCase(java.util.Locale.ROOT);
        return t.startsWith("http://") || t.startsWith("https://");
    }

    /** 与前端 needsParse() 的 `\.s?html?(?:[?#]|$)` 同口径：url 的 path 以 .html/.shtml 结尾。 */
    private static boolean looksHtmlPage(String url) {
        if (!isHttpUrl(url)) return false;
        try {
            String path = new URL(url).getPath();
            return path != null && path.toLowerCase(java.util.Locale.ROOT)
                    .matches(".*\\.s?html?$");
        } catch (Throwable t) {
            return false;
        }
    }

    private static JSONObject failObj(JSONObject o, String err) {
        try {
            o.put("ok", false);
            o.put("error", err);
        } catch (Exception ignored) {
        }
        return o;
    }

    /** failObj 写 error、成功写 reason；媒体预检结果统一在这取，避免失败原因被默认值覆盖。 */
    private static String mediaReason(JSONObject v, String fallback) {
        if (v == null) return fallback;
        String s = v.optString("reason", "");
        if (s.isEmpty()) s = v.optString("error", "");
        return s.isEmpty() ? fallback : s;
    }

    /**
     * 媒体 URL 预检：服务端无法确认可播时一律判失败（不再把超时/私网/非 http
     * 当“未验证 → 成功”）。手动跟随 3xx（校验每跳 http/私网/循环/次数），
     * HLS 要求清单以 #EXTM3U 开头且递归验到真实分片。
     */
    private static JSONObject probeMediaUrl(String url, String headerJson) {
        return probeMediaUrl(url, headerJson, 0L);
    }

    private static JSONObject probeMediaUrl(String url, String headerJson, long deadline) {
        JSONObject first = probeMediaUrlOnce(url, headerJson, false, deadline);
        return retryDirectOnCdnReject(first, url, headerJson, true, deadline);
    }

    private static JSONObject probeMediaUrlShallow(String url, String headerJson) {
        return probeMediaUrlShallow(url, headerJson, 0L);
    }

    private static JSONObject probeMediaUrlShallow(String url, String headerJson, long deadline) {
        JSONObject first = probeMediaUrlShallowOnce(url, headerJson, false, deadline);
        return retryDirectOnCdnReject(first, url, headerJson, false, deadline);
    }

    /**
     * 国内媒体 CDN（实测 rrcdnbfN、fengbaoN、bdzybfN、jimaoys 等系列）按出口地域拒流：
     * 走代理是 403/404（页面为 access_denied / 404.html），同一地址直连就是 200。
     * 与 CmsSource 对采集接口的「代理被拒改直连重试」同一策略：被拒码时直连再验
     * 一次，直连可达就不算源坏——备注留痕，让报告读者知道这是出口差异。
     */
    private static JSONObject retryDirectOnCdnReject(JSONObject first, String url,
                                                     String headerJson, boolean deep, long deadline) {
        if (first.optBoolean("ok", false)) return first;
        if (deadline > 0 && System.currentTimeMillis() >= deadline) return first;
        int code = first.optInt("code", 0);
        // 连接级异常（SSL 握手/建连被断，code=0）与被拒码同一策略：代理出口对采集站
        // 偶发 SSLHandshakeException/ConnectException（实测 dyttzy 整源、bfzyapi 系
        // 每轮约 2/28 集），直连就能通。只重验一次，重试的超时上限仍是
        // openMediaConn 的 URL_TIMEOUT_MS，真实超时不会被无限放大。
        boolean trigger = code == 403 || code == 404 || code == 451
                || (code == 0 && isConnLevelFailure(first));
        if (trigger
                && core.Outbound.enabled()
                && isHttpUrl(url)) {
            JSONObject second = deep ? probeMediaUrlOnce(url, headerJson, true, deadline)
                    : probeMediaUrlShallowOnce(url, headerJson, true, deadline);
            if (second.optBoolean("ok", false)) {
                try {
                    String why = code > 0 ? "代理出口被拒 " + code
                            : "代理出口连接失败（" + mediaReason(first, "") + "）";
                    second.put("reason", second.optString("reason") + "（" + why + "，直连可达）");
                } catch (Exception ignored) {
                }
                return second;
            }
        }
        return first;
    }

    /**
     * 连接级失败：代理出口 SSL 握手/建连被断。此时 HTTP code 还没拿到（code=0），
     * reason 是异常类名。
     */
    private static boolean isConnLevelFailure(JSONObject probe) {
        String reason = mediaReason(probe, "");
        return reason.startsWith("SSL") || "ConnectException".equals(reason)
                || "SocketException".equals(reason);
    }

    /**
     * 网盘分享页形态：常见网盘域 + /s/（189 是 /t/，移动云盘是 /i/）分享路径；
     * 微信云盘的分享码直接挂在 share. 域根路径下。
     */
    private static boolean isNetdiskShareUrl(String url) {
        try {
            URL u = new URL(url);
            String host = u.getHost() == null ? "" : u.getHost().toLowerCase(java.util.Locale.ROOT);
            String path = u.getPath() == null ? "" : u.getPath();
            for (String h : NETDISK_SHARE_HOSTS) {
                if (host.equals(h) || host.endsWith("." + h)) {
                    if (path.startsWith("/s/") || path.startsWith("/t/") || path.startsWith("/i/")) return true;
                    return host.startsWith("share.");
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    /** 媒体预检建连：direct=false 走统一出站代理，true 强制直连。 */
    private static HttpURLConnection openMediaConn(URL url, boolean direct, int timeout) throws IOException {
        HttpURLConnection c = direct
                ? (HttpURLConnection) url.openConnection()
                : (HttpURLConnection) core.Outbound.open(url);
        c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(timeout);
        c.setReadTimeout(timeout);
        return c;
    }

    private static final class MediaReply {
        boolean ok;
        int code;
        String contentType = "";
        byte[] body = new byte[0];
        String finalUrl = "";
        String reason = "";
    }

    private static MediaReply mediaFail(String reason) {
        MediaReply r = new MediaReply();
        r.reason = reason == null ? "" : reason;
        return r;
    }

    private static boolean isRedirect(int code) {
        return code == 301 || code == 302 || code == 303 || code == 307 || code == 308;
    }

    private static boolean mediaTargetSafe(String url) {
        if (!isHttpUrl(url)) return false;
        return UrlSafety.isSafeMediaUrl(url) || Boolean.getBoolean("tv.test.allowLoopbackCache");
    }

    /** 单次媒体 GET：手动跟 3xx，每跳校验协议/私网/循环/次数与 deadline。 */
    private static MediaReply mediaGet(String url, String headerJson, boolean direct,
                                       String range, int maxBytes, long deadline, boolean readBody) {
        String cur = url;
        java.util.Set<String> seen = new java.util.HashSet<>();
        int redirects = 0;
        while (true) {
            if (deadline > 0 && System.currentTimeMillis() >= deadline) return mediaFail("timeout");
            if (!isHttpUrl(cur)) return mediaFail("非 http 地址");
            if (!mediaTargetSafe(cur)) return mediaFail("私网 URL");
            if (!seen.add(cur)) return mediaFail("重定向循环");
            long left = deadline > 0 ? deadline - System.currentTimeMillis() : URL_TIMEOUT_MS;
            if (left <= 0) return mediaFail("timeout");
            int timeout = (int) Math.max(1L, Math.min(URL_TIMEOUT_MS, left));
            HttpURLConnection c = null;
            try {
                c = openMediaConn(new URL(cur), direct, timeout);
                c.setRequestMethod("GET");
                if (range != null) c.setRequestProperty("Range", range);
                c.setRequestProperty("Accept", "*/*");
                applyProbeHeaders(c, headerJson);
                int code = c.getResponseCode();
                if (isRedirect(code)) {
                    String loc = c.getHeaderField("Location");
                    if (loc == null || loc.trim().isEmpty()) return mediaFail("重定向缺少 Location");
                    if (++redirects > MAX_REDIRECTS) return mediaFail("重定向次数过多");
                    try {
                        cur = new URL(new URL(cur), loc.trim()).toString();
                    } catch (Exception e) {
                        return mediaFail("重定向地址无效");
                    }
                    continue;
                }
                MediaReply r = new MediaReply();
                r.code = code;
                r.finalUrl = cur;
                String ct = c.getContentType();
                r.contentType = ct == null ? "" : ct;
                if (code == 416) {
                    r.ok = true;
                    r.reason = "HTTP 416";
                    return r;
                }
                if (code < 200 || code >= 300) {
                    return mediaFail("HTTP " + code, code);
                }
                if (readBody) {
                    try {
                        r.body = readLimited(c, maxBytes);
                    } catch (SocketTimeoutException te) {
                        return mediaFail("timeout", code);
                    } catch (IOException ie) {
                        return mediaFail(ie.getClass().getSimpleName(), code);
                    }
                }
                r.ok = true;
                r.reason = "HTTP " + code;
                return r;
            } catch (SocketTimeoutException te) {
                return mediaFail("timeout");
            } catch (Exception e) {
                return mediaFail(e.getClass().getSimpleName());
            } finally {
                if (c != null) {
                    try { c.disconnect(); } catch (Exception ignored) {}
                }
            }
        }
    }

    private static MediaReply mediaFail(String reason, int code) {
        MediaReply r = mediaFail(reason);
        r.code = code;
        return r;
    }

    private static String stripBomAndTrim(String text) {
        if (text == null) return "";
        String t = text;
        if (!t.isEmpty() && t.charAt(0) == 0xFEFF) t = t.substring(1);
        int i = 0;
        while (i < t.length() && (t.charAt(i) == ' ' || t.charAt(i) == '\t'
                || t.charAt(i) == '\r' || t.charAt(i) == '\n')) i++;
        return t.substring(i).trim();
    }

    private static boolean urlLooksM3u8(String url) {
        try {
            String path = new URL(url).getPath();
            return path != null && path.toLowerCase(java.util.Locale.ROOT).endsWith(".m3u8");
        } catch (Exception e) {
            return url != null && url.toLowerCase(java.util.Locale.ROOT).contains(".m3u8");
        }
    }

    private static JSONObject probeMediaUrlOnce(String url, String headerJson, boolean direct, long deadline) {
        JSONObject out = new JSONObject();
        try {
            MediaReply r = mediaGet(url, headerJson, direct, "bytes=0-65535", 65536, deadline, true);
            if (r.code > 0) out.put("code", r.code);
            if (!r.ok) return failObj(out, r.reason);
            if (r.code == 416) {
                out.put("ok", true).put("reason", "HTTP 416");
                return out;
            }
            if (r.body.length == 0) return failObj(out, "空响应");
            String text = new String(r.body, StandardCharsets.UTF_8);
            String stripped = stripBomAndTrim(text);
            String ct = r.contentType.toLowerCase(java.util.Locale.ROOT);
            boolean looksHls = ct.contains("mpegurl") || ct.contains("m3u8")
                    || urlLooksM3u8(r.finalUrl) || urlLooksM3u8(url)
                    || stripped.startsWith("#EXTM3U");
            if (looksHls) {
                if (!stripped.startsWith("#EXTM3U")) return failObj(out, "m3u8 缺少 #EXTM3U");
                java.util.Set<String> visited = new java.util.HashSet<>();
                visited.add(r.finalUrl);
                JSONObject hv = verifyHlsText(stripped, r.finalUrl, headerJson, direct, deadline, visited, 0);
                if (!hv.optBoolean("ok", false)) return failObj(out, mediaReason(hv, "HLS 校验失败"));
                out.put("ok", true).put("reason", "HTTP " + r.code + "（HLS 清单与分片可达）");
                return out;
            }
            if (stripped.startsWith("<") || ct.contains("text/html") || ct.contains("xhtml")) {
                return failObj(out, "返回的是网页而非媒体");
            }
            if (stripped.startsWith("{") || stripped.startsWith("[") || ct.contains("json")) {
                return failObj(out, "返回的是 JSON 而非媒体");
            }
            if (ct.startsWith("text/")) {
                return failObj(out, "返回的是文本而非媒体");
            }
            out.put("ok", true).put("reason", "HTTP " + r.code);
            return out;
        } catch (Throwable t) {
            try { out.put("ok", false).put("reason", String.valueOf(t)); } catch (Exception ignored) {}
            return out;
        }
    }

    private static JSONObject probeMediaUrlShallowOnce(String url, String headerJson, boolean direct, long deadline) {
        JSONObject out = new JSONObject();
        try {
            MediaReply r = mediaGet(url, headerJson, direct, "bytes=0-1", 64, deadline, true);
            if (r.code > 0) out.put("code", r.code);
            if (!r.ok) return failObj(out, r.reason);
            if (r.code == 416) {
                out.put("ok", true).put("reason", "HTTP 416");
                return out;
            }
            if (r.body.length == 0) return failObj(out, "空响应");
            out.put("ok", true).put("reason", "HTTP " + r.code);
            return out;
        } catch (Throwable t) {
            try { out.put("ok", false).put("reason", String.valueOf(t)); } catch (Exception ignored) {}
            return out;
        }
    }

    private static JSONObject hlsResult(boolean ok, String reason) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", ok);
            o.put("reason", reason == null ? "" : reason);
        } catch (Exception ignored) {
        }
        return o;
    }

    private static JSONObject hlsOk(String reason) {
        return hlsResult(true, reason);
    }

    private static JSONObject hlsFail(String reason) {
        return hlsResult(false, reason);
    }

    /**
     * 递归校验 HLS：master 尝试最多 3 个变体，任一验到真实分片即通过；防循环/限深。
     *
     * <p>子清单抽验首/中/尾最多 3 个分片，全部可达才算可播。只验首片会漏掉
     * “清单正常、后面分片全 404”的源（实测下饭秒播默认线路：首/中/尾全 404，
     * 探针却因为只看了首片之外的 vod 而判通过）。
     */
    private static JSONObject verifyHlsText(String body, String baseUrl, String headerJson, boolean direct,
                                            long deadline, java.util.Set<String> visited, int depth) {
        String text = stripBomAndTrim(body);
        if (!text.startsWith("#EXTM3U")) return hlsFail("m3u8 缺少 #EXTM3U");
        String[] lines = text.split("\\r?\\n");
        boolean master = false;
        List<String> variants = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            String l = lines[i].trim();
            if (!l.startsWith("#EXT-X-STREAM-INF")) continue;
            master = true;
            for (int j = i + 1; j < lines.length; j++) {
                String v = lines[j].trim();
                if (v.isEmpty() || v.startsWith("#")) continue;
                variants.add(v);
                break;
            }
        }
        if (master) {
            if (depth >= HLS_MAX_DEPTH) return hlsFail("HLS 嵌套过深");
            if (variants.isEmpty()) return hlsFail("master 清单没有变体");
            String last = "HLS 变体不可达";
            int tried = 0;
            for (String raw : variants) {
                if (tried >= HLS_MAX_VARIANTS) break;
                if (deadline > 0 && System.currentTimeMillis() >= deadline) return hlsFail("timeout");
                tried++;
                String vurl;
                try {
                    vurl = new URL(new URL(baseUrl), raw).toString();
                } catch (Exception e) {
                    last = "HLS 变体地址无效";
                    continue;
                }
                if (!isHttpUrl(vurl)) {
                    last = "HLS 变体非 http 地址";
                    continue;
                }
                if (!mediaTargetSafe(vurl)) {
                    last = "HLS 变体为私网 URL";
                    continue;
                }
                if (!visited.add(vurl)) {
                    last = "HLS 循环";
                    continue;
                }
                MediaReply r = mediaGet(vurl, headerJson, direct, "bytes=0-65535", 65536, deadline, true);
                if (!r.ok) {
                    last = "HLS 变体不可达：" + r.reason;
                    continue;
                }
                if (r.body.length == 0) {
                    last = "HLS 变体空响应";
                    continue;
                }
                JSONObject sub = verifyHlsText(new String(r.body, StandardCharsets.UTF_8),
                        r.finalUrl, headerJson, direct, deadline, visited, depth + 1);
                if (sub.optBoolean("ok", false)) return hlsOk("HLS master 可播");
                last = mediaReason(sub, "HLS 变体校验失败");
            }
            return hlsFail(last);
        }
        List<String> segs = pickSegments(text, baseUrl, 3);
        if (segs.isEmpty()) return hlsFail("m3u8 没有可用分片");
        for (String s : segs) {
            if (deadline > 0 && System.currentTimeMillis() >= deadline) return hlsFail("timeout");
            JSONObject sg = probeMediaUrlShallowOnce(s, headerJson, direct, deadline);
            if (!sg.optBoolean("ok", false)) {
                return hlsFail("HLS 分片不可达：" + mediaReason(sg, ""));
            }
        }
        return hlsOk("HLS 清单与分片可达");
    }

    /** 取首/中/尾最多 max 个分片（相对解析、去重）；短清单全取。 */
    private static List<String> pickSegments(String m3u8, String baseUrl, int max) {
        List<String> all = new ArrayList<>();
        try {
            for (String raw : m3u8.split("\\r?\\n")) {
                String line = raw.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                try {
                    all.add(new URL(new URL(baseUrl), line).toString());
                } catch (Exception e) {
                    all.add(line);
                }
            }
        } catch (Throwable ignored) {
        }
        if (all.size() <= max) return all;
        List<String> picked = new ArrayList<>();
        int[] idx = {0, all.size() / 2, all.size() - 1};
        for (int i : idx) {
            String u = all.get(i);
            if (!picked.contains(u)) picked.add(u);
        }
        return picked;
    }

    /** 读响应体；超时/IO 异常必须上抛，不能吞成空 body 让上层误判成功。 */
    private static byte[] readLimited(HttpURLConnection c, int max) throws IOException {
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while (bo.size() < max && (n = in.read(buf)) != -1) {
                bo.write(buf, 0, Math.min(n, max - bo.size()));
            }
            return bo.toByteArray();
        }
    }

    /** 预检请求头：默认 UA + HeaderPass 黑名单透传（自定义头保留，危险头/换行屏蔽）。 */
    private static void applyProbeHeaders(HttpURLConnection c, String headerJson) {
        // 实测（2026-12-17 抽检）：采集站防盗链普遍要求 UA，探针不带 UA 会把能播的地址
        // 误判成 HTTP 403（天堂资源/dytt 系 5 个源）。真实播放链路在没 UA 时兜底
        // Mozilla/5.0，这里垫同一个值；play/parse 返回的 header 随后覆盖，源站专用头优先。
        c.setRequestProperty("User-Agent", "Mozilla/5.0");
        if (headerJson == null || headerJson.isEmpty()) return;
        Map<String, String> h = core.HeaderPass.parseHeaderMap(headerJson);
        for (Map.Entry<String, String> e : h.entrySet()) {
            try {
                c.setRequestProperty(e.getKey(), e.getValue());
            } catch (Throwable ignored) {
            }
        }
    }

    // ---------------------------------------------------------------- 调用与解析

    private static final class CallResult {
        final boolean ok;
        final String text;
        final String error;
        final long ms;

        CallResult(boolean ok, String text, String error, long ms) {
            this.ok = ok;
            this.text = text == null ? "" : text;
            this.error = error == null ? "" : error;
            this.ms = ms;
        }
    }

    /**
     * 带超时的 call。spider 内部没统一的 socket 超时约束（搜索也是包一层
     * FutureTask 的），不包会卡死整条探测链。走共享有界池 + callProbe，
     * 不写生产健康/慢源/熔断状态。
     */
    private static CallResult callTimed(String site, String action, String body, long timeoutMs) {
        long t0 = System.currentTimeMillis();
        if (timeoutMs <= 0) return new CallResult(false, "", "timeout", 0);
        Future<String> ft;
        try {
            ft = CALL_POOL.submit(() -> host.callProbe(site, action, body));
        } catch (RejectedExecutionException re) {
            return new CallResult(false, "", "busy", System.currentTimeMillis() - t0);
        }
        try {
            String out = ft.get(timeoutMs, TimeUnit.MILLISECONDS);
            return new CallResult(true, out, "", System.currentTimeMillis() - t0);
        } catch (TimeoutException te) {
            ft.cancel(true);
            return new CallResult(false, "", "timeout", System.currentTimeMillis() - t0);
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause() == null ? ee : ee.getCause();
            int guard = 0;
            while (cause.getCause() != null && guard++ < 5
                    && (cause instanceof java.lang.reflect.InvocationTargetException
                    || cause instanceof RuntimeException)) {
                cause = cause.getCause();
            }
            String msg = cause.getClass().getSimpleName()
                    + (cause.getMessage() == null ? "" : ": " + cause.getMessage());
            return new CallResult(false, "", msg, System.currentTimeMillis() - t0);
        } catch (InterruptedException ie) {
            ft.cancel(true);
            Thread.currentThread().interrupt();
            return new CallResult(false, "", "interrupted", System.currentTimeMillis() - t0);
        } catch (Exception e) {
            return new CallResult(false, "", e.getClass().getSimpleName(), System.currentTimeMillis() - t0);
        }
    }

    /** 单次调用受总预算约束：剩余时间不足时按剩余时间截断，耗尽直接失败。 */
    private static CallResult callTimedWithin(String site, String action, String body, long deadline) {
        long left = deadline <= 0 ? CALL_TIMEOUT_MS : deadline - System.currentTimeMillis();
        if (left <= 0) return new CallResult(false, "", "budget", 0);
        return callTimed(site, action, body, Math.min(CALL_TIMEOUT_MS, left));
    }

    private static boolean isErrorPayload(String out) {
        if (out == null) return true;
        String t = out.trim();
        if (!t.startsWith("{")) return false;
        try {
            return new JSONObject(t).optInt("code", 0) < 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static String shortText(String s, int max) {
        if (s == null) return "";
        String t = s.trim().replace('\n', ' ');
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }

    // ---------------------------------------------------------------- 剧集解析

    private static final class Ep {
        final String name;
        final String url;

        Ep(String name, String url) {
            this.name = name;
            this.url = url;
        }
    }

    private static final class Line {
        final String name;
        final List<Ep> eps = new ArrayList<>();

        Line(String name) {
            this.name = name;
        }
    }

    /**
     * 与前端 api/index.ts 的 parsePlayLines 同规则：缺 vod_play_from / url 返回空，
     * 线路数以 froms 为准（不再合成“线路N”），每行按 # 拆集、$ 拆名/址。
     */
    private static List<Line> parsePlayLines(String from, String url) {
        List<Line> out = new ArrayList<>();
        if (from == null || from.isEmpty() || url == null || url.isEmpty()) return out;
        String[] froms = from.split("\\$\\$\\$", -1);
        String[] groups = url.split("\\$\\$\\$", -1);
        for (int i = 0; i < froms.length; i++) {
            String g = i < groups.length ? groups[i] : "";
            Line ln = new Line(froms[i]);
            for (String part : g.split("#")) {
                if (part.isEmpty()) continue;
                int idx = part.indexOf('$');
                if (idx < 0) {
                    ln.eps.add(new Ep(part, part));
                } else {
                    ln.eps.add(new Ep(part.substring(0, idx), part.substring(idx + 1)));
                }
            }
            out.add(ln);
        }
        return out;
    }
}
