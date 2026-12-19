package core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/**
 * 链路存储：内存环形 + 每日 NDJSON 落盘。
 *
 * <p><b>为什么独立于 LogBuffer</b>：日志是"行 + 5 秒 ×N 合并"，链路必须是
 * "树 + 每次尝试都在"。两者对容量、去重、保留时间的判据完全不同，混在一起
 * 会同时坏掉两个用途。
 *
 * <p><b>为什么落盘</b>：内存环形重启即空，而"崩了/被杀了之后再看现场"恰恰是
 * 最需要链路的时候。落盘按天切片，超过 5MB 轮转一份 .1；只保留 7 天
 * （TV 端存储小，调用方可以把上限调低）。
 *
 * <p><b>合并语义</b>：客户端会在动作结束时上报同 traceId 的完整树（含 scene/
 * device/intent），后端请求结束也可能先落一部分 span。同一 id 到达两次时
 * 合并而不是覆盖——否则"客户端先到、后端后到"时会把服务端 span 丢掉。
 */
public final class TraceStore {

    /** 内存保留条数。失败优先，满了先挤掉最老的成功链路。 */
    private static final int CAPACITY = 200;

    /** 落盘单片上限；超过就转成 .1（只留两份）。 */
    private static final long FILE_MAX = 5L * 1024 * 1024;

    /** 保留天数。 */
    private static final int KEEP_DAYS = 7;

    private static final List<JSONObject> RING = new ArrayList<>();

    private static File dir;
    private static BufferedWriter writer;
    private static String writerDay = "";
    private static long fileBytes = 0;
    private static long dropped = 0;
    /** 超过这个时长还没有 endedAt 的链路判为挂起（毫秒）。 */
    private static final long HUNG_MS = 120_000L;
    private static volatile boolean sweeperStarted;

    private TraceStore() {
    }

    /**
     * 挂起链路 watchdog（2026-12-01）。
     *
     * <p>后端请求卡死（线程池/闸门/网络）时 span 不会结束、trace 也没有 endedAt，
     * 诊断中心看到的是一条"永远在跑"的链路而不是失败。这里每 30 秒把超过
     * {@link #HUNG_MS} 仍未结束的链路标成 TRACE_TIMEOUT/ok=false，并补一条伪 span，
     * 让 AI/日志能直接指出"卡住了"。
     */
    private static void startSweeper() {
        if (sweeperStarted) return;
        sweeperStarted = true;
        try {
            java.util.concurrent.ScheduledExecutorService se =
                    java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                        Thread t = new Thread(r, "meow-trace-sweep");
                        t.setDaemon(true);
                        return t;
                    });
            se.scheduleWithFixedDelay(TraceStore::sweepHung, 30, 30,
                    java.util.concurrent.TimeUnit.SECONDS);
        } catch (Throwable ignored) {
        }
    }

    private static synchronized void sweepHung() {
        try {
            long now = System.currentTimeMillis();
            for (JSONObject t : RING) {
                if (t == null) continue;
                long started = t.optLong("startedAt", 0);
                long ended = t.optLong("endedAt", 0);
                if (started <= 0 || ended > 0 || now - started < HUNG_MS) continue;
                t.put("endedAt", now);
                t.put("ok", false);
                t.put("code", "TRACE_TIMEOUT");
                JSONArray spans = t.optJSONArray("spans");
                if (spans == null) {
                    spans = new JSONArray();
                    t.put("spans", spans);
                }
                long lastDur = 0;
                if (spans.length() > 0) {
                    JSONObject last = spans.optJSONObject(spans.length() - 1);
                    if (last != null) lastDur = last.optLong("durMs", 0);
                }
                spans.put(new JSONObject()
                        .put("spanId", t.optString("traceId") + "-hung")
                        .put("stage", "trace")
                        .put("ok", false)
                        .put("code", "HUNG")
                        .put("startMs", Math.max(0, now - started - lastDur))
                        .put("durMs", Math.max(HUNG_MS, now - started)));
                LogBuffer.warn("trace", "链路超时判死 " + t.optString("traceId")
                        + " scene=" + t.optString("scene")
                        + " 已挂起 " + ((now - started) / 1000) + "s");
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 绑定落盘目录。必须由 {@code initAfterArgs()} 调用：静态块早于
     * {@code --data-dir} 解析，否则文件会静默落到 cwd。
     */
    public static synchronized void attachFile(File dataDir) {
        if (dataDir == null) return;
        try {
            File d = new File(dataDir, "logs");
            if (!d.exists() && !d.mkdirs()) {
                core.LogBuffer.warn("trace", "创建链路目录失败：" + d);
                return;
            }
            dir = d;
            purgeOld();
            openWriter();
            startSweeper();
        } catch (Throwable t) {
            core.LogBuffer.warn("trace", "链路落盘不可用：" + t);
        }
    }

    /** 落盘文件路径（诊断包/设置页展示用）。 */
    public static synchronized String filePath() {
        return dir == null ? "" : new File(dir, fileName()).getAbsolutePath();
    }

    /** 加入一条链路（可重复 id，自动合并）。 */
    public static synchronized void add(JSONObject trace) {
        if (trace == null) return;
        String id = trace.optString("traceId", "");
        if (id.isEmpty()) return;
        sanitize(trace);
        JSONObject existing = find(id);
        if (existing != null) {
            merge(existing, trace);
            writeLine(existing);
            return;
        }
        RING.add(trace);
        if (RING.size() > CAPACITY) evict();
        writeLine(trace);
    }

    private static long spanSeq = 0;

    /**
     * 往一条已存在的链路追加 span（跨线程用：搜索的源任务在池线程里完成，
     * 请求线程早已返回，不能依赖 ThreadLocal）。
     *
     * <p>链路不存在时**不新建**：没有客户端 traceId 的搜索不该产生链路；
     * 而客户端把同 id 上报时会走 {@link #add} 合并。
     *
     * @param startMs 相对链路起点的偏移
     */
    public static synchronized void addSpanTo(String traceId, String stage, String site,
                                              boolean ok, String code, long startMs, long durMs) {
        if (traceId == null || !traceId.matches("[0-9a-f]{8,32}")) return;
        // 指标独立于链路：即使 trace 不存在（客户端没上报）也要累计搜索成败
        MetricStore.inc(stage, ok, durMs, code);
        JSONObject t = find(traceId);
        if (t == null) return;
        try {
            JSONArray spans = t.optJSONArray("spans");
            if (spans == null) {
                spans = new JSONArray();
                t.put("spans", spans);
            }
            if (spans.length() >= 64) {
                // 满了优先挤掉成功段（与前端同一策略）
                int drop = -1;
                for (int i = 0; i < spans.length(); i++) {
                    JSONObject s = spans.optJSONObject(i);
                    if (s != null && s.optBoolean("ok", true)) {
                        drop = i;
                        break;
                    }
                }
                if (drop < 0) return;
                spans.remove(drop);
            }
            JSONObject one = new JSONObject()
                    .put("spanId", traceId + "-s" + (++spanSeq))
                    .put("stage", Trace.trim(stage, 40))
                    .put("ok", ok)
                    .put("startMs", Math.max(0, Math.min(startMs, 3_600_000L)))
                    .put("durMs", Math.max(0, Math.min(durMs, 3_600_000L)));
            if (site != null && !site.isEmpty()) one.put("site", Trace.trim(site, 40));
            if (code != null && !code.isEmpty()) one.put("code", Trace.trim(code, 48));
            spans.put(one);
            // 失败不翻转整条链路的 ok：搜索里个别源失败是常态，
            // 这次搜索成不成由客户端按"有没有结果"判定（它会随 ingest 覆盖）。
        } catch (Exception ignored) {
        }
    }

    /** 按 id 或条件查询。返回数组（id 命中时 0 或 1 条）。 */
    public static synchronized JSONArray query(String id, long since, String stage,
                                               Boolean ok, String scene, int limit) {
        int cap = limit <= 0 ? 50 : Math.min(limit, CAPACITY);
        JSONArray out = new JSONArray();
        try {
            for (int i = RING.size() - 1; i >= 0 && out.length() < cap; i--) {
                JSONObject t = RING.get(i);
                if (id != null && !id.isEmpty() && !id.equals(t.optString("traceId"))) continue;
                if (since > 0 && t.optLong("startedAt", 0) < since) continue;
                if (scene != null && !scene.isEmpty() && !scene.equals(t.optString("scene"))) continue;
                if (ok != null && t.optBoolean("ok", true) != ok.booleanValue()) continue;
                if (stage != null && !stage.isEmpty() && !hasStage(t, stage)) continue;
                // 列表默认给摘要：完整树可能几十 KB，一次 50 条会把响应撑爆
                out.put(summarize(t));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /** 单条完整链路（诊断详情用）。 */
    public static synchronized JSONObject get(String id) {
        JSONObject t = find(id);
        return t == null ? null : copy(t);
    }

    /** 落盘文件末尾若干行（重启后的现场）。 */
    public static synchronized JSONArray fileTail(int lines) {
        JSONArray out = new JSONArray();
        if (dir == null) return out;
        File f = new File(dir, fileName());
        if (!f.isFile()) return out;
        try {
            java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r");
            try {
                long len = raf.length();
                int want = Math.max(1, Math.min(lines, 500));
                long start = Math.max(0, len - 256 * 1024L);
                raf.seek(start);
                java.io.BufferedReader br = new java.io.BufferedReader(
                        new java.io.InputStreamReader(new java.io.FileInputStream(raf.getFD()),
                                java.nio.charset.StandardCharsets.UTF_8));
                ArrayList<String> all = new ArrayList<>();
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.trim().isEmpty()) continue;
                    all.add(line);
                    if (all.size() > want * 4) {
                        // 粗裁剪，避免超大文件把内存打满
                        all.subList(0, all.size() - want).clear();
                    }
                }
                int from = Math.max(0, all.size() - want);
                for (int i = from; i < all.size(); i++) {
                    try {
                        out.put(new JSONObject(all.get(i)));
                    } catch (Exception ignored) {
                    }
                }
            } finally {
                raf.close();
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /** 存储概况（/api/trace 与诊断包用）。 */
    public static synchronized JSONObject stats() {
        JSONObject o = new JSONObject();
        try {
            o.put("count", RING.size());
            o.put("capacity", CAPACITY);
            o.put("dropped", dropped);
            o.put("file", filePath());
            o.put("bytes", fileBytes);
            o.put("bytesCap", FILE_MAX);
        } catch (Exception ignored) {
        }
        return o;
    }

    /**
     * 客户端上报的链路入库。
     *
     * <p>上报是写端点：只接受结构化字段、限制 span 数与字符串长度，
     * 不保存任何原文/URL。校验失败返回 null，调用方回 400。
     */
    public static JSONObject ingest(JSONObject in) {
        if (in == null) return null;
        String id = in.optString("traceId", "").trim().toLowerCase(Locale.US);
        if (!id.matches("[0-9a-f]{8,32}")) return null;
        JSONArray spans = in.optJSONArray("spans");
        if (spans == null || spans.length() == 0) return null;
        if (spans.length() > 64) {
            JSONArray cut = new JSONArray();
            for (int i = 0; i < 64; i++) cut.put(spans.opt(i));
            spans = cut;
        }
        JSONObject out = new JSONObject();
        try {
            out.put("traceId", id);
            out.put("scene", cut(in.optString("scene", "client"), 24));
            out.put("goal", cut(in.optString("goal", ""), 24));
            out.put("startedAt", in.optLong("startedAt", System.currentTimeMillis()));
            out.put("endedAt", in.optLong("endedAt", System.currentTimeMillis()));
            out.put("ok", in.optBoolean("ok", true));
            String code = in.optString("code", "");
            if (!code.isEmpty()) out.put("code", cut(code, 48));
            out.put("source", "client");
            JSONObject subject = in.optJSONObject("subject");
            if (subject != null) out.put("subject", sanitizeSubject(subject));
            JSONObject device = in.optJSONObject("device");
            if (device != null) out.put("device", sanitizeSubject(device));
            // 只有 sessionId 参与分组，不落任何用户可识别信息
            String session = in.optString("sessionId", "");
            if (session.matches("[0-9a-z]{6,24}")) out.put("sessionId", session);
            JSONArray outSpans = new JSONArray();
            for (int i = 0; i < spans.length(); i++) {
                JSONObject s = spans.optJSONObject(i);
                if (s == null) continue;
                String stage = s.optString("stage", "");
                if (!stage.matches("[a-z][a-z0-9.]{1,39}")) continue;
                JSONObject o = new JSONObject();
                o.put("stage", stage);
                o.put("ok", s.optBoolean("ok", true));
                long start = Math.max(0, Math.min(s.optLong("startMs", 0), 3_600_000L));
                long dur = Math.max(0, Math.min(s.optLong("durMs", 0), 3_600_000L));
                o.put("startMs", start);
                o.put("durMs", dur);
                String sc = s.optString("code", "");
                if (!sc.isEmpty()) o.put("code", cut(sc, 48));
                String site = s.optString("site", "");
                if (!site.isEmpty()) o.put("site", cut(site, 40));
                JSONObject meta = s.optJSONObject("meta");
                if (meta != null) {
                    String safe = Trace.sanitizeMeta(meta.toString());
                    if (safe != null) o.put("meta", new JSONObject(safe));
                }
                outSpans.put(o);
            }
            out.put("spans", outSpans);
        } catch (Exception e) {
            return null;
        }
        add(out);
        return out;
    }

    // ---------------------------------------------------------------- 内部

    private static JSONObject find(String id) {
        for (JSONObject t : RING) {
            if (id.equals(t.optString("traceId"))) return t;
        }
        return null;
    }

    /** 满了先挤成功链路；全是失败时才挤最老的。 */
    private static void evict() {
        int drop = -1;
        for (int i = 0; i < RING.size(); i++) {
            if (RING.get(i).optBoolean("ok", true)) {
                drop = i;
                break;
            }
        }
        if (drop < 0) drop = 0;
        RING.remove(drop);
        dropped++;
    }

    /** 合并：span 按 spanId 去重追加；客户端字段优先（它有 intent/device）。 */
    private static void merge(JSONObject base, JSONObject add) {
        try {
            JSONArray a = base.optJSONArray("spans");
            JSONArray b = add.optJSONArray("spans");
            if (b != null) {
                if (a == null) {
                    base.put("spans", b);
                } else {
                    java.util.HashSet<String> seen = new java.util.HashSet<>();
                    for (int i = 0; i < a.length(); i++) {
                        JSONObject s = a.optJSONObject(i);
                        if (s != null) seen.add(s.optString("spanId", ""));
                    }
                    for (int i = 0; i < b.length(); i++) {
                        JSONObject s = b.optJSONObject(i);
                        if (s == null) continue;
                        String sid = s.optString("spanId", "");
                        if (!sid.isEmpty() && seen.contains(sid)) continue;
                        a.put(s);
                    }
                }
            }
            if (!add.optBoolean("ok", true)) base.put("ok", false);
            String code = add.optString("code", "");
            if (!code.isEmpty() && base.optString("code", "").isEmpty()) base.put("code", code);
            long ended = add.optLong("endedAt", 0);
            if (ended > base.optLong("endedAt", 0)) base.put("endedAt", ended);
            // 客户端带了 scene/device/intent 时覆盖 "backend" 占位值
            if ("backend".equals(base.optString("scene")) && !add.optString("scene", "").isEmpty()) {
                base.put("scene", add.optString("scene"));
                base.put("goal", add.optString("goal"));
            }
            for (String k : new String[]{"subject", "device", "sessionId", "source"}) {
                if (add.has(k) && !base.has(k)) base.put(k, add.opt(k));
            }
        } catch (Exception ignored) {
        }
    }

    /** 摘要：只留统计 + 失败 span + 最慢 3 条，单个 ≤2KB。 */
    public static JSONObject summarize(JSONObject t) {
        JSONObject o = new JSONObject();
        try {
            o.put("traceId", t.optString("traceId"));
            o.put("scene", t.optString("scene"));
            o.put("goal", t.optString("goal"));
            o.put("startedAt", t.optLong("startedAt"));
            o.put("endedAt", t.optLong("endedAt"));
            o.put("ok", t.optBoolean("ok", true));
            String code = t.optString("code", "");
            if (!code.isEmpty()) o.put("code", code);
            if (t.has("subject")) o.put("subject", t.opt("subject"));
            if (t.has("device")) o.put("device", t.opt("device"));
            JSONArray spans = t.optJSONArray("spans");
            JSONArray picked = new JSONArray();
            JSONArray fails = new JSONArray();
            int total = 0;
            if (spans != null) {
                total = spans.length();
                for (int i = 0; i < spans.length(); i++) {
                    JSONObject s = spans.optJSONObject(i);
                    if (s == null) continue;
                    JSONObject one = new JSONObject();
                    one.put("stage", s.optString("stage"));
                    one.put("ok", s.optBoolean("ok", true));
                    one.put("startMs", s.optLong("startMs"));
                    one.put("durMs", s.optLong("durMs"));
                    if (s.has("code")) one.put("code", s.opt("code"));
                    if (s.has("site")) one.put("site", s.opt("site"));
                    if (!s.optBoolean("ok", true)) {
                        if (fails.length() < 8) fails.put(one);
                    }
                    if (picked.length() < 24) picked.put(one);
                }
            }
            o.put("spanCount", total);
            o.put("spans", picked);
            o.put("fails", fails);
            o.put("truncated", total > 24);
        } catch (Exception ignored) {
        }
        return o;
    }

    private static boolean hasStage(JSONObject t, String stage) {
        JSONArray spans = t.optJSONArray("spans");
        if (spans == null) return false;
        for (int i = 0; i < spans.length(); i++) {
            JSONObject s = spans.optJSONObject(i);
            if (s != null && stage.equals(s.optString("stage"))) return true;
        }
        return false;
    }

    /** 入库前统一裁剪，防止单条链路把内存/磁盘撑爆。 */
    private static void sanitize(JSONObject t) {
        try {
            if (t.optString("scene").length() > 24) t.put("scene", cut(t.optString("scene"), 24));
            if (t.optString("goal").length() > 24) t.put("goal", cut(t.optString("goal"), 24));
            JSONArray spans = t.optJSONArray("spans");
            if (spans != null && spans.length() > 64) {
                JSONArray cutArr = new JSONArray();
                for (int i = 0; i < 64; i++) cutArr.put(spans.opt(i));
                t.put("spans", cutArr);
            }
        } catch (Exception ignored) {
        }
    }

    private static JSONObject sanitizeSubject(JSONObject in) {
        JSONObject out = new JSONObject();
        try {
            for (String k : new String[]{"site", "vodId", "vodHash", "ep", "line", "scene", "goal"}) {
                if (!in.has(k)) continue;
                out.put(k, cut(in.optString(k), 64));
            }
            for (String k : new String[]{"shell", "form", "input", "orient", "version", "deviceId"}) {
                if (!in.has(k)) continue;
                out.put(k, cut(in.optString(k), 32));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private static JSONObject copy(JSONObject t) {
        try {
            return new JSONObject(t.toString());
        } catch (Exception e) {
            return t;
        }
    }

    private static String cut(String s, int max) {
        if (s == null) return "";
        return s.length() > max ? s.substring(0, max) : s;
    }

    // ---------------------------------------------------------------- 落盘

    private static String fileName() {
        return "trace-" + new SimpleDateFormat("yyyyMMdd", Locale.US).format(new Date()) + ".ndjson";
    }

    private static void openWriter() {
        if (dir == null) return;
        String day = new SimpleDateFormat("yyyyMMdd", Locale.US).format(new Date());
        if (day.equals(writerDay) && writer != null) return;
        closeWriter();
        try {
            File f = new File(dir, fileName());
            fileBytes = f.length();
            writer = new BufferedWriter(new OutputStreamWriter(
                    new FileOutputStream(f, true), java.nio.charset.StandardCharsets.UTF_8));
            writerDay = day;
        } catch (Exception e) {
            writer = null;
        }
    }

    private static void closeWriter() {
        try {
            if (writer != null) writer.close();
        } catch (Exception ignored) {
        }
        writer = null;
        writerDay = "";
    }

    private static void writeLine(JSONObject t) {
        if (dir == null) return;
        openWriter();
        if (writer == null) return;
        try {
            String line = t.toString();
            writer.write(line);
            writer.newLine();
            fileBytes += line.length() + 1;
            // 行级 flush：链路是"事后现场"，丢最后几行等于丢现场。
            // 频率已经被采样与失败优先压住（成功 10%），可接受。
            writer.flush();
            if (fileBytes > FILE_MAX) rotate();
        } catch (Exception e) {
            closeWriter();
        }
    }

    private static void rotate() {
        closeWriter();
        try {
            File f = new File(dir, fileName());
            File old = new File(dir, fileName() + ".1");
            if (old.exists()) {
                // 忽略删除失败：最坏情况是多占一份空间
                //noinspection ResultOfMethodCallIgnored
                old.delete();
            }
            if (f.exists()) {
                //noinspection ResultOfMethodCallIgnored
                f.renameTo(old);
            }
            fileBytes = 0;
            openWriter();
        } catch (Exception ignored) {
        }
    }

    private static void purgeOld() {
        if (dir == null) return;
        try {
            File[] fs = dir.listFiles();
            if (fs == null) return;
            long cutoff = System.currentTimeMillis() - KEEP_DAYS * 24L * 3600 * 1000;
            for (File f : fs) {
                String n = f.getName();
                if (!n.startsWith("trace-") || !n.endsWith(".ndjson")) continue;
                if (f.lastModified() < cutoff) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
        } catch (Exception ignored) {
        }
    }
}
