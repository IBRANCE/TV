package core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * DoH（DNS over HTTPS）解析，供**所有需要出网的模块**共用。
 *
 * <p><b>为什么必须抽出来</b>：这台机器踩过一次真实故障——NAS 的网络配置里
 * DNS 被写死成一个已经失效的地址（`/etc/resolv.conf` 只有那一条 nameserver），
 * 于是整台机器上**任何域名都解析不了**。表现是两处同时坏：
 * <ul>
 *   <li>{@code /api/proxy/image} 对豆瓣图床返回 403 {@code url not allowed}
 *       —— 那是 {@link UrlSafety} 解析不出 IP 时的拒绝，不是图床拒绝；</li>
 *   <li>刮削全部失败，且看起来像"豆瓣限流"。</li>
 * </ul>
 * 而同一时刻 {@code /api/dns/resolve?host=img3.doubanio.com} 用 DoH 能正常
 * 拿到 IP。也就是说：**能出网，只是系统 DNS 坏了**。
 *
 * <p>所以 DoH 不能只给视频代理那一条路用。{@link UrlSafety} 的安全判定、
 * {@link Scrape} 的抓取、以及 {@code /api/proxy/*} 都走这里，
 * 由 {@code policy.safeDns} 统一开关。
 *
 * <p>provider 支持内置名（ali/dnspub/360/google/cloudflare）或直接给完整 URL。
 *
 * <p>解析出 IP 之后的「按 IP 直连」配套（SNI 工厂、主机名校验、
 * {@link #dialHttps}）也收在这里：这些 helper 的存在理由就是 DoH 拿到的是
 * IP，直连时必须保住 SNI 与证书校验，与解析不可拆。
 */
public final class Doh {

    private Doh() {
    }

    private static final Map<String, String> PROVIDERS = new java.util.LinkedHashMap<>();

    static {
        PROVIDERS.put("ali", "https://223.5.5.5/resolve");
        PROVIDERS.put("dnspub", "https://doh.pub/dns-query");
        PROVIDERS.put("360", "https://doh.360.cn/resolve");
        PROVIDERS.put("google", "https://dns.google/resolve");
        PROVIDERS.put("cloudflare", "https://cloudflare-dns.com/dns-query");
    }

    /** 内置 provider 表（供 /api/dns/resolve 与诊断展示）。 */
    public static Map<String, String> providers() {
        return PROVIDERS;
    }

    /** 缓存：`provider|host` → {ip, 记录时间}。TTL 5 分钟。 */
    private static final Map<String, Object[]> CACHE = new ConcurrentHashMap<>();
    private static final long TTL_MS = 300_000L;

    /** 解析失败后短时间内不要反复打 DoH（DNS 坏时每次都要 6 秒超时）。 */
    private static final Map<String, Long> FAIL_UNTIL = new ConcurrentHashMap<>();
    private static final long FAIL_BACKOFF_MS = 15_000L;

    /** provider 级熔断：某个 provider 整体不可达时，{@link #DOWN_UNTIL} 之前跳过它。 */
    private static final Map<String, Long> DOWN_UNTIL = new ConcurrentHashMap<>();
    private static final long DOWN_BACKOFF_MS = 120_000L;

    /**
     * 降级顺序。
     *
     * <p><b>为什么必须有多 provider 降级</b>：实测这台 NAS 上 `doh.pub`
     * 整个不可达（`wget` 直接失败），而同一时刻 `223.5.5.5` / `doh.360.cn` /
     * `dns.google` 都正常。用户 policy 里配的正是 `dnspub`，于是"有 DoH"这件事
     * 只在纸面上成立——系统 DNS 坏了 + 配的那个 DoH 也不通 = 全线失败。
     * 所以配的那个只当**首选**，不通就按这个顺序换。
     */
    private static final String[] FALLBACK_ORDER = {"ali", "360", "dnspub", "google", "cloudflare"};

    /**
     * 解析 A 记录（带 provider 降级）。
     *
     * @return IP；所有 provider 都失败返回 null（调用方按"不可达"处理）
     */
    public static String resolve(String host, String provider) {
        return lookup(host, provider).ip;
    }

    /** 解析结果：IP + 是否命中缓存。/api/dns/resolve 靠它报 cached，
     *  调用方不必再为这个字段自建一份缓存副本。 */
    public static final class Lookup {
        public final String ip;
        public final boolean cached;

        Lookup(String ip, boolean cached) {
            this.ip = ip;
            this.cached = cached;
        }
    }

    /** 同 {@link #resolve}，但报告结果是否来自缓存（唯一缓存真源在这里）。 */
    public static Lookup lookup(String host, String provider) {
        if (host == null || host.isEmpty()) return new Lookup(null, false);
        String prov = provider == null || provider.isEmpty() ? "ali" : provider;
        String key = prov + "|" + host;
        long now = System.currentTimeMillis();
        Object[] hit = CACHE.get(key);
        if (hit != null && now - (Long) hit[1] < TTL_MS) return new Lookup((String) hit[0], true);
        Long failAt = FAIL_UNTIL.get(key);
        if (failAt != null && now < failAt) return new Lookup(null, false);

        for (String p : chain(prov)) {
            Long down = DOWN_UNTIL.get(p);
            if (down != null && now < down) continue;
            try {
                String ip = query(host, p);
                if (ip != null && !ip.isEmpty()) {
                    CACHE.put(key, new Object[]{ip, now});
                    trimCache();
                    FAIL_UNTIL.remove(key);
                    return new Lookup(ip, false);
                }
                // 拿到空结果：可能是"真没有这条记录"，也可能是 provider 静默失败。
                // 打一下熔断，换下一个 provider 再试一次。
                DOWN_UNTIL.put(p, now + DOWN_BACKOFF_MS);
            } catch (Exception e) {
                DOWN_UNTIL.put(p, now + DOWN_BACKOFF_MS);
            }
        }
        FAIL_UNTIL.put(key, now + FAIL_BACKOFF_MS);
        return new Lookup(null, false);
    }

    /** 缓存条目上限。key 来自请求方（/api/dns/resolve?host=...），
     *  不设上限会被唯一 host 刷爆内存；超限先丢过期项，再丢任意多余项。 */
    private static final int CACHE_MAX = 1024;

    private static void trimCache() {
        if (CACHE.size() <= CACHE_MAX) return;
        long now = System.currentTimeMillis();
        for (Map.Entry<String, Object[]> e : CACHE.entrySet()) {
            if (CACHE.size() <= CACHE_MAX) break;
            if (now - (Long) e.getValue()[1] >= TTL_MS) CACHE.remove(e.getKey());
        }
        for (String k : CACHE.keySet()) {
            if (CACHE.size() <= CACHE_MAX) break;
            CACHE.remove(k);
        }
    }

    /** 首选 provider 打头，其余按 FALLBACK_ORDER 补齐（去重）。 */
    private static java.util.List<String> chain(String preferred) {
        java.util.List<String> out = new java.util.ArrayList<>();
        out.add(preferred);
        for (String p : FALLBACK_ORDER) {
            if (!out.contains(p)) out.add(p);
        }
        return out;
    }

    /**
     * 解析出**全部** A 记录，按顺序返回（去重）。
     *
     * <p><b>为什么调用方需要「全部」而不是「第一个」</b>：实测踩过——
     * {@code img3.doubanio.com}（阿里 CDN）一次返回 16 个 IP，而某台 NAS 到
     * 其中一部分 IP 的连接会超时（实测 10–26 秒才失败），到另一部分 0.2 秒就通。
     * 只取第一个 IP 时，只要那一个不通，整面海报墙就是裂的——而同一时刻
     * 从别的机器直连这些 URL 全都正常，看起来像"豆瓣挂了"，极难定位。
     *
     * <p>调用方应逐个尝试，第一个连不通就换下一个。
     */
    public static java.util.List<String> candidates(String host, String provider) {
        return new java.util.ArrayList<>(resolveAll(host, provider));
    }

    /**
     * 解析多个 A 记录（安全判定要看**每一个**地址，不能只抽第一个：
     * 一个域名同时返回公网与内网 IP 时，只看第一个会漏掉内网那个）。
     */
    public static java.util.List<String> resolveAll(String host, String provider) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (host == null || host.isEmpty()) return out;
        String prov = provider == null || provider.isEmpty() ? "ali" : provider;
        String key = "all|" + prov + "|" + host;
        long now = System.currentTimeMillis();
        Object[] hit = CACHE.get(key);
        if (hit != null && now - (Long) hit[1] < TTL_MS) {
            @SuppressWarnings("unchecked")
            java.util.List<String> cached = (java.util.List<String>) hit[0];
            return cached;
        }
        Long failAt = FAIL_UNTIL.get(key);
        if (failAt != null && now < failAt) return out;

        for (String p : chain(prov)) {
            Long down = DOWN_UNTIL.get(p);
            if (down != null && now < down) continue;
            try {
                JSONObject o = fetch(host, p);
                JSONArray ans = o == null ? null : o.optJSONArray("Answer");
                java.util.List<String> got = new java.util.ArrayList<>();
                if (ans != null) {
                    for (int i = 0; i < ans.length(); i++) {
                        JSONObject a = ans.optJSONObject(i);
                        if (a == null) continue;
                        if (a.optInt("type") == 1) {
                            String ip = a.optString("data", "");
                            if (!ip.isEmpty()) got.add(ip);
                        }
                    }
                }
                if (!got.isEmpty()) {
                    CACHE.put(key, new Object[]{got, now});
                    trimCache();
                    FAIL_UNTIL.remove(key);
                    return got;
                }
                DOWN_UNTIL.put(p, now + DOWN_BACKOFF_MS);
            } catch (Exception e) {
                DOWN_UNTIL.put(p, now + DOWN_BACKOFF_MS);
            }
        }
        FAIL_UNTIL.put(key, now + FAIL_BACKOFF_MS);
        return out;
    }

    private static String query(String host, String provider) throws Exception {
        JSONObject o = fetch(host, provider);
        JSONArray ans = o == null ? null : o.optJSONArray("Answer");
        if (ans == null) return null;
        for (int i = 0; i < ans.length(); i++) {
            JSONObject a = ans.optJSONObject(i);
            if (a == null) continue;
            if (a.optInt("type") == 1) {
                String ip = a.optString("data", "");
                if (!ip.isEmpty()) return ip;
            }
        }
        return null;
    }

    private static JSONObject fetch(String host, String provider) throws Exception {
        String base = provider.startsWith("http") ? provider : PROVIDERS.getOrDefault(provider, PROVIDERS.get("ali"));
        String url = base + (base.contains("?") ? "&" : "?") + "name="
                + URLEncoder.encode(host, "UTF-8") + "&type=A";
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(6000);
        c.setReadTimeout(6000);
        c.setRequestProperty("Accept", "application/dns-json");
        c.setRequestProperty("User-Agent", "meow-player/0.1");
        if (c.getResponseCode() >= 400) {
            c.disconnect();
            return null;
        }
        InputStream in = c.getInputStream();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        in.close();
        c.disconnect();
        return new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
    }

    // ---------------------------------------------- DoH 拨号（解析出 IP 后的直连）

    /**
     * 用 DoH 解析出的真实 IP 直连 HTTPS（Host 头保持域名，SNI 不变）。
     *
     * <p>背景：本机若挂 TUN 代理，系统解析会返回 198.18.x.x 的 fake-ip，
     * 视频 CDN 的实际出口 IP 与源站签发时的客户端 IP 不同，会被
     * "the source ip is forbidden" 拦掉；用 DoH 拿真实 IP 后固定连接即可避开。
     *
     * @return 连接；解析不出 IP 或建立失败返回 {@code null}（不抛），
     *         由调用方回退直连/代理路径
     */
    public static HttpURLConnection dialHttps(URL u, String provider) {
        try {
            String ip = resolve(u.getHost(), provider);
            if (ip == null || ip.isEmpty()) return null;
            /*
             * ★ 保留域名做 TLS SNI，不能把 URL 换成纯 IP 了事。
             *
             * 踩过（2026-10-30，实测）：只改 URL + 设 Host 头时，JVM 的 TLS
             * 层拿到的连接目标是 IP，于是 ClientHello 里的 SNI 也是 IP。
             * Cloudflare 这类前置（gh-proxy.com 就是）看到 IP 形式的 SNI 直接回
             * `SSLHandshakeException: Received fatal alert: handshake_failure`，
             * 表现为"配置导入永远拉取失败"，而本机 curl 完全正常——
             * 因为 curl 走系统 DNS，SNI 是对的。
             *
             * 正解是自定义 SSLSocketFactory：TCP 连 IP，握手时把 SNI 与
             * 主机名校验都用原域名。这样 DoH 的意义（绕开被污染的
             * 系统 DNS）和 TLS 的完整性校验都还在。
             */
            javax.net.ssl.SSLSocketFactory base =
                    (javax.net.ssl.SSLSocketFactory) javax.net.ssl.SSLSocketFactory.getDefault();
            final String hostName = u.getHost();
            final int port = u.getPort() > 0 ? u.getPort() : 443;
            String mapped = u.getProtocol() + "://" + ip
                    + (u.getPort() > 0 ? ":" + u.getPort() : "") + u.getFile();
            javax.net.ssl.HttpsURLConnection c =
                    (javax.net.ssl.HttpsURLConnection) new URL(mapped).openConnection();
            c.setSSLSocketFactory(new SniSocketFactory(base, hostName, port));
            c.setRequestProperty("Host", hostName);
            Outbound.trace(u.toString(), "doh");
            /*
             * 主机名校验用**捕获的原域名**显式做（见 verifierFor）：
             * URL 已被换成 IP，交给 TLS 层自动校验会拿 IP 去比证书 SAN，
             * 老 Android（Conscrypt）上必失败——这就是"整机 HTTPS 全挂"的根因。
             */
            c.setHostnameVerifier(verifierFor(hostName));
            return c;
        } catch (Exception e) {
            return null;
        }
    }

    /** SNI 工厂入口：TCP 连 IP、握手时用指定域名的 SNI（理由见 SniSocketFactory）。 */
    public static javax.net.ssl.SSLSocketFactory sniFactory(javax.net.ssl.SSLSocketFactory base,
                                                            String host, int port) {
        return new SniSocketFactory(base, host, port);
    }

    /**
     * 用**原域名**校验服务器证书（RFC 2818 规则）。
     *
     * <p><b>为什么需要它</b>：{@link SniSocketFactory} 连的是 IP（URL 已被
     * 换成 IP 以绕开坏 CDN 节点），TLS 层的自动主机名校验拿到的 peerHost
     * 也是 IP —— 证书 SAN 里只有域名，因此老 Android（Conscrypt）必然失败
     * （见 SniSocketFactory.wrap 的实测记录）。这里改成调用方显式校验，
     * hostname 由闭包捕获，与底层实现无关。
     *
     * <p><b>规则</b>：有 SAN 只看 SAN（DNS 只做一级通配 `*.example.com`），
     * 无 SAN 时回退 CN —— 与改动前 JDK {@code HostnameChecker} 的行为一致，
     * 不因为这次修复把原本能通的目标变严格（国内仍有少数只有 CN 的老证书）。
     * IP 字面量不做 CN 回退（CN 里不可能是 IP，回退只会误放行）。
     *
     * <p><b>安全性</b>：比 2026-10-30 之前的 `(h,session) -> true` 严格得多
     * （那个等于完全关闭校验，任意有效证书都能冒充图床），也和浏览器一致。
     */
    public static javax.net.ssl.HostnameVerifier verifierFor(String host) {
        return (ignoredPeerHost, session) -> {
            try {
                java.security.cert.Certificate[] chain = session.getPeerCertificates();
                if (chain == null || chain.length == 0) {
                    System.out.println("[tls] verify no-certs host=" + host);
                    return false;
                }
                boolean ok = certMatchesHost((java.security.cert.X509Certificate) chain[0], host);
                if (!ok) {
                    System.out.println("[tls] verify FAILED host=" + host
                            + " peer=" + ignoredPeerHost);
                }
                return ok;
            } catch (Exception e) {
                System.out.println("[tls] verify error host=" + host
                        + " peer=" + ignoredPeerHost + " -> " + e);
                return false;
            }
        };
    }

    private static boolean certMatchesHost(java.security.cert.X509Certificate cert, String host) {
        if (host == null || host.isEmpty()) return false;
        try {
            java.util.Collection<java.util.List<?>> sans = cert.getSubjectAlternativeNames();
            if (sans == null || sans.isEmpty()) {
                if (isIpLiteral(host)) return false;
                String cn = commonNameOf(cert);
                return cn != null && dnsNameMatches(host, cn);
            }
            boolean hostIsIp = isIpLiteral(host);
            for (java.util.List<?> san : sans) {
                if (san == null || san.size() < 2) continue;
                Object typeObj = san.get(0);
                Object valueObj = san.get(1);
                if (!(typeObj instanceof Integer) || !(valueObj instanceof String)) continue;
                int type = (Integer) typeObj;
                String value = (String) valueObj;
                if (hostIsIp) {
                    // type 7 = IP Address（证书里存的是点分/IPv6 文本）
                    if (type == 7 && value.equalsIgnoreCase(host)) return true;
                } else {
                    // type 2 = DNS
                    if (type == 2 && dnsNameMatches(host, value)) return true;
                }
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /** 纯字面 IP（IPv4 点分或含冒号的 IPv6），不是域名。 */
    private static boolean isIpLiteral(String host) {
        if (host.indexOf(':') >= 0) return true;
        for (int i = 0; i < host.length(); i++) {
            char ch = host.charAt(i);
            if ((ch < '0' || ch > '9') && ch != '.') return false;
        }
        return true;
    }

    /** DNS 名匹配：大小写无关；`*.` 只覆盖一级子域（与浏览器一致）。 */
    private static boolean dnsNameMatches(String host, String pattern) {
        String h = host.toLowerCase(java.util.Locale.ROOT);
        String p = pattern.toLowerCase(java.util.Locale.ROOT);
        if (p.startsWith("*.")) {
            int dot = h.indexOf('.');
            return dot > 0 && h.substring(dot + 1).equals(p.substring(2));
        }
        return h.equals(p);
    }

    /**
     * 从 subject DN 里取 CN，仅用于「无 SAN 的老证书」回退。
     *
     * <p>不用 {@code LdapName}：只需要一个字段，而 Android 上 javax.naming 的
     * 实现随版本差异较大。这里按 RFC2253 的转义规则处理 {@code \,} 与 {@code \\}。
     */
    private static String commonNameOf(java.security.cert.X509Certificate cert) {
        try {
            String dn = cert.getSubjectX500Principal()
                    .getName(javax.security.auth.x500.X500Principal.RFC2253);
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("(?:^|,)\\s*CN=((?:[^,\\\\]|\\\\.)*)",
                            java.util.regex.Pattern.CASE_INSENSITIVE)
                    .matcher(dn);
            if (!m.find()) return null;
            return m.group(1).replace("\\,", ",").replace("\\\\", "\\");
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * 连 IP、但握手时用指定域名的 SNI。
     *
     * <p>只包装 {@code createSocket}：默认工厂已经建好到 IP 的连接，
     * 这里在握手前把 {@code SSLParameters.serverNames} 换成真实域名。
     * 少了这一步，Cloudflare 前置会直接拒绝（见调用点的实测记录）。
     */
    private static final class SniSocketFactory extends javax.net.ssl.SSLSocketFactory {
        private final javax.net.ssl.SSLSocketFactory base;
        private final javax.net.ssl.SNIHostName sni;
        private final int port;

        SniSocketFactory(javax.net.ssl.SSLSocketFactory base, String host, int port) {
            this.base = base;
            this.sni = new javax.net.ssl.SNIHostName(host);
            this.port = port;
        }

        private java.net.Socket wrap(java.net.Socket s) throws java.io.IOException {
            javax.net.ssl.SSLSocket ssl = (javax.net.ssl.SSLSocket) s;
            javax.net.ssl.SSLParameters p = ssl.getSSLParameters();
            p.setServerNames(java.util.Collections.singletonList(sni));
            /*
             * ★ 这里**故意不设** endpointIdentificationAlgorithm（2026-11-28 实测）。
             *
             * 2026-10-30 的安全审计（H12）曾用它把主机名校验交给 TLS 层，
             * JVM 上没问题；但它的校验 hostname 来自**底层实现的 peerHost**，
             * 而 Android 9（Conscrypt / SDK 28）用的是连接的 **IP**（不是我们
             * createSocket 时传进去的域名）—— 证书 SAN 里只有域名，于是必然抛
             * {@code SSLHandshakeException: No subjectAltNames on the certificate match}。
             *
             * 实测（XGIMI 投影仪 Android 9）：开启时**整机所有 HTTPS 全挂**
             * —— 海报、弹幕、播放流同时失败，而 HTTP 80 全部正常；连
             * {@code https://192.168.1.1/}（烽火光猫，证书 SAN 里恰好带 IP）
             * 都能通。Android 15 与 JVM 都不复现，所以只在老 TV 盒子上炸，
             * 极易被误判成"源挂了 / 网络问题"。
             *
             * 现在 TLS 层只管 SNI，主机名校验交给调用方的
             * {@link #verifierFor(String)} —— 那里用**捕获的原域名**校验，
             * 不依赖底层 peerHost，三端行为一致，而且比原来的
             * `(h,session) -> true` 严格得多（那个等于没有校验）。
             */
            ssl.setSSLParameters(p);
            return ssl;
        }

        @Override
        public java.net.Socket createSocket(java.net.Socket s, String host, int port, boolean autoClose)
                throws java.io.IOException {
            /*
             * ★ host 是**解析后的 IP**（URL 已被换成 IP），不能原样交给 TLS。
             *
             * 踩过（2026-11-25 真机日志，iqiyi/360kan）：
             * `No subject alternative names matching IP address 111.13.235.191 found`。
             * 原因：JSSE 的主机名校验用 layered socket 的 peer host ——
             * 传 IP 进去就按 IP 校验证书 SAN，而证书只有域名 SAN，必然失败。
             * 这里忽略传入的 host，改用构造时保存的原域名，SNI 与校验都对。
             */
            return wrap(base.createSocket(s, this.sni.getAsciiName(), this.port, autoClose));
        }

        /*
         * ★ 下面四个重载保持原样交给 base（2026-11-28 定）。
         *
         * 曾改成「自己建 TCP 连 IP + TLS 层用域名」，用来救 Android 9 的
         * hostname 校验；但主机名校验现在由调用方的 {@link #verifierFor(String)}
         * 用**闭包捕获的原域名**显式完成，TLS 层不再依赖 peerHost，
         * 这一步就没有必要了。自己建连反而带来两个隐性回归：
         *   · 连接阶段被固定超时截断，上层 setConnectTimeout(timeout) 失效
         *   · 额外承担 localAddress 绑定的语义
         * 所以回退：URL 里是什么地址就交给 base 连什么，SNI 由 wrap() 换成域名，
         * 主机名校验由 verifier 负责 —— 三端行为一致。
         */
        @Override
        public java.net.Socket createSocket(String host, int port)
                throws java.io.IOException {
            return wrap(base.createSocket(host, port));
        }

        @Override
        public java.net.Socket createSocket(String host, int port,
                                            java.net.InetAddress localHost, int localPort)
                throws java.io.IOException {
            return wrap(base.createSocket(host, port, localHost, localPort));
        }

        @Override
        public java.net.Socket createSocket(java.net.InetAddress host, int port)
                throws java.io.IOException {
            return wrap(base.createSocket(host, port));
        }

        @Override
        public java.net.Socket createSocket(java.net.InetAddress address, int port,
                                            java.net.InetAddress localAddress, int localPort)
                throws java.io.IOException {
            return wrap(base.createSocket(address, port, localAddress, localPort));
        }

        @Override
        public String[] getDefaultCipherSuites() {
            return base.getDefaultCipherSuites();
        }

        @Override
        public String[] getSupportedCipherSuites() {
            return base.getSupportedCipherSuites();
        }
    }

    /**
     * 系统 DNS 解析失败时，退到 DoH 再试一次。
     *
     * <p>顺序刻意是「系统 DNS 优先」：正常机器上系统 DNS 更快、且走了本地缓存，
     * 只有它挂了（解析不出 / 抛异常）才值得多花一次 DoH 往返。
     * 反过来优先 DoH 会让每台好机器都多付一次 HTTPS 开销。
     *
     * @return 地址数组；两次都失败时返回空数组（**不抛**，由调用方决定怎么拒绝）
     */
    public static InetAddress[] resolveWithFallback(String host, String provider) {
        try {
            InetAddress[] got = InetAddress.getAllByName(host);
            if (got != null && got.length > 0) {
                // 系统解析到了，但可能是 fake-ip（TUN 代理）。safeDns 开着时
                // 仍用 DoH 覆盖，理由见 ApiServer.openStream 的注释。
                if (!isFakeIp(got)) return got;
            }
        } catch (Exception ignored) {
            /* 系统 DNS 挂了，落到 DoH */
        }
        java.util.List<String> ips = resolveAll(host, provider);
        if (ips.isEmpty()) return new InetAddress[0];
        java.util.List<InetAddress> out = new java.util.ArrayList<>();
        for (String ip : ips) {
            try {
                // 用 getByAddress 而不是 getByName：后者会再走一次系统 DNS
                byte[] raw = ipToBytes(ip);
                if (raw != null) out.add(InetAddress.getByAddress(host, raw));
            } catch (Exception ignored) {
            }
        }
        return out.toArray(new InetAddress[0]);
    }

    /** TUN 代理的 fake-ip 段（198.18.0.0/15）。 */
    private static boolean isFakeIp(InetAddress[] addrs) {
        for (InetAddress a : addrs) {
            byte[] b = a.getAddress();
            if (b.length == 4 && (b[0] & 0xff) == 198 && ((b[1] & 0xff) == 18 || (b[1] & 0xff) == 19)) {
                return true;
            }
        }
        return false;
    }

    private static byte[] ipToBytes(String ip) {
        String[] parts = ip.split("\\.");
        if (parts.length != 4) return null; // 只处理 IPv4；IPv6 交给系统 DNS
        byte[] b = new byte[4];
        try {
            for (int i = 0; i < 4; i++) {
                int v = Integer.parseInt(parts[i]);
                if (v < 0 || v > 255) return null;
                b[i] = (byte) v;
            }
        } catch (NumberFormatException e) {
            return null;
        }
        return b;
    }
}
