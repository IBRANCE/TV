package core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * 隐私源：给站点加“默认隐藏 + 密码解锁”的一层。
 *
 * <p>产品口径（用户 2026-12-14）：隐私源默认不出现在站点表 / 下拉 / 搜索结果里，
 * 只有输入密码解锁后才能正常访问。锁定状态是**进程内**的：重启后端即回到锁定，
 * 不落盘“已解锁”，避免某次忘了锁就一直开着。
 *
 * <p>密码只存 PBKDF2 摘要（{@code privacy.json}，属主可读写）；隐私标记也存这个文件，
 * 不写进 config.sites.json —— 重新导入源配置不会把标记冲掉，换配置后不存在的 key
 * 自然失效。
 *
 * <p>这里是**访问控制**，不是加密：config.sites.json 里本来就有站点信息，
 * 能读到数据目录的人本来就能看到；本功能拦的是“界面/接口层面的暴露”。
 */
public final class Privacy {

    private static final String FILE = "privacy.json";
    private static final String ALGO = "PBKDF2WithHmacSHA256";
    private static final int ITERATIONS = 120_000;
    private static final int MIN_PASSWORD = 4;
    private static final int MAX_PASSWORD = 128;
    /** 解锁有效期：到点自动回到锁定，必须重新输密码。 */
    private static final long UNLOCK_TTL_MS = 12 * 60 * 60 * 1000L;
    /** 连续输错这么多次后短暂封禁，挡住脚本穷举。 */
    private static final int MAX_FAILS = 5;
    private static final long BLOCK_MS = 30_000L;

    private static final Object LOCK = new Object();

    /** 落盘文档的内存副本；null = 还没读。只有本类会写它。 */
    private static JSONObject doc;
    private static boolean loaded;
    private static Set<String> privateKeys = Collections.emptySet();
    private static volatile long unlockedUntil;
    private static int fails;
    private static long blockedUntil;

    private Privacy() {
    }

    // ---------------------------------------------------------------- 读盘

    private static void ensureLoaded() {
        if (loaded) return;
        synchronized (LOCK) {
            if (loaded) return;
            JSONObject d = new JSONObject();
            String txt = DataPaths.read(FILE);
            if (txt != null && !txt.trim().isEmpty()) {
                try {
                    d = new JSONObject(txt);
                } catch (Throwable t) {
                    // 坏文件不能把隐私源“意外暴露”：按“无标记”处理，但记一条日志。
                    LogBuffer.warn("privacy", "privacy.json 解析失败，按未配置处理：" + t);
                    d = new JSONObject();
                }
            }
            doc = d;
            privateKeys = readKeys(d);
            loaded = true;
        }
    }

    private static Set<String> readKeys(JSONObject d) {
        Set<String> out = new HashSet<>();
        JSONArray arr = d.optJSONArray("sites");
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            String k = arr.optString(i, "").trim();
            if (!k.isEmpty()) out.add(k);
        }
        return out;
    }

    /** 写回文件并把内存副本切过去；写失败时内存也不改（下次请求仍读旧状态）。 */
    private static boolean persist(JSONObject d) {
        try {
            d.put("version", 1);
            d.put("updatedAt", System.currentTimeMillis());
        } catch (Throwable ignored) {
        }
        if (!DataPaths.write(FILE, d.toString())) return false;
        synchronized (LOCK) {
            doc = d;
            privateKeys = readKeys(d);
            loaded = true;
        }
        return true;
    }

    // ---------------------------------------------------------------- 状态

    public static boolean configured() {
        ensureLoaded();
        return !doc.optString("hash", "").isEmpty();
    }

    public static long ttlMs() {
        return UNLOCK_TTL_MS;
    }

    /** 当前是否锁着（没设密码不算锁：没有隐私源可藏）。 */
    public static boolean locked() {
        ensureLoaded();
        return configured() && System.currentTimeMillis() >= unlockedUntil;
    }

    public static boolean isPrivate(String key) {
        if (key == null || key.isEmpty()) return false;
        ensureLoaded();
        return privateKeys.contains(key);
    }

    /** 锁定期间该站点必须完全不可见 / 不可调。多实例 key（Bili#2）跟随基名。 */
    public static boolean hidden(String key) {
        if (key == null || key.isEmpty()) return false;
        if (!locked()) return false;
        if (isPrivate(key)) return true;
        int h = key.indexOf('#');
        return h > 0 && isPrivate(key.substring(0, h));
    }

    public static JSONObject statusJson() {
        JSONObject o = new JSONObject();
        try {
            ensureLoaded();
            boolean cfg = configured();
            boolean lk = locked();
            o.put("configured", cfg);
            o.put("locked", lk);
            o.put("count", privateKeys.size());
            o.put("ttlMs", UNLOCK_TTL_MS);
            if (cfg && !lk) {
                long left = unlockedUntil - System.currentTimeMillis();
                if (left > 0) o.put("remainingMs", left);
                // 只在解锁状态下发 key：锁着时连“哪些源是隐私源”都不给。
                JSONArray arr = new JSONArray();
                for (String k : privateKeys) arr.put(k);
                o.put("sites", arr);
            }
        } catch (Throwable t) {
            LogBuffer.warn("privacy", "读隐私状态失败：" + t);
        }
        return o;
    }

    // ---------------------------------------------------------------- 密码

    private static byte[] salt() {
        byte[] s = new byte[16];
        new SecureRandom().nextBytes(s);
        return s;
    }

    private static String hash(String password, byte[] salt, int iterations) throws Exception {
        javax.crypto.SecretKeyFactory f = javax.crypto.SecretKeyFactory.getInstance(ALGO);
        javax.crypto.spec.PBEKeySpec spec =
                new javax.crypto.spec.PBEKeySpec(password.toCharArray(), salt, iterations, 256);
        try {
            return Base64.getEncoder().encodeToString(f.generateSecret(spec).getEncoded());
        } finally {
            spec.clearPassword();
        }
    }

    private static boolean verify(String password) {
        try {
            JSONObject d = doc;
            String expected = d.optString("hash", "");
            if (expected.isEmpty()) return false;
            byte[] salt = Base64.getDecoder().decode(d.optString("salt", ""));
            int iters = d.optInt("iterations", ITERATIONS);
            String got = hash(password, salt, iters);
            return MessageDigest.isEqual(got.getBytes(StandardCharsets.UTF_8),
                    expected.getBytes(StandardCharsets.UTF_8));
        } catch (Throwable t) {
            LogBuffer.warn("privacy", "校验密码失败：" + t);
            return false;
        }
    }

    private static String validatePassword(String password) {
        if (password == null || password.length() < MIN_PASSWORD) return "密码至少 " + MIN_PASSWORD + " 位";
        if (password.length() > MAX_PASSWORD) return "密码最长 " + MAX_PASSWORD + " 位";
        return null;
    }

    private static JSONObject err(int httpStatus, String msg) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("msg", msg);
            o.put("httpStatus", httpStatus);
        } catch (Throwable ignored) {
        }
        return o;
    }

    private static JSONObject ok(String msg) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true);
            if (msg != null && !msg.isEmpty()) o.put("msg", msg);
            o.put("status", statusJson());
        } catch (Throwable ignored) {
        }
        return o;
    }

    // ---------------------------------------------------------------- 动作

    /** 首次设置密码。已有密码时必须走 {@link #changePassword}。 */
    public static JSONObject setup(String password) {
        ensureLoaded();
        synchronized (LOCK) {
            if (configured()) return err(409, "已经设置过隐私密码");
            String bad = validatePassword(password);
            if (bad != null) return err(400, bad);
            try {
                byte[] salt = salt();
                JSONObject d = new JSONObject();
                d.put("algo", ALGO);
                d.put("iterations", ITERATIONS);
                d.put("salt", Base64.getEncoder().encodeToString(salt));
                d.put("hash", hash(password, salt, ITERATIONS));
                d.put("sites", new JSONArray());
                if (!persist(d)) return err(500, "写入 privacy.json 失败");
                // 设置完先解锁一次：用户接着就要去站点明细里勾选隐私源。
                unlockedUntil = System.currentTimeMillis() + UNLOCK_TTL_MS;
                fails = 0;
                blockedUntil = 0;
                LogBuffer.info("privacy", "已设置隐私密码");
                return ok("隐私密码已设置");
            } catch (Throwable t) {
                LogBuffer.warn("privacy", "设置密码失败：" + t);
                return err(500, "设置密码失败：" + t);
            }
        }
    }

    public static JSONObject unlock(String password) {
        ensureLoaded();
        synchronized (LOCK) {
            long now = System.currentTimeMillis();
            if (!configured()) return err(409, "还没有设置隐私密码");
            if (now < blockedUntil) {
                long left = Math.max(1, (blockedUntil - now + 999) / 1000);
                return err(429, "密码错误次数过多，请 " + left + " 秒后再试");
            }
            if (password == null || password.isEmpty()) return err(400, "请输入密码");
            if (!verify(password)) {
                fails++;
                if (fails >= MAX_FAILS) {
                    fails = 0;
                    blockedUntil = now + BLOCK_MS;
                    LogBuffer.warn("privacy", "隐私密码连续输错，暂停尝试 " + (BLOCK_MS / 1000) + " 秒");
                    return err(429, "密码错误次数过多，请 " + (BLOCK_MS / 1000) + " 秒后再试");
                }
                return err(401, "密码不正确");
            }
            fails = 0;
            blockedUntil = 0;
            unlockedUntil = now + UNLOCK_TTL_MS;
            LogBuffer.info("privacy", "隐私源已解锁（" + privateKeys.size() + " 个），"
                    + (UNLOCK_TTL_MS / 60000) + " 分钟后自动锁定");
            return ok("已解锁");
        }
    }

    public static JSONObject lock() {
        ensureLoaded();
        synchronized (LOCK) {
            unlockedUntil = 0;
            LogBuffer.info("privacy", "隐私源已锁定");
            return ok("已锁定");
        }
    }

    public static JSONObject changePassword(String oldPassword, String newPassword) {
        ensureLoaded();
        synchronized (LOCK) {
            if (!configured()) return err(409, "还没有设置隐私密码");
            if (!verify(oldPassword)) return err(401, "原密码不正确");
            String bad = validatePassword(newPassword);
            if (bad != null) return err(400, bad);
            try {
                byte[] salt = salt();
                JSONObject d = new JSONObject(doc.toString());
                d.put("salt", Base64.getEncoder().encodeToString(salt));
                d.put("iterations", ITERATIONS);
                d.put("hash", hash(newPassword, salt, ITERATIONS));
                if (!persist(d)) return err(500, "写入 privacy.json 失败");
                // 换密码后保持当前解锁状态，避免“刚改完就看不见自己勾的源”。
                if (unlockedUntil < System.currentTimeMillis()) unlockedUntil = 0;
                LogBuffer.info("privacy", "隐私密码已修改");
                return ok("密码已修改");
            } catch (Throwable t) {
                LogBuffer.warn("privacy", "修改密码失败：" + t);
                return err(500, "修改密码失败：" + t);
            }
        }
    }

    /** 勾选 / 取消勾选一个隐私源。必须已解锁（否则任何能打开设置页的人都能改标记）。 */
    public static JSONObject setSite(String key, boolean priv) {
        ensureLoaded();
        String k = key == null ? "" : key.trim();
        if (k.isEmpty()) return err(400, "缺少站点 key");
        synchronized (LOCK) {
            if (!configured()) return err(409, "请先设置隐私密码");
            if (locked()) return err(401, "隐私源已锁定，请先解锁");
            Set<String> next = new HashSet<>(privateKeys);
            if (priv) {
                next.add(k);
            } else {
                next.remove(k);
            }
            try {
                JSONObject d = new JSONObject(doc.toString());
                JSONArray arr = new JSONArray();
                for (String s : next) arr.put(s);
                d.put("sites", arr);
                if (!persist(d)) return err(500, "写入 privacy.json 失败");
            } catch (Throwable t) {
                return err(500, "保存隐私源失败：" + t);
            }
            // 解锁有效期顺延一点：连续勾选多个源时不该中途被锁。
            unlockedUntil = System.currentTimeMillis() + UNLOCK_TTL_MS;
            return ok(priv ? "已设为隐私源" : "已取消隐私源");
        }
    }
}
