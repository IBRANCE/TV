package jvm;

import core.DataPaths;
import core.LogBuffer;
import org.json.JSONObject;

import java.io.*;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 加密 Guard 壳（assets/*guard_v*.so + assets/*shinidie.guard）在 JVM 端的自动加载器。
 *
 * <p>两段子进程：
 * <ol>
 *   <li>{@link GuardShellMain}：unidbg 跑壳 so、dex2jar -r、字节码修复，产出明文 class jar；</li>
 *   <li>{@link GuardServeMain}：装载明文 jar、InitOrigin/远程配置初始化，暴露本地 HTTP
 *       入口给宿主转发。</li>
 * </ol>
 * 为什么站点调用不直接跑在 ApiServer 的 JVM 里：宿主自己的 HTTP 栈/线程池会让壳的
 * y0.g 请求被中断（实测 ApiServer 里恒空、独立进程里全通），所以 guard 站点走 companion。
 */
public final class GuardShell {

    /** 解密/修复逻辑版本：改 GuardShellMain/GuardRepair 后必须 +1，否则复用旧缓存。 */
    private static final int REPAIR_VERSION = 4;

    private static final Set<ClassLoader> PAYLOAD_LOADERS =
            Collections.newSetFromMap(new WeakHashMap<>());
    private static final Map<ClassLoader, File> PAYLOAD_FILES =
            Collections.synchronizedMap(new WeakHashMap<>());
    /** payload -> 原始壳 jar：companion 里的 native 解密服务需要它。 */
    private static final Map<String, File> PAYLOAD_SHELLS =
            Collections.synchronizedMap(new LinkedHashMap<>());
    private static final Set<ClassLoader> INITED =
            Collections.newSetFromMap(new WeakHashMap<>());
    private static final Map<String, Companion> COMPANIONS = new LinkedHashMap<>();

    /** 网盘短名 → Guard spider 期望的 SharedPreferences 键（与 ApiServer.NETDISK_KEYS 一致）。 */
    private static final Map<String, String> NETDISK_KEY_MAP = new LinkedHashMap<>();
    static {
        NETDISK_KEY_MAP.put("quark", "Wex_quark_cookie");
        NETDISK_KEY_MAP.put("uc", "Wex_ucpan_cookie");
        NETDISK_KEY_MAP.put("baidu", "Wex_baidu_cookie");
        NETDISK_KEY_MAP.put("115", "Wex_pan115_cookie");
        NETDISK_KEY_MAP.put("189", "Wex_pan189_cookie");
        NETDISK_KEY_MAP.put("139", "Wex_139_cookie");
    }

    /**
     * 把主进程落盘的网盘 Cookie + 宿主强制的偏好转成 companion 环境变量。
     *
     * <p>格式 {@code key:<base64url>;key:<base64url>}；{@code android.content.Context}
     * 的静态块读 {@code MEOW_GUARD_PREFS} 自动填种子表（companion 是独立 JVM，
     * 主进程的内存它看不到）。
     *
     * <p>★ {@code pan.thread_proxy_mode=java}：Guard 的「Go 多线程」代理是 Android
     * NDK 产物（{@code libwexproxy.so}，bionic 链接的 ELF32/ELF64），glibc 的 JVM
     * 上 {@code System.load} 必然失败——实测它的 ABI 映射还会把 x86_64 设备选成
     * 32 位 {@code proxy_x86}（{@code merge.c0.f.g()}），于是网盘 play 直接报
     * 「Go 多线程未在启动阶段初始化完成」。{@code merge.e0.k.b()} 用这个偏好决定走
     * 哪条路：{@code java} = {@code merge.j.c} 纯 Java 分片代理（同样支持
     * thread/chunk 并发），不加载任何 so。
     */
    private static String companionPrefsEnv() {
        Map<String, String> prefs = new LinkedHashMap<>();
        try {
            String json = DataPaths.read("netdisk-cookie.json");
            if (json != null && !json.trim().isEmpty()) {
                JSONObject o = new JSONObject(json);
                for (Map.Entry<String, String> e : NETDISK_KEY_MAP.entrySet()) {
                    String v = o.optString(e.getKey(), "").trim();
                    if (!v.isEmpty()) prefs.put(e.getValue(), v);
                }
            }
        } catch (Throwable ignored) {
        }
        // 留一个逃生口：MEOW_GUARD_THREAD_PROXY=go 可强制走原生代理（将来真有
        // 可加载的 so 时用得上），默认 java。
        String mode = System.getenv("MEOW_GUARD_THREAD_PROXY");
        prefs.put("pan.thread_proxy_mode", mode == null || mode.trim().isEmpty() ? "java" : mode.trim());
        // 网盘源是否同时返回转码线路（115 原画 CDN 对第二次 Range 403，靠它拿可播地址）。
        String transcode = System.getenv("MEOW_GUARD_SHOW_TRANSCODE");
        prefs.put("pan.show_transcode",
                transcode == null || transcode.trim().isEmpty() ? "true" : transcode.trim());
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : prefs.entrySet()) {
            if (sb.length() > 0) sb.append(';');
            sb.append(e.getKey()).append(':')
                    .append(java.util.Base64.getUrlEncoder().withoutPadding()
                            .encodeToString(e.getValue().getBytes(StandardCharsets.UTF_8)));
        }
        return sb.toString();
    }

    private GuardShell() {
    }

    /** 壳 jar 的判据：既有 .guard/.grd/.bin 大载荷，又有 *guard_v*.so。 */
    public static boolean isGuard(File jar) {
        if (jar == null || !jar.isFile()) return false;
        boolean payload = false, so = false;
        try (ZipFile zip = new ZipFile(jar)) {
            java.util.Enumeration<? extends ZipEntry> en = zip.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (e.isDirectory()) continue;
                String n = e.getName();
                if (!n.startsWith("assets/")) continue;
                String lower = n.toLowerCase();
                if ((lower.endsWith(".guard") || lower.endsWith(".grd") || lower.endsWith(".bin"))
                        && e.getSize() > 50_000) {
                    payload = true;
                }
                if (lower.matches(".*guard_v[0-9]+\\.so$")) so = true;
            }
        } catch (Throwable ignored) {
            return false;
        }
        return payload && so;
    }

    /** 解出并缓存真实 spider jar；失败返回 null（该源本次不可用，不影响其它源）。 */
    public static synchronized File materialize(File shellJar) {
        File dir = guardDir();
        if (dir == null) return null;
        // 公开构建不含 guard-libs：直接说明该源不可用，别只抛笼统的「解密失败」。
        if (!guardLibsReady()) {
            LogBuffer.warn("guard", "当前公开构建不包含 Guard 支持包，该加密 Guard 源不可用");
            return null;
        }
        String md5 = md5(shellJar);
        if (md5.isEmpty()) return null;
        File out = new File(dir, "payload-r" + REPAIR_VERSION + "-" + md5 + ".jar");
        if (out.isFile() && out.length() > 0) {
            PAYLOAD_SHELLS.put(out.getAbsolutePath(), shellJar);
            return out;
        }

        File tmp = new File(dir, "payload-r" + REPAIR_VERSION + "-" + md5 + ".part-" + ProcessHandle.current().pid());
        File log = new File(dir, "decrypt-r" + REPAIR_VERSION + "-" + md5 + ".log");
        try {
            String java = new File(System.getProperty("java.home"), "bin/java").getAbsolutePath();
            String cp = selfClasspath() + File.pathSeparator + new File(guardLibs(), "*").getAbsolutePath();
            ProcessBuilder pb = new ProcessBuilder(java,
                    "-Dfile.encoding=UTF-8",
                    // 解密子进程会自己加载壳类；不关校验时 dex2jar 产物会 VerifyError
                    "-XX:+UnlockDiagnosticVMOptions", "-XX:-BytecodeVerificationRemote",
                    "-cp", cp,
                    "jvm.GuardShellMain",
                    shellJar.getAbsolutePath(),
                    tmp.getAbsolutePath());
            pb.redirectErrorStream(true);
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(log));
            LogBuffer.info("guard", "解密壳 " + shellJar.getName() + "（md5=" + md5 + "），日志 " + log);
            Process p = pb.start();
            if (!p.waitFor(300, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                LogBuffer.warn("guard", "解密超时（300s），见 " + log);
                return null;
            }
            if (p.exitValue() != 0 || !tmp.isFile() || tmp.length() == 0) {
                LogBuffer.warn("guard", "解密失败 exit=" + p.exitValue() + "，见 " + log);
                return null;
            }
            try {
                Files.move(tmp.toPath(), out.toPath(), StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (Throwable atomicFailed) {
                Files.move(tmp.toPath(), out.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            LogBuffer.info("guard", "解密完成 " + out.getName() + "（" + out.length() + "B）");
            PAYLOAD_SHELLS.put(out.getAbsolutePath(), shellJar);
            return out;
        } catch (Throwable t) {
            LogBuffer.warn("guard", "解密异常：" + t);
            return null;
        } finally {
            try {
                Files.deleteIfExists(tmp.toPath());
            } catch (Throwable ignored) {
            }
        }
    }

    public static void register(ClassLoader loader, File payloadJar) {
        if (loader == null) return;
        PAYLOAD_LOADERS.add(loader);
        if (payloadJar != null) PAYLOAD_FILES.put(loader, payloadJar);
    }

    public static boolean isGuardPayload(Class<?> c) {
        return c != null && PAYLOAD_LOADERS.contains(c.getClassLoader());
    }

    /** 宿主的本地 instance 路径用：只做轻量 seed，真正初始化在 companion。 */
    public static synchronized void initPayload(ClassLoader loader) {
        if (loader == null || !PAYLOAD_LOADERS.contains(loader) || INITED.contains(loader)) return;
        INITED.add(loader);
        try {
            Class<?> io = Class.forName("com.github.catvod.spider.InitOrigin", true, loader);
            android.app.Application app = new android.app.Application();
            Object inst = io.getMethod("get").invoke(null);
            try {
                io.getField("c").set(inst, app);
            } catch (Throwable ignored) {
            }
            try {
                io.getField("f").set(null, app.getFilesDir().getPath());
            } catch (Throwable ignored) {
            }
            LogBuffer.info("guard", "InitOrigin 轻量 seed 完成");
        } catch (Throwable t) {
            LogBuffer.warn("guard", "InitOrigin seed 失败：" + t);
        }
    }

    /**
     * 站点调用转发到 companion；不是 guard 站点/启动失败返回 null。
     *
     * @param ext 站点在配置里的 ext。**必须传**：Guard 站点的 init(Context, String)
     *            很多要拿它当 JSON/URL/密钥（实测 WoGG 的 ext 是
     *            `{"Cloud-drive":"tvfan/Cloud-drive.txt"}`，传空串时 init 里
     *            `new JSONObject("")` 直接抛 JSONException，站点恒空）。
     */
    public static String forward(Class<?> c, String site, String action, String body, String ext) {
        if (c == null) return null;
        File payload = PAYLOAD_FILES.get(c.getClassLoader());
        if (payload == null) return null;
        Companion comp = companion(payload);
        if (comp == null) return null;
        try (Socket s = new Socket(InetAddress.getLoopbackAddress(), comp.port)) {
            s.setSoTimeout(120000);
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
            writeString(out, site);
            writeString(out, action);
            writeString(out, body == null ? "{}" : body);
            writeString(out, ext == null ? "" : ext);
            out.flush();
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
            return readString(in);
        } catch (Throwable t) {
            LogBuffer.warn("guard", "companion 转发失败：" + t);
            synchronized (COMPANIONS) {
                comp = COMPANIONS.remove(payload.getAbsolutePath());
            }
            if (comp != null) comp.stop();
            return null;
        }
    }

    /**
     * 走 companion 的 {@code ProxyOrigin.proxy(Map)}。
     *
     * <p>Guard 载荷的 playerContent 会返回 {@code proxy://do=biliys&...} 这类地址，
     * 对应载荷里的 ProxyOrigin；宿主不加载它（会碰 y0.g 的线程栈问题），也不能只
     * 在 ApiServer 里调它。这里按 do 找到含对应类的 payload，交给 companion 执行。
     *
     * @return {int code, String contentType, InputStream body}；没有处理器返回 null
     */
    public static Object[] proxy(Map<String, String> q) {
        if (q == null || q.isEmpty()) return null;
        String doVal = q.getOrDefault("do", "");
        List<File> candidates = proxyCandidates(doVal);
        if (candidates.isEmpty()) return null;

        // 先问已经活着的 companion，避免为一次 /proxy 起三个 JVM
        synchronized (COMPANIONS) {
            for (File p : candidates) {
                Companion c = COMPANIONS.get(p.getAbsolutePath());
                if (c == null || !c.alive()) continue;
                Object[] r = proxyOne(c, q);
                if (r != null) return r;
            }
        }
        // 没有活着的：按 do 命中的 payload（通常只有一个）拉起
        for (File p : candidates) {
            Companion c = companion(p);
            if (c == null) continue;
            Object[] r = proxyOne(c, q);
            if (r != null) return r;
        }
        return null;
    }

    /** 含 {@code com/github/catvod/spider/<Do>.class} 的 payload 优先；找不到再退全部。 */
    private static List<File> proxyCandidates(String doVal) {
        List<File> all = new ArrayList<>();
        synchronized (PAYLOAD_FILES) {
            for (File f : PAYLOAD_FILES.values()) {
                if (f != null && !all.contains(f)) all.add(f);
            }
        }
        List<File> hit = new ArrayList<>();
        if (doVal == null || doVal.isEmpty()) return all;
        String cls = "com/github/catvod/spider/"
                + Character.toUpperCase(doVal.charAt(0)) + doVal.substring(1) + ".class";
        for (File f : all) {
            if (containsClass(f, cls)) hit.add(f);
        }
        return hit.isEmpty() ? all : hit;
    }

    private static boolean containsClass(File jar, String entry) {
        // do=biliys 的类名是 BiliYs（中间还有大写），不能只首字母大写后精确匹配；
        // 大小写不敏感匹配，避免为一次 /proxy 把三个 payload companion 全拉起来。
        String want = entry.toLowerCase(java.util.Locale.ROOT);
        try (ZipFile z = new ZipFile(jar)) {
            java.util.Enumeration<? extends ZipEntry> en = z.entries();
            while (en.hasMoreElements()) {
                if (en.nextElement().getName().toLowerCase(java.util.Locale.ROOT).equals(want)) {
                    return true;
                }
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Object[] proxyOne(Companion comp, Map<String, String> q) {
        try (Socket s = new Socket(InetAddress.getLoopbackAddress(), comp.port)) {
            s.setSoTimeout(120000);
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
            writeString(out, "");
            writeString(out, "proxy");
            writeString(out, new JSONObject(q).toString());
            writeString(out, "");
            out.flush();
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
            String resp = readString(in);
            JSONObject o = new JSONObject(resp == null ? "{}" : resp);
            int code = o.optInt("code", -1);
            String b64 = o.optString("body", "");
            if (code <= 0 || b64.isEmpty()) {
                LogBuffer.warn("guard", "proxy 无处理器 do=" + q.getOrDefault("do", "")
                        + " code=" + code + " " + o.optString("msg", ""));
                return null;
            }
            byte[] body = java.util.Base64.getDecoder().decode(b64);
            return new Object[]{code, o.optString("contentType", "application/octet-stream"),
                    new ByteArrayInputStream(body)};
        } catch (Throwable t) {
            LogBuffer.warn("guard", "proxy 转发失败：" + t);
            synchronized (COMPANIONS) {
                COMPANIONS.remove(payloadOf(comp));
            }
            comp.stop();
            return null;
        }
    }

    private static String payloadOf(Companion comp) {
        synchronized (COMPANIONS) {
            for (Map.Entry<String, Companion> e : COMPANIONS.entrySet()) {
                if (e.getValue() == comp) return e.getKey();
            }
        }
        return "";
    }

    private static Companion companion(File payload) {
        synchronized (COMPANIONS) {
            Companion c = COMPANIONS.get(payload.getAbsolutePath());
            if (c != null && c.alive()) return c;
            if (c != null) COMPANIONS.remove(payload.getAbsolutePath());
            Companion n = Companion.start(payload, PAYLOAD_SHELLS.get(payload.getAbsolutePath()));
            if (n != null) COMPANIONS.put(payload.getAbsolutePath(), n);
            return n;
        }
    }

    // ---------------------------------------------------------------- companion

    /**
     * 部分加固壳（AiNew 系）的 payload 编译时用 okhttp 4.x / okio 3.x，`okhttp3.internal.*`
     * 类名和 okio 的 Path/ForwardingFileSystem 只存在于新包；宿主 libs 里的 okhttp 3.14.9
     * 会先命中通配，导致这些站点一调网络就 {@code NoClassDefFoundError}。
     * 每个 payload 独立一个 companion 进程，所以按 payload 是否引用 okio/Path 选择
     * classpath：老壳继续用 libs 通配，新壳排除 okhttp/okio 老包、改用 guard-libs/okhttp4。
     */
    private static boolean needsOkhttp4(File payload) {
        try (ZipFile zip = new ZipFile(payload)) {
            java.util.Enumeration<? extends ZipEntry> en = zip.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (!e.getName().endsWith(".class")) continue;
                byte[] b;
                try (InputStream in = zip.getInputStream(e)) {
                    b = in.readAllBytes();
                }
                if (new String(b, StandardCharsets.ISO_8859_1).contains("okio/Path")
                        || new String(b, StandardCharsets.ISO_8859_1).contains("okhttp3/internal/connection/ConnectPlan")) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static void appendCompanionClasspath(StringBuilder cp, File payload) {
        File libs = libsDir();
        if (!needsOkhttp4(payload)) {
            if (libs != null) cp.append(File.pathSeparator).append(new File(libs, "*").getAbsolutePath());
            return;
        }
        if (libs != null) {
            File[] jars = libs.listFiles((d, n) -> n.endsWith(".jar"));
            if (jars != null) {
                for (File j : jars) {
                    String n = j.getName().toLowerCase();
                    if (n.startsWith("okhttp-") || n.startsWith("okio-")) continue;
                    cp.append(File.pathSeparator).append(j.getAbsolutePath());
                }
            }
        }
        File modern = new File(guardLibs(), "okhttp4");
        if (modern.isDirectory()) {
            cp.append(File.pathSeparator).append(new File(modern, "*").getAbsolutePath());
        }
    }

    private static final class Companion {
        final Process process;
        final int port;

        private Companion(Process process, int port) {
            this.process = process;
            this.port = port;
        }

        boolean alive() {
            return process.isAlive() && port > 0;
        }

        void stop() {
            try {
                process.destroyForcibly();
            } catch (Throwable ignored) {
            }
        }

        static Companion start(File payload, File shellJar) {
            File dir = guardDir();
            File helper = new File(guardLibs(), "guard-helper.jar");
            if (!helper.isFile()) {
                LogBuffer.warn("guard", "当前公开构建不包含 Guard 支持包，该加密 Guard 源不可用");
                return null;
            }
            File log = dir == null ? null : new File(dir, "serve-" + payload.getName() + ".log");
            try {
                String java = new File(System.getProperty("java.home"), "bin/java").getAbsolutePath();
                StringBuilder cp = new StringBuilder(selfClasspath());
                appendCompanionClasspath(cp, payload);
                cp.append(File.pathSeparator).append(helper.getAbsolutePath());
                int proxyPort = Integer.getInteger("meow.guard.proxyPort", core.Jars.proxyPort());
                ProcessBuilder pb = new ProcessBuilder(java, "-Dfile.encoding=UTF-8",
                        // ★ companion 里装的是 dex2jar 产物，stackmap 不完整。不关校验的话
                        // AiNew 系类一实例化就 VerifyError（被外层包成 InvocationTargetException）；
                        // 与 PC 插件的启动参数保持同一套。
                        "-XX:+UnlockDiagnosticVMOptions", "-XX:-BytecodeVerificationRemote",
                        "-cp", cp.toString(), "jvm.GuardServeMain",
                        payload.getAbsolutePath(), String.valueOf(proxyPort),
                        shellJar == null ? "" : shellJar.getAbsolutePath());
                pb.redirectErrorStream(true);
                // 网盘 Cookie + Guard 偏好（如 pan.thread_proxy_mode）：
                // companion 是独立 JVM，必须用环境变量带过去
                String prefsEnv = companionPrefsEnv();
                if (!prefsEnv.isEmpty()) {
                    pb.environment().put("MEOW_GUARD_PREFS", prefsEnv);
                }
                // Windows 没有 chmod：壳里个别的 native 释放逻辑会 ProcessBuilder("chmod", ...)，
                // 缺命令会抛 IOException 并让调用类初始化失败。放一个 no-op shim 到 PATH 最前面。
                if (System.getProperty("os.name", "").toLowerCase().contains("win")) {
                    try {
                        File shimDir = new File(dir, "bin");
                        if (shimDir.isDirectory() || shimDir.mkdirs()) {
                            File shim = new File(shimDir, "chmod.cmd");
                            if (!shim.isFile()) {
                                Files.write(shim.toPath(),
                                        "@echo off\r\nexit /b 0\r\n".getBytes(StandardCharsets.UTF_8));
                            }
                            String oldPath = pb.environment().get("PATH");
                            pb.environment().put("PATH", shimDir.getAbsolutePath()
                                    + (oldPath == null || oldPath.isEmpty() ? "" : ";" + oldPath));
                        }
                    } catch (Throwable ignored) {
                    }
                }
                if (log != null) LogBuffer.info("guard", "启动 companion：" + log);
                Process p = pb.start();
                BufferedReader reader = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
                int port = 0;
                long deadline = System.currentTimeMillis() + 60000;
                while (System.currentTimeMillis() < deadline) {
                    String line = reader.readLine();
                    if (line == null) break;
                    if (line.startsWith("PORT=")) {
                        port = Integer.parseInt(line.substring(5).trim());
                        break;
                    }
                }
                final BufferedReader tail = reader;
                final File logFile = log;
                Thread drain = new Thread(() -> {
                    try (Writer w = logFile == null ? new OutputStreamWriter(new OutputStream() {   // iOS 端 --release 9：没有 nullOutputStream（Java 11）
                                @Override public void write(int b) { }
                            }, StandardCharsets.UTF_8)
                            : new OutputStreamWriter(new FileOutputStream(logFile, true), StandardCharsets.UTF_8)) {
                        String line;
                        while ((line = tail.readLine()) != null) {
                            w.write(line);
                            w.write('\n');
                            w.flush();
                        }
                    } catch (Throwable ignored) {
                    }
                }, "guard-serve-log");
                drain.setDaemon(true);
                drain.start();
                if (port <= 0) {
                    p.destroyForcibly();
                    LogBuffer.warn("guard", "companion 启动失败（无 PORT）");
                    return null;
                }
                LogBuffer.info("guard", "companion 端口 " + port);
                return new Companion(p, port);
            } catch (Throwable t) {
                LogBuffer.warn("guard", "companion 启动异常：" + t);
                return null;
            }
        }
    }

    // ---------------------------------------------------------------- 路径

    private static File guardDir() {
        try {
            Path p = DataPaths.dir("guard");
            if (p != null) {
                File f = p.toFile();
                if (!f.isDirectory() && !f.mkdirs() && !f.isDirectory()) return null;
                return f;
            }
        } catch (Throwable ignored) {
        }
        try {
            File f = DataPaths.file("guard/payload").getParentFile();
            if (f != null && (f.isDirectory() || f.mkdirs())) return f;
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String selfClasspath() {
        try {
            File self = new File(GuardShell.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return self.getAbsolutePath();
        } catch (Throwable t) {
            return ".";
        }
    }

    private static File baseDir() {
        File self = new File(selfClasspath());
        return self.isFile() ? self.getParentFile() : self;
    }

    private static File guardLibs() {
        String p = System.getProperty("meow.guard.libs");
        if (p != null && !p.trim().isEmpty()) return new File(p.trim());
        File base = baseDir();
        for (File c : new File[]{
                new File(base, "guard-libs"),
                new File(base.getParentFile(), "guard-libs"),
                // 外部 Guard 支持包（若用户自行提供）：plugins/guard/guard-libs
                new File(new File(base.getParentFile(), "guard"), "guard-libs")}) {
            if (c.isDirectory()) return c;
        }
        return new File(base.getParentFile(), "guard-libs");
    }

    /**
     * guard-libs（unidbg + dex2jar 一整套）是否就位。
     * <p>公开构建不包含这份约 37MB 的组件；缺失时 materialize / companion 直接提示
     * 该源不可用，而不是让用户看到笼统的「解密失败」。
     */
    private static boolean guardLibsReady() {
        try {
            return new File(guardLibs(), "guard-helper.jar").isFile();
        } catch (Throwable t) {
            return false;
        }
    }

    private static File libsDir() {
        File base = baseDir();
        for (File c : new File[]{new File(base, "libs"), new File(base.getParentFile(), "libs"),
                new File("/app/libs"), new File("libs")}) {
            if (c.isDirectory()) return c;
        }
        return null;
    }

    private static String md5(File f) {
        try (InputStream in = new FileInputStream(f)) {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) md.update(buf, 0, n);
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    static String readString(DataInputStream in) throws IOException {
        int len = in.readInt();
        byte[] b = new byte[len];
        in.readFully(b);
        return new String(b, StandardCharsets.UTF_8);
    }

    static void writeString(DataOutputStream out, String s) throws IOException {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        out.writeInt(b.length);
        out.write(b);
    }

    static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] b = new byte[16384];
        int n;
        while ((n = in.read(b)) != -1) o.write(b, 0, n);
        return o.toByteArray();
    }
}
