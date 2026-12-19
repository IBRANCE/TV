package routes;

import platform.HttpExchange;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * 图片代理域：/api/proxy/image 的拉取、格式校正与本地海报落盘。
 *
 * <p><b>为什么能干净搬出</b>（判据照 CacheRoutes/DanmakuRoutes）：本域只依赖
 * core.PosterStore（海报磁盘索引，已是独立类）、core.UrlSafety、core.Doh、
 * core.LogBuffer 与无状态 HTTP 小工具，<b>不碰</b>站点注册表（SITES/API/EXT）、
 * 不碰鉴权（鉴权在 handle() 入口统一做过了）。域名自有的运行期状态
 * （IMAGE_INFLIGHT 同 URL 合并、IMAGE_UPSTREAM 上游并发闸）随域迁走。
 *
 * <p><b>bind(Host) 回调解耦</b>（照 DanmakuRoutes 的既有模式）：仍需主类持有的
 * 公共设施——按 policy 计算的 CORS、带 no-store/CORS 的失败响应、DoH 出站
 * openStream、IDN 转写、pyrt 代理解包。这些经 {@link Host} 注入；routes 不得
 * import ApiServer（机检规则）。
 *
 * <p><b>路由位置敏感</b>：/api/proxy/image 的 equals 表项仍在 ApiServer.call()
 * 的显式路由表里（AGENTS §4.3 三层顺序不变），这里只放处理逻辑。
 */
public final class ImageRoutes {

    private ImageRoutes() {
    }

    /** 核心注册表向图片域暴露的最小接口（与 DanmakuRoutes.Host 同一套路）。 */
    public interface Host {
        /** 按 policy 白名单重算 CORS 头（与主类 applyCors 同一实现）。 */
        void applyCors(HttpExchange ex);

        /** 失败响应（与主类 sendJson 同一实现：带 CORS + no-store）。 */
        void sendJson(HttpExchange ex, int code, String body) throws IOException;

        /** 按 policy 的 safeDns/代理设置打开出站连接（与主类 openStream 同一实现）。 */
        HttpURLConnection openStream(String url, String referer, String ua) throws IOException;

        /** IDN + 中文 path percent-encode 归一化（与主类 idnUrl 同一实现）。 */
        String idnUrl(String url);

        /** 解开 pyrt 自己的本地代理地址（与主类 unwrapPyProxy 同一实现）。 */
        String[] unwrapPyProxy(String url);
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

    private static HttpURLConnection openStream(String url, String referer, String ua) throws IOException {
        return host.openStream(url, referer, ua);
    }

    private static String idnUrl(String url) {
        return host.idnUrl(url);
    }

    private static String[] unwrapPyProxy(String url) {
        return host.unwrapPyProxy(url);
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

    // ---------------------------------------------------------------- image

    /**
     * 图片上游拉取并发闸（2026-11-30 性能批）。
     *
     * <p>图片代理和 API 共用 HTTP 监听线程：一张坏图床（connect 6s / read 15s）
     * 就会占住一个线程，几十张同时拉会把 API 一起拖到无响应（历史上出现过
     * `/api/proxy/image` 单请求 229s）。上游拉取最多 16 个并发，其余线程留给
     * 普通 API；缓存命中的图片不走这里，不受影响。
     */
    private static final java.util.concurrent.Semaphore IMAGE_UPSTREAM =
            new java.util.concurrent.Semaphore(16);
    /**
     * 同 URL 图片并发合并（single-flight）：详情海报和卡片墙经常同时请求
     * 同一张图，多条重试也可能撞在一起。只让第一条去拉，其余等它的字节；
     * 等不到（超时/失败）再各自回退拉取。（2026-11-30 性能批）
     */
    private static final java.util.concurrent.ConcurrentHashMap<String,
            java.util.concurrent.CompletableFuture<byte[]>> IMAGE_INFLIGHT =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 按图床域名猜 Referer。
     *
     * <p><b>为什么需要</b>：豆瓣、B 站等图床校验 Referer，裸请求直接 418/403。
     * 实测豆瓣 {@code img3.doubanio.com} 无 Referer 返回 418，而海报地址只从
     * 上游拿得到、前端不知道该配什么 Referer，于是所有卡片都没图。
     *
     * <p>只列已知需要的那几个，猜不到返回 null（不带 Referer，行为同以前）。
     */
    private static String defaultRefererFor(String url) {
        try {
            String host = new URL(url).getHost();
            if (host == null) return null;
            String h = host.toLowerCase();
            if (h.endsWith("doubanio.com") || h.endsWith("douban.com")) {
                return "https://movie.douban.com/";
            }
            if (h.endsWith("hdslb.com") || h.endsWith("bilibili.com")) {
                return "https://www.bilibili.com/";
            }
            if (h.contains("qpic.cn") || h.contains("gtimg.com") || h.contains("qq.com")) {
                return "https://v.qq.com/";
            }
            if (h.contains("iqiyipic.com") || h.contains("iqiyi.com")) {
                return "https://www.iqiyi.com/";
            }
            if (h.contains("youku.com")) return "https://www.youku.com/";
            if (h.contains("mgtv.com")) return "https://www.mgtv.com/";
            if (h.contains("sohu.com")) return "https://www.sohu.com/";
        } catch (Exception ignored) {
        }
        return null;
    }

    /**
     * 按指定 IP 打开连接（Host 头保持域名、SNI 不变、补主机名校验）。
     *
     * <p>为什么不用 {@code openStream}：它内部只钉**第一个** IP。阿里 CDN 的
     * {@code img3.doubanio.com} 一次返回 16 个 IP，而某台 NAS 到其中一部分会
     * 超时 10–26 秒、到另一部分 0.2 秒就通。只钉第一个 = 那张海报必然裂。
     *
     * <p>主机名校验必须自己做：HttpURLConnection 连的是 IP，不会校验证书里的
     * 域名，不补这一步等于关掉了校验（可被中间人利用）。
     */
    private static HttpURLConnection openAgainst(String url, String ip, String referer, String ua)
            throws IOException {
        // 与 openStream 同口径：IDN + 中文 path percent-encode 后才能拼 IP 直连
        url = idnUrl(url);
        URL u = new URL(url);
        String mapped = u.getProtocol() + "://" + ip
                + (u.getPort() > 0 ? ":" + u.getPort() : "") + u.getFile();
        HttpURLConnection c = (HttpURLConnection) new URL(mapped).openConnection();
        c.setRequestProperty("Host", u.getHost());
        if (c instanceof javax.net.ssl.HttpsURLConnection) {
            javax.net.ssl.HttpsURLConnection hc = (javax.net.ssl.HttpsURLConnection) c;
            /*
             * 必须换成 SNI 工厂（2026-10-30 安全审计 H12）。
             *
             * 这里连的是 IP，URL 里没有域名 —— 所以：
             *   · 不发 SNI，Cloudflare 这类前置直接 handshake_failure
             *   · JSSE 的主机名校验会拿 **IP** 去比证书，必然失败
             * 原实现在这里装了个"永远返回 true"的 HostnameVerifier 来绕过
             * 第二条，副作用是**彻底关掉了主机名校验**（任何有效证书都能冒充
             * 图床，实测拿 Cloudflare IP + 不相干 Host 头能通）。
             *
             * 现在用 core.Doh.sniFactory（同一套 SNI 工厂）：TCP 连 IP，
             * 握手时用原域名的 SNI；主机名校验由 core.Doh.verifierFor 用
             * 同一个域明显式做（TLS 层自动校验在老 Android 上会拿 IP 去比
             * SAN，见 core.Doh.SniSocketFactory.wrap 的实测）。
             */
            hc.setSSLSocketFactory(core.Doh.sniFactory(
                    (javax.net.ssl.SSLSocketFactory) javax.net.ssl.SSLSocketFactory.getDefault(),
                    u.getHost(),
                    u.getPort() > 0 ? u.getPort() : 443));
            hc.setHostnameVerifier(core.Doh.verifierFor(u.getHost()));
        }
        if (referer != null) c.setRequestProperty("Referer", referer);
        if (ua != null) c.setRequestProperty("User-Agent", ua);
        return c;
    }

    /**
     * 图片代理。
     *
     * CatVod 的 vod_pic 常见形态：
     *   https://img3.doubanio.com/xxx.jpg@Referer=https://api.douban.com/@User-Agent=Mozilla/5.0 ...
     * 即 URL 后面用 @ 挂自定义请求头。浏览器直接请求会被防盗链拦，所以这里
     * 解析出真实 URL 和 header 后代理，并做本地缓存。
     */
    public static void handleImage(HttpExchange ex) throws IOException {
        Map<String, String> q = query(ex);
        String raw = q.get("url");
        if (raw == null || raw.isEmpty()) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"url required\"}");
            return;
        }
        String realUrl = raw;
        String referer = null;
        String ua = "Mozilla/5.0";
        // 解析 @Referer=xxx@User-Agent=yyy 尾巴
        int at = raw.indexOf('@');
        if (at > 0) {
            realUrl = raw.substring(0, at);
            String rest = raw.substring(at + 1);
            for (String part : rest.split("@")) {
                int eq = part.indexOf('=');
                if (eq < 0) continue;
                String k = part.substring(0, eq).trim();
                String v = part.substring(eq + 1).trim();
                if ("Referer".equalsIgnoreCase(k)) referer = v;
                else if ("User-Agent".equalsIgnoreCase(k)) ua = v;
            }
        }
        if (q.containsKey("referer")) referer = q.get("referer");
        if (q.containsKey("ua")) ua = q.get("ua");

        // 同理：py 源把封面也包成 pyrt 本地代理，解成真实图床地址再拉。
        String[] py = unwrapPyProxy(realUrl);
        if (py != null) {
            realUrl = py[0];
            if (referer == null || referer.isEmpty()) referer = py[1];
        }

        // 与 /api/proxy/stream 同一个漏洞面：URL 由调用方给。
        // 图片用宽松档（本地海报/自建图床在局域网是合理场景），回环与云元数据仍拒绝。
        if (!core.UrlSafety.isSafeMediaUrl(realUrl)) {
            sendJson(ex, 403, "{\"code\":-1,\"msg\":\"url not allowed\"}");
            return;
        }

        // ★ 先查本地落盘的海报（core/PosterStore）。
        //   命中就**完全不走网络**——这是"局域网脱网访问"能不能成立的关键：
        //   前端只靠浏览器缓存（max-age=86400）的话，断网超过一天整面墙都裂，
        //   而 TV 的 WebView 缓存还可能被系统清理。
        byte[] cachedBytes = core.PosterStore.get(realUrl);
        if (cachedBytes != null) {
            String cReal = core.PosterStore.sniffOrNull(cachedBytes);
            ex.getResponseHeaders().set("Content-Type",
                    cReal == null ? "image/jpeg" : ("image/" + cReal));
            // 本地文件是稳定副本，可以给长缓存
            ex.getResponseHeaders().set("Cache-Control", "public, max-age=604800");
            ex.getResponseHeaders().set("X-Meow-Poster", "disk");
            applyCors(ex);
            ex.sendResponseHeaders(200, cachedBytes.length);
            ex.getResponseBody().write(cachedBytes);
            ex.close();
            return;
        }

        // ★ 多 IP 逐个重试，而不是让 openStream 只钉第一个 IP。
        //
        //   实测踩过：img3.doubanio.com（阿里 CDN）一次返回 16 个 A 记录，
        //   而这台 NAS 到其中一部分 IP 连接**超时 10–26 秒**、到另一部分 0.2 秒就通。
        //   只钉第一个 IP 时，只要那一个不通，整面海报墙就是裂的——而同一时刻从
        //   别的机器直连同样的 URL 全都正常，看起来像"豆瓣挂了"，极难定位。
        //
        //   做法：DoH 拿全部候选 IP，按顺序试，连上就用（Host 头保持域名，
        //   SNI 不变，并补主机名校验）。safeDns 关闭时退回单连接（保持原行为）。
        // ★ 同 URL 并发合并（single-flight）：详情海报与卡片墙常同时要同一张图。
        java.util.concurrent.CompletableFuture<byte[]> flight = new java.util.concurrent.CompletableFuture<>();
        java.util.concurrent.CompletableFuture<byte[]> ahead = IMAGE_INFLIGHT.putIfAbsent(realUrl, flight);
        boolean flightLeader = ahead == null;
        if (ahead != null) {
            try {
                byte[] b = ahead.get(30, java.util.concurrent.TimeUnit.SECONDS);
                if (b != null && b.length > 0) {
                    // 复用 leader 拉到的字节（格式过滤已在 leader 做过）
                    writeImageResponse(ex, realUrl, b, null, null);
                    return;
                }
            } catch (Exception ignored) {
                /* 等不到（超时/leader 失败）就自己拉 */
            }
        }
        //
        // ★ 图片上游拉取限流（2026-11-30 性能批）：和 API 共用监听线程，
        //   慢图床最多占 16 个线程；缓存命中不走这里，不受影响。
        IMAGE_UPSTREAM.acquireUninterruptibly();
        try {
        HttpURLConnection c = null;
        IOException lastErr = null;
        // 多 IP 分支在 getResponseCode() 前就把请求头设完了；单路径分支在下面补。
        boolean headersDone = false;
        java.util.List<String> hosts = core.UrlSafety.mirrorCandidates(realUrl);
        if (hosts.isEmpty()) {
            // safeDns 未开 / 解析失败：走原来的单路径
            try {
                c = openStream(realUrl, referer != null ? referer : defaultRefererFor(realUrl), ua);
            } catch (IOException e) {
                sendJson(ex, 502, "{\"code\":-1,\"msg\":" + JSONObject.quote(String.valueOf(e)) + "}");
                return;
            }
        } else {
            String useReferer = referer != null ? referer : defaultRefererFor(realUrl);
            for (String ip : hosts) {
                HttpURLConnection cand = null;
                try {
                    cand = openAgainst(realUrl, ip, useReferer, ua);
                    // ★ 所有请求头必须在 getResponseCode() **之前**设好：
                    //   一旦发了请求，HttpURLConnection 就锁定，再 setRequestProperty
                    //   会抛 IllegalStateException: Already connected（实测踩过）。
                    cand.setInstanceFollowRedirects(false);
                    cand.setConnectTimeout(6_000);   // 单个 IP 别等太久，不通就换
                    cand.setReadTimeout(15_000);
                    cand.setRequestProperty("Accept", "image/webp,image/jpeg,image/png,image/gif,*/*;q=0.5");
                    // 触发连接：连不上会抛，换下一个 IP
                    cand.getResponseCode();
                    c = cand;
                    break;
                } catch (IOException e) {
                    lastErr = e;
                    if (cand != null) {
                        try {
                            cand.disconnect();
                        } catch (Exception ignored) {
                        }
                    }
                    /*
                     * ★ SSL 握手失败**不再试后面的 IP**（2026-11-28 实测）。
                     *
                     * 这类失败是**域名/环境级**的（典型：这个 CDN 在中国大陆的
                     * 节点全换成 Let's Encrypt 新根链，而老 Android 的根证书库
                     * 构建不出链），同一域名的 25 个 A 记录会一个不落地全失败。
                     * 全试一遍要 8 秒（实测 8.46s），海报墙会明显卡住。
                     *
                     * 因此首个 SSL 失败就退出循环，交给下面的"回退域名直连"——
                     * 那条路径往往一次就通（走系统 DNS/代理，连的是另一个节点）。
                     * 超时/连接拒绝仍然逐个换 IP：那才是"单个节点坏了"的形态，
                     * 多 IP 重试本来就是为了它。
                     */
                    if (e instanceof javax.net.ssl.SSLException) break;
                }
            }
            if (c == null) {
                /*
                 * ★ SSL 类失败时回退「域名直连」（2026-11-28 实测，XGIMI Android 9）。
                 *
                 * DoH 拿到的是**直连节点**，而这类节点可能已换成 Let's Encrypt
                 * 新根链（`YR2 → Root YR → 跨签名 X1`）；老 Android 的根证书库
                 * 构建不出这条链，于是所有 IP 都是
                 * `SSLHandshakeException: Handshake failed`。同一时刻系统 DNS
                 * 走代理/fake-ip 连的是另一个节点，TLS 反而正常 —— 实测
                 * safeDns=false 时同一个 m3u8 立刻 200。
                 *
                 * 所以只在 **SSL 失败**（不是超时）时再走一次域名直连，让系统
                 * DNS / 代理 / fake-ip 这些环境能力参与进来。超时不回退：那多半
                 * 是节点真挂了，回退只会多耗一轮。
                 */
                if (lastErr instanceof javax.net.ssl.SSLException) {
                    try {
                        HttpURLConnection fb = (HttpURLConnection)
                                new URL(idnUrl(realUrl)).openConnection();
                        fb.setInstanceFollowRedirects(false);
                        fb.setConnectTimeout(6_000);
                        fb.setReadTimeout(15_000);
                        fb.setRequestProperty("User-Agent", ua);
                        if (useReferer != null) fb.setRequestProperty("Referer", useReferer);
                        fb.setRequestProperty("Accept", "image/webp,image/jpeg,image/png,image/gif,*/*;q=0.5");
                        fb.getResponseCode();
                        c = fb;
                        headersDone = true;
                    } catch (Exception e2) {
                        // 回退也失败：仍按 DoH 那次的错误上报，别把两层错误混在一起
                    }
                }
                if (c == null) {
                    sendJson(ex, 502, "{\"code\":-1,\"msg\":"
                            + JSONObject.quote("all " + hosts.size() + " IPs failed: " + lastErr) + "}");
                    return;
                }
            }
            // 下面那段"补 UA/Referer/Accept"只给单路径分支用：多 IP 分支在
            // getResponseCode() 之前已经把三个头都设好了，再设会抛
            // IllegalStateException: Already connected。
            headersDone = true;
        }
        if (!headersDone) {
            // 图片不做手动跳转跟随：不跟随等于直接拒绝跳到内网，
            // 而正常图床的跳转极少；若确有需要再按 stream 的写法补。
            c.setInstanceFollowRedirects(false);
            /*
             * ★ 单路径也要设 connectTimeout（2026-11-25 真机日志）。
             *
             * 踩过：多 IP 分支有 6s，单路径只有 readTimeout —— 坏图床（或 TUN
             * 下的黑洞地址）会卡在三次握手，实测 `[slow] /api/proxy/image` 出现过
             * 229~275s，同时 HTTP 线程池 48 个被海报墙占满。
             * 连接阶段就该 6s 失败：坏图换源/占位，别拖住整个池。
             */
            c.setConnectTimeout(6_000);
            c.setReadTimeout(15_000);
            c.setRequestProperty("User-Agent", ua);
            // 防盗链图床要 Referer，而调用方（前端 PosterImage）不会知道该填什么。
            // 实测豆瓣图床不带 Referer 返回 418 / 403，海报全裂——这是"卡片没图"的根因。
            // 按域名兜底：只在调用方没显式给时才补，避免覆盖源站要求的特定值。
            if (referer == null) referer = defaultRefererFor(realUrl);
            if (referer != null) c.setRequestProperty("Referer", referer);
            // ★ 绝不能声明 avif：Chrome 85+ 才支持，而 TV 内核实测是 Chrome 66。
            //   原来写 image/avif,image/webp,... → 腾讯图床（vcover-vt-pic.qpic.cn）
            //   返回 image/avif → 这里原样透传 → 投影仪海报区只剩占位图标。
            //   只声明 webp 及以下：webp 自 Chrome 32 支持，是安全下限。
            c.setRequestProperty("Accept", "image/webp,image/jpeg,image/png,image/gif,*/*;q=0.5");
        }

        int code = c.getResponseCode();
        if (code >= 400) {
            sendJson(ex, code, "{\"code\":-1,\"msg\":\"upstream " + code + "\"}");
            c.disconnect();
            return;
        }
        String ct = c.getContentType();
        InputStream in = c.getInputStream();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
        in.close();
        c.disconnect();
        byte[] data = bos.toByteArray();

        // 按魔数判真实格式，不信任 Content-Type。
        //
        // ★ 实测的三种坏 MIME（都是"图本身没坏，只是头写错了"）：
        //   · Jpys    返回 binary/octet-stream，实际是 WEBP
        //   · AppYQK  返回 application/octet-stream，实际是 JPEG
        //   浏览器遇到非 image/* 的 Content-Type 直接不当图片渲染，
        //   而 PosterImage 只看到 onerror —— 表现为"这个源海报不显示"。
        String real = sniffImageType(data);
        String ctLower = ct == null ? "" : ct.toLowerCase();

        // AVIF/HEIC：老内核（TV Chrome 66，实测）解不了。必须在**声明格式**和
        //   **魔数**两处都拦——有的图床 Content-Type 写 octet-stream 但内容仍是 avif。
        boolean avif = ctLower.contains("avif") || ctLower.contains("heic")
                || ctLower.contains("heif") || "avif".equals(real) || "heic".equals(real);
        if (avif) {
            core.LogBuffer.warn("image", "unsupported format " + ct + " from " + core.LogBuffer.scrub(realUrl));
            sendJson(ex, 415, "{\"code\":-1,\"msg\":\"upstream image format not supported: " + ct + "\"}");
            return;
        }

        // 能识别就按真实格式下发；识别不出才退回上游的 Content-Type。
        // 只认浏览器都支持的四种（jpeg/png/gif/webp），webp 自 Chrome 32 起支持。
        writeImageResponse(ex, realUrl, data, real, ct);
        if (flightLeader) flight.complete(data);
        } finally {
            IMAGE_UPSTREAM.release();
            if (flightLeader) {
                // success 时已在上面 complete(data)，这里的 null 是 no-op
                flight.complete(null);
                IMAGE_INFLIGHT.remove(realUrl, flight);
            }
        }
    }

    /** 统一的图片成功响应（上游拉取 / single-flight 跟随者共用）。 */
    private static void writeImageResponse(HttpExchange ex, String realUrl, byte[] data,
                                           String sniffed, String upstreamCt) throws IOException {
        String real = sniffed != null ? sniffed : sniffImageType(data);
        String outCt = real == null
                ? (upstreamCt == null ? "image/jpeg" : upstreamCt)
                : ("image/" + real);
        ex.getResponseHeaders().set("Content-Type", outCt);
        ex.getResponseHeaders().set("Cache-Control", "public, max-age=86400");
        applyCors(ex);
        ex.sendResponseHeaders(200, data.length);
        ex.getResponseBody().write(data);
        ex.close();
        // 响应先发，落盘/索引交后台线程（PosterStore.putAsync，2026-11-30 性能批）
        core.PosterStore.putAsync(realUrl, data, real);
    }

    /**
     * 按魔数判断图片真实格式，认不出返回 {@code null}。
     *
     * <p><b>为什么不信任 Content-Type</b>：实测两个源把图床返回的
     * {@code image/webp} / {@code image/jpeg} 标成了 {@code application/octet-stream}，
     * 浏览器见到非 image/* 直接不渲染 —— 表现为"这个源海报不显示"，
     * 但图本身完全正常。按字节头重写 Content-Type 就能救回来。
     *
     * <p>只认四种（jpeg/png/gif/webp）：这是全平台（含 TV 的 Chrome 66）都能解的集合。
     * avif/heic 单独识别出来，由调用方拒绝——不是纠正 MIME 能解决的，那是解码能力问题。
     */
    private static String sniffImageType(byte[] d) {
        if (d == null || d.length < 12) return null;
        // JPEG: FF D8 FF
        if ((d[0] & 0xFF) == 0xFF && (d[1] & 0xFF) == 0xD8 && (d[2] & 0xFF) == 0xFF) return "jpeg";
        // PNG: 89 50 4E 47
        if ((d[0] & 0xFF) == 0x89 && d[1] == 'P' && d[2] == 'N' && d[3] == 'G') return "png";
        // GIF: GIF8
        if (d[0] == 'G' && d[1] == 'I' && d[2] == 'F' && d[3] == '8') return "gif";
        // WEBP: "RIFF" .... "WEBP"
        if (d[0] == 'R' && d[1] == 'I' && d[2] == 'F' && d[3] == 'F'
                && d[8] == 'W' && d[9] == 'E' && d[10] == 'B' && d[11] == 'P') return "webp";
        // ISOBMFF 家族：...ftyp<brand>。avif / heic 都在这里，返回固定标记由调用方拒绝。
        if (d[4] == 'f' && d[5] == 't' && d[6] == 'y' && d[7] == 'p') {
            String brand = new String(d, 8, 4, StandardCharsets.US_ASCII).toLowerCase();
            if (brand.startsWith("avi")) return "avif";
            if (brand.startsWith("hei") || brand.startsWith("mif") || brand.startsWith("msf")) return "heic";
        }
        return null;
    }
}
