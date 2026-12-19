package routes;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * 源探测 state 出口自测（仓库没有 JUnit，这里用 main + 退出码，与 OutboundSelfTest 同套路）。
 *
 * <p>锁两件事（2026-12-18 验收）：① state 只出口当前 allSiteKeys 的结果，897 条历史
 * 站点不能污染统计；② 锁定隐私源仍参与、但出口 masked。
 *
 * <pre>
 * cd server/host
 * javac --release 21 -encoding UTF-8 -cp 'classes:libs/*' -d test-fixtures/classes \
 *       test-fixtures/routes/SourceProbeStateSelfTest.java
 * java -cp 'classes:test-fixtures/classes:libs/*' routes.SourceProbeStateSelfTest
 * </pre>
 */
public final class SourceProbeStateSelfTest {

    private static int failed = 0;

    public static void main(String[] args) throws Exception {
        seedResults();
        SourceProbeRoutes.bind(new SourceProbeRoutes.Host() {
            @Override
            public String call(String site, String action, String body) {
                return "{}";
            }

            @Override
            public List<String> siteKeys() {
                return Arrays.asList("demo1");
            }

            @Override
            public List<String> allSiteKeys() {
                return Arrays.asList("demo1", "locked1");
            }

            @Override
            public boolean isHidden(String site) {
                return "locked1".equals(site);
            }

            @Override
            public String siteName(String site) {
                return "name-" + site;
            }

            @Override
            public JSONObject parseForProbe(String site, String webUrl, String flag) {
                return new JSONObject();
            }
        });

        JSONObject state = stateJson();
        check("ok=true", state.optBoolean("ok", false));
        // 当前只有 demo1 + locked1；gone-old 是历史站点，必须被过滤。
        check("total=2（历史不计数）", state.optInt("total", -1) == 2);
        check("normal=1（只算当前集合里的 full 正常）", state.optInt("normal", -1) == 1);
        check("abnormal=1", state.optInt("abnormal", -1) == 1);

        JSONArray arr = state.optJSONArray("results");
        check("results 条数与 total 同口径", arr != null && arr.length() == 2);
        boolean sawDemo = false;
        boolean sawLocked = false;
        for (int i = 0; arr != null && i < arr.length(); i++) {
            JSONObject r = arr.optJSONObject(i);
            if (r == null) continue;
            check("历史站点不出口", !"gone-old".equals(r.optString("site", "")));
            if ("demo1".equals(r.optString("site", ""))) {
                sawDemo = true;
                check("demo1 保留身份", "name-demo1".equals(r.optString("name", "")));
                check("demo1 checks 保留", r.optJSONArray("checks") != null
                        && r.optJSONArray("checks").length() == 1);
            }
            if (r.optBoolean("masked", false)) {
                sawLocked = true;
                check("锁定源 site 已抹掉", r.optString("site", "x").isEmpty());
                check("锁定源 name 已抹掉", r.optString("name", "x").isEmpty());
                check("锁定源 checks 清空", r.optJSONArray("checks") != null
                        && r.optJSONArray("checks").length() == 0);
            }
        }
        check("当前正常源在出口", sawDemo);
        check("锁定隐私源仍参与且 masked", sawLocked);

        if (failed > 0) {
            System.err.println("SourceProbeStateSelfTest FAILED: " + failed);
            System.exit(1);
        }
        System.out.println("SourceProbeStateSelfTest OK (total=2, normal=1, masked=1)");
    }

    @SuppressWarnings("unchecked")
    private static void seedResults() throws Exception {
        Field f = SourceProbeRoutes.class.getDeclaredField("RESULTS");
        f.setAccessible(true);
        Map<String, JSONObject> results = (Map<String, JSONObject>) f.get(null);
        results.clear();
        results.put("demo1", result("demo1", true, "full"));
        results.put("locked1", result("locked1", false, "full"));
        // 历史站点：配置删掉后仍留在 state 文件里的那种（验收时是 897 条）。
        results.put("gone-old", result("gone-old", true, "full"));
    }

    private static JSONObject result(String site, boolean ok, String depth) throws Exception {
        JSONObject o = new JSONObject();
        o.put("site", site);
        o.put("name", "name-" + site);
        o.put("ok", ok);
        o.put("depth", depth);
        o.put("at", 1L);
        o.put("ms", 10L);
        JSONArray checks = new JSONArray();
        checks.put(new JSONObject().put("id", "alive").put("ok", ok).put("detail", "home"));
        o.put("checks", checks);
        o.put("problems", new JSONArray());
        return o;
    }

    private static JSONObject stateJson() throws Exception {
        Method m = SourceProbeRoutes.class.getDeclaredMethod("stateJson");
        m.setAccessible(true);
        return (JSONObject) m.invoke(null);
    }

    private static void check(String name, boolean ok) {
        if (!ok) {
            failed++;
            System.err.println("FAIL " + name);
        }
    }
}
