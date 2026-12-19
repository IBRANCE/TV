package core;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Outbound 的最小自测（仓库没有 JUnit，这里用 main + 退出码）。
 *
 * <p>覆盖：局域网白名单、scheme 分派、凭据解析、密码脱敏、policy 热生效。
 *
 * <p>运行（在 server/host 下，先 build.bat）：
 * <pre>
 * javac -encoding UTF-8 -cp classes -d test-fixtures/classes test-fixtures/OutboundSelfTest.java
 * java -cp "classes;test-fixtures/classes;libs/*" core.OutboundSelfTest
 * </pre>
 * Linux 用冒号分隔 classpath。
 */
public final class OutboundSelfTest {

    private static int failed = 0;

    public static void main(String[] args) throws Exception {
        localWhitelist();
        schemeDispatch();
        hotReloadAndScrub();
        if (failed > 0) {
            System.err.println("OutboundSelfTest FAILED: " + failed);
            System.exit(1);
        }
        System.out.println("OutboundSelfTest OK");
    }

    private static void localWhitelist() {
        String[] local = {
                "http://127.0.0.1:9979/api/health",
                "http://localhost/x",
                "http://192.168.1.76:9977/",
                "http://10.0.0.5/x",
                "http://172.20.1.2/x",
                "http://172.31.255.1/x",
                "http://169.254.169.254/latest/meta-data",
                "http://nas.local/x",
                "http://box.lan/x",
                "http://[::1]:8080/x",
        };
        for (String u : local) {
            check("local: " + u, Outbound.isLocal(hostOf(u)));
        }
        for (String u : new String[]{
                "https://api.github.com/repos/x/y",
                "https://172.32.0.1/x",
                "https://example.com/x"}) {
            check("public: " + u, !Outbound.isLocal(hostOf(u)));
        }
    }

    private static void schemeDispatch() throws Exception {
        Method parse = Outbound.class.getDeclaredMethod(
                "parse", String.class, int.class);
        parse.setAccessible(true);

        Outbound.Config http = (Outbound.Config) parse.invoke(
                null, "http://user:pass@127.0.0.1:7890", 8000);
        check("http enabled", http.enabled && !http.socks);
        check("http port", http.port == 7890);
        check("http user", "user".equals(http.user) && "pass".equals(http.pass));

        Outbound.Config socks = (Outbound.Config) parse.invoke(
                null, "socks5://127.0.0.1:1080", 8000);
        check("socks enabled", socks.enabled && socks.socks);
        check("socks port", socks.port == 1080);

        Outbound.Config bad = (Outbound.Config) parse.invoke(
                null, "ftp://127.0.0.1:21", 8000);
        check("bad scheme disabled", !bad.enabled);
    }

    private static void hotReloadAndScrub() throws Exception {
        Path dir = Files.createTempDirectory("meow-outbound-selftest");
        System.setProperty("meow.data", dir.toString());
        writePolicy(dir, "socks5://alice:secret@127.0.0.1:17890");
        Outbound.notifyChanged();

        check("config enabled", Outbound.enabled());
        check("via socks", "socks5".equals(Outbound.via("https://example.com/x")));
        check("via local", "direct".equals(Outbound.via("http://192.168.1.76:9977/x")));
        check("scrub", "x *** y".equals(Outbound.scrub("x secret y")));
        check("mask",
                "socks5://alice:***@127.0.0.1:17890"
                        .equals(Outbound.maskUrl("socks5://alice:secret@127.0.0.1:17890")));
        check("hasPassword",
                Outbound.hasPassword("socks5://alice:secret@127.0.0.1:17890"));

        // mtime 精度是秒：等一秒再写，确保版本号变化
        Thread.sleep(1100);
        writePolicy(dir, "http://127.0.0.1:17891");
        Outbound.notifyChanged();
        check("via http", "http-proxy".equals(Outbound.via("https://example.com/x")));

        Thread.sleep(1100);
        writePolicy(dir, "");
        Outbound.notifyChanged();
        check("disabled after clear", !Outbound.enabled());
        check("via direct after clear", "direct".equals(Outbound.via("https://example.com/x")));
    }

    private static void writePolicy(Path dir, String proxyUrl) throws Exception {
        String json = proxyUrl.isEmpty()
                ? "{}"
                : "{\"proxy\":{\"url\":\"" + proxyUrl + "\"}}";
        Files.write(dir.resolve("policy.json"), json.getBytes(StandardCharsets.UTF_8));
    }

    private static String hostOf(String url) {
        try {
            return new java.net.URI(url).getHost();
        } catch (Exception e) {
            return null;
        }
    }

    private static void check(String name, boolean ok) {
        if (!ok) {
            failed++;
            System.err.println("FAIL " + name);
        }
    }
}
