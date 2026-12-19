package core;

import org.json.JSONObject;

    /**
     * 单源搜索结果缓存：{@code site + wd + pg} → spider 返回的原始 JSON。
     *
     * <p><b>为什么要缓存</b>（2026-10-30 实测依据）：同一个词连搜 3 轮，
     * 10 个源的返回**逐字节稳定**（Bili 17 条、Jpys 6 条、Gulu 3 条，
     * 三轮完全相同）。既然结果稳定，5 分钟内重复搜索没有任何理由
     * 再去打一遍 270 个底层源 —— 那既是 7~20 秒的等待，也是
     * OECT 上把 DNS / drpy 打爆的直接原因。
     *
     * <p><b>TTL 分两档</b>：
     * <ul>
     *   <li>有结果 → <b>2 小时</b>。片名搜索结果本身变化很慢，
     *       同一天反复搜同一部片是常见操作（换端、切换源、重新进播放页）。</li>
     *   <li>空结果 → <b>3 分钟</b>。空可能是"这个源此刻抖了"，
     *       长 TTL 会让它长时间不出结果；短 TTL 既减少白打、
     *       又保证源站恢复后能较快被重新发现。</li>
     * </ul>
     *
     * <p><b>为什么按"源"而不是按"整轮搜索"缓存</b>：按源缓存可以部分命中 ——
     * 用户加了新源、或某个源刚恢复时，只有缺的那几个会真跑，
     * 其余走缓存。整轮缓存一旦有一个源变了就整份失效，浪费大。
     *
     * <p><b>强制刷新</b>：请求带 {@code refresh:true} 时跳过读缓存
     * （仍会写回），对应前端的"重新搜索"动作。
     */
public final class SearchCache {

    private SearchCache() {
    }
        /**
         * 有结果：默认 2 小时。
         *
         * <p>可被 `policy.json` 的 {@code searchCacheHitSec} 覆盖
         * （0 = 不缓存结果，每次真跑）。设置页有对应输入框。
         */
        /*
         * 类加载期只放默认值，**不读 policy.json**。
         * 静态初始化早于 main() 的 MainArgs.set(args)：此时 DataPaths.root()
         * 会先把 ./data 缓存下来，PC 的 --data-dir 就被静默忽略（实测）。
         * 真实值在 DataPaths 就绪后由 initAfterArgs() 调 reloadTtl() 载入。
         */
        static volatile long TTL_HIT = 2L * 3600 * 1000;
        /** 空结果：默认 3 分钟。可用 {@code searchCacheMissSec} 覆盖。 */
        static volatile long TTL_MISS = 180L * 1000;
        /**
         * 失败结果（运行时/网络错误）：默认 60 秒。
         * 可用 {@code searchCacheFailSec} 覆盖。**不建议调大**，理由见下。
         *
         * <p><b>为什么必须有这一档</b>（2026-10-30 OECT 实测）：
         * drpy 源失败时返回的是 `{"code":-1,"msg":"fetch failed"}` ——
         * 它是**非空字符串**，旧判据 `contains("\"list\"")` 之外的分支
         * 会把它算成"有结果"按 2 小时缓存。于是一次网络抖动 / 进程重启
         * 就把 226 个源锁死两小时：界面上一直没有它们，用户只能看到
         * "这次搜到的比昨天少"，而且怎么刷都刷不回来（缓存没到期）。
         *
         * <p>60 秒的取舍：足够挡住"同一轮里并发/重试反复打同一个坏源"，
         * 又能在进程恢复后一分钟内自动恢复。失败**必须短命**。
         */
        static volatile long TTL_FAIL = 60L * 1000;

        /** 从 policy.json 读秒数；缺失或非法用默认值。 */
        private static long resolveTtl(JSONObject policy, String key, long defSec) {
            try {
                long v = policy.optLong(key, defSec);
                return Math.max(0L, v) * 1000L;
            } catch (Throwable t) {
                return defSec * 1000L;
            }
        }

        /** 设置页改完 policy 后调用，让新 TTL 立刻生效（不必重启）。 */
        public static void reloadTtl(JSONObject policy) {
            TTL_HIT = resolveTtl(policy, "searchCacheHitSec", 2L * 3600);
            TTL_MISS = resolveTtl(policy, "searchCacheMissSec", 180);
            TTL_FAIL = resolveTtl(policy, "searchCacheFailSec", 60);
        }
        /**
         * 容量上限（条数）。
         *
         * 270 个源 × 10 个热词 = 2700 条，每条原始 JSON 平均 2~5KB
         * → 最坏约 13MB。512MB 的堆，这个占比可接受；
         * 再多就 LRU 淘汰最久未用的。
         *
         * 32 位 Android 压到 1000：那类设备 ART 的 abort 与 live set 大小相关，
         * 搜索缓存是纯内存常驻对象；1000 条仍覆盖 10 个热词 × 100 源，
         * 命中率略降但每次 GC 要标记的对象少一半以上。
         */
        private static int MAX = 3000;

    /**
     * 32 位进程压到 1000（理由见 MAX 的注释）。
     *
     * <p>★ MAIN 必须在 {@code initAfterArgs()} 里调 {@code initCapacity(is32BitAndroid())}
     * （DataPaths 就绪之后）：类加载期只放默认 3000，漏调时 32 位设备从类加载起
     * 就按 3000 运行，只有调了之后 DataPaths 就绪前那一小段才是预期内的短暂 3000。
     * 搜索缓存是纯内存常驻对象，ART 的 abort 与 live set 正相关，32 位机按 64 位
     * 容量跑正是要避免的那件事。
     */
    public static void initCapacity(boolean low32Bit) {
        MAX = low32Bit ? 1000 : 3000;
    }

        private static final java.util.LinkedHashMap<String, Object[]> map =
                new java.util.LinkedHashMap<>(256, 0.75f, true);

        /**
         * 这条返回是否是"失败"（不是源站真的没内容）。
         *
         * 判据只看结构化标记，不做自然语言猜测：
         *   - `"code":-1`：本项目所有错误返回的统一形状
         *     （见 callScriptRuntime 的各条 return）
         *   - `fetch failed` / `SocketTimeoutException` / `Connection refused`：
         *     drpy 运行时与外网故障的典型文案
         *
         * 空 `{"list":[]}` **不算**失败 —— 那是源站正常答复"没有这部剧"，
         * 走 TTL_MISS 即可。
         */
        static boolean isFailure(String value) {
            if (value == null || value.isEmpty()) return true;
            if (value.contains("\"code\":-1") || value.contains("\"code\": -1")) return true;
            return value.contains("fetch failed")
                    || value.contains("SocketTimeoutException")
                    || value.contains("Connection refused")
                    || value.contains("jsRuntime 未配置")
                    || value.contains("js runtime HTTP");
        }

        public static synchronized void put(String site, String wd, String pg, String value) {
            long ttl;
            if (isFailure(value)) {
                ttl = TTL_FAIL;
            } else {
                boolean hit = value.contains("\"list\"") && !value.contains("\"list\":[]");
                ttl = hit ? TTL_HIT : TTL_MISS;
            }
            map.put(key(site, wd, pg),
                    new Object[]{value, System.currentTimeMillis() + ttl});
            while (map.size() > MAX) {
                java.util.Iterator<String> it = map.keySet().iterator();
                if (it.hasNext()) {
                    it.next();
                    it.remove();
                }
            }
        }

        /** 命中返回原始 JSON；未命中返回 null。 */
        public static synchronized String get(String site, String wd, String pg) {
            String k = key(site, wd, pg);
            Object[] v = map.get(k);
            if (v == null) return null;
            if ((Long) v[1] < System.currentTimeMillis()) {
                map.remove(k);
                return null;
            }
            return (String) v[0];
        }

        /** 统计：条数与命中率（给 /api/health 诊断）。 */
        public static synchronized String stats() {
            return map.size() + "/" + MAX;
        }

        /**
         * 清空全部缓存，返回清掉的条数。
         *
         * <p>给设置页的「清空搜索缓存」按钮用：TTL 是有结果的 2 小时，
         * 用户在别处修了源、或只是想立刻看全量时需要一个主动丢弃的入口。
         */
        public static synchronized int clear() {
            int n = map.size();
            map.clear();
            return n;
        }

        /** 给 {@code GET /api/search/cache} 的统计体。 */
        public static synchronized String statsJson() {
            int fresh = 0, stale = 0;
            long now = System.currentTimeMillis();
            for (Object[] v : map.values()) {
                if ((Long) v[1] < now) stale++; else fresh++;
            }
            return "{\"size\":" + map.size() + ",\"max\":" + MAX
                    + ",\"fresh\":" + fresh + ",\"stale\":" + stale
                    + ",\"ttlHitSec\":" + (TTL_HIT / 1000)
                    + ",\"ttlMissSec\":" + (TTL_MISS / 1000)
                    + ",\"ttlFailSec\":" + (TTL_FAIL / 1000) + "}";
        }

        private static String key(String site, String wd, String pg) {
            return site + '\u0001' + wd + '\u0001' + pg;
        }
}
