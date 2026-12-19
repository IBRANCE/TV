package core;

/**
 * 当前线程正在处理的站点上下文。
 *
 * <p>多包追加后，同一个进程里同时存在多个源包，全局表（parses/rules/hosts/
 * headers/doh…）必须按“站点属于哪个包”取该包自己的快照，否则同名解析器/
 * 不同 DNS 策略会互相覆盖。{@code ApiServer.call(site,...)} 在进入站点调用
 * 前 set，退出时 clear；宿主侧发起的请求（解析、播放代理、嗅探）也从
 * query/body 的 site 参数 set 一次。
 *
 * <p>边界：jar 内部自己起的线程不会继承 ThreadLocal，拿不到上下文时回退
 * 顶层表——这与单包时 jar 内部网络不受宿主表控制的行为一致。
 */
public final class SiteCtx {

    private static final ThreadLocal<String> SITE = new ThreadLocal<>();
    private static final ThreadLocal<String> PACK = new ThreadLocal<>();

    private SiteCtx() {
    }

    public static void set(String site, String pack) {
        if (site == null || site.isEmpty()) {
            SITE.remove();
        } else {
            SITE.set(site);
        }
        if (pack == null || pack.isEmpty()) {
            PACK.remove();
        } else {
            PACK.set(pack);
        }
    }

    public static String site() {
        return SITE.get();
    }

    public static String pack() {
        return PACK.get();
    }

    public static void clear() {
        SITE.remove();
        PACK.remove();
    }
}
