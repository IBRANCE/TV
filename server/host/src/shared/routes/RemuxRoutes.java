package routes;

import platform.HttpExchange;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 在线源 → 单文件渐进式 MP4（可拖动）的按需转封装。
 *
 * <p>为什么不塞进 core.Transcode：转码那套产出的是 HLS 分片，浏览器仍走 MSE；
 * 而 webkit2gtk 2.54 的 MSE 一 seek 就 sourceclose + MEDIA_ERR_DECODE。
 * 渐进式 MP4（moov 在头，普通 video src）在同机 seek 正常。只 -c copy 换容器，
 * 不重编码；产物放独立目录 data/remux/&lt;id&gt;，不碰转码产物的生命周期清理。
 *
 * <pre>
 *   POST /api/remux            {"url":"http(s)://...","header":"{...}"} → {state,id,url}
 *   GET  /api/remux/status?id=...                                      → {state,bytes,error}
 *   GET  /api/remux/&lt;id&gt;/full.mp4                                  → 支持 Range 的静态文件
 * </pre>
 */
public final class RemuxRoutes {
    private RemuxRoutes() {}

    private static final int MAX_BODY = 64 * 1024;
    private static final long FFMPEG_TIMEOUT_SEC = 900;
    private static final int MAX_CACHED = 6;
    private static final Pattern RANGE = Pattern.compile("bytes=(\\d*)-(\\d*)");
    private static final Pattern SAFE_ID = Pattern.compile("[0-9a-f]{16}");

    private static final class Job {
        volatile String state = "running";
        volatile String error = "";
        volatile long bytes = 0;
    }

    private static final ConcurrentHashMap<String, Job> JOBS = new ConcurrentHashMap<>();

    public static void handleStart(HttpExchange ex) throws Exception {
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, new JSONObject().put("code", -1).put("msg", "use POST").toString());
            return;
        }
        JSONObject in;
        try {
            String body = read(ex.getRequestBody(), MAX_BODY);
            in = body == null || body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
        } catch (Exception e) {
            sendJson(ex, 400, new JSONObject().put("code", -1).put("msg", "bad json body").toString());
            return;
        }
        String url = in.optString("url", "").trim();
        Object hObj = in.opt("header");
        String header = hObj == null ? "" : hObj instanceof JSONObject ? hObj.toString() : String.valueOf(hObj);
        if (!validUrl(url)) {
            sendJson(ex, 400, new JSONObject().put("code", -1)
                    .put("msg", "url 必须是 http(s) 绝对地址").toString());
            return;
        }
        String id = idOf(url, header);
        Path out = dirOf(id).resolve("full.mp4");
        if (Files.isRegularFile(out) && size(out) > 0) {
            Job done = new Job();
            done.state = "ready";
            done.bytes = size(out);
            JOBS.put(id, done);
            sendJson(ex, 200, result(id, done).toString());
            return;
        }
        Job job = JOBS.get(id);
        boolean fresh = job == null;
        if (fresh) {
            job = new Job();
            JOBS.put(id, job);
        }
        if (!fresh && "running".equals(job.state)) {
            sendJson(ex, 200, result(id, job).toString());
            return;
        }
        job.state = "running";
        job.error = "";
        job.bytes = 0;
        prune();
        final String u = url, h = header;
        Thread t = new Thread(() -> run(id, u, h), "remux-" + id.substring(0, 8));
        t.setDaemon(true);
        t.start();
        sendJson(ex, 200, result(id, job).toString());
    }

    public static void handleStatus(HttpExchange ex) throws Exception {
        String id = query(ex.getRequestURI().getRawQuery(), "id");
        Job job = id == null ? null : JOBS.get(id);
        JSONObject r = new JSONObject();
        if (job == null) {
            r.put("state", "missing").put("error", "没有这个转封装任务");
        } else {
            r.put("state", job.state).put("id", id).put("bytes", job.bytes);
            if (!job.error.isEmpty()) r.put("error", job.error);
        }
        sendJson(ex, 200, r.toString());
    }

    /** 支持 Range 的静态文件：渐进式 MP4 的 seek 全靠它。 */
    public static void handleFile(HttpExchange ex) throws Exception {
        String rest = ex.getRequestURI().getPath().substring("/api/remux/".length());
        int slash = rest.indexOf('/');
        if (slash <= 0 || !rest.substring(slash + 1).equals("full.mp4")
                || !SAFE_ID.matcher(rest.substring(0, slash)).matches()) {
            sendJson(ex, 404, "{\"code\":-1,\"msg\":\"not found\"}");
            return;
        }
        String id = rest.substring(0, slash);
        Path p = dirOf(id).resolve("full.mp4");
        if (!Files.isRegularFile(p)) {
            sendJson(ex, 404, "{\"code\":-1,\"msg\":\"not ready\"}");
            return;
        }
        long size = Files.size(p);
        long start = 0, end = Math.max(0, size - 1);
        boolean partial = false;
        String range = ex.getRequestHeaders().getFirst("Range");
        if (range != null) {
            Matcher m = RANGE.matcher(range.trim());
            if (m.matches()) {
                String a = m.group(1), b = m.group(2);
                if (!a.isEmpty()) {
                    start = Long.parseLong(a);
                    if (!b.isEmpty()) end = Math.min(Long.parseLong(b), end);
                } else if (!b.isEmpty()) {
                    start = Math.max(0, size - Long.parseLong(b));
                }
                if (start > end || start >= size) {
                    ex.getResponseHeaders().set("Content-Range", "bytes */" + size);
                    sendJson(ex, 416, "{\"code\":-1,\"msg\":\"range not satisfiable\"}");
                    return;
                }
                partial = true;
            }
        }
        ex.getResponseHeaders().set("Content-Type", "video/mp4");
        ex.getResponseHeaders().set("Accept-Ranges", "bytes");
        ex.getResponseHeaders().set("Cache-Control", "public, max-age=31536000, immutable");
        ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        ex.getResponseHeaders().set("Access-Control-Expose-Headers",
                "Accept-Ranges,Content-Range,Content-Length");
        if (partial) ex.getResponseHeaders().set("Content-Range", "bytes " + start + "-" + end + "/" + size);
        long len = end - start + 1;
        if ("HEAD".equalsIgnoreCase(ex.getRequestMethod())) {
            ex.getResponseHeaders().set("Content-Length", String.valueOf(len));
            ex.sendResponseHeaders(partial ? 206 : 200, -1);
            ex.close();
            return;
        }
        ex.sendResponseHeaders(partial ? 206 : 200, len);
        try (OutputStream os = ex.getResponseBody(); InputStream is = Files.newInputStream(p)) {
            long skip = start;
            while (skip > 0) {
                long n = is.skip(skip);
                if (n <= 0) break;
                skip -= n;
            }
            byte[] buf = new byte[64 * 1024];
            long left = len;
            while (left > 0) {
                int n = is.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) break;
                os.write(buf, 0, n);
                left -= n;
            }
        } finally {
            ex.close();
        }
    }

    private static void run(String id, String url, String header) {
        Job job = JOBS.get(id);
        if (job == null) return;
        try {
            String ff = core.Transcode.ffmpegPath();
            if (ff == null || ff.isEmpty()) throw new IOException("ffmpeg 不可用");
            Path dir = dirOf(id);
            Files.createDirectories(dir);
            Path out = dir.resolve("full.mp4");
            if (Files.isRegularFile(out) && Files.size(out) > 0) {
                job.bytes = Files.size(out);
                job.state = "ready";
                return;
            }
            String tmpName = "full.tmp-" + UUID.randomUUID().toString().replace("-", "") + ".mp4";
            List<String> cmd = new ArrayList<>();
            cmd.add(ff);
            cmd.add("-hide_banner");
            cmd.add("-loglevel");
            cmd.add("error");
            cmd.add("-y");
            cmd.add("-seekable");
            cmd.add("1");
            cmd.add("-multiple_requests");
            cmd.add("1");
            cmd.add("-rw_timeout");
            cmd.add("15000000");
            cmd.add("-reconnect");
            cmd.add("1");
            cmd.add("-reconnect_streamed");
            cmd.add("1");
            cmd.add("-reconnect_delay_max");
            cmd.add("5");
            String headers = ffmpegHeaders(header);
            if (!headers.isEmpty()) {
                cmd.add("-headers");
                cmd.add(headers);
            }
            cmd.add("-i");
            cmd.add(url);
            cmd.add("-map");
            cmd.add("0:v:0");
            cmd.add("-map");
            cmd.add("0:a:0?");
            cmd.add("-c");
            cmd.add("copy");
            cmd.add("-movflags");
            cmd.add("+faststart");
            cmd.add("-f");
            cmd.add("mp4");
            cmd.add(tmpName);

            ProcessBuilder pb = new ProcessBuilder(cmd);
            core.Outbound.applyEnv(pb);
            pb.directory(dir.toFile());
            pb.redirectErrorStream(true);
            Process p = pb.start();
            Thread drain = new Thread(() -> {
                try {
                    byte[] b = new byte[4096];
                    while (p.getInputStream().read(b) >= 0) { /* 只收不存 */ }
                } catch (IOException ignored) { }
            }, "remux-drain");
            drain.setDaemon(true);
            drain.start();
            if (!p.waitFor(FFMPEG_TIMEOUT_SEC, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly();
                throw new IOException("ffmpeg 超时（" + FFMPEG_TIMEOUT_SEC + " 秒）");
            }
            int code = p.exitValue();
            Path tmp = dir.resolve(tmpName);
            if (code != 0 || !Files.isRegularFile(tmp) || Files.size(tmp) == 0) {
                throw new IOException("ffmpeg 退出码 " + code + "，未产出有效 MP4");
            }
            Files.move(tmp, out, StandardCopyOption.REPLACE_EXISTING);
            job.bytes = Files.size(out);
            job.state = "ready";
        } catch (Exception e) {
            job.error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            job.state = "failed";
            System.err.println("[remux] " + id + " failed: " + job.error);
        }
    }

    /** ffmpeg 的 -headers 要 CRLF 分隔的 "Key: Value"，并禁止注入新行。 */
    private static String ffmpegHeaders(String json) {
        if (json == null || json.trim().isEmpty()) return "";
        try {
            JSONObject o = new JSONObject(json);
            StringBuilder sb = new StringBuilder();
            java.util.Iterator<String> keys = o.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                String key = k.replaceAll("[\\r\\n:]", "");
                String val = String.valueOf(o.get(k)).replaceAll("[\\r\\n]", "");
                if (!key.isEmpty()) sb.append(key).append(": ").append(val).append("\r\n");
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static boolean validUrl(String u) {
        try {
            String s = new URI(u).getScheme();
            return "http".equalsIgnoreCase(s) || "https".equalsIgnoreCase(s);
        } catch (Exception e) {
            return false;
        }
    }

    private static String idOf(String url, String header) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest((url + "\n" + header).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) sb.append(String.format("%02x", d[i]));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString((url + header).hashCode());
        }
    }

    private static Path dirOf(String id) {
        return core.DataPaths.dir("remux/" + id);
    }

    private static long size(Path p) {
        try {
            return Files.size(p);
        } catch (IOException e) {
            return 0;
        }
    }

    /** 只留最近若干个产物，避免长期把盘吃满。 */
    private static void prune() {
        try {
            Path root = core.DataPaths.dir("remux");
            List<Path> dirs = new ArrayList<>();
            try (java.util.stream.Stream<Path> s = Files.list(root)) {
                s.filter(Files::isDirectory).forEach(dirs::add);
            }
            if (dirs.size() <= MAX_CACHED) return;
            dirs.sort(Comparator.comparingLong(p -> {
                try {
                    return Files.getLastModifiedTime(p).toMillis();
                } catch (IOException e) {
                    return 0;
                }
            }));
            for (int i = 0; i < dirs.size() - MAX_CACHED; i++) {
                Path d = dirs.get(i);
                try (java.util.stream.Stream<Path> s = Files.list(d)) {
                    s.forEach(f -> {
                        try { Files.deleteIfExists(f); } catch (IOException ignored) { }
                    });
                } catch (IOException ignored) { }
                try { Files.deleteIfExists(d); } catch (IOException ignored) { }
                JOBS.remove(d.getFileName().toString());
            }
        } catch (Exception ignored) { }
    }

    private static JSONObject result(String id, Job job) throws Exception {
        JSONObject r = new JSONObject();
        r.put("state", job.state);
        r.put("id", id);
        r.put("url", "/api/remux/" + id + "/full.mp4");
        r.put("bytes", job.bytes);
        if (!job.error.isEmpty()) r.put("error", job.error);
        return r;
    }

    private static String read(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            bos.write(buf, 0, n);
            if (bos.size() >= limit) break;
        }
        return bos.toString(StandardCharsets.UTF_8);
    }

    private static String query(String raw, String key) {
        if (raw == null) return null;
        for (String p : raw.split("&")) {
            int i = p.indexOf('=');
            if (i > 0 && p.substring(0, i).equals(key)) {
                try {
                    return java.net.URLDecoder.decode(p.substring(i + 1), "UTF-8");
                } catch (Exception e) {
                    return p.substring(i + 1);
                }
            }
        }
        return null;
    }

    private static void sendJson(HttpExchange ex, int code, String body) throws IOException {
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(code, b.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(b);
        } finally {
            ex.close();
        }
    }
}
