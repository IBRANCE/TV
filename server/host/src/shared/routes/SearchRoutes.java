package routes;

import platform.HttpExchange;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * 搜索域：聚合搜索（同步 + 异步任务）、结果缓存统计/清空、取消与任务轮询。
 *
 * <p><b>为什么能干净搬出</b>（判据照 CacheRoutes/DanmakuRoutes，playbook §1）：
 * 只依赖 core.LogBuffer / core.TraceStore / core.SearchCache、platform.HttpExchange
 * 与无状态 HTTP 小工具；不碰鉴权（handle() 入口已做）。域名自有的运行期状态
 * （任务表 / 编排池 / 搜索池 / 超时池 / 慢池闸门 / epoch / 计数器 / 缓存表）
 * 全部随域迁走。
 *
 * <p><b>bind(Host) 回调解耦</b>：仍需主类持有的公共设施——站点注册表快照、
 * spider 分派 call()、健康分排序、脚本运行时熔断、设备能力、GC 闸门、
 * 请求体读取与响应写法。routes 不得 import ApiServer（机检规则）。
 *
 * <p><b>路由位置敏感</b>：/api/search、/api/search/cache、/api/search/cancel、
 * /api/search/task/ 的显式路由表项仍在 ApiServer.call()/handleInner() 里
 * （AGENTS §4.3 三层顺序不变），这里只放处理逻辑。
 */
public final class SearchRoutes {

    private SearchRoutes() {
    }

    /** 核心注册表向搜索域暴露的最小接口（与 DanmakuRoutes.Host 同一套路）。 */
    public interface Host {
        /** 读 policy.json 快照（噪音词表/模式）。 */
        JSONObject policy();

        /** spider 分派（与主类 call() 同一实现）：每源一次。 */
        String call(String site, String action, String body) throws Exception;

        /** SITES 的同步快照（目标源集合）。 */
        List<String> siteKeys();

        /** 站点原始 api（API 表）。 */
        String apiOf(String site);

        /** API 表条目数（诊断日志）。 */
        int apiSize();

        /** 站点显示名（SITES 查不到时回落站点 key）。 */
        String siteName(String site);

        /** 隐私源过滤（锁定期间从目标里剔除）。 */
        void removeHiddenSites(List<String> targets);

        /** 停用/环境不支持 → 永远不该搜。 */
        boolean isSiteSkipped(String site);

        /** 脚本源判定（drpy/py 运行时）。 */
        boolean isScriptApi(String api);

        /** jar 优先 + 健康分排序。 */
        List<String> sortJarFirstThenScore(List<String> targets);

        /** 脚本运行时可用性预检（自带 15 秒缓存）。 */
        boolean scriptRuntimeUsable();

        /** 脚本运行时熔断状态。 */
        boolean scriptRuntimeBreakerOpen();

        /** 脚本运行时连续失败计数（诊断日志）。 */
        int scriptRuntimeFails();

        /** 32 位 Android 判定（设备能力）。 */
        boolean is32BitAndroid();

        /** Dalvik 堆增长上限（MB，0 = 取不到）。 */
        long dalvikHeapLimitMB();

        /** 系统属性布尔读取。 */
        boolean boolProp(String key);

        /** GC 闸门（站点间隙主动 GC）。 */
        void gcGateTick();

        /** 读请求体（与主类 read(InputStream) 同一实现）。 */
        String read(InputStream in) throws IOException;

        /** 响应写法（与主类 sendJson 同一实现：CORS + no-store）。 */
        void sendJson(HttpExchange ex, int code, String body) throws IOException;
    }

    private static volatile Host host;

    /** 由 ApiServer 在启动时注入一次。 */
    public static void bind(Host h) {
        host = h;
    }

    // ---------------------------------------------------------------- 主类设施转发

    private static JSONObject policy() {
        return host.policy();
    }

    private static String call(String site, String action, String body) throws Exception {
        return host.call(site, action, body);
    }

    private static List<String> siteKeys() {
        return host.siteKeys();
    }

    private static String apiOf(String site) {
        return host.apiOf(site);
    }

    private static int apiSize() {
        return host.apiSize();
    }

    private static String siteName(String site) {
        return host.siteName(site);
    }

    private static void removeHiddenSites(List<String> targets) {
        host.removeHiddenSites(targets);
    }

    private static boolean isSiteSkipped(String site) {
        return host.isSiteSkipped(site);
    }

    private static boolean isScriptApi(String api) {
        return host.isScriptApi(api);
    }

    private static List<String> sortJarFirstThenScore(List<String> targets) {
        return host.sortJarFirstThenScore(targets);
    }

    private static boolean scriptRuntimeUsable() {
        return host.scriptRuntimeUsable();
    }

    private static boolean scriptRuntimeBreakerOpen() {
        return host.scriptRuntimeBreakerOpen();
    }

    private static int scriptRuntimeFails() {
        return host.scriptRuntimeFails();
    }

    private static boolean is32BitAndroid() {
        return host.is32BitAndroid();
    }

    private static long dalvikHeapLimitMB() {
        return host.dalvikHeapLimitMB();
    }

    private static boolean boolProp(String key) {
        return host.boolProp(key);
    }

    private static void gcGateTick() {
        host.gcGateTick();
    }

    private static String read(InputStream in) throws IOException {
        return host.read(in);
    }

    private static void sendJson(HttpExchange ex, int code, String body) throws IOException {
        host.sendJson(ex, code, body);
    }

    /**
     * 聚合搜索的线程池。
     *
     * <p><b>为什么从 cachedThreadPool 换成有界池</b>：270 个源会一次性 submit
     * 270 个任务，cached 池会同时创建 270 个线程（每个约 512KB~1MB 栈），
     * TV 上这是几十到上百 MB 的瞬时占用。改成有界池后线程数封顶，
     * 超出部分排队。
     *
     * <p><b>为什么可以有队列（不学 Fongmi 的"排队即超时"）</b>：Fongmi 用
     * {@code withTimeout} 从 submit 时刻开始计时，线程池只有 20 个，
     * 站点超过 20 个时后面的任务还没跑就已经在倒计时 —— 这是它的缺陷。
     * 我们不用 per-task timeout，而在聚合层用共享的
     * {@code searchDeadline} + 收尾判据，排队中的任务不会"还没开始就失败"。
     *
     * <p>容量取 {@code threads 上限 × 4} 的量级：够放下一整批源，
     * 又能在极端情况下（配置错误导致 source 表异常膨胀）及早拒绝而不是 OOM。
     */
    /*
     * 扇出池：搜索 / 直播这类「一次打 200+ 个源」的场景专用。
     *
     * ★ 必须是 cached（不排队），不能是"固定 N 线程 + 队列"。
     *
     * 踩过（实测极米 Z6X Pro，Android 9 / 4 核 A55）：
     * 曾经改成 `ThreadPoolExecutor(cores*2, cores*2, 队列 2048)` —— 理由是
     * "270 个源会一次创建 270 个线程，内存吃不消"。结果投影仪上聚合搜索
     * 从"能出 11 个源"退化成 **1 个源**：
     *
     *   Gulu 单站 20s、Jianpian 20s、FirstAid 20s（都卡在 socket 读）
     *   8 个线程被这 3 类慢源占死，剩下 41 个源在队列里**永远等不到执行**，
     *   收尾一到就全被丢掉。进度实测 `returned=1/44` —— 44 个任务只完成了 1 个。
     *
     * cached 池的语义是"来一个跑一个"，慢源各占自己的线程、快源立刻能跑，
     * 这才是聚合搜索要的：**慢源不该阻塞快源**。
     *
     * 担心内存的话，看实测：TV 网关只有 44 个源（drpy 源在这个形态下是
     * unsupported 被跳过），cached 池最多 44 个线程；MuMu 模拟器 270 个源时
     * 线程数会上去，但它们内存充裕。真正的保护是"源表规模"，不是核数。
     */
    /**
     * 搜索线程的栈大小。
     *
     * <p>ART 默认每线程栈 1MB（`Thread` 默认值）。搜索线程只做"发请求 + 解析 JSON"，
     * 调用深度很浅，512KB 足够，且 12 个线程就省下 6MB 虚拟内存 ——
     * 32 位进程地址空间只有 4GB（其中 3GB 给用户态），这类累积不能忽视。
     *
     * <p>不能压更小：spider 内部有递归解析（如酷狗的树形分类），
     * 256KB 实测在个别源上会 `StackOverflowError`。
     *
     * <p><b>必须定义在所有用它的线程工厂之前</b>：静态字段按文件顺序初始化，
     * 放到后面拿到的是 0（`Thread` 会当成"用默认栈"），静默失效。
     */
    public static final long STACK_BYTES = 512L * 1024L;

    /**
     * 单源超时控制用的**共享**池。
     *
     * <p>只做"包一层 Future.get(timeout)"，不承担并发度控制（那是 searchPool 的事）。
     * 线程数取 24：足够覆盖同时在等的源，又不会像"每源一线程"那样把栈内存吃光
     * （实测 44 个源 = 44 个线程时 VmRSS 293MB，堆上限只有 192MB）。
     *
     * <p><b>32 位进程压到 8</b>：这里和 searchPool 是**两份**线程预算 ——
     * 搜索池 6 个线程每个都会往这里再提交一个（`inner.get(超时)`），
     * 24 个线程里有 18 个永远空转，白占 32 位进程的地址空间。
     * 实测崩溃时线程数从 71 涨到 108，"多出来的 36 个"正是这两个池。
     */
    /**
     * 单源超时的执行池。
     *
     * <p><b>为什么是 cached 而不是固定 N 线程</b>（2026-10-30 OECT 实测）：
     * 超时后 `cancel(true)` 对卡在 `socket.read()` 的 OkHttp **无效** ——
     * 被放弃的任务仍要跑到 jar 内部超时才退出（实测 Tvyb / TingBook
     * 各卡 **96 秒**）。固定 24 线程时，这些"已放弃但还没退出的残骸"
     * 会把池彻底占满，下一轮 submit 只能排队，8 秒超时全返回空。
     *
     * <p><b>上限必须贴近 effThreads，不能开大</b>（2026-10-30 修正）：
     * 早先给 96，"让残骸各自占线程别堵住新任务"。但那等于**放弃约束** ——
     * 慢源可以同时占满几十个线程、一路跑到 jar 内部的 96 秒，
     * 期间 searchPool 拼命提交新任务，整机线程数失控（实测 28 个
     * tv-site-to + 15 个 OkHttp 连接线程）。
     *
     * <p>改成 {@code effThreads + 8}：只留 8 个缓冲位给"已放弃但还没退出"
     * 的残骸，再多就 AbortPolicy 拒绝 —— 那个源本轮直接放弃。
     * 这样慢源对线程池的消耗是有界的，且随并发设置自动缩放。
     */
    private static final java.util.concurrent.ThreadPoolExecutor SITE_TIMEOUT_POOL =
            new java.util.concurrent.ThreadPoolExecutor(
                    /*
                     * core=0 + SynchronousQueue：任务来就建线程、空闲 60 秒回收，
                     * 但 max 由 sharedSiteTimeoutPool() 按本轮并发设置，
                     * 不是写死的常量。
                     */
                    0, 32, 60L, java.util.concurrent.TimeUnit.SECONDS,
                    new java.util.concurrent.SynchronousQueue<>(),
                    r -> {
                        Thread t = new Thread(null, r, "tv-site-to", STACK_BYTES);
                        t.setDaemon(true);
                        return t;
                    },
                    /*
                     * AbortPolicy 而不是 CallerRuns：超限时抛
                     * RejectedExecutionException，调用方 catch 后把这个源
                     * 当"本轮放弃"处理。绝不能让 searchPool 线程自己跑
                     * spider —— 那会把它也卡住，正是我们要避免的。
                     */
                    new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());

    /**
     * 慢源专用小池（2026-11-29）。
     *
     * <p>为什么需要：有些源**自己**就要跑 9~12 秒（jar 内置 3 次重试 + 退避，
     * Gulu 实测 9.4~10.7 秒）。放在主流槽里只有两种结局：被 8 秒预算砍掉
     * （永远拿不到结果），或者放宽全局预算把整轮搜索都拖慢。
     *
     * <p>所以给它们一条独立通道：容量 3、预算按历史耗时自适应（上限 20 秒）。
     * 最多同时 3 个慢源在跑，结果到了就并进 merged —— 主流槽不受影响，
     * 首屏速度不变。
     */
    private static final java.util.concurrent.ThreadPoolExecutor SEARCH_SLOW_POOL =
            new java.util.concurrent.ThreadPoolExecutor(
                    0, 3, 60L, java.util.concurrent.TimeUnit.SECONDS,
                    new java.util.concurrent.SynchronousQueue<>(),
                    r -> {
                        Thread t = new Thread(null, r, "tv-site-slow", STACK_BYTES);
                        t.setDaemon(true);
                        return t;
                    },
                    new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());

    /**
     * 慢通道的并发闸门。
     *
     * <p>与主 gate 分开：慢源若还用主信号量，就会占掉快源的槽 ——
     * 那等于没分流。容量 2 是"慢池 3 个线程里最多 2 个同时真在跑网络"，
     * 留 1 个位置给"已放弃但还没退出"的残骸（与主池 +8 缓冲同理）。
     */
    private static final java.util.concurrent.Semaphore SEARCH_SLOW_GATE =
            new java.util.concurrent.Semaphore(2, true);

    /**
     * 把超时池的上限对齐到本轮并发：{@code effThreads + 8}。
     *
     * <p>+8 是"残骸缓冲"：慢源被 8 秒超时放弃后仍会跑到 jar 内部超时才退出，
     * 期间各占一个线程。留 8 个缓冲位够吸收常见情况（实测同时卡住的
     * 通常 2~4 个），再多就拒绝 —— 拒绝比无限扩张好，至少线程数有界。
     */
    private static void alignSiteTimeoutPool(int effThreads) {
        try {
            int want = Math.max(4, Math.min(32, effThreads + 8));
            if (want > SITE_TIMEOUT_POOL.getMaximumPoolSize()) {
                SITE_TIMEOUT_POOL.setMaximumPoolSize(want);
            } else if (want < SITE_TIMEOUT_POOL.getMaximumPoolSize()) {
                SITE_TIMEOUT_POOL.setMaximumPoolSize(want);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 聚合搜索的总时间预算（毫秒）。
     *
     * <p>各 spider 内部没有统一的超时约束，个别站会卡在 socket 读上几十秒。
     * 到点就放弃未返回的站、用已有结果返回，避免一个慢站拖死整个搜索。
     * 可用 {@code -Dtv.searchTimeout=毫秒} 覆盖。
     */
    private static final long SEARCH_TOTAL_TIMEOUT_MS = resolveSearchTimeout();

    private static long resolveSearchTimeout() {
        try {
            String v = System.getProperty("tv.searchTimeout");
            if (v != null && !v.trim().isEmpty()) {
                return Math.max(3_000L, Long.parseLong(v.trim()));
            }
        } catch (Throwable ignored) {
        }
        // 30 秒：异步任务不再占请求线程池，放宽不会拖累别的接口。
        // 实测最慢的真源（Jiaozi 首轮 30.8s）仍会被截，但它本来也没结果。
        return 30_000L;
    }

    /**
     * 聚合搜索的空闲收尾窗口（毫秒）。
     *
     * <p>已经有结果后，连续这么久没有新站返回就直接返回现有结果。
     */
    private static final long SEARCH_IDLE_MS = 3_500L;
    /**
     * 跳过之后至少要保留多少个源参与搜索。
     *
     * <p>失效判据是"累计失败"，遇到"配置刚导入还没跑过""整段网络异常"
     * 这类情况时可能一次把所有源判死 → 稳定返回 0 条，用户看到的是
     * "搜索坏了"。留一批源，宁可慢也不能没结果。
     */
    private static final int MIN_ALIVE_SITES = 8;

    /**
     * 空闲收尾的最早生效时间（毫秒）——在这之前无论多安静都不收尾。
     *
     * <p><b>为什么必须有这道门槛（实测数据）</b>：原来只有"空闲 2.5 秒就收尾"一条规则，
     * 于是快站在 0.2~0.6 秒就全回来了，2.5 秒后立刻收尾 —— 慢源还没跑完。
     * 逐站实测（MuMu，关键词「我不是大师」，各三轮）：
     * <pre>
     *   Jpys 0.2s / AppGet 0.1s / Bili 0.4s   ← 快源
     *   Gz360 17.9s → 0.8s → 0.8s             ← 首轮要冷启动（DNS + TLS 建连）
     * </pre>
     * 17.9 秒的 Gz360 永远赶不上 2.5 秒的收尾，表现就是<b>同一个关键词搜两次、
     * 源数不一样</b>（实测 6 轮里 Gz360 只出现 1 次、SP360 4 次）。
     *
     * <p><b>2026-10-29 调整：8 秒 → 3 秒</b>。原来定 8 秒是因为同步搜索下
     * "首屏 = 全部耗时"，必须一次等够才不会漏慢源。改成"后台任务 + 轮询快照"
     * 之后首屏由轮询保证（实测 1.06 秒就能看到第一批结果），等待预算不再需要
     * 替首屏兜底 —— 降到 3 秒即可，慢源继续在后台跑，用户随时能看到增量。
     */
    private static final long SEARCH_MIN_MS = resolveMinWait();

    /**
     * 收尾前的最短等待：**按设备能力自适应**。
     *
     * <p>同一份代码在不同设备上的"合适等待"差一个量级：
     * <ul>
     *   <li>MuMu 模拟器：单源 0.1~1s，3 秒足够让绝大多数源回来</li>
     *   <li>极米 Z6X Pro（armeabi-v7a）：单源冷启动 8~10s（实测），
     *       3 秒就收尾等于只收到最快的那 1~2 个源 —— 用户看到"只有 1 条结果"</li>
     * </ul>
     *
     * <p>判据用 {@code Runtime.maxMemory()} 而不是核数：这两个设备的核数一样（4），
     * 但堆上限差很多（192MB vs 512MB+）。堆小的设备往往同时是低端芯片，
     * 用它当代理指标比读 CPU 频率可靠（后者在 Android 上取不到）。
     *
     * <p>小堆（<256MB）等 8 秒、大堆等 3 秒。慢一点总比搜不到强 ——
     * 首屏已经由"后台任务 + 轮询快照"保证（实测 0.78 秒就能看到第一批结果），
     * 这里的等待只影响"最终能收到多少源"。
     */
    private static long resolveMinWait() {
        long heap = Runtime.getRuntime().maxMemory();
        return heap < 256L * 1024 * 1024 ? 8_000L : 3_000L;
    }

    /**
     * 聚合搜索里**单个源**的硬超时。
     *
     * <p>spider 内部 OkHttp 的超时是 30 秒（{@code merge/n/c} 与
     * {@code merge/q/d0} 里写死的 {@code readTimeout(30, SECONDS)}），
     * 而聚合要同时打几十个源。有源连不通时它占着线程干等 30 秒，把池占满，
     * 能用的源反而排不上队 —— 实测投影仪上 44 个源只出了 1 个结果。
     *
     * <p><b>这个"放弃等待"只是不再等，线程并不会因此释放</b>：
     * {@code Future.cancel(true)} 依赖 {@code Thread.interrupt()}，而
     * {@code java.net.Socket} 的阻塞读**不检查中断标志**。用 -javaagent
     * 在 {@code okhttp3.RealCall.execute()} 上插桩实测（2026-10-30）：
     * 外层 8 秒超时之后，仍有 11~20 个 Call 活着，最长到 **36 秒**才结束，
     * 且 {@code canceled=false}。所以真正兜住并发的是
     * {@code SITE_TIMEOUT_POOL} 的冗余容量（见 {@link #alignSiteTimeoutPool}），
     * 不是这里的 cancel。
     *
     * <p>8 秒的依据：实测可用源的冷启动首次请求在 0.2~1.3 秒之间（最慢的
     * Jpys 首轮 9.1 秒但次轮 0.2 秒），8 秒已能覆盖正常源的长尾；
     * 超过 8 秒的源对交互式搜索没有价值，让它失败比让它拖住整批更划算。
     */
    private static final long SEARCH_SITE_TIMEOUT_MS = resolveSiteTimeout();

    /**
     * 单源硬超时：小堆设备给 6 秒、其余 8 秒。
     *
     * <p>为什么要按设备分：小堆设备上线程池也小（按堆算出来的），
     * 队列轮转慢。16 个线程跑 44 个源，每源 8 秒 = 最坏要 24 秒；
     * 压到 6 秒是 18 秒，给收尾留出余量。
     *
     * <p>为什么不能更短：实测可用源的**冷启动首次**请求要 8~10 秒
     * （`Gz360` 10.7s→0.8s、`Jpys` 9.1s→0.2s），压太狠会把它们也砍掉。
     * 6 秒是"能保住大部分可用源、又不让慢源占满队列"的折中。
     */
    private static long resolveSiteTimeout() {
        long heap = Runtime.getRuntime().maxMemory();
        return heap < 256L * 1024 * 1024 ? 6_000L : 8_000L;
    }



    /** 上一轮搜索的池；新一轮开始时关掉它（见 searchAll 里的自愈注释）。 */
    /**
     * 进程级共享搜索池（线程永久复用，对齐上游 Fongmi 的 Task.largeExecutor）。
     *
     * <p><b>core 必须等于 max</b>：ThreadPoolExecutor 在"线程数达到 core"之后
     * 会让任务先进无界队列，队列不满就不继续扩容 —— core 写小数会让池
     * 永远只有那么多线程（踩过：core=2 把 12 并发压成 2）。
     *
     * <p>并发上限由 sharedSearchPool 按本轮 effThreads 动态设置 core/max，
     * 配合 allowCoreThreadTimeOut 让闲置线程可回收，同时保证线程对象在
     * 连续搜索之间复用。
     */
    private static final java.util.concurrent.ThreadPoolExecutor SEARCH_POOL =
            new java.util.concurrent.ThreadPoolExecutor(
                    4, 32, 30L, java.util.concurrent.TimeUnit.SECONDS,
                    /*
                     * ★ 有界队列（对齐上游影视仓的 128）。
                     *
                     * 我们原来用无界队列：270 个源一次 submit 全部塞进队列，
                     * 收尾时 drainTo 只能清掉"还没被取走的"，而工作线程会
                     * 持续从队头取任务、再发起新的慢请求 —— 越积越深。
                     *
                     * 有界 + AbortPolicy 之后：超出容量的任务立刻被拒
                     * （`catch (RejectedExecutionException) { continue; }`），
                     * 队列深度永远不会超过 128，收尾一次就能清空。
                     *
                     * 数量取 128 而不是更小：12 个并发槽时，128 ≈ 10 轮的
                     * 缓冲，足够让健康分排序生效（好源在前，先进队列）。
                     */
                    new java.util.concurrent.LinkedBlockingQueue<>(128),
                    r -> {
                        Thread t = new Thread(null, r, "tv-search", STACK_BYTES);
                        t.setDaemon(true);
                        return t;
                    },
                    new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());

    static {
        SEARCH_POOL.allowCoreThreadTimeOut(true);
    }

    /** 并发改共享池 core/max 必须串行，否则两个搜索轮次交错会抛 IAE。 */
    private static final Object SEARCH_POOL_LOCK = new Object();

    /** 共享池已 shutdown 时本轮临时用的池；searchAll 结束（含异常）统一关闭。 */
    private static final ThreadLocal<ExecutorService> TEMP_SEARCH_POOL = new ThreadLocal<>();

    /*
     * 搜索池可观测性（2026-12-01）。
     *
     * <p>「搜索卡死但没有任何异常」只能靠线程水位看出来：旧 health 只有
     * searchActive/queue，看不到"提交后在闸门上等"和"慢闸门许可耗尽"。
     * 这几个原子计数只在 worker 进入/拿到许可/超时时加减，开销可忽略。
     */
    /** 已进入 worker、还没结束的任务（含在闸门上等待的）。 */
    private static final java.util.concurrent.atomic.AtomicInteger SEARCH_INFLIGHT =
            new java.util.concurrent.atomic.AtomicInteger();
    /** 已拿到闸门、真正在跑 spider 的任务。 */
    private static final java.util.concurrent.atomic.AtomicInteger SEARCH_RUNNING =
            new java.util.concurrent.atomic.AtomicInteger();
    /** 单源等待超过预算、被放弃的累计次数（进程生命周期）。 */
    private static final java.util.concurrent.atomic.AtomicLong SEARCH_TIMEOUTS =
            new java.util.concurrent.atomic.AtomicLong();
    /** 完成的聚合搜索轮数。 */
    private static final java.util.concurrent.atomic.AtomicLong SEARCH_ROUNDS =
            new java.util.concurrent.atomic.AtomicLong();
    /** 被慢空退避跳过的源次数（累计）。 */
    private static final java.util.concurrent.atomic.AtomicLong SEARCH_SLOW_EMPTY_SKIPPED =
            new java.util.concurrent.atomic.AtomicLong();

    /** 把共享池的并发对齐到本轮 effThreads（core = max = want）。 */
    private static java.util.concurrent.ExecutorService sharedSearchPool(int effThreads) {
        synchronized (SEARCH_POOL_LOCK) {
            int want = Math.max(2, Math.min(32, effThreads));
            try {
                if (SEARCH_POOL.isShutdown()) return temporarySearchPool(want);
                // 先升 max 再升 core；先降 core 再降 max。顺序反了会抛 IAE（core > max）。
                if (want > SEARCH_POOL.getMaximumPoolSize()) {
                    SEARCH_POOL.setMaximumPoolSize(want);
                    SEARCH_POOL.setCorePoolSize(want);
                } else {
                    if (want < SEARCH_POOL.getCorePoolSize()) {
                        SEARCH_POOL.setCorePoolSize(want);
                    }
                    if (want < SEARCH_POOL.getMaximumPoolSize()) {
                        SEARCH_POOL.setMaximumPoolSize(want);
                    }
                }
                return SEARCH_POOL;
            } catch (Throwable t) {
                return temporarySearchPool(want);
            }
        }
    }

    /** 只在共享池不可用时创建；登记到本轮线程，searchAll 结束时关闭。 */
    private static ExecutorService temporarySearchPool(int want) {
        ExecutorService pool = Executors.newFixedThreadPool(want, r -> {
            Thread th = new Thread(null, r, "tv-search", STACK_BYTES);
            th.setDaemon(true);
            return th;
        });
        TEMP_SEARCH_POOL.set(pool);
        return pool;
    }

    /** 临时池不能跨轮存活，否则每遇到一次共享池 shutdown 就永久泄漏一组线程。 */
    private static void closeTemporarySearchPool() {
        ExecutorService pool = TEMP_SEARCH_POOL.get();
        TEMP_SEARCH_POOL.remove();
        if (pool != null) pool.shutdownNow();
    }

    /**
     * 搜索代号（epoch）—— 用于作废旧轮结果。
     *
     * <p>对齐上游做法（Fongmi 的 `ViewModelSearchRunner.epoch` /
     * 影视仓的 `searchEpoch`）：每轮开始时自增，迟到的旧轮结果直接丢弃，
     * 不污染新一轮、也不和新一轮抢着写同一个聚合表。
     *
     * <p><b>注意它能做什么、不能做什么</b>：只能让旧轮的**结果**作废并让
     * 聚合循环尽快退出；<b>不能中断已经在跑的 spider / HTTP 请求</b>
     * （Java Socket 读不响应 Thread.interrupt）。中断靠的是缩短单源超时
     * —— 见 callScriptRuntime 的熔断机制。
     */
    private static final java.util.concurrent.atomic.AtomicInteger SEARCH_EPOCH =
            new java.util.concurrent.atomic.AtomicInteger(0);


    /**
     * 上一次聚合搜索实际使用的并发数（0 = 还没搜过）。
     *
     * <p>只用于 {@code /api/health} 诊断。写成 volatile 单值而不是 Map：
     * 这是给人看的，不是给逻辑用的。
     */
    private static volatile int searchConcurrencyHook = 0;

    /**
     * 上一轮搜索的并发是否被设备能力压低了（用户设置高于实际上限）。
     *
     * <p>给设置页提示用：32 位设备上用户选 24 实际只会跑 6，
     * 界面必须能告诉用户"本机内存受限，实际最多 N 路"，
     * 而不是让用户以为设置没生效。
     */
    private static volatile boolean searchConcurrencyCapped = false;

    /**
     * 上一次聚合搜索的实际耗时（毫秒，0=还没搜过）。
     *
     * <p>给 {@code /api/health} 的 {@code lastSearchMs} 用：用户问"为什么点搜索
     * 很久没反应"，AI 不必再猜——这是上一轮真实耗时。写在两处调用点上（同步/
     * 异步）而不是塞进 searchAll 内部：那个方法返回点太多，用 try/finally 包一层
     * 反而是更大的改动面。
     */
    private static volatile long LAST_SEARCH_MS = 0;


    // ---------------------------------------------------------------- search all

    // ---------------------------------------------------------------- 异步搜索任务

    /**
     * 一次搜索任务的可读快照。
     *
     * <p><b>为什么要有这个东西</b>：原来 {@code POST /api/search} 在**请求线程**里
     * 跑完整个聚合（实测 2~8 秒，搜索不到的词会跑满 20 秒）。而请求线程池只有
     * 12 个（{@code POOL}），实测 12 个并发搜索就能把池占满 —— 此时
     * {@code /api/health} 的延迟从毫秒级涨到 **9.1 秒**，表现为"整个应用卡死"。
     *
     * <p>拆成"启动任务 + 轮询快照"之后：
     * <ul>
     *   <li>搜索在后台线程跑，占多久都不影响其他接口</li>
     *   <li>轮询是毫秒级短请求</li>
     *   <li>收尾可以放心放大（现在 15 秒），因为不再占请求线程</li>
     *   <li>用户看到前几条就能点进详情，后端继续搜 —— 详情走别的线程，互不影响</li>
     * </ul>
     */
    static final class SearchTask {
        final String id;
        final String wd;
        final long startedAt = System.currentTimeMillis();
        /**
         * 当前已完成聚合的结果（按完成顺序）——**只由聚合线程访问**。
         *
         * <p>轮询端点不读这个 map，读下面的 {@link #snapshot}。
         */
        final Map<String, JSONObject> merged = new LinkedHashMap<>();
        /**
         * 已序列化的结果快照（整段 JSON 数组文本），由聚合线程周期性整体替换。
         *
         * <p><b>为什么不用共享 map + 锁</b>：踩过（实测极米 Z6X Pro / Android 9 /
         * armeabi-v7a，累计 20+ 次 `data_app_native_crash`）——
         * <pre>
         *   signal 6 (SIGABRT), tid: HeapTaskDaemon
         *   Abort message: '/dev/ashmem/dalvik-main space (region space) (deleted)'
         *   art::gc::Verification::LogHeapCorruption
         *   art::gc::collector::ConcurrentCopying::MarkNonMoving
         * </pre>
         * 只要"聚合线程写、轮询线程读"共享同一个可变对象图，无论怎么加锁，
         * 总有窗口让 GC 在标记阶段看到被并发修改的对象。ART 的并发拷贝 GC
         * 直接把进程 abort（不是抛 OOM，捕不到也记不下）。
         *
         * <p>改成**只发布不可变的 String**：聚合线程算好整段 JSON 后一次性
         * volatile 赋值，轮询线程只读这个引用再拼进响应。String 不可变，
         * 两个线程之间没有任何共享可变状态，GC 也就没有机会看到不一致。
         */
        volatile String snapshot = "[]";
        /** 快照对应的条目数。 */
        volatile int snapshotCount;
        /** 上次发布快照的时间（只由聚合线程读写）。 */
        long lastPublishAt;
        volatile boolean done;
        volatile long finishedAt;
        volatile int returned;
        volatile int total;
        /**
         * 本轮因命中噪音词被剔除的条目数。
         *
         * <p>必须报给前端：不报的话用户看到结果变少会以为源站没有，
         * 而其实是自己配的词表滤掉了（设置页改完忘了自己开过滤很常见）。
         */
        volatile int noiseFiltered;
        /** rank 模式下被标记降级的条数（filter 模式恒为 0）。 */
        volatile int noiseDowngraded;
        volatile String error;
        /** 发起这次搜索的客户端链路 id（可能为空：没有业务动作时） */
        final String traceId;
        /**
         * 用户点了「停止搜索」。
         *
         * <p>聚合循环在每个站点间隙检查它并提前收尾；已经在跑的源不再等，
         * 已产出的结果留在快照里（前端停止轮询后仍可见）。
         */
        volatile boolean cancelled;

        SearchTask(String id, String wd, String traceId) {
            this.id = id;
            this.wd = wd;
            this.traceId = traceId == null ? "" : traceId;
        }
    }

    private static final Map<String, SearchTask> SEARCH_TASKS = new ConcurrentHashMap<>();
    /**
     * 搜索编排线程池：只负责"启动 searchAll 并写回状态"，不干具体抓取。
     *
     * <p>与 {@code SEARCH_POOL} 分开是硬要求 —— searchAll 内部要用 SEARCH_POOL 提交全部源，
     * 如果编排本身也占 SEARCH_POOL，就成了"池中任务等同池任务"，见 startSearchTask 的注释。
     *
     * <p>cached 池：一次搜索占一个，结束后释放；并发搜索（用户快速改词）时短暂多几个。
     */
    /**
     * 搜索编排池：无上限的 cached 池在并发搜索多时会按搜索数建线程（日志 A7）。
     * 固定 8 个足够（一次搜索只占 1 个，且真正并发在 SEARCH_POOL）；
     * 超出的搜索排队，快照显示 0 条直到轮到——可接受，且不再无限涨线程。
     */
    private static final ExecutorService SEARCH_ORCH = Executors.newFixedThreadPool(8, r -> {
        Thread t = new Thread(r, "tv-search-orch");
        t.setDaemon(true);
        return t;
    });
    /** 任务保留时长：够用户从详情页返回后还能看到结果，又不至于积压内存。 */
    /** 完成任务的最短保留时间（用户从详情页返回后还能看到结果）。 */
    private static final long SEARCH_TASK_MIN_TTL_MS = 60_000L;
    /** 最多保留几个任务 —— 低内存设备上这个比 TTL 更重要。 */
    private static final int SEARCH_TASK_MAX_KEPT = 3;

    /**
     * 清理过期/过多的搜索任务。
     *
     * <p><b>为什么要限个数而不只是 TTL</b>：实测极米 Z6X Pro（堆上限 192MB），
     * 连续 6 次搜索后进程被杀。每个完成任务都留着 `merged`（36 条结果对象 +
     * 每个 entry 的 sources 数组），5 分钟 TTL 下连续搜索会一直累积，
     * 顶到堆上限就 OOM，然后被极米的 `xgimi_reclaimservice` 干掉。
     *
     * <p>真机上用户也可能"搜一个词 → 换一个词 → 再换"，一分钟内好几次。
     * 所以：保留最近 3 个 + 最少 60 秒，超出的立刻丢。
     */
    private static void pruneSearchTasks() {
        long now = System.currentTimeMillis();
        java.util.List<SearchTask> done = new java.util.ArrayList<>();
        for (SearchTask t : SEARCH_TASKS.values()) if (t.done) done.add(t);
        // 先按时间清掉超过 60 秒的
        for (SearchTask t : done) {
            if (now - t.finishedAt > SEARCH_TASK_MIN_TTL_MS) SEARCH_TASKS.remove(t.id);
        }
        // 仍然超过上限 → 从最老的开始删（保留正在跑的不动）
        if (SEARCH_TASKS.size() > SEARCH_TASK_MAX_KEPT) {
            java.util.List<SearchTask> finished = new java.util.ArrayList<>();
            for (SearchTask t : SEARCH_TASKS.values()) if (t.done) finished.add(t);
            finished.sort((a, b) -> Long.compare(a.finishedAt, b.finishedAt));
            int excess = SEARCH_TASKS.size() - SEARCH_TASK_MAX_KEPT;
            for (int i = 0; i < excess && i < finished.size(); i++) {
                SEARCH_TASKS.remove(finished.get(i).id);
            }
        }
    }

    /** 把任务当前状态序列化成轮询响应。 */
    private static String taskJson(SearchTask t, boolean includeGroups) {
        /*
         * 普通字段用 JSONObject 拼（自带正确转义），
         * 只有 `groups` 是手工拼的 —— 它是聚合线程已序列化好的不可变文本，
         * 塞进 JSONObject 会被当普通字符串转义成 "groups":"[...]"。
         */
        String head;
        try {
            JSONObject o = new JSONObject();
            o.put("taskId", t.id);
            o.put("done", t.done);
            o.put("returned", t.returned);
            o.put("total", t.total);
            o.put("noiseFiltered", t.noiseFiltered);
            o.put("noiseDowngraded", t.noiseDowngraded);
            o.put("wd", t.wd);
            if (t.error != null) o.put("error", t.error);
            String h = o.toString();
            head = h.substring(0, h.length() - 1);   // 去掉结尾的 }
        } catch (Throwable e) {
            head = "{\"taskId\":\"\"";
        }
        StringBuilder sb = new StringBuilder(head);
        if (includeGroups) {
            sb.append(",\"groups\":").append(t.snapshot)
              .append(",\"count\":").append(t.snapshotCount);
        }
        sb.append('}');
        return sb.toString();
    }

    /**
     * 把当前聚合结果序列化成不可变快照发布出去。
     *
     * <p>由聚合线程调用（唯一写者），轮询线程只读 {@code task.snapshot}。
     * 这样两个线程之间没有任何共享可变对象 —— 这是 ART 并发拷贝 GC 报
     * "堆损坏" 的根因（见 SearchTask.snapshot 的注释）。
     */
    private static void publishSnapshot(SearchTask t, Map<String, JSONObject> merged) {
        publishSnapshot(t, merged, false);
    }

    /**
     * @param force true = 忽略节流，必定发布（收尾时用）
     */
    private static void publishSnapshot(SearchTask t, Map<String, JSONObject> merged, boolean force) {
        try {
            /*
             * ★ 节流：最多每 800ms 发布一次，且"条目数没变就不发"。
             *
             * 踩过（实测极米 Z6X Pro / Android 9 / armeabi-v7a，累计 22 次
             * `data_app_native_crash`，全部是 `HeapTaskDaemon` + region-space GC
             * 的 `LogHeapCorruption`）：每次发布都 `arr.toString()` 生成一份完整
             * JSON 文本。44 个源、每个源若干条结果，一轮搜索会生成几十份
             * 几 KB~几十 KB 的短命 String，加上 JSONObject 中转，
             * 正好踩中 Android 9 region-space 的并发拷贝 GC 的已知脆弱点 ——
             * 它在标记阶段看到跨 region 引用不一致就直接 abort 进程。
             *
             * 这里把发布频率压到"最多 1.25 次/秒"，且条目数不变就不重新序列化。
             * 用户侧感知不到差别（前端本来就是 500ms 轮询一次），
             * 但短命大对象数量降低一个量级。
             */
            long now = System.currentTimeMillis();
            synchronized (merged) {
                int size = merged.size();
                /*
                 * 32 位（小堆）用**纯时间节流**：搜索时每收一个源 size 都会变，
                 * 原来"size 变了就发"等于没节流 —— 44 个源 = 44 次全量序列化。
                 * 实测这台极米在聚合搜索时正是死在这类短命大对象上
                 * （HeapTaskDaemon + LogHeapCorruption）。前端本来就是 500ms
                 * 轮询，1.5 秒一份快照完全够用；收尾 force 一次保证完整。
                 */
                // is32BitAndroid() 而不是 is32Bit()：后者读 sun.arch.data.model，
                // ART 上取不到恒 false → 节流从未生效（踩过，串行那边同源 bug）
                boolean lowMem = dalvikHeapLimitMB() > 0 && is32BitAndroid();
                if (!force) {
                    if (lowMem) {
                        if (now - t.lastPublishAt < 1_500L) return;
                    } else if (size == t.snapshotCount && now - t.lastPublishAt < 1_500L) {
                        return;
                    }
                }
                t.snapshotCount = size;
                t.lastPublishAt = now;
                JSONArray arr = new JSONArray();
                for (JSONObject v : merged.values()) arr.put(v);
                t.snapshot = arr.toString();
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 建一个后台搜索任务，立刻返回 taskId。
     *
     * <p>任务跑在 {@link SEARCH_POOL} 上而不是请求线程里 —— 这正是"不占请求池"的关键。
     */
    private static String startSearchTask(String body) {
        pruneSearchTasks();
        String id = Long.toString(System.currentTimeMillis(), 36)
                + Integer.toString(java.util.concurrent.ThreadLocalRandom.current().nextInt(1 << 20), 36);
        String wd = "";
        try {
            wd = new JSONObject(body).optString("wd", "");
        } catch (Throwable ignored) {
        }
        final SearchTask task = new SearchTask(id, wd, core.Trace.currentTraceId());
        SEARCH_TASKS.put(id, task);
        final String payload = body;
        /*
         * ★ 编排线程必须独立，不能跑在 SEARCH_POOL 上。
         *
         * 踩过（实测极米 Z6X Pro：连续两次全量搜索后网关彻底不响应）：
         * searchAll 内部会往 SEARCH_POOL 提交全部源的任务，而它自己又跑在 SEARCH_POOL 上 ——
         * 这是"池中任务等待同池任务"的线程饥饿。SEARCH_POOL 在 4 核设备上只有 8 个线程
         * （cores*2），一个搜索任务占 1 个去等另外 270 个任务，再叠上并发搜索，
         * 池很快被"等待者"填满，提交被 AbortPolicy 拒掉，而等待者永远等不到完成。
         * 表现：进程活着、端口连不上、/api/health 超时。
         *
         * 用独立的单线程调度器：它只负责"启动一次 searchAll 并写回状态"，
         * 真正的并发仍然由 SEARCH_POOL 承担，两者职责分开。
         */
        SEARCH_ORCH.execute(() -> {
            long t0 = System.currentTimeMillis();
            try {
                searchAll(payload, task);
            } catch (Throwable t) {
                task.error = String.valueOf(t);
            } finally {
                LAST_SEARCH_MS = System.currentTimeMillis() - t0;
                // 无论正常结束还是抛异常都要置 done，否则前端永远轮询下去
                task.done = true;
                task.finishedAt = System.currentTimeMillis();
            }
        });
        return taskJson(task, false);
    }

    private static String searchAll(String body) throws Exception {
        return searchAll(body, null);
    }

    /** 所有 searchAll 入口共用的收尾：异常路径也要关掉本轮临时池。 */
    private static String searchAll(String body, SearchTask task) throws Exception {
        try {
            return searchAllInner(body, task);
        } finally {
            closeTemporarySearchPool();
        }
    }

    /**
     * @param task 非 null 时把聚合进度实时写进它（轮询端点读这个）
     */
    private static String searchAllInner(String body, SearchTask task) throws Exception {
        JSONObject req = body == null || body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
        String wd = req.optString("wd", "");
        if (wd.isEmpty()) return "{\"groups\":[]}";
        SEARCH_ROUNDS.incrementAndGet();
        int skippedDegraded = 0;
        /*
         * 噪音词表：用户自行维护（设置 → 搜索与源），命中即从聚合结果里剔除。
         *
         * <p>为什么每轮只读一次：policy.json 是本地文件，但每条结果都读盘会
         * 把这个方法变成 I/O 密集 —— 270 个源、上千条结果时差异明显。搜索是
         * 秒级操作，改完词表下一轮生效完全够用。
         *
         * <p>为什么不删掉前端 searchRank.ts 的 UGC_RE 而只留这个：那个在
         * **前端只做降权**（"解说"排后面但仍然可见），因为有人就是找解说合集；
         * 这里是**用户主动开启**的硬过滤。两者目的不同，不能互相替代。
         */
        java.util.List<String> noiseWords = noiseWords();
        /*
         * 词表的两种作用方式（设置页可选）：
         *   filter —— 命中即从聚合结果里剔除（默认，用户提需求时的原意）
         *   rank   —— 保留但排到最后，用户偶尔想看解说时不必反复改词表
         * 为什么要给这个开关：有人把"解说"当噪音、有人偶尔就想看解说合集。
         * 强制二选一都不对，而"改词表开关"太粗暴（词表内容会丢）。
         */
        boolean noiseFilterMode = !"rank".equals(noiseMode());
        java.util.concurrent.atomic.AtomicInteger noiseHit =
                new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.atomic.AtomicInteger noiseMarked =
                new java.util.concurrent.atomic.AtomicInteger(0);

        List<String> targets = new ArrayList<>();
        JSONArray reqSites = req.optJSONArray("sites");
        if (reqSites != null) {
            for (int i = 0; i < reqSites.length(); i++) targets.add(reqSites.optString(i));
            // 显式点名隐私源也不行：锁定期间它等于不存在（前端下拉里本来也没有）。
            removeHiddenSites(targets);
        } else {
            // 在 SITES 上同步地做一次快照，再遍历快照。
            // 导入配置会在另一线程 clear+put 整张表，直接遍历 keySet 会撞
            // ConcurrentModificationException，表现为"搜索偶发 500"。
            targets.addAll(siteKeys());
            // 隐私源在锁定期间不参与聚合搜索；必须放在 alive 回补之前，
            // 否则源被大量跳过时 sortByScore 会把它们又捞回来。
            removeHiddenSites(targets);
            /*
             * 只跳过两种：手动停用、环境不支持（配置缺失 / 运行时没接）。
             * 见 HealthRoutes.isSkipped 的说明 —— "自动降级 30 分钟"已删除。
             */
            List<String> alive = new ArrayList<>();
            int skipped = 0;
            /*
             * ★ 不按"源的类型"跳过任何站点。
             *
             * 早先这里有一段"脚本运行时不可用 → 整类跳过 227 个脚本源"的逻辑，
             * 已删除。理由（2026-10-30 复核）：
             *   - 跳过是对用户可见的功能损失，运行时恢复后也发现不了
             *   - 上游影视仓的做法是**只排序、永不跳过**（SiteHealthStore
             *     的 skip() 只排除空 key 与推送站）
             *   - 真正要治的是"慢源占满并发槽"，那由 callScriptRuntime 的
             *     熔断机制解决：运行时挂了就把超时压到 1 秒快速失败，
             *     源仍参与每一轮，恢复后第一次调用即可自证可用
             */
            /*
             * 硬阈值：连续 2 次超时的源本轮不提交。
             *
             * 与 isSiteSkipped 的区别：
             *   - isSiteSkipped = "永远不该搜"（用户停用 / 环境不支持）
             *   - isTimeoutSkipped = "现在搜它只是白占 8 秒并发槽"
             *
             * 实测背景（OECT）：TingBook 卡 76 秒、Tvyb 卡 31 秒，
             * 健康分排序只能让它们排到末尾，但 270 个源 ÷ 12 并发意味着
             * 排最后也照样会被提交 —— 整轮被拖到 20 秒。
             *
             * 不设时间窗：任意一次非超时结果立刻清零（见 recordTimeout），
             * 所以不存在"被跳过很久"的问题。
             */
            int timeoutSkipped = 0;
            /*
             * ★ 运行时挂了 → 整类刨除脚本源。
             *
             * 所有 .js 源共用同一个 drpy 运行时，属同一故障域：运行时不可用时
             * 226 个源一个都不可能成功，继续提交只是把并发槽一个个喂给
             * 1~8 秒超时。实测（2026-10-30 OECT）：不刨除时整轮 23~30 秒
             * 且撞满总预算，jar 源的 36 条结果被 226 个必败源拖住。
             *
             * 只影响**本轮**：探测结果缓存 15 秒，运行时恢复后下一次
             * 探测通过就立刻恢复参与，不需要重启。
             */
            final boolean rtUsable = scriptRuntimeUsable();
            int rtSkipped = 0;
            /*
             * 已确认失效的源（累计失败多、近期没成功过）。
             *
             * 见 HealthRoutes.isFailedSkipped 的说明：OECT 上近百个 drpy 源
             * 指向已关停的站点，drpy 每次 `fetch failed`。它们既不超时
             * （timeoutStreak 不涨）、也不是 unsupported（配置合法），
             * 旧逻辑一个都拦不住，每轮各烧 3~6 秒。
             */
            int failedSkipped = 0;
            int slowEmptySkipped = 0;
            for (String s : targets) {
                if (isSiteSkipped(s)) {
                    skipped++;
                    continue;
                }
                if (!rtUsable && isScriptApi(apiOf(s))) {
                    rtSkipped++;
                    continue;
                }
                if (routes.HealthRoutes.isFailedSkipped(s)) {
                    failedSkipped++;
                    continue;
                }
                if (routes.HealthRoutes.isTimeoutSkipped(s)) {
                    timeoutSkipped++;
                    continue;
                }
                /*
                 * 慢且空（结构性慢源 Gulu 这类）：连续 3 次跑满预算还是空，
                 * 临时不提交。否则每轮都要为它等 10 秒，而它什么也不给。
                 * 有内容或快速返回会清零，TTL 到期自动再试一次。
                 */
                if (routes.HealthRoutes.isSlowEmptySkipped(s)) {
                    slowEmptySkipped++;
                    continue;
                }
                alive.add(s);
            }
            if (rtSkipped > 0) {
                core.LogBuffer.warn("search",
                        "jsRuntime 不可用，本轮跳过 " + rtSkipped + " 个脚本源（jar 源照常搜）");
                System.err.println("[search] jsRuntime DOWN, skip " + rtSkipped + " script sites");
            }
            if (failedSkipped > 0) {
                core.LogBuffer.info("search", "跳过 " + failedSkipped
                        + " 个已失效源（累计失败多且 30 分钟内无成功，60 秒后自动重试）");
                System.err.println("[search] skip " + failedSkipped + " failed sites");
            }
            if (timeoutSkipped > 0) {
                core.LogBuffer.info("search",
                        "跳过 " + timeoutSkipped + " 个连续超时源（下轮有成功即恢复）");
                System.err.println("[search] skip " + timeoutSkipped + " timeout sites");
            }
            if (slowEmptySkipped > 0) {
                SEARCH_SLOW_EMPTY_SKIPPED.addAndGet(slowEmptySkipped);
                core.LogBuffer.info("search",
                        "跳过 " + slowEmptySkipped + " 个慢空源（连续 3 次跑满预算无结果，"
                                + "5 分钟起退避；有内容即恢复）");
                System.err.println("[search] skip " + slowEmptySkipped + " slow-empty sites");
            }
            if (!alive.isEmpty()) {
                /*
                 * ★ 保底：跳过之后至少留 MIN_ALIVE_SITES 个源。
                 *
                 * 失效判据是"累计失败"，配置刚导入、源站集体抽风、
                 * 或上次跑在错误网络下时，可能一次把所有源都判死 ——
                 * 那样搜索会稳定返回 0 条，看起来像"功能坏了"。
                 * 保留一批可搜的源，宁可慢一点也不能没结果。
                 *
                 * 保留策略：按健康分取最高的那批（sorted 里排名靠前的），
                 * 而不是随机 —— 它们的成功率历史上更高。
                 */
                if (alive.size() < MIN_ALIVE_SITES) {
                    int need = MIN_ALIVE_SITES - alive.size();
                    java.util.List<String> sortedAll = routes.HealthRoutes.sortByScore(targets);
                    for (String s : sortedAll) {
                        if (need <= 0) break;
                        if (alive.contains(s)) continue;
                        alive.add(s);
                        need--;
                    }
                    core.LogBuffer.info("search",
                            "跳过过多源，回补 " + (MIN_ALIVE_SITES - need) + " 个参与保证有结果");
                }
                targets = alive;
                skippedDegraded = skipped;
            }
            /*
             * ★ 排序有两条优先级，健康分只是其中一条。
             *
             * 第一条（硬优先）：**jar 源一律排在脚本源前面**。
             *
             * 为什么这是硬优先而不是交给健康分：jar 源是本地代码，延迟
             * 由目标站决定（实测 0.2~3s）；脚本源要多跳一次运行时
             * （我们→运行时→目标站），运行时一忙就整段卡住。两者**下限不同**，
             * 混在一起排会让运行时故障时快源也被压在后面。
             *
             * 实测背景（OECT）：270 站里 226 个是脚本源，运行时卡死时
             * 12 个并发槽全被它们占满，44 个 jar 源一个都轮不上 →
             * 第一轮 returned=45、第二轮起 0。把 jar 提到前面后，
             * 首屏必先是 jar 源的结果。
             *
             * 第二条：同类型内部按健康分排（历史上更可靠、更快的在前）。
             * 这与影视仓 SiteHealthStore.sortSites 同语义。
             *
             * 注意：排序只影响提交顺序，CompletionService 仍按完成顺序聚合，
             * 所以它真正的作用是"让好源更快进入并发窗口"——不改变结果集。
             */
            targets = sortJarFirstThenScore(targets);
        }

        // 并发上限由前端「搜索线程」设置控制，避免同时打太多源被限流
        int threads = req.optInt("threads", 12);
        threads = Math.max(1, Math.min(32, threads));
        long searchStart = System.currentTimeMillis();

        Map<String, Future<String>> futures = new LinkedHashMap<>();
        // 完成顺序队列：谁先回来先聚合谁，避免按提交顺序串行等待，
        // 让快站的结果不必等前面慢站超时才能进结果。
        // 用 SEARCH_POOL 而不是 POOL：否则 270 个任务排在 12 个线程后面，
        // 慢源占满线程就等于整次搜索白跑（见 SEARCH_POOL 的注释）。
        /*
         * ★ 用"按堆大小定容的固定池"而不是 cached 池 + 信号量。
         *
         * 踩过（实测极米 Z6X Pro / Android 9 / armeabi-v7a / 堆上限 192MB）：
         * 原来 cached 池会把 44 个任务各建一个线程，全部阻塞在 gate.acquire()
         * 上 —— 44 个线程 × 每次搜索，连续搜几次就顶到进程内存上限，
         * 然后被极米的 xgimi_reclaimservice 杀掉（进程消失、端口关闭、无堆栈）。
         *
         * 固定池的语义正好是我们要的：**线程数封顶、其余任务在队列里等**，
         * 不会为了"排队"额外创建线程。慢源占着线程时，快源排在后面照样能跑
         * （队列是 FIFO，而源已按健康分排过序，好源在前）。
         */
        /*
         * ★ 并发上限必须按 **Dalvik 真实增长上限** 算，不能按 maxMemory()。
         *
         * 踩过（2026-10-29 实测极米 Z6X Pro / Android 9 / armeabi-v7a / zygote32）：
         * 两台设备装同一个 APK、导入逐字节相同的 270 站配置 —— MuMu（x86_64）
         * 6.3s 出 10 个源，投影仪却在首次搜索结果刚回来的瞬间被 SIGABRT 杀掉。
         * tombstone 固定是：
         *   `HeapTaskDaemon` → `ConcurrentCopying::MarkNonMoving`
         *   → `Verification::LogHeapCorruption` → `abort`
         * 即 32 位 ART 的并发拷贝 GC 在标记阶段发现对象图不一致。
         *
         * 触发条件是"堆压迫下的 GC"，而压迫来源正是这里的并发数：本类
         * `android:largeHeap="true"`，`Runtime.maxMemory()` 因此返回 **512MB**，
         * 按"每源 4MB、用 1/3"算出 memBound=42，前端传的 12 就原样通过。
         * 但 ART 实际按 `dalvik.vm.heapgrowthlimit=192MB` 起步增长，
         * 12 路并发（每路 OkHttp 连接 + JSON 解析 + spider 对象）很快把
         * region space 顶到 growth limit，ART 于是开始
         * `VMRuntime.clampGrowthLimit` 式收缩 → 连续 GC → 命中该 bug。
         *
         * MuMu 是 64 位、region space 4GB 起，同样的并发远够不到压力线，
         * 所以从来没暴露 —— 这就是"同配置同版本，只有投影仪崩"的全部原因。
         *
         * 因此取两者**较小值**做预算：有 growthlimit 时按它算，取不到
         * （JVM/PC 插件）才退回 maxMemory。
         */
        long heapLimitMB = dalvikHeapLimitMB();
        long budgetBytes = heapLimitMB > 0
                ? heapLimitMB * 1024L * 1024L
                : Runtime.getRuntime().maxMemory();
        // 每个源按 4MB 估，只用预算的 1/3 给"同时跑"，其余留给 UI/缓存/其他请求
        int memBound = (int) Math.max(2, (budgetBytes / 3) / (4L * 1024 * 1024));
        /*
         * ★ 并发上限只在「32 位 Android」上生效，别让正常设备也被压。
         *
         * 这是一条设备能力边界，不是性能策略：
         *   - JVM（PC 插件）：取不到 dalvik 属性，完全不进来
         *   - 64 位 Android（MuMu / 现代盒子）：region space 从 4GB 起，
         *     实测 12 并发 5/5 稳定，没有任何理由压它的并发
         *   - 32 位 Android：实测 6 源稳定 / 10 源第 2 轮必崩，
         *     压到 6 才有可用性（否则整个进程被打死，一个源都拿不到）
         */
        // is32BitAndroid()：is32Bit() 在 ART 上恒 false，判据从未生效（与串行/节流同源 bug）
        final boolean lowMemDevice = dalvikHeapLimitMB() > 0 && is32BitAndroid();
        if (lowMemDevice) {
            memBound = Math.min(memBound, 6);
        }
        /*
         * ★ 用户显式设置优先，memBound 只作兜底。
         *
         * 设置页「搜索线程」有 4/8/12/16/24 五档，默认 12（prefs.searchThreads），
         * 每次搜索都会带上来。早先这里无条件 `min(threads, memBound)`，
         * 等于把用户的选择悄悄改掉 —— 实测 MuMu 上选 24 实际只跑 16
         * （192MB/3/4MB=16），界面上看不出差别，用户只会觉得"选了没用"。
         *
         * 规则改成：
         *   1. 请求里带了 threads（>0）→ **完全按用户的**
         *   2. 没带 → 用 memBound 兜底（防止老客户端不带参数时按默认 12 冲大设备）
         *   3. 32 位 Android 例外：设备能力上限 6 优先于用户设置，
         *      但通过 searchConcurrencyCapped 暴露"被压低了"，让设置页能提示
         */
        final boolean userSet = req.has("threads") && req.optInt("threads", 0) > 0;
        int effThreads;
        if (userSet && !lowMemDevice) {
            effThreads = Math.max(1, Math.min(64, threads));
        } else {
            effThreads = Math.max(2, Math.min(threads, memBound));
        }
        /*
         * ★ 32 位 Android 聚合搜索必须串行（2026-11-05 真机定论）。
         *
         * 踩过：之前把串行挂在 lowMemDevice 下，而它依赖 is32Bit() 的
         * `sun.arch.data.model` —— ART 上取不到 → 开关从未生效，于是
         * "串行也崩"的结论是错的。
         *
         * 真串行（effThreads=1）实测：8 站聚合 **返回真实结果、网关不崩**；
         * 而 6 并发 1~2 秒必 SIGABRT。这和历史数据吻合（6 源稳、10 源崩）。
         * 64 位/PC 完全不受影响；搜索预算会让串行在 8~10 秒内返回部分结果。
         */
        /*
         * `debug.tv.noserial=1` 可临时取消 32 位强制串行（真机 A/B 用）。
         * 背景：Fongmi 在同一台机上并发搜多站、几秒出结果且不崩；我们是串行、
         * 10~18 秒。要判断"串行是不是必需的"，只能同一台机现场对比。
         */
        if ((is32BitAndroid() && !boolProp("debug.tv.noserial"))
                || boolProp("debug.tv.serial")) {
            effThreads = 1;
            core.LogBuffer.info("search", "32 位串行模式：本轮并发=1");
        }
        searchConcurrencyHook = effThreads;
        searchConcurrencyCapped = lowMemDevice && userSet && threads > effThreads;
        // 超时池上限跟随本轮并发（effThreads + 8），避免慢源无限占线程
        alignSiteTimeoutPool(effThreads);
        /*
         * ★ 进程级共享池：线程永久复用（与上游 Fongmi 的 Task.largeExecutor 同形态）。
         *
         * 早先"每轮新建池"是为了躲开跨轮残留，但那牺牲了线程复用，
         * 而且治的是症状 —— 真正的病根是 227 个不可用的脚本源各占 5~30 秒
         * （见 targets 过滤处的 jsRuntime 预检）。预检把这些源在本轮直接排除后，
         * 残留量降到"最多几个真的慢源"，共享池完全够用。
         *
         * ★ core 必须等于 max。ThreadPoolExecutor 的语义是：线程数到 core 后
         * 任务先入无界队列、队列不满就不扩到 max —— 所以 core 写小数会让
         * 池永远只有那么多线程（踩过：core=2 把 12 并发压成 2）。
         *
         * 超出 effThreads 的并发由下面的信号量 gate 控制：任务照常提交、
         * 但真正同时跑的数量被压到 effThreads，其余在 gate 上排队（不占连接）。
         */
        java.util.concurrent.ExecutorService searchPool = sharedSearchPool(effThreads);
        /*
         * ★ 新一轮开始：先把旧轮的残留任务从队列里扔掉。
         *
         * 为什么必须在这里做，而不是只在旧轮收尾时做：
         * 旧轮的收尾可能**还没执行到**（它可能正卡在 poll 等某个慢源），
         * 此时队列里压着它提交的几十上百个任务。新轮若直接 submit，
         * 新任务只能排在它们后面 —— 12 个线程先跑完旧的慢源，
         * 新一轮在自己的预算内一个都轮不到（这就是 OECT"第 2 次搜索 0 条"）。
         *
         * 这里 drain 的是**旧轮遗留**（新轮自己的任务还没提交），
         * 所以清空队列是安全的：那些任务属于已被 SEARCH_EPOCH 作废的轮次。
         */
        try {
            if (searchPool instanceof java.util.concurrent.ThreadPoolExecutor) {
                java.util.List<Runnable> stale = new ArrayList<>();
                ((java.util.concurrent.ThreadPoolExecutor) searchPool).getQueue().drainTo(stale);
                if (!stale.isEmpty()) {
                    core.LogBuffer.info("search", "新一轮清掉旧轮遗留 " + stale.size() + " 个排队任务");
                }
            }
        } catch (Throwable ignored) {
        }
        java.util.concurrent.CompletionService<String> done =
                new java.util.concurrent.ExecutorCompletionService<>(searchPool);
        Map<Future<String>, String> futureToSite = new HashMap<>();
        /*
         * 强制刷新：跳过结果缓存（仍会写回）。
         * 前端「重新搜索」按钮用它；默认走缓存。
         */
        final boolean forceRefresh = req.optBoolean("refresh", false);
        /** 本轮命中缓存的源数量（诊断用）。 */
        int cacheHits = 0;
        /** 命中缓存的源及其原始 JSON，等 merged 建好后统一并入。 */
        final Map<String, String> cachePending = new LinkedHashMap<>();
        /*
         * ★ 并发闸门：真正限制"同时跑几个源"的是它，不是池大小。
         *
         * 共享池的 max 是 32（进程级），而本轮只想跑 effThreads 个。
         * 270 个源一次 submit 的话，池会一路扩到 32 —— 32 位设备上就是
         * 32 份 OkHttp 连接 + JSON 解析同时在堆里活着，正是 GC 压迫的来源。
         * 用信号量把"真正在跑"的数量压到 effThreads，其余在线程池队列里等，
         * 不占线程、不占连接。
         *
         * 与 Fongmi 的对应关系：它的 largeExecutor 固定 20 线程，
         * 靠"线程数=并发数"天然限流；我们共享池要能服务不同设备，
         * 所以用信号量把并发独立出来控制。
         */
        final java.util.concurrent.Semaphore gate =
                new java.util.concurrent.Semaphore(effThreads, true);
        /*
         * ★ 本轮代号。聚合循环每轮都检查它，被新一轮取代就立刻退出。
         *
         * 对齐上游：旧轮结果一律作废，避免"连点两次搜索，两个轮次的结果
         * 交错写进同一个 merged 表"。
         */
        final int myEpoch = SEARCH_EPOCH.incrementAndGet();
        /*
         * ★ 并发上限要按"设备堆大小"再压一层，不能只信前端传的 threads。
         *
         * 踩过（实测极米 Z6X Pro / Android 9 / armeabi-v7a）：
         * `dalvik.vm.heapgrowthlimit` 只有 **192MB**，而 44 个源同时跑时
         * 每个源要 2~5MB（OkHttp 连接 + JSON 解析 + spider 对象），
         * 合计 88~220MB 直接顶到堆上限 → OOM → 极米的 `xgimi_reclaimservice`
         * 把进程干掉。表现是"进程直接消失、端口关闭、拿不到任何堆栈"
         * （docs/28 §10.1 记了两轮的那个现象）。
         *
         * MuMu 上从没暴露是因为它内存 6GB、堆上限更高，同样的并发吃得下。
         *
         * 用 `Runtime.maxMemory()` 反推安全的并发数：每个源按 4MB 估，
         * 只用堆的 1/4 留给"同时跑"的部分（其余留给 UI、缓存、其他请求）。
         */
        /*
         * ★ 冷源（未命中缓存）必须排在最前面提交。
         *
         * 踩过（2026-10-30 用户报的场景）：搜「我不是大师」中途改搜「庆余年」，
         * 回头再搜「我不是大师」时 80% 命中缓存 → mostlyCached 立刻成立 →
         * 聚合循环几乎马上 break → **剩下 20% 的冷源任务还在池里排队就被
         * drainTo 扔掉了**。结果每次都是同样的 80% 命中、同样的 20% 缺失，
         * 那 20% 永远补不上，用户只能点强刷。
         *
         * 把冷源提到最前面，它们就能在 break 之前跑完并写进缓存，
         * 下一轮命中率自然往上爬（80% → 95% → 全中）。
         *
         * 为什么不"延后 break"：那会让每次搜索都为 2 个 30 秒的慢源等满
         * 预算，把 263 个已到手的结果一起拖住 —— 正是要避免的。
         * 让冷源先跑，是"既快又能自愈"的唯一组合。
         */
        // 冷热分桶已查过一次缓存，提交循环复用命中值，避免每站两次 synchronized 查询。
        java.util.Map<String, String> cacheHitValues = new java.util.HashMap<>();
        {
            /*
             * ★ 分桶顺序必须是"先 jar，后冷热"，不能反过来。
             *
             * 踩过（2026-10-30 OECT 实测）：这层重排是在
             * sortJarFirstThenScore **之后**做的二次分桶，于是它把
             * "jar 优先"整个覆盖掉了 —— 实测 cold=254 warm=11，
             * 而 jar 源只有 44 个，意味着 254 个冷源里绝大部分是 drpy，
             * 重排后它们全部排到 jar 前面，12 个并发槽被 227 个
             * fetch failed 的 drpy 源占满，jar 源排队等 8 秒超时。
             * 表现就是"明明有 jar 优先，却还是被 drpy 占满"。
             *
             * 现在按 (isScript, 是否命中缓存) 两级排序：
             *   第一级 jar 源整体在前，第二级才在各自内部把冷源提前。
             * 这样既能保证 jar 先跑，又保留"冷源优先预热缓存"的自愈。
             */
            java.util.List<String> coldJar = new ArrayList<>();
            java.util.List<String> warmJar = new ArrayList<>();
            java.util.List<String> coldScript = new ArrayList<>();
            java.util.List<String> warmScript = new ArrayList<>();
            for (String s : targets) {
                String cached = forceRefresh ? null : core.SearchCache.get(s, wd, "1");
                if (cached != null) cacheHitValues.put(s, cached);
                boolean hit = cached != null;
                boolean script = isScriptApi(apiOf(s));
                if (script) {
                    if (hit) warmScript.add(s); else coldScript.add(s);
                } else {
                    if (hit) warmJar.add(s); else coldJar.add(s);
                }
            }
            if (!warmJar.isEmpty() || !warmScript.isEmpty()) {
                int coldN = coldJar.size() + coldScript.size();
                java.util.List<String> ordered = new ArrayList<>(targets.size());
                ordered.addAll(coldJar);
                ordered.addAll(warmJar);
                ordered.addAll(coldScript);
                ordered.addAll(warmScript);
                targets = ordered;
                core.LogBuffer.info("search", "冷热重排：冷源 " + coldN
                        + " 个优先（jar 仍整体在前），命中缓存 "
                        + (warmJar.size() + warmScript.size()) + " 个排后");
                System.err.println("[search] 冷热重排 cold=" + coldN
                        + " warm=" + (warmJar.size() + warmScript.size())
                        + " jar=" + (coldJar.size() + warmJar.size())
                        + " script=" + (coldScript.size() + warmScript.size()));
            }
        }
        for (String s : targets) {
            /*
             * ★ 结果缓存命中 → 直接并入结果，不提交任务。
             *
             * 为什么不能在 submit 之后靠 poll 收：聚合循环是"一次 poll 一个
             * 已完成任务"的模型，而提前收尾（break）会跳过尚未 poll 的那些。
             * 实测踩过：263 个命中却只聚合出 17 条，就是因为 break 时还有
             * 200 多个缓存结果排在 CompletionService 队列里没被取出。
             *
             * 直接写 merged 没有这个问题：结果当场就位，remaining/futures
             * 都不包含它，收尾逻辑自然不受影响。
             */
            if (!forceRefresh) {
                String cached = cacheHitValues.get(s);
                if (cached != null) {
                    /*
                     * 先攒着，等 merged 建好后再统一并入（见下面的 cachePending）。
                     * 这里不能直接 merge：merged 要到提交循环之后才声明，
                     * 而缓存命中发生在提交循环内部。
                     */
                    cachePending.put(s, cached);
                    cacheHits++;
                    continue;
                }
            }
            Future<String> f;
            /*
             * 慢源分流（2026-11-29）：历史耗时超出默认预算的源走独立小池 +
             * 独立闸门 + 自适应预算，不再和快源抢主流槽。
             *
             * 判据来自 HealthRoutes.budgetFor（成功耗时 EMA × 2，夹在
             * [默认预算, 20s]）。没有历史样本的新源一律按普通源处理 ——
             * 先跑一轮拿到样本，第二轮才可能进慢通道。
             *
             * 为什么区分 gate：慢源若还用主信号量，就占掉快源的并发位，
             * 分流等于没做（实测这类源一旦参与就是每轮 8~12 秒）。
             */
            final boolean slowSite = routes.HealthRoutes.isSlowSite(s, SEARCH_SITE_TIMEOUT_MS);
            final long siteBudget = routes.HealthRoutes.budgetFor(s, SEARCH_SITE_TIMEOUT_MS);
            final java.util.concurrent.Semaphore siteGate = slowSite ? SEARCH_SLOW_GATE : gate;
            try {
                f = done.submit(() -> {
                    boolean acquired = false;
                    boolean running = false;
                    SEARCH_INFLIGHT.incrementAndGet();
                    try {
                        try {
                            /*
                             * ★ 有界获取，不能无限等（2026-12-01 OECT 死锁实测）。
                             *
                             * 慢源闸门只有 3 个许可，且历史 bug 里释放的是**主闸门**，
                             * 三个许可被永久泄漏后，后续慢源任务在 acquire 上永久阻塞；
                             * 共享池工作线程一个个被占满，整轮搜索 0 条、后续搜索也 0 条，
                             * 只能重启后端（jstack 实测 8 个 tv-search 全卡在这里）。
                             * 现在：许可等不到就放弃这个源，绝不让一个源拖死整池。
                             */
                            acquired = siteGate.tryAcquire(
                                    Math.max(2_000L, siteBudget),
                                    java.util.concurrent.TimeUnit.MILLISECONDS);
                            if (!acquired) return "";
                            SEARCH_RUNNING.incrementAndGet();
                            running = true;
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            return "";
                        }
                        long t0 = System.currentTimeMillis();
                        try {
                            /*
                             * ★ jar 源必须有单源硬超时。
                             *
                             * 踩过（2026-10-30 OECT 实测）：删掉两段式执行之后，
                             * `SEARCH_SITE_TIMEOUT_MS` 变成了"只有定义没有使用"，
                             * 于是 jar 源完全没有超时保护 —— 实测 Tvyb / TingBook
                             * 各卡 **96 秒**（它们的 HTTP 超时在 jar 内部，
                             * 我们改不了）。12 个并发槽被这类源各占 96 秒，
                             * 整轮预算 30 秒内一个都出不来 → 返回 0 条。
                             *
                             * 恢复"池线程 + 超时池掐表"的两段式：
                             *   searchPool 线程 ──submit──> SITE_TIMEOUT_POOL 线程（跑 spider）
                             *        └── inner.get(8s) 掐表
                             *
                             * 已知限制（-javaagent 实测确认，2026-10-30）：
                             * `cancel(true)` 对卡在 socket.read() 的 OkHttp **无效**。
                             * 在 `okhttp3.RealCall.execute()` 上插桩观测到：
                             * 外层 8 秒超时之后仍有 11~20 个 Call 活着，
                             * 最长到 **36 秒**才结束，且 `canceled=false`。
                             * 根因是 `java.net.Socket` 的阻塞读不检查中断标志。
                             *
                             * 所以真正兜住并发的是超时池的**冗余容量**，不是 cancel：
                             * 池大小 = effThreads + 8（见 alignSiteTimeoutPool），
                             * 那 8 个位置专门容留"已放弃但还没退出的残骸"。
                             * 同一批插桩还证明 `RealCall.execute` 覆盖了所有
                             * jar 源的网络调用（44 个源 → 25 个类 → 96 次调用），
                             * 不存在绕过 OkHttp 的路径，所以没有别的可取消点。
                             */
                            java.util.concurrent.Future<String> inner;
                            try {
                                /* 慢源走独立小池：它自己就要跑 9~12 秒，放主池只会被 8 秒砍掉 */
                                inner = (slowSite ? SEARCH_SLOW_POOL : SITE_TIMEOUT_POOL)
                                        .submit(() -> call(s, "search",
                                                new JSONObject().put("wd", wd).put("pg", "1").toString()));
                            } catch (java.util.concurrent.RejectedExecutionException rex) {
                                return "";
                            }
                            try {
                                String got = inner.get(siteBudget,
                                        java.util.concurrent.TimeUnit.MILLISECONDS);
                                // 正常返回（无论有没有结果）：清掉超时计数，
                                // 源站恢复后能立刻回到正常轮次
                                routes.HealthRoutes.recordTimeout(s, false);
                                /*
                                 * ★ 缓存写在**worker 里**，不写在聚合循环里。
                                 *
                                 * 踩过（2026-10-30 用户提出的场景）：搜「我不是大师」
                                 * 跑到 4~5 秒时用户改搜「庆余年」，第一轮被 epoch 作废、
                                 * 聚合循环 break；等用户再搜回「我不是大师」，只有
                                 * **已经进过聚合循环**的那些源有缓存，晚到的都没缓存。
                                 *
                                 * 更糟的是 mostlyCached 快速收尾：命中 ≥80% 就直接
                                 * break，剩下那些源的任务在池里跑完却没人 poll →
                                 * 永远不写缓存。于是每次都是同样的 80% 命中 + 20%
                                 * 真跑，**那 20% 永远补不上**，只能靠强刷。
                                 *
                                 * 写在这里就与"是否被 poll"解耦：任务一旦真的拿到
                                 * spider 的返回就落缓存，无论聚合循环收得早还是晚。
                                 * 空串不缓存（那是超时/异常的返回值，不是源站的真实答复，
                                 * 缓存了会在 3 分钟内让该源看起来一直"没结果"）。
                                 */
                                if (!got.isEmpty()) core.SearchCache.put(s, wd, "1", got);
                                if (task != null && !task.traceId.isEmpty()) {
                                    long cost = System.currentTimeMillis() - t0;
                                    core.TraceStore.addSpanTo(task.traceId, "search.site", s,
                                            true, null, t0 - task.startedAt, cost);
                                }
                                return got;
                            } catch (java.util.concurrent.TimeoutException te) {
                                // 放弃等待并尽量取消；取消不掉由 effThreads+8 的缓冲位兜住。
                                // 记一次超时：连续 2 次下一轮就不再提交这个源。
                                SEARCH_TIMEOUTS.incrementAndGet();
                                inner.cancel(true);
                                if (task != null && !task.traceId.isEmpty()) {
                                    core.TraceStore.addSpanTo(task.traceId, "search.site", s,
                                            false, "SEARCH_TIMEOUT", t0 - task.startedAt, siteBudget);
                                }
                                // 把"已经等了多久"交给健康记录：慢源靠它拿到第二轮预算
                                routes.HealthRoutes.recordTimeout(s, true, siteBudget);
                                return "";
                            } catch (Throwable t) {
                                inner.cancel(true);
                                // 非超时的异常不算"慢源"：清零计时器，让源站恢复时能回来
                                routes.HealthRoutes.recordTimeout(s, false);
                                if (task != null && !task.traceId.isEmpty()) {
                                    core.TraceStore.addSpanTo(task.traceId, "search.site", s,
                                            false, "SEARCH_THROW",
                                            t0 - task.startedAt, System.currentTimeMillis() - t0);
                                }
                                return "";
                            }
                        } catch (Throwable t) {
                            return "";
                        } finally {
                            long cost = System.currentTimeMillis() - t0;
                            // 只记慢站，正常站在 1s 内，全记会淹没日志
                            if (cost > 3_000L) System.err.println("[search] slow " + s + " " + cost + "ms");
                        }
                    } finally {
                        /*
                         * ★ 必须归还**用来申请的那个**闸门（siteGate）。
                         *
                         * 踩过（2026-12-01 OECT 实测）：这里原来写的是 gate.release()，
                         * 而 acquire 用的是慢源独立闸门 siteGate —— 慢源每跑一次，
                         * 慢闸门少一个许可、主闸门多一个。3 个慢源之后慢闸门归零，
                         * 后续慢源任务永久阻塞，把 8~12 个搜索工作线程全部占死，
                         * 整轮 0 条、以后每轮都 0 条，只能重启后端。
                         * 慢源分流（2026-11-29 1.3.4）引入，是本次「一直在搜索」的根因。
                         */
                        if (running) SEARCH_RUNNING.decrementAndGet();
                        if (acquired) siteGate.release();
                        SEARCH_INFLIGHT.decrementAndGet();
                    }
                });
            } catch (java.util.concurrent.RejectedExecutionException rex) {
                // 队列满了：这个源本轮不参与，不影响其他源
                System.err.println("[search] rejected " + s);
                continue;
            }
            futures.put(s, f);
            futureToSite.put(f, s);
        }

        // 按片名合并
        //
        // 【为什么必须有总超时】各 spider 内部没有统一的超时约束，实测有个别站会
        // 卡在 socket 读上几十秒不返回。原先用无参 get() 等，一个站卡住整个搜索就
        // 一直挂着（实测 90s 仍无响应）。这里改为共享一个总预算：到点就放弃还没
        // 回来的站，用已拿到的结果返回。放弃的只是慢站，不影响快站的聚合。
        long searchDeadline = System.currentTimeMillis() + SEARCH_TOTAL_TIMEOUT_MS;
        /*
         * 有 task 时直接往它的 map 里写：轮询端点读的就是这一份，
         * 于是"搜到一个源用户就能看到一个"。
         * 加锁粒度是**每次写一个 entry**，轮询那边同步读取，不会读到半个对象。
         */
        Map<String, JSONObject> merged = task == null ? new LinkedHashMap<>() : task.merged;
        /*
         * 把命中缓存的结果先并进来。
         *
         * 它们不进 futures/remaining，所以：
         *   - 不占线程池、不抢信号量
         *   - 提前收尾时不会丢（聚合循环只 poll futures 里的任务）
         * 实测踩过：改成走 done.submit 时，263 个命中只因提前 break
         * 就只聚合出 17 条。
         */
        for (Map.Entry<String, String> e : cachePending.entrySet()) {
            mergeOne(merged, e.getKey(), e.getValue(), wd, noiseWords,
                    noiseFilterMode, noiseHit, noiseMarked);
        }
        cachePending.clear();
        int remaining = futures.size();
        final int totalTargets = futures.size();
        int returned = 0;
        // 本轮脚本源的真实成败（用于运行时自适应降级，见下面的赋值处）
        int scriptTried = 0, scriptEmpty = 0;
        /*
         * 提交给池的脚本源总数 —— 已不再用于"跳过"，只作诊断输出。
         *
         * 排查"为什么这轮只跑了几十个源"时，这行能区分两种情况：
         * 配置里本来就只有这些源，还是脚本源被熔断压制了。
         */
        int scriptSubmitted = 0;
        for (String s : targets) {
            if (isScriptApi(apiOf(s))) scriptSubmitted++;
        }
        core.LogBuffer.info("search", "targets=" + targets.size() + " scriptSubmitted="
                + scriptSubmitted + " apiTable=" + apiSize()
                + " breaker=" + (scriptRuntimeBreakerOpen() ? "OPEN" : "closed")
                + " fails=" + scriptRuntimeFails());
        if (task != null) task.total = totalTargets;
        /*
         * 收尾等待预算：取"本站表里已知最慢源的历史耗时"，夹在 [MIN, 12s] 之间。
         *
         * ★ 为什么不能拍一个固定值：站表规模与源站快慢在不同形态下差一个量级
         *   （PC 插件 44 站、TV 270 站；Gz360 首轮 17.9s、次轮 0.8s）。
         *   固定值要么让所有搜索都慢，要么继续截掉慢源。
         *
         * ★ 为什么用"最慢"而不是平均：抖动的定义就是"偶尔某个源没进来"，
         *   平均值会被大量快源稀释，正好漏掉那个会抖的源。
         */
        long slowest = 0L;
        int slowCount = 0;
        for (String s : targets) {
            long c = routes.HealthRoutes.lastCost(s);
            // 只把"明显慢"的计入：正常源 0.1~1s，超过 2s 才算慢源（实测 Gz360 首轮 17.9s）
            if (c >= 2_000L) { slowCount++; slowest = Math.max(slowest, c); }
        }
        /*
         * 上限 10 秒而不是 12：实测 12 秒上限下，最长一次搜索花了 15.6 秒
         * （总预算 20s 内但体验已明显卡）。用户能接受的搜索等待大约在
         * 5~8 秒，超过就该用已有结果先给出来。
         *
         * 超过 10 秒的慢源本来就该被降级机制处理（连续 3 次失败 → 30 分钟跳过），
         * 不该让每次搜索都为它等满。
         */
        long waitBudget = Math.min(10_000L, Math.max(SEARCH_MIN_MS, slowest + SEARCH_IDLE_MS));
        if (slowCount > 0) {
            core.LogBuffer.info("search", "slowSites=" + slowCount + " slowest=" + slowest
                    + "ms waitBudget=" + waitBudget + "ms");
        }
        long lastProgress = System.currentTimeMillis();
        while (remaining-- > 0) {
            /*
             * ★ GC 闸门（`tv.gcgate=<MB>`，TV 端 32 位才设）：在**站点间隙**
             * 主动做一次 GC，而不是让 ART 在搜索风暴里自己触发。
             *
             * <p>依据（2026-11-05 真机 + AOSP pie heap.cc）：
             * <ul>
             *   <li>ART 下一次并发 GC 只等 {@code 128~512KB} 分配
             *       （kMin/kMaxConcurrentRemainingBytes），搜索时变成每秒数次；</li>
             *   <li>该机器 32 位 ART 的 {@code ConcurrentCopying} 有缺陷，
             *       <b>并发</b> GC 撞上就 {@code LogHeapCorruption} → SIGABRT；</li>
             *   <li>而"安静时刻"的显式 GC（boot 期 preGc）实测从未崩过。</li>
             * </ul>
             * 串行模式下这个循环就是唯一的搜索线程，在这里 GC 等于把
             * "随机时刻的并发 GC"换成"站点之间的可控 GC"。
             */
            gcGateTick();
            /*
             * ★ 被新一轮取代 → 立即退出。
             *
             * 用户连点两次搜索时，第一轮的聚合循环立刻停，把 CPU 与线程
             * 让给新一轮；它已产出的部分结果不再写进快照（快照属于旧 task，
             * 前端已经在读新 task 了）。
             */
            if (SEARCH_EPOCH.get() != myEpoch) {
                core.LogBuffer.info("search", "第 " + myEpoch + " 轮被新一轮取代，提前退出");
                break;
            }
            // 用户点了「停止搜索」：在站点间隙收尾，不再等剩余慢源
            if (task != null && task.cancelled) {
                core.LogBuffer.info("search", "用户停止搜索，提前收尾（已返回 " + returned + " 条）");
                break;
            }
            /*
             * ★ 全部已返回 → 立刻结束，不要再等一个空闲窗口。
             *
             * 踩过（实测数据）：18 个快源最慢 0.90s 全部返回，但聚合耗时稳定在
             * 4.2~5.0s。原因就是少了这一句——第 18 个源处理完后 remaining 已为 0，
             * 循环仍会再进一次，此时 mostReturned 成立、idleLeft 刚重置为 3500ms，
             * 于是白白 poll 等满 3.5 秒才退出。
             *
             * 3.5s ≈ 多出的一整个空闲窗口，对"全部源都很快"的常见情况是纯浪费。
             */
            if (returned >= totalTargets) break;
            long left = searchDeadline - System.currentTimeMillis();
            if (left <= 0) break;
            /*
             * 空闲提前收尾要三条同时成立，缺一条都会把慢源随机截掉（这就是抖动的来源）：
             *   1) 已经有结果 —— 一个都没有时收尾会把"刚开始还没回来"误判成"全挂"
             *   2) 已经跑满 SEARCH_MIN_MS —— 给首轮建连的慢源起步机会
             *   3) 多数站已返回 —— 剩下的确实是长尾，不是在排队
             *
             * ★ 第 3 条用"已返回比例"而不是绝对数：各形态的站表规模差很多
             *   （TV 270 个、PC 插件 44 个、降级过滤后实际参与的可能只有 26 个），
             *   用绝对数会在小站表上一开始就满足、在大站表上永远不满足。
             */
            /*
             * 全部真跑的源都已返回 → 立刻收尾，不等空闲窗口。
             *
             * 命中缓存的源不进 futures，所以 remaining/returned 只反映
             * 真实在跑的源；缓存结果已在 merged 里就位。
             */
            int pendingReal = totalTargets - returned;
            boolean noPendingReal = pendingReal <= 0;
            boolean longEnough = System.currentTimeMillis() - searchStart >= waitBudget;
            boolean mostReturned = totalTargets > 0 && returned * 10 >= totalTargets * 9;
            /*
             * ★ 绝大多数源命中缓存时，剩余的真源不值得等。
             *
             * 实测（2026-10-30）：同词第 3 次搜索 263 个命中、只剩 2 个真源，
             * 但那 2 个恰是 TingBook/Tvyb 这类卡 30 秒的 —— 为了等它们，
             * 263 个已到手的结果一起被拖到 8 秒。
             *
             * 判据用缓存命中比例 ≥80%：此时用户要的结果已经在手，
             * 少数慢源晚到也只会让首屏"多几条"，不值得让整页转 8 秒。
             * 命中比例低时（换新词、加了新源）仍按正常预算等。
             */
            boolean mostlyCached = totalTargets > 0 && cacheHits * 10 >= totalTargets * 8
                    && merged.size() > 0;
            if (merged.size() > 0 && (noPendingReal || mostlyCached || longEnough || mostReturned)) {
                long idleLeft = (noPendingReal || mostlyCached)
                        ? 0
                        : SEARCH_IDLE_MS - (System.currentTimeMillis() - lastProgress);
                if (idleLeft <= 0) break;
                left = Math.min(left, idleLeft);
            }
            Future<String> f;
            try {
                f = done.poll(left, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
            if (f == null) break;
            lastProgress = System.currentTimeMillis();
            returned++;
            if (task != null) {
                task.returned = returned;
                task.noiseFiltered = noiseHit.get();
                task.noiseDowngraded = noiseMarked.get();
            }
            String name = futureToSite.getOrDefault(f, "");
            String raw;
            try {
                raw = f.get();
            } catch (Exception ex) {
                continue;
            }
            /*
             * 统计脚本源的真实成败 —— 只用于日志诊断。
             *
             * 不再驱动"跳过"决策：熔断在 callScriptRuntime 内部按调用成败
             * 自己维护（recordScriptRuntime），这里只是把"这轮脚本源整体
             * 表现如何"记下来，方便排查。
             */
            if (isScriptApi(apiOf(name))) {
                scriptTried++;
                if (raw == null || raw.isEmpty()) scriptEmpty++;
            }
            /*
             * 缓存已在 worker 里写过了（见 SITE_TIMEOUT_POOL.submit 那段注释），
             * 这里只做聚合。**不要再在这里写一遍** —— 聚合循环会因
             * epoch 作废 / mostlyCached 提前 break 而漏掉晚到的源，
             * 写在这里就等于"只有被 poll 到的源才有缓存"。
             */
            if (raw == null || raw.isEmpty()) continue;
            mergeOne(merged, name, raw, wd, noiseWords,
                    noiseFilterMode, noiseHit, noiseMarked);
            /*
             * 每收一个源就发布一次快照（不可变 String，见 SearchTask.snapshot）。
             * 只在**聚合线程内部**构造，构造完一次性 volatile 赋值，
             * 轮询线程读到的永远是完整、自洽的一份。
             */
            if (task != null) publishSnapshot(task, merged);
        }

        /*
         * ★ 收尾：丢弃本轮还没开始的任务，但**不关闭池**。
         *
         * 共享池要留给下一轮复用，所以不能 shutdownNow。只把队列里
         * "本轮排队但没轮到"的任务摘掉即可：
         *   - 这些任务没开始跑，摘掉零副作用
         *   - 不摘的话它们会在池里继续跑，占用下一轮的线程预算
         *   - 正在跑的那几个（≤ effThreads）无法中断（OkHttp 不响应 interrupt），
         *     让它们自然结束：预检已经把 227 个必然超时的脚本源排除了，
         *     剩下的真慢源最多几个，对下一轮的影响可忽略
         *
         * 摘队列用 drainTo 而不是 clear：Future 已被 submit 返回，
         * 调用方（聚合循环）已经退出，这些 Future 不会再被读取。
         */
        try {
            java.util.List<Runnable> dropped = new ArrayList<>();
            if (searchPool instanceof java.util.concurrent.ThreadPoolExecutor) {
                ((java.util.concurrent.ThreadPoolExecutor) searchPool).getQueue().drainTo(dropped);
            }
            if (!dropped.isEmpty()) {
                core.LogBuffer.info("search", "收尾丢弃 " + dropped.size() + " 个未开始的源任务");
            }
        } catch (Throwable ignored) {
        }

        /*
         * 脚本源的整轮表现只记日志，**不做任何跳过/降级决策**。
         *
         * 熔断在调用层（callScriptRuntime → recordScriptRuntime）按单次成败
         * 自己维护，粒度更细、恢复更快：连续 3 次运行时故障即压超时，
         * 任意一次成功立刻恢复。这里只把汇总写进日志便于排查。
         */
        if (scriptSubmitted >= 5) {
            core.LogBuffer.info("search", "脚本源本轮：提交 " + scriptSubmitted
                    + "，回来 " + scriptTried + "，空 " + scriptEmpty
                    + "，熔断=" + (scriptRuntimeBreakerOpen() ? "OPEN" : "closed"));
        }

        JSONArray groups = new JSONArray();
        synchronized (merged) {
            for (JSONObject v : merged.values()) groups.put(v);
        }
        System.err.println("[search] wd=" + wd + " sites=" + futures.size()
                + " groups=" + groups.length()
                + " cacheHits=" + cacheHits
                + " elapsed=" + (System.currentTimeMillis() - searchStart) + "ms");
        core.LogBuffer.info("search", "wd=" + wd + " 源=" + futures.size()
                + " 缓存命中=" + cacheHits + " 条目=" + groups.length()
                + " 耗时=" + (System.currentTimeMillis() - searchStart) + "ms");
        if (task != null) {
            /*
             * 收尾时必须再发布一次快照。
             *
             * 踩过（2026-10-30）：快照原本只在"有源返回时"发布，
             * 而全部命中缓存的那一轮 `remaining=0`，聚合循环一次都没进，
             * 于是 snapshot 始终是空数组 —— 前端轮询拿到 done=true
             * 却 count=0，显示"没有结果"，实际服务端日志是 34 条。
             */
            publishSnapshot(task, merged, true);
            task.done = true;
            task.finishedAt = System.currentTimeMillis();
        }
        JSONObject out = new JSONObject().put("groups", groups);
        // 告诉前端跳过了几个死源，避免"为什么这次结果变少了"的困惑
        if (skippedDegraded > 0) out.put("skippedDegraded", skippedDegraded);
        return out.toString();
    }

    /**
     * 把一个源的原始 JSON 结果并入聚合表。
     *
     * <p><b>为什么抽成方法</b>：缓存命中路径和真跑路径必须走完全相同的
     * 解析与相关性过滤，否则"缓存里的结果"和"刚跑出来的结果"会不一致
     * （比如缓存写的是过滤前的原始 JSON，合并时漏了 relevant 判断，
     * 就会冒出与关键词无关的条目）。
     *
     * <p><b>不按片名合并</b>：每个源各出一条。合并（key=片名）看着"干净"，
     * 但会丢掉线路 —— 详情页的线路来自单一站点，合并后点进去只剩第一个源的
     * 线路。影视仓的做法就是每源一条（同一部片出现 N 次，各带自己的源标记）。
     */
    private static void mergeOne(Map<String, JSONObject> merged, String name, String raw,
                               String wd, java.util.List<String> noiseWords,
                               boolean noiseFilter, java.util.concurrent.atomic.AtomicInteger noiseHit,
                               java.util.concurrent.atomic.AtomicInteger noiseMarked) {
        mergeOneWithNormalizedWd(merged, name, raw, norm(wd), noiseWords, noiseFilter, noiseHit, noiseMarked);
    }

    /** 与 {@link #mergeOne} 相同，但 wd 已归一化。 */
    private static void mergeOneWithNormalizedWd(Map<String, JSONObject> merged, String name, String raw,
                               String normWd, java.util.List<String> noiseWords,
                               boolean noiseFilter, java.util.concurrent.atomic.AtomicInteger noiseHit,
                               java.util.concurrent.atomic.AtomicInteger noiseMarked) {
        try {
            JSONArray list = new JSONObject(raw).optJSONArray("list");
            if (list == null) return;
            for (int i = 0; i < list.length(); i++) {
                JSONObject item = list.optJSONObject(i);
                if (item == null) continue;
                String title = item.optString("vod_name", "").trim();
                if (title.isEmpty()) continue;
                // 相关性过滤：部分源（实测 Hxq 等）搜索接口失灵时会原样返回首页
                // 推荐列表，搜什么词都吐同一批热播。不过滤的话聚合结果里全是
                // 与关键词无关的条目，用户会以为搜错了。
                if (!relevant(title, normWd)) continue;
                /*
                 * 噪音词过滤：命中片名或备注就从结果里剔除。
                 *
                 * 匹配 remarks 是必要的 —— 大量源站把"解说""合集"写在备注里
                 * 而不是片名（片名仍是正剧名），只看片名会漏掉这类。
                 * 用 contains 而非分词：用户填的是"解说""混剪"这种短词，
                 * 中文分词在这里没有收益，反而会让"解说的艺术"匹配不到"解说"。
                 */
                boolean noise = false;
                if (!noiseWords.isEmpty()) {
                    String remarks = item.optString("vod_remarks", "");
                    noise = isNoise(title, remarks, noiseWords);
                }
                if (noise) {
                    if (noiseFilter) {
                        if (noiseHit != null) noiseHit.incrementAndGet();
                        continue;
                    }
                    /* rank 模式：保留条目，只打标记。前端 scoreGroup 见到
                       `noise:true` 就把它压到所有非噪音之后。 */
                    if (noiseMarked != null) noiseMarked.incrementAndGet();
                }
                String key = name + '\u0001' + title + '\u0001' + item.optString("vod_id", "");
                // 轮询端点会并发读 merged，写这一块要加同一把锁
                synchronized (merged) {
                    JSONObject entry = merged.get(key);
                    if (entry == null) {
                        entry = new JSONObject()
                                .put("vod_name", title)
                                .put("vod_pic", item.optString("vod_pic", ""))
                                .put("vod_remarks", item.optString("vod_remarks", ""))
                                .put("sources", new JSONArray());
                        merged.put(key, entry);
                    }
                    /* 同一 key 可能被多个源收录，任一源判定噪音就整体降级
                       （同一部"解说"不会因为另一个源没标备注就变回正片）。 */
                    if (noise) entry.put("noise", true);
                    ((JSONArray) entry.get("sources")).put(new JSONObject()
                            .put("site", name)
                            .put("site_name", siteName(name))
                            .put("vod_id", item.optString("vod_id", ""))
                            .put("remarks", item.optString("vod_remarks", ""))
                            /* 线路数（2026-11-30）：搜索卡片要显示「N 线路」。
                               搜索结果的 brief 不一定带播放串（实测豆瓣/CMS 多数不带），
                               带就带出去、不带就是空串，前端只在 >1 时显示。 */
                            .put("play_from", item.optString("vod_play_from", "")));
                }
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * 判断搜索结果是否与关键词相关。
     *
     * 规则故意放得很松，只剔除"完全无关"的条目：
     *  - 片名包含关键词，或关键词包含片名（后者覆盖"我不是大师"匹配"我不是大师 第一季"）
     *  - 关键词较长时（≥3 字）允许只命中前半段，容忍"庆余年" vs "庆余年第二季"
     * 一个字的关键词不做过滤，否则几乎全被误杀。
     */
    private static boolean relevant(String title, String w) {
        String t = norm(title);
        if (w.isEmpty() || t.isEmpty()) return true;
        if (w.length() < 2) return true;
        if (t.contains(w) || w.contains(t)) return true;
        // 取关键词前 2/3 做宽松匹配（"庆余年第二季" 搜 "庆余年" 已在上一条覆盖）
        if (w.length() >= 3) {
            String head = w.substring(0, Math.max(2, w.length() * 2 / 3));
            if (t.contains(head)) return true;
        }
        return false;
    }

    /**
     * 词表的作用方式：{@code filter}（默认，剔除）或 {@code rank}（保留但沉底）。
     *
     * <p>只认这两个值：写错了按 filter 处理 —— 用户填了词表却因为拼错
     * 一个词就完全失效，比"多滤掉几条"更难排查。
     */
    private static String noiseMode() {
        try {
            String m = policy().optString("searchNoiseMode", "filter");
            return "rank".equals(m) ? "rank" : "filter";
        } catch (Throwable t) {
            return "filter";
        }
    }

    /**
     * 读用户维护的噪音词表（policy.json 的 {@code searchNoise}）。
     *
     * <p>分隔符与弹幕屏蔽词保持一致（逗号/中文逗号/分号/换行），用户在同一套
     * 输入习惯里不用换心智。
     *
     * <p>空表返回空 List（不是 null）：调用方 {@code noiseWords.isEmpty()} 判空，
     * 返回 null 会 NPE。这是"没配就不过滤"的唯一开关，不额外加布尔字段 ——
     * 一个词表 + 一个开关会让人误以为"填了但没开"是 bug。
     */
    private static java.util.List<String> noiseWords() {
        try {
            String raw = policy().optString("searchNoise", "");
            if (raw == null || raw.trim().isEmpty()) return java.util.Collections.emptyList();
            java.util.List<String> out = new java.util.ArrayList<>();
            for (String w : raw.split("[,，;；\r\n]+")) {
                String t = w.trim();
                // 单字太容易误伤（"剧""片"会命中几乎所有内容），跳过
                if (t.length() >= 2) out.add(t);
            }
            return out;
        } catch (Throwable t) {
            return java.util.Collections.emptyList();
        }
    }

    /**
     * 单条结果是否命中噪音词。
     *
     * <p>同时看片名和备注：大量源站把"解说/合集"放在 remarks 里而片名仍是
     * 正剧名，只看片名会漏掉最难忍的那一类。
     *
     * <p>大小写不敏感（"Reaction" 与 "reaction" 都算）。
     */
    private static boolean isNoise(String title, String remarks,
                                   java.util.List<String> words) {
        if (words == null || words.isEmpty()) return false;
        String t = title == null ? "" : title.toLowerCase();
        String r = remarks == null ? "" : remarks.toLowerCase();
        for (String w : words) {
            String k = w.toLowerCase();
            if (t.contains(k) || r.contains(k)) return true;
        }
        return false;
    }

    /** 归一化：去掉标点/空白/全角符号，统一小写，便于比较 */
    private static String norm(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isLetterOrDigit(c)) sb.append(Character.toLowerCase(c));
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- HTTP 入口

    /** GET /api/search/cache 看统计，DELETE 清空（路由表项留在 ApiServer）。 */
    public static void handleCache(HttpExchange ex) throws IOException {
        if ("DELETE".equalsIgnoreCase(ex.getRequestMethod())) {
            int n = core.SearchCache.clear();
            core.LogBuffer.info("search", "手动清空结果缓存 " + n + " 条");
            sendJson(ex, 200, "{\"ok\":true,\"cleared\":" + n + "}");
        } else {
            sendJson(ex, 200, core.SearchCache.statsJson());
        }
    }

    /**
     * POST /api/search：带 {@code async:true} 建后台任务，否则同步聚合。
     *
     * <p>路由表项（/api/search 的 equals 判断）留在 ApiServer.call()，这里只放处理逻辑。
     */
    public static void handleSearch(HttpExchange ex) throws Exception {
        String body = read(ex.getRequestBody());
        /*
         * 带 `async:true` → 建后台任务立刻返回 taskId，前端再轮询快照。
         * 不带则走原来的同步路径（老客户端/自动化脚本继续可用）。
         *
         * ★ 为什么需要异步：请求线程池只有 12 个（POOL），一次同步搜索
         *   要占住一个线程 2~20 秒。实测 12 个并发搜索就把池占满，
         *   `/api/health` 从毫秒级涨到 9.1 秒 —— 表现是"整个应用卡死"。
         */
        if (body != null && body.contains("\"async\"")) {
            JSONObject rq;
            try {
                rq = new JSONObject(body);
            } catch (Exception e) {
                rq = new JSONObject();
            }
            if (rq.optBoolean("async", false)) {
                sendJson(ex, 200, startSearchTask(body));
                return;
            }
        }
        // 同步聚合：记一次真实耗时（health 的 lastSearchMs）
        {
            long t0 = System.currentTimeMillis();
            String out = searchAll(body);
            LAST_SEARCH_MS = System.currentTimeMillis() - t0;
            sendJson(ex, 200, out);
        }
    }

    // 停止搜索（用户点「停止搜索」）。
    // 只置任务上的取消标志，聚合循环在站点间隙看到就收尾；
    // 已产出的结果保留在快照里，前端停止轮询后还能看到。
    public static void handleCancel(HttpExchange ex) throws Exception {
        String body = read(ex.getRequestBody());
        String id = "";
        try {
            id = new JSONObject(body == null || body.trim().isEmpty() ? "{}" : body)
                    .optString("taskId", "");
        } catch (Throwable ignored) {
        }
        SearchTask t = id.isEmpty() ? null : SEARCH_TASKS.get(id);
        if (t != null) t.cancelled = true;
        sendJson(ex, 200, "{\"ok\":" + (t != null) + "}");
    }

    // 轮询搜索进度 / 取部分结果。路由表项（path.startsWith）留在 ApiServer；
    // 路径必须在 /api/{site}/{action} 兜底之前，否则会被当成 site="search"。
    public static void handleTask(HttpExchange ex) throws Exception {
        String id = ex.getRequestURI().getPath().substring("/api/search/task/".length());
        SearchTask t = SEARCH_TASKS.get(id);
        if (t == null) {
            sendJson(ex, 404, "{\"code\":-1,\"msg\":\"task not found\"}");
        } else {
            sendJson(ex, 200, taskJson(t, true));
        }
    }

    /**
     * /api/health 的搜索诊断字段（原主类 healthJson 里的那段）。
     *
     * <p>池子拿不到就少这几个字段，不让 health 失败（与原来同一口径）。
     */
    public static void healthFields(JSONObject o) {
        try {
            o.put("searchConcurrency", searchConcurrencyHook);
            o.put("searchConcurrencyCapped", searchConcurrencyCapped);
            java.util.concurrent.ThreadPoolExecutor sp = SEARCH_POOL;
            o.put("searchActive", sp.getActiveCount());
            o.put("searchQueue", sp.getQueue().size());
            o.put("searchPoolMax", sp.getMaximumPoolSize());
            o.put("fanoutActive", SITE_TIMEOUT_POOL.getActiveCount());
            o.put("lastSearchMs", LAST_SEARCH_MS);
            /*
             * 搜索池真实水位（2026-12-01）：active 只说明线程在忙，
             * 看不出"任务都堵在闸门上"或"慢闸门许可耗尽"。
             */
            int inflight = SEARCH_INFLIGHT.get();
            int running = SEARCH_RUNNING.get();
            o.put("searchInflight", inflight);
            o.put("searchRunning", running);
            o.put("searchGateWait", Math.max(0, inflight - running));
            o.put("searchSlowGatePermits", SEARCH_SLOW_GATE.availablePermits());
            o.put("searchTimeouts", SEARCH_TIMEOUTS.get());
            o.put("searchRounds", SEARCH_ROUNDS.get());
            o.put("searchSlowEmptySkipped", SEARCH_SLOW_EMPTY_SKIPPED.get());
        } catch (Throwable ignored) {
            // 池子拿不到就少这几个字段，不让 health 失败
        }
    }

}
