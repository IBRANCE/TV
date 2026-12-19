package routes;

import core.UrlSafety;

import platform.HttpExchange;

import org.json.JSONArray;
import org.json.JSONObject;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 播客域路由：RSS Feed 拉取与解析。
 *
 * <p>为什么走后端：桌面壳页面是 tauri://localhost，直接 fetch 外部 RSS 会被
 * CORS 拦掉；RSS 里还有 XML 实体（XXE）和内网地址（SSRF）两类攻击面，必须
 * 在宿主侧统一收口。订阅/进度等个人数据仍留在前端 localStorage，本域只做
 * 无状态的「给一个 URL，回一份规范化 JSON」。
 *
 * <p>路由表项在 ApiServer.handleInner() 的显式 equals 表里，这里只放处理逻辑。
 */
public final class PodcastRoutes {

    private PodcastRoutes() {
    }

    /** 主类仍持有的公共设施：出站连接与响应写法（routes 不得 import ApiServer）。 */
    public interface Host {
        HttpURLConnection openStream(String url, String referer, String ua, boolean forceDoh) throws IOException;

        /** 绕过用户配置的代理直连。RSSHub 这类站点的 Cloudflare 会拦代理出口的 IP。 */
        HttpURLConnection openDirect(String url) throws IOException;

        boolean proxyEnabled();

        void sendJson(HttpExchange ex, int code, String body) throws IOException;
    }

    private static volatile Host host;

    public static void bind(Host h) {
        host = h;
    }

    private static final int MAX_FEED_BYTES = 5 * 1024 * 1024;
    private static final int MAX_ITEMS = 200;
    private static final int MAX_REDIRECTS = 3;
    private static final int CONNECT_TIMEOUT = 8_000;
    private static final int READ_TIMEOUT = 10_000;
    /** 整个拉取（含重定向）的总时限：单次读超时管不住慢速滴流的服务端。 */
    private static final long TOTAL_TIMEOUT = 20_000;
    /** 5MB 的极短标签可放大成上百万节点，解析完成后按节点数拒收。 */
    private static final int MAX_ELEMENTS = 200_000;
    private static final String ATOM_NS = "http://www.w3.org/2005/Atom";
    private static final String ITUNES_NS = "http://www.itunes.com/dtds/podcast-1.0.dtd";
    private static final String MEDIA_NS = "http://search.yahoo.com/mrss/";
    private static final String UA = "TV-Podcast/1.0";

    /** GET /api/podcast/feed?url=... —— 拉取并解析 RSS，返回规范化 JSON。 */
    public static void handleFeed(HttpExchange ex) throws IOException {
        String raw = ex.getRequestURI().getQuery();
        try {
            String url = queryParam(raw, "url");
            if (url == null || url.trim().isEmpty()) {
                sendJson(ex, 400, "{\"code\":-1,\"msg\":\"缺少 url 参数\"}");
                return;
            }
            String target = url.trim();
            URI parsed = safeUri(target);
            FetchedFeed fetched;
            JSONObject feed;
            try {
                fetched = fetchLimited(parsed, false);
                feed = parseFeed(fetched.body, fetched.finalUri);
            } catch (BadRequest e) {
                // SSRF 判定失败不能靠直连"绕过"，直接回 400
                throw e;
            } catch (Exception first) {
                /*
                 * 实测（2026-12-19）：用户代理出口是机房 IP，RSSHub 的 Cloudflare
                 * 对代理返回 200 + HTML「Security Verification」挑战页，XML 解析
                 * 报「根元素前面的标记必须格式正确」；同一 URL 直连是正常 RSS。
                 * 播客 Feed 本来就是公开内容，失败后直连重试一次；直连也失败才
                 * 回 502。没配代理时两条路一样，不重试。
                 */
                if (!host.proxyEnabled()) throw first;
                fetched = fetchLimited(parsed, true);
                feed = parseFeed(fetched.body, fetched.finalUri);
            }
            sendJson(ex, 200, feed.toString());
        } catch (BadRequest e) {
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"" + escape(e.getMessage()) + "\"}");
        } catch (IllegalArgumentException e) {
            // URLDecoder 遇到 "%zz" 这类非法百分号编码会抛这个，不能让它变成 500
            sendJson(ex, 400, "{\"code\":-1,\"msg\":\"url 参数编码不合法\"}");
        } catch (Exception e) {
            // 前端只看到笼统的 502，真正原因（DNS/TLS/超时/非 XML）必须留痕，
            // 否则「同一个 URL 浏览器能开、应用里失败」时无从下手。
            core.LogBuffer.warn("podcast", "feed 抓取失败 → " + e.getClass().getSimpleName()
                    + (e.getMessage() == null ? "" : ": " + e.getMessage()));
            sendJson(ex, 502, "{\"code\":-1,\"msg\":\"抓取播客 Feed 失败\"}");
        }
    }

    private static final class BadRequest extends Exception {
        BadRequest(String msg) {
            super(msg);
        }
    }

    /** 只接受 http/https、且解析后的 IP 不是私网/回环/链路本地。 */
    private static URI safeUri(String raw) throws BadRequest {
        URI uri;
        try {
            uri = URI.create(raw);
        } catch (Exception e) {
            throw new BadRequest("URL 格式不合法");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new BadRequest("只支持 http/https 地址");
        }
        if (uri.getHost() == null || uri.getHost().isEmpty()) {
            throw new BadRequest("URL 缺少主机名");
        }
        // 严格档与代理/重定向共用同一份网段判定，避免两边各漏一段
        if (!UrlSafety.isSafeHttpUrl(uri.toString())) {
            throw new BadRequest("不允许访问本机或内网地址");
        }
        return uri;
    }

    /** 重定向后也要重新校验，防止「先公网后内网」的 SSRF 绕过。 */
    private static URI resolveRedirect(URI base, String location) throws BadRequest {
        URI next;
        try {
            next = base.resolve(location);
        } catch (Exception e) {
            throw new BadRequest("重定向地址不合法");
        }
        return safeUri(next.toString());
    }

    /** 拉取结果：正文 + 跟随重定向后的最终地址（相对链接解析与 feedUrl 都靠它）。 */
    private static final class FetchedFeed {
        final byte[] body;
        final URI finalUri;

        FetchedFeed(byte[] body, URI finalUri) {
            this.body = body;
            this.finalUri = finalUri;
        }
    }

    /** 带重定向、超时、体积上限的拉取；拒绝非 XML 内容。direct=true 时绕过代理。 */
    private static FetchedFeed fetchLimited(URI uri, boolean direct) throws IOException, BadRequest {
        URI current = uri;
        long deadline = System.currentTimeMillis() + TOTAL_TIMEOUT;
        for (int i = 0; i <= MAX_REDIRECTS; i++) {
            if (System.currentTimeMillis() > deadline) throw new IOException("抓取超时");
            HttpURLConnection conn = direct
                    ? host.openDirect(current.toString())
                    : host.openStream(current.toString(), "", UA, false);
            conn.setConnectTimeout(CONNECT_TIMEOUT);
            conn.setReadTimeout(READ_TIMEOUT);
            conn.setInstanceFollowRedirects(false);
            // openStream 的 ua 参数在实现里没有落到请求头，这里统一补上
            conn.setRequestProperty("User-Agent", UA);
            int code = conn.getResponseCode();
            if (code >= 300 && code < 400) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.isEmpty()) throw new BadRequest("重定向缺少 Location");
                current = resolveRedirect(current, loc);
                continue;
            }
            if (code < 200 || code >= 300) {
                conn.disconnect();
                throw new IOException("HTTP " + code);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int total = 0;
            try (InputStream in = conn.getInputStream()) {
                int n;
                while ((n = in.read(buf)) != -1) {
                    // 每次 read 可能已经阻塞到读超时，必须自己累计总时限
                    if (System.currentTimeMillis() > deadline) throw new IOException("抓取超时");
                    total += n;
                    if (total > MAX_FEED_BYTES) {
                        conn.disconnect();
                        throw new IOException("Feed 过大");
                    }
                    out.write(buf, 0, n);
                }
            } finally {
                conn.disconnect();
            }
            return new FetchedFeed(out.toByteArray(), current);
        }
        throw new BadRequest("重定向次数过多");
    }

    /** 关闭 DTD/外部实体，解析 RSS 2.0 / Atom 的最小公共字段。 */
    private static JSONObject parseFeed(byte[] xml, URI sourceUrl) throws Exception {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        f.setFeature("http://xml.org/sax/features/external-general-entities", false);
        f.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        f.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        // 部分实现不认这两个属性；不支持时忽略，disallow-doctype 仍是主防线
        try {
            f.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            f.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        } catch (Exception ignored) {
        }
        f.setXIncludeAware(false);
        f.setExpandEntityReferences(false);
        f.setNamespaceAware(true);
        DocumentBuilder b = f.newDocumentBuilder();
        Document doc = b.parse(new InputSource(new ByteArrayInputStream(xml)));

        // 5MB 的极短标签可以放大成上百万节点，解析完成先设总量上限
        if (doc.getElementsByTagName("*").getLength() > MAX_ELEMENTS) {
            throw new Exception("Feed 过大");
        }

        Element root = doc.getDocumentElement();
        boolean atom = isAtom(root);
        Element channel = atom ? root : firstChild(root, "channel");
        if (channel == null) throw new Exception("不是有效的 RSS/Atom Feed");

        JSONObject out = new JSONObject();
        out.put("title", text(firstChild(channel, "title")));
        out.put("author", authorOf(channel, atom));
        out.put("description", descriptionOf(channel, atom));
        // 用跟随重定向后的最终地址：同一 Feed 的不同写法收敛到同一个订阅键
        out.put("feedUrl", sourceUrl.toString());
        out.put("siteUrl", linkOf(channel, atom, sourceUrl));

        JSONObject image = new JSONObject();
        String artwork = "";
        if (atom) {
            artwork = resolveHttpUrl(sourceUrl, text(firstChild(channel, "logo")));
            if (artwork.isEmpty()) artwork = resolveHttpUrl(sourceUrl, text(firstChild(channel, "icon")));
        } else {
            Element imageEl = firstChild(channel, "image");
            if (imageEl != null) artwork = resolveHttpUrl(sourceUrl, text(firstChild(imageEl, "url")));
        }
        if (artwork.isEmpty()) {
            artwork = resolveHttpUrl(sourceUrl, attr(childNS(channel, ITUNES_NS, "image"), "href"));
        }
        image.put("url", artwork);
        out.put("image", image);

        JSONArray items = new JSONArray();
        // RSS 1.0/RDF 的 item 与 channel 平级，必须在整个文档里取，不能只看 channel 子节点
        NodeList entries = atom
                ? doc.getElementsByTagNameNS("*", "entry")
                : doc.getElementsByTagNameNS("*", "item");
        for (int i = 0; i < entries.getLength() && i < MAX_ITEMS; i++) {
            Element e = (Element) entries.item(i);
            JSONObject ep = new JSONObject();
            String guid = text(firstChild(e, "guid"));
            ep.put("guid", guid.isEmpty() ? text(firstChild(e, "id")) : guid);
            ep.put("title", text(firstChild(e, "title")));
            ep.put("description", descriptionOf(e, atom));
            String pub = text(firstChild(e, "pubDate"));
            if (pub.isEmpty()) pub = text(firstChild(e, "updated"));
            if (pub.isEmpty()) pub = text(firstChild(e, "published"));
            ep.put("pubDate", pub);
            ep.put("duration", text(childNS(e, ITUNES_NS, "duration")));
            ep.put("link", linkOf(e, atom, sourceUrl));
            ep.put("audio", audioOf(e, sourceUrl));
            String epArt = attr(childNS(e, ITUNES_NS, "image"), "href");
            if (epArt.isEmpty()) epArt = attr(firstChild(e, "image"), "href");
            ep.put("image", resolveHttpUrl(sourceUrl, epArt));
            items.put(ep);
        }
        out.put("episodes", items);
        return out;
    }

    /** Atom 既认命名空间也认 localName，`<atom:feed>` 这类带前缀的根节点也要识别。 */
    private static boolean isAtom(Element root) {
        if (root == null) return false;
        if (ATOM_NS.equals(root.getNamespaceURI())) return true;
        return "feed".equalsIgnoreCase(localName(root));
    }

    /** Atom 回退 summary/content；RSS 仍保留原行为：description 与 itunes:summary 合并。 */
    /**
     * 频道作者：RSS 多数写 itunes:author，Atom 是 {@code <author><name>…}。
     * managingEditor 只作兜底——它常是邮箱，不少源干脆不填（实测一天世界）。
     */
    private static String authorOf(Element channel, boolean atom) {
        if (atom) {
            Element a = firstChild(channel, "author");
            String name = text(firstChild(a, "name"));
            if (!name.isEmpty()) return name;
            return text(a);
        }
        String itunes = text(childNS(channel, ITUNES_NS, "author"));
        if (!itunes.isEmpty()) return itunes;
        return text(firstChild(channel, "managingEditor"));
    }

    private static String descriptionOf(Element e, boolean atom) {
        String desc = text(firstChild(e, "description"));
        if (atom) {
            if (desc.isEmpty()) desc = text(firstChild(e, "summary"));
            if (desc.isEmpty()) desc = text(firstChild(e, "content"));
            if (desc.isEmpty()) desc = text(firstChild(e, "subtitle"));
            return desc.trim();
        }
        String itunes = text(childNS(e, ITUNES_NS, "summary"));
        if (!itunes.isEmpty()) desc = desc.isEmpty() ? itunes : desc + " " + itunes;
        if (desc.isEmpty()) desc = text(firstChild(e, "summary"));
        return desc.trim();
    }

    private static String localName(Node n) {
        String local = n.getLocalName();
        if (local != null && !local.isEmpty()) return local;
        String name = n.getNodeName();
        int colon = name.indexOf(':');
        return colon >= 0 ? name.substring(colon + 1) : name;
    }

    private static Element firstChild(Element parent, String local) {
        if (parent == null) return null;
        for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element && local.equals(localName(n))) return (Element) n;
        }
        return null;
    }

    /** 先按命名空间找，找不到再退回 localName（部分源不声明 itunes 命名空间）。 */
    private static Element childNS(Element parent, String ns, String local) {
        if (parent == null) return null;
        Element fallback = null;
        for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (!(n instanceof Element)) continue;
            Element el = (Element) n;
            if (!local.equals(localName(el))) continue;
            if (ns.equals(el.getNamespaceURI())) return el;
            if (fallback == null) fallback = el;
        }
        return fallback;
    }

    private static String text(Element e) {
        return e == null ? "" : e.getTextContent() == null ? "" : e.getTextContent().trim();
    }

    private static String attr(Element e, String name) {
        return e == null ? "" : e.getAttribute(name).trim();
    }

    /** 相对地址按最终 Feed 地址补全；只接受 http/https，其余（javascript: 等）置空。 */
    private static String resolveHttpUrl(URI base, String raw) {
        if (base == null || raw == null) return "";
        String value = raw.trim();
        if (value.isEmpty()) return "";
        try {
            URI resolved = base.resolve(value);
            String scheme = resolved.getScheme() == null ? "" : resolved.getScheme().toLowerCase(Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https")) return "";
            if (resolved.getHost() == null || resolved.getHost().isEmpty()) return "";
            return resolved.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static String linkOf(Element e, boolean atom, URI base) {
        if (e == null) return "";
        NodeList links = e.getElementsByTagNameNS("*", "link");
        for (int i = 0; i < links.getLength(); i++) {
            Element l = (Element) links.item(i);
            if (atom) {
                String rel = l.getAttribute("rel");
                if (!rel.isEmpty() && !"alternate".equals(rel)) continue;
                String abs = resolveHttpUrl(base, l.getAttribute("href"));
                if (!abs.isEmpty()) return abs;
            } else {
                String abs = resolveHttpUrl(base, text(l));
                if (!abs.isEmpty()) return abs;
            }
        }
        return "";
    }

    private static String audioOf(Element e, URI base) {
        String enclosure = resolveHttpUrl(base, attr(firstChild(e, "enclosure"), "url"));
        if (!enclosure.isEmpty()) return enclosure;
        NodeList links = e.getElementsByTagNameNS("*", "link");
        for (int i = 0; i < links.getLength(); i++) {
            Element l = (Element) links.item(i);
            String rel = l.getAttribute("rel");
            String type = l.getAttribute("type");
            if ("enclosure".equals(rel) && (type.isEmpty() || type.startsWith("audio/"))) {
                String abs = resolveHttpUrl(base, l.getAttribute("href"));
                if (!abs.isEmpty()) return abs;
            }
        }
        // 部分播客用 media:content 代替 enclosure；优先 type=audio/*，否则保留第一个可用 URL
        String fallback = "";
        NodeList contents = e.getElementsByTagNameNS(MEDIA_NS, "content");
        if (contents.getLength() == 0) contents = e.getElementsByTagNameNS("*", "content");
        for (int i = 0; i < contents.getLength(); i++) {
            Element c = (Element) contents.item(i);
            String url = resolveHttpUrl(base, c.getAttribute("url"));
            if (url.isEmpty()) continue;
            String type = c.getAttribute("type");
            if (type.isEmpty() || type.toLowerCase(Locale.ROOT).startsWith("audio/")) return url;
            if (fallback.isEmpty()) fallback = url;
        }
        return fallback;
    }

    private static String queryParam(String query, String key) {
        if (query == null) return null;
        for (String part : query.split("&")) {
            int eq = part.indexOf('=');
            if (eq < 0) continue;
            if (java.net.URLDecoder.decode(part.substring(0, eq), StandardCharsets.UTF_8).equals(key)) {
                return java.net.URLDecoder.decode(part.substring(eq + 1), StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private static String escape(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", " ");
    }

    private static void sendJson(HttpExchange ex, int code, String body) throws IOException {
        host.sendJson(ex, code, body);
    }
}
