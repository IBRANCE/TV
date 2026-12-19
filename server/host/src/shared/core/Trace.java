package core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 请求级链路追踪的门面（后端侧）。
 *
 * <p><b>为什么不是"再加一种日志"</b>：日志是行、可去重、面向人读；链路是树、
 * 必须保留每一次尝试的时序与父子关系。把链路塞进 {@link LogBuffer} 会被
 * 5 秒 ×N 合并压掉"同一分片失败 7 次"的细节，也会把 2000 条缓冲冲干净。
 * 所以两者并存：LogBuffer 继续做人读视图，本类负责结构化记录。
 *
 * <p><b>traceId 从哪来</b>：客户端在业务动作开始时生成（`X-Meow-Trace` 请求头）。
 * 没有该头时**不建 trace**——健康检查/轮询一秒好几次，全建成链路会立刻把
 * 存储打满。但 5xx 例外：一定留一条单 span 的"事后现场"，否则最需要看的
 * 故障反而没有记录。
 *
 * <p><b>线程模型</b>：按线程保存当前上下文（{@link ThreadLocal}）。请求在
 * 同一个线程内完成；线程池里并行跑的任务不会自动继承，这也正是这里刻意
 * 不做自动传播的原因——错误地继承会让并发的源站请求混进同一条链路。
 */
public final class Trace {

    /** 客户端与后端约定的链路头。 */
    public static final String HEADER = "X-Meow-Trace";

    /** 单条链路最多保留的 span 数（超出丢 debug 级，保留失败与阶段首条）。 */
    private static final int MAX_SPANS = 64;

    /** meta 白名单：只允许这些键，值一律截断。防止 URL/token/片名原文进链路。 */
    private static final String[] META_KEYS = {
            "host", "method", "path", "status", "bytes", "count", "engine", "format",
            "level", "retries", "hits", "lines", "eps", "parse", "site", "line", "ep",
            "frags", "failed", "ttfbP95", "poolBusy", "ssrfBlocked", "cached",
            "segments", "code", "scene", "goal", "attempt", "via",
    };

    private static final ThreadLocal<Ctx> TL = new ThreadLocal<>();

    private Trace() {
    }

    /** 一条 span。字段刻意保持扁平，便于 /api/trace 直接序列化。 */
    public static final class Span {
        public final String spanId;
        public final String stage;
        public final String site;
        public final boolean ok;
        public final String code;
        public final long startMs;
        public final long durMs;
        public final String metaJson;

        Span(String spanId, String stage, String site, boolean ok, String code,
             long startMs, long durMs, String metaJson) {
            this.spanId = spanId;
            this.stage = stage;
            this.site = site;
            this.ok = ok;
            this.code = code;
            this.startMs = startMs;
            this.durMs = durMs;
            this.metaJson = metaJson;
        }

        JSONObject toJson() throws org.json.JSONException {
            JSONObject o = new JSONObject()
                    .put("spanId", spanId)
                    .put("stage", stage)
                    .put("ok", ok)
                    .put("startMs", startMs)
                    .put("durMs", durMs);
            if (site != null && !site.isEmpty()) o.put("site", site);
            if (code != null && !code.isEmpty()) o.put("code", code);
            if (metaJson != null && !metaJson.isEmpty()) {
                try {
                    o.put("meta", new JSONObject(metaJson));
                } catch (Exception ignored) {
                    // 坏 meta 不能拖垮整条链路
                }
            }
            return o;
        }
    }

    /** 当前线程的链路上下文。traceId 为空表示"只计指标、不记链路"。 */
    public static final class Ctx {
        public final String traceId;
        public final String scene;
        public final String goal;
        public final String subjectJson;
        public final long startedAt = System.currentTimeMillis();
        public final List<Span> spans = new ArrayList<>();
        /** 由 {@link #noteStatus} 写入；默认 200（很多成功路径直接写响应，不经过 sendJson）。 */
        public int status = 200;
        private long seq = 0;

        Ctx(String traceId, String scene, String goal, String subjectJson) {
            this.traceId = traceId;
            this.scene = scene;
            this.goal = goal;
            this.subjectJson = subjectJson;
        }

        synchronized String nextSpanId() {
            return traceId + "-" + (++seq);
        }
    }

    /**
     * 开启一个请求上下文。
     *
     * @param traceId 客户端传的链路 id；空/非法时只做指标，不建链路
     * @param path    请求路径，用于推断 scene（后端自建的错误链路才用得上）
     */
    public static void begin(String traceId, String scene, String goal, String path) {
        String id = validId(traceId) ? traceId.trim().toLowerCase() : "";
        String sc = (scene != null && scene.matches("[a-z][a-z0-9._-]{0,23}")) ? scene : "backend";
        String gl = (goal != null && goal.matches("[a-z][a-z0-9._-]{0,23}")) ? goal : classify(path);
        TL.set(new Ctx(id, sc, gl, ""));
    }

    /** 记录响应状态码（sendJson/sendText/sendBytes 内调用）。 */
    public static void noteStatus(int code) {
        Ctx c = TL.get();
        if (c != null && code > 0) c.status = code;
    }

    /** 当前请求已记录的响应状态（默认 200）。 */
    public static int status() {
        Ctx c = TL.get();
        return c == null ? 200 : (c.status <= 0 ? 200 : c.status);
    }

    /** 当前链路 id；没有或未开启时返回空串。 */
    public static String currentTraceId() {
        Ctx c = TL.get();
        return c == null ? "" : c.traceId;
    }

    /**
     * 记一个 span（毫秒级耗时的阶段）。
     *
     * @param stage 阶段枚举，见文档；小写点分
     * @param site  源 key；不涉及源时传 null
     * @param ok    是否成功
     * @param code  失败码（成功传 null）
     * @param startMs 相对请求开始的偏移
     * @param metaJson 白名单字段的 JSON；可为 null
     */
    public static void span(String stage, String site, boolean ok, String code,
                            long startMs, long durMs, String metaJson) {
        // 指标永远记（即使没有 traceId）——"哪个阶段失败率高"不依赖链路采样
        MetricStore.inc(stage, ok, durMs, code);
        Ctx c = TL.get();
        if (c == null || c.traceId.isEmpty()) return;
        if (stage == null || stage.isEmpty()) return;
        synchronized (c) {
            if (c.spans.size() >= MAX_SPANS) {
                // 满了优先保失败：丢掉最老的一个成功 span
                int drop = -1;
                for (int i = 0; i < c.spans.size(); i++) {
                    if (c.spans.get(i).ok) {
                        drop = i;
                        break;
                    }
                }
                if (drop < 0) return;
                c.spans.remove(drop);
            }
            long s = Math.max(0, Math.min(startMs, 3_600_000L));
            c.spans.add(new Span(c.nextSpanId(), trim(stage, 40), trim(site, 40),
                    ok, trim(code, 48), s, Math.max(0, Math.min(durMs, 3_600_000L)),
                    sanitizeMeta(metaJson)));
        }
    }

    /** 只记指标、不记链路（高频路径用：分片、图片、轮询）。 */
    public static void count(String stage, boolean ok, long durMs, String code) {
        MetricStore.inc(stage, ok, durMs, code);
    }

    /**
     * 结束请求：记 http span、落链路、按需补错误链路。
     *
     * <p>必须在 finally 里调：早期 return 的路径很多，漏一条就丢一条现场。
     */
    public static void finish(long t0, String method, String path) {
        Ctx c = TL.get();
        TL.remove();
        long now = System.currentTimeMillis();
        long dur = Math.max(0, now - t0);
        int status = c == null ? 200 : (c.status <= 0 ? 200 : c.status);
        boolean ok = status < 400 && status != 0;
        String stage = "http";
        String code = ok ? null : ("HTTP_" + status);
        MetricStore.inc(stage, ok, dur, code);

        if (c == null) return;
        if (c.traceId.isEmpty()) {
            // 没有客户端链路：5xx 单独留一条，其他直接丢（高频轮询不能全量保存）
            if (status >= 500) {
                Ctx err = new Ctx("srv" + Long.toHexString(System.currentTimeMillis())
                        + Integer.toHexString((int) (Math.random() * 0xffff)), "backend",
                        classify(path), "");
                err.spans.add(new Span(err.nextSpanId(), "http", null, false, code,
                        0, dur, httpMeta(method, path, status)));
                err.status = status;
                TraceStore.add(toJsonQuiet(err));
            }
            return;
        }
        synchronized (c) {
            c.spans.add(new Span(c.nextSpanId(), stage, null, ok, code, dur, dur,
                    httpMeta(method, path, status)));
        }
        TraceStore.add(toJsonQuiet(c));
    }

    /** 请求 span 的 meta。只在确实要落链路时构造（成功且无 traceId 的热路径不分配）。 */
    private static String httpMeta(String method, String path, int status) {
        return "{\"method\":\"" + safe(method) + "\",\"path\":\"" + safe(classify(path))
                + "\",\"status\":" + status + "}";
    }

    /** 把上下文转成可序列化的链路。异常一律吞掉：追踪不能反噬业务。 */
    private static JSONObject toJsonQuiet(Ctx c) {
        JSONObject o = new JSONObject();
        try {
            o.put("traceId", c.traceId);
            o.put("scene", c.scene);
            o.put("goal", c.goal);
            o.put("startedAt", c.startedAt);
            o.put("endedAt", System.currentTimeMillis());
            o.put("ok", c.status < 400 && c.status != 0);
            o.put("source", "server");
            if (!c.subjectJson.isEmpty()) {
                try {
                    o.put("subject", new JSONObject(c.subjectJson));
                } catch (Exception ignored) {
                }
            }
            JSONArray arr = new JSONArray();
            synchronized (c) {
                for (Span s : c.spans) arr.put(s.toJson());
            }
            o.put("spans", arr);
        } catch (Exception ignored) {
        }
        return o;
    }

    /**
     * 请求路径归类。
     *
     * <p>分片/图片这类带长 query 的路径**不能**原样入 meta：会把存储打满，
     * 也可能泄露媒体地址。只留端点形状。
     */
    public static String classify(String path) {
        if (path == null || path.isEmpty()) return "/";
        if (path.startsWith("/api/proxy/stream")) return "/api/proxy/stream";
        if (path.startsWith("/api/proxy/image") || path.startsWith("/api/poster")) return "/api/poster";
        if (path.startsWith("/api/proxy/danmaku")) return "/api/proxy/danmaku";
        if (path.startsWith("/api/search/task")) return "/api/search/task";
        if (path.startsWith("/api/search")) return "/api/search";
        if (path.startsWith("/api/library/stream")) return "/api/library/stream";
        if (path.startsWith("/api/transcode")) return "/api/transcode";
        if (path.startsWith("/api/cache")) return "/api/cache";
        if (path.startsWith("/api/state")) return "/api/state";
        if (path.startsWith("/api/logs")) return "/api/logs";
        if (path.startsWith("/api/trace")) return "/api/trace";
        if (path.startsWith("/api/metrics")) return "/api/metrics";
        // /api/{site}/{action}：只保留 action，站点名本身不是敏感信息但会让基数爆炸
        String[] p = path.split("/");
        if (p.length >= 4 && "api".equals(p[1])) {
            return "/api/*/" + safe(p[p.length - 1]);
        }
        return path.length() > 60 ? path.substring(0, 60) : path;
    }

    /** 合法 traceId：8–32 位十六进制（客户端生成，防注入超长/特殊字符）。 */
    private static boolean validId(String s) {
        if (s == null) return false;
        String t = s.trim();
        if (t.length() < 8 || t.length() > 32) return false;
        for (int i = 0; i < t.length(); i++) {
            char ch = t.charAt(i);
            boolean hex = (ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'f') || (ch >= 'A' && ch <= 'F');
            if (!hex) return false;
        }
        return true;
    }

    /** meta 白名单 + 截断。非法 JSON 直接丢弃（宁可少字段，不可写坏存储）。 */
    static String sanitizeMeta(String json) {
        if (json == null || json.isEmpty()) return null;
        try {
            JSONObject in = new JSONObject(json);
            JSONObject out = new JSONObject();
            for (String k : META_KEYS) {
                if (!in.has(k)) continue;
                Object v = in.opt(k);
                if (v == null) continue;
                if (v instanceof String) {
                    out.put(k, trim((String) v, 120));
                } else if (v instanceof Number || v instanceof Boolean) {
                    out.put(k, v);
                }
            }
            return out.length() == 0 ? null : out.toString();
        } catch (Exception e) {
            return null;
        }
    }

    /** 字符串裁剪；null 安全。 */
    static String trim(String s, int max) {
        if (s == null) return "";
        String t = s.length() > max ? s.substring(0, max) : s;
        return t.replace('\n', ' ').replace('\r', ' ');
    }

    private static String safe(String s) {
        return trim(s, 120).replace("\"", "'");
    }
}
