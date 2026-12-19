package core;

/**
 * 源失败归因：把 {@code lastError} 的文本归成"源站坏了 / 我们解析出错 / 需要配置"三类。
 *
 * <p>为什么要在后端归类：站点调用失败的原始文本五花八门
 * （{@code UnknownHostException}、{@code HTTP 404}、{@code JSONException}、{@code 请先配置…}），
 * 前端各写一套正则就会分叉。归类只做一次，前端只认 {@code diagnosis} 这个枚举值。
 *
 * <p>判据只按"谁会去修"分，不追求把每种异常都精确命名：
 * <ul>
 *   <li>{@link #SOURCE_DOWN}：域名/连接/HTTP 层失败 —— 源站挂了，用户改不了，只能等或换源；</li>
 *   <li>{@link #CLIENT_PARSE}：字节码/JSON/字段/空指针 —— 我们这边解析或加载的问题，能修；</li>
 *   <li>{@link #NEED_CONFIG}：登录/Cookie/服务器地址没填 —— 用户自己能处理；</li>
 *   <li>{@link #TIMEOUT}：读超时 —— 源慢或被限速，先别当坏源；</li>
 *   <li>{@link #EMPTY}：请求成功但没数据 —— 站点可达，可能真没内容；</li>
 *   <li>{@link #OK}：最近有成功记录。</li>
 * </ul>
 */
public final class SourceDiag {

    public static final String OK = "ok";
    public static final String SOURCE_DOWN = "source-down";
    public static final String CLIENT_PARSE = "client-parse";
    public static final String NEED_CONFIG = "need-config";
    public static final String TIMEOUT = "timeout";
    public static final String EMPTY = "empty";
    /** 源可达，但不支持这次动作（如 drpy 站没有 live）。 */
    public static final String UNSUPPORTED = "unsupported";
    public static final String UNKNOWN = "unknown";

    private SourceDiag() {
    }

    /** 把一次失败的错误文本归类。 */
    public static String of(String error) {
        if (error == null || error.trim().isEmpty()) return EMPTY;
        String raw = error.trim();
        String e = raw.toLowerCase(java.util.Locale.ROOT);

        // 出站画像（core.EgressStats.classify）的 kind 会作为 error 传进来
        switch (e) {
            case "dns":
            case "refused":
            case "tls":
            case "unreachable":
            case "http":
            case "socket":
                return SOURCE_DOWN;
            case "timeout":
                return TIMEOUT;
            case "empty":
                return EMPTY;
            default:
                break;
        }

        // 1) 能力不支持：源可达，只是这个动作没有
        if (containsAny(e, "unknown action", "not supported", "不支持", "未实现", "缺少依赖类")) {
            return UNSUPPORTED;
        }
        // 2) 需要用户动手：Cookie / 登录 / 运行时……（这类文本常同时含 JSON 与 timeout 字样）
        // 壳的 App 协议源（AppV7Dsx 等）配置只存在于加密的远程配置里：
        // 缺 so/密钥时 init 抛 "AppV7 init incomplete" / "config not found"，
        // 这是"要配置"，不是我们的解析 bug。
        if (containsAny(e, "init incomplete", "config not found")) {
            return NEED_CONFIG;
        }
        // AList / WebDAV 的 homeContent 在没填 ext 地址时直接拿 null 迭代
        // （实测 "because \"this.a\" is null" / "WebDAV.c is null"）——是没配置，不是解析 bug
        if (e.contains("is null") && (e.contains("this.a") || e.contains("webdav.c"))) {
            return NEED_CONFIG;
        }
        if (containsAny(e, "cookie", "扫码", "登录", "未配置", "配置中心", "请先",
                "还没有配置", "没有配置", "服务器地址", "pyrt", "cpython", "jsruntime",
                "需要 pyrt", "内嵌 cpython")) {
            return NEED_CONFIG;
        }
        // 3) 原样载荷被记成 lastError（如 {"list":[]}）——不是错误。
        //    pyrt / drpy 会把运行时异常塞进 {"code":-1,"msg":"<异常>"}，
        //    所以 JSON 里也先把网络/超时挑出来，否则会全算成"解析异常"。
        if (raw.startsWith("{") || raw.startsWith("[")) {
            if (containsAny(e, "timed out", "timeout", "socketexception")) return TIMEOUT;
            if (containsAny(e, "httperror", "sslerror", "connectionerror", "connection refused",
                    "name resolution", "max retries", "503", "502", "404", "403")) {
                return SOURCE_DOWN;
            }
            // 解析 JSON 时拿到 HTML/挑战页（实测 aidan：Cloudflare 403 "Just a moment..."）
            if (e.contains("jsondecodeerror") || e.contains("expecting value")) {
                return SOURCE_DOWN;
            }
            return e.contains("\"list\":[]") || raw.equals("{}") || raw.equals("[]")
                    ? EMPTY : CLIENT_PARSE;
        }
        // 4) 网络层
        if (containsAny(e, "unknownhost", "connect timed out", "connection refused",
                "connectexception", "no route to host", "network is unreachable",
                "sslhandshake", "sslexception", "certificate", "handshake")) {
            return SOURCE_DOWN;
        }
        if (containsAny(e, "http 4", "http 5", "404", "403", "429", "502", "503", "500",
                "code=4", "code=5", "请求失败", "无效响应", "状态码", "not found")) {
            return SOURCE_DOWN;
        }
        if (containsAny(e, "timeout", "timed out")) {
            return TIMEOUT;
        }
        // 5) 我们这边：字节码 / JSON / 字段 / 空指针
        if (containsAny(e, "empty payload", "error payload", "无数据", "返回空", "empty list")) {
            return EMPTY;
        }
        if (containsAny(e, "init incomplete", "initializer")) {
            return CLIENT_PARSE;
        }
        if (containsAny(e, "json", "nosuchfield", "nosuchmethod", "noclassdef",
                "classnotfound", "verifyerror", "exceptionininitializer",
                "illegalstate", "arrayindex", "nullpointer", "invocationtarget",
                "unsupportedclassversion", "stackoverflowerror", "numberformat")) {
            return CLIENT_PARSE;
        }
        return UNKNOWN;
    }

    /** 给界面用的短说明（设置页徽标 tooltip、首页提示）。 */
    public static String text(String kind) {
        if (kind == null) return "";
        switch (kind) {
            case SOURCE_DOWN: return "源站不可达（域名/接口失效，或当前网络出口访问不了）";
            case CLIENT_PARSE: return "解析异常（客户端可修）";
            case NEED_CONFIG: return "需要登录或配置";
            case TIMEOUT: return "请求超时（源慢或限速）";
            case EMPTY: return "源可达但返回空";
            case UNSUPPORTED: return "该源不支持此操作";
            case OK: return "正常";
            default: return "未知错误";
        }
    }

    private static boolean containsAny(String e, String... words) {
        for (String w : words) {
            if (e.contains(w)) return true;
        }
        return false;
    }
}
