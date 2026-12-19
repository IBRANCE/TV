package core;

import org.json.JSONObject;

import java.net.HttpURLConnection;

/**
 * 请求头透传：代理/预取把调用方给的 {@code headers} 参数转发给源站。
 *
 * <p><b>为什么能干净搬出</b>：四个成员全部无状态、无 I/O、无主类依赖，
 * 是纯函数收口（一期研究判定「无状态居多」的域）。调用方只有
 * {@code ApiServer} 的分片预取与分片代理两个 handler。
 *
 * <p>由代理自己决定的头：调用方给了也不能覆盖。
 *
 * <p>{@code Range} 尤其不能透传——分片请求的 Range 由播放器每一跳各自给，
 * 透传一个旧的会让上游返回 416。
 */
public final class HeaderPass {

    private HeaderPass() {
    }

    public static final java.util.Set<String> FORBIDDEN_HEADERS =
            new java.util.HashSet<>(java.util.Arrays.asList(
                    "host", "connection", "content-length", "content-type",
                    "transfer-encoding", "range", "accept-encoding", "te",
                    "upgrade", "proxy-authorization", "proxy-connection"));

    /**
     * 解析 `headers` 参数（JSON 对象）。
     *
     * <p>存在的原因：源站的鉴权头不止 Referer/UA，Cookie、Origin、自定义 token
     * 都是常见形态。原生播放器（ExoPlayer）拿的是**全部头**，代理只转
     * Referer/UA 的话这类源会在 Web 端永久 403——"原生能播、我们播不了"。
     */
    public static java.util.Map<String, String> parseHeaderMap(String json) {
        java.util.Map<String, String> out = new java.util.LinkedHashMap<>();
        if (json == null || json.isEmpty()) return out;
        try {
            JSONObject o = new JSONObject(json);
            java.util.Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                String kl = k == null ? "" : k.trim().toLowerCase();
                if (kl.isEmpty() || FORBIDDEN_HEADERS.contains(kl)) continue;
                String v = o.optString(k, "");
                // 换行等于请求头注入，直接丢
                if (v == null || v.isEmpty() || v.indexOf('\r') >= 0 || v.indexOf('\n') >= 0) continue;
                out.put(k.trim(), v);
                if (out.size() >= 24) break;
            }
        } catch (Throwable ignored) {
            /* 坏 JSON 就当没有额外头，不影响正常播放 */
        }
        return out;
    }

    /** 规范化成可回写进分片 URL 的 JSON 串；太长/为空返回 ""。 */
    public static String normalizeExtraHeaders(String raw) {
        java.util.Map<String, String> m = parseHeaderMap(raw);
        if (m.isEmpty()) return "";
        try {
            JSONObject o = new JSONObject();
            for (java.util.Map.Entry<String, String> e : m.entrySet()) {
                o.put(e.getKey(), e.getValue());
            }
            String s = o.toString();
            return s.length() > 2048 ? "" : s;
        } catch (Throwable t) {
            return "";
        }
    }

    public static void applyExtraHeaders(HttpURLConnection c, java.util.Map<String, String> h) {
        for (java.util.Map.Entry<String, String> e : h.entrySet()) {
            try {
                c.setRequestProperty(e.getKey(), e.getValue());
            } catch (Throwable ignored) {
                /* 非法头名（含空格等）跳过，不影响其余头 */
            }
        }
    }
}