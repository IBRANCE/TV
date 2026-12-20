import platform.Headers;
import platform.HttpExchange;
import platform.HttpServer;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.GZIPOutputStream;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 影视仓 Web/PC 后端。
 *
 * 在原有 SpiderHost 基础上扩展成给 Vue 前端用的 REST API：
 *
 *   GET  /api/health
 *   GET  /api/sites
 *   GET  /api/config
 *   POST /api/{site}/home|category|detail|search|play|action
 *   POST /api/search                多站聚合搜索
 *   GET  /api/proxy/danmaku         弹幕（Fongmi 协议，两段式）
 *   GET  /api/proxy/stream          视频代理（注入 Referer/UA，支持 Range）
 *   GET  /api/proxy/hxq             韩圈代理
 *
 * 启动：java -cp "classes;libs/*" ApiServer [port]
 */
public class ApiServer {

    private static volatile int port = 9979;

    /**
     * 源探测自检的内部令牌。
     *
     * <p>探测要按“应用内播放”验一遍代理链路，而代理有 240 次/10 秒的限流。
     * 全量探测几十个源、每源几十集，几轮就能把自己限成 429（看起来像源坏了）。
     * 这个令牌只在本进程生成、只经 Host 交给探测线程，外部拿不到；命中后只跳过
     * 代理/解析的限流，不放宽任何 SSRF/鉴权校验。
     */
    private static final String INTERNAL_TOKEN = java.util.UUID.randomUUID().toString();

    /** 探测自检的基址：绑定通配地址时走回环，绑定了具体地址时用绑定地址。 */
    private static String selfBase() {
        String b = BIND_ADDR == null ? "" : BIND_ADDR.trim();
        if (b.isEmpty() || "0.0.0.0".equals(b) || "::".equals(b) || "*".equals(b)) {
            b = "127.0.0.1";
        } else if ("localhost".equalsIgnoreCase(b)) {
            b = "127.0.0.1";
        }
        return "http://" + (b.contains(":") ? "[" + b + "]" : b) + ":" + port;
    }

    /** 站点 key -> 显示名。按 config 的 29 个唯一 api 注册。 */
    private static final Map<String, String> SITES = new LinkedHashMap<>();
    /**
     * 运行时站点 key → 所属追加包 id（基础包不在表里）。
     *
     * <p>表隔离（tableFor）、站点下拉分组、检查更新、类加载分组都靠它。
     * 在 {@link #loadMultiInstances()} 里按配置重建；多实例 key 形如 Bili#2。
     */
    private static final Map<String, String> SITE_PACK = new HashMap<>();

    /**
     * 配置文件（config.sites.json）里实际出现的站点 key。
     *
     * <p>用来判断"配置是不是权威"：配置里有站点时，源码里那份 44 条静态基线
     * （历史内置源名字）里**没进配置**的条目不再对外可见 —— 否则「替换式导入」
     * 重启后又被并回来，垃圾源删不掉（2026-11-11 用户要求剥离垃圾源）。
     */
    private static final java.util.Set<String> CONFIG_SITE_KEYS =
            java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    /**
     * 站点 key -> 原始 api（只记**非 csp_** 的那些）。
     *
     * <p>jar 型站点的 api 恒为 `csp_类名`，类名就是 key，所以不必存；
     * 但 drpy 型站点的 api 是脚本地址（`./api/drpy2.min.js`），
     * 不记下来就没法知道该把请求转给 JS 运行时——这正是之前
     * "导入带 drpy 的配置后这些站直接消失"的原因。
     */
    private static final Map<String, String> API = new ConcurrentHashMap<>();
    static {
        SITES.put("Douban", "豆瓣");
        SITES.put("YGP", "豆瓣预告");
        SITES.put("Config", "配置中心");
        SITES.put("Duopan", "闪电优汐");
        SITES.put("AppRJ", "潮流");
        SITES.put("AppQi", "肥猫");
        SITES.put("AppDrama2", "干饭");
        SITES.put("Hxq", "韩圈");
        SITES.put("AppYQK", "优奇客");
        SITES.put("AppFQ", "番茄");
        SITES.put("Gulu", "咕噜");
        SITES.put("AppGet", "蔬菜");
        SITES.put("Jpys", "金牌");
        SITES.put("Wwys", "农民");
        SITES.put("Jianpian", "荐片");
        SITES.put("SaoHuo", "骚火");
        SITES.put("Gz360", "瓜子");
        SITES.put("Czsapp", "厂长");
        SITES.put("SP360", "360");
        SITES.put("Bili", "哔哩");
        SITES.put("Dm84", "动漫巴士");
        SITES.put("FirstAid", "急救");
        SITES.put("Kugou", "酷狗");
        SITES.put("Kanqiu", "看球");
        SITES.put("GuaziTY", "瓜子体育");
        SITES.put("MiSou", "米搜");
        SITES.put("PanSearch", "盘搜");
        SITES.put("Push", "推送");

        // 下面这批类 jar 里一直就有（47 个顶层类），但从未登记进 SITES——
        // 属于"有资源没接线"：不是没实现，只是没注册，所以首页一直少这些源。
        // 不注册的三个内部类：Init（静态初始化）、Proxy（端口探测/代理）、GoProxy（goproxy）——
        // 它们不是内容源，注册进去只会让搜索去请求一个没有 home 的类。
        // Ali / AList / Market 也先不放：实测缺 android.app.Dialog / ProgressDialog stub，
        // 注册了启动即 NoClassDefFoundError，比不注册更吵。
        SITES.put("WangPan", "网盘");
        SITES.put("XBPQ", "苹果CMS");
        SITES.put("DuoDuoTv", "多多TV");
        SITES.put("AppYsV2", "影视V2");
        SITES.put("Qfeng", "清风");
        SITES.put("Xlys", "小鹿影视");
        SITES.put("App3Q", "3Q影视");
        SITES.put("App99", "99影视");
        SITES.put("AppDrama", "花语无敌");
        SITES.put("Jiaozi", "饺子");
        SITES.put("TingBook", "花语在线");
        SITES.put("Tvyb", "TV影吧");
        SITES.put("JSDemo", "JS示例");
        // 这三个原本卡在缺 android.app.Dialog / ProgressDialog stub。
        // 补了 stub 后类能加载；但注意它们都**不是影视内容源**：
        //   Ali    阿里云盘，需要 ext 里带 refresh token 才有内容
        //   AList  需要 ext 指向一个 AList 服务
        //   Market 应用市场，靠 Dialog 弹安装确认，无头 JVM 里没有意义
        SITES.put("Ali", "阿里云盘");
        SITES.put("AList", "AList");
        SITES.put("Market", "应用市场");

        // ★ 公开壳不再内置扩展 jar 站点（原 Jable 的 spider-ext.jar）。
        //   需要它的用户：把 spider-ext.jar 放进源包，配置里用站点级 jar 指过去。
    }

    /** 站点 ext。带 | 的是"域名|密钥"格式，多个站点可能共用同一个 spider 但不同 ext。 */
    private static final Map<String, String> EXT = new HashMap<>();
    static {
        EXT.put("SaoHuo", "https://shdy5.us");
        EXT.put("Jpys", "https://y2s52n7.com");
        EXT.put("Wwys", "https://vip.wwgz.cn:5200");
        EXT.put("Dm84", "https://dm84.net");
        EXT.put("AppRJ", "http://v.rbotv.cn");
        // ★ 第三方服务令牌不写进源码（公开库要求）。
        //   私有部署要保留这几个 ext，设对应环境变量即可：
        //     TV_EXT_APPQI / TV_EXT_APPGET / TV_EXT_APPDRAMA2
        //   值就是原来冒号后面那整串（含 url|token 的 | 部分）。
        putEnvExt("AppQi", "TV_EXT_APPQI");
        putEnvExt("AppGet", "TV_EXT_APPGET");
        EXT.put("Jianpian", "https://api.ztcgi.com");        EXT.put("Czsapp", "https://www.czzy89.com");
        EXT.put("Duopan", "{\"site_urls\":[\"http://shandian.blog/\",\"http://sd.sduc.site/\"]}");
        putEnvExt("AppDrama2", "TV_EXT_APPDRAMA2");
        // ⚠️ 不要在这里调 loadMultiInstances()。
        // 它要读 DataPaths.file("config.sites.json")，而 DataPaths 的根目录
        // 依赖 main() 里 MainArgs.set(args) 传入的 --data-dir。
        // 静态块在类加载时执行，早于 main()，此时参数还是空的，
        // 结果就是 --data-dir 被静默忽略、永远落到 cwd/data。
        // 改为在 main() 里显式调用（见 initAfterArgs）。
    }

    /** 从环境变量注册一个 ext；未设置或为空则不注册（公开源码不含令牌）。 */
    private static void putEnvExt(String key, String env) {
        String v = System.getenv(env);
        if (v != null && !v.trim().isEmpty()) EXT.put(key, v.trim());
    }

    /**
     * 依赖启动参数的一次性初始化，必须在 {@code main()} 里 MainArgs.set 之后调用。
     */
    private static void initAfterArgs() {
        /*
         * 日志落盘：data/logs/backend.log（2MB 轮转，只留两份）。
         *
         * 内存环形缓冲重启即清空，而"崩了/卡死之后重启来看日志"恰恰是最常见的
         * 排查姿势——现场全丢了。落盘这一份就是给这种时候用的；网页面板**不**
         * 回填它，免得把上次启动前的旧错误混进当前这次排查。
         * 必须在参数解析之后：静态块早于 --data-dir（见上面的注释）。
         */
        try {
            core.LogBuffer.attachFile(core.DataPaths.of("logs").resolve("backend.log").toString());
        } catch (Throwable t) {
            System.err.println("[log] 初始化落盘失败：" + t);
        }
        /*
         * 链路落盘：data/logs/trace-YYYYMMDD.ndjson（5MB 轮转，保留 7 天）。
         * 同样必须在参数解析之后，否则文件落到 cwd。
         */
        try {
            core.TraceStore.attachFile(core.DataPaths.root().toFile());
        } catch (Throwable t) {
            System.err.println("[trace] 初始化落盘失败：" + t);
        }
        /*
         * 响应写入接线（2026-12-17 实测回归的根治）：routes.Api 的 sendJson/sendText
         * 以前自己写 Content-Type 就发，搬到 routes/ 的域因此丢了 applyCors +
         * no-store + >1KB gzip（实测 /api/proxy/danmaku 没有 Cache-Control、4MB 级
         * XML 不压缩，而同实例 /proxy?do=ck 有）。routes 不能 import 主类，所以
         * 这里注入一次；之后所有经 routes.Api 发出的响应都走本类 sendText 那一份，
         * 不再有第二套响应语义。已有 Host 的域（弹幕/图片/jar/搜索/配置）各自注入，
         * 落到同一个方法。
         */
        routes.Api.bindSender(new routes.Api.Sender() {
            @Override
            public void sendJson(platform.HttpExchange ex, int code, String body) throws IOException {
                ApiServer.sendJson(ex, code, body);
            }

            @Override
            public void sendText(platform.HttpExchange ex, int code, String body, String type) throws IOException {
                ApiServer.sendText(ex, code, body, type);
            }
        });
        /*
         * 诊断包里的健康快照：由主类注入，routes 不反向依赖 ApiServer。
         * 用 lambda 捕获静态方法，取的是**打包当时的实时值**。
         */
        try {
            routes.TraceRoutes.setContextProvider(() -> {
                JSONObject o = new JSONObject();
                try {
                    JSONObject h = new JSONObject(healthJson());
                    o.put("version", h.optString("version", ""));
                    o.put("health", h);
                    o.put("healthState", new JSONObject(healthStateJson()));
                    o.put("sites", SITES.size());
                    o.put("ext", EXT.size());
                    /*
                     * 源 key 清单（不含 api URL）：URL 里常带 token/账号，
                     * 诊断包要能发给别人看，所以只留"装了哪些源"。
                     */
                    JSONArray keys = new JSONArray();
                    java.util.List<String> sorted = new java.util.ArrayList<>(SITES.keySet());
                    java.util.Collections.sort(sorted);
                    for (String k : sorted) keys.put(k);
                    o.put("siteKeys", keys);
                    /*
                     * policy 脱敏：按 key 名抹掉密钥类字段（authToken / apiKey /
                     * password / cookie…）。llmRelay 本身不存 key，但自建实例
                     * 可能往里写过别的字段。
                     */
                    JSONObject pol = new JSONObject(loadPolicy().toString());
                    java.util.Iterator<String> it = pol.keys();
                    while (it.hasNext()) {
                        String k = it.next();
                        if (k.matches("(?i).*(token|apikey|api_key|secret|password|passwd|cookie|authorization).*")) {
                            pol.put(k, "***");
                        }
                    }
                    o.put("policy", pol);
                    o.put("runtime", new JSONObject(runtimeStatusJson()));
                    /*
                     * 诊断包里的出站段：预检目标 + 运行时失败画像 + 池子解析
                     * + 最近一次源更新检查。用户报"源空/直播黑屏"时，
                     * 这一份就能判断是不是部署机出站被拦。
                     */
                    o.put("egress", egressDiagnosticsJson());
                } catch (Throwable ignored) {
                }
                return o;
            });
        } catch (Throwable ignored) {
        }
        // 类加载期不能读 policy.json（那时 --data-dir 还没解析），在这里补读。
        core.SearchCache.reloadTtl(loadPolicy());
        core.SearchCache.initCapacity(is32BitAndroid());
        // 基线必须在 loadMultiInstances 之前拍：它会把多实例塞进 SITES，
        // 之后再拍就把这些派生项也当成基线，导入时清不掉、只会越滚越多。
        snapshotBaseline();
        loadMultiInstances();
        /*
         * 网盘 Cookie 必须在第一个站点实例化之前灌进 spider 上下文
         * （Guard 系 spider 构造/首次调用时就去 SharedPreferences 取凭据）。
         */
        seedNetdiskCookiesToContext();
        /*
         * 外部 spider jar：必须在 loadMultiInstances 之后（它才刚读完配置），
         * 且在第一个请求之前。Android 上这是空操作（见 core.Jars.isJvm）——
         * TV 自己的 DexClassLoader 钩子由 GatewayServer 装。
         */
        core.Jars.reload();
        core.Jars.pinProxyPort(port);
        // 启动时也要算一次「未生效站点」：否则加密壳/jar 未装载的站在
        // 点开时只会回"缺少依赖类"，而不是导入期那句话（issue #10）
        computeUnsupportedReasons();
        // 健康域已搬到 routes.HealthRoutes：先把核心注册表以最小接口注入，
        // 再让它读回落盘状态。注入必须在 load 之前——load 之后立刻可能有
        // 并发请求查 isSkipped，那时还没绑定就会 NPE。
        routes.HealthRoutes.bind(new routes.HealthRoutes.SiteSource() {
            @Override
            public int siteCount() {
                return implementedSiteCount();
            }

            @Override
            public int extCount() {
                return implementedExtCount();
            }

            @Override
            public boolean spiderJarPresent() {
                return ApiServer.spiderJarPresent();
            }

            @Override
            public java.util.List<String> siteKeys() {
                return implementedSiteKeys();
            }

            @Override
            public boolean probeCall(String site) {
                try {
                    String out = call(site, "home", "{}");
                    return out != null && !isErrorPayload(out);
                } catch (Throwable t) {
                    return false;
                }
            }
        });
        routes.SourceProbeRoutes.bind(new routes.SourceProbeRoutes.Host() {
            @Override
            public String call(String site, String action, String body) throws Exception {
                return ApiServer.call(site, action, body);
            }

            @Override
            public String callProbe(String site, String action, String body) throws Exception {
                return ApiServer.callProbe(site, action, body);
            }

            @Override
            public java.util.List<String> siteKeys() {
                return implementedSiteKeys();
            }

            @Override
            public java.util.List<String> allSiteKeys() {
                return allImplementedSiteKeys();
            }

            @Override
            public boolean isHidden(String site) {
                return siteHidden(site);
            }

            @Override
            public String siteName(String site) {
                String n = SITES.get(site);
                return n == null || n.isEmpty() ? site : n;
            }

            @Override
            public org.json.JSONObject parseForProbe(String site, String webUrl, String flag) {
                return ApiServer.parseForProbe(site, webUrl, flag);
            }

            @Override
            public String appBase() {
                return ApiServer.selfBase();
            }

            @Override
            public String internalToken() {
                return INTERNAL_TOKEN;
            }
        });
        routes.CacheRoutes.bindPolicy(() -> loadPolicy().optString("cacheDir", ""));
        /*
         * 播客域（routes.PodcastRoutes）：只做无状态的 RSS 拉取与解析。
         * Host 回调 = 主类仍持有的出站连接与响应写法；routes 不许 import ApiServer。
         */
        routes.PodcastRoutes.bind(new routes.PodcastRoutes.Host() {
            @Override
            public java.net.HttpURLConnection openStream(String url, String referer, String ua, boolean forceDoh) throws IOException {
                return ApiServer.openStream(url, referer, ua, forceDoh);
            }

            @Override
            public java.net.HttpURLConnection openDirect(String url) throws IOException {
                return ApiServer.openStreamDirect(ApiServer.idnUrl(url));
            }

            @Override
            public boolean proxyEnabled() {
                return core.Outbound.enabled();
            }

            @Override
            public void sendJson(platform.HttpExchange ex, int code, String body) throws IOException {
                ApiServer.sendJson(ex, code, body);
            }
        });
        /*
         * 弹幕域（routes.DanmakuRoutes）：路由表项留在本类显式表里，抓取/缓存
         * 状态已搬进新类。Host 回调 = 本类仍持有的公共设施（policy/config 快照、
         * DoH 出站、共享突发池），routes 不许 import ApiServer（机检规则）。
         */
        routes.DanmakuRoutes.bind(new routes.DanmakuRoutes.Host() {
            @Override
            public org.json.JSONObject policy() {
                return loadPolicy();
            }

            @Override
            public org.json.JSONObject configTables() {
                return core.ConfigFetch.configTables();
            }

            @Override
            public java.net.HttpURLConnection openStream(String url, String referer, String ua, boolean forceDoh) throws IOException {
                return ApiServer.openStream(url, referer, ua, forceDoh);
            }

            @Override
            public String idnUrl(String url) {
                return ApiServer.idnUrl(url);
            }

            @Override
            public <T> java.util.concurrent.Future<T> burst(java.util.concurrent.Semaphore gate,
                    java.util.concurrent.Callable<T> task) {
                return ApiServer.burstSubmit(gate, task);
            }

            @Override
            public java.util.concurrent.ExecutorService pool() {
                return POOL;
            }

            @Override
            public void sendJson(platform.HttpExchange ex, int code, String body) throws IOException {
                ApiServer.sendJson(ex, code, body);
            }

            @Override
            public void sendText(platform.HttpExchange ex, int code, String body, String type) throws IOException {
                ApiServer.sendText(ex, code, body, type);
            }
        });
        /*
         * 图片域（routes.ImageRoutes）：/api/proxy/image 的拉取、格式校正与海报
         * 落盘。IMAGE_INFLIGHT / IMAGE_UPSTREAM 已随域迁走；Host 回调 = 本类仍
         * 持有的公共设施（policy 驱动的 CORS、带 no-store 的失败响应、DoH 出站、
         * IDN 转写、pyrt 代理解包）。
         */
        routes.ImageRoutes.bind(new routes.ImageRoutes.Host() {
            @Override
            public void applyCors(platform.HttpExchange ex) {
                ApiServer.applyCors(ex);
            }

            @Override
            public void sendJson(platform.HttpExchange ex, int code, String body) throws IOException {
                ApiServer.sendJson(ex, code, body);
            }

            @Override
            public java.net.HttpURLConnection openStream(String url, String referer, String ua) throws IOException {
                return ApiServer.openStream(url, referer, ua);
            }

            @Override
            public String idnUrl(String url) {
                return ApiServer.idnUrl(url);
            }

            @Override
            public String[] unwrapPyProxy(String url) {
                return ApiServer.unwrapPyProxy(url);
            }
        });
        /*
         * 搜索域（routes.SearchRoutes）：聚合搜索 / 任务轮询 / 结果缓存的逻辑与
         * 全部域名状态（任务表、编排池、搜索池、超时池、慢池闸门、epoch、计数）
         * 已搬进新类；Host 回调 = 本类仍持有的注册表与 spider 分派设施。
         * routes 不许 import ApiServer（机检规则）。
         */
        routes.SearchRoutes.bind(new routes.SearchRoutes.Host() {
            @Override
            public org.json.JSONObject policy() {
                return loadPolicy();
            }

            @Override
            public String call(String site, String action, String body) throws Exception {
                return ApiServer.call(site, action, body);
            }

            @Override
            public java.util.List<String> siteKeys() {
                synchronized (SITES) {
                    return new java.util.ArrayList<>(SITES.keySet());
                }
            }

            @Override
            public String apiOf(String site) {
                return API.get(site);
            }

            @Override
            public int apiSize() {
                return API.size();
            }

            @Override
            public String siteName(String site) {
                String n = SITES.get(site);
                return n == null || n.isEmpty() ? site : n;
            }

            @Override
            public void removeHiddenSites(java.util.List<String> targets) {
                ApiServer.removeHiddenSites(targets);
            }

            @Override
            public boolean isSiteSkipped(String site) {
                return ApiServer.isSiteSkipped(site);
            }

            @Override
            public boolean isScriptApi(String api) {
                return ApiServer.isScriptApi(api);
            }

            @Override
            public java.util.List<String> sortJarFirstThenScore(java.util.List<String> targets) {
                return ApiServer.sortJarFirstThenScore(targets);
            }

            @Override
            public boolean scriptRuntimeUsable() {
                return ApiServer.scriptRuntimeUsable();
            }

            @Override
            public boolean scriptRuntimeBreakerOpen() {
                return ApiServer.scriptRuntimeBreakerOpen();
            }

            @Override
            public int scriptRuntimeFails() {
                return scriptRuntimeFails.get();
            }

            @Override
            public boolean is32BitAndroid() {
                return ApiServer.is32BitAndroid();
            }

            @Override
            public long dalvikHeapLimitMB() {
                return ApiServer.dalvikHeapLimitMB();
            }

            @Override
            public boolean boolProp(String key) {
                return ApiServer.boolProp(key);
            }

            @Override
            public void gcGateTick() {
                ApiServer.gcGateTick();
            }

            @Override
            public String read(java.io.InputStream in) throws IOException {
                return ApiServer.read(in);
            }

            @Override
            public void sendJson(platform.HttpExchange ex, int code, String body) throws IOException {
                ApiServer.sendJson(ex, code, body);
            }
        });

        /*
         * jar proxy 域（routes.JarProxyRoutes）：/proxy 的握手与转发 + DASH 的
         * BaseURL 重写。只依赖 core.Jars / platform.Bridge；Host 只注入 CORS 与
         * 响应写法（policy 白名单 + no-store 必须与主类一致）。
         */
        routes.JarProxyRoutes.bind(new routes.JarProxyRoutes.Host() {
            @Override
            public void applyCors(platform.HttpExchange ex) {
                ApiServer.applyCors(ex);
            }

            @Override
            public void sendJson(platform.HttpExchange ex, int code, String body) throws IOException {
                ApiServer.sendJson(ex, code, body);
            }

            @Override
            public void sendText(platform.HttpExchange ex, int code, String body, String type) throws IOException {
                ApiServer.sendText(ex, code, body, type);
            }
        });
        /*
         * 配置抓取/源包定位（core.ConfigFetch）：GitHub 加速 + UA 分流 + 多仓索引
         * + jar 发现 + 配置表读取。抓取仍走本类 fetchTextOut（不新增第三份）。
         */
        core.ConfigFetch.bind(new core.ConfigFetch.Host() {
            @Override
            public core.ConfigFetch.Out fetch(String url, int timeout, String referer, String ua) {
                FetchOut o = fetchTextOut(url, timeout, referer, ua);
                return new core.ConfigFetch.Out(o.text, o.netFail);
            }

            @Override
            public String resolveUrl(String base, String uri) {
                return ApiServer.resolveUrl(base, uri);
            }
        });
        /*
         * 配置域（routes.ConfigRoutes）：CatVod 出口、源包下发、导入（预览/计划/
         * 备份/历史/任务）、多仓探测、多包追加。抓取走 core.ConfigFetch，
         * 注册表重建/计数/隐私判定仍经 Host 回调主类。
         */
        routes.ConfigRoutes.bind(new routes.ConfigRoutes.Host() {
            @Override
            public void sendJson(platform.HttpExchange ex, int code, String body) throws IOException {
                ApiServer.sendJson(ex, code, body);
            }

            @Override
            public void applyCors(platform.HttpExchange ex) {
                ApiServer.applyCors(ex);
            }

            @Override
            public void rebuildSites() {
                ApiServer.rebuildSites();
            }

            @Override
            public void loadMultiInstances() {
                ApiServer.loadMultiInstances();
            }

            @Override
            public int siteCount() {
                return ApiServer.siteCount();
            }

            @Override
            public int implementedBaselineCount() {
                return ApiServer.implementedBaselineCount();
            }

            @Override
            public int sitesSize() {
                return SITES.size();
            }

            @Override
            public org.json.JSONArray pendingSitesJson() {
                return ApiServer.pendingSitesJson();
            }

            @Override
            public org.json.JSONArray jarsJsonSafe() {
                return ApiServer.jarsJsonSafe();
            }

            @Override
            public boolean siteHidden(String key) {
                return ApiServer.siteHidden(key);
            }

            @Override
            public String probeKeyOf(String api, String key) {
                return ApiServer.probeKeyOf(api, key);
            }

            @Override
            public java.io.File healthFile() {
                return ApiServer.healthFile();
            }

            @Override
            public String firstLine(String text) {
                return ApiServer.firstLine(text);
            }

            @Override
            public String resolveUrl(String base, String uri) {
                return ApiServer.resolveUrl(base, uri);
            }

            @Override
            public <T> java.util.concurrent.Future<T> burstSubmit(java.util.concurrent.Semaphore gate,
                    java.util.concurrent.Callable<T> task) {
                return ApiServer.burstSubmit(gate, task);
            }

            @Override
            public java.util.concurrent.Future<?> burstRun(java.util.concurrent.Semaphore gate,
                    Runnable task) {
                return ApiServer.burstRun(gate, task);
            }

            @Override
            public String baseUrlFor(platform.HttpExchange ex) {
                return ApiServer.baseUrlFor(ex);
            }

            @Override
            public boolean scriptRuntimeUsable() {
                return ApiServer.scriptRuntimeUsable();
            }

            @Override
            public boolean runtimeSupportsPy() {
                return ApiServer.runtimeSupportsPy();
            }

            @Override
            public boolean pyRuntimeUsable() {
                return ApiServer.pyRuntimeUsable();
            }

            @Override
            public boolean isScriptApi(String api) {
                return ApiServer.isScriptApi(api);
            }
        });
        /*
         * 缓存一集时顺带把弹幕抓下来（见 VideoCache.prefetchDanmaku 的注释）。
         *
         * 这里调的就是播放时那条 fetchDanmakuAuto —— 不能另写一份抓取逻辑：
         * 磁盘缓存 key 是 `dm|<剧名>|<集>`，自己拼一遍极容易和播放路径错开
         * （剧名 strip 规则、集数解析规则各差一点，缓存就永远命中不了）。
         * 走同一个函数还能顺带吃到内存 TTL 缓存与负缓存。
         */
        core.VideoCache.bindDanmakuPrefetcher(routes.DanmakuRoutes::prefetchForVideoCache);
        /*
         * 整集下完 → 后台 ffmpeg -c copy 合出一个完整 mp4（业界做法：HLS 留作
         * 边下边播，完成时 remux 单文件）。异步、失败只打日志，不影响 state=done。
         */
        core.VideoCache.bindDoneListener(routes.CacheRoutes::scheduleAutoMerge);
        loadHealth();
        routes.SourceProbeRoutes.load();
        // 缓存任务清单：重启后仍要能列出"上一轮没下完的"，否则用户在离线页
        // 找不到自己点过的整季下载，只能重新点一遍（然后重下已经有的分片）。
        core.VideoCache.loadManifest();
        // 源更新定时检查（默认关闭，policy.sourceAutoCheck 控制）；只提示不自动应用
        startSourceCheckScheduler();
    }

    /**
     * 从 config.sites.json 展开多实例站点。
     *
     * 原配置里同一个 spider 类会注册成多个站点（AppDrama2 → 干饭/行动/再来/一碗，
     * Bili → 合集/明星MV/少儿/小学/初中/高中，AppGet → 蔬菜/方舟/番薯），
     * 区别只在 init 时的 ext。不展开的话这些源在搜索里根本不会出现——
     * 这正是「影视仓能搜到十几个源、我们只有三个」的直接原因。
     *
     * key 用 "类名#序号"，instance() 里会剥掉 # 后面的部分再加载类。
     */
    private static void loadMultiInstances() {
        try {
            /*
             * 配置文件是**权威**：一旦存在站点表，静态基线里那些"没进配置"的
             * 默认站就不该再出现在列表/搜索里（见 siteVisible）。
             *
             * 踩过（2026-11-11 用户要"剥离垃圾源、只留能用的"）：源码里那份
             * 44 条 SITES.put 基线会在每次 rebuildSites / 冷启动时 **重新并进来**，
             * 于是「替换式导入」重启后又变回"配置 + 44 条幽灵站"，
             * 荐片这类跑不起来的基线站永远删不掉。
             */
            synchronized (CONFIG_SITE_KEYS) {
                CONFIG_SITE_KEYS.clear();
            }
            synchronized (SITE_PACK) {
                SITE_PACK.clear();
            }
            java.io.File f = core.DataPaths.file("config.sites.json");
            if (!f.exists()) return;
            String txt = new String(java.nio.file.Files.readAllBytes(f.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8);
            JSONArray arr = new JSONObject(txt).optJSONArray("sites");
            if (arr == null) return;

            java.util.Map<String, Integer> seen = new java.util.HashMap<>();
            /*
             * 非 csp_ 站的 key 占用登记：useKey -> api。
             *
             * 原来这里直接 SITES.put(key)，同一份配置里两个不同的 drpy 源只要
             * key 撞了（"某某影院"这类可读名字特别容易撞），后一个会**静默**
             * 顶掉前一个 —— 导入报告只报站数，用户完全看不出少了一个。
             * csp_ 分支早就用 #2/#3 编号解决同一个问题，这里补齐。
             *
             * 只和**配置文件内部**比，不和静态基线比：配置里写 "豆瓣" 仍然
             * 覆盖内置那个（ADR-D7：改源不发版）。
             */
            java.util.Map<String, String> takenKey = new java.util.HashMap<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject s = arr.optJSONObject(i);
                if (s == null) continue;
                String api = s.optString("api", "");
                if (api.isEmpty()) continue;
                // 非 csp_ 的 api（drpy 的 .js、以及未来的 py:）不再丢弃：
                // 记进 API 表，由 call() 分派到对应运行时。
                if (!api.startsWith("csp_")) {
                    String key = s.optString("key", "");
                    if (key.isEmpty()) continue;
                    Object extObj = s.opt("ext");
                    String ext = extObj == null || extObj == JSONObject.NULL ? ""
                            : (extObj instanceof String ? (String) extObj : String.valueOf(extObj));
                    /*
                     * 重复判定要带上 ext：drpy 站常共用同一个引擎地址（api 相同），
                     * 靠 ext 区分内容。只比 api 会把「同 key、同引擎、不同 ext」
                     * 的第二条静默吞掉。
                     */
                    String sig = api + "\u0000" + ext;
                    String useKey = key;
                    boolean duplicate = false;
                    for (int n = 1; ; n++) {
                        String prev = takenKey.get(useKey);
                        if (prev == null) break;              // 空位
                        if (prev.equals(sig)) {               // 同 key 同 api 同 ext = 重复条目
                            duplicate = true;
                            break;
                        }
                        useKey = key + "#" + (n + 1);         // 其余情况 = 并列
                    }
                    if (duplicate) continue;
                    takenKey.put(useKey, sig);
                    CONFIG_SITE_KEYS.add(useKey);
                    SITES.put(useKey, cleanSiteName(s.optString("name", key), key));
                    API.put(useKey, api);
                    if (!ext.isEmpty()) EXT.put(useKey, ext);
                    String pk = s.optString("_pack", "");
                    if (!pk.isEmpty()) SITE_PACK.put(useKey, pk);
                    continue;
                }
                String cls = api.substring(4);

                Object extObj = s.opt("ext");
                String ext = extObj == null || extObj == JSONObject.NULL ? ""
                        : (extObj instanceof String ? (String) extObj : String.valueOf(extObj));

                int n = seen.merge(cls, 1, Integer::sum);
                String key = n == 1 ? cls : cls + "#" + n;
                // 配置里的 ext 一律优先，**包括首个实例**。
                //
                // 早先只在 n>1 时写 ext，理由是"硬编码那份实测可用"。但那样会让
                // 单实例站点的 ext 永远无法通过配置修改 —— 导入一份外部配置后，
                // 里面只有一条 csp_Market 时它的 ext 被静默丢弃，表现为
                // "导入成功但站点还是报错"（实测：Market/AList 的 init 拿不到 ext 就 NPE）。
                // ADR-D7 要的是"改源不发版"，所以配置该赢；配置里 ext 为空时才保留硬编码默认值。
                //
                // 这里原来还要求 n>1 才补 SITES，导致"jar 里有这个类、但我们没静态
                // 注册"的站导入后进不了站点表 —— 文件里写着、界面上找不到。
                // 缺了就补，静态注册那份不受影响（put 只在 key 不存在时发生）。
                if (!SITES.containsKey(key)) {
                    SITES.put(key, cleanSiteName(s.optString("name", cls), cls));
                }
                CONFIG_SITE_KEYS.add(key);
                if (!ext.isEmpty()) EXT.put(key, ext);
                String pk = s.optString("_pack", "");
                if (!pk.isEmpty()) SITE_PACK.put(key, pk);
            }
            System.out.println("[api] multi-instance sites: " + SITES.size());
        } catch (Throwable t) {
            System.out.println("[api] config.sites.json ignored: " + t);
        }
    }

    /** 去掉配置里用于装饰的 emoji / 方框字符 */
    private static String cleanSiteName(String raw, String fallback) {
        if (raw == null || raw.trim().isEmpty()) return fallback;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == 0x2503 || c == 0xFE0F || c == 0x20E3) continue;
            if (Character.isLetterOrDigit(c) || c == ' ' || c == '-' || c == '_') sb.append(c);
        }
        String out = sb.toString().trim();
        return out.isEmpty() ? fallback : out;
    }

    private static final Map<String, Object> CACHE = new ConcurrentHashMap<>();
    private static final ExecutorService POOL = Executors.newFixedThreadPool(12);

    /**
     * 扇出池：搜索 / 直播这类「一次打 200+ 个源」的场景专用。
     *
     * <p><b>为什么不能共用 POOL</b>：POOL 只有 12 个线程，而搜索要提交 270 个任务。
     * 每个任务在池线程里先抢 Semaphore 再干活，12 个慢源（drpy 常 30s 才超时）
     * 占满线程后，后面 258 个任务连"开始"的机会都没有——20 秒总预算一过，
     * 聚合结果就是空的。实测日志：5 个 drpy 源各跑 30s，groups=0。
     *
     * <p>并发上限靠 gate（Semaphore）控制，池本身给足线程，
     * 这样"哪些源在跑"由 gate 决定，而不是被池大小意外截断。
     */


    /**
     * 源站扇出池。
     *
     * <p>★ 2026-11-25 从"无上限 cached"改成**固定 64 线程**（日志 A7：旧包线程
     * 峰值 188，新包 135）。iOS 上 JVM 与 WKWebView 同进程，线程数会直接顶高
     * 常驻内存，极端时触发 Jetsam 把整个 App 带走。
     *
     * <p>为什么是"固定线程 + 无界队列"而不是"cached + 上限 + CallerRuns"：
     * 一次搜索会提交 200+ 个源任务，无界队列负责排队、不会 reject，也不会像
     * CallerRuns 那样把任务塞回聚合线程同步跑（那等于取消并发限流，
     * `tests/health-classification.test.ts` 有门禁）。64 与 4 核设备上的
     * 搜索并发（≤24）留了余量，探活/解析也共用这个池。
     */
    private static final int FANOUT_MAX = 64;
    private static final ExecutorService FANOUT = new java.util.concurrent.ThreadPoolExecutor(
            FANOUT_MAX, FANOUT_MAX, 60L, java.util.concurrent.TimeUnit.SECONDS,
            new java.util.concurrent.LinkedBlockingQueue<>(),
            r -> {
                Thread t = new Thread(null, r, "tv-fanout", routes.SearchRoutes.STACK_BYTES);
                t.setDaemon(true);
                return t;
            });

    /**
     * 单条解析器的超时。
     *
     * <p>公共 jx 接口经常半死（连得上但不返回），type 4 要并发跑好几条，
     * 没有上限就会把整个 /api/parse 拖到前端放弃。15s 是实测可接受的上界
     * ——超过这个时间用户已经在怀疑"是不是卡住了"。
     */
    private static final int PARSE_TIMEOUT_MS = 15_000;

    /*
     * 反射调用 jar 解析器可能永久卡住；探测/解析总预算必须能甩开它，
     * 用独立有界 daemon 池 submit + get(remaining) 硬约束，不能占住请求线程。
     */
    private static final ExecutorService PARSE_REFLECT_POOL =
            new ThreadPoolExecutor(4, 4, 30L, TimeUnit.SECONDS,
                    new java.util.concurrent.LinkedBlockingQueue<>(16),
                    r -> {
                        Thread t = new Thread(r, "tv-parse-ref");
                        t.setDaemon(true);
                        return t;
                    });

    private static long remainingMs(long deadline) {
        if (deadline <= 0) return Integer.MAX_VALUE;
        return Math.max(0L, deadline - System.currentTimeMillis());
    }
    /**
     * 后端版本；健康检查与前端能力协商用。
     *
     * <p>★ 不在编译期写死版本号：它一旦参与编译，凡是"按源码 hash 做缓存键"的下游
     * （PC 插件 zip、apiserver.jar、安装目录里的 classes）每发一版都会失效——插件链实测每版
     * 多花 77s 并多存一份约 80MB 的缓存。真实版本由打包脚本写到 VERSION 文件里，
     * 运行时解析（顺序见 {@link #resolveVersion()}）。
     *
     * <p>代价：打包必须带上 VERSION。四条路径都有断言兜底：
     * build-plugin-linux.sh / server/build-release-linux.sh。
     */
    public static final String VERSION = resolveVersion();

    private static String resolveVersion() {
        String v = System.getProperty("tv.version");
        if (v == null || v.trim().isEmpty()) v = System.getenv("TV_VERSION");
        if (v == null || v.trim().isEmpty()) v = firstVersionFile();
        return (v == null || v.trim().isEmpty()) ? "unknown" : v.trim();
    }

    private static String firstVersionFile() {
        // 相对当前目录：PC 插件目录、NAS 应用目录都直接 chdir 进来
        String[] rel = {"VERSION", "seed/apiserver/VERSION", "app/seed/apiserver/VERSION"};
        for (String r : rel) {
            String s = readSmallText(new File(r));
            if (s != null) return s;
        }
        try {
            java.security.CodeSource cs = ApiServer.class.getProtectionDomain().getCodeSource();
            if (cs != null) {
                File self = new File(cs.getLocation().toURI());
                File dir = self.isDirectory() ? self : self.getParentFile();
                if (dir != null) {
                    String s = readSmallText(new File(dir, "VERSION"));
                    if (s != null) return s;
                }
            }
        } catch (Throwable ignored) {
            // 拿不到自身位置（罕见），落到 unknown
        }
        return null;
    }

    /** 读一个小文本文件并 trim；不存在/读失败/空白都返回 null。 */
    private static String readSmallText(File f) {
        if (f == null || !f.isFile()) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] b = new byte[256];
            int n;
            while ((n = in.read(b)) > 0) buf.write(b, 0, n);
            String s = new String(buf.toByteArray(), StandardCharsets.UTF_8).trim();
            return s.isEmpty() ? null : s;
        } catch (Throwable ignored) {
            return null;
        }
    }
    /** 进程启动时间（毫秒），用于 uptime。 */
    private static volatile long STARTED_AT = 0;


    public static void main(String[] args) throws Exception {
        // 先把参数交给 DataPaths（它可能在任何静态初始化里被调用）
        core.DataPaths.MainArgs.set(args);
        /*
         * 代理认证器只装在 JVM 后端；TV local 有自己的 OkProxySelector 认证链，
         * 走 GatewayServer 反射启动（不经过 main），不会被这里覆盖。
         */
        core.Outbound.install();
        String argBind = null;
        for (String a : args) {
            // 支持三种写法：裸数字 / --port=NNNN / --port NNNN 的后半段
            if (!a.isEmpty() && !a.startsWith("--")) {
                try {
                    port = Integer.parseInt(a.trim());
                } catch (NumberFormatException ignored) {
                }
            } else if (a.startsWith("--port=")) {
                try {
                    port = Integer.parseInt(a.substring("--port=".length()).trim());
                } catch (NumberFormatException ignored) {
                }
            } else if (a.startsWith("--bind=")) {
                argBind = a.substring("--bind=".length()).trim();
            }
        }
        // 端口也可用环境变量覆盖（PC sidecar 友好）
        String envPort = System.getenv("TV_PORT");
        if (envPort != null && !envPort.trim().isEmpty()) {
            try {
                port = Integer.parseInt(envPort.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        // 参数就绪后再做依赖 DataPaths 的初始化（静态块里做会丢掉 --data-dir）
        boot();
        String bind = "0.0.0.0";
        if (argBind != null && !argBind.isEmpty()) bind = argBind;
        String envBind = System.getenv("TV_BIND");
        if (envBind != null && !envBind.trim().isEmpty()) bind = envBind.trim();
        BIND_ADDR = bind;

        listen(bind, port, 48);
        STARTED_AT = System.currentTimeMillis();
        logStartupTail(port);
    }

    /**
     * 起服务之后的日志尾巴。抽出来是因为 Android 侧不打印这些
     * （stdout 在 Android 上等于丢弃），但 JVM 侧仍需完整交代。
     */
    private static void logStartupTail(int actualPort) {
        System.out.println("[api] " + VERSION + " listening on http://127.0.0.1:" + actualPort);
        System.out.println("[api] sites: " + siteCount() + " | ext: " + implementedExtCount());
        System.out.println("[api] data: " + core.DataPaths.root().toAbsolutePath());
        System.out.println("[api] danmaku api: " + (routes.DanmakuRoutes.danmakuApiConfigured()
                ? "configured"
                : (routes.DanmakuRoutes.bundledDanmakuHost().isEmpty()
                        ? "not configured (using built-in hosts)"
                        : "built-in node host (danmaku-host.txt)")));
        /*
         * 说清 /spider-latest.jar 下发的是哪种形态。
         *
         * 这个端点同时服务 PC 插件和 Android 客户端，两者要的形态不同（class vs dex）。
         * 以前只有 class 版可发，电视台客户端拿到必然报「jar 里没有类」，
         * 而这种失败发生在客户端，后端日志里一点痕迹都没有——加这行省掉一轮猜。
         */
        File served = core.ConfigFetch.findSpiderJarForClient();
        if (served == null) {
            System.out.println("[api] spider jar: NOT FOUND (clients cannot load sites)");
        } else {
            boolean dex = core.ConfigFetch.hasClassesDex(served);
            System.out.println("[api] spider jar: " + served.getPath()
                    + " (" + (dex ? "dex — Android OK" : "class only — Android CANNOT load") + ")");
        }
    }

    /**
     * 初始化：参数已就绪、DataPaths 已可用之后跑。
     *
     * <p>JVM 的 {@code main} 与 Android 的 {@code GatewayServer.start} 都调它，
     * 这样站点表、多实例、健康状态、缓存清单的加载逻辑只有一份。
     */
    public static void boot() {
        /*
         * ★ 必须在 initAfterArgs() 之前设。
         *
         * 安全 DNS（safeDns）模式下，Scrape.httpConnection 会连 DoH 解析出的
         * 真实 IP，再把 Host 头设回原域名。HttpURLConnection 默认禁止改 Host，
         * 而它只在**类第一次初始化时**读一次 sun.net.http.allowRestrictedHeaders。
         *
         * initAfterArgs() 里 Jars.reload() 可能已经发起 HTTP（下载/校验 spider jar），
         * 一旦 HttpURLConnection 先初始化，这里再设就无效 → Host 被静默丢掉 →
         * 豆瓣 frodo 等按 Host 分流的站点返回 EOF/400，原生源表现为空列表。
         * 2026-11-11 OECT 实测：safeDns=true 时豆瓣 0 条，safeDns=false 正常。
         */
        System.setProperty("sun.net.http.allowRestrictedHeaders", "true");
        initAfterArgs();
        System.setProperty("http.agent", "okhttp/3.12.0");
        try {
            java.security.Security.addProvider((java.security.Provider) Class
                    .forName("org.bouncycastle.jce.provider.BouncyCastleProvider")
                    .getDeclaredConstructor().newInstance());
        } catch (Throwable ignored) {
        }
    }

    /**
     * 起 HTTP 监听。JVM 与 Android 只在这一步分叉——由 {@code platform.ServerProvider}
     * 决定用哪种传输实现，之后的 {@link #handle} 完全相同。
     *
     * @param bind    监听地址；Android 侧固定 {@code 127.0.0.1}
     * @param port    端口
     * @param threads 工作线程数
     */
    public static platform.HttpServer listen(String bind, int port, int threads) throws Exception {
        platform.ServerProvider.autoDetect();
        BIND_ADDR = bind;
        LISTEN_THREADS = threads;
        platform.HttpServer server = platform.HttpServer.create(
                new InetSocketAddress(bind, port), 0);
        server.start(ApiServer::handle, threads);
        // 回写实际端口：片库 SMB 转码要拼内部回环流地址（F2，2026-11-17），
        // TV 网关/PC 顺延端口时也必须跟着变。
        ApiServer.port = port;
        core.Transcode.apiPort = port;
        // 上次进程可能把转码 ffmpeg 留成孤儿（继续占 VDEC/RGA、永远不写 .done）
        core.Transcode.killStaleTranscodes();
        HOST = server;
        startHostKeeper(bind, port, threads);
        routes.ConfigRoutes.resumePendingJarConversion();
        return server;
    }

    /** 当前监听器；看门狗重绑时替换。 */
    private static volatile platform.HttpServer HOST;

    /** 守夜/看门狗只起一次（listen 可能被重绑逻辑再次调用）。 */
    private static volatile boolean hostKeeperStarted;

    /** 当前监听地址；局域网调试开关会在运行时改它并重绑。 */
    private static volatile String BIND_ADDR = "0.0.0.0";

    /** listen() 的工作线程数，重绑时要沿用。 */
    private static volatile int LISTEN_THREADS = 48;


    /**
     * 宿主保活 + 自探活。
     *
     * <p><b>★ 为什么要一条非 daemon 的守夜线程</b>（2026-11-24 真机实测）：
     * 端内 JVM 是从 JNI 里起来的，{@code ApiServer.main} 起完监听就返回；
     * JDK 的 HTTP 分发线程是从**调用线程**继承 daemon 属性的，而 JNI attach
     * 的线程是 daemon —— 于是整个 VM 里可能只剩线程池那几条"可回收"的线程。
     * 一旦最后一条非 daemon 线程结束，VM 会 DestroyJavaVM：端口被关掉，
     * App 还活着，之后每个请求都立刻 {@code Load failed}（导入完成后就撞上）。
     * 这条线程从头到尾只 sleep，唯一作用就是"本进程活着期间 VM 不许退"。
     *
     * <p><b>看门狗</b>（daemon）：每 5 秒真发一次 {@code GET /api/_hb}。
     * 连接被拒（监听 socket 不在了）时 1.2 秒后再确认一次，仍然不通就停掉旧监听器
     * 重绑同一端口 —— 万一分发线程被异常带走，网关能自己回来，而不是让用户看着
     * "设置页已连接、首页断连"。探活成功每 60 秒打一行 {@code [hb] ok}，给日志留时间戳。
     *
     * <p><b>为什么是 5 秒而不是 15 秒</b>（2026-11-25）：iOS 从后台回来时，系统可能已经把
     * 监听 socket 收走；15 秒一轮 + 连续 2 次 = 最多 30 秒断连，前端早报了 5 次网络失败。
     * 连接被拒说明没有新连接可服务，确认 1.2 秒后重绑不会误伤在途视频流。
     */
    private static void startHostKeeper(final String bind, final int port, final int threads) {
        if (hostKeeperStarted) return;
        hostKeeperStarted = true;

        Thread keeper = new Thread(() -> {
            for (;;) {
                try {
                    Thread.sleep(3_600_000L);
                } catch (InterruptedException ignored) {
                    // 没人会中断它；真被中断也继续睡
                }
            }
        }, "tv-host-keeper");
        keeper.setDaemon(false);
        keeper.start();

        Thread watchdog = new Thread(() -> {
            long lastBeat = 0;
            long lastBusy = 0;
            for (;;) {
                try {
                    Thread.sleep(5_000L);
                    /*
                     * 端内壳主动停用网关（TV 设置页「停用本机执行」）时，
                     * GatewayServer.stop() 会把看门狗关掉；否则 5 秒后它发现
                     * 端口连不上，会「好心」重绑 —— 用户刚停用又被拉起来。
                     */
                    if (!WATCHDOG_ENABLED) continue;
                    int st = probeState(port);
                    long now = System.currentTimeMillis();
                    if (st > 0) {
                        if (now - lastBeat >= 60_000L) {
                            lastBeat = now;
                            System.out.println("[hb] ok threads=" + Thread.activeCount()
                                    + " sites=" + siteCount());
                        }
                    } else if (st == 0) {
                        /*
                         * 连得上但没响应 = 线程池满了（长流/慢源），**不是监听死了**。
                         * 这里绝对不能重绑：重绑会掐掉所有在途的视频流，用户看到的就是
                         * "看着看着所有线路都播不出来"（2026-11-24 真机）。
                         */
                        if (now - lastBusy >= 60_000L) {
                            lastBusy = now;
                            System.out.println("[busy] gateway saturated (probe timed out), skip rebind");
                        }
                    } else {
                        /*
                         * 连接被拒 = 没有进程在听这个端口（分发线程死了 / VM 正在退）。
                         * 1.2 秒后再确认：这期间如果有请求进来也会立刻失败，不会误伤在途流。
                         */
                        System.out.println("[watchdog] connect failed; confirming");
                        Thread.sleep(1_200L);
                        if (!WATCHDOG_ENABLED) continue;
                        if (probeState(port) < 0) {
                            rebindListener(port, threads);
                        } else {
                            System.out.println("[watchdog] back before rebind");
                        }
                    }
                } catch (InterruptedException ignored) {
                    // kickWatchdog()（App 回前台）会中断 sleep：马上进入下一轮探活
                } catch (Throwable t) {
                    System.out.println("[watchdog] " + t);
                }
            }
        }, "tv-host-watchdog");
        watchdog.setDaemon(true);
        WATCHDOG = watchdog;
        watchdog.start();
    }

    /** 看门狗线程；端内壳回前台时 {@link #kickWatchdog()} 唤醒它。 */
    private static volatile Thread WATCHDOG;

    /**
     * 看门狗是否允许自动重绑。
     *
     * <p>端内壳「停用本机执行」会调 {@code setWatchdogEnabled(false)}：用户明确要求
     * 停掉网关时，看门狗不能 5 秒后又把它拉起来。重新启动网关（GatewayServer.start）
     * 会再置 true；线程本身只睡不退出，重开即可继续探活。
     */
    private static volatile boolean WATCHDOG_ENABLED = true;

    /** 端内壳用（反射调用）：暂停/恢复看门狗的自动重绑。 */
    public static void setWatchdogEnabled(boolean enabled) {
        WATCHDOG_ENABLED = enabled;
        // 关/开都踢一下：关掉要立刻停止（避免正好在重绑窗口），开启要立刻恢复探活
        kickWatchdog();
    }

    /**
     * 端内壳回前台时踢一下看门狗。
     *
     * <p>iOS 挂起时整进程冻结，看门狗也停；回前台后如果干等 5 秒，用户会先看到
     * 「后端连接中断」再等重绑。JNI（JvmBridge）在 scenePhase == active 时调这里，
     * 让探活立刻跑一轮。
     */
    public static void kickWatchdog() {
        Thread t = WATCHDOG;
        if (t != null) t.interrupt();
    }

    /** 真发一次 HTTP 请求（只连上不算数：分发线程死了 backlog 仍会接连接）。 */
    /**
     * 探活三态：**1 = 有 HTTP 响应；0 = 连上了但没响应（线程池满了）；-1 = 连不上（监听没了）**。
     *
     * <p>为什么必须分开（2026-11-24 真机）：iOS 上视频分片走 `/api/proxy/stream`，
     * Zero 解释执行下每片要几秒、还一直占着网关线程。十几路之后线程池（16）满了，
     * 新连接进得来但没人处理 —— 旧探活把这种情况当"监听死了"直接重绑，
     * **把正在播的流全掐了**，而真正要做的只是"别在忙的时候动它"。
     */
    private static int probeState(int port) {
        java.net.Socket s = new java.net.Socket();
        try {
            try {
                s.connect(new InetSocketAddress("127.0.0.1", port), 1200);
            } catch (Throwable refused) {
                return -1;
            }
            s.setSoTimeout(2500);
            s.getOutputStream().write(("GET /api/_hb HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                    + "Connection: close\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            s.getOutputStream().flush();
            java.io.InputStream in = s.getInputStream();
            int c = in.read();
            return c == 'H' ? 1 : 0;
        } catch (Throwable t) {
            // 连上了但读超时/被重置：多半是忙，不是死
            return 0;
        } finally {
            try {
                s.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /** 分发线程被带走后的自愈：停掉旧监听器，在原端口重建。 */
    private static void rebindListener(int port, int threads) {
        String bind = BIND_ADDR;
        try {
            platform.HttpServer old = HOST;
            if (old != null) {
                try {
                    old.stop();
                } catch (Throwable ignored) {
                }
            }
            platform.HttpServer again = platform.HttpServer.create(
                    new InetSocketAddress(bind, port), 0);
            again.start(ApiServer::handle, threads);
            HOST = again;
            System.out.println("[watchdog] listener rebound on " + bind + ":" + port);
        } catch (Throwable t) {
            System.out.println("[watchdog] rebind failed: " + t);
        }
    }

    /**
     * CORS 策略：`any`（默认，不限制来源）或 `list`（只放行白名单）。
     *
     * <p><b>★ 默认不拦截</b>（2026-11-02 用户明确要求："默认不拦截"）。
     *
     * <p>为什么要可配而不是硬编码网段：部署形态太多了 —— 局域网、Tailscale、
     * ZeroTier、frp 反代、Cloudflare Tunnel、公网域名……靠 `isPrivateHost()`
     * 猜网段必然漏（用户就是被"Tailscale 的 100.x 不在 RFC1918 里"卡住的）。
     * 网络边界该由**部署者**声明，不该由代码猜。
     *
     * <p>读取顺序：环境变量 `TV_CORS` → policy.json 的 `corsOrigins` → 默认 `*`。
     * <ul>
     *   <li>`TV_CORS=*` 或未设置 → 任何 Origin 都放行（本机自用 / 内网部署）</li>
     *   <li>`TV_CORS=https://a.com,https://b.com` → 只放行这些（公网暴露时用）</li>
     *   <li>`TV_CORS=none` → 只放行本机与各端壳，其余全拦（最严）</li>
     * </ul>
     *
     * <p>注意：CORS 只防"浏览器里的第三方页面"。任何能直连端口的人本来就能
     * 用 curl 写，所以真正的访问控制是网络边界 + `TV_AUTH_TOKEN`（若需要）。
     */
    /** 从环境变量/policy 解析出 CORS 策略。返回 null 表示"any"。 */
    private static String[] corsAllowList() {
        String raw = System.getenv("TV_CORS");
        if (raw == null || raw.trim().isEmpty()) {
            // 兼容旧配置：policy.json 里显式写了 corsOrigins 才当白名单
            JSONArray p = loadPolicy().optJSONArray("corsOrigins");
            if (p == null || p.length() == 0) return null;   // 默认 any
            String[] out = new String[p.length()];
            for (int i = 0; i < p.length(); i++) out[i] = p.optString(i, "").trim().toLowerCase();
            return out;
        }
        String v = raw.trim();
        if ("*".equals(v) || "any".equalsIgnoreCase(v)) return null;
        if ("none".equalsIgnoreCase(v)) return new String[0];
        String[] parts = v.split(",");
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String s : parts) {
            String t = s.trim().toLowerCase();
            if (!t.isEmpty()) out.add(t);
        }
        return out.toArray(new String[0]);
    }

    /**
     * 计算本次请求该发的 `Access-Control-Allow-Origin`。
     *
     * <p>返回 {@code null} = **不下发**这个头（浏览器会拦下跨源读取）。
     *
     * <p>这个函数同时是"来源是否可信"的**唯一判据**（{@link #originAllowed}
     * 直接复用它）。两份判据分开写会漂移 —— 2026-11-02 的
     * "Tailscale 部署全站 403" 就是漂移的结果。
     *
     * <p>策略见 {@link #corsAllowList()}：默认 `*`（不限制）。
     */
    private static String corsAllowedOrigin(String origin) {
        if (origin == null || origin.isEmpty()) return "*";   // 非浏览器，不受约束
        String o = origin.trim().toLowerCase();
        String[] allow = corsAllowList();
        // null = 默认放行（本机自用 / 内网部署，用户明确要求"默认不拦截"）
        if (allow == null) return origin;
        // 空数组 = none：只放行本机与各端壳
        // 桌面壳：Tauri 在 Windows 用 http://tauri.localhost，其它平台用 tauri://localhost
        if (o.equals("tauri://localhost") || o.equals("http://tauri.localhost")
                || o.equals("https://tauri.localhost")) return origin;
        // file:// 页面（TV WebView / 本地 HTML 壳）
        if (o.equals("null")) return origin;
        /*
         * TV 内置页（WebViewAssetLoader）与 tv.local 永远放行：
         * 它们的来源既不是 http(s) 也不是任何"部署域名"，写进白名单也没法枚举。
         */
        if (o.startsWith("http://") || o.startsWith("https://")) {
            String host = hostOf(o);
            if (host.equals("localhost") || host.equals("127.0.0.1")
                    || host.equals("[::1]") || host.equals("::1")
                    || host.equals("tv.local")) {
                return origin;
            }
            if (host.equals("appassets.androidplatform.net")
                    || host.endsWith(".androidplatform.net")) return origin;
        }
        for (String x : allow) {
            if (!x.isEmpty() && x.equals(o)) return origin;
        }
        System.out.println("[cors] blocked origin " + origin);
            core.LogBuffer.warn("cors", "blocked origin " + core.LogBuffer.scrub(origin));
        return null;
    }

    /**
     * 从 `scheme://host[:port]` 里取出 host。
     *
     * <p>★ 原来用 `lastIndexOf(':')`，IPv6 字面量会被切坏：
     * `http://[::1]:30010` → `[::1]` 侥幸对，但 `http://[::1]`（无端口）
     * → `[::` 就错了。改成"先看有没有括号，有就取到右括号为止"。
     */
    private static String hostOf(String originLower) {
        int p = originLower.indexOf("://");
        if (p < 0) return originLower;
        String hostPort = originLower.substring(p + 3);
        // 去掉可能的 userinfo（Origin 头不会带，防御性处理）
        int at = hostPort.lastIndexOf('@');
        if (at >= 0) hostPort = hostPort.substring(at + 1);
        if (hostPort.startsWith("[")) {
            int end = hostPort.indexOf(']');
            return end > 0 ? hostPort.substring(0, end + 1) : hostPort;
        }
        int colon = hostPort.lastIndexOf(':');
        return colon > 0 ? hostPort.substring(0, colon) : hostPort;
    }

    /**
     * 主机名是否落在「内网可达」的地址族。
     *
     * <p><b>⚠ 已不是 CORS 判据</b>（2026-11-02）。CORS 现在按 {@link #corsAllowList()}
     * 的策略走，**默认完全不拦**，不再靠猜网段。
     *
     * <p>为什么删掉"猜网段"这条路：部署形态太多 —— 局域网、Tailscale、ZeroTier、
     * frp 反代、Cloudflare Tunnel、公网域名，枚举必然漏（用户就是被
     * "Tailscale 的 100.x 不属于 RFC1918" 卡住的）。网络边界由部署者声明，
     * 不该由代码猜。
     *
     * <p>这里保留给"需要判断某个地址是不是内网"的场景（例如 SSRF 校验），
     * 不参与 Origin 白名单。调用方只应关心"这个地址能否从公网直达"。
     */
    private static boolean isPrivateHost(String host) {
        String h = host.startsWith("[") && host.endsWith("]")
                ? host.substring(1, host.length() - 1) : host;
        if (h.endsWith(".local") || h.endsWith(".lan") || h.endsWith(".home")) return true;
        if (h.endsWith(".ts.net") || h.endsWith(".tailscale.net")) return true;
        if (h.equals("appassets.androidplatform.net")) return true;
        if (h.endsWith(".androidplatform.net")) return true;
        String[] p = h.split("\\.");
        if (p.length != 4) return false;
        int[] n = new int[4];
        for (int i = 0; i < 4; i++) {
            try {
                n[i] = Integer.parseInt(p[i]);
            } catch (NumberFormatException e) {
                return false;
            }
            if (n[i] < 0 || n[i] > 255) return false;
        }
        // 10/8、192.168/16、172.16/12、169.254/16（链路本地，直连时常见）
        if (n[0] == 10) return true;
        if (n[0] == 192 && n[1] == 168) return true;
        if (n[0] == 172 && n[1] >= 16 && n[1] <= 31) return true;
        if (n[0] == 169 && n[1] == 254) return true;
        // 100.64/10（CGNAT）：Tailscale / ZeroTier / 运营商级 NAT
        if (n[0] == 100 && n[1] >= 64 && n[1] <= 127) return true;
        return false;
    }

    /** 按来源重算一次 CORS 头（媒体/图片/jar 这些分支自己 set 头会覆盖全局策略）。 */
    private static void applyCors(HttpExchange ex) {
        String allow = corsAllowedOrigin(ex.getRequestHeaders().getFirst("Origin"));
        if (allow == null) ex.getResponseHeaders().remove("Access-Control-Allow-Origin");
        else ex.getResponseHeaders().set("Access-Control-Allow-Origin", allow);
    }

    // ---------------------------------------------------------------- 限流

    /**
     * 固定窗口计数：key = 桶名|IP，value = {窗口起点毫秒, 次数}。
     *
     * <p>为什么不用令牌桶：这里要挡的是"被刷"，不是给单个客户端做平滑；
     * 固定窗口的实现只有两个数，出问题时也能一眼从日志算出配额。
     */
    private static final ConcurrentHashMap<String, long[]> RATE_BUCKETS = new ConcurrentHashMap<>();

    /** policy.json 没配时的默认值：一次播放的 Range 请求通常个位数，给足余量。 */
    private static int rateLimitDefault(String bucket) {
        return bucket.equals("parse") ? 30 : 240;
    }

    /** 0 或负数 = 关闭该桶限流（自建环境不需要时可在 policy.json 关掉）。 */
    private static int rateLimitFor(String bucket) {
        try {
            JSONObject rl = loadPolicy().optJSONObject("rateLimit");
            if (rl == null) return rateLimitDefault(bucket);
            int v = rl.optInt(bucket, rateLimitDefault(bucket));
            return v;
        } catch (Throwable t) {
            return rateLimitDefault(bucket);
        }
    }

    private static long rateWindowMs() {
        try {
            JSONObject rl = loadPolicy().optJSONObject("rateLimit");
            int sec = rl == null ? 10 : rl.optInt("windowSec", 10);
            return Math.max(1, sec) * 1000L;
        } catch (Throwable t) {
            return 10_000L;
        }
    }

    /**
     * 调用方 IP。
     *
     * <p>默认只认 socket 地址：X-Forwarded-For 谁都能伪造，直接信等于把限流交给攻击者。
     * 部署在 nginx / 反向代理后面时可在 policy.json 打开
     * {@code trustProxy:true}，此时取 XFF 的**最后一跳**——那是 nginx 亲眼看得到的地址；
     * 取第一跳会拿到客户端自己填的值。
     */
    private static String clientIp(HttpExchange ex) {
        try {
            if (loadPolicy().optBoolean("trustProxy", false)) {
                String xff = ex.getRequestHeaders().getFirst("X-Forwarded-For");
                if (xff != null && !xff.trim().isEmpty()) {
                    String[] parts = xff.split(",");
                    String last = parts[parts.length - 1].trim();
                    if (!last.isEmpty()) return last;
                }
                String real = ex.getRequestHeaders().getFirst("X-Real-IP");
                if (real != null && !real.trim().isEmpty()) return real.trim();
            }
            return ex.getRemoteAddress().getAddress().getHostAddress();
        } catch (Throwable t) {
            return "unknown";
        }
    }

    /** 超过配额返回 true。窗口满时顺带清理过期条目，避免长期运行堆无限涨。 */
    private static boolean rateLimited(String ip, String bucket, int limit, long windowMs) {
        long now = System.currentTimeMillis();
        String key = bucket + "|" + ip;
        long[] cell = RATE_BUCKETS.computeIfAbsent(key, k -> new long[]{now, 0});
        synchronized (cell) {
            if (now - cell[0] >= windowMs) {
                cell[0] = now;
                cell[1] = 0;
            }
            cell[1]++;
            if (cell[1] > limit) return true;
        }
        if (RATE_BUCKETS.size() > 4096) {
            for (Map.Entry<String, long[]> e : RATE_BUCKETS.entrySet()) {
                long[] v = e.getValue();
                boolean stale;
                synchronized (v) {
                    stale = now - v[0] >= windowMs;
                }
                if (stale) RATE_BUCKETS.remove(e.getKey(), v);
            }
        }
        return false;
    }

    /**
     * 期望的写操作令牌。**环境变量优先于 policy.json**。
     *
     * <p>为什么要支持环境变量（2026-10-30）：私有部署的惯例是"配置从
     * 环境注入"，改一个密钥不该要求找到数据目录手写文件再重启服务。
     * 与本文件里 `TV_DANMAKU_API` / `TV_JS_RUNTIME` 同一套优先级：
     * 环境变量非空则用它，否则回落 policy.json。
     *
     * <p>两处都返回空串 = 鉴权关闭（默认）。这是刻意的默认值：
     * 只监听 127.0.0.1 的单机自用不需要令牌，设了反而给自己添麻烦。
     */
    private static String authTokenExpected() {
        String env = System.getenv("TV_AUTH_TOKEN");
        if (env != null && !env.trim().isEmpty()) return env.trim();
        return loadPolicy().optString("authToken", "");
    }

    /** 哪些写操作需要 token。GET/HEAD 永不拦。 */
    private static boolean writeRequiresAuth(String method, String path) {
        if (authTokenExpected().isEmpty()) return false;
        String m = method == null ? "" : method.toUpperCase();
        if (m.equals("GET") || m.equals("HEAD") || m.equals("OPTIONS")) return false;
        return path.startsWith("/api/state/")
                || path.equals("/api/config/import")
                || path.equals("/api/config/backup")
                || path.equals("/api/config/history")
                || path.equals("/api/config/site/remove")
                || path.equals("/api/config/packs/remove")
                || path.equals("/api/config/netdisk-cookie")
                || path.equals("/api/lives")
                || path.equals("/api/policy")
                || path.equals("/api/webdav")
                || path.startsWith("/api/library")
                || path.startsWith("/api/cache")
                || path.startsWith("/api/health/")
                || path.startsWith("/api/transcode")
                /*
                 * 下面这几个原来漏了（2026-10-30 安全审计 H15，实测都能匿名成功）：
                 * 清日志 / 清海报缓存 / 清刮削缓存 / 清搜索缓存都是写操作；
                 * /api/llm/relay 会带着用户的 apiKey 往任意 URL 发请求；
                 * /api/cast 能对内网任意地址发 SOAP。
                 */
                || path.equals("/api/llm/relay")
                || path.equals("/api/cast")
                || path.equals("/api/logs")
                || path.equals("/api/_clientlog")
                || path.equals("/api/posters")
                || path.equals("/api/scrape")
                || path.startsWith("/api/source/")
                || path.startsWith("/api/source-probe")
                || path.equals("/api/egress/scan")
                || path.equals("/api/egress/audit")
                || path.equals("/api/search/cache")
                || path.startsWith("/api/privacy/");
    }

    /**
     * 这个跨源来源能不能对这个后端发起写请求。
     *
     * <p><b>为什么需要它</b>（2026-10-30 安全审计 H2）：所有写端点都接受
     * `text/plain` 且不校验 Origin，于是用户只要用浏览器打开一个恶意页面，
     * 那个页面就能 `POST /api/policy {"corsAllowAny":true}` 打开 CORS、
     * 改片库、写收藏 —— 全是**盲写**，不需要读响应。更糟的是
     * `/api/cache/export-to` 只判"远端是回环"，而 CSRF 请求的远端**正是**
     * 127.0.0.1，那道门形同虚设（实测能在本机任意目录建文件）。
     *
     * <p>判据不是"伪造 Origin"（伪造不了，浏览器只会填自己的），而是
     * **所有跨源页面发起的写请求**：它们的 Origin 一定不在这里。
     * 本机脚本 / curl / 应用自身都不带 Origin，直接放行。
     */
    private static boolean originAllowed(HttpExchange ex) {
        String origin = ex.getRequestHeaders().getFirst("Origin");
        if (origin == null || origin.trim().isEmpty()) return true;   // 非浏览器
        String o = origin.trim().toLowerCase();
        // 默认策略是"完全不拦"（TV_CORS 未设置或为 *），直接放行。
        if (corsAllowList() == null) return true;
        /*
         * 配了白名单时才逐条判。判据与 CORS 下发共用同一个函数 ——
         * 两份手抄白名单必然漂移（2026-11-02：写门禁连 192.168 都没放行，
         * 局域网/隧道部署时首页第一个 POST 就 403，整页空白）。
         *
         * 注意 CORS 只防"浏览器里的第三方页面"；能直连端口的人本来就能 curl，
         * 真正的访问控制是网络边界与本函数之外的 TV_AUTH_TOKEN。
         */
        return corsAllowedOrigin(o) != null;
    }

    private static boolean authTokenMatches(HttpExchange ex) throws IOException {
        String expect = authTokenExpected();
        if (expect.isEmpty()) return true;
        String got = ex.getRequestHeaders().getFirst("X-TV-Token");
        if (got == null || got.isEmpty()) {
            Map<String, String> q = query(ex);
            got = q.getOrDefault("token", "");
        }
        // 定长比较，避免用长度差做侧信道（本地威胁模型下意义有限，但不费事）
        if (got.length() != expect.length()) return false;
        int diff = 0;
        for (int i = 0; i < expect.length(); i++) diff |= expect.charAt(i) ^ got.charAt(i);
        return diff == 0;
    }

    // ---------------------------------------------------------------- routing

    /** 投屏局域网旁路（白名单 + ct 令牌），首次要 base 时才启动。 */
    private static volatile HttpServer castLanServer;
    private static volatile int castLanPort;

    private static synchronized void startCastLan() throws IOException {
        if (castLanServer != null) return;
        HttpServer s = HttpServer.create(new InetSocketAddress("0.0.0.0", 0), 16);
        s.start(new HttpServer.Handler() {
            @Override
            public void handle(HttpExchange exchange) throws IOException {
                ApiServer.handleLan(exchange);
            }
        }, 8);
        castLanServer = s;
        castLanPort = s.getPort();
        core.CastLan.setPort(castLanPort);
        System.out.println("[cast] lan listener on 0.0.0.0:" + castLanPort);
    }

    /**
     * 局域网投屏监听的入口。
     *
     * <p>先做路径白名单与 {@code ct} 令牌，再复用同一套 {@link #handle}
     * （Range / EXT-X-KEY 改写 / CORS 都在里面）。
     * 主监听仍可保持 127.0.0.1，不必为了投屏把整个 API 暴露到局域网。
     */
    public static void handleLan(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        if ("/api/cast/health".equals(path)) {
            sendJson(ex, 200, "{\"ok\":true}");
            return;
        }
        if (!core.CastLan.allowed(path)) {
            sendJson(ex, 404, "{\"code\":-1,\"msg\":\"not found\"}");
            return;
        }
        String ct = query(ex).get("ct");
        if (!core.CastLan.tokenOk(ct)) {
            sendJson(ex, 403, "{\"code\":-1,\"msg\":\"bad cast token\"}");
            return;
        }
        handle(ex);
    }

    /**
     * 请求入口：包一层请求级链路（rid/状态码/耗时）。
     *
     * <p>为什么用包装而不是在每个 return 前记录：{@code handleInner} 里有几十处
     * 提前 return，漏一处就丢一条现场；wrapper 的 finally 天然覆盖全部路径。
     *
     * <p>status 由 {@code sendText/sendBytes/sendError} 回填（{@code HttpExchange}
     * 没有 getResponseCode，只能在写响应的地方记）。正常路径默认 200。
     */
    private static void handle(HttpExchange ex) throws IOException {
        long traceT0 = System.currentTimeMillis();
        String tracePath = ex.getRequestURI().getPath();
        String traceMethod = ex.getRequestMethod();
        String traceId = "";
        String traceScene = "";
        String traceGoal = "";
        try {
            traceId = ex.getRequestHeaders().getFirst(core.Trace.HEADER);
            traceScene = ex.getRequestHeaders().getFirst("X-TV-Scene");
            traceGoal = ex.getRequestHeaders().getFirst("X-TV-Goal");
        } catch (Throwable ignored) {
        }
        core.Trace.begin(traceId, traceScene, traceGoal, tracePath);
        try {
            handleInner(ex);
        } finally {
            core.Trace.finish(traceT0, traceMethod, tracePath);
        }
    }

    private static void handleInner(HttpExchange ex) throws IOException {
        Headers h = ex.getResponseHeaders();
        // CORS 收紧（docs/25 S3）。默认白名单只放三类来源：
        //   1) 同源/无 Origin（curl、TV、同源页面）——不需要 CORS 头；
        //   2) 本机开发：localhost / 127.0.0.1 任意端口（vite dev 用）；
        //   3) 桌面壳：tauri:// 与 tauri.localhost。
        // 其余来源一律**不下发** Allow-Origin，浏览器自然拦掉——恶意网页
        // 没法再借用户浏览器读写 localhost 后端。局域网 Web 部署如果要跨端口
        // 访问，在 policy.json 的 corsOrigins 里显式加，或 corsAllowAny=true。
        String origin = ex.getRequestHeaders().getFirst("Origin");
        String allowOrigin = corsAllowedOrigin(origin);
        if (allowOrigin != null) {
            h.add("Access-Control-Allow-Origin", allowOrigin);
            if (!"*".equals(allowOrigin)) h.add("Vary", "Origin");
        }
        // DELETE 必须在这里列出来：浏览器对 DELETE 一定先发预检，不在列表里
        // 收藏删除会被 CORS 挡在预检阶段（请求根本到不了后端）。
        h.add("Access-Control-Allow-Methods", "GET,POST,DELETE,OPTIONS");
        h.add("Access-Control-Allow-Headers", "Content-Type,Range,X-TV-Token,X-TV-Trace,X-TV-Scene,X-TV-Goal");
        h.add("Access-Control-Expose-Headers",
                "Content-Length,Content-Range,Accept-Ranges,"
                        + "X-Danmaku-Source,X-Danmaku-Count,X-Danmaku-Total,X-Danmaku-Empty,"
                        + "X-Danmaku-Params");

        String method = ex.getRequestMethod();
        String path = ex.getRequestURI().getPath();
        // 看门狗自探活：写在 [req] 之前，否则每 15 秒刷一行日志淹掉真问题
        if ("/api/_hb".equals(path)) {
            byte[] hb = "ok".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, hb.length);
            ex.getResponseBody().write(hb);
            ex.close();
            return;
        }
        /*
         * 客户端日志上送（iOS 真机排障，2026-11-24）。
         *
         * <p>为什么需要：WKWebView 里的 JS 异常（比如懒加载 chunk 失败导致
         * 「点底栏没反应」）只进 Safari 控制台，端上根本拿不到；真机只能靠
         * PC 远程读 /api/logs。页面把错误 POST 到这里，日志页就能看到 [web] 行。
         *
         * <p>不写 stdout、不进访问日志；正文截断 600 字，坏 JSON 直接忽略。
         * 服务端限流 120 条/分钟（按 IP）：前端自己也限 20 条/分钟，但那只是
         * 客户端自律——没限流时任何人都能拿它把 2000 条缓冲刷满。
         */
        if ("/api/_clientlog".equals(path)) {
            if (rateLimited(clientIp(ex), "clientlog", 120, 60_000L)) {
                sendJson(ex, 429, "{\"code\":-1,\"msg\":\"too many client logs\"}");
                return;
            }
            try {
                String body = read(ex.getRequestBody());
                JSONObject in = new JSONObject(body == null || body.trim().isEmpty() ? "{}" : body);
                String level = in.optString("level", "info");
                String tag = in.optString("tag", "web");
                String text = in.optString("text", "");
                if (text.length() > 600) text = text.substring(0, 600);
                if (!text.isEmpty()) {
                    if ("error".equals(level)) core.LogBuffer.error(tag, text);
                    else if ("warn".equals(level)) core.LogBuffer.warn(tag, text);
                    else core.LogBuffer.info(tag, text);
                }
            } catch (Throwable ignored) {
                // 客户端日志永远不能影响主流程
            }
            byte[] ok = "ok".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, ok.length);
            ex.getResponseBody().write(ok);
            ex.close();
            return;
        }
        /*
         * 链路 / 指标 / 诊断包：必须排在站点分派之前。
         * 不在这里写死的话 `/api/trace` 会被 `/api/{site}/{action}` 当成
         * 站点名去加载类，回 404 或"该源在当前构建不可用"（AGENTS §4.3）。
         */
        if (path.equals("/api/trace") || path.equals("/api/trace/ingest")
                || path.equals("/api/metrics") || path.equals("/api/diagnostics/bundle")
                || path.equals("/api/diagnostics/client")) {
            routes.TraceRoutes.handle(ex);
            return;
        }
        if (!core.Trace.currentTraceId().isEmpty()) {
            h.add("X-TV-Trace", core.Trace.currentTraceId());
        }
        // 访问日志：TV/PC 排查"配了地址但没反应"时，先看这里有没有请求进来。
        // 只打路径不打 query（弹幕/代理的 query 里有长 URL，会淹没日志）。
        // ★ 2026-11-27：stdout 与环形缓冲用同一条判据——分片/健康检查/进度同步
        //   这些高频请求不再打。原来每个分片都打一行，而 stdout 重定向到文件时
        //   没有轮转，长片看几天就能把盘吃满。
        boolean noisy = routes.LogRoutes.isNoisyPath(path);
        if (!noisy) {
            System.out.println("[req] " + method + " " + path);
            core.LogBuffer.info("req", method + " " + core.LogBuffer.scrub(path));
        }
        if ("OPTIONS".equalsIgnoreCase(method)) {
            ex.sendResponseHeaders(204, -1);
            ex.close();
            return;
        }
        // 代理与解析端点的 query 完全由调用方给，等于半个开放正向代理；
        // 被刷时先耗尽的是源站配额和我们的线程池，所以在路由前就挡住。
        // 源探测自检是进程内回环请求（带不可猜测的内部令牌），不能占外部限流额度。
        boolean internalCall = INTERNAL_TOKEN.equals(ex.getRequestHeaders().getFirst("X-TV-Internal"));
        if (!internalCall && (path.equals("/api/parse") || path.startsWith("/api/proxy/"))) {
            boolean isParse = path.equals("/api/parse");
            int limit = rateLimitFor(isParse ? "parse" : "proxy");
            if (limit > 0 && rateLimited(clientIp(ex), isParse ? "parse" : "proxy", limit, rateWindowMs())) {
                sendJson(ex, 429, "{\"code\":-1,\"msg\":\"too many requests\"}");
                return;
            }
        }

        // 写操作鉴权（docs/25 S2）。默认 authToken 为空 = 关闭，保持既有部署
        // 可用；在 policy.json 里设 authToken 之后，所有写端点都要求
        // X-TV-Token（或 ?token=）。GET 一律不拦——进度读取在每次播放都会
        // 发生，给它加 key 只会让人把 token 写进 URL 日志里。
        if (writeRequiresAuth(method, path) && !authTokenMatches(ex)) {
            sendJson(ex, 401, "{\"code\":-1,\"msg\":\"unauthorized: X-TV-Token required\"}");
            return;
        }

        /*
         * 跨源写请求一律拒绝（2026-10-30 安全审计 H2）。
         *
         * 上面那条令牌检查在**没配 token 时直接放行**，所以默认部署（token 为空）
         * 对 CSRF 完全无防护：恶意页面可以盲写 policy/片库/收藏，
         * 还能借本机回环身份触发 `/api/cache/export-to` 在任意目录写文件。
         *
         * 这条对所有写方法生效，与 token 是否配置无关 —— 它挡的是
         * "浏览器里的第三方页面"，不是"没带令牌的合法客户端"。
         */
        String httpMethod = method == null ? "" : method.toUpperCase();
        boolean isWrite = !(httpMethod.equals("GET") || httpMethod.equals("HEAD")
                || httpMethod.equals("OPTIONS"));
        if (isWrite && !originAllowed(ex)) {
            sendJson(ex, 403, "{\"code\":-1,\"msg\":\"cross-origin write blocked\"}");
            return;
        }

        final long reqT0 = System.currentTimeMillis();
        try {
            if ("/api/health".equals(path)) {
                sendJson(ex, 200, healthJson());
                return;
            }
            /*
             * 运行时状态（设置页「运行时」分区）：地址 / 是否活着 / 支不支持 .py。
             * 与 /api/health 分开 —— health 必须毫秒级，这里会做一次最长 800ms 的探测。
             * 必须显式注册：否则会被下面的站点分派当成 site="runtime"。
             */
            if ("/api/runtime/status".equals(path)) {
                /*
                 * `?probe=1`：跳过 15 秒探活缓存，强制重探（不动熔断计数）。
                 *
                 * 为什么需要（2026-11-27 真机）：iOS 切后台时 node 的监听会被
                 * 系统回收，缓存里很可能留着挂起期间测出来的 false —— 切回端内
                 * 后端后设置页一直显示「Node 不可用」，点「重新检测」拿到的还是
                 * 同一个假值。设置页是低频入口，多探一次不值得省。
                 */
                String q = ex.getRequestURI().getRawQuery();
                if (q != null && q.contains("probe=1")) rtProbeAt.set(0L);
                sendJson(ex, 200, runtimeStatusJson());
                return;
            }
            // 健康度：主动探活 + 手动降权 + 明细。
            // 三条都必须显式注册：否则 /api/health/probe 会被下面的站点分派
            // 当成 site="health"、action="probe" 去加载一个不存在的 spider，
            // 报出 "cannot load spider health" 这种把人带偏的错误。
            if ("/api/health/probe".equals(path)) {
                String body = read(ex.getRequestBody());
                sendJson(ex, 200, probeSites(body));
                return;
            }
            if ("/api/health/degrade".equals(path)) {
                handleHealthDegrade(ex);
                return;
            }
            if ("/api/health/state".equals(path)) {
                sendJson(ex, 200, healthStateJson());
                return;
            }
            /*
             * 重置源健康（清掉跳过/降档/降级标记）。
             *
             * ★ 必须放在 `/api/health/` 前缀兜底之前 —— 否则会被那条
             *   404 分支吃掉（路由顺序敏感，见 AGENTS §4.3）。
             *
             * 为什么需要它：失效剔除和超时拉黑的 TTL 是 10 分钟，
             * 期间用户即使修好了源站也看不到效果。有个"立即重来"的入口，
             * 排查时不用重启后端。
             */
            if ("/api/health/reset".equals(path)) {
                routes.HealthRoutes.resetAll();
                sendJson(ex, 200, "{\"ok\":true}");
                return;
            }
            /*
             * 源探测（完整链路：探活→tab→列表→剧集→逐集播放）。
             * 必须显式注册，否则会被下面的站点分派当成 site="source-probe"。
             */
            if (path.equals("/api/source-probe") || path.startsWith("/api/source-probe/")) {
                routes.SourceProbeRoutes.handle(ex);
                return;
            }
            /*
             * 出站体检（2026-12-03 飞牛论坛反馈）。
             *
             * 用户那边的"源返回空/直播黑屏"最终查明是 fnOS 防火墙拦了**出站**
             * 端口：放行几个端口后同一批源立刻可用。应用要能把这件事提前指出来，
             * 而不是让用户对着"返回空数据"猜。
             *
             * GET  /api/egress          → 运行时失败画像（host:port + 分类）
             * POST /api/egress/audit    → 从当前配置提取目标端口并 TCP 探活
             *
             * 必须显式注册：否则会被下面的站点分派当成 site="egress"。
             */
            if ("/api/egress".equals(path)) {
                sendJson(ex, 200, egressReportJson());
                return;
            }
            if ("/api/egress/audit".equals(path)) {
                if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                    sendJson(ex, 405, "{\"code\":-1,\"msg\":\"use POST\"}");
                    return;
                }
                String body = read(ex.getRequestBody());
                sendJson(ex, 200, egressAuditJson(body));
                return;
            }
            /*
             * 深度扫描：逐站触发 home（可选 detail），同时观测本进程真实出站连接。
             *
             * 与 /api/egress/audit 的区别：audit 只探"配置里写了什么"，秒级；
             * scan 真跑站点，慢（每站最多 8s），但能覆盖 ext/池子/jar 里
             * 配置层看不到的地址。必须由用户手动触发，不放进导入流程。
             */
            if ("/api/egress/scan".equals(path)) {
                if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                    sendJson(ex, 405, "{\"code\":-1,\"msg\":\"use POST\"}");
                    return;
                }
                sendJson(ex, 200, egressScanJson(read(ex.getRequestBody())));
                return;
            }
            if ("/api/egress/observe".equals(path)) {
                if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                    sendJson(ex, 405, "{\"code\":-1,\"msg\":\"use POST\"}");
                    return;
                }
                long ms = 3000L;
                try {
                    JSONObject in = new JSONObject(read(ex.getRequestBody()));
                    ms = in.optLong("durationMs", 3000L);
                } catch (Throwable ignored) {
                }
                sendJson(ex, 200, core.EgressObserver.observe(ms).toString());
                return;
            }
            /*
             * 源生命周期：刷新实例 / 检查上游配置。
             *
             * 这两件事解决的是另一类问题：ext 指向的域名池会轮换、上游源包会更新，
             * 但 Spider 实例按站点缓存且 init 只跑一次（见 instance()），
             * 不重启就永远用旧 base。刷新接口只清缓存，不动配置文件。
             */
            if ("/api/source/refresh".equals(path)) {
                if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                    sendJson(ex, 405, "{\"code\":-1,\"msg\":\"use POST\"}");
                    return;
                }
                sendJson(ex, 200, sourceRefreshJson());
                return;
            }
            if ("/api/source/check-update".equals(path)) {
                sendJson(ex, 200, sourceCheckUpdateJson());
                return;
            }
            // 搜索结果缓存：GET 看统计，DELETE 清空（处理逻辑在 routes.SearchRoutes）。
            if ("/api/search/cache".equals(path)) {
                routes.SearchRoutes.handleCache(ex);
                return;
            }
            if (path.startsWith("/api/health/")) {
                sendJson(ex, 404, "{\"code\":-1,\"msg\":\"unknown health endpoint\"}");
                return;
            }
            /*
             * 隐私源（2026-12-14）：默认隐藏，输密码解锁后才列入站点表 / 可访问。
             *
             * 必须排在 /api/sites 与站点分派之前：否则 /api/privacy/status 会被
             * 当成 site="privacy"、action="status" 去加载 spider，报「站点不存在」。
             */
            if (path.startsWith("/api/privacy/")) {
                handlePrivacy(ex);
                return;
            }
            if ("/api/sites".equals(path)) {
                /*
                 * includePending=1：把「配置里有、但本构建加载不了」的站点也列出来
                 * （带 unsupported 原因）。默认不带 —— TV 端按这份表导入本地执行层，
                 * 塞进不可实现的站只会在那边变成幽灵项（issue #9 的约定）。
                 */
                boolean includePending = "1".equals(query(ex).get("includePending"));
                sendJson(ex, 200, sitesJson(includePending));
                return;
            }
            if ("/api/sites/pending".equals(path)) {
                sendJson(ex, 200, pendingSitesJson().toString());
                return;
            }
            if ("/api/config".equals(path)) {
                sendJson(ex, 200, configJson());
                return;
            }
            // 显式注册必须排在前面的逐条 equals 表里：否则 /api/config/import 会落到
            // 下面的站点分派，被当成 site="config"、action="import" 去调一个不存在的类。
            if ("/api/config/import".equals(path)) {
                routes.ConfigRoutes.handleConfigImport(ex);
                return;
            }
            /*
             * 网盘 Cookie（2026-12-14）：Guard 系 spider 从
             * SharedPreferences("NewWexFnw_preferences") 读
             * Wex_quark_cookie / Wex_ucpan_cookie 等，JVM 宿主原本没有写入入口。
             * GET 只回「哪些网盘已配置」（不发明文）；POST 写一份 data 文件并
             * 反射灌进 android.content.Context 的种子表。
             */
            if ("/api/config/netdisk-cookie".equals(path)) {
                handleNetdiskCookie(ex);
                return;
            }
            /*
             * 多仓探测：给一个索引地址，列出里面每个仓**能不能用**。
             *
             * 为什么要单独一个端点而不是让前端逐个 import：导入是有副作用的
             * （会覆盖本地配置），用户还没决定用哪个仓之前不能碰现有配置。
             * 这里只发 GET、只读，返回每个仓的可达性与站点构成，
             * 前端据此让用户挑一个，再调 /api/config/import 带 url 导入。
             *
             * 与 import 一样必须写在逐条 equals 表里：否则会落到
             * /api/{site}/{action} 被当成 site="config" 去加载类。
             */
            if ("/api/config/depot".equals(path)) {
                routes.ConfigRoutes.handleConfigDepot(ex);
                return;
            }
            /*
             * 后端主机自己看到的局域网网段（2026-12-07 用户报障）。
             *
             * <p>PC 的「扫描局域网」只靠页面推断网段：Tauri 的页面 origin 是
             * `tauri.localhost`，localStorage 里通常是回环地址，于是永远只能兜底
             * 扫 192.168.1 / 192.168.0。家里是 192.168.31.x / 10.x 的用户扫描
             * 永远为零结果，只能靠手填地址。
             *
             * <p>后端跑在哪一侧，它的网卡就是那一侧的真实网段：PC 插件模式是 PC
             * 自己，外部后端模式是那台 NAS/盒子 —— 两种都是"要找的设备所在的网"。
             * 这里只报私有网段、且前缀 ≥24（VPN 的 /16 会被跳过），只读。
             */
            if ("/api/net/lan".equals(path)) {
                sendJson(ex, 200, lanSubnetsJson().toString());
                return;
            }

            /*
             * 服务端代扫局域网（2026-12-07 用户报"偶尔漏扫"）。
             *
             * <p>浏览器里 80 并发 fetch 会把 WebView 的网络栈打满：同一次扫描
             * 4 个后端随机只出 1~3 个（实测 6 次：1/2/3 个不等），过几十秒才恢复。
             * 后端用 **socket connect** 扫（每目标 600ms、64 并发），没有 CORS /
             * 连接池限制，508 个目标几秒内稳定出全。命中后由后端补一次
             * /api/health 拿版本与站点数，前端只管展示。
             *
             * <p>谁扫谁的网：后端跑在哪一侧，扫的就是那一侧的局域网 ——
             * PC 插件模式扫 PC 所在网，外部后端模式扫 NAS 所在网，都正确。
             * 老后端没有这个端点 → 前端 404 后退回浏览器扫描。
             */
            if ("/api/net/scan".equals(path)) {
                sendJson(ex, 200, netScanJson().toString());
                return;
            }
            /*
             * 导入历史（最近成功导入过的配置地址）。
             *
             * <p>为什么落盘：输入框里只有"最后粘贴的那一条"，多仓切仓/换源之后
             * 想回到上一条地址就得重新找。历史文件重启后仍在，前端用一个
             * 历史按钮回填，不必再翻聊天记录。
             */
            if ("/api/config/history".equals(path)) {
                routes.ConfigRoutes.handleHistory(ex);
                return;
            }
            /*
             * 配置备份：查 / 恢复。与 /api/config/import 同一族。
             *
             * DELETE = 丢弃备份（用户确认新配置没问题了）；
             * POST   = 用备份覆盖回来（撤销上一次导入）。
             */
            if ("/api/config/backup".equals(path)) {
                routes.ConfigRoutes.handleBackup(ex);
                return;
            }
            /*
             * 从当前配置里移除一个站点（issue #22）。
             *
             * 只删 config.sites.json 里真实存在的 key；内置站不在配置里，删不到。
             * 先备份（与导入同一层 .bak），删完重建站点表。
             */
            if ("/api/config/site/remove".equals(path)) {
                routes.ConfigRoutes.handleSiteRemove(ex);
                return;
            }
            if ("/api/config/packs".equals(path)) {
                routes.ConfigRoutes.handlePacks(ex);
                return;
            }
            if ("/api/config/packs/remove".equals(path)) {
                routes.ConfigRoutes.handlePacksRemove(ex);
                return;
            }
            if ("/api/config/export".equals(path)) {
                routes.ConfigRoutes.handleExport(ex);
                return;
            }
            // CatVod 出口：Fongmi / motao123-webtv / TVBox 直接把这个地址填进"配置地址"。
            // 与 /api/config 并存——那份是给自家前端的能力协商，形状不同不要合并。
            if ("/config.json".equals(path)) {
                routes.ConfigRoutes.handleCatVod(ex);
                return;
            }
            if ("/spider-latest.jar".equals(path)) {
                routes.ConfigRoutes.handleSpiderJar(ex);
                return;
            }
            if ("/api/policy".equals(path)) {
                handlePolicy(ex);
                return;
            }
            if ("/api/dns/resolve".equals(path)) {
                handleDnsResolve(ex);
                return;
            }
            if ("/api/search".equals(path)) {
                routes.SearchRoutes.handleSearch(ex);
                return;
            }
            // 停止搜索（用户点「停止搜索」）。
            if ("/api/search/cancel".equals(path)) {
                routes.SearchRoutes.handleCancel(ex);
                return;
            }
            // 轮询搜索进度 / 取部分结果。路径必须在 /api/{site}/{action} 兜底之前。
            if (path.startsWith("/api/search/task/")) {
                routes.SearchRoutes.handleTask(ex);
                return;
            }
            // 解析器端点。type 1 是"调外部 jx 接口拿 JSON"，type 4 是"并行跑所有
            // type 1 取最先成功的"——两者都不需要浏览器，所以能在这里同步完成。
            // type 0（WebView 嗅探）/ 2 / 3 需要浏览器或站点类实现，明确报不支持。
            if ("/api/parse".equals(path)) {
                handleParse(ex);
                return;
            }
            /*
             * 直播源（config.lives 表）的增删查。
             *
             * 为什么不搭 /api/config/import 的车：直播源的生命周期和点播站点
             * 完全不同（m3u 每天变，站点几个月不动），依赖也不同（不需要 jar
             * 里有对应类、不需要 rebuildSites，只要能把列表解析成频道）。
             * 混在整份配置导入里，用户想加一条源就得先找到一份带 lives 的
             * 完整配置，代价是整张站点表被换掉。
             *
             * 顺序放 /api/live 前面只是习惯；两者路径不同，不会互相吞掉。
             */
            if ("/api/lives".equals(path)) {
                handleLives(ex);
                return;
            }
            // 播客 RSS 抓取（2026-12-19）：必须在 /api/{site}/{action} 分派之前。
            if ("/api/podcast/feed".equals(path)) {
                routes.PodcastRoutes.handleFeed(ex);
                return;
            }
            // 直播聚合：并发问所有站点要 liveContent，外加 config.lives 里的直连播放列表
            if ("/api/live".equals(path)) {
                String body = read(ex.getRequestBody());
                sendJson(ex, 200, liveAll(body));
                return;
            }
            // 解析一条 IPTV 播放列表（m3u / txt）。生态里直播绝大多数是这种分发方式，
            // 而不是 spider 的 liveContent（实测我们 jar 里 72 个类**零个**实现它）。
        /*
         * 豆瓣演职员 + 评分（2026-11-30）：详情页演员头卡用。
         *
         * 为什么放宿主：CatVod 契约的 vod_actor 只有名字串、没有头像；
         * 豆瓣上游 /movie/{id} 才有 actors[].avatar。宿主代理一次，
         * 只影响豆瓣源，其他源（CMS/jar）完全不受影响。
         * 必须排在站点分派之前，否则会被当成 site=douban 调类。
         */
        if ("/api/douban/credits".equals(path)) {
            handleDoubanCredits(ex);
            return;
        }
            if ("/api/live/playlist".equals(path)) {
                String body = read(ex.getRequestBody());
                sendJson(ex, 200, livePlaylist(body));
                return;
            }
            /*
             * 客户端直播实测观测（探活覆盖层）：前端在点开列表、起播成功/失败时
             * 各记一条攒批 POST 过来，这里只做追加落盘。必须排在站点分派之前，
             * 否则会被当成 site=live 调类（§4.3 路由顺序纪律）。
             */
            if ("/api/live/observe".equals(path)) {
                String body = read(ex.getRequestBody());
                sendJson(ex, 200, liveObserveIngest(body));
                return;
            }
            if ("/api/proxy/danmaku/search".equals(path)) {
                { long dmT0 = System.currentTimeMillis();
                try { routes.DanmakuRoutes.handleDanmakuSearch(ex); } finally {
                    int st = core.Trace.status();
                    core.Trace.count("danmaku.search", st < 400,
                            System.currentTimeMillis() - dmT0, st >= 400 ? "HTTP_" + st : null);
                } }
                return;
            }
            if ("/api/proxy/danmaku/list".equals(path)) {
                { long dmT0 = System.currentTimeMillis();
                try { routes.DanmakuRoutes.handleDanmakuList(ex); } finally {
                    int st = core.Trace.status();
                    core.Trace.count("danmaku.fetch", st < 400,
                            System.currentTimeMillis() - dmT0, st >= 400 ? "HTTP_" + st : null);
                } }
                return;
            }
            if ("/api/proxy/danmaku/xml".equals(path)) {
                routes.DanmakuRoutes.handleDanmakuXml(ex);
                return;
            }
            /*
             * 弹幕预取（2026-11-02）：片尾前把下一集的弹幕先抓好，切集时 0ms。
             *
             * 必须排在 `/api/proxy/danmaku` 的精确匹配**之后**（它俩并列不是前缀关系，
             * 顺序无所谓），但要排在所有 startsWith 兜底之前 —— 否则会被
             * 站点分派当成 site=proxy 去调类（见 §4.3 的路由顺序纪律）。
             */
            if ("/api/proxy/danmaku/prefetch".equals(path)) {
                { long dmT0 = System.currentTimeMillis();
                try { routes.DanmakuRoutes.handleDanmakuPrefetch(ex); } finally {
                    int st = core.Trace.status();
                    core.Trace.count("danmaku.fetch", st < 400,
                            System.currentTimeMillis() - dmT0, st >= 400 ? "HTTP_" + st : null);
                } }
                return;
            }
            if ("/api/proxy/danmaku".equals(path)) {
                routes.DanmakuRoutes.handleDanmaku(ex);
                return;
            }
            if ("/api/proxy/test".equals(path)) {
                handleProxyTest(ex);
                return;
            }
            if ("/api/proxy/stream".equals(path)) {
                /*
                 * 分片代理必须开闸：一个慢分片会把 handleStream 的线程占住最长
                 * 一分钟（connect 12s + 首字节护栏 20s + 正文 read 30s）。槽满
                 * 时先等 500ms 吸收瞬时突发（hls 超时重试是 0 延迟的，一次慢片
                 * 会瞬间叠好几个请求），仍拿不到才回 503 让播放器退避。
                 */
                boolean slotOk;
                try {
                    slotOk = STREAM_SLOTS.tryAcquire(500, java.util.concurrent.TimeUnit.MILLISECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    slotOk = false;
                }
                if (!slotOk) {
                    /*
                     * 2026-11-24：这里以前静默回 503，用户只看到"进不去播放页"、
                     * 后台日志一片干净。现在记一条（节流 10 秒）并给 Retry-After，
                     * 让播放器/前端知道该退避重试而不是报错。
                     */
                    long now = System.currentTimeMillis();
                    if (now - STREAM_BUSY_LOGGED_AT > 10_000) {
                        STREAM_BUSY_LOGGED_AT = now;
                        core.LogBuffer.warn("stream", "分片代理繁忙（槽已满），回 503 让播放器退避");
                    }
                    ex.getResponseHeaders().set("Retry-After", "1");
                    sendText(ex, 503,
                            "{\"code\":-1,\"busy\":true,\"msg\":\"分片代理繁忙，请重试\"}",
                            "application/json; charset=utf-8");
                    return;
                }
                long streamT0 = System.currentTimeMillis();
                try {
                    handleStream(ex);
                } finally {
                    STREAM_SLOTS.release();
                    int st = core.Trace.status();
                    core.Trace.count("stream.proxy", st < 400,
                            System.currentTimeMillis() - streamT0,
                            st >= 400 ? "HTTP_" + st : null);
                }
                return;
            }
            if ("/api/proxy/prefetch".equals(path)) {
                handleFragPrefetch(ex);
                return;
            }
            if ("/api/proxy/image".equals(path)) {
                long imageT0 = System.currentTimeMillis();
                try {
                    routes.ImageRoutes.handleImage(ex);
                } finally {
                    int st = core.Trace.status();
                    core.Trace.count("poster.fetch", st < 400,
                            System.currentTimeMillis() - imageT0,
                            st >= 400 ? "HTTP_" + st : null);
                }
                return;
            }
            if ("/api/webdav".equals(path)) {
                routes.LibraryRoutes.handleWebdav(ex);
                return;
            }
            // 本地 / NAS 片库。独立于 /api/proxy/*：那条通道接受任意 URL，
            // 片库只访问配置里声明过的那个根，路径由服务端拼接（见 core.Library）。
            if ("/api/library".equals(path)) {
                routes.LibraryRoutes.handleLibrary(ex);
                return;
            }
            if ("/api/library/stream".equals(path)) {
                routes.LibraryRoutes.handleLibraryStream(ex);
                return;
            }
            if (path.startsWith("/api/library/")) {
                sendJson(ex, 404, "{\"code\":-1,\"msg\":\"unknown library endpoint\"}");
                return;
            }
            // 离线缓存：断网可看的关键一环（分片落盘 + 本地清单）
            //
            // 三个子路径必须排在下面的 /api/cache/ 兜底**之前**：兜底的
            // handleCacheFile 把剩余段当成 "{id}/{file}"，`/api/cache/batch`
            // 会被它解析成 id="batch" 且没有文件名，回 404——
            // 前端会看到"批量下载接口不存在"这种假故障。
            if ("/api/cache/batch".equals(path)) {
                routes.CacheRoutes.handleCacheBatch(ex);
                return;
            }
            if ("/api/cache/status".equals(path)) {
                routes.CacheRoutes.handleCacheStatus(ex);
                return;
            }
            if ("/api/cache/tasks".equals(path)) {
                routes.CacheRoutes.handleCacheTasks(ex);
                return;
            }
            if ("/api/cache/resume".equals(path)) {
                routes.CacheRoutes.handleCacheResume(ex);
                return;
            }
            // 导出到本机/U盘：把一集缓存回流成单个文件。
            // 必须排在 "/api/cache/" 前缀分支之前，否则会被 handleCacheFile
            // 当成「id=export、文件名缺失」回 404（与 batch 同一个坑）。
            if ("/api/cache/export".equals(path)) {
                routes.CacheRoutes.handleCacheExport(ex);
                return;
            }
            // PC 端本机直存：后端与客户端同机，直接把合并后的文件写到目标路径，
            // 不走「下载一遍再保存」的弯路（也避免浏览器/WebView 落盘能力差异）。
            if ("/api/cache/export-to".equals(path)) {
                routes.CacheRoutes.handleCacheExportTo(ex);
                return;
            }
            if ("/api/cache/merge".equals(path)) {
                routes.CacheRoutes.handleCacheMerge(ex);
                return;
            }
            if ("/api/cache/reveal".equals(path)) {
                routes.CacheRoutes.handleCacheReveal(ex);
                return;
            }
            if ("/api/cache".equals(path)) {
                routes.CacheRoutes.handleCache(ex);
                return;
            }
            /*
             * 缓存任务控制 / 按剧聚合 / 本地海报。
             *
             * ★ 三条都必须排在 `/api/cache/` 前缀兜底**之前** —— 否则会被
             *   handleCacheFile 当成"取某个 id 的文件"（AGENTS §4.3）。
             */
            if ("/api/cache/control".equals(path)) {
                routes.CacheRoutes.handleCacheControl(ex);
                return;
            }
            if ("/api/cache/grouped".equals(path)) {
                sendJson(ex, 200, new JSONObject()
                        .put("ok", true)
                        .put("items", core.VideoCache.grouped())
                        .put("totalBytes", core.VideoCache.totalBytes())
                        .toString());
                return;
            }
            if ("/api/cache/poster".equals(path)) {
                routes.CacheRoutes.handleCachePoster(ex);
                return;
            }
            if (path.startsWith("/api/cache/")) {
                routes.CacheRoutes.handleCacheFile(ex);
                return;
            }
            // 运行日志：网页「日志」页签读这里。
            // 必须写在显式路由表里——落到 /api/{site}/{action} 兜底会被
            // 当成站点名 logs 去加载类，报 ClassNotFoundException（信息误导人）。
            if ("/api/logs".equals(path)) {
                routes.LogRoutes.handle(ex);
                return;
            }
            // 模型转发（可选）：纯 Web 没有壳可代发请求，而厂商不返回 CORS 头，
            // 浏览器直连必被挡。这里只转发不编排，默认关闭（policy.llmRelay.enabled）。
            // ★ 必须在站点分派之前显式注册：落到 /api/{site}/{action} 会被当成
            //   site="llm" 去加载类，报 ClassNotFoundException。
            if ("/api/llm/relay".equals(path)) {
                routes.LlmRelay.handle(ex, loadPolicy());
                return;
            }
            // 刮削：按片名补海报/年份/豆瓣 id
            if ("/api/scrape".equals(path)) {
                handleScrape(ex);
                return;
            }
            // 海报磁盘缓存：统计 / 清空（设置页"数据与维护"用）
            if ("/api/posters".equals(path)) {
                if ("DELETE".equalsIgnoreCase(ex.getRequestMethod())) {
                    sendJson(ex, 200, new JSONObject()
                            .put("ok", core.PosterStore.clear()).toString());
                } else {
                    sendJson(ex, 200, core.PosterStore.stats().toString());
                }
                return;
            }
            // 投屏旁路基地址：第一次调用时启动局域网监听（白名单 + ct 令牌）
            if ("/api/cast/base".equals(path)) {
                try {
                    startCastLan();
                    // peer=接收端地址：多网卡时优先选与它同 /24 的网卡
                    String peer = trimToEmpty(query(ex).get("peer"));
                    sendJson(ex, 200, core.CastLan.info(peer).toString());
                } catch (Exception e) {
                    sendJson(ex, 500, "{\"ok\":false,\"msg\":\"投屏局域网监听启动失败\"}");
                }
                return;
            }
            // 投屏接收端（B 类）：开关 / 状态 / 会话 / 遥控 / 进度
            if ("/api/cast/receiver".equals(path)) {
                if ("POST".equalsIgnoreCase(ex.getRequestMethod())) {
                    String body = read(ex.getRequestBody());
                    JSONObject in = body == null || body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
                    if (in.has("name")) core.CastReceiver.get().setDeviceName(in.optString("name", ""));
                    if (in.has("enabled")) {
                        if (in.optBoolean("enabled", false)) core.CastReceiver.get().start();
                        else core.CastReceiver.get().stop();
                    }
                    sendJson(ex, 200, core.CastReceiver.get().info().toString());
                } else {
                    sendJson(ex, 200, core.CastReceiver.get().info().toString());
                }
                return;
            }
            if ("/api/cast/receiver/pending".equals(path)) {
                sendJson(ex, 200, core.CastReceiver.get().pending().toString());
                return;
            }
            if ("/api/cast/session".equals(path)) {
                if ("GET".equalsIgnoreCase(ex.getRequestMethod())) {
                    core.CastReceiver.get().handleStatus(ex);
                } else {
                    core.CastReceiver.get().handleSession(ex);
                }
                return;
            }
            if ("/api/cast/command".equals(path)) {
                core.CastReceiver.get().handleCommand(ex);
                return;
            }
            if ("/api/cast/progress".equals(path)) {
                core.CastReceiver.get().handleProgress(ex);
                return;
            }
            // 投屏：DLNA 发现渲染器 + AVTransport 控制
            if ("/api/cast".equals(path)) {
                handleCast(ex);
                return;
            }
            /*
             * 线路预检（#16）：候选线路先 GET Range: bytes=0-1，2 秒内判死活。
             * 死链不再让播放器白等 12–45 秒看门狗。
             *
             * 必须显式注册（/api/line/* 否则会被站点分派当成 site="line"）。
             */
            if ("/api/line/probe".equals(path)) {
                handleLineProbe(ex);
                return;
            }
            /*
             * 直播直通：rtmp/rtsp → HTTP-FLV（-c copy 转封装，不重编码）。
             * 国内直播平台（B 站/斗鱼/虎牙）的标准低延迟路径：一条长连接推到底，
             * 播放器用 mpegts.js 边收边解，延迟 1~3 秒；不像 HLS 那样分片轮询 + 定期 reload 清单。
             */
            if ("/api/live.flv".equals(path)) {
                handleLiveFlv(ex);
                return;
            }
            // 可拖动版：把在线源 -c copy 成渐进式 MP4（webkit2gtk 的 MSE 不能 seek，见 compat/mediaEngine.ts）
            if ("/api/remux".equals(path)) {
                routes.RemuxRoutes.handleStart(ex);
                return;
            }
            if ("/api/remux/status".equals(path)) {
                routes.RemuxRoutes.handleStatus(ex);
                return;
            }
            if (path.startsWith("/api/remux/")) {
                routes.RemuxRoutes.handleFile(ex);
                return;
            }
            // 按需转码：浏览器放不了的格式（MKV/HEVC）现转 HLS，不动源文件
            if ("/api/transcode".equals(path)) {
                handleTranscode(ex);
                return;
            }
            if (path.startsWith("/api/transcode/")) {
                handleTranscodeFile(ex);
                return;
            }
            // 出口 C：三端共享状态。同样必须显式注册——否则 /api/state/progress
            // 会被下面的站点分派当成 site="state"、action="progress"。
            if ("/api/state/progress".equals(path)) {
                routes.StateRoutes.handleStateProgress(ex);
                return;
            }
            if ("/api/state/favorites".equals(path)) {
                routes.StateRoutes.handleStateFavorites(ex);
                return;
            }
            if ("/api/state/prefs".equals(path)) {
                routes.StateRoutes.handleStatePrefs(ex);
                return;
            }
            // 播放器诊断事件（缓冲空洞/卡死/token 过期）：JSONL 落盘 + 聚合查询
            if ("/api/state/player-events".equals(path)) {
                routes.StateRoutes.handlePlayerEvents(ex);
                return;
            }
            // /api/state 是保留前缀：拼错的子路径必须在这里 404，否则会掉进
            // 下面的站点兜底被当成 site="state"，报出 "cannot load spider state:
            // ClassNotFoundException" 这种误导人的 500（实测）。
            if (path.startsWith("/api/state/")) {
                sendJson(ex, 404, "{\"code\":-1,\"msg\":\"unknown state endpoint\"}");
                return;
            }
            // 这不是普通代理，是 jar 内 Proxy 类探测本地宿主的握手端点：
            // Proxy 的私有静态字段 a（端口）默认 -1，首次 getPort() 时遍历 9978-9999
            // 请求 {origin}/proxy?do=ck，只有正文恰为 "ok" 才把端口记成真实值。
            // 探不到就停在 -1，Hxq/Bili 的 play 便产出 http://127.0.0.1:-1/proxy?do=xxx。
            // 路径是 /proxy 而非 /api/proxy，且必须排在下面的 /api/proxy/ 兜底之前。
            if ("/proxy".equals(path) || path.startsWith("/proxy/")) {
                routes.JarProxyRoutes.handleJarProxy(ex);
                return;
            }
            if (path.startsWith("/api/proxy/")) {
                sendJson(ex, 501, "{\"code\":-1,\"msg\":\"proxy not implemented\"}");
                return;
            }
            if (path.startsWith("/api/")) {
                /*
                 * ★ 站点分派必须切「未解码」的原始路径（2026-12-18 实测）。
                 *
                 * 踩过：配置里 419 个「苹果CMS直连」站的 key 本身就是一条 URL
                 * （`https://host/api.php/provide/vod`），前端 api/index.ts 用
                 * `encodeURIComponent(site)`（单编码）。而 `getPath()` 已经把 %2F
                 * 还原成 '/'，`path.split("/")` 于是把 key 切碎 —— seg[2] 只剩
                 * "https:"，详情/播放一律 404「站点不存在：https:（配置里没有
                 * 这个 key）」，表现为「搜得到、点进去打不开」。
                 * 切 rawPath 再逐段解码，key 原样还原。
                 */
                String rawPath = ex.getRequestURI().getRawPath();
                String[] seg = (rawPath == null || rawPath.isEmpty() ? path : rawPath).split("/");
                if (seg.length >= 4) {
                    String site = URLDecoder.decode(seg[2], "UTF-8");
                    String action = seg[3];
                    /*
                     * ★ query 参数必须并进请求体。
                     *
                     * 踩过（2026-11-23，aiwex 全站搜索/详情全空）：前端和自动化脚本都是
                     * `GET /api/xxx/search?wd=庆余年`、`?id=...`，而这里原来只读 body，
                     * query 被整段丢掉 —— spider 收到 `wd=""`、`id=""`，Guard 系直接返回空，
                     * 表现成"首页正常、搜索恒空、详情空骨架、play NPE"。
                     * body 里已有的字段优先（POST JSON 仍然可覆盖 query）。
                     */
                    String body = read(ex.getRequestBody());
                    JSONObject merged;
                    try {
                        merged = body == null || body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
                    } catch (Exception e) {
                        merged = new JSONObject();
                    }
                    for (Map.Entry<String, String> qe : query(ex).entrySet()) {
                        if (!merged.has(qe.getKey())) merged.put(qe.getKey(), qe.getValue());
                    }
                    /*
                     * 未知站点必须 404，不能 200 空体。
                     *
                     * 踩过（2026-12-13）：前端/脚本把 csp 类名（NewDouBanGuard）当站 key
                     * 请求时，call() 找不到站点返回空串 → HTTP 200 + 0 字节，前端只能报
                     * "后端返回空响应（服务可能正在重启）"，把"站点名写错"误导成"后端挂了"。
                     * 多实例 key 带 #n 后缀，判已知时先去掉。
                     */
                    String baseKey = site.contains("#") ? site.substring(0, site.indexOf('#')) : site;
                    boolean known;
                    synchronized (SITES) {
                        known = SITES.containsKey(site) || SITES.containsKey(baseKey);
                    }
                    /*
                     * 双编码兼容：脚本/书签里存量的调用方会把 key 编两层
                     * （`https%253A%252F%252F…`）。rawPath 只解一层，这里再解一层。
                     * 只在「解一层不认识、且还留着 %XX」时才试，正常 key 不受影响。
                     */
                    if (!known && site.indexOf('%') >= 0) {
                        try {
                            String again = URLDecoder.decode(site, "UTF-8");
                            if (!again.equals(site)) {
                                site = again;
                                baseKey = site.contains("#") ? site.substring(0, site.indexOf('#')) : site;
                                synchronized (SITES) {
                                    known = SITES.containsKey(site) || SITES.containsKey(baseKey);
                                }
                            }
                        } catch (IllegalArgumentException ignored) {
                            // 不是合法 %XX：保持原样，照旧 404
                        }
                    }
                    if (!known) {
                        sendJson(ex, 404, new JSONObject().put("code", -1)
                                .put("msg", "站点不存在：" + site + "（配置里没有这个 key）").toString());
                        return;
                    }
                    /*
                     * 隐私源锁定期间与"不存在"同口径：不返回 403，不暴露"这个 key 存在
                     * 只是被藏起来了"。解锁后走正常分派。
                     */
                    if (siteHidden(site) || siteHidden(baseKey)) {
                        sendJson(ex, 404, new JSONObject().put("code", -1)
                                .put("msg", "站点不存在：" + site + "（配置里没有这个 key）").toString());
                        return;
                    }
                    sendJson(ex, 200, call(site, action, merged.toString()));
                    return;
                }
            }
            sendJson(ex, 404, "{\"code\":-1,\"msg\":\"not found\"}");
        } catch (Throwable t) {
            /*
             * ★ 2026-11-27：未捕获异常必须同时进环形缓冲。
             *
             * 踩过（日志审计实测）：GET /api/AppRJ/home 回 500，stderr 里有一整套
             * 堆栈，而网页「日志」面板里只有一条 `info req GET /api/AppRJ/home` ——
             * 用户看见"服务器错误"，日志里一个字都没有，只能 ssh 看 stdout。
             * 现在：面板记 error（path + 剥壳后的原因 + 前 8 行堆栈），stdout 只留
             * 一行摘要（完整堆栈的噪音不再刷 stdout）。
             */
            Throwable root = unwrap(t);
            // 消息只取第一行：VerifyError 的 getMessage 带整段 "Exception Details:
            // Location…"（实测 620B/条），直接拼会把一条错误撑成半屏
            core.LogBuffer.error("api", path + " → " + root.getClass().getSimpleName()
                    + (root.getMessage() == null ? "" : " — " + firstLine(root.getMessage())), t);
            System.err.println("[api] " + path + " failed: " + t);
            /*
             * 回给前端的必须是**剥掉反射包装之后**的那句原因。
             *
             * 踩过（2026-11-23 加密源）：详情接口只回 "java.lang.reflect.InvocationTargetException"，
             * 而日志里才有 "瓜子业务错误 code=300" —— 用户和客服都看不出是源站拒了。
             */
            String reason = friendlySourceError(root);
            sendJson(ex, 500, "{\"code\":-1,\"msg\":" + JSONObject.quote(reason) + "}");
        } finally {
            /*
             * 慢请求留痕。
             *
             * 面板里拿不到状态码（响应已经写出去了），但"这次请求没在毫秒级返回"
             * 本身就是排查线索：实测搜索打满线程池时 /api/health 从 1ms 涨到 9.1s，
             * 用户看到的是"整个应用卡死"，而日志里什么都没有。
             */
            long cost = System.currentTimeMillis() - reqT0;
            if (!noisy && cost >= 3000) {
                core.LogBuffer.warn("req", method + " " + path + " " + cost + "ms（慢请求）");
            }
        }
    }

    // ---------------------------------------------------------------- health

    /**
     * 健康检查。
     *
     * <p>v1 只回 {@code {"ok":true}}，对探活脚本和前端能力协商都没用。
     * 这里返回真实状态，前端据此决定降级（docs/26 §4.1、§9.2）。
     *
     * <p>判定 {@code ok} 的条件：HTTP 服务活着 且 spider jar 已加载 且 站点表非空。
     * 单个源站失效不影响 {@code ok}——那是健康状态机的事（阶段 4）。
     */
    private static String healthJson() {
        JSONObject o = new JSONObject();
        try {
            boolean spiderJar = spiderJarPresent();
            /*
             * 判“站点表非空”要算**含隐私源**的总数：用户把所有源都设成隐私源时，
             * siteCount() 会归零，但后端明明还能跑（解锁后就有）。用它判 ok
             * 会让首页直接报“后端未初始化”。
             */
            boolean configLoaded = implementedSiteCountAll() > 0;

            JSONArray caps = new JSONArray();
            if (routes.DanmakuRoutes.danmakuApiConfigured()) caps.put("danmakuExternal");
            caps.put("danmaku");
            caps.put("search");
            caps.put("proxy");
            caps.put("webdav");
            caps.put("dns");
            caps.put("state");
            caps.put("parse");
            // 尚未实现的能力：live / multiDepot（前端据此隐藏 UI，别虚报）

            /*
             * ok 的判据不能只看 jar。
             *
             * 踩过（不内置 jar 的形态）：没有 spider.jar 但注册了原生源时，
             * 后端明明能出榜单/详情，health 却回 ok=false —— 前端据此把整个
             * 后端当成"没起来"，首页直接报错。原生源就是为了"没 jar 也能用"
             * 而存在的，所以它必须能把 ok 抬起来。
             */
            boolean hasNative = sources.NativeSources.size() > 0;
            o.put("ok", (spiderJar || hasNative) && configLoaded);
            o.put("nativeSources", sources.NativeSources.size());
            o.put("version", VERSION);
            o.put("capabilities", caps);
            o.put("proxyEnv", core.Outbound.envConfigured());
            o.put("sites", siteCount());
            /*
             * configured vs implemented（issue #9 P2）：
             * 前端原来只能从导入结果的 "100/1" 猜"配置里有几条、真正能用几条"。
             * 这两个数字放在 health 里，随时能回答"为什么只剩这一个站"。
             */
            o.put("configuredSites", configuredSiteCount());
            o.put("implementedSites", siteCount());
            o.put("ext", implementedExtCount());
            o.put("spiderJar", spiderJar);
            /*
             * 源 jar 装载失败的原因（导入配置换了 spider 地址但下载失败时，会回退
             * 保留旧 jar；站点指向新配置 → 类找不到 → 搜索/播放报"缺少依赖类"）。
             * 空串 = 正常。只读字段，不改变 ok 判定与加载行为（2026-12-02 加）。
             */
            o.put("spiderError", core.Jars.lastError());
            o.put("configLoaded", configLoaded);
            o.put("danmakuApi", routes.DanmakuRoutes.danmakuApiConfigured() ? "configured" : "builtin");
            /*
             * 鉴权是否开启 + 来源。只暴露布尔与来源名，**绝不回显令牌本身**。
             *
             * 为什么需要暴露：私有部署时令牌从环境变量注入，用户改完启动脚本
             * 重启后没有办法确认"到底生效了没" —— 前端只看得到写操作被拒，
             * 分不清是没生效还是令牌填错了。给个来源就能一眼分清。
             */
            String tok = authTokenExpected();
            o.put("authRequired", !tok.isEmpty());
            o.put("authSource", tok.isEmpty() ? "none"
                    : (System.getenv("TV_AUTH_TOKEN") != null
                       && !System.getenv("TV_AUTH_TOKEN").trim().isEmpty()) ? "env" : "policy");
            JSONArray disabled = new JSONArray();
            for (Map.Entry<String, routes.HealthRoutes.SiteHealth> e : routes.HealthRoutes.all().entrySet()) {
                // 锁定的隐私源不列名字（数量统计也已经从 siteCount 里排除）。
                if (siteHidden(e.getKey())) continue;
                // 手动禁用单独列：前端要能画"已停用"徽标并在设置页给出恢复按钮。
                if (e.getValue().disabled) disabled.put(e.getKey());
            }
            o.put("disabled", disabled);
            o.put("disabledCount", disabled.length());
            /*
             * 每条外部 jar 的装载结果（issue #14 P1）：md5Ok / encrypted / error。
             * 排查"站点很少、点开就报错"时，这一块直接回答"jar 到底装上没有"，
             * 不用让用户去翻日志。
             */
            JSONArray jars = jarsJsonSafe();
            if (jars.length() > 0) {
                o.put("jars", jars);
                int bad = 0;
                for (int i = 0; i < jars.length(); i++) {
                    JSONObject j = jars.optJSONObject(i);
                    if (j != null && !j.optBoolean("ok")) bad++;
                }
                o.put("jarFailedCount", bad);
            }
            if (core.Jars.hasEncrypted()) o.put("jarEncrypted", core.Jars.encryptedReason());
            /*
             * degraded / unsupported 交给 HealthRoutes.putSummary 拼：那边会把
             * "环境不支持"（drpy 没接运行时、ext 为空）从"源站反复失败"里分出来。
             * 这里自己拼过一次，结果 222 个 drpy 源全进了 degraded，
             * 一个配错的表就让 /api/health 报"244/270 降级"，看着像全线崩溃。
             */
            routes.HealthRoutes.putSummary(o);
            o.put("dataDir", core.DataPaths.root().toAbsolutePath().toString());
            /*
             * 服务器当前时间（毫秒）。
             *
             * 前端拿它和自己 Date.now() 相减判时钟偏移。**这不是锦上添花的字段**：
             * 一批源（Jpys / Gulu / AppRJ / Gz360 / AppDrama2 / MiSou）在请求里带
             * `System.currentTimeMillis()` 生成的签名或协议时间戳，服务端会拒掉偏差
             * 过大的请求，表现是"搜索静默返回空、不报错"。
             *
             * 实测（MuMu 模拟器不跑 NTP，设备时间落后宿主 9h53m）：
             *   PC 插件（用宿主时间）Jpys n=8、Gulu n=3
             *   TV 内置网关（用设备时间）Jpys n=0、Gulu n=0，日志里
             *   `Jpys: JSONException — No value for data`
             * 真机上用户改错时间、时区设错是同一类故障，所以壳里也要能看出来。
             */
            o.put("now", System.currentTimeMillis());
            long started = STARTED_AT;
            o.put("uptime", started > 0 ? (System.currentTimeMillis() - started) / 1000 : 0);
            /*
             * 堆/并发诊断。
             *
             * 排查"同配置同版本，投影仪必崩、MuMu 正常"时，唯一能直接看出差别的
             * 三个量就是：堆上限、按堆算出的并发、实际用的并发。没有它们，
             * 只能靠改代码 + 重打包反复猜。
             */
            o.put("heapMaxMB", Runtime.getRuntime().maxMemory() / (1024 * 1024));
            o.put("dalvikHeapLimitMB", dalvikHeapLimitMB());
            routes.SearchRoutes.healthFields(o);
            // 堆诊断（2026-11-05）：排查 32 位聚合搜索时到底有多压迫
            try {
                Runtime rt = Runtime.getRuntime();
                long used = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024);
                if (used > heapPeakMB) heapPeakMB = used;
                o.put("heapUsedMB", used);
                o.put("heapPeakMB", heapPeakMB);
                // 已提交堆（不是上限）：排查"private 涨到 800MB 但 used 只有 100MB"
                o.put("heapCommittedMB", rt.totalMemory() / (1024 * 1024));
                /*
                 * 线程数：Thread.activeCount 是当前线程组的近似值，但足够做
                 * "抓 20 集后有没有多出 60 个线程"的冒烟断言；精确值需要
                 * ThreadMXBean（Android 上不一定有），这里不做平台分支。
                 */
                o.put("threads", Thread.activeCount());
                // 弹幕内存缓存：条数 + 字符数（UTF-16 下约 2 字节/字符）
                o.put("danmakuMemCacheEntries", routes.DanmakuRoutes.memCacheEntries());
                o.put("danmakuMemCacheChars", routes.DanmakuRoutes.memCacheChars());
            } catch (Throwable ignored) {
            }
            /*
             * 线程池水位 + 上次搜索耗时（2026-11-27，AI/日志排障用）。
             *
             * <p>为什么需要："点什么都慢"最常见的原因就是**请求池被占满**
             * （实测：12 个并发搜索之后 /api/health 从 1ms 涨到 9.1s，
             * 用户看到的是"整个应用卡死"）。之前只有一条"慢请求 warn"间接证据，
             * AI 无法回答"池子满没满"；这里直接给活跃/排队数。
             *
             * <p>为什么不在 health 里做重活：这几个 getter 都是读原子计数，
             * 不影响 health 的毫秒级承诺。
             */
            try {
                if (POOL instanceof java.util.concurrent.ThreadPoolExecutor) {
                    java.util.concurrent.ThreadPoolExecutor p =
                            (java.util.concurrent.ThreadPoolExecutor) POOL;
                    o.put("poolActive", p.getActiveCount());
                    o.put("poolQueue", p.getQueue().size());
                    o.put("poolSize", p.getPoolSize());
                    o.put("poolMax", p.getMaximumPoolSize());
                }
            } catch (Throwable ignored) {
                // 池子拿不到就少这几个字段，不让 health 失败
            }
            /*
             * 脚本运行时熔断状态。运维排查"为什么脚本源秒失败"时，
             * 这里能直接看到是熔断开了（运行时挂了）还是源站本身没内容。
             */
            o.put("jsRuntimeBreaker", scriptRuntimeBreakerOpen() ? "open" : "closed");
            // null=还没探测过；不发网络请求（health 必须毫秒级）
            o.put("jsRuntimePy", rtPyCap == null ? "unknown" : ((Boolean) rtPyCap ? "yes" : "no"));
            o.put("jsRuntimeFails", scriptRuntimeFails.get());
            /*
             * 独立 Python 引擎地址（2026-11-28 中期分层）：非空 = .py 源直连它，
             * 空 = 回落 jsRuntime（pyrt 单地址 / iOS 端内单地址）。
             * 排障时一眼看出这台机器是"分开配"还是"单地址兼容"。
             */
            o.put("pyRuntimeAddr", pyRuntimeAddr());
            /*
             * 进程内存（iOS 壳由 MemoryProbe 每 30s 写 gateway/mem.json）。
             * iOS 没有 /proc，Java 侧拿不到本进程 RSS；这两个数是判断
             * “切后台回来进程没了”到底是不是内存压力的唯一依据。
             * 文件不存在时整组字段不出现（Web/PC/TV 不受影响）。
             */
            try {
                String mem = core.DataPaths.read("mem.json");
                if (mem != null && !mem.trim().isEmpty()) {
                    org.json.JSONObject m = new org.json.JSONObject(mem);
                    o.put("rssMB", m.optInt("rssMB", -1));
                    o.put("memAvailMB", m.optInt("availMB", -1));
                    o.put("memAt", m.optLong("at", 0));
                }
            } catch (Throwable ignored) {
            }
        } catch (Throwable t) {
            // 兜底也要能编译：android-json 的 put 抛受检异常
            try {
                o = new JSONObject();
                o.put("ok", true);
                o.put("version", VERSION);
            } catch (Throwable ignored) {
            }
        }
        return o.toString();
    }

    /** 进程内 Java 堆使用峰值（MB），/api/health 采样更新。 */
    private static volatile long heapPeakMB = 0;




    /**
     * 当前进程是不是 32 位。
     *
     * <p><b>为什么这个判断决定要不要额外压并发</b>：32 位 Android 的
     * region space 上限 256MB 且不可增长，ART 的并发拷贝 GC 在
     * 堆压迫下会命中 `LogHeapCorruption`（实测投影仪必崩、MuMu 64 位从不复现）。
     * 判据用 {@code sun.arch.data.model}：ART 与 HotSpot 都提供这个属性，
     * 比解析 {@code os.arch} 字符串可靠（后者在 x86 上可能是 i386/i686/amd64）。
     *
     * <p>取不到时返回 false —— 宁可不压（PC 插件跑 JVM，本来内存就充裕），
     * 也不要因为读不到属性就把并发砍半。
     */
    /** 读取系统属性：Android 走 SystemProperties，JVM 退回 -D。 */
    private static String sysProp(String key) {
        try {
            Class<?> c = Class.forName("android.os.SystemProperties");
            Object v = c.getMethod("get", String.class).invoke(null, key);
            String s = v == null ? "" : String.valueOf(v);
            if (!s.isEmpty() && !"null".equals(s)) return s;
        } catch (Throwable ignored) {
        }
        return System.getProperty(key, "");
    }

    private static boolean boolProp(String key) {
        String v = sysProp(key);
        return "1".equals(v) || "true".equalsIgnoreCase(v);
    }

    /** Android 上可靠的位数判定（ART 取不到 sun.arch.data.model）。 */
    private static boolean is32BitAndroid() {
        // 首选 Build.SUPPORTED_64_BIT_ABIS：公开字段，反射不受 hidden-API 限制
        try {
            Class<?> b = Class.forName("android.os.Build");
            String[] abis = (String[]) b.getField("SUPPORTED_64_BIT_ABIS").get(null);
            if (abis != null && abis.length == 0) return true;
        } catch (Throwable ignored) {
        }
        // 兜底：Process.is64Bit()
        try {
            Class<?> c = Class.forName("android.os.Process");
            Object r = c.getMethod("is64Bit").invoke(null);
            return r instanceof Boolean && !((Boolean) r);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 系统声明的 Dalvik 堆上限（MB）；读不到返回 0。
     *
     * <p><b>为什么要单独读它</b>：{@code Runtime.maxMemory()} 在
     * {@code android:largeHeap="true"} 下返回的是 **large-heap 上限**，
     * 而 GC 实际按 {@code dalvik.vm.heapgrowthlimit} 起步增长。
     * 两者差一个量级时（实测投影仪 growth=192MB、largeHeap=512MB），
     * 按 maxMemory 估算"能吃多少"会系统性高估 —— 这正是
     * 44 站搜索在 32 位 ART 上把 region space 撑爆的原因。
     *
     * <p>Android 上走 {@code SystemProperties}（隐藏 API，只能反射）；
     * JVM 上必然取不到，返回 0，调用方按"没有这类限制"处理。
     */
    /**
     * GC 闸门阈值（字节）。0 = 关（JVM / 64 位 / 未配置）。
     *
     * <p>TV 端 32 位由 {@code GatewayServer} 在 `Class.forName("ApiServer")` 之前
     * 设成 2MB（见那里的注释）。这里必须是 static final：一个进程只读一次。
     */
    private static final long GC_GATE_BYTES = resolveGcGateBytes();
    /** 上次闸门 GC 时的累计分配量（-1 = 还没初始化）。 */
    private static long gcGateLastAlloc = -1L;

    private static long resolveGcGateBytes() {
        try {
            String v = System.getProperty("tv.gcgate");
            if (v != null && !v.trim().isEmpty()) {
                long mb = Long.parseLong(v.trim());
                return Math.max(0L, mb) * 1024L * 1024L;
            }
        } catch (Throwable ignored) {
        }
        return 0L;
    }

    /** 累计分配字节（`art.gc.bytes-allocated`）；JVM / 旧系统取不到返回 -1。 */
    private static long bytesAllocatedNow() {
        try {
            Class<?> d = Class.forName("android.os.Debug");
            Object v = d.getMethod("getRuntimeStat", String.class)
                    .invoke(null, "art.gc.bytes-allocated");
            return v == null ? -1L : Long.parseLong(String.valueOf(v).trim());
        } catch (Throwable t) {
            return -1L;
        }
    }

    /**
     * 到量就在**当前线程**做一次完整 GC。
     *
     * <p>为什么这样做能救命：ART 自己触发的是**并发** GC，标记阶段和 mutator
     * 同时跑，这台机器的 32 位实现会撞出 `LogHeapCorruption`；而显式
     * `System.gc()` 是阻塞式、独占的，且在"两个站点之间"这个对象图相对干净的
     * 时刻执行（串行模式下就一个搜索线程）。实测 boot 期那次显式 GC 从未崩过。
     */
    private static void gcGateTick() {
        if (GC_GATE_BYTES <= 0) return;
        long now = bytesAllocatedNow();
        if (now < 0) return;
        if (gcGateLastAlloc < 0) {
            gcGateLastAlloc = now;
            return;
        }
        if (now - gcGateLastAlloc < GC_GATE_BYTES) return;
        try {
            Runtime.getRuntime().gc();
        } catch (Throwable ignored) {
        }
        gcGateLastAlloc = bytesAllocatedNow();
    }

    private static long dalvikHeapLimitMB() {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Object v = sp.getMethod("get", String.class)
                    .invoke(null, "dalvik.vm.heapgrowthlimit");
            String s = v == null ? "" : v.toString().trim();
            if (s.isEmpty()) return 0L;
            long mb;
            if (s.endsWith("m") || s.endsWith("M")) {
                mb = Long.parseLong(s.substring(0, s.length() - 1));
            } else if (s.endsWith("g") || s.endsWith("G")) {
                mb = Long.parseLong(s.substring(0, s.length() - 1)) * 1024L;
            } else {
                mb = Long.parseLong(s) / (1024L * 1024L);
            }
            return mb;
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    /**
     * spider jar 是否真的在。
     *
     * <p>不能再用 {@code com.github.catvod.crawler.Spider} 判断：源码里有一份
     * 给 JVM 宿主编译用的空实现桩，它恒能被类路径加载，导致空壳的
     * {@code /api/health} 一直谎报 {@code spiderJar=true}。
     *
     * <p>改用真实 jar 才有的站点类（完整内置 jar 实测含 Proxy/Bili）。
     * 两者都找不到就是没有可用的 spider 实现。
     */
    private static boolean spiderJarPresent() {
        return spiderClassPresent("Proxy") || spiderClassPresent("Bili");
    }

    /**
     * 这个站点自己的 jar 类能不能加载 —— "这台机器到底装没装这个源"的判据。
     *
     * <p>{@link #spiderJarPresent()} 也用真实站点类（Proxy/Bili）判断，
     * 不能再问 {@code com.github.catvod.crawler.Spider}：源码里有一份给 JVM
     * 编译用的空实现桩，问它恒为 true，空壳会被误判成“有 jar”。
     * 判断"某站点有没有实现"必须按站点类名问（与 {@code createInstance} 一致，
     * 多实例 key 形如 {@code Bili#2} 时要先去掉 {@code #n}）。
     */
    private static boolean spiderClassPresent(String site) {
        String k = site == null ? "" : site;
        int hash = k.indexOf('#');
        if (hash > 0) k = k.substring(0, hash);
        if (k.isEmpty()) return false;

        /*
         * 「jar 里有没有这个类」必须缓存 —— 尤其是**未命中**。
         *
         * 未命中时 Jars 会逐个 jar 扫 zip 目录（Class.forName 失败不缓存），
         * 桌面 JIT 下几毫秒，iOS 的 Zero 解释执行下一次几十到几百毫秒。
         * /api/health 与 /api/sites 对**每个站点**都要问一次；导入 41 站之后
         * 基线里那 44 个名字全变成未命中，一次 health 就能扫上百次 ——
         * 网关像挂了：客户端请求超时，服务端日志只有一行 [req]（2026-11-24 真机）。
         *
         * 失效判据是 jar 代次（core.Jars.reload 与 rebuildSites 都会 +1）。
         */
        int gen = core.Jars.generation();
        long[] memo = SPIDER_CLASS_MEMO.get(k);
        if (memo != null && memo[0] == gen) return memo[1] == 1L;
        boolean ok;
        try {
            Class<?> c = null;
            if (core.Jars.isJvmHost()) {
                c = core.Jars.loadForSite(k, "com.github.catvod.spider." + k);
            }
            if (c == null) c = platform.Bridge.loadClass("com.github.catvod.spider." + k);
            ok = c != null;
        } catch (Throwable t) {
            ok = false;
        }
        SPIDER_CLASS_MEMO.put(k, new long[]{gen, ok ? 1L : 0L});
        return ok;
    }

    /** 站点类名存在性缓存：key → {jar 代次, 1 存在 / 0 不存在}。 */
    private static final java.util.concurrent.ConcurrentHashMap<String, long[]> SPIDER_CLASS_MEMO =
            new java.util.concurrent.ConcurrentHashMap<>();


    // ---------------------------------------------------------------- spider

    /**
     * 取（必要时创建）站点实例。
     *
     * <p><b>★ 不能用 computeIfAbsent 包住"类加载 + 实例化 + init"</b>。
     *
     * <p>踩过（实测极米 Z6X Pro / Android 9 / armeabi-v7a）：聚合搜索跑几次后
     * 进程被 SIGABRT 杀掉，dropbox 里的原生崩溃堆栈是——
     * <pre>
     *   signal 6 (SIGABRT), Abort message:
     *     'file_utils.cc:113] ... /dev/ashmem/dalvik-main space (region space) (deleted)'
     *   art::gc::Verification::LogHeapCorruption
     *   art::gc::collector::ConcurrentCopying::MarkNonMoving
     * </pre>
     * 也就是 ART 的并发 GC 在标记阶段检测到堆损坏后主动 abort。
     *
     * <p>根因：`ConcurrentHashMap.computeIfAbsent` 会在**持有桶锁**时执行 lambda，
     * 而这里 lambda 里做的是 DexClassLoader 加载类、反射 newInstance、再调
     * spider 的 `init()` —— 后者是第三方代码，可能触发 `<clinit>` 和大量分配。
     * 在 region-space GC 并发标记期间持锁跑这些，与 GC 的读屏障冲突，
     * 表现为堆损坏。MuMu（Android 15 / x86_64）用的是更新的 GC 实现，没暴露。
     *
     * <p>改成"锁外构建、锁内 double-check 放入"：重量级操作不持任何 GC 相关锁。
     */
    private static Object instance(String site) {
        Object hit = CACHE.get(site);
        if (hit != null) return hit;
        /*
         * 同一站点的并发创建要串行化（spider 的 <clinit> 不能并发跑）。
         * 用一个按站点分段的锁，而不是 CACHE 自身的桶锁。
         */
        synchronized (INSTANCE_LOCKS.computeIfAbsent(site, k -> new Object())) {
            Object again = CACHE.get(site);
            if (again != null) return again;
            Object created = createInstance(site);
            CACHE.put(site, created);
            return created;
        }
    }


    /** 按站点分段的创建锁；只包住"建实例"这一段。 */
    private static final Map<String, Object> INSTANCE_LOCKS = new ConcurrentHashMap<>();

    /**
     * 给 spider 自己的 {@code Init} 单例塞一个 Application。
     *
     * <p>踩过（2026-11-23「干饭源全是空」）：AppDrama2 系列（干饭/行动/再来/一碗）
     * 在 init 里走 {@code Init.context().getContentResolver()} 读设备标识 —— JVM 宿主
     * 从不初始化这个单例，于是 init 内部 NPE（它自己吞掉，不冒到调用方），domain
     * 字段留空，home/search 恒返回空结构。**源站是好的**（直调同一份 jar 能拿到
     * 9 个分类和搜索结果），所以症状看起来像"这个源失效了"。
     *
     * <p>★ 必须用**站点类自己的 ClassLoader** 去找 Init：外部 jar 里的 AppDrama2 由
     * Jars 的 URLClassLoader 加载，Init 也在同一个 jar 里；而
     * {@code crawler.Spider} 桩里那段 seed 用 {@code Class.forName}（App loader），
     * 看不到 jar 内的 Init，只会静默失败 —— 这就是桩的 seed 没兜住的原因。
     *
     * <p>Android 上这一步已由壳（TV 的 {@code LocalSpiderHost.seedJarInit}）做过，
     * 这里判空跳过；jar 里没有 Init 的包同样直接返回。
     */
    private static void seedSpiderInit(Class<?> siteClass) {
        try {
            ClassLoader cl = siteClass.getClassLoader();
            Class<?> ic = cl.loadClass("com.github.catvod.spider.Init");
            Object inst = ic.getMethod("get").invoke(null);
            if (inst == null) return;
            /*
             * 字段名不能写死 c：肥猫系的 Init 是 c，别的包里可能是混淆名。
             * 按**类型**（android.app.Application）找；找不到说明这个包不需要注入。
             * 类型用字符串比，避免 shared 被 TV 单独编译时依赖 android stub。
             */
            java.lang.reflect.Field f = null;
            for (java.lang.reflect.Field cand : ic.getDeclaredFields()) {
                if ("android.app.Application".equals(cand.getType().getName())) {
                    f = cand;
                    break;
                }
            }
            if (f == null) return;
            f.setAccessible(true);
            if (f.get(inst) != null) return;
            /*
             * ★ 优先塞真实 Application（2026-12-01 极米投影仪实测）。
             *
             * 原实现无条件 new 一个 android.app.Application：它在 JVM 上是
             * stub，getPackageName() 返回占位串；但在 Android 上这个实例
             * 没有 attachBaseContext，内部 mBase == null —— 肥猫系
             * Init.context().getPackageName() 直接 NPE：
             *   Attempt to invoke virtual method 'String
             *   android.content.Context.getPackageName()' on a null object reference
             * 后端日志里表现为 /api/App99/detail、/api/AppRJ/detail 等一律 500。
             *
             * 真实 Context 由 platform.Bridge 注入（TV 是 appCtx，JVM 无则 null），
             * 这里只写字段、不调 Init.init()，所以不会触发 2026-11-23 那个
             * 「普通 jar 提前 init → searchContent JSONException」的回归。
             */
            Object app = null;
            try {
                app = platform.Bridge.context();
            } catch (Throwable ignored) {
            }
            if (app == null || !f.getType().isInstance(app)) {
                // Application 也走反射：直接 new 会让 ApiServer 编译期依赖 android stub
                // （见上面 init 调用处同一理由）。
                app = cl.loadClass("android.app.Application")
                        .getDeclaredConstructor().newInstance();
            }
            f.set(inst, app);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Android 端：在**实例化站点之前**给 jar 内的 {@code Init} 注入真实 Context。
     *
     * <p>踩过（2026-11-23，aiwex 加密源）：{{@code *}Guard} 系列在构造时就触发
     * {@code DexNative.<clinit>} —— 它用 {@code Init.context()} 拿 Application →
     * {@code getCacheDir()}，再把 jar 内 {@code assets/wexguard_v8.so} 落到缓存并
     * {@code System.load}，最后由这个 native 库解密 {@code wexshinidie.guard}。
     * 拿不到 Application 就 {@code ExceptionInInitializerError}，之后所有 Guard
     * 一律 {@code NoClassDefFoundError: DexNative}（看着像"缺类"，其实是静态初始化失败）。
     *
     * <p>为什么不能复用 {@link #seedSpiderInit(Class)}：那个在**构造之后**才执行，
     * 且字段名写死 {@code c}、还反射 new 一个 Application 空实例。加密 jar 的三个
     * 字段全是混淆名（{@code oOoOoOoOoOoOoO0o} 等），必然 {@code NoSuchFieldException}，
     * 注入静默失败。
     *
     * <p>优先调公开静态 {@code Init.init(Context)}：它内部同时设置 Application 与
     * {@code DexNative.getLoader(ctx)}（loader 由 {@code Init.<init>} 自动指向 jar 的
     * ClassLoader）。只在有真实平台 Context 时执行；JVM 端 {@code Bridge.context()}
     * 为 null 直接跳过（JVM 也加载不了 Android .so，见 issue #10）。
     */
    private static void seedJarInitBeforeInstance(Class<?> siteClass) {
        // 加密 Guard 壳解出来的 payload 没有壳的 Init，走 InitOrigin.init + 远程配置。
        if (core.Jars.initGuardPayload(siteClass)) return;
        try {
            Object ctx = platform.Bridge.context();
            if (ctx == null) return;
            Class<?> ctxCls = Class.forName("android.content.Context");
            if (!ctxCls.isInstance(ctx)) return;
            Class<?> ic = siteClass.getClassLoader().loadClass("com.github.catvod.spider.Init");
            try {
                if (ic.getMethod("context").invoke(null) != null) return;   // 已注入过
            } catch (Throwable ignored) {
            }
            ic.getMethod("init", ctxCls).invoke(null, ctx);
            /*
             * exec 模式下第一次 getLoader 可能拿不到（Go 代理刚起来）：loader 为空时
             * 再给一次机会。仍为空就交给 createInstance 的 jarInitReady 拦住，
             * 绝不让 native 拿到 null 去 abort 进程。
             */
            try {
                if (ic.getMethod("loader").invoke(null) == null) {
                    Thread.sleep(800);
                    ic.getMethod("init", ctxCls).invoke(null, ctx);
                }
            } catch (NoSuchMethodException ignored) {
            }
            Object loaderAfter = null;
            try {
                loaderAfter = ic.getMethod("loader").invoke(null);
            } catch (NoSuchMethodException ignored) {
            }
            platform.Bridge.log("[spider] seed jar Init <- Context ok=" + (loaderAfter != null)
                    + " ctx=" + ctx.getClass().getName());
        } catch (Throwable t) {
            // 普通 jar 没有 Init；加密 jar 的 .so 也可能因架构/宿主校验失败。
            // 真正原因会在 newInstance 处以 NoClassDefFoundError 呈现，这里只留一行。
            platform.Bridge.log("[spider] seed jar Init skipped: " + t.getClass().getSimpleName());
        }
    }

    /**
     * JVM 端的 spider 类别名：jar 里同名类在纯 JVM 下用不了时的替代实现。
     *
     * <p>踩过（2026-11-23）：jar 内的 {@code AppDrama} 无论给哪组 ext，init 都抛
     * {@code NullPointerException: String.getBytes(Charset) because "<parameter2>" is null}
     * —— 与 ext 无关，是类本身只按 Android 环境写的（6 组 ext 实测全空）。
     * 而 {@code AppDrama2} 与它**ext 字段完全一致、底层协议相同**：用肥猫仓
     * （sun.json 解开后）的 4 组新 ext 实测，3 组 home+search 正常、橘汁 search 正常。
     *
     * <p>因此把 {@code csp_AppDrama} 的站点在 JVM 上交给 {@code AppDrama2}。
     * 别名目标不存在时（老 jar 没有 AppDrama2）自动回退原类，不会把站点弄坏。
     *
     * <p>★ 换 jar 后要复核：若新 jar 的 AppDrama 自身能跑，删掉这条别名。
     */
    private static final Map<String, String> SPIDER_CLASS_ALIAS = new java.util.HashMap<>();

    static {
        SPIDER_CLASS_ALIAS.put("AppDrama", "AppDrama2");
    }

    /** 按站点取类：JVM 先走该站点所属包的 loader，再回退平台钩子。 */
    private static Class<?> loadClassForSite(String site, String fqcn) throws ClassNotFoundException {
        if (core.Jars.isJvmHost()) {
            Class<?> c = core.Jars.loadForSite(site, fqcn);
            if (c != null) return c;
        }
        /*
         * Android/TV 必须带 site 问平台：只给类名的话，两个包的同名类
         * 只能全局先命中，后导入的包会顶掉前一个；站点级 jar 也会被
         * 当成“扫全部 jar”。平台没装站点钩子时 Bridge 自动回退。
         */
        return platform.Bridge.loadClassForSite(site, fqcn);
    }

    /** 加载站点类；命中别名且别名类存在时用别名（见 {@link #SPIDER_CLASS_ALIAS}）。 */
    private static Class<?> loadSpiderClass(String site, String cls) throws ClassNotFoundException {
        String alias = SPIDER_CLASS_ALIAS.get(cls);
        if (alias != null) {
            try {
                return loadClassForSite(site, "com.github.catvod.spider." + alias);
            } catch (Throwable ignored) {
            }
        }
        return loadClassForSite(site, "com.github.catvod.spider." + cls);
    }

    private static Object createInstance(String k) {
        {
            try {
                // 多实例：key 形如 "AppDrama2#2"，用 EXT 里对应那组 ext 初始化同一个类。
                // 原 config 里同一 spider 会注册成「干饭」「再来」「一碗」等多个站点。
                String cls = k;
                int hash = k.indexOf('#');
                if (hash > 0) cls = k.substring(0, hash);
                // 走平台钩子：JVM 是 Class.forName（spider 在类路径里），
                // Android 是 DexClassLoader（spider 在 codeCacheDir 的 classes.dex 里）。
                Class<?> c = loadSpiderClass(k, cls);
                /*
                 * ★ 必须在 newInstance() 之前注入 Context（2026-11-23 aiwex 实测）。
                 * 加密类 jar 的 Guard 在构造时就触发 DexNative.<clinit>：它要
                 * Init.context() 才能把 jar 内 assets/wexguard_*.so 落到缓存并
                 * System.load；注入晚了（原 seedSpiderInit 在构造之后）会永久
                 * ExceptionInInitializerError，之后所有 Guard 都报
                 * NoClassDefFoundError: DexNative（看着像缺类）。
                 */
                /*
                 * ★ 只对 Guard 系加密 jar 预注入 Init。
                 *
                 * 普通 jar（肥猫/AppRJ…）的 Init 是它们自己的宿主桥，提前 init 会让
                 * 之后的 searchContent 抛 JSONException（2026-11-23 实测回归）。
                 * Guard 系（类名以 Guard 结尾）才需要这个 Application 注入，
                 * 否则 DexNative.<clinit> 直接失败。
                 */
                if (cls.endsWith("Guard")) {
                    seedJarInitBeforeInstance(c);
                }
                /*
                 * ★ loader 没就绪时**绝不能** newInstance。
                 *
                 * 踩过（2026-11-23 .77，targetSdk 28 的 exec 模式）：Init.init 里
                 * DexNative.getLoader 没拿到代理时返回 null，紧接着 BaseSpiderGuard.<init>
                 * 调 Init.getSpider → native 里对 null 调 CallObjectMethodV →
                 * **JNI abort，整个进程 SIGABRT**（不是异常，宿主拦不住）。
                 */
                if (!jarInitReady(c)) {
                    throw new RuntimeException("jar 初始化未完成（Init.loader 为空）");
                }
                /*
                 * JVM 侧同样要放在构造前：MiSou / PanSou 这类在 <init> 里就读 Init.context()，
                 * 构造后再 seed 已经晚了（构造函数里的 NPE 被吞，之后所有调用都拿空结果）。
                 * 构造后再调一次是幂等的。
                 */
                seedSpiderInit(c);
                Object o = c.getDeclaredConstructor().newInstance();
                /*
                 * ★ TVBox 契约：Spider.siteKey 由宿主注入，取值是**配置里的 key**
                 * （如 "玩偶" / "WexAiDuBoKu"），不是类名。
                 *
                 * 踩过（2026-11-23 aiwex Guard 系）：不设 siteKey 时 search 恒返回空、
                 * detail 只回空骨架 —— 这类 jar 按 siteKey 找自己的配置/凭据分区
                 * （catvod 的 Net/NetStore 也是按 siteKey 存 cookie）。
                 * 影视仓能搜能播，靠的就是这一步。
                 */
                String cfgKey = configKeyFor(cls);
                setSiteKey(o, cfgKey.isEmpty() ? k : cfgKey);
                seedSpiderInit(c);
                try {
                    // Context 用反射拿而不是直接引用：写成 new android.content.Context()
                    // 会让整个类依赖 android stub 参与编译，只编译 ApiServer/SpiderHost
                    // （不把 src/android 一起交给 javac）时直接报"程序包android.content不存在"。
                    //
                    // ★ 参数类型必须查 **android.content.Context**，不能用实例的 getClass()：
                    //   Android 上注入的是 Application（Context 的子类），而 spider 声明的是
                    //   init(Context, String)。用 Application.class 去 getMethod 找不到方法，
                    //   异常被下面的 catch 吞掉 → 所有站点静默不 init（ext 全部失效）。
                    Object ctx = platform.Bridge.context();
                    Class<?> ctxCls = Class.forName("android.content.Context");
                    if (ctx == null) ctx = ctxCls.getDeclaredConstructor().newInstance();
                    /*
                     * ext 用 getOrDefault(""), 不要传 null：实测（2026-11-23 .77）
                     * 传 null 会让 Guard 的启动链跳过 Go 代理，DexNative.getLoader
                     * 转去扫 127.0.0.1:9560-9566（每个 15s 超时）最后整体失败。
                     */
                    c.getMethod("init", ctxCls, String.class)
                            .invoke(o, ctx, EXT.getOrDefault(k, ""));
                } catch (NoSuchMethodException ignored) {
                }
                return o;
            } catch (Exception e) {
                throw new RuntimeException("cannot load spider " + k + ": " + e, e);
            }
        }
    }

    /**
     * jar 内 {@code Init.loader()} 是否可用。
     *
     * <p>不可用时 {@code BaseSpiderGuard.<init>} 会调 {@code Init.getSpider} →
     * native 对 null 调 CallObjectMethodV → <b>JNI abort（SIGABRT，进程直接死）</b>，
     * 宿主拦不住。所以这里先判一次，没就绪就当"该源不可用"返回。
     *
     * <p>普通 jar 没有 Init / 没有 loader()：视为就绪，保持原行为。
     */
    private static boolean jarInitReady(Class<?> siteClass) {
        try {
            Class<?> ic = siteClass.getClassLoader().loadClass("com.github.catvod.spider.Init");
            try {
                return ic.getMethod("loader").invoke(null) != null;
            } catch (NoSuchMethodException e) {
                return true;
            }
        } catch (ClassNotFoundException e) {
            return true;
        } catch (Throwable t) {
            return true;
        }
    }

    /** 该类名在配置里对应的原始 key（TVBox 的 siteKey，如 "玩偶" / "WexAiDuBoKu"）。 */
    private static String configKeyFor(String cls) {
        try {
            JSONArray arr = core.ConfigFetch.configTables().optJSONArray("sites");
            if (arr == null) return "";
            for (int i = 0; i < arr.length(); i++) {
                JSONObject s = arr.optJSONObject(i);
                if (s == null) continue;
                if (("csp_" + cls).equals(s.optString("api", ""))) {
                    return s.optString("key", "");
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    /** 把站点 key 注入 {@code Spider.siteKey}（TVBox 契约，见 createInstance）。 */
    private static void setSiteKey(Object spider, String key) {
        if (spider == null || key == null || key.isEmpty()) return;
        try {
            java.lang.reflect.Field f = spider.getClass().getField("siteKey");
            f.set(spider, key);
        } catch (Throwable ignored) {
            // 老 jar 没有这个字段：不影响其它站点
        }
    }

    /**
     * 站点调用的统一入口：设置站点上下文（按包取表/取类），结束清理。
     * 具体分派在 {@link #callInner}，保持原实现不变。
     */
    private static String call(String site, String action, String body) throws Exception {
        core.SiteCtx.set(site, packOf(site));
        try {
            return callInner(site, action, body);
        } finally {
            core.SiteCtx.clear();
        }
    }

    /*
     * 源探测专用标记：探测调用与生产调用走同一分派，但不能写健康分/慢源/熔断/
     * 未生效状态，否则一次后台探测就能让全站搜索误判运行时熔断。
     */
    private static final ThreadLocal<Boolean> PROBE_CALL = new ThreadLocal<>();
    private static boolean isProbeCall() {
        return Boolean.TRUE.equals(PROBE_CALL.get());
    }

    private static String callProbe(String site, String action, String body) throws Exception {
        core.SiteCtx.set(site, packOf(site));
        Boolean prev = PROBE_CALL.get();
        PROBE_CALL.set(Boolean.TRUE);
        try {
            return callInner(site, action, body);
        } finally {
            if (prev == null) PROBE_CALL.remove();
            else PROBE_CALL.set(prev);
            core.SiteCtx.clear();
        }
    }

    private static String callInner(String site, String action, String body) throws Exception {
        long t0 = System.currentTimeMillis();
        /*
         * 健康表只服务于搜索/播放排序，直播不是同一种能力：脚本运行时根本没有
         * live，jar 站也常不实现。把 live 的成败记进去，会让「不支持直播」的源
         * 被当成源站故障累计，连续失败还会在搜索里被跳过（实测 2026-12-20：
         * 近半数脚本源的 fail 全是 "unknown action: live"）。
         */
        boolean probeCall = isProbeCall();
        boolean trackHealth = !"live".equals(action) && !probeCall;
        try {
            /*
             * 原生源（sources/*）：宿主自己实现、**不依赖 spider.jar** 的站点。
             *
             * ★ 必须排在 js / jar 两个分支之前，而且判据只看站点名。
             *   理由：同一个站点名只能有一个实现者。放后面的话，"Douban" 会先走
             *   jar 的 csp_Douban（它没有 detailContent，详情页永远空），
             *   或者没有 jar 时直接 ClassNotFoundException → 前端 500。
             *
             * 返回 null = 本源不实现这个 action（目前只有 search）。
             * 这时：有 jar 继续往下交给 jar（豆瓣的 jar 实现只有搜索可用）；
             * 没有 jar 就给空结构——不能让它变成 500，否则搜索结果里
             * 这个站点会显示成"出错"而不是"没结果"。
             */
            String sourceKey = sources.NativeSources.baseKey(site);
            sources.NativeSource ns = sources.NativeSources.get(sourceKey);
            if (ns != null) {
                String out = sources.NativeSources.invoke(ns, action, body);
                /*
                 * ★ 判据不能用 spiderJarPresent()。
                 *
                 * 踩过（本轮实测）：`server/host/src/com/github/catvod/crawler/Spider.java`
                 * 是给 JVM 宿主编译用的**空实现桩**，它让 spiderJarPresent() 恒为 true ——
                 * 于是"没装 jar"也会被判成有 jar，search 落到 instance() 抛
                 * ClassNotFoundException，前端拿到 500。
                 * 真正该问的是"这个站点自己的类在不在"。
                 */
                if (out == null && !spiderClassPresent(sourceKey)) {
                    out = emptyFallback(action, "");
                }
                if (out != null) {
                    long cost = System.currentTimeMillis() - t0;
                    boolean ok = !isErrorPayload(out);
                    int count = 0;
                    try {
                        JSONArray list = new JSONObject(out).optJSONArray("list");
                        if (list != null) count = list.length();
                    } catch (Throwable ignored) {
                    }
                    // 与 jar 分支同一本健康账：原生源挂了也该被降档/标记
                    if (trackHealth) routes.HealthRoutes.record(site, ok, ok ? null : "empty payload", cost, count);
                    return out;
                }
            }
            /*
             * 苹果CMS 直连（采集站）：配置里的 api 是一个 http 地址，
             * 既不是类名（csp_）也不是脚本（.js / py:），走这里。
             *
             * ★ 必须排在 isScriptApi 与 instance() 之前：这类站点以前能导入
             *   （导入报告还写着"苹果CMS直连"），但 call() 没有 http 分支 →
             *   落到 jar 分支撞 ClassNotFoundException，每个站烧满超时还污染健康分。
             *
             * ★ #13（2026-11-24）：**脚本地址也是 http 开头**，必须先排除。
             *   drpy 站的标准形态是 `"api":"http://…/drpy2.min.js"`；原来只看
             *   startsWith("http")，整类 drpy 源被当采集接口 GET，服务器返回
             *   HTML → 记"非 JSON" → 该站永远空。判据与下面的 js 分支同源
             *   （isScriptApi），不要各写一套。
             */
            // 加密 Guard 源：交给独立 companion 进程（宿主内直接跑会被自身 HTTP 栈打断）。
            // 放在原生源之后，保证 Douban 这类 NativeSource 优先。
            // ext 必须一起带过去：Guard 的 init(Context, String) 很多要拿它当配置
            // （WoGG 传空串会在 init 里 new JSONObject("") 抛异常，站点恒空）。
            String guardOut = core.Jars.forwardGuard(site, action, body,
                    EXT.getOrDefault(site, ""));
            /*
             * companion 返回空串也要兜底，不能透传。
             *
             * 踩过（2026-12-13「免费分享」NewDouBanGuard 详情）：壳里的源类没有
             * detailContent（豆瓣榜单类源就是这样），companion 返回 ""，宿主原样
             * 透传 → HTTP 200 + 0 字节，前端只能显示"后端返回空响应（服务可能正在重启）"，
             * 把"这个源不支持详情"误报成"后端挂了"。
             */
            if (guardOut != null) {
                String out = emptyFallback(action, guardOut);
                /*
                 * Guard 的 playerContent 也返回 CatVod 形状（url 可能是成对数组）。
                 * 以前直接透传：前端的 typeof url === 'string' 判断全失败，也过不了
                 * line/probe。统一走和 jar 路径同一份 normalizePlay。
                 */
                if ("play".equals(action)) out = normalizePlay(out);
                if (trackHealth) {
                    boolean ok = !isErrorPayload(out);
                    int count = 0;
                    try {
                        JSONArray list = new JSONObject(out).optJSONArray("list");
                        if (list != null) count = list.length();
                    } catch (Throwable ignored) {
                    }
                    routes.HealthRoutes.record(site, ok, ok ? null : "empty payload",
                            System.currentTimeMillis() - t0, count);
                }
                return out;
            }

            String directApi = API.get(site);
            if (directApi != null && directApi.startsWith("http") && !isScriptApi(directApi)) {
                String out = sources.CmsSource.invoke(directApi, action, body);
                if (out == null) out = emptyFallback(action, "");
                // 苹果CMS 直连的 play 也要归一化：让前端看到与 jar/脚本源同一种形状
                if ("play".equals(action)) out = normalizePlay(out);
                long cost = System.currentTimeMillis() - t0;
                boolean ok = !isErrorPayload(out);
                int count = 0;
                try {
                    JSONArray list = new JSONObject(out).optJSONArray("list");
                    if (list != null) count = list.length();
                } catch (Throwable ignored) {
                }
                // 采集站内容每天在变，「这个词没搜到」是正常业务结果，不是源故障
                if (trackHealth) routes.HealthRoutes.record(site, ok, ok ? null : "empty payload", cost, count);
                return out;
            }
            // 非 jar 型源：交给外部运行时（drpy 的 .js 走 Node 服务）。
            // 放在 instance() 之前，否则会先撞 ClassNotFoundException。
            String jsApi = API.get(site);
            if (jsApi != null && isScriptApi(jsApi)) {
                String out = callScriptRuntime(site, jsApi, action, body);
                long cost = System.currentTimeMillis() - t0;
                boolean ok = !isErrorPayload(out);
                /*
                 * ★ "这次到底有没有产出"要单独判，不能用 ok。
                 *
                 * 踩过（2026-10-30 OECT 实测）：drpy 任务超时后返回**空 body**，
                 * `callScriptRuntime` 走 `emptyFallback` 把它兜底成 `{"list":[]}` ——
                 * 结构合法、`code` 字段都没有，`isErrorPayload` 判成成功。
                 * 于是"慢且失败"的源在健康表里被记成一次成功，
                 * 永远不会降档，每轮照样烧 6 秒。
                 *
                 * hasPayload 看的是"有没有真的拿到条目"，与结构合法性无关。
                 */
                boolean hasPayload = hasRealPayload(action, out);
                /*
                 * 驱动熔断。
                 *
                 * ★ 判据必须包含"跑满了超时"，不能只看返回文本或 ok 标志。
                 *
                 * 踩过（OECT 实测）：`slow drpy_js_* 8012ms` 证明这些源确实
                 * 卡满了 8 秒超时，但 `callScriptRuntime` 超时后会走
                 * `emptyFallback` 把空 body 兜底成 `{"list":[]}` ——
                 * 那是个**结构合法的空结果**，`isErrorPayload` 判为成功，
                 * 文本里也没有任何 "timeout" 字样。
                 * 只按文本/ok 判断的话 fails 永远是 0、熔断永远不触发，
                 * 227 个源每轮都各等 8 秒。
                 *
                 * 耗时是唯一可靠信号：运行时正常时这些源 1~2 秒就回，
                 * 跑到接近超时上限的唯一解释就是运行时在卡。
                 */
                boolean timedOut = cost >= SCRIPT_RUNTIME_TIMEOUT_MS - 500L;
                boolean runtimeFault = timedOut || (!ok && looksLikeRuntimeFault(out));
                /*
                 * 只把"撞满超时"的源记为慢源。
                 *
                 * ★ 曾经试过把"失败且耗时过半"也算进来，**已回滚**。
                 * 原因（2026-10-30 OECT 实测）：drpy 侧任务超时对齐到 6 秒后，
                 * 几乎每个失败源都满足 `cost >= 4s`，于是全被打进 1 秒档；
                 * 而 drpy 处理一个源本来就要 2~6 秒 —— 1 秒必然不够，
                 * 结果是**全部失败**：`timedOut` 从 194 涨到 670，
                 * 搜索结果从 28~34 条掉到 15 条再掉到 0 条。
                 *
                 * 教训：快速试的超时必须是"比正常路径短、但仍够跑完"的值。
                 * 要治 drpy 的慢，只能在 drpy 侧或它的队列上做，不能靠压超时。
                 *
                 * ★ 判据必须跟着 SCRIPT_RUNTIME_FAST_TIMEOUT_MS 走，不能写死 7.5 秒。
                 * 踩过（2026-10-30 OECT 实测）：drpy 任务超时是 6 秒，所以源失败
                 * 在 6.0s 就返回，永远到不了 `8s - 500ms` 的门槛 →
                 * `markScriptSiteSlow` 一次都不触发 → 近百个源每轮各烧 6 秒。
                 *
                 * ★ 只对**失败**的源降档，成功的不动。
                 * 慢但能出结果的源（实测有 5 秒返回十几条的）是资产，
                 * 把它压到快超时档会直接砍掉结果 —— 那是上一轮 1 秒档翻车的同一个坑。
                 *
                 * 判据用 hasPayload 而不是 ok：ok 只反映"结构不报错"，
                 * 而 drpy 超时被 emptyFallback 兜成 `{"list":[]}` 时 ok=true。
                 */
                boolean slowFail = !hasPayload && cost >= SCRIPT_RUNTIME_FAST_TIMEOUT_MS;
                if (trackHealth && (timedOut || slowFail)) markScriptSiteSlow(site);
                if (!probeCall) recordScriptRuntime(!runtimeFault);
                // ★ 错误信息要传进去：`jsRuntime 未配置` 这类要能归到 unsupported，
                //   否则会被当成源站失败累计 streak（见 HealthRoutes.classify）
                if (trackHealth) recordHealth(site, ok, cost, ok ? null : firstLine(out));
                if (ok && !probeCall) PROBE_DIAG.remove(site);
                return out;
            }
            Object o;
            try {
                o = instance(site);
            } catch (Throwable t) {
                /*
                 * ★ 实例化失败不能冒到 HTTP 层变成 500。
                 *
                 * 踩过（2026-11-11 用户报「好多源也是 500」）：实测 171 个源里
                 * 66 个 500，其中 58 个是 jar 里的源类依赖了当前构建没有的类
                 * （`com.github.catvod.spider.DexNative`、Sardine…）。500 一路
                 * 冒到最外层 dispatcher，**没有经过 recordHealth** ——
                 * 于是这些源永远不会被标 unsupported，每次点都再 500 一次，
                 * 前端也只能显示"服务器错误"，看不出是"这个源在本构建里根本跑不了"。
                 *
                 * 现在：记健康（classify 会把 "cannot load spider" 归到
                 * unsupported，自动从聚合搜索里摘掉）+ 回一句能看懂的话。
                 */
                String chain = loadFailureChain(site, t);
                if (trackHealth) recordHealth(site, false, System.currentTimeMillis() - t0, chain);
                // 导入期已经算出的「未生效原因」优先：加密壳/jar 未装载这类整批原因
                // 比"缺少类 X"更能指导用户（issue #10：不要把内部类名甩给用户）
                String known = unsupportedOf(site);
                String friendly = known != null && !known.isEmpty()
                        ? known : friendlySourceError(unwrap(t));
                // 运行期失败也要进「未生效」分组（issue #10 第 3 项）：
                // 类存在但 clinit/构造失败的站，导入期看不出来，只能在这里记住。
                if (!probeCall && (known == null || known.isEmpty())) markUnsupported(site, friendly);
                if (!probeCall) core.LogBuffer.warn("api", site + " 实例化失败：" + describeError(t)
                        + "（缺失类：" + missingClassOf(t) + "）");
                return new JSONObject().put("code", -1)
                        .put("msg", friendly)
                        .toString();
            }
            JSONObject b = body == null || body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
            String raw = callRaw(o, action, b, site);
            String out = emptyFallback(action, raw);
            boolean empty = raw == null || raw.trim().isEmpty();
            boolean ok = !empty && !isErrorPayload(out);
            long cost = System.currentTimeMillis() - t0;
            /*
             * 空结构（{"list":[]}）仍记成功，这是有意的：搜一个冷门词返回空是
             * 源站正常行为，记失败会让热门词也跟着被拖累。
             */
            int count = 0;
            try {
                JSONArray list = new JSONObject(out).optJSONArray("list");
                if (list != null) count = list.length();
            } catch (Throwable ignored) {
            }
            // 带 count：健康分要奖励"能给出结果"的源（见 HealthRoutes.score）
            if (trackHealth) routes.HealthRoutes.record(site, ok, ok ? null : "empty payload", cost, count);
            /*
             * 成功一次就把「未生效原因」摘掉。
             *
             * ★ 实测（2026-12-01 .76）：导入瞬间 jar 还没装载，Czsapp 被记了
             * 「缺少类」；之后 jar 就绪、站点正常返回分类，「未生效」里却还挂着
             * 它 —— 那是导入时的快照，不是现状。让成功覆盖旧结论，列表才会自愈。
             */
            if (ok && !probeCall) SITE_UNSUPPORTED.remove(site);
            /*
             * 但**慢到离谱的空结果**要单独标记。
             *
             * 实测 Jiaozi：首轮 30.8s、之后 0.2s，而它返回的是 {"list":[]}。
             * 按上面那条它被记成"成功"，`ok=141 fail=0 degraded=false` ——
             * 于是一个每次都可能卡 30 秒的源，永远不会被任何机制标记，
             * 聚合搜索每一轮都要为它等满收尾预算（实测 4.2~5.0s vs 最快 0.9s）。
             *
             * 处理方式不是降级（它确实连得上、也确实没结果），而是把
             * 历史耗时记下来 —— 收尾预算按最慢源算，超预算就先返回，
             * 让它自然落到长尾里。见 searchAll 的 waitBudget。
             */
            if (!probeCall && ok && cost >= 5_000L && isEmptyList(out)) {
                core.LogBuffer.warn("search", "slow-empty " + site + " " + cost + "ms");
            }
            return out;
        } catch (Exception e) {
            long cost = System.currentTimeMillis() - t0;
            if (trackHealth) recordHealth(site, false, cost, describeError(e));
            throw e;
        }
    }

    /**
     * 异常 → 可分类的一行描述。
     *
     * <p>不能只写类名：`InvocationTargetException` 本身不说明任何事，
     * 真实原因在 cause 链里（`HealthRoutes.classify` 也依赖这些字样）。
     * 实测踩过：TV 上几十条一模一样的 "InvocationTargetException"，
     * 既不知道哪个源、也不知道为什么，等于没记。
     */
    private static String describeError(Throwable t) {
        Throwable root = unwrap(t);
        String m = root.getMessage();
        String s = root.getClass().getSimpleName() + (m == null ? "" : " — " + firstLine(m));
        return s.length() > 300 ? s.substring(0, 300) : s;
    }

    /**
     * 异常 → 用户能看懂的一句原因（issue #18）。
     *
     * <p>只剥壳不够：`InvocationTargetException` 剥完常常是
     * `NullPointerException` 且 message 为 null，用户看到的还是纯类名。
     * 这里按根因类别翻译成中文，类名与堆栈只进日志。
     */
    private static String friendlySourceError(Throwable t) {
        /*
         * 必须沿 cause 链找"真正的根因类别"：实例化失败被包成
         * RuntimeException("cannot load spider …", ClassNotFoundException)，
         * 只剥反射壳会停在 RuntimeException 上，用户又看到一句带内部类名的英文。
         */
        Throwable c = t;
        Throwable deepest = t;
        int depth = 0;
        while (c != null && depth++ < 8) {
            String r = classifySourceError(c);
            if (r != null) return r;
            if (c.getMessage() != null && !c.getMessage().trim().isEmpty()) deepest = c;
            c = c.getCause();
        }
        // 取最内层有 message 的那层：外层常常只是 "cannot load spider …" 包装
        Throwable root = deepest.getMessage() == null ? unwrap(t) : deepest;
        if (root == null) return "源站异常（未知原因）";
        String msg = root.getMessage() == null ? "" : firstLine(root.getMessage()).trim();
        // 源站业务错误（如「瓜子业务错误 code=300」）本身已经可读：原样透出
        if (!msg.isEmpty() && (msg.contains("业务错误") || msg.contains("接口请求失败")
                || msg.contains("未登录") || msg.contains("Cookie"))) {
            return msg.length() > 120 ? msg.substring(0, 120) + "…" : msg;
        }
        String cls = root.getClass().getSimpleName();
        if (msg.isEmpty()) return "源站异常：" + cls;
        String s = msg.length() > 120 ? msg.substring(0, 120) + "…" : msg;
        return "源站异常：" + s;
    }

    /** 已知根因 → 一句人话；不认识返回 null（继续沿 cause 链找）。 */
    private static String classifySourceError(Throwable root) {
        if (root instanceof NoClassDefFoundError || root instanceof ClassNotFoundException) {
            return "该源缺少依赖类，本构建不支持（需要对应源包 / jar）";
        }
        if (root instanceof UnsatisfiedLinkError) {
            return "该源依赖的原生库不被本设备支持";
        }
        if (root instanceof NullPointerException) {
            return "该源初始化失败（缺少宿主上下文或配置为空）";
        }
        if (root instanceof org.json.JSONException) {
            return "源站返回的数据格式异常";
        }
        if (root instanceof java.net.SocketTimeoutException
                || root instanceof java.util.concurrent.TimeoutException) {
            return "源站超时，请稍后重试";
        }
        if (root instanceof java.net.UnknownHostException
                || root instanceof java.net.ConnectException) {
            return "源站连不上（域名解析或连接失败）";
        }
        if (root instanceof OutOfMemoryError) return "内容过大，后端内存不足";
        return null;
    }

    /**
     * 站点实例化失败 → 一行可分类的描述。
     *
     * <p>前缀 `cannot load spider` 是给 {@code HealthRoutes.classify} 看的：
     * 它把这个字样归到 unsupported（环境不支持），而不是当成源站故障累计。
     */
    private static String loadFailureChain(String site, Throwable t) {
        return "cannot load spider " + site + ": " + describeError(t);
    }

    /**
     * 从异常链里抠出"缺的是哪个类"，抠不到返回空串。
     *
     * <p>2026-11-11 实测：171 个源里 58 个是 jar 依赖了当前构建没有的类
     * （`com.github.catvod.spider.DexNative`、`com.thegrizzlylabs.sardineandroid.Sardine`）。
     * 用户看到的必须是一句能行动的话（"缺少 X"），而不是 500。
     */
    private static String missingClassOf(Throwable t) {
        Throwable c = t;
        int depth = 0;
        while (c != null && depth++ < 8) {
            String m = c.getMessage();
            if (m != null) {
                int i = m.indexOf("Failed resolution of: L");
                if (i >= 0) {
                    String s = m.substring(i + "Failed resolution of: L".length());
                    int j = s.indexOf(';');
                    if (j > 0) return s.substring(0, j).replace('/', '.');
                }
                int q = m.indexOf("Didn't find class \"");
                if (q >= 0) {
                    String s = m.substring(q + "Didn't find class \"".length());
                    int j = s.indexOf('"');
                    if (j > 0) return s.substring(0, j);
                }
                if (c instanceof NoClassDefFoundError) {
                    String s = m.trim();
                    // NoClassDefFoundError 的消息就是类名（可能带 "Failed resolution of:"）
                    if (s.startsWith("com.") || s.startsWith("android.")
                            || s.startsWith("kotlin.") || s.startsWith("org.")) {
                        int sp = s.indexOf(' ');
                        return sp > 0 ? s.substring(0, sp) : s;
                    }
                }
            }
            c = c.getCause();
        }
        return "";
    }

    /** 取多行文本的第一行（压栈信息不该进健康表）。 */
    private static String firstLine(String s) {
        if (s == null) return "";
        int i = s.indexOf('\n');
        String t = i < 0 ? s : s.substring(0, i);
        return t.length() > 300 ? t.substring(0, 300) : t;
    }

    // ---------------------------------------------------------------- 源健康

    /**
     * 单个源的健康状态。
     *
     * <p>判定用**连续失败数**而不是成功率：源站经常"抽风三分钟"，用累计成功率
     * 会把偶发恢复的源永久标灰；连续 3 次失败才降级，任意一次成功立即恢复。
     *
     * <p>只放在内存里、只在状态**翻转**时落盘：健康是过程数据，每次调用都写盘
     * 会让一次搜索产生几十次 IO，收益却只有"重启不丢"这一点点。
     */


    /** 自动降级的源在聚合里被跳过的时间窗；过了窗口给一次自愈机会。 */
    /**
     * 主动探活的单站超时。
     *
     * <p>比搜索的总预算短得多：探活回答的是"这个源现在还能不能用"，
     * 8 秒还不回话的源对交互式搜索已经没有意义，再等只会让探活整页转圈。
     */
    private static final long PROBE_SITE_TIMEOUT_MS = routes.HealthRoutes.PROBE_SITE_TIMEOUT_MS;

    private static routes.HealthRoutes.SiteHealth healthOf(String site) {
        return routes.HealthRoutes.healthOf(site);
    }

    private static void recordHealth(String site, boolean success, long costMs, String error) {
        // ★ 必须走带 costMs 的重载：那个重载才做错误分类（unsupported / timeout / dns / tls）。
        //   早先这里调的是 3 参版本，导致 costMs 与 error 全被丢掉 ——
        //   表现就是 jsRuntime 未配置这类环境问题仍然按"源站失败"累计 streak。
        routes.HealthRoutes.record(site, success, error, costMs);
    }

    private static boolean isSiteSkipped(String site) {
        return routes.HealthRoutes.isSkipped(site);
    }

    private static void setSiteDisabled(String site, boolean disabled) {
        routes.HealthRoutes.setDisabled(site, disabled);
    }

    private static String healthStateJson() {
        return routes.HealthRoutes.stateJson();
    }

    private static File healthFile() {
        return core.DataPaths.file("site-health.json");
    }


    /** 启动时读回，避免重启后所有灰源又变亮（用户会以为"好了"）。 */
    private static void loadHealth() {
        routes.HealthRoutes.load();
    }

    /**
     * `POST /api/health/probe` —— 主动探活。
     *
     * <p>body（都可省略）：{@code {"sites":["A","B"]}} 只探指定的站，
     * 省略则探整张站点表。返回 {@code {"results":[{site,ok,ms,error}],"probed":n}}。
     *
     * <p><b>为什么用 home 而不是 search</b>：home 不带关键词，多数源走的是
     * 首页固定接口，比 search 少一次站内查询、也不会被搜索限流打到。
     * 代价是 home 覆盖度不如 search——个别源没实现 homeContent 会返回空结构，
     * 这里按失败记（与 recordHealth 的"空即失败"口径一致）。
     *
     * <p>结果直接写回 site-health.json：探活的价值就是让健康表反映"现在"，
     * 只回给前端而不落盘的话，用户探完看列表还是旧状态。
     */
    private static String probeSites(String body) throws Exception {
        JSONObject req = body == null || body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
        JSONArray reqSites = req.optJSONArray("sites");
        List<String> targets = new ArrayList<>();
        if (reqSites != null) {
            for (int i = 0; i < reqSites.length(); i++) {
                String s = reqSites.optString(i, "");
                if (!s.isEmpty()) targets.add(s);
            }
        } else {
            synchronized (SITES) {
                targets.addAll(SITES.keySet());
            }
        }
        // 隐私源锁定期间不参与主动探活（显式点名也一样）。
        removeHiddenSites(targets);

        java.util.concurrent.CompletionService<JSONObject> done =
                new java.util.concurrent.ExecutorCompletionService<>(FANOUT);
        // 探活并发上限。FANOUT 是 cached 池，不限并发的话 270 个站会同时
        // 起 270 个探测线程（每个还要再套一层超时线程），在 TV/小机器上直接 OOM。
        // 24 是"一屏几十个源能在 8 秒内探完"与"线程数可控"的折中。
        java.util.concurrent.Semaphore gate = new java.util.concurrent.Semaphore(24);
        List<java.util.concurrent.Future<JSONObject>> futures = new ArrayList<>();
        for (String site : targets) {
            futures.add(done.submit(() -> {
                try {
                    gate.acquire();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return new JSONObject().put("site", site).put("ok", false)
                            .put("ms", 0).put("error", "interrupted");
                }
                try {
                    JSONObject r = probeOne(site);
                    /*
                     * Guard 站首次调用要解密 + 远程初始化（实测 AiNew 系 30s+），
                     * 8 秒探活必然超时；但那次调用已经把它们热起来了，紧接着
                     * 用长超时再试一次通常 1~3 秒就有结果。只对超时重试，
                     * 快速失败的站不会被拖慢。
                     */
                    if (!r.optBoolean("ok") && "timeout".equals(r.optString("error"))) {
                        JSONObject again = probeOne(site, 25_000L);
                        if (again.optBoolean("ok")) return again;
                    }
                    return r;
                } finally {
                    gate.release();
                }
            }));
        }
        JSONArray results = new JSONArray();
        // 没有总预算之外的第二道超时：单站已经被 routes.HealthRoutes.PROBE_SITE_TIMEOUT_MS 卡住，
        // 池是 cached 的，最坏情况是 N 个线程各等 8 秒后一起回来。
        for (int i = 0; i < futures.size(); i++) {
            try {
                results.put(done.take().get());
            } catch (Exception ignored) {
            }
        }
        return new JSONObject().put("ok", true)
                .put("probed", results.length())
                .put("results", results)
                .toString();
    }

    /** 探一个站。所有异常都折成 ok=false，不让单站拖垮整批。 */
    private static JSONObject probeOne(String site) {
        return probeOne(site, routes.HealthRoutes.PROBE_SITE_TIMEOUT_MS);
    }

    private static JSONObject probeOne(String site, long timeoutMs) {
        JSONObject r = new JSONObject();
        long t0 = System.currentTimeMillis();
        String error = "";
        boolean okFlag = false;
        try {
            // 单独起线程 + Future.get(timeout)：spider 内部没有统一超时约束
            // （搜索那边也是这么处理的），不套一层的话卡在 socket 读上的源
            // 会让整批探活永远不返回。
            java.util.concurrent.FutureTask<String> ft =
                    new java.util.concurrent.FutureTask<>(() -> call(site, "home", "{}"));
            Thread th = new Thread(ft, "probe-" + site);
            th.setDaemon(true);
            th.start();
            String out = ft.get(timeoutMs, TimeUnit.MILLISECONDS);
            okFlag = out != null && !out.trim().isEmpty() && !isErrorPayload(out);
            if (!okFlag) error = "empty or error payload";
            /*
             * 采集站/Guard 站把网络失败都吞成 {"list":[]}，只看载荷会把
             * "域名根本解析不了"判成正常。出站记录里有本次探活期间的新失败
             * （dns/refused/tls/timeout）就以它为准。
             */
            String[] hp = core.EgressStats.hostPort(API.get(site));
            if (hp != null) {
                long failedAt = core.EgressStats.lastAt(hp[0], Integer.parseInt(hp[1]));
                if (failedAt >= t0) {
                    okFlag = false;
                    String kind = core.EgressStats.lastKind(hp[0], Integer.parseInt(hp[1]));
                    if (kind != null && !kind.isEmpty()) error = kind;
                }
            }
        } catch (java.util.concurrent.TimeoutException te) {
            error = "timeout";
            // 超时也要让健康表知道：call() 自己还没返回，recordHealth 不会记这笔
            recordHealth(site, false, timeoutMs, "timeout");
        } catch (java.util.concurrent.ExecutionException ee) {
            // FutureTask.get() 把 call() 抛的异常包一层，展开才有诊断价值：
            // 只回 "ExecutionException" 的话，前端的源列表里每个坏源都长得一样。
            // 继续往下剥 shell：反射调用失败会套 InvocationTargetException，
            // 真正的原因（NPE / 连接超时）在再下一层。
            Throwable cause = ee.getCause() == null ? ee : ee.getCause();
            int guard = 0;
            while (cause.getCause() != null && guard++ < 5
                    && (cause instanceof java.lang.reflect.InvocationTargetException
                    || cause instanceof RuntimeException)) {
                cause = cause.getCause();
            }
            error = cause.getClass().getSimpleName()
                    + (cause.getMessage() == null ? "" : ": " + cause.getMessage());
        } catch (Exception e) {
            error = e.getClass().getSimpleName();
        }
        long ms = System.currentTimeMillis() - t0;
        try {
            r.put("site", site);
            r.put("ok", okFlag);
            r.put("ms", ms);
            r.put("error", okFlag ? "" : error);
            r.put("diagnosis", okFlag ? core.SourceDiag.OK : core.SourceDiag.of(error));
            r.put("diagnosisText", okFlag ? core.SourceDiag.text(core.SourceDiag.OK)
                    : core.SourceDiag.text(core.SourceDiag.of(error)));
        } catch (Exception ignored) {
        }
        try {
            capCache(PROBE_DIAG, 2048);
            PROBE_DIAG.put(site, okFlag ? core.SourceDiag.OK : core.SourceDiag.of(error));
            // 同时落盘：重启后 PROBE_DIAG 清空，靠 lastError 仍能算出归因
            // 不要把 "empty or error payload" 这种泛化结论写进去：它会覆盖掉
            // call() 记下的更具体原因（如 "unknown action: live"），把 unsupported 冲成 empty。
            if (!okFlag && !error.isEmpty() && !error.contains("empty or error payload")) {
                routes.HealthRoutes.noteProbe(site, error);
            }
        } catch (Throwable ignored) {
        }
        return r;
    }

    /**
     * `POST /api/health/degrade` —— 手动降权 / 恢复。
     *
     * <p>body：{@code {"site":"AppQi","disabled":true}}；也接受
     * {@code {"sites":["A","B"],"disabled":true}} 批量。返回
     * {@code {"ok":true,"updated":["A"],"unknown":["X"],"state":{...healthState}}。
     *
     * <p>{@code disabled=false} 同时清掉自动降级状态：用户点"恢复"要的是
     * "立刻再试一次"，而不是"解除锁定后再等 30 分钟窗口过去"。
     */
    private static void handleHealthDegrade(HttpExchange ex) throws Exception {
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, "{\"code\":-1,\"msg\":\"POST only\"}");
            return;
        }
        String body = read(ex.getRequestBody());
        JSONObject in;
        try {
            in = body == null || body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
        } catch (Exception e) {
            sendJson(ex, 400, new JSONObject().put("code", -1)
                    .put("msg", "bad json: " + e).toString());
            return;
        }
        boolean disabled = in.optBoolean("disabled", false);
        List<String> sites = new ArrayList<>();
        String one = trimToEmpty(in.optString("site", ""));
        if (!one.isEmpty()) sites.add(one);
        JSONArray arr = in.optJSONArray("sites");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                String s = trimToEmpty(arr.optString(i, ""));
                if (!s.isEmpty() && !sites.contains(s)) sites.add(s);
            }
        }
        if (sites.isEmpty()) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"site or sites required\"}");
            return;
        }
        JSONArray updated = new JSONArray();
        JSONArray unknown = new JSONArray();
        for (String s : sites) {
            // 只接受站点表里真实存在的 key：拼错的 key 会被写进 site-health.json
            // 变成一条永远没人读的垃圾记录，且前端会以为"设置成功了"。
            boolean known;
            synchronized (SITES) {
                known = SITES.containsKey(s);
            }
            if (!known) {
                unknown.put(s);
                continue;
            }
            setSiteDisabled(s, disabled);
            updated.put(s);
        }
        sendJson(ex, 200, new JSONObject().put("ok", true)
                .put("disabled", disabled)
                .put("updated", updated)
                .put("unknown", unknown)
                .put("state", new JSONObject(healthStateJson())).toString());
    }

    /** 直播聚合的总预算：和搜索一样，不能让一个卡死的源拖住整个页面。 */
    private static final long LIVE_TOTAL_TIMEOUT_MS = 12_000;

    /**
     * POST /api/live/observe —— 客户端直播实测观测落盘（探活覆盖层）。
     *
     * <p>消费方是本机 tv-sources 探活管线（scripts/probe-live.py）：play_ok
     * 视为强正信号（7 天内对该条 URL 免 ffprobe 复测）、play_fail 连续 ≥2 次
     * 才降级、src_fetch 只证明上游可达。CI 链拿不到本机观测属预期。
     *
     * <p>落盘形态：{DataPaths.root}/observe/live-YYYYMM.ndjson，每行一条 JSON，
     * 与 core.TraceStore 的 ndjson 落盘同构——观测的价值在事件流，直接追加，
     * 崩溃只丢最后几条。
     *
     * <p>红线：文件含完整线路 URL，只落数据目录，绝不进任何 git 产物；
     * 报告侧只许出现域名级摘要。逐条挑白名单字段、截断超长串、限 100 条/次，
     * 防异常客户端把文件刷爆。
     */
    private static String liveObserveIngest(String body) {
        JSONObject resp = new JSONObject();
        try {
            JSONArray items = body == null || body.trim().isEmpty()
                    ? null : new JSONObject(body).optJSONArray("items");
            int n = items == null ? 0 : Math.min(items.length(), 100);
            if (n == 0) {
                resp.put("ok", true).put("accepted", 0);
                return resp.toString();
            }
            String month = new java.text.SimpleDateFormat("yyyyMM", Locale.US).format(new java.util.Date());
            java.io.File dir = core.DataPaths.dir("observe").toFile();
            if (!dir.exists() && !dir.mkdirs()) {
                resp.put("ok", false).put("msg", "observe dir unavailable");
                return resp.toString();
            }
            StringBuilder sb = new StringBuilder();
            int accepted = 0;
            for (int i = 0; i < n; i++) {
                JSONObject it = items.optJSONObject(i);
                if (it == null) continue;
                String sig = it.optString("sig", "");
                // sig 不在枚举里的整条丢弃（消费方按枚举解析）
                if (!"play_ok".equals(sig) && !"play_fail".equals(sig) && !"src_fetch".equals(sig)) continue;
                JSONObject line = new JSONObject();
                line.put("v", 1);
                line.put("ts", System.currentTimeMillis());
                line.put("sig", sig);
                String url = it.optString("url", "");
                if (url.length() > 2048) url = url.substring(0, 2048);
                line.put("url", url);
                for (String k : new String[]{"nkey", "chName", "src", "host", "failCode"}) {
                    String v = it.optString(k, "");
                    if (!v.isEmpty()) line.put(k, v.length() > 256 ? v.substring(0, 256) : v);
                }
                for (String k : new String[]{"ok", "line", "lineTotal", "chCount", "firstFrameMs"}) {
                    Object v = it.opt(k);
                    if (v instanceof Number || v instanceof Boolean) line.put(k, v);
                }
                sb.append(line).append('\n');
                accepted++;
            }
            if (accepted > 0) {
                java.nio.file.Files.write(
                        java.nio.file.Path.of(dir.getAbsolutePath(), "live-" + month + ".ndjson"),
                        sb.toString().getBytes(StandardCharsets.UTF_8),
                        java.nio.file.StandardOpenOption.CREATE,
                        java.nio.file.StandardOpenOption.APPEND);
            }
            resp.put("ok", true).put("accepted", accepted);
            return resp.toString();
        } catch (Exception e) {
            // org.json 的 JSONException 是受检异常：catch 里再 put 会逃逸，
            // 这里嵌一层，连 put 都失败时退回字面量（观测丢一批没关系）。
            try {
                String msg = e.getMessage() == null ? "ingest failed" : e.getMessage();
                if (msg.length() > 200) msg = msg.substring(0, 200);
                return new JSONObject().put("ok", false).put("msg", msg).toString();
            } catch (Exception ignore) {
                return "{\"ok\":false,\"msg\":\"ingest failed\"}";
            }
        }
    }

    /**
     * `POST /api/live` —— 聚合所有站点的直播频道。
     *
     * <p>返回：
     * <pre>
     * {
     *   "groups":  [{"site":"Xxx","site_name":"…","group":"央视","channels":[{"name":"CCTV1","urls":["…"]}]}],
     *   "playlists": [{"name":"…","count":42}],
     *   "tried": 55, "failed": 12
     * }
     * </pre>
     *
     * <p>`channels[].urls` 里可能带 `$备用名` 后缀——这是 CatVod 的写法，
     * 原样透传，前端按 `$` 拆成"同一频道的多条线路"。
     *
     * <p>只调 `liveContent`，**不解析 m3u 播放列表**：播放列表是
     * `config.lives` 里的直连地址，属于另一条链路（Phase 2），
     * 混进来会让这个端点的语义变模糊。
     */
    private static String liveAll(String body) throws Exception {
        JSONObject req = body == null || body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
        JSONArray reqSites = req.optJSONArray("sites");
        List<String> targets = new ArrayList<>();
        if (reqSites != null) {
            for (int i = 0; i < reqSites.length(); i++) targets.add(reqSites.optString(i, ""));
        } else {
            synchronized (SITES) {
                targets.addAll(SITES.keySet());
            }
            List<String> alive = new ArrayList<>();
            for (String s : targets) {
                // 与搜索共用同一判定（手动停用 / 环境不支持）。见 HealthRoutes.isSkipped。
                if (isSiteSkipped(s)) continue;
                /*
                 * 脚本运行时只实现 home/category/search/detail/play/proxy，
                 * 调 live 一律返回 "unknown action" → 只能计入 failed，还白烧 12s 预算。
                 * 显式传 sites 时仍按调用方要求尝试。
                 */
                if (isScriptApi(API.get(s))) continue;
                alive.add(s);
            }
            if (!alive.isEmpty()) targets = alive;
        }
        // 隐私源锁定期间不参与直播聚合（与搜索同口径）。
        removeHiddenSites(targets);
        String url5 = req.optString("url", ""); // 部分源用 lives 表的地址
        String liveUrl = url5;
        if (liveUrl.isEmpty()) {
            JSONArray lives = livesWithBuiltin();
            for (int i = 0; i < lives.length(); i++) {
                JSONObject l = lives.optJSONObject(i);
                if (l != null && !l.optString("url", "").isEmpty()) {
                    liveUrl = l.optString("url", "");
                    break;
                }
            }
        }

        JSONArray groups = new JSONArray();
        final String arg = liveUrl;
        java.util.concurrent.CompletionService<String> done =
                new java.util.concurrent.ExecutorCompletionService<>(FANOUT);
        Map<java.util.concurrent.Future<String>, String> owner = new HashMap<>();
        for (String site : targets) {
            java.util.concurrent.Future<String> f = done.submit(() -> {
                try {
                    return call(site, "live", new JSONObject().put("url", arg).toString());
                } catch (Throwable t) {
                    return "";
                }
            });
            owner.put(f, site);
        }
        long deadline = System.currentTimeMillis() + LIVE_TOTAL_TIMEOUT_MS;
        int remaining = owner.size();
        int failed = 0;
        while (remaining-- > 0) {
            long left = deadline - System.currentTimeMillis();
            if (left <= 0) break;
            java.util.concurrent.Future<String> f;
            try {
                f = done.poll(left, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
            if (f == null) break;
            String site = owner.get(f);
            String raw;
            try {
                raw = f.get();
            } catch (Exception e) {
                failed++;
                continue;
            }
            if (raw == null || raw.trim().isEmpty() || "[]".equals(raw.trim())) {
                failed++;
                continue;
            }
            try {
                JSONArray arr = new JSONArray(raw);
                String siteName = SITES.getOrDefault(site, site);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject g = arr.optJSONObject(i);
                    if (g == null) continue;
                    JSONArray channels = g.optJSONArray("channel");
                    if (channels == null) channels = g.optJSONArray("channels");
                    if (channels == null || channels.length() == 0) continue;
                    groups.put(new JSONObject()
                            .put("site", site)
                            .put("site_name", siteName)
                            .put("group", g.optString("name", g.optString("group", "未分组")))
                            .put("channels", channels));
                }
            } catch (Exception ignore) {
                failed++;
            }
        }
        JSONObject out = new JSONObject();
        out.put("groups", groups);
        out.put("tried", targets.size());
        out.put("failed", failed);
        // config.lives 的直连播放列表：生态里直播的主力形态，前端据此列出可点的列表
        JSONArray playlists = new JSONArray();
        JSONArray lives = livesWithBuiltin();
        for (int i = 0; i < lives.length(); i++) {
            JSONObject l = lives.optJSONObject(i);
            if (l == null) continue;
            String u = l.optString("url", "");
            if (u.isEmpty()) continue;
            playlists.put(new JSONObject()
                    .put("name", l.optString("name", "直播源 " + (i + 1)))
                    .put("url", u));
        }
        out.put("playlists", playlists);
        return out.toString();
    }

    /**
     * `/api/lives` —— 直播源（{@code config.lives} 表）的增删查。
     *
     * <pre>
     * GET              → {ok, lives:[{name,url}]}
     * POST  {name,url,verify?} → 添加（同 url 已存在时只更新名字）
     * DELETE {url}     → 删除该 url 的全部条目
     * </pre>
     *
     * <p>只动 lives 表，**不碰 sites**。这正是它存在的意义：原来想加一条
     * 直播源，唯一的路是导入一份带 lives 的完整配置，代价是整张站点表被换掉。
     *
     * <p>{@code verify:true} 时先真拉一遍再写；失败就不写并回原因。默认不校验 ——
     * "现在打不开"不等于"以后都打不开"（源站临时维护很常见），强制校验会把
     * 用户挡在门外，而直播源本来就该允许先存着。
     */
    // ---------------------------------------------------------------- 出站体检

    /** 最近一次出站体检结果（GET /api/egress 回给 UI，省得前端自己存）。 */
    private static volatile JSONObject lastEgressAudit;

    /**
     * 从当前配置里提取需要探活的目标：站点 api（http/https）+ 直播源 url。
     *
     * <p>只收**配置里写明的 URL**：
     * <ul>
     *   <li>jar 站的 api 是 {@code csp_Xxx}，真实域名在 jar 里，这里看不到 ——
     *       这类站的失败靠 {@link core.EgressStats} 的运行时画像补；</li>
     *   <li>不解析 ext 里的子 URL：形状太杂（对象/数组/转义），v1 不做猜测。</li>
     * </ul>
     */
    private static JSONArray egressTargets(boolean resolvePools) {
        Map<String, JSONObject> map = new LinkedHashMap<>();
        JSONArray extPoolSites = new JSONArray();
        try {
            JSONObject cfg = core.ConfigFetch.configTables();
            JSONArray sites = cfg.optJSONArray("sites");
            if (sites != null) {
                for (int i = 0; i < sites.length(); i++) {
                    JSONObject s = sites.optJSONObject(i);
                    if (s == null) continue;
                    String api = s.optString("api", "").trim();
                    String name = s.optString("name", s.optString("key", ""));
                    String key = s.optString("key", name);
                    addEgressTarget(map, api, "站点 " + name, "api", key);
                    /*
                     * ext 是站点初始化参数，形状很杂：字符串、JSON 对象、数组。
                     * 肥猫系的真实 API 地址就在 ext 指向的域名池里（2026-12-03
                     * 解包确认：jar 里只有路径，host 由池子第一行下发）。
                     * 递归取 http(s)，只用于探活，不解释业务含义。
                     */
                    java.util.List<String> extUrls = new java.util.ArrayList<>();
                    collectHttpUrls(s.opt("ext"), extUrls, 0);
                    for (String u : extUrls) {
                        if (isMediaUrl(u)) continue;
                        addEgressTarget(map, u, "ext 站点 " + name, "ext", key);
                        if (resolvePools) extPoolSites.put(new JSONObject()
                                .put("url", u).put("site", key).put("name", name));
                    }
                }
            }
            JSONArray lives = livesWithBuiltin();
            for (int i = 0; i < lives.length(); i++) {
                JSONObject l = lives.optJSONObject(i);
                if (l == null) continue;
                addEgressTarget(map, l.optString("url", ""), "直播 " + l.optString("name", ""), "live", "");
            }
            // jar 站（csp_*）的真实域名藏在 spider jar 里，配置上看不到——
            // 肥猫这类配置导入后探活几乎为空（2026-12-03 用户追问"怎么只有 4 个"）。
            addSpiderJarTargets(map);
            if (resolvePools) resolveExtPools(extPoolSites, map);
        } catch (Throwable t) {
            System.out.println("[egress] targets failed: " + t);
        }
        JSONArray out = new JSONArray();
        for (JSONObject o : map.values()) out.put(o);
        return out;
    }

    /**
     * 从 ext 里递归提取 http(s) URL。
     *
     * <p>不解析语义、不猜字段名：ext 在猫窝眼里一直是黑盒，这里只做"找地址"。
     * 深度限制 3 层，防异常 JSON 递归；网盘分享链接跳过（它们不是源 API，
     * 拿去探活只会制造噪声）。
     */
    private static void collectHttpUrls(Object v, java.util.List<String> out, int depth) {
        if (v == null || depth > 3 || out.size() >= 24) return;
        if (v instanceof String) {
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("https?://[^\\s\"'<>|\\\\]+")
                    .matcher((String) v);
            while (m.find() && out.size() < 24) {
                String u = m.group().replaceAll("[,.;)\\]}]+$", "");
                if (isShareLink(u)) continue;
                if (!out.contains(u)) out.add(u);
            }
            return;
        }
        if (v instanceof JSONObject) {
            JSONObject o = (JSONObject) v;
            java.util.Iterator<String> it = o.keys();
            while (it.hasNext() && out.size() < 24) collectHttpUrls(o.opt(it.next()), out, depth + 1);
            return;
        }
        if (v instanceof JSONArray) {
            JSONArray a = (JSONArray) v;
            for (int i = 0; i < a.length() && out.size() < 24; i++) {
                collectHttpUrls(a.opt(i), out, depth + 1);
            }
        }
    }

    private static boolean isShareLink(String url) {
        String u = url == null ? "" : url.toLowerCase(java.util.Locale.ROOT);
        return u.contains("pan.quark.cn/s/") || u.contains("pan.baidu.com/s/")
                || u.contains("aliyundrive.com/s/") || u.contains("alipan.com/s/");
    }

    /**
     * 解析 ext 指向的域名池：GET 一次，取第一行当 base。
     *
     * <p>为什么值得发这一次请求：肥猫的 ext 是
     * {@code https://.../lyjszx.txt|key}，池子第一行才是真正的
     * {@code http://43.248.117.94:7788}。不解析池子，出站检测永远只能看到
     * 443/80，看不到用户实际要放行的非常规端口（2026-12-03 .34 实测）。
     *
     * <p>只对 ext 里的 URL 发 GET，最多 12 个、并发 4、单个 2.5s，结果缓存 5 分钟。
     */
    private static void resolveExtPools(JSONArray poolSites, Map<String, JSONObject> map) {
        if (poolSites == null || poolSites.length() == 0) return;
        java.util.LinkedHashMap<String, String> uniq = new java.util.LinkedHashMap<>();
        for (int i = 0; i < poolSites.length() && uniq.size() < 12; i++) {
            JSONObject o = poolSites.optJSONObject(i);
            if (o == null) continue;
            String u = o.optString("url", "");
            if (u.isEmpty() || uniq.containsKey(u)) continue;
            if (isMediaUrl(u)) continue;
            uniq.put(u, o.optString("site", ""));
        }
        if (uniq.isEmpty()) return;
        java.util.concurrent.Semaphore gate = new java.util.concurrent.Semaphore(Math.min(4, uniq.size()));
        java.util.List<java.util.concurrent.Future<?>> fs = new java.util.ArrayList<>();
        for (Map.Entry<String, String> e : uniq.entrySet()) {
            fs.add(burstRun(gate, () -> {
                JSONObject r = resolvePoolBase(e.getKey());
                if (r != null) {
                    POOL_SITE.put(e.getKey(), e.getValue() == null ? "" : e.getValue());
                    synchronized (map) {
                        addEgressTarget(map, r.optString("base", ""),
                                "池解析 " + e.getValue(), "pool", e.getValue());
                    }
                }
            }));
        }
        for (java.util.concurrent.Future<?> f : fs) {
            try {
                f.get(4, TimeUnit.SECONDS);
            } catch (Throwable ignored) {
            }
        }
    }

    private static boolean isMediaUrl(String url) {
        String u = url.toLowerCase(java.util.Locale.ROOT);
        int q = u.indexOf('?');
        if (q >= 0) u = u.substring(0, q);
        return u.endsWith(".png") || u.endsWith(".jpg") || u.endsWith(".jpeg")
                || u.endsWith(".webp") || u.endsWith(".gif") || u.endsWith(".svg")
                || u.endsWith(".mp4") || u.endsWith(".m3u8");
    }

    private static final Map<String, long[]> POOL_CACHE = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Map<String, JSONObject> POOL_RESOLVED = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Map<String, String> POOL_SITE = new java.util.concurrent.ConcurrentHashMap<>();

    /** 池子 GET → 第一行 → host:port。失败返回 null，缓存 60s 防连点。 */
    private static JSONObject resolvePoolBase(String url) {
        long now = System.currentTimeMillis();
        long[] cached = POOL_CACHE.get(url);
        JSONObject hit = POOL_RESOLVED.get(url);
        if (cached != null && now - cached[0] < cached[1]) return hit;
        JSONObject out = null;
        java.net.HttpURLConnection c = null;
        try {
            java.net.URL u = new java.net.URL(url);
            if (!"http".equalsIgnoreCase(u.getProtocol()) && !"https".equalsIgnoreCase(u.getProtocol())) {
                return null;
            }
            if (u.getHost() != null && ("127.0.0.1".equals(u.getHost()) || "localhost".equalsIgnoreCase(u.getHost()))) {
                return null;
            }
            c = (java.net.HttpURLConnection) u.openConnection();
            c.setConnectTimeout(2500);
            c.setReadTimeout(2500);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("Accept-Encoding", "identity");
            c.setRequestProperty("User-Agent", "tv-egress/1");
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) return null;
            byte[] buf = new byte[4096];
            int n = 0;
            try (java.io.InputStream in = c.getInputStream()) {
                int off = 0;
                while (off < buf.length) {
                    int r = in.read(buf, off, buf.length - off);
                    if (r < 0) break;
                    off += r;
                }
                n = off;
            }
            String text = new String(buf, 0, n, StandardCharsets.UTF_8);
            String first = "";
            for (String line : text.split("\\r?\\n")) {
                String s = line.trim().replaceAll("^[\"'`]+|[\"'`]+$", "");
                if (!s.isEmpty()) {
                    first = s;
                    break;
                }
            }
            if (first.isEmpty()) return null;
            if (!first.startsWith("http://") && !first.startsWith("https://")) first = "http://" + first;
            String[] hp = core.EgressStats.hostPort(first);
            if (hp == null) return null;
            out = new JSONObject()
                    .put("url", url)
                    .put("base", first)
                    .put("host", hp[0])
                    .put("port", Integer.parseInt(hp[1]))
                    .put("at", now);
            POOL_RESOLVED.put(url, out);
        } catch (Throwable ignored) {
            out = null;
        } finally {
            if (c != null) c.disconnect();
        }
        POOL_CACHE.put(url, new long[]{now, out == null ? 60_000L : 300_000L});
        return out;
    }

    /**
     * 扫 spider jar 字节里的 URL 常量，把 jar 站真正要连的 host:port 提出来。
     *
     * <p>类文件的字符串常量是原文存储，正则扫就能拿到；提取结果只用于探活与
     * 提示，不会改变站点行为。budget 限制单次提取总数，防止极端包把探活拖爆。
     */
    private static void addSpiderJarTargets(Map<String, JSONObject> map) {
        java.nio.file.Path jarDir = core.DataPaths.dir("jars");
        java.util.ArrayList<java.io.File> jarList = new java.util.ArrayList<>();
        if (jarDir != null) {
            java.io.File[] all = jarDir.toFile().listFiles();
            if (all != null) {
                for (java.io.File f : all) {
                    // spider jar 两种形态都要扫：dex 原包（字符串在 classes.dex 里）、
                    // Dex2Jvm 转出的 class 形态（converted/ 下）
                    if (f.isFile() && f.getName().toLowerCase().endsWith(".jar")) jarList.add(f);
                }
                java.io.File conv = new java.io.File(jarDir.toFile(), "converted");
                java.io.File[] cv = conv.listFiles();
                if (cv != null) {
                    for (java.io.File f : cv) {
                        if (f.isFile() && f.getName().toLowerCase().endsWith(".jar")) jarList.add(f);
                    }
                }
            }
        }
        if (jarList.isEmpty()) return;
        java.util.regex.Pattern urlPattern =
                java.util.regex.Pattern.compile("https?://[A-Za-z0-9.\\-_~]+(?::\\d{1,5})?");
        int budget = 48;
        for (java.io.File j : jarList) {
            try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(j)) {
                java.util.Enumeration<? extends java.util.zip.ZipEntry> en = zf.entries();
                while (en.hasMoreElements() && budget > 0) {
                    java.util.zip.ZipEntry ze = en.nextElement();
                    // dex jar 一条 classes.dex 装着全部字符串常量，不能按 .class 过滤
                    if (ze.isDirectory()) continue;
                    if (ze.getSize() > 12L * 1024 * 1024) continue;
                    byte[] b = zf.getInputStream(ze).readAllBytes();
                    java.util.regex.Matcher m =
                            urlPattern.matcher(new String(b, StandardCharsets.ISO_8859_1));
                    while (m.find() && budget > 0) {
                        int before = map.size();
                        addEgressTarget(map, m.group(), "jar 站点包", "jar", "");
                        if (map.size() > before) budget--;
                    }
                }
            } catch (Throwable t) {
                System.out.println("[egress] jar scan " + j.getName() + ": " + t);
            }
        }
    }

    private static void addEgressTarget(Map<String, JSONObject> map, String url, String ref,
                                        String source, String site) {
        String[] hp = core.EgressStats.hostPort(url);
        if (hp == null) return;
        // 127.0.0.1/::1 是"假 target"：米搜/盘搜的 ext 里就写着本地代理端口，
        // 探它只会得到 refused，对"放行出站"没有任何指导意义。
        if (hp[0].startsWith("127.") || "localhost".equalsIgnoreCase(hp[0])
                || "::1".equals(hp[0]) || "0.0.0.0".equals(hp[0])) return;
        String key = hp[0] + ":" + hp[1];
        try {
            JSONObject o = map.get(key);
            if (o == null) {
                o = new JSONObject()
                        .put("host", hp[0])
                        .put("port", Integer.parseInt(hp[1]))
                        .put("source", source == null ? "" : source)
                        .put("site", site == null ? "" : site)
                        .put("refs", new JSONArray());
                map.put(key, o);
            } else if (o.optString("source", "").isEmpty() && source != null) {
                // 同一 host:port 先由配置发现、后由 ext/池子提到：优先保留更"可归因"的来源
                o.put("source", source);
                if (site != null && !site.isEmpty()) o.put("site", site);
            }
            if (ref == null || ref.trim().isEmpty()) return;
            JSONArray refs = o.optJSONArray("refs");
            if (refs == null || refs.length() >= 4) return;
            for (int i = 0; i < refs.length(); i++) {
                if (ref.equals(refs.optString(i))) return;
            }
            refs.put(ref.trim());
        } catch (Throwable ignored) {
            /* 单条坏了不影响整表 */
        }
    }

    /** GET /api/egress：运行时失败画像 + 最近一次体检结果。 */
    private static String egressReportJson() throws Exception {
        JSONObject out = new JSONObject()
                .put("ok", true)
                .put("observed", core.EgressStats.snapshot())
                .put("pools", poolSnapshotJson());
        JSONObject last = lastEgressAudit;
        out.put("lastAudit", last == null ? JSONObject.NULL : last);
        JSONObject sc = lastSourceCheckJson();
        out.put("lastSourceCheck", sc == null ? JSONObject.NULL : sc);
        return out.toString();
    }

    private static JSONObject lastSourceCheckJson() {
        JSONObject sc = LAST_SOURCE_CHECK;
        if (sc != null) return sc;
        try {
            String s = core.DataPaths.read(SOURCE_CHECK_FILE);
            if (s != null && !s.trim().isEmpty()) {
                sc = new JSONObject(s);
                LAST_SOURCE_CHECK = sc;
            }
        } catch (Throwable ignored) {
        }
        return sc;
    }

    /** 诊断包用的出站快照：不触发网络、不写盘。 */
    private static JSONObject egressDiagnosticsJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("observed", core.EgressStats.snapshot());
            o.put("pools", poolSnapshotJson());
            o.put("lastAudit", lastEgressAudit == null ? JSONObject.NULL : lastEgressAudit);
            JSONObject sc = lastSourceCheckJson();
            o.put("lastSourceCheck", sc == null ? JSONObject.NULL : sc);
            o.put("observerAvailable", core.EgressObserver.available());
        } catch (Throwable ignored) {
        }
        return o;
    }

    private static JSONArray poolSnapshotJson() {
        JSONArray out = new JSONArray();
        try {
            for (Map.Entry<String, JSONObject> e : POOL_RESOLVED.entrySet()) {
                JSONObject o = new JSONObject(e.getValue().toString());
                o.put("site", POOL_SITE.getOrDefault(e.getKey(), ""));
                out.put(o);
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /**
     * POST /api/egress/audit：对配置里的目标做 TCP 探活。
     *
     * <p>判据是"能否建立 TCP 连接"，不做 TLS/HTTP 请求：
     * 出站防火墙拦的是端口，连不上就是连不上；HTTP 403 之类属于源站行为，
     * 混进来会让"端口被拦"的结论失真。
     *
     * <p>2 秒超时 + 12 并发：41 个源通常 20 多个唯一 host:port，
     * 最坏 2~4 秒出结果，设置页点一下不会觉得卡。
     */
    private static String egressAuditJson(String body) throws Exception {
        boolean resolvePools = true;
        try {
            if (body != null && !body.trim().isEmpty()) {
                resolvePools = new JSONObject(body).optBoolean("resolvePools", true);
            }
        } catch (Throwable ignored) {
        }
        JSONArray targets = egressTargets(resolvePools);
        List<JSONObject> results = new ArrayList<>();
        java.util.concurrent.Semaphore gate =
                new java.util.concurrent.Semaphore(Math.min(12, Math.max(2, targets.length())));
        List<Future<JSONObject>> futures = new ArrayList<>();
        for (int i = 0; i < targets.length(); i++) {
            final JSONObject t = targets.getJSONObject(i);
            futures.add(burstSubmit(gate, () -> probeEgressTarget(t)));
        }
        for (Future<JSONObject> f : futures) {
            try {
                results.add(f.get(20, TimeUnit.SECONDS));
            } catch (Throwable ignored) {
                /* 单个目标超时/异常：不拖垮整次体检 */
            }
        }
        int ok = 0, timeout = 0, refused = 0, dns = 0, other = 0;
        for (JSONObject o : results) {
            String k = o.optString("kind", "");
            if ("ok".equals(k)) ok++;
            else if ("timeout".equals(k)) timeout++;
            else if ("refused".equals(k)) refused++;
            else if ("dns".equals(k)) dns++;
            else other++;
        }
        // 疑似被拦的排最前面，用户一眼看到要放行什么
        results.sort((a, b) -> rankEgressKind(a.optString("kind", ""))
                - rankEgressKind(b.optString("kind", "")));
        JSONArray arr = new JSONArray();
        for (JSONObject o : results) arr.put(o);
        JSONObject out = new JSONObject()
                .put("ok", true)
                .put("generatedAt", System.currentTimeMillis())
                .put("total", results.size())
                .put("okCount", ok)
                .put("timeoutCount", timeout)
                .put("refusedCount", refused)
                .put("dnsCount", dns)
                .put("otherCount", other)
                .put("targets", arr)
                .put("pools", poolReportJson());
        lastEgressAudit = out;
        return out.toString();
    }

    /**
     * 池子解析结果 + 与上次记录的对比。
     *
     * <p>域名池会轮换，但 Spider 实例缓存钉住旧 base；这里只负责把
     * "池子现在指向哪、和上次比变没变"展示出来，不改运行中的实例。
     * 用户据此点「刷新源地址」才会真正重拉。
     */
    private static JSONArray poolReportJson() {
        try {
            JSONObject prev = loadPoolPrev();
            JSONArray out = new JSONArray();
            for (Map.Entry<String, JSONObject> e : POOL_RESOLVED.entrySet()) {
                JSONObject r = e.getValue();
                String site = POOL_SITE.getOrDefault(e.getKey(), "");
                String base = r.optString("base", "");
                String old = prev.optString(site, "");
                JSONObject o = new JSONObject(r.toString());
                o.put("site", site);
                o.put("prevBase", old);
                o.put("changed", !old.isEmpty() && !old.equals(base));
                out.put(o);
                if (!site.isEmpty() && !base.isEmpty()) {
                    try {
                        prev.put(site, base);
                    } catch (Throwable ignored) {
                    }
                }
            }
            savePoolPrev(prev);
            return out;
        } catch (Throwable t) {
            return new JSONArray();
        }
    }

    private static final String EGRESS_POOLS_FILE = "egress-pools.json";
    private static volatile JSONObject POOL_PREV;

    private static JSONObject loadPoolPrev() {
        JSONObject cached = POOL_PREV;
        if (cached != null) {
            try {
                return new JSONObject(cached.toString());
            } catch (Throwable ignored) {
                return new JSONObject();
            }
        }
        JSONObject out = new JSONObject();
        try {
            String s = core.DataPaths.read(EGRESS_POOLS_FILE);
            if (s != null && !s.trim().isEmpty()) {
                JSONObject o = new JSONObject(s).optJSONObject("sites");
                if (o != null) out = o;
            }
        } catch (Throwable ignored) {
        }
        POOL_PREV = out;
        try {
            return new JSONObject(out.toString());
        } catch (Throwable ignored) {
            return new JSONObject();
        }
    }

    private static void savePoolPrev(JSONObject sites) {
        try {
            JSONObject o = new JSONObject().put("updatedAt", System.currentTimeMillis())
                    .put("sites", sites);
            core.DataPaths.write(EGRESS_POOLS_FILE, o.toString());
            POOL_PREV = new JSONObject(sites.toString());
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------- 源生命周期

    /**
     * POST /api/source/refresh：清掉 Spider 实例缓存。
     *
     * <p>不碰配置文件、不重新导入。解决的是"域名池换了地址但实例还钉着旧 base"：
     * 下次请求会重新 new + init，从而重拉池子（2026-12-03 与 Fongmi 的生命周期
     * 对比后确认：猫窝与 Fongmi 都按实例缓存，区别只是 Fongmi 冷启动才重建）。
     */
    private static String sourceRefreshJson() {
        try {
            int n = CACHE.size();
            CACHE.clear();
            int sc = core.SearchCache.clear();
            lastEgressAudit = null;
            core.LogBuffer.info("source", "刷新源地址：清空 " + n + " 个实例缓存、" + sc + " 条搜索缓存");
            return new JSONObject().put("ok", true)
                    .put("cleared", n)
                    .put("searchCleared", sc)
                    .put("at", System.currentTimeMillis())
                    .toString();
        } catch (Throwable t) {
            try {
                return new JSONObject().put("ok", false).put("msg", String.valueOf(t)).toString();
            } catch (Throwable ignored) {
                return "{\"ok\":false,\"msg\":\"refresh failed\"}";
            }
        }
    }

    /** 当前生效的源配置地址：配置里记的 _activeUrl 优先，其次导入历史第一条。 */
    private static String activeSourceUrl() {
        try {
            String u = core.ConfigFetch.configTables().optString("_activeUrl", "").trim();
            if (!u.isEmpty()) return u;
        } catch (Throwable ignored) {
        }
        JSONArray h = routes.ConfigRoutes.importHistory();
        for (int i = 0; i < h.length(); i++) {
            JSONObject e = h.optJSONObject(i);
            if (e != null) {
                String u = e.optString("url", "").trim();
                if (!u.isEmpty()) return u;
            }
        }
        return "";
    }

    private static volatile JSONObject LAST_SOURCE_CHECK;
    private static final String SOURCE_CHECK_FILE = "source-check.json";

    /**
     * 按导入流程拉一份源配置：UA 兜底、HTML→/tv 补路径、base64/图片包解码、
     * 多仓取第一个仓。检查更新必须与真实导入走同一条路，否则会出现
     * "导入能成功、检查说不是 JSON"的假阴性（2026-12-03 肥猫首页实测）。
     */
    private static JSONObject fetchSourceDoc(String url) throws Exception {
        String base = url;
        String raw = core.ConfigFetch.fetchTextAccel(base, IMPORT_TIMEOUT_MS, null);
        if (raw == null || raw.trim().isEmpty()) return null;
        if (core.ConfigFetch.looksLikeHtml(raw)) {
            String alt = core.ConfigFetch.appendTvPath(base);
            if (!alt.equals(base)) {
                String retry = core.ConfigFetch.fetchTextAccel(alt, IMPORT_TIMEOUT_MS, null);
                if (retry != null && !retry.trim().isEmpty() && !core.ConfigFetch.looksLikeHtml(retry)) {
                    raw = retry;
                    base = alt;
                }
            }
        }
        JSONObject doc = core.ConfigText.parseJsonLoose(raw);
        JSONArray urls = doc.optJSONArray("urls");
        if (urls != null && urls.length() > 0) {
            String[] first = core.ConfigFetch.repoOf(urls, 0, base);
            String innerUrl = first == null ? "" : first[1];
            if (innerUrl.isEmpty()) throw new Exception("多仓索引没有可用地址");
            String inner = core.ConfigFetch.fetchTextAccel(innerUrl, IMPORT_TIMEOUT_MS, null);
            if (inner == null || inner.trim().isEmpty()) throw new Exception("仓地址拉取失败");
            doc = core.ConfigText.parseJsonLoose(inner);
            base = innerUrl;
        }
        return new JSONObject().put("doc", doc).put("url", base);
    }

    /**
     * GET /api/source/check-update：用导入来源 URL 重拉一次配置，只 diff 不落盘。
     *
     * <p>对比 ext / api / jar / 站点增删。ext 是肥猫这类源的"域名池入口"，
     * 上游换池子时这里能看出来；jar 带 ;md5; 时 spec 变化也在这里体现。
     * 结果同时落盘，供设置页展示和定时任务复用。
     */
    private static synchronized String sourceCheckUpdateJson() {
        JSONObject out = new JSONObject();
        long now = System.currentTimeMillis();
        try {
            String url = activeSourceUrl();
            out.put("ok", false).put("url", url).put("checkedAt", now);
            if (url.isEmpty()) {
                out.put("msg", "没有可检查的源配置地址（本地文件导入无法检查）");
                saveSourceCheck(out);
                return out.toString();
            }
            JSONObject docWrap;
            try {
                docWrap = fetchSourceDoc(url);
            } catch (Throwable t) {
                out.put("msg", "拉取源配置失败：" + t.getMessage());
                saveSourceCheck(out);
                return out.toString();
            }
            if (docWrap == null) {
                out.put("msg", "拉取源配置失败（网络不可达或地址已失效）");
                saveSourceCheck(out);
                return out.toString();
            }
            JSONObject fresh = docWrap.getJSONObject("doc");
            if (fresh == null) {
                out.put("msg", "上游返回的不是 JSON 配置");
                saveSourceCheck(out);
                return out.toString();
            }
            String cfgBase = docWrap.optString("url", url);
            out.put("url", cfgBase);
            if (!fresh.has("sites")) {
                out.put("msg", "上游是多仓索引（urls），请在应用内选择仓库后再检查");
                saveSourceCheck(out);
                return out.toString();
            }
            JSONObject old = core.ConfigFetch.configTables();
            Map<String, JSONObject> aAll = sitesByKey(old);
            /*
             * 多包：只比“这个地址对应的包”的站点。
             *
             * 追加后本地 sites 是多个包的并集；直接拿整份比新包，会把其他包的
             * 站点全算成 removed，检查更新永远报“删了几十站”。
             */
            JSONObject packsCfg = old.optJSONObject("_packs");
            String checkPackId = routes.ConfigRoutes.packIdFor(cfgBase);
            JSONObject checkPack = packsCfg == null ? null : packsCfg.optJSONObject(checkPackId);
            Map<String, JSONObject> a = new LinkedHashMap<>();
            for (Map.Entry<String, JSONObject> e : aAll.entrySet()) {
                String sp = e.getValue().optString("_pack", "");
                boolean samePack = checkPack != null ? checkPackId.equals(sp) : sp.isEmpty();
                if (samePack) a.put(e.getKey(), e.getValue());
            }
            Map<String, JSONObject> b = sitesByKey(fresh);
            JSONArray extChanges = new JSONArray();
            JSONArray apiChanges = new JSONArray();
            JSONArray jarChanges = new JSONArray();
            int added = 0, removed = 0;
            for (Map.Entry<String, JSONObject> e : b.entrySet()) {
                JSONObject o = a.get(e.getKey());
                if (o == null) {
                    added++;
                    continue;
                }
                JSONObject n = e.getValue();
                String oldExt = String.valueOf(normalizeExtValue(o.opt("ext"), cfgBase));
                String newExt = String.valueOf(normalizeExtValue(n.opt("ext"), cfgBase));
                if (!oldExt.equals(newExt)) {
                    putChange(extChanges, e.getKey(), oldExt, newExt);
                }
                String oldApi = String.valueOf(normalizeExtValue(o.opt("api"), cfgBase));
                String newApi = String.valueOf(normalizeExtValue(n.opt("api"), cfgBase));
                if (!oldApi.equals(newApi)) {
                    putChange(apiChanges, e.getKey(), oldApi, newApi);
                }
                /*
                 * 追加包的普通站会被写入“下放的顶层 jar”；上游原文里这些站
                 * 没有 jar 字段。直接比会把每一站都报成 jar 变更（假阳性）。
                 * 两边都归一成“有效 jar”：站点 jar → 包顶层 spider。
                 */
                String oldJar = o.optString("jar", "");
                String newJar = n.optString("jar", "");
                if (newJar.isEmpty()) newJar = fresh.optString("spider", "");
                if (oldJar.isEmpty()) oldJar = old.optString("spider", "");
                if (!oldJar.equals(newJar)) {
                    putChange(jarChanges, e.getKey(), oldJar, newJar);
                }
            }
            for (String k : a.keySet()) {
                if (!b.containsKey(k)) removed++;
            }
            /*
             * 只比上游的 spider 字段。spiderJvm 是 JVM 导入时写的本地转换产物
             * （file:/.../converted/...），拿它跟上游比必然"变更"，是假阳性。
             */
            String oldSpider = checkPack != null
                    ? checkPack.optString("spider", "")
                    : old.optString("spider", "");
            String newSpider = fresh.optString("spider", "");
            boolean spiderChanged = !oldSpider.equals(newSpider);
            boolean tablesChanged = false;
            if (checkPack != null) {
                JSONObject pt = checkPack.optJSONObject("tables");
                for (String table : core.ConfigFetch.CONFIG_TABLES_TO_REPLACE_ON_SWITCH) {
                    JSONArray oa = pt == null ? null : pt.optJSONArray(table);
                    JSONArray na = fresh.optJSONArray(table);
                    String os = oa == null ? "[]" : oa.toString();
                    String ns = na == null ? "[]" : na.toString();
                    if (!os.equals(ns)) {
                        tablesChanged = true;
                        break;
                    }
                }
            }
            boolean update = added > 0 || removed > 0 || extChanges.length() > 0
                    || apiChanges.length() > 0 || jarChanges.length() > 0
                    || spiderChanged || tablesChanged;
            out.put("ok", true)
                    .put("updateAvailable", update)
                    .put("pack", checkPack != null ? checkPackId : "")
                    .put("tablesChanged", tablesChanged)
                    .put("added", added)
                    .put("removed", removed)
                    .put("extChanges", extChanges)
                    .put("apiChanges", apiChanges)
                    .put("jarChanges", jarChanges)
                    .put("spiderChanged", spiderChanged)
                    .put("oldSites", a.size())
                    .put("newSites", b.size());
            saveSourceCheck(out);
        } catch (Throwable t) {
            try {
                out.put("ok", false).put("msg", "检查失败：" + t);
            } catch (Throwable ignored) {
            }
            saveSourceCheck(out);
        }
        return out.toString();
    }

    private static void putChange(JSONArray arr, String key, String before, String after) {
        try {
            if (arr.length() >= 20) return;
            arr.put(new JSONObject()
                    .put("key", key)
                    .put("before", cut(before, 240))
                    .put("after", cut(after, 240)));
        } catch (Throwable ignored) {
        }
    }

    private static String cut(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }


    /**
     * ext 比对前把相对路径解析成绝对 URL。
     *
     * 导入期会把 `./js/x.js` 解析成 `http://源站/js/x.js` 再落盘；上游配置里
     * 仍是相对写法。直接字符串比对会每次检查都报"ext 变化"（2026-12-03 实测）。
     */
    private static Object normalizeExtValue(Object v, String base) {
        if (v instanceof String) {
            String s = (String) v;
            if (base != null && !base.isEmpty()
                    && (s.startsWith("./") || s.startsWith("/"))) {
                try {
                    // URI.resolve 会处理 ./ 与 ../；URL 不会，会留下 /./ 造成假变更
                    return new java.net.URI(base).resolve(s).normalize().toString();
                } catch (Throwable ignored) {
                    return s;
                }
            }
            return s;
        }
        if (v instanceof JSONArray) {
            JSONArray a = (JSONArray) v;
            JSONArray out = new JSONArray();
            for (int i = 0; i < a.length(); i++) out.put(normalizeExtValue(a.opt(i), base));
            return out;
        }
        if (v instanceof JSONObject) {
            JSONObject o = (JSONObject) v;
            JSONObject out = new JSONObject();
            java.util.Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                try {
                    out.put(k, normalizeExtValue(o.opt(k), base));
                } catch (Throwable ignored) {
                }
            }
            return out;
        }
        return v == null ? "" : v;
    }

    private static Map<String, JSONObject> sitesByKey(JSONObject cfg) {
        Map<String, JSONObject> out = new LinkedHashMap<>();
        JSONArray sites = cfg.optJSONArray("sites");
        if (sites == null) return out;
        for (int i = 0; i < sites.length(); i++) {
            JSONObject s = sites.optJSONObject(i);
            if (s == null) continue;
            String k = s.optString("key", "").trim();
            if (k.isEmpty()) k = s.optString("name", "") + "|" + s.optString("api", "");
            out.put(k, s);
        }
        return out;
    }

    private static void saveSourceCheck(JSONObject out) {
        LAST_SOURCE_CHECK = out;
        try {
            core.DataPaths.write(SOURCE_CHECK_FILE, out.toString());
        } catch (Throwable ignored) {
        }
    }

    /**
     * 定时检查源更新（默认关闭，policy: {@code sourceAutoCheck:{enabled,intervalHours}}）。
     *
     * <p>只检查、不自动应用：自动替换会冲掉本地多实例与手动改过的 ext，
     * 因此默认只把结果写进 source-check.json，前端据此提示。
     */
    private static void startSourceCheckScheduler() {
        if (!core.Jars.isJvmHost()) return;
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(90_000L);
            } catch (InterruptedException e) {
                return;
            }
            while (true) {
                try {
                    JSONObject sc = loadPolicy().optJSONObject("sourceAutoCheck");
                    if (sc != null && sc.optBoolean("enabled", false)) {
                        int hours = Math.max(1, Math.min(24 * 30, sc.optInt("intervalHours", 24)));
                        JSONObject last = LAST_SOURCE_CHECK;
                        if (last == null) {
                            try {
                                String s = core.DataPaths.read(SOURCE_CHECK_FILE);
                                if (s != null && !s.trim().isEmpty()) last = new JSONObject(s);
                            } catch (Throwable ignored) {
                            }
                        }
                        long at = last == null ? 0 : last.optLong("checkedAt", 0);
                        if (System.currentTimeMillis() - at >= hours * 3600_000L) {
                            sourceCheckUpdateJson();
                        }
                    }
                } catch (Throwable ignored) {
                }
                try {
                    Thread.sleep(30 * 60_000L);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "tv-source-check");
        t.setDaemon(true);
        t.start();
    }

    /** 排序权重：越可能"被出站拦"越靠前。 */
    private static int rankEgressKind(String kind) {
        switch (kind) {
            case "timeout": return 0;
            case "dns": return 1;
            case "unreachable": return 2;
            case "refused": return 3;
            case "tls": return 4;
            case "socket": return 5;
            case "other": return 6;
            default: return 7;   // ok
        }
    }

    /**
     * POST /api/egress/scan：逐站触发 home（可选 detail），同时观测本进程出站连接。
     *
     * <p>与 audit 的分工：audit 是"配置里写了什么"的秒级探活；scan 是"站点实际
     * 会连什么"的抽样，慢且只承诺端口并集。默认只跑 home；detail 需要先从 home
     * 结果里取第一条 vod_id。play 不放进来：解析慢、且容易触发源站风控。
     */
    private static String egressScanJson(String body) {
        JSONObject out = new JSONObject();
        java.util.concurrent.ExecutorService obsPool = null;
        try {
            JSONObject in = body == null || body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
            JSONArray actionArr = in.optJSONArray("actions");
            boolean deep = false;
            if (actionArr != null) {
                for (int i = 0; i < actionArr.length(); i++) {
                    if ("detail".equals(actionArr.optString(i, ""))) deep = true;
                }
            }
            int limit = Math.max(1, Math.min(80, in.optInt("limit", 40)));
            long perSite = Math.max(2000L, Math.min(20_000L, in.optLong("timeoutMs", 8_000L)));
            java.util.List<String> keys = implementedSiteKeys();
            if (keys.size() > limit) keys = keys.subList(0, limit);
            boolean observe = in.optBoolean("observe", true) && core.EgressObserver.available();
            java.util.concurrent.Future<JSONObject> obsFuture = null;
            if (observe) {
                obsPool = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "tv-egress-observe");
                    t.setDaemon(true);
                    return t;
                });
                long window = Math.min(15_000L, Math.max(2_000L, perSite * Math.max(1, keys.size() / 4) + 1_500L));
                obsFuture = obsPool.submit(() -> core.EgressObserver.observe(window));
            }
            java.util.concurrent.Semaphore gate = new java.util.concurrent.Semaphore(4);
            JSONArray sites = new JSONArray();
            java.util.List<java.util.concurrent.Future<JSONObject>> fs = new java.util.ArrayList<>();
            try {
                for (String k : keys) {
                    final String key = k;
                    final boolean d = deep;
                    fs.add(burstSubmit(gate, () -> scanOneSite(key, d, perSite)));
                }
                for (java.util.concurrent.Future<JSONObject> f : fs) {
                    try {
                        sites.put(f.get(perSite + 3_000L, TimeUnit.MILLISECONDS));
                    } catch (Throwable t) {
                        /* 单站超时：不拖垮整轮 */
                    }
                }
            } finally {
                // 共享 BURST_POOL，不需要 shutdownNow
            }
            int ok = 0;
            for (int i = 0; i < sites.length(); i++) {
                if (sites.optJSONObject(i) != null && sites.optJSONObject(i).optBoolean("ok", false)) ok++;
            }
            JSONObject obs = null;
            if (obsFuture != null) {
                try {
                    obs = obsFuture.get(18, TimeUnit.SECONDS);
                } catch (Throwable ignored) {
                }
            }
            out.put("ok", true)
                    .put("generatedAt", System.currentTimeMillis())
                    .put("total", sites.length())
                    .put("okCount", ok)
                    .put("deep", deep)
                    .put("observeAvailable", core.EgressObserver.available())
                    .put("sites", sites)
                    .put("observed", obs == null ? new JSONArray() : obs.optJSONArray("endpoints"));
        } catch (Throwable t) {
            try {
                out.put("ok", false).put("msg", "扫描失败：" + t);
            } catch (Throwable ignored) {
            }
        } finally {
            if (obsPool != null) obsPool.shutdownNow();
        }
        return out.toString();
    }

    /**
     * 单站扫描：home →（可选）detail。
     *
     * <p>用 {@link core.MemoryExchange} 走内部 dispatch，不经过真实网络和鉴权；
     * 站点 key 里的 {@code #} 是 URI fragment 分隔符，必须编码成 %23，
     * 否则多实例（AppQi#2）会被截成 AppQi。
     */
    private static JSONObject scanOneSite(String key, boolean deep, long timeoutMs) {
        JSONObject out = new JSONObject();
        long t0 = System.currentTimeMillis();
        try {
            out.put("key", key).put("ok", false).put("count", 0).put("detail", 0);
            String path = "/api/" + key.replace("#", "%23") + "/home";
            core.MemoryExchange home = new core.MemoryExchange(path, "GET", null);
            handleInner(home);
            JSONObject hj = home.responseJson();
            int count = 0;
            String id = "";
            if (hj != null) {
                JSONArray list = hj.optJSONArray("list");
                if (list != null) {
                    count = list.length();
                    if (count > 0) {
                        JSONObject first = list.optJSONObject(0);
                        if (first != null) id = first.optString("vod_id", "");
                    }
                }
            }
            out.put("count", count);
            if (home.responseCode() >= 400 || hj == null) {
                out.put("error", cut(home.responseText(), 160));
            }
            if (deep && !id.isEmpty()) {
                core.MemoryExchange detail = new core.MemoryExchange(
                        "/api/" + key.replace("#", "%23") + "/detail", "POST",
                        new JSONObject().put("id", id).toString());
                handleInner(detail);
                JSONObject dj = detail.responseJson();
                if (dj != null) {
                    JSONArray list = dj.optJSONArray("list");
                    out.put("detail", list == null ? 0 : list.length());
                }
            }
            out.put("ok", count > 0 || out.optInt("detail", 0) > 0);
        } catch (Throwable t) {
            try {
                out.put("error", cut(String.valueOf(t), 160));
            } catch (Throwable ignored) {
            }
        }
        try {
            out.put("ms", System.currentTimeMillis() - t0);
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static JSONObject probeEgressTarget(JSONObject t) throws Exception {
        String host = t.optString("host", "");
        int port = t.optInt("port", 0);
        long t0 = System.currentTimeMillis();
        String kind = "ok";
        String detail = "";
        java.net.Socket s = null;
        try {
            s = new java.net.Socket();
            s.connect(new java.net.InetSocketAddress(host, port), 2000);
        } catch (Throwable e) {
            kind = core.EgressStats.classify(e);
            String m = e.getMessage();
            detail = e.getClass().getSimpleName() + (m == null || m.isEmpty() ? "" : ": " + m);
        } finally {
            if (s != null) {
                try {
                    s.close();
                } catch (Exception ignored) {
                }
            }
        }
        JSONObject out = new JSONObject(t.toString())
                .put("ok", "ok".equals(kind))
                .put("kind", kind)
                .put("ms", System.currentTimeMillis() - t0);
        if (!detail.isEmpty()) out.put("detail", detail);
        return out;
    }

    private static void handleLives(HttpExchange ex) throws Exception {
        String method = ex.getRequestMethod() == null ? "" : ex.getRequestMethod().toUpperCase();
        if ("GET".equals(method) || "HEAD".equals(method)) {
            JSONArray lives = livesWithBuiltin();
            sendJson(ex, 200, new JSONObject().put("ok", true)
                    .put("lives", lives)
                    // 内置源是"表为空时才给的默认值"，前端据此标出来，
                    // 让用户知道它可以删、删了就不会再来
                    // 还没被删的内置源 URL 列表（前端据此给设置页条目打「内置」标签）。
                    // ★ 以前是 boolean（"内置源是否生效"）；内置源有两条之后
                    //   必须逐条表达，否则删了一条就分不清剩下那条还算不算内置
                    .put("builtin", builtinLiveUrls())
                    .toString());
            return;
        }

        String body = read(ex.getRequestBody());
        JSONObject in;
        try {
            in = body == null || body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
        } catch (Exception e) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"bad json body\"}");
            return;
        }
        String url = in.optString("url", "").trim();
        JSONArray lives = new JSONArray(core.ConfigFetch.tableOrEmpty(core.ConfigFetch.configTables(), "lives").toString());

        if ("DELETE".equals(method)) {
            if (url.isEmpty()) {
                sendJson(ex, 400, "{\"code\":-1,\"msg\":\"url required\"}");
                return;
            }
            /*
             * 删内置源：它是"表里没有时补的默认项"，本来可能就不在表里。
             * 用逐条禁用标记把它关掉 —— 否则用户删完，下次进来表里没有，
             * 默认值又被端上来，等于删不掉。
             *
             * 内置源有两条（Guovin / iptv-org），**必须逐条记**：
             * 用户可能只不想要其中一条。
             */
            if (isBuiltinLiveUrl(url)) {
                boolean inTable = false;
                for (int i = 0; i < lives.length(); i++) {
                    JSONObject l = lives.optJSONObject(i);
                    if (l != null && url.equals(l.optString("url", "").trim())) inTable = true;
                }
                if (!inTable) {
                    JSONObject saved = core.ConfigFetch.loadConfigSites();
                    JSONArray off = new JSONArray();
                    for (String u : disabledBuiltin()) off.put(u);
                    off.put(url);
                    saved.put("builtinLiveOff", off);
                    if (!core.DataPaths.write("config.sites.json", saved.toString())) {
                        sendJson(ex, 500, "{\"code\":-1,\"msg\":\"cannot write config.sites.json\"}");
                        return;
                    }
                    core.ConfigFetch.invalidateConfigTables();
                    sendJson(ex, 200, new JSONObject().put("ok", true).put("removed", 1)
                            .put("lives", livesWithBuiltin()).toString());
                    return;
                }
            }
            JSONArray next = new JSONArray();
            int removed = 0;
            for (int i = 0; i < lives.length(); i++) {
                JSONObject l = lives.optJSONObject(i);
                if (l != null && url.equals(l.optString("url", "").trim())) {
                    removed++;
                    continue;
                }
                if (l != null) next.put(l);
            }
            if (removed == 0) {
                sendJson(ex, 404, "{\"code\":-1,\"msg\":\"not found\"}");
                return;
            }
            /*
             * 删的是内置源时，同时写逐条禁用标记。
             * 不写的话：表里那条没了 → 表可能变空 → 下次读表时空表又补默认值
             * → 用户发现"删了又回来了"。
             */
            boolean removedBuiltin = isBuiltinLiveUrl(url);
            if (!saveLives(next, removedBuiltin ? url : null)) {
                sendJson(ex, 500, "{\"code\":-1,\"msg\":\"cannot write config.sites.json\"}");
                return;
            }
            sendJson(ex, 200, new JSONObject().put("ok", true).put("removed", removed)
                    .put("lives", livesWithBuiltin()).toString());
            return;
        }

        if (!"POST".equals(method)) {
            sendJson(ex, 405, "{\"code\":-1,\"msg\":\"GET/POST/DELETE only\"}");
            return;
        }

        /*
         * 恢复内置源：清掉逐条禁用标记，让被删的内置源重新补回列表。
         *
         * 为什么需要：内置源可以逐条删，但删掉后想找回只能手动输地址 ——
         * 而且手动加回来的不再算「内置」（`builtinLiveOff` 仍记着它）。
         * 这个分支就是"删错了能撤回"，用户不用记那些 CDN 地址。
         */
        if (in.optBoolean("resetBuiltin", false)) {
            JSONObject saved = core.ConfigFetch.loadConfigSites();
            saved.remove("builtinLiveOff");
            if (!core.DataPaths.write("config.sites.json", saved.toString())) {
                sendJson(ex, 500, "{\"code\":-1,\"msg\":\"cannot write config.sites.json\"}");
                return;
            }
            core.ConfigFetch.invalidateConfigTables();
            sendJson(ex, 200, new JSONObject().put("ok", true)
                    .put("lives", livesWithBuiltin())
                    .put("builtin", builtinLiveUrls())
                    .toString());
            return;
        }

        if (url.isEmpty()) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"url required\"}");
            return;
        }
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"url must be http(s)\"}");
            return;
        }

        // 同 url 已存在：只更新名字，不重复加（重复条目会让直播页列出两个一样的源）
        for (int i = 0; i < lives.length(); i++) {
            JSONObject l = lives.optJSONObject(i);
            if (l == null) continue;
            if (!url.equals(l.optString("url", "").trim())) continue;
            String nm = in.optString("name", "").trim();
            if (!nm.isEmpty()) l.put("name", nm);
            if (!saveLives(lives, null)) {
                sendJson(ex, 500, "{\"code\":-1,\"msg\":\"cannot write config.sites.json\"}");
                return;
            }
            sendJson(ex, 200, new JSONObject().put("ok", true).put("duplicate", true)
                    .put("lives", livesWithBuiltin())
                    .put("builtin", builtinLiveUrls())
                    .toString());
            return;
        }

        JSONObject verifyInfo = null;
        if (in.optBoolean("verify", false)) {
            verifyInfo = new JSONObject(livePlaylist(new JSONObject().put("url", url).toString()));
            int got = verifyInfo.optInt("channels", 0);
            if (!verifyInfo.optBoolean("ok", false) || got <= 0) {
                sendJson(ex, 200, new JSONObject()
                        .put("ok", false)
                        .put("verified", false)
                        .put("msg", verifyInfo.optString("msg", "列表里没有解析出频道"))
                        .toString());
                return;
            }
        }

        JSONObject entry = new JSONObject().put("url", url);
        String name = in.optString("name", "").trim();
        if (name.isEmpty()) name = hostNameOf(url);
        entry.put("name", name.isEmpty() ? ("直播源 " + (lives.length() + 1)) : name);
        lives.put(entry);
        if (!saveLives(lives, null)) {
            sendJson(ex, 500, "{\"code\":-1,\"msg\":\"cannot write config.sites.json\"}");
            return;
        }
        /*
         * ★ 必须回 livesWithBuiltin() 而不是 lives。
         *
         *   `lives` 只是**存储表**：内置源是"表里没有时补的默认项"，根本不在表里
         *   （用户删过才会留禁用标记）。早期这里回 raw lives，设置页加完一条
         *   自定义源就把两条内置源从列表里抹掉了 —— 后端数据没丢，但用户看到
         *   "内置的不显示了"，以为被覆盖。GET 一直是合并过的，所以只有 POST 后
         *   这一瞬间错位（2026-11-10 用户截图报障）。
         */
        JSONObject okOut = new JSONObject().put("ok", true).put("lives", livesWithBuiltin())
                .put("builtin", builtinLiveUrls());
        if (verifyInfo != null) {
            okOut.put("verified", true).put("channels", verifyInfo.optInt("channels", 0));
        }
        sendJson(ex, 200, okOut.toString());
    }

    /**
     * 写 lives 表并让 5 秒配置快照失效。只改这一个表，其余原样保留。
     *
     * @param disableBuiltinUrl 删的正好是某条内置源时传它的 url（记进逐条禁用
     *                          列表）；否则 null。内置源有两条，不能用一个
     *                          boolean 表示"全关"
     */
    private static boolean saveLives(JSONArray lives, String disableBuiltinUrl) {
        try {
            synchronized (IMPORT_LOCK) {
                JSONObject saved = core.ConfigFetch.loadConfigSites();
                /*
                 * 落盘前清掉空 URL 条目：列表已经不显示它们了（见 livesWithBuiltin），
                 * 留在文件里只会让用户下次导入/换端时又看到一条空白源。
                 */
                JSONArray clean = new JSONArray();
                for (int i = 0; i < lives.length(); i++) {
                    JSONObject l = lives.optJSONObject(i);
                    if (l == null) continue;
                    if (l.optString("url", "").trim().isEmpty()) continue;
                    clean.put(l);
                }
                saved.put("lives", clean);
                if (disableBuiltinUrl != null && !disableBuiltinUrl.isEmpty()) {
                    JSONArray off = new JSONArray();
                    for (String u : disabledBuiltin()) off.put(u);
                    if (!disabledBuiltin().contains(disableBuiltinUrl)) off.put(disableBuiltinUrl);
                    saved.put("builtinLiveOff", off);
                }
                if (!core.DataPaths.write("config.sites.json", saved.toString())) return false;
                core.ConfigFetch.invalidateConfigTables();
            }
            return true;
        } catch (Throwable t) {
            System.out.println("[lives] save failed: " + t);
            return false;
        }
    }

    /** 从 URL 里取主机名，给没填名字的源当默认显示名。 */
    private static String hostNameOf(String url) {
        try {
            String h = new URL(url).getHost();
            return h == null ? "" : h;
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 解析 IPTV 播放列表。
     *
     * <p>两种格式都存在，必须都认：
     * <pre>
     * #EXTM3U
     * #EXTINF:-1 tvg-name="CCTV1" group-title="央视",CCTV-1
     * http://x/live.m3u8
     *
     * 央视,#genre#
     * CCTV1,http://x/live.m3u8
     * </pre>
     *
     * <p>txt 那种"分组名,#genre#"是行业事实标准写法，M3U 的 `group-title` 是可选的——
     * 没有分组信息的频道统一落到「未分组」，不要丢。
     *
     * <p>播放列表可能放在局域网（自建 IPTV hub），所以走**宽松档** SSRF：
     * 只拒回环与链路本地，和媒体代理一致。
     */
    private static String livePlaylist(String body) {
        JSONObject out = new JSONObject();
        String url = "";
        try {
            JSONObject req = body == null || body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
            url = req.optString("url", "");
            if (url.isEmpty()) {
                out.put("ok", false).put("msg", "url required");
                return out.toString();
            }
            if (!core.UrlSafety.isSafeMediaUrl(url)) {
                out.put("ok", false).put("msg", "url not allowed");
                return out.toString();
            }
            String text;
            // 源的"新鲜度"：GitHub Pages 会给 Last-Modified，前端据此显示
            // 「更新于 X 天前」—— 实测 Guovin 那条停在 10-12（25 天前），
            // 这是死链率高的直接原因，必须在界面上能看见
            String lastModified = null;
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            try {
                c.setConnectTimeout(8_000);
                c.setReadTimeout(20_000);
                c.setRequestProperty("User-Agent", "Mozilla/5.0");
                int code = c.getResponseCode();
                if (code < 200 || code >= 300) {
                    out.put("ok", false).put("msg", "HTTP " + code);
                    return out.toString();
                }
                lastModified = c.getHeaderField("Last-Modified");
                text = read(c.getInputStream());
            } finally {
                c.disconnect();
            }
            JSONArray groups = parsePlaylist(text);
            int channels = 0;
            for (int i = 0; i < groups.length(); i++) {
                channels += groups.optJSONObject(i).optJSONArray("channels").length();
            }
            out.put("ok", true).put("groups", groups).put("channels", channels);
            if (lastModified != null && !lastModified.trim().isEmpty()) {
                out.put("updated", lastModified);
            }
            return out.toString();
        } catch (Throwable t) {
            /*
             * 失败原因要能直接指导用户：原来只回 "parse failed: <异常>"，
             * 用户分不清是源站挂了还是本机防火墙拦了出站（2026-12-03 飞牛论坛）。
             */
            String kind = core.EgressStats.classify(t);
            String[] hp = core.EgressStats.hostPort(url);
            String where = hp == null ? "" : "（" + hp[0] + ":" + hp[1] + "）";
            String msg;
            switch (kind) {
                case "timeout":
                    msg = "连接源站超时" + where
                            + "：若部署机（如飞牛）防火墙限制出站，请放行该端口后重试";
                    break;
                case "refused":
                    msg = "源站端口拒绝连接" + where + "：源站服务未启动或已下线";
                    break;
                case "dns":
                    msg = "源站域名解析失败" + where;
                    break;
                default:
                    msg = "连接源站失败" + where + "：" + t.getClass().getSimpleName();
                    break;
            }
            core.EgressStats.recordFromUrl(url, t, "直播");
            try {
                out.put("ok", false).put("msg", msg);
            } catch (Exception ignored) {
            }
            return out.toString();
        }
    }

    private static JSONArray parsePlaylist(String text) {
        JSONArray groups = new JSONArray();
        JSONObject byName = new JSONObject(); // group -> JSONObject（保存插入顺序靠数组）
        List<String> order = new ArrayList<>();
        String pendingName = null;
        String pendingGroup = null;
        try {
            // BOM / CRLF 都要吃掉，否则第一行 #EXTM3U 判断会失败。
            // 这里用 char 码点而不是转义：写转义时被工具链吃过一次，直接变成
            // 真控制字符写进字符串字面量，编译器只报"未结束的字符串文字"。
            String lf = String.valueOf((char) 10);
            String t = text.replace(String.valueOf((char) 0xFEFF), "")
                    .replace(String.valueOf((char) 13) + lf, lf)
                    .replace(String.valueOf((char) 13), lf);
            for (String rawLine : t.split(lf)) {
                String line = rawLine.trim();
                if (line.isEmpty() || line.startsWith("#EXTM3U")) continue;
                if (line.startsWith("#EXTINF")) {
                    pendingName = afterLastComma(line);
                    pendingGroup = attrOf(line, "group-title");
                    continue;
                }
                if (line.startsWith("#")) continue;
                if (line.endsWith(",#genre#")) {
                    // txt 格式的分组分隔行
                    pendingGroup = line.substring(0, line.length() - 8).trim();
                    continue;
                }
                int comma = line.indexOf(',');
                String channelName = pendingName;
                String channelUrl = line;
                if (channelName == null) {
                    // txt：`频道名,地址`；没有逗号就整行当地址
                    if (comma > 0 && !line.startsWith("http")) {
                        channelName = line.substring(0, comma).trim();
                        channelUrl = line.substring(comma + 1).trim();
                    } else {
                        channelName = "频道 " + (order.size() + 1);
                    }
                }
                if (!channelUrl.startsWith("http")) continue;
                String g = pendingGroup == null || pendingGroup.isEmpty() ? "未分组" : pendingGroup;
                /*
                 * 跳过源的元数据分组。
                 *
                 * Guovin 那类自动更新的列表会在最前面塞一个
                 * `group-title="🕘️更新时间"` + 一个时间戳"频道"，用户进直播页
                 * 默认选中的就是它 —— 右边显示一串 2026-10-12 11:25:50，
                 * 看着像坏了。它不是频道，只是列表的生成时间。
                 */
                if (isMetadataGroup(g)) {
                    pendingName = null;
                    continue;
                }
                JSONObject group = byName.optJSONObject(g);
                if (group == null) {
                    group = new JSONObject();
                    group.put("group", g);
                    group.put("channels", new JSONArray());
                    byName.put(g, group);
                    order.add(g);
                }
                group.getJSONArray("channels").put(new JSONObject()
                        .put("name", channelName == null ? "" : channelName)
                        .put("urls", new JSONArray().put(channelUrl)));
                pendingName = null;
            }
            for (String g : order) groups.put(byName.getJSONObject(g));
        } catch (Exception ignored) {
        }
        return groups;
    }

    /**
     * 这个分组名是不是"源的元数据"而不是真频道组。
     *
     * <p>只认两种明确写法（更新时间 / 更新日期），不做模糊匹配：真实频道组
     * 叫这些名字的概率极低，而误删一整个组比多显示一个时间戳更糟。
     */
    private static boolean isMetadataGroup(String g) {
        return g != null && (g.contains("更新时间") || g.contains("更新日期"));
    }

    private static String afterLastComma(String line) {
        int i = line.lastIndexOf(',');
        return i >= 0 && i < line.length() - 1 ? line.substring(i + 1).trim() : null;
    }

    private static String attrOf(String line, String key) {
        String needle = key + "=\"";
        int i = line.indexOf(needle);
        if (i < 0) return null;
        int start = i + needle.length();
        int end = line.indexOf('"', start);
        return end > start ? line.substring(start, end) : null;
    }

    // ---------------------------------------------------------------- 配置表消费

    /*
     * 配置表 5 秒快照已下沉 core.ConfigFetch（configTables/invalidateConfigTables）。
     * 下面两个常量跟着下沉，这里保留同名别名，主类其他调用点不必改。
     */
    private static final int IMPORT_TIMEOUT_MS = core.ConfigFetch.IMPORT_TIMEOUT_MS;
    private static final Object IMPORT_LOCK = core.ConfigFetch.IMPORT_LOCK;

    /**
     * 取“当前站点所属包”的表。
     *
     * <p>严格隔离：站点属于追加包 P 时只看 P 的快照；P 没带这张表就返回空，
     * **不回退基础包的表**——否则单包时没有的行为会在合并后冒出来，破坏
     * “独立能用 → 合并后仍一样”的承诺。基础包站点（无 _pack）才用顶层表。
     */
    /**
     * 站点 → 所属包。
     *
     * <p>先按**运行时站点键**精确查（`AppRJ#2` 这种多实例键才是 SITE_PACK
     * 里登记的那一项），查不到再剥掉 `#n` 按类名回退。原来只剥后查，
     * 追加包里与基础包同类的站点会全部落回基础包的表——实测 B 包的
     * `AppRJ#2` 解析用了基础包的 parses。
     */
    private static String packOf(String site) {
        String s = site == null ? "" : site;
        String pack = SITE_PACK.getOrDefault(s, "");
        if (!pack.isEmpty()) return pack;
        String base = s;
        int h = base.indexOf('#');
        if (h > 0) base = base.substring(0, h);
        return base.isEmpty() ? "" : SITE_PACK.getOrDefault(base, "");
    }

    private static JSONArray tableForSite(String site, String name) {
        String pack = packOf(site);
        if (!pack.isEmpty()) {
            JSONObject packs = core.ConfigFetch.configTables().optJSONObject("_packs");
            JSONObject p = packs == null ? null : packs.optJSONObject(pack);
            JSONObject tables = p == null ? null : p.optJSONObject("tables");
            JSONArray arr = tables == null ? null : tables.optJSONArray(name);
            return arr == null ? new JSONArray() : arr;
        }
        return core.ConfigFetch.tableOrEmpty(core.ConfigFetch.configTables(), name);
    }

    /**
     * `headers` 表：全局默认请求头。
     *
     * <p>只在调用方没给的时候兜底——spider 自己带的 Referer/UA 永远优先，
     * 否则会把"某站点专用头"套到别的站点上。
     */
    private static String defaultHeader(String key) {
        JSONArray rows = tableForSite(core.SiteCtx.site(), "headers");
        String want = key.toLowerCase();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject o = rows.optJSONObject(i);
            if (o == null) continue;
            java.util.Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                if (k.toLowerCase().equals(want)) return o.optString(k, "");
            }
        }
        return "";
    }

    /**
     * `hosts` 表：`"example.com=1.2.3.4"` 形式的域名覆盖。
     *
     * <p>只在 **http** 上生效。https 换 IP 会让 SNI 对不上，多数 CDN 直接
     * 421/SSL 错误——这条我们在 safeDns 上已经踩过一次，不再犯第二次。
     *
     * @return {@code [重写后的 URL, 原 Host 头]}，未命中返回 null
     */
    private static String[] tableHostOverride(URL u) {
        JSONArray rows = tableForSite(core.SiteCtx.site(), "hosts");
        String host = u.getHost();
        for (int i = 0; i < rows.length(); i++) {
            String row = rows.optString(i, "").trim();
            int eq = row.indexOf('=');
            if (eq <= 0) continue;
            String from = row.substring(0, eq).trim();
            String to = row.substring(eq + 1).trim();
            if (from.isEmpty() || to.isEmpty()) continue;
            if (from.equalsIgnoreCase(host)) {
                String rewritten = u.toString().replaceFirst(
                        "(?i)^(https?://)" + java.util.regex.Pattern.quote(host), "$1" + to);
                return new String[]{rewritten, from};
            }
            // 反向命中：入口已经改写成 IP 之后，后续每一跳拿到的 host 是 IP，
            // 这时仍要把原始域名补回 Host 头，否则虚拟主机/防盗链会拒。
            if (to.equalsIgnoreCase(host)) return new String[]{u.toString(), from};
        }
        return null;
    }

    /** ads 过滤开关：policy.filterAds，默认关（理由见调用点注释）。 */
    private static boolean filterAdsEnabled() {
        try {
            return loadPolicy().optBoolean("filterAds", false);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 该 URL 的主机是否命中 `ads` 表。
     *
     * <p>匹配照抄上游 `Util.containOrMatch`：配置项可以是普通子串（域名），
     * 也可以写成 `/正则/`。正则编译失败时退化成子串比较——配置里一个坏正则
     * 不该让整条流被静默丢掉。
     */
    private static boolean isAdHost(String url) {
        JSONArray rows = tableForSite(core.SiteCtx.site(), "ads");
        if (rows.length() == 0) return false;
        String host;
        try {
            host = new URL(url).getHost();
        } catch (Exception e) {
            return false;
        }
        if (host == null || host.isEmpty()) return false;
        String h = host.toLowerCase();
        for (int i = 0; i < rows.length(); i++) {
            String rule = rows.optString(i, "").trim();
            if (rule.isEmpty()) continue;
            if (rule.length() > 2 && rule.startsWith("/") && rule.endsWith("/")) {
                try {
                    if (regexOf(rule.substring(1, rule.length() - 1))
                            .matcher(host).find()) return true;
                } catch (Exception ignore) {
                    if (h.contains(rule.toLowerCase())) return true;
                }
            } else if (h.contains(rule.toLowerCase())) {
                return true;
            }
        }
        return false;
    }

    // ---------------------------------------------------------------- rules 表

    /**
     * `rules` 表的一条。字段照抄 Fongmi 的 {@code bean.Rule}：
     * {@code hosts / regex / exclude / script / click}。
     *
     * <p>上游拿它喂 WebView 嗅探器（{@code Sniffer.getRule}）：按 host 选规则，
     * 再用 regex/exclude 判断某个 URL 值不值得拦。我们是 JVM，没有嗅探器，
     * 但**这套规则用来判断"这个地址像不像播放地址"完全够用**——
     * 正好补 type 0 页面嗅探的短板：现在三档正则会把广告 CDN 也当成候选。
     */
    private static final class SniffRule {
        String name = "";
        List<String> hosts = new ArrayList<>();
        List<String> regex = new ArrayList<>();
        List<String> exclude = new ArrayList<>();
        /** click 里的 URL 模板：命中后取真实地址（上游用它拼二次跳转） */
        List<String> click = new ArrayList<>();
    }

    /** 读 rules 表；坏 JSON / 缺字段都退化成空列表。 */
    private static List<SniffRule> loadRules() {
        List<SniffRule> out = new ArrayList<>();
        JSONArray arr = tableForSite(core.SiteCtx.site(), "rules");
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            SniffRule r = new SniffRule();
            r.name = o.optString("name", "");
            JSONArray h = o.optJSONArray("hosts");
            if (h != null) for (int j = 0; j < h.length(); j++) r.hosts.add(h.optString(j, ""));
            JSONArray rx = o.optJSONArray("regex");
            if (rx != null) for (int j = 0; j < rx.length(); j++) r.regex.add(rx.optString(j, ""));
            JSONArray ex = o.optJSONArray("exclude");
            if (ex != null) for (int j = 0; j < ex.length(); j++) r.exclude.add(ex.optString(j, ""));
            JSONArray ck = o.optJSONArray("click");
            if (ck != null) for (int j = 0; j < ck.length(); j++) r.click.add(ck.optString(j, ""));
            out.add(r);
        }
        return out;
    }

    /**
     * 按 URL 找命中的规则。语义照抄 {@code Sniffer.getRule}：
     * 同时拿"页面 host"和"url 查询参数里的 host"去比，
     * **第一个命中的规则生效**（顺序有意义，配置里靠前的优先）。
     */
    private static SniffRule ruleFor(String pageUrl, String mediaUrl) {
        List<SniffRule> rules = loadRules();
        if (rules.isEmpty()) return null;
        String hosts;
        try {
            String a = new URL(pageUrl).getHost();
            String b = "";
            try {
                String q = new URL(pageUrl).getQuery();
                if (q != null) {
                    for (String kv : q.split("&")) {
                        if (kv.startsWith("url=") || kv.startsWith("v=")) {
                            b = new URL(URLDecoder.decode(kv.substring(kv.indexOf('=') + 1),
                                    StandardCharsets.UTF_8.name())).getHost();
                            break;
                        }
                    }
                }
            } catch (Exception ignored) {
                /* 查询参数里没有可解析的 url 就只比页面 host */
            }
            hosts = (a == null ? "" : a) + "," + (b == null ? "" : b);
        } catch (Exception e) {
            return null;
        }
        String h = hosts.toLowerCase();
        for (SniffRule r : rules) {
            for (String want : r.hosts) {
                if (want == null || want.isEmpty()) continue;
                if (matchHost(h, want)) return r;
            }
        }
        return null;
    }

    /** 子串或 `/正则/`，与 `isAdHost` 同一套写法。 */
    private static boolean matchHost(String hostCsv, String want) {
        String w = want.trim();
        if (w.isEmpty()) return false;
        if (w.length() > 2 && w.startsWith("/") && w.endsWith("/")) {
            try {
                return regexOf(w.substring(1, w.length() - 1))
                        .matcher(hostCsv).find();
            } catch (Exception ignore) {
                return hostCsv.contains(w.toLowerCase());
            }
        }
        return hostCsv.contains(w.toLowerCase());
    }

    /**
     * 用 rules 给嗅探候选打分：命中规则且不在 exclude 里 → 接受；命中 exclude → 拒绝。
     *
     * <p>没有 rules 表时返回 null（表示"无意见"），调用方退回原来的三档逻辑——
     * 不能因为配置里没写 rules 就让页面嗅探整体失效。
     */
    private static Boolean ruleVerdict(String pageUrl, String mediaUrl) {
        try {
            SniffRule r = ruleFor(pageUrl, mediaUrl);
            if (r == null) return null;
            for (String ex : r.exclude) {
                if (ex == null || ex.isEmpty()) continue;
                if (mediaUrl.contains(ex)) return Boolean.FALSE;
            }
            for (String rx : r.regex) {
                if (rx == null || rx.isEmpty()) continue;
                if (mediaUrl.contains(rx)) return Boolean.TRUE;
            }
            // 命中 host 但没写 regex：上游此时仍会走默认 SNIFFER 正则，
            // 我们交给调用方的三档逻辑兜底，所以这里不确定
            return null;
        } catch (Throwable t) {
            return null;
        }
    }

    // ---------------------------------------------------------------- doh 表

    /**
     * `doh` 表：[{name, url, ips?}]。上游用它做安全 DNS 的服务商列表。
     *
     * <p>我们原来只认 policy.json 的 `safeDns` 开关 + 硬编码的公共 DoH 提供商，
     * 配置里给了 `doh` 表也不看。现在优先用配置里的第一个可用项——
     * 用户指定了 DoH 就说明他所在网络下公共 DoH 可能不通。
     */
    private static String dohProviderFromTable() {
        JSONArray rows = tableForSite(core.SiteCtx.site(), "doh");
        for (int i = 0; i < rows.length(); i++) {
            JSONObject o = rows.optJSONObject(i);
            if (o == null) continue;
            String url = o.optString("url", "").trim();
            if (url.startsWith("http")) return url;
        }
        return "";
    }

    /** 对 http URL 应用 hosts 表；返回 {实际连接地址, 需要补的 Host 头}。 */
    private static String[] mapHost(String url) {        try {
            URL u = new URL(url);
            if (!"http".equalsIgnoreCase(u.getProtocol())) return new String[]{url, ""};
            String[] m = tableHostOverride(u);
            return m == null ? new String[]{url, ""} : m;
        } catch (Exception e) {
            return new String[]{url, ""};
        }
    }

    /** 哪些 api 形态属于"外部脚本运行时"。jar（csp_）不算。 */
    private static boolean isScriptApi(String api) {
        if (api == null || api.isEmpty()) return false;
        String a = api.toLowerCase();
        // 脚本地址常带版本参数（`drpy2.min.js?v=3`）：只看 endsWith 会漏。
        int q = a.indexOf('?');
        if (q > 0) a = a.substring(0, q);
        int h = a.indexOf('#');
        if (h > 0) a = a.substring(0, h);
        return a.endsWith(".js") || a.endsWith(".mjs")
                || a.startsWith("js:") || a.startsWith("node:")
                || a.endsWith(".py") || a.startsWith("py:")
                // Hentai-Park 源（drpy 内置 Park 引擎）：`park:<key>` 指源镜像上的 <key>.js
                || a.startsWith("park:")
                // HGhubX v1 源包（drpy 内置 HGhubX 引擎）：`hgx:<manifest.id>`
                || a.startsWith("hgx:");
    }

    /**
     * 排序：jar 源在前，同类型内按健康分降序。
     *
     * <p>为什么 jar 必须硬优先（而不是交给健康分一起排）：
     * jar 源是本地代码直接发请求，延迟只由目标站决定（实测 0.2~3s）；
     * 脚本源要多跳一次运行时（我们 → 运行时 → 目标站），运行时一忙
     * 整段卡死。两者**延迟下限差一个数量级**，混排会让运行时故障时
     * 快源也被压在几百个慢源后面 —— 实测 OECT 第一轮只 returned=45。
     *
     * <p>组内仍按健康分排，保持原语义。
     */
    private static java.util.List<String> sortJarFirstThenScore(java.util.List<String> targets) {
        java.util.List<String> sorted = routes.HealthRoutes.sortByScore(targets);
        java.util.List<String> jars = new ArrayList<>(sorted.size());
        java.util.List<String> scripts = new ArrayList<>();
        for (String s : sorted) {
            if (isScriptApi(API.get(s))) scripts.add(s);
            else jars.add(s);
        }
        jars.addAll(scripts);
        return jars;
    }

    /**
     * 把动作转给外部脚本运行时（drpy）。
     *
     * <p>协议故意做成"和本站点分派同形"：`POST {runtime}/{site}/{action}`，
     * 请求体就是原来的 body，额外用头带脚本地址与 ext。这样运行时不需要
     * 反查我们的站点表，也不会把两边的配置语义绑死。
     *
     * <p>运行时地址从 `policy.json` 的 `jsRuntime` 读（默认空 = 未配置），
     * 与 `danmakuApi` 同一套思路：不内置端口，由部署方或插件注入。
     */
    /**
     * 这个失败是不是"运行时本身有问题"（而不是源站没内容）。
     *
     * <p>只有运行时故障才该累积熔断计数。源站返回空 list 是正常业务结果，
     * 计入熔断会让"某个冷门词搜不到"误伤整个运行时。
     *
     * <p>判据取 callScriptRuntime 抛出的几类特征串：连接被拒、读超时、
     * HTTP 5xx。这几类都能在它的错误分支里看到原文。
     */
    private static boolean looksLikeRuntimeFault(String out) {
        if (out == null) return true;
        String s = out;
        String low = s.toLowerCase(Locale.ROOT);
        return s.contains("js runtime HTTP 5") || s.contains("js runtime HTTP 502")
                || s.contains("js runtime HTTP 503") || s.contains("js runtime HTTP 504")
                || s.contains("Connection refused") || s.contains("Read timed out")
                || s.contains("connect timed out")
                || s.contains("SocketTimeoutException")
                // drpy 任务超时 / worker 被杀是运行时故障，不是源站没内容
                || low.contains("drpy task timeout") || low.contains("task timeout after")
                || low.contains("worker killed");
    }

    /**
     * 脚本运行时的**熔断器**（不是"跳过源"，是"缩短超时"）。
     *
     * <p><b>为什么不跳过源</b>：跳过会让那批源在冷却期内彻底消失，
     * 运行时恢复了也发现不了（表现是"配了 200 多个源却只有 10 个可用"）。
     * 熔断只压超时，源仍然参与每一轮搜索，恢复后的第一次调用就能自证可用。
     *
     * <p><b>为什么要熔断</b>：所有脚本源共享同一个脚本运行时，属同一故障域。
     * 运行时挂掉时逐个等 30 秒是纯浪费——12 个并发槽 × 30 秒预算只能试 12 个源，
     * jar 源全被饿死（实测 OECT 第二轮起 returned=0）。
     * 熔断期用 1 秒超时：同样的预算能试 360 个源，等于"快速失败"。
     *
     * <p>判据是**连续失败计数**（不按时间窗）：连续 3 次失败即熔断，
     * 任意一次成功立刻闭合。比"5 分钟冷却"更贴近真实状态。
     */
    private static final java.util.concurrent.atomic.AtomicInteger scriptRuntimeFails =
            new java.util.concurrent.atomic.AtomicInteger(0);
    /** 恢复正常所需连续成功次数（与阈值对称，避免抖动）。 */
    private static final java.util.concurrent.atomic.AtomicInteger scriptRuntimeOks =
            new java.util.concurrent.atomic.AtomicInteger(0);
    /** 正常超时：运行时健康时多数源 1~2 秒返回，8 秒足够且不误杀。 */
    private static final int SCRIPT_RUNTIME_TIMEOUT_MS = 8_000;
    /**
     * "这个源上次卡过"时用的缩短超时。
     *
     * <p><b>为什么不是 1 秒</b>（2026-10-30 OECT 实测，试过 1 秒已回滚）：
     * drpy 源要多跳一层外部运行时（我们 → Node → 目标站），处理一个源
     * 本身就要 2~6 秒。压到 1 秒等于**必然超时**，于是所有源一起失败、
     * `timedOut` 从 194 涨到 670、结果从 28 条掉到 0 条。
     *
     * <p>5 秒给多跳运行时和慢源更多余量，同时仍比 8 秒正常档短：
     * X99 这类脚本源经常在 3 秒附近失败，3 秒档容易形成
     * "超时 → 标记慢站 → 继续超时"的自锁。
     */
    private static final int SCRIPT_RUNTIME_FAST_TIMEOUT_MS = 5_000;
    /**
     * 连续失败多少次算熔断。
     *
     * <p><b>从 3 降到 1</b>（2026-10-30 修正）：所有脚本源共享同一个脚本运行时，
     * 属同一故障域 —— 第一个源超时基本就说明运行时不可用。等 3 次意味着
     * 白付 3 × 8 秒；改成 1 次后，第一轮首个超时就把后续源压到 1 秒快速试。
     *
     * <p>误判风险很低：运行时健康时脚本源 1~2 秒返回，不会触发；
     * 且恢复走对称判据 —— 连续成功 {@value #SCRIPT_RUNTIME_FAIL_THRESHOLD} 次才闭合
     * （见 recordScriptRuntime）。注意"熔断期间超时 1 秒"仍会真实调用运行时，
     * 所以只要运行时恢复，第一个 1 秒内返回的源就会开启恢复计数。
     */
    private static final int SCRIPT_RUNTIME_FAIL_THRESHOLD = 1;

    /** 熔断是否打开（打开 = 用 1 秒超时快速试）。 */
    private static boolean scriptRuntimeBreakerOpen() {
        return scriptRuntimeFails.get() >= SCRIPT_RUNTIME_FAIL_THRESHOLD;
    }

    /**
     * 运行时服务的健康状态缓存。
     *
     * <p><b>为什么不只看"熔断计数"</b>：熔断是按**调用失败**累加的，
     * 而"要不要提这一批源"是**提交前**的决定 —— 前者滞后一整轮。
     * 实测 OECT：226 个脚本源每轮各等 1~8 秒，光"证明运行时坏了"就要
     * 十几秒，而这一轮的结果已经被拖垮了。
     *
     * <p>所以加一条**主动探测 + 短缓存**：每 {@value #RT_PROBE_TTL_MS} 毫秒
     * 最多探测一次 `/health`，探不通就把全部脚本源整类刨除本轮。
     * 探测本身有 800ms 上限，不会成为新的慢点。
     *
     * <p><b>为什么"整类刨除"是对的</b>：所有脚本源共用同一个运行时，
     * 属同一故障域。运行时挂了，226 个源一个都不可能成功 ——
     * 继续提交只是把并发槽一个个喂给 1~8 秒的超时。
     *
     * <p><b>恢复</b>：缓存到期的下一次探测只要通了就立刻放行，
     * 不需要人工介入，也不需要重启后端。
     */
    private static final java.util.concurrent.atomic.AtomicLong rtProbeAt =
            new java.util.concurrent.atomic.AtomicLong(0);
    private static volatile boolean rtHealthy = true;
    private static final long RT_PROBE_TTL_MS = 15_000L;

    /**
     * 探测运行时是否可用；结果缓存 15 秒。
     *
     * <p>失败只影响**本轮要不要提交脚本源**，不影响 jar 源 ——
     * 这正是 jar 优先之外的第二道保险：运行时挂了，jar 源照样全跑。
     */
    private static boolean scriptRuntimeUsable() {
        long now = System.currentTimeMillis();
        long last = rtProbeAt.get();
        if (now - last < RT_PROBE_TTL_MS) return rtHealthy;
        if (!rtProbeAt.compareAndSet(last, now)) return rtHealthy;
        String base = loadPolicy().optString("jsRuntime", "");
        if (base.isEmpty()) base = System.getenv().getOrDefault("TV_JS_RUNTIME", "");
        /*
         * 两条 `.js` 通道（TV 本机网关）：jsRuntime=QuickJS，drpyRuntimeAddr=Node。
         * "运行时可用"的判据必须是**至少一条通道活着** —— 只看 jsRuntime 时，
         * x86 TV（QuickJS 无 .so）即使 Node 正常也会把全部脚本源整类刨除，
         * 新增的 Node 通道等于白接。
         */
        String drpy = drpyRuntimeAddr();
        if (base.isEmpty() && drpy.isEmpty()) {
            // 没配运行时：不是"挂了"，而是这类源本来就不该提交
            rtHealthy = false;
            return false;
        }
        boolean ok = !base.isEmpty() && runtimeHealth(base);
        if (!ok && !drpy.isEmpty() && !sameRuntime(drpy, base)) ok = runtimeHealth(drpy);
        if (ok != rtHealthy) {
            core.LogBuffer.info("search", "运行时健康探测 " + (ok ? "恢复" : "失败")
                    + " → " + (ok ? "脚本源恢复参与" : "本轮起跳过全部脚本源"));
            System.err.println("[search] runtime probe " + (ok ? "UP" : "DOWN"));
        }
        if (ok && scriptRuntimeFails.get() > 0) {
            /*
             * 探活通过就把熔断计数清零（2026-11-27）。
             *
             * 为什么不能只靠"成功调用"闭合：熔断期间超时被压到
             * SCRIPT_RUNTIME_FAST_TIMEOUT_MS（5 秒），而冷启动 / 慢源在这个窗口里
             * 几乎不可能成功 → 计数永远回不到 0，整个脚本运行时被永久按"快失败"
             * 处理。实测 OECT 1.2.25：runtime py=yes、/health 正常，但所有
             * .js/.py 源一律超时，只有 jar 源出结果。运行时活着就该立刻闭合。
             */
            scriptRuntimeFails.set(0);
            scriptRuntimeOks.set(0);
            core.LogBuffer.info("search", "jsRuntime 探活通过 → 熔断复位");
        }
        rtHealthy = ok;
        return ok;
    }

    /**
     * 单次 `/health` 探活（1500ms，理由见 scriptRuntimeUsable 内的注释）。
     * 只给后台/提交前判活用，绝不在请求线程里同步等太久。
     */
    private static boolean runtimeHealth(String base) {
        java.net.HttpURLConnection c = null;
        try {
            c = (java.net.HttpURLConnection)
                    new java.net.URL(base.replaceAll("/$", "") + "/health").openConnection();
            c.setConnectTimeout(1500);
            c.setReadTimeout(1500);
            c.setRequestMethod("GET");
            int code = c.getResponseCode();
            try {
                c.getInputStream().close();
            } catch (Throwable ignored) {
            }
            return code == 200;
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /**
     * 当前运行时是否支持 .py（/health 的 caps.py）。
     *
     * <p>为什么需要：iOS 端内只有 drpy（只跑 .js）。用户配置里带 .py 源时，
     * 宿主会把 .py 的 api 也投给 jsRuntime —— drpy 当 JS 去解析，报的是
     * 语法错误（"Unexpected token" 一类），完全看不出"这个运行时没有 Python"。
     * /health 带 caps 后，这里先判一次，直接给准确原因。
     *
     * <p>老运行时没有 caps 字段：按"支持"处理，不改变既有行为。
     */
    private static final java.util.concurrent.atomic.AtomicLong rtCapAt =
            new java.util.concurrent.atomic.AtomicLong(0);
    private static volatile Object rtPyCap = null; // null=未知, Boolean
    private static final long RT_CAP_TTL_MS = 60_000L;
    // 独立 Python 引擎（pyRuntimeAddr → pyrt）的探测缓存：口径见 pyRuntimeUsable()
    private static final java.util.concurrent.atomic.AtomicLong rtPyUsableAt =
            new java.util.concurrent.atomic.AtomicLong(0);
    private static volatile Object rtPyUsable = null; // null=未知, Boolean

    private static boolean isPyApi(String api) {
        if (api == null) return false;
        String a = api.trim();
        return a.startsWith("py:") || a.endsWith(".py") || a.contains(".py?");
    }

    private static boolean runtimeSupportsPy() {
        long now = System.currentTimeMillis();
        long last = rtCapAt.get();
        if (now - last < RT_CAP_TTL_MS && rtPyCap != null) return (Boolean) rtPyCap;
        if (!rtCapAt.compareAndSet(last, now)) {
            return rtPyCap == null || (Boolean) rtPyCap;
        }
        String base = loadPolicy().optString("jsRuntime", "");
        if (base.isEmpty()) base = System.getenv().getOrDefault("TV_JS_RUNTIME", "");
        if (base.isEmpty()) {
            rtPyCap = Boolean.FALSE;
            return false;
        }
        boolean py = true;
        boolean known = false;
        try {
            java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                    new java.net.URL(base.replaceAll("/$", "") + "/health").openConnection();
            // 与 scriptRuntimeUsable 同一口径：800ms 在弱 NAS 满载时会误判（见那里注释）
            c.setConnectTimeout(1500);
            c.setReadTimeout(1500);
            c.setRequestMethod("GET");
            if (c.getResponseCode() == 200) {
                String body = read(c.getInputStream());
                try {
                    org.json.JSONObject o = new org.json.JSONObject(body);
                    if (o.has("py")) {
                        py = o.optBoolean("py", true);
                        known = true;
                    } else if ("tv-drpy".equals(o.optString("service", ""))) {
                        // 老版 drpy 没写 caps 字段：它是纯 JS 运行时，不能当成支持 .py
                        py = false;
                        known = true;
                    } else {
                        // 老运行时（pyrt / 第三方）没有 caps：视为支持，保持既有行为
                        py = true;
                        known = true;
                    }
                } catch (Throwable ignore) {
                    py = true;
                }
            }
        } catch (Throwable ignore) {
            // 探不到就当支持：让运行时用真实错误回答，不要在这里武断拒绝
            py = true;
        }
        rtPyCap = py;
        /*
         * ★ 探测失败/非 200 时不要把 true 缓存满 60 秒。
         *   踩过（2026-11-26 真机）：宿主启动时 drpy 还没监听，探活失败被缓存成
         *   “支持 .py”，于是设置页 `/api/runtime/status` 报 py=yes、.py 请求全
         *   打给只跑 JS 的 drpy。已知值才用长 TTL，未知值 3 秒后重探。
         */
        if (!known) rtCapAt.set(System.currentTimeMillis() - RT_CAP_TTL_MS + 3_000L);
        if (!py) {
            core.LogBuffer.info("search", "jsRuntime 不支持 .py（只跑 JS）→ .py 源将直接给出原因");
        }
        return py;
    }

    /**
     * 独立 Python 引擎（{@code pyRuntimeAddr} → pyrt）能不能跑 .py。
     *
     * <p><b>为什么必须有这个、不能只看 {@link #runtimeSupportsPy()}（2026-12-03
     * （纯 JS，/health 报 py:false），{@code pyRuntimeAddr} 指向 pyrt（py:true）。
     * 多仓 hint 与「运行时」状态只调 runtimeSupportsPy 时，只要 jsRuntime 是
     * drpy 就会报「当前运行时只支持 js」，而 .py 执行路由（callScriptRuntime）
     * 早就支持 pyRuntimeAddr 直连 —— 执行层与提示层口径打架，用户明明能用
     *
     * <p>缓存口径与 runtimeSupportsPy 相同：已知值 60 秒，未知值 3 秒后重探。
     */
    private static boolean pyRuntimeUsable() {
        long now = System.currentTimeMillis();
        long last = rtPyUsableAt.get();
        if (now - last < RT_CAP_TTL_MS && rtPyUsable != null) return (Boolean) rtPyUsable;
        if (!rtPyUsableAt.compareAndSet(last, now)) {
            return rtPyUsable == null || (Boolean) rtPyUsable;
        }
        String a = pyRuntimeAddr();
        if (a.isEmpty()) {
            rtPyUsable = Boolean.FALSE;
            return false;
        }
        boolean known = false;
        boolean py = false;
        try {
            java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                    new java.net.URL(a.replaceAll("/$", "") + "/health").openConnection();
            // 同 scriptRuntimeUsable 的口径：弱 NAS 满载时 800ms 会误判
            c.setConnectTimeout(1500);
            c.setReadTimeout(1500);
            c.setRequestMethod("GET");
            if (c.getResponseCode() == 200) {
                String body = read(c.getInputStream());
                try {
                    org.json.JSONObject o = new org.json.JSONObject(body);
                    // pyrt 的 /health 写死 py:true；有 py 字段就用它，防御未来变体
                    py = o.optBoolean("py", "pyrt".equals(o.optString("service", "")));
                    known = true;
                } catch (Throwable ignore) {
                    py = false;
                }
            }
        } catch (Throwable ignore) {
            py = false;
        }
        rtPyUsable = py;
        if (!known) rtPyUsableAt.set(System.currentTimeMillis() - RT_CAP_TTL_MS + 3_000L);
        return py;
    }

    /**
     * 设置页「运行时」分区用的状态快照：地址 + 活体探测 + .py 能力。
     *
     * <p>为什么不复用 /api/health：health 必须毫秒级、不能发网络请求；
     * 这里允许一次 800ms 探测（scriptRuntimeUsable 自带 15 秒缓存），
     * 只在用户打开设置页或点「重新检测」时调用。
     */
    private static String runtimeStatusJson() {
        String base = loadPolicy().optString("jsRuntime", "");
        if (base.isEmpty()) base = System.getenv().getOrDefault("TV_JS_RUNTIME", "");
        boolean ok = !base.isEmpty() && scriptRuntimeUsable();
        /*
         * 只在探测成功时问 caps：运行时连不上时 runtimeSupportsPy 会保守返回
         * true，那会把「没启动」显示成「支持 .py」，比未知更误导。
         *
         *   py:false 时，独立 Python 引擎（pyRuntimeAddr → pyrt）可能仍然可用 ——
         *   「运行时」分区若只看 jsRuntime，用户看到「Python 源」绿点却被告知
         *   只支持 js。pyRuntimeUsable 探的是另一条通道。
         */
        boolean pyUp = pyRuntimeUsable();
        String py = (ok && runtimeSupportsPy()) || pyUp ? "yes"
                : (ok || pyUp ? "no" : "unknown");
        try {
            JSONObject o = new JSONObject();
            o.put("url", base);
            o.put("ok", ok);
            o.put("py", py);
            o.put("breaker", scriptRuntimeBreakerOpen() ? "open" : "closed");
            o.put("fails", scriptRuntimeFails.get());
            return o.toString();
        } catch (Throwable t) {
            return "{\"url\":\"\",\"ok\":false,\"py\":\"unknown\"}";
        }
    }

    /**
     * 单个脚本源最近一次"卡满超时"的时间戳。
     *
     * <p><b>为什么按源记，而不只是全局熔断</b>：运行时可能只是"某几个源的
     * 规则卡在远程拉取"，其余源是好的。全局熔断会把好源一起压成 1 秒
     * （虽然它们 1 秒内能返回，但边界上可能误杀）。按源记能精确到
     * "这一批源最近卡过"，让它们优先用缩短超时试。
     *
     * <p><b>TTL 必须是"明显大于一轮搜索耗时"的量级</b>。
     * 踩过（2026-10-30 OECT 实测）：原来是 60 秒，而 OECT 上一轮
     * （270 源、12 并发、含 134 个失效源）就要 30 秒 —— 两轮不到标记
     * 就过期了，慢源永远重新从 8 秒档开始，降档效果完全被抵消。
     * 实测连续跑 11 轮，耗时稳定在 30~32 秒，一次都没收敛。
     *
     * <p>10 分钟的依据：真正的慢源（站点已关停、DNS 解析不动）不会在
     * 几分钟内自己变好；而运行时整体恢复时可以靠 {@link #rtHealthy}
     * 的 15 秒探测兜底，不依赖这个 TTL 来"发现恢复"。
     * 表里只放"最近卡过"的源，正常源不进，不会无限增长。
     */
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> scriptSlowUntil =
            new java.util.concurrent.ConcurrentHashMap<>();
    /** 单个源被判定"慢"之后，多久内用缩短超时。 */
    private static final long SCRIPT_SLOW_TTL_MS = 10L * 60 * 1000;

    /** 这个脚本源最近是不是卡过（60 秒内）。 */
    private static boolean scriptSiteSlow(String site) {
        Long until = scriptSlowUntil.get(site);
        if (until == null) return false;
        if (System.currentTimeMillis() >= until) {
            scriptSlowUntil.remove(site);
            return false;
        }
        return true;
    }

    /** 记下"这个源卡满了超时"，60 秒内它用快速超时。 */
    private static void markScriptSiteSlow(String site) {
        if (site == null || site.isEmpty()) return;
        scriptSlowUntil.put(site, System.currentTimeMillis() + SCRIPT_SLOW_TTL_MS);
        // 表可能被大量一次性慢源撑大：超过 512 条时清掉已过期的
        if (scriptSlowUntil.size() > 512) {
            long now = System.currentTimeMillis();
            scriptSlowUntil.entrySet().removeIf(e -> now >= e.getValue());
        }
    }

    /**
     * 记一次脚本运行时调用的成败，驱动熔断状态。
     *
     * <p><b>为什么要"连续成功 N 次"才关，而不是成功 1 次就关</b>
     * （2026-10-30 OECT 实测）：运行时半死时慢源与快源混杂返回，
     * 成功一次就清零会让熔断反复开合 —— 日志里
     * "进入熔断" → "熔断关闭" 连续刷了十几轮，每次开合都改变超时，
     * 整体耗时反而不可预测（实测同一份配置 8s~31s 跳变）。
     *
     * <p>改成对称判据：
     *   - 失败：连续 {@value #SCRIPT_RUNTIME_FAIL_THRESHOLD} 次 → 熔断
     *   - 成功：连续 {@value #SCRIPT_RUNTIME_FAIL_THRESHOLD} 次 → 闭合
     * 中间任一相反结果都把对方计数清零，保持"连续"语义。
     *
     * <p>阈值当前为 1（见常量的理由），所以对称判据退化成"一次翻面"；
     * 若将来把阈值调大，这里的逻辑不用改。
     */
    private static void recordScriptRuntime(boolean ok) {
        if (ok) {
            scriptRuntimeFails.set(0);
            int n = scriptRuntimeOks.incrementAndGet();
            if (n == SCRIPT_RUNTIME_FAIL_THRESHOLD && scriptRuntimeBreakerOpenPreviously) {
                scriptRuntimeBreakerOpenPreviously = false;
                core.LogBuffer.info("search", "jsRuntime 熔断关闭（连续成功 " + n + " 次）");
            }
        } else {
            scriptRuntimeOks.set(0);
            int n = scriptRuntimeFails.incrementAndGet();
            if (n == SCRIPT_RUNTIME_FAIL_THRESHOLD) {
                scriptRuntimeBreakerOpenPreviously = true;
                core.LogBuffer.warn("search", "jsRuntime 连续失败达 " + n
                        + " 次，进入熔断（超时压到 " + SCRIPT_RUNTIME_FAST_TIMEOUT_MS + "ms）");
            }
        }
    }

    /** 上一次的状态，只为"翻转时才打日志"（避免刷屏）。 */
    private static volatile boolean scriptRuntimeBreakerOpenPreviously = false;

    /**
     * Python 引擎地址（`policy.pyRuntimeAddr`，或环境变量 `TV_PY_RUNTIME`）。
     *
     * <p>★ 键名是 <b>pyRuntimeAddr</b>，不是 pyRuntime：iOS 壳已经把
     * `policy.pyRuntime` 用作**启动状态对象**（`{state,error,at}`，见
     * 地址与状态必须分键，
     * 否则 iOS 侧写一次状态就把地址覆盖成 JSON 对象。
     *
     * <p>★ 与 iOS 的分工：端内 **不写这个键** ——
     * iOS 是"单地址"形态（jsRuntime 指向端内 pyrt，.js 由它转给端内 node），
     * 这里返回空时 `callScriptRuntime` 会自动回落到 jsRuntime，iOS 行为一字不变。
     * 将来若要把端内 pyrt 拆成独立 py 地址，只需在 PythonRuntime.swift 里
     * 往 policy 写 `pyRuntimeAddr`，本端不用再改。
     */
    /**
     * 独立 Park 引擎地址（可选）。
     *
     * <p>默认不需要配：drpy 已内置 Park 引擎（park-engine.js），`park:` 源
     * 直接走 jsRuntime。这里只是给"想拆独立引擎"的部署一个出口
     * （policy.json 的 parkRuntimeAddr / 环境变量 TV_PARK_RUNTIME）。
     */
    private static String parkRuntimeAddr() {
        String a = "";
        try {
            a = loadPolicy().optString("parkRuntimeAddr", "").trim();
        } catch (Throwable ignored) {
            /* policy 读失败按"没配"处理 */
        }
        if (a.isEmpty()) a = System.getenv().getOrDefault("TV_PARK_RUNTIME", "").trim();
        return a.replaceAll("/$", "");
    }

    private static String pyRuntimeAddr() {
        String a = "";
        try {
            a = loadPolicy().optString("pyRuntimeAddr", "").trim();
        } catch (Throwable ignored) {
            /* policy 读失败按"没配"处理，回落 jsRuntime */
        }
        if (a.isEmpty()) a = System.getenv().getOrDefault("TV_PY_RUNTIME", "").trim();
        return a.replaceAll("/$", "");
    }

    /**
     * 独立 HGhubX 引擎地址（可选）。
     *
     * <p>默认不配：drpy 已内置 HGhubX 引擎（hgx-engine.js），`hgx:` 源直接走
     * jsRuntime。窄屏例外——TV/iOS 的网关把 hgxRuntimeAddr 写成 node 载荷端口
     * （19332），因为那里的 jsRuntime 是 QuickJS，跑不了带同步 HTTP 的包。
     */
    private static String hgxRuntimeAddr() {
        String a = "";
        try {
            a = loadPolicy().optString("hgxRuntimeAddr", "").trim();
        } catch (Throwable ignored) {
            /* policy 读失败按"没配"处理 */
        }
        if (a.isEmpty()) a = System.getenv().getOrDefault("TV_HGX_RUNTIME", "").trim();
        return a.replaceAll("/$", "");
    }

    /**
     * 独立 drpy（Node）运行时地址：窄屏 `.js` 的 Node 通道。
     *
     * <p>PC 的 jsRuntime 本来就是 drpy，这个键为空，路由与改造前一致。
     * TV 的 jsRuntime 是 QuickJS；装了 Node 运行时后，node 载荷里的
     * `node-drpy/server.js` 会在 19342 起一个标准 drpy 服务，能力与 PC 一致。
     *
     * <p>地址来源三档，优先级从高到低：
     * <ol>
     *   <li>policy 里<b>非本机</b>的 {@code drpyRuntimeAddr}（用户把 drpy 拆到
     *       另一台机器，网关的自动探测不覆盖它）</li>
     *   <li>{@code gateway/drpy-runtime.json} 状态文件 —— node 在 listen 成功后
     *       自己写，端口每次启动可能不同，只有它是最新真值</li>
     *   <li>policy 里的本机地址（网关启动时探测写下的，可能比状态文件旧）</li>
     * </ol>
     * 都没有时返回空串，`.js` 回落 QuickJS（与以前一致）。
     */
    private static String drpyRuntimeAddr() {
        String policy = "";
        try {
            policy = loadPolicy().optString("drpyRuntimeAddr", "").trim();
        } catch (Throwable ignored) {
            /* policy 读失败按"没配"处理 */
        }
        if (!policy.isEmpty() && !policy.startsWith("http://127.0.0.1:") && !policy.startsWith("http://localhost:")) {
            return policy.replaceAll("/$", "");
        }
        try {
            String raw = core.DataPaths.read("drpy-runtime.json");
            if (raw != null && !raw.trim().isEmpty()) {
                String live = new JSONObject(raw).optString("addr", "").trim();
                if (!live.isEmpty()) return live.replaceAll("/$", "");
            }
        } catch (Throwable ignored) {
            /* 状态文件没写/损坏都按没配处理 */
        }
        if (!policy.isEmpty()) return policy.replaceAll("/$", "");
        return System.getenv().getOrDefault("TV_DRPY_RUNTIME", "").trim().replaceAll("/$", "");
    }

    /**
     * node 进程没了：删状态文件 + 清 policy 里的本机地址。
     *
     * <p>只删状态文件不够：网关启动时已把本机地址写进 policy，而
     * {@link #drpyRuntimeAddr()} 在状态文件缺失时会回落到 policy —— 不清掉的话
     * 之后每个 `.js` 源都要先连一次死端口。用户手配的非本机地址保留。
     */
    private static void clearDrpyRuntimeState() {
        try {
            java.io.File f = core.DataPaths.file("drpy-runtime.json");
            if (f != null && f.isFile()) f.delete();
        } catch (Throwable ignored) {
            /* 删不掉不影响功能：下次连接拒绝还会走兜底 */
        }
        try {
            String cur = core.DataPaths.read("policy.json");
            if (cur == null || cur.trim().isEmpty()) return;
            JSONObject o = new JSONObject(cur);
            String a = o.optString("drpyRuntimeAddr", "").trim();
            if (a.startsWith("http://127.0.0.1:") || a.startsWith("http://localhost:")) {
                o.remove("drpyRuntimeAddr");
                core.DataPaths.write("policy.json", o.toString());
            }
        } catch (Throwable ignored) {
            /* policy 读/写失败按没配处理 */
        }
    }

    private static boolean sameRuntime(String a, String b) {
        return a != null && b != null
                && a.replaceAll("/$", "").equalsIgnoreCase(b.replaceAll("/$", ""));
    }

    /** 是否指向端内 QuickJS（127.0.0.1:19381–19389，见 QuickJsRuntimeServer.PORT_MIN）。 */
    private static boolean isLocalQuickJsBase(String base) {
        if (base == null || base.isEmpty()) return false;
        try {
            java.net.URI u = java.net.URI.create(base);
            String h = u.getHost();
            int p = u.getPort();
            return ("127.0.0.1".equals(h) || "localhost".equalsIgnoreCase(h))
                    && p >= 19381 && p <= 19389;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** QuickJS 的「该源需要 Node」结构化标记（见 QuickJsRuntimeServer 的错误 JSON）。 */
    private static boolean needsNode(String out) {
        if (out == null || out.isEmpty()) return false;
        try {
            return new JSONObject(out).optBoolean("needsNode", false);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 脚本运行时调用（两层引擎分开路由，2026-11-28 中期方案）。
     *
     * <p>路由规则：
     * <ul>
     *   <li>{@code .py} 源 + 配了 {@code pyRuntimeAddr} → **直连 Python 引擎**（pyrt），
     *       不再要求它支持 .js，也不再依赖 drpy 一定在线</li>
     *   <li>{@code .py} 源 + 没配 → 回落 jsRuntime（兼容老部署：pyrt 同时服务 .py、
     *       把 .js 转发给 drpy；iOS 端内也是这个形态）</li>
     *   <li>{@code .js} 源 → 有 drpy 地址时按 {@code jsRuntimePrefer} 选引擎：
     *       {@code node}（默认）先 node、连不上回落 QuickJS；{@code quickjs}
     *       先 QuickJS、它报 {@code needsNode} 再改发 node</li>
     * </ul>
     *
     * <p>独立 Python 引擎连接被拒（插件被卸 / 运行时没起）时再回落一次 jsRuntime，
     * 两条都不可达才报错 —— 这样"卸载 pyrt"只会让 .py 变慢/报错，绝不会把 .js 带死。
     */
    private static String callScriptRuntime(String site, String api, String action, String body)
            throws IOException {
        String jsBase = loadPolicy().optString("jsRuntime", "");
        // 不方便改 policy.json 的部署允许用环境变量兜底（指向 drpy 服务）
        if (jsBase.isEmpty()) jsBase = System.getenv().getOrDefault("TV_JS_RUNTIME", "");
        /*
         * Park 引擎随 drpy 走：drpy 内置了 Park 引擎（park-engine.js），
         * `park:` 默认就发往 jsRuntime，部署里不用多一个服务。
         * parkRuntimeAddr 仍保留：给"想拆独立引擎"的部署一个出口。
         */
        boolean isPark = api != null && api.trim().toLowerCase().startsWith("park:");
        String parkBase = isPark && !parkRuntimeAddr().isEmpty() ? parkRuntimeAddr() : jsBase;
        /*
         * HGhubX 同样随 drpy 走；窄屏把 hgxRuntimeAddr 指到 node 载荷（19332）。
         * 不配时回落 jsRuntime —— 但 QuickJS 跑不了带同步 HTTP 的包，所以
         * TV/iOS 的网关必须写这个键（见 GatewayServer.ensureParkRuntime）。
         */
        boolean isHgx = api != null && api.trim().toLowerCase().startsWith("hgx:");
        String hgxBase = isHgx && !hgxRuntimeAddr().isEmpty() ? hgxRuntimeAddr() : jsBase;
        String pyBase = isPyApi(api) ? pyRuntimeAddr() : "";
        boolean usePy = !pyBase.isEmpty();
        boolean isJs = !isPark && !isHgx && !isPyApi(api);
        /*
         * `.js` 引擎选择（policy.jsRuntimePrefer）：
         * - node（默认）：有 drpy 地址就发 node，连不上回落 jsRuntime
         * - quickjs：先 QuickJS 省内存；它返回 needsNode:true 再改发 node
         * 没有 drpy 地址时两种取值都落到 jsRuntime —— 与改造前完全一致。
         */
        String drpyBase = isJs ? drpyRuntimeAddr() : "";
        boolean preferQuickJs = "quickjs".equalsIgnoreCase(
                loadPolicy().optString("jsRuntimePrefer", "node").trim());
        /*
         * jsRuntime 为空（x86 TV 没有 QuickJS 的 .so）而 drpy 可用时，不管偏好
         * 都只能走 drpy —— 否则会落到下面的 base.isEmpty()，明明有 Node 却报
         * 「jsRuntime 未配置」。
         */
        boolean drpyFirst = isJs && !drpyBase.isEmpty() && !sameRuntime(drpyBase, jsBase)
                && (jsBase.isEmpty() || !preferQuickJs);
        String jsTarget = drpyFirst ? drpyBase : jsBase;
        String base = isPark ? parkBase : (isHgx ? hgxBase : (usePy ? pyBase : jsTarget));
        /*
         * TV 的 jsRuntime 是 QuickJS（policy.jsRuntimeKind=quickjs），它跑不了
         * park:/hgx:（两者都依赖 Node 载荷里的引擎）。没装 Node 时原来会回落到
         * jsRuntime，报「脚本下载失败/协议不支持」——用户看不出是缺运行时。
         * 这里提前给可操作的提示；装了 Node 时 parkRuntimeAddr/hgxRuntimeAddr
         * 已被网关写进 policy，不会走到这个分支。
         *
         * 判据除了 kind 还认本机 QuickJS 端口段：旧版网关会把自己的地址误判成
         * "用户手配"并清掉 kind（2026-12-11 修），policy 里可能没有这个键。
         */
        boolean quickjsOnly = "quickjs".equals(loadPolicy().optString("jsRuntimeKind", ""))
                || isLocalQuickJsBase(jsBase);
        if (quickjsOnly && isPark && parkRuntimeAddr().isEmpty()) {
            return "{\"code\":-1,\"msg\":\"该源需要 Node 运行时（Park 引擎）；请到 设置→本机插件 安装并启动 Node 运行时\"}";
        }
        if (quickjsOnly && isHgx && hgxRuntimeAddr().isEmpty()) {
            return "{\"code\":-1,\"msg\":\"该源需要 Node 运行时（HGhubX 引擎）；请到 设置→本机插件 安装并启动 Node 运行时\"}";
        }
        if (base.isEmpty()) {
            return "{\"code\":-1,\"msg\":\"jsRuntime 未配置：该源是 drpy 脚本，需要先启动 JS 运行时插件\"}";
        }
        // 走兼容路径（.py 但没有独立 Python 引擎）时，要求 jsRuntime 自己声明支持 py
        if (!usePy && isPyApi(api) && !runtimeSupportsPy()) {
            return "{\"code\":-1,\"msg\":\"jsRuntime 只支持 .js：.py 源需要 pyrt 或内嵌 CPython（当前运行时 /health 报告 py=false）\"}";
        }
        String kind = isPark ? "park runtime" : (isHgx ? "hgx runtime" : (usePy ? "py runtime" : "js runtime"));
        try {
            String out = postToScriptRuntime(base, site, api, action, body);
            /*
             * QuickJS 优先时：它只会在「源需要模块系统」这一种情况打 needsNode。
             * 此时改发 node —— 用户选 quickjs 是省内存，不是放弃能力。
             */
            if (isJs && !drpyFirst && !drpyBase.isEmpty() && needsNode(out)) {
                if (!isProbeCall()) core.LogBuffer.warn("runtime", "QuickJS 判定需要 Node（" + site + "）→ 改发 drpy");
                try {
                    return postToScriptRuntime(drpyBase, site, api, action, body);
                } catch (java.net.ConnectException ce) {
                    if (!isProbeCall()) clearDrpyRuntimeState();
                    return "{\"code\":-1,\"msg\":"
                            + JSONObject.quote("该源需要 Node 运行时，但 drpy 不可达（" + drpyBase
                            + "）；请到 设置→本机插件 检查 Node 运行时")
                            + "}";
                }
            }
            return out;
        } catch (java.net.SocketTimeoutException te) {
            /*
             * 超时必须在这里转成 JSON，不能让 IOException 冒泡出去。
             *
             * 原因：call() 只 catch 自己的逻辑异常，IOException 会直接抛到
             * 搜索任务层；那一层把所有异常都变成空串，于是"运行时超时"和
             * "这个源没内容"在日志里完全无法区分 —— 而前者正是需要驱动熔断的。
             */
            /*
             * ★ 整条文案必须一起 quote。早先写成
             *   "{\"msg\":\"...: " + JSONObject.quote(x) + "\"}"
             * 会在 x 自带引号时产出 `"msg":"...: "Read timed out""` —— 非法 JSON，
             * 前端直接解析失败（实测 18av_py 等重脚本超时即触发）。
             */
            return "{\"code\":-1,\"msg\":"
                    + JSONObject.quote(kind + " SocketTimeoutException: " + String.valueOf(te.getMessage()))
                    + "}";
        } catch (java.net.ConnectException ce) {
            /*
             * `.js` 的 node/QuickJS 互兜（两种偏好都要兜）：
             * - node 优先但 node 没了 → 回落 QuickJS，并删状态文件，
             *   否则之后每个 .js 源都要先吃一次连接拒绝
             * - QuickJS 优先但 QuickJS 没了 → 改发 node（有的话）
             * 两者都不可达才报错；.py 的兜底逻辑在下面，互不影响。
             */
            if (isJs) {
                if (drpyFirst) {
                    String q = jsBase.replaceAll("/$", "");
                    if (!q.isEmpty() && !sameRuntime(q, drpyBase)) {
                        if (!isProbeCall()) core.LogBuffer.warn("runtime", "drpyRuntimeAddr 不可达（" + drpyBase + "）→ 回落 jsRuntime");
                        if (!isProbeCall()) clearDrpyRuntimeState();
                        try {
                            return postToScriptRuntime(jsBase, site, api, action, body);
                        } catch (java.net.ConnectException ce2) {
                            return "{\"code\":-1,\"msg\":"
                                    + JSONObject.quote("script runtime Connection refused: " + String.valueOf(ce2.getMessage()))
                                    + "}";
                        }
                    }
                } else if (!drpyBase.isEmpty() && !sameRuntime(drpyBase, jsBase)) {
                    if (!isProbeCall()) core.LogBuffer.warn("runtime", "jsRuntime 不可达（" + jsBase + "）→ 改发 drpy");
                    try {
                        return postToScriptRuntime(drpyBase, site, api, action, body);
                    } catch (java.net.ConnectException ce2) {
                        if (!isProbeCall()) clearDrpyRuntimeState();
                        return "{\"code\":-1,\"msg\":"
                                + JSONObject.quote("script runtime Connection refused: " + String.valueOf(ce2.getMessage()))
                                + "}";
                    }
                }
            }
            // 独立 Python 引擎不可达 → 回落 jsRuntime 再试一次（老部署 pyrt 在 jsRuntime 上）
            String jsNorm = jsBase.replaceAll("/$", "");
            if (usePy && !jsNorm.isEmpty() && !jsNorm.equals(base)) {
                if (!isProbeCall()) core.LogBuffer.warn("runtime", "pyRuntimeAddr 不可达（" + base + "）→ 回落 jsRuntime");
                try {
                    return postToScriptRuntime(jsBase, site, api, action, body);
                } catch (java.net.ConnectException ce2) {
                    return "{\"code\":-1,\"msg\":"
                            + JSONObject.quote("script runtime Connection refused: " + String.valueOf(ce2.getMessage()))
                            + "}";
                }
            }
            return "{\"code\":-1,\"msg\":"
                    + JSONObject.quote(kind + " Connection refused: " + String.valueOf(ce.getMessage()))
                    + "}";
        }
    }

    /** 实际发一次 {@code POST /{site}/{action}} 给脚本运行时（js/py 共用协议）。 */
    private static String postToScriptRuntime(String base, String site, String api,
                                              String action, String body) throws IOException {
        String url = base.replaceAll("/$", "") + "/" + URLEncoder.encode(site, "UTF-8")
                + "/" + URLEncoder.encode(action, "UTF-8");
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setRequestMethod("POST");
            /*
             * ★ 超时按运行时"健康度"动态给，不要写死 30 秒。
             *
             * 写死 30 秒的代价可以算出来：只有 12 个并发槽时，
             * 一轮 30 秒预算最多只能试 12 个脚本源（12×30÷30）。
             * 而配置里脚本源动辄 200+ 个、且全指向同一个运行时 ——
             * 运行时一挂，这 200 多个源会逐个耗尽 30 秒，把 jar 源彻底饿死。
             * 实测 OECT：第一轮 returned=45、第二轮起全是 0。
             *
             * 改成"正常 8 秒 / 熔断期 1 秒"：
             *   - 运行时正常时多数源 1~2 秒返回，8 秒足够，不误杀
             *   - 运行时挂了时 1 秒快速失败，12 槽 × 30 秒能过 360 个源
             *   - 源**一个都不跳过**，只是"快速证明它现在不可用"，
             *     运行时一旦恢复，下一次调用就能在 1 秒内成功并自动闭合熔断
             */
            // 探测必须拿到真实超时结果，不能因生产熔断/慢源被压成快速超时
            boolean open = !isProbeCall() && (scriptRuntimeBreakerOpen() || scriptSiteSlow(site));
            int t = open ? SCRIPT_RUNTIME_FAST_TIMEOUT_MS : SCRIPT_RUNTIME_TIMEOUT_MS;
            c.setConnectTimeout(Math.min(t, 3_000));
            c.setReadTimeout(t);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            // 脚本地址可能是 .js，也可能以 ./ 开头（相对配置根）。原样传，
            // 由运行时按自己的方式解析——两个地方各猜一次一定会不一致。
            c.setRequestProperty("X-DRPY-Api", URLEncoder.encode(api, "UTF-8"));
            String ext = EXT.getOrDefault(site, "");
            if (!ext.isEmpty()) c.setRequestProperty("X-DRPY-Ext", URLEncoder.encode(ext, "UTF-8"));
            c.getOutputStream().write((body == null ? "{}" : body).getBytes(StandardCharsets.UTF_8));
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String text = read(in);
            if (code >= 400) {
                return "{\"code\":-1,\"msg\":" + JSONObject.quote("js runtime HTTP " + code + ": " + (text.length() > 200 ? text.substring(0, 200) : text)) + "}";
            }
            String out = emptyFallback(action, text);
            // 脚本源的 play 输出同样要走归一化：否则 manga:// / pics:// 图集
            // 和多画质对象都原样透传，前端只能按“加密串”处理。
            if ("play".equals(action)) out = normalizePlay(out);
            return out;
        } finally {
            c.disconnect();
        }
    }

    /**
     * 这次调用有没有真的拿到内容（区别于"结构合法但空"）。
     *
     * <p><b>为什么不能复用 {@link #isErrorPayload}</b>：drpy 任务超时后返回
     * 空 body，`callScriptRuntime` 用 `emptyFallback` 把它兜成 `{"list":[]}` —
     * 结构完全合法、`code` 字段都没有，`isErrorPayload` 判成成功。
     * 于是"慢且没产出"的源在健康表里记成一次成功，永远不会降档，
     * 每轮继续烧 3~6 秒（实测 OECT 近百个这样的源）。
     *
     * <p>判据按动作区分：
     * <ul>
     *   <li>search：`list` 非空才算有产出（空数组 = 没搜到，但网络是通的）</li>
     *   <li>detail / home / category / play / action / proxy：响应体非空即可</li>
     * </ul>
     */
    private static boolean hasRealPayload(String action, String out) {
        if (out == null) return false;
        String t = out.trim();
        if (t.isEmpty()) return false;
        if (isErrorPayload(t)) return false;
        if ("search".equals(action)) {
            try {
                JSONArray list = new JSONObject(t).optJSONArray("list");
                return list != null && list.length() > 0;
            } catch (Exception e) {
                return false;
            }
        }
        // 其余动作只要不是空壳就行
        return !"{}".equals(t) && !"[]".equals(t);
    }

    /** spider 把错误写进 body（{"code":-1,...}）时也算失败。 */
    private static boolean isErrorPayload(String out) {
        if (out == null) return true;
        String t = out.trim();
        if (!t.startsWith("{")) return false;
        try {
            JSONObject o = new JSONObject(t);
            return o.optInt("code", 0) < 0;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * spider 返回空串时补一个结构合法的空结果。
     *
     * <p><b>为什么需要</b>：{@code Spider} 基类的 {@code detailContent} /
     * {@code searchContent} / {@code playerContent} 默认实现都是 {@code return ""}。
     * 没覆盖这些方法的源（实测 {@code Douban} 就没有 {@code detailContent}）
     * 会让宿主原样透传空 body，客户端 {@code JSON.parse("")} 抛异常，
     * 只能显示"后端返回空响应（服务可能正在重启）"——把"这个源不支持详情"
     * 误报成"后端挂了"，排查方向完全错。
     *
     * <p>空 body 违反 HTTP API 契约，兜底成空结构后客户端能正常走"无数据"分支。
     */
    /**
     * detail 返回的线路表缓存：`site|vod_id` → `vod_play_from` 按 `$$$` 拆分后的列表。
     *
     * <p><b>为什么必须缓存</b>：CatVod 的 {@code playerContent(flag, id, flags)}
     * 第三个参数就是这张线路表。部分 spider（实测 AppRJ / Jpys / AppGet）
     * 在内部用 {@code flags.indexOf(flag)} 的结果去取 {@code vod_play_url}
     * 的第 N 组地址 —— 传空 List 时下标是 -1，直接
     * {@code ArrayIndexOutOfBoundsException}。前端逐条线路都收到「该线路暂不可用」，
     * 用户看到的就是「所有线路都播不了」，而弹幕正常（弹幕不走这条链路）。
     *
     * <p>上限 256 条 LRU：一个剧 4~10 条线路，足够覆盖「详情 → 播放」的窗口，
     * 又不会把几十个站点的详情常驻内存（iOS 的 JVM 堆只有 ~500MB）。
     */
    private static final Map<String, List<String>> PLAY_FLAGS =
            new LinkedHashMap<String, List<String>>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, List<String>> eldest) {
                    return size() > 256;
                }
            };

    /** 从 detailContent 的响应里抽取每个条目的线路表（只取前 32 条，批量详情够用）。 */
    private static void rememberPlayFlags(String site, String detailJson) {
        if (detailJson == null || detailJson.isEmpty()) return;
        try {
            JSONArray list = new JSONObject(detailJson).optJSONArray("list");
            if (list == null) return;
            int n = Math.min(list.length(), 32);
            for (int i = 0; i < n; i++) {
                JSONObject v = list.optJSONObject(i);
                if (v == null) continue;
                String from = v.optString("vod_play_from", "");
                String id = v.optString("vod_id", "");
                if (from.isEmpty() || id.isEmpty()) continue;
                List<String> flags = new ArrayList<>();
                for (String f : from.split("\\$\\$\\$")) {
                    if (!f.isEmpty()) flags.add(f);
                }
                if (flags.isEmpty()) continue;
                synchronized (PLAY_FLAGS) {
                    PLAY_FLAGS.put(site + "|" + id, flags);
                }
            }
        } catch (Throwable ignored) {
            // 缓存失败不影响详情响应；play 时会退化到原来的空表行为
        }
    }

    /** 取缓存；未命中返回空表（与历史行为一致，再靠 play 里的补详情重试兜底）。 */
    private static List<String> playFlagsFor(String site, String id) {
        synchronized (PLAY_FLAGS) {
            List<String> v = PLAY_FLAGS.get(site + "|" + id);
            return v == null ? new ArrayList<String>() : v;
        }
    }

    private static String emptyFallback(String action, String raw) {
        if (raw != null && !raw.trim().isEmpty()) return raw;
        switch (action) {
            case "detail":
            case "category":
            case "search":
                return "{\"list\":[]}";
            case "home":
                return "{\"class\":[],\"filters\":{}}";
            case "play":
                return "{\"parse\":0,\"url\":\"\",\"msg\":\"该源未提供播放地址\"}";
            case "action":
                return "";
            default:
                return raw == null ? "" : raw;
        }
    }

    private static String callRaw(Object o, String action, JSONObject b, String site) throws Exception {
        synchronized (o) {
            switch (action) {
                case "home":
                    return str(method(o, "homeContent", boolean.class).invoke(o, true));
                case "category": {
                    String id = b.optString("id", b.optString("tid", ""));
                    String page = b.optString("page", b.optString("pg", "1"));
                    HashMap<String, String> filters = new HashMap<>();
                    JSONObject f = b.optJSONObject("filters");
                    if (f != null) {
                        // android-json 的 JSONObject 没有 keySet()，用 keys()
                        java.util.Iterator<String> it = f.keys();
                        while (it.hasNext()) {
                            String k = it.next();
                            filters.put(k, f.optString(k, ""));
                        }
                    }
                    return str(method(o, "categoryContent", String.class, String.class, boolean.class, HashMap.class)
                            .invoke(o, id, page, true, filters));
                }
                case "detail": {
                    String id = b.optString("id", b.optString("ids", ""));
                    // CatVod 约定 ids 是逗号分隔的多个 id（批量详情）。
                    // 但部分源（实测 SP360）的 id 本身就是 JSON 字符串，里面含逗号，
                    // 无条件 split 会把 JSON 切碎 → spider 里 JSONObject 解析抛
                    // "Unterminated object" → 详情页 500、这个源永远播不了。
                    // 所以：看起来像 JSON 的 id 整串传，不拆。
                    String t = id.trim();
                    java.util.List<String> ids = (t.startsWith("{") || t.startsWith("["))
                            ? new ArrayList<>(Arrays.asList(id))
                            : new ArrayList<>(Arrays.asList(id.split(",")));
                    String raw = str(method(o, "detailContent", List.class).invoke(o, ids));
                    rememberPlayFlags(site, raw);
                    return raw;
                }
                case "search": {
                    String wd = b.optString("wd", "");
                    String pg = b.optString("pg", "1");
                    return invokeSearch(o, wd, pg, site);
                }
                case "play": {
                    String flag = b.optString("flag", "");
                    String id = b.optString("id", "");
                    /*
                     * ★ CatVod 的第三个参数是「详情里所有线路的 flag」。
                     * 有些 spider（实测 AppRJ / Jpys / AppGet）在 playerContent 里
                     * 用 flag 在 flags 里的下标去取 vod_play_url 的第 N 组，
                     * 传空 List 就等于让它们拿 -1 当地址下标 →
                     * ArrayIndexOutOfBoundsException → 前端逐条提示"该线路暂不可用"，
                     * 用户看到的就是"所有线路都播不了"（弹幕却正常，因为弹幕不走这条）。
                     * flags 由 detail 时缓存，详见 rememberPlayFlags()。
                     */
                    java.util.List<String> flags = playFlagsFor(site, id);
                    try {
                        return normalizePlay(str(method(o, "playerContent", String.class, String.class, List.class)
                                .invoke(o, flag, id, flags)));
                    } catch (java.lang.reflect.InvocationTargetException ite) {
                        // 某些 spider 的 playerContent 对 id 格式很敏感（例如 Jpys 会抛
                        // ArrayIndexOutOfBoundsException）。这里降级成一条可读错误，
                        // 而不是让整个请求 500，前端可以提示用户换线路。
                        Throwable cause = ite.getCause() == null ? ite : ite.getCause();
                        /*
                         * 缓存没热的情况（重启后从历史/收藏直接进播放页，没先拉 detail）：
                         * 补一次 detailContent 把 flags 建起来，再重试一次。
                         * 只在「空 flags + 越界」时做，正常播放不付这个代价。
                         */
                        if (flags.isEmpty() && cause instanceof ArrayIndexOutOfBoundsException) {
                            try {
                                java.util.List<String> ids = new ArrayList<>(Arrays.asList(id.split(",")));
                                String raw = str(method(o, "detailContent", List.class).invoke(o, ids));
                                rememberPlayFlags(site, raw);
                                java.util.List<String> again = playFlagsFor(site, id);
                                if (!again.isEmpty()) {
                                    return normalizePlay(str(method(o, "playerContent",
                                            String.class, String.class, List.class)
                                            .invoke(o, flag, id, again)));
                                }
                            } catch (Throwable ignored) {
                                // 补详情的失败不覆盖原始错误：原始错误更有诊断价值
                            }
                        }
                        return new JSONObject()
                                .put("parse", 1)
                                .put("url", "")
                                .put("msg", "该线路暂不可用：" + cause.getClass().getSimpleName())
                                .toString();
                    }
                }
                case "live": {
                    // CatVod 契约：liveContent(String url) 返回频道组数组。
                    // url 来自 config 的 lives 表，没配就传空串——
                    // 多数 spider 用不到这个参数，但要避免把 null 传进去触发 NPE。
                    String url = b.optString("url", "");
                    return normalizeLive(str(method(o, "liveContent", String.class).invoke(o, url)));
                }
                case "action":
                    return str(method(o, "action", String.class).invoke(o, b.optString("action", "")));
                default:
                    throw new IllegalArgumentException("unknown action: " + action);
            }
        }
    }

    /**
     * 调用 spider 的搜索，兼容 2 参与 3 参两种重载。
     *
     * <p><b>这是个真实的坑</b>：spider 基类同时声明了
     * {@code searchContent(key, quick)} 与 {@code searchContent(key, quick, pg)}，
     * 而基类的默认实现返回 {@code ""}。
     *
     * <p>部分 spider（实测 {@code AppYQK}）<b>只覆盖了 2 参版本</b>。
     * 如果宿主无条件调 3 参版，就会落到基类默认实现，<b>静默返回空串</b>——
     * 表现为"搜索永远没结果，但首页正常、也不报错"。
     *
     * <p>策略：先试 3 参（带分页，更完整），结果为空再退回 2 参。
     * 两者都空就是真的没结果。
     */
    private static String invokeSearch(Object spider, String wd, String pg, String site) {
        if (System.getenv("TV_DEBUG_INIT") != null) {
            System.out.println("[search] site=" + site + " wdLen=" + wd.length()
                    + " pg=" + pg + " spider=" + spider.getClass().getName()
                    + "@" + Integer.toHexString(System.identityHashCode(spider)));
        }
        String out = "";
        System.out.println("[search] site=" + site + " cls="
                + (spider == null ? "null" : spider.getClass().getName())
                + " wd=[" + wd + "] pg=" + pg);
        try {
            out = str(method(spider, "searchContent", String.class, boolean.class, String.class)
                    .invoke(spider, wd, false, pg));
        } catch (Throwable ignored) {
            // 没有 3 参重载，或执行异常 → 走 2 参
        }
        System.out.println("[search] 3-arg len=" + (out == null ? -1 : out.length())
                + " emptyList=" + isEmptyList(out == null ? "" : out));
        if (out != null && !out.trim().isEmpty() && !isEmptyList(out)) return out;

        try {
            String two = str(method(spider, "searchContent", String.class, boolean.class)
                    .invoke(spider, wd, false));
            System.out.println("[search] 2-arg len=" + (two == null ? -1 : two.length()));
            // 2 参有内容就优先用它；否则保留 3 参的原始返回（可能是带分页信息的空结构）
            if (two != null && !two.trim().isEmpty() && !isEmptyList(two)) return two;
            if (out != null && !out.trim().isEmpty()) return out;
            /*
             * ★ 快搜通道（quick=true）必须补一次。
             *
             * 踩过（2026-11-23 aiwex 加密源）：它的 searchContent 在 quick=false 时
             * 直接返回空，**0.02 秒、一个网络请求都不发**；同一份 jar 在 TVBox /
             * 影视仓里能搜到，因为它们的聚合搜索默认就是 quick=true。
             * 我们原来只试 false，于是"首页正常、搜索永远空、也不报错"。
             */
            try {
                String quick = str(method(spider, "searchContent", String.class, boolean.class)
                        .invoke(spider, wd, true));
                if (core.LogBuffer.debugEnabled()) {
                    core.LogBuffer.debug("search", "2-arg(quick) " + site + " len="
                            + (quick == null ? -1 : quick.length()));
                }
                if (quick != null && !quick.trim().isEmpty() && !isEmptyList(quick)) return quick;
            } catch (Throwable ignored) {
                // 没有这个重载或执行异常：保持原来的空结果
            }
            /*
             * 3 参 + quick=true：TVBox 的"快速搜索"走的就是这个重载。
             * 有些源把快/慢两条链路分开实现，只补 2 参仍然拿不到（实测 aiwex Wex 系）。
             */
            try {
                String q3 = str(method(spider, "searchContent", String.class, boolean.class, String.class)
                        .invoke(spider, wd, true, pg));
                if (core.LogBuffer.debugEnabled()) {
                    core.LogBuffer.debug("search", "3-arg(quick) " + site + " len="
                            + (q3 == null ? -1 : q3.length()));
                }
                if (q3 != null && !q3.trim().isEmpty() && !isEmptyList(q3)) return q3;
            } catch (Throwable ignored) {
            }
            return two == null ? "" : two;
        } catch (Throwable t) {
            // ★ 只记 t.toString() 得到的是 "java.lang.reflect.InvocationTargetException"，
            //   真实原因（NoSuchMethod / NPE / 源站异常）全在 cause 里。踩过：TV 上几十条
            //   一模一样的 "2-arg failed: InvocationTargetException"，既不知道是哪个源，
            //   也不知道为什么 —— 等于没记。这里解包到最内层并带上站点名。
            //
            // ★ 2026-11-27 审计修正两处：
            //   ① 级别 error → warn：这是**源包配置问题**（缺类/VerifyError），
            //      不是后端故障。原来每次全新搜索都写 19 条 error（占缓冲 91% 字节），
            //      面板的"错误数"因此永远在报警，真正的 500 反而没记。
            //   ② 消息只留第一行：VerifyError 的 getMessage 带整段
            //      "Exception Details: Location…"，实测 620B/条，把缓冲撑爆。
            Throwable root = unwrap(t);
            String detail = site + ": " + root.getClass().getSimpleName()
                    + (root.getMessage() == null ? "" : " — " + firstLine(root.getMessage()));
            core.LogBuffer.warn("search", "源不可用 " + detail);
            return out == null ? "" : out;
        }
    }

    /** 剥掉 InvocationTargetException / ExceptionInInitializerError 这层包装。 */
    private static Throwable unwrap(Throwable t) {
        Throwable c = t;
        while (c.getCause() != null && c.getCause() != c
                && (c instanceof java.lang.reflect.InvocationTargetException
                    || c instanceof ExceptionInInitializerError
                    || c instanceof java.lang.reflect.UndeclaredThrowableException)) {
            c = c.getCause();
        }
        return c;
    }

    /** 判断 spider 返回的 JSON 是否"列表为空"（{@code {"list":[]}} 之类）。 */
    private static boolean isEmptyList(String json) {
        try {
            JSONObject o = new JSONObject(json);
            JSONArray list = o.optJSONArray("list");
            return list != null && list.length() == 0;
        } catch (Throwable t) {
            return false;
        }
    }

    private static Method method(Object o, String name, Class<?>... types) throws NoSuchMethodException {
        Method m = o.getClass().getMethod(name, types);
        return m;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    /**
     * CatVod 的 play 结果里 url 有三种形状，前端只想要一个可用地址：
     *
     * <ul>
     *   <li>字符串：直接用；</li>
     *   <li>对象 {@code {"values":[{"n":"高清","v":"http://..."}],"position":0}}：
     *       CatVodSpider 现行画质形状，取 position 指向的那一项；</li>
     *   <li>数组：老式 {@code ["标清","http://a","高清","http://b"]} 成对写法，
     *       或纯地址 {@code ["http://a","http://b"]}。取第一个 http。</li>
     * </ul>
     *
     * <p>不管哪种形状都额外输出 {@code qualities:[{name,url}]}——
     * 归一化只该"多给一份可切换清单"，不该把标签信息丢掉：
     * 原实现把数组换成单串后，画质名就永久消失了。
     *
     * <p>{@code skips} / {@code subs} / {@code position} 原样透传，不做单位换算：
     * 它们的单位是**毫秒**（CatVodSpider 的 {@code Demo.skips()} 与
     * {@code Response.position()} 都按毫秒校验），换成本地口径会在两处各错一次。
     */
    private static String normalizePlay(String raw) {
        if (raw == null || raw.isEmpty()) return "{}";
        try {
            JSONObject o = new JSONObject(raw);
            JSONArray qualities = new JSONArray();
            Object u = o.opt("url");

            /*
             * 漫画/图集源的播放地址不是媒体流，而是 manga:// / pics:// +
             * 图片直链列表（&& 分隔）。老逻辑把它当成“加密串”丢给解析器，
             * 结果是配置里没有解析器就判失败。这里折成 images 数组交给前端
             * 图集阅读器，并关掉 parse：这类协议不需要任何网页解析。
             */
            if (u instanceof String && isImageListUrl((String) u)) {
                JSONArray images = new JSONArray();
                // 第一个元素还带着 manga:// / pics://，先剥掉再拆
                String imageBody = ((String) u).trim();
                imageBody = imageBody.substring(imageBody.indexOf("://") + 3);
                for (String p : imageBody.split("&&")) {
                    String img = p.trim();
                    if (!img.isEmpty()) images.put(img);
                }
                if (images.length() > 0) {
                    o.put("images", images);
                    o.put("parse", 0);
                }
            }

            if (u instanceof JSONObject) {
                JSONObject q = (JSONObject) u;
                JSONArray values = q.optJSONArray("values");
                int picked = -1;
                if (values != null) {
                    for (int i = 0; i < values.length(); i++) {
                        JSONObject v = values.optJSONObject(i);
                        if (v == null) continue;
                        String name = v.optString("n", "");
                        String url = v.optString("v", "");
                        if (url.isEmpty()) continue;
                        qualities.put(new JSONObject().put("name", name).put("url", url));
                        if (picked < 0 && i == q.optInt("position", 0)) picked = qualities.length() - 1;
                    }
                    if (picked < 0 && qualities.length() > 0) picked = 0;
                }
                o.put("url", picked < 0 ? "" : qualities.getJSONObject(picked).optString("url", ""));
            } else if (u instanceof JSONArray) {
                JSONArray arr = (JSONArray) u;
                // 成对写法：偶数位是标签、奇数位是地址。
                // 判定必须同时要求"奇数位是 http"且"偶数位不是 http"——
                // 只看奇数位会把纯地址列表 ["http://a","http://b"] 误读成
                // "标签=http://a, 地址=http://b"（实测踩过）。
                boolean paired = arr.length() >= 2 && arr.length() % 2 == 0;
                for (int i = 0; paired && i < arr.length(); i += 2) {
                    if (arr.optString(i, "").startsWith("http")
                            || !arr.optString(i + 1, "").startsWith("http")) paired = false;
                }
                String chosen = null;
                if (paired) {
                    for (int i = 0; i < arr.length(); i += 2) {
                        String url = arr.optString(i + 1, "");
                        qualities.put(new JSONObject()
                                .put("name", arr.optString(i, "")).put("url", url));
                        if (chosen == null) chosen = url;
                    }
                } else {
                    for (int i = 0; i < arr.length(); i++) {
                        String s = arr.optString(i, "");
                        if (s.startsWith("http")) {
                            qualities.put(new JSONObject().put("name", "").put("url", s));
                            if (chosen == null) chosen = s;
                        }
                    }
                }
                /*
                 * 同一批候选里既有直链文件又有 HLS 清单时优先挑清单：
                 * 没有扩展名的直链会被前端 looksLikeHls 的第三条规则当清单交给 hls.js
                 * 去拉，hls.js 要读完整个 700MB 才会报 manifestParsingError，12 秒的
                 * 起播看门狗先把它判死（2026-12-16 共和动漫实测：sns-video-*.xhscdn
                 * 的无扩展名 mp4 + 一个 .m3u8；挑第一个是 mp4 → 起播失败）。
                 */
                if (chosen != null) {
                    for (int i = 0; i < qualities.length(); i++) {
                        String q = qualities.optJSONObject(i).optString("url", "");
                        String ql = q.toLowerCase(Locale.ROOT);
                        if (ql.contains(".m3u8") || ql.contains("mpegurl")) {
                            chosen = q;
                            break;
                        }
                    }
                }
                o.put("url", chosen == null ? "" : chosen);
            }

            if (qualities.length() > 0) o.put("qualities", qualities);

            Object h = o.opt("header");
            if (h instanceof JSONObject) {
                o.put("header", ((JSONObject) h).toString());
            }
            return o.toString();
        } catch (Exception e) {
            return raw;
        }
    }

    /** 图片协议列表只有这两个现实来源；扩展时同步改前端 imagesFrom()。 */
    private static boolean isImageListUrl(String url) {
        if (url == null) return false;
        String t = url.trim().toLowerCase(java.util.Locale.ROOT);
        return t.startsWith("manga://") || t.startsWith("pics://");
    }

    /**
     * 直播结果归一化。
     *
     * <p>CatVod 约定是 `[{name, channel:[{name, urls:[...]}]}]`，但实测三种写法都有：
     * 顶层是数组、顶层是 `{data:[...]}`、或者干脆返回空串。前端只认数组，
     * 所以这里统一：非数组一律当空，单对象包成单元素数组。
     *
     * <p>`urls` 里每项形如 `http://x.m3u8$频道名`（`$` 后是备用显示名），
     * 这个 `$` 不能在这里剥——前端要用它做"同一频道的多线路"。
     */
    private static String normalizeLive(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "[]";
        try {
            String t = raw.trim();
            if (t.startsWith("[")) return t;
            JSONObject o = new JSONObject(t);
            JSONArray data = o.optJSONArray("data");
            if (data != null) return data.toString();
            JSONArray list = o.optJSONArray("list");
            if (list != null) return list.toString();
            // 单个组对象
            if (o.has("channel")) return "[" + t + "]";
            return "[]";
        } catch (Exception e) {
            return "[]";
        }
    }

    // ---------------------------------------------------------------- parse

    /**
     * `parses` 表里的一条。
     *
     * <p>字段语义照抄 CatVod：`type` 决定怎么解析，`url` 是解析服务的基址，
     * `ext.header` 是请求头，`ext.flag` 是"适配哪些播放线路"。
     */
    private static final class ParseEntry {
        String name = "";
        int type = 0;
        String url = "";
        JSONObject header = new JSONObject();
        List<String> flags = new ArrayList<>();
        /** ext 的原始 JSON 文本；type 2/3 要把整个 ext 编码后传给 jar 里的 parser 类 */
        String extJson = "";
    }

    /** 读数据目录 config.sites.json 的 parses 表；缺文件/坏 JSON 都返回空列表。 */
    private static List<ParseEntry> loadParses(String site) {
        return parseEntries(tableForSite(site, "parses"));
    }

    /** parses 表数组 → ParseEntry 列表（顶层表与包内表共用同一种行形状）。 */
    private static List<ParseEntry> parseEntries(JSONArray arr) {
        List<ParseEntry> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            ParseEntry e = new ParseEntry();
            e.name = o.optString("name", "");
            e.type = o.optInt("type", 0);
            e.url = o.optString("url", "");
            JSONObject ext = o.optJSONObject("ext");
            if (ext != null) {
                // optString 对对象返回的是它的 JSON 文本，正好是下发给 parser 的形态
                e.extJson = ext.toString();
                JSONObject h = ext.optJSONObject("header");
                if (h != null) e.header = h;
                JSONArray f = ext.optJSONArray("flag");
                if (f != null) {
                    for (int j = 0; j < f.length(); j++) e.flags.add(f.optString(j, ""));
                }
            } else {
                String raw = o.optString("ext", "");
                if (raw.startsWith("{")) e.extJson = raw;
            }
            out.add(e);
        }
        return out;
    }

    /**
     * `POST /api/parse`（也支持 GET 带 query，方便 curl）。
     *
     * <p>请求：{@code {"url":"https://site/v/123.html","flag":"线路1","name":"可选"}}
     * <br>响应：{@code {"ok":true,"url":"...","header":"{...}","from":"解析器名"}}
     *
     * <p><b>type 0 怎么处理</b>：上游是 WebView 嗅探。服务端没有浏览器内核，
     * 这里退一步抓 HTML 按特征找地址（见 tryPageSniff）——能覆盖苹果CMS 系与
     * 「JSON 里塞 m3u8」的页面，纯 JS 拼算的地址依然拿不到。返回的 {@code note}
     * 会说明是哪种命中方式，前端据此判断可信度，不会假装成功。
     *
     * <p><b>type 2/3 怎么处理</b>：{@code url} 是 jar 内 parser 类的后缀
     * （{@code Json<后缀>} / {@code Mix<后缀>}），反射调用，语义照抄
     * Fongmi 的 {@code JarLoader.jsonExt/jsonExtMix}。
     *
     * <p><b>type 4 的真实语义</b>（读 Fongmi `ParseJob.superParse` 确认）：
     * 并行跑所有 type 1 与 type 0，先成功者胜。我们这里的并发池对四种类型
     * 一视同仁地并发，"先成功者胜"的语义不变。
     */
    private static void handleParse(HttpExchange ex) throws Exception {
        String body = read(ex.getRequestBody());
        JSONObject req;
        try {
            req = body == null || body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
        } catch (Exception e) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"bad json body\"}");
            return;
        }
        Map<String, String> q = query(ex);
        String webUrl = req.optString("url", q.getOrDefault("url", ""));
        String flag = req.optString("flag", q.getOrDefault("flag", ""));
        String only = req.optString("name", q.getOrDefault("name", ""));
        /*
         * 多包：解析器表按站点所属包取（前端 PlayView 知道当前站点）。
         * 老客户端不带 site → 走基础包顶层表，行为与改造前一致。
         */
        String site = req.optString("site", q.getOrDefault("site", ""));
        if (webUrl.isEmpty()) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"url required\"}");
            return;
        }
        // 解析目标由调用方给，和 /api/proxy/stream 一样必须挡住内网，
        // 否则这个端点就成了"能读内网 JSON"的探测口。
        //
        // ★ 但**只有真正的 http(s) 地址**才校验：站点返回的常常是**加密播放串**
        //   （咕噜的 `xfy-…`、部分站的 `X-…`），它不是 URL，也不会被我们直接
        //   请求 —— tryOneParse 只是把它拼到解析器接口后面当参数发出去。
        //   误拦它等于所有加密线路都播不了（实测 2026-11-28：Gulu 全站播放
        //   一律 403 `url not allowed`，前端表现为"点播放进不去"）。
        //   内网 URL 仍然拒：那种输入会进入 tryPageSniff 的真实抓取路径。
        String lowerUrl = webUrl.toLowerCase(java.util.Locale.ROOT);
        boolean looksLikeHttpUrl = lowerUrl.startsWith("http://") || lowerUrl.startsWith("https://");
        if (looksLikeHttpUrl && !core.UrlSafety.isSafeHttpUrl(webUrl)) {
            sendJson(ex, 403, "{\"code\":-1,\"msg\":\"url not allowed\"}");
            return;
        }
        long parseDeadline = System.currentTimeMillis() + PARSE_TIMEOUT_MS;

        List<ParseEntry> siteParses = loadParses(site);
        /*
         * 与 parseForProbe 对齐：站点所属包没带 parses 时借顶层表解析。
         * 否则探测说"能解析"、播放页却因缺包内配置失败。
         */
        boolean fallbackParses = siteParses.isEmpty();
        List<ParseEntry> topParses = fallbackParses
                ? parseEntries(core.ConfigFetch.tableOrEmpty(core.ConfigFetch.configTables(), "parses"))
                : new ArrayList<>();
        if (topParses.isEmpty()) fallbackParses = false;
        final List<ParseEntry> all = fallbackParses ? topParses : siteParses;
        List<ParseEntry> candidates = new ArrayList<>();
        for (ParseEntry e : all) {
            if (!only.isEmpty() && !only.equals(e.name)) continue;
            if (!serverSideParse(e.type)) continue;
            if (!only.isEmpty() || matchesFlag(e, flag)) candidates.add(e);
        }
        // flag 过滤后为空时退回全部可用类型（与 Fongmi getParses(type, flag) 一致：
        // ext.flag 是"优先适配"，不是"白名单"，否则一条没配 flag 的线路就全废）
        if (candidates.isEmpty() && only.isEmpty()) {
            for (ParseEntry e : all) if (serverSideParse(e.type)) candidates.add(e);
        }
        if (candidates.isEmpty()) {
            // 苹果CMS 播放页（parse=1 + 普通网页）不需要外部解析器；
            // 页面嗅探能找到直链时直接给，避免没配 parses 表就整线失败。
            JSONObject sniff = tryBuiltinSniff(webUrl, parseDeadline);
            if (sniff != null && sniff.optBoolean("ok", false)) {
                if (fallbackParses) sniff.put("fallback", true);
                sendJson(ex, 200, sniff.toString());
                return;
            }
            int unsupported = 0;
            boolean hasBrowser = false;
            for (ParseEntry e : all) {
                if (serverSideParse(e.type)) continue;
                unsupported++;
                if (e.type == 0) hasBrowser = true;
            }
            String msg;
            if (unsupported == 0) msg = "配置里没有 parses 表，无法解析";
            else if (hasBrowser) msg = "配置里的 " + unsupported + " 条解析器都依赖 WebView 嗅探，服务端跑不了";
            else msg = "配置里的 " + unsupported + " 条解析器类型服务端跑不了";
            JSONObject fail = new JSONObject().put("ok", false).put("msg", msg);
            // 告诉桌面端「这一轮值得开内置浏览器」：type 0 候选，或根本没有 parses 表
            // （服务端只能靠 tryBuiltinSniff）。type 1–3 失败不置位，避免每条死线路都
            // 多等 8s 浏览器超时。
            fail.put("browser", hasBrowser || all.isEmpty());
            sendJson(ex, 200, fail.toString());
            return;
        }

        // 并发跑：先成功者胜。用共享 BURST_POOL，并发额度由 gate 卡住（同原池 4）
        java.util.concurrent.Semaphore gate = new java.util.concurrent.Semaphore(Math.min(4, candidates.size()));
        List<Future<JSONObject>> futures = new ArrayList<>();
        for (ParseEntry e : candidates) {
            futures.add(burstSubmit(gate, () -> tryParse(e, webUrl, flag, all, site, parseDeadline)));
        }
        JSONObject lastError = null;
        long deadline = parseDeadline;
        for (Future<JSONObject> f : futures) {
            long left = deadline - System.currentTimeMillis();
            if (left <= 0) break;
            JSONObject r;
            try {
                r = f.get(left, TimeUnit.MILLISECONDS);
            } catch (Exception ignore) {
                continue; // 超时/异常都只算这一条失败，继续看别人
            }
            if (r != null && r.optBoolean("ok", false)) {
                if (fallbackParses) r.put("fallback", true);
                sendJson(ex, 200, r.toString());
                return;
            }
            if (r != null) lastError = r;
        }
        // 解析器都失败后再给页面嗅探一次机会，与 parseForProbe 对齐：
        // 源检测显示"能解析"、播放页却失败的场景就是这里漏了兜底。
        JSONObject sniff = tryBuiltinSniff(webUrl, parseDeadline);
        if (sniff != null && sniff.optBoolean("ok", false)) {
            if (fallbackParses) sniff.put("fallback", true);
            sendJson(ex, 200, sniff.toString());
            return;
        }
        JSONObject out = lastError == null ? new JSONObject() : lastError;
        out.put("ok", false);
        if (!out.has("msg")) out.put("msg", "所有解析器都没返回可用地址");
        boolean browserCandidate = false;
        for (ParseEntry e : candidates) {
            if (e.type == 0) {
                browserCandidate = true;
                break;
            }
        }
        out.put("browser", browserCandidate);
        // 告诉前端到底试了几个、还有几个是浏览器类没试——
        // 否则用户只看到"解析失败"，无法判断是源问题还是能力不足。
        // type 0 现在也会被尝试（服务端页面嗅探），所以不再统计"跳过的浏览器解析器"。
        out.put("tried", candidates.size());
        sendJson(ex, 200, out.toString());
    }

    /**
     * /api/parse 的内部入口（源探测用）：候选选择与 /api/parse 同一套，
     * 但不经过 HttpExchange —— 探测线程里没有请求上下文。
     * 返回 {ok,url,header,from,msg}。
     */
    private static JSONObject parseForProbe(String site, String webUrl, String flag) {
        JSONObject out = new JSONObject();
        try {
            long deadline = System.currentTimeMillis() + PARSE_TIMEOUT_MS;
            List<ParseEntry> all = loadParses(site);
            /*
             * 站点所属包没带 parses 时借顶层表解析，/api/parse 与这里同口径：
             * 否则探测说"能解析"、播放页却因缺包内配置失败（实测 2026-12-17
             * 抽检：jinyingzy.com 等 8 站全被误判"不能播放"）。
             * 命中时打 fallback 标，报告据此归因为"缺配置"。
             */
            boolean fallbackParses = false;
            if (all.isEmpty()) {
                List<ParseEntry> top = parseEntries(core.ConfigFetch.tableOrEmpty(core.ConfigFetch.configTables(), "parses"));
                if (!top.isEmpty()) {
                    all = top;
                    fallbackParses = true;
                }
            }
            List<ParseEntry> candidates = new ArrayList<>();
            for (ParseEntry e : all) {
                if (!serverSideParse(e.type)) continue;
                if (matchesFlag(e, flag)) candidates.add(e);
            }
            if (candidates.isEmpty()) {
                for (ParseEntry e : all) if (serverSideParse(e.type)) candidates.add(e);
            }
            if (candidates.isEmpty()) {
                // 探测链和 /api/parse 同一个兜底：播放页能嗅出直链就不算源坏。
                JSONObject sniff = tryBuiltinSniff(webUrl, deadline);
                if (sniff != null && sniff.optBoolean("ok", false)) {
                    if (fallbackParses) sniff.put("fallback", true);
                    return sniff;
                }
                out.put("ok", false).put("msg", "配置里没有可用于服务端的解析器");
                return out;
            }
            JSONObject last = null;
            for (ParseEntry e : candidates) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) break;
                try {
                    JSONObject r = tryParse(e, webUrl, flag, all, site, deadline);
                    if (r != null && r.optBoolean("ok", false)) {
                        if (fallbackParses) r.put("fallback", true);
                        return r;
                    }
                    if (r != null) last = r;
                } catch (Throwable ignored) {
                }
            }
            out.put("ok", false);
            out.put("msg", last != null && last.has("msg") ? last.optString("msg", "") : "所有解析器都没返回可用地址");
            /*
             * 解析器全失败后再给页面嗅探一次机会：候选非空时上面那条失败路径
             * 原来不试嗅探，实测会把"解析器连不上但播放页嗅得出直链"的源误杀
             * 成"解析失败"（2026-12-17 jinyingzy.com 抽检）。/api/parse 也已对齐。
             */
            JSONObject sniff = tryBuiltinSniff(webUrl, deadline);
            if (sniff != null && sniff.optBoolean("ok", false)) {
                if (fallbackParses) sniff.put("fallback", true);
                return sniff;
            }
            return out;
        } catch (Throwable t) {
            try {
                out.put("ok", false).put("msg", "解析异常: " + t);
            } catch (Throwable ignored) {
            }
            return out;
        }
    }

    /** `ext.flag` 为空表示"通用"；否则要求线路名命中其中一项（不区分大小写）。 */
    private static boolean matchesFlag(ParseEntry e, String flag) {
        if (e.flags.isEmpty()) return true;
        if (flag == null || flag.isEmpty()) return true;
        String f = flag.toLowerCase();
        for (String x : e.flags) {
            if (x != null && f.contains(x.toLowerCase())) return true;
        }
        return false;
    }

    /**
     * 没有配置任何服务端解析器时的兜底：抓播放页按特征找直链。
     * 只处理安全 http(s) 地址；失败返回 null，让调用方保留原有错误文案。
     */
    private static JSONObject tryBuiltinSniff(String webUrl, long deadline) {
        if (webUrl == null || webUrl.trim().isEmpty()) return null;
        if (!core.UrlSafety.isSafeHttpUrl(webUrl)) return null;
        ParseEntry e = new ParseEntry();
        e.name = "内置嗅探";
        return tryPageSniff(e, webUrl, deadline);
    }

    /**
     * 跑一条 type1 解析器：{@code GET {entry.url}{webUrl}}，从 JSON 里取 url。
     *
     * <p>响应形状兼容两种（实测上游 `readJsonResult` 就是这么读的）：
     * 顶层 {@code url}，或 {@code data.url}。
     * 同时把响应里的 ua/referer/cookie 收进 header 带回播放器——
     * 解析出的地址大多需要和解析服务一致的 Referer 才能播。
     */
    private static JSONObject tryOneParse(ParseEntry e, String webUrl, long deadline) {
        JSONObject out = new JSONObject();
        HttpURLConnection c = null;
        try {
            out.put("from", e.name);
            long left = remainingMs(deadline);
            if (left <= 0) return parseFail(out, "解析超时");
            String target = e.url + webUrl; // CatVod 是字符串直拼，不是 URL 编码
            c = (HttpURLConnection) new URL(target).openConnection();
            int wait = (int) Math.min(Integer.MAX_VALUE, Math.max(1L, left));
            c.setConnectTimeout(Math.min(6_000, wait));
            c.setReadTimeout(Math.min(10_000, wait));
            c.setRequestProperty("User-Agent", "Mozilla/5.0");
            java.util.Iterator<String> hk = e.header.keys();
            while (hk.hasNext()) {
                String key = hk.next();
                c.setRequestProperty(key, e.header.optString(key, ""));
            }
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) {
                out.put("ok", false).put("msg", "解析接口 HTTP " + code);
                return out;
            }
            String text = read(c.getInputStream());
            return resultFromParser(new JSONObject(text), e.header, e.name);
        } catch (Exception ex) {
            // android-json 的 put 抛受检异常，catch 里不能再抛
            try {
                out.put("ok", false).put("msg", "解析失败：" + ex.getClass().getSimpleName());
            } catch (Exception ignored) {
                /* 构造错误响应都失败就只能返回空对象 */
            }
            return out;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** type 1/2/3 服务端都能跑；type 0 用页面嗅探近似（见 tryPageSniff）。 */
    private static boolean serverSideParse(int type) {
        return type == 0 || type == 1 || type == 2 || type == 3;
    }

    /** 按 type 分派：1 走 HTTP 直连，2/3 反射 jar 里的 parser 类，0 走页面嗅探。 */
    private static JSONObject tryParse(ParseEntry e, String webUrl, String flag,
                                       List<ParseEntry> all, String site, long deadline) {
        if (e.type == 2) return tryJsonExt(e, webUrl, all, site, deadline);
        if (e.type == 3) return tryJsonMix(e, webUrl, flag, all, site, deadline);
        if (e.type == 0) return tryPageSniff(e, webUrl, deadline);
        return tryOneParse(e, webUrl, deadline);
    }

    /**
     * type 0 的服务端近似实现。
     *
     * <p>上游是「开 WebView 打开播放页，拦请求拿媒体地址」。JVM 宿主里没有浏览器内核，
     * 所以这里退一步：抓 HTML，按常见播放页的特征找地址。覆盖的是苹果CMS 系的
     * {@code player_aaaa} 与「JSON 里塞 m3u8」两类（占网页源绝大多数），
     * 纯前端算出来的地址（JS 拼签名）依然拿不到——那种只能靠客户端 WebView。
     *
     * <p>返回的 header 带 Referer=页面地址：这类地址几乎都校验 Referer。
     */
    private static JSONObject tryPageSniff(ParseEntry e, String webUrl, long deadline) {
        JSONObject out = new JSONObject();
        try {
            out.put("from", e.name);
            if (remainingMs(deadline) <= 0) return parseFail(out, "解析超时");
            String page = e.url.isEmpty() ? webUrl : e.url + webUrl; // 与 startWeb 的拼接方式一致
            if (!core.UrlSafety.isSafeHttpUrl(page)) return parseFail(out, "播放页地址不被允许");
            String[] got = fetchText(page, webUrl, 2, deadline);
            if (got == null) return parseFail(out, "播放页抓取失败");
            String[] hit = sniffMediaUrls(got[0], got[1]);
            if (hit == null) return parseFail(out, "页面里没有找到可播放地址（可能需要 JS 渲染）");
            /*
             * 第一档（player_config）拿到的是**播放器初始化参数**，不等于媒体地址。
             * MacCMS 有两种常见形态正好踩这里：
             *   · url 是下一层播放页（/play/123-1-1.html）
             *   · encrypt:1 时 url 是 base64
             * 不校验就直接 ok:true 返回，播放器看到的是"manifest 解析失败"，
             * 而且**永远等不到换线**——错误被归因成解码/清单问题。
             *
             * 只多跟一层：再深就不是嗅探，是把别人的站当爬虫代理了。
             */
            String resolved = resolveSniffedMedia(hit[0], got[1], 1, deadline);
            if (resolved == null) {
                return parseFail(out, "播放页没有给出媒体地址（可能是加密或需要 JS 渲染）");
            }
            if (!resolved.equals(hit[0])) {
                out.put("note", (hit[1].isEmpty() ? "" : hit[1] + "+") + "resolved");
            }
            hit = new String[]{resolved, hit[1]};
            // rules 表是否决/确认层：命中 exclude 就换下一个候选，命中 regex 就直接采信。
            // 三档正则只认"长得像媒体地址"，分不清正片和广告 CDN；rules 是配置作者
            // 针对具体站点写的，可信度更高。没有 rules 表时 ruleVerdict 返回 null，
            // 保持原行为不变。
            if (Boolean.FALSE.equals(ruleVerdict(page, hit[0]))) {
                String[] alt = sniffNextCandidate(got[0], got[1], hit[0], page);
                if (alt == null) return parseFail(out, "候选地址被 rules 表排除");
                hit = alt;
            }
            JSONObject header = new JSONObject();
            header.put("Referer", got[1]);
            header.put("User-Agent", "Mozilla/5.0");
            out.put("ok", true).put("url", hit[0]).put("header", header.toString());
            if (!hit[1].isEmpty()) out.put("note", hit[1]);
            return out;
        } catch (Throwable t) {
            return parseFail(out, "页面嗅探失败：" + t.getClass().getSimpleName());
        }
    }

    /**
     * 抓页面；{@code depth} 是还能跟几层 iframe。
     *
     * <p>返回 {@code {html, finalUrl}}，finalUrl 用来把相对地址补全、并作为 Referer。
     * 每跳都过严格 SSRF 校验：iframe 的地址来自对方页面，不能无条件信任。
     */
    private static String[] fetchText(String url, String referer, int depth, long deadline) {
        HttpURLConnection c = null;
        try {
            if (remainingMs(deadline) <= 0) return null;
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setInstanceFollowRedirects(false);
            int wait = (int) Math.min(Integer.MAX_VALUE, Math.max(1L, remainingMs(deadline)));
            c.setConnectTimeout(Math.min(6_000, wait));
            c.setReadTimeout(Math.min(8_000, wait));
            c.setRequestProperty("User-Agent", "Mozilla/5.0");
            c.setRequestProperty("Referer", referer);
            int code = c.getResponseCode();
            String location = c.getHeaderField("Location");
            if (code >= 300 && code < 400 && location != null && depth > 0) {
                String next = new URL(new URL(url), location).toString();
                if (!core.UrlSafety.isSafeHttpUrl(next)) return null;
                c.disconnect();
                return fetchText(next, referer, depth - 1, deadline);
            }
            if (code < 200 || code >= 300) return null;
            String text = readLimited(c.getInputStream(), 600_000);
            String base = c.getURL() == null ? url : c.getURL().toString();
            // 页面里常把播放器地址放在 iframe：跟一层（同源才跟，避免变成任意外链抓取器）
            String iframe = firstIframe(text, base);
            if (iframe != null && depth > 0 && sameOrigin(iframe, base)
                    && core.UrlSafety.isSafeHttpUrl(iframe)) {
                String[] inner = fetchText(iframe, base, depth - 1, deadline);
                if (inner != null && sniffMediaUrls(inner[0], inner[1]) != null) return inner;
            }
            return new String[]{text, base};
        } catch (Throwable t) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 读最多 max 字节：播放页再大也只需要头部这些字符。 */
    private static String readLimited(InputStream in, int max) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            int take = Math.min(n, max - total);
            if (take <= 0) break;
            bos.write(buf, 0, take);
            total += take;
        }
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String firstIframe(String html, String base) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("<iframe[^>]+src=[\"']([^\"']+)[\"']", java.util.regex.Pattern.CASE_INSENSITIVE)
                .matcher(html);
        while (m.find()) {
            try {
                String abs = new URL(new URL(base), m.group(1)).toString();
                if (abs.startsWith("http")) return abs;
            } catch (Exception ignored) {
                /* 坏地址跳过 */
            }
        }
        return null;
    }

    private static boolean sameOrigin(String a, String b) {
        try {
            URL ua = new URL(a);
            URL ub = new URL(b);
            return ua.getHost().equalsIgnoreCase(ub.getHost());
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 从页面文本里找媒体地址。返回 {@code {url, 命中方式}}，找不到返回 null。
     *
     * <p>顺序就是可信度顺序：先苹果CMS 的 player_aaaa（结构化的），再 JSON 字段，
     * 最后才是裸地址（裸地址可能是广告位 / 预告片）。
     *
     * <p>预处理要先还原转义再匹配：页面里 {@code \/} 与 {@code \u002F} 很常见，
     * 不还原就会把 {@code https:\/\/x\/a.m3u8} 当成相对路径。
     */
    static String[] sniffMediaUrls(String html, String base) {
        if (html == null || html.isEmpty()) return null;
        String t = html.replace("\\/", "/").replace("\\u002F", "/").replace("\\u002f", "/");
        // 1) 苹果CMS：player_aaaa={"url":"..."}
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("player_[a-z]+\\s*=\\s*\\{[^}]*?\"url\"\\s*:\\s*\"([^\"]+)\"",
                        java.util.regex.Pattern.CASE_INSENSITIVE)
                .matcher(t);
        if (m.find()) {
            String raw = m.group(1);
            /*
             * MacCMS 的 encrypt:1 会把真实地址塞成 base64。
             * 这种值**不能当相对路径补全**（补完就成了 /aHR0c… 这种假地址），
             * 原样交给 resolveSniffedMedia 去解码。
             */
            if (decodeBase64Media(raw) != null) {
                return new String[]{raw, "player_config_b64"};
            }
            return new String[]{absolutize(raw, base), "player_config"};
        }
        // 2) JSON 字段：url/src/file 里带 .m3u8 / .mp4
        m = java.util.regex.Pattern
                .compile("\"(?:url|src|file|video|playurl)\"\\s*:\\s*\"([^\"]{4,600}?\\.(?:m3u8|mp4)[^\"]*)\"",
                        java.util.regex.Pattern.CASE_INSENSITIVE)
                .matcher(t);
        if (m.find()) return new String[]{absolutize(m.group(1), base), "json_field"};
        // 3) 裸地址（用空格/引号/尖括号收边界，不用 \s，避免转义层数出错）
        m = java.util.regex.Pattern
                .compile("https?://[^\"'<> \\\\]{4,600}?\\.(?:m3u8|mp4)(?:\\?[^\"'<> \\\\]*)?",
                        java.util.regex.Pattern.CASE_INSENSITIVE)
                .matcher(t);
        if (m.find()) return new String[]{m.group(), "bare_url"};
        return null;
    }

    /** 这个地址看起来就是媒体本身（而不是网页或一段 base64）。 */
    private static final java.util.regex.Pattern MEDIA_URL_RE =
            java.util.regex.Pattern.compile("(?s).*\\.(m3u8|mp4|flv|mkv|m4s|ts|mov|webm)(\\?.*)?$");

    private static boolean looksLikeMediaUrl(String u) {
        if (u == null || u.isEmpty()) return false;
        return MEDIA_URL_RE.matcher(u.toLowerCase()).matches();
    }

    /**
     * base64 形态的播放地址（MacCMS 的 {@code encrypt:1}）。
     *
     * <p>解出来必须还是媒体地址才算：正常 URL 偶尔也会"看起来像 base64"，
     * 少这一步会把真地址解成一串乱码。
     */
    private static String decodeBase64Media(String s) {
        if (s == null) return null;
        String t = s.trim().replace('-', '+').replace('_', '/').replaceAll("\\s", "");
        if (t.length() < 16) return null;
        try {
            String dec = new String(java.util.Base64.getDecoder().decode(t),
                    StandardCharsets.UTF_8).trim();
            if (dec.startsWith("http") && looksLikeMediaUrl(dec)) return dec;
        } catch (Throwable ignored) {
            /* 不是合法 base64：按普通地址处理 */
        }
        return null;
    }

    /**
     * 把一个嗅探结果解析成真正的媒体地址。
     *
     * <p>顺序：本来就是媒体 → base64 解一次 → 当播放页再嗅一层（限深）。
     * 返回 null 表示"这个页面确实没给媒体地址"——调用方要报解析失败，
     * 而不是把网页/base64 当播放地址交给播放器（那样报的是 manifest 解析失败，
     * 用户永远等不到换线）。
     */
    private static String resolveSniffedMedia(String url, String base, int depth, long deadline) {
        if (url == null || url.isEmpty()) return null;
        if (remainingMs(deadline) <= 0) return null;
        if (looksLikeMediaUrl(url)) return url;
        String dec = decodeBase64Media(url);
        if (dec != null) return dec;
        if (depth <= 0) return null;
        if (url.equals(base)) return null;
        if (!core.UrlSafety.isSafeHttpUrl(url)) return null;
        String[] page = fetchText(url, base, 1, deadline);
        if (page == null) return null;
        String[] inner = sniffMediaUrls(page[0], page[1]);
        if (inner == null) return null;
        return resolveSniffedMedia(inner[0], page[1], depth - 1, deadline);
    }

    /**
     * 被 rules 排除后找下一个候选：把页面里**所有**媒体地址按同样三档顺序列出，
     * 跳过已经试过的那个，返回第一个没被 rules 排除的。
     *
     * <p>为什么需要它：一个播放页常有多个 .m3u8（预告片、广告、正片），
     * 三档正则只能给出第一个，被 rules 判为广告后如果直接放弃，
     * 就等于"明明有正片地址却报告解析失败"。
     */
    private static String[] sniffNextCandidate(String html, String base, String tried, String page) {
        if (html == null || html.isEmpty()) return null;
        String t = html.replace("\\/", "/").replace("\\u002F", "/").replace("\\u002f", "/");
        // 收集全部候选（按可信度：player_config > json_field > bare_url）
        List<String[]> all = new ArrayList<>();
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("player_[a-z]+\\s*=\\s*\\{[^}]*?\"url\"\\s*:\\s*\"([^\"]+)\"",
                        java.util.regex.Pattern.CASE_INSENSITIVE).matcher(t);
        while (m.find()) all.add(new String[]{absolutize(m.group(1), base), "player_config"});
        m = java.util.regex.Pattern
                .compile("\"(?:url|src|file|video|playurl)\"\\s*:\\s*\"([^\"]{4,600}?\\.(?:m3u8|mp4)[^\"]*)\"",
                        java.util.regex.Pattern.CASE_INSENSITIVE).matcher(t);
        while (m.find()) all.add(new String[]{absolutize(m.group(1), base), "json_field"});
        m = java.util.regex.Pattern
                .compile("https?://[^\"'<> \\\\]{4,600}?\\.(?:m3u8|mp4)(?:\\?[^\"'<> \\\\]*)?",
                        java.util.regex.Pattern.CASE_INSENSITIVE).matcher(t);
        while (m.find()) all.add(new String[]{m.group(), "bare_url"});

        java.util.Set<String> seen = new java.util.HashSet<>();
        seen.add(tried);
        for (String[] c : all) {
            if (c[0] == null || !seen.add(c[0])) continue;
            if (Boolean.FALSE.equals(ruleVerdict(page, c[0]))) continue;
            return c;
        }
        return null;
    }

    private static String absolutize(String u, String base) {
        if (u.startsWith("http://") || u.startsWith("https://")) return u;
        try {
            return new URL(new URL(base), u).toString();
        } catch (Exception e) {
            return u;
        }
    }

    /**
     * 把解析器返回的 JSON 统一收敛成前端认的形状。
     *
     * <p>三种来源（type1 的 HTTP、type2/3 的 jar 类）字段命名一致，只有类型不同，
     * 所以这里不区分来源——字段映射写两遍迟早会漂。
     */
    private static JSONObject resultFromParser(JSONObject json, JSONObject configuredHeader, String from) throws Exception {
        JSONObject out = new JSONObject();
        out.put("from", from == null ? "" : from);
        String url = json.optString("url", "");
        if (url.isEmpty()) {
            JSONObject data = json.optJSONObject("data");
            if (data != null) url = data.optString("url", "");
        }
        if (url.isEmpty() || !(url.startsWith("http://") || url.startsWith("https://"))) {
            out.put("ok", false).put("msg", "解析接口未返回可用地址");
            return out;
        }
        JSONObject header = new JSONObject();
        java.util.Iterator<String> jk = json.keys();
        while (jk.hasNext()) {
            String key = jk.next();
            String lower = key.toLowerCase();
            if (lower.equals("ua")) header.put("User-Agent", json.optString(key, ""));
            else if (lower.equals("referer")) header.put("Referer", json.optString(key, ""));
            else if (lower.equals("cookie")) header.put("Cookie", json.optString(key, ""));
        }
        JSONObject inner = json.optJSONObject("header");
        if (inner != null) {
            java.util.Iterator<String> ik = inner.keys();
            while (ik.hasNext()) {
                String key = ik.next();
                header.put(key, inner.optString(key, ""));
            }
        }
        if (configuredHeader != null) {
            java.util.Iterator<String> ek = configuredHeader.keys();
            while (ek.hasNext()) {
                String key = ek.next();
                if (!header.has(key)) header.put(key, configuredHeader.optString(key, ""));
            }
        }
        out.put("ok", true).put("url", url);
        if (header.length() > 0) out.put("header", header.toString());
        // 解析器可能要求"再解析一次"（返回的还是网页地址），带上 jx 让前端决定
        String jx = json.optString("jx", "");
        if (!jx.isEmpty()) out.put("jx", jx);
        return out;
    }

    /**
     * type 2（jsonExt）：{@code url} 是 jar 里 parser 类的后缀，例如 {@code Basic}
     * 对应 {@code com.github.catvod.parser.JsonBasic}。
     *
     * <p>不能自己实现这套语义：parser 类是 jar 内的具体实现（Basic / Parallel /
     * Sequence），各自有不同的并发与降级策略，我们只负责按 CatVod 的入参形态调用。
     *
     * <p>入参 {@code jxs} 是「解析器名 → 解析器地址」，地址里要带上 {@code cat_ext}
     * （base64 后的 ext），parser 靠它才知道用哪个 header / flag。
     */
    private static JSONObject invokeParser(Method m, Object[] args, long deadline) throws Throwable {
        if (remainingMs(deadline) <= 0) throw new TimeoutException("parse timeout");
        Future<JSONObject> f;
        try {
            f = PARSE_REFLECT_POOL.submit(() -> (JSONObject) m.invoke(null, args));
        } catch (RejectedExecutionException re) {
            throw new IllegalStateException("parser pool busy");
        }
        try {
            return f.get(remainingMs(deadline), TimeUnit.MILLISECONDS);
        } catch (TimeoutException te) {
            f.cancel(true);
            throw te;
        } catch (ExecutionException ee) {
            throw ee.getCause() == null ? ee : ee.getCause();
        } catch (InterruptedException ie) {
            f.cancel(true);
            Thread.currentThread().interrupt();
            throw ie;
        }
    }

    private static JSONObject tryJsonExt(ParseEntry e, String webUrl, List<ParseEntry> all,
                                         String site, long deadline) {
        JSONObject out = new JSONObject();
        try {
            out.put("from", e.name);
            LinkedHashMap<String, String> jxs = new LinkedHashMap<>();
            for (ParseEntry x : all) {
                if (x.type == 1 && !x.name.isEmpty()) jxs.put(x.name, extUrl(x));
            }
            Class<?> cls = loadClassForSite(site, "com.github.catvod.parser.Json" + e.url);
            java.lang.reflect.Method m = cls.getMethod("parse", LinkedHashMap.class, String.class);
            JSONObject r = invokeParser(m, new Object[]{jxs, webUrl}, deadline);
            if (r == null) {
                out.put("ok", false).put("msg", "解析器 " + e.url + " 没有返回结果");
                return out;
            }
            return resultFromParser(r, e.header, e.name);
        } catch (ClassNotFoundException nf) {
            return parseFail(out, "jar 里没有 Json" + e.url + "（可用的：Basic/Parallel/Sequence）");
        } catch (TimeoutException te) {
            return parseFail(out, "解析器 " + e.url + " 超时");
        } catch (Throwable t) {
            return parseFail(out, "解析器 " + e.url + " 执行失败：" + t.getClass().getSimpleName());
        }
    }

    /**
     * type 3（jsonExtMix）：url 指向 {@code Mix<后缀>}（jar 内有 Demo / Web）。
     *
     * <p>与 type 2 的差别是入参：每个解析器给三件套 {@code {type, ext, url}}，
     * 另外单独传站点名与 flag —— 同一条线路在不同站点下要选不同的解析器。
     */
    private static JSONObject tryJsonMix(ParseEntry e, String webUrl, String flag,
                                         List<ParseEntry> all, String site, long deadline) {
        JSONObject out = new JSONObject();
        try {
            out.put("from", e.name);
            LinkedHashMap<String, HashMap<String, String>> jxs = new LinkedHashMap<>();
            for (ParseEntry x : all) {
                if (!x.name.isEmpty()) jxs.put(x.name, mixMap(x));
            }
            Class<?> cls = loadClassForSite(site, "com.github.catvod.parser.Mix" + e.url);
            java.lang.reflect.Method m = cls.getMethod("parse", LinkedHashMap.class, String.class, String.class, String.class);
            JSONObject r = invokeParser(m, new Object[]{jxs, e.name, flag == null ? "" : flag, webUrl}, deadline);
            if (r == null) {
                out.put("ok", false).put("msg", "解析器 " + e.url + " 没有返回结果");
                return out;
            }
            return resultFromParser(r, e.header, e.name);
        } catch (ClassNotFoundException nf) {
            return parseFail(out, "jar 里没有 Mix" + e.url + "（可用的：Demo/Web）");
        } catch (TimeoutException te) {
            return parseFail(out, "解析器 " + e.url + " 超时");
        } catch (Throwable t) {
            return parseFail(out, "解析器 " + e.url + " 执行失败：" + t.getClass().getSimpleName());
        }
    }

    /** catch 里不能再抛受检异常（android-json 的 put 是受检的），统一走这里。 */
    private static JSONObject parseFail(JSONObject out, String msg) {
        try {
            out.put("ok", false).put("msg", msg);
        } catch (Exception ignored) {
            /* 连错误信息都写不进去就只能返回原对象 */
        }
        return out;
    }

    /**
     * CatVod 的 {@code Parse.extUrl()}：ext 非空且 url 带查询串时，把 ext 以
     * {@code cat_ext=} 塞进查询串——parser 类只拿得到 URL，靠这个参数还原配置。
     */
    private static String extUrl(ParseEntry e) {
        int q = e.url.indexOf('?');
        if (e.extJson.isEmpty() || e.extJson.equals("{}") || q < 0) return e.url;
        return e.url.substring(0, q + 1) + "cat_ext=" + b64Url(e.extJson) + "&" + e.url.substring(q + 1);
    }

    /** CatVod 的 {@code Parse.mixMap()}：type 3 每个解析器交给 parser 的三件套。 */
    private static HashMap<String, String> mixMap(ParseEntry e) {
        HashMap<String, String> m = new HashMap<>();
        m.put("type", String.valueOf(e.type));
        m.put("ext", e.extJson.isEmpty() ? "{}" : e.extJson);
        m.put("url", e.url);
        return m;
    }

    /**
     * URL-safe base64（与 android {@code Base64.URL_SAFE} 同字母表、带 padding）。
     *
     * <p>刻意不按 android 的 76 列折行：折行后的 {@code \n} 会被 parser 当数据解，
     * 上游那个写法在 ext 超长时本身就是坏的；短的 ext（现实里全部）两者一致。
     */
    private static String b64Url(String s) {
        try {
            return java.util.Base64.getUrlEncoder().encodeToString(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception e) {
            return "";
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
        // 飞牛微应用（fnOS）经网关把 /app/tv/... 转到 unix socket，此时 Host 是
        // NAS:5666，真正入口却在 /app/tv 下；不补前缀，m3u8 分片会被改写成站点根
        // 地址（不属于本应用），播放必坏。TCP 直连没有该头，行为不变。
        //
        // ★ 同一层网关还常把端口丢掉（nginx `proxy_set_header Host $host` 只给主机名）。
        // 实测 fnOS 5666：Host=nas.local（无端口）→ 分片被改写成 http://nas.local/app/tv/...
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

    /**
     * 豆瓣演职员/评分代理（2026-11-30）。只读、无副作用，失败回 ok:false。
     *
     * <p>上游：frodo 窄屏 API（与 jar 内 csp_Douban 同一套），
     * 需要普通浏览器 UA —— 缺 UA 会 418。
     */
    private static void handleDoubanCredits(HttpExchange ex) throws IOException {
        Map<String, String> q = query(ex);
        String id = q.getOrDefault("id", "").trim();
        String payload = "{\"ok\":false}";
        try {
            if (id.matches("\\d{4,12}")) {
                String url = "https://frodo.douban.com/api/v2/movie/" + id
                        + "?apikey=0ac44ae016490db2204ce0a042db2916";
                /*
                 * 头必须与 jar 内 csp_Douban 一致（2026-11-30 实测）：
                 * frodo 对 Referer/UA 做来源校验，普通浏览器 UA 直接 400
                 * （invalid_request_997）；微信小程序那套头才放行。
                 */
                String body = fetchText(url, 8_000,
                        "https://servicewechat.com/wx2f9b06c1de1ccfca/84/page-frame.html",
                        "Mozilla/5.0 (Windows NT 6.1; WOW64) AppleWebKit/537.36 (KHTML, like Gecko) "
                                + "Chrome/53.0.2785.143 Safari/537.36 MicroMessenger/7.0.9.501 "
                                + "NetType/WIFI MiniProgramEnv/Windows WindowsWechat");
                if (body != null && body.startsWith("{")) {
                    JSONObject d = new JSONObject(body);
                    JSONArray actors = new JSONArray();
                    JSONArray src = d.optJSONArray("actors");
                    if (src != null) {
                        for (int i = 0; i < src.length() && actors.length() < 20; i++) {
                            JSONObject a = src.optJSONObject(i);
                            if (a == null) continue;
                            String name = a.optString("name", "").trim();
                            if (name.isEmpty()) continue;
                            JSONObject av = a.optJSONObject("avatar");
                            String pic = av == null ? "" : av.optString("large",
                                    av.optString("normal", av.optString("small", "")));
                            actors.put(new JSONObject().put("name", name).put("avatar", pic));
                        }
                    }
                    JSONArray directors = new JSONArray();
                    JSONArray ds = d.optJSONArray("directors");
                    if (ds != null) {
                        for (int i = 0; i < ds.length() && directors.length() < 10; i++) {
                            JSONObject a = ds.optJSONObject(i);
                            if (a == null) continue;
                            String name = a.optString("name", "").trim();
                            if (!name.isEmpty()) directors.put(name);
                        }
                    }
                    String rating = "";
                    JSONObject rt = d.optJSONObject("rating");
                    if (rt != null) rating = rt.optString("value", "");
                    /*
                     * 顺带把「类型 / 片长 / 语言」也带回去（2026-11-30）：
                     * 这些是大厂详情页元信息行的标准项，而 CatVod 契约里
                     * 没有对应字段；豆瓣上游同一次请求就有，不额外打接口。
                     */
                    String duration = "";
                    JSONArray durs = d.optJSONArray("durations");
                    if (durs != null && durs.length() > 0) duration = durs.optString(0, "").trim();
                    String language = "";
                    JSONArray langs = d.optJSONArray("languages");
                    if (langs != null && langs.length() > 0) language = langs.optString(0, "").trim();
                    StringBuilder genreSb = new StringBuilder();
                    JSONArray genres = d.optJSONArray("genres");
                    if (genres != null) {
                        for (int i = 0; i < genres.length() && i < 3; i++) {
                            String g = genres.optString(i, "").trim();
                            if (g.isEmpty()) continue;
                            if (genreSb.length() > 0) genreSb.append(" / ");
                            genreSb.append(g);
                        }
                    }
                    payload = new JSONObject()
                            .put("ok", actors.length() > 0 || directors.length() > 0)
                            .put("actors", actors)
                            .put("directors", directors)
                            .put("rating", rating)
                            .put("duration", duration)
                            .put("language", language)
                            .put("genre", genreSb.toString())
                            .toString();
                }
            }
        } catch (Exception ignore) {
            /* 上游结构变化/限流都走空结构，前端不显示这一块 */
        }
        sendJson(ex, 200, payload);
    }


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



    // ---------------------------------------------------------------- policy


    /**
     * policy.json 的进程内快照。
     *
     * <p>loadPolicy() 有 35 个调用点且都在请求热路径上（/api/health 一次读 5 次），
     * 每请求读盘 + JSON 解析是主要开销。按 mtime + size 指纹命中快照：
     * savePolicy() 会直接清空失效，手改文件也会因指纹变化立刻生效。
     * 不能设长 TTL —— 用户改设置要立刻生效。
     */
    private static volatile JSONObject POLICY_SNAPSHOT = null;
    private static volatile long POLICY_SNAPSHOT_MTIME = -1L;
    private static volatile long POLICY_SNAPSHOT_LEN = -1L;

    private static JSONObject loadPolicy() {
        try {
            File f = core.DataPaths.file("policy.json");
            boolean exists = f.isFile();
            long mtime = exists ? f.lastModified() : -1L;
            long len = exists ? f.length() : -1L;
            JSONObject snap = POLICY_SNAPSHOT;
            if (snap != null && mtime == POLICY_SNAPSHOT_MTIME && len == POLICY_SNAPSHOT_LEN) return snap;
            String s = core.DataPaths.read("policy.json");
            JSONObject out = (s == null || s.trim().isEmpty()) ? new JSONObject() : new JSONObject(s);
            POLICY_SNAPSHOT = out;
            POLICY_SNAPSHOT_MTIME = mtime;
            POLICY_SNAPSHOT_LEN = len;
            return out;
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static void savePolicy(JSONObject p) {
        try {
            core.DataPaths.write("policy.json", p.toString(2));
            POLICY_SNAPSHOT = null;
            POLICY_SNAPSHOT_MTIME = -1L;
            POLICY_SNAPSHOT_LEN = -1L;
            /*
             * 缓存 TTL 是启动时读一次存进 volatile 的（避免每次 put 都读盘）。
             * 这里改完 policy 必须立刻重算，否则用户在设置页调了
             * "缓存多久"要重启后端才生效 —— 那是典型的"控件没有真实行为"。
             */
            core.SearchCache.reloadTtl(p);
            // 代理配置可能刚改：清 Outbound 缓存，并通知 TV local 重注入 selector。
            core.Outbound.notifyChanged();
        } catch (Exception ignored) {
        }
    }

    // ---------------------------------------------------------------- 网盘 Cookie

    /**
     * 网盘 Cookie 的本地落盘文件（与 policy.json 同目录）。
     *
     * <p>为什么需要这个：Guard 系 spider 从 Android
     * {@code SharedPreferences("NewWexFnw_preferences")} 读 {@code Wex_quark_cookie}
     * / {@code Wex_ucpan_cookie} 等凭据 —— Android 上由原版 App 的「配置中心」
     * 写入；JVM 宿主没有那个界面，{@code android.content.Context} 的 stub 又只是
     * 内存 HashMap。这个文件 + {@link android#seedPref} 把那条链路补齐，
     * 用户粘贴一次 Cookie 后重启仍然有效。
     */
    private static final String NETDISK_COOKIE_FILE = "netdisk-cookie.json";

    /** 前端/脚本用的网盘短名 → Guard spider 期望的 SharedPreferences 键。 */
    private static final java.util.LinkedHashMap<String, String> NETDISK_KEYS = new java.util.LinkedHashMap<>();
    static {
        NETDISK_KEYS.put("quark", "Wex_quark_cookie");
        NETDISK_KEYS.put("uc", "Wex_ucpan_cookie");
        NETDISK_KEYS.put("baidu", "Wex_baidu_cookie");
        NETDISK_KEYS.put("115", "Wex_pan115_cookie");
        NETDISK_KEYS.put("189", "Wex_pan189_cookie");
        NETDISK_KEYS.put("139", "Wex_139_cookie");
    }

    private static JSONObject loadNetdiskCookies() {
        try {
            String s = core.DataPaths.read(NETDISK_COOKIE_FILE);
            if (s == null || s.trim().isEmpty()) return new JSONObject();
            return new JSONObject(s);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static void saveNetdiskCookies(JSONObject o) {
        try {
            core.DataPaths.write(NETDISK_COOKIE_FILE, o.toString(2));
        } catch (Exception ignored) {
        }
    }

    /**
     * 把落盘的 Cookie 灌进 {@code android.content.Context} 的静态种子表。
     *
     * <p>用反射而不是直接引用 android 包：只编译 ApiServer/SpiderHost
     * （不把 src/android 一起交给 javac）时直接引用会报「程序包 android.content
     * 不存在」，这是既有约束（见 seedSpiderInit 的注释）。
     *
     * <p>必须在第一个站点实例化之前调用（spider 构造/首次调用时才读 Cookie）。
     */
    private static void seedNetdiskCookiesToContext() {
        try {
            Class<?> ctx = Class.forName("android.content.Context");
            java.lang.reflect.Method clear = ctx.getMethod("clearSeed");
            java.lang.reflect.Method seed = ctx.getMethod("seedPref", String.class, String.class);
            clear.invoke(null);
            JSONObject o = loadNetdiskCookies();
            int n = 0;
            for (java.util.Map.Entry<String, String> e : NETDISK_KEYS.entrySet()) {
                String v = o.optString(e.getKey(), "");
                if (!v.isEmpty()) {
                    seed.invoke(null, e.getValue(), v);
                    n++;
                }
            }
            if (n > 0) core.LogBuffer.info("netdisk", "已注入 " + n + " 个网盘 Cookie 到 spider 上下文");
            /*
             * 主 JVM 里的 Guard spider 也可能初始化线程代理（search 阶段就会碰 PanConfig），
             * 和 companion 用同一个偏好：走纯 Java 分片代理，不碰 Android 的 libwexproxy.so
             * （glibc 上必然 System.load 失败）。见 jvm.GuardShell.companionPrefsEnv 的注释。
             */
            String mode = System.getenv("TV_GUARD_THREAD_PROXY");
            seed.invoke(null, "pan.thread_proxy_mode",
                    mode == null || mode.trim().isEmpty() ? "java" : mode.trim());
            /*
             * pan.show_transcode：Guard 的网盘 play 是否把转码线路一起返回。
             * 115 原画直链的 moov 在文件尾，CDN 对第二次 Range 回 403，原生/
             * 转码都要读尾；打开这个偏好让源把 115 的转码播放地址也带出来。
             * 默认 true；TV_GUARD_SHOW_TRANSCODE=false 可关。
             */
            String transcode = System.getenv("TV_GUARD_SHOW_TRANSCODE");
            seed.invoke(null, "pan.show_transcode",
                    transcode == null || transcode.trim().isEmpty() ? "true" : transcode.trim());
        } catch (Throwable ignored) {
            /* 老构建/非 JVM 端没有这些方法：静默跳过，不影响其它功能 */
        }
    }

    /**
     * {@code GET/POST /api/config/netdisk-cookie}。
     *
     * <p>GET 只回「每个网盘配没配」（不发明文，GET 不鉴权）；
     * POST body {@code {"provider":"quark","cookie":"..."}}，{@code cookie} 为空
     * 表示删除。写入后立刻重灌种子表，不用重启后端。
     */
    private static void handleNetdiskCookie(HttpExchange ex) throws Exception {
        String method = ex.getRequestMethod();
        if ("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method)) {
            JSONObject o = loadNetdiskCookies();
            JSONObject out = new JSONObject();
            for (String prov : NETDISK_KEYS.keySet()) {
                out.put(prov, !o.optString(prov, "").isEmpty());
            }
            sendJson(ex, 200, out.toString());
            return;
        }
        String body = read(ex.getRequestBody());
        JSONObject in;
        try {
            in = body == null || body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
        } catch (Exception e) {
            sendJson(ex, 400, "{\"ok\":false,\"msg\":\"body 不是合法 JSON\"}");
            return;
        }
        String prov = in.optString("provider", "").trim().toLowerCase();
        if (!NETDISK_KEYS.containsKey(prov)) {
            sendJson(ex, 400, "{\"ok\":false,\"msg\":\"不支持的网盘："
                    + prov + "（可选：" + String.join(",", NETDISK_KEYS.keySet()) + "）\"}");
            return;
        }
        String cookie = in.optString("cookie", "").trim();
        JSONObject o = loadNetdiskCookies();
        if (cookie.isEmpty()) o.remove(prov);
        else o.put(prov, cookie);
        saveNetdiskCookies(o);
        seedNetdiskCookiesToContext();
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("provider", prov);
        out.put("configured", !cookie.isEmpty());
        sendJson(ex, 200, out.toString());
    }

    private static void handlePolicy(HttpExchange ex) throws Exception {
        String method = ex.getRequestMethod();
        if ("GET".equalsIgnoreCase(method)) {
            /*
             * ★ 回给前端前把 authToken 摘掉（2026-10-30 安全审计 H15 实测）。
             *
             * 原来 GET 是原样 `loadPolicy().toString()`，于是**任何能连上端口
             * 的人**（GET 不做鉴权）都能读到 authToken 本身 ——
             * 令牌保护了写操作，却把它自己明文广播出去，等于没保护。
             *
             * 前端也不需要这个值：设置页只显示"是否要求令牌"，改令牌走
             * POST（那个需要令牌）。所以这里只回 authRequired。
             */
            JSONObject p = new JSONObject(loadPolicy().toString());
            boolean authOn = !authTokenExpected().isEmpty();
            p.remove("authToken");
            p.put("authRequired", authOn);
            /*
             * 代理 URL 可能带 user:pass@；GET 不做鉴权，不能原样广播凭据
             * （与 authToken 同一条教训）。只回脱敏形态，前端保存时若值未改
             * 就不要把 *** 写回 policy（handlePolicy 的 POST 分支也会兜底忽略）。
             */
            JSONObject po = p.optJSONObject("proxy");
            if (po != null) {
                String rawUrl = po.optString("url", "");
                po.put("url", core.Outbound.maskUrl(rawUrl));
                po.put("passwordSet", core.Outbound.hasPassword(rawUrl));
            }
            sendJson(ex, 200, p.toString());
            return;
        }
        String body = read(ex.getRequestBody());
        try {
            JSONObject in = body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
            /*
             * 前端拿到的是脱敏 URL（密码 ***）。若它原样提交回来，
             * 说明用户没改代理——直接丢掉这个字段，避免把 *** 写成真密码。
             */
            JSONObject inProxy = in.optJSONObject("proxy");
            if (inProxy != null && inProxy.optString("url", "").contains("***")) {
                in.remove("proxy");
            }
            JSONObject cur = new JSONObject(loadPolicy().toString());
            java.util.Iterator<String> it = in.keys();
            while (it.hasNext()) {
                String k = it.next();
                cur.put(k, in.opt(k));
            }
            savePolicy(cur);
            sendJson(ex, 200, cur.toString());
        } catch (Exception e) {
            sendJson(ex, 400, new JSONObject().put("code", -1)
                    .put("msg", "bad policy: " + e).toString());
        }
    }

    // ---------------------------------------------------------------- dns

    /**
     * 安全 DNS（DoH）解析。
     *
     * 走 DoH 而不是本地 DNS，是因为本机常挂 TUN 代理，本地解析会拿到
     * fake-ip（198.18.0.0/15），此时视频 CDN 的连接出口会和源站签发的
     * 客户端 IP 不一致，触发 "the source ip is forbidden"。用 DoH 拿到
     * 真实 IP 后可以固定连接，避开 fake-ip。
     *
     * provider 降级、正/负缓存与命中判定全部收口在 {@link core.Doh}，
     * 这里只做参数校验与 JSON 装配。
     *
     * GET /api/dns/resolve?host=xxx[&provider=ali|dnspub|google]
     */
    private static void handleDnsResolve(HttpExchange ex) throws Exception {
        Map<String, String> q = query(ex);
        String host = q.getOrDefault("host", "");
        String provider = q.getOrDefault("provider", "ali");
        if (host.isEmpty()) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"host required\"}");
            return;
        }
        core.Doh.Lookup r = core.Doh.lookup(host, provider);
        if (r.ip == null || r.ip.isEmpty()) {
            sendJson(ex, 200, new JSONObject().put("host", host).put("ip", "")
                    .put("provider", provider).put("msg", "no A record").toString());
            return;
        }
        sendJson(ex, 200, new JSONObject().put("host", host).put("ip", r.ip)
                .put("provider", provider).put("cached", r.cached).toString());
    }

    // ---------------------------------------------------------------- stream

    /**
     * 打开视频连接。开启安全 DNS 时，先把域名解析成 DoH 拿到的真实 IP，
     * 再让 HttpURLConnection 直连该 IP（Host 头仍用域名，SNI 不变）。
     *
     * 这样做的原因：本机若挂 TUN 代理，系统解析会返回 198.18.x.x 的 fake-ip，
     * 视频 CDN 的实际出口 IP 与源站签发时的客户端 IP 不同，会被
     * "the source ip is forbidden" 拦掉。
     */
    /**
     * 把 URL 里的 Unicode 域名转成 punycode。
     *
     * <p>Java 的 {@code URL}/{@code URI} 对中文域名不会自动做 IDN 转换：
     * {@code new URL("http://肥猫.net").openConnection()} 实测直接
     * {@code SocketException: Unexpected end of file from server}，而
     * {@code http://xn--z7x900a.net} 正常 200。所有抓取入口统一在这里归一化，
     * 否则「肥猫/饭太硬」这类中文域名的配置永远报 502 fetch failed。
     */
    private static String idnUrl(String url) {
        return core.ConfigText.idnUrl(url);
    }

    private static HttpURLConnection openStream(String url, String referer, String ua)
            throws IOException {
        return openStream(url, referer, ua, loadPolicy().optBoolean("safeDns", false));
    }

    /**
     * 直连（绕过 policy 代理）：代理出口被源站拒绝时的兜底。
     *
     * <p>只给分片代理用。不能把这条用到源站/搜索上：那些请求本来就靠代理绕网络封锁。
     */
    private static HttpURLConnection openStreamDirect(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(idnUrl(url)).openConnection();
        core.Outbound.applyTimeout(c);
        return c;
    }

    /** forceDoh=true 时无视 safeDns 开关强制走 DoH（弹幕抓取用） */
    private static HttpURLConnection openStream(String url, String referer, String ua,
                                                boolean forceDoh) throws IOException {
        url = idnUrl(url);
        JSONObject policy = loadPolicy();
        /*
         * 代理启用时 safeDns 必须让位：DoH 分支会直接连解析出的 IP，
         * 等于把代理绕过（"配了代理还是不通"的头号原因）。解析交给代理。
         */
        boolean safeDns = !core.Outbound.enabled()
                && (forceDoh || policy.optBoolean("safeDns", false));
        // provider 可以是内置名（ali/tencent/...），也可以是配置 doh 表里给的完整 URL。
        // 用户明确指定 DoH 就说明他所在网络下公共 DoH 可能不通，优先用他的。
        String provider = policy.optString("dnsProvider", "").trim();
        if (provider.isEmpty()) {
            String fromTable = dohProviderFromTable();
            provider = fromTable.isEmpty() ? "ali" : fromTable;
        }
        URL u = new URL(url);
        // hosts 表覆盖（仅 http，理由见 tableHostOverride）
        String hostHeader = "";
        if ("http".equalsIgnoreCase(u.getProtocol())) {
            String[] mapped = tableHostOverride(u);
            if (mapped != null) {
                u = new URL(mapped[0]);
                hostHeader = mapped[1];
            }
        }
        if (!safeDns || !"https".equalsIgnoreCase(u.getProtocol())) {
            HttpURLConnection plain = (HttpURLConnection) core.Outbound.open(u);
            if (!hostHeader.isEmpty()) plain.setRequestProperty("Host", hostHeader);
            core.Outbound.applyTimeout(plain);
            return plain;
        }
        HttpURLConnection c = core.Doh.dialHttps(u, provider);
        if (c != null) return c;
        // 解析不出 IP / 建立失败：回退普通出站路径（不额外包一层超时）
        return (HttpURLConnection) core.Outbound.open(u);
    }


    /**
     * 视频代理。解决：
     *  - 源站 Referer/UA 校验（浏览器改不了）
     *  - CORS
     *  - m3u8 内部分片 URL 需要同样代理
     * 支持 Range（拖动进度条必需）。
     */
    /** 代理最多跟随几跳重定向；超过就报错，避免被 302 环拖住。 */
    private static final int MAX_PROXY_REDIRECTS = 5;

    /**
     * 同时在跑的分片代理上限。
     *
     * <p>24（2026-12-05，原 12）：HTTP 工作线程有 48 个，12 只等于浏览器同源
     * 并发 6 的 2 倍——多标签页 + hls 超时重试（0 延迟，一次慢片能瞬间叠 4 个
     * 请求）会把 12 个槽瞬间打满，503 风暴又放大成换线。仍低于线程数，
     * API/清单/弹幕永远有余量。
     *
     * <p>超过就直接 503——让播放器重试，而不是让所有请求在无界队列里排队
     * 等满整个读超时。
     */
    private static final java.util.concurrent.Semaphore STREAM_SLOTS =
            new java.util.concurrent.Semaphore(24, true);
    /** 503 日志节流：槽位打满时每 10 秒最多记一条，避免刷爆环形缓冲。 */
    private static volatile long STREAM_BUSY_LOGGED_AT = 0;

    // ---------------------------------------------------------------- 广告分片

    /** 一份改写后的播放清单，附带护栏要用的计数。 */
    private static final class PlaylistOut {
        String body = "";
        /** 保留下来的分片数（非 # 行） */
        int segs;
        /** 保留分片的总时长（秒） */
        double keptDur;
    }

    /**
     * 规则里纯数字的条目 = 要整对删除的 EXTINF 时长；含 {@code #EXT} 的条目
     * 是整段正则，由 {@link #applyAdTextRules} 处理。
     *
     * <p><b>为什么不能复用 {@code ruleVerdict}</b>：那张表在嗅探链路里是 Fongmi
     * Sniffer 语义（{@code mediaUrl.contains(regex)}，用来否决"这个 URL 像不像视频"）。
     * 配置作者写的是**播放器语义**——同一张表两套语义必须走两条代码路径，
     * 否则 {@code "15.1666"} 这种时长规则会被当成 URL 子串，永远匹配不到。
     */
    private static java.util.Set<Double> adDurations(SniffRule r) {
        java.util.Set<Double> out = new java.util.HashSet<>();
        if (r == null) return out;
        for (String rx : r.regex) {
            String s = rx == null ? "" : rx.trim();
            if (s.isEmpty() || s.contains("#")) continue;
            try {
                out.add(Double.parseDouble(s));
            } catch (NumberFormatException ignored) {
                /* 既不是时长也不是 #EXT：不是给我们用的，跳过 */
            }
        }
        return out;
    }

    /**
     * 整段正则（含 {@code #EXT} 的条目）。
     *
     * <p>单条写错只跳过它，不能中断整份清单：配置来自网上，一条坏正则
     * 不该让用户整集播不了（踩过的同类形态见 `fmt` 表按行解析）。
     */
    private static String applyAdTextRules(String text, SniffRule r) {
        String out = text;
        if (r == null) return out;
        for (String rx : r.regex) {
            String s = rx == null ? "" : rx.trim();
            if (s.isEmpty() || !s.contains("#")) continue;
            try {
                out = regexOf(s, java.util.regex.Pattern.DOTALL)
                        .matcher(out).replaceAll("");
            } catch (Throwable t) {
                core.LogBuffer.warn("ads", "坏正则已跳过：" + core.LogBuffer.scrub(s));
            }
        }
        return out;
    }

    /**
     * 本清单适用哪条规则：m3u8 host 或任一分片 host 命中 hosts 表即算。
     *
     * <p>分片 host 也要参与匹配——配置里的 `ffzy`/`lz` 这类是 CDN 分片域名，
     * 而 m3u8 常在另一个域名上。只比清单 host 会让大部分规则永远不生效。
     */
    private static SniffRule playbackAdRule(String playlistUrl, String text, String baseUrl) {
        java.util.List<SniffRule> rules = loadRules();
        if (rules.isEmpty()) return null;
        StringBuilder hosts = new StringBuilder();
        try {
            String h = new URL(playlistUrl).getHost();
            if (h != null) hosts.append(h.toLowerCase());
        } catch (Exception ignored) {
            /* 相对地址或解析失败：只靠分片 host 也能判 */
        }
        int distinct = 0;
        for (String line : text.split("\n")) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("#")) continue;
            try {
                String h = new URL(resolveUrl(baseUrl, t)).getHost();
                if (h != null && hosts.indexOf(h.toLowerCase()) < 0) {
                    hosts.append(',').append(h.toLowerCase());
                    // 够判定了就停：上千个分片全解析一遍纯属浪费
                    if (++distinct >= 8) break;
                }
            } catch (Exception ignored) {
            }
        }
        String h = hosts.toString().toLowerCase();
        for (SniffRule r : rules) {
            for (String want : r.hosts) {
                if (matchHost(h, want)) return r;
            }
        }
        return null;
    }

    private static double playlistDuration(String text) {
        double sum = 0;
        for (String line : text.split("\n")) {
            String t = line.trim();
            if (!t.startsWith("#EXTINF:")) continue;
            int comma = t.indexOf(',');
            String d = comma > 8 ? t.substring(8, comma) : t.substring(8);
            try {
                sum += Double.parseDouble(d.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return sum;
    }

    private static int playlistSegments(String text) {
        int n = 0;
        for (String line : text.split("\n")) {
            String t = line.trim();
            if (!t.isEmpty() && !t.startsWith("#")) n++;
        }
        return n;
    }

    /**
     * 把清单里的分片/KEY 地址改写成代理地址，并按需跳过广告分片。
     *
     * <p>必须是"索引循环 + EXTINF 预读"：广告规则删的是
     * {@code #EXTINF} **和它下面那条 URI** 一对，单遍无状态循环做不到。
     *
     * @param adDur 要整对删除的 EXTINF 时长；null = 不按规则删
     */
    private static PlaylistOut buildProxiedPlaylist(String text, String baseUrl, String referer,
                                                    String ua, String selfBase,
                                                    String extraHeaders,
                                                    java.util.Set<Double> adDur) throws IOException {
        PlaylistOut out = new PlaylistOut();
        StringBuilder sb = new StringBuilder(text.length() + 256);
        boolean skipUri = false;
        double pendingDur = 0;
        for (String line : text.split("\n")) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("#")) {
                if (t.startsWith("#EXTINF:") && adDur != null && !adDur.isEmpty()) {
                    int comma = t.indexOf(',');
                    String d = comma > 8 ? t.substring(8, comma) : t.substring(8);
                    boolean hit = false;
                    try {
                        double dur = Double.parseDouble(d.trim());
                        for (double want : adDur) {
                            // 0.02 与上游一致：EXTINF 常带 6 位小数，精确比较永远不相等
                            if (Math.abs(dur - want) <= 0.02) {
                                hit = true;
                                break;
                            }
                        }
                    } catch (NumberFormatException ignored) {
                    }
                    if (hit) {
                        skipUri = true;
                        continue;
                    }
                    pendingDur = parseExtinf(t);
                }
                // EXT-X-KEY / EXT-X-MAP 里的 URI 也要代理
                if (t.contains("URI=\"")) {
                    int a = t.indexOf("URI=\"") + 5;
                    int b = t.indexOf('"', a);
                    if (b > a) {
                        String inner = t.substring(a, b);
                        // 必须按 URL 规则解析：直接 baseUrl+inner 在 inner 以 "/" 开头时
                        // 会把路径拼坏（实测荐片的 AES key 变成 normal/1649851//api/...）
                        String abs = resolveUrl(baseUrl, inner);
                        t = t.substring(0, a)
                                + proxyUrl(abs, referer, ua, selfBase, extraHeaders)
                                + t.substring(b);
                    }
                }
                sb.append(t).append('\n');
                continue;
            }
            if (skipUri) {
                skipUri = false;
                pendingDur = 0;
                continue;
            }
            String abs = resolveUrl(baseUrl, t);
            // ads 表过滤（默认关闭，policy.filterAds=true 才生效）。
            //
            // 澄清语义：上游的 `ads` 只用于 WebView 嗅探器防广告跳转
            //（WebViewRules.shouldIgnore），不是媒体黑名单。拿它过滤分片
            // 是我们自己的用法——配置里若把整条 CDN 写进 ads 会误杀，
            // 所以必须显式开启，不能默认套用。
            if (filterAdsEnabled() && isAdHost(abs)) {
                pendingDur = 0;
                continue;
            }
            out.keptDur += pendingDur;
            pendingDur = 0;
            out.segs++;
            sb.append(proxyUrl(abs, referer, ua, selfBase, extraHeaders)).append('\n');
        }
        out.body = sb.toString();
        return out;
    }

    private static double parseExtinf(String t) {
        int comma = t.indexOf(',');
        String d = comma > 8 ? t.substring(8, comma) : t.substring(8);
        try {
            return Double.parseDouble(d.trim());
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

   // ---------------------------------------------------------------- 请求头透传

    // 请求头透传工具（FORBIDDEN_HEADERS / parseHeaderMap / normalizeExtraHeaders /
    // applyExtraHeaders）已下沉 core.HeaderPass：纯函数、无主类依赖，见其 javadoc。

   /* ------------------------------------------------------------------
     * 分片预取（2026-12-05）
     *
     * 为什么在服务端做：hls.js 每个 level 同时只有一个分片在加载（串行），
     * 客户端没法"多请求并发"；而源站常见的是**单连接限速**——服务端并发拉
     * 后续分片，总吞吐才能超过码率线，同时把后几片的 TTFB 清零。
     * 客户端开 slow=1 才预取，避免快源白占内存。
     *
     * 2026-12-19 慢源实测（DoubaoGuard 回放，实际码率 8.3–9.6 Mbps、2 s/片）：
     * 单连接仅 1.0–1.6 Mbps，4 路聚合约 3.6 Mbps 仍顶不住码率线，seek 后连续
     * 欠载；窗口 3–8 片按缓冲亏空自适应，线程池跟着 2–8 条按需扩缩。
     * ------------------------------------------------------------------ */

    /**
     * 预取缓存上限（字节）；单片 >8MB 不缓存（4K 片也可能这么大，别撑爆）。
     * 128MB ≈ 53 片 × 2.4MB ≈ 106s，够覆盖慢模式下 90–150s 前瞻的一段。
     */
    private static final int PREFETCH_MAX_BYTES = 128 * 1024 * 1024;
    private static final int PREFETCH_MAX_ITEM_BYTES = 8 * 1024 * 1024;
    /** 预取总量计数（PREFETCH 淘汰时同步扣减） */
    private static final java.util.concurrent.atomic.AtomicLong PREFETCH_BYTES =
            new java.util.concurrent.atomic.AtomicLong();

    /** LRU：访问序淘汰，get/put 都要走同一把锁（synchronizedMap 保证） */
    private static final java.util.Map<String, byte[]> PREFETCH =
            java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<String, byte[]>(
                    64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, byte[]> e) {
                    if (PREFETCH_BYTES.get() <= PREFETCH_MAX_BYTES) return false;
                    PREFETCH_BYTES.addAndGet(-(long) e.getValue().length);
                    return true;
                }
            });

    /**
     * 正在拉的 URL。
     *
     * <p>预取窗口按片滑动，相邻两次请求必然重叠（第 N 次拉 11–16，第 N+1 次拉
     * 12–17）；只查 PREFETCH 挡不住"已经排队但还没拉完"的重复任务，8 路并发下
     * 会把同一片拉两遍、白占源站带宽。入队前先占位，任务结束在 finally 释放。
     */
    private static final java.util.Set<String> PREFETCH_PENDING =
            java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    /**
     * 同一片的等待闩：stream 请求若撞上"正在预取"，等它拉完直接吃缓存。
     *
     * <p>起播/seek 后 hls 自己要的那片往往正好在预取队列里；不等待就会把同一片
     * 从源站拉两遍，在最缺带宽的时刻互相抢（2026-12-19 实测）。stream 侧最多等
     * 8s，超时或失败照常回源，不影响可用性。
     */
    private static final java.util.Map<String, java.util.concurrent.CountDownLatch> PREFETCH_WAIT =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 预取线程按需扩缩（2026-12-19）：2 条常驻、最多 8 条，空闲 30s 回收。
     *
     * <p>客户端的预取窗口在 3–8 片间自适应，这里用 SynchronousQueue 直接
     * handoff：有活且线程都在忙就新建，最多 8 条；再多直接拒绝（预取是尽力而为，
     * 下一片还会再请求）。固定 6 条时快源上白占连接，慢源上又不够用。
     *
     * <p>拒绝由 {@link #queuePrefetch} 捕获并清掉 PENDING/闩，否则 stream 会
     * 白等 8 秒、同一片还永远进不了预取。
     */
    private static final java.util.concurrent.ThreadPoolExecutor PREFETCH_POOL = newPrefetchPool();

    private static java.util.concurrent.ThreadPoolExecutor newPrefetchPool() {
        java.util.concurrent.ThreadPoolExecutor p = new java.util.concurrent.ThreadPoolExecutor(
                2, 8, 30L, java.util.concurrent.TimeUnit.SECONDS,
                new java.util.concurrent.SynchronousQueue<>(),
                r -> {
                    Thread t = new Thread(r, "frag-prefetch");
                    t.setDaemon(true);
                    return t;
                });
        // 空闲时连常驻线程也回收：不预取的时候 jcmd 里看不到 frag-prefetch
        p.allowCoreThreadTimeOut(true);
        return p;
    }

    private static void prefetchPut(String url, byte[] data) {
        if (data == null || data.length == 0 || data.length > PREFETCH_MAX_ITEM_BYTES) return;
        byte[] old = PREFETCH.put(url, data);
        if (old != null) PREFETCH_BYTES.addAndGet((long) data.length - old.length);
        else PREFETCH_BYTES.addAndGet((long) data.length);
    }

    /** 取走（一次性）：预取的字节就是为这一次请求准备的 */
    private static byte[] prefetchTake(String url) {
        byte[] d = PREFETCH.remove(url);
        if (d != null) PREFETCH_BYTES.addAndGet(-(long) d.length);
        return d;
    }

    /** 分片响应的 Content-Type（预取命中时本地拼，不再问上游） */
    private static String fragContentType(String url) {
        String p = url.toLowerCase();
        int q = p.indexOf('?');
        if (q > 0) p = p.substring(0, q);
        if (p.endsWith(".ts")) return "video/mp2t";
        return "video/mp4";
    }

    /**
     * 后台拉一片进 LRU。失败静默：预取只是加速，失败就当没这回事，
     * 播放器到时候正常走 /api/proxy/stream。
     */
    private static void prefetchOne(String url, String referer, String ua, String extraHeaders) {
        try {
            if (PREFETCH.containsKey(url)) return;
            HttpURLConnection c = openStream(url, referer, ua);
            c.setConnectTimeout(12_000);
            c.setReadTimeout(20_000);
            core.HeaderPass.applyExtraHeaders(c, core.HeaderPass.parseHeaderMap(extraHeaders));
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) {
                c.disconnect();
                return;
            }
            java.io.InputStream in = c.getInputStream();
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[16_384];
            int n;
            while ((n = in.read(buf)) != -1) {
                bos.write(buf, 0, n);
                if (bos.size() > PREFETCH_MAX_ITEM_BYTES) break;
            }
            in.close();
            c.disconnect();
            prefetchPut(url, bos.toByteArray());
        } catch (Exception e) {
            core.LogBuffer.warn("stream", "prefetch fail " + core.LogBuffer.scrub(url)
                    + " " + e.getClass().getSimpleName());
        } finally {
            PREFETCH_PENDING.remove(url);
            java.util.concurrent.CountDownLatch wait = PREFETCH_WAIT.remove(url);
            if (wait != null) wait.countDown();
        }
    }

    /**
     * 等同一片的预取结束（最多 maxMs），结束后再取一次缓存。
     * 闩可能已被任务收走（抢在 get 之前完成），那就直接取缓存。
     */
    private static byte[] awaitPrefetch(String url, long maxMs) {
        java.util.concurrent.CountDownLatch wait = PREFETCH_WAIT.get(url);
        if (wait != null) {
            try {
                wait.await(maxMs, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        return prefetchTake(url);
    }

    /** 入队一条预取：已缓存或已在拉就跳过，保证同一片只有一条连接 */
    private static void queuePrefetch(String url, String fr, String fu, String fh) {
        if (PREFETCH.containsKey(url)) return;
        if (!PREFETCH_PENDING.add(url)) return;
        // 闩要在 execute 之前放：任务可能瞬间跑完，反了就漏 countDown
        PREFETCH_WAIT.put(url, new java.util.concurrent.CountDownLatch(1));
        try {
            PREFETCH_POOL.execute(() -> prefetchOne(url, fr, fu, fh));
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // 8 条都在拉：放弃这一片，但必须撤掉占位和闩，否则 stream 白等 8s
            PREFETCH_PENDING.remove(url);
            java.util.concurrent.CountDownLatch wait = PREFETCH_WAIT.remove(url);
            if (wait != null) wait.countDown();
        }
    }

    /**
     * GET /api/proxy/prefetch?url=...&url2=...&…&url8=...&referer=&ua=&headers=
     *
     * <p>客户端在慢源模式里，每播完一片就把后续最多 7 片（外加 url 本身共 8 片，
     * 窗口按缓冲亏空自适应）的地址递过来；这条端点把预取排队后立刻返回，
     * 不占分片代理的槽（拉片在 PREFETCH_POOL 的 2–8 条线程上）。
     */
    private static void handleFragPrefetch(HttpExchange ex) throws IOException {
        Map<String, String> q = query(ex);
        String url = q.get("url");
        if (url == null || url.isEmpty()) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"url required\"}");
            return;
        }
        if (!core.UrlSafety.isSafeMediaUrl(url)) {
            sendJson(ex, 403, "{\"code\":-1,\"msg\":\"url not allowed\"}");
            return;
        }
        // 只有明确的视频分片才值得预取：清单/密钥请求会被立即消费，预取纯浪费
        if (!looksVideoUrl(url)) {
            sendJson(ex, 200, "{\"code\":0,\"msg\":\"not a fragment, skipped\"}");
            return;
        }
        String referer = q.getOrDefault("referer", "");
        String ua = q.getOrDefault("ua", "");
        if (referer.isEmpty()) referer = defaultHeader("Referer");
        if (ua.isEmpty()) ua = defaultHeader("User-Agent");
        if (ua.isEmpty()) ua = "Mozilla/5.0";
        String extraHeaders = core.HeaderPass.normalizeExtraHeaders(q.get("headers"));
        // 窗口上限 8 片：url 本身 + 后续 7 条；末尾不够时缺的参数为空
        String[] follow = {
                q.getOrDefault("url2", ""),
                q.getOrDefault("url3", ""),
                q.getOrDefault("url4", ""),
                q.getOrDefault("url5", ""),
                q.getOrDefault("url6", ""),
                q.getOrDefault("url7", ""),
                q.getOrDefault("url8", ""),
        };
        // lambda 只捕 effectively-final：上面给过默认值的变量要复制一份
        final String fr = referer;
        final String fu = ua;
        final String fh = extraHeaders;
        boolean hit = PREFETCH.containsKey(url);
        queuePrefetch(url, fr, fu, fh);
        for (String next : follow) {
            if (next.isEmpty() || next.equals(url)) continue;
            if (!core.UrlSafety.isSafeMediaUrl(next) || !looksVideoUrl(next)) continue;
            queuePrefetch(next, fr, fu, fh);
        }
        sendJson(ex, 200, "{\"code\":0,\"hit\":" + hit
                + ",\"cached\":" + PREFETCH.size()
                + ",\"bytes\":" + PREFETCH_BYTES.get() + "}");
    }

    /**
     * POST /api/proxy/test：用当前代理配置请求一个目标，回出口结果。
     *
     * <p>只回"代理配置 + 目标响应码"，不回响应体——它要能在设置页安全地
     * 反复点，也不该把任意 URL 的内容带进诊断包。
     */
    private static void handleProxyTest(HttpExchange ex) throws Exception {
        String body = read(ex.getRequestBody());
        String target = "https://www.baidu.com/";
        try {
            JSONObject in = new JSONObject(body);
            String u = in.optString("url", "").trim();
            if (!u.isEmpty()) target = u;
        } catch (Throwable ignored) {
        }
        /*
         * 目标由调用方给，必须挡掉内网/回环：这个端点只回状态码与错误，
         * 但仍是一个"盲 SSRF"入口（可被拿来探端口/云元数据）。
         * 先按字面 host 判，再做一次系统 DNS 解析复核（防 DNS rebinding）；
         * 解析失败时放行——配代理的常见原因正是本机 DNS 不可用，
         * 这时应由代理服务器去解析。
         */
        String reject = null;
        if (target.length() > 2048) {
            reject = "目标地址过长";
        } else {
            try {
                java.net.URI tu = new java.net.URI(target);
                String scheme = tu.getScheme() == null ? "" : tu.getScheme().toLowerCase(java.util.Locale.ROOT);
                String host = tu.getHost();
                String bare = host != null && host.startsWith("[") && host.endsWith("]")
                        ? host.substring(1, host.length() - 1) : host;
                if (!("http".equals(scheme) || "https".equals(scheme))) {
                    reject = "只支持 http(s) 目标";
                } else if (bare == null || bare.isEmpty()
                        || isLoopbackHost(host) || isPrivateHost(host)
                        || "0.0.0.0".equals(bare) || "::1".equals(bare)) {
                    reject = "目标必须是公网地址";
                } else {
                    try {
                        for (java.net.InetAddress a : java.net.InetAddress.getAllByName(bare)) {
                            /*
                             * 只挡真正的内网/回环/链路本地。不能直接用
                             * UrlSafety.isBlockedAddress：它还挡 198.18/15
                             * （fake-ip）与 100.64/10（CGNAT），而用户开了
                             * OpenClash / Tailscale 时正是这些段——会把
                             * 正常的公网域名误判成内网（实测 baidu 正常、
                             * test-streams.mux.dev 被判 198.18.x）。
                             */
                            if (a.isAnyLocalAddress() || a.isLoopbackAddress()
                                    || a.isLinkLocalAddress() || a.isSiteLocalAddress()) {
                                reject = "目标必须是公网地址";
                                break;
                            }
                        }
                    } catch (java.net.UnknownHostException dnsFail) {
                        // DNS 不可用（可能正需要代理）：交给代理侧解析
                    }
                }
            } catch (Throwable bad) {
                reject = "目标地址不合法";
            }
        }
        if (reject != null) {
            sendJson(ex, 400, new JSONObject().put("ok", false).put("error", reject).toString());
            return;
        }
        core.Outbound.Config cfg = core.Outbound.config();
        JSONObject out = new JSONObject();
        out.put("proxyEnabled", cfg.enabled);
        out.put("proxyType", cfg.enabled ? (cfg.socks ? "socks5" : "http") : "");
        out.put("proxyHost", cfg.host);
        out.put("proxyPort", cfg.port);
        out.put("target", target);
        long t0 = System.currentTimeMillis();
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) core.Outbound.open(new URL(target));
            c.setConnectTimeout(cfg.enabled ? cfg.connectTimeoutMs : 8000);
            c.setReadTimeout(8000);
            c.setRequestProperty("User-Agent", "tv-proxy-test/1");
            int code = c.getResponseCode();
            out.put("ok", true);
            out.put("code", code);
        } catch (Throwable t) {
            out.put("ok", false);
            out.put("error", core.Outbound.scrub(String.valueOf(t)));
        } finally {
            if (c != null) c.disconnect();
            out.put("ms", System.currentTimeMillis() - t0);
        }
        sendJson(ex, 200, out.toString());
    }

    private static void handleStream(HttpExchange ex) throws IOException {
        /*
         * 多包：分片代理的 headers/hosts/ads/rules 按站点所属包取。
         * 前端在代理 URL 上带 site；老客户端不带 → 顶层表，行为不变。
         */
        Map<String, String> q0 = query(ex);
        String site = q0.getOrDefault("site", "");
        core.SiteCtx.set(site, packOf(site));
        try {
            handleStreamInner(ex);
        } finally {
            core.SiteCtx.clear();
        }
    }

    /**
     * 目标是不是**我们自己的**本机 jar 代理（网盘源的 `/chunk` 分片）。
     *
     * <p>为什么必须放行：Guard 系网盘源的播放地址是
     * `http://127.0.0.1:<jarProxyPort>/chunk?id=…`（见 jvm.GuardShell 与
     * `pan.thread_proxy_mode=java`）。播放器给 `<video crossorigin>` 打开时，
     * 这类地址必须经 `/api/proxy/stream` 转一次才有 CORS 头（jar 代理不会
     * 回 ACAO），而 SSRF 防线按"回环地址"直接 403 —— 用户看到的是
     * 「这条线路已被源站拒绝（403），大概率已失效」，其实片子完全能播。
     *
     * <p>只认回环 host + **我们自己监听的端口**（jar 代理端口、后端端口），
     * 不是放开回环：换成 127.0.0.1:22 这类别的本机服务仍然会被挡。
     */
    private static boolean isOwnLocalProxy(String url) {
        try {
            java.net.URI u = new java.net.URI(url);
            String host = u.getHost();
            if (host == null) return false;
            String bare = host.startsWith("[") && host.endsWith("]")
                    ? host.substring(1, host.length() - 1) : host;
            boolean loop = "127.0.0.1".equals(bare) || "localhost".equals(bare) || "::1".equals(bare);
            if (!loop) return false;
            int p = u.getPort();
            if (p <= 0) return false;
            if (p == port) return true;
            /*
             * 壳的 Java 分片代理端口是**写死的 19979–19989**（`merge.j.c.g()`
             * 里的 sipush 常量，先试 19979 再顺延），跟后端端口没有关系 ——
             * 实测后端在 9979 和 19877 两种情形下，chunk 地址都是 19979。
             */
            if (p >= 19979 && p <= 19989) return true;
            try {
                return p == core.Jars.proxyPort();
            } catch (Throwable ignored) {
                return false;
            }
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 解开 Python 运行时自己的本地代理地址
     * （{@code http://127.0.0.1:<pyrt端口>/proxy?do=py&key=…&url=<目标>&referer=<源站>}）。
     *
     * <p>源脚本用 {@code getProxyUrl()} 把封面/播放地址包成这一层。pyrt 的
     * {@code /proxy} 只**原样转发字节、不重写清单**：m3u8 里的相对分片
     * （{@code index0.ts}）交给播放器会按代理 URL 解析成
     * {@code http://127.0.0.1:<pyrt端口>/index0.ts}，必然 404。用户看到的是
     * 「能搜、点播放黑屏/地址不支持」（2026-12-14 实测 sise / madouyy）。
     *
     * <p>所以在这里换成真实目标，让下游的清单重写继续按**源站 URL** 解析，
     * 并把 referer 从代理参数里带回来（源站防盗链要它）。
     *
     * <p>只认**我们自己 {@code pyRuntimeAddr} 的端口**，解出来的目标仍要过
     * 调用方的 SSRF 校验 —— 否则这就成了绕过回环防线的口子。
     *
     * @return {@code [目标URL, referer]}；不是本机 py 代理时返回 {@code null}
     */
    private static String[] unwrapPyProxy(String url) {
        try {
            java.net.URI u = new java.net.URI(url);
            String host = u.getHost();
            if (host == null || !"/proxy".equals(u.getPath())) return null;
            String bare = host.startsWith("[") && host.endsWith("]")
                    ? host.substring(1, host.length() - 1) : host;
            if (!"127.0.0.1".equals(bare) && !"localhost".equals(bare) && !"::1".equals(bare)) return null;
            int pyPort = -1;
            try {
                pyPort = new java.net.URI(pyRuntimeAddr()).getPort();
            } catch (Throwable ignored) {
            }
            if (pyPort <= 0 || u.getPort() != pyPort) return null;
            java.util.Map<String, String> pq = new java.util.HashMap<>();
            String raw = u.getRawQuery();
            if (raw != null) {
                for (String kv : raw.split("&")) {
                    int eq = kv.indexOf('=');
                    if (eq <= 0) continue;
                    try {
                        pq.put(java.net.URLDecoder.decode(kv.substring(0, eq), "UTF-8"),
                                java.net.URLDecoder.decode(kv.substring(eq + 1), "UTF-8"));
                    } catch (Exception ignored) {
                    }
                }
            }
            // 源脚本两种写法都有：baopianku/madouyy 用 url=，vbox 同形的用 u=
            String target = pq.containsKey("url") ? pq.get("url") : pq.getOrDefault("u", "");
            if (!target.startsWith("http://") && !target.startsWith("https://")) return null;
            String ref = pq.containsKey("referer") ? pq.get("referer") : pq.getOrDefault("r", "");
            return new String[]{target, ref};
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void handleStreamInner(HttpExchange ex) throws IOException {
        // 源探测自检会回环调这个端点；它的失败已经写进探测报告，不能再当生产
        // 播放故障写日志/出口统计，否则诊断页会被探测流量污染。
        boolean internal = INTERNAL_TOKEN.equals(ex.getRequestHeaders().getFirst("X-TV-Internal"));
        Map<String, String> q = query(ex);
        String url = q.get("url");
        if (url == null || url.isEmpty()) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"url required\"}");
            return;
        }
        /*
         * Python 源会把地址包成 pyrt 自己的本地代理（…:19331/proxy?do=py&url=…）。
         * 那一层不重写清单，相对分片交给播放器会解析成 pyrt 根路径 → 404；
         * 解成真实地址后由下面的清单重写按源站 URL 解析（2026-12-14 实测
         * sise / madouyy 这类源：能搜、点播放黑屏）。
         */
        String pyReferer = "";
        String[] unwrapped = unwrapPyProxy(url);
        if (unwrapped != null) {
            url = unwrapped[0];
            pyReferer = unwrapped[1];
        }
        // hosts 表映射必须在 SSRF 校验**之前**：校验的应该是真正要连的地址。
        // 反过来的话 `fake.local=192.168.1.2` 这种映射永远过不了校验
        // （域名解析不出来 → 判不安全），表现为"配了 hosts 却没生效"。
        String[] mappedEntry = mapHost(url);
        url = mappedEntry[0];
        // SSRF 入口校验：目标完全由调用方给，不挡就等于开放正向代理。
        // 用宽松档（允许局域网），因为自建片源在 192.168/10.x 上是真实场景；
        // 回环与链路本地（云元数据 169.254.169.254）仍然拒绝。
        boolean ownProxy = isOwnLocalProxy(url);
        if (!ownProxy && !core.UrlSafety.isSafeMediaUrl(url)) {
            // 记一条 warn：诊断层要靠它判「分片被 SSRF 防线挡了」。
            // url 先 scrub 再落库，避免把带 token 的源地址写进日志面板。
            if (!internal) core.LogBuffer.warn("stream", "blocked ssrf " + core.LogBuffer.scrub(url));
            sendJson(ex, 403, "{\"code\":-1,\"msg\":\"url not allowed\"}");
            return;
        }
        String referer = q.getOrDefault("referer", "");
        String ua = q.getOrDefault("ua", "");
        if (referer.isEmpty()) referer = pyReferer;
        // headers 表只做兜底：调用方（spider → 前端 → 这里）给的永远优先
        if (referer.isEmpty()) referer = defaultHeader("Referer");
        if (ua.isEmpty()) ua = defaultHeader("User-Agent");
        if (ua.isEmpty()) ua = "Mozilla/5.0";
        String range = ex.getRequestHeaders().getFirst("Range");
        /*
         * 额外请求头（JSON）。Referer/UA 单独走参数是为了兼容老地址；
         * 其余（Cookie / Origin / 自定义 token）从这里透传。
         * 只保留白名单外的普通头，长度上限 2KB，换行直接丢。
         */
        String extraHeaders = core.HeaderPass.normalizeExtraHeaders(q.get("headers"));
        java.util.Map<String, String> extraMap = core.HeaderPass.parseHeaderMap(extraHeaders);

        /*
         * 分片预取命中（2026-12-05）：内存直吐，TTFB≈0。
         * 只对"无 Range 的视频分片"生效——mp4 按 Range 拉的部分请求，内存里
         * 那份整片数据对不上偏移，宁可回源也别给错数据。
         */
        if (range == null && looksVideoUrl(url)) {
            byte[] pre = prefetchTake(url);
            // 正在预取同一片：等它（≤8s）比回源再拉一遍划算，超时就照常回源
            if (pre == null && PREFETCH_PENDING.contains(url)) {
                pre = awaitPrefetch(url, 8_000);
            }
            if (pre != null) {
                if (!internal) core.Trace.count("stream.prefetch", true, 1, null);
                applyCors(ex);
                Headers preOut = ex.getResponseHeaders();
                preOut.set("Content-Type", fragContentType(url));
                preOut.set("Accept-Ranges", "bytes");
                ex.sendResponseHeaders(200, pre.length);
                ex.getResponseBody().write(pre);
                ex.close();
                return;
            }
        }

        // 手动跟随重定向，而不是让 HttpURLConnection 自己跟：
        // 自动跟随的连接目标不经任何检查，一个公网 URL 跳 302 到
        // http://169.254.169.254/ 就能读到云凭据。每一跳都用严格档复核。
        HttpURLConnection c;
        int code;
        String current = url;
        int hop = 0;
        /*
         * 代理出口被拒时改直连重试一次（只影响 /api/proxy/stream，不动源站/搜索）。
         *
         * 实测（2026-12-13）：不少国内 CDN 会拒 Clash 出口 IP（回 403），节点抖动时
         * 回 502/504，而同一 URL 直连 200。用户看到的是“某部片/某条线进不去”，
         * 重试几次又好了 —— 属于播放偶发失败里最难定位的一类。
         */
        boolean directRetry = false;
        try {
            while (true) {
                String[] mapped = mapHost(current);
                c = directRetry ? openStreamDirect(mapped[0]) : openStream(mapped[0], referer, ua);
                if (!mapped[1].isEmpty()) c.setRequestProperty("Host", mapped[1]);
                c.setInstanceFollowRedirects(false);
                /*
                 * 首字节护栏（2026-12-05）：connect 12s / 等头 20s。
                 * 客户端 TTFB 是 15s——它先超时就会掐断连接，但**槽还在我们手里**，
                 * 上游慢时这个槽要被白占 30~45s。把头阶段压到 20s（拿不到头就
                 * 504 释放），正文阶段在拿到响应码后再放宽到 30s。
                 */
                c.setConnectTimeout(12_000);
                c.setReadTimeout(20_000);
                c.setRequestProperty("User-Agent", ua);
                if (!referer.isEmpty()) c.setRequestProperty("Referer", referer);
                if (range != null) c.setRequestProperty("Range", range);
                core.HeaderPass.applyExtraHeaders(c, extraMap);

                try {
                    code = c.getResponseCode();
                } catch (java.io.IOException sslErr) {
                    /*
                     * 连接层失败也先试直连：代理节点挂掉时抛的是 SocketException /
                     * ConnectException（不是 SSL 类），原来只能回 502。
                     */
                    if (!directRetry && core.Outbound.enabled()) {
                        try {
                            c.disconnect();
                        } catch (Exception ignored) {
                        }
                        directRetry = true;
                        if (!internal) core.LogBuffer.warn("stream", "代理连接失败，改直连重试 "
                                + core.LogBuffer.scrub(current) + " -> " + sslErr);
                        continue;
                    }
                    /*
                     * ★ 握手阶段就失败时，下面那段"按状态码回退"根本走不到
                     * （实测 2026-11-28，XGIMI 投影仪 Android 9）。
                     *
                     * DoH 拿到的是直连节点；它若已换成 Let's Encrypt 新根链
                     * （YR2 → Root YR → 跨签名 X1），老 Android 的根证书库构建
                     * 不出这条链，getResponseCode() 直接抛
                     * `SSLHandshakeException: Handshake failed`。而同一时刻系统
                     * DNS 走代理/fake-ip 连的是另一个节点，TLS 反而正常
                     * （实测 safeDns=false 时同一个 m3u8 立刻 200）。
                     *
                     * 所以 SSL 类失败 + 开着 safeDns 时退回域名直连重试一次；
                     * 超时不回退——那多半是节点真挂了，回退只会多耗一轮。
                     */
                    if (!(sslErr instanceof javax.net.ssl.SSLException)
                            || !loadPolicy().optBoolean("safeDns", false)) {
                        throw sslErr;
                    }
                    try {
                        c.disconnect();
                    } catch (Exception ignored) {
                    }
                    c = (HttpURLConnection) new URL(current).openConnection();
                    c.setInstanceFollowRedirects(false);
                    c.setConnectTimeout(12_000);
                    c.setReadTimeout(20_000);
                    c.setRequestProperty("User-Agent", ua);
                    if (!referer.isEmpty()) c.setRequestProperty("Referer", referer);
                    if (range != null) c.setRequestProperty("Range", range);
                    core.HeaderPass.applyExtraHeaders(c, extraMap);
                    code = c.getResponseCode();
                }
                // 安全 DNS 把域名换成 IP 直连，某些 CDN（如 mux.dev）依赖 SNI 做路由，
                // 会返回 421。这种情况下退回正常解析重试一次，避免安全 DNS 反而弄坏别的站点。
                if (code == 421 || code == 400 || code == 502 || code == 503) {
                    JSONObject policy = loadPolicy();
                    if (policy.optBoolean("safeDns", false)) {
                        try {
                            c.disconnect();
                        } catch (Exception ignored) {
                        }
                        c = (HttpURLConnection) new URL(current).openConnection();
                        c.setInstanceFollowRedirects(false);
                        c.setConnectTimeout(12_000);
                        c.setReadTimeout(20_000);
                        c.setRequestProperty("User-Agent", ua);
                        if (!referer.isEmpty()) c.setRequestProperty("Referer", referer);
                        if (range != null) c.setRequestProperty("Range", range);
                        core.HeaderPass.applyExtraHeaders(c, extraMap);
                        try {
                            code = c.getResponseCode();
                        } catch (IOException e) {
                            code = 502;
                        }
                    }
                }

                /*
                 * 代理出口被源站拒（403/451）或节点故障（502/503/504）→ 改直连重试一次。
                 * 放在 safeDns 回退之后，避免和 DoH 分支互相抢重试。
                 */
                if (!directRetry && core.Outbound.enabled()
                        && (code == 403 || code == 451 || code == 502
                            || code == 503 || code == 504)) {
                    try {
                        c.disconnect();
                    } catch (Exception ignored) {
                    }
                    directRetry = true;
                    if (!internal) core.LogBuffer.warn("stream", "代理回 " + code + "，改直连重试 "
                            + core.LogBuffer.scrub(current));
                    continue;
                }

                boolean redirect = code == 301 || code == 302 || code == 303
                        || code == 307 || code == 308;
                if (!redirect) break;

                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (loc == null || loc.isEmpty()) {
                    sendJson(ex, 502, "{\"code\":-1,\"msg\":\"redirect without location\"}");
                    return;
                }
                if (hop++ >= MAX_PROXY_REDIRECTS) {
                    sendJson(ex, 502, "{\"code\":-1,\"msg\":\"too many redirects\"}");
                    return;
                }
                String next = resolveUrl(current, loc);
                if (!core.UrlSafety.isSafeHttpUrl(next)) {
                    if (!internal) {
                        System.out.println("[proxy] blocked redirect " + current + " -> " + next);
                        core.LogBuffer.warn("proxy", "blocked redirect " + core.LogBuffer.scrub(current) + " -> " + core.LogBuffer.scrub(next));
                    }
                    sendJson(ex, 403, "{\"code\":-1,\"msg\":\"redirect target not allowed\"}");
                    return;
                }
                current = next;
            }
        } catch (IOException e) {
            // 代理失败必须留痕：否则"偶尔进不去播放页"永远查不到原因
            if (!internal) {
                core.LogBuffer.warn("stream", "代理失败 " + core.LogBuffer.scrub(url) + " -> " + e);
                // 播放/直播拉流也按 host:port 记一笔：这两个场景的"黑屏"最容易被
                // 误判成播放器问题，其实常常是出站端口被拦（见 EgressStats 的注释）
                core.EgressStats.recordFromUrl(current, e, "播放");
            }
            sendJson(ex, 502, "{\"code\":-1,\"msg\":" + JSONObject.quote(String.valueOf(e)) + "}");
            return;
        }
        Headers out = ex.getResponseHeaders();
        // 头阶段已过（首字节护栏解除）→ 正文放宽到 30s：慢源一片 30s 内
        // 字节间隔是正常的，只在真正断流 30s 时才放弃
        try {
            c.setReadTimeout(30_000);
        } catch (Exception ignored) {
            /* 连接可能已被对端关闭 */
        }
        String ct = c.getContentType();
        // 用最终地址（跟随重定向之后）判断与解析相对路径：
        // 源站常见 302 到另一个主机/目录，拿最初的 url 当基准会把分片拼错。
        String lower = current.toLowerCase();
        boolean looksM3u8 = lower.contains(".m3u8") || (ct != null && ct.contains("mpegurl"));

        if (looksM3u8 && code < 400) {
            // m3u8：读出内容，把分片/子清单 URL 改写成本代理
            InputStream in = c.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
            in.close();
            c.disconnect();

            String text = new String(bos.toByteArray(), StandardCharsets.UTF_8);
            // 有些"源"返回 HTML 或广告占位（甚至 ASCII 艺术），不是真 m3u8。
            // 真清单必须以 #EXTM3U 开头；否则原样透传，避免把垃圾当清单重写。
            if (!text.trim().startsWith("#EXTM3U")) {
                byte[] raw = bos.toByteArray();
                out.set("Content-Type", ct == null ? "text/plain; charset=utf-8" : ct);
                applyCors(ex);
                ex.sendResponseHeaders(200, raw.length);
                ex.getResponseBody().write(raw);
                ex.close();
                return;
            }

            String baseUrl = current.substring(0, current.lastIndexOf('/') + 1);
            /*
             * 子清单/分片一律改写成「以 / 开头的路径」，由播放器按清单自身 URL 解析。
             *
             * 不能拼外部绝对基址：基址只能靠 Host/Referer/X-Forwarded-Proto 猜，而飞牛
             * App 走外网访问中继时三者互相矛盾——实测 Host 被改写成内网 IP
             * （192.168.1.20）、X-Forwarded-Proto 写 http，Referer 却还是
             * https://office.xxx:58223/。猜错的结果是 http://192.168.1.20/app/tv/…
             * 打到 80 端口（无人监听），症状是 master 200、子清单/分片一条都不发
             * （hls.js levelLoadError），PC 浏览器走局域网 http 却正常。
             *
             * 只取网关注入的 X-Forwarded-Prefix：直连 30010 → /api/proxy/stream?…，
             * 网关 → /app/tv/api/proxy/stream?…；协议/域名/端口全继承清单 URL，
             * https 页面也就不会再拿到 http 子地址。
             */
            String selfBase = forwardedPrefix(ex);

            PlaylistOut po = buildProxiedPlaylist(text, baseUrl, referer, ua, selfBase,
                    extraHeaders, null);

            /*
             * 广告分片（TVBox `rules` 表的**播放器语义**）。
             *
             * 只有显式开了 filterAds 才动：规则来自网上，配置作者写的正则
             * 一旦过宽就能把整集删空，所以默认不启用。
             *
             * 两条护栏缺一不可（配置写错是最常见的广告 bug）：
             *   · 一个分片都不剩 → 回退原文
             *   · 删掉超过一半时长 → 回退原文
             * 没有护栏时用户看到的是 hls.js 的"没有可播档位"，
             * 根本不会想到是去广告规则干的。
             */
            if (filterAdsEnabled()) {
                SniffRule ad = playbackAdRule(current, text, baseUrl);
                if (ad != null) {
                    String work = applyAdTextRules(text, ad);
                    PlaylistOut cut = buildProxiedPlaylist(work, baseUrl, referer, ua, selfBase,
                            extraHeaders, adDurations(ad));
                    double orig = playlistDuration(text);
                    int removed = playlistSegments(text) - cut.segs;
                    if (cut.segs == 0 || (orig > 0 && cut.keptDur < orig * 0.5)) {
                        if (!internal) core.LogBuffer.warn("ads", "规则「" + ad.name + "」删得过多（剩 "
                                + cut.segs + " 片 / " + Math.round(cut.keptDur)
                                + "s），已回退原清单");
                    } else if (removed > 0) {
                        po = cut;
                        if (!internal) core.LogBuffer.info("ads", "规则「" + ad.name + "」删除 " + removed
                                + " 个分片（保留 " + Math.round(cut.keptDur) + "s）");
                    }
                }
            }
            byte[] data = po.body.getBytes(StandardCharsets.UTF_8);
            out.set("Content-Type", "application/vnd.apple.mpegurl");
            applyCors(ex);
            ex.sendResponseHeaders(200, data.length);
            ex.getResponseBody().write(data);
            ex.close();
            return;
        }

        // 普通二进制流（mp4 / ts / key）：透传，保留 Range 语义
        //
        // ★ 「假流」识别：请求的是视频分片，上游却回 image/*。
        //
        // 实测（AppRJ 的 603 个分片）：清单本身完全合法，但每个 .ts 打开都是
        // 一张 PNG 占位图（首字节 0x89）。播放器侧表现是"能加载清单、起播就
        // 解码失败"，用户看到的只是一句"解码错误"，完全不知道是源站在放广告图。
        // 这里直接判死并给出可读原因，前端据此把这条线路记为失败、自动换线
        // （比让它慢慢解码失败快得多，也不会白占带宽）。
        //
        // 判据用请求的扩展名而不是"猜内容"：只有 .ts/.m4s/.mp4 这类**明确是视频**
        // 的请求才做这个检查，避免把正常的海报请求误判。
        if (ct != null && ct.toLowerCase().startsWith("image/") && looksVideoUrl(current)) {
            if (!internal) core.LogBuffer.warn("proxy", "fake stream: " + core.LogBuffer.scrub(current)
                    + " -> " + ct);
            // 手工拼 JSON：android-json 的 put 抛受检 JSONException，
            // 在这条 path 上再加 try/catch 只会把代码弄乱（sendError 同理）。
            sendText(ex, 502, "{\"code\":-1,\"fakeStream\":true,\"msg\":"
                    + JSONObject.quote("该线路返回的不是视频（" + ct + "），请换线路") + "}",
                    "application/json; charset=utf-8");
            c.disconnect();
            return;
        }
        applyCors(ex);
        out.set("Access-Control-Expose-Headers",
                "Content-Length,Content-Range,Accept-Ranges,"
                        + "X-Danmaku-Source,X-Danmaku-Count,X-Danmaku-Total,X-Danmaku-Empty,"
                        + "X-Danmaku-Params");
        if (ct != null) out.set("Content-Type", ct);
        /*
         * DLNA 严格端（实测 Windows Media Player 类 DMR）会先看这两个头再决定
         * 要不要起播：缺 contentFeatures 时只把 URI 存下来，NrTracks 保持 0、
         * 永远不取流。只对视频二进制加，m3u8 不走这里。
         */
        if (ct != null && ct.toLowerCase().startsWith("video/")) {
            out.set("contentFeatures.dlna.org",
                    "DLNA.ORG_OP=01;DLNA.ORG_CI=0;"
                            + "DLNA.ORG_FLAGS=01700000000000000000000000000000");
            out.set("transferMode.dlna.org", "Streaming");
        }
        String cr = c.getHeaderField("Content-Range");
        if (cr != null) out.set("Content-Range", cr);
        out.set("Accept-Ranges", "bytes");
        String cl = c.getHeaderField("Content-Length");
        long len = cl == null ? -1 : Long.parseLong(cl);
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        ex.sendResponseHeaders(code, len > 0 ? len : 0);
        OutputStream os = ex.getResponseBody();
        if (in != null) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) os.write(buf, 0, n);
            in.close();
        }
        os.close();
        c.disconnect();
    }

    /**
     * URL 是否明确指向视频分片。
     *
     * <p>只看路径扩展名，不看 query（分片地址普遍带 `?sign=…&t=…`）。
     * 用于「假流检测」：只有可能是视频的请求才值得校验上有没有谎报类型。
     */
    private static boolean looksVideoUrl(String url) {
        if (url == null) return false;
        String path = url;
        int q = path.indexOf('?');
        if (q > 0) path = path.substring(0, q);
        String p = path.toLowerCase();
        return p.endsWith(".ts") || p.endsWith(".m4s") || p.endsWith(".mp4")
                || p.endsWith(".m4v") || p.endsWith(".flv") || p.endsWith(".mkv")
                || p.endsWith(".webm") || p.endsWith(".mov") || p.endsWith(".aac")
                || p.endsWith(".m4a") || p.endsWith(".mp3");
    }

    /**
     * 把清单里的相对 URI 解析成绝对 URL。
     *
     * 不能直接 baseUrl + uri：当 uri 以 "/" 开头时（很多源这样写密钥地址），     * 必须替换掉整个 path，否则会拼成 `normal/1649851//api/v2/...` 这种坏路径。
     */
    private static String resolveUrl(String baseUrl, String uri) {
        if (uri == null || uri.isEmpty()) return baseUrl;
        if (uri.startsWith("http://") || uri.startsWith("https://")) return uri;
        try {
            // 手工切出 origin，避免 URI.create 因为清单 URL 带空格/中文而失败
            int sep = baseUrl.indexOf("://");
            if (sep < 0) return baseUrl + uri;
            int slash = baseUrl.indexOf('/', sep + 3);
            String origin = slash < 0 ? baseUrl : baseUrl.substring(0, slash);
            if (uri.startsWith("/")) return origin + uri;

            // 相对路径：取 base 的目录部分（去掉 ?query 和最后一段）
            String dir = baseUrl;
            int q = dir.indexOf('?');
            if (q >= 0) dir = dir.substring(0, q);
            int lastSlash = dir.lastIndexOf('/');
            if (lastSlash > sep + 2) dir = dir.substring(0, lastSlash + 1);
            else dir = origin + "/";
            return dir + uri;
        } catch (Exception e) {
            return baseUrl + uri;
        }
    }

    /**
     * 把绝对地址包成"经本代理"的地址。
     *
     * <p><b>必须是绝对地址</b>（实测踩过）：早期返回相对路径
     * {@code /api/proxy/stream?...}，而 m3u8 里的分片行会被播放器
     * <b>以清单自身的 URL 为基准</b>解析，于是
     * {@code https://cdn.example/movie/index.m3u8} 里的
     * {@code /api/proxy/stream?...} 被解析成
     * {@code https://cdn.example/api/proxy/stream?...} —— 打到源站必然 404。
     * 表现是"清单能拿到、一播就失败"，且多个源同时中招
     * （Gulu / AppRJ / Jianpian 实测均如此）。
     *
     * @param selfBase 外部可达的本服务基址，如 {@code http://192.168.1.10:30010}
     * @param extraHeaders 额外请求头的 JSON 串（可空）；分片请求必须一起带上，
     *                     否则首片用 Cookie 拿到了、后续分片又 403
     */
    private static String proxyUrl(String abs, String referer, String ua, String selfBase,
                                   String extraHeaders)
            throws IOException {
        StringBuilder sb = new StringBuilder(selfBase).append("/api/proxy/stream?url=")
                .append(URLEncoder.encode(abs, "UTF-8"));
        if (referer != null && !referer.isEmpty())
            sb.append("&referer=").append(URLEncoder.encode(referer, "UTF-8"));
        if (ua != null && !ua.isEmpty())
            sb.append("&ua=").append(URLEncoder.encode(ua, "UTF-8"));
        if (extraHeaders != null && !extraHeaders.isEmpty())
            sb.append("&headers=").append(URLEncoder.encode(extraHeaders, "UTF-8"));
        return sb.toString();
    }

    // ---------------------------------------------------------------- webdav

    // ---------------------------------------------------------------- library

    // ---------------------------------------------------------------- cache

    // ---------------------------------------------------------------- scrape

    /**
     * 刮削：把片名换成海报与年份。
     *
     * <p>GET  {@code /api/scrape?title=白夜追凶&year=2017}  单条
     * <br>POST {@code /api/scrape}  {@code {"groups":[{title,year}]}}  批量
     * <br>DELETE {@code /api/scrape}                       清空缓存
     *
     * <p><b>失败必须退化成文件名</b>：内网/离线环境刮不到是常态，
     * 刮削只是"更好看"，不能变成"打不开"。任何异常都返回 ok=false 但保留 title。
     */
    /**
     * DLNA 投屏。
     *
     * <p>GET  {@code /api/cast}                          发现设备
     * <br>POST {@code /api/cast}  {action, device, url, title, seconds}
     *
     * <p><b>为什么不缓存设备列表</b>：电视刚开机时 SSDP 响应可能慢半拍，
     * 缓存住"上次的列表"会让用户找不到刚打开的设备。发现本身只要 2.5 秒。
     */
    private static void handleCast(HttpExchange ex) throws Exception {
        String method = ex.getRequestMethod();
        Map<String, String> q = query(ex);
        if ("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method)) {
            int timeout = 2500;
            try {
                timeout = Integer.parseInt(trimToEmpty(q.getOrDefault("timeout", "2500")));
            } catch (NumberFormatException ignored) {
            }
            List<core.Cast.Device> list = core.Cast.discover(Math.min(8000, Math.max(800, timeout)));
            sendJson(ex, 200, new JSONObject().put("ok", true)
                    .put("devices", core.Cast.toJson(list))
                    .put("count", list.size()).toString());
            return;
        }
        if (!"POST".equalsIgnoreCase(method)) {
            sendJson(ex, 405, "{\"code\":-1,\"msg\":\"method not allowed\"}");
            return;
        }
        String body = read(ex.getRequestBody());
        JSONObject in = body == null || body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
        String action = trimToEmpty(in.optString("action", "play"));
        JSONObject devJson = in.optJSONObject("device");
        if (devJson == null) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"device required\"}");
            return;
        }
        core.Cast.Device d = core.Cast.fromJson(devJson);
        if (d.controlUrl.isEmpty()) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"device 缺少 controlUrl，请重新发现\"}");
            return;
        }
        JSONObject r;
        switch (action) {
            case "pause":
                r = core.Cast.pause(d);
                break;
            case "stop":
                r = core.Cast.stop(d);
                break;
            case "seek":
                r = core.Cast.seek(d, Math.max(0, in.optInt("seconds", 0)));
                break;
            case "status":
                r = core.Cast.status(d);
                break;
            case "protocols":
                r = new JSONObject().put("ok", true).put("sink", core.Cast.protocols(d));
                break;
            case "play":
                /*
                 * 不带 url 的 play = 从暂停继续（前端 castToggle 的续播）；
                 * 带 url 仍走下面的推送逻辑，兼容老前端"重推当前集"的用法。
                 * 续播如果也 SetAVTransportURI，设备会回到 0 重新缓冲（实测乐播）。
                 */
                if (trimToEmpty(in.optString("url", "")).isEmpty()) {
                    r = core.Cast.resume(d);
                    break;
                }
                // fall through：带 url 的就是一次新的推送
            default: {
                String url = trimToEmpty(in.optString("url", ""));
                if (url.isEmpty()) {
                    sendJson(ex, 400, "{\"code\":-1,\"msg\":\"url required\"}");
                    return;
                }
                /*
                 * 老客户端 / PC 本机后端会把 127.0.0.1 的代理地址直接投出去，
                 * 而 UrlSafety 拒绝回环。这里先尝试改写成局域网旁路地址
                 * （白名单 + ct 令牌），改不了再交给校验给出拒绝。
                 */
                String peer = trimToEmpty(devJson.optString("host", ""));
                if (core.CastLan.port() <= 0) {
                    try {
                        startCastLan();
                    } catch (Exception ignored) {
                    }
                }
                String fixed = core.CastLan.rewriteLoopback(url, peer);
                if (!fixed.isEmpty()) url = fixed;
                // 只允许投我们自己的地址或局域网 http：让后端把任意 URL 推给电视，
                // 等于给了它一个"让内网设备去访问任意地址"的能力（SSRF 的变种）。
                if (!core.UrlSafety.isSafeMediaUrl(url)) {
                    sendJson(ex, 403, "{\"code\":-1,\"msg\":\"url not allowed\"}");
                    return;
                }
                r = core.Cast.play(d, url, trimToEmpty(in.optString("title", "")));
            }
        }
        sendJson(ex, 200, r.toString());
    }

    /**
     * 刮削端点。
     *
     * <pre>
     * POST   /api/scrape           {"groups":[{title,year}]}  批量补元数据
     * GET    /api/scrape?title=&amp;year=                         单条查询（走缓存）
     * GET    /api/scrape?title=&amp;year=&amp;refresh=1               单条强制重查（跳过缓存）
     * DELETE /api/scrape?title=&amp;year=                         解除这一条的绑定
     * DELETE /api/scrape                                     清空整个缓存
     * </pre>
     *
     * <p>带 title 的 DELETE 是「解除绑定」：删掉这条片名到豆瓣条目的映射，
     * 下次列目录会重新匹配。不带 title 才是原来的"清空全部"——
     * 两者共用一个方法，靠 title 是否为空区分，避免再加一个端点。
     */
    private static void handleScrape(HttpExchange ex) throws Exception {
        String method = ex.getRequestMethod();
        Map<String, String> q = query(ex);
        String title = trimToEmpty(q.get("title"));
        // 片库 id：让缓存 key 带上库维度（两个库各有《教父》时不能共用一条）。
        // **可省略**——省略就是旧的全局条目，老客户端不受影响。
        String lib = trimToEmpty(q.get("lib"));
        int year = 0;
        try {
            year = Integer.parseInt(trimToEmpty(q.get("year")));
        } catch (Exception ignored) {
        }

        if ("DELETE".equalsIgnoreCase(method)) {
            if (title.isEmpty()) {
                sendJson(ex, 200, new JSONObject().put("ok", core.Scrape.clear()).toString());
                return;
            }
            boolean ok = core.Scrape.unbind(lib, title, year);
            sendJson(ex, 200, new JSONObject().put("ok", ok).put("title", title).toString());
            return;
        }
        if ("POST".equalsIgnoreCase(method)) {
            String body = read(ex.getRequestBody());
            JSONObject in = body == null || body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
            JSONArray groups = in.optJSONArray("groups");
            if (groups == null) {
                sendJson(ex, 400, "{\"code\":-1,\"msg\":\"groups required\"}");
                return;
            }
            // force 让「重新搜刮」不用先 DELETE 再 GET：一次请求拿到新结果，
            // 中途失败也不会留下"删了旧的、没拿到新的"的空窗。
            boolean force = in.optBoolean("refresh", false) || in.optBoolean("force", false);
            // lib 优先取 body（批量时前端一次带上），退到 query
            String postLib = trimToEmpty(in.optString("lib", ""));
            if (postLib.isEmpty()) postLib = lib;
            sendJson(ex, 200, new JSONObject().put("ok", true)
                    .put("items", core.Scrape.enrich(postLib, groups, force)).toString());
            return;
        }
        if (title.isEmpty()) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"title required\"}");
            return;
        }
        boolean refresh = "1".equals(q.get("refresh")) || "true".equalsIgnoreCase(q.get("refresh"));
        sendJson(ex, 200, core.Scrape.lookup(lib, title, year, refresh).toString());
    }

    // ---------------------------------------------------------------- transcode

    /**
     * 起播前线路预检（#16）：GET {@code /api/line/probe?url=...&header=...}。
     *
     * <p>为什么不在浏览器里直接 fetch：源站基本都不给 CORS，跨域请求一律
     * TypeError，分不出"死链"和"没带 CORS 的活链"。由后端探活才准。
     *
     * <p>只做一件事：GET + {@code Range: bytes=0-1}，2 秒超时。
     *   · 2xx/3xx → ok（206 也正常，HLS 分片服务器常回 206）
     *   · 4xx/5xx → dead（403/404 换个线路更快，别等播放器 20 秒）
     *   · 连接失败/超时 → dead（2 秒都连不上，播放器也起不来）
     *   · 私网/非法 URL → unknown（不放行 SSRF，也不判死）
     *
     * <p>不跟 302：预检只判断"这个地址活着"，跟随会白拉一次跳转目标；
     * 播放器自己会跟。清单会再看一层首个分片/变体（见 probeLineOnce）。
     *
     * <p><b>必须和拉流走同一条出口</b>（{@code Outbound.open}）：分片代理是带
     * policy.json 代理的，预检若直连就成了"代理能播、预检判死"。实测
     * 2026-12-14 missav 的镜像 vip3.slbfsl.com 直连会被源站 reset TLS
     * （SocketException），走代理 200 —— 用户看到的是"预检失败（地址打不开）"，
     * 而同一地址播放器其实拉得动。
     */
    private static void handleLineProbe(HttpExchange ex) throws Exception {
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, "{\"code\":-1,\"msg\":\"method not allowed\"}");
            return;
        }
        Map<String, String> q = query(ex);
        String url = trimToEmpty(q.get("url"));
        String header = trimToEmpty(q.get("header"));
        JSONObject out = new JSONObject();
        if (url.isEmpty()) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"url required\"}");
            return;
        }
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            out.put("ok", false).put("state", "unknown").put("reason", "scheme");
            sendJson(ex, 200, out.toString());
            return;
        }
        // 与转码同一条 SSRF 防线：公网部署不允许借后端探内网。
        if (!core.UrlSafety.isSafeMediaUrl(url)
                && !Boolean.getBoolean("tv.test.allowLoopbackCache")) {
            out.put("ok", true).put("state", "unknown").put("reason", "unsafe");
            sendJson(ex, 200, out.toString());
            return;
        }
        out = probeLineOnce(url, header, false);
        /*
         * 代理出口被拒（403/451/502/503/504）或连接层失败 → 直连再验一次。
         *
         * 实测 2026-12-18（115 原画）：同一个 CDN 直链代理偶发 403、直连 206，
         * 预检就判 dead，用户看到「预检失败（地址打不开）」；而 /api/proxy/stream
         * 早就有同样的直连重试。超时不重试（判 unknown，交给播放器），与
         * stream 的口径一致。
         */
        int status = out.optInt("status", 0);
        boolean rejected = status == 403 || status == 451 || status == 502
                || status == 503 || status == 504;
        boolean connectFailed = "dead".equals(out.optString("state", ""))
                && status == 0 && !"timeout".equals(out.optString("reason", ""));
        if ("dead".equals(out.optString("state", "")) && core.Outbound.enabled()
                && (rejected || connectFailed)) {
            core.LogBuffer.warn("probe", "代理预检失败（"
                    + (status > 0 ? String.valueOf(status) : out.optString("reason", ""))
                    + "），改直连重试 " + core.LogBuffer.scrub(url));
            out = probeLineOnce(url, header, true);
        }
        sendJson(ex, 200, out.toString());
    }

    /**
     * 单次媒体 URL 预检。direct=true 时不走 policy 里的代理。
     *
     * <p>超时判 unknown 而不是 dead：移动网络/并发拉分片时 2 秒很容易撞上，
     * 误判会让前端把本来能播的线路切掉（见 handleLineProbe 的注释）。
     *
     * <p>命中清单/网页时继续往下看一层（最多 2 层）：只验状态码会把
     * “清单 200、分片 404”的线路判活（实测下饭秒播默认线路首/中/尾分片全 404），
     * 用户起播后才看到「分片已不存在（404）」；把 parse=0 的网页当媒体交给
     * 播放器则只会报解码失败（实测影视 建安的 qq 线路）。分片超时仍判 unknown，
     * 只有分片明确 4xx/5xx 才算 dead。
     */
    private static JSONObject probeLineOnce(String url, String header, boolean direct) throws Exception {
        return probeLineOnce(url, header, direct, 0);
    }

    private static JSONObject probeLineOnce(String url, String header, boolean direct, int depth) throws Exception {
        JSONObject out = new JSONObject();
        long t0 = System.currentTimeMillis();
        java.net.HttpURLConnection c = null;
        try {
            c = direct
                    ? (java.net.HttpURLConnection) new java.net.URL(url).openConnection()
                    : (java.net.HttpURLConnection) core.Outbound.open(new java.net.URL(url));
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(2000);
            c.setReadTimeout(2000);
            c.setRequestMethod("GET");
            // 64KB 是为了读完整个清单（master 变体地址可能在 1KB 之后）；单个媒体文件只读这一小段
            c.setRequestProperty("Range", "bytes=0-65535");
            c.setRequestProperty("Accept", "*/*");
            // 源站要的 UA/Referer（与转码同一份头；只取白名单键）
            applyProbeHeaders(c, header);
            int code = c.getResponseCode();
            long ms = System.currentTimeMillis() - t0;
            // 416 = 资源在、只是 Range 起点过了文件尾，照样算活着
            boolean ok = (code >= 200 && code < 400) || code == 416;
            out.put("ok", ok).put("state", ok ? "ok" : "dead")
                    .put("status", code).put("ms", ms);
            if (!ok) return out;
            String text = "";
            try (java.io.InputStream in = c.getInputStream()) {
                byte[] buf = new byte[8192];
                java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                int n;
                while (bo.size() < 65536 && (n = in.read(buf)) != -1) {
                    bo.write(buf, 0, Math.min(n, 65536 - bo.size()));
                }
                text = new String(bo.toByteArray(), StandardCharsets.UTF_8).trim();
                if (text.startsWith("\uFEFF")) text = text.substring(1).trim();
            } catch (Exception ignored) {
                // 状态码已经 ok，正文读不到（慢链/提前断开）不据此判死
            }
            if (depth < 2 && text.startsWith("#EXTM3U")) {
                String child = firstHlsUri(text, url);
                if (!child.isEmpty()) {
                    JSONObject sg = probeLineOnce(child, header, direct, depth + 1);
                    if ("dead".equals(sg.optString("state", ""))) {
                        out.put("ok", false).put("state", "dead")
                                .put("status", sg.optInt("status", code))
                                .put("reason", "HLS 分片不可达：" + sg.optString("reason", ""));
                    }
                }
            } else if (depth == 0 && text.startsWith("<")) {
                out.put("ok", false).put("state", "dead").put("reason", "返回的是网页而非媒体");
            }
        } catch (java.net.SocketTimeoutException te) {
            long ms = System.currentTimeMillis() - t0;
            out.put("ok", true).put("state", "unknown").put("ms", ms)
                    .put("reason", "timeout");
        } catch (Exception e) {
            long ms = System.currentTimeMillis() - t0;
            out.put("ok", false).put("state", "dead").put("ms", ms)
                    .put("reason", e.getClass().getSimpleName());
        } finally {
            if (c != null) {
                try {
                    c.disconnect();
                } catch (Exception ignored) {
                }
            }
        }
        return out;
    }

    /** m3u8 里第一个非注释行（master 是变体、媒体清单是分片），相对解析。 */
    private static String firstHlsUri(String text, String baseUrl) {
        for (String raw : text.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            try {
                return new java.net.URL(new java.net.URL(baseUrl), line).toString();
            } catch (Exception e) {
                return line;
            }
        }
        return "";
    }

    /** 预检请求头：只透传播放链路上常见的防盗链键（与代理/转码白名单同口径）。 */
    private static void applyProbeHeaders(java.net.HttpURLConnection c, String headerJson) {
        // 与真实播放同一口径：代理流在没 UA 时会兜底 Mozilla/5.0（见 handleStream 的 ua），
        // 预检不带 UA 会把同一条能播的线路判 dead，前端据此自动换线/报错。
        // 实测 2026-12-17：dytt/天堂系地址无 UA 403、带 UA 206。显式 header 仍可覆盖。
        c.setRequestProperty("User-Agent", "Mozilla/5.0");
        if (headerJson == null || headerJson.isEmpty()) return;
        // 与代理/转码共用 HeaderPass 黑名单：保留自定义鉴权头，禁 Range/Host/换行注入
        for (Map.Entry<String, String> e : core.HeaderPass.parseHeaderMap(headerJson).entrySet()) {
            try {
                c.setRequestProperty(e.getKey(), e.getValue());
            } catch (Throwable ignored) {
                /* 非法头名跳过，不影响其余头 */
            }
        }
    }

    /**
     * 按需转码。浏览器放不了的格式（MKV 容器 / HEVC / DTS 音轨）由 ffmpeg 现转 HLS。
     *
     * <p>GET  {@code /api/transcode?src=...}        查询/启动（幂等）
     * <br>GET  {@code /api/transcode/status?src=...} 只查状态
     * <br>GET  {@code /api/transcode/{id}/index.m3u8} 转码清单
     * <br>GET  {@code /api/transcode/{id}/{seg}}     转码分片
     * <br>DELETE {@code /api/transcode?id=...}       取消
     *
     * <p><b>为什么转 HLS 而不是 MP4</b>：MP4 要等 moov 写完（整片转完）才能播，
     * HLS 是增量的——前几个分片出来就能起播。实测 H.264 转码约 6.7 倍速。
     *
     * <p><b>为什么不改用户的文件</b>：产物写在这里的缓存目录，
     * 源文件只读。
     */
    private static void handleTranscode(HttpExchange ex) throws Exception {
        String method = ex.getRequestMethod();
        Map<String, String> q = query(ex);
        String src = trimToEmpty(q.get("src"));
        /*
         * 源站请求头（JSON）。点播线路大量依赖 UA/Referer，转码由后端自己拉流，
         * 不带这份头就是"浏览器能播、转码 404"（2026-11-23 咕噜4K 实报）。
         */
        String srcHeader = trimToEmpty(q.get("header"));
        String id = trimToEmpty(q.get("id"));
        String delLib = trimToEmpty(q.get("lib"));
        String delPath = trimToEmpty(q.get("path"));
        /*
         * 模式（copy / repair）参与幂等键（2026-11-24）：同一个源可能既有普通
         * 转码产物又有修复产物，status / DELETE / start 必须用同一个模式算 id，
         * 否则轮询会查到别的任务、取消会停错进程。
         */
        boolean preferCopy = "1".equals(q.get("copy"));
        boolean repair = "1".equals(q.get("repair"));
        // 客户端能否解 HEVC（新前端按端侧实测传；旧客户端不传 = true，保持原行为）
        boolean allowHevc = !"0".equals(q.get("hev"));

        if ("DELETE".equalsIgnoreCase(method)) {
            /*
             * 也接受 src / lib+path：前端在"切集/换线/离开页面"时只知道源坐标，
             * 拿不到后端生成的 job id。按同一套幂等键反推 id，才能真的停掉
             * 那个已经没人等的 ffmpeg（否则它会白转到看门狗 10 分钟）。
             */
            String cid = id;
            int delStart = queryStartSec(q);
            if (cid.isEmpty() && !src.isEmpty()) {
                cid = core.Transcode.idFor(src, preferCopy, repair, delStart);
            }
            if (cid.isEmpty() && !delLib.isEmpty() && !delPath.isEmpty()) {
                cid = core.Transcode.idFor("lib|" + delLib + "|" + delPath, preferCopy, repair, delStart);
            }
            boolean ok = !cid.isEmpty() && core.Transcode.cancel(cid);
            sendJson(ex, ok ? 200 : 404, new JSONObject().put("ok", ok).toString());
            return;
        }
        // 能力探测（前端选路用）：ffmpeg 可用性 / 硬编 / tonemap / 最大输出高度
        if ("caps".equals(q.get("action"))) {
            sendJson(ex, 200, core.Transcode.caps().toString());
            return;
        }
        /*
         * 任务清单（2026-11-27）：AI / 设置页回答"为什么一直转不完""谁在占 4K"。
         * 必须排在 src 判空之前 —— 否则会被当成"探测 ffmpeg 是否可用"直接返回。
         */
        if ("list".equals(q.get("action"))) {
            sendJson(ex, 200, core.Transcode.listJson().toString());
            return;
        }
        if (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) {
            sendJson(ex, 405, "{\"code\":-1,\"msg\":\"method not allowed\"}");
            return;
        }
        // 片库来源（lib=xxx&path=yyy）：不走 URL 校验，也不用 HTTP 回环。
        // 本地目录直接把绝对路径给 ffmpeg；SMB 由后端读出来喂临时文件。
        // **必须排在 src 判空之前**：片库请求本来就不带 src，先判空会把它当成
        // "探测 ffmpeg 是否可用"直接返回，转码请求看起来毫无反应。
        String libId = trimToEmpty(q.get("lib"));
        String libPath = trimToEmpty(q.get("path"));
        if (!libId.isEmpty() && !libPath.isEmpty()) {
            routes.LibraryRoutes.handleLibraryTranscode(ex, q, libId, libPath);
            return;
        }
        if (src.isEmpty()) {
            // 不带 src：报 ffmpeg 是否可用 + 当前占用，前端据此决定是否显示"转码播放"
            String ff = core.Transcode.ffmpegPath();
            sendJson(ex, 200, new JSONObject()
                    .put("ok", true)
                    .put("available", !ff.isEmpty())
                    .put("bytes", core.Transcode.totalBytes())
                    .toString());
            return;
        }
        if (!core.UrlSafety.isSafeMediaUrl(src)
                && !Boolean.getBoolean("tv.test.allowLoopbackCache")) {
            sendJson(ex, 403, "{\"code\":-1,\"msg\":\"url not allowed\"}");
            return;
        }
        boolean statusOnly = "status".equalsIgnoreCase(q.getOrDefault("mode", ""))
                || "/api/transcode/status".equals(ex.getRequestURI().getPath());
        // start=N：从源的第 N 秒起转（repair 的中途修复 / 普通转码的拖动 seek 超界）。
        // 它参与幂等键，所以状态查询与取消必须带同一个值，否则会查到另一个任务。
        int startSec = queryStartSec(q);
        if (statusOnly) {
            core.Transcode.Job j = core.Transcode.status(
                    core.Transcode.idFor(src, preferCopy, repair, startSec));
            if (j == null) {
                sendJson(ex, 200, new JSONObject().put("ok", true).put("state", "idle").toString());
                return;
            }
            sendJson(ex, 200, core.Transcode.toJson(j).toString());
            return;
        }
        core.Transcode.Job j = core.Transcode.ensure(src, false, srcHeader, preferCopy, repair,
                startSec, allowHevc);
        sendJson(ex, 200, core.Transcode.toJson(j).toString());
    }

    /** 转码 query 里的 start（秒），非法/缺省为 0，上限 24 小时。 */
    private static int queryStartSec(Map<String, String> q) {
        try {
            int v = Integer.parseInt(trimToEmpty(q.get("start")));
            return Math.max(0, Math.min(v, 24 * 3600));
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * 直播直通：rtmp/rtsp/http-flv 源 → HTTP-FLV。
     *
     * <p><b>为什么不用 HLS</b>：HLS 是「分片 + 定期重拉清单」，天然 2~6 秒延迟，
     * 清单刷新还会带来抖动。HTTP-FLV 是一条长连接，mpegts.js 边收边解，
     * 延迟 1~3 秒 —— 这就是国内直播平台（B 站/斗鱼/虎牙）的标准做法。
     *
     * <p><b>纯转封装</b>（{@code -c copy}）：源是 H.264 + AAC 时 CPU 几乎为零，
     * 也不降画质。容器不支持时（HEVC/AV1 或非 AAC 音频）ffmpeg 会退出，
     * 前端 {@code onPlayerError} 会回落到 {@code /api/transcode} 的 HLS 转码。
     */
    private static void handleLiveFlv(HttpExchange ex) throws IOException {
        Map<String, String> q = query(ex);
        String src = trimToEmpty(q.get("src"));
        String header = trimToEmpty(q.get("header"));
        if (src.isEmpty()) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"src required\"}");
            return;
        }
        if (!core.UrlSafety.isSafeMediaUrl(src)) {
            sendJson(ex, 403, "{\"code\":-1,\"msg\":\"url not allowed\"}");
            return;
        }
        String ff = core.Transcode.ffmpegPath();
        if (ff.isEmpty()) {
            sendJson(ex, 503, "{\"code\":-1,\"msg\":\"ffmpeg unavailable\"}");
            return;
        }
        java.util.List<String> cmd = new java.util.ArrayList<>();
        cmd.add(ff);
        cmd.add("-hide_banner");
        cmd.add("-loglevel"); cmd.add("error");
        cmd.add("-nostdin");
        // 直播不攒输入缓冲：ffmpeg 默认会多读一段用于探测，起播慢 1~2 秒
        cmd.add("-fflags"); cmd.add("nobuffer");
        core.Transcode.addInputOptions(cmd, src, header);
        cmd.add("-i"); cmd.add(src);
        cmd.add("-map"); cmd.add("0:v:0");
        cmd.add("-map"); cmd.add("0:a:0?");
        cmd.add("-c"); cmd.add("copy");
        // 每包立即写出：不加的话 ffmpeg 按 AVIO 缓冲攒几十 KB，延迟再多 1~2 秒
        cmd.add("-flush_packets"); cmd.add("1");
        cmd.add("-f"); cmd.add("flv");
        cmd.add("pipe:1");
        Process proc;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            // 与转码同一条约束：ffmpeg 直连拉流会 SIGSEGV，必须沿用 policy 代理。
            core.Outbound.applyEnv(pb);
            proc = pb.start();
        } catch (IOException e) {
            sendJson(ex, 500, "{\"code\":-1,\"msg\":\"ffmpeg start failed\"}");
            return;
        }
        /*
         * stderr 必须有人读：管道写满后 ffmpeg 会卡死（与 Transcode 同一教训）。
         * 这里只需要排水，内容不进日志 —— 直播每分钟的警告太多，会淹掉后端日志。
         */
        Thread drain = new Thread(() -> {
            try (InputStream err = proc.getErrorStream()) {
                byte[] b = new byte[4096];
                while (err.read(b) != -1) {
                    // 排水
                }
            } catch (Exception ignored) {
            }
        });
        drain.setDaemon(true);
        drain.start();
        ex.getResponseHeaders().set("Content-Type", "video/x-flv");
        // 直播流绝不能缓存：中间层缓存会累积延迟
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        applyCors(ex);
        // 长度 0 = chunked：边转边推，客户端可以立刻开始解码
        ex.sendResponseHeaders(200, 0);
        try (OutputStream os = ex.getResponseBody(); InputStream in = proc.getInputStream()) {
            byte[] buf = new byte[32768];
            int n;
            while ((n = in.read(buf)) != -1) {
                os.write(buf, 0, n);
                os.flush();
            }
        } catch (IOException ignored) {
            // 客户端断开（换线/离开页面）是常态
        } finally {
            proc.destroyForcibly();
        }
    }

    /** 转码产物（清单与分片）。路径只允许单段，防穿越。 */
    private static void handleTranscodeFile(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        String rest = path.substring("/api/transcode/".length());
        int slash = rest.indexOf('/');
        if (slash <= 0) {
            sendJson(ex, 404, "{\"code\":-1,\"msg\":\"not found\"}");
            return;
        }
        String id = URLDecoder.decode(rest.substring(0, slash), "UTF-8");
        String file = URLDecoder.decode(rest.substring(slash + 1), "UTF-8");
        if (id.isEmpty() || file.isEmpty() || id.contains("..") || file.contains("..")
                || id.contains("/") || id.contains("\\")
                || file.contains("/") || file.contains("\\")) {
            sendJson(ex, 404, "{\"code\":-1,\"msg\":\"not found\"}");
            return;
        }
        java.nio.file.Path p = core.Transcode.fileOf(id, file);
        if (p == null || !java.nio.file.Files.isRegularFile(p)) {
            sendJson(ex, 404, "{\"code\":-1,\"msg\":\"not ready\"}");
            return;
        }
        /*
         * 记一次"正在播"（S4，2026-11-17）：转码产物的生命周期清理靠这个判断
         * ——读分片不更新文件 mtime，没有这个刷新，正在看的那集会被当空闲删掉。
         */
        core.Transcode.touch(id);
        byte[] data = java.nio.file.Files.readAllBytes(p);
        Headers out = ex.getResponseHeaders();
        applyCors(ex);
        out.set("Content-Type", file.endsWith(".m3u8")
                ? "application/vnd.apple.mpegurl" : "video/mp2t");
        out.set("Accept-Ranges", "bytes");
        // 清单不能长缓存：转码过程中它一直在追加分片
        out.set("Cache-Control", file.endsWith(".m3u8")
                ? "no-cache" : "public, max-age=31536000, immutable");
        ex.sendResponseHeaders(200, data.length);
        ex.getResponseBody().write(data);
        ex.close();
    }


    /** 启动时的基线站点表。导入前用它复位，避免反复导入只增不减、越滚越脏。 */
    private static volatile Map<String, String> sitesBaseline;
    private static volatile Map<String, String> extBaseline;


    /**
     * 内置的公共直播源（开盒即用）。
     *
     * <p>为什么要有：直播是"配置里没有就完全没有"的功能 —— 我们的 jar 里
     * 72 个类零个实现 {@code liveContent}，所以直播**只能**靠 IPTV 播放列表。
     * 不内置的话，新装的客户端打开直播页是一片黑，用户根本不知道
     * "去设置页填个 m3u 地址"这件事。
     *
     * <p><b>它是什么</b>：Guovin/iptv-api 每天自动更新的公开 m3u（837 个频道，
     * 实测 CCTV-1/5、卫视、地方台抽样 5/5 可播）。它只是**索引别人的流**，
     * 不托管内容。
     *
     * <p><b>为什么默认开着</b>：没有它，直播功能等于不存在。
     * 用户可以在设置页「直播源」里删掉它 —— 删掉之后不会自动加回来
     * （只有 lives 表为空、且是首次启动时才会补默认值）。
     *
     * <p><b>风险</b>：①第三方转播流，版权状况不明 ②这些是别人的服务器，
     * 挂了就是挂了 ③走 CDN/GitHub Pages，国内网络可能不稳。
     * 这三条都写进设置页的说明文字里。
     */
    private static final String[][] BUILTIN_LIVES = {
            /*
             * vbskycn 社区源（2026-12-03 加，飞牛论坛用户推荐）：
             * 实测 335 频道，抽样 48 个唯一频道 43% 可播——比 Guovin 那份
             * （实测 25 天没更新、死链率高）新鲜得多。走 gh-proxy 是因为
             * 原始 raw.githubusercontent.com 国内拉不到；这条 URL 解析 0.7s。
             * 分类是「央视/卫视/地方/纪录/电影…」中文体系，放第一位：
             * liveMerge 的分类归属由源顺序决定，看电视先看到央视。
             */
            { "直播源（每日更新·社区维护）", "https://gh-proxy.com/raw.githubusercontent.com/vbskycn/iptv/refs/heads/master/tv/iptv4.m3u" },
            { "公共直播源（每日更新）", "https://guovin.github.io/iptv-api/result.m3u" },
            /*
             * 用 **语言包** 而不是国家包（`countries/cn.m3u`）。
             *
             * 实测（2026-11-10）：zho 有 222 个唯一台，cn 只有 152，而 cn 的
             * 145/152 被 zho 覆盖 —— zho 独有 78 个（港澳台 + CCTV-4 各洲版 +
             * CGTN + 天映电影等海外中文台）。一条语言包顶替原来要加 cn+hk+tw
             * 三条国家包，分类结构也更简单。
             *
             * 解析耗时 0.7s（cn 是 0.15s），可接受。
             */
            { "iptv-org 中文台", "https://iptv-org.github.io/iptv/languages/zho.m3u" },
    };

    /** 某条 url 是不是内置源之一 */
    private static boolean isBuiltinLiveUrl(String url) {
        if (url == null) return false;
        for (String[] b : BUILTIN_LIVES) if (b[1].equals(url.trim())) return true;
        return false;
    }

    /**
     * 用户删过的内置源 URL 集合。
     *
     * <p>`builtinLiveOff` 的两种历史形态都要认：
     * <ul>
     *   <li>**布尔 true**（老数据）：当时只有一条内置源，true 就是"全关"→ 展开成全部 URL</li>
     *   <li>**URL 数组**（现在）：内置源有多条，用户可能只删其中一条，必须逐条记录</li>
     * </ul>
     */
    private static java.util.Set<String> disabledBuiltin() {
        java.util.Set<String> out = new java.util.HashSet<>();
        try {
            Object off = core.ConfigFetch.configTables().opt("builtinLiveOff");
            if (off instanceof Boolean) {
                if ((Boolean) off) for (String[] b : BUILTIN_LIVES) out.add(b[1]);
            } else if (off instanceof JSONArray) {
                JSONArray arr = (JSONArray) off;
                for (int i = 0; i < arr.length(); i++) out.add(arr.optString(i, "").trim());
            }
        } catch (Throwable ignore) {
            /* 配置读不出来就当没禁用过 */
        }
        return out;
    }

    /** 还没被删的内置源 URL（前端据此给设置页条目打「内置」标签） */
    private static JSONArray builtinLiveUrls() {
        JSONArray out = new JSONArray();
        java.util.Set<String> off = disabledBuiltin();
        for (String[] b : BUILTIN_LIVES) if (!off.contains(b[1])) out.put(b[1]);
        return out;
    }

    /**
     * 取直播源列表：内置的（未删的）排前面，用户自己的接在后面。
     *
     * <p>★ 内置源与用户自己的源**并存**，不是二选一：
     *   内置源是"开盒即用"的默认项，用户加了自己的源之后它仍然在列表里
     *   （可以逐条删）。二选一的话，用户加了源就等于悄悄丢掉默认源，反而更意外。
     *
     * <p>去重：表里已经有同一个 url 时不再补（保留用户在表里给的名字）。
     *
     * <p>顺序有意义：`liveMerge` 合并时**分类归属由源顺序决定**（先出现的
     *   分类在前），内置的两条一个中文分类体系、一个英文，把 Guovin 放前面
     *   更符合看电视的习惯。
     */
    private static JSONArray livesWithBuiltin() {
        try {
            JSONArray local = core.ConfigFetch.tableOrEmpty(core.ConfigFetch.configTables(), "lives");
            JSONArray out = new JSONArray();
            java.util.Set<String> present = new java.util.HashSet<>();
            for (int i = 0; i < local.length(); i++) {
                JSONObject l = local.optJSONObject(i);
                if (l == null) continue;
                /*
                 * 空 URL 条目不能出现在列表里（2026-12-04 用户报障：设置页有
                 * 一条空白直播源、而且删不掉 —— DELETE 按 url 匹配，空 url 直接
                 * 400）。这类条目可能来自配置作者写崩的 lives 表，按"坏数据跳过"
                 * 处理；下一次写 lives 时会被 saveLives 一并清掉。
                 */
                String u = l.optString("url", "").trim();
                if (u.isEmpty()) continue;
                out.put(l);
                present.add(u);
            }
            java.util.Set<String> off = disabledBuiltin();
            for (String[] b : BUILTIN_LIVES) {
                if (off.contains(b[1]) || present.contains(b[1])) continue;
                out.put(new JSONObject().put("name", b[0]).put("url", b[1]));
            }
            return out;
        } catch (Throwable t) {
            return new JSONArray();
        }
    }


    /**
     * 本机的私有 IPv4 网段（/24 或更窄），给前端「扫描局域网」当候选网段。
     *
     * <p>过滤规则都是有踩坑依据的：
     * <ul>
     *   <li>回环 / 链路本地 / CGNAT（100.64/10）不报 —— 扫了没有意义；</li>
     *   <li>前缀 &lt;24 的跳过：容器网桥（172.17/16、172.18/16）和 VPN
     *       都是大网段，扫 65534 个地址只会拖慢；家庭网通常是 /24；</li>
     *   <li>虚拟网卡跳（名字前缀 lo/br-/veth/tun/tap/utun/virbr，或 Linux 网桥），
     *       这些网段上不会有别的猫窝后端。</li>
     * </ul>
     *
     * <p>只读，不需要任何权限；Android 上枚举网卡同样可用。
     */
    private static JSONObject lanSubnetsJson() throws Exception {
        java.util.List<String[]> found = localNicPairs();
        JSONArray addrs = new JSONArray();
        JSONArray subnets = new JSONArray();
        for (String[] e : found) {
            addrs.put(e[0]);
            subnets.put(e[1]);
        }
        return new JSONObject().put("ok", true).put("addrs", addrs).put("subnets", subnets);
    }

    /**
     * 本机的私有 /24 网段（已排序）。
     *
     * <p>先收集 (ip, subnet) 对再排序：虚拟机网卡（VMnet / VirtualBox host-only）
     * 通常把宿主机放在 .1，真实网卡是 DHCP 拿到的 .2~.254。
     * 前端最多只扫前两个网段，把 .1 的网段排后面，真实网段才不会被
     * VM 网段挤出候选（实测本机：192.168.192.1 / 192.168.2.1 是 VMnet，
     * 192.168.1.2 才是真网卡）。
     */
    private static java.util.List<String[]> localNicPairs() {
        java.util.List<String[]> found = new java.util.ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        try {
            java.util.Enumeration<java.net.NetworkInterface> en =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (en != null && en.hasMoreElements()) {
                java.net.NetworkInterface ni = en.nextElement();
                try {
                    if (!ni.isUp() || ni.isLoopback()) continue;
                    /*
                     * ★ Windows 上 getName() 是 eth0/eth3 这种序号，虚拟网卡只体现在
                     *   getDisplayName()（"VMware Virtual Ethernet Adapter for VMnet1"）。
                     *   只看 name 会漏掉 VMnet/VirtualBox/Hyper-V 的 /24，前端就会把
                     *   VMnet 当成候选网段整段扫一遍 —— 2026-12-07 实测扫描慢一倍
                     *   （192.168.192.x 是 VMnet1，全程无命中）。
                     */
                    String rawName = ni.getName() == null ? "" : ni.getName();
                    String n = rawName.toLowerCase(java.util.Locale.ROOT);
                    String d = (ni.getDisplayName() == null ? "" : ni.getDisplayName())
                            .toLowerCase(java.util.Locale.ROOT);
                    if (n.startsWith("lo") || n.startsWith("br-")
                            || n.startsWith("veth") || n.startsWith("tun") || n.startsWith("tap")
                            || n.startsWith("utun") || n.startsWith("virbr") || n.startsWith("vboxnet")
                            || isBridgeNic(rawName) || virtualNicName(d)) {
                        continue;
                    }
                    for (java.net.InterfaceAddress ia : ni.getInterfaceAddresses()) {
                        java.net.InetAddress a = ia.getAddress();
                        if (!(a instanceof java.net.Inet4Address)) continue;
                        if (a.isLoopbackAddress() || a.isLinkLocalAddress()) continue;
                        if (ia.getNetworkPrefixLength() < 24) continue;
                        String ip = a.getHostAddress();
                        String[] p = ip == null ? null : ip.split("\\.");
                        if (p == null || p.length != 4) continue;
                        String sub = p[0] + "." + p[1] + "." + p[2];
                        if (!privateSubnet(sub)) continue;
                        if (seen.add(sub)) found.add(new String[]{ip, sub});
                    }
                } catch (Throwable ignored) {
                    /* 单块网卡读失败不影响其它网卡 */
                }
            }
        } catch (Throwable ignored) {
            /* 枚举不可用（受限运行时）：returns 空表，前端退回兜底网段 */
        }
        found.sort((x, y) -> Integer.compare(rankSubnet(x[0]), rankSubnet(y[0])));
        return found;
    }

    /** 扫描优先级：宿主 .1（多半是虚拟网卡）排后，其余按原顺序。 */
    private static int rankSubnet(String ip) {
        return ip != null && ip.endsWith(".1") ? 1 : 0;
    }

    /** 服务端代扫的端口：常规入口。30011 只在常规端口零命中时补扫。 */
    private static final int[] SCAN_PORTS = {30010, 9979};

    /**
     * 服务端代扫结果：socket 连通 + /api/health 复核。
     *
     * <p>只扫前两个网段（与前端口径一致）；命中后逐个拉 health（2s 超时）。
     * 有服务但 health 没应答的条目照样返回，让前端能标注。
     */
    private static JSONObject netScanJson() throws Exception {
        java.util.List<String[]> pairs = localNicPairs();
        JSONArray subnets = new JSONArray();
        java.util.List<String> targets = new java.util.ArrayList<>();
        int cap = Math.min(pairs.size(), 2);
        for (int i = 0; i < cap; i++) {
            String sub = pairs.get(i)[1];
            subnets.put(sub);
            for (int ip = 1; ip <= 254; ip++) {
                String host = sub + "." + ip;
                if (host.equals(pairs.get(i)[0])) continue;
                for (int port : SCAN_PORTS) targets.add("http://" + host + ":" + port);
            }
        }
        java.util.Set<String> alive =
                java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());
        java.util.concurrent.Semaphore gate = new java.util.concurrent.Semaphore(64);
        try {
            java.util.List<java.util.concurrent.Future<?>> fs = new java.util.ArrayList<>();
            for (String t : targets) fs.add(burstRun(gate, () -> tryConnect(t, alive)));
            for (java.util.concurrent.Future<?> f : fs) f.get();
            // 常规端口零命中：补扫 30011（旧版 TV_BIND=0.0.0.0 部署的默认端口）
            if (alive.isEmpty() && cap > 0) {
                String sub = pairs.get(0)[1];
                for (int ip = 1; ip <= 254; ip++) {
                    String host = sub + "." + ip;
                    if (host.equals(pairs.get(0)[0])) continue;
                    String t = "http://" + host + ":30011";
                    fs.add(burstRun(gate, () -> tryConnect(t, alive)));
                }
                for (java.util.concurrent.Future<?> f : fs) f.get();
            }
        } finally {
            // 共享 BURST_POOL，不需要 shutdownNow
        }
        JSONArray out = new JSONArray();
        for (String t : alive) {
            JSONObject o = new JSONObject().put("url", t);
            try {
                java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                        new java.net.URL(t + "/api/health").openConnection();
                c.setConnectTimeout(2000);
                c.setReadTimeout(2000);
                try (java.io.InputStream in = c.getInputStream()) {
                    JSONObject j = new JSONObject(new String(
                            in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
                    if (j.optBoolean("ok")) {
                        o.put("version", j.optString("version", ""))
                                .put("sites", j.optInt("sites", 0));
                    }
                }
            } catch (Throwable ignored) {
                /* health 没应答也列出 */
            }
            out.put(o);
        }
        return new JSONObject().put("ok", true).put("hits", out)
                .put("subnets", subnets).put("probed", targets.size());
    }

    private static void tryConnect(String target, java.util.Set<String> alive) {
        String host = target.replace("http://", "");
        int colon = host.indexOf(':');
        try (java.net.Socket s = new java.net.Socket()) {
            s.connect(new java.net.InetSocketAddress(
                    host.substring(0, colon), Integer.parseInt(host.substring(colon + 1))), 600);
            alive.add(target);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 按显示名识别虚拟网卡（Windows 上 getName 不体现）。
     *
     * <p>这些网段（VMnet / VirtualBox host-only / Hyper-V / Tailscale / VPN）
     * 上不会有猫窝后端，扫整段只是白等一轮。
     */
    private static boolean virtualNicName(String d) {
        if (d.isEmpty()) return false;
        return d.contains("vmware") || d.contains("vmnet")
                || d.contains("virtualbox") || d.contains("host-only")
                || d.contains("hyper-v") || d.contains("vethernet")
                || d.contains("tailscale") || d.contains("zerotier")
                || d.contains("openvpn") || d.contains("tap-windows")
                || d.contains("wireguard") || d.contains("loopback");
    }

    /**
     * Linux 上是不是网桥（含容器网桥）。
     *
     * <p>为什么按 sysfs 而不是名字前缀：网桥名没有统一约定（172.17 那类容器网桥
     * 就只叫自己的 bridge 名），逐个前缀枚举必然漏；{@code /sys/class/net/<name>/bridge}
     * 是内核给的判据，非 Linux 上该路径不存在 → false。
     *
     * <p>代价：Linux 上把网桥当真实上联的机器（br0 / 手工 bond-bridge 宿主）会被
     * 整类跳过，{@code /api/net/lan} 可能为空；这类机器不是本产品的目标形态
     * （桌面单机直连），换回名字前缀枚举又会漏掉容器网桥，故取 sysfs 判据。
     */
    private static boolean isBridgeNic(String name) {
        if (name == null || name.isEmpty()) return false;
        return new File("/sys/class/net/" + name + "/bridge").isDirectory();
    }

    /** RFC1918 私有网段（只要前三段，调用方已确认是 /24 或更窄）。 */
    private static boolean privateSubnet(String sub) {
        if (sub.startsWith("192.168.") || sub.startsWith("10.")) return true;
        if (!sub.startsWith("172.")) return false;
        try {
            int second = Integer.parseInt(sub.split("\\.")[1]);
            return second >= 16 && second <= 31;
        } catch (Throwable t) {
            return false;
        }
    }



    /**
     * 用磁盘上的 config.sites.json 重建 SITES/EXT。
     *
     * <p>两个 Map 都是 static final，不能换成新实例（持有引用的地方很多），
     * 只能 clear + put。而搜索线程会并发遍历 SITES.keySet()，
     * 遍历途中被 clear 会抛 ConcurrentModificationException —— 所以整段
     * 重建与遍历都在 SITES 自身上同步（见 searchAll 的 targets 拷贝）。
     */
    private static void rebuildSites() {
        /*
         * 站点表重建 → 类名缓存作废。
         *
         * JVM 侧 core.Jars.reload() 也会 +1，但 Android（TV）根本不走那条路
         * （DexClassLoader 在 LocalSpiderHost 里），只靠这里兜住；多 +1 一次
         * 只是让缓存空跑一轮，没有副作用。
         */
        core.Jars.invalidateClassCache();
        Map<String, String> base = sitesBaseline;
        Map<String, String> baseExt = extBaseline;
        synchronized (SITES) {
            if (base != null) {
                SITES.clear();
                SITES.putAll(base);
            }
            if (baseExt != null) {
                EXT.clear();
                EXT.putAll(baseExt);
            }
            CACHE.clear();
            loadMultiInstances();
            /*
             * 导入换了 jar 地址要立刻重新挂载：否则用户看到的是
             * "导入成功、站还在，但跑的还是旧实现（或直接 ClassNotFound）"。
             */
            core.Jars.reload();
            core.Jars.pinProxyPort(port);
        }
        // jar 装载结果 + 实现情况都定了，才能算出"哪些站未生效、为什么"
        computeUnsupportedReasons();
    }

    /**
     * 这个站点名当前**真的有实现**吗？
     *
     * <p>公开壳删掉了 spider.jar / config.sites.json，但源码里仍保留了一份
     * 44 条的默认站点名（历史内置源的显示名）。如果直接把它们下发，空壳会
     * 显示 44 个点进去全失败的“幽灵站”。所以对外输出前统一按这里过滤：
     * <ul>
     *   <li>原生源（目前只有豆瓣）—— 不依赖 jar，编译进后端</li>
     *   <li>classpath / 导入 jar 里能加载到 {@code com.github.catvod.spider.<key>}</li>
     *   <li>配置导入的非 csp_ 站（drpy / 苹果CMS / http 直连）—— API 表里有地址</li>
     * </ul>
     *
     * <p>完整包有 spider.jar 时，44 条都会通过；公开空壳只剩豆瓣。这样
     * “空壳没有源”是接口层面的事实，而不是只靠文档约定。
     */
    private static boolean siteImplemented(String key) {
        if (key == null || key.isEmpty()) return false;
        if (sources.NativeSources.get(key) != null) return true;
        /*
         * 延迟转换窗口内（jar 还在后台转）不能把配置里声明的站点判成"没实现"。
         *
         * 否则导入成功后站点列表反而少一半（实测就是这样：类没加载 → 41 个
         * spar_x 全被过滤），用户以为导入失败。真正调用时类不存在会由
         * /api/<site>/... 的报错兜底，比"从列表里消失"好查得多。
         */
        if (routes.ConfigRoutes.importJarPending() && CONFIG_SITE_KEYS.contains(key)) return true;
        if (spiderClassPresent(key)) return true;
        String api = API.get(key);
        return api != null && !api.isEmpty() && !api.startsWith("csp_");
    }

    /**
     * 这个站点在锁定期间要不要从所有出口里抹掉。
     *
     * <p>多实例 key（{@code Bili#2}）跟随基名：用户把 {@code Bili} 设成隐私源，
     * 它的所有实例都该一起隐藏；反过来只标了某个实例时，基名站仍在。
     */
    private static boolean siteHidden(String key) {
        return core.Privacy.hidden(key);
    }

    /** 原地剔除锁定中的隐私源（搜索 / 直播 / 探活的 targets 共用）。 */
    private static void removeHiddenSites(List<String> targets) {
        if (targets == null || targets.isEmpty()) return;
        for (int i = targets.size() - 1; i >= 0; i--) {
            if (siteHidden(targets.get(i))) targets.remove(i);
        }
    }

    /**
     * 对外可见吗 = 有实现 **且** 被配置承认。
     *
     * <p>★ 配置文件里已经有站点时，源码里那份 44 条静态基线（历史内置源名）
     * 里**没进配置**的条目不再下发。理由：`rebuildSites()` 每次都先把基线
     * 灌回 SITES 再叠配置，于是「替换式导入」重启后又会冒出荐片这类跑不起来
     * 的基线站 —— 用户删不掉、列表里永远有 500（2026-11-11 实测）。
     *
     * <p>原生源（豆瓣 / 预告 / 配置中心）不依赖配置，永远可见。
     */
    private static boolean siteVisible(String key) {
        // 原生源（豆瓣 / 预告 / 配置中心）不依赖 jar，先答，省一次类查找
        if (sources.NativeSources.get(sources.NativeSources.baseKey(key)) != null) return true;
        /*
         * 基线幽灵（静态 44 名里没进配置的）一律不可见 —— 这个结论与 jar 里
         * 有没有这个类**无关**，所以先判，省掉一次（iOS 上很贵的）jar 扫描。
         * 原顺序是"先 siteImplemented 再判基线"，导入 41 站后这里会白扫 44 次。
         */
        if (!CONFIG_SITE_KEYS.isEmpty() && !CONFIG_SITE_KEYS.contains(key)) {
            Map<String, String> base = sitesBaseline;
            if (base != null && base.containsKey(key)) return false;
        }
        return siteImplemented(key);
    }

    /** 对外可见站点键的快照（过滤掉没有实现的默认名与基线幽灵）。 */
    private static List<String> implementedSiteKeys() {
        List<String> out = new ArrayList<>();
        synchronized (SITES) {
            for (String key : SITES.keySet()) {
                if (!siteVisible(key)) continue;
                // 锁定的隐私源不计入对外可见站点数（health / 探活都走这里）。
                if (siteHidden(key)) continue;
                out.add(key);
            }
        }
        return out;
    }

    /**
     * 所有已实现站点键（**含锁定中的隐私源**）。
     *
     * <p>只给运维视角的源探测用。对外站点表 / health / 聚合搜索继续走
     * {@link #implementedSiteKeys()} 隐藏隐私源；探测是“这套源到底能不能用”的
     * 全量体检，用户明确要求默认覆盖隐私源。
     */
    private static List<String> allImplementedSiteKeys() {
        List<String> out = new ArrayList<>();
        synchronized (SITES) {
            for (String key : SITES.keySet()) {
                if (!siteVisible(key)) continue;
                out.add(key);
            }
        }
        return out;
    }

    /** 对外可见站点数（health / 导入统计用；不含锁定中的隐私源）。 */
    private static int implementedSiteCount() {
        return implementedSiteKeys().size();
    }

    /** 含锁定隐私源的总数：只用于判断“站点表是不是空的”（health.ok）。 */
    private static int implementedSiteCountAll() {
        int n = 0;
        synchronized (SITES) {
            for (String key : SITES.keySet()) {
                if (siteVisible(key)) n++;
            }
        }
        return n;
    }

    /** 对外可见站点的 ext 数（health 用）。 */
    private static int implementedExtCount() {
        int n = 0;
        synchronized (EXT) {
            for (String key : EXT.keySet()) {
                if (siteVisible(key)) n++;
            }
        }
        return n;
    }

    /** 启动基线里真正有实现的条数（导入预览的 builtinSites 用）。 */
    private static int implementedBaselineCount() {
        Map<String, String> base = sitesBaseline;
        if (base == null) return 0;
        int n = 0;
        for (String key : base.keySet()) {
            if (siteImplemented(key)) n++;
        }
        return n;
    }

    /** 配置文件里的站点条数（含本构建加载不了的）。 */
    private static int configuredSiteCount() {
        try {
            JSONArray arr = core.ConfigFetch.configTables().optJSONArray("sites");
            if (arr == null) return 0;
            int n = 0;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject s = arr.optJSONObject(i);
                if (s == null) continue;
                String key = s.optString("key", "").trim();
                String api = s.optString("api", "").trim();
                if (key.isEmpty()) key = api;
                if (siteHidden(key) || siteHidden(probeKeyOf(api, key))) continue;
                n++;
            }
            return n;
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 站点总数的原子快照（导入会在另一线程 clear+put）。 */
    private static int siteCount() {
        return implementedSiteCount();
    }

    /** 启动后立刻存一份基线；必须在 loadMultiInstances() 之前调用。 */
    private static void snapshotBaseline() {
        sitesBaseline = new LinkedHashMap<>(SITES);
        extBaseline = new HashMap<>(EXT);
    }

    // ---------------------------------------------------------------- helpers

    private static String trimToEmpty(String s) {
        return s == null ? "" : s.trim();
    }

    /** 这个 host 是不是本机回环（本机服务的失败不该进 5 分钟冷却）。 */
    private static boolean isLoopbackHost(String host) {
        if (host == null) return false;
        String h = host.toLowerCase(java.util.Locale.ROOT);
        int i = h.indexOf("://");
        if (i >= 0) h = h.substring(i + 3);
        return h.startsWith("127.0.0.1") || h.startsWith("localhost") || h.startsWith("[::1]");
    }

    /** 动态 `/正则/` 的编译缓存：广告规则会在 m3u8 的每条 URL 上逐条匹配，不能每次重编译。 */
    private static final java.util.Map<String, java.util.regex.Pattern> REGEX_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** 这些表只是缓存，超过上限直接清空（和 RATE_BUCKETS 同款保底，防长期运行无限涨）。 */
    private static void capCache(java.util.Map<?, ?> m, int max) {
        if (m.size() > max) m.clear();
    }

    private static java.util.regex.Pattern regexOf(String pattern) {
        return regexOf(pattern, 0);
    }

    private static java.util.regex.Pattern regexOf(String pattern, int flags) {
        String key = flags + "\u0000" + pattern;
        java.util.regex.Pattern p = REGEX_CACHE.get(key);
        if (p == null) {
            p = java.util.regex.Pattern.compile(pattern, flags);
            if (REGEX_CACHE.size() > 4096) REGEX_CACHE.clear();
            REGEX_CACHE.put(key, p);
        }
        return p;
    }

    /**
     * 共享的短任务线程池：替代每请求 newFixedThreadPool(N) + shutdownNow()。
     * 并发额度由调用方传进来的 Semaphore 控制（同原线程数，不能改）。
     */
    private static final java.util.concurrent.ExecutorService BURST_POOL =
            new java.util.concurrent.ThreadPoolExecutor(0, Integer.MAX_VALUE, 30L,
                    java.util.concurrent.TimeUnit.SECONDS,
                    new java.util.concurrent.SynchronousQueue<>(),
                    r -> {
                        Thread t = new Thread(r, "tv-burst");
                        t.setDaemon(true);
                        return t;
                    });

    private static java.util.concurrent.Future<?> burstRun(
            java.util.concurrent.Semaphore gate, Runnable task) {
        return burstSubmit(gate, () -> {
            task.run();
            return null;
        });
    }

    private static <T> java.util.concurrent.Future<T> burstSubmit(
            java.util.concurrent.Semaphore gate, java.util.concurrent.Callable<T> task) {
        try {
            gate.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new java.util.concurrent.CancellationException("burstSubmit interrupted");
        }
        try {
            return BURST_POOL.submit(() -> {
                try {
                    return task.call();
                } finally {
                    gate.release();
                }
            });
        } catch (RuntimeException e) {
            gate.release();
            throw e;
        }
    }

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

    /**
     * 单个源的健康归因，判据见 {@link core.SourceDiag}。
     *
     * <p>还要看出站画像（{@link core.EgressStats}）：CMS/Guard 站点的网络失败大多
     * 在站点层被吞成"空列表"，{@code lastError} 只剩 empty。真正的原因（DNS 污染、
     * 端口拒绝、证书）只留在出站记录里 —— 不合并就会把"域名死了"误判成"源没内容"。
     */
    /**
     * 最近一次主动探活的归因（site -> diagnosis）。
     *
     * <p>为什么单独存：{@code probeOne} 拿到的错误（"timeout" / 解开 cause）比
     * {@code call()} 里记进 health 的 lastError 更准（后者常是原始载荷），
     * 而探活结果又不该再记一次成功率（会让 fail 翻倍）。
     * 任何一次真实调用成功后清掉，避免过期结论盖住恢复的源。
     */
    private static final Map<String, String> PROBE_DIAG = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 探活结论与调用层归因的合成。
     *
     * <p>优先级：探活说"源站不可达"最可信（它真的连了一次）；否则以
     * {@code lastError} 为准 —— 因为探活只看"有没有载荷"，会把
     * {@code JSONException} / {@code 需要配置} 这类精确原因冲成 empty/timeout。
     */
    private static String pickDiag(String site, routes.HealthRoutes.SiteHealth h) {
        String base = diagOf(h, API.get(site));
        String probe = PROBE_DIAG.get(site);
        if (probe == null) return base;
        if (core.SourceDiag.SOURCE_DOWN.equals(probe)) return probe;
        if (core.SourceDiag.UNKNOWN.equals(base)) return probe;
        if (core.SourceDiag.EMPTY.equals(base) && core.SourceDiag.TIMEOUT.equals(probe)) return probe;
        return base;
    }

    private static String diagOf(routes.HealthRoutes.SiteHealth h) {
        return diagOf(h, null);
    }

    private static String diagOf(routes.HealthRoutes.SiteHealth h, String api) {
        if (h == null) return core.SourceDiag.UNKNOWN;
        String err = h.lastError == null ? "" : h.lastError;
        String diag;
        if (!err.isEmpty() && h.lastFailAt >= h.lastOkAt) diag = core.SourceDiag.of(err);
        else if (h.lastOkAt > 0) diag = core.SourceDiag.OK;
        else diag = core.SourceDiag.of(err);
        if (diag.equals(core.SourceDiag.OK) || diag.equals(core.SourceDiag.NEED_CONFIG)
                || diag.equals(core.SourceDiag.CLIENT_PARSE)
                || diag.equals(core.SourceDiag.UNSUPPORTED)) {
            return diag;
        }
        String[] hp = core.EgressStats.hostPort(api);
        if (hp != null) {
            String kind = core.EgressStats.lastKind(hp[0], Integer.parseInt(hp[1]));
            if (kind != null) {
                switch (kind) {
                    case "dns":
                    case "refused":
                    case "tls":
                    case "unreachable":
                    case "http":
                        return core.SourceDiag.SOURCE_DOWN;
                    default:
                        break;
                }
            }
        }
        return diag;
    }

    /**
     * 隐私源端点（路由必须在 /api/sites 与站点分派之前，见调用处注释）。
     *
     * <pre>
     *   GET  /api/privacy/status       已配置？锁着？几个源？（锁着时不发 key）
     *   POST /api/privacy/setup        {"password":"..."}         首次设置密码
     *   POST /api/privacy/unlock       {"password":"..."}         解锁（ttlMs 后自动锁）
     *   POST /api/privacy/lock         立即锁定
    *   POST /api/privacy/password     {"old":"...","new":"..."}  修改密码
    *   POST /api/privacy/site         {"key":"X","private":true} 标记 / 取消隐私源
     *   POST /api/privacy/visible     {"sites":["A","B#2"]} 只回其中当前可见的 key
    * </pre>
    *
    * <p>密码校验失败回 401、连续输错回 429；两者都带 {@code msg} 给前端直接上屏。
    * 成功响应统一带最新的 {@code status}，前端不用再补一次 GET。
     */
    private static void handlePrivacy(HttpExchange ex) throws Exception {
        String path = ex.getRequestURI().getPath();
        String method = ex.getRequestMethod();
        if ("/api/privacy/status".equals(path)) {
            if (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) {
                sendJson(ex, 405, "{\"code\":-1,\"msg\":\"use GET\"}");
                return;
            }
            sendJson(ex, 200, core.Privacy.statusJson().toString());
            return;
        }
        if (!"POST".equalsIgnoreCase(method)) {
            sendJson(ex, 405, "{\"code\":-1,\"msg\":\"use POST\"}");
            return;
        }
        JSONObject in;
        try {
            String body = read(ex.getRequestBody());
            in = body == null || body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
        } catch (Exception e) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"bad json body\"}");
            return;
        }
        JSONObject r;
        if ("/api/privacy/setup".equals(path)) {
            r = core.Privacy.setup(in.optString("password", ""));
        } else if ("/api/privacy/unlock".equals(path)) {
            r = core.Privacy.unlock(in.optString("password", ""));
        } else if ("/api/privacy/lock".equals(path)) {
            r = core.Privacy.lock();
            /*
             * 锁定后立刻丢掉聚合结果缓存：解锁期间搜到的隐私源结果不能在
             * 锁定后还从缓存/快照里漏出来（缓存 TTL 是 2 小时）。
             */
            core.SearchCache.clear();
        } else if ("/api/privacy/password".equals(path)) {
            r = core.Privacy.changePassword(in.optString("old", ""), in.optString("new", ""));
        } else if ("/api/privacy/site".equals(path)) {
            r = core.Privacy.setSite(in.optString("key", ""), in.optBoolean("private", true));
        } else if ("/api/privacy/visible".equals(path)) {
            /*
             * 本地历史（localStorage）不在后端出口管辖范围内：锁定时 status 故意
             * 不发隐私源 key，前端没法知道该藏哪几条。这里只替调用方筛一遍它自己
             * 送来的 key，回“还能显示的那些”，不暴露调用方没提供的任何站点信息。
             */
            JSONArray given = in.optJSONArray("sites");
            JSONArray out = new JSONArray();
            if (given != null) {
                for (int i = 0; i < given.length() && out.length() < 2000; i++) {
                    String k = given.optString(i, "").trim();
                    if (k.isEmpty() || siteHidden(k)) continue;
                    out.put(k);
                }
            }
            sendJson(ex, 200, new JSONObject().put("ok", true).put("sites", out).toString());
            return;
        } else {
            sendJson(ex, 404, "{\"code\":-1,\"msg\":\"unknown privacy endpoint\"}");
            return;
        }
        int code = r.optBoolean("ok") ? 200 : r.optInt("httpStatus", 400);
        r.remove("httpStatus");
        sendJson(ex, code, r.toString());
    }

    private static String sitesJson(boolean includePending) throws Exception {
        JSONArray arr = new JSONArray();
        JSONObject packs = core.ConfigFetch.configTables().optJSONObject("_packs");
        /*
         * rebuildSites() 在 SITES 锁内同时重建 SITES / EXT；两张表必须在同一个
         * 临界区拍快照，否则并发导入时这里会撞 CME 或读到半更新的站点表。
         */
        final Map<String, String> siteNames;
        final Map<String, String> siteExt;
        synchronized (SITES) {
            siteNames = new LinkedHashMap<>(SITES);
            siteExt = new HashMap<>(EXT);
        }
        for (Map.Entry<String, String> e : siteNames.entrySet()) {
            // 空壳里默认表有 44 个名字，但没有 jar 的站不能当“可用源”下发；
            // 有配置时，基线里没进配置的默认站也不再下发（见 siteVisible）
            if (!siteVisible(e.getKey())) continue;
            // 隐私源锁定期间从站点表里彻底消失（见 core.Privacy）。
            if (siteHidden(e.getKey())) continue;
            JSONObject o = new JSONObject().put("key", e.getKey()).put("name", e.getValue())
                    .put("api", API.getOrDefault(e.getKey(), "csp_" + e.getKey()));
            // 解锁后仍标出来，设置页据此画「隐私」徽标并提供取消入口。
            if (core.Privacy.isPrivate(e.getKey())) o.put("privacy", true);
            String pk = SITE_PACK.get(e.getKey());
            if (pk != null && !pk.isEmpty()) {
                JSONObject p = packs == null ? null : packs.optJSONObject(pk);
                o.put("pack", pk);
                o.put("packName", p == null ? pk : p.optString("name", pk));
                o.put("packOrder", p == null ? 999 : p.optInt("order", 999));
            }
            String ext = siteExt.get(e.getKey());
            if (ext != null) o.put("ext", ext);
            routes.HealthRoutes.SiteHealth h = routes.HealthRoutes.peek(e.getKey());
            if (h != null && (h.ok > 0 || h.fail > 0 || h.disabled || h.unsupported)) {
                /*
                 * ★ lastCostMs / lastCount / unsupported 必须一起下发。
                 *
                 * 踩过：前端按 `lastCostMs <= 1s` 把站点切成"快批/慢批"来做
                 * 逐步显示，但这三个字段没在 /api/sites 里 —— 前端读到的全是
                 * undefined，于是 270 个源全被判成快批，分批等于没做
                 * （实测：搜索期间结果数只从 0 跳到 34，中间没有任何增量）。
                 */
                o.put("health", new JSONObject()
                        .put("ok", h.ok).put("fail", h.fail)
                        .put("degraded", h.degraded)
                        .put("disabled", h.disabled)
                        .put("unsupported", h.unsupported)
                        .put("unsupportedReason", h.unsupportedReason)
                        .put("lastCount", h.lastCount)
                        .put("lastCostMs", h.lastCostMs)
                        .put("slowEmpty", h.slowEmpty)
                        // 超时自适应（2026-11-30）：EMA 决定预算、slowStreak 决定
                        // "结构性慢"豁免、softTimeout 记录被慢通道放弃的次数。
                        // 不输出的话设置页/诊断接口看不到这几个判据的依据。
                        .put("costEmaMs", h.costEmaMs)
                        .put("slowStreak", h.slowStreak)
                        .put("softTimeout", h.softTimeout)
                        .put("slowEmptyStreak", h.slowEmptyStreak)
                        .put("timeoutStreak", h.timeoutStreak)
                        .put("lastTimeoutAt", h.lastTimeoutAt)
                        .put("lastOkAt", h.lastOkAt)
                        .put("lastFailAt", h.lastFailAt)
                        // 与后端搜索时的真实跳过判据同源，前端不再自己猜
                        .put("skippedTimeout", routes.HealthRoutes.isTimeoutSkipped(e.getKey()))
                        .put("skippedFailed", routes.HealthRoutes.isFailedSkipped(e.getKey()))
                        .put("skippedSlowEmpty", routes.HealthRoutes.isSlowEmptySkipped(e.getKey()))
                        .put("lastError", h.lastError)
                        // 归因：源站坏了 / 我们解析有问题 / 需要用户配置。
                        // 只有"最近一次失败晚于最近一次成功"才采信 lastError，
                        // 避免一次抖动把曾经可用的源标成坏的。
                        .put("diagnosis", pickDiag(e.getKey(), h))
                        .put("diagnosisText", core.SourceDiag.text(pickDiag(e.getKey(), h))));
            }
            arr.put(o);
        }
        if (includePending) {
            JSONArray pending = pendingSitesJson();
            for (int i = 0; i < pending.length(); i++) {
                JSONObject p = pending.optJSONObject(i);
                if (p == null) continue;
                p.put("pending", true);
                arr.put(p);
            }
        }
        return new JSONObject().put("sites", arr).toString();
    }

    /**
     * 「本构建能不能加载这个站」该拿什么当类名：csp_ 站取 api 去掉前缀
     * （多实例的 {@code #n} 也要去掉），其余站用展示 key。
     *
     * <p>★ 实测（2026-12-01 .76 肥猫源）：config.sites.json 里 csp_ 站的 key
     * 是装饰性中文名（「豆瓣」「潮流」），而 loadMultiInstances() 建运行时表时
     * key 取 {@code api.substring(4)}（Douban / AppRJ）。两套 key 不一致，
     * 用展示 key 查 {@code com.github.catvod.spider.豆瓣} 必然 ClassNotFound
     * —— 41 站里 36 站被误报「未生效」，设置页数字与 /api/sites 互相矛盾。
     */
    private static String probeKeyOf(String api, String key) {
        String a = api == null ? "" : api.trim();
        if (a.startsWith("csp_")) {
            String cls = a.substring(4).trim();
            int h = cls.indexOf('#');
            if (h > 0) cls = cls.substring(0, h);
            if (!cls.isEmpty()) return cls;
        }
        return key;
    }

    /**
     * 配置里写了、但本构建加载不了的站点（issue #9 的「未生效」分组）。
     *
     * <p>单独成端点而不是混进 /api/sites 默认输出：TV 端拿 /api/sites 往本地
     * 执行层导入，塞进去只会变成那边点开即失败的幽灵项。
     */
    private static JSONArray pendingSitesJson() {
        JSONArray arr = new JSONArray();
        try {
            JSONObject cfg = core.ConfigFetch.configTables();
            JSONArray sites = cfg.optJSONArray("sites");
            if (sites == null) return arr;
            for (int i = 0; i < sites.length(); i++) {
                JSONObject s = sites.optJSONObject(i);
                if (s == null) continue;
                String api = s.optString("api", "").trim();
                String key = s.optString("key", "").trim();
                if (key.isEmpty()) key = api;
                if (key.isEmpty()) continue;
                String probe = probeKeyOf(api, key);
                // 锁定期间隐私源连"未生效"分组里也不能出现。
                if (siteHidden(probe) || siteHidden(key)) continue;
                // 运行期失败按运行时 key 记（见 call 失败分支），展示 key 可能是中文
                String runtime = unsupportedOf(probe);
                if (runtime == null || runtime.isEmpty()) runtime = unsupportedOf(key);
                boolean visible = siteVisible(probe);
                // 可见但运行期失败过的站也要列出来：它的类能在，只是实例化/初始化失败
                if (visible && (runtime == null || runtime.isEmpty())) continue;
                arr.put(new JSONObject()
                        .put("key", key)
                        .put("name", s.optString("name", key))
                        .put("api", api)
                        .put("reason", runtime != null && !runtime.isEmpty()
                                ? runtime : unsupportedReasonFor(api)));
            }
        } catch (Throwable t) {
            core.LogBuffer.warn("sites", "读未生效站点失败：" + t);
        }
        return arr;
    }

    /**
     * 未生效站点的原因（用户视角）。
     *
     * <p>顺序有意义：加密壳与 jar 装载失败是**整批**原因，先说它们，
     * 避免每个站都回一句"缺少类 X"让人以为是单个源的问题。
     */
    private static String unsupportedReasonFor(String api) {
        if (api != null && api.startsWith("csp_")) {
            if (core.Jars.hasEncrypted()) {
                String r = core.Jars.encryptedReason();
                return r.isEmpty() ? "加密接口，本构建不支持" : r;
            }
            if (core.Jars.hasFailure()) {
                String err = core.Jars.lastError();
                return "源 jar 未加载：" + (err.length() > 80 ? err.substring(0, 80) + "…" : err);
            }
            return "缺少对应的 spider 类（源包未安装或版本不匹配）";
        }
        if (api != null && isScriptApi(api)) return "脚本运行时未就绪";
        return "站点未生效（配置已写入，但本构建没有对应实现）";
    }

    /**
     * key → {jar 代次, 未生效原因}；rebuildSites 末尾刷新。
     *
     * <p>★ 必须带代次：导入钩子把端上 jar 表同步进来后会
     * {@code Jars.invalidateClassCache()}（代次 +1），但没人重算这张表。
     * 不带代次时旧结论会赖着不走 —— 实测首次导入肥猫源后 41 个站已被
     * 判「缺少类」，jar 就绪、站点能搜能播，「未生效」仍挂 39 条。
     */
    private static final Map<String, String[]> SITE_UNSUPPORTED =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** 读未生效原因；代次已变视为过期并顺手清掉。 */
    private static String unsupportedOf(String key) {
        if (key == null || key.isEmpty()) return null;
        String[] v = SITE_UNSUPPORTED.get(key);
        if (v == null) return null;
        if (!String.valueOf(core.Jars.generation()).equals(v[0])) {
            SITE_UNSUPPORTED.remove(key);
            return null;
        }
        return v[1];
    }

    /** 记未生效原因（带当前 jar 代次）。 */
    private static void markUnsupported(String key, String reason) {
        if (key == null || key.isEmpty() || reason == null || reason.isEmpty()) return;
        SITE_UNSUPPORTED.put(key, new String[]{String.valueOf(core.Jars.generation()), reason});
    }

    /** jar 装载状态（异常不外抛：预览/导入不该因为状态序列化失败而报错）。 */
    private static JSONArray jarsJsonSafe() {
        try {
            return core.Jars.statusJson();
        } catch (Throwable t) {
            return new JSONArray();
        }
    }

    private static void computeUnsupportedReasons() {
        SITE_UNSUPPORTED.clear();
        try {
            JSONArray sites = core.ConfigFetch.configTables().optJSONArray("sites");
            if (sites == null) return;
            for (int i = 0; i < sites.length(); i++) {
                JSONObject s = sites.optJSONObject(i);
                if (s == null) continue;
                String api = s.optString("api", "").trim();
                String key = s.optString("key", "").trim();
                if (key.isEmpty()) key = api;
                if (key.isEmpty()) continue;
                // 判类用 api 推导的运行时 key（见 probeKeyOf 注释），不能用中文展示 key
                String probe = probeKeyOf(api, key);
                if (siteVisible(probe)) continue;
                markUnsupported(probe, unsupportedReasonFor(api));
            }
        } catch (Throwable t) {
            core.LogBuffer.warn("sites", "计算未生效站点失败：" + t);
        }
    }

    private static String configJson() throws Exception {
        JSONObject root = new JSONObject();
        JSONArray arr = new JSONArray();
        // 与 sitesJson() 同一口径：SITES / EXT 一起在 rebuildSites 的锁下拍快照。
        final Map<String, String> siteNames;
        final Map<String, String> siteExt;
        synchronized (SITES) {
            siteNames = new LinkedHashMap<>(SITES);
            siteExt = new HashMap<>(EXT);
        }
        for (Map.Entry<String, String> e : siteNames.entrySet()) {
            // 与 /api/sites 同源：没有实现的名字不下发（否则 TV 导入会拿到幽灵站）
            if (!siteImplemented(e.getKey())) continue;
            if (siteHidden(e.getKey())) continue;
            JSONObject o = new JSONObject().put("key", e.getKey()).put("name", e.getValue())
                    .put("type", 3).put("api", "csp_" + e.getKey());
            String ext = siteExt.get(e.getKey());
            if (ext != null) o.put("ext", ext);
            routes.HealthRoutes.SiteHealth h = routes.HealthRoutes.peek(e.getKey());
            if (h != null && (h.ok > 0 || h.fail > 0 || h.disabled || h.unsupported)) {
                o.put("health", new JSONObject()
                        .put("ok", h.ok).put("fail", h.fail)
                        .put("degraded", h.degraded)
                        .put("disabled", h.disabled)
                        .put("unsupported", h.unsupported)
                        .put("lastCount", h.lastCount)
                        .put("lastCostMs", h.lastCostMs)
                        .put("slowEmptyStreak", h.slowEmptyStreak)
                        .put("timeoutStreak", h.timeoutStreak)
                        .put("lastTimeoutAt", h.lastTimeoutAt)
                        .put("lastOkAt", h.lastOkAt)
                        .put("lastFailAt", h.lastFailAt)
                        // 与后端搜索时的真实跳过判据同源，前端不再自己猜
                        .put("skippedTimeout", routes.HealthRoutes.isTimeoutSkipped(e.getKey()))
                        .put("skippedFailed", routes.HealthRoutes.isFailedSkipped(e.getKey()))
                        .put("skippedSlowEmpty", routes.HealthRoutes.isSlowEmptySkipped(e.getKey()))
                        .put("lastError", h.lastError));
            }
            arr.put(o);
        }
        root.put("sites", arr);
        /*
         * 带上 lives：CatVod 生态里直播源就是配置的 lives 表，别的客户端
         * （电视台 TV / zyfun 一类）拿这份 /config.json 导入时，原来只得到
         * 点播站、一条直播源都没有 —— 它们那边的直播页是空的，而我们从
         * 界面上看不出差别。
         */
        JSONArray lives = livesWithBuiltin();
        if (lives.length() > 0) root.put("lives", lives);
        return root.toString();
    }

    private static String read(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void sendJson(HttpExchange ex, int code, String body) throws IOException {
        sendText(ex, code, body, "application/json; charset=utf-8");
    }

    private static void sendText(HttpExchange ex, int code, String body, String type) throws IOException {
        core.Trace.noteStatus(code);
        byte[] data = body.getBytes(StandardCharsets.UTF_8);
        /*
         * ★ 错误响应也必须带 CORS（2026-12-14 实测踩过）。
         *
         * 页面是 tauri://localhost，跨到 http://127.0.0.1:9979；4xx/5xx 不带
         * Access-Control-Allow-Origin 时 WebKit 只把它当**网络错误**，浏览器
         * 里拿不到状态码。播放器看到的是 status=0 → hls.js 按"网络抖动"重试，
         * 用户看到「连接源站失败（网络错误）」，而后端其实明确回了 503/502。
         * 这层错误细节是排障的唯一线索，不能丢在 CORS 上。
         */
        applyCors(ex);
        ex.getResponseHeaders().set("Content-Type", type);
        /*
         * ★ 所有 API 响应一律 no-store（2026-11-02 实测踩过）。
         *
         * 起因：TV 壳为了"静态资源走缓存"设了 WebView 的
         * LOAD_CACHE_ELSE_NETWORK，结果把 `/api/...` 的 JSON 也缓存住了 ——
         * 弹幕搜索永远返回第一次那 1 条（后端其实有 58 条），
         * 只有清 WebView 缓存才恢复，极难定位。
         *
         * 壳侧已改回 LOAD_DEFAULT，但这类"中间层自作主张缓存"防不住
         * （还有运营商代理、企业网关、部分盒子的定制内核）。API 响应本来
         * 就是动态数据，从源头声明不可缓存才是根治。
         *
         * 注意：**图片代理与分片流不走这里**（它们有自己的 sendBytes 与
         * Cache-Control），所以不影响缓存收益。
         */
        ex.getResponseHeaders().set("Cache-Control", "no-store, no-cache, must-revalidate");
        ex.getResponseHeaders().set("Pragma", "no-cache");
        /*
         * gzip（2026-11-30 性能批）：搜索快照单次实测 61KB、首页/诊断更大，
         * 之前一直明文发。文本类响应超过 1KB 且客户端声明 gzip 就压；
         * 图片/分片不走这里，不受影响。
         */
        boolean gzip = false;
        if (data.length > 1024) {
            String ae = ex.getRequestHeaders().getFirst("Accept-Encoding");
            gzip = ae != null && ae.toLowerCase().contains("gzip");
        }
        if (gzip) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.max(256, data.length / 3));
            try (GZIPOutputStream gz = new GZIPOutputStream(bos)) {
                gz.write(data);
            }
            data = bos.toByteArray();
            ex.getResponseHeaders().set("Content-Encoding", "gzip");
            ex.getResponseHeaders().set("Vary", "Accept-Encoding");
        }
        ex.sendResponseHeaders(code, data.length);
        ex.getResponseBody().write(data);
        ex.close();
    }
}
