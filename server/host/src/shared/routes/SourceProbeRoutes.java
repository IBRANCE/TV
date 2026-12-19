package routes;

import core.DataPaths;
import core.LogBuffer;
import core.Outbound;
import core.UrlSafety;

import org.json.JSONArray;
import org.json.JSONObject;

import platform.HttpExchange;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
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
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 源探测：一次把「这个源在 TV 里到底能不能用」拆成三条件逐层验证。
 *
 * <p>条件一 <b>探活</b>：home 能不能调通（响应非空、不是 code&lt;0 的错误包、是 JSON）。
 * 条件二 <b>展示</b>：home 的 class 里有没有 tab、点 tab 的 category 有没有列表、
 * 列表项的 detail 有没有剧集（vod_play_url 能拆出集）。
 * 条件三 <b>播放</b>：每集调 play 拿到地址并验证这个地址真的能拉到内容
 * （HTTP 状态 + HLS 清单首片）。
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
    /** full 档默认最多验多少集：一集要预检媒体地址，全站逐集会把探测拖成小时级。 */
    private static final int MAX_FULL_EPISODES = 50;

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
        final long startedAt = System.currentTimeMillis();
        final List<JSONObject> results = Collections.synchronizedList(new ArrayList<JSONObject>());
        volatile int finished = 0;
        volatile boolean done = false;
        volatile boolean cancelled = false;
        volatile long endedAt = 0L;

        Task(String id, List<String> sites, String depth, int maxEpisodes, int maxItems, int rounds) {
            this.id = id;
            this.sites = sites;
            this.depth = depth;
            this.maxEpisodes = maxEpisodes;
            this.maxItems = maxItems;
            this.rounds = rounds;
        }
    }

    private static final Map<String, Task> TASKS = new ConcurrentHashMap<>();
    private static final AtomicInteger TASK_SEQ = new AtomicInteger(0);
    private static final AtomicInteger TASK_ALIVE = new AtomicInteger(0);

    /**
     * 探测专用线程池。
     *
     * <p>不能借搜索的 FANOUT（64 线程）：一次全量探测会常驻几十秒到几分钟，
     * 占满就把搜索也堵死。固定 4 线程 + 每站串行四步，慢但可控。
     */
    private static final ExecutorService PROBE_POOL = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(null, r, "meow-source-probe", 8L * 1024 * 1024);
        t.setDaemon(true);
        return t;
    });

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
        boolean async = in.optBoolean("async", targets.size() > 1);

        if (targets.isEmpty()) {
            Api.sendJson(ex, 200, new JSONObject().put("ok", true).put("results", new JSONArray())
                    .put("total", 0).put("normal", 0).put("depth", depth).toString());
            return;
        }

        if (async) {
            String id = "sp-" + System.currentTimeMillis() + "-" + TASK_SEQ.incrementAndGet();
            Task t = new Task(id, targets, depth, maxEpisodes, maxItems, rounds);
            TASKS.put(id, t);
            pruneTasks();
            PROBE_POOL.execute(() -> runTask(t));
            Api.sendJson(ex, 200, new JSONObject().put("ok", true).put("taskId", id)
                    .put("total", targets.size()).put("depth", depth).toString());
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
        try {
            for (String site : t.sites) {
                if (t.done || t.cancelled) break;
                JSONObject r = probeOneRounds(site, t.depth, t.maxEpisodes, t.maxItems, t.rounds);
                t.results.add(r);
                t.finished++;
                store(r);
            }
        } catch (Throwable e) {
            LogBuffer.warn("probe", "源探测任务 " + t.id + " 异常：" + e);
        } finally {
            t.endedAt = System.currentTimeMillis();
            t.done = true;
            LAST_AT = t.endedAt;
            LAST_DURATION_MS = t.endedAt - t.startedAt;
            saveQuietly();
            LogBuffer.info("probe", "源探测任务 " + t.id + (t.cancelled ? " 取消" : " 完成")
                    + "：" + t.finished + "/" + t.sites.size());
        }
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
            String running = "";
            for (Task t : TASKS.values()) {
                if (!t.done) {
                    running = t.id;
                    break;
                }
            }
            o.put("running", running);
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
        RESULTS.clear();
        LAST_AT = 0L;
        LAST_DURATION_MS = 0L;
        try {
            DataPaths.write(STATE_FILE, "{}");
        } catch (Throwable ignored) {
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
            out.put("ok", r.optBoolean("ok", false));
            out.put("at", r.optLong("at", 0L));
            out.put("ms", r.optLong("ms", 0L));
            out.put("depth", r.optString("depth", DEPTH_FULL));
            out.put("checks", new JSONArray());
            out.put("problems", new JSONArray());
        } catch (Exception ignored) {
        }
        return out;
    }

    private static JSONArray publicResults(JSONArray src) {
        JSONArray out = new JSONArray();
        if (src == null) return out;
        for (int i = 0; i < src.length(); i++) out.put(publicResult(src.optJSONObject(i)));
        return out;
    }

    /** 持久化（下次启动直接看上次的探测盘点，不用重跑）。 */
    private static synchronized void saveQuietly() {
        try {
            JSONObject o = new JSONObject();
            o.put("at", LAST_AT);
            o.put("durationMs", LAST_DURATION_MS);
            JSONArray arr = new JSONArray();
            // 落盘也按当前站点集合收敛：只在探测结束时写，配置此刻已加载，不会误删。
            // 否则 state 出口过滤了，文件里还留着几千条历史，下次重启又全部读回内存。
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
            res.put("checks", checks);
            res.put("problems", problems);

            // ---------- ① 探活：home ----------
            CallResult hr = callTimed(site, "home", "{}", CALL_TIMEOUT_MS);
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
                JSONObject sv = searchValidate(site);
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
                CallResult lr = callTimed(site, "category",
                        new JSONObject().put("id", firstTid).put("page", 1).toString(), CALL_TIMEOUT_MS);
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
                    JSONObject sv = searchValidate(site);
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
            CallResult dr = callTimed(site, "detail",
                    new JSONObject().put("id", firstVid).toString(), CALL_TIMEOUT_MS);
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

            // ---------- ③ 播放：sample 模式只验随机一集 ----------
            Line main = lines.get(0);
            for (Line ln : lines) if (ln.eps.size() > main.eps.size()) main = ln;
            int total = main.eps.size();
            boolean sampling = DEPTH_SAMPLE.equals(depth);
            int cap = sampling ? 1
                    : Math.min(total, maxEpisodes > 0
                            ? Math.min(maxEpisodes, MAX_FULL_EPISODES) : MAX_FULL_EPISODES);
            String capNote = (!sampling && cap < total)
                    ? "（最多验 " + cap + " 集，共 " + total + " 集）" : "";
            int start = sampling
                    ? java.util.concurrent.ThreadLocalRandom.current().nextInt(total) : 0;

            int playOk = 0;
            int playFail = 0;
            boolean parseFallback = false;
            int netdiskOk = 0;
            JSONArray failSamples = new JSONArray();
            long pt0 = System.currentTimeMillis();
            String sampledEpName = "";
            int sampledEpIndex = 0;
            String sampledEpError = "";
            for (int k = 0; k < cap; k++) {
                int i = start + k;
                String epName = main.eps.get(i).name;
                // 一个剧集有多条线路时，任一一条能播就算这一集能播（与播放器自动换线一致）。
                JSONObject got = null;
                String lastErr = "";
                for (Line ln : lines) {
                    if (i >= ln.eps.size()) continue;
                    Ep ep = ln.eps.get(i);
                    JSONObject j = judgePlay(site, ln.name, ep.url);
                    if (j.optBoolean("ok", false)) {
                        got = j;
                        if (j.optBoolean("parseFallback", false)) parseFallback = true;
                        break;
                    }
                    lastErr = j.optString("error", "未知错误");
                }
                if (sampling) {
                    sampledEpIndex = i + 1;
                    sampledEpName = epName;
                    sampledEpError = lastErr;
                }
                if (got != null) {
                    playOk++;
                    if ("netdisk".equals(got.optString("kind", ""))) netdiskOk++;
                } else {
                    playFail++;
                    if (failSamples.length() < MAX_FAIL_SAMPLES) {
                        JSONObject fs = new JSONObject();
                        fs.put("index", i + 1);
                        fs.put("name", epName);
                        fs.put("error", lastErr);
                        failSamples.put(fs);
                    }
                }
            }
            boolean playOkAll = playFail == 0;
            // 包内无服务端解析器、靠顶层表回退解析成功时结论仍算可播，但必须留痕：
            // 这类站该去补包内 parses，而不是被当成源坏。
            String fallbackNote = parseFallback ? "（包内无服务端解析器，探测回退顶层表解析验证）" : "";
            String netdiskNote = netdiskOk > 0
                    ? "（含网盘分享链接 " + netdiskOk + " 条，降级预检）" : "";
            String playDetail;
            if (sampling) {
                playDetail = playOkAll
                        ? ("抽检第 " + sampledEpIndex + " 集「" + shortText(sampledEpName, 40) + "」可播"
                        + fallbackNote + netdiskNote + capNote)
                        : ("抽检第 " + sampledEpIndex + " 集不可播：" + shortText(sampledEpError, 120));
            } else {
                playDetail = playOkAll ? (playOk + "/" + total + " 集可播" + fallbackNote + netdiskNote + capNote)
                        : (playOk + "/" + total + " 集可播，" + playFail + " 集失败");
            }
            checks.put(check("play", playOkAll, playDetail));
            if (!playOkAll) {
                if (sampling) {
                    problems.put("不能播放：抽检第 " + sampledEpIndex + " 集「"
                            + shortText(sampledEpName, 60) + "」" + shortText(sampledEpError, 120));
                } else {
                    problems.put("不能播放：" + playFail + "/" + total + " 集失败（"
                            + failSamples.optJSONObject(0).optString("name", "") + " "
                            + failSamples.optJSONObject(0).optString("error", "") + "）");
                }
            }

            JSONObject play = new JSONObject();
            play.put("total", total);
            play.put("checked", cap);
            play.put("okCount", playOk);
            play.put("failCount", playFail);
            play.put("failed", failSamples);
            play.put("ms", System.currentTimeMillis() - pt0);
            res.put("play", play);
            res.put("ok", playOkAll);
            res.put("ms", System.currentTimeMillis() - t0);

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
                res.put("ok", false);
                problems.put("探测异常：" + t);
                res.put("ms", System.currentTimeMillis() - t0);
            } catch (Throwable ignored) {
            }
        }
        return res;
    }

    /** 只有 full / sample 才计入 normal；alive/display 是浅层通过，不能冒充正常源。 */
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
     * 有分歧时结果里标 unstable/note，报告端据此把这类站当"抖动"而不是坏源。
     * 成本随 N 线性，全量盘点建议 2–3。
     */
    public static JSONObject probeOneRounds(String site, String depth, int maxEpisodes, int maxItems, int rounds) {
        int n = Math.max(1, Math.min(MAX_ROUNDS, rounds));
        JSONObject first = probeOne(site, depth, maxEpisodes, maxItems);
        if (n == 1) {
            try {
                first.put("rounds", 1);
            } catch (Exception ignored) {
            }
            return first;
        }
        List<JSONObject> all = new ArrayList<>();
        all.add(first);
        for (int i = 1; i < n; i++) all.add(probeOne(site, depth, maxEpisodes, maxItems));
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
                passing.put("rounds", n);
                passing.put("okRounds", okRounds);
                if (okRounds < n) {
                    passing.put("unstable", true);
                    passing.put("note", "复跑 " + n + " 轮仅 " + okRounds + " 轮通过（坏点："
                            + String.join("→", badSeq) + "），单轮结论有抖动");
                }
                return passing;
            }
            // 全失败：取多数坏点轮作结论，坏点漂移要显式标出来
            JSONObject base = majorityRound(all, badSeq);
            base.put("rounds", n);
            base.put("okRounds", 0);
            java.util.LinkedHashSet<String> distinct = new java.util.LinkedHashSet<>(badSeq);
            if (distinct.size() > 1) {
                base.put("unstable", true);
                base.put("note", "复跑 " + n + " 轮坏点漂移：" + String.join("→", badSeq)
                        + "，取多数坏点作结论");
                JSONArray ps = base.optJSONArray("problems");
                if (ps != null) ps.put("结论不稳：复跑 " + n + " 轮坏点在 "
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
    private static JSONObject searchValidate(String site) {
        JSONObject out = new JSONObject();
        try {
            CallResult sr = callTimed(site, "search",
                    new JSONObject().put("wd", SEARCH_KEYWORD).put("pg", "1").toString(), CALL_TIMEOUT_MS);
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
    private static JSONObject judgeImageList(JSONObject out, String rawUrl, String headerJson) {
        try {
            List<String> images = new ArrayList<>();
            for (String p : rawUrl.split("&&")) {
                String img = p.trim();
                String lower = img.toLowerCase(java.util.Locale.ROOT);
                if (lower.startsWith("manga://")) img = img.substring("manga://".length()).trim();
                else if (lower.startsWith("pics://")) img = img.substring("pics://".length()).trim();
                if (img.startsWith("http://") || img.startsWith("https://")) images.add(img);
            }
            if (images.isEmpty()) return failObj(out, "图集地址里没有可验证的图片直链");
            for (int i = 0; i < images.size() && i < IMAGE_CHECK_LIMIT; i++) {
                JSONObject v = probeMediaUrlShallow(images.get(i), headerJson);
                if (!v.optBoolean("ok", false)) {
                    return failObj(out, "图集首图不可达：" + v.optString("reason", ""));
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
        JSONObject out = new JSONObject();
        try {
            CallResult pr = callTimed(site, "play",
                    new JSONObject().put("flag", flag == null ? "" : flag).put("id", epUrl == null ? "" : epUrl)
                            .toString(), CALL_TIMEOUT_MS);
            if (!pr.ok) return failObj(out, "播放接口失败：" + pr.error);
            if (pr.text.trim().isEmpty()) return failObj(out, "播放接口空响应");
            if (isErrorPayload(pr.text)) return failObj(out, "播放接口错误：" + shortText(pr.text, 200));
            JSONObject pj = new JSONObject(pr.text);
            String url = pj.optString("url", "");
            String header = pj.optString("header", "");
            if (url.trim().isEmpty()) {
                return failObj(out, "播放地址为空" + (pj.optString("msg", "").isEmpty() ? "" : "：" + pj.optString("msg", "")));
            }
            // 图集源不是媒体流：验首图可达即可，绝不能送进网页解析器。
            java.util.List<String> images = imageListFrom(pj);
            if (!images.isEmpty()) {
                JSONObject v = probeMediaUrl(images.get(0), header);
                if (!v.optBoolean("ok", false)) return failObj(out, v.optString("reason", "首图不可达"));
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
                return judgeImageList(out, url, header);
            }
            // 网盘聚合 js 源（GG盘/盘搜/清欢短剧/TG搜索/TRex/无名小站等）play 返回
            // {parse:0, url:网盘分享页}，分享页正文是 HTML，媒体预检必然判
            // 「返回的是网页而非媒体」，这批源的 play 档结构性不可能过（实测
            // verify-js.md）。分享链接由前端调起网盘应用处理，探测降级为
            // 「链接可达且非空」判定：只做浅层可达性（Range 0-1），不读正文判媒体。
            if (parse == 0 && isNetdiskShareUrl(url)) {
                JSONObject v = probeMediaUrlShallow(url, header);
                if (!v.optBoolean("ok", false)) {
                    return failObj(out, "网盘分享链接不可达：" + v.optString("reason", "URL 不可达"));
                }
                out.put("ok", true);
                out.put("kind", "netdisk");
                out.put("url", url);
                return out;
            }
            if (parse != 0 || !(url.startsWith("http://") || url.startsWith("https://"))) {
                JSONObject ps = host.parseForProbe(site, url, flag == null ? "" : flag);
                if (ps == null || !ps.optBoolean("ok", false)) {
                    // 解析链自己的 msg 已带"解析失败："前缀（实测双前缀），别再叠一层
                    String msg = ps == null ? "无结果" : ps.optString("msg", "未知");
                    if (!msg.startsWith("解析失败：")) msg = "解析失败：" + msg;
                    return failObj(out, msg);
                }
                if (ps.optBoolean("fallback", false)) out.put("parseFallback", true);
                url = ps.optString("url", url);
                if (!ps.optString("header", "").isEmpty()) header = ps.optString("header", "");
            }
            JSONObject v = probeMediaUrl(url, header);
            if (!v.optBoolean("ok", false)) return failObj(out, v.optString("reason", "URL 不可达"));
            out.put("ok", true);
            out.put("url", url);
            return out;
        } catch (Throwable t) {
            return failObj(out, "异常：" + t);
        }
    }

    /**
     * 图集协议折成图片列表。后端 normalizePlay 已经产出 images；
     * 这里再兼容一次老输出（manga:// / pics:// + &&）。
     */
    private static java.util.List<String> imageListFrom(JSONObject pj) {
        java.util.List<String> out = new ArrayList<>();
        try {
            JSONArray arr = pj.optJSONArray("images");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    String u = arr.optString(i, "").trim();
                    if (!u.isEmpty()) out.add(u);
                }
                return out;
            }
            String url = pj.optString("url", "").trim();
            String lower = url.toLowerCase(java.util.Locale.ROOT);
            if (lower.startsWith("manga://") || lower.startsWith("pics://")) {
                for (String p : url.split("&&")) {
                    String u = p.trim();
                    if (!u.isEmpty()) out.add(u);
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static JSONObject failObj(JSONObject o, String err) {
        try {
            o.put("ok", false);
            o.put("error", err);
        } catch (Exception ignored) {
        }
        return o;
    }

    /**
     * 媒体 URL 预检。与 /api/line/probe 同判据：
     * 2xx/3xx/416 算活；超时/私网算 unknown（不判死）。
     * 另外对 HLS：读清单文本要求 #EXTM3U，并抓第一个分片确认它也能访问。
     */
    private static JSONObject probeMediaUrl(String url, String headerJson) {
        return retryDirectOnCdnReject(probeMediaUrlOnce(url, headerJson, false), url, headerJson, true);
    }

    private static JSONObject probeMediaUrlShallow(String url, String headerJson) {
        return retryDirectOnCdnReject(probeMediaUrlShallowOnce(url, headerJson, false), url, headerJson, false);
    }

    /**
     * 国内媒体 CDN（实测 rrcdnbfN、fengbaoN、bdzybfN、jimaoys 等系列）按出口地域拒流：
     * 走代理是 403/404（页面为 access_denied / 404.html），同一地址直连就是 200。
     * 与 CmsSource 对采集接口的「代理被拒改直连重试」同一策略：被拒码时直连再验
     * 一次，直连可达就不算源坏——备注留痕，让报告读者知道这是出口差异。
     */
    private static JSONObject retryDirectOnCdnReject(JSONObject first, String url,
                                                     String headerJson, boolean deep) {
        if (first.optBoolean("ok", false)) return first;
        int code = first.optInt("code", 0);
        // 连接级异常（SSL 握手/建连被断，code=0）与被拒码同一策略：代理出口对采集站
        // 偶发 SSLHandshakeException/ConnectException（实测 dyttzy 整源、bfzyapi 系
        // 每轮约 2/28 集），直连就能通。只重验一次，重试的超时上限仍是
        // openMediaConn 的 URL_TIMEOUT_MS，真实超时不会被无限放大。
        boolean trigger = code == 403 || code == 404 || code == 451
                || (code == 0 && isConnLevelFailure(first));
        if (trigger
                && core.Outbound.enabled()
                && (url.startsWith("http://") || url.startsWith("https://"))) {
            JSONObject second = deep ? probeMediaUrlOnce(url, headerJson, true)
                    : probeMediaUrlShallowOnce(url, headerJson, true);
            if (second.optBoolean("ok", false)) {
                try {
                    String why = code > 0 ? "代理出口被拒 " + code
                            : "代理出口连接失败（" + first.optString("reason", "") + "）";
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
     * reason 是异常类名（probeMediaUrlOnce 的通用 catch 分支）。
     */
    private static boolean isConnLevelFailure(JSONObject probe) {
        String reason = probe.optString("reason", "");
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
    private static HttpURLConnection openMediaConn(URL url, boolean direct) throws java.io.IOException {
        HttpURLConnection c = direct
                ? (HttpURLConnection) url.openConnection()
                : (HttpURLConnection) core.Outbound.open(url);
        c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(URL_TIMEOUT_MS);
        c.setReadTimeout(URL_TIMEOUT_MS);
        return c;
    }

    private static JSONObject probeMediaUrlOnce(String url, String headerJson, boolean direct) {
        JSONObject out = new JSONObject();
        try {
            if (!(url.startsWith("http://") || url.startsWith("https://"))) {
                out.put("ok", true).put("reason", "非 http 地址，未验证");
                return out;
            }
            if (!UrlSafety.isSafeMediaUrl(url) && !Boolean.getBoolean("meow.test.allowLoopbackCache")) {
                out.put("ok", true).put("reason", "私网 URL，未验证");
                return out;
            }
            HttpURLConnection c = null;
            try {
                c = openMediaConn(new URL(url), direct);
                c.setRequestMethod("GET");
                c.setRequestProperty("Range", "bytes=0-65535");
                c.setRequestProperty("Accept", "*/*");
                applyProbeHeaders(c, headerJson);
                int code = c.getResponseCode();
                out.put("code", code);
                boolean ok = (code >= 200 && code < 400) || code == 416;
                if (!ok) {
                    out.put("ok", false).put("reason", "HTTP " + code);
                    return out;
                }
                String ct = c.getContentType();
                byte[] body = readLimited(c, 65536);
                String text = new String(body, StandardCharsets.UTF_8);
                boolean looksHls = (ct != null && ct.toLowerCase().contains("mpegurl"))
                        || text.startsWith("#EXTM3U") || url.toLowerCase().contains(".m3u8");
                if (looksHls && text.startsWith("#EXTM3U")) {
                    String seg = firstSegment(text, url);
                    if (seg.isEmpty()) {
                        out.put("ok", false).put("reason", "m3u8 没有可用分片");
                        return out;
                    }
                    JSONObject sg = probeMediaUrlShallow(seg, headerJson);
                    if (!sg.optBoolean("ok", false)) {
                        out.put("ok", false).put("reason", "HLS 分片不可达：" + sg.optString("reason", ""));
                        return out;
                    }
                } else if (text.trim().startsWith("<")) {
                    out.put("ok", false).put("reason", "返回的是网页而非媒体");
                    return out;
                }
                out.put("ok", true).put("reason", "HTTP " + code);
                return out;
            } catch (java.net.SocketTimeoutException te) {
                // 与 line/probe 一致：超时不算死（偶尔 20% 抖动的时候不能误杀）
                out.put("ok", true).put("reason", "timeout");
                return out;
            } catch (Exception e) {
                out.put("ok", false).put("reason", e.getClass().getSimpleName());
                return out;
            } finally {
                if (c != null) {
                    try { c.disconnect(); } catch (Exception ignored) {}
                }
            }
        } catch (Throwable t) {
            try { out.put("ok", false).put("reason", String.valueOf(t)); } catch (Exception ignored) {}
            return out;
        }
    }

    private static JSONObject probeMediaUrlShallowOnce(String url, String headerJson, boolean direct) {
        JSONObject out = new JSONObject();
        HttpURLConnection c = null;
        try {
            if (!UrlSafety.isSafeMediaUrl(url) && !Boolean.getBoolean("meow.test.allowLoopbackCache")) {
                out.put("ok", true).put("reason", "私网 URL，未验证");
                return out;
            }
            c = openMediaConn(new URL(url), direct);
            c.setRequestMethod("GET");
            c.setRequestProperty("Range", "bytes=0-1");
            applyProbeHeaders(c, headerJson);
            int code = c.getResponseCode();
            out.put("code", code);
            boolean ok = (code >= 200 && code < 400) || code == 416;
            out.put("ok", ok).put("reason", "HTTP " + code);
            return out;
        } catch (java.net.SocketTimeoutException te) {
            setReason(out, true, "timeout");
            return out;
        } catch (Exception e) {
            setReason(out, false, e.getClass().getSimpleName());
            return out;
        } finally {
            if (c != null) {
                try { c.disconnect(); } catch (Exception ignored) {}
            }
        }
    }

    private static void setReason(JSONObject o, boolean ok, String reason) {
        try {
            o.put("ok", ok);
            o.put("reason", reason);
        } catch (Exception ignored) {
        }
    }

    /** 取 m3u8 第一条非注释行并相对解析。 */
    private static String firstSegment(String m3u8, String baseUrl) {
        try {
            for (String raw : m3u8.split("\r?\n")) {
                String line = raw.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                try {
                    return new URL(new URL(baseUrl), line).toString();
                } catch (Exception e) {
                    return line;
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static byte[] readLimited(HttpURLConnection c, int max) {
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while (bo.size() < max && (n = in.read(buf)) != -1) bo.write(buf, 0, Math.min(n, max - bo.size()));
            return bo.toByteArray();
        } catch (Exception e) {
            return new byte[0];
        }
    }

    /** 与 ApiServer.applyProbeHeaders 同口径（UA/Referer/Cookie/Origin/Auth/Accept）。 */
    private static void applyProbeHeaders(HttpURLConnection c, String headerJson) {
        // 实测（2026-12-17 抽检）：采集站防盗链普遍要求 UA，探针不带 UA 会把能播的地址
        // 误判成 HTTP 403（天堂资源/dytt 系 5 个源）。真实播放链路在没 UA 时兜底
        // Mozilla/5.0，这里垫同一个值；play/parse 返回的 header 随后覆盖，源站专用头优先。
        c.setRequestProperty("User-Agent", "Mozilla/5.0");
        if (headerJson == null || headerJson.isEmpty()) return;
        try {
            JSONObject h = new JSONObject(headerJson);
            java.util.Iterator<String> it = h.keys();
            while (it.hasNext()) {
                String k = it.next();
                String lower = k.toLowerCase();
                if (!(lower.equals("user-agent") || lower.equals("referer") || lower.equals("cookie")
                        || lower.equals("origin") || lower.equals("authorization") || lower.equals("accept"))) continue;
                String v = h.optString(k, "");
                if (!v.isEmpty()) c.setRequestProperty(k, v);
            }
        } catch (Exception ignored) {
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
     * FutureTask 的），不包会卡死整条探测链。
     */
    private static CallResult callTimed(String site, String action, String body, long timeoutMs) {
        long t0 = System.currentTimeMillis();
        FutureTask<String> ft = new FutureTask<>(() -> host.call(site, action, body));
        Thread th = new Thread(null, ft, "source-probe-" + action + "-" + site, 8L * 1024 * 1024);
        th.setDaemon(true);
        th.start();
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
        } catch (Exception e) {
            return new CallResult(false, "", e.getClass().getSimpleName(), System.currentTimeMillis() - t0);
        }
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

    /** 与前端 api/index.ts 的 parsePlayLines 同规则（vod_play_from / vod_play_url 三格式）。 */
    private static List<Line> parsePlayLines(String from, String url) {
        List<Line> out = new ArrayList<>();
        if (url == null || url.isEmpty()) return out;
        String[] groups = url.split("\\$\\$\\$", -1);
        String[] froms = from == null ? new String[0] : from.split("\\$\\$\\$", -1);
        int n = Math.max(groups.length, froms.length);
        for (int i = 0; i < n; i++) {
            String g = i < groups.length ? groups[i] : "";
            String[] parts = g.split("#");
            Line ln = new Line(i < froms.length && !froms[i].isEmpty() ? froms[i] : ("线路" + (i + 1)));
            for (String part : parts) {
                if (part.isEmpty()) continue;
                int idx = part.indexOf('$');
                if (idx < 0) {
                    ln.eps.add(new Ep(part, part));
                } else {
                    ln.eps.add(new Ep(part.substring(0, idx), part.substring(idx + 1)));
                }
            }
            if (!ln.eps.isEmpty()) out.add(ln);
        }
        return out;
    }
}
