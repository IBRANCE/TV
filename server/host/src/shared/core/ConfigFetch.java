package core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/**
 * 配置抓取与源包定位：GitHub 加速 / UA 分流 / 多仓索引项 / 配置表读取。
 *
 * <p><b>为什么能下沉</b>：这一层只做纯 HTTP 抓取与字符串/地址处理；HTTP 栈由
 * 主类经 {@link Host#fetch} 注入（<b>不新增第三份 fetchText</b>，弹幕域已有第二份），
 * 配置表读盘只依赖 core.DataPaths。主类的 fetchSourceDoc 与 routes.ConfigRoutes
 * 共用这一份实现。
 *
 * <p>jar 发现（/spider-latest.jar 与 md5）也在这里：写入侧（配置导入）与读取侧
 * （CatVod 出口、启动日志）必须看到同一个文件，不能各找各的。
 */
public final class ConfigFetch {

    private ConfigFetch() {
    }

    /** 主类注入的出站设施（配置抓取 + 相对地址绝对化）。 */
    public interface Host {
        /** 与主类 fetchTextOut 同一实现；返回文本 + 连接层是否失败。 */
        Out fetch(String url, int timeout, String referer, String ua);

        /** 与主类 resolveUrl 同一实现（多仓相对路径要用）。 */
        String resolveUrl(String base, String uri);
    }

    /** fetchText 的结果：文本 + \"连接层是否失败\"。 */
    public static final class Out {
        public final String text;
        public final boolean netFail;

        public Out(String text, boolean netFail) {
            this.text = text;
            this.netFail = netFail;
        }
    }

    private static volatile Host host;

    /** 由 ApiServer 在启动时注入一次。 */
    public static void bind(Host h) {
        host = h;
    }

    /** 相对地址绝对化（与主类 resolveUrl 同一实现；配置/包地址共用）。 */
    public static String resolveUrl(String base, String uri) {
        return host.resolveUrl(base, uri);
    }


    // ------------------------------------------------------------ GitHub 加速（配置导入）

    /** 请求体里的 proxies 数组（只接受 https、最多 8 个）。 */
    public static List<String> proxiesFromBody(JSONObject in) {
        List<String> out = new ArrayList<>();
        JSONArray arr = in == null ? null : in.optJSONArray("proxies");
        if (arr == null) return out;
        for (int i = 0; i < arr.length() && out.size() < 8; i++) {
            String s = arr.optString(i, "").trim();
            if (s.startsWith("https://") && s.indexOf(' ') < 0) out.add(s);
        }
        return out;
    }

    /** 只有公开 GitHub 文件地址才挂代理；api.github.com（token 路径）不挂。 */
    private static boolean isConfigAccelHost(String url) {
        try {
            String host = new URL(url).getHost();
            if (host == null) return false;
            host = host.toLowerCase();
            if ("raw.githubusercontent.com".equals(host)
                    || "gist.githubusercontent.com".equals(host)) return true;
            if ("github.com".equals(host)) {
                return url.contains("/releases/download/") || url.contains("/releases/latest/download/");
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private static String applyProxyPrefix(String prefix, String url) {
        String p = prefix == null ? "" : prefix.trim();
        if (!p.startsWith("https://") || p.indexOf(' ') >= 0) return null;
        if (p.contains("{url}")) return p.replace("{url}", url);
        return p.endsWith("/") ? p + url : p + "/" + url;
    }

    /**
     * 配置导入的抓取：GitHub 公开 host 先直连，失败按 proxies 依次换。
     * 仍然走 fetchText/openStream（强制 DoH），不另造一套 HTTP 客户端。
     */
    /**
     * 配置抓取：先按 OkHttp/APK 客户端 UA 请求，再解 2423/图片伪装。
     *
     * <p>肥猫这类接口按 UA 分流：浏览器 UA 返回 HTML 首页，OkHttp UA 才返回
     * `2423...` 的 Hex+AES 配置（Fongmi 的 Decoder 就是这么做的）。只带
     * `Mozilla/5.0` 会永远导入失败，且报错看起来像“网页不是 JSON”。
     */
    private static String fetchConfigText(String url, int timeout) {
        Out t = host.fetch(url, timeout, null, "okhttp/3.12.0");
        String tt = decodeConfigText(t.text);
        if (looksLikeJson(tt)) return tt;
        /*
         * 连接层失败（超时 / DNS / TLS）换 UA 不会改变结果，直接返回，
         * 省掉一轮 15 秒 —— 4 候选 × 2 UA = 120 秒就是这么叠出来的
         * （2026-12-09 真机：正好撞上前端 120s 超时 → Broken pipe）。
         * HTTP 4xx 才可能是"APK UA 被挡"，那种继续换浏览器 UA 试。
         */
        if (t.netFail) return tt;
        // 少数站反过来：APK UA 被挡，浏览器 UA 才给 JSON/普通配置。各试一次。
        Out b = host.fetch(url, timeout, null, "Mozilla/5.0");
        String bb = decodeConfigText(b.text);
        if (looksLikeJson(bb)) return bb;
        return tt != null && !tt.trim().isEmpty() ? tt : bb;
    }

    private static boolean looksLikeJson(String s) {
        return ConfigText.looksJson(s);
    }

    private static String decodeConfigText(String raw) {
        return ConfigText.decode(raw);
    }

    public static String fetchTextAccel(String url, int timeout, List<String> proxies) {
        if (proxies == null || proxies.isEmpty() || !isConfigAccelHost(url)) {
            return fetchConfigText(url, timeout);
        }
        java.util.LinkedHashSet<String> cands = new java.util.LinkedHashSet<>();
        cands.add(url);
        for (String p : proxies) {
            String u = applyProxyPrefix(p, url);
            if (u != null) cands.add(u);
        }
        String last = "";
        for (String u : cands) {
            String t = fetchConfigText(u, timeout);
            if (t != null && !t.trim().isEmpty()) {
                if (!u.equals(url)) System.out.println("[config] accel hit: " + u);
                return t;
            }
            last = u;
        }
        System.out.println("[config] all candidates failed: " + url + " (last " + last + ")");
        return null;
    }

    /**
     * spider jar 的 md5 缓存。
     *
     * <p>必须与 {@code /spider-latest.jar} 实际吐出的字节一致：Fongmi 的
     * {@code JarLoader.parseJar} 拿这里写的 md5 跟本地缓存文件比对（
     * {@code Crypto.equals(Path.jar(jar), md5)}），一致才复用缓存、不一致就重新下载。
     * 所以 md5 若和文件对不上，用户每次启动都会白下载一次 jar；
     * 反过来 jar 换了而这里不重算（缓存写死），用户会永远停留在旧缓存。
     * 因此缓存以「文件最新修改时间 + 长度」为 key，jar 一变就失效重算。
     */
    private static volatile String spiderJarMd5;
    private static volatile long spiderJarMd5Key = -1L;

    /** 当前 spider jar 文件；找不到时返回 null。 */
    public static File findSpiderJar() {
        // 优先问 classpath：CodeSource 给出的是实际被加载的那份 jar，
        // 天然覆盖 libs/spider.jar（Windows 反斜杠）与 libs/*（正斜杠）两种布局。
        //
        // Android 上 getProtectionDomain 取不到 CodeSource（dex 没有 jar 的 file: 位置，
        // 而且可能直接抛 SecurityException），会被下面的 catch 兜住走候选路径。
        try {
            Class<?> c = platform.Bridge.loadClass("com.github.catvod.spider.Proxy");
            java.security.CodeSource cs = c.getProtectionDomain().getCodeSource();
            if (cs != null && cs.getLocation() != null && "file".equals(cs.getLocation().getProtocol())) {
                File f = new File(cs.getLocation().toURI());
                if (f.isFile()) return f;
            }
        } catch (Throwable ignored) {
            // 落到下面的候选路径
        }
        // 兜底：按启动脚本的相对位置找。classes 与 libs 是兄弟目录（见 start-api.bat 与插件目录）。
        for (String p : new String[]{"libs/spider.jar", "host/libs/spider.jar", "../libs/spider.jar"}) {
            File f = new File(p);
            if (f.isFile()) return f;
        }
        return null;
    }

    /**
     * 要下发给客户端的 spider jar —— 优先 dex 形态。
     *
     * <p><b>为什么不能直接下发 classpath 那份</b>：本仓库的 {@code libs/spider.jar}
     * 是 883 个 {@code .class} 的 JVM jar，而这个端点同时服务于
     * <b>Android 客户端</b>（Fongmi / TVBox 系 / 我们自己的 TV 壳）。它们靠
     * {@code DexClassLoader} 加载，<b>只认 ZIP 里的 classes.dex</b>，拿到 class 版
     * 一律报「jar 里没有类 Xxx」。
     *
     * <p>实测：电视台 TV 用本后端 /config.json 能导入 39/40 站，但每次 play 都失败，
     * 原因就是下发的 jar 是 class 形态。换成 dex 形态后同一批站点立刻可用。
     *
     * <p>判据是<b>读中央目录看有没有 classes.dex</b>，不是看文件名——
     * 文件名两边都叫 spider*.jar，光看名字分不出来。
     *
     * <p>候选顺序：优先 patched（带 Init/goproxy 补丁，避开那套联网下载），
     * 其次未打补丁的；都没有才回落到 classpath 那份（PC 端插件仍需要它）。
     */
    public static File findSpiderJarForClient() {
        File dex = findDexSpiderJar();
        return dex != null ? dex : findSpiderJar();
    }

    /** dex 形态的 spider jar（能给 Android DexClassLoader 用）；没有返回 null。 */
    public static File findDexSpiderJar() {
        String[] candidates = {
                "server/build/dist/spider-complete-latest-patched.jar",
                "build/dist/spider-complete-latest-patched.jar",
                "../build/dist/spider-complete-latest-patched.jar",
                "server/build/dist/spider-complete-latest.jar",
                "build/dist/spider-complete-latest.jar",
                "../build/dist/spider-complete-latest.jar",
                "server/build/dist/spider-latest-patched.jar",
                "build/dist/spider-latest-patched.jar",
                "dist/spider-complete-latest-patched.jar",
        };
        for (String p : candidates) {
            File f = new File(p);
            if (f.isFile() && hasClassesDex(f)) return f;
        }
        // 兜底：扫 dist 目录，取第一个含 classes.dex 的
        for (String dirPath : new String[]{"server/build/dist", "build/dist", "dist", "../build/dist"}) {
            File dir = new File(dirPath);
            File[] fs = dir.listFiles();
            if (fs == null) continue;
            for (File f : fs) {
                if (f.isFile() && f.getName().endsWith(".jar") && hasClassesDex(f)) return f;
            }
        }
        return null;
    }

    /** jar 里有没有 classes.dex —— Android 能不能加载的唯一判据。 */
    public static boolean hasClassesDex(File jar) {
        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(jar)) {
            return zf.getEntry("classes.dex") != null;
        } catch (Throwable t) {
            return false;
        }
    }

    /** md5 of 要下发的 spider jar；缓存命中返回旧值，文件变了自动重算。 */
    public static String spiderJarMd5() {
        File f = findSpiderJarForClient();
        if (f == null) return "";
        long key = f.lastModified() * 31L + f.length();
        String cached = spiderJarMd5;
        if (cached != null && key == spiderJarMd5Key) return cached;
        synchronized (ConfigFetch.class) {
            if (spiderJarMd5 != null && key == spiderJarMd5Key) return spiderJarMd5;
            try (InputStream in = new FileInputStream(f)) {
                MessageDigest md = MessageDigest.getInstance("MD5");
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) != -1) md.update(buf, 0, n);
                StringBuilder sb = new StringBuilder();
                for (byte b : md.digest()) sb.append(String.format("%02x", b));
                spiderJarMd5 = sb.toString();
                spiderJarMd5Key = key;
                return spiderJarMd5;
            } catch (Exception e) {
                System.out.println("[api] spider jar md5 failed: " + e);
                return "";
            }
        }
    }

    /**
     * 读数据目录的 config.sites.json 原始实现；不存在或坏了都返回空对象（各表退化成空数组）。
     *
     * <p>热路径读请用 configTables() 的 5 秒快照；写路径（读-改-写）才直呼本方法，
     * 写完要 invalidateConfigTables()。
     */
    public static JSONObject loadConfigSites() {
        try {
            File f = core.DataPaths.file("config.sites.json");
            if (!f.isFile()) return new JSONObject();
            String txt = new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            return new JSONObject(txt);
        } catch (Throwable t) {
            System.out.println("[api] config.sites.json unreadable for /config.json: " + t);
            return new JSONObject();
        }
    }

    public static JSONArray tableOrEmpty(JSONObject cfg, String name) {
        JSONArray a = cfg.optJSONArray(name);
        return a == null ? new JSONArray() : a;
    }

    /** 内容像网页（而不是 JSON 配置）？只认标签开头，避免把 base64 伪装误判。 */
    public static boolean looksLikeHtml(String s) {
        if (s == null) return false;
        String t = s.trim();
        if (!t.startsWith("<")) return false;
        String head = t.substring(0, Math.min(t.length(), 400)).toLowerCase(java.util.Locale.ROOT);
        return head.contains("<html") || head.contains("<!doctype")
                || head.contains("<body") || head.contains("<head");
    }

    /** `http://host` / `http://host/` → `http://host/tv`；已有路径的地址原样返回。 */
    public static String appendTvPath(String url) {
        try {
            java.net.URI u = new java.net.URI(url);
            String path = u.getPath();
            if (path != null && !path.isEmpty() && !"/".equals(path)) return url;
            String base = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
            return base + "/tv";
        } catch (Exception e) {
            return url;
        }
    }

    /**
     * 多仓索引的一项 → {@code [name, url]}；不是可用项返回 null。
     *
     * <p>生态里有两种写法，都要认（#7）：
     * <pre>
     *   {"urls":[{"url":"http://a/tv","name":"仓A"}, "http://b/tv"]}
     * </pre>
     */
    public static String[] repoOf(JSONArray urls, int i) {
        return repoOf(urls, i, null);
    }

    /**
     * 多仓索引项的解析。
     *
     * @param base 索引自身的地址；仓 url 是相对路径时按它解析成绝对地址。
     *
     * <p>★ 相对路径必须在这里解析（实测踩过）：源镜像与 GitHub raw 共用一份
     * 配置，仓地址写的是 {@code packs/x/config.all.json}。原来直接拿相对路径去
     * fetch，报 {@code fetch failed: packs/x/config.all.json} —— 导入多仓全挂。
     * {@link #resolveUrl} 对 http(s) 开头原样返回，绝对地址不受影响。
     */
    public static String[] repoOf(JSONArray urls, int i, String base) {
        if (urls == null || i < 0 || i >= urls.length()) return null;
        Object v = urls.opt(i);
        String u = null;
        String nm = "";
        if (v instanceof JSONObject) {
            JSONObject o = (JSONObject) v;
            u = o.optString("url", "").trim();
            nm = o.optString("name", "").trim();
        } else if (v instanceof String) {
            u = ((String) v).trim();
        }
        if (u == null || u.isEmpty()) return null;
        if (base != null && !base.isEmpty()) u = host.resolveUrl(base, u);
        // 裸字符串项没有名字：用主机名，别再显示「仓 2」这种认不出的编号
        return new String[]{nm.isEmpty() ? repoNameOf(u) : nm, u};
    }

    /** 仓的默认展示名：URL 的主机名（取不到时退回整条 URL）。 */
    private static String repoNameOf(String url) {
        try {
            String h = java.net.URI.create(url).getHost();
            if (h != null && !h.isEmpty()) return h;
        } catch (Throwable ignored) {
        }
        return url;
    }


    // ---------------------------------------------------------------- 配置导入常量

    /** 配置抓取超时（毫秒）。主类 fetchSourceDoc 与配置导入共用。 */
    public static final int IMPORT_TIMEOUT_MS = 15_000;

    /**
     * 导入时允许从导入配置**补齐**的表（仅当本地为空）。
     *
     * <p>为什么需要：`core.ConfigFetch.loadConfigSites()` 保留原有表的逻辑假定本地已有一份
     * 完整基线；TV 端首次导入时本地是 `{}`，于是磁盘上只剩 sites，
     * doh/hosts/parses 全丢（实测：TV 网关导入后 doh 表为空，DoH 启不了，
     * Gulu/Gz360/AppRJ 一批源永远搜不到）。
     *
     * <p>为什么只在这些表上补：sites 由本函数重建；wallpaper/logo 这类
     * 单值项不属于"表"，由默认值或用户设置决定，不该被导入覆盖。
     */
    public static final String[] CONFIG_TABLES_TO_SEED = {
            "parses", "lives", "doh", "hosts", "headers", "rules", "ads", "proxy", "flags",
    };

    /**
     * 切换（replace）配置时可一并替换的表。
     *
     * <p>不含 lives：直播源有独立入口，不能被站点导入冲掉。
     * 也不含 sites（由导入本身重建）与 builtinLiveOff 这类单值项。
     */
    public static final String[] CONFIG_TABLES_TO_REPLACE_ON_SWITCH = {
            "parses", "doh", "hosts", "headers", "rules", "ads", "proxy", "flags",
    };

    /** 写 config.sites.json 的全局互斥锁（主类 saveLives 与配置导入共用）。 */
    public static final Object IMPORT_LOCK = new Object();


    // ---------------------------------------------------------------- 配置表快照

    /** config.sites.json 的短缓存：媒体代理每个分片都会查表，不能每次都读盘。 */
    private static volatile JSONObject CFG_SNAPSHOT = null;
    private static volatile long CFG_SNAPSHOT_AT = 0;

    /**
     * 5 秒快照；热路径（流代理/搜索/health）读它，写路径写完要 invalidate。
     *
     * <p>org.json 没有只读视图：返回副本，避免调用方改到共享快照里的 sites/headers 等表。
     */
    public static JSONObject configTables() {
        long now = System.currentTimeMillis();
        JSONObject snap = CFG_SNAPSHOT;
        if (snap != null && now - CFG_SNAPSHOT_AT < 5000) return copy(snap);
        snap = loadConfigSites();
        CFG_SNAPSHOT = snap;
        CFG_SNAPSHOT_AT = now;
        return copy(snap);
    }

    /** org.json 的可变对象无法做只读视图，读侧一律拿副本，别把缓存暴露出去。 */
    private static JSONObject copy(JSONObject src) {
        if (src == null) return null;
        try {
            return new JSONObject(src.toString());
        } catch (Throwable t) {
            // 缓存对象由 loadConfigSites() 解析产生，正常不可能走到这里；
            // 真坏了也只让本轮读到空表，不能把共享对象泄露给调用方。
            return new JSONObject();
        }
    }

    public static void invalidateConfigTables() {
        CFG_SNAPSHOT = null;
        CFG_SNAPSHOT_AT = 0;
    }

}
