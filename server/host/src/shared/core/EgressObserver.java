package core;

import java.net.InetAddress;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 运行时出站连接观测（Linux only）。
 *
 * <p>为什么需要它：spider jar 在 {@code init(ext)} 里把域名池拉下来后，真正的 API
 * 地址是运行时才确定的；jar 自己又把 IOException 吞成空字符串，应用层拿不到
 * host:port。但 jar 与我们在同一个 JVM 进程里，它的 socket 就是本进程的 socket。
 *
 * <p>做法：读 {@code /proc/self/net/tcp{,6}} 的连接表，再用 {@code /proc/self/fd}
 * 里的 {@code socket:[inode]} 过滤出**本进程**的连接。两者都是进程读自己，
 * 不需要 root；fnOS 的 app 在独立 netns 里也能读到自己的视图（2026-12-03
 * 在 .34 实测：读到 11 个 socket，远端 443/80 全部可见）。
 *
 * <p>边界：只看得见采样窗口内活着的连接；缓存命中/极短连接会漏；
 * keep-alive 池化连接在拦包时可能仍显示 ESTABLISHED 而不是 SYN_SENT。
 * 所以对外口径只能是"观察到"，不能写"确认被拦"。
 */
public final class EgressObserver {

    private EgressObserver() {
    }

    private static final Map<String, String> STATES = new HashMap<>();

    static {
        STATES.put("01", "ESTABLISHED");
        STATES.put("02", "SYN_SENT");
        STATES.put("03", "SYN_RECV");
        STATES.put("04", "FIN_WAIT1");
        STATES.put("05", "FIN_WAIT2");
        STATES.put("06", "TIME_WAIT");
        STATES.put("07", "CLOSE");
        STATES.put("08", "CLOSE_WAIT");
        STATES.put("09", "LAST_ACK");
        STATES.put("0A", "LISTEN");
        STATES.put("0B", "CLOSING");
    }

    /** 当前平台能不能观测。Windows/macOS 没有 /proc，返回 false。 */
    public static boolean available() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (!os.contains("linux")) return false;
        return Files.isReadable(Paths.get("/proc/self/net/tcp"));
    }

    /**
     * 在 durationMs 窗口内采样，返回聚合结果。
     *
     * <p>100ms 一次：足够覆盖大部分请求，又不会把 IO 打满。窗口上限由调用方
     * 控制（扫描接口限制 15s）。
     */
    public static JSONObject observe(long durationMs) {
        JSONObject out = new JSONObject();
        try {
            out.put("available", available());
            if (!available()) {
                out.put("endpoints", new JSONArray());
                return out;
            }
            long end = System.currentTimeMillis() + Math.max(200L, Math.min(durationMs, 15_000L));
            Map<String, int[]> hits = new HashMap<>();
            int samples = 0;
            while (System.currentTimeMillis() < end) {
                samples++;
                try {
                    Set<String> inodes = selfSocketInodes();
                    if (!inodes.isEmpty()) {
                        collect("/proc/self/net/tcp", inodes, hits);
                        collect("/proc/self/net/tcp6", inodes, hits);
                    }
                } catch (Throwable ignored) {
                    /* 单次采样失败不终止窗口 */
                }
                try {
                    Thread.sleep(100L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            JSONArray arr = new JSONArray();
            for (Map.Entry<String, int[]> e : hits.entrySet()) {
                String[] hp = e.getKey().split("\\|", 3);
                JSONObject o = new JSONObject();
                o.put("host", hp[0]);
                o.put("port", parseInt(hp[1]));
                o.put("state", hp.length > 2 ? hp[2] : "");
                o.put("count", e.getValue()[0]);
                arr.put(o);
            }
            out.put("samples", samples);
            out.put("endpoints", arr);
        } catch (Throwable t) {
            try {
                out.put("error", String.valueOf(t));
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    private static int parseInt(String s) {
        try {
            return Integer.parseInt(s);
        } catch (Exception e) {
            return 0;
        }
    }

    /** 本进程持有的 socket inode 集合。 */
    private static Set<String> selfSocketInodes() {
        Set<String> out = new HashSet<>();
        Path fd = Paths.get("/proc/self/fd");
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(fd)) {
            for (Path p : ds) {
                try {
                    Path target = Files.readSymbolicLink(p);
                    String s = target.toString();
                    if (s.startsWith("socket:[") && s.endsWith("]")) {
                        out.add(s.substring(8, s.length() - 1));
                    }
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static void collect(String file, Set<String> inodes, Map<String, int[]> hits) {
        try {
            java.util.List<String> lines = Files.readAllLines(Paths.get(file));
            for (int i = 1; i < lines.size(); i++) {
                String[] p = lines.get(i).trim().split("\\s+");
                if (p.length < 10) continue;
                if (!inodes.contains(p[9])) continue;
                String[] rem = p[2].split(":");
                if (rem.length != 2) continue;
                int port = Integer.parseInt(rem[1], 16);
                if (port <= 0) continue;
                String host = file.endsWith("tcp6") ? ipv6(rem[0]) : ipv4(rem[0]);
                if (host == null || host.isEmpty()) continue;
                if ("0.0.0.0".equals(host) || "::".equals(host)) continue;
                // 回环是 meowd↔ApiServer 这类内部调用，不是出站；混进来会让
                // "观察到端口"里多出一堆随机高位端口，反而淹掉 443/80。
                if (host.startsWith("127.") || "::1".equals(host)
                        || host.startsWith("::ffff:127.")) continue;
                String state = STATES.getOrDefault(p[3], p[3]);
                String key = host + "|" + port + "|" + state;
                int[] c = hits.get(key);
                if (c == null) hits.put(key, new int[]{1});
                else c[0]++;
            }
        } catch (Throwable ignored) {
        }
    }

    private static String ipv4(String hex) {
        try {
            int v = (int) Long.parseLong(hex, 16);
            return ((v) & 0xFF) + "." + ((v >> 8) & 0xFF) + "." + ((v >> 16) & 0xFF) + "." + ((v >> 24) & 0xFF);
        } catch (Exception e) {
            return null;
        }
    }

    private static String ipv6(String hex) {
        try {
            byte[] b = new byte[16];
            for (int i = 0; i < 16; i++) {
                int word = i / 4;
                int off = word * 8 + (3 - (i % 4)) * 2;
                b[i] = (byte) Integer.parseInt(hex.substring(off, off + 2), 16);
            }
            return InetAddress.getByAddress(b).getHostAddress();
        } catch (Exception e) {
            return null;
        }
    }
}
