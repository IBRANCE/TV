package jvm;

import jcifs.CIFSContext;
import jcifs.config.PropertyConfiguration;
import jcifs.context.BaseContext;
import jcifs.smb.NtlmPasswordAuthenticator;
import jcifs.smb.SmbFile;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;

/**
 * SMB 共享枚举（JVM 专属）。
 *
 * <p><b>为什么单独放在 jvm/</b>：jcifs-ng 只在 JVM 端打包；TV 的 sourceSets
 * 只映射 {@code server/host/src/shared}，不会编到这个类，也不会为了一个入口
 * 把 bcprov 塞进 APK。{@code shared/core/Library} 通过反射调用；TV 端拿到
 * ClassNotFound 时回一句「当前端不支持列共享，请直接填共享名」。
 *
 * <p><b>为什么用 jcifs-ng 而不是 smbj</b>：SMB2/3 核心协议没有"列共享"命令，
 * 列共享是 {@code IPC$} 上 {@code srvsvc} 的管理 RPC；smbj 0.13 不提供该
 * 封装。jcifs-ng 的 {@code SmbFile("smb://host/").listFiles()} 会走
 * NetShareEnum，纯 Java、跨平台，代价是多一个依赖。
 */
public final class SmbShareLister {
    private SmbShareLister() {
    }

    /**
     * 列出主机上的磁盘共享。
     *
     * <p>过滤以 {@code $} 结尾的管理共享（IPC$ / ADMIN$ / C$…）——它们不是
     * 给片库用的，列出来只会让用户点错。结果按名称不区分大小写排序。
     */
    public static List<String> list(String host, String user, String pass, String domain) throws Exception {
        Properties p = new Properties();
        // 现代 NAS 大多关了 SMB1；明确从 SMB 2.0.2 协商到 3.1.1
        p.setProperty("jcifs.smb.client.minVersion", "SMB202");
        p.setProperty("jcifs.smb.client.maxVersion", "SMB311");
        CIFSContext ctx = new BaseContext(new PropertyConfiguration(p));
        try {
            ctx = user == null || user.isEmpty()
                    ? ctx.withAnonymousCredentials()
                    : ctx.withCredentials(new NtlmPasswordAuthenticator(
                            domain == null ? "" : domain,
                            user,
                            pass == null ? "" : pass));
            SmbFile root = new SmbFile("smb://" + host + "/", ctx);
            List<String> out = new ArrayList<>();
            SmbFile[] list = root.listFiles();
            if (list != null) {
                for (SmbFile f : list) {
                    if (f.getType() != SmbFile.TYPE_SHARE) continue;
                    String name = f.getName();
                    if (name == null) continue;
                    name = name.replaceAll("/+$", "");
                    if (name.isEmpty() || name.endsWith("$")) continue;
                    out.add(name);
                }
            }
            Collections.sort(out, String.CASE_INSENSITIVE_ORDER);
            return out;
        } finally {
            try {
                ctx.close();
            } catch (Exception ignored) {
                /* 关闭失败不影响结果 */
            }
        }
    }
}
