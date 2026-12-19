package routes;

import platform.Headers;
import platform.HttpExchange;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * CatVod 配置域：/config.json 出口、源包下发、导入（预览/计划/任务/备份/历史）、
 * 多仓探测与多包追加。
 *
 * <p><b>为什么能干净搬出</b>（判据照 CacheRoutes/DanmakuRoutes，playbook §1）：
 * 抓取走 core.ConfigFetch（HTTP 栈由主类 bind 注入，<b>不新增第三份 fetchText</b>），
 * 配置表读盘走 core.ConfigFetch / core.DataPaths，jar 发现也在 core.ConfigFetch；
 * 域名自有的运行期状态（lastImport / importJob* / IMPORT_LOCK / 备份 / 历史 /
 * 多仓缓存 / 多包）随域迁走。
 *
 * <p><b>bind(Host) 回调解耦</b>：仍需主类持有的设施——站点注册表（重建/计数/隐私/
 * pending/jars）、导入前基线、健康表文件、错误文案、响应写法、共享突发池。
 * routes 不得 import ApiServer（机检规则）。
 *
 * <p><b>路由位置敏感</b>：/api/config/*、/config.json、/spider-latest.jar 的显式
 * equals 表项仍在 ApiServer.handleInner()，这里只放处理逻辑（AGENTS §4.3 不变）。
 */
public final class ConfigRoutes {

    private ConfigRoutes() {
    }

    /** 核心注册表向配置域暴露的最小接口（与 DanmakuRoutes.Host 同一套路）。 */
    public interface Host {
        void sendJson(HttpExchange ex, int code, String body) throws IOException;
        void applyCors(HttpExchange ex);
        void rebuildSites();
        void loadMultiInstances();
        int siteCount();
        int implementedBaselineCount();
        /** SITES 注册表的条目数（含未实现/隐私站，日志口径）。 */
        int sitesSize();
        JSONArray pendingSitesJson();
        JSONArray jarsJsonSafe();
        boolean siteHidden(String key);
        String probeKeyOf(String api, String key);
        File healthFile();
        String firstLine(String text);
        String resolveUrl(String base, String uri);
        <T> Future<T> burstSubmit(Semaphore gate, Callable<T> task);
        Future<?> burstRun(Semaphore gate, Runnable task);
        String baseUrlFor(HttpExchange ex);
        /** 脚本运行时可用性（导入结果的跳过原因说明用）。 */
        boolean scriptRuntimeUsable();
        /** 当前平台是否支持 py 源。 */
        boolean runtimeSupportsPy();
        /** py 运行时可用性。 */
        boolean pyRuntimeUsable();
        /** 脚本源判定（drpy/py 运行时）。 */
        boolean isScriptApi(String api);
    }

    private static volatile Host host;

    /** 由 ApiServer 在启动时注入一次。 */
    public static void bind(Host h) {
        host = h;
    }

    private static void sendJson(HttpExchange ex, int code, String body) throws IOException {
        host.sendJson(ex, code, body);
    }

    private static void applyCors(HttpExchange ex) {
        host.applyCors(ex);
    }

    private static void rebuildSites() {
        host.rebuildSites();
    }

    private static void loadMultiInstances() {
        host.loadMultiInstances();
    }

    private static int siteCount() {
        return host.siteCount();
    }

    private static int implementedBaselineCount() {
        return host.implementedBaselineCount();
    }

    private static int sitesSize() {
        return host.sitesSize();
    }

    private static JSONArray pendingSitesJson() {
        return host.pendingSitesJson();
    }

    private static JSONArray jarsJsonSafe() {
        return host.jarsJsonSafe();
    }

    private static boolean siteHidden(String key) {
        return host.siteHidden(key);
    }

    private static String probeKeyOf(String api, String key) {
        return host.probeKeyOf(api, key);
    }

    private static File healthFile() {
        return host.healthFile();
    }

    private static String firstLine(String text) {
        return host.firstLine(text);
    }

    private static String resolveUrl(String base, String uri) {
        return host.resolveUrl(base, uri);
    }

    private static <T> Future<T> burstSubmit(Semaphore gate, Callable<T> task) {
        return host.burstSubmit(gate, task);
    }

    private static Future<?> burstRun(Semaphore gate, Runnable task) {
        return host.burstRun(gate, task);
    }

    private static String baseUrlFor(HttpExchange ex) {
        return host.baseUrlFor(ex);
    }

    private static boolean scriptRuntimeUsable() {
        return host.scriptRuntimeUsable();
    }

    private static boolean runtimeSupportsPy() {
        return host.runtimeSupportsPy();
    }

    private static boolean pyRuntimeUsable() {
        return host.pyRuntimeUsable();
    }

    private static boolean isScriptApi(String api) {
        return host.isScriptApi(api);
    }

    private static JSONObject configTables() {
        return core.ConfigFetch.configTables();
    }

    private static void invalidateConfigTables() {
        core.ConfigFetch.invalidateConfigTables();
    }

    /** 主类 siteVisible 用：本次导入还欠一次 jar 转换时，先让配置里的站点可见。 */
    public static boolean importJarPending() {
        return importJarPending;
    }

    /** 主类 activeSourceUrl() 回退读导入历史用（配置域仍是唯一写者）。 */
    public static JSONArray importHistory() {
        return importHistoryRead();
    }

    // ---------------------------------------------------------------- 配置域状态

    private static final int IMPORT_TIMEOUT_MS = core.ConfigFetch.IMPORT_TIMEOUT_MS;

    // ------------------------------------------------- CatVod 出口（TV 端）


    /**
     * CatVod 形状的完整配置（九项）。
     *
     * <p>数据来自数据目录的 {@code config.sites.json}，刻意不读仓库里的
     * {@code reverse/artifacts/config.json}——那是逆向参照物，不进分发。
     * 文件缺席时各表输出空数组：TV 端拿到空 parses/ads 仍能播，报错就整份配置加载失败。
     */
    public static String catVodConfigJson(HttpExchange ex) throws Exception {
        JSONObject root = new JSONObject();
        String base = baseUrlFor(ex);
        String md5 = core.ConfigFetch.spiderJarMd5();
        // 拿不到 jar 就不写 md5：Fongmi 对空 md5 会走"总是下载"，比写个错的稳。
        root.put("spider", md5.isEmpty()
                ? base + "/spider-latest.jar"
                : base + "/spider-latest.jar;md5;" + md5);

        JSONObject cfg = configTables();
        root.put("sites", sitesForCatVod(cfg));
        for (String table : new String[]{"parses", "lives", "rules", "ads", "proxy", "hosts", "doh", "headers"}) {
            root.put(table, core.ConfigFetch.tableOrEmpty(cfg, table));
        }
        return root.toString();
    }

    /**
     * sites 转 CatVod 形状。
     *
     * <p>type 用配置里的原值而不是硬编码 3：type=1 是苹果CMS 直连（api 就是 http 地址），
     * 写成 3 会让 TV 端按 csp_ 类名去 jar 里找类，直接找不到而整站消失。
     * ext 原样透传——它可能是字符串也可能是对象，转成 String 会破坏 {@code {"json":...}} 这类结构。
     *
     * <p><b>为什么要补 jar 字段</b>：我们自己的 TV 端（LocalSites.importFrom）只收
     * "api 是 csp_ <b>且</b>配了 jar" 的站点，靠 jar 才能 DexClassLoader 出实现类。
     * 而 config.sites.json 里的 csp_ 站点一个 jar 都没写——它们本来是给"jar 在 classpath 上"
     * 的场景用的。不补这一字段，TV 导入结果是 {@code 已导入 0/235 站}，
     * 界面表现就是"填了地址什么都不加载"。补的是相对路径，客户端按配置地址补全。
     */
    private static JSONArray sitesForCatVod(JSONObject cfg) throws Exception {
        JSONArray out = new JSONArray();
        JSONArray arr = cfg.optJSONArray("sites");
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject s = arr.optJSONObject(i);
            if (s == null) continue;
            String api = s.optString("api", "");
            String key = s.optString("key", "");
            if (api.isEmpty() && key.isEmpty()) continue;
            // 隐私源锁定期间不从 CatVod 出口下发：这份 JSON 会被别的壳整份导走。
            // 配置里的 key 可能是中文展示名（csp_ 站），运行时 key 要从 api 推（probeKeyOf）。
            String cfgKey = key.isEmpty() ? api : key;
            if (siteHidden(cfgKey) || siteHidden(probeKeyOf(api, cfgKey))) continue;

            JSONObject o = new JSONObject();
            o.put("key", key.isEmpty() ? api : key);
            o.put("name", s.optString("name", o.optString("key")));
            o.put("type", s.optInt("type", 3));
            o.put("api", api);
            Object ext = s.opt("ext");
            if (ext != null && ext != JSONObject.NULL) o.put("ext", ext);
            // 透传这些可选字段：TV 端靠 searchable/filterable/playerType 决定是否发搜索请求、
            // 是否显示筛选、用哪个播放器。丢了表现为"能进站点但搜不到/筛选栏空"。
            for (String k : new String[]{"searchable", "filterable", "changeable", "playerType", "timeout", "jar", "style"}) {
                Object v = s.opt(k);
                if (v != null && v != JSONObject.NULL) o.put(k, v);
            }
            // csp_ 站点靠 jar 里的类才能执行；配置没写 jar 时补上我们自己的那份。
            // 相对路径由客户端按配置地址补全（LocalSites.absolutize），
            // 写死绝对地址会在"外网域名 / 内网 IP 访问同一后端"时指向错误的主机。
            if (api.startsWith("csp_") && !o.has("jar")) {
                o.put("jar", "./spider-latest.jar");
            }
            out.put(o);
        }
        return out;
    }

    /**
     * 提供 spider jar 本体。
     *
     * <p>ETag 用 md5：Fongmi 的 Download 会带 {@code If-None-Match}，命中就 304，
     * 避免每次启动重下 1.7MB。注意 ETag 必须加引号——RFC 7232 要求，不加有的客户端不认。
     */
    public static void handleSpiderJar(HttpExchange ex) throws IOException {
        // 下发 dex 形态（Android 客户端只认 classes.dex）；没有才回落到 class 版
        File f = core.ConfigFetch.findSpiderJarForClient();
        if (f == null || !f.isFile()) {
            sendJson(ex, 404, "{\"code\":-1,\"msg\":\"spider jar not found\"}");
            return;
        }
        String md5 = core.ConfigFetch.spiderJarMd5();
        String etag = "\"" + md5 + "\"";
        Headers h = ex.getResponseHeaders();

        // 必须读请求头：getResponseHeaders() 只有响应侧，在它上面读 If-None-Match 恒为 null，
        // 304 就永远不会触发。
        String inm = ex.getRequestHeaders().getFirst("If-None-Match");
        if (inm != null && !md5.isEmpty() && inm.replace("\"", "").trim().equalsIgnoreCase(md5)) {
            h.set("ETag", etag);
            h.set("Cache-Control", "public, max-age=0, must-revalidate");
            ex.sendResponseHeaders(304, -1);
            ex.close();
            return;
        }

        h.set("Content-Type", "application/java-archive");
        h.set("ETag", etag);
        h.set("Last-Modified", java.time.Instant.ofEpochMilli(f.lastModified()).toString());
        h.set("Cache-Control", "public, max-age=0, must-revalidate");
        applyCors(ex);
        // 长度给 0 = chunked，避免把 1.7MB 整个读进堆；客户端本来就按流式下载。
        ex.sendResponseHeaders(200, 0);
        try (InputStream in = new FileInputStream(f); OutputStream os = ex.getResponseBody()) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) os.write(buf, 0, n);
        }
    }

    // ------------------------------------------------- 导入外部 CatVod 配置


    /** 最近一次导入的摘要，供 GET /api/config/import 展示。 */
    private static volatile JSONObject lastImport;

    /**
     * 预览过的配置原文暂存：{url, raw, atMillis}。
     *
     * <p>预览和确认是两次请求，若都去下载同一份配置就是白等一轮
     * （公网源实测 2–10s，肥猫那种 200KB 的能到十几秒）。
     * 只留最近一次、60 秒过期、用完即弃 —— 用户改了源配置再重来
     * 也不会拿到陈旧的字节。
     */
    private static volatile String[] importPreviewSlot;

    /**
     * 计算导入计划：合并后的 sites + 给用户看的 diff。
     *
     * <p>**站点身份用 `key + api`**：同 key 同 api = 同一条（更新别名/ext），
     * 同 key 不同 api 才算冲突。只按 key 比会把 csp_ 的多实例（文件里两条都是
     * key=Bili、api=csp_Bili）误判成冲突。
     *
     * <p>两种模式：
     * <ul>
     *   <li>{@code replace}：结果就是导入的那份（现有全丢，diff 里报 removed）</li>
     *   <li>{@code merge}：现有全部保留，导入的新增/更新；冲突按 onConflict 处理
     *       （keep 留现有 / replace 用导入的 / both 另起 key#N）</li>
     * </ul>
     *
     * @return {@code {sites: 合并结果, diff: {toAdd,toUpdate,conflicts,unchanged,removed,total}}}
     */
    private static JSONObject planSites(JSONArray existing, JSONArray incoming,
                                        boolean merge, String onConflict) throws Exception {
        JSONArray toAdd = new JSONArray();
        JSONArray toUpdate = new JSONArray();
        JSONArray conflicts = new JSONArray();
        JSONArray removed = new JSONArray();
        int unchanged = 0;

        // 现有站点：保持原顺序，同时按 key 建索引（同 key 可能有 csp_ 多实例）
        java.util.List<JSONObject> result = new java.util.ArrayList<>();
        java.util.Map<String, java.util.List<JSONObject>> byKey = new java.util.LinkedHashMap<>();
        for (int i = 0; i < existing.length(); i++) {
            JSONObject s = existing.optJSONObject(i);
            if (s == null) continue;
            result.add(s);
            byKey.computeIfAbsent(s.optString("key", ""), k -> new java.util.ArrayList<>()).add(s);
        }

        for (int i = 0; i < incoming.length(); i++) {
            JSONObject in = incoming.optJSONObject(i);
            if (in == null) continue;
            String key = in.optString("key", "");
            String api = in.optString("api", "");
            java.util.List<JSONObject> olds = byKey.get(key);

            JSONObject sameApi = null;
            if (olds != null) {
                for (JSONObject o : olds) {
                    if (api.equals(o.optString("api", ""))) {
                        sameApi = o;
                        break;
                    }
                }
            }

            if (sameApi != null) {
                /*
                 * 同 key 同 api：可能是"完全一样"（重复导入同一份配置），
                 * 也可能是别名/ext 变了。前者算「不变」，后者才算「更新」——
                 * 原来一律记成 toUpdate，于是第二次预览显示成
                 * "更新 239 / 不变 239"，看着像表里有 478 条。
                 */
                JSONObject next = new JSONObject(sameApi.toString());
                next.put("name", in.optString("name", key));
                if (in.has("ext")) next.put("ext", in.opt("ext"));
                boolean changed = !next.toString().equals(sameApi.toString());
                if (changed) {
                    toUpdate.put(in);
                    if (merge) {
                        int idx = result.indexOf(sameApi);
                        result.set(idx, next);
                        java.util.List<JSONObject> slot = byKey.get(key);
                        slot.set(slot.indexOf(sameApi), next);
                    }
                } else {
                    unchanged++;
                }
                continue;
            }

            if (olds != null && !olds.isEmpty()) {
                // 同 key 不同 api = 冲突
                conflicts.put(new JSONObject()
                        .put("key", key)
                        .put("existing", olds.get(0))
                        .put("incoming", in));
                if (!merge) continue;   // replace 模式下导入的自然顶掉，不用额外处理
                if ("replace".equals(onConflict)) {
                    int idx = result.indexOf(olds.get(0));
                    result.set(idx, in);
                    java.util.List<JSONObject> slot = byKey.get(key);
                    slot.set(0, in);
                    toUpdate.put(in);
                } else if ("both".equals(onConflict)) {
                    JSONObject copy = new JSONObject(in.toString());
                    /*
                     * csp_ 站的运行时 key 取的是类名（api.substring(4)），
                     * 配置里那个 key 只是显示名 —— 两条 api 不同的 csp_ 天然
                     * 就能共存，给它编号反而会写进一个运行时不认的名字
                     * （文件里 "豆瓣#2"，跑起来却叫 FirstAid，用户对不上）。
                     * 只有非 csp_ 站才需要另起 key，它们的 key 就是运行时键。
                     */
                    if (!api.startsWith("csp_")) {
                        String nk = key + "#2";
                        for (int n = 2; byKey.containsKey(nk); n++) nk = key + "#" + (n + 1);
                        copy.put("key", nk);
                        java.util.List<JSONObject> one = new java.util.ArrayList<>();
                        one.add(copy);
                        byKey.put(nk, one);
                    }
                    result.add(copy);
                    toAdd.put(copy);
                }
                // keep：什么都不做（保留现有）
                continue;
            }

            // 全新站点
            toAdd.put(in);
            if (merge) {
                result.add(in);
                java.util.List<JSONObject> one = new java.util.ArrayList<>();
                one.add(in);
                byKey.put(key, one);
            }
        }

        JSONArray finalSites = new JSONArray();
        if (merge) {
            for (JSONObject s : result) finalSites.put(s);
        } else {
            // replace：结果就是导入的那份；顺手报出"现有的哪些会消失"
            java.util.Set<String> incomingKeys = new java.util.HashSet<>();
            for (int i = 0; i < incoming.length(); i++) {
                JSONObject s = incoming.optJSONObject(i);
                if (s != null) incomingKeys.add(s.optString("key", ""));
            }
            for (String k : byKey.keySet()) {
                if (!incomingKeys.contains(k)) removed.put(k);
            }
            for (int i = 0; i < incoming.length(); i++) {
                JSONObject s = incoming.optJSONObject(i);
                if (s != null) finalSites.put(s);
            }
        }

        JSONObject diff = new JSONObject()
                .put("toAdd", toAdd)
                .put("toUpdate", toUpdate)
                .put("conflicts", conflicts)
                .put("unchanged", unchanged)
                .put("removed", removed)
                .put("total", finalSites.length());
        return new JSONObject().put("sites", finalSites).put("diff", diff);
    }

    /**
     * 站点表的**运行时**键集合（把 csp_ 多实例展开成 #2/#3）。
     *
     * <p>必须复刻 {@link #loadMultiInstances()} 的编号规则：site-health.json
     * 按运行时 key 存，文件里两条 key=Bili 在健康表里是 Bili / Bili#2。
     * 只按文件 key 比会把"导入后 Bili#2 消失"漏报。
     */
    private static java.util.Set<String> runtimeKeys(JSONArray sites) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        java.util.Map<String, Integer> seenCsp = new java.util.HashMap<>();
        java.util.Map<String, Integer> seenOther = new java.util.HashMap<>();
        for (int i = 0; i < sites.length(); i++) {
            JSONObject s = sites.optJSONObject(i);
            if (s == null) continue;
            String api = s.optString("api", "");
            String key = s.optString("key", "");
            if (api.isEmpty() || key.isEmpty()) continue;
            if (api.startsWith("csp_")) {
                String cls = api.substring(4);
                int n = seenCsp.merge(cls, 1, Integer::sum);
                out.add(n == 1 ? cls : cls + "#" + n);
            } else {
                int n = seenOther.merge(key, 1, Integer::sum);
                out.add(n == 1 ? key : key + "#" + n);
            }
        }
        return out;
    }

    /** site-health.json 里有健康记录的站点 key（结构：{sites:{key:{...}}}）。 */
    private static java.util.Set<String> healthRecordKeys() {
        java.util.Set<String> out = new java.util.HashSet<>();
        try {
            File f = core.DataPaths.file("site-health.json");
            if (!f.isFile()) return out;
            String txt = new String(java.nio.file.Files.readAllBytes(f.toPath()),
                    StandardCharsets.UTF_8);
            JSONObject sites = new JSONObject(txt).optJSONObject("sites");
            if (sites != null) {
                // org.json 没有 keySet()，只能用 keys() 迭代
                java.util.Iterator<String> it = sites.keys();
                while (it.hasNext()) out.add(it.next());
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /**
     * 这次导入会让哪些站点的健康/停用状态失效。
     *
     * <p>只在**站点从表里消失**时才算失效：保留下来的站 key 不变，状态继续有效。
     * 用户手动停用的站如果被换掉，下次它又"活"过来重新参与搜索，
     * 而界面上没有任何提示 —— 所以要提前告诉他。
     */
    private static JSONArray healthLostKeys(JSONArray before, JSONArray after) {
        JSONArray out = new JSONArray();
        try {
            java.util.Set<String> gone = runtimeKeys(before);
            gone.removeAll(runtimeKeys(after));
            if (gone.isEmpty()) return out;
            java.util.Set<String> withRecord = healthRecordKeys();
            for (String k : gone) {
                if (withRecord.contains(k)) out.put(k);
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /** 运行时 key → api（与 runtimeKeys 同一套 #n 编号规则）。 */
    private static java.util.Map<String, String> runtimeKeyApis(JSONArray sites) {
        java.util.Map<String, String> out = new java.util.HashMap<>();
        java.util.Map<String, Integer> seenCsp = new java.util.HashMap<>();
        java.util.Map<String, Integer> seenOther = new java.util.HashMap<>();
        for (int i = 0; i < sites.length(); i++) {
            JSONObject s = sites.optJSONObject(i);
            if (s == null) continue;
            String key = s.optString("key", "");
            String api = s.optString("api", "");
            String rk;
            if (api.startsWith("csp_")) {
                int n = seenCsp.merge(key, 1, Integer::sum);
                rk = n == 1 ? key : key + "#" + n;
            } else {
                int n = seenOther.merge(key, 1, Integer::sum);
                rk = n == 1 ? key : key + "#" + n;
            }
            out.put(rk, api);
        }
        return out;
    }

    /**
     * 站点 key 还在、但 api 已经换了：旧的停用/健康记录不该继续压着新站。
     *
     * <p>同 key 同 api 的站原样保留（用户停用的继续停用）——这是 #7 的口径：
     * 只在 api 变化时清记录，避免"换了源还沿用旧结论"。
     */
    private static void pruneHealthForChangedApi(JSONArray before, JSONArray after) {
        try {
            java.util.Map<String, String> prev = runtimeKeyApis(before);
            java.util.Map<String, String> next = runtimeKeyApis(after);
            java.util.Set<String> changed = new java.util.HashSet<>();
            for (java.util.Map.Entry<String, String> e : next.entrySet()) {
                String old = prev.get(e.getKey());
                if (old != null && !old.equals(e.getValue())) changed.add(e.getKey());
            }
            pruneHealthKeys(changed);
        } catch (Throwable ignored) {
        }
    }

    /** 从 site-health.json 里删掉这些 key 的记录（不存在就什么都不做）。 */
    private static void pruneHealthKeys(java.util.Set<String> keys) {
        if (keys == null || keys.isEmpty()) return;
        try {
            File f = healthFile();
            if (!f.isFile() || f.length() == 0) return;
            String txt = new String(java.nio.file.Files.readAllBytes(f.toPath()),
                    StandardCharsets.UTF_8);
            JSONObject root = new JSONObject(txt);
            JSONObject sites = root.optJSONObject("sites");
            if (sites == null) return;
            boolean dirty = false;
            for (String k : keys) {
                if (sites.has(k)) {
                    sites.remove(k);
                    dirty = true;
                }
            }
            if (dirty) core.DataPaths.write("site-health.json", root.toString());
        } catch (Throwable ignored) {
        }
    }


    /** 串行化「写配置文件 + 重建站点表」这一段，见 handleConfigImport 里的说明。 */
    private static final Object IMPORT_LOCK = core.ConfigFetch.IMPORT_LOCK;

    /**
     * 后台导入的状态：idle | running | done | error。
     *
     * <p>只允许一个导入在跑（再点一次就返回 already，前端继续轮询同一份结果）。
     * 读写在 HTTP 线程与导入线程之间跨线程，所以是 volatile；状态本身只是
     * 一个枚举串，不需要加锁读。
     */
    private static volatile String importJobState = "idle";
    private static volatile long importJobStartedAt;

    /**
     * 最近一次后台任务的类型与结果：preview（读取预览）| import（确认导入）。
     *
     * <p>为什么单独存：预览以前是同步 POST，慢源下 WKWebView/网关先断开 →
     * Broken pipe（2026-12-09 真机报障「点读取完全没反应」）。改成后台任务后，
     * 轮询 GET 必须能拿到**预览**的结果；但不能覆盖 lastImport —— 那份是
     * "上次导入"摘要（设置页挂载时回显），被一次预览冲掉会让用户以为没导入过。
     */
    private static volatile String importJobKind = "";
    private static volatile JSONObject lastJobResult;

    /**
     * 后台导入当前在做什么（读配置 / 下载并转换源 jar / 写入配置）。
     *
     * <p>为什么要有：iOS 的 Zero 解释执行下，dex2jar 一次 1~2 分钟。只报
     * 「已 90 秒」用户不知道卡在哪；报出阶段至少能区分"网络慢"和"在转换"。
     */
    private static volatile String importJobPhase = "";

    /**
     * 端上还有一次「配置里的 dex jar 正在（或等待）转换」。
     *
     * <p>延迟转换（2026-11-24）：后台导入先把站点表落盘、立即回成功，jar 转换
     * 在同一个后台线程里继续。这段窗口里类还没加载，但站点**不能从列表里消失**
     * ——否则用户看到"导入成功但 0 站"。所以 {@link #siteImplemented} 在这个
     * 标志为真时，对配置里声明过的站点直接放行（真正调用失败时由报错兜底）。
     */
    private static volatile boolean importJarPending;

    /** 延迟转换用的配置基址（相对 jar 地址要按它补全）。 */
    private static volatile String importJobConfigBase = "";

    /** 导入前的配置快照文件名（只留一份，语义是"撤销上一次导入"）。 */
    private static final String CONFIG_BACKUP = "config.sites.json.bak";

    /**
     * 起一个后台导入线程并立刻返回。
     *
     * <p>内部复用同一个 {@link #handleConfigImport(HttpExchange)}：给它一个
     * {@link core.MemoryExchange} 当交换对象，响应写进内存缓冲区，再由本方法
     * 解析成 {@code lastImport}。这样导入逻辑只有一份，不存在"后台版"与
     * "同步版"行为漂移。
     *
     * @return 给客户端的应答：{@code {ok:true, pending:true}}，已有导入在跑时
     *         额外带 {@code already:true}
     */
    private static String startImportJob(String body) throws Exception {
        /*
         * 去掉 background 标记再进后台。
         *
         * 不去掉会自己调自己：handleConfigImport 读到 background=true 又转回
         * 本方法，看到状态是 running 就回 {pending:true, already:true} ——
         * 外层把它当成"成功"，state 变 done 而一样都没导入（实测踩到）。
         */
        String jobBody = body;
        boolean previewJob = false;
        try {
            JSONObject jb = new JSONObject(body);
            // dryRun 的任务是"读取预览"，结果进 lastJobResult，不碰 lastImport
            previewJob = jb.optBoolean("dryRun", false);
            jb.remove("background");
            /*
             * 标记"这批由后台线程处理"：handleConfigImport 看到它就把 jar 转换
             * 推迟到写盘之后（先让用户拿到站点表，转换在后台继续，界面显示
             * "转换中"）。同步客户端（CI / 老前端）不带这个标记，仍然一次做完。
             */
            jb.put("_deferred", true);
            jobBody = jb.toString();
        } catch (Exception ignored) {
            // body 不是 JSON：交给 handleConfigImport 报 400
        }
        final String effectiveBody = jobBody;
        final boolean isPreviewJob = previewJob;
        synchronized (IMPORT_LOCK) {
            if ("running".equals(importJobState)) {
                return new JSONObject().put("ok", true).put("pending", true)
                        .put("already", true).toString();
            }
            importJobState = "running";
            importJobKind = isPreviewJob ? "preview" : "import";
            importJobStartedAt = System.currentTimeMillis();
            importJobPhase = isPreviewJob ? "读取配置" : "读取配置";
        }
        Thread worker = new Thread(() -> {
            core.MemoryExchange mx = new core.MemoryExchange("/api/config/import", "POST", effectiveBody);
            try {
                handleConfigImport(mx);
                if (mx.responseCode() == 202) {
                    // 兜底：真进了"又开始一个后台任务"的死循环，别把它当成功
                    importJobState = "error";
                    JSONObject err = new JSONObject().put("ok", false)
                            .put("msg", "后台导入没有执行（background 标记未被清除）");
                    if (isPreviewJob) lastJobResult = err; else lastImport = err;
                    return;
                }
                JSONObject res = mx.responseJson();
                if (res == null) {
                    res = new JSONObject().put("ok", false)
                            .put("msg", "导入线程没有产出 JSON 响应（HTTP " + mx.responseCode() + "）");
                }
                /*
                 * 成功路径里 handleConfigImport 已经把 lastImport 设成完整结果；
                 * 失败路径（4xx/5xx）的响应体就是错误对象，也要让 GET 读得到。
                 * 预览任务一律进 lastJobResult：它没有 imported 字段，
                 * 不能覆盖"上次导入"摘要（设置页挂载时回显那份）。
                 */
                if (isPreviewJob) lastJobResult = res;
                else if (!res.optBoolean("ok")) lastImport = res;
                if (res.optBoolean("ok") && res.optBoolean("deferred")) {
                    // 站点表已经落盘；转换继续在**同一个后台线程**里跑完
                    importJobState = "converting";
                    runDeferredConversion();
                } else {
                    importJobState = res.optBoolean("ok") ? "done" : "error";
                }
                if (!res.optBoolean("ok")) {
                    platform.Bridge.log("[import] background failed: " + res.optString("msg", ""));
                }
            } catch (Throwable err) {
                importJobState = "error";
                try {
                    JSONObject e = new JSONObject().put("ok", false).put("msg", String.valueOf(err));
                    if (isPreviewJob) lastJobResult = e; else lastImport = e;
                } catch (Exception ignored) {
                    // org.json 的 put 声明了受检异常；这里已经在错误路径上，别再抛
                }
                platform.Bridge.log("[import] background threw: " + err);
            }
        }, "meow-import");
        worker.setDaemon(true);
        worker.start();
        return new JSONObject().put("ok", true).put("pending", true).toString();
    }

    /** 待转换标记文件：`<data>/import-jar.pending`（内容 = 配置基址）。 */
    private static java.io.File jarPendingMarker() {
        try {
            return core.DataPaths.file("import-jar.pending");
        } catch (Throwable t) {
            return null;
        }
    }

    private static void writeJarPendingMarker(String base) {
        java.io.File f = jarPendingMarker();
        if (f == null) return;
        try {
            java.nio.file.Files.write(f.toPath(),
                    String.valueOf(base == null ? "" : base)
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
        }
    }

    private static void clearJarPendingMarker() {
        java.io.File f = jarPendingMarker();
        if (f != null) f.delete();
    }

    /**
     * 延迟转换：把 config 里的 dex jar 转成 class 并挂回去。
     *
     * <p>为什么要延迟（2026-11-24 用户点单）：iOS 端内 dex2jar 一次 1~2 分钟。
     * 导入先把站点表落盘、立刻回成功，用户马上能用直连站/原生站；jar 站在转换
     * 完成后自动变得可用（转换窗口内站点不会从列表消失，见 importJarPending）。
     *
     * <p>转换失败不回滚配置：站点声明还在，重新导入（转换缓存命中）即可；
     * 状态里带 error + 原文，前端能看见。
     */
    private static void runDeferredConversion() {
        String base = importJobConfigBase == null ? "" : importJobConfigBase;
        importJobPhase = "转换源 jar（后台，1~2 分钟）";
        importJarPending = true;
        long t0 = System.currentTimeMillis();
        try {
            JSONObject d2j;
            synchronized (IMPORT_LOCK) {
                JSONObject cfg = core.ConfigFetch.loadConfigSites();
                d2j = core.Dex2Jvm.rewrite(cfg, base);
                if (!core.DataPaths.write("config.sites.json", cfg.toString())) {
                    throw new java.io.IOException("cannot write config.sites.json");
                }
                invalidateConfigTables();
                core.Jars.reload();
                rebuildSites();
            }
            d2j.put("ms", System.currentTimeMillis() - t0);
            importJarPending = false;
            clearJarPendingMarker();
            JSONObject cur = lastImport == null ? new JSONObject() : new JSONObject(lastImport.toString());
            cur.put("dex2jvm", d2j);
            lastImport = cur;
            importJobState = "done";
            importJobPhase = "完成";
            System.out.println("[import] deferred conversion done in "
                    + (System.currentTimeMillis() - t0) + "ms");
            core.LogBuffer.info("dex2jvm", "deferred done: " + d2j);
        } catch (Throwable t) {
            importJobState = "error";
            importJarPending = false;
            clearJarPendingMarker();
            try {
                JSONObject cur = lastImport == null ? new JSONObject() : new JSONObject(lastImport.toString());
                cur.put("ok", false);
                cur.put("imported", true);
                cur.put("msg", "源 jar 转换失败：" + t);
                lastImport = cur;
            } catch (Exception ignored) {
                // org.json 的 put 声明了受检异常；错误路径上别再抛
            }
            platform.Bridge.log("[import] deferred conversion failed: " + t);
        }
    }

    /**
     * 上次跑到一半的延迟转换（App 被杀 / 崩溃）→ 启动后接着做。
     *
     * <p>判据是标记文件：只在「确实有配置写进去了、jar 还没转完」时存在。
     * 转完（成功或失败）都会删掉，所以正常启动不会多打一次转包。
     */
    public static void resumePendingJarConversion() {
        if (!core.Jars.isJvm()) return;
        java.io.File marker = jarPendingMarker();
        if (marker == null || !marker.isFile()) return;
        String base = "";
        try {
            base = new String(java.nio.file.Files.readAllBytes(marker.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8).trim();
        } catch (Throwable ignored) {
        }
        importJobConfigBase = base;
        importJobState = "converting";
        importJarPending = true;
        importJobPhase = "转换源 jar（上次未完成）";
        Thread t = new Thread(ConfigRoutes::runDeferredConversion, "meow-import-resume");
        t.setDaemon(true);
        t.start();
        System.out.println("[import] resume pending jar conversion");
    }

    /**
     * 把当前 config.sites.json 存成备份。
     *
     * <p>当前文件不存在（全新安装）时什么都不做：那说明没有"旧配置"可保护，
     * 写一个空备份反而会让「恢复」按钮看起来可用、点了却清空一切。
     */
    private static void backupConfigBeforeImport() {
        try {
            java.io.File cur = core.DataPaths.file("config.sites.json");
            if (!cur.isFile() || cur.length() == 0) return;
            java.nio.file.Files.copy(cur.toPath(),
                    core.DataPaths.file(CONFIG_BACKUP).toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (Throwable t) {
            // 备份失败不能挡住导入本身（用户明确点了"导入"），但要留痕
            System.out.println("[config] 备份失败: " + t);
        }
    }

    /** 备份是否存在 + 什么时候备的 + 里面有多少站，供前端决定要不要显示「恢复」。 */
    private static JSONObject configBackupInfo() {
        JSONObject no = new JSONObject();
        try {
            no.put("exists", false);
        } catch (Throwable ignored) {
        }
        try {
            java.io.File f = core.DataPaths.file(CONFIG_BACKUP);
            if (!f.isFile() || f.length() == 0) return no;
            int sites = 0;
            try {
                JSONArray a = new JSONObject(new String(
                        java.nio.file.Files.readAllBytes(f.toPath()),
                        StandardCharsets.UTF_8)).optJSONArray("sites");
                if (a != null) sites = a.length();
            } catch (Exception ignored) {
            }
            JSONObject out = new JSONObject();
            out.put("exists", true);
            out.put("at", f.lastModified());
            out.put("bytes", f.length());
            out.put("sites", sites);
            return out;
        } catch (Throwable t) {
            return no;
        }
    }

    /** 把备份文件覆盖回 config.sites.json 并重建站点表。 */
    private static boolean restoreConfigBackup() {
        try {
            java.io.File bak = core.DataPaths.file(CONFIG_BACKUP);
            if (!bak.isFile() || bak.length() == 0) return false;
            String txt = new String(java.nio.file.Files.readAllBytes(bak.toPath()),
                    StandardCharsets.UTF_8);
            // 先解析一次：坏掉的备份写回去等于把配置弄没
            new JSONObject(txt);
            synchronized (IMPORT_LOCK) {
                if (!core.DataPaths.write("config.sites.json", txt)) return false;
                invalidateConfigTables();
                rebuildSites();
            }
            return true;
        } catch (Throwable t) {
            System.out.println("[config] 恢复备份失败: " + t);
            return false;
        }
    }

    /**
     * 从配置里移除一个站点（内置站删不到：它们不在 config.sites.json 里）。
     *
     * <p>传入运行时 key（可能是 Bili#2）时按 base key 删整站 —— 多实例来自
     * 同一份配置条目，没法只删其中一个。
     *
     * @return 实际移除的配置条目数；0 = 没找到 / 写盘失败
     */
    private static int removeConfigSite(String rawKey) {
        try {
            String baseKey = rawKey.replaceAll("#\\d+$", "");
            synchronized (IMPORT_LOCK) {
                JSONObject cfg = core.ConfigFetch.loadConfigSites();
                JSONArray sites = cfg.optJSONArray("sites");
                if (sites == null || sites.length() == 0) return 0;
                JSONArray out = new JSONArray();
                int removed = 0;
                for (int i = 0; i < sites.length(); i++) {
                    JSONObject s = sites.optJSONObject(i);
                    if (s == null) continue;
                    /*
                     * 设置页下发的是**运行时 key**（csp_ 站 = api 类名，如 EmbyGuard），
                     * 配置里存的 key 是装饰名（Emby / 花卷）——两套 key 必须都认，
                     * 否则对 csp 站点「移除」永远 404（实测 2026-12-17 DIY 系 5 站全中）。
                     * 与 siteVisible / 探测同一套映射（probeKeyOf）。
                     */
                    String cfgKey = s.optString("key", "");
                    if (baseKey.equals(cfgKey)
                            || baseKey.equals(probeKeyOf(s.optString("api", ""), cfgKey))) {
                        removed++;
                        continue;
                    }
                    out.put(s);
                }
                if (removed == 0) return 0;
                backupConfigBeforeImport();
                java.util.Set<String> gone = runtimeKeys(sites);
                gone.removeAll(runtimeKeys(out));
                cfg.put("sites", out);
                if (!core.DataPaths.write("config.sites.json", cfg.toString())) return 0;
                pruneHealthKeys(gone);
                invalidateConfigTables();
                rebuildSites();
                return removed;
            }
        } catch (Throwable t) {
            System.out.println("[config] 移除站点失败: " + t);
            return 0;
        }
    }

    /**
     * jar 内所有顶层 spider 类名（不含 {@code $} 内部类）。
     *
     * <p>读取 jar 条目而不是硬编码类名：写死的名单一旦换 jar 就失效，
     * 而"api 里的 csp_X 在不在 jar 里"这个判断正是导入时跳过的依据。
     * 读不到（jar 不在 classpath）时返回 null，调用方据此退化为"试加载"。
     */
    private static java.util.Set<String> jarSpiderClasses() {
        File f = core.ConfigFetch.findSpiderJar();
        if (f == null) return null;
        try (java.util.jar.JarFile jf = new java.util.jar.JarFile(f)) {
            java.util.Set<String> out = new java.util.HashSet<>();
            String prefix = "com/github/catvod/spider/";
            java.util.Enumeration<java.util.jar.JarEntry> en = jf.entries();
            while (en.hasMoreElements()) {
                String n = en.nextElement().getName();
                if (!n.startsWith(prefix) || !n.endsWith(".class")) continue;
                String cls = n.substring(prefix.length(), n.length() - 6);
                // 只要顶层类：内部类名里带 $，路径里还有 / 的是别的子包
                if (cls.indexOf('/') >= 0 || cls.indexOf('$') >= 0) continue;
                out.add(cls);
            }
            return out;
        } catch (Throwable t) {
            System.out.println("[import] jar entries unreadable: " + t);
            core.LogBuffer.warn("import", "jar entries unreadable: " + t);
            return null;
        }
    }

    /** 类名是否真的能被加载（jar 条目存在 ≠ 能实例化，但用来判断"有没有这个类"够了）。 */
    private static boolean spiderClassPresent(String cls, java.util.Set<String> fromJar) {
        if (fromJar != null) return fromJar.contains(cls);
        try {
            platform.Bridge.loadClass("com.github.catvod.spider." + cls);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 导入历史：最近成功导入过的配置地址。
     *
     * <p>为什么落盘而不是只留内存里的 {@code lastImport}：输入框里只有
     * "最后粘贴的那一条"，多仓切仓/换源之后想回到上一条地址就得重新找。
     * 历史文件重启后仍在，前端用一个历史按钮回填。
     */
    private static final String IMPORT_HISTORY = "config.import.history.json";
    /** 最多留 20 条：足够回溯，文件也不会大 */
    private static final int IMPORT_HISTORY_MAX = 20;

    /** 读历史（不存在/坏了都当空表，调用方不必判空）。 */
    private static JSONArray importHistoryRead() {
        try {
            java.io.File f = core.DataPaths.file(IMPORT_HISTORY);
            if (!f.isFile() || f.length() == 0) return new JSONArray();
            String s = new String(java.nio.file.Files.readAllBytes(f.toPath()),
                    StandardCharsets.UTF_8);
            if (s.trim().isEmpty()) return new JSONArray();
            JSONArray a = new JSONObject(s).optJSONArray("entries");
            return a == null ? new JSONArray() : a;
        } catch (Throwable t) {
            return new JSONArray();
        }
    }

    /** 历史表 JSON 文本（拼装失败也回一个合法空表，前端不必判错）。 */
    private static String importHistoryJson() {
        try {
            JSONArray src = importHistoryRead();
            // 「使用中」判据：配置里记的 _activeUrl（导入时写、恢复备份时随备份恢复）。
            String active = configTables().optString("_activeUrl", "");
            JSONArray entries = new JSONArray();
            for (int i = 0; i < src.length(); i++) {
                JSONObject e = src.optJSONObject(i);
                if (e == null) continue;
                JSONObject o = new JSONObject(e.toString());
                if (!active.isEmpty()) {
                    o.put("active", active.equals(e.optString("url", "")));
                }
                entries.put(o);
            }
            return new JSONObject().put("ok", true).put("entries", entries).toString();
        } catch (Throwable t) {
            return "{\"ok\":true,\"entries\":[]}";
        }
    }

    /**
     * 删除一条导入历史（2026-12-07 用户反馈：历史面板没有删除入口）。
     *
     * <p>只重写 config.import.history.json；当前配置与 config.sites.json.bak
     * 都不动——删历史不等于回滚配置。url 不传/没命中时 removed=0，调用方
     * （前端）据此提示；文件坏了当空表处理，与读路径同口径。
     */
    private static String importHistoryRemove(String url) {
        try {
            if (url == null || url.trim().isEmpty()) {
                return new JSONObject().put("ok", false).put("removed", 0)
                        .put("msg", "缺少 url 参数").toString();
            }
            JSONArray old = importHistoryRead();
            JSONArray out = new JSONArray();
            int removed = 0;
            for (int i = 0; i < old.length(); i++) {
                JSONObject e = old.optJSONObject(i);
                if (e == null) continue;
                if (url.equals(e.optString("url", ""))) {
                    removed++;
                    continue;
                }
                out.put(e);
            }
            if (removed > 0) {
                core.DataPaths.write(IMPORT_HISTORY,
                        new JSONObject().put("entries", out).toString());
            }
            return new JSONObject().put("ok", true).put("removed", removed)
                    .put("entries", out).toString();
        } catch (Throwable t) {
            // 这份 org.json 的 JSONException 是受检异常，catch 里再 new JSONObject()
            // 会连锁报错——用 quote 拼字符串，与 importHistoryJson 的兜底同口径。
            return "{\"ok\":false,\"removed\":0,\"msg\":"
                    + JSONObject.quote("删除失败：" + t.getMessage()) + "}";
        }
    }

    /**
     * 记一条导入历史：同 URL 去重并提到最前（用户想找的总是最近那条）。
     *
     * <p>不因为写失败影响导入结果 —— 历史是便利功能，失败只是少一条记录。
     */
    private static void recordImportHistory(String url, int sites, int total, String mode) {
        if (url == null || url.trim().isEmpty()) return;
        try {
            JSONArray old = importHistoryRead();
            JSONArray out = new JSONArray();
            out.put(new JSONObject()
                    .put("url", url)
                    .put("at", System.currentTimeMillis())
                    .put("sites", sites)
                    .put("total", total)
                    .put("mode", mode == null ? "" : mode));
            for (int i = 0; i < old.length() && out.length() < IMPORT_HISTORY_MAX; i++) {
                JSONObject e = old.optJSONObject(i);
                if (e == null) continue;
                // 同地址只留最新那条（时间/站数都是这次导入的结果）
                if (url.equals(e.optString("url", ""))) continue;
                out.put(e);
            }
            core.DataPaths.write(IMPORT_HISTORY,
                    new JSONObject().put("entries", out).toString());
        } catch (Throwable ignored) {
        }
    }

    /**
     * 导入的地址是否已经不属于缓存里那份多仓。
     *
     * <p>判据：地址既不是索引本身、也不在仓列表里。命中说明用户换成了别的源，
     * 再摆出"当前仓：脚本源"是误导（那个仓早就不生效了）。
     */
    private static boolean depotForeign(String importedUrl) {
        JSONObject c = depotCacheRead();
        if (c == null || importedUrl == null || importedUrl.trim().isEmpty()) return false;
        if (sameRepoUrl(importedUrl, c.optString("index", ""))) return false;
        JSONArray entries = c.optJSONArray("entries");
        if (entries != null) {
            for (int i = 0; i < entries.length(); i++) {
                JSONObject e = entries.optJSONObject(i);
                if (e != null && sameRepoUrl(importedUrl, e.optString("url", ""))) return false;
            }
        }
        return true;
    }

    /**
     * 两份仓地址是不是同一个仓。
     *
     * <p>为什么需要：导入时 {@code appendTvPath} 会把根地址补成 {@code /tv}
     * （用户填 {@code http://x.com}、配置实际在 {@code /tv}），而多仓索引里
     * 存的是原地址。直接字符串比较会把"同一个仓"判成"换了别的源"——
     * 切完仓多仓列表就整块消失（2026-12-04 用户报障）。
     * 比较时忽略查询串、尾斜杠、主机名大小写，并把 `/tv` 后缀视为等价。
     */
    private static boolean sameRepoUrl(String a, String b) {
        String x = repoKey(a);
        String y = repoKey(b);
        if (x.isEmpty() || y.isEmpty()) return false;
        if (x.equals(y)) return true;
        return x.equals(y + "/tv") || y.equals(x + "/tv");
    }

    /**
     * 仓地址归一化：IDN 转 punycode、scheme/host 小写、去查询串/尾斜杠。
     *
     * <p>★ IDN 这一步是必须的（2026-12-04 实测）：索引里写的是
     * {@code http://肥猫.net/tv}，导入时 {@code idnUrl()} 会把它转成
     * {@code http://xn--z7x900a.net/tv} 落进 active。不转就直接字符串比较，
     * 同一个仓会被判成两个 —— 切完仓多仓列表立刻 disappears（用户报障）。
     */
    private static String repoKey(String url) {
        if (url == null) return "";
        String s = core.ConfigText.idnUrl(url.trim());
        if (s.isEmpty()) return "";
        try {
            java.net.URI u = java.net.URI.create(s);
            String host = u.getHost();
            if (host != null) {
                String path = u.getPath() == null ? "" : u.getPath();
                while (path.endsWith("/")) path = path.substring(0, path.length() - 1);
                int port = u.getPort();
                String scheme = u.getScheme() == null
                        ? "http" : u.getScheme().toLowerCase(java.util.Locale.ROOT);
                return scheme + "://" + host.toLowerCase(java.util.Locale.ROOT)
                        + (port > 0 ? ":" + port : "") + path;
            }
        } catch (Throwable ignored) {
        }
        int q = s.indexOf('?');
        if (q > 0) s = s.substring(0, q);
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    /**
     * 标记"缓存里的仓列表已经不代表当前配置"。
     *
     * <p>为什么落成缓存字段而不是每次现算：用户**重新探测**就是在主动要这份列表，
     * 那时要能重新显示（探测时写 false）。现算的话刷新页面又会被藏起来，
     * 用户会觉得"我刚探过，怎么又没了"。
     */
    private static void depotMarkDetached(boolean detached) {
        try {
            JSONObject c = depotCacheRead();
            if (c == null) return;
            c.put("detached", detached);
            depotCacheWrite(c);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 探测多仓索引：列出每个仓能不能用、有多少站我们**真的能加载**。
     *
     * <p><b>为什么做这个</b>：多仓索引（{@code {"urls":[{url,name}]}}）里十几个仓
     * 质量差异极大 —— 实测同一份索引里，有的仓 96 个 csp_ 站点全部能在我们的 jar 里
     * 找到对应类，有的仓 71 个里只有 8 个能对应上（其余是 CandyMuj 系列、网盘分享类，
     * jar 里根本没有这些类）。不带这一层判断就让用户随便挑，他很可能挑到一个
     * 导入后"站点数很多但全是跳过"的仓，然后以为功能坏了。
     *
     * <p><b>为什么不发搜索请求</b>：只判断"结构上能不能用"（可达 + JSON 合法 +
     * jar 里有这个类）。真正发一次搜索要十几秒乘以十几个仓，用户等不起；
     * 而且今天能搜不代表明天能搜，探测的目的只是筛掉明显不可用的。
     *
     * <p><b>只读</b>：不写 data 目录、不动运行时站点表。用户选定之后才走
     * /api/config/import。
     *
     * <p>POST body：{@code {"url":"<索引地址>"}}，返回
     * {@code {ok, entries:[{name,url,ok,error,sites,csp,inJar,reason}]}}。
     */
    public static void handleConfigDepot(HttpExchange ex) throws Exception {
        /*
         * GET = 读缓存（不传 url）：重启后设置页仍能列出已知仓库，不用重新探测。
         * 探测结果落 config.depot.json，带探测时间；超过 24h 标 stale（不自动删）。
         */
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            JSONObject c = depotCacheRead();
            JSONObject out = new JSONObject().put("ok", true);
            if (c == null) {
                out.put("cached", false).put("entries", new JSONArray());
            } else {
                long at = c.optLong("probedAt", 0);
                out.put("cached", true)
                        .put("index", c.optString("index", ""))
                        .put("active", c.optString("active", ""))
                        // 当前仓的展示名：扫码页没法做 IDN 归一化，由后端算好
                        .put("activeName", depotActiveName(
                                c.optJSONArray("entries"), c.optString("active", "")))
                        .put("probedAt", at)
                        // 已经换成别的源了：列表留着但前端不摆出来（见 depotMarkDetached）
                        .put("detached", c.optBoolean("detached", false))
                        .put("stale", at > 0 && System.currentTimeMillis() - at > 24 * 3600_000L)
                        .put("entries", c.optJSONArray("entries") == null
                                ? new JSONArray() : c.optJSONArray("entries"));
            }
            sendJson(ex, 200, out.toString());
            return;
        }
        String body = Api.read(ex.getRequestBody());
        JSONObject in;
        try {
            in = body == null || body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
        } catch (Exception e) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"bad json body\"}");
            return;
        }
        String url = in.optString("url", "").trim();
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"url must be http(s)\"}");
            return;
        }
        final List<String> proxies = core.ConfigFetch.proxiesFromBody(in);
        String raw = core.ConfigFetch.fetchTextAccel(url, IMPORT_TIMEOUT_MS, proxies);
        if (raw == null || raw.trim().isEmpty()) {
            sendJson(ex, 502, "{\"code\":-1,\"msg\":\"fetch failed: " + url + "\"}");
            return;
        }
        JSONObject doc;
        try {
            doc = core.ConfigText.parseJsonLoose(raw);
        } catch (Exception e) {
            // 同上：JSONException 的 message 可能带整段二进制响应体
            sendJson(ex, 400, "{\"code\":-1,\"msg\":" + JSONObject.quote(
                    friendlyProbeError(e)) + "}");
            return;
        }
        JSONArray urls = doc.optJSONArray("urls");
        if (urls == null || urls.length() == 0) {
            /*
             * 不是多仓：它自己就是一份配置。直接回一条 entry，
             * 前端不必为"单仓地址"和"多仓索引"写两套流程。
             */
            /*
             * single=true：告诉前端"这是单仓配置，不是多仓索引"。
             * 前端据此不把它显示成"1 个仓的列表"、也不覆盖多仓缓存 ——
             * 否则用户探测完单仓，重启后列表又变回真多仓，前后端对不上
             * （2026-12-07 用户报"探测的内容还会显示/对不上"）。
             */
            sendJson(ex, 200, new JSONObject().put("ok", true).put("single", true)
                    .put("entries", new JSONArray().put(
                            probeOneRepo("当前地址", url, doc, proxies))).toString());
            return;
        }

        java.util.Set<String> jarClasses = jarSpiderClasses();
        final java.util.Set<String> known = jarClasses;
        // 并发探：十几个仓串行要一分多钟（每个都可能连不上、要等到超时）
        java.util.List<java.util.concurrent.Future<JSONObject>> futures = new ArrayList<>();
        java.util.List<String> names = new ArrayList<>();
        java.util.List<String> targets = new ArrayList<>();
        for (int i = 0; i < urls.length(); i++) {
            String[] repo = core.ConfigFetch.repoOf(urls, i, url);
            if (repo == null) continue;
            names.add(repo[0]);
            targets.add(repo[1]);
        }
        final JSONArray out = new JSONArray();
        /*
         * 并发度与等待预算（2026-12-04 实测修正）。
         *
         * 原来池子 6 线程 + 一个全局 deadline（15s + 8s）：16 个仓要分三轮，
         * 前两轮各吃满 15s 就把总预算耗尽，后面 8 个仓全被判 timeout ——
         * 前端显示成 8 行「? / timeout」（用户报的"乱码"就是这个）。
         * 现在每个仓有自己的等待上限，总预算按批次数算（ceil(n/并发) × 每批上限），
         * 只用来兜住整个池子卡死，不再一刀切掐掉排队中的仓。
         */
        final int workers = Math.max(1, Math.min(8, targets.size()));
        final long perRepoWait = IMPORT_TIMEOUT_MS + 6_000L;
        // 用一个独立的小池子做限流并发，不用 FANOUT：探测是 IO 等待型，
        // 扔进 FANOUT 会跟正在跑的搜索抢线程（那个池子只有 cores*2）。
        java.util.concurrent.Semaphore gate = new java.util.concurrent.Semaphore(workers);
        try {
            for (int i = 0; i < targets.size(); i++) {
                final String nm = names.get(i);
                final String uu = targets.get(i);
                futures.add(burstSubmit(gate, () -> probeOneRepo(nm, uu, null, proxies)));
            }
            long deadline = System.currentTimeMillis()
                    + ((targets.size() + workers - 1L) / workers) * perRepoWait;
            for (int i = 0; i < futures.size(); i++) {
                java.util.concurrent.Future<JSONObject> f = futures.get(i);
                long left = deadline - System.currentTimeMillis();
                JSONObject o;
                try {
                    if (left <= 0) throw new java.util.concurrent.TimeoutException();
                    o = f.get(left, TimeUnit.MILLISECONDS);
                } catch (Exception e) {
                    // 名字在提交前就已知：超时也要带上，不能显示成「?」
                    o = new JSONObject()
                            .put("name", names.get(i))
                            .put("url", targets.get(i))
                            .put("ok", false)
                            .put("timeout", true)
                            .put("error", "响应太慢（超过 " + (perRepoWait / 1000) + " 秒），稍后重试");
                    try {
                        f.cancel(true);
                    } catch (Exception ignored) {
                    }
                }
                try {
                    out.put(o);
                } catch (Throwable ignored) {
                }
            }
        } finally {
            // 共享 BURST_POOL，不需要 shutdownNow
        }
        // 按"能用的站数"降序：用户最可能直接选第一个
        JSONArray sorted = new JSONArray();
        List<JSONObject> list = new ArrayList<>();
        for (int i = 0; i < out.length(); i++) list.add(out.optJSONObject(i));
        list.removeIf(java.util.Objects::isNull);
        list.sort((a, b) -> Integer.compare(
                b.optInt("inJar", 0) * 1000 + (b.optBoolean("ok") ? 1 : 0),
                a.optInt("inJar", 0) * 1000 + (a.optBoolean("ok") ? 1 : 0)));
        for (JSONObject j : list) sorted.put(j);
        /*
         * 落盘（#多仓）：仓库列表 + 探测时间 + 当前仓。Fongmi 把每个仓存成
         * Config 行、切仓直接选；我们这里等价地存一份索引清单，重启后
         * 设置页直接列出来，不必重新探测。
         */
        JSONObject old = depotCacheRead();
        String active = "";
        if (old != null && url.equals(old.optString("index", ""))) {
            active = old.optString("active", "");
        }
        JSONObject cache = new JSONObject()
                .put("index", url)
                .put("probedAt", System.currentTimeMillis())
                .put("active", active)
                // 重新探测 = 用户主动要这份列表，之前的"已切走"标记作废
                .put("detached", false)
                .put("entries", sorted);
        depotCacheWrite(cache);
        sendJson(ex, 200, new JSONObject().put("ok", true)
                .put("index", url).put("active", active).put("probedAt", cache.optLong("probedAt"))
                .put("activeName", depotActiveName(sorted, active))
                .put("detached", false)
                .put("entries", sorted).toString());
    }

    // ---------------------------------------------------------------- 多仓缓存

    private static final String DEPOT_CACHE = "config.depot.json";

    /** 读多仓缓存（不存在/坏了都返回 null，调用方按"没有"处理）。 */
    private static JSONObject depotCacheRead() {
        try {
            java.io.File f = core.DataPaths.file(DEPOT_CACHE);
            if (!f.isFile() || f.length() == 0) return null;
            String s = new String(java.nio.file.Files.readAllBytes(f.toPath()),
                    StandardCharsets.UTF_8);
            return s.trim().isEmpty() ? null : new JSONObject(s);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 同步 Park 源脚本：{base}/index.json 列文件名，逐个拉到 {appData}/park-sources。
     *
     * <p>与 jar 下载同一套语义（源服务提供、客户端落盘、重导即更新），
     * 不引入第二套分发机制。单个文件失败跳过，不阻断导入。
     */
    private static int syncParkSources(String base, List<String> proxies) {
        int ok = 0;
        try {
            String b = base.trim().replaceAll("/$", "");
            String idx = core.ConfigFetch.fetchTextAccel(b + "/index.json", 15000, proxies);
            if (idx == null || idx.trim().isEmpty()) return 0;
            JSONArray files = new JSONArray(idx);
            java.io.File dir = core.DataPaths.file("park-sources");
            if (!dir.isDirectory() && !dir.mkdirs()) return 0;
            java.util.List<String> names = new ArrayList<>();
            for (int i = 0; i < files.length(); i++) {
                String name = files.optString(i, "").trim();
                // 只接受 <key>.js 与 sources.json：文件名白名单，防路径穿越
                boolean isJs = name.matches("[a-z0-9_-]+\\.js");
                if (!isJs && !"sources.json".equals(name)) continue;
                names.add(name);
            }
            if (names.isEmpty()) return 0;
            /*
             * 并发下载：84 个脚本串行 × 每个等超时 = 导入卡几分钟（实测 iOS）。
             *
             * 超时压到 3s：直连被墙时快速失败切 proxies（GitHub 加速），
             * 不再每个先白等 10s；8 线程把墙钟再压到 1/8。
             */
            final int workers = Math.min(8, names.size());
            java.util.concurrent.Semaphore gate = new java.util.concurrent.Semaphore(workers);
            java.util.List<Future<Integer>> tasks = new ArrayList<>();
            for (String name : names) {
                tasks.add(burstSubmit(gate, () -> {
                    String txt = core.ConfigFetch.fetchTextAccel(b + "/" + name, 3000, proxies);
                    if (txt == null || txt.trim().isEmpty()) return 0;
                    if (name.endsWith(".js") && !txt.contains("Park.register")) return 0;
                    java.nio.file.Files.write(new java.io.File(dir, name).toPath(),
                            txt.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    return 1;
                }));
            }
            for (Future<Integer> t : tasks) {
                try {
                    ok += t.get(1, TimeUnit.SECONDS);
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable t) {
            core.LogBuffer.warn("import", "park-sources 同步失败：" + t);
        }
        return ok;
    }

    /**
     * 同步 HGhubX v1 源包：{base}/index.json 列包文件名，逐个拉到 {appData}/hgx-sources。
     *
     * <p>与 Park 同一套语义（源服务提供、客户端落盘、重导即更新）。差别是这里
     * 会先校验包结构：schemaVersion=1、manifest.id 与文件名一致、apiVersion="1"、
     * runtime 为 quickjs/inline、code 非空且 ≤2 MiB。校验失败只跳过该包并记日志
     * —— 一个坏包不应该让整次导入失败。
     *
     * <p>同 id 覆盖：源镜像上文件名就是 id，落盘直接覆盖（版本比较交给源镜像
     * 维护者；客户端按"最后一次导入的镜像"为准，避免两套版本判定规则）。
     */
    private static int syncHgxSources(String base, List<String> proxies) {
        int ok = 0;
        try {
            String b = base.trim().replaceAll("/$", "");
            String idx = core.ConfigFetch.fetchTextAccel(b + "/index.json", 15000, proxies);
            if (idx == null || idx.trim().isEmpty()) return 0;
            JSONArray files = new JSONArray(idx);
            java.io.File dir = core.DataPaths.file("hgx-sources");
            if (!dir.isDirectory() && !dir.mkdirs()) return 0;
            for (int i = 0; i < files.length(); i++) {
                String name = files.optString(i, "").trim();
                // 文件名白名单：<id>.json，id 允许反向域名（点/下划线/连字符）
                if (!name.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}\\.json")) continue;
                String txt = core.ConfigFetch.fetchTextAccel(b + "/" + name, 20000, proxies);
                if (txt == null || txt.trim().isEmpty()) continue;
                String id = name.substring(0, name.length() - 5);
                String bad = hgxPackProblem(id, txt);
                if (bad != null) {
                    core.LogBuffer.warn("import", "hgx 包 " + name + " 跳过：" + bad);
                    continue;
                }
                java.nio.file.Files.write(new java.io.File(dir, name).toPath(),
                        txt.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                ok++;
            }
        } catch (Throwable t) {
            core.LogBuffer.warn("import", "hgx-sources 同步失败：" + t);
        }
        return ok;
    }

    /** 校验一个 HGhubX v1 包；返回 null 表示可用，否则是跳过原因。 */
    private static String hgxPackProblem(String id, String text) {
        try {
            JSONObject doc = new JSONObject(text);
            if (doc.optInt("schemaVersion", 0) != 1) return "schemaVersion 不是 1";
            JSONObject m = doc.optJSONObject("manifest");
            if (m == null) return "缺少 manifest";
            if (!id.equals(m.optString("id", ""))) return "manifest.id 与文件名不一致";
            if (!"1".equals(m.optString("apiVersion", ""))) return "apiVersion 不是 \"1\"";
            JSONObject rt = m.optJSONObject("runtime");
            if (rt == null || !"quickjs".equals(rt.optString("kind", ""))) return "runtime.kind 不是 quickjs";
            String entry = rt.optString("entry", "inline");
            if (!"inline".equals(entry)) return "runtime.entry 不是 inline";
            String code = doc.optString("code", "");
            if (code.trim().isEmpty()) return "缺少内联 code";
            if (code.getBytes(StandardCharsets.UTF_8).length > 2 * 1024 * 1024) return "code 超过 2MiB";
            JSONObject net = m.optJSONObject("network");
            if (net != null && "browser".equals(net.optString("mode", ""))) {
                return "需要浏览器取页（browserFetch），当前不可用";
            }
            if (code.contains("browserFetch")) return "需要浏览器取页（browserFetch），当前不可用";
            return null;
        } catch (Throwable t) {
            return "解析失败：" + t;
        }
    }

    /** 原子写缓存：先写 .tmp 再改名，避免半份 JSON 把列表读坏。 */
    private static void depotCacheWrite(JSONObject o) {        try {
            java.io.File f = core.DataPaths.file(DEPOT_CACHE);
            java.io.File dir = f.getParentFile();
            if (dir != null && !dir.isDirectory()) dir.mkdirs();
            java.io.File tmp = new java.io.File(f.getAbsolutePath() + ".tmp");
            java.nio.file.Files.write(tmp.toPath(),
                    o.toString().getBytes(StandardCharsets.UTF_8));
            java.nio.file.Files.move(tmp.toPath(), f.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 记录"当前使用的是哪个仓"。导入成功时调用（#多仓）。
     *
     * <p>只更新已有缓存：用户直接粘一个普通配置地址时不能凭空造出"多仓列表"。
     * 导入索引时若还没有缓存，则按索引里的仓列表建一份最小清单（无探测数据）。
     */
    private static void depotRemember(String importedUrl, boolean isDepot, String activeUrl,
                                      JSONArray repos) {
        try {
            JSONObject c = depotCacheRead();
            if (isDepot) {
                if (c == null) c = new JSONObject();
                // 归一化比较：`/tv` 自动补全、尾斜杠都不能把"同一份索引"判成新索引，
                // 否则每次导入都会把已探测的仓列表重置成"未探测"
                boolean sameIndex = sameRepoUrl(importedUrl, c.optString("index", ""));
                c.put("index", importedUrl);
                if (!sameIndex || c.optJSONArray("entries") == null) {
                    JSONArray entries = new JSONArray();
                    if (repos != null) {
                        for (int i = 0; i < repos.length(); i++) {
                            JSONObject r = repos.optJSONObject(i);
                            if (r == null) continue;
                            entries.put(new JSONObject()
                                    .put("name", r.optString("name", ""))
                                    .put("url", r.optString("url", "")));
                        }
                    }
                    c.put("entries", entries).put("probedAt", 0);
                }
                c.put("active", activeUrl == null ? "" : activeUrl);
                depotCacheWrite(c);
                return;
            }
            if (c == null) return;
            JSONArray entries = c.optJSONArray("entries");
            if (entries == null) return;
            for (int i = 0; i < entries.length(); i++) {
                JSONObject e = entries.optJSONObject(i);
                if (e != null && sameRepoUrl(importedUrl, e.optString("url", ""))) {
                    c.put("active", e.optString("url", importedUrl));
                    depotCacheWrite(c);
                    return;
                }
            }
        } catch (Throwable ignored) {
        }
    }


    /**
     * 当前仓的展示名（entries + active → name）。
     *
     * <p>为什么要后端算：扫码页是手写 ES5，做不了 IDN / 尾斜杠归一化，
     * 直接比较中文域名与 punycode 会判不出"当前仓"。
     */
    private static String depotActiveName(JSONArray entries, String active) {
        if (entries == null || active == null || active.trim().isEmpty()) return "";
        for (int i = 0; i < entries.length(); i++) {
            JSONObject e = entries.optJSONObject(i);
            if (e == null) continue;
            if (sameRepoUrl(active, e.optString("url", ""))) return e.optString("name", "");
        }
        return "";
    }

    /**
     * 探一个仓。{@code preloaded} 非空时用它（省一次重复拉取）。
     *
     * <p>返回的 {@code inJar} 是"这个仓里有多少 csp_ 站点在我们的 jar 里有对应类"，
     * 这是判断"导入后能不能真用"的核心指标——站点数再大，类加载不到也是跳过。
     */
    private static JSONObject probeOneRepo(String name, String url, JSONObject preloaded, List<String> proxies) {
        JSONObject o = new JSONObject();
        try {
            o.put("name", name);
            o.put("url", url);
            /*
             * 本地包条目（2026-12-07 肥猫多仓）：file:///TVBox/... 与
             * clan://localhost/... 是「影视仓/Fongmi 衍生版」的本地协议，
             * 依赖设备上预先放好的本地包目录。它们不是网络仓，
             * 报「连不上」会误导；这里明确说是本地包、当前构建不支持。
             */
            String lowerUrl = url == null ? "" : url.trim().toLowerCase(Locale.ROOT);
            if (lowerUrl.startsWith("file://") || lowerUrl.startsWith("clan://")) {
                o.put("ok", false).put("local", true)
                        .put("error", "本地包条目（需设备上放好本地包；TV 暂不支持这种协议）");
                return o;
            }
            JSONObject doc = preloaded;
            if (doc == null) {
                String raw = core.ConfigFetch.fetchTextAccel(url, IMPORT_TIMEOUT_MS, proxies);
                if (raw == null || raw.trim().isEmpty()) {
                    o.put("ok", false).put("error", "连不上这个仓（可能已失效或被网络拦截）");
                    return o;
                }
                doc = core.ConfigText.parseJsonLoose(raw);
            }
            /*
             * 再套一层：仓里也可能又是多仓（嵌套索引）。这里只跟一层，
             * 与 import 的处理保持一致 —— 深挖三层以上没有实际收益，
             * 而每一层都是一个可能卡住的网络请求。
             */
            JSONArray nested = doc.optJSONArray("urls");
            if (nested != null && nested.length() > 0) {
                String[] r0 = core.ConfigFetch.repoOf(nested, 0, url);
                String uu = r0 == null ? "" : r0[1];
                if (uu.isEmpty()) {
                    o.put("ok", false).put("error", "索引里没有可用地址");
                    return o;
                }
                String raw2 = core.ConfigFetch.fetchTextAccel(uu, IMPORT_TIMEOUT_MS, proxies);
                if (raw2 == null || raw2.trim().isEmpty()) {
                    o.put("ok", false).put("error", "这个仓里面的地址也连不上");
                    return o;
                }
                doc = core.ConfigText.parseJsonLoose(raw2);
                o.put("nested", nested.length());
            }
            JSONArray sites = doc.optJSONArray("sites");
            if (sites == null) {
                o.put("ok", false).put("error", "没有 sites 数组");
                return o;
            }
            /*
             * 这个仓是否自带顶层源包。
             *
             * ★ 决定了下面「本机源包缺类」该怎么措辞（2026-12-07 用户报障）：
             *   inJar 是拿**本机当前**的 jar 算的，饭太硬/王二小这类仓的站点全在
             *   它自己的 spider 里，于是显示「只能用很少几站 / 一个都加载不了」，
             *   读起来像"仓坏了"，其实切过去会换成它自带的源包。
             *   但不能反过来许诺"切过去就全能用"——加密壳（Guard）在 PC 的
             *   amd64 JVM 上仍会失败，真正结论以导入后的 jars 结果为准。
             */
            boolean ownSpider = !doc.optString("spider", "").trim().isEmpty()
                    || !doc.optString("spiderJvm", "").trim().isEmpty();
            o.put("ownSpider", ownSpider);
            java.util.Set<String> known = jarSpiderClasses();
            int csp = 0, inJar = 0, dir = 0, script = 0, scriptPy = 0;
            for (int i = 0; i < sites.length(); i++) {
                JSONObject s = sites.optJSONObject(i);
                if (s == null) continue;
                String api = s.optString("api", "").trim();
                String apiLow = api.toLowerCase();
                if (apiLow.endsWith(".py")) {
                    script++;
                    scriptPy++;
                    continue;
                }
                if (apiLow.endsWith(".js")) {
                    /*
                     * 脚本源（py/js）不走类加载，能不能用取决于**脚本运行时**
                     * （pyrt / drpy）。以前这里既不进 inJar 也不进 dir，于是
                     * "可用 N 站" 把整仓脚本源算成 0 —— 一个 136 站的脚本仓
                     * 会显示"可用 12 站"，用户会以为仓坏了，其实只差一个运行时。
                     */
                    script++;
                    continue;
                }
                if (api.startsWith("csp_")) {
                    csp++;
                    String cls = api.substring(4);
                    /*
                     * known == null = 本机没有内置 jar，读不到类清单。
                     *
                     * ★ 这里**不能**把全部 csp 站算作命中（issue #9 实测）：
                     * 探测显示"有站点能加载"，导入后却 0 站可用 —— 同一事实
                     * 两个相反答案。现在给 jarKnown=false + inJar=-1（未知），
                     * 前端显示"无法判断（缺 jar）"，不参与"能用几站"的排序。
                     */
                    if (known == null) {
                        // 保持 inJar=0，由 jarKnown 表达"未知"，避免前端把 -1 当可用数
                    } else if (known.contains(cls)) {
                        inJar++;
                    }
                } else if (s.optInt("type", 3) == 1) {
                    dir++;
                }
            }
            o.put("ok", true);
            o.put("sites", sites.length());
            o.put("csp", csp);
            o.put("inJar", inJar);
            // false = 本机没有内置 jar，无法判断这些 csp 类能不能加载
            o.put("jarKnown", known != null);
            o.put("direct", dir);
            o.put("script", script);
            o.put("scriptPy", scriptPy);
            boolean rtUp = script > 0 && scriptRuntimeUsable();
            /*
             * 活着 ≠ 能跑 py。TV 的内置 QuickJS / iOS 的 drpy 只跑 .js，
             * /health 的 caps.py=false；把它们当成"py 也能跑"会让一个
             * 110 py + 14 js 的仓显示"全部可用"，用户点 py 站才发现全错。
             */
            /*
             * /health 报 py:false 不代表 .py 跑不了 —— 独立 Python 引擎
             * （pyRuntimeAddr → pyrt）是另一条通道，执行路由早就支持直连。
             * 只看 runtimeSupportsPy 会让 110 个实际可用的 py 站被报成"只支持 js"。
             */
            boolean rtPy = rtUp && scriptPy > 0
                    && (runtimeSupportsPy() || pyRuntimeUsable());
            o.put("runtime", rtUp ? "up" : (script > 0 ? "down" : "na"));
            o.put("runtimePy", rtUp ? (rtPy ? "yes" : "no") : "unknown");
            int scriptUsable = rtUp ? (script - scriptPy) + (rtPy ? scriptPy : 0) : 0;
            int usable = inJar + dir + scriptUsable;
            /*
             * 给人看的一句话。用户不需要知道 csp_ 是什么，只需要知道
             * "这个仓导进去有多少站真能用"。
             */
            int needPy = rtUp ? (rtPy ? 0 : scriptPy) : scriptPy;
            /*
             * 本机现用 jar 覆盖不到的类：切到这个仓会换成它自带的源包。
             *
             * 只在仓确实自带 spider 时才这么说；没有自带源包的仓（站点靠公共 jar）
             * 依旧按"本机加载不了"表述，否则会变成空头承诺。
             */
            boolean ownJarGap = ownSpider && csp > inJar;
            if (ownJarGap) {
                o.put("hintDetail", "现在用的源包里没有这个仓的站点程序（覆盖 " + inJar + "/" + csp
                        + "）；切到这个仓会换成它自带的源包。个别站点可能仍放不了，以切后实际为准");
            }
            if (rtUp && needPy > 0) {
                // 有运行时但跑不了 py：说清楚是"缺组件"，不是"仓坏了"
                o.put("hint", "能用 " + usable + " 站；还有 " + needPy
                        + " 站要先装「Python 运行时」组件");
            } else if (script > 0 && !rtUp) {
                // 脚本仓 + 运行时没起：给可执行的指引，而不是一个像"坏仓"的数字
                o.put("hint", usable > 0
                        ? ("能用 " + usable + " 站；还有 " + script + " 站要先装「Node 运行时」组件")
                        : ("整仓 " + script + " 站都要先装「Node 运行时」组件"));
            } else if (known == null && csp > 0 && dir == 0 && script == 0) {
                o.put("hint", "装上这个仓的源包后才能判断能加载几站");
            } else if (usable == 0) {
                // 有自带源包的仓：别再说"一个都加载不了"（切过去就是另一套包）
                o.put("hint", ownJarGap
                        ? "按现在的源包，这个仓 0 站能用"
                        : "这个仓的站点现在一个都加载不了");
            } else if (usable < 5) {
                o.put("hint", ownJarGap
                        ? ("按现在的源包只有 " + usable + " 站能用")
                        : ("只有 " + usable + " 站能用"));
            } else {
                o.put("hint", "能用 " + usable + " 站");
            }
            return o;
        } catch (Throwable t) {
            try {
                o.put("name", name);
                o.put("url", url);
                o.put("ok", false);
                o.put("error", friendlyProbeError(t));
            } catch (Throwable ignored) {
            }
            return o;
        }
    }

    /**
     * 把探测异常翻成一句人话。
     *
     * <p>踩过：某些仓返回的是 base64 / 二进制（实测两条仓的响应体是一大串十六进制），
     * org.json 抛的 JSONException 会把**整段内容**拼进 message。直接显示出来是
     * 两三百字乱码，用户看不懂，还把整行撑爆。
     */
    private static String friendlyProbeError(Throwable t) {
        String msg = t.getMessage() == null ? "" : t.getMessage();
        if (t instanceof org.json.JSONException
                || java.util.regex.Pattern.compile("Value\\s+[0-9a-f]{20,}",
                        java.util.regex.Pattern.CASE_INSENSITIVE).matcher(msg).find()) {
            return "返回的不是 JSON（可能是加密/二进制内容）";
        }
        if (t instanceof java.net.SocketTimeoutException
                || t instanceof java.net.ConnectException
                || t instanceof java.net.UnknownHostException) {
            return "连不上（超时 / 域名解析失败）";
        }
        String s = t.getClass().getSimpleName() + ": " + msg;
        return s.length() > 80 ? s.substring(0, 80) + "…" : s;
    }



    /**
     * 导入外部 CatVod 配置。
     *
     * <p>多仓（{@code {"urls":[{url,name}]}}）只取第一个仓再拉一层，不聚合全部。
     * 这不是偷懒：Fongmi 的 {@code VodConfig.parseDepot} 也只 {@code load(configs.get(0))}，
     * 其余仓只存成列表供用户手动切换。多仓本质是"收藏夹"，聚合所有仓还会让
     * 同名站点互相覆盖、搜索目标翻几倍——与真实客户端行为反而不一致。
     *
     * <p>POST body: {@code {"url":"http://..."}}，返回
     * {@code {ok, sites, skipped:[{api,reason}], depot:[{url,name}]}}。
     */
    // ---------------------------------------------------------------- 多包追加（_packs）

    /** 追加包的稳定 id：配置地址的 SHA-256 前 12 位；同一地址重复追加幂等。 */
    public static String packIdFor(String url) {
        String u = url == null ? "" : url.trim();
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(u.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder("p");
            for (int i = 0; i < 6; i++) sb.append(String.format("%02x", d[i]));
            return sb.toString();
        } catch (Throwable t) {
            return "p" + Integer.toHexString(u.hashCode());
        }
    }

    /** `url;md5;hash` 里的 URL 部分按配置地址补全，md5 后缀原样保留。 */
    private static String absolutizeSpec(String spec, String base) {
        String s = spec == null ? "" : spec.trim();
        if (s.isEmpty()) return s;
        int i = s.indexOf(";md5;");
        String u = i >= 0 ? s.substring(0, i) : s;
        String tail = i >= 0 ? s.substring(i) : "";
        if (u.startsWith("./") || u.startsWith("../")) {
            u = resolveUrl(base, u.substring(2));
        }
        return u + tail;
    }

    /** 包快照里的表项：只补有 URL 语义的字段（parses.url / lives.url / proxy.url）。 */
    private static void absolutizeTableUrls(JSONArray arr, String table, String base) {
        if (arr == null) return;
        boolean hasUrl = "parses".equals(table) || "lives".equals(table) || "proxy".equals(table);
        if (!hasUrl) return;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String u = o.optString("url", "");
            if (u.startsWith("./") || u.startsWith("../")) {
                try {
                    o.put("url", resolveUrl(base, u.substring(2)));
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * 把一个源包（配置 doc）拍成 `_packs[id]` 快照。
     *
     * <p>表是**按包隔离**的：追加后该包的站点只看这份快照，不混入基础包的表，
     * 也不受后续别的包影响。URL 一律按该包的配置地址绝对化，避免多包共用一个
     * base 时相对路径解析错。
     */
    private static JSONObject snapshotPack(JSONObject doc, String url, String id) {
        JSONObject p = new JSONObject();
        try {
            p.put("url", url);
            String sp = absolutizeSpec(doc.optString("spider", ""), url);
            String spj = absolutizeSpec(doc.optString("spiderJvm", ""), url);
            if (!sp.isEmpty()) p.put("spider", sp);
            if (!spj.isEmpty()) p.put("spiderJvm", spj);
            if (sp.isEmpty() && !spj.isEmpty()) p.put("jvmOnly", true);
            String name = doc.optString("name", "").trim();
            if (name.isEmpty()) {
                // 包自己没写 name 时用配置地址的 host，避免下拉里显示 pXXXX
                try {
                    String h = new URL(url).getHost();
                    if (h != null) name = h;
                } catch (Throwable ignored) {
                }
            }
            if (!name.isEmpty()) p.put("name", name);
            JSONObject tables = new JSONObject();
            for (String table : core.ConfigFetch.CONFIG_TABLES_TO_REPLACE_ON_SWITCH) {
                JSONArray arr = doc.optJSONArray(table);
                if (arr == null || arr.length() == 0) continue;
                JSONArray copy = new JSONArray(arr.toString());
                absolutizeTableUrls(copy, table, url);
                tables.put(table, copy);
            }
            if (tables.length() > 0) p.put("tables", tables);
            JSONArray lives = doc.optJSONArray("lives");
            if (lives != null && lives.length() > 0) {
                JSONArray copy = new JSONArray(lives.toString());
                absolutizeTableUrls(copy, "lives", url);
                p.put("lives", copy);
            }
        } catch (Throwable ignored) {
        }
        return p;
    }

    /**
     * 已并入的源包清单（基础包 + `_packs`），给设置页展示/卸载用。
     */
    private static JSONObject packsJson() throws Exception {
        JSONObject saved = configTables();
        JSONObject packs = saved.optJSONObject("_packs");
        JSONArray sites = saved.optJSONArray("sites");
        Map<String, Integer> counts = new HashMap<>();
        int baseSites = 0;
        if (sites != null) {
            for (int i = 0; i < sites.length(); i++) {
                JSONObject s = sites.optJSONObject(i);
                if (s == null) continue;
                String pk = s.optString("_pack", "");
                if (pk.isEmpty()) baseSites++;
                else counts.merge(pk, 1, Integer::sum);
            }
        }
        JSONArray arr = new JSONArray();
        if (packs != null) {
            java.util.Iterator<String> it = packs.keys();
            while (it.hasNext()) {
                String id = it.next();
                JSONObject p = packs.optJSONObject(id);
                if (p == null) continue;
                JSONObject o = new JSONObject()
                        .put("id", id)
                        .put("name", p.optString("name", id))
                        .put("url", p.optString("url", ""))
                        .put("order", p.optInt("order", 0))
                        .put("sites", counts.getOrDefault(id, 0))
                        .put("jvmOnly", p.optBoolean("jvmOnly", false));
                JSONObject t = p.optJSONObject("tables");
                if (t != null) o.put("tables", t.length());
                arr.put(o);
            }
        }
        return new JSONObject()
                .put("ok", true)
                .put("base", new JSONObject()
                        .put("id", "")
                        .put("name", "基础包")
                        .put("url", saved.optString("_baseUrl", saved.optString("_activeUrl", "")))
                        .put("sites", baseSites))
                .put("packs", arr);
    }

    /**
     * 卸载一个追加包：删它的站点 + `_packs` 条目，备份后写盘并重建。
     * 基础包（id 空）不允许；返回 null 表示没有这个包。
     */
    private static JSONObject removeConfigPack(String id) throws Exception {
        JSONObject saved = core.ConfigFetch.loadConfigSites();
        JSONObject packs = saved.optJSONObject("_packs");
        if (packs == null || packs.optJSONObject(id) == null) return null;
        JSONArray sites = saved.optJSONArray("sites");
        JSONArray kept = new JSONArray();
        int removed = 0;
        if (sites != null) {
            for (int i = 0; i < sites.length(); i++) {
                JSONObject s = sites.optJSONObject(i);
                if (s == null) continue;
                if (id.equals(s.optString("_pack", ""))) {
                    removed++;
                } else {
                    kept.put(s);
                }
            }
        }
        saved.put("sites", kept);
        packs.remove(id);
        if (packs.length() == 0) saved.remove("_packs");
        else saved.put("_packs", packs);
        synchronized (IMPORT_LOCK) {
            backupConfigBeforeImport();
            if (!core.DataPaths.write("config.sites.json", saved.toString())) {
                return new JSONObject().put("ok", false).put("msg", "cannot write config.sites.json");
            }
            invalidateConfigTables();
            rebuildSites();
        }
        /*
         * TV 端用 replace=true 整表同步：否则被删掉的站点会永远留在端上
         * LocalSites 里（端上表只增不减）。
         */
        platform.Bridge.notifyConfigImported(saved.toString(),
                saved.optString("_activeUrl", ""), true);
        return new JSONObject().put("ok", true).put("id", id)
                .put("removed", removed).put("sites", siteCount());
    }

    /** 把一份配置里的全局表（不含 sites）拷到目标对象。 */
    private static void copyConfigTables(JSONObject src, JSONObject dst) throws Exception {
        for (String t : core.ConfigFetch.CONFIG_TABLES_TO_REPLACE_ON_SWITCH) {
            JSONArray a = src.optJSONArray(t);
            if (a != null) dst.put(t, new JSONArray(a.toString()));
        }
        JSONArray lives = src.optJSONArray("lives");
        if (lives != null) dst.put("lives", new JSONArray(lives.toString()));
    }

    /**
     * 导出配置。
     *
     * <p>{@code pack} 为空 = 完整多包配置（含 `_packs`，只有猫窝自家端能按包取表）；
     * {@code base} = 只导出基础包；其它 = 只导出对应追加包。
     * 单包导出会把包自己的表/spider 顶到顶层，外部壳（Fongmi/TVBox）可以直接用。
     */
    private static JSONObject exportConfigJson(String pack) throws Exception {
        JSONObject saved = configTables();
        JSONArray sites = saved.optJSONArray("sites");
        if (pack == null || pack.trim().isEmpty()) {
            JSONObject out = new JSONObject(saved.toString());
            out.remove("_activeUrl");
            out.remove("_baseUrl");
            return out;
        }
        JSONObject out = new JSONObject();
        JSONObject packs = saved.optJSONObject("_packs");
        JSONArray picked = new JSONArray();
        if ("base".equals(pack)) {
            copyConfigTables(saved, out);
            String sp = saved.optString("spider", "");
            String spj = saved.optString("spiderJvm", "");
            if (!sp.isEmpty()) out.put("spider", sp);
            if (!spj.isEmpty()) out.put("spiderJvm", spj);
            if (sites != null) {
                for (int i = 0; i < sites.length(); i++) {
                    JSONObject s = sites.optJSONObject(i);
                    if (s == null || !s.optString("_pack", "").isEmpty()) continue;
                    JSONObject copy = new JSONObject(s.toString());
                    copy.remove("_pack");
                    picked.put(copy);
                }
            }
        } else {
            JSONObject p = packs == null ? null : packs.optJSONObject(pack);
            if (p == null) return null;
            JSONObject tables = p.optJSONObject("tables");
            if (tables != null) {
                java.util.Iterator<String> it = tables.keys();
                while (it.hasNext()) {
                    String t = it.next();
                    JSONArray a = tables.optJSONArray(t);
                    if (a != null) out.put(t, new JSONArray(a.toString()));
                }
            }
            JSONArray lives = p.optJSONArray("lives");
            if (lives != null) out.put("lives", new JSONArray(lives.toString()));
            String sp = p.optString("spider", "");
            String spj = p.optString("spiderJvm", "");
            if (!sp.isEmpty()) out.put("spider", sp);
            if (!spj.isEmpty()) out.put("spiderJvm", spj);
            if (sites != null) {
                for (int i = 0; i < sites.length(); i++) {
                    JSONObject s = sites.optJSONObject(i);
                    if (s == null || !pack.equals(s.optString("_pack", ""))) continue;
                    JSONObject copy = new JSONObject(s.toString());
                    copy.remove("_pack");
                    picked.put(copy);
                }
            }
        }
        out.put("sites", picked);
        return out;
    }

    private static int nextPackOrder(JSONObject packs) {
        int max = 0;
        if (packs != null) {
            java.util.Iterator<String> it = packs.keys();
            while (it.hasNext()) {
                JSONObject p = packs.optJSONObject(it.next());
                if (p != null) max = Math.max(max, p.optInt("order", 0));
            }
        }
        return max + 1;
    }

    /**
     * 追加写盘前把**所有**站点 jar 绝对化。
     *
     * <p>TV 同步用同一份配置、只有一个 configBase；A 包的老站点如果还是
     * `./spider.jar`，会被按 B 的地址解析。按站点 `_pack` 找回各自的包地址，
     * 基础包用 `_baseUrl`。替换路径不调用，保持逐字节不变。
     */
    private static void absolutizeSavedJars(JSONObject saved) {
        String base = saved.optString("_baseUrl", saved.optString("_activeUrl", ""));
        JSONObject packs = saved.optJSONObject("_packs");
        JSONArray sites = saved.optJSONArray("sites");
        if (sites == null) return;
        for (int i = 0; i < sites.length(); i++) {
            JSONObject s = sites.optJSONObject(i);
            if (s == null) continue;
            String jar = s.optString("jar", "");
            if (jar.isEmpty()) continue;
            String pack = s.optString("_pack", "");
            String b = base;
            if (!pack.isEmpty() && packs != null) {
                JSONObject p = packs.optJSONObject(pack);
                if (p != null) {
                    String pu = p.optString("url", "");
                    if (!pu.isEmpty()) b = pu;
                }
            }
            try {
                s.put("jar", absolutizeSpec(jar, b));
            } catch (Throwable ignored) {
            }
        }
    }

    public static void handleConfigImport(HttpExchange ex) throws Exception {
        if ("GET".equalsIgnoreCase(ex.getRequestMethod())) {
            JSONObject cur = lastImport;
            /*
             * 读取预览也走后台任务（2026-12-09）：结果单独放 lastJobResult，
             * 不覆盖 lastImport（那份是"上次导入"摘要，挂载时回显）。
             *
             * 只有轮询方带 ?job=1 才读 lastJobResult：设置页挂载时的
             * getLastConfigImport 不带这个参数，仍拿 lastImport —— 否则一次
             * 预览就会让"上次导入"摘要消失（预览没有 imported 字段）。
             */
            Map<String, String> jq = Api.query(ex);
            if ("1".equals(jq.get("job"))
                    && "preview".equals(importJobKind) && lastJobResult != null) {
                cur = lastJobResult;
            }
            JSONObject out = cur == null ? new JSONObject() : new JSONObject(cur.toString());
            if (cur == null) {
                out.put("ok", true);
                out.put("imported", false);
            }
            /*
             * 后台导入的进度：前端确认导入后轮询这里。
             * state = idle | running | done | error；pending=true 就继续等。
             * 老客户端不读这两个字段，行为不变。
             */
            out.put("state", importJobState);
            out.put("pending", "running".equals(importJobState));
            if ("running".equals(importJobState) || "converting".equals(importJobState)) {
                out.put("elapsedMs", System.currentTimeMillis() - importJobStartedAt);
                out.put("phase", importJobPhase);
            }
            sendJson(ex, 200, out.toString());
            return;
        }

        String body = Api.read(ex.getRequestBody());

        /*
         * 后台导入：先回 202，导入在后台线程里跑，前端轮询 GET 取结果。
         *
         * 为什么必须分开：确认导入要下载源 jar + dex2jar 转换（见 Dex2Jvm），
         * iOS 的 Zero 解释执行一次 30s~2min，WKWebView 的 fetch 等不到那么久。
         * 同步路径下客户端一断，服务端写响应就抛 Broken pipe，用户看到"导入失败"，
         * 配置一个字节都没写（2026-11-24 真机实测 jvm.log 的栈就是这样）。
         * 预览（dryRun）不转换 jar，本来就快，不走后台。
         */
        boolean background = false;
        try {
            JSONObject peek = body == null || body.trim().isEmpty() ? null : new JSONObject(body);
            background = peek != null && peek.optBoolean("background", false);
        } catch (Exception ignored) {
            // body 不是 JSON：交给下面的正常路径去报 400
        }
        if (background) {
            sendJson(ex, 202, startImportJob(body));
            return;
        }
        String url;
        /*
         * 导入策略：
         *   mode       replace（默认，整表换掉）| merge（保留现有，把新的并进来）
         *   onConflict 只对 merge 有效：keep（默认，留现有的）| replace（用导入的）| both
         *   dryRun     true 时不写盘，只返回 diff —— 前端"预览"用
         *
         * 为什么要有 merge：导入是破坏性的，用户想"再补一份配置"时只能整表换掉，
         * 自己手加的站和另一份配置里独有的源全部消失，而且只有一次 .bak 可撤。
         */
        String mode = "replace";
        String onConflict = "keep";
        boolean dryRun = false;
        /**
         * 内部标记（只有 startImportJob 会写）：站点表先落盘，jar 转换留到写完之后。
         * 同步客户端不带它，一次做完（CI 与老前端行为不变）。
         */
        boolean deferred = false;
        List<String> proxiesParsed = new ArrayList<>();
        // 请求体是否明确带了 proxies：带了才更新 jar 的加速候选。
        // 老客户端不带这个字段，不能当成"用户关掉了加速"把已存配置清空。
        boolean hasProxies = false;
        // 是否用导入配置里的顶层 spider 覆盖本地已有的。
        // 默认 false（保护用户手改的 jar 地址）；安装源包时必须传 true ——
        // 老用户的本地 spider 可能指向已失效的上游 dex 包，不覆盖就永远
        // ClassNotFoundException（实测升级迁移场景）。
        boolean replaceSpider = false;
        /**
         * replace 模式下是否连 parses / rules / hosts / doh / headers / ads / proxy / flags
         * 一起换成导入配置里的（默认 false：保留本地手改；缺表仍按老规矩补空）。
         * lives 不在其中：直播源有独立入口，不能被站点导入冲掉。
         */
        boolean replaceTables = false;
        try {
            JSONObject in = body == null || body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
            url = in.optString("url", "");
            mode = "merge".equalsIgnoreCase(in.optString("mode", "")) ? "merge" : "replace";
            String oc = in.optString("onConflict", "");
            if ("replace".equalsIgnoreCase(oc) || "both".equalsIgnoreCase(oc)) {
                onConflict = oc.toLowerCase();
            }
            dryRun = in.optBoolean("dryRun", false);
            deferred = in.optBoolean("_deferred", false);
            proxiesParsed = core.ConfigFetch.proxiesFromBody(in);
            hasProxies = in.has("proxies");
            replaceSpider = in.optBoolean("replaceSpider", false);
            replaceTables = in.optBoolean("replaceTables", false);
        } catch (Exception e) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"bad json body\"}");
            return;
        }
        url = url.trim();
        url = core.ConfigText.idnUrl(url);
        if (url.isEmpty()) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"missing url\"}");
            return;
        }
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"url must be http(s)\"}");
            return;
        }
        final boolean isMerge = "merge".equals(mode);
        final String conflictMode = onConflict;
        final boolean preview = dryRun;
        final List<String> proxies = proxiesParsed;
        // 配置 JSON 抓取用 proxies（fetchTextAccel）；jar 下载也要用同一套候选，
        // 否则 spider 指向 raw.githubusercontent 时"配置能拉、jar 拉不下来"。
        if (hasProxies) core.Jars.setAccelProxies(proxies);

        String configBase = url;
        String raw = null;
        // 确认导入时优先复用刚刚预览拉下来的那份（60s 内、同一 url）
        String[] slot = importPreviewSlot;
        if (!preview && slot != null && url.equals(slot[0])) {
            try {
                if (System.currentTimeMillis() - Long.parseLong(slot[2]) < 60_000L) {
                    raw = slot[1];
                    System.out.println("[import] reuse preview payload, skip refetch: " + url);
                }
            } catch (Exception ignored) {
            }
        }
        if (raw == null) raw = core.ConfigFetch.fetchTextAccel(url, IMPORT_TIMEOUT_MS, proxies);
        if (raw == null || raw.trim().isEmpty()) {
            sendJson(ex, 502, "{\"code\":-1,\"msg\":\"fetch failed: " + url + "\"}");
            return;
        }

        /*
         * 粘的是站点首页、不是配置文件时，自动补一次 `/tv` 再试。
         *
         * 踩过（2026-11-24 真机）：用户填 `http://肥猫.net`（首页是 HTML，
         * 配置在 `/tv`），旧逻辑直接报 `not a JSON config`，用户不知道要加路径，
         * 只能猜"是不是源挂了"。只在「URL 没有路径 + 内容确实是网页」时补，
         * 有路径的地址（用户已指明）一律不动。
         */
        if (core.ConfigFetch.looksLikeHtml(raw)) {
            String alt = core.ConfigFetch.appendTvPath(url);
            if (!alt.equals(url)) {
                String retry = core.ConfigFetch.fetchTextAccel(alt, IMPORT_TIMEOUT_MS, proxies);
                if (retry != null && !retry.trim().isEmpty() && !core.ConfigFetch.looksLikeHtml(retry)) {
                    System.out.println("[import] html at root, retry with " + alt);
                    raw = retry;
                    url = alt;
                    configBase = alt;
                }
            }
        }

        JSONObject doc;
        try {
            doc = core.ConfigText.parseJsonLoose(raw);
        } catch (Exception e) {
            // 伪装文件（base64 / 前后夹注释）在这里就要给出可读原因，
            // 否则前端只能看到 JSONException 的 "End of input"。
            sendJson(ex, 400, "{\"code\":-1,\"msg\":" + JSONObject.quote(
                    "not a JSON config: " + e.getMessage()) + "}");
            return;
        }

        /*
         * 多仓：只取第一个，其余只回给前端当可选列表。
         *
         * ★ #7（2026-11-24）：索引项既可能是 `{"url","name"}`，也可能是**裸字符串**
         *   （饭太硬 / 影视仓生态两种写法都有）。原来只 optJSONObject，字符串项
         *   全被跳过 → 报 "depot has no usable url"，用户看到的就是"多仓识别不了"。
         */
        JSONArray depotOut = new JSONArray();
        JSONArray urls = doc.optJSONArray("urls");
        boolean isDepot = urls != null && urls.length() > 0;
        // 当前生效的仓：索引导入 = 第一个仓；单仓导入 = 这个地址本身
        String activeRepo = url;
        if (isDepot) {
            for (int i = 0; i < urls.length(); i++) {
                String[] repo = core.ConfigFetch.repoOf(urls, i, url);
                if (repo == null) continue;
                depotOut.put(new JSONObject().put("url", repo[1]).put("name", repo[0]));
            }
            String[] firstRepo = core.ConfigFetch.repoOf(urls, 0, url);
            String first = firstRepo == null ? "" : firstRepo[1];
            if (!first.isEmpty()) {
                configBase = first;
                activeRepo = first;
            }
            if (first.isEmpty()) {
                sendJson(ex, 400, "{\"code\":-1,\"msg\":\"depot has no usable url\"}");
                return;
            }
            String inner = core.ConfigFetch.fetchTextAccel(first, IMPORT_TIMEOUT_MS, proxies);
            if (inner == null || inner.trim().isEmpty()) {
                sendJson(ex, 502, "{\"code\":-1,\"msg\":\"fetch failed: " + first + "\"}");
                return;
            }
            try {
                doc = core.ConfigText.parseJsonLoose(inner);
            } catch (Exception e) {
                sendJson(ex, 400, "{\"code\":-1,\"msg\":" + JSONObject.quote(
                        "depot entry is not a JSON config: " + e.getMessage()) + "}");
                return;
            }
        }

        JSONArray srcSites = doc.optJSONArray("sites");
        if (srcSites == null) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"config has no sites array\"}");
            return;
        }

        /*
         * 多包追加：在 Dex2Jvm.rewrite **之前**拍包快照。
         *
         * rewrite 会把顶层 dex 转成 class 并写回 spiderJvm / 站点 jar（JVM 本地
         * 路径）；那份产物不能进 _packs——配置要同时给 TV/iOS/导出用，本地
         * file: 路径换台机器就失效。快照保留上游原始 dex 地址，JVM 挂载时
         * Dex2Jvm.convertLocal 仍会转换并缓存。
         */
        final String packUrl = configBase;
        final String packId = packIdFor(packUrl);
        final JSONObject packSnap = snapshotPack(doc, packUrl, packId);
        final JSONArray srcSitesOriginal = new JSONArray(srcSites.toString());

        /*
         * JVM 导入期预处理：只有 classes.dex 的 jar 先转成 class jar，
         * 再写回 spiderJvm / 站点 jar；Android 端跳过。
         *
         * ★ dryRun（读取并预览）不做这一步：转换要下载 jar 再跑 dex2jar，
         *   iOS 的 Zero 解释执行一次 30s~2min，而预览只需要站点表和 diff。
         *   带着它一起跑的直接后果（2026-11-24 真机实测）：WKWebView 等不到
         *   就断开，服务端写响应抛 Broken pipe，界面报"读取失败"，而配置
         *   一个字节都没写。转换留到确认导入时做，那一趟走后台线程（见顶部
         *   background 分支），客户端只轮询进度。
         */
        final boolean deferConvert = deferred && !preview;
        if (!preview) {
            importJobPhase = deferConvert ? "写入配置" : "下载并转换源 jar（iOS 慢，可能要 1~2 分钟）";
        }
        long d2jStart = System.currentTimeMillis();
        JSONObject dex2jvm;
        if (preview) {
            dex2jvm = new JSONObject().put("skipped", "dryRun");
        } else if (deferConvert) {
            /*
             * 延迟转换：这里只写站点表，jar 转换交给后台线程（startImportJob →
             * runDeferredConversion）。iOS 上 dex2jar 要 1~2 分钟，用户没必要
             * 盯着它——先拿到 41 站，jar 站在转换完成后自动可用。
             */
            dex2jvm = new JSONObject().put("deferred", true);
            importJobConfigBase = configBase;
            writeJarPendingMarker(configBase);
            importJarPending = true;
        } else {
            dex2jvm = core.Dex2Jvm.rewrite(doc, configBase);
        }
        // 耗时写进结果：真机上"导入慢"到底是下载还是转换，下一次一眼能分开
        dex2jvm.put("ms", System.currentTimeMillis() - d2jStart);
        if (!preview) importJobPhase = "写入配置";

        java.util.Set<String> jarClasses = jarSpiderClasses();
        JSONArray kept = new JSONArray();
        JSONArray skipped = new JSONArray();
        int okCount = 0;

        Map<String, Integer> seen = new HashMap<>();
        int stampCount = 0;
        int ownJarCount = 0;
        // merge 用导入前原始站点（保留上游 jar 地址）；replace 沿用 rewrite 后的
        // 本地转换产物（JVM 既有行为，不动）。
        JSONArray sitesForKeep = isMerge ? srcSitesOriginal : srcSites;
        for (int i = 0; i < sitesForKeep.length(); i++) {
            JSONObject s = sitesForKeep.optJSONObject(i);
            if (s == null) continue;
            String api = s.optString("api", "").trim();
            String key = s.optString("key", "").trim();
            String name = s.optString("name", key);
            int type = s.optInt("type", 3);

            String reason = null;
            if (api.isEmpty()) {
                reason = "缺少 api 字段";
            } else if (isScriptApi(api) && !api.startsWith("node:") && !api.startsWith("py:")) {
                /*
                 * 脚本源（drpy 的 .js / pyrt 的 .py）：相对路径必须按**配置文件的
                 * 地址**补全。不补全的话 `./api/drpy2.min.js` 在运行时那边无从解析，
                 * 到时候每个源都得靠猜。这里补成绝对地址落盘，一次算清。
                 *
                 * ★ #13：判据必须用 isScriptApi（会剥 ?v=3 这类查询串）。
                 *   原来 endsWith(".js") 对 `./api/drpy2.min.js?v=3` 不成立，
                 *   会被下面的 "无法识别的 api 形式" 直接丢掉。
                 *
                 * ★ .py 以前在这一步被当成「运行时不支持」整类丢掉（iOS 导入实测：
                 *   136 站只进 26 站、110 个 .py 全进 skipped）。现在三端都有跑 .py
                 *   CPython），导入期不能替运行时做"能不能执行"的决定 —— 保留站点，
                 *   执行不了时由 callScriptRuntime 按 /health 的 caps 回一条准确原因
                 *   （见 runtimeSupportsPy）。
                 */
                // ★ park: 是"运行时里的源 key"，不是相对路径 —— 补全会把它拼到
                //   config 地址上（实测 18no 导入后变成
                //   http://host/packs/18no/park:xhamster，CMS 分支 404）。
                //   hgx: 同理（它是包 id，源包由 syncHgxSources 落到 hgx-sources）。
                if (!api.startsWith("http") && !api.startsWith("js:") && !api.startsWith("park:")
                        && !api.startsWith("hgx:")) {
                    String rel = api.startsWith("./") ? api.substring(2) : api;
                    api = resolveUrl(configBase, rel);
                }
            } else if (api.startsWith("node:")) {
                // node: 是 TV 的 node 模块语法，JVM/脚本运行时都没有对应实现
                reason = "运行时不支持（node: 内联脚本没有对应运行时）";
            } else if (api.startsWith("py:")) {
                // 内联 py: 不是文件路径，pyrt 的 load_spider 会当相对路径找不到
                reason = "运行时不支持（py: 内联脚本没有对应运行时）";
            } else if (api.startsWith("csp_")) {
                String cls = api.substring(4);
                /*
                 * ★ 站点声明了外部 jar（或本次配置有顶层 spider）时，不能按**内置 jar**
                 * 判"缺类"——类在外部 jar 里，内置 jar 当然找不到。
                 *
                 * 踩过（2026-11-06 实测）：导入一份"站点级 jar 指向外部"的配置，
                 * sites 加 0 条、skipped 里写"缺少 spider 类 Jable"，整站静默消失。
                 * 真伪交给导入后的 core.Jars.reload + 首次调用（失败会进健康表），
                 * 静默丢站比慢一点更难查。
                 */
                boolean externalJar = !s.optString("jar", "").isEmpty()
                        || !doc.optString("spider", "").isEmpty()
                        || !doc.optString("spiderJvm", "").isEmpty();
                if (!externalJar && !spiderClassPresent(cls, jarClasses)) {
                    reason = "缺少 spider 类 " + cls;
                }
            } else if (!api.startsWith("http")) {
                // 既不是 csp_ 类名、也不是 http 地址：jar 和直连两条路都走不通
                reason = "无法识别的 api 形式";
            }
            if (reason != null) {
                skipped.put(new JSONObject().put("api", api).put("key", key).put("reason", reason));
                continue;
            }

            // 写回磁盘的形状与 loadMultiInstances 读的一致（csp_ 才能展开多实例），
            // 但直连站点（type=1 的苹果CMS）也要落盘，否则导入完就丢了。
            JSONObject out = new JSONObject();
            out.put("key", key.isEmpty() ? api : key);
            out.put("name", name);
            out.put("type", type);
            out.put("api", api);
            Object ext = s.opt("ext");
            /*
             * drpy 站点的 ext 通常是**规则文件路径**。它和 api 一样必须按配置
             * 地址补成绝对 URL，否则运行时无从解析——引擎自己那条取规则的路子
             * 又会把结果吞成空串（见 server/drpy/host.js）。
             *
             * ★ #13：原来只在 `endsWith(".js")` 时补。drpy2 的 ext 大量是
             *   `./json/xxx.json`（或 `./rules/xxx.txt`），条件不成立 → 相对路径
             *   原样落盘 → 运行时解析不了 → 即使 api 分派修好，这类站仍恒空。
             *   只判“相对路径”就够，不要绑扩展名。
             */
            if (ext instanceof String) {
                String e = ((String) ext).trim();
                if (e.startsWith("./") || e.startsWith("../")) {
                    ext = resolveUrl(configBase, e.substring(2));
                }
            }
            if (ext != null && ext != JSONObject.NULL) out.put("ext", ext);
            for (String k : new String[]{"searchable", "filterable", "changeable", "playerType", "timeout", "jar", "style"}) {
                Object v = s.opt(k);
                if (v != null && v != JSONObject.NULL) {
                    // 站点级 jar 和 api/ext 一样可能是相对配置地址的路径；
                    // 不补成绝对，JVM 端会按数据目录解析 → 静默 ClassNotFound。
                    if ("jar".equals(k) && v instanceof String) {
                        String j = ((String) v).trim();
                        if (j.startsWith("./") || j.startsWith("../")) {
                            v = resolveUrl(configBase, j.substring(2));
                        }
                    }
                    out.put(k, v);
                }
            }
            // 直连标记：前端据此显示"苹果CMS直连"，与需要 jar 的 csp_ 站点区分开
            if (type == 1 && api.contains("api.php/provide/vod")) {
                out.put("_direct", "苹果CMS直连");
            }
            if (isMerge) {
                /*
                 * 追加：把包顶层 jar 下放到“没有自带 jar”的新站点。
                 *
                 * 顶层 spider 只有一个槽位（兼容 Fongmi/TVBox），所以每个包的
                 * “默认 jar”必须落到它自己的站点上；站点自带 jar 的保留不动。
                 * _pack 是表隔离、类加载分组、检查更新、后续卸载的依据。
                 */
                /*
                 * 只给 csp_ 站下放包顶层 jar。js/py 站的 api 是脚本地址，
                 * 根本不走 jar；给它们盖一个 jar 只会让配置看起来“每个站
                 * 都带 jar”，排查时误判成类加载问题。
                 */
                if (api.startsWith("csp_") && out.optString("jar", "").isEmpty()) {
                    String packJar = packSnap.optString("spider", "");
                    if (packJar.isEmpty()) packJar = packSnap.optString("spiderJvm", "");
                    if (!packJar.isEmpty()) {
                        out.put("jar", packJar);
                        stampCount++;
                    }
                } else {
                    ownJarCount++;
                }
                out.put("_pack", packId);
            }
            kept.put(out);
            okCount++;
            if (api.startsWith("csp_")) {
                seen.merge(api.substring(4), 1, Integer::sum);
            }
        }

        // 保留原有七表：导入只应替换 sites，把 parses/rules/ads… 一起冲掉会让
        // /config.json 出口 A 从"十项齐"退化成"只有 sites"（实测：导入一次后
        // parses/rules 全变 0，TV 端的解析器和去广告就静默失效）。
        JSONObject saved = core.ConfigFetch.loadConfigSites();
        JSONArray existingSites = core.ConfigFetch.tableOrEmpty(saved, "sites");
        JSONObject plan = planSites(existingSites, kept, isMerge, conflictMode);
        JSONObject diff = plan.optJSONObject("diff");
        diff.put("healthLost", healthLostKeys(existingSites, plan.optJSONArray("sites")));
        diff.put("mode", isMerge ? "merge" : "replace");
        diff.put("onConflict", isMerge ? conflictMode : "");

        if (preview) {
            /*
             * dryRun：只算不写。用户点「导入」前先看清会新增多少、更新多少、
             * 多少站冲突、哪些站会消失、哪些停用状态会失效，再决定。
             * 原来一步到位，点错仓就只能靠一层 .bak 回滚，而且回滚本身也是覆盖。
             */
            /*
             * 一次把「四种并法各自会怎样」全算出来（merge×keep/replace/both + replace）。
             *
             * 只回当前策略一份 diff 的后果：用户想比较「追加 vs 替换」必须先切按钮，
             * 而切按钮会清空预览、只能再点一次「读取并预览」——dryRun 每次都会
             * fetchTextAccel 重新抓配置，等于比较一次多等一轮网络。于是「先看结果
             * 再决定怎么并」这个顺序在界面上根本做不到，只能把策略摆到读取之前。
             *
             * planSites 是纯内存比对：不写盘、不联网、不改入参对象（同 key 更新走
             * new JSONObject(...) 拷贝）。四次调用成本可忽略，所以直接算齐。
             * 顶层 diff 仍是当前策略那份——老客户端只要它，行为不变。
             *
             * 结构：plans.merge.{keep|replace|both} + plans.replace。注意
             * plans.merge.replace 是**冲突策略**（用导入的覆盖），与顶层 replace 模式
             * 不是一回事，取值时别把 mode 和 onConflict 弄混。
             */
            JSONObject plans = new JSONObject();
            JSONObject mergePlans = new JSONObject();
            for (String cm : new String[]{"keep", "replace", "both"}) {
                JSONObject p = planSites(existingSites, kept, true, cm);
                JSONObject d = p.optJSONObject("diff");
                d.put("healthLost", healthLostKeys(existingSites, p.optJSONArray("sites")));
                d.put("mode", "merge");
                d.put("onConflict", cm);
                mergePlans.put(cm, d);
            }
            JSONObject replacePlan = planSites(existingSites, kept, false, "");
            JSONObject replaceDiff = replacePlan.optJSONObject("diff");
            replaceDiff.put("healthLost", healthLostKeys(existingSites, replacePlan.optJSONArray("sites")));
            replaceDiff.put("mode", "replace");
            replaceDiff.put("onConflict", "");
            plans.put("merge", mergePlans);
            plans.put("replace", replaceDiff);

            // 这份配置自带的顶层运行包 vs 本地：前端据此决定「并入」是否还安全。
            // 两边都有且不同 → 并入只会保留本地 jar，依赖新 jar 的站会加载失败。
            String importedSpider = doc.optString("spider", "");
            String localSpider = saved.optString("spider", "");
            // 站点里 py / js 各多少：预览时提示运行时（pyrt / drpy）缺口，
            // 避免导完才发现一半站要额外插件。
            int pySites = 0;
            int jsSites = 0;
            for (int i = 0; i < kept.length(); i++) {
                JSONObject s = kept.optJSONObject(i);
                if (s == null) continue;
                String api = s.optString("api", "").toLowerCase();
                if (api.endsWith(".py")) pySites++;
                else if (api.endsWith(".js") || api.contains(".js?")) jsSites++;
            }
            JSONArray packTables = new JSONArray();
            JSONObject pt = packSnap.optJSONObject("tables");
            if (pt != null) {
                java.util.Iterator<String> it = pt.keys();
                while (it.hasNext()) packTables.put(it.next());
            }

            JSONObject pv = new JSONObject()
                    .put("ok", true)
                    .put("dryRun", true)
                    .put("url", url)
                    .put("mode", isMerge ? "merge" : "replace")
                    .put("onConflict", isMerge ? conflictMode : "")
                    .put("sites", okCount)
                    .put("configured", kept.length())
                    .put("pySites", pySites)
                    .put("jsSites", jsSites)
                    .put("importedSpider", importedSpider)
                    .put("localSpider", localSpider)
                    .put("spiderSame", !importedSpider.isEmpty() && importedSpider.equals(localSpider))
                    // 多包追加：这个包自己的程序包/表会只作用于它的站点
                    .put("packId", packId)
                    .put("packUrl", packUrl)
                    .put("packTables", packTables)
                    .put("packJvmOnly", packSnap.optBoolean("jvmOnly", false))
                    .put("packLives", packSnap.optJSONArray("lives") == null
                            ? 0 : packSnap.optJSONArray("lives").length())
                    .put("stampCount", stampCount)
                    .put("ownJarCount", ownJarCount)
                    // 当前 jar 装载状态：预览阶段不下载/不转换，这里给的是上一次
                    // reload 的结果，够用户判断"是不是 jar 早就没装上"
                    .put("jars", jarsJsonSafe())
                    .put("totalSites", siteCount())
                    // 本地站点表**原始条数**（含未实现的），与 diff.total 同一口径。
                    // 用 siteCount() 会把"只有内置站能实现"的场景报成 1 个，
                    // 跟下面「写入后共 5 条」对不上（实测空壳环境）。
                    .put("existingSites", existingSites.length())
                    // 内置基线条数：这些站不在配置文件里，替换导入也删不掉。
                    // 预览里要报出来，否则用户以为「替换 = 清空」。
                    .put("builtinSites", implementedBaselineCount())
                    .put("skipped", skipped)
                    .put("depot", depotOut)
                    .put("dex2jvm", dex2jvm)
                    .put("plans", plans)
                    .put("diff", diff);
            // 存下原文，确认导入时复用（见 importPreviewSlot 的注释）
            importPreviewSlot = new String[]{url, raw, String.valueOf(System.currentTimeMillis())};
            sendJson(ex, 200, pv.toString());
            return;
        }

        saved.put("sites", plan.optJSONArray("sites"));
        /*
         * 顶层 spider（外部 jar 地址）以前只在**导出**时写、导入时丢。
         *
         * 后果很隐蔽：导入一份带自定义 jar 的配置后，站点级 jar 还在、
         * 顶层没了，于是靠顶层 spider 的那些站永远 ClassNotFound（沉默失败）。
         * 与上面七表同一策略：本地缺失才补，已有的优先（用户手改的不覆盖）。
         */
        String importedSpider = doc.optString("spider", "");
        if (!importedSpider.isEmpty()
                && (replaceSpider || saved.optString("spider", "").isEmpty())) {
            saved.put("spider", importedSpider);
        }
        /*
         * spiderJvm 是猫窝自定义字段（Fongmi 忽略）：统一配置里顶层 spider 是
         * dex jar，JVM 用 spiderJvm 指向 class jar。replaceSpider 时如果新配置
         * 没有这个字段，必须清掉本地旧值，否则旧的 class jar 会继续覆盖新 spider。
         */
        String importedSpiderJvm = doc.optString("spiderJvm", "");
        if (replaceSpider) {
            if (importedSpiderJvm.isEmpty()) saved.remove("spiderJvm");
            else saved.put("spiderJvm", importedSpiderJvm);
        } else if (!importedSpiderJvm.isEmpty()
                && saved.optString("spiderJvm", "").isEmpty()) {
            saved.put("spiderJvm", importedSpiderJvm);
        }
        // 记下"当前生效的配置地址"：历史列表据此标「使用中」。恢复备份会连它一起恢复。
        /*
         * 多包：替换 = 单包世界（清空 _packs）；追加 = 写入/更新该包快照。
         * 基础包始终是顶层字段，不建 _packs 条目。_baseUrl 记录基础包地址，
         * _activeUrl 保持“最近一次导入”的旧语义（兼容现有 UI/历史）。
         */
        String prevBase = saved.optString("_baseUrl", saved.optString("_activeUrl", ""));
        if (!isMerge) {
            saved.remove("_packs");
            if (!packUrl.isEmpty()) saved.put("_baseUrl", packUrl);
        } else {
            JSONObject packs = saved.optJSONObject("_packs");
            if (packs == null) {
                packs = new JSONObject();
                saved.put("_packs", packs);
            }
            JSONObject prevPack = packs.optJSONObject(packId);
            packSnap.put("order", prevPack != null ? prevPack.optInt("order", 0) : nextPackOrder(packs));
            packs.put(packId, packSnap);
            if (prevBase.isEmpty() && !packUrl.isEmpty()) saved.put("_baseUrl", packUrl);
            /*
             * 追加包的直播源并入 lives（按 url 去重）。
             * 单包时 lives 是独立的；多包若不并，B 的直播频道在合并后就丢了，
             * 不满足“独立能用 → 合并后仍一样”。
             */
            JSONArray packLives = packSnap.optJSONArray("lives");
            if (packLives != null && packLives.length() > 0) {
                JSONArray lives = saved.optJSONArray("lives");
                if (lives == null) lives = new JSONArray();
                java.util.Set<String> seenLive = new java.util.HashSet<>();
                for (int i = 0; i < lives.length(); i++) {
                    JSONObject o = lives.optJSONObject(i);
                    if (o != null) seenLive.add(o.optString("url", ""));
                }
                for (int i = 0; i < packLives.length(); i++) {
                    JSONObject o = packLives.optJSONObject(i);
                    if (o == null) continue;
                    String u = o.optString("url", "");
                    if (u.isEmpty() || !seenLive.add(u)) continue;
                    lives.put(new JSONObject(o.toString()));
                }
                saved.put("lives", lives);
            }
        }
        saved.put("_activeUrl", url);
        /*
         * 可选的整表切换：用户明确勾了「同时替换解析/规则等表」才做。
         * 只替换配置里真的带了且非空的表 —— 缺表保留本地，避免把功能清空。
         */
        if (!isMerge && replaceTables) {
            for (String table : core.ConfigFetch.CONFIG_TABLES_TO_REPLACE_ON_SWITCH) {
                JSONArray fromImport = doc.optJSONArray(table);
                if (fromImport != null && fromImport.length() > 0) {
                    saved.put(table, fromImport);
                }
            }
        }
        /*
         * ★ 本地还没有的非 sites 表，用**本次导入的那份配置**补齐。
         *
         * 上面"保留原有七表"的前提是本地已有一份完整基线。但 TV 端首次
         * 导入时本地只有 `{}`（GatewayServer.syncConfigFile 建的空壳），
         * 于是导入完磁盘上只剩 sites —— 实测 doh/hosts 全丢，而
         * LocalDns 要靠 doh 表启用 DoH，缺了就有一批源永远搜不到
         * （Gulu/Gz360/AppRJ 等，见 LocalDns 的实测数字）。
         *
         * 只在本地缺失时补，已有的优先：用户手动改过的 parses/规则
         * 不该被下一次导入覆盖掉。
         */
        for (String table : core.ConfigFetch.CONFIG_TABLES_TO_SEED) {
            boolean missing = saved.optJSONArray(table) == null
                    || saved.optJSONArray(table).length() == 0;
            if (!missing) continue;
            JSONArray fromImport = doc.optJSONArray(table);
            if (fromImport != null && fromImport.length() > 0) {
                saved.put(table, fromImport);
            }
        }
        /*
         * lives 不再在这里"猜"。
         *
         * 原来这里有个 replaceDeadLives：本地 lives 全是内网/回环地址时才用
         * 导入的那份替换。那段启发式**之所以存在，就是因为直播源没有自己的
         * 入口**，只能搭 sites 导入这趟车，于是要猜用户这份 lives 是不是想换掉。
         * 现在 /api/lives 能单独增删了，导入只管 sites，语义干净：
         * 本地为空时由上面的 core.ConfigFetch.CONFIG_TABLES_TO_SEED 补一次，其余一律不动。
         */
        // 写盘 + 重建必须串行：DataPaths.write 的临时文件是固定的
        // "config.sites.json.tmp"，两个导入并发时第二个会撞 AccessDenied /
        // NoSuchFileException（实测 10 并发导入挂 4 个）。锁住整段而不是只锁
        // SITES，否则"文件已写、表还没重建"的中间态会被另一个导入当成基线。
        synchronized (IMPORT_LOCK) {
            /*
             * 覆盖前先备份当前配置。
             *
             * <p>导入是**破坏性**的：它整表替换 sites。用户点错一个仓、
             * 或者挑到"站点数很多但一个都加载不了"的仓之后，
             * 原来的 270 站就没了，而且界面上没有任何回退入口。
             * 这里每次导入前把旧文件存成 config.sites.json.bak，
             * 前端提供「恢复上一次配置」按钮。
             *
             * <p>只留一份（不按时间戳堆）：备份的意义是"撤销刚才那一次"，
             * 留十份只会占地方且让用户不知道该选哪个。
             */
            // 追加：TV 同步只有一份 base，先把所有站点 jar 按各自包地址绝对化
            if (isMerge) absolutizeSavedJars(saved);
            backupConfigBeforeImport();
            if (!core.DataPaths.write("config.sites.json", saved.toString())) {
                sendJson(ex, 500, "{\"code\":-1,\"msg\":\"cannot write config.sites.json\"}");
                return;
            }
            invalidateConfigTables();
            // key 还在但 api 换了的站：清掉旧的停用/健康记录，别压住新站
            pruneHealthForChangedApi(existingSites, plan.optJSONArray("sites"));

            /*
             * Park 源脚本：config 顶层声明了 parkSources 时，从**同一个源服务**
             * 拉全部脚本落 {appData}/park-sources —— drpy/park 引擎的
             * PARKRT_SOURCES 默认就指向这里（PC 插件 manifest 已配）。
             *
             * 为什么在导入里做：源脚本跟源链走（与 py-scripts 同语义），
             * 用户导入 18no 仓后 park 站直接可用，不需要第二套分发机制。
             * 失败只记日志 —— 站点配置已经写成功了，不能因脚本下载把导入判死。
             */
            String parkSrc = doc.optString("parkSources", "").trim();
            if (!parkSrc.isEmpty()) {
                int nPark = syncParkSources(parkSrc, proxies);
                core.LogBuffer.info("import", "park-sources 同步 " + nPark + " 个脚本 ← " + parkSrc);
            }

            /*
             * HGhubX 源包：与 parkSources 平级的 hgxSources。
             * 包由导入期落到 {appData}/hgx-sources，站点的 api 是 `hgx:<manifest.id>`；
             * 单个坏包只跳过，不阻断导入（理由同 park）。
             */
            String hgxSrc = doc.optString("hgxSources", "").trim();
            if (!hgxSrc.isEmpty()) {
                int nHgx = syncHgxSources(hgxSrc, proxies);
                core.LogBuffer.info("import", "hgx-sources 同步 " + nHgx + " 个包 ← " + hgxSrc);
            }

            // 重建站点表。loadMultiInstances 只在 main() 里跑一次，导入后必须再跑，
            // 否则 /api/sites 还是旧表——文件写了但运行时不认，用户会以为导入没生效。
            rebuildSites();
        }

        /*
         * 同步端上的第二套表（TV 的 LocalSites）。
         *
         * ★ 踩过（2026-11-06 实测）：设置页走 /api/config/import 导入后，
         *   网关 47 站、端上 jar 表却是空的，jar 站点全部 ClassNotFoundException，
         *   界面却显示"导入成功"。原因是端上执行另有一张 SharedPreferences 表，
         * 放在锁外：平台侧要读配置、写 prefs、清 loader，不该占着导入锁。
         */
        /*
         * 多包：同步给 TV 的必须是**合并后的 saved**，不是新包原文。
         * 传原文时 B 的站没有下放的 jar、端上表也看不到 A 的站；
         * 合并后的配置里 jar 已绝对化、_packs 已写入，端上照单执行即可。
         */
        platform.Bridge.notifyConfigImported(saved.toString(), url, !isMerge);

        JSONObject res = new JSONObject()
                .put("ok", true)
                .put("imported", true)
                .put("url", url)
                .put("mode", isMerge ? "merge" : "replace")
                .put("sites", okCount)
                // 写进站点表的条数（含不可实现的），与 sites（可用数）分开报
                .put("configured", kept.length())
                .put("totalSites", siteCount())
                .put("skipped", skipped)
                // 未生效站点（配置里有、本构建加载不了）：key/name/api/reason
                // 字段名不能叫 pending：GET /api/config/import 的同名字段是后台任务布尔
                .put("pendingSites", pendingSitesJson())
                // 每条 jar 的装载结果：ok / md5Ok / encrypted / error
                .put("jars", jarsJsonSafe())
                .put("depot", depotOut)
                // 当前生效的仓（多仓切换后前端据此打「当前」标记）
                .put("active", activeRepo)
                .put("dex2jvm", dex2jvm)
                // true = 站点表已落盘，jar 转换在后台继续（前端要显示"转换中"）
                .put("deferred", deferConvert)
                // 导入完成后也回一份 diff：用户要知道"这次到底加了什么、丢了什么"，
                // 而不是只看到一个站点总数
                .put("diff", diff)
                // 让前端能立刻显示「恢复上一次配置」：导入刚把旧配置挪进备份
                .put("backup", configBackupInfo());
        /*
         * 「导入成功但一个站都用不了」是 issue #9 的核心误报：
         * 旧响应只有 sites(可用) 与 totalSites(同样按可用算)，两个数字都是 0/1，
         * 用户以为导入失败。这里直接给一句能行动的话。
         */
        int implemented = siteCount();
        int builtin = implementedBaselineCount();
        if (okCount > 0 && implemented <= builtin) {
            String why;
            if (core.Jars.hasEncrypted()) {
                why = core.Jars.encryptedReason();
            } else if (core.Jars.hasFailure()) {
                why = "源 jar 未加载：" + firstLine(core.Jars.lastError());
            } else {
                why = "源 jar 未加载或缺少对应类";
            }
            res.put("hint", "已写入 " + kept.length() + " 站，当前只有 " + implemented
                    + " 站可用（" + why + "）");
        }
        res.put("jarsHint", core.Jars.hasFailure()
                ? "有源 jar 未装载，相关站点在本构建不可用" : "");
        // 多仓：记下索引/当前仓，重启后设置页仍能一键切换
        depotRemember(url, isDepot, activeRepo, isDepot ? depotOut : null);
        /*
         * 换成别的单仓地址后，缓存里那份多仓列表就不再代表当前配置：
         * 打上"已切走"标记，前端据此不摆出来（重新探测会清掉标记）。
         */
        depotMarkDetached(depotForeign(url));
        // 让前端立刻收起仓列表，不用再发一次 GET
        res.put("detached", depotForeign(url));
        recordImportHistory(url, okCount, siteCount(), isMerge ? "merge" : "replace");
        lastImport = res;
        System.out.println("[import:" + (isMerge ? "merge" : "replace") + "] " + url
                + " -> " + okCount + " sites, " + skipped.length() + " skipped, table now "
                + sitesSize());
        sendJson(ex, 200, res.toString());
    }

    public static void handleHistory(HttpExchange ex) throws Exception {
            // DELETE ?url=... = 删除一条历史记录（2026-12-07 用户反馈）。
            // 只动 config.import.history.json，不碰当前配置/备份。
            if ("DELETE".equalsIgnoreCase(ex.getRequestMethod())) {
                Map<String, String> hq = Api.query(ex);
                sendJson(ex, 200, importHistoryRemove(hq.get("url")));
                return;
            }
            sendJson(ex, 200, importHistoryJson());
            return;
    }
    public static void handleBackup(HttpExchange ex) throws Exception {
            String m = ex.getRequestMethod();
            if ("DELETE".equalsIgnoreCase(m)) {
                boolean gone = false;
                try {
                    gone = java.nio.file.Files.deleteIfExists(
                            core.DataPaths.file(CONFIG_BACKUP).toPath());
                } catch (Exception ignored) {
                }
                sendJson(ex, 200, new JSONObject().put("ok", true)
                        .put("removed", gone)
                        .put("backup", configBackupInfo()).toString());
                return;
            }
            if ("POST".equalsIgnoreCase(m)) {
                if (!configBackupInfo().optBoolean("exists")) {
                    sendJson(ex, 404, "{\"code\":-1,\"msg\":\"没有可恢复的备份\"}");
                    return;
                }
                boolean ok = restoreConfigBackup();
                sendJson(ex, ok ? 200 : 500, new JSONObject().put("ok", ok)
                        .put("sites", siteCount())
                        .put("backup", configBackupInfo()).toString());
                return;
            }
            sendJson(ex, 200, new JSONObject().put("ok", true)
                    .put("backup", configBackupInfo()).toString());
            return;
    }
    public static void handleSiteRemove(HttpExchange ex) throws Exception {
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                sendJson(ex, 405, "{\"code\":-1,\"msg\":\"POST only\"}");
                return;
            }
            String key;
            try {
                JSONObject in = new JSONObject(Api.read(ex.getRequestBody()));
                key = in.optString("key", "").trim();
            } catch (Exception e) {
                sendJson(ex, 400, "{\"code\":-1,\"msg\":\"bad json body\"}");
                return;
            }
            if (key.isEmpty()) {
                sendJson(ex, 400, "{\"code\":-1,\"msg\":\"missing key\"}");
                return;
            }
            int removed = removeConfigSite(key);
            if (removed <= 0) {
                sendJson(ex, 404, "{\"code\":-1,\"msg\":\"配置里没有这个站（内置站不能删）\"}");
                return;
            }
            sendJson(ex, 200, new JSONObject().put("ok", true)
                    .put("removed", removed).put("sites", siteCount()).toString());
            return;
    }
    public static void handlePacks(HttpExchange ex) throws Exception {
            sendJson(ex, 200, packsJson().toString());
            return;
    }
    public static void handlePacksRemove(HttpExchange ex) throws Exception {
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                sendJson(ex, 405, "{\"code\":-1,\"msg\":\"POST only\"}");
                return;
            }
            String id;
            try {
                JSONObject in = new JSONObject(Api.read(ex.getRequestBody()));
                id = in.optString("id", "").trim();
            } catch (Exception e) {
                sendJson(ex, 400, "{\"code\":-1,\"msg\":\"bad json body\"}");
                return;
            }
            if (id.isEmpty()) {
                sendJson(ex, 400, "{\"code\":-1,\"msg\":\"missing id\"}");
                return;
            }
            JSONObject r = removeConfigPack(id);
            if (r == null) {
                sendJson(ex, 404, "{\"code\":-1,\"msg\":\"没有这个追加包（基础包不能卸载）\"}");
                return;
            }
            sendJson(ex, 200, r.toString());
            return;
    }
    public static void handleExport(HttpExchange ex) throws Exception {
            String pack = Api.query(ex).getOrDefault("pack", "");
            JSONObject out = exportConfigJson(pack);
            if (out == null) {
                sendJson(ex, 404, "{\"code\":-1,\"msg\":\"没有这个包\"}");
                return;
            }
            sendJson(ex, 200, out.toString());
            return;
    }
    public static void handleCatVod(HttpExchange ex) throws Exception {
            sendJson(ex, 200, catVodConfigJson(ex));
            return;
    }
    public static void handleSpiderJarRoute(HttpExchange ex) throws Exception {
            handleSpiderJar(ex);
            return;
    }
}
