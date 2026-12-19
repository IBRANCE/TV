package core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 出站连接失败的聚合画像。
 *
 * <p><b>为什么需要</b>：源站/直播源"打不开"在用户侧只表现为空结果或黑屏，
 * 分不清是源站挂了、被墙、还是本机（fnOS/路由器）防火墙拦了出站。飞牛论坛
 * 2026-12-03 的反馈就是后者：放行几个出站端口后同一批源立刻可用。这里把
 * 每次出站失败按 {@code host:port} 记下来并分类（超时=疑似被拦、拒绝=端口没开），
 * 设置页就能给出"该放行哪些端口"的可行动结论，而不是让用户去猜。
 *
 * <p><b>为什么按 host:port</b>：防火墙规则按端口放行，域名会换、IP 会漂，
 * 报"站点 X 失败"帮不上忙；报"3688 端口超时 3 次"用户能直接去加规则。
 *
 * <p><b>只记异常，不记 HTTP 状态</b>：403/404 是源站行为，和出站可达性无关；
 * 把它们混进来会让"端口被拦"的结论失去可信度。
 */
public final class EgressStats {

    private EgressStats() {
    }

    private static final int MAX_KEYS = 200;
    private static final ConcurrentHashMap<String, Entry> MAP = new ConcurrentHashMap<>();

    private static final class Entry {
        final String host;
        final int port;
        String kind = "other";
        String detail = "";
        long lastAt;
        long firstAt;
        int count;
        final Set<String> refs = new LinkedHashSet<>();

        Entry(String host, int port) {
            this.host = host;
            this.port = port;
        }
    }

    /** 从 URL 里取出主机与端口（默认 80/443），失败返回 null。 */
    public static String[] hostPort(String url) {
        if (url == null) return null;
        String s = url.trim();
        if (!s.startsWith("http://") && !s.startsWith("https://")) return null;
        try {
            URI u = new URI(s);
            String host = u.getHost();
            if (host == null || host.isEmpty()) return null;
            int port = u.getPort();
            if (port <= 0) port = "https".equalsIgnoreCase(u.getScheme()) ? 443 : 80;
            return new String[]{host, String.valueOf(port)};
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 记一条出站失败。{@code ref} 是来源说明（站点名/直播源名），方便 UI 展示
     * "这个端口是谁在用"。
     */
    public static void recordFromUrl(String url, Throwable t, String ref) {
        String[] hp = hostPort(url);
        if (hp == null) return;
        record(hp[0], Integer.parseInt(hp[1]), classify(t), describe(t), ref);
    }

    public static synchronized void record(String host, int port, String kind, String detail, String ref) {
        if (host == null || host.isEmpty() || port <= 0) return;
        String key = host + ":" + port;
        Entry e = MAP.get(key);
        if (e == null) {
            if (MAP.size() >= MAX_KEYS) {
                // 淘汰最久没出现的，防止配置里几百个域名把内存撑爆
                Entry oldest = null;
                for (Entry v : MAP.values()) {
                    if (oldest == null || v.lastAt < oldest.lastAt) oldest = v;
                }
                if (oldest != null) MAP.remove(oldest.host + ":" + oldest.port);
            }
            e = new Entry(host, port);
            e.firstAt = System.currentTimeMillis();
            MAP.put(key, e);
        }
        e.kind = kind == null || kind.isEmpty() ? "other" : kind;
        e.detail = detail == null ? "" : detail;
        e.lastAt = System.currentTimeMillis();
        e.count++;
        if (ref != null && !ref.trim().isEmpty()) {
            if (e.refs.size() < 4) e.refs.add(ref.trim());
        }
    }

    /**
     * 异常归类。判据用于 UI 文案，不用于自动改配置：
     * <ul>
     *   <li>timeout —— 连接超时，最典型的"出站被防火墙/运营商静默丢包"</li>
     *   <li>refused —— 主机在但端口没开/服务没监听，是源站问题</li>
     *   <li>dns —— 域名解析失败</li>
     *   <li>tls —— 握手失败（证书链/中间人）</li>
     *   <li>unreachable —— 无路由</li>
     * </ul>
     */
    public static String classify(Throwable t) {
        if (t == null) return "other";
        if (t instanceof java.net.SocketTimeoutException) return "timeout";
        if (t instanceof java.net.ConnectException) return "refused";
        if (t instanceof java.net.UnknownHostException) return "dns";
        if (t instanceof java.net.NoRouteToHostException) return "unreachable";
        if (t instanceof javax.net.ssl.SSLException) return "tls";
        if (t instanceof java.net.SocketException) return "socket";
        Throwable cause = t.getCause();
        if (cause != null && cause != t) return classify(cause);
        return "other";
    }

    private static String describe(Throwable t) {
        if (t == null) return "";
        String msg = t.getMessage();
        return t.getClass().getSimpleName() + (msg == null || msg.isEmpty() ? "" : ": " + msg);
    }

    /**
     * 某个 host:port 最近一次失败的归类（{@code dns/refused/timeout/tls/unreachable/socket}）。
     *
     * <p>给源健康归因用：调用层经常只看到"返回空"，真正的失败原因留在出站画像里
     * （例如 DNS 污染后 HttpURLConnection 直接 UnknownHost，站点层只会回空表）。
     * 没有记录返回 null。
     */
    /** 某个 host:port 最近一次失败的时间戳（没记录返回 0）。 */
    public static synchronized long lastAt(String host, int port) {
        if (host == null || host.isEmpty() || port <= 0) return 0L;
        Entry e = MAP.get(host + ":" + port);
        return e == null ? 0L : e.lastAt;
    }

    public static synchronized String lastKind(String host, int port) {
        if (host == null || host.isEmpty() || port <= 0) return null;
        Entry e = MAP.get(host + ":" + port);
        return e == null ? null : e.kind;
    }

    /** 最近失败目标，按最后发生时间倒序，最多 50 条。 */
    public static JSONArray snapshot() {
        List<Entry> list = new ArrayList<>();
        synchronized (EgressStats.class) {
            list.addAll(MAP.values());
        }
        list.sort(Comparator.comparingLong((Entry e) -> e.lastAt).reversed());
        JSONArray out = new JSONArray();
        try {
            for (int i = 0; i < list.size() && i < 50; i++) {
                Entry e = list.get(i);
                JSONObject o = new JSONObject()
                        .put("host", e.host)
                        .put("port", e.port)
                        .put("kind", e.kind)
                        .put("detail", e.detail)
                        .put("count", e.count)
                        .put("firstAt", e.firstAt)
                        .put("lastAt", e.lastAt);
                JSONArray refs = new JSONArray();
                for (String r : e.refs) refs.put(r);
                o.put("refs", refs);
                out.put(o);
            }
        } catch (Throwable ignored) {
            /* JSON 拼装失败不该影响请求 */
        }
        return out;
    }

    public static void clear() {
        MAP.clear();
    }
}
