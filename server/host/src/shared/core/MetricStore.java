package core;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 阶段指标：调用次数、失败率、p50/p95、Top 失败码。
 *
 * <p><b>为什么需要它</b>：链路是"某一次为什么失败"，指标是"这一类是不是
 * 一直坏"。只有一个用户的系统里，单看日志很难回答"这几天弹幕是不是越来越
 * 差"，而一张 failRate/p95 表可以。
 *
 * <p><b>为什么采样分位数用环形数组而不是精确直方图</b>：阶段只有二十来个，
 * 每阶段留最近 200 个耗时，排序取分位足够（误差 <5%），内存上限固定，
 * 也不引第三方库。
 */
public final class MetricStore {

    private static final int SAMPLES = 200;

    private static final class Stat {
        long calls;
        long fails;
        long lastFailAt;
        long sumMs;
        int pos;
        final long[] ring = new long[SAMPLES];
        final Map<String, Integer> codes = new HashMap<>();

        void add(boolean ok, long durMs, String code) {
            calls++;
            sumMs += Math.max(0, durMs);
            ring[pos++] = Math.max(0, Math.min(durMs, 3_600_000L));
            if (pos >= SAMPLES) pos = 0;
            if (!ok) {
                fails++;
                lastFailAt = System.currentTimeMillis();
                if (code != null && !code.isEmpty() && codes.size() < 64) {
                    Integer n = codes.get(code);
                    codes.put(code, n == null ? 1 : n + 1);
                }
            }
        }

        JSONObject toJson() throws org.json.JSONException {
            int n = (int) Math.min(calls, SAMPLES);
            long[] copy = new long[n];
            // 环形未填满时后段是 0，必须按有效样本数拷，否则分位数被 0 拉低
            for (int i = 0; i < n; i++) copy[i] = ring[i];
            java.util.Arrays.sort(copy);
            long p50 = n == 0 ? 0 : copy[(int) Math.floor((n - 1) * 0.5)];
            long p95 = n == 0 ? 0 : copy[(int) Math.floor((n - 1) * 0.95)];
            JSONObject o = new JSONObject();
            o.put("calls", calls);
            o.put("fails", fails);
            o.put("failRate", calls == 0 ? 0 : Math.round(fails * 1000.0 / calls) / 1000.0);
            o.put("avgMs", calls == 0 ? 0 : sumMs / calls);
            o.put("p50", p50);
            o.put("p95", p95);
            o.put("lastFailAt", lastFailAt);
            if (!codes.isEmpty()) {
                List<Map.Entry<String, Integer>> list = new ArrayList<>(codes.entrySet());
                list.sort((a, b) -> b.getValue() - a.getValue());
                JSONObject top = new JSONObject();
                for (int i = 0; i < Math.min(3, list.size()); i++) {
                    top.put(list.get(i).getKey(), list.get(i).getValue());
                }
                o.put("topCodes", top);
            }
            return o;
        }
    }

    private static final Map<String, Stat> STATS = new HashMap<>();

    private MetricStore() {
    }

    public static void inc(String stage, boolean ok, long durMs, String code) {
        if (stage == null || stage.isEmpty()) return;
        synchronized (STATS) {
            Stat s = STATS.get(stage);
            if (s == null) {
                s = new Stat();
                STATS.put(stage, s);
            }
            s.add(ok, durMs, code);
        }
    }

    /** 全量快照。阶段数有上限（代码里只有二十来个），直接内联返回。 */
    public static JSONObject snapshot() {
        JSONObject out = new JSONObject();
        try {
            synchronized (STATS) {
                for (Map.Entry<String, Stat> e : STATS.entrySet()) {
                    out.put(e.getKey(), e.getValue().toJson());
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /** 重置（设置页/测试用）。 */
    public static void reset() {
        synchronized (STATS) {
            STATS.clear();
        }
    }
}
