package sources;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 苹果CMS（maccms）直连源：把 采集站 的公开 JSON 接口当站点用，**不依赖 spider.jar**。
 *
 * <p><b>为什么要有这一层</b>：社区 90% 的"源"其实是 苹果CMS 采集站
 * （{@code /api.php/provide/vod}），它们只暴露三个动作：最新列表、搜索、详情。
 * 以前这些站点在配置里能导入（{@code type=1}），但 {@code call()} 没有 http 分支，
 * 直接落到 {@code instance()} 撞 ClassNotFoundException —— 导入报告写着
 * "苹果CMS直连"，实际一个都不能用。
 *
 * <p><b>和 jar 源的区别</b>：这里不发任何协议转换，采集站返回的
 * {@code vod_play_from}/{@code vod_play_url} 本身就是 CatVod 契约格式
 * （{@code a$$$b} + {@code 第1集$url#第2集$url}），原样透传即可。
 *
 * <p><b>实测的两个坑（2026-11-06）</b>：
 * <ul>
 *   <li>{@code ac=list} 的条目**没有 vod_pic**，卡片会是空色块 → 列表也用
 *       {@code ac=detail}（46~325KB / 0.7~3.2s，可接受）</li>
 *   <li>分类过滤**不统一**：{@code type_id=2} 在 ikunzy/maotaizy/360zy 全被忽略
 *       （返回所有类型），{@code t=2} 只在 maotaizy 生效。所以不能照文档写，
 *       要先探一次"这个站到底认不认"，不认就只给"最新更新"一个 tab，
 *       免得用户点"电影"看到一堆综艺。</li>
 * </ul>
 */
public final class CmsSource {

    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) "
                    + "Chrome/120.0.0.0 Safari/537.36";
    private static final int CONNECT_MS = 3_000;
    private static final int READ_MS = 6_000;
    /** 首页/能力探测缓存：同一个站 10 分钟内不重复探 */
    private static final long TTL_MS = 10 * 60 * 1000L;
    /** 失败缓存：只挡"同一个站连点几次"，不长期掩盖源站恢复 */
    private static final long FAIL_TTL_MS = 60 * 1000L;

    /**
     * 分类页短缓存（2026-11-30 性能批）。
     *
     * <p>首页的 `/home` 早就有 10 分钟缓存，但 `/category` 一直直连源站 ——
     * 于是"从详情返回首页/分类"每次都要重新打一次源站（连 3s / 读 6s），
     * 用户看到的就是骨架屏重来。分类页内容变化很慢，2 分钟内直接复用。
     * 换分类/翻页各自是独立 key，互不影响；用户手动刷新最多多等 2 分钟。
     */
    private static final long CAT_TTL_MS = 2 * 60_000L;
    private static final int CAT_MAX = 400;
    private static final Map<String, CatCache> CAT_CACHE = new ConcurrentHashMap<>();

    private static final class CatCache {
        final long at = System.currentTimeMillis();
        final String json;

        CatCache(String json) {
            this.json = json;
        }
    }

    private static final Map<String, Cache> CACHE = new ConcurrentHashMap<>();

    private static final class Cache {
        final long at = System.currentTimeMillis();
        final String home;
        final String filterParam;
        /** 探测失败（网络）用短 TTL：不能把"这次没连上"当成"这个站不支持分类"记 10 分钟 */
        final long ttl;
        /** 这个站只认叶子分类（一级分类请求回空）→ 首页 tab 直接铺子类 */
        final boolean leafTabs;

        Cache(String home, String filterParam) {
            this(home, filterParam, TTL_MS, false);
        }

        Cache(String home, String filterParam, long ttl) {
            this(home, filterParam, ttl, false);
        }

        Cache(String home, String filterParam, long ttl, boolean leafTabs) {
            this.home = home;
            this.filterParam = filterParam;
            this.ttl = ttl;
            this.leafTabs = leafTabs;
        }

        boolean alive() {
            return System.currentTimeMillis() - at < ttl;
        }
    }

    private CmsSource() {
    }

    /**
     * 分派一次调用。
     *
     * @return CatVod 契约 JSON；{@code null} = 本层不实现（play/live/action），
     *         由 {@code call()} 走空结构兜底，不能变成 500
     */
    public static String invoke(String apiBase, String action, String body) {
        if (apiBase == null || apiBase.isEmpty()) return null;
        String base = normalize(apiBase);
        JSONObject b = new JSONObject();
        if (body != null && !body.trim().isEmpty()) {
            try {
                b = new JSONObject(body);
            } catch (Throwable ignored) {
            }
        }
        try {
            switch (action) {
                case "home":
                    return home(base);
                case "category": {
                    String id = b.optString("id", b.optString("tid", ""));
                    String page = b.optString("page", b.optString("pg", "1"));
                    return category(base, id, page);
                }
                case "detail": {
                    String id = b.optString("id", b.optString("ids", ""));
                    return detail(base, firstId(id));
                }
                case "search": {
                    String wd = b.optString("wd", b.optString("key", ""));
                    String pg = b.optString("pg", b.optString("page", "1"));
                    return search(base, wd, pg);
                }
                /*
                 * 播放：前端只发 {flag, id}，且两种 id 都会出现——
                 *   · 普通入口 id = vod_id（此时取该线路第 1 集）
                 *   · 从详情页点某一集时 id 已经是**整条 url**（见 PlayView 传 ep.url）
                 * 不做这个分支时播放页只显示「该源未提供播放地址」，
                 * 前面 search/detail 全对也没用（实测 TV 端就是这样）。
                 */
                case "play": {
                    String flag = b.optString("flag", "");
                    String id = b.optString("id", b.optString("vod", ""));
                    return play(base, flag, id);
                }
                default:
                    return null;
            }
        } catch (Throwable t) {
            // 源站挂了是常态（57/69 存活），不能让一条错误把整轮搜索打挂
            return "{\"list\":[]}";
        }
    }

    // ---------------------------------------------------------------- 三个动作

    private static String home(String base) throws Exception {
        Cache c = probe(base);
        return c.home;
    }

    private static String category(String base, String id, String page) throws Exception {
        int pg = pageNum(page);
        String tid = id == null ? "" : id.trim();
        Cache c = probe(base);
        String q = "ac=detail&pg=" + pg;
        if (!tid.isEmpty() && !"0".equals(tid)) {
            String param = c.filterParam;
            if (param == null) {
                // 这个站不认分类参数：宁可回空，也不要把综艺当电影推给用户
                return "{\"list\":[]}";
            }
            q = "ac=detail&pg=" + pg + "&" + param + "=" + enc(tid);
        }
        // 分类页短缓存：key 带 base/tid/页码（见 CAT_TTL_MS）
        String ck = base + "|" + tid + "|" + pg;
        CatCache hit = CAT_CACHE.get(ck);
        if (hit != null && System.currentTimeMillis() - hit.at < CAT_TTL_MS) return hit.json;
        JSONObject j = get(base, q);
        if (j == null) return "{\"list\":[]}";
        String json = listJson(j);
        if (CAT_CACHE.size() > CAT_MAX) {
            long now = System.currentTimeMillis();
            CAT_CACHE.entrySet().removeIf(e -> now - e.getValue().at > CAT_TTL_MS);
        }
        CAT_CACHE.put(ck, new CatCache(json));
        return json;
    }

    private static String detail(String base, String id) throws Exception {
        if (id == null || id.isEmpty()) return "{\"list\":[]}";
        JSONObject j = get(base, "ac=detail&ids=" + enc(id));
        if (j == null) return "{\"list\":[]}";
        JSONArray arr = j.optJSONArray("list");
        if (arr == null || arr.length() == 0) return "{\"list\":[]}";
        JSONObject v = arr.optJSONObject(0);
        if (v == null) return "{\"list\":[]}";
        JSONObject out = new JSONObject();
        out.put("list", new JSONArray().put(toDetail(v)));
        return out.toString();
    }

    /**
     * 播放：把 id/flag 解析成一条直链。
     *
     * <p>两种入参都要认（前端两个入口各发一种）：
     * <ul>
     *   <li>{@code id} 是整条 url —— 详情页点某一集时就是这样，直接用</li>
     *   <li>{@code id} 是 vod_id —— 取 {@code flag} 那条线路的第 1 集</li>
     * </ul>
     *
     * <p>采集站的线路名形如 {@code 360zy$$$lzm3u8}，与 url 的 {@code $$$} 分段一一对应，
     * 所以选定 flag 后必须用**同一序号**取那段 url，不能按名字猜。
     */
    private static String play(String base, String flag, String id) throws Exception {
        if (id == null || id.isEmpty()) return playJson("");
        // 已经是整条地址：详情页传来的 ep.url，直接用
        if (id.startsWith("http")) return playJson(id);

        JSONObject j = get(base, "ac=detail&ids=" + enc(id));
        if (j == null) return playJson("");
        JSONArray arr = j.optJSONArray("list");
        if (arr == null || arr.length() == 0) return playJson("");
        JSONObject v = arr.optJSONObject(0);
        if (v == null) return playJson("");

        String[] froms = v.optString("vod_play_from", "").split("\\$\\$\\$");
        String[] lines = v.optString("vod_play_url", "").split("\\$\\$\\$");
        int idx = 0;
        String want = flag == null ? "" : flag.trim();
        if (!want.isEmpty()) {
            for (int i = 0; i < froms.length && i < lines.length; i++) {
                if (froms[i].trim().equals(want)) {
                    idx = i;
                    break;
                }
            }
        }
        if (idx >= lines.length) return playJson("");
        String first = lines[idx].split("#")[0];
        String url = first.contains("$") ? first.substring(first.indexOf('$') + 1) : first;
        return playJson(url);
    }

    /** CatVod 的 playerContent 形状：{@code {"parse":0,"url":"..."}}，不是 list。 */
    private static String playJson(String url) throws Exception {
        JSONObject o = new JSONObject();
        /*
         * 采集站有两类集地址：
         *   · 直链 m3u8 / mp4 → 自己播
         *   · 网页中转页（{@code /share/<hash>}、{@code /play/<hash>}）→ 必须走第三方解析
         * 判据是**路径里没有媒体扩展名**且落在 /share/ 或 /play/ 下：这类地址直接
         * 请求只会拿到 HTML，交给 hls.js 就是黑屏。
         *
         * 只判 /share/ 不够（实测 2026-12）：光速资源、新浪点播、红牛资源、金鹰资源
         * 等 17 个采集站的线路是 {@code https://host/play/<hash>}，之前按 parse=0
         * 直接丢给播放器，表现为“点播进不去 / 黑屏”，而同一部片的其它线路正常。
         * 反过来，{@code /play/xxx/index.m3u8}（虎牙系）带媒体扩展名，仍是直链。
         */
        o.put("parse", isMediaPage(url) ? 1 : 0);
        o.put("url", url);
        return o.toString();
    }

    /** 网页中转页：{@code /share/xxx} 或 {@code /play/xxx}，且路径最后一段不是媒体文件。 */
    private static boolean isMediaPage(String url) {
        if (url == null || url.isEmpty()) return false;
        String path;
        try {
            path = new java.net.URL(url).getPath();
        } catch (Throwable t) {
            path = url;
        }
        if (path == null) path = "";
        String lower = path.toLowerCase(java.util.Locale.ROOT);
        if (lower.endsWith(".m3u8") || lower.endsWith(".mp4") || lower.endsWith(".m4v")
                || lower.endsWith(".mkv") || lower.endsWith(".flv") || lower.endsWith(".ts")
                || lower.endsWith(".mov") || lower.endsWith(".webm") || lower.endsWith(".mp3")
                || lower.endsWith(".m4a") || lower.endsWith(".aac")) {
            return false;
        }
        return lower.contains("/share/") || lower.contains("/play/");
    }

    private static String search(String base, String wd, String page) throws Exception {
        if (wd == null || wd.trim().isEmpty()) return "{\"list\":[]}";
        JSONObject j = get(base, "ac=detail&wd=" + enc(wd.trim()) + "&pg=" + pageNum(page));
        if (j == null) return "{\"list\":[]}";
        return listJson(j);
    }

    // ---------------------------------------------------------------- 能力探测

    /**
     * 探一次这个站认哪种分类参数，并顺带把首页 tab 表缓存下来。
     *
     * <p>判据是"返回条目的 type_id 是否真的等于请求的那个"——采集站对不认识的
     * 参数**不报错、直接返回全部类型**（实测 ikunzy 请求 type_id=2 回来的是
     * 港台综艺/动作片/日漫混排），只看"有没有返回"会全部误判成支持。
     */
    private static Cache probe(String base) throws Exception {
        Cache c = CACHE.get(base);
        if (c != null && c.alive()) return c;

        /*
         * ★ 必须用 ac=list 取 class：实测（ikunzy/maotaizy）ac=detail 的响应里
         *   **没有 class 数组**，用 detail 探测会永远拿不到分类，
         *   表现是首页只有"最新更新"一个 tab。
         */
        JSONObject first = get(base, "ac=list&pg=1");
        JSONArray classes = first == null ? null : first.optJSONArray("class");
        if (classes == null || classes.length() == 0) {
            /*
             * 有些站（实测 www.msnii.com）接口**完全不返回 class**，但 t=<id> 分类
             * 是有效的 —— 只给"最新更新"时用户会以为源坏了。这里从最新几页里收集
             * 真实出现过的 type_id，探一次 t 参数；有效就给「分类 <id>」tab。
             * 名字只能给 ID：同一站的 list/detail 里 type_name 也是空。
             */
            java.util.LinkedHashSet<String> ids = new java.util.LinkedHashSet<>();
            collectTypeIds(first, ids);
            for (int pg = 2; pg <= 3 && ids.size() < 12; pg++) {
                collectTypeIds(get(base, "ac=detail&pg=" + pg), ids);
            }
            String param = null;
            if (!ids.isEmpty()) {
                // 同一个站也可能头几个 type_id 恰好没有条目（实测），试到第 4 个为止
                int tried = 0;
                for (String probe : ids) {
                    if (tried++ >= 4) break;
                    JSONObject t = get(base, "ac=detail&pg=1&t=" + enc(probe));
                    if (t == null) continue;
                    if (typeMatches(t, probe, null)) {
                        param = "t";
                        break;
                    }
                }
            }
            JSONArray derived = new JSONArray();
            if (param != null) {
                java.util.List<String> sorted = new java.util.ArrayList<>(ids);
                sorted.sort((a, b) -> {
                    try {
                        return Integer.compare(Integer.parseInt(a), Integer.parseInt(b));
                    } catch (Throwable t) {
                        return a.compareTo(b);
                    }
                });
                int n = 0;
                for (String id : sorted) {
                    if (n++ >= 30) break;
                    derived.put(new JSONObject().put("type_id", id).put("type_name", "分类 " + id));
                }
            }
            // 连不上、或这个站不返回 class：至少给"最新更新"，别让首页整行空着。
            // 网络失败用短 TTL，避免一次超时把"分类不可用"记 10 分钟。
            Cache only = new Cache(homeJson(derived, derived.length() > 0, false, null), param,
                    first == null ? FAIL_TTL_MS : TTL_MS, false);
            CACHE.put(base, only);
            return only;
        }

        /*
         * 候选分类要**多备几个**，不能只试第一个：
         *   · 实测牛牛点播（2026-12）t=1/2/3/4（电影/电视剧/综艺/动漫）全回空，
         *     真能出片的是 t=30（日韩动漫）这类子分类；只试第一个一级分类就判定
         *     "这个站不认分类"，首页退化成只有「最新更新」一个 tab。
         *   · 实测非凡/ffzy5 这类站 t=1（"电影片"）回空，但 t=11（"剧情片"）正常，
         *     所以一级分类不行时还要继续试叶子分类。
         *
         * 顺序有讲究（探测请求是首页首帧的净延迟，源站单个请求实测 0.6~4s）：
         *   · 有 type_pid 的站（分类树明确）→ 一级在前、叶子在后，跟原来一致
         *   · 扁平的站（牛牛点播 59 个分类全无 type_pid）→ **先试最新列表里真实
         *     出现过的 type_id**，这些现在就有片、第一个就中；否则得从 1 号空
         *     父分类开始一个个试，首页白等 5~10s
         */
        java.util.LinkedHashMap<String, Integer> seen = new java.util.LinkedHashMap<>();
        collectTypeIds(first, seen);
        java.util.List<String[]> tops = new java.util.ArrayList<>();
        java.util.List<String[]> leaves = new java.util.ArrayList<>();
        for (int i = 0; i < classes.length(); i++) {
            JSONObject o = classes.optJSONObject(i);
            if (o == null) continue;
            String id = o.optString("type_id", "");
            if (id.isEmpty()) continue;
            if (o.optInt("type_pid", 0) == 0) tops.add(new String[]{id, "0"});
            else leaves.add(new String[]{id, "1"});
        }
        java.util.List<String[]> cands = new java.util.ArrayList<>();
        if (!leaves.isEmpty()) {
            /*
             * 一级与叶子**交替**试：实测这类站（非凡/ffzy5）的一级分类整体回空，
             * 真能出片的是叶子（t=6 动作片）。先把叶子放进来，第二个请求就命中；
             * 一级能出片的站第一个就是它（leafTabs 因此保持 false，tab 牌面不变）。
             */
            for (int i = 0; i < 3; i++) {
                if (i < tops.size()) cands.add(tops.get(i));
                if (i < leaves.size()) cands.add(leaves.get(i));
            }
        } else {
            java.util.List<String> hot = new java.util.ArrayList<>(seen.keySet());
            hot.sort((a, b) -> Integer.compare(seen.getOrDefault(b, 0), seen.getOrDefault(a, 0)));
            for (int i = 0; i < Math.min(4, hot.size()); i++) cands.add(new String[]{hot.get(i), "0"});
            // 最新列表没覆盖到的分类再补两个，防一手"最新列表里那几个 id 恰好已下架"
            for (String[] top : tops) {
                if (cands.size() >= 6) break;
                boolean dup = false;
                for (String[] d : cands) if (d[0].equals(top[0])) { dup = true; break; }
                if (!dup) cands.add(top);
            }
        }

        String param = null;
        boolean leafTabs = false;
        // 按"哪个参数" + "哪个分类"分别记录空分类，最后只剔掉生效参数下的空 tab
        java.util.Set<String> emptyT = new java.util.HashSet<>();
        java.util.Set<String> emptyTypeId = new java.util.HashSet<>();
        boolean[] netFail = {false};
        for (int round = 0; round < 2 && param == null; round++) {
            String p = round == 0 ? "t" : "type_id";
            /*
             * 串行探测：命中即停，平均只打 1~2 个请求；候选最多 6 个、响应 2~6KB，
             * 并发收益不大（实测 4 个并发 0.8s），反而有站点在突发并发下变差
             * （实测并发 10 个 ac=list：一个拖到 14.9s、一个直接超时）。
             * 命中不了就退化成"只有最新更新"：宁可少 tab，也不让首页等几十秒。
             */
            int[] hit = scanParam(base, cands, p, round == 0 ? emptyT : emptyTypeId, netFail, classes);
            if (hit != null) {
                param = p;
                leafTabs = hit[0] == 1;
            }
        }
        if (param != null && !leafTabs) {
            /*
             * 铺一级 tab 的站要额外把空的一级分类剔掉：实测光速资源/新浪点播的「电视剧」
             * 一级分类回空，但探测阶段只试到命中的第一个（电影），后面几个从没被验证过 ——
             * 用户点进去就是一页空，比少几个 tab 更像"源坏了"。
             *
             * 扁平站（无 type_pid）只探前 4 个：class 表头通常是 电影/电视剧/综艺/动漫
             * 这类伞形父分类，59 个分类全探会打源站几十个请求；有 type_pid 的站一级
             * 分类一般不超过 8 个，全探也就一次并行。
             */
            int cap = leaves.isEmpty() ? 4 : 8;
            pruneEmptyHeads(base, tops.subList(0, Math.min(cap, tops.size())), param,
                    "t".equals(param) ? emptyT : emptyTypeId, netFail);
        }
        Cache fresh = new Cache(homeJson(classes, param != null, leafTabs,
                "t".equals(param) ? emptyT : "type_id".equals(param) ? emptyTypeId : null), param,
                netFail[0] && param == null ? FAIL_TTL_MS : TTL_MS, leafTabs);
        CACHE.put(base, fresh);
        return fresh;
    }

    /**
     * 实测扁平站头几个 tab 是不是空伞形分类，是就剔掉。
     *
     * <p>这类站在 {@code ac=list} 里**不给 {@code type_pid}**，父子关系无法从字段推断，
     * 只能真请求一次。4 个并发小请求（每个 2KB）实测 0.8s，结果随首页一起缓存 10 分钟；
     * 串行试会额外多等 2~4s（源站单请求 0.6~4s）。
     */
    private static void pruneEmptyHeads(String base, java.util.List<String[]> heads, String param,
                                        java.util.Set<String> emptyOut, boolean[] netFail) {
        if (heads.isEmpty()) return;
        JSONObject[] res = new JSONObject[heads.size()];
        Thread[] ts = new Thread[heads.size()];
        for (int i = 0; i < heads.size(); i++) {
            final int idx = i;
            ts[i] = new Thread(() -> res[idx] =
                    get(base, "ac=list&pg=1&" + param + "=" + enc(heads.get(idx)[0])), "cms-probe");
            ts[i].setDaemon(true);
            ts[i].start();
        }
        for (Thread t : ts) {
            try {
                t.join(CONNECT_MS + READ_MS + 1_000L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
        for (int i = 0; i < heads.size(); i++) {
            if (res[i] == null) {
                netFail[0] = true;
                continue;
            }
            if (isEmptyList(res[i])) emptyOut.add(heads.get(i)[0]);
        }
    }

    /**
     * 串行探一组候选分类，看参数 {@code p}（{@code t} / {@code type_id}）这个站认不认。
     *
     * <p>探测一律用 {@code ac=list}：同一份 {@code type_id} 都在，响应 2~6KB；
     * {@code ac=detail} 一次 50~300KB，扫几个候选就是几 MB。
     *
     * @return {@code {0}} = 命中的是一级分类（首页铺一级），{@code {1}} = 命中的是叶子分类
     *         （首页铺子类）；{@code null} = 这轮没探出来（参数被忽略 / 全回空 / 没连上）
     */
    private static int[] scanParam(String base, java.util.List<String[]> cands, String p,
                                   java.util.Set<String> emptyOut, boolean[] netFail,
                                   JSONArray classes) {
        /*
         * 两种失败要区别对待：
         *   · 回空表 → 可能只是这个分类没片，换下一个候选继续试（响应小、便宜）
         *   · 有片但 type_id 全是别的 → 这个参数被站方忽略，再试其他分类也是一样的
         *     结果，直接结束这一轮（不能把综艺当电影推给用户）
         */
        for (String[] cand : cands) {
            JSONObject j = get(base, "ac=list&pg=1&" + p + "=" + enc(cand[0]));
            if (j == null) {
                // 这次没连上 ≠ 这个站不支持分类，不能按 10 分钟缓存
                netFail[0] = true;
                continue;
            }
            if (typeMatches(j, cand[0], classes)) return new int[]{"1".equals(cand[1]) ? 1 : 0};
            if (isEmptyList(j)) {
                emptyOut.add(cand[0]);
                continue;
            }
            return null;
        }
        return null;
    }

    /** 收集列表里出现过的 type_id（无 class 的站点只能靠这个反推分类）。 */
    private static void collectTypeIds(JSONObject j, java.util.Set<String> out) {
        if (j == null) return;
        JSONArray arr = j.optJSONArray("list");
        if (arr == null) return;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String tid = o.optString("type_id", "");
            if (!tid.isEmpty()) out.add(tid);
        }
    }

    /** 同上，但要数出每个 type_id 出现了几次（扁平的站拿"最热分类"当第一个探测目标）。 */
    private static void collectTypeIds(JSONObject j, java.util.Map<String, Integer> out) {
        if (j == null) return;
        JSONArray arr = j.optJSONArray("list");
        if (arr == null) return;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String tid = o.optString("type_id", "");
            if (!tid.isEmpty()) out.merge(tid, 1, Integer::sum);
        }
    }

    /** 这一次响应里一条都没有（分类可能只是没片，不代表参数不生效）。 */
    private static boolean isEmptyList(JSONObject j) {
        if (j == null) return false;
        JSONArray arr = j.optJSONArray("list");
        return arr == null || arr.length() == 0;
    }

    /**
     * 返回的条目里有 type_id，且都落在「请求的分类 + 它的子孙分类」里 → 参数真的生效了。
     *
     * <p>不能只判 {@code type_id == want}：层级采集站（实测巨量资源）请求一级
     * {@code t=1（电影）}回来的是子分类条目的 type_id（动作片/剧情片/…）——
     * 严格相等会把这些站判成"不认分类"，70 多个分类最后只剩一个「最新更新」。
     * 子分类集合从 {@code ac=list} 的 class 表按 type_pid 推出来；没有 class 表时退化成严格相等。
     */
    private static boolean typeMatches(JSONObject j, String want, JSONArray classes) {
        JSONArray arr = j.optJSONArray("list");
        if (arr == null || arr.length() == 0) return false;
        java.util.Set<String> allowed = familyOf(want, classes);
        int checked = 0;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String tid = o.optString("type_id", "");
            if (tid.isEmpty()) continue;
            if (!allowed.contains(tid)) return false;
            checked++;
            if (checked >= 3) break;
        }
        return checked > 0;
    }

    /** {@code want} 本身 + 它的所有子孙 type_id（class 表最多几十条，多轮扫到稳定即可）。 */
    private static java.util.Set<String> familyOf(String want, JSONArray classes) {
        java.util.Set<String> out = new java.util.HashSet<>();
        out.add(want);
        if (classes == null || classes.length() == 0) return out;
        for (int pass = 0; pass < 8; pass++) {
            int before = out.size();
            for (int i = 0; i < classes.length(); i++) {
                JSONObject o = classes.optJSONObject(i);
                if (o == null) continue;
                String cid = o.optString("type_id", "");
                if (cid.isEmpty()) continue;
                if (out.contains(String.valueOf(o.optInt("type_pid", 0)))) out.add(cid);
            }
            if (out.size() == before) break;
        }
        return out;
    }

    /**
     * 首页 tab 表。
     *
     * <p>{@code withTabs=false}（这个站不认分类参数）时**只给"最新更新"**：
     * 摆一排点了就空的分类比"只有一个可用分类"更糟——用户会以为源挂了。
     *
     * <p>{@code emptyIds} 是探测阶段已实测回空的分类（如牛牛点播的"电影/电视剧"
     * 这类伞形父分类）：参数生效的站也要剔掉，否则用户点了就是一页空。
     */
    private static String homeJson(JSONArray classes, boolean withTabs, boolean leafOnly,
                                   java.util.Set<String> emptyIds) throws Exception {
        JSONArray tabs = new JSONArray();
        // 空 type_id = 不带过滤，永远可用（采集站都支持最新列表）
        tabs.put(new JSONObject().put("type_id", "").put("type_name", "最新更新"));
        if (withTabs && classes != null) {
            for (int i = 0; i < classes.length(); i++) {
                JSONObject o = classes.optJSONObject(i);
                if (o == null) continue;
                // 一级分类认的站只给一级（子类太多）；只认叶子分类的站反过来，铺子类
                if ((o.optInt("type_pid", 0) != 0) != leafOnly) continue;
                String id = o.optString("type_id", "");
                String name = o.optString("type_name", "").trim();
                if (id.isEmpty() || name.isEmpty()) continue;
                if (emptyIds != null && emptyIds.contains(id)) continue;
                tabs.put(new JSONObject().put("type_id", id).put("type_name", name));
            }
        }
        JSONObject out = new JSONObject();
        out.put("class", tabs);
        out.put("filters", new JSONObject());
        return out.toString();
    }

    // ---------------------------------------------------------------- 映射

    private static String listJson(JSONObject j) throws Exception {
        JSONArray out = new JSONArray();
        JSONArray arr = j.optJSONArray("list");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                JSONObject v = toItem(o);
                if (v != null) out.put(v);
            }
        }
        JSONObject res = new JSONObject();
        int page = j.optInt("page", 1);
        int limit = j.optInt("limit", 20);
        int total = j.optInt("total", 0);
        int pages = j.optInt("pagecount", 0);
        if (pages <= 0) pages = total > 0 && limit > 0 ? (total + limit - 1) / limit : 0;
        res.put("page", page);
        res.put("pagecount", pages);
        res.put("limit", limit);
        res.put("total", total);
        res.put("list", out);
        return res.toString();
    }

    private static JSONObject toItem(JSONObject v) throws Exception {
        String id = v.optString("vod_id", "").trim();
        String name = v.optString("vod_name", "").trim();
        // 没有 id 或名字的条目点进去必然空，直接丢（采集站里确实有这类脏数据）
        if (id.isEmpty() || name.isEmpty()) return null;
        JSONObject o = new JSONObject();
        o.put("vod_id", id);
        o.put("vod_name", name);
        String pic = v.optString("vod_pic", "");
        if (!pic.isEmpty()) o.put("vod_pic", pic);
        String remarks = v.optString("vod_remarks", "");
        if (!remarks.isEmpty()) o.put("vod_remarks", remarks);
        String tn = v.optString("type_name", "");
        if (!tn.isEmpty()) o.put("type_name", tn);
        /*
         * 线路名透传（2026-11-30）：搜索卡片要显示「N 线路」。
         * 只带 from（线路名，如「量子资源$$$备用」），不带 url ——
         * url 是整部剧的集地址表，搜索阶段带出去会成倍放大响应体；
         * 集地址在详情页本来就有。
         */
        String pf = v.optString("vod_play_from", "");
        if (!pf.isEmpty()) o.put("vod_play_from", pf);
        return o;
    }

    private static JSONObject toDetail(JSONObject v) throws Exception {
        JSONObject o = new JSONObject();
        o.put("vod_id", v.optString("vod_id", ""));
        o.put("vod_name", v.optString("vod_name", ""));
        copy(v, o, "vod_pic");
        copy(v, o, "vod_content");
        copy(v, o, "vod_blurb");
        copy(v, o, "vod_year");
        copy(v, o, "vod_area");
        copy(v, o, "vod_lang");
        copy(v, o, "vod_remarks");
        copy(v, o, "vod_actor");
        copy(v, o, "vod_director");
        copy(v, o, "vod_score");
        copy(v, o, "type_name");
        /*
         * 播放线路原样透传：采集站给的就是 CatVod 契约形状
         * （from 用 $$$ 分段，url 里 集名$地址 用 # 分段）。
         * 不做任何改写——改了反而和 jar 源产出的形状不一致。
         */
        copy(v, o, "vod_play_from");
        copy(v, o, "vod_play_url");
        // 简介为空时用 blurb 兜一下，详情页不至于一片空白
        if (o.optString("vod_content", "").trim().isEmpty()) {
            String blurb = o.optString("vod_blurb", "").trim();
            if (!blurb.isEmpty()) o.put("vod_content", blurb);
        }
        return o;
    }

    private static void copy(JSONObject from, JSONObject to, String key) throws Exception {
        String val = from.optString(key, "");
        if (!val.isEmpty() && !"null".equals(val)) to.put(key, val);
    }

    // ---------------------------------------------------------------- HTTP

    /**
     * 桌面 UA 会被部分采集站按反爬规则挡掉（实测 msnii 直接 429，换 iPhone UA 就 200）。
     * 记住每个 host 最终能用的 UA，避免每次请求都先撞一次 429。
     */
    private static final String UA_MOBILE =
            "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 "
                    + "(KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1";
    private static final Map<String, String> HOST_UA = new ConcurrentHashMap<>();

    private static JSONObject get(String base, String query) {
        String host = hostOf(base);
        String ua = host == null ? UA : HOST_UA.getOrDefault(host, UA);
        int[] code = new int[1];
        JSONObject j = getOnce(base, query, ua, code, false);
        if (j != null) return j;
        if ((code[0] == 429 || code[0] == 403) && !UA_MOBILE.equals(ua)) {
            int[] again = new int[1];
            JSONObject m = getOnce(base, query, UA_MOBILE, again, false);
            if (m != null) {
                if (host != null) HOST_UA.put(host, UA_MOBILE);
                return m;
            }
            code[0] = again[0];
        }
        return null;
    }

    private static String hostOf(String url) {
        try {
            String h = new URL(url).getHost();
            return h == null ? null : h.toLowerCase(java.util.Locale.ROOT);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * @param codeOut 长度 1，回填最后一次 HTTP 码（0 = 没拿到响应），供上面判断要不要换 UA
     * @param direct  绕过 policy 代理直连（代理被 CDN 拒绝时的兜底，见下面注释）
     */
    private static JSONObject getOnce(String base, String query, String ua, int[] codeOut,
                                      boolean direct) {
        HttpURLConnection c = null;
        try {
            /*
             * 不能一律拼 "/?"：接口以文件结尾时（实测 msnii 是 /api/json.php）
             * 会变成 /api/json.php/?ac=...，站点直接 404 —— 桌面 UA 下还被 WAF
             * 先挡成 429，看上去像"限流"，其实是路径拼错。
             */
            String last = base.substring(base.lastIndexOf('/') + 1);
            String sep = last.contains(".") ? "?" : "/?";
            URL u = new URL(base + sep + query);
            c = direct ? (HttpURLConnection) u.openConnection()
                    : (HttpURLConnection) core.Outbound.open(u);
            c.setConnectTimeout(CONNECT_MS);
            c.setReadTimeout(READ_MS);
            c.setRequestProperty("User-Agent", ua);
            c.setRequestProperty("Accept", "application/json,text/plain,*/*");
            int code = c.getResponseCode();
            codeOut[0] = code;
            if (code != 200) {
                /*
                 * 采集站回 403/404 是常见事（换域名、拦 UA）。
                 * 打一行日志：不然后端日志里只剩"这个源没结果"，
                 * 和"这个词真没片"分不开（踩过：TV 端 0.3 秒返回空，
                 * 看上去像源没内容，实际是请求被拒）。
                 */
                core.LogBuffer.warn("cms", base + " HTTP " + code + " q=" + query
                        + " ua=" + (UA.equals(ua) ? "desktop" : "mobile"));
                /*
                 * 非 200 也要进出站画像：走 HTTP 代理时，代理解析不了域名会回 502
                 * （不是 UnknownHost 异常），只在日志里留一行，源健康就看不到这个源不可达。
                 */
                String host = hostOf(base);
                if (host != null) {
                    int port = base.startsWith("https") ? 443 : 80;
                    core.EgressStats.record(host, port, "http", "HTTP " + code, "CMS");
                }
                /*
                 * 代理出口被拒（403/451）或节点故障（502/503/504）→ 改直连重试一次。
                 * 实测（2026-12-13）：api.apibdzy.com 经 Clash 回 Cloudflare 挑战页，
                 * 直连就是正常 JSON —— 上百度的 3 个站因此只剩「最新更新」一个 tab。
                 * 只限采集站接口：源站/搜索本来就是要靠代理绕封锁的。
                 */
                if (!direct && core.Outbound.enabled()
                        && (code == 403 || code == 451 || code == 502
                            || code == 503 || code == 504)) {
                    core.LogBuffer.warn("cms", "代理回 " + code + "，改直连重试 " + base);
                    return getOnce(base, query, ua, codeOut, true);
                }
                return null;
            }
            byte[] bytes;
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                long total = 0;
                while ((n = in.read(buf)) != -1) {
                    total += n;
                    // 防呆上限：正常 20~300KB，超过 4MB 说明端点行为变了
                    if (total > 4L * 1024 * 1024) break;
                    bos.write(buf, 0, n);
                }
                bytes = bos.toByteArray();
            }
            String text = new String(bytes, StandardCharsets.UTF_8);
            try {
                return new JSONObject(text);
            } catch (Throwable bad) {
                /*
                 * 少量采集站回 GBK。UTF-8 解不出来时用 GBK 再试一次，
                 * 不行才认输——不做这一步的话这些站在日志里表现为
                 * "JSON 解析失败"，和"源站挂了"分不开。
                 */
                try {
                    return new JSONObject(new String(bytes, Charset.forName("GBK")));
                } catch (Throwable still) {
                    String head = new String(bytes, 0, Math.min(bytes.length, 80), StandardCharsets.UTF_8);
                    core.LogBuffer.warn("cms", base + " 非 JSON（" + bytes.length + "B）: " + head);
                    return null;
                }
            }
        } catch (Throwable t) {
            // 异常类名 + 消息一起打：Android 与 JVM 的报错文本不一样，
            // 只写"失败"在两边都查不出原因
            core.LogBuffer.warn("cms", base + " 请求异常: " + t.getClass().getSimpleName()
                    + " " + String.valueOf(t.getMessage()));
            /*
             * 出站画像：CSM 站（api 是 http 地址）的失败最容易和"防火墙拦出站"
             * 混淆——用户看到的是返回空数据，日志里也只是一行异常。这里按
             * host:port 记一笔，设置页的「出站体检」就能把超时端口列出来。
             */
            core.EgressStats.recordFromUrl(base, t, "CMS");
            // 连接层失败（代理节点挂了 / 域名被代理 DNS 污染）同样改直连一次
            if (!direct && core.Outbound.enabled()) {
                core.LogBuffer.warn("cms", "代理连接失败，改直连重试 " + base
                        + " -> " + t.getClass().getSimpleName());
                return getOnce(base, query, ua, codeOut, true);
            }
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static String normalize(String api) {
        String s = api.trim();
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        /*
         * 实测（2026-12-17 抽检）：部分订阅源把 api 写成 ".../vod/?ac=list" 或以 "?" 结尾。
         * getOnce() 会再拼 "?ac=detail"，拼出 "?ac=list/?ac=detail&ids=..."，站点把 ac
         * 当成 list，回的条目 vod_play_url 全空 —— 详情页看不到剧集（索尼/360 系）。
         * CmsSource 自己生成所有查询串，base 里残留的 ac 参数必须去掉；不能去掉其它
         * query（bdzy1 那种 pz.v88.qzz.io/?url=... 是转发入口，去掉就废了）。
         */
        if (s.endsWith("?ac=list")) s = s.substring(0, s.length() - "?ac=list".length());
        else if (s.endsWith("?")) s = s.substring(0, s.length() - 1);
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (Throwable t) {
            return s;
        }
    }

    private static int pageNum(String page) {
        try {
            int p = Integer.parseInt(page == null ? "" : page.trim());
            return p < 1 ? 1 : p;
        } catch (Throwable t) {
            return 1;
        }
    }

    private static String firstId(String ids) {
        if (ids == null) return "";
        int i = ids.indexOf(',');
        return (i < 0 ? ids : ids.substring(0, i)).trim();
    }
}
